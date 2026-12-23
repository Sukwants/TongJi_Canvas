package com.mln.tongji_canvas.ui

import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.mln.tongji_canvas.BuildConfig
import com.mln.tongji_canvas.data.AccountDiagnosticTrace
import com.mln.tongji_canvas.data.CanvasCookieUtils
import com.mln.tongji_canvas.data.DebugLogStore
import com.mln.tongji_canvas.data.ScanTargetBus
import com.mln.tongji_canvas.data.SessionRepository
import com.mln.tongji_canvas.data.SignHistoryStore
import com.mln.tongji_canvas.data.SignInClient
import com.mln.tongji_canvas.data.SignResult
import com.mln.tongji_canvas.data.SignRunDebugReport
import com.mln.tongji_canvas.data.SignStatus
import com.mln.tongji_canvas.data.SignStrategy
import com.mln.tongji_canvas.data.StrategyAttemptTrace
import com.mln.tongji_canvas.data.UserSession
import com.mln.tongji_canvas.ui.theme.CanvasPalette
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

@Composable
fun BatchSignScreen(
    repository: SessionRepository,
    rawTargetUrl: String,
    scannedAtMs: Long = System.currentTimeMillis(),
    scanSource: String = "scanner",
    selectedUserIds: Set<String> = emptySet()
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val history = remember { SignHistoryStore(context) }
    val debugStore = remember { DebugLogStore(context) }
    val clipboard = LocalClipboardManager.current

    val results = remember { mutableStateMapOf<String, SignResult>() }
    val traceMap = remember { mutableStateMapOf<String, AccountDiagnosticTrace>() }

    var accounts by remember { mutableStateOf<List<UserSession>>(emptyList()) }
    var running by remember { mutableStateOf(false) }
    var scanningAgain by remember { mutableStateOf(false) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var requestUrl by remember(rawTargetUrl) { mutableStateOf(rawTargetUrl) }
    var activeStatusText by remember { mutableStateOf<String?>(null) }
    var currentReport by remember { mutableStateOf<SignRunDebugReport?>(null) }
    var currentRunStartedNano by remember { mutableStateOf(System.nanoTime()) }
    var savedRunId by remember { mutableStateOf<String?>(null) }
    var liveWebViewAccount by remember { mutableStateOf<UserSession?>(null) }

    val webViewHostRef = remember { mutableStateOf<FrameLayout?>(null) }

    val webViewVersion = remember {
        try {
            WebView.getCurrentWebViewPackage()?.let { "${it.packageName} ${it.versionName}" } ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }
    val deviceInfo = remember {
        "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
    }

    suspend fun awaitWebViewHost(): FrameLayout? {
        repeat(20) {
            val host = webViewHostRef.value
            if (host != null) return host
            delay(50L)
        }
        return null
    }

    fun buildStrategyOrder(
        hasExtraCookies: Boolean,
        hasSsoCookies: Boolean,
        allowWebView: Boolean
    ): List<SignStrategy> = buildList {
        add(SignStrategy.CHROME_FULL_HEADERS)
        if (allowWebView) {
            add(SignStrategy.WEBVIEW_CLEAN)
            if (hasSsoCookies) add(SignStrategy.WEBVIEW_CLEAN_WITH_SSO)
        }
        add(SignStrategy.LEGACY_OKHTTP_MINIMAL)
        if (hasExtraCookies) add(SignStrategy.CHROME_HEADERS_ALL_COOKIES)
        add(SignStrategy.LEGACY_OKHTTP_RETRY)
    }

    fun toSignResult(attempts: List<StrategyAttemptTrace>, win: SignStrategy?): SignResult {
        val chosen = attempts.firstOrNull { it.strategy == win }
            ?: attempts.lastOrNull()
        if (chosen == null) {
            return SignResult(SignStatus.FAILED, "未执行任何签到尝试")
        }
        return SignResult(
            status = chosen.status,
            message = chosen.message,
            httpCode = chosen.httpCode,
            elapsedMs = attempts.sumOf { it.elapsedMs },
            courseName = attempts.firstNotNullOfOrNull { it.courseName },
            html = chosen.rawHtml,
            strategy = chosen.strategy,
            attemptSummary = attempts.joinToString(" → ") { it.compactSummary() },
            finalUrl = chosen.finalUrl
        )
    }

    suspend fun executeSingleStrategy(
        account: UserSession,
        url: String,
        strategy: SignStrategy,
        runStartedNano: Long
    ): StrategyAttemptTrace {
        return if (strategy.isWebView) {
            val host = awaitWebViewHost()
            if (host == null) {
                StrategyAttemptTrace(
                    strategy = strategy,
                    startedOffsetMs = ((System.nanoTime() - runStartedNano) / 1_000_000L).coerceAtLeast(0L),
                    elapsedMs = 0L,
                    status = SignStatus.FAILED,
                    message = "WebView 容器未就绪"
                )
            } else {
                WebViewSignRunner.runWebViewStrategy(host, account, url, strategy, runStartedNano)
            }
        } else {
            SignInClient.executeHttpStrategy(account, url, strategy, runStartedNano)
        }
    }

    fun maskedSsoSummary(account: UserSession): String? =
        account.ssoCookies?.takeIf { it.isNotBlank() }?.let { CanvasCookieUtils.maskCookieHeaderForLog(it) }

    suspend fun runWaterfall(
        account: UserSession,
        url: String,
        strategiesToTry: List<SignStrategy>,
        runStartedNano: Long,
        notes: MutableList<String>,
        priorAttempts: List<StrategyAttemptTrace> = emptyList()
    ): AccountDiagnosticTrace {
        val parsed = CanvasCookieUtils.parse(account.accessToken)
        val attempts = priorAttempts.toMutableList()
        var winning: SignStrategy? = null

        for (strategy in strategiesToTry) {
            if (strategy == SignStrategy.WEBVIEW_CLEAN_WITH_SSO) {
                val gotSsoRedirect = attempts.any {
                    (it.strategy == SignStrategy.WEBVIEW_CLEAN || it.strategy == SignStrategy.CHROME_FULL_HEADERS) &&
                        it.status == SignStatus.CREDENTIAL_EXPIRED
                }
                if (!gotSsoRedirect || account.ssoCookies.isNullOrBlank()) {
                    continue
                }
            }

            activeStatusText = "正在测试 ${account.displayName} · ${strategy.label}"
            val attempt = executeSingleStrategy(account, url, strategy, runStartedNano)
            attempts += attempt

            if (attempt.signed) {
                winning = strategy
                break
            }
            if (attempt.status == SignStatus.NOT_ENROLLED) {
                break
            }
            if (strategy == SignStrategy.CHROME_FULL_HEADERS &&
                attempt.status == SignStatus.QR_EXPIRED &&
                attempt.message == "二维码已过期，请重新扫码"
            ) {
                notes += "${account.displayName}: B4 已返回真过期（无句点），跳过 WebView 与后续重试"
                break
            }
        }

        val finalAttempt = attempts.firstOrNull { it.strategy == winning } ?: attempts.lastOrNull()
        val trace = AccountDiagnosticTrace(
            accountId = account.id,
            displayName = account.displayName,
            cookieSummaryMasked = parsed.describeMasked(),
            ssoCookieSummaryMasked = maskedSsoSummary(account),
            attempts = attempts,
            winningStrategy = winning,
            finalStatus = finalAttempt?.status ?: SignStatus.FAILED,
            finalMessage = finalAttempt?.message ?: "未执行尝试"
        )
        traceMap[account.id] = trace
        results[account.id] = toSignResult(attempts, winning).copy(trace = trace)
        return trace
    }

    suspend fun persistReport(report: SignRunDebugReport) {
        val markdown = report.toMarkdownReport(redactPii = true)
        debugStore.save(report.runId, markdown)
        currentReport = report
        savedRunId = report.runId
    }

    suspend fun sign(url: String, targets: List<UserSession>, targetScannedAtMs: Long, source: String) {
        running = true
        requestUrl = url
        currentReport = null
        savedRunId = null
        activeStatusText = "正在分析二维码与账号凭据..."
        targets.forEach {
            results.remove(it.id)
            traceMap.remove(it.id)
        }

        val runStartedAtMs = System.currentTimeMillis()
        val runStartedNano = System.nanoTime()
        currentRunStartedNano = runStartedNano
        val runId = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(runStartedAtMs)) +
            "-" + UUID.randomUUID().toString().take(6)
        val urlForensics = ScanTargetBus.describeUrlForensics(url)
        val notes = java.util.Collections.synchronizedList(mutableListOf<String>())

        if (!SignInClient.validTarget(url)) {
            notes += "目标 URL 不是 https://canvas.tongji.edu.cn，已拒绝发送请求"
        } else if (!SignInClient.isStrictCanvasScanUrl(url)) {
            notes += "注意：该 URL 不是标准 /lms/mobile/forscan?courseCode=...&rollCallToken=... 格式，仍已在同济 Canvas 域名内按诊断模式探测"
        }
        if (urlForensics.wouldDoubleDecodeMutate) {
            notes += "检测到旧版 MainActivity 双重 URLDecoder 会修改原始二维码（已绕过）"
        }

        var lockedWinningStrategy: SignStrategy? = null
        var probeAllFailed = false
        var probedNonSignedCount = 0
        val completedIds = mutableSetOf<String>()

        // Phase 1: Probe up to 2 failing accounts sequentially within the 6-second QR window
        // (supports fresh-vs-old cookie comparison while preserving TTL for remaining accounts).
        for (account in targets) {
            val parsed = CanvasCookieUtils.parse(account.accessToken)
            val fullOrder = buildStrategyOrder(
                hasExtraCookies = parsed.hasExtraCookies,
                hasSsoCookies = !account.ssoCookies.isNullOrBlank(),
                allowWebView = true
            )
            val trace = runWaterfall(account, url, fullOrder, runStartedNano, notes)
            completedIds += account.id

            if (trace.winningStrategy != null && trace.finalStatus == SignStatus.SUCCESS) {
                lockedWinningStrategy = trace.winningStrategy
                break
            }
            if (trace.winningStrategy == null && trace.finalStatus != SignStatus.NOT_ENROLLED) {
                probedNonSignedCount++
                val gotRealExpired = trace.finalStatus == SignStatus.QR_EXPIRED &&
                    trace.finalMessage == "二维码已过期，请重新扫码"
                if (probedNonSignedCount >= 2 || gotRealExpired) {
                    probeAllFailed = true
                    break
                }
            }
        }

        // Phase 2: Process remaining accounts using the discovered strategy or a fast B4 diff check.
        val remaining = targets.filter { it.id !in completedIds }
        if (remaining.isNotEmpty()) {
            val win = lockedWinningStrategy
            if (win != null && !win.isWebView) {
                activeStatusText = "已锁定主策略 ${win.label}，正在并发签剩余 ${remaining.size} 个账号..."
                coroutineScope {
                    remaining.map { account ->
                        launch {
                            val parsed = CanvasCookieUtils.parse(account.accessToken)
                            val primary = executeSingleStrategy(account, url, win, runStartedNano)
                            if (primary.signed || primary.status == SignStatus.NOT_ENROLLED || primary.status == SignStatus.CREDENTIAL_EXPIRED) {
                                val winningForAccount = if (primary.signed) win else null
                                val trace = AccountDiagnosticTrace(
                                    accountId = account.id,
                                    displayName = account.displayName,
                                    cookieSummaryMasked = parsed.describeMasked(),
                                    ssoCookieSummaryMasked = maskedSsoSummary(account),
                                    attempts = listOf(primary),
                                    winningStrategy = winningForAccount,
                                    finalStatus = primary.status,
                                    finalMessage = primary.message
                                )
                                traceMap[account.id] = trace
                                results[account.id] = toSignResult(listOf(primary), winningForAccount).copy(trace = trace)
                            } else {
                                // Unexpected per-account failure under locked HTTP strategy; fallback through later strategies.
                                notes += "${account.displayName}: 主策略 ${win.shortLabel} 失败(${primary.status.name})，自动回退后续策略"
                                val order = buildStrategyOrder(
                                    hasExtraCookies = parsed.hasExtraCookies,
                                    hasSsoCookies = !account.ssoCookies.isNullOrBlank(),
                                    allowWebView = true
                                )
                                val tail = order.dropWhile { it != win }.drop(1)
                                runWaterfall(account, url, tail, runStartedNano, notes, priorAttempts = listOf(primary))
                            }
                        }
                    }.joinAll()
                }
            } else if (win != null && win.isWebView) {
                remaining.forEachIndexed { idx, account ->
                    activeStatusText = "WebView 串行签到 (${idx + 1}/${remaining.size}) · ${account.displayName}"
                    val parsed = CanvasCookieUtils.parse(account.accessToken)
                    val attempt = executeSingleStrategy(account, url, win, runStartedNano)
                    val winningForAccount = if (attempt.signed) win else null
                    val trace = AccountDiagnosticTrace(
                        accountId = account.id,
                        displayName = account.displayName,
                        cookieSummaryMasked = parsed.describeMasked(),
                        ssoCookieSummaryMasked = maskedSsoSummary(account),
                        attempts = listOf(attempt),
                        winningStrategy = winningForAccount,
                        finalStatus = attempt.status,
                        finalMessage = attempt.message
                    )
                    traceMap[account.id] = trace
                    results[account.id] = toSignResult(listOf(attempt), winningForAccount).copy(trace = trace)
                }
            } else if (probeAllFailed) {
                activeStatusText = "前序探测账号未成功，正在用 B4 快速对比其余 ${remaining.size} 个账号状态..."
                coroutineScope {
                    remaining.map { account ->
                        launch {
                            val parsed = CanvasCookieUtils.parse(account.accessToken)
                            val probeStrategy = SignStrategy.CHROME_FULL_HEADERS
                            val attempt = executeSingleStrategy(account, url, probeStrategy, runStartedNano)
                            val winningForAccount = if (attempt.signed) probeStrategy else null
                            val trace = AccountDiagnosticTrace(
                                accountId = account.id,
                                displayName = account.displayName,
                                cookieSummaryMasked = parsed.describeMasked(),
                                ssoCookieSummaryMasked = maskedSsoSummary(account),
                                attempts = listOf(attempt),
                                winningStrategy = winningForAccount,
                                finalStatus = attempt.status,
                                finalMessage = attempt.message
                            )
                            traceMap[account.id] = trace
                            results[account.id] = toSignResult(listOf(attempt), winningForAccount).copy(trace = trace)
                        }
                    }.joinAll()
                }
            }
        }

        val orderedTraces = targets.mapNotNull { traceMap[it.id] }
        val report = SignRunDebugReport(
            runId = runId,
            appVersionName = BuildConfig.VERSION_NAME,
            appVersionCode = BuildConfig.VERSION_CODE,
            applicationId = BuildConfig.APPLICATION_ID,
            deviceInfo = deviceInfo,
            webViewVersion = webViewVersion,
            timeZone = TimeZone.getDefault().id,
            scannedAtMs = targetScannedAtMs,
            runStartedAtMs = runStartedAtMs,
            scanSource = source,
            urlForensics = urlForensics,
            accountTraces = orderedTraces,
            winningStrategy = lockedWinningStrategy,
            notes = notes.toList()
        )
        persistReport(report)

        history.add(
            url = url,
            accounts = targets.mapNotNull { account -> results[account.id]?.let { account to it } },
            debugRunId = runId,
            diagnosisSummary = report.inferConclusion()
        )
        activeStatusText = null
        running = false
    }

    LaunchedEffect(rawTargetUrl, selectedUserIds) {
        val all = repository.getAllSessions()
        accounts = if (selectedUserIds.isEmpty()) all else all.filter { it.id in selectedUserIds }
        sign(rawTargetUrl, accounts, scannedAtMs, scanSource)
    }

    val signed = accounts.count { results[it.id]?.signed == true }
    val completed = accounts.count { results[it.id] != null }
    val retryable = accounts.filter { results[it.id]?.retryable == true }

    if (scanningAgain) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "重新扫码后补签失败账号",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                OutlinedButton(onClick = { scanningAgain = false }) { Text("取消") }
            }
            scanError?.let {
                Text(
                    it,
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.error
                )
            }
            Box(Modifier.weight(1f)) {
                EnhancedScannerScreen { freshUrl ->
                    if (SignInClient.validTarget(freshUrl)) {
                        scanningAgain = false
                        scanError = null
                        val freshAt = System.currentTimeMillis()
                        scope.launch { sign(freshUrl, retryable, freshAt, "rescan") }
                    } else {
                        scanError = "这不是同济 Canvas 链接（https://canvas.tongji.edu.cn），请重新扫描"
                    }
                }
            }
        }
        return
    }

    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        // Off-screen invisible WebView host with realistic viewport size (never intercepts clicks).
        AndroidView(
            factory = { ctx ->
                FrameLayout(ctx).apply {
                    visibility = View.INVISIBLE
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    webViewHostRef.value = this
                }
            },
            modifier = Modifier.size(360.dp, 640.dp)
        )

        Column(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                "签到结果（诊断模式）",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground
            )

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                tonalElevation = 2.dp
            ) {
                Column(
                    Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        "完成 $completed/${accounts.size} · 成功 $signed · 失败 ${completed - signed}",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!activeStatusText.isNullOrBlank()) {
                        Text(
                            activeStatusText.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().height(6.dp)
                            .clip(RoundedCornerShape(50))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        if (signed > 0) {
                            Box(Modifier.weight(signed.toFloat()).fillMaxHeight().background(CanvasPalette.Accent))
                        }
                        if (completed > signed) {
                            Box(Modifier.weight((completed - signed).toFloat()).fillMaxHeight().background(MaterialTheme.colorScheme.error))
                        }
                        if (accounts.size > completed) {
                            Box(Modifier.weight((accounts.size - completed).toFloat()).fillMaxHeight())
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            onClick = { clipboard.setText(AnnotatedString(requestUrl)) },
                            modifier = Modifier.weight(1f).height(36.dp),
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Row(
                                Modifier.fillMaxSize().padding(horizontal = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    requestUrl,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Icon(
                                    Icons.Outlined.ContentCopy,
                                    contentDescription = "复制链接",
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                val summary = buildString {
                                    append("已签到 $signed / ${accounts.size}")
                                    currentReport?.let { append("\n诊断：${it.inferConclusion()}") }
                                    accounts.forEach { account ->
                                        val r = results[account.id]
                                        append("\n${account.displayName}：${r?.message ?: "未完成"}")
                                        r?.attemptSummary?.let { append(" [$it]") }
                                    }
                                }
                                clipboard.setText(AnnotatedString(summary))
                                Toast.makeText(context, "已复制摘要结果", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.height(36.dp),
                            enabled = !running && results.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                        ) { Text("复制结果") }
                    }
                }
            }

            currentReport?.let { report ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                    tonalElevation = 1.dp
                ) {
                    Column(
                        Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                Icons.Outlined.BugReport,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                "诊断结论",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        Text(
                            report.inferConclusion(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    val markdown = report.toMarkdownReport(redactPii = true)
                                    val kb = maxOf(1, markdown.toByteArray(Charsets.UTF_8).size / 1024)
                                    clipboard.setText(AnnotatedString(markdown))
                                    Toast.makeText(context, "已复制调试报告（${kb} KB，已脱敏）", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f).height(38.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                            ) {
                                Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Text("复制调试报告", modifier = Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelMedium)
                            }
                            OutlinedButton(
                                onClick = {
                                    val id = savedRunId
                                    if (id == null || !DebugLogStore.shareReport(context, id)) {
                                        Toast.makeText(context, "日志文件尚未生成", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = Modifier.height(38.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                            ) {
                                Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                                Text("分享日志文件", modifier = Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(bottom = 88.dp)
            ) {
                items(accounts, key = { it.id }) { account ->
                    val result = results[account.id]
                    val trace = traceMap[account.id]
                    var expanded by remember(account.id, result?.html) { mutableStateOf(false) }
                    val (statusLabel, statusColor, statusIcon) = when {
                        result == null -> Triple("诊断中", MaterialTheme.colorScheme.tertiary, Icons.Outlined.Schedule)
                        result.signed -> Triple(
                            if (result.status == SignStatus.ALREADY_SIGNED) "已签到过" else "签到成功",
                            MaterialTheme.colorScheme.primary,
                            Icons.Outlined.CheckCircle
                        )
                        else -> Triple("签到失败", MaterialTheme.colorScheme.error, Icons.Outlined.ErrorOutline)
                    }
                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(32.dp),
                        tonalElevation = 2.dp
                    ) {
                        Column(
                            Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    account.displayName,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = statusColor.copy(alpha = 0.12f),
                                    contentColor = statusColor
                                ) {
                                    Row(
                                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(statusIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Text(statusLabel, style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                            }
                            if (result != null) {
                                Text(
                                    result.message,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                result.strategy?.let { strat ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer
                                    ) {
                                        Text(
                                            "命中/末次策略：${strat.label}",
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer
                                        )
                                    }
                                }
                                if (!result.attemptSummary.isNullOrBlank()) {
                                    Text(
                                        result.attemptSummary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    FilledTonalButton(
                                        onClick = { expanded = !expanded },
                                        modifier = Modifier.height(32.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                    ) {
                                        Icon(Icons.Outlined.Description, contentDescription = null, modifier = Modifier.size(14.dp))
                                        Text(
                                            if (expanded) "收起详情" else "查看详情",
                                            modifier = Modifier.padding(start = 4.dp),
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = { liveWebViewAccount = account },
                                        modifier = Modifier.height(32.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                    ) {
                                        Icon(Icons.Outlined.OpenInBrowser, contentDescription = null, modifier = Modifier.size(14.dp))
                                        Text(
                                            "实时WebView",
                                            modifier = Modifier.padding(start = 4.dp),
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                    Text(
                                        "HTTP ${result.httpCode ?: "-"} · ${result.elapsedMs} ms",
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.End
                                    )
                                }
                                if (expanded) {
                                    if (trace != null) {
                                        val diagText = buildString {
                                            appendLine("cookie: ${trace.cookieSummaryMasked}")
                                            trace.attempts.forEach { a ->
                                                appendLine("[${a.strategy.code}] ${a.status.name} HTTP=${a.httpCode ?: "-"} ${a.elapsedMs}ms: ${a.message}")
                                                a.finalUrl?.let { appendLine("  finalUrl: $it") }
                                                a.error?.let { appendLine("  error: $it") }
                                                a.hops.forEach { h ->
                                                    appendLine("  hop#${h.hopIndex}: ${h.statusCode} skew=${h.clockSkewMs ?: "-"}ms loc=${h.locationHeader ?: "-"} setCookie=${h.setCookiesMasked.size}")
                                                }
                                                a.htmlAnalysis?.let { ha ->
                                                    appendLine("  title=${ha.title ?: "-"} scripts=${ha.scriptCount} mismatch=${ha.legacyTextMismatch}")
                                                    appendLine("  snippet=${ha.visibleTextSnippet}")
                                                }
                                            }
                                        }
                                        Surface(
                                            modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp),
                                            shape = RoundedCornerShape(12.dp),
                                            color = MaterialTheme.colorScheme.surfaceVariant
                                        ) {
                                            SelectionContainer {
                                                Text(
                                                    diagText,
                                                    modifier = Modifier
                                                        .verticalScroll(rememberScrollState())
                                                        .horizontalScroll(rememberScrollState())
                                                        .padding(10.dp),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontFamily = FontFamily.Monospace
                                                )
                                            }
                                        }
                                    }
                                    val html = result.html
                                    if (!html.isNullOrBlank()) {
                                        AndroidView(
                                            factory = { ctx ->
                                                WebView(ctx).apply {
                                                    settings.javaScriptEnabled = false
                                                    settings.blockNetworkLoads = true
                                                    webViewClient = object : WebViewClient() {
                                                        override fun shouldOverrideUrlLoading(
                                                            view: WebView,
                                                            request: WebResourceRequest
                                                        ): Boolean = true
                                                    }
                                                }
                                            },
                                            modifier = Modifier.fillMaxWidth().height(320.dp).clip(RoundedCornerShape(24.dp)),
                                            onRelease = { it.destroy() },
                                            update = { webView ->
                                                if (webView.tag != html) {
                                                    webView.loadDataWithBaseURL(
                                                        null, html, "text/html", "UTF-8", null
                                                    )
                                                    webView.tag = html
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (!running && retryable.isNotEmpty()) {
            Button(
                onClick = { scanningAgain = true },
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 24.dp)
            ) {
                Icon(
                    Icons.Outlined.QrCodeScanner,
                    contentDescription = null,
                    modifier = Modifier.padding(end = 6.dp).size(18.dp)
                )
                Text("重新扫码补签（${retryable.size}）")
            }
        }
    }

    liveWebViewAccount?.let { account ->
        InteractiveAccountWebViewDialog(
            session = account,
            targetUrl = requestUrl,
            runStartedNano = currentRunStartedNano,
            onDismiss = { liveWebViewAccount = null },
            onCaptureSnapshot = { snapshotTrace ->
                val existing = traceMap[account.id]
                val updatedTrace = if (existing != null) {
                    existing.copy(attempts = existing.attempts + snapshotTrace)
                } else {
                    AccountDiagnosticTrace(
                        accountId = account.id,
                        displayName = account.displayName,
                        cookieSummaryMasked = CanvasCookieUtils.parse(account.accessToken).describeMasked(),
                        attempts = listOf(snapshotTrace),
                        winningStrategy = null,
                        finalStatus = snapshotTrace.status,
                        finalMessage = snapshotTrace.message
                    )
                }
                traceMap[account.id] = updatedTrace
                results[account.id]?.let { oldRes ->
                    results[account.id] = oldRes.copy(
                        attemptSummary = updatedTrace.attempts.joinToString(" → ") { it.compactSummary() },
                        trace = updatedTrace
                    )
                }
                currentReport?.let { oldReport ->
                    val updatedTraces = oldReport.accountTraces.map {
                        if (it.accountId == account.id) updatedTrace else it
                    }.let { list ->
                        if (list.any { it.accountId == account.id }) list else list + updatedTrace
                    }
                    val updatedReport = oldReport.copy(accountTraces = updatedTraces)
                    scope.launch { persistReport(updatedReport) }
                }
            }
        )
    }
}
