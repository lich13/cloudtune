import Foundation

package struct CloudHTTPResponse: Sendable {
    package let statusCode: Int
    package let headers: [String: String]
    package let body: Data
    package let finalURL: URL

    package init(statusCode: Int, headers: [String: String] = [:], body: Data, finalURL: URL) {
        self.statusCode = statusCode
        self.headers = headers
        self.body = body
        self.finalURL = finalURL
    }

    package var text: String {
        String(decoding: body, as: UTF8.self)
    }
}

package protocol CloudHTTPTransport: Sendable {
    func send(_ request: URLRequest) async throws -> CloudHTTPResponse
    func importCookies(_ cookies: [HTTPCookie]) async
    func clearCookies() async
}

private final class PerRequestRedirectGuard: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private let initialRequest: URLRequest
    private var _blockedError: CloudTuneError?

    init(initialRequest: URLRequest) {
        self.initialRequest = initialRequest
    }

    var blockedError: CloudTuneError? {
        lock.withLock { _blockedError }
    }

    private func recordBlocked(_ error: CloudTuneError) {
        lock.withLock {
            if _blockedError == nil {
                _blockedError = error
            }
        }
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard let origURL = task.originalRequest?.url ?? initialRequest.url,
              let targetURL = request.url else {
            recordBlocked(.protocolError("重定向地址无效"))
            completionHandler(nil)
            return
        }
        let prevURL = response.url ?? origURL
        let sameOrigin = Cloud189Protocol.isSameOrigin(origURL, targetURL)
            && Cloud189Protocol.isSameOrigin(prevURL, targetURL)
        if sameOrigin {
            completionHandler(request)
            return
        }

        guard Cloud189Protocol.isTrustedTianyiOrigin(targetURL) else {
            recordBlocked(.protocolError("拒绝向非受信域名重定向鉴权请求"))
            completionHandler(nil)
            return
        }

        let isBodyPreservingRedirect = (response.statusCode == 307 || response.statusCode == 308)
        let hadBody = (initialRequest.httpBody != nil)
            || (task.originalRequest?.httpBody != nil)
            || (request.httpBody != nil)
        if isBodyPreservingRedirect && hadBody {
            recordBlocked(.protocolError("拒绝跨源重定向转发鉴权表单请求"))
            completionHandler(nil)
            return
        }

        var sanitized = request
        for sensitiveHeader in CloudHTTPHeaders.sensitiveAuthHeaders {
            sanitized.setValue(nil, forHTTPHeaderField: sensitiveHeader)
        }
        if [301, 302, 303].contains(response.statusCode) {
            sanitized.httpMethod = "GET"
            sanitized.httpBody = nil
            sanitized.setValue(nil, forHTTPHeaderField: "Content-Type")
            sanitized.setValue(nil, forHTTPHeaderField: "Content-Length")
        }
        completionHandler(sanitized)
    }
}

package final class URLSessionCloudHTTPTransport: CloudHTTPTransport, @unchecked Sendable {
    private let lock = NSLock()
    private var session: URLSession
    private var cookieStorage: HTTPCookieStorage

    private static func makeSessionAndCookieStorage() -> (session: URLSession, cookieStorage: HTTPCookieStorage) {
        let config = URLSessionConfiguration.ephemeral
        let storage = config.httpCookieStorage ?? HTTPCookieStorage()
        storage.cookieAcceptPolicy = .always
        config.httpShouldSetCookies = true
        config.httpCookieStorage = storage
        config.timeoutIntervalForRequest = 25
        config.timeoutIntervalForResource = 120
        config.httpAdditionalHeaders = ["User-Agent": Cloud189Constants.desktopBrowserUserAgent]
        return (URLSession(configuration: config), storage)
    }

    package init() {
        let created = Self.makeSessionAndCookieStorage()
        self.session = created.session
        self.cookieStorage = created.cookieStorage
    }

    package func send(_ request: URLRequest) async throws -> CloudHTTPResponse {
        let activeSession = lock.withLock { session }
        let redirectGuard = PerRequestRedirectGuard(initialRequest: request)
        let (data, response) = try await activeSession.data(for: request, delegate: redirectGuard)
        if let blocked = redirectGuard.blockedError {
            throw blocked
        }
        guard let http = response as? HTTPURLResponse else {
            throw CloudTuneError.protocolError("非 HTTP 响应")
        }
        var headers: [String: String] = [:]
        for (k, v) in http.allHeaderFields {
            headers[String(describing: k)] = String(describing: v)
        }
        return CloudHTTPResponse(
            statusCode: http.statusCode,
            headers: headers,
            body: data,
            finalURL: http.url ?? request.url!
        )
    }

    package func importCookies(_ cookies: [HTTPCookie]) async {
        lock.withLock {
            for cookie in cookies {
                let domain = cookie.domain.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: "."))
                let isTianyi = domain == "cloud.189.cn"
                    || domain.hasSuffix(".cloud.189.cn")
                    || domain == "e.189.cn"
                    || domain.hasSuffix(".e.189.cn")
                let isLoopback = domain == "127.0.0.1" || domain == "localhost"
                guard isTianyi || isLoopback else { continue }
                cookieStorage.setCookie(cookie)
                if domain == "cloud.189.cn" || domain.hasSuffix(".cloud.189.cn") {
                    var props = cookie.properties ?? [:]
                    props[.domain] = ".cloud.189.cn"
                    props[.path] = "/"
                    if let shared = HTTPCookie(properties: props) {
                        cookieStorage.setCookie(shared)
                    }
                }
            }
        }
    }

    package func clearCookies() async {
        let oldSession = lock.withLock { () -> URLSession in
            let previous = session
            let created = Self.makeSessionAndCookieStorage()
            cookieStorage = created.cookieStorage
            session = created.session
            return previous
        }
        oldSession.invalidateAndCancel()
    }
}

package struct ProgressiveRestoreResult: Sendable {
    package let payload: Cloud189Protocol.ParsedSessionPayload
    package let epoch: UInt64
    package let initialRootBrowse: FolderBrowsePayload?
    package let tierUsed: Int

    package init(
        payload: Cloud189Protocol.ParsedSessionPayload,
        epoch: UInt64,
        initialRootBrowse: FolderBrowsePayload?,
        tierUsed: Int
    ) {
        self.payload = payload
        self.epoch = epoch
        self.initialRootBrowse = initialRootBrowse
        self.tierUsed = tierUsed
    }
}

package actor Cloud189Client {
    package typealias ProgressiveRestoreResult = CloudTuneCore.ProgressiveRestoreResult

    private struct PendingQrLogin: Sendable {
        let lt: String
        let paramId: String
        let reqId: String
        let uuid: String
        let encryUuid: String
    }

    private struct ResolvedLinkKey: Hashable, Sendable {
        let authCycleId: UInt64
        let fileId: String
    }

    private struct ResolvedLinkEntry: Sendable {
        var gatewayURL: URL
        var edgeURL: URL?
        var effectiveExpiresAtEpochSeconds: Double

        var preferredURL: URL {
            edgeURL ?? gatewayURL
        }

        func matches(_ url: URL) -> Bool {
            gatewayURL == url || edgeURL == url
        }
    }

    private static let maxCachedResolvedLinks = 512

    private let transport: CloudHTTPTransport
    private let sleepSeconds: @Sendable (Double) async throws -> Void
    private let nowEpochSeconds: @Sendable () -> Double
    private var onCredentialRefreshed: (@Sendable (PersistedRefreshCredential, UInt64) async -> Void)?
    package private(set) var activeSession: ActiveCloudSession?
    package private(set) var persistedCredential: PersistedRefreshCredential?
    private var pendingQr: PendingQrLogin?
    private struct InFlightLinkResolution {
        let id: UUID
        var waiters: [UUID: CheckedContinuation<URL, Error>]
        let task: Task<Void, Never>
    }

    private var sessionEpoch: UInt64 = 0
    private var authCycleId: UInt64 = 0
    private var inFlightRenewal: (authCycle: UInt64, failedEpoch: UInt64, task: Task<Void, Error>)?
    private var resolvedLinks: [ResolvedLinkKey: ResolvedLinkEntry] = [:]
    private var resolvedLinkOrder: [ResolvedLinkKey] = []
    private var inFlightLinkResolutions: [ResolvedLinkKey: InFlightLinkResolution] = [:]

    package init(
        transport: CloudHTTPTransport = URLSessionCloudHTTPTransport(),
        sleepSeconds: @escaping @Sendable (Double) async throws -> Void = {
            try await Task.sleep(nanoseconds: UInt64($0 * 1_000_000_000))
        },
        nowEpochSeconds: @escaping @Sendable () -> Double = { Date().timeIntervalSince1970 }
    ) {
        self.transport = transport
        self.sleepSeconds = sleepSeconds
        self.nowEpochSeconds = nowEpochSeconds
    }

    package func setOnCredentialRefreshed(
        _ handler: (@Sendable (PersistedRefreshCredential, UInt64) async -> Void)?
    ) {
        self.onCredentialRefreshed = handler
    }

    package var currentSessionEpoch: UInt64 {
        sessionEpoch
    }

    package var isAuthenticated: Bool {
        activeSession != nil
    }

    package var accountName: String? {
        activeSession?.loginName ?? persistedCredential?.accountName
    }

    package func clearSession(ifEpoch expectedEpoch: UInt64? = nil) async {
        if let expectedEpoch {
            guard sessionEpoch == expectedEpoch else { return }
        }
        sessionEpoch &+= 1
        authCycleId &+= 1
        clearResolvedLinkState()
        inFlightRenewal?.task.cancel()
        inFlightRenewal = nil
        activeSession = nil
        persistedCredential = nil
        pendingQr = nil
        await transport.clearCookies()
    }

    package func invalidateInFlightAuth() {
        sessionEpoch &+= 1
        authCycleId &+= 1
        clearResolvedLinkState()
        inFlightRenewal?.task.cancel()
        inFlightRenewal = nil
        pendingQr = nil
    }

    package func sessionSnapshot(forEpoch expectedEpoch: UInt64?) -> (active: ActiveCloudSession?, persisted: PersistedRefreshCredential?)? {
        if let expectedEpoch, sessionEpoch != expectedEpoch {
            return nil
        }
        return (activeSession, persistedCredential)
    }

    package func importWebCookies(_ cookies: [HTTPCookie]) async {
        await transport.importCookies(cookies)
    }

    package func restoreSessionProgressive(
        _ credential: PersistedRefreshCredential,
        onIntermediateCredentialPersisted: (@Sendable (PersistedRefreshCredential) async -> Void)? = nil
    ) async throws -> ProgressiveRestoreResult {
        let startEpoch = sessionEpoch
        let appId = credential.appId?.trimmedNilIfEmpty ?? Cloud189Constants.appId
        let hasAccessToken = (credential.accessToken?.trimmedNilIfEmpty != nil)
        let hasRefreshToken = (credential.refreshToken?.trimmedNilIfEmpty != nil)

        // Tier 1: Directly probe root folder page 1 with persisted (sessionKey, sessionSecret)
        if let sk = credential.sessionKey?.trimmedNilIfEmpty,
           let ss = credential.sessionSecret?.trimmedNilIfEmpty {
            let probeResp = try await sendSignedGetRaw(
                sessionKey: sk,
                sessionSecret: ss,
                path: "/listFiles.action",
                query: Self.listFilesQuery(folderId: Cloud189Constants.rootFolderId, pageNum: 1)
            )
            guard sessionEpoch == startEpoch else {
                throw CancellationError()
            }
            let probeBody = probeResp.text
            if Cloud189Protocol.isInvalidSessionKeyResponse(statusCode: probeResp.statusCode, body: probeBody) {
                guard hasAccessToken || hasRefreshToken else {
                    throw CloudTuneError.sessionExpired
                }
            } else {
                guard (200..<300).contains(probeResp.statusCode) else {
                    throw CloudTuneError.httpStatus(probeResp.statusCode, "恢复云盘会话请求失败")
                }
                if let apiErr = Cloud189Protocol.extractAPIErrorMessage(probeBody) {
                    throw CloudTuneError.protocolError(apiErr)
                }
                guard let probeData = probeBody.data(using: .utf8),
                      let probeJSON = try? JSONSerialization.jsonObject(with: probeData) as? [String: Any],
                      let firstBlock = probeJSON["fileListAO"] as? [String: Any],
                      firstBlock["count"] != nil || firstBlock["folderList"] != nil || firstBlock["fileList"] != nil else {
                    throw CloudTuneError.protocolError("云盘目录响应缺少合法 fileListAO 结构")
                }
                guard let active = ActiveCloudSession(
                    accessToken: credential.accessToken ?? "",
                    sessionKey: sk,
                    sessionSecret: ss,
                    loginName: credential.accountName
                ) else {
                    throw CloudTuneError.sessionExpired
                }
                let storageKey = active.loginName?.nilIfNotDefaultDisplayName
                    ?? credential.accountKey?.nilIfNotDefaultDisplayName
                    ?? Cloud189Protocol.deriveFallbackAccountKey(
                        refreshToken: credential.refreshToken,
                        accessToken: active.accessToken,
                        sessionKey: active.sessionKey
                    )
                let normalizedCred = PersistedRefreshCredential(
                    refreshToken: credential.refreshToken,
                    accessToken: credential.accessToken,
                    sessionKey: sk,
                    sessionSecret: ss,
                    appId: appId,
                    accountName: active.loginName,
                    accountKey: storageKey
                )
                guard sessionEpoch == startEpoch else {
                    throw CancellationError()
                }
                sessionEpoch &+= 1
                authCycleId &+= 1
                let committedAuthCycle = authCycleId
                self.activeSession = active
                self.persistedCredential = normalizedCred

                var folders: [RemoteFolder] = []
                var audioFiles: [TrackSummary] = []
                var videoFiles: [TrackSummary] = []
                var otherFiles: [TrackSummary] = []
                let firstPageItems = Self.appendFileListPage(
                    block: firstBlock,
                    resolvedFolderPath: Cloud189Constants.rootFolderName,
                    folders: &folders,
                    audioFiles: &audioFiles,
                    videoFiles: &videoFiles,
                    otherFiles: &otherFiles
                )
                var rootBrowse: FolderBrowsePayload?
                if firstPageItems < 1000 {
                    rootBrowse = Self.finalizeFolderBrowsePayload(
                        targetId: Cloud189Constants.rootFolderId,
                        resolvedFolderName: Cloud189Constants.rootFolderName,
                        isRoot: true,
                        folders: folders,
                        audioFiles: audioFiles,
                        videoFiles: videoFiles,
                        otherFiles: otherFiles
                    )
                } else {
                    do {
                        var pageNum = 2
                        while pageNum <= 200 {
                            let nextJSON = try await signedGetJSON(
                                path: "/listFiles.action",
                                query: Self.listFilesQuery(folderId: Cloud189Constants.rootFolderId, pageNum: pageNum)
                            )
                            guard let nextBlock = nextJSON["fileListAO"] as? [String: Any],
                                  nextBlock["count"] != nil || nextBlock["folderList"] != nil || nextBlock["fileList"] != nil else {
                                throw CloudTuneError.protocolError("云盘目录响应缺少 fileListAO 字段")
                            }
                            let added = Self.appendFileListPage(
                                block: nextBlock,
                                resolvedFolderPath: Cloud189Constants.rootFolderName,
                                folders: &folders,
                                audioFiles: &audioFiles,
                                videoFiles: &videoFiles,
                                otherFiles: &otherFiles
                            )
                            if added < 1000 { break }
                            pageNum += 1
                        }
                        rootBrowse = Self.finalizeFolderBrowsePayload(
                            targetId: Cloud189Constants.rootFolderId,
                            resolvedFolderName: Cloud189Constants.rootFolderName,
                            isRoot: true,
                            folders: folders,
                            audioFiles: audioFiles,
                            videoFiles: videoFiles,
                            otherFiles: otherFiles
                        )
                    } catch {
                        if Task.isCancelled || authCycleId != committedAuthCycle {
                            throw CancellationError()
                        }
                        if let ctErr = error as? CloudTuneError, case .sessionExpired = ctErr {
                            throw error
                        }
                        if self.activeSession == nil {
                            throw error
                        }
                        // Page 1 already authenticated the session; defer full directory fetch/retry to browser layer.
                        rootBrowse = nil
                    }
                }
                guard authCycleId == committedAuthCycle, let currentActive = self.activeSession else {
                    throw CancellationError()
                }
                let parsed = Cloud189Protocol.ParsedSessionPayload(
                    activeSession: currentActive,
                    persistedCredential: self.persistedCredential ?? normalizedCred
                )
                return ProgressiveRestoreResult(
                    payload: parsed,
                    epoch: self.sessionEpoch,
                    initialRootBrowse: rootBrowse,
                    tierUsed: 1
                )
            }
        }

        // Tier 2: Exchange persisted accessToken via getSessionForPC.action (0 requests to open.e.189.cn)
        if let at = credential.accessToken?.trimmedNilIfEmpty {
            let resp = try await sendGetSessionByAccessTokenRaw(accessToken: at, appId: appId)
            guard sessionEpoch == startEpoch else {
                throw CancellationError()
            }
            let body = resp.text
            let apiErr = Cloud189Protocol.extractAPIErrorMessage(body)
            let isOpenTokenInvalid = Cloud189Protocol.isInvalidOpenTokenError(body)
                || (apiErr.map(Cloud189Protocol.isInvalidOpenTokenError) == true)
            if isOpenTokenInvalid {
                guard hasRefreshToken else {
                    throw CloudTuneError.sessionExpired
                }
            } else {
                guard (200..<300).contains(resp.statusCode) else {
                    if let apiErr {
                        throw CloudTuneError.protocolError(apiErr)
                    }
                    throw CloudTuneError.httpStatus(resp.statusCode, "会话刷新失败")
                }
                let parsed = try Cloud189Protocol.parseSessionResponse(
                    body,
                    statusCode: resp.statusCode,
                    fallbackAccessToken: at,
                    fallbackRefreshToken: credential.refreshToken ?? "",
                    fallbackAccountName: credential.accountName,
                    fallbackAccountKey: credential.accountKey,
                    appId: appId
                )
                guard sessionEpoch == startEpoch else {
                    throw CancellationError()
                }
                sessionEpoch &+= 1
                authCycleId &+= 1
                let committedEpoch = sessionEpoch
                self.activeSession = parsed.activeSession
                self.persistedCredential = parsed.persistedCredential
                if let updatedCred = parsed.persistedCredential {
                    await onIntermediateCredentialPersisted?(updatedCred)
                    await onCredentialRefreshed?(updatedCred, committedEpoch)
                }
                return ProgressiveRestoreResult(
                    payload: parsed,
                    epoch: committedEpoch,
                    initialRootBrowse: nil,
                    tierUsed: 2
                )
            }
        }

        // Tier 3: Refresh OAuth token via open.e.189.cn (429 Retry-After aware + persist-before-exchange)
        guard let rt = credential.refreshToken?.trimmedNilIfEmpty else {
            throw CloudTuneError.sessionExpired
        }
        let (accessToken, nextRefresh) = try await refreshAccessTokenViaGateway(
            refreshToken: rt,
            appId: appId,
            isStillValid: { self.sessionEpoch == startEpoch }
        )
        guard sessionEpoch == startEpoch else {
            throw CancellationError()
        }
        if let intermediateCred = PersistedRefreshCredential(
            refreshToken: nextRefresh,
            accessToken: accessToken,
            sessionKey: nil,
            sessionSecret: nil,
            appId: appId,
            accountName: credential.accountName,
            accountKey: credential.accountKey
        ) {
            self.persistedCredential = intermediateCred
            await onIntermediateCredentialPersisted?(intermediateCred)
            await onCredentialRefreshed?(intermediateCred, startEpoch)
        }
        guard sessionEpoch == startEpoch else {
            throw CancellationError()
        }
        let parsed = try await exchangeAccessTokenForSession(
            accessToken: accessToken,
            fallbackRefreshToken: nextRefresh,
            fallbackAccountName: credential.accountName,
            fallbackAccountKey: credential.accountKey,
            appId: appId
        )
        guard sessionEpoch == startEpoch else {
            throw CancellationError()
        }
        sessionEpoch &+= 1
        authCycleId &+= 1
        let committedEpoch = sessionEpoch
        self.activeSession = parsed.activeSession
        self.persistedCredential = parsed.persistedCredential
        if let finalCred = parsed.persistedCredential {
            await onCredentialRefreshed?(finalCred, committedEpoch)
        }
        return ProgressiveRestoreResult(
            payload: parsed,
            epoch: committedEpoch,
            initialRootBrowse: nil,
            tierUsed: 3
        )
    }

    package func startQrLogin() async throws -> QrLoginStart {
        let startEpoch = sessionEpoch
        let entryURL = Cloud189Protocol.webLoginEntryURL()
        var initReq = URLRequest(url: entryURL)
        initReq.httpMethod = "GET"
        initReq.setValue(Cloud189Constants.referer, forHTTPHeaderField: "Referer")
        let initResp = try await transport.send(initReq)
        guard sessionEpoch == startEpoch else {
            throw CancellationError()
        }
        guard (200..<300).contains(initResp.statusCode) else {
            throw CloudTuneError.httpStatus(initResp.statusCode, "获取扫码登录页失败")
        }
        let loginParams = try Cloud189Protocol.extractLoginParameters(from: initResp.text)

        var uuidReq = URLRequest(url: URL(string: "\(Cloud189Constants.authURL)/api/logbox/oauth2/getUUID.do")!)
        uuidReq.httpMethod = "POST"
        uuidReq.setValue("application/x-www-form-urlencoded; charset=UTF-8", forHTTPHeaderField: "Content-Type")
        uuidReq.setValue("application/json;charset=UTF-8", forHTTPHeaderField: "Accept")
        uuidReq.setValue(Cloud189Constants.authURL, forHTTPHeaderField: "Referer")
        uuidReq.httpBody = formEncoded([("appId", Cloud189Constants.appId)])

        let uuidResp = try await transport.send(uuidReq)
        guard sessionEpoch == startEpoch else {
            throw CancellationError()
        }
        if let err = Cloud189Protocol.extractAPIErrorMessage(uuidResp.text) {
            throw CloudTuneError.protocolError(err)
        }
        guard (200..<300).contains(uuidResp.statusCode) else {
            throw CloudTuneError.httpStatus(uuidResp.statusCode, "二维码初始化请求失败")
        }
        guard let data = uuidResp.text.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let uuid = Cloud189Protocol.stringValue(json["uuid"]),
              let encryUuid = Cloud189Protocol.stringValue(json["encryuuid"]) else {
            throw CloudTuneError.protocolError("二维码初始化失败")
        }

        self.pendingQr = PendingQrLogin(
            lt: loginParams.lt,
            paramId: loginParams.paramId,
            reqId: loginParams.reqId,
            uuid: uuid,
            encryUuid: encryUuid
        )
        return QrLoginStart(qrContent: uuid, message: "请使用天翼云盘 App 扫码，并在手机端确认登录")
    }

    package func pollQrLogin() async throws -> QrPollResponse {
        guard let pending = pendingQr else {
            throw CloudTuneError.invalidRequest("请先生成二维码，再轮询登录状态")
        }
        let startEpoch = sessionEpoch
        let now = Date()
        var req = URLRequest(url: URL(string: "\(Cloud189Constants.authURL)/api/logbox/oauth2/qrcodeLoginState.do")!)
        req.httpMethod = "POST"
        req.setValue("application/x-www-form-urlencoded; charset=UTF-8", forHTTPHeaderField: "Content-Type")
        req.setValue("application/json;charset=UTF-8", forHTTPHeaderField: "Accept")
        req.setValue(Cloud189Constants.authURL, forHTTPHeaderField: "Referer")
        req.setValue(pending.reqId, forHTTPHeaderField: "Reqid")
        req.setValue(pending.lt, forHTTPHeaderField: "lt")
        req.httpBody = formEncoded([
            ("appId", Cloud189Constants.appId),
            ("clientType", Cloud189Constants.clientType),
            ("returnUrl", Cloud189Constants.returnURL),
            ("paramId", pending.paramId),
            ("uuid", pending.uuid),
            ("encryuuid", pending.encryUuid),
            ("date", Cloud189Protocol.formatQrPollDate(now)),
            ("timeStamp", String(Int64(now.timeIntervalSince1970 * 1000)))
        ])

        let resp = try await transport.send(req)
        guard sessionEpoch == startEpoch else {
            throw CancellationError()
        }
        guard (200..<300).contains(resp.statusCode) else {
            throw CloudTuneError.httpStatus(resp.statusCode, "二维码轮询请求失败")
        }
        var parsed = try Cloud189Protocol.parseQrPollPayload(resp.text, statusCode: resp.statusCode)
        switch parsed.state {
        case .authenticated:
            guard let redirect = parsed.redirectURL else {
                throw CloudTuneError.protocolError("缺少扫码跳转链接")
            }
            let (sessionResult, committedEpoch) = try await exchangeRedirectForSessionWithEpoch(redirectURL: redirect)
            self.pendingQr = nil
            parsed.accountName = sessionResult.activeSession.loginName
            parsed.sessionEpoch = committedEpoch
            return parsed
        case .expired:
            guard sessionEpoch == startEpoch else {
                throw CancellationError()
            }
            self.pendingQr = nil
            return parsed
        case .waitingScan, .waitingConfirm:
            return parsed
        }
    }

    @discardableResult
    package func exchangeRedirectForSessionWithEpoch(
        redirectURL: String
    ) async throws -> (payload: Cloud189Protocol.ParsedSessionPayload, epoch: UInt64) {
        let startEpoch = sessionEpoch
        var comps = URLComponents(string: "\(Cloud189Constants.apiURL)/getSessionForPC.action")!
        comps.queryItems = clientSuffixItems() + [URLQueryItem(name: "redirectURL", value: redirectURL)]
        var req = URLRequest(url: comps.url!)
        req.httpMethod = "POST"
        req.setValue("application/json;charset=UTF-8", forHTTPHeaderField: "Accept")
        req.setValue(Cloud189Constants.referer, forHTTPHeaderField: "Referer")

        let resp = try await transport.send(req)
        guard sessionEpoch == startEpoch else {
            throw CancellationError()
        }
        guard (200..<300).contains(resp.statusCode) else {
            if let err = Cloud189Protocol.extractAPIErrorMessage(resp.text) {
                throw CloudTuneError.protocolError(err)
            }
            throw CloudTuneError.httpStatus(resp.statusCode, "会话兑换失败")
        }
        let parsed = try Cloud189Protocol.parseSessionResponse(
            resp.text,
            statusCode: resp.statusCode
        )
        guard sessionEpoch == startEpoch else {
            throw CancellationError()
        }
        sessionEpoch &+= 1
        authCycleId &+= 1
        inFlightRenewal?.task.cancel()
        inFlightRenewal = nil
        let committedEpoch = sessionEpoch
        self.activeSession = parsed.activeSession
        self.persistedCredential = parsed.persistedCredential
        self.pendingQr = nil
        return (parsed, committedEpoch)
    }

    package func listRemoteFolder(
        folderId: String?,
        folderName: String? = nil,
        folderPath: String? = nil
    ) async throws -> FolderBrowsePayload {
        let isRoot = (folderId == nil || folderId == Cloud189Constants.rootFolderId)
        let targetId = folderId ?? Cloud189Constants.rootFolderId
        let resolvedFolderName: String
        let resolvedFolderPath: String
        if isRoot {
            resolvedFolderName = Cloud189Constants.rootFolderName
            resolvedFolderPath = Cloud189Constants.rootFolderName
        } else {
            let trimmedName = folderName?.trimmedNilIfEmpty
            let trimmedPath = folderPath?.trimmedNilIfEmpty
            let leafFromPath = trimmedPath?.split(separator: "/").last.map(String.init)?.trimmedNilIfEmpty
            resolvedFolderName = trimmedName ?? leafFromPath ?? targetId
            resolvedFolderPath = trimmedPath ?? resolvedFolderName
        }

        var folders: [RemoteFolder] = []
        var audioFiles: [TrackSummary] = []
        var videoFiles: [TrackSummary] = []
        var otherFiles: [TrackSummary] = []

        var pageNum = 1
        while pageNum <= 200 {
            let json = try await signedGetJSON(
                path: "/listFiles.action",
                query: Self.listFilesQuery(folderId: targetId, pageNum: pageNum)
            )
            guard let block = json["fileListAO"] as? [String: Any] else {
                throw CloudTuneError.protocolError("云盘目录响应缺少 fileListAO 字段")
            }
            guard block["count"] != nil || block["folderList"] != nil || block["fileList"] != nil else {
                throw CloudTuneError.protocolError("云盘目录 fileListAO 结构无效")
            }
            let added = Self.appendFileListPage(
                block: block,
                resolvedFolderPath: resolvedFolderPath,
                folders: &folders,
                audioFiles: &audioFiles,
                videoFiles: &videoFiles,
                otherFiles: &otherFiles
            )
            if added < 1000 { break }
            pageNum += 1
        }

        return Self.finalizeFolderBrowsePayload(
            targetId: targetId,
            resolvedFolderName: resolvedFolderName,
            isRoot: isRoot,
            folders: folders,
            audioFiles: audioFiles,
            videoFiles: videoFiles,
            otherFiles: otherFiles
        )
    }

    package func scanMusicLibrary(folderId: String, folderName: String) async throws -> [TrackSummary] {
        try await scanRecursive(folderId: folderId, folderName: folderName, audioOnly: true)
    }

    package func scanAllFiles(folderId: String, folderName: String) async throws -> [TrackSummary] {
        try await scanRecursive(folderId: folderId, folderName: folderName, audioOnly: false)
    }

    package func resolveDownloadURL(fileId: String) async throws -> URL {
        guard activeSession != nil else {
            throw CloudTuneError.unauthenticated
        }
        let key = ResolvedLinkKey(authCycleId: authCycleId, fileId: fileId)
        let now = nowEpochSeconds()
        if let cached = resolvedLinks[key], cached.effectiveExpiresAtEpochSeconds > now {
            return cached.preferredURL
        }
        return try await fetchDownloadURLSingleFlight(key: key)
    }

    package func refreshDownloadURL(fileId: String, failedURL: URL? = nil) async throws -> URL {
        guard activeSession != nil else {
            throw CloudTuneError.unauthenticated
        }
        let key = ResolvedLinkKey(authCycleId: authCycleId, fileId: fileId)
        let now = nowEpochSeconds()
        if let cached = resolvedLinks[key], cached.effectiveExpiresAtEpochSeconds > now {
            if let failedURL, !cached.matches(failedURL) {
                return cached.preferredURL
            }
            resolvedLinks.removeValue(forKey: key)
        }
        return try await fetchDownloadURLSingleFlight(key: key)
    }

    package func recordResolvedEdgeURL(fileId: String, finalURL: URL) {
        guard activeSession != nil else { return }
        let normalizedFinal = Cloud189Protocol.normalizeMediaStreamURL(finalURL)
        let key = ResolvedLinkKey(authCycleId: authCycleId, fileId: fileId)
        guard inFlightLinkResolutions[key] == nil else { return }
        let now = nowEpochSeconds()
        let expiry = Cloud189Protocol.parseLinkExpirationEpochSeconds(normalizedFinal) ?? (now + 300.0)
        guard expiry > now else { return }
        if var existing = resolvedLinks[key] {
            existing.edgeURL = normalizedFinal
            existing.effectiveExpiresAtEpochSeconds = expiry
            storeResolvedLink(existing, for: key)
        } else {
            storeResolvedLink(
                ResolvedLinkEntry(
                    gatewayURL: normalizedFinal,
                    edgeURL: normalizedFinal,
                    effectiveExpiresAtEpochSeconds: expiry
                ),
                for: key
            )
        }
    }

    package func invalidateAllEdgeURLs() {
        for (key, var entry) in resolvedLinks {
            if entry.edgeURL != nil {
                if entry.gatewayURL == entry.edgeURL {
                    resolvedLinks.removeValue(forKey: key)
                    resolvedLinkOrder.removeAll { $0 == key }
                } else {
                    entry.edgeURL = nil
                    resolvedLinks[key] = entry
                }
            }
        }
    }

    private func clearResolvedLinkState() {
        let entries = Array(inFlightLinkResolutions.values)
        inFlightLinkResolutions.removeAll()
        for entry in entries {
            entry.task.cancel()
            for cont in entry.waiters.values {
                cont.resume(throwing: CancellationError())
            }
        }
        resolvedLinks.removeAll()
        resolvedLinkOrder.removeAll()
    }

    private func storeResolvedLink(_ entry: ResolvedLinkEntry, for key: ResolvedLinkKey) {
        if resolvedLinks[key] == nil {
            resolvedLinkOrder.append(key)
            if resolvedLinkOrder.count > Self.maxCachedResolvedLinks {
                let overflow = resolvedLinkOrder.count - Self.maxCachedResolvedLinks
                for oldKey in resolvedLinkOrder.prefix(overflow) {
                    resolvedLinks.removeValue(forKey: oldKey)
                }
                resolvedLinkOrder.removeFirst(overflow)
            }
        }
        resolvedLinks[key] = entry
    }

    private func fetchDownloadURLSingleFlight(key: ResolvedLinkKey) async throws -> URL {
        try Task.checkCancellation()
        let waiterID = UUID()
        let resolved = try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (cont: CheckedContinuation<URL, Error>) in
                attachOrStartLinkResolution(key: key, waiterID: waiterID, continuation: cont)
            }
        } onCancel: {
            Task {
                await self.cancelLinkResolutionWaiter(key: key, waiterID: waiterID)
            }
        }
        guard authCycleId == key.authCycleId, activeSession != nil else {
            throw CancellationError()
        }
        return resolved
    }

    private func attachOrStartLinkResolution(
        key: ResolvedLinkKey,
        waiterID: UUID,
        continuation: CheckedContinuation<URL, Error>
    ) {
        if Task.isCancelled {
            continuation.resume(throwing: CancellationError())
            return
        }
        guard authCycleId == key.authCycleId, activeSession != nil else {
            continuation.resume(throwing: CancellationError())
            return
        }
        let now = nowEpochSeconds()
        if let cached = resolvedLinks[key], cached.effectiveExpiresAtEpochSeconds > now {
            continuation.resume(returning: cached.preferredURL)
            return
        }
        if var existing = inFlightLinkResolutions[key] {
            existing.waiters[waiterID] = continuation
            inFlightLinkResolutions[key] = existing
            return
        }
        let entryID = UUID()
        let task = Task<Void, Never> {
            let result: Result<URL, Error>
            do {
                let url = try await self.performLinkResolutionRequest(key: key)
                result = .success(url)
            } catch {
                result = .failure(error)
            }
            self.completeLinkResolution(key: key, entryID: entryID, result: result)
        }
        inFlightLinkResolutions[key] = InFlightLinkResolution(
            id: entryID,
            waiters: [waiterID: continuation],
            task: task
        )
    }

    private func performLinkResolutionRequest(key: ResolvedLinkKey) async throws -> URL {
        // Callers (CloudTuneViewModel / MediaCacheSession / TransferEngine) manage unified recovery deadlines;
        // avoid layered retry multiplication on getFileDownloadUrl.action.
        let json = try await self.signedGetJSON(
            path: "/getFileDownloadUrl.action",
            query: [("fileId", key.fileId), ("dt", "3"), ("flag", "1")],
            maxTransientRetries: 0
        )
        guard self.authCycleId == key.authCycleId, self.activeSession != nil else {
            throw CancellationError()
        }
        guard let raw = Cloud189Protocol.stringValue(json["fileDownloadUrl"]), !raw.isEmpty else {
            throw CloudTuneError.protocolError("没有获取到文件下载地址")
        }
        guard let url = Cloud189Protocol.normalizeMediaStreamURL(raw) else {
            throw CloudTuneError.protocolError("文件下载地址格式无效")
        }
        return url
    }

    private func completeLinkResolution(
        key: ResolvedLinkKey,
        entryID: UUID,
        result: Result<URL, Error>
    ) {
        guard let active = inFlightLinkResolutions[key], active.id == entryID else { return }
        inFlightLinkResolutions.removeValue(forKey: key)
        let finalResult: Result<URL, Error>
        if authCycleId != key.authCycleId || activeSession == nil {
            finalResult = .failure(CancellationError())
        } else {
            if case let .success(url) = result {
                let now = nowEpochSeconds()
                if let expiry = Cloud189Protocol.parseLinkExpirationEpochSeconds(url), expiry > now {
                    storeResolvedLink(
                        ResolvedLinkEntry(
                            gatewayURL: url,
                            edgeURL: nil,
                            effectiveExpiresAtEpochSeconds: expiry
                        ),
                        for: key
                    )
                }
            }
            finalResult = result
        }
        for cont in active.waiters.values {
            cont.resume(with: finalResult)
        }
    }

    private func cancelLinkResolutionWaiter(key: ResolvedLinkKey, waiterID: UUID) {
        guard var active = inFlightLinkResolutions[key],
              let removed = active.waiters.removeValue(forKey: waiterID) else {
            return
        }
        if active.waiters.isEmpty {
            inFlightLinkResolutions.removeValue(forKey: key)
            active.task.cancel()
        } else {
            inFlightLinkResolutions[key] = active
        }
        removed.resume(throwing: CancellationError())
    }

    private func scanRecursive(folderId: String, folderName: String, audioOnly: Bool) async throws -> [TrackSummary] {
        let maxConcurrentFolders = 4
        var pending: [(id: String, path: String)] = [(folderId, folderName)]
        var pendingIndex = 0
        var inFlight = 0
        var collected: [TrackSummary] = []

        try await withThrowingTaskGroup(of: (subfolders: [(String, String)], tracks: [TrackSummary]).self) { group in
            func scheduleAvailable() throws {
                while inFlight < maxConcurrentFolders && pendingIndex < pending.count {
                    try Task.checkCancellation()
                    let (currId, currPath) = pending[pendingIndex]
                    pendingIndex += 1
                    inFlight += 1
                    let leafName = currPath.split(separator: "/").last.map(String.init) ?? currPath
                    group.addTask {
                        try Task.checkCancellation()
                        let listing = try await self.listRemoteFolder(
                            folderId: currId,
                            folderName: leafName,
                            folderPath: currPath
                        )
                        let subfolders = listing.folders.map { ($0.id, "\(currPath)/\($0.name)") }
                        let rawItems = audioOnly
                            ? listing.audioFiles
                            : (listing.audioFiles + listing.videoFiles + listing.otherFiles)
                        let tracks = rawItems.map { item -> TrackSummary in
                            var copy = item
                            copy.folderPath = currPath
                            return copy
                        }
                        return (subfolders, tracks)
                    }
                }
            }

            try scheduleAvailable()
            while inFlight > 0 {
                guard let result = try await group.next() else {
                    break
                }
                inFlight -= 1
                try Task.checkCancellation()
                pending.append(contentsOf: result.subfolders)
                collected.append(contentsOf: result.tracks)
                try scheduleAvailable()
            }
        }

        collected.sort { lhs, rhs in
            let leftKey = "\(lhs.folderPath)/\(lhs.name)".lowercased()
            let rightKey = "\(rhs.folderPath)/\(rhs.name)".lowercased()
            if leftKey != rightKey {
                return leftKey < rightKey
            }
            if lhs.folderPath != rhs.folderPath {
                return lhs.folderPath < rhs.folderPath
            }
            if lhs.name != rhs.name {
                return lhs.name < rhs.name
            }
            return lhs.id < rhs.id
        }
        return collected
    }

    private static func listFilesQuery(folderId: String, pageNum: Int) -> [(String, String)] {
        [
            ("folderId", folderId),
            ("fileType", "0"),
            ("mediaAttr", "0"),
            ("iconOption", "5"),
            ("pageNum", String(pageNum)),
            ("pageSize", "1000"),
            ("recursive", "0"),
            ("orderBy", "filename"),
            ("descending", "false")
        ]
    }

    private static func appendFileListPage(
        block: [String: Any],
        resolvedFolderPath: String,
        folders: inout [RemoteFolder],
        audioFiles: inout [TrackSummary],
        videoFiles: inout [TrackSummary],
        otherFiles: inout [TrackSummary]
    ) -> Int {
        let count = Cloud189Protocol.intValue(block["count"]) ?? 0
        let rawFolders = (block["folderList"] as? [[String: Any]]) ?? []
        let rawFiles = (block["fileList"] as? [[String: Any]]) ?? []
        if (count == 0 && rawFolders.isEmpty && rawFiles.isEmpty) || (rawFolders.isEmpty && rawFiles.isEmpty) {
            return 0
        }
        for item in rawFolders {
            if let id = Cloud189Protocol.stringValue(item["id"]),
               let name = Cloud189Protocol.stringValue(item["name"]) {
                folders.append(RemoteFolder(
                    id: id,
                    name: name,
                    parentId: Cloud189Protocol.stringValue(item["parentId"])
                ))
            }
        }
        for item in rawFiles {
            if let id = Cloud189Protocol.stringValue(item["id"]),
               let name = Cloud189Protocol.stringValue(item["name"]) {
                let size = UInt64(max(0, Cloud189Protocol.intValue(item["size"]) ?? 0))
                let summary = TrackSummary(
                    id: id,
                    name: name,
                    folderPath: resolvedFolderPath,
                    sizeBytes: size,
                    modifiedAt: Cloud189Protocol.stringValue(item["lastOpTime"])
                )
                if Cloud189Protocol.isAudioFile(name) {
                    audioFiles.append(summary)
                } else if Cloud189Protocol.isVideoFile(name) {
                    videoFiles.append(summary)
                } else {
                    otherFiles.append(summary)
                }
            }
        }
        return rawFolders.count + rawFiles.count
    }

    private static func finalizeFolderBrowsePayload(
        targetId: String,
        resolvedFolderName: String,
        isRoot: Bool,
        folders: [RemoteFolder],
        audioFiles: [TrackSummary],
        videoFiles: [TrackSummary],
        otherFiles: [TrackSummary]
    ) -> FolderBrowsePayload {
        var sortedFolders = folders
        var sortedAudio = audioFiles
        var sortedVideo = videoFiles
        var sortedOther = otherFiles
        sortedFolders.sort { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
        sortedAudio.sort { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
        sortedVideo.sort { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
        sortedOther.sort { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
        sortedAudio = Cloud189Protocol.associateSidecarFiles(audioFiles: sortedAudio, otherFiles: sortedOther)
        return FolderBrowsePayload(
            currentFolderId: targetId,
            currentFolderName: resolvedFolderName,
            parentFolderId: nil,
            isRoot: isRoot,
            folders: sortedFolders,
            audioFiles: sortedAudio,
            videoFiles: sortedVideo,
            otherFiles: sortedOther
        )
    }

    private func sendGetSessionByAccessTokenRaw(
        accessToken: String,
        appId: String
    ) async throws -> CloudHTTPResponse {
        var comps = URLComponents(string: "\(Cloud189Constants.apiURL)/getSessionForPC.action")!
        comps.queryItems = clientSuffixItems() + [
            URLQueryItem(name: "appId", value: appId),
            URLQueryItem(name: "accessToken", value: accessToken)
        ]
        var req = URLRequest(url: comps.url!)
        req.httpMethod = "GET"
        req.setValue("application/json;charset=UTF-8", forHTTPHeaderField: "Accept")
        req.setValue(Cloud189Constants.referer, forHTTPHeaderField: "Referer")
        req.setValue(UUID().uuidString.lowercased(), forHTTPHeaderField: "X-Request-ID")
        return try await transport.send(req)
    }

    private func exchangeAccessTokenForSession(
        accessToken: String,
        fallbackRefreshToken: String,
        fallbackAccountName: String?,
        fallbackAccountKey: String? = nil,
        appId: String = Cloud189Constants.appId
    ) async throws -> Cloud189Protocol.ParsedSessionPayload {
        let resp = try await sendGetSessionByAccessTokenRaw(accessToken: accessToken, appId: appId)
        guard (200..<300).contains(resp.statusCode) else {
            if let err = Cloud189Protocol.extractAPIErrorMessage(resp.text) {
                throw CloudTuneError.protocolError(err)
            }
            throw CloudTuneError.httpStatus(resp.statusCode, "会话刷新失败")
        }
        return try Cloud189Protocol.parseSessionResponse(
            resp.text,
            statusCode: resp.statusCode,
            fallbackAccessToken: accessToken,
            fallbackRefreshToken: fallbackRefreshToken,
            fallbackAccountName: fallbackAccountName,
            fallbackAccountKey: fallbackAccountKey,
            appId: appId
        )
    }

    private func refreshAccessTokenViaGateway(
        refreshToken: String,
        appId: String,
        isStillValid: () -> Bool
    ) async throws -> (accessToken: String, nextRefreshToken: String) {
        var lastResp: CloudHTTPResponse?
        for attempt in 0..<2 {
            var req = URLRequest(url: URL(string: "\(Cloud189Constants.authURL)/api/oauth2/refreshToken.do")!)
            req.httpMethod = "POST"
            req.setValue("application/x-www-form-urlencoded; charset=UTF-8", forHTTPHeaderField: "Content-Type")
            req.setValue("application/json;charset=UTF-8", forHTTPHeaderField: "Accept")
            req.setValue(Cloud189Constants.authReferer, forHTTPHeaderField: "Referer")
            req.setValue(Cloud189Constants.authOrigin, forHTTPHeaderField: "Origin")
            req.httpBody = formEncoded([
                ("clientId", appId),
                ("refreshToken", refreshToken),
                ("grantType", "refresh_token"),
                ("format", "json")
            ])

            let resp = try await transport.send(req)
            guard isStillValid() else {
                throw CancellationError()
            }
            if resp.statusCode == 429 {
                let retryHeader = Cloud189Protocol.headerValue(in: resp.headers, name: "Retry-After")
                if attempt == 0,
                   let retryAfter = Cloud189Protocol.parseRetryAfterSeconds(retryHeader),
                   retryAfter > 0 && retryAfter <= 5.0 {
                    try await sleepSeconds(retryAfter)
                    guard isStillValid() else {
                        throw CancellationError()
                    }
                    continue
                }
                throw CloudTuneError.httpStatus(
                    429,
                    "刷新登录态触发限流，已保留本地凭据；请稍后重试或使用官方网页登录恢复"
                )
            }
            lastResp = resp
            break
        }

        guard let resp = lastResp else {
            throw CloudTuneError.httpStatus(
                429,
                "刷新登录态触发限流，已保留本地凭据；请稍后重试或使用官方网页登录恢复"
            )
        }
        if let err = Cloud189Protocol.extractAPIErrorMessage(resp.text) {
            throw CloudTuneError.protocolError(err)
        }
        guard (200..<300).contains(resp.statusCode) else {
            throw CloudTuneError.httpStatus(resp.statusCode, "刷新登录态请求失败")
        }
        guard let data = resp.text.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let accessToken = Cloud189Protocol.stringValue(json["accessToken"]),
              !accessToken.isEmpty else {
            throw CloudTuneError.protocolError("刷新登录态失败，未拿到 accessToken")
        }
        let nextRefresh = Cloud189Protocol.stringValue(json["refreshToken"]) ?? refreshToken
        return (accessToken, nextRefresh)
    }

    private func sendSignedGetRaw(
        sessionKey: String,
        sessionSecret: String,
        path: String,
        query: [(String, String)]
    ) async throws -> CloudHTTPResponse {
        var comps = URLComponents(string: "\(Cloud189Constants.apiURL)\(path)")!
        comps.queryItems = clientSuffixItems() + query.map { URLQueryItem(name: $0.0, value: $0.1) }
        let url = comps.url!
        let dateHeader = Cloud189Protocol.formatHTTPDate()
        let (_, signature) = try Cloud189Protocol.computeSignature(
            sessionKey: sessionKey,
            sessionSecret: sessionSecret,
            method: "GET",
            urlString: url.absoluteString,
            dateHeader: dateHeader
        )

        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        req.setValue("application/json;charset=UTF-8", forHTTPHeaderField: "Accept")
        req.setValue(Cloud189Constants.referer, forHTTPHeaderField: "Referer")
        req.setValue(dateHeader, forHTTPHeaderField: "Date")
        req.setValue(sessionKey, forHTTPHeaderField: "SessionKey")
        req.setValue(UUID().uuidString.lowercased(), forHTTPHeaderField: "X-Request-ID")
        req.setValue(signature, forHTTPHeaderField: "Signature")
        return try await transport.send(req)
    }

    private func renewSessionSingleFlight(
        failedEpoch: UInt64,
        authCycle: UInt64,
        failedSession: ActiveCloudSession
    ) async throws {
        guard authCycleId == authCycle else {
            throw CancellationError()
        }
        guard activeSession != nil else {
            throw CloudTuneError.unauthenticated
        }
        if sessionEpoch != failedEpoch {
            return
        }
        if let existing = inFlightRenewal,
           existing.authCycle == authCycle,
           existing.failedEpoch == failedEpoch {
            try await existing.task.value
            guard authCycleId == authCycle else {
                throw CancellationError()
            }
            return
        }

        let renewalTask = Task<Void, Error> {
            try await self.performRuntimeSessionRenewal(
                failedEpoch: failedEpoch,
                authCycle: authCycle,
                failedSession: failedSession
            )
        }
        inFlightRenewal = (authCycle: authCycle, failedEpoch: failedEpoch, task: renewalTask)
        do {
            try await renewalTask.value
            if inFlightRenewal?.authCycle == authCycle && inFlightRenewal?.failedEpoch == failedEpoch {
                inFlightRenewal = nil
            }
            guard authCycleId == authCycle else {
                throw CancellationError()
            }
        } catch {
            if inFlightRenewal?.authCycle == authCycle && inFlightRenewal?.failedEpoch == failedEpoch {
                inFlightRenewal = nil
            }
            throw error
        }
    }

    private func performRuntimeSessionRenewal(
        failedEpoch: UInt64,
        authCycle: UInt64,
        failedSession: ActiveCloudSession
    ) async throws {
        guard authCycleId == authCycle, sessionEpoch == failedEpoch, activeSession != nil else {
            if authCycleId != authCycle {
                throw CancellationError()
            }
            return
        }
        let fallbackCred = persistedCredential
        let appId = fallbackCred?.appId?.trimmedNilIfEmpty ?? Cloud189Constants.appId
        let candidateAccess = failedSession.accessToken.trimmedNilIfEmpty
            ?? fallbackCred?.accessToken?.trimmedNilIfEmpty
        let candidateRefresh = fallbackCred?.refreshToken?.trimmedNilIfEmpty
        let accountName = failedSession.loginName ?? fallbackCred?.accountName
        let accountKey = fallbackCred?.accountKey

        guard candidateAccess != nil || candidateRefresh != nil else {
            throw CloudTuneError.sessionExpired
        }

        if let at = candidateAccess {
            let resp = try await sendGetSessionByAccessTokenRaw(accessToken: at, appId: appId)
            guard authCycleId == authCycle, sessionEpoch == failedEpoch else {
                throw CancellationError()
            }
            let body = resp.text
            let apiErr = Cloud189Protocol.extractAPIErrorMessage(body)
            let isOpenTokenInvalid = Cloud189Protocol.isInvalidOpenTokenError(body)
                || (apiErr.map(Cloud189Protocol.isInvalidOpenTokenError) == true)
            if !isOpenTokenInvalid {
                guard (200..<300).contains(resp.statusCode) else {
                    if let apiErr {
                        throw CloudTuneError.protocolError(apiErr)
                    }
                    throw CloudTuneError.httpStatus(resp.statusCode, "会话刷新失败")
                }
                let refreshed = try Cloud189Protocol.parseSessionResponse(
                    body,
                    statusCode: resp.statusCode,
                    fallbackAccessToken: at,
                    fallbackRefreshToken: candidateRefresh ?? "",
                    fallbackAccountName: accountName,
                    fallbackAccountKey: accountKey,
                    appId: appId
                )
                guard authCycleId == authCycle, sessionEpoch == failedEpoch else {
                    throw CancellationError()
                }
                sessionEpoch &+= 1
                let committedEpoch = sessionEpoch
                self.activeSession = refreshed.activeSession
                self.persistedCredential = refreshed.persistedCredential
                if let cred = refreshed.persistedCredential {
                    await onCredentialRefreshed?(cred, committedEpoch)
                }
                return
            }
            guard candidateRefresh != nil else {
                throw CloudTuneError.sessionExpired
            }
        }

        guard let rt = candidateRefresh else {
            throw CloudTuneError.sessionExpired
        }
        let (newAccess, nextRefresh) = try await refreshAccessTokenViaGateway(
            refreshToken: rt,
            appId: appId,
            isStillValid: { self.authCycleId == authCycle && self.sessionEpoch == failedEpoch }
        )
        guard authCycleId == authCycle, sessionEpoch == failedEpoch else {
            throw CancellationError()
        }
        if let intermediateCred = PersistedRefreshCredential(
            refreshToken: nextRefresh,
            accessToken: newAccess,
            sessionKey: nil,
            sessionSecret: nil,
            appId: appId,
            accountName: accountName,
            accountKey: accountKey
        ) {
            self.persistedCredential = intermediateCred
            await onCredentialRefreshed?(intermediateCred, failedEpoch)
        }
        guard authCycleId == authCycle, sessionEpoch == failedEpoch else {
            throw CancellationError()
        }
        let refreshed = try await exchangeAccessTokenForSession(
            accessToken: newAccess,
            fallbackRefreshToken: nextRefresh,
            fallbackAccountName: accountName,
            fallbackAccountKey: accountKey,
            appId: appId
        )
        guard authCycleId == authCycle, sessionEpoch == failedEpoch else {
            throw CancellationError()
        }
        sessionEpoch &+= 1
        let committedEpoch = sessionEpoch
        self.activeSession = refreshed.activeSession
        self.persistedCredential = refreshed.persistedCredential
        if let cred = refreshed.persistedCredential {
            await onCredentialRefreshed?(cred, committedEpoch)
        }
    }

    private func signedGetJSON(
        path: String,
        query: [(String, String)],
        maxTransientRetries: Int = 2
    ) async throws -> [String: Any] {
        let deadline = ContinuousClock.now + .seconds(RecoveryRetryPolicy.defaultApiDeadlineSeconds)
        var didRenewSession = false
        var transientAttempt = 0

        while true {
            try Task.checkCancellation()
            guard let session = activeSession else {
                throw CloudTuneError.unauthenticated
            }
            let requestEpoch = sessionEpoch
            let requestAuthCycle = authCycleId
            let resp: CloudHTTPResponse
            do {
                resp = try await sendSignedGetRaw(
                    sessionKey: session.sessionKey,
                    sessionSecret: session.sessionSecret,
                    path: path,
                    query: query
                )
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                transientAttempt += 1
                let remaining = ContinuousClock.now.duration(to: deadline)
                let remMs = Int(EMARateMeter.durationSeconds(remaining) * 1000.0)
                if transientAttempt <= maxTransientRetries,
                   let waitMs = RecoveryRetryPolicy.backoffDelayMilliseconds(
                       attempt: transientAttempt,
                       baseMs: 250,
                       maxMs: 2_000,
                       remainingDeadlineMs: remMs
                   ) {
                    try await Task.sleep(for: .milliseconds(waitMs))
                    continue
                }
                throw error
            }

            guard authCycleId == requestAuthCycle else {
                throw CancellationError()
            }
            let body = resp.text
            if Cloud189Protocol.isInvalidSessionKeyResponse(statusCode: resp.statusCode, body: body) {
                if !didRenewSession {
                    didRenewSession = true
                    try await renewSessionSingleFlight(
                        failedEpoch: requestEpoch,
                        authCycle: requestAuthCycle,
                        failedSession: session
                    )
                    continue
                }
                throw CloudTuneError.sessionExpired
            }
            if RecoveryRetryPolicy.retryableTransientStatusCodes.contains(resp.statusCode) {
                transientAttempt += 1
                let remaining = ContinuousClock.now.duration(to: deadline)
                let remMs = Int(EMARateMeter.durationSeconds(remaining) * 1000.0)
                let retryAfter = resp.statusCode == 429
                    ? RecoveryRetryPolicy.parseRetryAfterSeconds(from: resp.headers)
                    : nil
                if transientAttempt <= maxTransientRetries,
                   let waitMs = RecoveryRetryPolicy.backoffDelayMilliseconds(
                       attempt: transientAttempt,
                       baseMs: 300,
                       maxMs: 3_000,
                       retryAfterSeconds: retryAfter,
                       remainingDeadlineMs: remMs
                   ) {
                    try await Task.sleep(for: .milliseconds(waitMs))
                    continue
                }
            }
            if let err = Cloud189Protocol.extractAPIErrorMessage(body) {
                throw CloudTuneError.protocolError(err)
            }
            guard (200..<300).contains(resp.statusCode) else {
                throw CloudTuneError.httpStatus(resp.statusCode, "读取天翼云盘接口失败")
            }
            guard let data = body.data(using: .utf8),
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                throw CloudTuneError.protocolError("读取天翼云盘接口失败 (HTTP \(resp.statusCode))")
            }
            return json
        }
    }

    private func clientSuffixItems() -> [URLQueryItem] {
        let r1 = Int.random(in: 0..<100_000)
        let r2 = Int64.random(in: 0..<10_000_000_000)
        return [
            URLQueryItem(name: "clientType", value: Cloud189Constants.pcClient),
            URLQueryItem(name: "version", value: Cloud189Constants.version),
            URLQueryItem(name: "channelId", value: Cloud189Constants.channelId),
            URLQueryItem(name: "rand", value: "\(r1)_\(r2)")
        ]
    }

    private func formEncoded(_ pairs: [(String, String)]) -> Data {
        var comps = URLComponents()
        comps.queryItems = pairs.map { URLQueryItem(name: $0.0, value: $0.1) }
        return Data((comps.percentEncodedQuery ?? "").utf8)
    }
}
