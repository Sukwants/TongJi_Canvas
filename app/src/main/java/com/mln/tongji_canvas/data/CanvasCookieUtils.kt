package com.mln.tongji_canvas.data

import java.security.MessageDigest

data class ParsedCanvasCookies(
    val rawInput: String,
    val allCookies: List<Pair<String, String>>,
    val sessionCookieValue: String?
) {
    val hasExtraCookies: Boolean
        get() = allCookies.any { it.first != CanvasCookieUtils.SESSION_COOKIE_NAME }

    val cookieHeaderSessionOnly: String?
        get() = sessionCookieValue?.let { "${CanvasCookieUtils.SESSION_COOKIE_NAME}=$it" }

    val cookieHeaderAll: String
        get() = allCookies.joinToString("; ") { "${it.first}=${it.second}" }

    fun describeMasked(): String {
        if (allCookies.isEmpty()) return "cookies=0 (empty)"
        val names = allCookies.joinToString(", ") { it.first }
        val details = allCookies.joinToString("; ") { (name, value) ->
            "$name=${CanvasCookieUtils.maskCookieValue(value)}"
        }
        return "count=${allCookies.size}, hasExtra=$hasExtraCookies, names=[$names], masked=[$details]"
    }
}

object CanvasCookieUtils {
    const val SESSION_COOKIE_NAME = "_canvas_middle_session"

    private val piiNameRegex = Regex("""(签到人员\s*[:：]\s*)([^\s<&"'，,;；]+)""")
    private val piiIdRegex = Regex("""(学号\s*/\s*工号\s*[:：]\s*)([0-9A-Za-z]{4,20})""")
    private val styleBlockRegex = Regex("""<style\b[^>]*>[\s\S]*?</style>""", RegexOption.IGNORE_CASE)
    private val base64ImageRegex = Regex("""data:image/[^;)"'\s]+;base64,[A-Za-z0-9+/=]{64,}""", RegexOption.IGNORE_CASE)

    fun parse(rawInput: String?): ParsedCanvasCookies {
        val original = rawInput.orEmpty()
        var cleaned = original.trim()
        if (cleaned.startsWith("Cookie:", ignoreCase = true)) {
            cleaned = cleaned.substring(7).trim()
        }
        if (cleaned.isEmpty()) {
            return ParsedCanvasCookies(original, emptyList(), null)
        }
        if ('=' !in cleaned && ';' !in cleaned) {
            return ParsedCanvasCookies(
                rawInput = original,
                allCookies = listOf(SESSION_COOKIE_NAME to cleaned),
                sessionCookieValue = cleaned
            )
        }

        val cookies = LinkedHashMap<String, String>()
        cleaned.split(';').forEach { segment ->
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) return@forEach
            val eqIndex = trimmed.indexOf('=')
            if (eqIndex <= 0) return@forEach
            val name = trimmed.substring(0, eqIndex).trim()
            val value = trimmed.substring(eqIndex + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) {
                cookies[name] = value
            }
        }
        val list = cookies.entries.map { it.key to it.value }
        return ParsedCanvasCookies(
            rawInput = original,
            allCookies = list,
            sessionCookieValue = cookies[SESSION_COOKIE_NAME]
        )
    }

    fun maskCookieValue(value: String): String {
        val head = if (value.length <= 10) "***" else value.take(3)
        val tail = if (value.length <= 10) "***" else value.takeLast(3)
        val sha8 = sha256Short(value).take(8)
        return "<len=${value.length}, head=$head, tail=$tail, sha8=$sha8, " +
            "pct=${'%' in value}, plus=${'+' in value}, eq=${'=' in value}, " +
            "rails=${"--" in value}, ws=${value.any(Char::isWhitespace)}>"
    }

    fun maskSetCookieHeader(rawHeader: String): String {
        val parts = rawHeader.split(';')
        if (parts.isEmpty()) return ""
        val first = parts[0].trim()
        val eqIndex = first.indexOf('=')
        val maskedPair = if (eqIndex > 0) {
            val name = first.substring(0, eqIndex).trim()
            val value = first.substring(eqIndex + 1).trim()
            "$name=${maskCookieValue(value)}"
        } else {
            first
        }
        val attrs = parts.drop(1).map { it.trim() }.filter { it.isNotEmpty() }
        return if (attrs.isEmpty()) maskedPair else "$maskedPair; ${attrs.joinToString("; ")}"
    }

    fun maskCookieHeaderForLog(rawHeader: String): String {
        val parsed = parse(rawHeader)
        if (parsed.allCookies.isEmpty()) return "<empty>"
        return parsed.allCookies.joinToString("; ") { (name, value) ->
            "$name=${maskCookieValue(value)}"
        }
    }

    fun maskPiiInHtml(html: String): String {
        return html
            .replace(piiNameRegex) { "${it.groupValues[1]}[REDACTED]" }
            .replace(piiIdRegex) { "${it.groupValues[1]}[REDACTED]" }
    }

    fun compactHtmlForDiagnostics(html: String): String {
        return html
            .replace(styleBlockRegex) { "<!-- <style> stripped (${it.value.length} chars) -->" }
            .replace(base64ImageRegex, "data:image/...;base64,[STRIPPED]")
    }

    fun sha256Short(text: String): String = sha256Hex(text).take(12)

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val chars = CharArray(digest.size * 2)
        val hex = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    fun mergeCookieHeaders(vararg rawCookieHeaders: String?): String {
        val merged = LinkedHashMap<String, String>()
        rawCookieHeaders.forEach { raw ->
            val parsed = parse(raw)
            parsed.allCookies.forEach { (name, value) ->
                if (value.isNotEmpty()) {
                    merged[name] = value
                }
            }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }
}
