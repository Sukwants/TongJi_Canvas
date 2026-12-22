package com.mln.tongji_canvas.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignDiagnosticsTest {

    @Test
    fun legacyDoubleDecodeDetectsPlusAndPercentMutation() {
        val plusUrl = "https://canvas.tongji.edu.cn/lms/mobile/forscan?courseCode=117029&rollCallToken=abc+def%2Bghi"
        val forensicsPlus = ScanTargetBus.describeUrlForensics(plusUrl)
        assertTrue(forensicsPlus.wouldDoubleDecodeMutate)
        assertEquals(
            "https://canvas.tongji.edu.cn/lms/mobile/forscan?courseCode=117029&rollCallToken=abc def+ghi",
            forensicsPlus.legacyDoubleDecodedUrl
        )

        val plainHexUrl = "https://canvas.tongji.edu.cn/lms/mobile/forscan?courseCode=102714&rollCallToken=ad0a6abc31314af49c0c78bddb9283fd_NORMAL_a44eac988a1d67b830fab361b601b950"
        val forensicsPlain = ScanTargetBus.describeUrlForensics(plainHexUrl)
        assertFalse(forensicsPlain.wouldDoubleDecodeMutate)
        assertEquals(plainHexUrl, forensicsPlain.legacyDoubleDecodedUrl)
    }

    @Test
    fun scanTargetBusStoresAndRetrievesRawUrlIntact() {
        val raw = "https://canvas.tongji.edu.cn/lms/mobile/forscan?courseCode=117029&rollCallToken=a+b%2Bc=="
        val id = ScanTargetBus.put(raw, source = "unit_test", scannedAtMs = 123456L)
        val loaded = ScanTargetBus.get(id)
        assertEquals(raw, loaded?.rawUrl)
        assertEquals("unit_test", loaded?.source)
        assertEquals(123456L, loaded?.scannedAtMs)
    }

    @Test
    fun validTargetEnforcesCanvasHostOnly() {
        assertTrue(SignInClient.validTarget("https://canvas.tongji.edu.cn/lms/mobile/forscan?courseCode=1&rollCallToken=2"))
        assertTrue(SignInClient.validTarget("https://canvas.tongji.edu.cn/lms/mobile/new-endpoint?id=1"))
        assertFalse(SignInClient.validTarget("http://canvas.tongji.edu.cn/lms/mobile/forscan?courseCode=1&rollCallToken=2"))
        assertFalse(SignInClient.validTarget("https://iam.tongji.edu.cn/idp/oauth2/authorize"))
        assertFalse(SignInClient.validTarget("https://evil.example.com/lms/mobile/forscan?courseCode=1&rollCallToken=2"))
        assertFalse(SignInClient.validTarget("https://canvas.tongji.edu.cn:8443/lms/mobile/forscan?courseCode=1&rollCallToken=2"))
        assertFalse(SignInClient.validTarget("https://user:pass@canvas.tongji.edu.cn/lms/mobile/forscan"))
        assertTrue(SignInClient.isStrictCanvasScanUrl("https://canvas.tongji.edu.cn/lms/mobile/forscan/?courseCode=1&rollCallToken=2"))
        assertFalse(SignInClient.isStrictCanvasScanUrl("https://canvas.tongji.edu.cn/lms/mobile/other?courseCode=1"))
    }

    @Test
    fun analyzeHtmlResponseStripsScriptsAndFlagsMismatch() {
        val html = """
            <html>
              <head><title>课堂签到</title></head>
              <body>
                <script>var msg = "二维码已过期"; fetch("/api/check");</script>
                <div class="result">签到成功</div>
                <div>签到课程：高等数学</div>
                <div>签到人员：李四</div>
                <div>学号/工号：2359999</div>
              </body>
            </html>
        """.trimIndent()
        val analysis = SignInClient.analyzeHtmlResponse(html, 200)
        assertEquals(SignStatus.QR_EXPIRED, analysis.legacyStatus)
        assertEquals(SignStatus.SUCCESS, analysis.cleanStatus)
        assertTrue(analysis.legacyTextMismatch)
        assertEquals("课堂签到", analysis.title)
        assertEquals(1, analysis.scriptCount)
        assertTrue(analysis.keywordHits.contains("fetch("))
    }

    @Test
    fun markdownReportDeduplicatesIdenticalHtmlBySha256() {
        val sharedHtml = "<html><body><div>二维码已过期</div><div>签到人员：王五</div><div>学号/工号：2350001</div></body></html>"
        val sha = CanvasCookieUtils.sha256Hex(sharedHtml)
        val attempt1 = StrategyAttemptTrace(
            strategy = SignStrategy.LEGACY_OKHTTP_MINIMAL,
            startedOffsetMs = 0,
            elapsedMs = 100,
            status = SignStatus.QR_EXPIRED,
            message = "二维码已过期",
            httpCode = 200,
            rawHtml = sharedHtml,
            htmlSha256 = sha
        )
        val attempt2 = attempt1.copy(strategy = SignStrategy.CHROME_HEADERS_SESSION_ONLY, startedOffsetMs = 100)
        val report = SignRunDebugReport(
            runId = "test-run",
            appVersionName = "3.3.0-diag",
            appVersionCode = 20261026,
            applicationId = "com.mln.tongji_canvas.debug",
            deviceInfo = "TestDevice",
            webViewVersion = "139.0",
            timeZone = "Asia/Shanghai",
            scannedAtMs = 1000L,
            runStartedAtMs = 1100L,
            scanSource = "unit_test",
            urlForensics = ScanTargetBus.describeUrlForensics("https://canvas.tongji.edu.cn/lms/mobile/forscan?courseCode=1&rollCallToken=2"),
            accountTraces = listOf(
                AccountDiagnosticTrace(
                    accountId = "id1",
                    displayName = "王五(2350001)",
                    cookieSummaryMasked = CanvasCookieUtils.parse("SECRET_COOKIE_123456789").describeMasked(),
                    attempts = listOf(attempt1, attempt2),
                    winningStrategy = null,
                    finalStatus = SignStatus.QR_EXPIRED,
                    finalMessage = "二维码已过期"
                )
            ),
            winningStrategy = null
        )
        val md = report.toMarkdownReport(redactPii = true)
        val compactSha = CanvasCookieUtils.sha256Short(
            CanvasCookieUtils.maskPiiInHtml(CanvasCookieUtils.compactHtmlForDiagnostics(sharedHtml))
        )
        val occurrences = Regex("### compactRef `$compactSha`").findAll(md).count()
        assertEquals(1, occurrences)
        assertFalse(md.contains("SECRET_COOKIE_123456789"))
        assertFalse(md.contains("王五"))
        assertFalse(md.contains("2350001"))
        assertTrue(md.contains("签到人员：[REDACTED]"))
    }

    @Test
    fun markdownReportDeduplicatesAcrossAccountsAfterStyleStripAndRedaction() {
        val giantStyle = "<style type=\"text/css\">" + ".cls{background:url(data:image/png;base64," + "B".repeat(160_000) + ");}</style>"
        val script = "<script>var x = new XMLHttpRequest(); x.open('GET', '/lms/check');</script>"
        val htmlA = "<html><head><title>点名签到</title>$giantStyle</head><body><div>签到人员：张三</div><div>学号/工号：2351111</div>$script</body></html>"
        val htmlB = "<html><head><title>点名签到</title>$giantStyle</head><body><div>签到人员：李四</div><div>学号/工号：2352222</div>$script</body></html>"
        val report = SignRunDebugReport(
            runId = "dedup-compact",
            appVersionName = "3.3.0-diag",
            appVersionCode = 20261026,
            applicationId = "com.mln.tongji_canvas.debug",
            deviceInfo = "TestDevice",
            webViewVersion = "139.0",
            timeZone = "Asia/Shanghai",
            scannedAtMs = 1000L,
            runStartedAtMs = 1050L,
            scanSource = "unit_test",
            urlForensics = ScanTargetBus.describeUrlForensics(CredentialVerifier.DEFAULT_PROBE_URL),
            accountTraces = listOf(
                AccountDiagnosticTrace(
                    accountId = "a1",
                    displayName = "张三(2351111)",
                    cookieSummaryMasked = "<maskedA>",
                    attempts = listOf(
                        StrategyAttemptTrace(
                            strategy = SignStrategy.LEGACY_OKHTTP_MINIMAL,
                            startedOffsetMs = 0,
                            elapsedMs = 50,
                            status = SignStatus.FAILED,
                            message = "未知错误",
                            httpCode = 200,
                            rawHtml = htmlA,
                            htmlSha256 = CanvasCookieUtils.sha256Hex(htmlA)
                        )
                    ),
                    winningStrategy = null,
                    finalStatus = SignStatus.FAILED,
                    finalMessage = "未知错误"
                ),
                AccountDiagnosticTrace(
                    accountId = "a2",
                    displayName = "李四(2352222)",
                    cookieSummaryMasked = "<maskedB>",
                    attempts = listOf(
                        StrategyAttemptTrace(
                            strategy = SignStrategy.CHROME_HEADERS_SESSION_ONLY,
                            startedOffsetMs = 60,
                            elapsedMs = 50,
                            status = SignStatus.FAILED,
                            message = "未知错误",
                            httpCode = 200,
                            rawHtml = htmlB,
                            htmlSha256 = CanvasCookieUtils.sha256Hex(htmlB)
                        )
                    ),
                    winningStrategy = null,
                    finalStatus = SignStatus.FAILED,
                    finalMessage = "未知错误"
                )
            ),
            winningStrategy = null
        )
        val md = report.toMarkdownReport(redactPii = true)
        assertEquals(1, Regex("### compactRef `").findAll(md).count())
        assertTrue(md.contains("truncated=false"))
        assertTrue(md.contains("new XMLHttpRequest()"))
        assertTrue(md.contains("<!-- <style> stripped ("))
        assertFalse(md.contains("张三"))
        assertFalse(md.contains("李四"))
        assertFalse(md.contains("2351111"))
        assertFalse(md.contains("2352222"))
    }

    @Test
    fun inferConclusionDetectsRoundRobinNodeDivergence() {
        val a1 = StrategyAttemptTrace(
            strategy = SignStrategy.LEGACY_OKHTTP_MINIMAL,
            startedOffsetMs = 0,
            elapsedMs = 40,
            status = SignStatus.FAILED,
            message = "HTTP 404 JSON {}",
            httpCode = 404,
            rawHtml = "{}",
            htmlSha256 = CanvasCookieUtils.sha256Hex("{}")
        )
        val a2 = StrategyAttemptTrace(
            strategy = SignStrategy.LEGACY_OKHTTP_RETRY,
            startedOffsetMs = 45,
            elapsedMs = 80,
            status = SignStatus.SUCCESS,
            message = "签到成功",
            httpCode = 200,
            rawHtml = "<html><body>签到成功</body></html>",
            htmlSha256 = CanvasCookieUtils.sha256Hex("<html><body>签到成功</body></html>")
        )
        val report = SignRunDebugReport(
            runId = "node-div",
            appVersionName = "3.3.0-diag",
            appVersionCode = 20261026,
            applicationId = "com.mln.tongji_canvas.debug",
            deviceInfo = "TestDevice",
            webViewVersion = "139.0",
            timeZone = "Asia/Shanghai",
            scannedAtMs = 1000L,
            runStartedAtMs = 1050L,
            scanSource = "unit_test",
            urlForensics = ScanTargetBus.describeUrlForensics(CredentialVerifier.DEFAULT_PROBE_URL),
            accountTraces = listOf(
                AccountDiagnosticTrace(
                    accountId = "id1",
                    displayName = "测试",
                    cookieSummaryMasked = "<masked>",
                    attempts = listOf(a1, a2),
                    winningStrategy = SignStrategy.LEGACY_OKHTTP_RETRY,
                    finalStatus = SignStatus.SUCCESS,
                    finalMessage = "签到成功"
                )
            ),
            winningStrategy = SignStrategy.LEGACY_OKHTTP_RETRY
        )
        assertTrue(report.inferConclusion().contains("后端双节点差异命中"))
    }
}
