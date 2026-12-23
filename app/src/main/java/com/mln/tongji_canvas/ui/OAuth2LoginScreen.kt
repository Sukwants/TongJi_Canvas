package com.mln.tongji_canvas.ui

import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.PhoneIphone
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.mln.tongji_canvas.data.CanvasCookieUtils
import com.mln.tongji_canvas.data.CredentialVerifier
import com.mln.tongji_canvas.data.DebugLogStore
import com.mln.tongji_canvas.data.OAuth2Tokens
import com.mln.tongji_canvas.data.SessionRepository
import com.mln.tongji_canvas.data.VerificationResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

private data class LoginFailureInfo(
    val rawCookies: String,
    val ssoCookies: String? = null,
    val result: VerificationResult,
    val reportMarkdown: String
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OAuth2LoginScreen(
    repository: SessionRepository,
    @Suppress("UNUSED_PARAMETER") initialUrl: String,
    onSaved: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val debugStore = remember { DebugLogStore(context) }

    val currentUrl: MutableState<String> = remember { mutableStateOf("") }
    val webViewRef: MutableState<WebView?> = remember { mutableStateOf(null) }
    val isLoginDetected: MutableState<Boolean> = remember { mutableStateOf(false) }
    val hasVisitedSso: MutableState<Boolean> = remember { mutableStateOf(false) }
    val isExtracting: MutableState<Boolean> = remember { mutableStateOf(false) }
    val countdown: MutableState<Int> = remember { mutableStateOf(0) }
    val isMobileUA: MutableState<Boolean> = remember { mutableStateOf(true) }
    var preSso404Retries by remember { mutableIntStateOf(0) }
    var failureInfo by remember { mutableStateOf<LoginFailureInfo?>(null) }
    val loginEvents = remember { mutableStateListOf<String>() }
    val openedNano = remember { System.nanoTime() }

    // 使用 3 段式 rollCallToken，兼容 nginx 轮询的后端新旧双节点（避免新节点返回 404 {}）
    val loginUrl = CredentialVerifier.DEFAULT_PROBE_URL

    fun recordEvent(kind: String, detail: String) {
        val offsetMs = ((System.nanoTime() - openedNano) / 1_000_000L).coerceAtLeast(0L)
        if (loginEvents.size < 120) {
            loginEvents.add("[+${offsetMs}ms] $kind: ${detail.take(400)}")
        }
    }

    fun isSsoOrAuthUrl(url: String): Boolean {
        return url.contains("iam.tongji.edu.cn", ignoreCase = true) ||
            url.contains("oauth2", ignoreCase = true) ||
            url.contains("openid_connect", ignoreCase = true) ||
            url.contains("login", ignoreCase = true)
    }

    fun isCanvasPostLoginUrl(url: String): Boolean {
        return hasVisitedSso.value &&
            url.startsWith("https://canvas.tongji.edu.cn/") &&
            !isSsoOrAuthUrl(url)
    }

    fun getUserAgent(): String {
        return if (isMobileUA.value) {
            "Mozilla/5.0 (Linux; Android 13; SM-G998B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/139.0.0.0 Mobile Safari/537.36"
        } else {
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/139.0.0.0 Safari/537.36"
        }
    }

    fun getScreenSimulationJS(): String {
        return if (isMobileUA.value) {
            """
            (function() {
                var viewport = document.querySelector('meta[name="viewport"]');
                if (!viewport) {
                    viewport = document.createElement('meta');
                    viewport.name = 'viewport';
                    document.head.appendChild(viewport);
                }
                viewport.content = 'width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no';
                Object.defineProperty(screen, 'width', { value: 360, writable: false });
                Object.defineProperty(screen, 'height', { value: 640, writable: false });
                Object.defineProperty(screen, 'availWidth', { value: 360, writable: false });
                Object.defineProperty(screen, 'availHeight', { value: 640, writable: false });
                Object.defineProperty(window, 'innerWidth', { value: 360, writable: false });
                Object.defineProperty(window, 'innerHeight', { value: 640, writable: false });
                Object.defineProperty(window, 'outerWidth', { value: 360, writable: false });
                Object.defineProperty(window, 'outerHeight', { value: 640, writable: false });
                Object.defineProperty(document.documentElement, 'clientWidth', { value: 360, writable: false });
                Object.defineProperty(document.documentElement, 'clientHeight', { value: 640, writable: false });
                window.dispatchEvent(new Event('resize'));
            })();
            """
        } else {
            """
            (function() {
                var viewport = document.querySelector('meta[name="viewport"]');
                if (!viewport) {
                    viewport = document.createElement('meta');
                    viewport.name = 'viewport';
                    document.head.appendChild(viewport);
                }
                viewport.content = 'width=1920, initial-scale=1.0';
                Object.defineProperty(screen, 'width', { value: 1920, writable: false });
                Object.defineProperty(screen, 'height', { value: 1080, writable: false });
                Object.defineProperty(screen, 'availWidth', { value: 1920, writable: false });
                Object.defineProperty(screen, 'availHeight', { value: 1080, writable: false });
                Object.defineProperty(window, 'innerWidth', { value: 1920, writable: false });
                Object.defineProperty(window, 'innerHeight', { value: 1080, writable: false });
                Object.defineProperty(window, 'outerWidth', { value: 1920, writable: false });
                Object.defineProperty(window, 'outerHeight', { value: 1080, writable: false });
                Object.defineProperty(document.documentElement, 'clientWidth', { value: 1920, writable: false });
                Object.defineProperty(document.documentElement, 'clientHeight', { value: 1080, writable: false });
                var originalMatch = String.prototype.match;
                String.prototype.match = function(regex) {
                    if (this === navigator.userAgent.toLowerCase()) {
                        return null;
                    }
                    return originalMatch.call(this, regex);
                };
                window.dispatchEvent(new Event('resize'));
            })();
            """
        }
    }

    fun getDetectionOverrideJS(): String {
        return if (isMobileUA.value) {
            """
            (function() {
                var originalMatch = String.prototype.match;
                String.prototype.match = function(regex) {
                    if (this === navigator.userAgent.toLowerCase()) {
                        return ['android'];
                    }
                    return originalMatch.call(this, regex);
                };
            })();
            """
        } else {
            """
            (function() {
                var originalMatch = String.prototype.match;
                String.prototype.match = function(regex) {
                    if (this === navigator.userAgent.toLowerCase()) {
                        return null;
                    }
                    return originalMatch.call(this, regex);
                };
                Object.defineProperty(window, 'innerWidth', {
                    value: 1920,
                    writable: false,
                    configurable: false
                });
            })();
            """
        }
    }

    fun getEarlyOverrideJS(): String {
        return if (isMobileUA.value) {
            """
            (function() {
                var originalMatch = String.prototype.match;
                String.prototype.match = function(regex) {
                    if (this === navigator.userAgent.toLowerCase()) {
                        return ['android'];
                    }
                    return originalMatch.call(this, regex);
                };
                try {
                    Object.defineProperty(window, 'innerWidth', { value: 360, writable: false, configurable: false });
                    Object.defineProperty(window, 'innerHeight', { value: 640, writable: false, configurable: false });
                } catch(e) {}
                if (typeof AndroidOverride !== 'undefined') {
                    AndroidOverride.forceOverride();
                }
            })();
            """
        } else {
            """
            (function() {
                var originalMatch = String.prototype.match;
                String.prototype.match = function(regex) {
                    if (this === navigator.userAgent.toLowerCase()) {
                        return null;
                    }
                    return originalMatch.call(this, regex);
                };
                try {
                    Object.defineProperty(window, 'innerWidth', { value: 1920, writable: false, configurable: false });
                    Object.defineProperty(window, 'innerHeight', { value: 1080, writable: false, configurable: false });
                } catch(e) {}
                if (typeof AndroidOverride !== 'undefined') {
                    AndroidOverride.forceOverride();
                }
            })();
            """
        }
    }

    fun triggerExtraction(manual: Boolean = false) {
        val webView = webViewRef.value ?: return
        if (isExtracting.value) return
        isExtracting.value = true
        failureInfo = null
        scope.launch {
            try {
                val cookieManager = android.webkit.CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.flush()

                val rootCookies = cookieManager.getCookie("https://canvas.tongji.edu.cn")
                val forscanCookies = cookieManager.getCookie("https://canvas.tongji.edu.cn/lms/mobile/forscan")
                val lmsCookies = cookieManager.getCookie("https://canvas.tongji.edu.cn/lms")
                val canvasCookies = CanvasCookieUtils.mergeCookieHeaders(rootCookies, lmsCookies, forscanCookies)

                val iamRootCookies = cookieManager.getCookie("https://iam.tongji.edu.cn")
                val iamIdpCookies = cookieManager.getCookie("https://iam.tongji.edu.cn/idp")
                val iamCookies = CanvasCookieUtils.mergeCookieHeaders(iamRootCookies, iamIdpCookies).takeIf { it.isNotBlank() }

                val pageText = readWebViewText(webView)
                recordEvent(
                    if (manual) "manualExtract" else "autoExtract",
                    "url=${currentUrl.value} cookies=${CanvasCookieUtils.maskCookieHeaderForLog(canvasCookies)} " +
                        "ssoCookies=${CanvasCookieUtils.maskCookieHeaderForLog(iamCookies.orEmpty())} textLen=${pageText.length}"
                )

                val result = CredentialVerifier.verifyDetailed(canvasCookies, pageTextHint = pageText)
                val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val reportMarkdown = result.toMarkdownReport(
                    contextHeader = "OAuth2LoginScreen(manual=$manual, mobileUA=${isMobileUA.value}, hasVisitedSso=${hasVisitedSso.value})",
                    webViewEvents = loginEvents.toList(),
                    webViewFinalUrl = currentUrl.value,
                    webViewBodySnippet = pageText
                )

                if (result.account == null || result.hasNon200Probe) {
                    debugStore.save("login-$ts", reportMarkdown)
                }

                if (result.account != null) {
                    val tokens = OAuth2Tokens(
                        accessToken = canvasCookies,
                        refreshToken = null,
                        expiresIn = 3600L,
                        ssoCookies = iamCookies
                    )
                    repository.addOrUpdateSession(result.account.displayName, tokens, result.account.studentId)
                    onSaved()
                } else {
                    isLoginDetected.value = false
                    failureInfo = LoginFailureInfo(
                        rawCookies = canvasCookies,
                        ssoCookies = iamCookies,
                        result = result,
                        reportMarkdown = reportMarkdown
                    )
                }
            } catch (e: Exception) {
                recordEvent("extractError", "${e.javaClass.simpleName}: ${e.message}")
                Toast.makeText(context, "账号验证异常：${e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                isLoginDetected.value = false
            } finally {
                isExtracting.value = false
                countdown.value = 0
            }
        }
    }

    fun initializeWebView() {
        webViewRef.value?.let { webView ->
            failureInfo = null
            isLoginDetected.value = false
            hasVisitedSso.value = false
            isExtracting.value = false
            countdown.value = 0
            preSso404Retries = 0
            loginEvents.clear()

            webView.clearCache(true)
            webView.clearHistory()
            webView.clearFormData()
            webView.settings.userAgentString = getUserAgent()
            webView.settings.cacheMode = WebSettings.LOAD_NO_CACHE

            val cookieManager = android.webkit.CookieManager.getInstance()
            cookieManager.removeAllCookies { _ ->
                cookieManager.flush()
                recordEvent("initLoad", "ua=${if (isMobileUA.value) "mobile" else "desktop"} url=$loginUrl")
                webView.loadUrl(loginUrl)
            }
        }
    }

    fun delayedExtractCookies() {
        if (!isLoginDetected.value && !isExtracting.value) {
            isLoginDetected.value = true
            scope.launch {
                for (i in 2 downTo 1) {
                    countdown.value = i
                    delay(1000)
                }
                countdown.value = 0
                triggerExtraction(manual = false)
            }
        }
    }

    fun applyUserAgentMode(targetMobile: Boolean) {
        if (isMobileUA.value == targetMobile) return
        isMobileUA.value = targetMobile
        webViewRef.value?.let { webView ->
            webView.clearCache(true)
            webView.settings.userAgentString = getUserAgent()
            webView.settings.cacheMode = WebSettings.LOAD_NO_CACHE
            failureInfo = null
            isLoginDetected.value = false
            hasVisitedSso.value = false
            isExtracting.value = false
            countdown.value = 0
            preSso404Retries = 0

            val cookieManager = android.webkit.CookieManager.getInstance()
            cookieManager.removeAllCookies { _ ->
                cookieManager.flush()
                recordEvent("switchUA", "ua=${if (isMobileUA.value) "mobile" else "desktop"} url=$loginUrl")
                webView.loadUrl(loginUrl)
                webView.postDelayed({
                    webView.evaluateJavascript(getEarlyOverrideJS(), null)
                }, 50)
            }
        }
    }

    val statusMessage = when {
        isExtracting.value -> "正在提取并验证认证信息..."
        isLoginDetected.value && countdown.value > 0 -> "检测到登录返回，${countdown.value} 秒后自动提取认证信息。"
        hasVisitedSso.value -> "请在统一认证页面完成登录，返回后会自动提取 Cookies。"
        else -> "正在连接同济统一认证登录入口..."
    }

    Scaffold(
        topBar = {
            androidx.compose.material3.TopAppBar(
                title = {
                    Column {
                        Text("统一认证登录", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = currentUrl.value.ifEmpty { loginUrl },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("操作提示", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "1. 使用统一认证账号登录 Canvas，系统会自动捕获 Cookies。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "2. 若登录后停留在异常页或未自动跳转，可点击下方「手动提取 / 诊断」。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = isMobileUA.value,
                    onClick = { applyUserAgentMode(true) },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(topStart = 12.dp, bottomStart = 12.dp),
                    icon = { Icon(Icons.Outlined.PhoneIphone, contentDescription = null, modifier = Modifier.size(20.dp)) }
                ) {
                    Text("移动端", maxLines = 1, softWrap = false)
                }
                SegmentedButton(
                    selected = !isMobileUA.value,
                    onClick = { applyUserAgentMode(false) },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(topEnd = 12.dp, bottomEnd = 12.dp),
                    icon = { Icon(Icons.Outlined.Computer, contentDescription = null, modifier = Modifier.size(20.dp)) }
                ) {
                    Text("桌面端", maxLines = 1, softWrap = false)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AssistChip(
                    onClick = {},
                    enabled = false,
                    label = {
                        Text(
                            if (isLoginDetected.value || isExtracting.value) {
                                if (countdown.value > 0) "倒计时 ${countdown.value}s" else "正在验证"
                            } else if (hasVisitedSso.value) {
                                "等待认证完成"
                            } else {
                                "连接入口中"
                            },
                            maxLines = 1
                        )
                    },
                    leadingIcon = {
                        Icon(
                            if (isLoginDetected.value || isExtracting.value) Icons.Outlined.Verified else Icons.Outlined.Schedule,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                )
                AssistChip(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier.weight(1f),
                    label = {
                        Text(
                            text = if (currentUrl.value.isBlank()) "等待加载..." else "已加载",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    leadingIcon = { Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
                OutlinedButton(
                    onClick = { triggerExtraction(manual = true) },
                    enabled = !isExtracting.value,
                    modifier = Modifier.height(34.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                ) {
                    Icon(Icons.Outlined.BugReport, contentDescription = null, modifier = Modifier.size(15.dp))
                    Text("手动提取/诊断", modifier = Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .heightIn(min = 500.dp),
                shape = RoundedCornerShape(32.dp),
                tonalElevation = 4.dp
            ) {
                Box(Modifier.fillMaxSize()) {
                    AndroidView(
                        factory = { ctx ->
                            WebView(ctx).apply {
                                webViewRef.value = this
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                                settings.loadsImagesAutomatically = true
                                settings.javaScriptCanOpenWindowsAutomatically = true
                                settings.setSupportMultipleWindows(true)
                                settings.userAgentString = getUserAgent()
                                settings.cacheMode = WebSettings.LOAD_DEFAULT
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                addJavascriptInterface(object {
                                    @android.webkit.JavascriptInterface
                                    fun forceOverride() {}
                                }, "AndroidOverride")
                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                        super.onPageStarted(view, url, favicon)
                                        if (url != null) {
                                            currentUrl.value = url
                                            if (isSsoOrAuthUrl(url)) hasVisitedSso.value = true
                                            recordEvent("onPageStarted", url)
                                        }
                                        view?.let { webView ->
                                            val earlyOverrideJS = getEarlyOverrideJS()
                                            webView.evaluateJavascript(earlyOverrideJS, null)
                                            webView.postDelayed({
                                                webView.evaluateJavascript(earlyOverrideJS, null)
                                            }, 100)
                                        }
                                    }

                                    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                                        if (url == null) return false
                                        currentUrl.value = url
                                        if (isSsoOrAuthUrl(url)) hasVisitedSso.value = true
                                        recordEvent("navLegacy", url)
                                        if (isCanvasPostLoginUrl(url)) {
                                            delayedExtractCookies()
                                        }
                                        return !(url.startsWith("http://") || url.startsWith("https://"))
                                    }

                                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                        val u = request?.url?.toString() ?: return false
                                        if (request.isForMainFrame) {
                                            currentUrl.value = u
                                            if (isSsoOrAuthUrl(u)) hasVisitedSso.value = true
                                            recordEvent("nav", "main=true url=$u")
                                            if (isCanvasPostLoginUrl(u)) {
                                                delayedExtractCookies()
                                            }
                                        }
                                        return !(u.startsWith("http://") || u.startsWith("https://"))
                                    }

                                    override fun onReceivedHttpError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        errorResponse: WebResourceResponse?
                                    ) {
                                        super.onReceivedHttpError(view, request, errorResponse)
                                        val code = errorResponse?.statusCode
                                        val reqUrl = request?.url?.toString().orEmpty()
                                        if (request?.isForMainFrame == true) {
                                            recordEvent("httpError", "status=$code reason=${errorResponse?.reasonPhrase} url=$reqUrl")
                                            // 如果登录前命中返回 404 {} 的节点，自动重试登录入口
                                            if (code == 404 &&
                                                !hasVisitedSso.value &&
                                                reqUrl.contains("canvas.tongji.edu.cn/lms/mobile/forscan") &&
                                                preSso404Retries < 2
                                            ) {
                                                preSso404Retries++
                                                recordEvent("autoRetry404", "retry=$preSso404Retries")
                                                view?.postDelayed({ view.loadUrl(loginUrl) }, 300)
                                            }
                                        }
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?
                                    ) {
                                        super.onReceivedError(view, request, error)
                                        if (request?.isForMainFrame == true) {
                                            recordEvent("error", "code=${error?.errorCode} desc=${error?.description} url=${request.url}")
                                        }
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view, url)
                                        if (url != null) {
                                            currentUrl.value = url
                                            if (isSsoOrAuthUrl(url)) hasVisitedSso.value = true
                                            recordEvent("onPageFinished", url)
                                        }
                                        view?.let { webView ->
                                            val screenSimulationJS = getScreenSimulationJS()
                                            webView.evaluateJavascript(screenSimulationJS, null)
                                            val detectionOverrideJS = getDetectionOverrideJS()
                                            val earlyOverrideJS = getEarlyOverrideJS()
                                            webView.evaluateJavascript(detectionOverrideJS, null)
                                            webView.evaluateJavascript(earlyOverrideJS, null)
                                            webView.postDelayed({
                                                webView.evaluateJavascript(earlyOverrideJS, null)
                                                webView.evaluateJavascript(detectionOverrideJS, null)
                                            }, 500)
                                        }
                                        if (url != null && isCanvasPostLoginUrl(url)) {
                                            delayedExtractCookies()
                                        }
                                    }
                                }
                                initializeWebView()
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                    if (!isLoginDetected.value && !isExtracting.value) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                        )
                    }
                }
            }

            Text(
                text = statusMessage,
                style = MaterialTheme.typography.bodySmall,
                color = if (isLoginDetected.value || isExtracting.value) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    failureInfo?.let { info ->
        AlertDialog(
            onDismissRequest = { failureInfo = null },
            title = { Text("账号验证未通过") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (info.result.hasSessionCookie) {
                            "已捕获到 _canvas_middle_session，但姓名/学号校验接口未返回预期页面。"
                        } else {
                            "未检测到有效的 _canvas_middle_session Cookie。"
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "探测结果：${info.result.summaryLine()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "hasSessionCookie=${info.result.hasSessionCookie} · redirectedToSso=${info.result.redirectedToSso}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(info.reportMarkdown))
                            val kb = maxOf(1, info.reportMarkdown.toByteArray(Charsets.UTF_8).size / 1024)
                            Toast.makeText(context, "已复制登录诊断报告（${kb} KB，已脱敏）", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("复制登录诊断报告")
                    }
                    if (info.rawCookies.isNotBlank()) {
                        Button(
                            onClick = {
                                scope.launch {
                                    val fallbackName = "Canvas账号_${CanvasCookieUtils.sha256Short(info.rawCookies).take(4)}"
                                    val tokens = OAuth2Tokens(
                                        accessToken = info.rawCookies,
                                        refreshToken = null,
                                        expiresIn = 3600L,
                                        ssoCookies = info.ssoCookies
                                    )
                                    repository.addOrUpdateSession(fallbackName, tokens, null)
                                    failureInfo = null
                                    onSaved()
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("仍保存此账号（用于诊断）")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        failureInfo = null
                        triggerExtraction(manual = true)
                    }
                ) { Text("重试验证") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        failureInfo = null
                        initializeWebView()
                    }
                ) { Text("重新登录") }
            }
        )
    }
}

private suspend fun readWebViewText(webView: WebView): String {
    val raw = withTimeoutOrNull(2_000L) {
        suspendCancellableCoroutine<String?> { cont ->
            webView.evaluateJavascript(
                "(function(){ return (document.body && (document.body.innerText || document.body.textContent)) || ''; })();"
            ) { value ->
                if (cont.isActive) cont.resume(value)
            }
        }
    } ?: return ""
    return try {
        (JSONTokener(raw).nextValue() as? String).orEmpty().take(4000)
    } catch (_: Exception) {
        raw.take(4000)
    }
}

private fun extractCodeFromUrl(url: String): String? {
    return try {
        val query = url.substringAfter("?")
        val params = query.split("&").associate { param ->
            val (key, value) = param.split("=", limit = 2)
            key to URLDecoder.decode(value, "UTF-8")
        }
        params["code"]
    } catch (e: Exception) {
        null
    }
}

private suspend fun exchangeCodeForToken(
    code: String,
    clientId: String,
    clientSecret: String,
    redirectUri: String
): OAuth2Tokens? {
    return try {
        val httpClient = OkHttpClient()
        val formBody = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("client_id", clientId)
            .add("client_secret", clientSecret)
            .add("redirect_uri", redirectUri)
            .build()

        val request = Request.Builder()
            .url("https://iam.tongji.edu.cn/idp/oauth2/getToken")
            .post(formBody)
            .addHeader("Content-Type", "application/x-www-form-urlencoded")
            .build()

        val response = httpClient.newCall(request).execute()
        if (response.isSuccessful) {
            val responseBody = response.body?.string() ?: ""
            val json = JSONObject(responseBody)

            val accessToken = json.optString("access_token")
            val refreshToken = json.optString("refresh_token")
            val expiresIn = json.optLong("expires_in", 3600L)

            if (accessToken.isNotEmpty()) {
                OAuth2Tokens(
                    accessToken = accessToken,
                    refreshToken = if (refreshToken.isNotEmpty()) refreshToken else null,
                    expiresIn = expiresIn
                )
            } else {
                null
            }
        } else {
            null
        }
    } catch (e: Exception) {
        null
    }
}
