package com.mln.tongji_canvas.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class VerifiedAccount(val name: String, val studentId: String) {
    val displayName: String get() = "$name($studentId)"
}

data class VerifyProbeTrace(
    val attempt: Int,
    val url: String,
    val httpCode: Int?,
    val contentType: String?,
    val location: String?,
    val xRequestId: String?,
    val xRuntime: String?,
    val elapsedMs: Long,
    val setCookiesMasked: List<String>,
    val bodyLength: Int,
    val bodySnippet: String,
    val error: String? = null
)

data class VerificationResult(
    val account: VerifiedAccount?,
    val hasSessionCookie: Boolean,
    val cookieSummaryMasked: String,
    val redirectedToSso: Boolean,
    val probes: List<VerifyProbeTrace>,
    val rawBodiesByAttempt: Map<Int, String>
) {
    val hasNon200Probe: Boolean get() = probes.any { it.httpCode != 200 }

    fun summaryLine(): String {
        if (probes.isEmpty()) {
            return if (hasSessionCookie) "未发起探测" else "未检测到 _canvas_middle_session"
        }
        return probes.joinToString(" | ") { p ->
            val typeTag = when {
                p.error != null -> "err"
                p.contentType?.contains("json", ignoreCase = true) == true -> "json"
                p.contentType?.contains("html", ignoreCase = true) == true -> "html"
                else -> p.contentType?.substringBefore(';')?.take(12) ?: "-"
            }
            val statusPart = p.httpCode?.toString() ?: (p.error ?: "ERR")
            "Probe#${p.attempt}:$statusPart($typeTag)"
        }
    }

    fun toMarkdownReport(
        contextHeader: String = "",
        webViewEvents: List<String> = emptyList(),
        webViewFinalUrl: String? = null,
        webViewBodySnippet: String? = null
    ): String = buildString {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }
        appendLine("# BatchTJ 登录与凭据验证诊断报告")
        appendLine()
        appendLine("- time: `${fmt.format(Date())}`")
        if (contextHeader.isNotBlank()) appendLine("- context: `$contextHeader`")
        appendLine("- verified: `${account != null}`")
        appendLine("- hasSessionCookie: `$hasSessionCookie`")
        appendLine("- redirectedToSso: `$redirectedToSso`")
        appendLine("- summary: `${summaryLine()}`")
        appendLine("- cookieSummary: `$cookieSummaryMasked`")
        if (!webViewFinalUrl.isNullOrBlank()) {
            appendLine("- webViewFinalUrl: `$webViewFinalUrl`")
        }
        appendLine()

        if (!webViewBodySnippet.isNullOrBlank()) {
            appendLine("## WebView 页面文本摘要")
            val safe = CanvasCookieUtils.maskPiiInHtml(webViewBodySnippet).take(1000)
            appendLine("```text")
            appendLine(safe)
            appendLine("```")
            appendLine()
        }

        if (webViewEvents.isNotEmpty()) {
            appendLine("## WebView 导航与错误日志 (${webViewEvents.size})")
            webViewEvents.take(120).forEach { ev ->
                appendLine("- ${CanvasCookieUtils.maskPiiInHtml(ev)}")
            }
            if (webViewEvents.size > 120) {
                appendLine("- ... (${webViewEvents.size - 120} more events truncated)")
            }
            appendLine()
        }

        appendLine("## HTTP 验证探测明细 (${probes.size})")
        probes.forEach { p ->
            appendLine("### Probe #${p.attempt}: `${p.url}`")
            appendLine(
                "- http: `${p.httpCode ?: "-"}` · contentType: `${p.contentType ?: "-"}` · " +
                    "elapsedMs: `${p.elapsedMs}` · bodyLen: `${p.bodyLength}`"
            )
            appendLine("- xRequestId: `${p.xRequestId ?: "-"}` · xRuntime: `${p.xRuntime ?: "-"}`")
            p.location?.let { appendLine("- location: `$it`") }
            p.error?.let { appendLine("- error: `$it`") }
            if (p.setCookiesMasked.isNotEmpty()) {
                appendLine("- setCookie (${p.setCookiesMasked.size}):")
                p.setCookiesMasked.forEach { sc -> appendLine("  - `$sc`") }
            }
            val safeSnippet = CanvasCookieUtils.maskPiiInHtml(p.bodySnippet).replace("`", "'")
            appendLine("- bodySnippet: `$safeSnippet`")
            appendLine()
        }

        val uniqueBodies = LinkedHashMap<String, Triple<Int, Int, String>>()
        rawBodiesByAttempt.forEach { (attempt, body) ->
            if (body.isNotEmpty()) {
                val sanitizedCompact = CanvasCookieUtils.maskPiiInHtml(CanvasCookieUtils.compactHtmlForDiagnostics(body))
                val compactSha = CanvasCookieUtils.sha256Short(sanitizedCompact)
                if (!uniqueBodies.containsKey(compactSha)) {
                    uniqueBodies[compactSha] = Triple(attempt, body.length, sanitizedCompact)
                }
            }
        }
        if (uniqueBodies.isNotEmpty()) {
            appendLine("## 唯一原始响应体 (已去除 <style>/base64 并按脱敏后内容去重)")
            val maxChars = 32 * 1024
            uniqueBodies.forEach { (compactSha, triple) ->
                val (attempt, rawLen, sanitizedCompact) = triple
                val truncated = sanitizedCompact.length > maxChars
                val content = if (truncated) {
                    sanitizedCompact.take(maxChars) + "\n<!-- TRUNCATED: compactLen=${sanitizedCompact.length}, rawLen=$rawLen -->"
                } else {
                    sanitizedCompact
                }
                appendLine("### Probe #$attempt · compactRef `$compactSha` (rawLen=$rawLen, compactLen=${sanitizedCompact.length}, truncated=$truncated)")
                appendLine("```")
                appendLine(content)
                appendLine("```")
                appendLine()
            }
        }
    }
}

object CredentialVerifier {
    const val DEFAULT_PROBE_URL =
        "https://canvas.tongji.edu.cn/lms/mobile/forscan?courseCode=117029&rollCallToken=00000000000000000000000000000000_NORMAL_00000000000000000000000000000000"
    private const val PROFILE_URL = "https://canvas.tongji.edu.cn/api/v1/users/self/profile"
    private const val MAX_FORSCAN_PROBES = 3

    private val namePattern = Regex("""签到人员\s*[:：]\s*([^\s<&"'，,;；]+)""")
    private val idPattern = Regex("""学号\s*/\s*工号\s*[:：]\s*([0-9A-Za-z]{4,20})""")
    private val scriptPattern = Regex("""<script\b[^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE)
    private val stylePattern = Regex("""<style\b[^>]*>[\s\S]*?</style>""", RegexOption.IGNORE_CASE)
    private val tagPattern = Regex("<[^>]+>")
    private val whitespacePattern = Regex("\\s+")

    fun extractFromText(text: String): VerifiedAccount? {
        val cleaned = text
            .replace(scriptPattern, " ")
            .replace(stylePattern, " ")
            .replace(tagPattern, " ")
            .replace("&nbsp;", " ")
            .replace("&#160;", " ")
            .replace("&amp;", "&")
            .replace(whitespacePattern, " ")
        val name = namePattern.find(cleaned)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
        val id = idPattern.find(cleaned)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
        return if (name != null && id != null) VerifiedAccount(name, id) else null
    }

    private fun extractJsonString(json: String, key: String): String? {
        val pattern = Regex(""""${Regex.escape(key)}"\s*:\s*"((?:\\.|[^"\\])*)"""")
        val raw = pattern.find(json)?.groupValues?.get(1) ?: return null
        return raw
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .replace("\\/", "/")
            .trim()
            .takeIf { it.isNotEmpty() }
    }

    private fun extractJsonScalarId(json: String, key: String): String? {
        extractJsonString(json, key)?.let { return it }
        val numPattern = Regex(""""${Regex.escape(key)}"\s*:\s*(\d+)""")
        return numPattern.find(json)?.groupValues?.get(1)
    }

    internal fun extractFromProfileJson(jsonText: String): VerifiedAccount? {
        if (jsonText.contains("\"errors\"")) return null
        val name = extractJsonString(jsonText, "name")
            ?: extractJsonString(jsonText, "short_name")
            ?: return null
        val id = extractJsonScalarId(jsonText, "sis_user_id")
            ?: extractJsonScalarId(jsonText, "login_id")
            ?: extractJsonScalarId(jsonText, "id")
            ?: return null
        return VerifiedAccount(name, id)
    }

    suspend fun verify(rawCookie: String): VerifiedAccount? = verifyDetailed(rawCookie).account

    suspend fun verifyDetailed(
        rawCookie: String,
        pageTextHint: String? = null
    ): VerificationResult = withContext(Dispatchers.IO) {
        val parsed = CanvasCookieUtils.parse(rawCookie)
        val hasSession = !parsed.sessionCookieValue.isNullOrBlank()
        val cookieSummary = parsed.describeMasked()
        if (parsed.allCookies.isEmpty()) {
            return@withContext VerificationResult(
                account = null,
                hasSessionCookie = false,
                cookieSummaryMasked = cookieSummary,
                redirectedToSso = false,
                probes = emptyList(),
                rawBodiesByAttempt = emptyMap()
            )
        }

        val pool = ConnectionPool(1, 5, TimeUnit.SECONDS)
        val client = OkHttpClient.Builder()
            .connectionPool(pool)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()

        val probes = mutableListOf<VerifyProbeTrace>()
        val rawBodies = LinkedHashMap<Int, String>()
        var account: VerifiedAccount? = null
        var redirectedToSso = false
        var ssoHits = 0
        var attemptNo = 0

        try {
            val cookieHeader = parsed.cookieHeaderAll
            for (i in 1..MAX_FORSCAN_PROBES) {
                attemptNo++
                val request = Request.Builder()
                    .url(DEFAULT_PROBE_URL)
                    .header("Cookie", cookieHeader)
                    .header("User-Agent", SignInClient.MOBILE_CHROME_UA)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .get()
                    .build()
                val started = System.nanoTime()
                try {
                    val stopLoop = client.newCall(request).execute().use { response ->
                        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
                        val body = response.body?.string().orEmpty()
                        val location = response.header("Location")
                        val contentType = response.header("Content-Type")
                        probes += VerifyProbeTrace(
                            attempt = attemptNo,
                            url = DEFAULT_PROBE_URL,
                            httpCode = response.code,
                            contentType = contentType,
                            location = location,
                            xRequestId = response.header("X-Request-Id"),
                            xRuntime = response.header("X-Runtime"),
                            elapsedMs = elapsedMs,
                            setCookiesMasked = response.headers("Set-Cookie").map { CanvasCookieUtils.maskSetCookieHeader(it) },
                            bodyLength = body.length,
                            bodySnippet = body.replace(whitespacePattern, " ").trim().take(240)
                        )
                        if (body.isNotEmpty()) rawBodies[attemptNo] = body

                        if (response.isSuccessful) {
                            val extracted = extractFromText(body)
                            if (extracted != null) {
                                account = extracted
                                return@use true
                            }
                        } else if (response.code in 300..399 && location?.contains("iam.tongji.edu.cn", ignoreCase = true) == true) {
                            redirectedToSso = true
                            ssoHits++
                            // Allow 1 extra probe in case the other round-robin node accepts the cookie.
                            if (ssoHits >= 2) return@use true
                        }
                        false
                    }
                    if (stopLoop) break
                } catch (e: IOException) {
                    val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
                    probes += VerifyProbeTrace(
                        attempt = attemptNo,
                        url = DEFAULT_PROBE_URL,
                        httpCode = null,
                        contentType = null,
                        location = null,
                        xRequestId = null,
                        xRuntime = null,
                        elapsedMs = elapsedMs,
                        setCookiesMasked = emptyList(),
                        bodyLength = 0,
                        bodySnippet = "",
                        error = "${e.javaClass.simpleName}: ${e.message}"
                    )
                }
                if (account != null) break
            }

            if (account == null && !pageTextHint.isNullOrBlank()) {
                account = extractFromText(pageTextHint)
            }

            if (account == null && !redirectedToSso) {
                attemptNo++
                val profileReq = Request.Builder()
                    .url(PROFILE_URL)
                    .header("Cookie", cookieHeader)
                    .header("User-Agent", SignInClient.MOBILE_CHROME_UA)
                    .header("Accept", "application/json")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .get()
                    .build()
                val started = System.nanoTime()
                try {
                    client.newCall(profileReq).execute().use { response ->
                        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
                        val body = response.body?.string().orEmpty()
                        probes += VerifyProbeTrace(
                            attempt = attemptNo,
                            url = PROFILE_URL,
                            httpCode = response.code,
                            contentType = response.header("Content-Type"),
                            location = response.header("Location"),
                            xRequestId = response.header("X-Request-Id"),
                            xRuntime = response.header("X-Runtime"),
                            elapsedMs = elapsedMs,
                            setCookiesMasked = response.headers("Set-Cookie").map { CanvasCookieUtils.maskSetCookieHeader(it) },
                            bodyLength = body.length,
                            bodySnippet = body.replace(whitespacePattern, " ").trim().take(240)
                        )
                        if (body.isNotEmpty()) rawBodies[attemptNo] = body
                        if (response.isSuccessful) {
                            account = extractFromProfileJson(body)
                        }
                    }
                } catch (e: IOException) {
                    val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
                    probes += VerifyProbeTrace(
                        attempt = attemptNo,
                        url = PROFILE_URL,
                        httpCode = null,
                        contentType = null,
                        location = null,
                        xRequestId = null,
                        xRuntime = null,
                        elapsedMs = elapsedMs,
                        setCookiesMasked = emptyList(),
                        bodyLength = 0,
                        bodySnippet = "",
                        error = "${e.javaClass.simpleName}: ${e.message}"
                    )
                }
            }

            VerificationResult(
                account = account,
                hasSessionCookie = hasSession,
                cookieSummaryMasked = cookieSummary,
                redirectedToSso = redirectedToSso,
                probes = probes,
                rawBodiesByAttempt = rawBodies
            )
        } finally {
            pool.evictAll()
        }
    }
}
