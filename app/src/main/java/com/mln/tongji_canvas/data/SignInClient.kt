package com.mln.tongji_canvas.data

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONTokener
import java.io.IOException
import kotlin.coroutines.resume

enum class SignStatus { SUCCESS, ALREADY_SIGNED, NOT_ENROLLED, QR_EXPIRED, CREDENTIAL_EXPIRED, NETWORK_ERROR, FAILED }

data class SignResult(
    val status: SignStatus,
    val message: String,
    val httpCode: Int? = null,
    val elapsedMs: Long = 0,
    val courseName: String? = null,
    val html: String? = null,
    val diagnosticReport: String? = null
) {
    val signed: Boolean get() = status == SignStatus.SUCCESS || status == SignStatus.ALREADY_SIGNED
    val retryable: Boolean get() = status == SignStatus.FAILED || status == SignStatus.QR_EXPIRED || status == SignStatus.NETWORK_ERROR
}

object SignInClient {
    private val webViewMutex = Mutex()
    private val client = OkHttpClient.Builder().followRedirects(false).build()
    private val sessionCookie = Regex("(?:^|;)\\s*_canvas_middle_session=([^;\\s]+)")
    private val failure = Regex("签到失败\\s*[:：]\\s*([^\\s<]+)")
    private val scriptBlock = Regex("(?is)<script\\b[^>]*>.*?</script>")
    private val styleBlock = Regex("(?is)<style\\b[^>]*>.*?</style>")
    private val htmlTag = Regex("<[^>]+>")
    private val scriptTag = Regex("(?i)<script\\b")
    private val formTag = Regex("(?i)<form\\b")
    private val inputTag = Regex("(?i)<input\\b")

    private fun buildDiagnosticReport(
        code: Int,
        location: String?,
        contentType: String?,
        html: String
    ): String {
        val visibleText = html
            .replace(scriptBlock, " ")
            .replace(styleBlock, " ")
            .replace(htmlTag, " ")
            .replace("&nbsp;", " ")
            .replace("&#160;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace(Regex("\\s+"), " ")
            .trim()
        val jsCues = listOf("fetch(", "XMLHttpRequest", "axios", "location.", "$.ajax", "submit(")
            .filter { html.contains(it, ignoreCase = true) }
        return buildString {
            appendLine("HTTP: $code")
            appendLine("Content-Type: ${contentType ?: "-"}")
            if (!location.isNullOrBlank()) appendLine("Location: $location")
            appendLine(
                "HTML: ${html.length} chars · script=${scriptTag.findAll(html).count()} · " +
                    "form=${formTag.findAll(html).count()} · input=${inputTag.findAll(html).count()}"
            )
            appendLine("JS特征: ${if (jsCues.isEmpty()) "无" else jsCues.joinToString(", ")}")
            append("可见文本: ${visibleText.take(600).ifBlank { "(空)" }}")
            if (visibleText.length > 600) append("…")
        }
    }

    fun validTarget(url: String): Boolean {
        val target = url.toHttpUrlOrNull() ?: return false
        return target.scheme == "https" && target.host == "canvas.tongji.edu.cn" &&
            target.encodedPath == "/lms/mobile/forscan" &&
            !target.queryParameter("courseCode").isNullOrBlank() &&
            !target.queryParameter("rollCallToken").isNullOrBlank()
    }

    private fun classifyText(
        text: String,
        code: Int?,
        elapsedMs: Long,
        html: String?,
        report: String?
    ): SignResult {
        val course = Regex("签到课程\\s*[:：]\\s*([^\\s]+)")
            .find(text)?.groupValues?.get(1)?.takeIf { it != "无" }
        val (status, msg) = when {
            listOf("已签过", "已签到过", "已经签到", "重复签到").any(text::contains) ->
                SignStatus.ALREADY_SIGNED to "已签到过"
            text.contains("二维码已过期") || text.contains("二维码已失效") ->
                SignStatus.QR_EXPIRED to "二维码已过期，请重新扫码"
            text.contains("签到超时") ->
                SignStatus.FAILED to "签到超时"
            text.contains("未加入此课程") ->
                SignStatus.NOT_ENROLLED to "未加入此课程"
            text.contains("未知错误") ->
                SignStatus.FAILED to "未知错误"
            text.contains("签到失败") ->
                SignStatus.FAILED to (failure.find(text)?.groupValues?.get(1) ?: "签到失败")
            text.contains("签到成功") ->
                SignStatus.SUCCESS to "签到成功"
            else ->
                SignStatus.FAILED to "未识别的签到结果"
        }
        return SignResult(status, msg, code, elapsedMs, course, html, report)
    }

    suspend fun sign(session: UserSession, url: String, context: Context? = null): SignResult = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        fun result(status: SignStatus, message: String, code: Int? = null, course: String? = null) =
            SignResult(status, message, code, (System.nanoTime() - started) / 1_000_000, course)
        if (!validTarget(url)) return@withContext result(SignStatus.FAILED, "签到二维码无效")
        val raw = session.accessToken?.removePrefix("Cookie:")?.trim().orEmpty()
        val cookie = sessionCookie.find(raw)?.groupValues?.get(1)
            ?: raw.takeIf { it.isNotBlank() && '=' !in it && ';' !in it }
            ?: return@withContext result(SignStatus.CREDENTIAL_EXPIRED, "账号缺少 Canvas 登录凭据")
        val request = Request.Builder()
            .url(url)
            .header("Cookie", "_canvas_middle_session=$cookie")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val html = response.body?.string().orEmpty()
                val report = buildDiagnosticReport(
                    code = response.code,
                    location = response.header("Location"),
                    contentType = response.header("Content-Type"),
                    html = html
                )
                if (response.code in 300..399 || response.code == 401 || response.code == 403) {
                    return@withContext result(SignStatus.CREDENTIAL_EXPIRED, "登录已失效，请重新导入账号", response.code)
                        .copy(html = html.ifBlank { null }, diagnosticReport = report)
                }
                if (!response.isSuccessful) {
                    return@withContext result(SignStatus.FAILED, "HTTP ${response.code}", response.code)
                        .copy(html = html.ifBlank { null }, diagnosticReport = report)
                }
                val text = html
                    .replace(htmlTag, " ")
                    .replace("&nbsp;", " ")
                val initial = classifyText(
                    text = text,
                    code = response.code,
                    elapsedMs = (System.nanoTime() - started) / 1_000_000,
                    html = html,
                    report = report
                )
                if (initial.status == SignStatus.FAILED &&
                    context != null &&
                    scriptTag.containsMatchIn(html)
                ) {
                    return@withContext tryWebViewFallback(
                        context = context,
                        url = url,
                        cookie = cookie,
                        httpCode = response.code,
                        initialHtml = html,
                        initialReport = report,
                        startedNano = started
                    )
                }
                initial
            }
        } catch (e: IOException) {
            result(SignStatus.NETWORK_ERROR, "网络请求失败，请重新扫码重试")
                .copy(diagnosticReport = "IOException: ${e.javaClass.simpleName}: ${e.message ?: "-"}")
        }
    }

    private suspend fun tryWebViewFallback(
        context: Context,
        url: String,
        cookie: String,
        httpCode: Int,
        initialHtml: String,
        initialReport: String,
        startedNano: Long
    ): SignResult = webViewMutex.withLock {
        val (finalUrl, renderedText) = withContext(Dispatchers.Main) {
            val webView = WebView(context)
            try {
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(webView, true)
                suspendCancellableCoroutine { cont ->
                    cookieManager.removeAllCookies {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
                cookieManager.setCookie("https://canvas.tongji.edu.cn", "_canvas_middle_session=$cookie")
                cookieManager.flush()

                webView.settings.javaScriptEnabled = true
                webView.settings.domStorageEnabled = true
                webView.settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = false
                }
                webView.loadUrl(url)

                var latestText = ""
                val keywords = listOf(
                    "已签过", "已签到过", "已经签到", "重复签到",
                    "二维码已过期", "二维码已失效", "签到超时",
                    "未加入此课程", "未知错误", "签到失败", "签到成功"
                )
                for (attempt in 0 until 20) {
                    delay(400)
                    val rawJs = suspendCancellableCoroutine<String?> { cont ->
                        webView.evaluateJavascript(
                            "(function(){return document.body?(document.body.innerText||document.body.textContent||''):'';})()"
                        ) { value ->
                            if (cont.isActive) cont.resume(value)
                        }
                    }
                    val decoded = decodeJsString(rawJs).replace(Regex("\\s+"), " ").trim()
                    if (decoded.isNotEmpty()) latestText = decoded
                    if (keywords.any(latestText::contains)) break
                }
                (webView.url ?: url) to latestText
            } finally {
                webView.stopLoading()
                webView.destroy()
            }
        }

        val elapsedMs = (System.nanoTime() - startedNano) / 1_000_000
        val webViewSection = buildString {
            appendLine(initialReport)
            appendLine("--- WebView JS 回退 ---")
            appendLine("FinalURL: $finalUrl")
            append("WebView文本: ${renderedText.take(600).ifBlank { "(空)" }}")
            if (renderedText.length > 600) append("…")
        }
        val classified = classifyText(
            text = renderedText,
            code = httpCode,
            elapsedMs = elapsedMs,
            html = initialHtml,
            report = webViewSection
        )
        if (classified.signed) {
            classified.copy(
                message = "${classified.message}（JS回退成功）",
                diagnosticReport = "[诊断结论: HTTP直发未命中，已通过WebView执行JS签到成功]\n$webViewSection"
            )
        } else {
            classified.copy(
                diagnosticReport = "[诊断结论: HTTP直发与WebView JS回退均未识别结果]\n$webViewSection"
            )
        }
    }

    private fun decodeJsString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return try {
            JSONTokener(raw).nextValue()?.toString().orEmpty()
        } catch (_: Exception) {
            raw.removeSurrounding("\"")
        }
    }
}
