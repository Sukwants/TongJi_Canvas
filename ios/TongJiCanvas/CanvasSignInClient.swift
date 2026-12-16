import Foundation
import WebKit

struct CanvasSignTarget: Equatable {
    let url: URL
    let courseCode: String

    init?(rawValue: String) {
        guard let components = URLComponents(string: rawValue),
              components.scheme?.lowercased() == "https",
              components.host?.lowercased() == "canvas.tongji.edu.cn",
              components.port == nil || components.port == 443,
              // Classroom QR codes use this endpoint both with and without a trailing slash.
              ["/lms/mobile/forscan", "/lms/mobile/forscan/"].contains(components.percentEncodedPath),
              components.user == nil,
              components.password == nil else { return nil }

        func parameter(_ name: String) -> String? {
            let values = components.queryItems?.filter { $0.name == name } ?? []
            guard values.count == 1,
                  let value = values[0].value?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !value.isEmpty else { return nil }
            return value
        }

        guard let courseCode = parameter("courseCode"),
              parameter("rollCallToken") != nil,
              let url = components.url else { return nil }
        self.url = url
        self.courseCode = courseCode
    }
}

enum CanvasSignStatus: String, Codable, Hashable {
    case success
    case alreadySigned
    case notEnrolled
    case expiredQR
    case expiredSession
    case failed

    var isSigned: Bool {
        self == .success || self == .alreadySigned
    }

    var diagnosticName: String {
        switch self {
        case .success: "SUCCESS"
        case .alreadySigned: "ALREADY_SIGNED"
        case .notEnrolled: "NOT_ENROLLED"
        case .expiredQR: "QR_EXPIRED"
        case .expiredSession: "CREDENTIAL_EXPIRED"
        case .failed: "FAILED"
        }
    }

    var statusLabel: String {
        switch self {
        case .success: "签到成功"
        case .alreadySigned: "已签到过"
        case .notEnrolled: "未加入课程"
        case .expiredQR: "二维码已过期"
        case .expiredSession: "登录已失效"
        case .failed: "签到失败"
        }
    }
}

struct CanvasSignResult {
    let status: CanvasSignStatus
    let message: String
    let httpCode: Int?
    let courseName: String?
    let elapsedMs: Int
    let html: String?
    let diagnosticReport: String?

    init(
        status: CanvasSignStatus,
        message: String,
        httpCode: Int?,
        courseName: String?,
        elapsedMs: Int = 0,
        html: String? = nil,
        diagnosticReport: String? = nil
    ) {
        self.status = status
        self.message = message
        self.httpCode = httpCode
        self.courseName = courseName
        self.elapsedMs = elapsedMs
        self.html = html
        self.diagnosticReport = diagnosticReport
    }
}

enum CanvasSignInClient {
    static func sign(
        target: CanvasSignTarget,
        cookieValue: String,
        configuration: URLSessionConfiguration = .ephemeral
    ) async -> CanvasSignResult {
        let startedAt = ProcessInfo.processInfo.systemUptime
        func finish(
            _ status: CanvasSignStatus,
            _ message: String,
            code: Int?,
            course: String? = nil,
            html: String? = nil,
            diagnosticReport: String? = nil
        ) -> CanvasSignResult {
            let elapsedMs = max(0, Int(((ProcessInfo.processInfo.systemUptime - startedAt) * 1000).rounded()))
            return CanvasSignResult(
                status: status,
                message: message,
                httpCode: code,
                courseName: course,
                elapsedMs: elapsedMs,
                html: html,
                diagnosticReport: diagnosticReport
            )
        }

        guard !cookieValue.isEmpty,
              !cookieValue.contains(";"),
              !cookieValue.contains("\r"),
              !cookieValue.contains("\n") else {
            return finish(.expiredSession, "账号缺少有效的 Canvas 会话", code: nil)
        }

        var request = URLRequest(url: target.url)
        request.httpMethod = "GET"
        request.timeoutInterval = 20
        request.cachePolicy = .reloadIgnoringLocalCacheData
        request.setValue("_canvas_middle_session=\(cookieValue)", forHTTPHeaderField: "Cookie")

        configuration.httpCookieStorage = nil
        configuration.httpShouldSetCookies = false
        configuration.urlCache = nil
        let session = URLSession(configuration: configuration)
        defer { session.finishTasksAndInvalidate() }

        do {
            let (data, response) = try await session.data(for: request, delegate: RedirectBlocker())
            guard let response = response as? HTTPURLResponse else {
                return finish(.failed, "无法读取 Canvas 响应", code: nil)
            }
            let rawHTML = String(decoding: data, as: UTF8.self)
            let text = responseText(from: data)
            let report = buildDiagnosticReport(response: response, rawHTML: rawHTML, visibleText: text)
            if (300..<400).contains(response.statusCode) || [401, 403].contains(response.statusCode) {
                return finish(
                    .expiredSession,
                    "Canvas 登录状态已失效，请重新登录",
                    code: response.statusCode,
                    html: rawHTML.isEmpty ? nil : rawHTML,
                    diagnosticReport: report
                )
            }
            guard (200..<300).contains(response.statusCode) else {
                return finish(
                    .failed,
                    "请求失败（HTTP \(response.statusCode)）",
                    code: response.statusCode,
                    html: rawHTML.isEmpty ? nil : rawHTML,
                    diagnosticReport: report
                )
            }

            let initial = classifyText(
                text,
                code: response.statusCode,
                elapsedMs: max(0, Int(((ProcessInfo.processInfo.systemUptime - startedAt) * 1000).rounded())),
                rawHTML: rawHTML,
                report: report
            )
            if initial.status == .failed, countMatches(#"(?i)<script\b"#, in: rawHTML) > 0 {
                let (finalURL, renderedText) = await WKWebViewFallback.run(url: target.url, cookieValue: cookieValue)
                let preview = String(renderedText.prefix(600))
                let webViewSection = [
                    report,
                    "--- WKWebView JS 回退 ---",
                    "FinalURL: \(finalURL)",
                    "WebView文本: \(preview.isEmpty ? "(空)" : preview)\(renderedText.count > 600 ? "…" : "")"
                ].joined(separator: "\n")
                let classified = classifyText(
                    renderedText,
                    code: response.statusCode,
                    elapsedMs: max(0, Int(((ProcessInfo.processInfo.systemUptime - startedAt) * 1000).rounded())),
                    rawHTML: rawHTML,
                    report: webViewSection
                )
                if classified.status.isSigned {
                    return CanvasSignResult(
                        status: classified.status,
                        message: "\(classified.message)（JS回退成功）",
                        httpCode: classified.httpCode,
                        courseName: classified.courseName,
                        elapsedMs: classified.elapsedMs,
                        html: rawHTML,
                        diagnosticReport: "[诊断结论: HTTP直发未命中，已通过WKWebView执行JS签到成功]\n\(webViewSection)"
                    )
                }
                return CanvasSignResult(
                    status: classified.status,
                    message: classified.message,
                    httpCode: classified.httpCode,
                    courseName: classified.courseName,
                    elapsedMs: classified.elapsedMs,
                    html: rawHTML,
                    diagnosticReport: "[诊断结论: HTTP直发与WKWebView JS回退均未识别结果]\n\(webViewSection)"
                )
            }
            return initial
        } catch {
            return finish(
                .failed,
                "网络异常，签到结果未知；请先在 Canvas 核对状态",
                code: nil,
                diagnosticReport: "Error: \(error.localizedDescription)"
            )
        }
    }

    private static func classifyText(
        _ text: String,
        code: Int,
        elapsedMs: Int,
        rawHTML: String,
        report: String
    ) -> CanvasSignResult {
        let course = capture(#"签到课程\s*[:：]\s*([^\s]+)"#, in: text)
            .flatMap { $0 == "无" ? nil : $0 }
        let (status, message): (CanvasSignStatus, String)
        if ["已签过", "已签到过", "已经签到", "重复签到"].contains(where: text.contains) {
            (status, message) = (.alreadySigned, "该课程已签到")
        } else if text.contains("二维码已过期") || text.contains("二维码已失效") {
            (status, message) = (.expiredQR, "签到二维码已过期")
        } else if text.contains("未加入此课程") {
            (status, message) = (.notEnrolled, "当前账号未加入此课程")
        } else if text.contains("签到失败") {
            let reason = capture(#"签到失败\s*[:：]\s*([^\s<]+)"#, in: text)
            (status, message) = (.failed, reason.map { "签到失败：\($0)" } ?? "签到失败")
        } else if text.contains("签到成功") {
            (status, message) = (.success, "签到成功")
        } else if text.contains("签到超时") || text.contains("未知错误") {
            (status, message) = (.failed, text.contains("签到超时") ? "签到超时" : "Canvas 返回未知错误")
        } else {
            (status, message) = (.failed, "无法识别 Canvas 返回结果")
        }
        return CanvasSignResult(
            status: status,
            message: message,
            httpCode: code,
            courseName: course,
            elapsedMs: elapsedMs,
            html: rawHTML,
            diagnosticReport: report
        )
    }

    private static func buildDiagnosticReport(
        response: HTTPURLResponse,
        rawHTML: String,
        visibleText: String
    ) -> String {
        let contentType = response.value(forHTTPHeaderField: "Content-Type") ?? "-"
        let location = response.value(forHTTPHeaderField: "Location")
        let trimmedText = visibleText.trimmingCharacters(in: .whitespacesAndNewlines)
        let scriptCount = countMatches(#"(?i)<script\b"#, in: rawHTML)
        let formCount = countMatches(#"(?i)<form\b"#, in: rawHTML)
        let inputCount = countMatches(#"(?i)<input\b"#, in: rawHTML)
        let jsCues = ["fetch(", "XMLHttpRequest", "axios", "location.", "$.ajax", "submit("]
            .filter { rawHTML.localizedCaseInsensitiveContains($0) }

        var lines = [
            "HTTP: \(response.statusCode)",
            "Content-Type: \(contentType)"
        ]
        if let location, !location.isEmpty {
            lines.append("Location: \(location)")
        }
        lines.append("HTML: \(rawHTML.count) chars · script=\(scriptCount) · form=\(formCount) · input=\(inputCount)")
        lines.append("JS特征: \(jsCues.isEmpty ? "无" : jsCues.joined(separator: ", "))")
        let preview = String(trimmedText.prefix(600))
        lines.append("可见文本: \(preview.isEmpty ? "(空)" : preview)\(trimmedText.count > 600 ? "…" : "")")
        return lines.joined(separator: "\n")
    }

    private static func countMatches(_ pattern: String, in text: String) -> Int {
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return 0 }
        return regex.numberOfMatches(in: text, range: NSRange(text.startIndex..., in: text))
    }

    private static func responseText(from data: Data) -> String {
        var text = String(decoding: data, as: UTF8.self)
        for pattern in [#"(?is)<script\b[^>]*>.*?</script>"#, #"(?is)<style\b[^>]*>.*?</style>"#, #"<[^>]+>"#] {
            text = text.replacingOccurrences(of: pattern, with: " ", options: .regularExpression)
        }
        for (entity, value) in [("&nbsp;", " "), ("&#160;", " "), ("&amp;", "&"), ("&lt;", "<"), ("&gt;", ">"), ("&quot;", "\"")] {
            text = text.replacingOccurrences(of: entity, with: value)
        }
        return text.replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
    }

    private static func capture(_ pattern: String, in text: String) -> String? {
        guard let regex = try? NSRegularExpression(pattern: pattern),
              let match = regex.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)),
              match.numberOfRanges > 1,
              let range = Range(match.range(at: 1), in: text) else { return nil }
        return String(text[range])
    }
}

private final class RedirectBlocker: NSObject, URLSessionTaskDelegate {
    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(nil)
    }
}

@MainActor
private enum WKWebViewFallback {
    private static let keywords = [
        "已签过", "已签到过", "已经签到", "重复签到",
        "二维码已过期", "二维码已失效", "签到超时",
        "未加入此课程", "未知错误", "签到失败", "签到成功"
    ]

    static func run(url: URL, cookieValue: String) async -> (String, String) {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        if let cookie = HTTPCookie(properties: [
            .domain: "canvas.tongji.edu.cn",
            .path: "/",
            .name: "_canvas_middle_session",
            .value: cookieValue,
            .secure: "TRUE"
        ]) {
            await configuration.websiteDataStore.httpCookieStore.setCookie(cookie)
        }

        let webView = WKWebView(frame: .zero, configuration: configuration)
        webView.load(URLRequest(url: url))
        defer { webView.stopLoading() }

        var latestText = ""
        for _ in 0..<20 {
            try? await Task.sleep(for: .milliseconds(400))
            let text: String = await withCheckedContinuation { continuation in
                webView.evaluateJavaScript("document.body ? (document.body.innerText || document.body.textContent || '') : ''") { value, _ in
                    continuation.resume(returning: value as? String ?? "")
                }
            }
            let normalized = text.replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if !normalized.isEmpty { latestText = normalized }
            if keywords.contains(where: latestText.contains) { break }
        }
        return (webView.url?.absoluteString ?? url.absoluteString, latestText)
    }
}
