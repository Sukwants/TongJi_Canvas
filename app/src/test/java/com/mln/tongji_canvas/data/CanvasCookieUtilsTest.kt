package com.mln.tongji_canvas.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasCookieUtilsTest {

    @Test
    fun parseBareSessionValue() {
        val raw = "abc123%2Bxyz%2F789--salt--hmac%3D%3D"
        val parsed = CanvasCookieUtils.parse(raw)
        assertEquals(1, parsed.allCookies.size)
        assertEquals(raw, parsed.sessionCookieValue)
        assertFalse(parsed.hasExtraCookies)
        assertEquals("_canvas_middle_session=$raw", parsed.cookieHeaderSessionOnly)
    }

    @Test
    fun parseCookiePrefixAndMultipleCookies() {
        val raw = "Cookie: _canvas_middle_session=SECRET_SESSION_VAL_99999; other_cookie=OTHER_SECRET_12345; foo=bar"
        val parsed = CanvasCookieUtils.parse(raw)
        assertEquals(3, parsed.allCookies.size)
        assertTrue(parsed.hasExtraCookies)
        assertEquals("SECRET_SESSION_VAL_99999", parsed.sessionCookieValue)
        assertEquals("_canvas_middle_session=SECRET_SESSION_VAL_99999", parsed.cookieHeaderSessionOnly)
        assertTrue(parsed.cookieHeaderAll.contains("other_cookie=OTHER_SECRET_12345"))
    }

    @Test
    fun parseEmptyOrWhitespaceReturnsEmpty() {
        val parsed = CanvasCookieUtils.parse("  Cookie:   ")
        assertTrue(parsed.allCookies.isEmpty())
        assertNull(parsed.sessionCookieValue)
    }

    @Test
    fun describeMaskedNeverLeaksRawCookieValue() {
        val secretSession = "TOP_SECRET_SESSION_TOKEN_ABCDEF1234567890--xyz--hmac=="
        val secretExtra = "ANOTHER_SECRET_VALUE_9876543210"
        val parsed = CanvasCookieUtils.parse("_canvas_middle_session=$secretSession; session_aux=$secretExtra")
        val masked = parsed.describeMasked()
        assertFalse(masked.contains(secretSession))
        assertFalse(masked.contains("SECRET_SESSION_TOKEN"))
        assertFalse(masked.contains(secretExtra))
        assertTrue(masked.contains("hasExtra=true"))
        assertTrue(masked.contains("plus=false"))
        assertTrue(masked.contains("eq=true"))
        assertTrue(masked.contains("rails=true"))
    }

    @Test
    fun maskSetCookieHeaderPreservesAttributesAndMasksValue() {
        val raw = "_canvas_middle_session=MY_REAL_SECRET_COOKIE_VALUE_12345; Path=/; HttpOnly; SameSite=Lax"
        val masked = CanvasCookieUtils.maskSetCookieHeader(raw)
        assertFalse(masked.contains("MY_REAL_SECRET_COOKIE_VALUE_12345"))
        assertTrue(masked.startsWith("_canvas_middle_session=<len="))
        assertTrue(masked.contains("Path=/"))
        assertTrue(masked.contains("HttpOnly"))
        assertTrue(masked.contains("SameSite=Lax"))
    }

    @Test
    fun maskPiiInHtmlRedactsNameAndStudentId() {
        val html = "<div>签到人员：张三</div><div>学号/工号：2351234</div><div>签到成功</div>"
        val redacted = CanvasCookieUtils.maskPiiInHtml(html)
        assertFalse(redacted.contains("张三"))
        assertFalse(redacted.contains("2351234"))
        assertTrue(redacted.contains("签到人员：[REDACTED]"))
        assertTrue(redacted.contains("学号/工号：[REDACTED]"))
        assertTrue(redacted.contains("签到成功"))
    }

    @Test
    fun mergeCookieHeadersPrefersLaterNonEmptyValue() {
        val merged = CanvasCookieUtils.mergeCookieHeaders(
            "_canvas_middle_session=old; a=1",
            "_canvas_middle_session=new; b=2"
        )
        val parsed = CanvasCookieUtils.parse(merged)
        assertEquals("new", parsed.sessionCookieValue)
        assertEquals(3, parsed.allCookies.size)
        assertEquals(listOf("_canvas_middle_session" to "new", "a" to "1", "b" to "2"), parsed.allCookies)
    }

    @Test
    fun compactHtmlForDiagnosticsStripsStyleAndBase64ButKeepsBodyAndScript() {
        val giantCss = "body{color:red;}".repeat(12_000)
        val giantPng = "data:image/png;base64," + "A".repeat(200)
        val html = """
            <html>
              <head>
                <title>点名签到</title>
                <style type="text/css">$giantCss</style>
                <link rel="icon" href="$giantPng">
              </head>
              <body>
                <div class="msg">二维码已过期</div>
                <script>var xhr = new XMLHttpRequest(); xhr.open('POST', '/api/sign');</script>
              </body>
            </html>
        """.trimIndent()
        val compact = CanvasCookieUtils.compactHtmlForDiagnostics(html)
        assertFalse(compact.contains("body{color:red;}"))
        assertFalse(compact.contains("A".repeat(100)))
        assertTrue(compact.contains("<!-- <style> stripped ("))
        assertTrue(compact.contains("data:image/...;base64,[STRIPPED]"))
        assertTrue(compact.contains("<title>点名签到</title>"))
        assertTrue(compact.contains("二维码已过期"))
        assertTrue(compact.contains("new XMLHttpRequest()"))
        assertTrue(compact.contains("xhr.open('POST', '/api/sign')"))
    }
}
