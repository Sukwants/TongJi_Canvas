package com.mln.tongji_canvas.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID

data class ScannedTarget(
    val rawUrl: String,
    val scannedAtMs: Long,
    val source: String
)

data class QueryParamForensic(
    val name: String,
    val rawValue: String,
    val decodedValue: String,
    val length: Int,
    val hasPlus: Boolean,
    val hasPercent: Boolean,
    val hasSlash: Boolean,
    val hasEquals: Boolean,
    val hasUnderscore: Boolean,
    val hasWhitespace: Boolean
)

data class UrlForensics(
    val rawUrl: String,
    val scheme: String?,
    val host: String?,
    val port: Int?,
    val encodedPath: String?,
    val encodedQuery: String?,
    val fragment: String?,
    val params: List<QueryParamForensic>,
    val legacyDoubleDecodedUrl: String,
    val wouldDoubleDecodeMutate: Boolean
) {
    fun toMarkdown(): String = buildString {
        appendLine("- rawUrl: `$rawUrl`")
        appendLine("- scheme/host/port: `${scheme ?: "-"}://${host ?: "-"}:${port ?: "-"}`")
        appendLine("- encodedPath: `${encodedPath ?: "-"}`")
        appendLine("- encodedQuery: `${encodedQuery ?: "-"}`")
        appendLine("- fragment: `${fragment ?: "-"}`")
        appendLine("- wouldDoubleDecodeMutate (H1): **$wouldDoubleDecodeMutate**")
        if (wouldDoubleDecodeMutate) {
            appendLine("- legacyDoubleDecodedUrl: `$legacyDoubleDecodedUrl`")
        }
        if (params.isEmpty()) {
            appendLine("- queryParams: (none)")
        } else {
            appendLine("- queryParams:")
            params.forEach { p ->
                val flags = buildList {
                    if (p.hasPlus) add("+")
                    if (p.hasPercent) add("%")
                    if (p.hasSlash) add("/")
                    if (p.hasEquals) add("=")
                    if (p.hasUnderscore) add("_")
                    if (p.hasWhitespace) add("WS")
                }.joinToString(",").ifEmpty { "none" }
                appendLine("  - `${p.name}` (len=${p.length}, flags=[$flags]): raw=`${p.rawValue}` | decoded=`${p.decodedValue}`")
            }
        }
    }
}

object ScanTargetBus {
    private const val MAX_ENTRIES = 20
    private val targets = LinkedHashMap<String, ScannedTarget>(MAX_ENTRIES, 0.75f, false)

    @Synchronized
    fun put(
        rawUrl: String,
        source: String = "scanner",
        scannedAtMs: Long = System.currentTimeMillis()
    ): String {
        val id = UUID.randomUUID().toString()
        targets[id] = ScannedTarget(rawUrl = rawUrl, scannedAtMs = scannedAtMs, source = source)
        while (targets.size > MAX_ENTRIES) {
            val eldestKey = targets.entries.iterator().next().key
            targets.remove(eldestKey)
        }
        return id
    }

    @Synchronized
    fun get(scanId: String): ScannedTarget? = targets[scanId]

    /**
     * Simulates the pre-fix MainActivity navigation bug:
     * URLEncoder.encode(rawUrl) -> Navigation single decode -> extra URLDecoder.decode().
     */
    fun computeLegacyDoubleDecodedUrl(rawUrl: String): String {
        return try {
            val navEncoded = URLEncoder.encode(rawUrl, "UTF-8")
            val navDecodedOnce = URLDecoder.decode(navEncoded, "UTF-8")
            URLDecoder.decode(navDecodedOnce, "UTF-8")
        } catch (e: IllegalArgumentException) {
            "<DECODE_ERROR: ${e.message}>"
        }
    }

    fun describeUrlForensics(rawUrl: String): UrlForensics {
        val httpUrl = rawUrl.toHttpUrlOrNull()
        val encodedQuery = httpUrl?.encodedQuery ?: rawUrl.substringAfter('?', "").substringBefore('#').takeIf { '?' in rawUrl }
        val fragment = httpUrl?.fragment ?: if ('#' in rawUrl) rawUrl.substringAfter('#') else null
        val params = if (encodedQuery.isNullOrEmpty()) {
            emptyList()
        } else {
            encodedQuery.split('&').filter { it.isNotEmpty() }.map { pair ->
                val parts = pair.split('=', limit = 2)
                val rawName = parts[0]
                val rawValue = if (parts.size > 1) parts[1] else ""
                val decodedValue = try {
                    URLDecoder.decode(rawValue, "UTF-8")
                } catch (e: IllegalArgumentException) {
                    "<DECODE_ERROR: ${e.message}>"
                }
                val decodedName = try {
                    URLDecoder.decode(rawName, "UTF-8")
                } catch (_: IllegalArgumentException) {
                    rawName
                }
                QueryParamForensic(
                    name = decodedName,
                    rawValue = rawValue,
                    decodedValue = decodedValue,
                    length = rawValue.length,
                    hasPlus = '+' in rawValue,
                    hasPercent = '%' in rawValue,
                    hasSlash = '/' in rawValue,
                    hasEquals = '=' in rawValue,
                    hasUnderscore = '_' in rawValue,
                    hasWhitespace = rawValue.any(Char::isWhitespace)
                )
            }
        }
        val legacyUrl = computeLegacyDoubleDecodedUrl(rawUrl)
        return UrlForensics(
            rawUrl = rawUrl,
            scheme = httpUrl?.scheme,
            host = httpUrl?.host,
            port = httpUrl?.port,
            encodedPath = httpUrl?.encodedPath,
            encodedQuery = encodedQuery,
            fragment = fragment,
            params = params,
            legacyDoubleDecodedUrl = legacyUrl,
            wouldDoubleDecodeMutate = legacyUrl != rawUrl
        )
    }
}
