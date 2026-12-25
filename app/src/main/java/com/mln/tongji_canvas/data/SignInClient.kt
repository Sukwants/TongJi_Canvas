package com.mln.tongji_canvas.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.chromium.net.CronetEngine
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

enum class SignStatus { SUCCESS, ALREADY_SIGNED, NOT_ENROLLED, QR_EXPIRED, CREDENTIAL_EXPIRED, NETWORK_ERROR, FAILED }

data class SignResult(
    val status: SignStatus,
    val message: String,
    val httpCode: Int? = null,
    val elapsedMs: Long = 0,
    val courseName: String? = null,
    val html: String? = null
) {
    val signed: Boolean get() = status == SignStatus.SUCCESS || status == SignStatus.ALREADY_SIGNED
    val retryable: Boolean get() = status == SignStatus.FAILED || status == SignStatus.QR_EXPIRED || status == SignStatus.NETWORK_ERROR
}

object SignInClient {
    private val sessionCookie = Regex("(?:^|;)\\s*_canvas_middle_session=([^;\\s]+)")
    private val failure = Regex("签到失败\\s*[:：]\\s*([^\\s<]+)")

    @Volatile
    private var engine: CronetEngine? = null

    private fun getOrCreateEngine(context: Context): CronetEngine? {
        engine?.let { return it }
        return synchronized(this) {
            engine?.let { return it }
            try {
                CronetEngine.Builder(context.applicationContext)
                    .enableHttp2(true)
                    .enableQuic(true)
                    .enableBrotli(true)
                    .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISABLED, 0)
                    .setUserAgent("Mozilla/5.0 (Linux; Android 13; SM-G998B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/155.0.0.0 Mobile Safari/537.36")
                    .build()
                    .also { engine = it }
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun validTarget(url: String): Boolean {
        val target = url.toHttpUrlOrNull() ?: return false
        return target.scheme == "https" && target.host == "canvas.tongji.edu.cn" &&
            (target.encodedPath == "/lms/mobile/forscan" || target.encodedPath == "/lms/mobile/forscan/") &&
            !target.queryParameter("courseCode").isNullOrBlank() &&
            !target.queryParameter("rollCallToken").isNullOrBlank()
    }

    suspend fun sign(context: Context, session: UserSession, url: String): SignResult = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        fun result(status: SignStatus, message: String, code: Int? = null, course: String? = null) =
            SignResult(status, message, code, (System.nanoTime() - started) / 1_000_000, course)
        if (!validTarget(url)) return@withContext result(SignStatus.FAILED, "签到二维码无效")
        val raw = session.accessToken?.removePrefix("Cookie:")?.trim().orEmpty()
        val cookie = sessionCookie.find(raw)?.groupValues?.get(1)
            ?: raw.takeIf { it.isNotBlank() && '=' !in it && ';' !in it }
            ?: return@withContext result(SignStatus.CREDENTIAL_EXPIRED, "账号缺少 Canvas 登录凭据")
        val cronetEngine = getOrCreateEngine(context)
            ?: return@withContext result(SignStatus.NETWORK_ERROR, "Cronet 引擎不可用")
        var connection: HttpURLConnection? = null
        try {
            connection = (cronetEngine.openConnection(URL(url)) as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 12_000
                readTimeout = 12_000
                // Do not set Accept-Encoding manually so Cronet negotiates br/gzip and auto-decompresses.
                setRequestProperty("Cookie", "_canvas_middle_session=$cookie")
                setRequestProperty(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8"
                )
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                setRequestProperty("Upgrade-Insecure-Requests", "1")
                setRequestProperty("Sec-Fetch-Site", "none")
                setRequestProperty("Sec-Fetch-Mode", "navigate")
                setRequestProperty("Sec-Fetch-User", "?1")
                setRequestProperty("Sec-Fetch-Dest", "document")
                setRequestProperty(
                    "Sec-CH-UA",
                    "\"Not)A;Brand\";v=\"8\", \"Chromium\";v=\"155\", \"Google Chrome\";v=\"155\""
                )
                setRequestProperty("Sec-CH-UA-Mobile", "?1")
                setRequestProperty("Sec-CH-UA-Platform", "\"Android\"")
            }
            val code = connection.responseCode
            if (code in 300..399 || code == 401 || code == 403) {
                return@withContext result(SignStatus.CREDENTIAL_EXPIRED, "登录已失效，请重新导入账号", code)
            }
            if (code !in 200..299) {
                return@withContext result(SignStatus.FAILED, "HTTP $code", code)
            }
            val html = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val text = html
                .replace(Regex("<[^>]+>"), " ")
                .replace("&nbsp;", " ")
            val course = Regex("签到课程\\s*[:：]\\s*([^\\s]+)")
                .find(text)?.groupValues?.get(1)?.takeIf { it != "无" }
            when {
                listOf("已签过", "已签到过", "已经签到", "重复签到").any(text::contains) ->
                    result(SignStatus.ALREADY_SIGNED, "已签到过", code, course)
                listOf("二维码已过期", "二维码已失效", "二维码过期", "二维码失效").any(text::contains) ->
                    result(SignStatus.QR_EXPIRED, "二维码已过期，请重新扫码", code, course)
                text.contains("签到超时") ->
                    result(SignStatus.FAILED, "签到超时", code, course)
                text.contains("未加入此课程") ->
                    result(SignStatus.NOT_ENROLLED, "未加入此课程", code, course)
                text.contains("未知错误") ->
                    result(SignStatus.FAILED, "未知错误", code, course)
                text.contains("签到失败") ->
                    result(SignStatus.FAILED, failure.find(text)?.groupValues?.get(1) ?: "签到失败", code, course)
                text.contains("签到成功") -> result(SignStatus.SUCCESS, "签到成功", code, course)
                listOf("统一身份认证", "iam.tongji.edu.cn", "请输入用户名", "扫码登录").any(text::contains) ->
                    result(SignStatus.CREDENTIAL_EXPIRED, "登录已失效，请重新导入账号", code, course)
                else -> result(SignStatus.FAILED, "未识别的签到结果", code, course)
            }.copy(html = html)
        } catch (e: IOException) {
            result(SignStatus.NETWORK_ERROR, "网络请求失败，请重新扫码重试")
        } finally {
            connection?.disconnect()
        }
    }
}
