package com.mln.tongji_canvas.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialVerifierTest {

    @Test
    fun defaultProbeUrlUsesThreePartRollCallToken() {
        val url = CredentialVerifier.DEFAULT_PROBE_URL.toHttpUrlOrNull()
        assertNotNull(url)
        val token = url!!.queryParameter("rollCallToken")
        assertNotNull(token)
        assertEquals(3, token!!.split('_').size)
        assertEquals("NORMAL", token.split('_')[1])
    }

    @Test
    fun extractFromTextParsesValidHtmlAndIgnoresScriptsAndEmptyJson() {
        val html = """
            <html><body>
              <script>var x = "签到人员：假人 学号/工号：0000000";</script>
              <div>签到人员：张三</div>
              <div>学号/工号：2351234</div>
            </body></html>
        """.trimIndent()
        val account = CredentialVerifier.extractFromText(html)
        assertEquals(VerifiedAccount("张三", "2351234"), account)
        assertEquals("张三(2351234)", account?.displayName)

        assertNull(CredentialVerifier.extractFromText("{}"))
        assertNull(CredentialVerifier.extractFromText("<html><body>二维码已过期</body></html>"))
    }

    @Test
    fun extractFromProfileJsonParsesValidProfileAndRejectsErrors() {
        val ok = """{"id":12345,"name":"李四","sis_user_id":"2359876","login_id":"2359876"}"""
        assertEquals(VerifiedAccount("李四", "2359876"), CredentialVerifier.extractFromProfileJson(ok))

        val err = """{"status":"未经身份验证","errors":[{"message":"需要用户授权"}]}"""
        assertNull(CredentialVerifier.extractFromProfileJson(err))
    }

    @Test
    fun verificationReportRedactsCookiesAndPii() {
        val secretCookie = "SUPER_SECRET_SESSION_VALUE_1234567890"
        val body = "<div>签到人员：王五</div><div>学号/工号：2350001</div>"
        val result = VerificationResult(
            account = null,
            hasSessionCookie = true,
            cookieSummaryMasked = CanvasCookieUtils.parse("_canvas_middle_session=$secretCookie").describeMasked(),
            redirectedToSso = false,
            probes = listOf(
                VerifyProbeTrace(
                    attempt = 1,
                    url = CredentialVerifier.DEFAULT_PROBE_URL,
                    httpCode = 404,
                    contentType = "application/json; charset=utf-8",
                    location = null,
                    xRequestId = "req-1",
                    xRuntime = "0.002",
                    elapsedMs = 45,
                    setCookiesMasked = listOf(CanvasCookieUtils.maskSetCookieHeader("_canvas_middle_session=$secretCookie; Path=/; HttpOnly")),
                    bodyLength = 2,
                    bodySnippet = "{}"
                ),
                VerifyProbeTrace(
                    attempt = 2,
                    url = CredentialVerifier.DEFAULT_PROBE_URL,
                    httpCode = 200,
                    contentType = "text/html; charset=utf-8",
                    location = null,
                    xRequestId = "req-2",
                    xRuntime = "0.015",
                    elapsedMs = 80,
                    setCookiesMasked = emptyList(),
                    bodyLength = body.length,
                    bodySnippet = body
                )
            ),
            rawBodiesByAttempt = mapOf(1 to "{}", 2 to body)
        )
        assertEquals("Probe#1:404(json) | Probe#2:200(html)", result.summaryLine())
        val md = result.toMarkdownReport(
            contextHeader = "unit_test",
            webViewEvents = listOf("[+10ms] httpError: status=404"),
            webViewFinalUrl = CredentialVerifier.DEFAULT_PROBE_URL,
            webViewBodySnippet = "签到人员：王五 学号/工号：2350001"
        )
        assertFalse(md.contains(secretCookie))
        assertFalse(md.contains("王五"))
        assertFalse(md.contains("2350001"))
        assertTrue(md.contains("签到人员：[REDACTED]"))
        assertTrue(md.contains("学号/工号：[REDACTED]"))
    }
}
