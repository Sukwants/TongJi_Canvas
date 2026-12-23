package com.mln.tongji_canvas.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.mln.tongji_canvas.data.CanvasCookieUtils
import com.mln.tongji_canvas.data.ParsedCanvasCookies
import com.mln.tongji_canvas.data.SignInClient
import com.mln.tongji_canvas.data.SignStatus
import com.mln.tongji_canvas.data.SignStrategy
import com.mln.tongji_canvas.data.StrategyAttemptTrace
import com.mln.tongji_canvas.data.UserSession
import com.mln.tongji_canvas.data.WebViewEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Collections
import kotlin.coroutines.resume

object WebViewSignRunner {
    private val cookieMutex = Mutex()

    private const val DOM_SNAPSHOT_JS = """
        (function() {
            try {
                var text = (document.body && (document.body.innerText || document.body.textContent)) || '';
                var scriptCount = document.querySelectorAll ? document.querySelectorAll('script').length : 0;
                var html = '';
                try {
                    var clone = document.documentElement.cloneNode(true);
                    var styles = clone.getElementsByTagName('style');
                    while (styles && styles.length > 0) {
                        var st = styles[0];
                        var len = (st.textContent || '').length;
                        var comment = document.createComment(' <style> stripped (' + len + ' chars) ');
                        if (st.parentNode) {
                            st.parentNode.replaceChild(comment, st);
                        } else {
                            break;
                        }
                    }
                    html = clone.outerHTML || '';
                } catch (cloneErr) {
                    html = (document.body && document.body.outerHTML) || '';
                }
                html = html.replace(/data:image\/[^;)"'\s]+;base64,[A-Za-z0-9+\/=]{64,}/gi, 'data:image/...;base64,[STRIPPED]');
                var buttons = Array.prototype.slice.call(document.querySelectorAll('button, a, input[type=submit]'))
                    .slice(0, 20)
                    .map(function(el) { return (el.tagName + ':' + (el.innerText || el.value || '').trim().slice(0, 40)); });
                var forms = Array.prototype.slice.call(document.querySelectorAll('form'))
                    .slice(0, 10)
                    .map(function(f) { return (f.method || 'GET') + ' ' + (f.action || ''); });
                var resources = [];
                if (window.performance && performance.getEntriesByType) {
                    resources = performance.getEntriesByType('resource')
                        .slice(0, 40)
                        .map(function(r) { return (r.initiatorType || '') + ' ' + (r.name || ''); });
                }
                return JSON.stringify({
                    href: location.href,
                    title: document.title || '',
                    readyState: document.readyState || '',
                    scriptCount: scriptCount,
                    text: text.slice(0, 4000),
                    html: html.slice(0, 120000),
                    cookies: document.cookie || '',
                    buttons: buttons,
                    forms: forms,
                    resources: resources
                });
            } catch (e) {
                return JSON.stringify({ error: String(e), href: location.href });
            }
        })();
    """

    private suspend fun removeAllCookiesAwait(cm: CookieManager) = suspendCancellableCoroutine { cont ->
        cm.removeAllCookies { _ ->
            if (cont.isActive) cont.resume(Unit)
        }
    }

    private suspend fun setCookieAwait(cm: CookieManager, url: String, value: String) =
        suspendCancellableCoroutine { cont ->
            cm.setCookie(url, value) { _ ->
                if (cont.isActive) cont.resume(Unit)
            }
        }

    suspend fun injectCookiesCleanly(
        webView: WebView,
        parsed: ParsedCanvasCookies,
        ssoCookies: ParsedCanvasCookies? = null
    ): String =
        withContext(Dispatchers.Main) {
            val cm = CookieManager.getInstance()
            removeAllCookiesAwait(cm)
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(webView, true)
            for ((name, value) in parsed.allCookies) {
                setCookieAwait(
                    cm,
                    "https://${SignInClient.CANVAS_HOST}",
                    "$name=$value; Path=/; Secure"
                )
            }
            var ssoLog = ""
            if (ssoCookies != null && ssoCookies.allCookies.isNotEmpty()) {
                for ((name, value) in ssoCookies.allCookies) {
                    setCookieAwait(
                        cm,
                        "https://iam.tongji.edu.cn",
                        "$name=$value; Path=/; Secure"
                    )
                }
                val readBackSso = cm.getCookie("https://iam.tongji.edu.cn")
                ssoLog = " preLoadSsoCookies=${CanvasCookieUtils.maskCookieHeaderForLog(readBackSso.orEmpty())}"
            }
            cm.flush()
            val readBack = cm.getCookie("https://${SignInClient.CANVAS_HOST}")
            "preLoadCookies=${CanvasCookieUtils.maskCookieHeaderForLog(readBack.orEmpty())}$ssoLog"
        }

    private suspend fun evaluateDomSnapshot(webView: WebView): JSONObject? =
        withContext(Dispatchers.Main) {
            val raw = withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine<String?> { cont ->
                    webView.evaluateJavascript(DOM_SNAPSHOT_JS) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                }
            } ?: return@withContext null
            try {
                val decoded = JSONTokener(raw).nextValue() as? String ?: return@withContext null
                JSONObject(decoded)
            } catch (_: Exception) {
                null
            }
        }

    private fun sanitizeHeaders(headers: Map<String, String>?): String {
        if (headers.isNullOrEmpty()) return "{}"
        return headers.entries.joinToString(", ", "{", "}") { (k, v) ->
            val safeV = if (k.equals("Cookie", ignoreCase = true) || k.equals("Authorization", ignoreCase = true)) {
                CanvasCookieUtils.maskCookieHeaderForLog(v)
            } else {
                v.take(160)
            }
            "$k=$safeV"
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun runWebViewStrategy(
        hostContainer: FrameLayout,
        session: UserSession,
        url: String,
        strategy: SignStrategy,
        runStartedNano: Long
    ): StrategyAttemptTrace {
        val startedNano = System.nanoTime()
        val startedOffsetMs = ((startedNano - runStartedNano) / 1_000_000L).coerceAtLeast(0L)
        fun offsetMs() = ((System.nanoTime() - startedNano) / 1_000_000L).coerceAtLeast(0L)

        if (!SignInClient.isAllowedCanvasHost(url)) {
            return StrategyAttemptTrace(
                strategy = strategy,
                startedOffsetMs = startedOffsetMs,
                elapsedMs = offsetMs(),
                status = SignStatus.FAILED,
                message = "非同济 Canvas 安全域名，已拒绝加载",
                finalUrl = url
            )
        }

        val parsed = CanvasCookieUtils.parse(session.accessToken)
        if (parsed.allCookies.isEmpty()) {
            return StrategyAttemptTrace(
                strategy = strategy,
                startedOffsetMs = startedOffsetMs,
                elapsedMs = offsetMs(),
                status = SignStatus.CREDENTIAL_EXPIRED,
                message = "账号缺少 Canvas 登录凭据",
                finalUrl = url
            )
        }

        val isCleanMode = strategy == SignStrategy.WEBVIEW_CLEAN || strategy == SignStrategy.WEBVIEW_CLEAN_WITH_SSO
        val allowSsoBounce = strategy == SignStrategy.WEBVIEW_CLEAN_WITH_SSO
        val parsedSso = if (allowSsoBounce) {
            if (session.ssoCookies.isNullOrBlank()) {
                return StrategyAttemptTrace(
                    strategy = strategy,
                    startedOffsetMs = startedOffsetMs,
                    elapsedMs = offsetMs(),
                    status = SignStatus.FAILED,
                    message = "账号未保存 iam.tongji.edu.cn SSO Cookie",
                    finalUrl = url
                )
            }
            CanvasCookieUtils.parse(session.ssoCookies)
        } else {
            null
        }

        return cookieMutex.withLock {
            val events = Collections.synchronizedList(mutableListOf<WebViewEvent>())
            fun log(kind: String, detail: String) {
                events.add(WebViewEvent(offsetMs(), kind, detail.take(500)))
            }

            var webView: WebView? = null
            var redirectedToSso = false
            var lastUrl: String? = url
            var lastMainFrameHttpCode: Int? = null
            var interceptedCount = 0
            val firstPageFinished = CompletableDeferred<Unit>()

            try {
                withContext(Dispatchers.Main) {
                    val context = hostContainer.context
                    val density = context.resources.displayMetrics.density
                    val widthPx = (360 * density).toInt().coerceAtLeast(360)
                    val heightPx = (640 * density).toInt().coerceAtLeast(640)

                    val wv = WebView(context)
                    webView = wv
                    hostContainer.removeAllViews()
                    hostContainer.addView(wv, FrameLayout.LayoutParams(widthPx, heightPx))

                    wv.settings.javaScriptEnabled = true
                    wv.settings.domStorageEnabled = true
                    wv.settings.cacheMode = if (isCleanMode) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_NO_CACHE
                    wv.settings.useWideViewPort = true
                    wv.settings.loadWithOverviewMode = true
                    wv.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    wv.settings.userAgentString = if (strategy == SignStrategy.WEBVIEW_WECHAT) {
                        SignInClient.MOBILE_WECHAT_UA
                    } else {
                        SignInClient.MOBILE_CHROME_UA
                    }
                    if (isCleanMode) {
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(wv.settings, emptySet())
                            log("xRequestedWith", "stripped (allowList=[])")
                        } else {
                            log("xRequestedWith", "unsupported on this WebView")
                        }
                    }
                    log("UA", wv.settings.userAgentString)

                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
                            super.onPageStarted(view, pageUrl, favicon)
                            lastUrl = pageUrl
                            val isSsoHost = pageUrl?.contains("iam.tongji.edu.cn", ignoreCase = true) == true
                            val isSsoForm = pageUrl?.contains("/idp/authcenter/ActionAuthChain", ignoreCase = true) == true
                            if ((!allowSsoBounce && isSsoHost) || (allowSsoBounce && isSsoForm)) {
                                redirectedToSso = true
                            }
                            log("onPageStarted", pageUrl.orEmpty())
                        }

                        override fun onPageFinished(view: WebView?, pageUrl: String?) {
                            super.onPageFinished(view, pageUrl)
                            lastUrl = pageUrl
                            val isSsoHost = pageUrl?.contains("iam.tongji.edu.cn", ignoreCase = true) == true
                            val isSsoForm = pageUrl?.contains("/idp/authcenter/ActionAuthChain", ignoreCase = true) == true
                            if ((!allowSsoBounce && isSsoHost) || (allowSsoBounce && isSsoForm)) {
                                redirectedToSso = true
                            }
                            log("onPageFinished", pageUrl.orEmpty())
                            if (!firstPageFinished.isCompleted) {
                                if (!allowSsoBounce) {
                                    firstPageFinished.complete(Unit)
                                } else {
                                    val isCanvasTarget = pageUrl?.startsWith("https://${SignInClient.CANVAS_HOST}/", ignoreCase = true) == true &&
                                        !pageUrl.contains("/lms-auth-tongji/", ignoreCase = true)
                                    if (isCanvasTarget || isSsoForm) {
                                        firstPageFinished.complete(Unit)
                                    }
                                }
                            }
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val reqUrl = request?.url?.toString().orEmpty()
                            lastUrl = reqUrl
                            log("shouldOverrideUrlLoading", "main=${request?.isForMainFrame} url=$reqUrl")
                            if (reqUrl.contains("iam.tongji.edu.cn", ignoreCase = true)) {
                                val postCanvas = try {
                                    CookieManager.getInstance().getCookie("https://${SignInClient.CANVAS_HOST}").orEmpty()
                                } catch (_: Exception) {
                                    ""
                                }
                                log("postRedirectCanvasCookie", CanvasCookieUtils.maskCookieHeaderForLog(postCanvas))
                                if (!allowSsoBounce) {
                                    redirectedToSso = true
                                    lastMainFrameHttpCode = 302
                                    if (!firstPageFinished.isCompleted) {
                                        firstPageFinished.complete(Unit)
                                    }
                                    return true
                                }
                                if (reqUrl.contains("/idp/authcenter/ActionAuthChain", ignoreCase = true)) {
                                    redirectedToSso = true
                                    lastMainFrameHttpCode = 302
                                    if (!firstPageFinished.isCompleted) {
                                        firstPageFinished.complete(Unit)
                                    }
                                    return true
                                }
                                log("ssoBounce", "following $reqUrl")
                                return false
                            }
                            return !(reqUrl.startsWith("http://") || reqUrl.startsWith("https://"))
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            if (request != null && interceptedCount < 60) {
                                interceptedCount++
                                log(
                                    "request",
                                    "${request.method} main=${request.isForMainFrame} url=${request.url} headers=${sanitizeHeaders(request.requestHeaders)}"
                                )
                            }
                            return null
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?
                        ) {
                            super.onReceivedHttpError(view, request, errorResponse)
                            val code = errorResponse?.statusCode
                            if (request?.isForMainFrame == true && code != null) {
                                lastMainFrameHttpCode = code
                            }
                            log(
                                "httpError",
                                "main=${request?.isForMainFrame} status=$code reason=${errorResponse?.reasonPhrase} url=${request?.url}"
                            )
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            super.onReceivedError(view, request, error)
                            log(
                                "error",
                                "main=${request?.isForMainFrame} code=${error?.errorCode} desc=${error?.description} url=${request?.url}"
                            )
                            if (request?.isForMainFrame == true && !firstPageFinished.isCompleted) {
                                firstPageFinished.complete(Unit)
                            }
                        }
                    }

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                            if (consoleMessage != null) {
                                log(
                                    "console",
                                    "${consoleMessage.messageLevel()} ${consoleMessage.sourceId()}:${consoleMessage.lineNumber()} ${consoleMessage.message()}"
                                )
                            }
                            return true
                        }

                        override fun onJsAlert(
                            view: WebView?,
                            alertUrl: String?,
                            message: String?,
                            result: JsResult?
                        ): Boolean {
                            log("jsAlert", message.orEmpty())
                            result?.confirm()
                            return true
                        }

                        override fun onJsConfirm(
                            view: WebView?,
                            confirmUrl: String?,
                            message: String?,
                            result: JsResult?
                        ): Boolean {
                            log("jsConfirm", message.orEmpty())
                            result?.cancel()
                            return true
                        }

                        override fun onGeolocationPermissionsShowPrompt(
                            origin: String?,
                            callback: GeolocationPermissions.Callback?
                        ) {
                            log("geolocationPrompt", "origin=$origin (denied cleanly)")
                            callback?.invoke(origin, false, false)
                        }
                    }

                    val preLoadInfo = injectCookiesCleanly(wv, parsed, ssoCookies = parsedSso)
                    log("cookieInject", preLoadInfo)
                    wv.loadUrl(url)
                }

                val loaded = withTimeoutOrNull(12_000L) {
                    firstPageFinished.await()
                    true
                } ?: false
                if (!loaded) {
                    log("timeout", "onPageFinished timed out after 12000ms")
                }

                if (redirectedToSso) {
                    return@withLock StrategyAttemptTrace(
                        strategy = strategy,
                        startedOffsetMs = startedOffsetMs,
                        elapsedMs = offsetMs(),
                        status = SignStatus.CREDENTIAL_EXPIRED,
                        message = if (allowSsoBounce) {
                            "SSO 静默回跳失败，需重新登录"
                        } else {
                            "WebView 跳转至 SSO 登录页(已快速中止)"
                        },
                        httpCode = 302,
                        finalUrl = lastUrl,
                        webViewEvents = events.toList()
                    )
                }

                // Poll DOM every 250ms up to 2.5s so SPA / XHR pages finish rendering.
                var lastSnapshot: JSONObject? = null
                var finalStatus = SignStatus.FAILED
                var finalMessage = if (loaded) "未识别的签到结果" else "WebView 加载超时"
                var finalCourse: String? = null
                var settledOnce = false

                val pollDeadline = System.nanoTime() + 2_500_000_000L
                val activeWv = webView
                while (activeWv != null) {
                    val snap = evaluateDomSnapshot(activeWv)
                    if (snap != null) {
                        lastSnapshot = snap
                        val href = snap.optString("href")
                        if (href.isNotEmpty()) lastUrl = href
                        val isSsoHost = href.contains("iam.tongji.edu.cn", ignoreCase = true)
                        val isSsoForm = href.contains("/idp/authcenter/ActionAuthChain", ignoreCase = true)
                        if ((!allowSsoBounce && isSsoHost) || (allowSsoBounce && isSsoForm)) {
                            redirectedToSso = true
                        }
                        val text = snap.optString("text")
                        val classified = SignInClient.classifyVisibleText(text, lastMainFrameHttpCode)
                        finalStatus = classified.status
                        finalMessage = classified.message
                        finalCourse = classified.courseName

                        if (redirectedToSso) {
                            finalStatus = SignStatus.CREDENTIAL_EXPIRED
                            finalMessage = if (allowSsoBounce) {
                                "SSO 静默回跳失败，需重新登录"
                            } else {
                                "WebView 跳转至 SSO 登录页(已快速中止)"
                            }
                            break
                        }
                        if (classified.status == SignStatus.SUCCESS ||
                            classified.status == SignStatus.ALREADY_SIGNED ||
                            classified.status == SignStatus.NOT_ENROLLED ||
                            classified.status == SignStatus.CREDENTIAL_EXPIRED
                        ) {
                            break
                        }
                        val isSsrUnknownError = classified.status == SignStatus.FAILED &&
                            snap.optString("readyState") == "complete" &&
                            snap.optInt("scriptCount") <= 1 &&
                            text.contains("未知错误")
                        if (classified.status == SignStatus.QR_EXPIRED || isSsrUnknownError) {
                            if (settledOnce) break
                            settledOnce = true
                            delay(250L)
                            continue
                        }
                    }
                    if (System.nanoTime() >= pollDeadline) break
                    delay(250L)
                }

                if (allowSsoBounce) {
                    val postBounceCanvas = withContext(Dispatchers.Main) {
                        try {
                            CookieManager.getInstance().getCookie("https://${SignInClient.CANVAS_HOST}").orEmpty()
                        } catch (_: Exception) {
                            ""
                        }
                    }
                    log("postBounceCanvasCookie", CanvasCookieUtils.maskCookieHeaderForLog(postBounceCanvas))
                }

                val html = lastSnapshot?.optString("html")?.takeIf { it.isNotBlank() }
                if (lastSnapshot != null) {
                    val jsCookie = lastSnapshot.optString("cookies")
                    log(
                        "domSnapshot",
                        "href=${lastSnapshot.optString("href")} title=${lastSnapshot.optString("title")} " +
                            "readyState=${lastSnapshot.optString("readyState")} " +
                            "docCookie=${CanvasCookieUtils.maskCookieHeaderForLog(jsCookie)} " +
                            "buttons=${lastSnapshot.optJSONArray("buttons")} " +
                            "forms=${lastSnapshot.optJSONArray("forms")}"
                    )
                    val resArr = lastSnapshot.optJSONArray("resources")
                    if (resArr != null && resArr.length() > 0) {
                        log("resources", resArr.toString().take(480))
                    }
                }

                if (finalStatus == SignStatus.FAILED && redirectedToSso) {
                    finalStatus = SignStatus.CREDENTIAL_EXPIRED
                    finalMessage = if (allowSsoBounce) {
                        "SSO 静默回跳失败，需重新登录"
                    } else {
                        "WebView 跳转至 SSO 登录页(已快速中止)"
                    }
                }

                val analysis = html?.let { SignInClient.analyzeHtmlResponse(it, lastMainFrameHttpCode) }
                val htmlSha = html?.let { CanvasCookieUtils.sha256Hex(it) }

                StrategyAttemptTrace(
                    strategy = strategy,
                    startedOffsetMs = startedOffsetMs,
                    elapsedMs = offsetMs(),
                    status = finalStatus,
                    message = finalMessage,
                    courseName = finalCourse,
                    httpCode = lastMainFrameHttpCode ?: if (loaded) 200 else null,
                    finalUrl = lastUrl,
                    webViewEvents = events.toList(),
                    htmlAnalysis = analysis,
                    rawHtml = html,
                    htmlSha256 = htmlSha
                )
            } catch (e: Exception) {
                log("exception", "${e.javaClass.simpleName}: ${e.message}")
                StrategyAttemptTrace(
                    strategy = strategy,
                    startedOffsetMs = startedOffsetMs,
                    elapsedMs = offsetMs(),
                    status = SignStatus.FAILED,
                    message = "WebView 执行异常：${e.javaClass.simpleName}",
                    finalUrl = lastUrl,
                    error = "${e.javaClass.simpleName}: ${e.message}",
                    webViewEvents = events.toList()
                )
            } finally {
                withContext(Dispatchers.Main) {
                    try {
                        val cm = CookieManager.getInstance()
                        removeAllCookiesAwait(cm)
                        cm.flush()
                    } catch (_: Exception) {
                    }
                    try {
                        webView?.stopLoading()
                        hostContainer.removeAllViews()
                        webView?.destroy()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    suspend fun captureLiveSnapshot(
        webView: WebView,
        events: List<WebViewEvent>,
        lastHttpCode: Int?,
        runStartedNano: Long
    ): StrategyAttemptTrace {
        val startedNano = System.nanoTime()
        val startedOffsetMs = ((startedNano - runStartedNano) / 1_000_000L).coerceAtLeast(0L)
        val snap = evaluateDomSnapshot(webView)
        val elapsedMs = ((System.nanoTime() - startedNano) / 1_000_000L).coerceAtLeast(0L)
        val html = snap?.optString("html")?.takeIf { it.isNotBlank() }
        val text = snap?.optString("text").orEmpty()
        val href = snap?.optString("href").orEmpty()
        val classified = if (href.contains("iam.tongji.edu.cn", ignoreCase = true)) {
            com.mln.tongji_canvas.data.ClassifiedText(SignStatus.CREDENTIAL_EXPIRED, "当前位于 SSO 登录页")
        } else {
            SignInClient.classifyVisibleText(text, lastHttpCode)
        }
        val extraEvents = events.toMutableList()
        if (snap != null) {
            extraEvents += WebViewEvent(
                offsetMs = startedOffsetMs,
                kind = "manualSnapshot",
                detail = "href=$href title=${snap.optString("title")} docCookie=${CanvasCookieUtils.maskCookieHeaderForLog(snap.optString("cookies"))} buttons=${snap.optJSONArray("buttons")} forms=${snap.optJSONArray("forms")}"
            )
            val resArr = snap.optJSONArray("resources")
            if (resArr != null && resArr.length() > 0) {
                extraEvents += WebViewEvent(startedOffsetMs, "resources", resArr.toString().take(480))
            }
        }
        return StrategyAttemptTrace(
            strategy = SignStrategy.MANUAL_WEBVIEW,
            startedOffsetMs = startedOffsetMs,
            elapsedMs = elapsedMs,
            status = classified.status,
            message = "手动抓拍：${classified.message}",
            courseName = classified.courseName,
            httpCode = lastHttpCode,
            finalUrl = href.ifEmpty { null },
            webViewEvents = extraEvents,
            htmlAnalysis = html?.let { SignInClient.analyzeHtmlResponse(it, lastHttpCode) },
            rawHtml = html,
            htmlSha256 = html?.let { CanvasCookieUtils.sha256Hex(it) }
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InteractiveAccountWebViewDialog(
    session: UserSession,
    targetUrl: String,
    runStartedNano: Long,
    onDismiss: () -> Unit,
    onCaptureSnapshot: (StrategyAttemptTrace) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var isWeChatUa by remember { mutableStateOf(false) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var currentUrl by remember { mutableStateOf(targetUrl) }
    var isLoading by remember { mutableStateOf(true) }
    var lastHttpCode by remember { mutableStateOf<Int?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    val events = remember { mutableStateListOf<WebViewEvent>() }
    val openedNano = remember { System.nanoTime() }

    fun record(kind: String, detail: String) {
        val offset = ((System.nanoTime() - openedNano) / 1_000_000L).coerceAtLeast(0L)
        if (events.size < 120) {
            events.add(WebViewEvent(offset, kind, detail.take(400)))
        }
    }

    LaunchedEffect(webViewRef, isWeChatUa, reloadTick) {
        val wv = webViewRef ?: return@LaunchedEffect
        isLoading = true
        val parsed = CanvasCookieUtils.parse(session.accessToken)
        wv.settings.userAgentString = if (isWeChatUa) {
            SignInClient.MOBILE_WECHAT_UA
        } else {
            SignInClient.MOBILE_CHROME_UA
        }
        if (SignInClient.isAllowedCanvasHost(targetUrl)) {
            val info = WebViewSignRunner.injectCookiesCleanly(wv, parsed)
            record("cookieInject", "ua=${if (isWeChatUa) "wechat" else "chrome"} $info")
            wv.loadUrl(targetUrl)
        } else {
            record("blocked", "Refused non-Canvas URL: $targetUrl")
            isLoading = false
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            try {
                webViewRef?.stopLoading()
                webViewRef?.destroy()
            } catch (_: Exception) {
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.96f)
                .fillMaxHeight(0.90f),
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 6.dp
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "实时WebView · ${session.displayName}",
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            currentUrl,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    FilterChip(
                        selected = isWeChatUa,
                        onClick = { isWeChatUa = !isWeChatUa },
                        label = { Text(if (isWeChatUa) "微信UA" else "Chrome") }
                    )
                    IconButton(onClick = { reloadTick++ }) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "重新加载")
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Outlined.Close, contentDescription = "关闭")
                    }
                }
                if (isLoading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView(
                        factory = { ctx ->
                            WebView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.cacheMode = WebSettings.LOAD_DEFAULT
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                                    WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())
                                    record("xRequestedWith", "stripped (allowList=[])")
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        isLoading = true
                                        if (url != null) currentUrl = url
                                        record("onPageStarted", url.orEmpty())
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        isLoading = false
                                        if (url != null) currentUrl = url
                                        record("onPageFinished", url.orEmpty())
                                    }

                                    override fun onReceivedHttpError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        errorResponse: WebResourceResponse?
                                    ) {
                                        if (request?.isForMainFrame == true) {
                                            lastHttpCode = errorResponse?.statusCode
                                        }
                                        record(
                                            "httpError",
                                            "main=${request?.isForMainFrame} status=${errorResponse?.statusCode} url=${request?.url}"
                                        )
                                    }

                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): Boolean {
                                        val reqUrl = request?.url?.toString().orEmpty()
                                        record("nav", "main=${request?.isForMainFrame} url=$reqUrl")
                                        return !(reqUrl.startsWith("http://") || reqUrl.startsWith("https://"))
                                    }
                                }
                                webChromeClient = object : WebChromeClient() {
                                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                                        if (consoleMessage != null) {
                                            record("console", "${consoleMessage.messageLevel()} ${consoleMessage.message()}")
                                        }
                                        return true
                                    }

                                    override fun onGeolocationPermissionsShowPrompt(
                                        origin: String?,
                                        callback: GeolocationPermissions.Callback?
                                    ) {
                                        record("geolocationPrompt", "origin=$origin (denied)")
                                        callback?.invoke(origin, false, false)
                                    }
                                }
                                webViewRef = this
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "可手动点击按钮/验证后再抓拍",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = {
                            val wv = webViewRef ?: return@Button
                            scope.launch {
                                val trace = WebViewSignRunner.captureLiveSnapshot(
                                    wv,
                                    events.toList(),
                                    lastHttpCode,
                                    runStartedNano
                                )
                                onCaptureSnapshot(trace)
                                Toast.makeText(context, "已抓拍当前页到调试报告", Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.height(38.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp)
                    ) {
                        Icon(
                            Icons.Outlined.CameraAlt,
                            contentDescription = null,
                            modifier = Modifier.padding(end = 6.dp).size(16.dp)
                        )
                        Text("抓拍当前页")
                    }
                }
            }
        }
    }
}
