package com.mln.tongji_canvas.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

enum class SignStrategy(
    val code: String,
    val label: String,
    val shortLabel: String,
    val isWebView: Boolean = false
) {
    LEGACY_OKHTTP_MINIMAL("A_LEGACY_OKHTTP", "A·原版OkHttp直发", "A", false),
    LEGACY_OKHTTP_RETRY("A2_LEGACY_RETRY", "A2·原版OkHttp重试(跨节点)", "A2", false),
    CHROME_HEADERS_SESSION_ONLY("B1_CHROME_SESSION", "B1·Chrome头+仅Session", "B1", false),
    CHROME_HEADERS_ALL_COOKIES("B2_CHROME_ALL_COOKIES", "B2·Chrome头+全Cookie", "B2", false),
    WECHAT_HEADERS_ALL_COOKIES("B3_WECHAT_UA", "B3·微信UA+全Cookie", "B3", false),
    CHROME_FULL_HEADERS("B4_CHROME_FULL", "B4·Chrome全头(CH+br)", "B4", false),
    WEBVIEW_CLEAN("C0_WEBVIEW_CLEAN", "C0·纯净WebView(无XRW)", "C0", true),
    WEBVIEW_CHROME("C1_WEBVIEW_CHROME", "C1·WebView(Chrome)", "C1", true),
    WEBVIEW_WECHAT("C2_WEBVIEW_WECHAT", "C2·WebView(微信UA)", "C2", true),
    WEBVIEW_CLEAN_WITH_SSO("C3_WEBVIEW_SSO", "C3·纯净WebView+SSO回跳", "C3", true),
    MANUAL_WEBVIEW("M_LIVE_WEBVIEW", "M·实时WebView", "M", true)
}

data class HttpHopTrace(
    val hopIndex: Int,
    val requestUrl: String,
    val method: String,
    val requestHeadersMasked: Map<String, String>,
    val protocol: String?,
    val statusCode: Int,
    val statusMessage: String,
    val elapsedMs: Long,
    val serverDate: String?,
    val clockSkewMs: Long?,
    val locationHeader: String?,
    val contentType: String?,
    val contentEncoding: String? = null,
    val serverHeader: String?,
    val xRequestId: String?,
    val xRuntime: String?,
    val cacheControl: String?,
    val setCookiesMasked: List<String>,
    val bodyLength: Int,
    val bodySha256: String?
)

data class WebViewEvent(
    val offsetMs: Long,
    val kind: String,
    val detail: String
)

data class HtmlAnalysis(
    val title: String?,
    val visibleTextSnippet: String,
    val scriptCount: Int,
    val formCount: Int,
    val buttonCount: Int,
    val inputCount: Int,
    val metaRefresh: String?,
    val keywordHits: List<String>,
    val legacyStatus: SignStatus,
    val legacyMessage: String,
    val cleanStatus: SignStatus,
    val cleanMessage: String,
    val legacyTextMismatch: Boolean
)

data class StrategyAttemptTrace(
    val strategy: SignStrategy,
    val startedOffsetMs: Long,
    val elapsedMs: Long,
    val status: SignStatus,
    val message: String,
    val courseName: String? = null,
    val httpCode: Int? = null,
    val finalUrl: String? = null,
    val error: String? = null,
    val hops: List<HttpHopTrace> = emptyList(),
    val webViewEvents: List<WebViewEvent> = emptyList(),
    val htmlAnalysis: HtmlAnalysis? = null,
    val rawHtml: String? = null,
    val htmlSha256: String? = null
) {
    val signed: Boolean get() = status == SignStatus.SUCCESS || status == SignStatus.ALREADY_SIGNED

    fun compactSummary(): String {
        val statusText = when (status) {
            SignStatus.SUCCESS -> "成功"
            SignStatus.ALREADY_SIGNED -> "已签"
            SignStatus.QR_EXPIRED -> "过期"
            SignStatus.CREDENTIAL_EXPIRED -> "登录失效"
            SignStatus.NOT_ENROLLED -> "未加课"
            SignStatus.NETWORK_ERROR -> "网络错"
            SignStatus.FAILED -> "失败"
        }
        return "${strategy.shortLabel}:$statusText(${elapsedMs}ms)"
    }
}

data class AccountDiagnosticTrace(
    val accountId: String,
    val displayName: String,
    val cookieSummaryMasked: String,
    val ssoCookieSummaryMasked: String? = null,
    val attempts: List<StrategyAttemptTrace>,
    val winningStrategy: SignStrategy?,
    val finalStatus: SignStatus,
    val finalMessage: String
)

data class SignRunDebugReport(
    val runId: String,
    val appVersionName: String,
    val appVersionCode: Int,
    val applicationId: String,
    val deviceInfo: String,
    val webViewVersion: String,
    val timeZone: String,
    val scannedAtMs: Long,
    val runStartedAtMs: Long,
    val scanSource: String,
    val urlForensics: UrlForensics,
    val accountTraces: List<AccountDiagnosticTrace>,
    val winningStrategy: SignStrategy?,
    val notes: List<String> = emptyList()
) {
    fun inferConclusion(): String {
        val findings = mutableListOf<String>()

        if (urlForensics.wouldDoubleDecodeMutate) {
            findings += "H1 命中风险：原始二维码含特殊字符（+/% 等），旧版 MainActivity 双重 URLDecoder 会篡改参数；本次已通过 ScanTargetBus 绕过双重解码"
        }

        val allAttempts = accountTraces.flatMap { it.attempts }

        // Check strategy rescue patterns on accounts that tried multiple strategies
        val multiAttemptAccounts = accountTraces.filter { it.attempts.size > 1 }
        fun isDecoyExpired(attempt: StrategyAttemptTrace?): Boolean =
            attempt?.rawHtml?.contains("重新扫码.") == true ||
                attempt?.htmlAnalysis?.visibleTextSnippet?.contains("重新扫码.") == true ||
                attempt?.message?.contains("含句点") == true
        fun isRealExpired(attempt: StrategyAttemptTrace?): Boolean =
            attempt != null && attempt.status == SignStatus.QR_EXPIRED && !isDecoyExpired(attempt)

        if (multiAttemptAccounts.any { trace ->
                val a1 = trace.attempts.firstOrNull { it.strategy == SignStrategy.LEGACY_OKHTTP_MINIMAL }
                val a2 = trace.attempts.firstOrNull { it.strategy == SignStrategy.LEGACY_OKHTTP_RETRY }
                val crossedExpiryBoundary = isDecoyExpired(a1) && isRealExpired(a2)
                a1 != null && a2 != null && !a1.signed && !crossedExpiryBoundary && (
                    a2.signed ||
                        a1.httpCode != a2.httpCode ||
                        a1.hops.firstOrNull()?.contentType != a2.hops.firstOrNull()?.contentType ||
                        a1.htmlSha256 != a2.htmlSha256
                    )
            }
        ) {
            findings += "后端双节点差异命中：完全相同的 A1 与 A2 请求返回不同状态/响应体（nginx 轮询后端版本不一致）"
        }

        if (accountTraces.any { trace ->
                trace.attempts.any { it.strategy == SignStrategy.CHROME_FULL_HEADERS && it.signed }
            }
        ) {
            findings += "B4 命中：补齐 Chrome Client Hints / Accept / br 请求头后 OkHttp 直接成功"
        }

        if (multiAttemptAccounts.any { trace ->
                val b4 = trace.attempts.firstOrNull { it.strategy == SignStrategy.CHROME_FULL_HEADERS }
                val a = trace.attempts.firstOrNull { it.strategy == SignStrategy.LEGACY_OKHTTP_MINIMAL }
                val b4GotSso302 = b4?.hops?.any {
                    it.statusCode in 300..399 && it.locationHeader?.contains("iam.tongji.edu.cn") == true
                } == true
                b4GotSso302 && isDecoyExpired(a)
            }
        ) {
            findings += "第一关实锤为 HTTP 请求头：原版 A 触发带句点伪装过期，补齐 B4 请求头后通过第一关并进入 302 → iam"
        }

        if (multiAttemptAccounts.any { trace ->
                trace.attempts.any { !it.strategy.isWebView && !it.signed } &&
                    trace.attempts.any { it.strategy == SignStrategy.WEBVIEW_CLEAN && it.signed }
            }
        ) {
            findings += "C0 命中：剥离 X-Requested-With 且关闭 LOAD_NO_CACHE 的纯净 WebView 直接成功"
        }

        if (multiAttemptAccounts.any { trace ->
                trace.attempts.any {
                    it.strategy == SignStrategy.WEBVIEW_CLEAN && it.status == SignStatus.CREDENTIAL_EXPIRED
                } && trace.attempts.any { it.strategy == SignStrategy.WEBVIEW_CLEAN_WITH_SSO && it.signed }
            }
        ) {
            findings += "C3 命中：携带 iam.tongji.edu.cn SSO 会话完成静默回跳后成功"
        }

        if (multiAttemptAccounts.any { trace ->
                trace.attempts.firstOrNull()?.strategy == SignStrategy.LEGACY_OKHTTP_MINIMAL &&
                    !trace.attempts.first().signed &&
                    trace.attempts.any { it.strategy == SignStrategy.CHROME_HEADERS_SESSION_ONLY && it.signed }
            }
        ) {
            findings += "H2 命中：原版 OkHttp 最小请求头失败，但补充移动端 Chrome 请求头 + 同源重定向后成功"
        }

        if (multiAttemptAccounts.any { trace ->
                trace.attempts.any { it.strategy == SignStrategy.CHROME_HEADERS_SESSION_ONLY && !it.signed } &&
                    trace.attempts.any { it.strategy == SignStrategy.CHROME_HEADERS_ALL_COOKIES && it.signed }
            }
        ) {
            findings += "H3 命中：仅携带 _canvas_middle_session 失败，携带账号内全部 Cookie 后成功"
        }

        if (multiAttemptAccounts.any { trace ->
                trace.attempts.any {
                    (it.strategy == SignStrategy.CHROME_HEADERS_SESSION_ONLY || it.strategy == SignStrategy.CHROME_HEADERS_ALL_COOKIES) &&
                        !it.signed
                } && trace.attempts.any { it.strategy == SignStrategy.WECHAT_HEADERS_ALL_COOKIES && it.signed }
            }
        ) {
            findings += "H2-WeChat 命中：Chrome UA 失败，切换微信 MicroMessenger UA 后成功"
        }

        if (multiAttemptAccounts.any { trace ->
                trace.attempts.any { !it.strategy.isWebView && !it.signed } &&
                    trace.attempts.any {
                        it.strategy.isWebView &&
                            it.strategy != SignStrategy.WEBVIEW_CLEAN &&
                            it.strategy != SignStrategy.WEBVIEW_CLEAN_WITH_SSO &&
                            it.signed
                    }
            }
        ) {
            findings += "H4 命中：纯 HTTP 直发全部失败，但执行 JS 的 WebView 策略成功（可能是前端 XHR/签名/跳转校验）"
        }

        if (allAttempts.any { it.htmlAnalysis?.legacyTextMismatch == true }) {
            findings += "H4-解析Bug 命中：去除 <script>/<style> 前后的 HTML 状态判定不一致，原版正则可能被脚本字面量误导"
        }

        val ssoHops = allAttempts.flatMap { it.hops }.filter {
            it.statusCode in 300..399 && (it.locationHeader?.contains("iam.tongji.edu.cn") == true)
        }
        if (ssoHops.isNotEmpty()) {
            findings += "SSO 重定向：${ssoHops.size} 次请求被 302 跳转至 iam.tongji.edu.cn（Cookie 已失效或缺失必要会话）"
        }

        val maxClockSkew = allAttempts.flatMap { it.hops }.mapNotNull { it.clockSkewMs }.maxByOrNull { abs(it) }
        if (maxClockSkew != null && abs(maxClockSkew) > 30_000L) {
            findings += "H5-时钟偏移：服务器与本机时间差约 ${maxClockSkew / 1000}s（可能影响动态二维码或超时判定）"
        }

        val alreadySignedCount = accountTraces.count { it.finalStatus == SignStatus.ALREADY_SIGNED }
        val expiredCount = accountTraces.count { it.finalStatus == SignStatus.QR_EXPIRED }
        val successCount = accountTraces.count { it.finalStatus == SignStatus.SUCCESS }

        if (successCount == 0 && expiredCount > 0 && alreadySignedCount > 0) {
            findings += "复现已签与过期并存特征：同时存在已签到(${alreadySignedCount})与二维码已过期(${expiredCount})，未找到可自动成功的策略"
        } else if (successCount == 0 && expiredCount > 0) {
            findings += "所有未签到账号在全部策略下均提示二维码已过期（可能是动态短效码已过期、服务端新校验或需在「实时WebView」中人工交互验证）"
        }

        val win = winningStrategy
        if (win != null && accountTraces.any { it.winningStrategy != null && it.winningStrategy != win && it.finalStatus == SignStatus.SUCCESS }) {
            findings += "H5-并发/差异：不同账号使用了不同成功策略（主策略 ${win.label}）"
        }

        if (findings.isEmpty()) {
            return if (successCount > 0 || alreadySignedCount > 0) {
                "签到完成：成功 $successCount · 已签 $alreadySignedCount · 失败 ${accountTraces.size - successCount - alreadySignedCount}（主策略：${winningStrategy?.label ?: "无"}）"
            } else {
                "未定位到单一自动修复策略，请查看下方各策略 HTTP/WebView 详情或打开「实时WebView」进一步排查。"
            }
        }
        return findings.joinToString("；")
    }

    fun toMarkdownReport(redactPii: Boolean = true): String = buildString {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).apply {
            this.timeZone = TimeZone.getTimeZone(this@SignRunDebugReport.timeZone)
        }
        appendLine("# BatchTJ 签到诊断报告")
        appendLine()
        appendLine("## 1. 基本信息")
        appendLine("- runId: `$runId`")
        appendLine("- app: `$applicationId` v`$appVersionName` (`$appVersionCode`)")
        appendLine("- device: `$deviceInfo`")
        appendLine("- webView: `$webViewVersion`")
        appendLine("- timeZone: `$timeZone`")
        appendLine("- scannedAt: `${dateFmt.format(Date(scannedAtMs))}` (`$scannedAtMs`)")
        appendLine("- runStartedAt: `${dateFmt.format(Date(runStartedAtMs))}` (`$runStartedAtMs`)")
        appendLine("- scanToStartDelayMs: `${runStartedAtMs - scannedAtMs}`")
        appendLine("- scanSource: `$scanSource`")
        appendLine("- redactPii: `$redactPii`")
        appendLine("- winningStrategy: `${winningStrategy?.code ?: "none"}`")
        appendLine()

        appendLine("## 2. 自动诊断结论")
        appendLine(inferConclusion())
        if (notes.isNotEmpty()) {
            appendLine()
            notes.forEach { appendLine("- note: $it") }
        }
        appendLine()

        appendLine("## 3. 原始二维码 URL 取证")
        append(urlForensics.toMarkdown())
        appendLine()

        appendLine("## 4. 账号与策略明细")
        val uniqueHtml = LinkedHashMap<String, Pair<Int, String>>()
        accountTraces.forEachIndexed { idx, trace ->
            val displayLabel = if (redactPii) "账号#${idx + 1}" else trace.displayName
            appendLine("### ${idx + 1}. $displayLabel — `${trace.finalStatus.name}` (${trace.finalMessage})")
            appendLine("- winningStrategy: `${trace.winningStrategy?.code ?: "none"}`")
            appendLine("- cookieSummary: `${trace.cookieSummaryMasked}`")
            trace.ssoCookieSummaryMasked?.let { appendLine("- ssoCookieSummary: `$it`") }
            if (trace.attempts.isEmpty()) {
                appendLine("- attempts: (none)")
            } else {
                trace.attempts.forEach { attempt ->
                    appendLine("#### 策略 `${attempt.strategy.code}` (${attempt.strategy.label})")
                    appendLine("- status: `${attempt.status.name}` · message: `${attempt.message}` · http: `${attempt.httpCode ?: "-"}` · course: `${attempt.courseName ?: "-"}`")
                    appendLine("- startedOffsetMs: `${attempt.startedOffsetMs}` · elapsedMs: `${attempt.elapsedMs}`")
                    attempt.finalUrl?.let { appendLine("- finalUrl: `$it`") }
                    attempt.error?.let { appendLine("- error: `$it`") }
                    attempt.htmlSha256?.let { sha ->
                        val raw = attempt.rawHtml
                        if (!raw.isNullOrEmpty()) {
                            val compact = CanvasCookieUtils.compactHtmlForDiagnostics(raw)
                            val sanitizedCompact = if (redactPii) CanvasCookieUtils.maskPiiInHtml(compact) else compact
                            val compactSha = CanvasCookieUtils.sha256Short(sanitizedCompact)
                            appendLine("- htmlSha256: `$sha` · compactRef: `$compactSha` (rawLen=${raw.length}, compactLen=${sanitizedCompact.length})")
                            if (!uniqueHtml.containsKey(compactSha)) {
                                uniqueHtml[compactSha] = raw.length to sanitizedCompact
                            }
                        } else {
                            appendLine("- htmlSha256: `$sha` (len=0)")
                        }
                    }
                    attempt.htmlAnalysis?.let { a ->
                        appendLine(
                            "- htmlAnalysis: title=`${a.title ?: "-"}`, scripts=${a.scriptCount}, forms=${a.formCount}, " +
                                "buttons=${a.buttonCount}, inputs=${a.inputCount}, metaRefresh=`${a.metaRefresh ?: "-"}`, " +
                                "keywords=${a.keywordHits}, legacy=`${a.legacyStatus.name}/${a.legacyMessage}`, " +
                                "clean=`${a.cleanStatus.name}/${a.cleanMessage}`, mismatch=`${a.legacyTextMismatch}`"
                        )
                        val snippet = if (redactPii) CanvasCookieUtils.maskPiiInHtml(a.visibleTextSnippet) else a.visibleTextSnippet
                        appendLine("- visibleTextSnippet: `${snippet.replace("`", "'")}`")
                    }
                    if (attempt.hops.isNotEmpty()) {
                        appendLine("- httpHops (${attempt.hops.size}):")
                        attempt.hops.forEach { hop ->
                            appendLine(
                                "  - hop#${hop.hopIndex}: `${hop.method} ${hop.requestUrl}` -> " +
                                    "`${hop.statusCode} ${hop.statusMessage}` (${hop.protocol ?: "-"}, ${hop.elapsedMs}ms, bodyLen=${hop.bodyLength}, sha=`${hop.bodySha256 ?: "-"}`)"
                            )
                            appendLine("    - reqHeaders: `${hop.requestHeadersMasked}`")
                            val encSuffix = hop.contentEncoding?.takeIf { it.isNotBlank() }?.let { ", contentEncoding=`$it`" }.orEmpty()
                            appendLine(
                                "    - respMeta: server=`${hop.serverHeader ?: "-"}`, date=`${hop.serverDate ?: "-"}`, " +
                                    "clockSkewMs=`${hop.clockSkewMs ?: "-"}`, contentType=`${hop.contentType ?: "-"}`$encSuffix, " +
                                    "cacheControl=`${hop.cacheControl ?: "-"}`, xRequestId=`${hop.xRequestId ?: "-"}`, xRuntime=`${hop.xRuntime ?: "-"}`"
                            )
                            hop.locationHeader?.let { appendLine("    - location: `$it`") }
                            if (hop.setCookiesMasked.isNotEmpty()) {
                                appendLine("    - setCookie (${hop.setCookiesMasked.size}):")
                                hop.setCookiesMasked.forEach { sc -> appendLine("      - `$sc`") }
                            }
                        }
                    }
                    if (attempt.webViewEvents.isNotEmpty()) {
                        appendLine("- webViewEvents (${attempt.webViewEvents.size}):")
                        attempt.webViewEvents.take(120).forEach { ev ->
                            val detail = if (redactPii) CanvasCookieUtils.maskPiiInHtml(ev.detail) else ev.detail
                            appendLine("  - [+${ev.offsetMs}ms] `${ev.kind}`: $detail")
                        }
                        if (attempt.webViewEvents.size > 120) {
                            appendLine("  - ... (${attempt.webViewEvents.size - 120} more events truncated)")
                        }
                    }
                    appendLine()
                }
            }
        }

        appendLine("## 唯一原始 HTML 响应体 (已去除 <style>/base64 并按脱敏后内容去重)")
        if (uniqueHtml.isEmpty()) {
            appendLine("(无 HTML 响应体)")
        } else {
            val maxBytes = 64 * 1024
            uniqueHtml.forEach { (compactSha, pair) ->
                val (rawLen, sanitizedCompact) = pair
                val truncated = sanitizedCompact.length > maxBytes
                val body = if (truncated) {
                    sanitizedCompact.take(maxBytes) + "\n<!-- TRUNCATED: compactLen=${sanitizedCompact.length}, rawLen=$rawLen -->"
                } else {
                    sanitizedCompact
                }
                appendLine("### compactRef `$compactSha` (rawLen=$rawLen, compactLen=${sanitizedCompact.length}, truncated=$truncated)")
                appendLine("```html")
                appendLine(body)
                appendLine("```")
                appendLine()
            }
        }
    }
}
