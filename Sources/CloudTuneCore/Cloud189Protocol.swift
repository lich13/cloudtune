import CryptoKit
import Foundation

package enum CloudTuneError: LocalizedError, Equatable, Sendable {
    case unauthenticated
    case invalidRequest(String)
    case protocolError(String)
    case httpStatus(Int, String)
    case sessionExpired
    case storageError(String)
    case exportPermissionRevoked(String)
    case unsupportedLocalMediaFormat(String)

    package var errorDescription: String? {
        switch self {
        case .unauthenticated:
            return "请先登录天翼云盘"
        case let .invalidRequest(msg),
             let .protocolError(msg),
             let .storageError(msg),
             let .exportPermissionRevoked(msg),
             let .unsupportedLocalMediaFormat(msg):
            return msg
        case let .httpStatus(code, msg):
            return "请求失败 (HTTP \(code)): \(msg)"
        case .sessionExpired:
            return "天翼云盘会话已失效，请重新登录"
        }
    }
}

package enum Cloud189Constants {
    package static let rootFolderId = "-11"
    package static let rootFolderName = "我的云盘"
    package static let defaultAccountDisplayName = "天翼云盘用户"
    package static let webURL = "https://cloud.189.cn"
    package static let authURL = "https://open.e.189.cn"
    package static let apiURL = "https://api.cloud.189.cn"
    package static let appId = "8025431004"
    package static let clientType = "10020"
    package static let returnURL = "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html"
    package static let pcClient = "TELEPC"
    package static let version = "6.2"
    package static let channelId = "web_cloud.189.cn"
    package static let userAgent = "CloudTune/1.0.0"
    package static let desktopBrowserUserAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.6 Safari/605.1.15"
    package static let referer = "https://cloud.189.cn/"
    package static let authOrigin = "https://open.e.189.cn"
    package static let authReferer = "https://open.e.189.cn/"
}

package enum Cloud189Protocol {
    package struct LoginPageParameters: Equatable, Sendable {
        package let lt: String
        package let paramId: String
        package let reqId: String
    }

    package struct ParsedSessionPayload: Equatable, Sendable {
        package let activeSession: ActiveCloudSession
        package let persistedCredential: PersistedRefreshCredential?
    }

    package static func webLoginEntryURL(timestampMillis: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) -> URL {
        var comps = URLComponents(string: "\(Cloud189Constants.webURL)/api/portal/unifyLoginForPC.action")!
        comps.queryItems = [
            URLQueryItem(name: "appId", value: Cloud189Constants.appId),
            URLQueryItem(name: "clientType", value: Cloud189Constants.clientType),
            URLQueryItem(name: "returnURL", value: Cloud189Constants.returnURL),
            URLQueryItem(name: "timeStamp", value: String(timestampMillis))
        ]
        return comps.url!
    }

    /// Distinguishes intermediate Tianyi login pages from the post-login callback redirect URL.
    package static func isInterceptableWebLoginCallback(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased(), scheme == "https" || scheme == "http",
              let host = url.host?.lowercased() else {
            return false
        }
        let path = url.path
        let query = url.query ?? ""

        if host == "m.cloud.189.cn" && path.contains("/loginErrorPc/") && !query.isEmpty {
            return true
        }
        if host == "cloud.189.cn" {
            if path.contains("unifyLoginForPC.action") {
                return false
            }
            if path.contains("udb_login.jsp") || path.contains("callbackUnify.action") {
                return !query.isEmpty
            }
            if query.contains("paras=") || query.contains("ticket=") {
                return true
            }
        }
        return false
    }

    private static let upperHexTable: [UInt8] = Array("0123456789ABCDEF".utf8)
    private static let lowerHexTable: [UInt8] = Array("0123456789abcdef".utf8)
    private static let formatterLock = NSLock()
    private static let httpDateFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss 'GMT'"
        return formatter
    }()
    private static let httpDateParseFormatters: [DateFormatter] = {
        let patterns = [
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy"
        ]
        return patterns.map { pattern in
            let f = DateFormatter()
            f.locale = Locale(identifier: "en_US_POSIX")
            f.timeZone = TimeZone(secondsFromGMT: 0)
            f.dateFormat = pattern
            return f
        }
    }()
    private static let trackNumberPrefixRegexes: [NSRegularExpression] = [
        try! NSRegularExpression(pattern: #"^\d{1,2}\s*[-.]\s*\d{1,3}(?:\s*[.、\-–—_]\s*|\s+)"#),
        try! NSRegularExpression(pattern: #"^\d{1,3}\s*[.、)]\s*"#),
        try! NSRegularExpression(pattern: #"^\d{1,3}\s*[-–—]\s+"#),
        try! NSRegularExpression(pattern: #"^\d{1,3}\s+[-–—]\s*"#),
        try! NSRegularExpression(pattern: #"^\d{1,3}\s*[._\-–—)]+\s*(?=\D)"#),
        try! NSRegularExpression(pattern: #"^0\d{1,2}(?:\s+|[-_]\s*)"#)
    ]
    private static let qrPollDateFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyyy-MM-ddHH:mm:ss.SSS"
        return formatter
    }()
    private static let ltRegex = try! NSRegularExpression(pattern: #"\blt\s*=\s*["']([^"']+)["']"#)
    private static let paramIdRegex = try! NSRegularExpression(pattern: #"\bparamId\s*=\s*["']([^"']+)["']"#)
    private static let reqIdRegex = try! NSRegularExpression(pattern: #"\breqId\s*=\s*["']([^"']+)["']"#)
    private static let xmlTagRegexes: [String: NSRegularExpression] = {
        var dict: [String: NSRegularExpression] = [:]
        for tag in ["loginName", "userAccount", "userId", "sessionKey", "sessionSecret"] {
            let escaped = NSRegularExpression.escapedPattern(for: tag)
            let pattern = "<\(escaped)>\\s*(?:<!\\[CDATA\\[([\\s\\S]*?)\\]\\]>|([^<]*))\\s*</\(escaped)>"
            if let compiled = try? NSRegularExpression(pattern: pattern) {
                dict[tag] = compiled
            }
        }
        return dict
    }()
    private static let forbiddenFileNameCharacters: CharacterSet = CharacterSet(charactersIn: "/\\:*?\"<>|")
        .union(.controlCharacters)

    private static func hexEncoded<Bytes: Sequence>(_ bytes: Bytes, uppercase: Bool) -> String where Bytes.Element == UInt8 {
        let table = uppercase ? upperHexTable : lowerHexTable
        var out: [UInt8] = []
        out.reserveCapacity(64)
        for byte in bytes {
            out.append(table[Int(byte >> 4)])
            out.append(table[Int(byte & 0x0F)])
        }
        return String(decoding: out, as: UTF8.self)
    }

    package static func formatHTTPDate(_ date: Date = Date()) -> String {
        formatterLock.withLock {
            httpDateFormatter.string(from: date)
        }
    }

    package static func formatQrPollDate(_ date: Date = Date(), timeZone: TimeZone = .current) -> String {
        formatterLock.withLock {
            if qrPollDateFormatter.timeZone != timeZone {
                qrPollDateFormatter.timeZone = timeZone
            }
            return qrPollDateFormatter.string(from: date)
        }
    }

    package static func computeSignature(
        sessionKey: String,
        sessionSecret: String,
        method: String,
        urlString: String,
        dateHeader: String
    ) throws -> (requestURI: String, signature: String) {
        guard let url = URL(string: urlString), !url.path.isEmpty else {
            throw CloudTuneError.invalidRequest("无效的请求地址")
        }
        let requestURI = url.path
        let payload = "SessionKey=\(sessionKey)&Operate=\(method)&RequestURI=\(requestURI)&Date=\(dateHeader)"
        let key = SymmetricKey(data: Data(sessionSecret.utf8))
        let digest = HMAC<Insecure.SHA1>.authenticationCode(for: Data(payload.utf8), using: key)
        let signature = hexEncoded(digest, uppercase: true)
        return (requestURI, signature)
    }

    /// Uses word boundaries (`\blt\b`) so attributes like `alt="二维码登录成功"` never match `lt`.
    package static func extractLoginParameters(from html: String) throws -> LoginPageParameters {
        let lt = try matchFirst(in: html, regex: ltRegex, label: "lt")
        let paramId = try matchFirst(in: html, regex: paramIdRegex, label: "paramId")
        let reqId = try matchFirst(in: html, regex: reqIdRegex, label: "reqId")
        return LoginPageParameters(lt: lt, paramId: paramId, reqId: reqId)
    }

    private static func matchFirst(in text: String, regex: NSRegularExpression, label: String) throws -> String {
        let nsRange = NSRange(text.startIndex..<text.endIndex, in: text)
        guard let match = regex.firstMatch(in: text, range: nsRange),
              match.numberOfRanges > 1,
              let range = Range(match.range(at: 1), in: text) else {
            throw CloudTuneError.protocolError("登录页面中缺少 \(label)")
        }
        return String(text[range])
    }

    package static func parseQrPollPayload(_ body: String, statusCode: Int) throws -> QrPollResponse {
        let cleaned = normalizeBody(body)
        guard !cleaned.isEmpty else {
            throw CloudTuneError.protocolError("二维码轮询返回空响应，HTTP \(statusCode)")
        }
        guard let data = cleaned.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let status = intValue(json["status"]) else {
            throw CloudTuneError.protocolError("二维码轮询返回的不是可解析 JSON，HTTP \(statusCode)")
        }

        switch status {
        case 0:
            let redirect = stringValue(json["redirectUrl"])
                ?? stringValue(json["redirectURL"])
                ?? stringValue(json["toUrl"])
            guard let redirect, !redirect.isEmpty else {
                throw CloudTuneError.protocolError("二维码登录成功，但没有返回跳转链接")
            }
            return QrPollResponse(state: .authenticated, message: "扫码登录成功", redirectURL: redirect)
        case -106:
            return QrPollResponse(state: .waitingScan, message: "二维码已生成，等待手机扫码")
        case -11002:
            return QrPollResponse(state: .waitingConfirm, message: "手机已扫码，等待你在 App 里确认登录")
        case -11001:
            return QrPollResponse(state: .expired, message: "二维码已过期，请重新生成")
        default:
            let msg = stringValue(json["msg"]) ?? "未知错误"
            throw CloudTuneError.protocolError("二维码登录失败 (status=\(status)): \(msg)")
        }
    }

    package static func parseSessionResponse(
        _ body: String,
        statusCode: Int,
        fallbackAccessToken: String = "",
        fallbackRefreshToken: String = "",
        fallbackAccountName: String? = nil,
        fallbackAccountKey: String? = nil,
        appId: String = Cloud189Constants.appId
    ) throws -> ParsedSessionPayload {
        let cleaned = normalizeBody(body)
        guard !cleaned.isEmpty else {
            throw CloudTuneError.protocolError("会话接口返回空响应，HTTP \(statusCode)")
        }

        let accessToken: String
        let refreshToken: String
        let loginName: String?
        let userId: String?
        let sessionKey: String
        let sessionSecret: String
        let emptySessionKeyError: String

        if cleaned.hasPrefix("<") {
            accessToken = fallbackAccessToken
            refreshToken = fallbackRefreshToken
            loginName = extractXMLTag("loginName", in: cleaned)
                ?? extractXMLTag("userAccount", in: cleaned)
                ?? fallbackAccountName
            userId = extractXMLTag("userId", in: cleaned)
            sessionKey = extractXMLTag("sessionKey", in: cleaned) ?? ""
            sessionSecret = extractXMLTag("sessionSecret", in: cleaned) ?? ""
            emptySessionKeyError = "189CloudPC XML 会话初始化失败，sessionKey 为空"
        } else {
            if let err = extractAPIErrorMessage(cleaned) {
                throw CloudTuneError.protocolError(err)
            }
            guard let data = cleaned.data(using: .utf8),
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                throw CloudTuneError.protocolError("会话接口返回非预期响应，HTTP \(statusCode)")
            }
            accessToken = stringValue(json["accessToken"]) ?? fallbackAccessToken
            refreshToken = stringValue(json["refreshToken"]) ?? fallbackRefreshToken
            loginName = stringValue(json["loginName"])
                ?? stringValue(json["userAccount"])
                ?? fallbackAccountName
            userId = stringValue(json["userId"])
            sessionKey = stringValue(json["sessionKey"]) ?? ""
            sessionSecret = stringValue(json["sessionSecret"]) ?? ""
            emptySessionKeyError = "189CloudPC 会话初始化失败，sessionKey 为空"
        }

        guard let active = ActiveCloudSession(
            accessToken: accessToken,
            sessionKey: sessionKey,
            sessionSecret: sessionSecret,
            loginName: loginName
        ) else {
            throw CloudTuneError.protocolError(emptySessionKeyError)
        }
        let explicitLogin = active.loginName?.nilIfNotDefaultDisplayName
        let storageKey = explicitLogin
            ?? fallbackAccountKey?.nilIfNotDefaultDisplayName
            ?? deriveFallbackAccountKey(
                userId: userId,
                refreshToken: refreshToken,
                accessToken: active.accessToken,
                sessionKey: active.sessionKey
            )
        let persisted = PersistedRefreshCredential(
            refreshToken: refreshToken,
            accessToken: active.accessToken,
            sessionKey: active.sessionKey,
            sessionSecret: active.sessionSecret,
            appId: appId,
            accountName: active.loginName,
            accountKey: storageKey
        )
        return ParsedSessionPayload(activeSession: active, persistedCredential: persisted)
    }

    package static func isTrustedTianyiOrigin(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased(), scheme == "https",
              let rawHost = url.host?.lowercased() else {
            return false
        }
        let host = rawHost.trimmingCharacters(in: CharacterSet(charactersIn: "."))
        if let port = url.port, port != 443 {
            return false
        }
        return host == "cloud.189.cn"
            || host.hasSuffix(".cloud.189.cn")
            || host == "e.189.cn"
            || host.hasSuffix(".e.189.cn")
    }

    package static func isSameOrigin(_ a: URL, _ b: URL) -> Bool {
        guard let schemeA = a.scheme?.lowercased(),
              let schemeB = b.scheme?.lowercased(),
              schemeA == schemeB,
              let hostA = a.host?.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: ".")),
              let hostB = b.host?.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: ".")),
              !hostA.isEmpty,
              hostA == hostB else {
            return false
        }
        let defaultPort: (String) -> Int? = { scheme in
            switch scheme {
            case "https": return 443
            case "http": return 80
            default: return nil
            }
        }
        let portA = a.port ?? defaultPort(schemeA)
        let portB = b.port ?? defaultPort(schemeB)
        return portA == portB
    }

    package static func deriveFallbackAccountKey(
        refreshToken: String? = nil,
        accessToken: String? = nil,
        sessionKey: String
    ) -> String {
        deriveFallbackAccountKey(
            userId: nil,
            refreshToken: refreshToken,
            accessToken: accessToken,
            sessionKey: sessionKey
        )
    }

    package static func deriveFallbackAccountKey(
        userId: String?,
        refreshToken: String? = nil,
        accessToken: String? = nil,
        sessionKey: String
    ) -> String {
        let seed = [userId, refreshToken, accessToken, Optional(sessionKey)]
            .compactMap { $0?.trimmingCharacters(in: .whitespacesAndNewlines) }
            .first { !$0.isEmpty && $0 != Cloud189Constants.defaultAccountDisplayName } ?? sessionKey
        let digest = SHA256.hash(data: Data("cloudtune-anon-account:\(seed)".utf8))
        let hex = hexEncoded(digest, uppercase: false)
        return "acct:\(hex)"
    }

    package static func resolveAccountIdentity(
        activeSession: ActiveCloudSession,
        persistedCredential: PersistedRefreshCredential? = nil,
        priorAccountKey: String? = nil
    ) -> (storageKey: String, displayName: String) {
        if let explicitLogin = activeSession.loginName?.nilIfNotDefaultDisplayName
            ?? persistedCredential?.accountName?.nilIfNotDefaultDisplayName {
            return (explicitLogin, explicitLogin)
        }
        if let prior = priorAccountKey?.nilIfNotDefaultDisplayName {
            return (prior, Cloud189Constants.defaultAccountDisplayName)
        }
        if let savedKey = persistedCredential?.accountKey?.nilIfNotDefaultDisplayName {
            return (savedKey, Cloud189Constants.defaultAccountDisplayName)
        }
        let derived = deriveFallbackAccountKey(
            refreshToken: persistedCredential?.refreshToken,
            accessToken: activeSession.accessToken,
            sessionKey: activeSession.sessionKey
        )
        return (derived, Cloud189Constants.defaultAccountDisplayName)
    }

    package static func extractAPIErrorMessage(_ body: String) -> String? {
        guard let data = normalizeBody(body).data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }
        if let resCode = json["res_code"] {
            if let num = intValue(resCode), num != 0 {
                return stringValue(json["res_message"]) ?? stringValue(json["msg"]) ?? stringValue(json["message"]) ?? "189Cloud error \(num)"
            }
            if let str = stringValue(resCode), str != "0" {
                return stringValue(json["res_message"]) ?? stringValue(json["msg"]) ?? stringValue(json["message"]) ?? "189Cloud error \(str)"
            }
        }
        if let errorCode = stringValue(json["errorCode"]) {
            return stringValue(json["errorMsg"]) ?? stringValue(json["msg"]) ?? stringValue(json["message"]) ?? errorCode
        }
        if let code = stringValue(json["code"]), code != "SUCCESS" {
            return stringValue(json["msg"]) ?? stringValue(json["message"]) ?? code
        }
        if let err = stringValue(json["error"]) {
            return stringValue(json["message"]) ?? stringValue(json["msg"]) ?? err
        }
        if json["accessToken"] == nil,
           json["uuid"] == nil,
           json["status"] == nil,
           let resultVal = json["result"] {
            if let num = intValue(resultVal), num != 0 {
                return stringValue(json["msg"])
                    ?? stringValue(json["message"])
                    ?? stringValue(json["res_message"])
                    ?? "189Cloud error \(num)"
            }
            if let str = stringValue(resultVal), str != "0", str.uppercased() != "SUCCESS" {
                return stringValue(json["msg"])
                    ?? stringValue(json["message"])
                    ?? stringValue(json["res_message"])
                    ?? "189Cloud error \(str)"
            }
        }
        return nil
    }

    package static func headerValue(in headers: [String: String], name: String) -> String? {
        if let exact = headers[name]?.trimmedNilIfEmpty {
            return exact
        }
        let target = name.lowercased()
        for (k, v) in headers where k.lowercased() == target {
            if let trimmed = v.trimmedNilIfEmpty {
                return trimmed
            }
        }
        return nil
    }

    package static func parseRetryAfterSeconds(_ headerValue: String?, now: Date = Date()) -> Double? {
        guard let raw = headerValue?.trimmingCharacters(in: .whitespacesAndNewlines),
              !raw.isEmpty else {
            return nil
        }
        if let seconds = Double(raw), seconds.isFinite {
            return seconds >= 0 ? seconds : nil
        }
        let parsedDate: Date? = formatterLock.withLock {
            for formatter in httpDateParseFormatters {
                if let date = formatter.date(from: raw) {
                    return date
                }
            }
            return nil
        }
        guard let parsedDate else { return nil }
        return max(0, parsedDate.timeIntervalSince(now))
    }

    package static func isLoopbackHost(_ host: String?) -> Bool {
        guard let raw = host?.trimmingCharacters(in: CharacterSet(charactersIn: "[]")).lowercased(),
              !raw.isEmpty else {
            return false
        }
        return raw == "127.0.0.1" || raw == "localhost" || raw == "::1"
    }

    package static func normalizeMediaStreamURL(_ url: URL) -> URL {
        guard var comps = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return url
        }
        if comps.scheme?.lowercased() == "http", !isLoopbackHost(comps.host) {
            comps.scheme = "https"
            if comps.port == 80 {
                comps.port = nil
            }
            return comps.url ?? url
        }
        return url
    }

    package static func normalizeMediaStreamURL(_ raw: String) -> URL? {
        let cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "&amp;", with: "&")
        guard !cleaned.isEmpty, let parsed = URL(string: cleaned) else {
            return nil
        }
        return normalizeMediaStreamURL(parsed)
    }

    package static func parseLinkExpirationEpochSeconds(
        _ url: URL,
        safetyMarginSeconds: Double = 60.0
    ) -> Double? {
        guard let comps = URLComponents(url: url, resolvingAgainstBaseURL: false),
              let queryItems = comps.queryItems,
              !queryItems.isEmpty else {
            return nil
        }
        var ossExpiresSeconds: Double?
        var ossDateRaw: String?

        for item in queryItems {
            let key = item.name.lowercased()
            guard let rawVal = item.value?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !rawVal.isEmpty else { continue }
            if key == "expire" || key == "expires" || key == "expired" {
                if let numeric = Double(rawVal), numeric.isFinite, numeric > 0 {
                    let seconds = numeric > 1_000_000_000_000 ? (numeric / 1000.0) : numeric
                    return seconds - safetyMarginSeconds
                }
            } else if key == "x-oss-expires" {
                if let numeric = Double(rawVal), numeric.isFinite, numeric > 0 {
                    ossExpiresSeconds = numeric
                }
            } else if key == "x-oss-date" {
                ossDateRaw = rawVal
            }
        }

        if let ossExpiresSeconds, let ossDateRaw, let baseEpoch = parseOSSDateEpochSeconds(ossDateRaw) {
            return baseEpoch + ossExpiresSeconds - safetyMarginSeconds
        }
        return nil
    }

    package static func isLinkNearExpiry(
        _ url: URL,
        nowEpochSeconds: Double = Date().timeIntervalSince1970,
        safetyMarginSeconds: Double = 60.0
    ) -> Bool {
        guard let effectiveExpiry = parseLinkExpirationEpochSeconds(url, safetyMarginSeconds: safetyMarginSeconds) else {
            return false
        }
        return nowEpochSeconds >= effectiveExpiry
    }

    private static func parseOSSDateEpochSeconds(_ raw: String) -> Double? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        // ISO8601 basic UTC format used by OSS v4 signing: yyyyMMdd'T'HHmmss'Z'
        if trimmed.count == 16, trimmed.hasSuffix("Z") {
            let bytes = Array(trimmed.utf8)
            if bytes[8] == UInt8(ascii: "T") {
                func parseDigits(_ start: Int, _ len: Int) -> Int? {
                    var v = 0
                    for i in start..<(start + len) {
                        let c = bytes[i]
                        guard c >= 48 && c <= 57 else { return nil }
                        v = v * 10 + Int(c - 48)
                    }
                    return v
                }
                if let year = parseDigits(0, 4),
                   let month = parseDigits(4, 2),
                   let day = parseDigits(6, 2),
                   let hour = parseDigits(9, 2),
                   let minute = parseDigits(11, 2),
                   let second = parseDigits(13, 2) {
                    var dc = DateComponents()
                    dc.calendar = Calendar(identifier: .gregorian)
                    dc.timeZone = TimeZone(secondsFromGMT: 0)
                    dc.year = year
                    dc.month = month
                    dc.day = day
                    dc.hour = hour
                    dc.minute = minute
                    dc.second = second
                    if let date = dc.date {
                        return date.timeIntervalSince1970
                    }
                }
            }
        }
        // Fallback: RFC1123 HTTP date (e.g. "Tue, 15 Nov 1994 08:12:31 GMT")
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "en_US_POSIX")
        fmt.timeZone = TimeZone(secondsFromGMT: 0)
        fmt.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
        if let date = fmt.date(from: trimmed) {
            return date.timeIntervalSince1970
        }
        return nil
    }

    package static func isInvalidSessionKeyResponse(statusCode: Int, body: String) -> Bool {
        _ = statusCode
        let cleaned = normalizeBody(body)
        guard !cleaned.isEmpty else { return false }
        if cleaned.hasPrefix("{"),
           let data = cleaned.data(using: .utf8),
           let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            if json["fileListAO"] is [String: Any] || json["fileDownloadUrl"] != nil {
                return false
            }
            let errorFields: [String?] = [
                stringValue(json["errorCode"]),
                stringValue(json["code"]),
                stringValue(json["res_message"]),
                stringValue(json["errorMsg"]),
                stringValue(json["msg"]),
                stringValue(json["message"]),
                stringValue(json["error"])
            ]
            for field in errorFields {
                guard let field else { continue }
                if field.range(of: "InvalidSessionKey", options: .caseInsensitive) != nil
                    || field.range(of: "userSessionBO is null", options: .caseInsensitive) != nil {
                    return true
                }
            }
            return false
        }
        return cleaned.range(of: "InvalidSessionKey", options: .caseInsensitive) != nil
            || cleaned.range(of: "userSessionBO is null", options: .caseInsensitive) != nil
    }

    package static func isInvalidOpenTokenError(_ bodyOrMessage: String) -> Bool {
        let lower = bodyOrMessage.lowercased()
        if lower.contains("userinvalidopentoken")
            || lower.contains("invalidaccesstoken")
            || lower.contains("invalidopentoken")
            || lower.contains("accesstokenexpired")
            || lower.contains("opentokenexpired") {
            return true
        }
        if lower.contains("accesstoken")
            && (lower.contains("invalid")
                || lower.contains("expire")
                || lower.contains("失效")
                || lower.contains("过期")
                || lower.contains("无效")) {
            return true
        }
        return false
    }

    package static func cleanedDisplayTitle(fromFileName fileName: String) -> String {
        let trimmedInput = fileName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedInput.isEmpty else { return "" }

        let lastComponent: String = {
            if let slashIdx = trimmedInput.lastIndex(where: { $0 == "/" || $0 == "\\" }) {
                let tail = String(trimmedInput[trimmedInput.index(after: slashIdx)...]).trimmingCharacters(in: .whitespacesAndNewlines)
                if !tail.isEmpty { return tail }
            }
            return trimmedInput
        }()

        let withoutExt: String = {
            guard let dotIdx = lastComponent.lastIndex(of: "."),
                  dotIdx > lastComponent.startIndex,
                  dotIdx < lastComponent.index(before: lastComponent.endIndex) else {
                return lastComponent
            }
            let ext = String(lastComponent[lastComponent.index(after: dotIdx)...])
            let lowerExt = ext.lowercased()
            let isLikelyExtension: Bool = {
                if lowerExt == "3gp" || lowerExt == "3g2" { return true }
                guard (2...5).contains(ext.count),
                      let first = ext.unicodeScalars.first,
                      CharacterSet.letters.contains(first),
                      first.isASCII else {
                    return false
                }
                return ext.unicodeScalars.allSatisfy { $0.isASCII && CharacterSet.alphanumerics.contains($0) }
            }()
            if isLikelyExtension {
                let candidate = String(lastComponent[..<dotIdx]).trimmingCharacters(in: .whitespacesAndNewlines)
                return candidate.isEmpty ? lastComponent : candidate
            }
            return lastComponent
        }()

        let fullNSRange = NSRange(withoutExt.startIndex..<withoutExt.endIndex, in: withoutExt)
        for regex in trackNumberPrefixRegexes {
            if let match = regex.firstMatch(in: withoutExt, range: fullNSRange),
               let prefixRange = Range(match.range, in: withoutExt) {
                let candidate = String(withoutExt[prefixRange.upperBound...]).trimmingCharacters(in: .whitespacesAndNewlines)
                if !candidate.isEmpty {
                    return candidate
                }
            }
        }
        return withoutExt
    }

    private static let sidecarImageExtensions: Set<String> = ["jpg", "jpeg", "png", "webp"]
    private static let folderCoverStemPriority: [String] = ["cover", "folder", "front", "album", "artwork"]

    private static func splitStemAndExtension(_ fileName: String) -> (stem: String, extLower: String)? {
        let trimmed = fileName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let dotIndex = trimmed.lastIndex(of: "."),
              dotIndex > trimmed.startIndex,
              dotIndex < trimmed.index(before: trimmed.endIndex) else {
            return nil
        }
        let stem = String(trimmed[..<dotIndex]).trimmingCharacters(in: .whitespacesAndNewlines)
        let ext = String(trimmed[trimmed.index(after: dotIndex)...])
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
        guard !stem.isEmpty, !ext.isEmpty, !ext.contains("/"), !ext.contains("\\") else {
            return nil
        }
        return (stem, ext)
    }

    package static func associateSidecarFiles(
        audioFiles: [TrackSummary],
        otherFiles: [TrackSummary]
    ) -> [TrackSummary] {
        guard !audioFiles.isEmpty, !otherFiles.isEmpty else { return audioFiles }

        var exactLrcByStem: [String: String] = [:]
        var lrcIdsByCleanedStem: [String: [String]] = [:]
        var exactImageByStem: [String: String] = [:]

        for file in otherFiles {
            guard let (stem, extLower) = splitStemAndExtension(file.name) else { continue }
            let stemLower = stem.lowercased()
            if extLower == "lrc" {
                if exactLrcByStem[stemLower] == nil {
                    exactLrcByStem[stemLower] = file.id
                }
                let cleanedLower = cleanedDisplayTitle(fromFileName: file.name).lowercased()
                if !cleanedLower.isEmpty {
                    lrcIdsByCleanedStem[cleanedLower, default: []].append(file.id)
                }
            } else if sidecarImageExtensions.contains(extLower) {
                if exactImageByStem[stemLower] == nil {
                    exactImageByStem[stemLower] = file.id
                }
            }
        }

        var audioCountByCleanedStem: [String: Int] = [:]
        audioCountByCleanedStem.reserveCapacity(audioFiles.count)
        for audio in audioFiles {
            let cleanedLower = cleanedDisplayTitle(fromFileName: audio.name).lowercased()
            if !cleanedLower.isEmpty {
                audioCountByCleanedStem[cleanedLower, default: 0] += 1
            }
        }

        let folderCoverId = folderCoverStemPriority.lazy.compactMap { exactImageByStem[$0] }.first

        return audioFiles.map { audio in
            var copy = audio
            let stemLower = splitStemAndExtension(audio.name)?.stem.lowercased()
                ?? audio.name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let cleanedLower = cleanedDisplayTitle(fromFileName: audio.name).lowercased()

            if let exactLrc = exactLrcByStem[stemLower] {
                copy.lyricsFileId = exactLrc
            } else if !cleanedLower.isEmpty,
                      audioCountByCleanedStem[cleanedLower] == 1,
                      let candidates = lrcIdsByCleanedStem[cleanedLower],
                      candidates.count == 1 {
                copy.lyricsFileId = candidates[0]
            }

            if let trackImage = exactImageByStem[stemLower] {
                copy.coverFileId = trackImage
            } else if let folderCoverId {
                copy.coverFileId = folderCoverId
            }
            return copy
        }
    }

    package static func accountBucketHash(for accountId: String) -> String {
        let normalized = accountId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let digest = SHA256.hash(data: Data(normalized.utf8))
        return hexEncoded(digest, uppercase: false)
    }

    package static func sanitizeFileName(_ raw: String) -> String {
        let mapped = String(raw.unicodeScalars.map { forbiddenFileNameCharacters.contains($0) ? "_" : Character($0) })
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if mapped.isEmpty {
            return "track.bin"
        }
        if mapped.allSatisfy({ $0 == "." }) {
            return "_"
        }
        return mapped
    }

    private struct MediaExtensionDescriptor: Sendable {
        enum Kind: Equatable, Sendable {
            case audio(isLossless: Bool)
            case video
        }

        let kind: Kind
        let mimeType: String
    }

    private static let mediaDescriptorsByExtension: [String: MediaExtensionDescriptor] = [
        // Audio formats
        "mp3": .init(kind: .audio(isLossless: false), mimeType: "audio/mpeg"),
        "flac": .init(kind: .audio(isLossless: true), mimeType: "audio/flac"),
        "wav": .init(kind: .audio(isLossless: true), mimeType: "audio/wav"),
        "m4a": .init(kind: .audio(isLossless: false), mimeType: "audio/mp4"),
        "alac": .init(kind: .audio(isLossless: true), mimeType: "audio/mp4"),
        "aac": .init(kind: .audio(isLossless: false), mimeType: "audio/aac"),
        "ogg": .init(kind: .audio(isLossless: false), mimeType: "audio/ogg"),
        "opus": .init(kind: .audio(isLossless: false), mimeType: "audio/opus"),
        "ape": .init(kind: .audio(isLossless: true), mimeType: "audio/x-ape"),
        "wma": .init(kind: .audio(isLossless: false), mimeType: "audio/x-ms-wma"),
        "aiff": .init(kind: .audio(isLossless: true), mimeType: "audio/aiff"),
        "aif": .init(kind: .audio(isLossless: true), mimeType: "audio/aiff"),
        "dsf": .init(kind: .audio(isLossless: true), mimeType: "audio/dsf"),
        "dff": .init(kind: .audio(isLossless: true), mimeType: "audio/dff"),
        // Video formats
        "mp4": .init(kind: .video, mimeType: "video/mp4"),
        "m4v": .init(kind: .video, mimeType: "video/mp4"),
        "mov": .init(kind: .video, mimeType: "video/quicktime"),
        "mkv": .init(kind: .video, mimeType: "video/x-matroska"),
        "webm": .init(kind: .video, mimeType: "video/webm"),
        "avi": .init(kind: .video, mimeType: "video/x-msvideo"),
        "wmv": .init(kind: .video, mimeType: "video/x-ms-wmv"),
        "flv": .init(kind: .video, mimeType: "video/x-flv"),
        "mpeg": .init(kind: .video, mimeType: "video/mpeg"),
        "mpg": .init(kind: .video, mimeType: "video/mpeg")
    ]

    private static func mediaDescriptor(for fileName: String) -> MediaExtensionDescriptor? {
        let trimmed = fileName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let dotIndex = trimmed.lastIndex(of: "."),
              dotIndex < trimmed.index(before: trimmed.endIndex) else {
            return nil
        }
        let ext = trimmed[trimmed.index(after: dotIndex)...]
        guard !ext.contains("/"), !ext.contains("\\") else {
            return nil
        }
        return mediaDescriptorsByExtension[ext.lowercased()]
    }

    package static func isAudioFile(_ name: String) -> Bool {
        if case .audio = mediaDescriptor(for: name)?.kind {
            return true
        }
        return false
    }

    package static func isLosslessAudioFile(_ name: String) -> Bool {
        mediaDescriptor(for: name)?.kind == .audio(isLossless: true)
    }

    package static func isVideoFile(_ name: String) -> Bool {
        mediaDescriptor(for: name)?.kind == .video
    }

    package static func guessMimeType(for fileName: String) -> String {
        mediaDescriptor(for: fileName)?.mimeType ?? "application/octet-stream"
    }

    private static func normalizeBody(_ raw: String) -> String {
        raw.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "\u{feff}", with: "")
    }

    private static func extractXMLTag(_ tag: String, in xml: String) -> String? {
        guard let regex = xmlTagRegexes[tag],
              let match = regex.firstMatch(in: xml, range: NSRange(xml.startIndex..<xml.endIndex, in: xml)) else {
            return nil
        }
        for idx in [1, 2] where match.numberOfRanges > idx {
            if let r = Range(match.range(at: idx), in: xml) {
                let value = String(xml[r]).trimmingCharacters(in: .whitespacesAndNewlines)
                if !value.isEmpty { return value }
            }
        }
        return nil
    }

    static func stringValue(_ any: Any?) -> String? {
        if let s = any as? String {
            let t = s.trimmingCharacters(in: .whitespacesAndNewlines)
            return t.isEmpty ? nil : t
        }
        if let n = any as? NSNumber {
            return n.stringValue
        }
        return nil
    }

    static func intValue(_ any: Any?) -> Int? {
        if let i = any as? Int { return i }
        if let n = any as? NSNumber { return n.intValue }
        if let s = any as? String { return Int(s.trimmingCharacters(in: .whitespacesAndNewlines)) }
        return nil
    }
}
