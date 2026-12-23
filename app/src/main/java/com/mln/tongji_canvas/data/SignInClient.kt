package com.mln.tongji_canvas.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

enum class SignStatus { SUCCESS, ALREADY_SIGNED, NOT_ENROLLED, QR_EXPIRED, CREDENTIAL_EXPIRED, NETWORK_ERROR, FAILED }

data class ClassifiedText(
    val status: SignStatus,
    val message: String,
    val courseName: String? = null
)

data class SignResult(
    val status: SignStatus,
    val message: String,
    val httpCode: Int? = null,
    val elapsedMs: Long = 0,
    val courseName: String? = null,
    val html: String? = null,
    val strategy: SignStrategy? = null,
    val attemptSummary: String? = null,
    val finalUrl: String? = null,
    val trace: AccountDiagnosticTrace? = null
) {
    val signed: Boolean get() = status == SignStatus.SUCCESS || status == SignStatus.ALREADY_SIGNED
    val retryable: Boolean get() = status == SignStatus.FAILED || status == SignStatus.QR_EXPIRED || status == SignStatus.NETWORK_ERROR
}

object SignInClient {
    const val CANVAS_HOST = "canvas.tongji.edu.cn"
    const val MOBILE_CHROME_UA =
        "Mozilla/5.0 (Linux; Android 13; SM-G998B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/139.0.0.0 Mobile Safari/537.36"
    const val MOBILE_WECHAT_UA =
        "Mozilla/5.0 (Linux; Android 13; SM-G998B Build/TP1A.220624.014; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/126.0.6478.188 Mobile Safari/537.36 XWEB/1260117 MMWEBSDK/20240501 MMWEBID/1234 MicroMessenger/8.0.50.2701(0x2800325B) WeChat/arm64 Weixin NetType/WIFI Language/zh_CN ABI/arm64"

    private const val MAX_SAME_ORIGIN_REDIRECTS = 5
    private val failurePattern = Regex("签到失败\\s*[:：]\\s*([^\\s<]+)")
    private val coursePattern = Regex("签到课程\\s*[:：]\\s*([^\\s]+)")
    private val scriptPattern = Regex("""<script\b[^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE)
    private val stylePattern = Regex("""<style\b[^>]*>[\s\S]*?</style>""", RegexOption.IGNORE_CASE)
    private val commentPattern = Regex("""<!--[\s\S]*?-->""")
    private val decoyExpiredDotPattern = Regex("""重新扫码\.""")
    private val tagPattern = Regex("<[^>]+>")
    private val whitespacePattern = Regex("\\s+")
    private val titlePattern = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
    private val metaRefreshPattern = Regex("""<meta[^>]*http-equiv\s*=\s*["']?refresh["']?[^>]*>""", RegexOption.IGNORE_CASE)

    private val scriptCountPattern = Regex("<script\\b", RegexOption.IGNORE_CASE)
    private val formCountPattern = Regex("<form\\b", RegexOption.IGNORE_CASE)
    private val buttonCountPattern = Regex("<button\\b", RegexOption.IGNORE_CASE)
    private val inputCountPattern = Regex("<input\\b", RegexOption.IGNORE_CASE)

    private val diagnosticKeywords = listOf(
        "fetch(", "XMLHttpRequest", "axios", "location.", "geolocation",
        "wx.", "MicroMessenger", "captcha", "verify", "rollCall",
        "forscan", "token", "sign"
    )

    fun isAllowedCanvasHost(url: String): Boolean {
        val target = url.toHttpUrlOrNull() ?: return false
        return target.scheme.equals("https", ignoreCase = true) &&
            target.host.equals(CANVAS_HOST, ignoreCase = true) &&
            target.port == 443 &&
            target.username.isEmpty() &&
            target.password.isEmpty()
    }

    /**
     * Allows any HTTPS URL on canvas.tongji.edu.cn so new endpoints discovered during diagnosis
     * can still be inspected safely without ever sending cookies to another host.
     */
    fun validTarget(url: String): Boolean = isAllowedCanvasHost(url)

    fun isStrictCanvasScanUrl(url: String): Boolean {
        if (!isAllowedCanvasHost(url)) return false
        val target = url.toHttpUrlOrNull() ?: return false
        val path = target.encodedPath
        return (path == "/lms/mobile/forscan" || path == "/lms/mobile/forscan/") &&
            !target.queryParameter("courseCode").isNullOrBlank() &&
            !target.queryParameter("rollCallToken").isNullOrBlank()
    }

    suspend fun sign(session: UserSession, url: String): SignResult {
        val attempt = executeHttpStrategy(session, url, SignStrategy.LEGACY_OKHTTP_MINIMAL, System.nanoTime())
        return SignResult(
            status = attempt.status,
            message = attempt.message,
            httpCode = attempt.httpCode,
            elapsedMs = attempt.elapsedMs,
            courseName = attempt.courseName,
            html = attempt.rawHtml,
            strategy = attempt.strategy,
            attemptSummary = attempt.compactSummary(),
            finalUrl = attempt.finalUrl
        )
    }

    suspend fun executeHttpStrategy(
        session: UserSession,
        url: String,
        strategy: SignStrategy,
        runStartedNano: Long
    ): StrategyAttemptTrace = withContext(Dispatchers.IO) {
        val startedNano = System.nanoTime()
        val startedOffsetMs = ((startedNano - runStartedNano) / 1_000_000L).coerceAtLeast(0L)
        fun elapsed() = ((System.nanoTime() - startedNano) / 1_000_000L).coerceAtLeast(0L)

        if (!isAllowedCanvasHost(url)) {
            return@withContext StrategyAttemptTrace(
                strategy = strategy,
                startedOffsetMs = startedOffsetMs,
                elapsedMs = elapsed(),
                status = SignStatus.FAILED,
                message = "非同济 Canvas 安全域名，已拒绝发送 Cookie",
                finalUrl = url
            )
        }

        val isLegacyMinimal = strategy == SignStrategy.LEGACY_OKHTTP_MINIMAL || strategy == SignStrategy.LEGACY_OKHTTP_RETRY
        val parsed = CanvasCookieUtils.parse(session.accessToken)
        if (parsed.sessionCookieValue.isNullOrBlank() && (isLegacyMinimal || strategy == SignStrategy.CHROME_HEADERS_SESSION_ONLY)) {
            return@withContext StrategyAttemptTrace(
                strategy = strategy,
                startedOffsetMs = startedOffsetMs,
                elapsedMs = elapsed(),
                status = SignStatus.CREDENTIAL_EXPIRED,
                message = "账号缺少 _canvas_middle_session",
                finalUrl = url
            )
        }
        if (parsed.allCookies.isEmpty()) {
            return@withContext StrategyAttemptTrace(
                strategy = strategy,
                startedOffsetMs = startedOffsetMs,
                elapsedMs = elapsed(),
                status = SignStatus.CREDENTIAL_EXPIRED,
                message = "账号缺少 Canvas 登录凭据",
                finalUrl = url
            )
        }

        // Fresh isolated OkHttpClient + ConnectionPool so accounts never share HTTP/2 connections.
        val pool = ConnectionPool(1, 5, TimeUnit.SECONDS)
        val client = OkHttpClient.Builder()
            .connectionPool(pool)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()

        val attemptCookies = LinkedHashMap<String, String>()
        when (strategy) {
            SignStrategy.LEGACY_OKHTTP_MINIMAL, SignStrategy.LEGACY_OKHTTP_RETRY, SignStrategy.CHROME_HEADERS_SESSION_ONLY -> {
                parsed.sessionCookieValue?.let { attemptCookies[CanvasCookieUtils.SESSION_COOKIE_NAME] = it }
            }
            else -> {
                parsed.allCookies.forEach { (k, v) -> attemptCookies[k] = v }
            }
        }

        val hops = mutableListOf<HttpHopTrace>()
        var currentUrl = url
        val maxRedirects = if (isLegacyMinimal) 0 else MAX_SAME_ORIGIN_REDIRECTS

        try {
            for (hopIndex in 0..maxRedirects) {
                val cookieHeader = attemptCookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
                val reqBuilder = Request.Builder().url(currentUrl).get()
                val reqHeadersMasked = LinkedHashMap<String, String>()

                if (isLegacyMinimal) {
                    reqBuilder.header("Cookie", cookieHeader)
                    reqHeadersMasked["Cookie"] = CanvasCookieUtils.maskCookieHeaderForLog(cookieHeader)
                    reqHeadersMasked["User-Agent"] = "<okhttp-default>"
                } else if (strategy == SignStrategy.CHROME_FULL_HEADERS) {
                    val headers = linkedMapOf(
                        "User-Agent" to MOBILE_CHROME_UA,
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7",
                        "Accept-Language" to "zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7",
                        "Accept-Encoding" to "gzip, deflate, br",
                        "Upgrade-Insecure-Requests" to "1",
                        "Sec-CH-UA" to "\"Chromium\";v=\"139\", \"Not;A=Brand\";v=\"24\", \"Google Chrome\";v=\"139\"",
                        "Sec-CH-UA-Mobile" to "?1",
                        "Sec-CH-UA-Platform" to "\"Android\"",
                        "Sec-Fetch-Dest" to "document",
                        "Sec-Fetch-Mode" to "navigate",
                        "Sec-Fetch-Site" to if (hopIndex == 0) "none" else "same-origin",
                        "Sec-Fetch-User" to "?1",
                        "Cookie" to cookieHeader
                    )
                    headers.forEach { (k, v) ->
                        reqBuilder.header(k, v)
                        reqHeadersMasked[k] = if (k == "Cookie") CanvasCookieUtils.maskCookieHeaderForLog(v) else v
                    }
                } else {
                    val ua = if (strategy == SignStrategy.WECHAT_HEADERS_ALL_COOKIES) MOBILE_WECHAT_UA else MOBILE_CHROME_UA
                    val headers = linkedMapOf(
                        "User-Agent" to ua,
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
                        "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
                        "Upgrade-Insecure-Requests" to "1",
                        "Sec-Fetch-Dest" to "document",
                        "Sec-Fetch-Mode" to "navigate",
                        "Sec-Fetch-Site" to if (hopIndex == 0) "none" else "same-origin",
                        "Sec-Fetch-User" to "?1",
                        "Cookie" to cookieHeader
                    )
                    headers.forEach { (k, v) ->
                        reqBuilder.header(k, v)
                        reqHeadersMasked[k] = if (k == "Cookie") CanvasCookieUtils.maskCookieHeaderForLog(v) else v
                    }
                }

                val hopStarted = System.nanoTime()
                client.newCall(reqBuilder.build()).execute().use { response ->
                    val hopElapsedMs = ((System.nanoTime() - hopStarted) / 1_000_000L).coerceAtLeast(0L)
                    val code = response.code
                    val contentEncoding = response.header("Content-Encoding")
                    val rawBytes = response.body?.bytes() ?: ByteArray(0)
                    val rawBody = decodeCompressedBytes(rawBytes, contentEncoding)
                    val bodySha = if (rawBody.isNotEmpty()) CanvasCookieUtils.sha256Hex(rawBody) else null
                    val serverDate = response.header("Date")
                    val clockSkewMs = parseServerDateMs(serverDate)?.let { it - System.currentTimeMillis() }
                    val location = response.header("Location")
                    val rawSetCookies = response.headers("Set-Cookie")
                    val maskedSetCookies = rawSetCookies.map { CanvasCookieUtils.maskSetCookieHeader(it) }

                    hops += HttpHopTrace(
                        hopIndex = hopIndex,
                        requestUrl = currentUrl,
                        method = "GET",
                        requestHeadersMasked = reqHeadersMasked,
                        protocol = response.protocol.toString(),
                        statusCode = code,
                        statusMessage = response.message,
                        elapsedMs = hopElapsedMs,
                        serverDate = serverDate,
                        clockSkewMs = clockSkewMs,
                        locationHeader = location,
                        contentType = response.header("Content-Type"),
                        contentEncoding = contentEncoding,
                        serverHeader = response.header("Server"),
                        xRequestId = response.header("X-Request-Id"),
                        xRuntime = response.header("X-Runtime"),
                        cacheControl = response.header("Cache-Control"),
                        setCookiesMasked = maskedSetCookies,
                        bodyLength = rawBody.length,
                        bodySha256 = bodySha
                    )

                    // Handle redirects
                    if (code in listOf(301, 302, 303, 307, 308)) {
                        val resolved = location?.let { response.request.url.resolve(it)?.toString() }
                        val analysis = rawBody.takeIf { it.isNotBlank() }?.let { analyzeHtmlResponse(it, code) }
                        if (!isLegacyMinimal &&
                            hopIndex < maxRedirects &&
                            resolved != null &&
                            isAllowedCanvasHost(resolved)
                        ) {
                            // Merge intermediate Set-Cookie values into this attempt's isolated jar.
                            rawSetCookies.forEach { header ->
                                val firstPart = header.substringBefore(';').trim()
                                val eq = firstPart.indexOf('=')
                                if (eq > 0) {
                                    val cName = firstPart.substring(0, eq).trim()
                                    val cVal = firstPart.substring(eq + 1).trim()
                                    if (cName.isNotEmpty() && cVal.isNotEmpty()) {
                                        attemptCookies[cName] = cVal
                                    }
                                }
                            }
                            currentUrl = resolved
                            return@use // continue loop to next hop
                        }
                        val isSso = resolved?.contains("iam.tongji.edu.cn", ignoreCase = true) == true ||
                            location?.contains("iam.tongji.edu.cn", ignoreCase = true) == true
                        return@withContext StrategyAttemptTrace(
                            strategy = strategy,
                            startedOffsetMs = startedOffsetMs,
                            elapsedMs = elapsed(),
                            status = if (isSso || isLegacyMinimal) SignStatus.CREDENTIAL_EXPIRED else SignStatus.FAILED,
                            message = when {
                                isSso -> "跳转 SSO 登录页，登录已失效"
                                resolved != null && !isAllowedCanvasHost(resolved) -> "跳转至外部域名：${resolved.toHttpUrlOrNull()?.host ?: resolved}"
                                else -> "HTTP $code 重定向未跟随"
                            },
                            httpCode = code,
                            finalUrl = resolved ?: currentUrl,
                            hops = hops,
                            htmlAnalysis = analysis,
                            rawHtml = rawBody.ifEmpty { null },
                            htmlSha256 = bodySha
                        )
                    }

                    if (code == 401 || code == 403) {
                        return@withContext StrategyAttemptTrace(
                            strategy = strategy,
                            startedOffsetMs = startedOffsetMs,
                            elapsedMs = elapsed(),
                            status = SignStatus.CREDENTIAL_EXPIRED,
                            message = "登录已失效（HTTP $code）",
                            httpCode = code,
                            finalUrl = currentUrl,
                            hops = hops,
                            htmlAnalysis = rawBody.takeIf { it.isNotBlank() }?.let { analyzeHtmlResponse(it, code) },
                            rawHtml = rawBody.ifEmpty { null },
                            htmlSha256 = bodySha
                        )
                    }

                    if (!response.isSuccessful) {
                        val isJson404 = code == 404 && (
                            rawBody.trim() == "{}" ||
                                response.header("Content-Type")?.contains("json", ignoreCase = true) == true
                            )
                        return@withContext StrategyAttemptTrace(
                            strategy = strategy,
                            startedOffsetMs = startedOffsetMs,
                            elapsedMs = elapsed(),
                            status = SignStatus.FAILED,
                            message = if (isJson404) "HTTP 404 JSON {}（疑似命中新节点格式校验）" else "HTTP $code",
                            httpCode = code,
                            finalUrl = currentUrl,
                            hops = hops,
                            htmlAnalysis = rawBody.takeIf { it.isNotBlank() }?.let { analyzeHtmlResponse(it, code) },
                            rawHtml = rawBody.ifEmpty { null },
                            htmlSha256 = bodySha
                        )
                    }

                    val analysis = analyzeHtmlResponse(rawBody, code)
                    return@withContext StrategyAttemptTrace(
                        strategy = strategy,
                        startedOffsetMs = startedOffsetMs,
                        elapsedMs = elapsed(),
                        status = analysis.cleanStatus,
                        message = analysis.cleanMessage,
                        courseName = coursePattern.find(
                            stripScriptsAndTags(rawBody)
                        )?.groupValues?.get(1)?.takeIf { it != "无" },
                        httpCode = code,
                        finalUrl = currentUrl,
                        hops = hops,
                        htmlAnalysis = analysis,
                        rawHtml = rawBody.ifEmpty { null },
                        htmlSha256 = bodySha
                    )
                }
            }

            StrategyAttemptTrace(
                strategy = strategy,
                startedOffsetMs = startedOffsetMs,
                elapsedMs = elapsed(),
                status = SignStatus.FAILED,
                message = "超过最大同源重定向次数",
                finalUrl = currentUrl,
                hops = hops
            )
        } catch (e: IOException) {
            StrategyAttemptTrace(
                strategy = strategy,
                startedOffsetMs = startedOffsetMs,
                elapsedMs = elapsed(),
                status = SignStatus.NETWORK_ERROR,
                message = "网络请求失败：${e.javaClass.simpleName}",
                finalUrl = currentUrl,
                error = "${e.javaClass.simpleName}: ${e.message}",
                hops = hops
            )
        } finally {
            pool.evictAll()
        }
    }

    fun analyzeHtmlResponse(html: String, httpCode: Int? = 200): HtmlAnalysis {
        val cleanText = stripScriptsAndTags(html)
        val legacyText = stripTagsLegacy(html)
        val cleanClassified = classifyVisibleText(cleanText, httpCode)
        val legacyClassified = classifyVisibleText(legacyText, httpCode)

        val title = titlePattern.find(html)?.groupValues?.get(1)
            ?.replace(whitespacePattern, " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val metaRefresh = metaRefreshPattern.find(html)?.value?.take(200)
        val hits = diagnosticKeywords.filter { kw -> html.contains(kw, ignoreCase = true) }

        return HtmlAnalysis(
            title = title,
            visibleTextSnippet = cleanText.replace(whitespacePattern, " ").trim().take(300),
            scriptCount = scriptCountPattern.findAll(html).count(),
            formCount = formCountPattern.findAll(html).count(),
            buttonCount = buttonCountPattern.findAll(html).count(),
            inputCount = inputCountPattern.findAll(html).count(),
            metaRefresh = metaRefresh,
            keywordHits = hits,
            legacyStatus = legacyClassified.status,
            legacyMessage = legacyClassified.message,
            cleanStatus = cleanClassified.status,
            cleanMessage = cleanClassified.message,
            legacyTextMismatch = legacyClassified.status != cleanClassified.status ||
                legacyClassified.message != cleanClassified.message
        )
    }

    fun classifyVisibleText(text: String, @Suppress("UNUSED_PARAMETER") httpCode: Int? = 200): ClassifiedText {
        val course = coursePattern.find(text)?.groupValues?.get(1)?.takeIf { it != "无" }
        return when {
            listOf("已签过", "已签到过", "已经签到", "重复签到").any(text::contains) ->
                ClassifiedText(SignStatus.ALREADY_SIGNED, "已签到过", course)
            listOf("二维码已过期", "二维码已失效", "二维码过期", "二维码失效").any(text::contains) ->
                if (decoyExpiredDotPattern.containsMatchIn(text)) {
                    ClassifiedText(SignStatus.QR_EXPIRED, "二维码过期(含句点·疑似拦截伪装)", course)
                } else {
                    ClassifiedText(SignStatus.QR_EXPIRED, "二维码已过期，请重新扫码", course)
                }
            text.contains("签到超时") ->
                ClassifiedText(SignStatus.FAILED, "签到超时", course)
            text.contains("未加入此课程") ->
                ClassifiedText(SignStatus.NOT_ENROLLED, "未加入此课程", course)
            text.contains("未知错误") ->
                ClassifiedText(SignStatus.FAILED, "未知错误", course)
            text.contains("签到失败") ->
                ClassifiedText(SignStatus.FAILED, failurePattern.find(text)?.groupValues?.get(1) ?: "签到失败", course)
            text.contains("签到成功") ->
                ClassifiedText(SignStatus.SUCCESS, "签到成功", course)
            listOf("统一身份认证", "iam.tongji.edu.cn", "请输入用户名", "扫码登录").any(text::contains) ->
                ClassifiedText(SignStatus.CREDENTIAL_EXPIRED, "返回统一身份认证登录页", course)
            else ->
                ClassifiedText(SignStatus.FAILED, "未识别的签到结果", course)
        }
    }

    internal fun decodeCompressedBytes(bytes: ByteArray, contentEncoding: String?): String {
        if (bytes.isEmpty()) return ""
        val enc = contentEncoding?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            enc == "gzip" || enc == "x-gzip" -> {
                try {
                    GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes().toString(Charsets.UTF_8) }
                } catch (_: Exception) {
                    bytes.toString(Charsets.UTF_8)
                }
            }
            enc == "deflate" -> {
                try {
                    InflaterInputStream(ByteArrayInputStream(bytes)).use { it.readBytes().toString(Charsets.UTF_8) }
                } catch (_: Exception) {
                    val inflater = Inflater(true)
                    try {
                        InflaterInputStream(ByteArrayInputStream(bytes), inflater).use {
                            it.readBytes().toString(Charsets.UTF_8)
                        }
                    } catch (_: Exception) {
                        bytes.toString(Charsets.UTF_8)
                    } finally {
                        inflater.end()
                    }
                }
            }
            else -> bytes.toString(Charsets.UTF_8)
        }
    }

    private fun stripScriptsAndTags(html: String): String {
        return html
            .replace(scriptPattern, " ")
            .replace(stylePattern, " ")
            .replace(commentPattern, " ")
            .replace(tagPattern, " ")
            .decodeBasicEntities()
    }

    private fun stripTagsLegacy(html: String): String {
        return html
            .replace(tagPattern, " ")
            .replace("&nbsp;", " ")
    }

    private fun String.decodeBasicEntities(): String = this
        .replace("&nbsp;", " ")
        .replace("&#160;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")

    private fun parseServerDateMs(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy"
        )
        for (pattern in formats) {
            try {
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                    isLenient = false
                }
                val parsed = sdf.parse(header)
                if (parsed != null) return parsed.time
            } catch (_: Exception) {
            }
        }
        return null
    }
}
