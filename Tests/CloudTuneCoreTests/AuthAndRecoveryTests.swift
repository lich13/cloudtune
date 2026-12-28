import CloudTuneCore
import Darwin
import Foundation
import Testing

private actor ScriptedCloudTransport: CloudHTTPTransport {
    typealias Handler = @Sendable (URLRequest, Int) async throws -> CloudHTTPResponse

    private let handler: Handler
    private var totalCalls = 0
    private var callsByPath: [String: Int] = [:]
    private var recordedRequests: [URLRequest] = []

    init(handler: @escaping Handler) {
        self.handler = handler
    }

    func send(_ request: URLRequest) async throws -> CloudHTTPResponse {
        totalCalls += 1
        let path = request.url?.path ?? ""
        callsByPath[path, default: 0] += 1
        recordedRequests.append(request)
        let callIndex = totalCalls
        return try await handler(request, callIndex)
    }

    func importCookies(_ cookies: [HTTPCookie]) async {}
    func clearCookies() async {}

    func count(forPathContaining needle: String) -> Int {
        callsByPath.reduce(0) { acc, pair in
            pair.key.contains(needle) ? acc + pair.value : acc
        }
    }

    func requests(forPathContaining needle: String) -> [URLRequest] {
        recordedRequests.filter { ($0.url?.path ?? "").contains(needle) }
    }
}

@Suite("v1.3 Auth, File Credential Backend, Progressive Session Recovery & Sidecar Tests", .timeLimit(.minutes(3)))
struct AuthAndRecoveryTests {
    @Test("MacFileCredentialBackend enforces 0700/0600 POSIX permissions, atomic overwrite, backup exclusion, and verified delete")
    func verifyMacFileCredentialBackendPermissionsAndAtomicity() throws {
        let defaultBackend = MacFileCredentialBackend()
        #expect(defaultBackend.authDirectory.path.contains("/com.gosu.cloudtune/auth"))
        #expect(!defaultBackend.authDirectory.path.contains(FileManager.default.temporaryDirectory.path))

        let tempRoot = FileManager.default.temporaryDirectory
            .appendingPathComponent("cloudtune-auth-test-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tempRoot) }

        let backend = MacFileCredentialBackend(rootDirectory: tempRoot)
        #expect(backend.readCredential() == .notFound)

        let credV1 = try #require(PersistedRefreshCredential(
            refreshToken: "rt_v1",
            accessToken: "at_v1",
            sessionKey: "sk_v1",
            sessionSecret: "ss_v1",
            appId: "8025431004",
            accountName: "alice@example.invalid",
            accountKey: "acct_alice"
        ))
        try backend.saveCredential(credV1)
        #expect(backend.readCredential() == .found(credV1))

        var dirStat = stat()
        #expect(Darwin.lstat(backend.authDirectory.path, &dirStat) == 0)
        #expect((Int(dirStat.st_mode) & 0o777) == 0o700)

        var fileStat = stat()
        #expect(Darwin.lstat(backend.credentialFileURL.path, &fileStat) == 0)
        #expect((Int(fileStat.st_mode) & 0o777) == 0o600)

        let dirRes = try backend.authDirectory.resourceValues(forKeys: [.isExcludedFromBackupKey])
        #expect(dirRes.isExcludedFromBackup == true)

        // Atomic overwrite with v2 leaves zero .tmp siblings and preserves 0600 across fresh backend instance
        let credV2 = credV1.withAccountKey("acct_alice_v2")
        #expect(credV2.refreshToken == "rt_v1")
        #expect(credV2.accessToken == "at_v1")
        #expect(credV2.sessionKey == "sk_v1")
        #expect(credV2.sessionSecret == "ss_v1")
        #expect(credV2.appId == "8025431004")
        #expect(credV2.accountName == "alice@example.invalid")
        #expect(credV2.accountKey == "acct_alice_v2")

        try backend.saveCredential(credV2)
        let children = try FileManager.default.contentsOfDirectory(atPath: backend.authDirectory.path)
        #expect(children == ["session-credential.json"])
        #expect(Darwin.lstat(backend.credentialFileURL.path, &fileStat) == 0)
        #expect((Int(fileStat.st_mode) & 0o777) == 0o600)

        let reloadedBackend = MacFileCredentialBackend(rootDirectory: tempRoot)
        #expect(reloadedBackend.readCredential() == .found(credV2))

        // Permission denied (0000) maps to .deniedOrFailed when non-root
        if geteuid() != 0 {
            _ = Darwin.chmod(backend.credentialFileURL.path, mode_t(0o000))
            if case let .deniedOrFailed(code) = reloadedBackend.readCredential() {
                #expect(code == EACCES || code == EPERM)
            } else {
                Issue.record("Expected .deniedOrFailed on 0000 credential file")
            }
            _ = Darwin.chmod(backend.credentialFileURL.path, mode_t(0o600))
        }

        // Corrupted JSON maps to .notFound
        try Data("{broken".utf8).write(to: backend.credentialFileURL)
        #expect(reloadedBackend.readCredential() == .notFound)

        try backend.deleteCredentialVerified()
        #expect(backend.readCredential() == .notFound)
        try backend.deleteCredentialVerified() // idempotent on ENOENT

        #if DEBUG
        let mem = InMemoryKeychainBackend(credV1, simulatedDeleteError: CloudTuneError.storageError("disk locked"))
        var machine = CredentialStateMachine()
        _ = machine.load(isInteractiveGUI: true, backend: mem)
        #expect(machine.cachedCredential == credV1)
        #expect(throws: CloudTuneError.self) {
            try machine.clearVerified(backend: mem)
        }
        #expect(machine.cachedCredential == credV1)
        mem.setDeleteError(nil)
        try machine.clearVerified(backend: mem)
        #expect(machine.cachedCredential == nil)
        #expect(mem.readCredential() == .notFound)
        #endif
    }

    @Test("PersistedRefreshCredential backward compatibility, empty rejection, XML persistence, and Tier 1 zero-gateway restore")
    func verifyXmlPersistenceAndTier1ZeroGatewayRestore() async throws {
        #expect(PersistedRefreshCredential(refreshToken: "", accountName: "x") == nil)
        #expect(PersistedRefreshCredential(sessionKey: "sk_only", sessionSecret: "", accountName: "x") == nil)

        let legacyData = Data(#"{"refreshToken":"rt_legacy_only","accountName":"legacy@example.invalid"}"#.utf8)
        let legacyDecoded = try JSONDecoder().decode(PersistedRefreshCredential.self, from: legacyData)
        #expect(legacyDecoded.refreshToken == "rt_legacy_only")
        #expect(legacyDecoded.sessionKey == nil)

        #expect(throws: DecodingError.self) {
            _ = try JSONDecoder().decode(PersistedRefreshCredential.self, from: Data(#"{"accountName":"nobody"}"#.utf8))
        }

        let xmlBody = """
        <?xml version="1.0" encoding="UTF-8"?>
        <userSession>
          <loginName>xml_user@example.invalid</loginName>
          <sessionKey>sk_xml_tier1</sessionKey>
          <sessionSecret>ss_xml_tier1</sessionSecret>
        </userSession>
        """
        let parsedXML = try Cloud189Protocol.parseSessionResponse(xmlBody, statusCode: 200)
        let xmlCred = try #require(parsedXML.persistedCredential)
        #expect(xmlCred.refreshToken == nil)
        #expect(xmlCred.accessToken == nil)
        #expect(xmlCred.sessionKey == "sk_xml_tier1")
        #expect(xmlCred.sessionSecret == "ss_xml_tier1")
        #expect(xmlCred.appId == Cloud189Constants.appId)

        let tempRoot = FileManager.default.temporaryDirectory
            .appendingPathComponent("cloudtune-xml-t1-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tempRoot) }
        let fileBackend = MacFileCredentialBackend(rootDirectory: tempRoot)
        try fileBackend.saveCredential(xmlCred)
        guard case let .found(diskCred) = MacFileCredentialBackend(rootDirectory: tempRoot).readCredential() else {
            Issue.record("Expected persisted XML credential on disk")
            return
        }

        let transport = ScriptedCloudTransport { req, _ in
            let url = req.url!
            if url.path.contains("listFiles.action") {
                let body = """
                {"res_code":0,"fileListAO":{"count":2,"folderList":[{"id":"f_music","name":"Music"}],"fileList":[{"id":"a1","name":"01. Aria.flac","size":4096},{"id":"l1","name":"Aria.lrc","size":128},{"id":"c1","name":"cover.jpg","size":512}]}}
                """
                return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
            }
            throw CloudTuneError.protocolError("Unexpected request to \(url)")
        }
        let client = Cloud189Client(transport: transport)
        let result = try await client.restoreSessionProgressive(diskCred)
        #expect(result.tierUsed == 1)
        #expect(await transport.count(forPathContaining: "refreshToken.do") == 0)
        #expect(await transport.count(forPathContaining: "getSessionForPC.action") == 0)
        #expect(await transport.count(forPathContaining: "listFiles.action") == 1)
        let rootBrowse = try #require(result.initialRootBrowse)
        #expect(rootBrowse.isRoot == true)
        #expect(rootBrowse.folders.map(\.id) == ["f_music"])
        #expect(rootBrowse.audioFiles.first?.lyricsFileId == "l1")
        #expect(rootBrowse.audioFiles.first?.coverFileId == "c1")

        // HTML 200 login redirect page or 502 on Tier 1 MUST throw without downgrading to Tier 2/3
        let fullCred = try #require(PersistedRefreshCredential(
            refreshToken: "rt_keep",
            accessToken: "at_keep",
            sessionKey: "sk_valid",
            sessionSecret: "ss_valid",
            accountName: "user@example.invalid"
        ))
        let html200Transport = ScriptedCloudTransport { req, _ in
            CloudHTTPResponse(statusCode: 200, body: Data("<html>login</html>".utf8), finalURL: req.url!)
        }
        let htmlClient = Cloud189Client(transport: html200Transport)
        await #expect(throws: CloudTuneError.self) {
            _ = try await htmlClient.restoreSessionProgressive(fullCred)
        }
        #expect(await html200Transport.count(forPathContaining: "getSessionForPC.action") == 0)
        #expect(await html200Transport.count(forPathContaining: "refreshToken.do") == 0)
    }

    @Test("Tier 1 -> Tier 2 -> Tier 3 progressive degradation and Tier 3 persist-before-exchange protection")
    func verifyProgressiveTierDegradationAndPersistBeforeExchange() async throws {
        // Case A: Tier 1 returns InvalidSessionKey -> Tier 2 exchanges accessToken (0 calls to open.e.189.cn)
        let cred12 = try #require(PersistedRefreshCredential(
            refreshToken: "rt_keep_12",
            accessToken: "at_valid_12",
            sessionKey: "sk_expired_12",
            sessionSecret: "ss_expired_12",
            accountName: "tier2@example.invalid",
            accountKey: "acct_tier2"
        ))
        let tier2Transport = ScriptedCloudTransport { req, _ in
            let url = req.url!
            if url.path.contains("listFiles.action") {
                return CloudHTTPResponse(statusCode: 400, body: Data("InvalidSessionKey".utf8), finalURL: url)
            }
            if url.path.contains("getSessionForPC.action") {
                let body = #"{"res_code":0,"loginName":"tier2@example.invalid","sessionKey":"sk_fresh_2","sessionSecret":"ss_fresh_2"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
            }
            throw CloudTuneError.protocolError("Unexpected URL \(url)")
        }
        actor SavedBox {
            var items: [PersistedRefreshCredential] = []
            func append(_ c: PersistedRefreshCredential) { items.append(c) }
        }
        let savedTier2 = SavedBox()
        let tier2Client = Cloud189Client(transport: tier2Transport)
        let res2 = try await tier2Client.restoreSessionProgressive(cred12) { cred in
            await savedTier2.append(cred)
        }
        #expect(res2.tierUsed == 2)
        #expect(res2.initialRootBrowse == nil)
        #expect(await tier2Transport.count(forPathContaining: "refreshToken.do") == 0)
        #expect(res2.payload.activeSession.sessionKey == "sk_fresh_2")
        #expect(await savedTier2.items.last?.refreshToken == "rt_keep_12")
        #expect(await savedTier2.items.last?.sessionKey == "sk_fresh_2")

        // Case B: Tier 1 InvalidSessionKey -> Tier 2 UserInvalidOpenToken -> Tier 3 refreshToken.do (Step 2 fails first!)
        let cred123 = try #require(PersistedRefreshCredential(
            refreshToken: "rt_seed_old",
            accessToken: "at_expired_old",
            sessionKey: "sk_expired_old",
            sessionSecret: "ss_expired_old",
            accountName: "tier3@example.invalid",
            accountKey: "acct_tier3"
        ))
        actor Step2Gate {
            var failStep2 = true
            func shouldFail() -> Bool { failStep2 }
            func allowStep2() { failStep2 = false }
        }
        let gate = Step2Gate()
        let tier3Transport = ScriptedCloudTransport { req, _ in
            let url = req.url!
            let query = url.query ?? ""
            if url.path.contains("listFiles.action") {
                return CloudHTTPResponse(statusCode: 200, body: Data("userSessionBO is null".utf8), finalURL: url)
            }
            if url.path.contains("getSessionForPC.action") {
                if query.contains("accessToken=at_expired_old") {
                    let err = #"{"errorCode":"UserInvalidOpenToken","errorMsg":"open token invalid"}"#
                    return CloudHTTPResponse(statusCode: 400, body: Data(err.utf8), finalURL: url)
                }
                if await gate.shouldFail() {
                    throw URLError(.networkConnectionLost)
                }
                let body = #"{"res_code":0,"loginName":"tier3@example.invalid","sessionKey":"sk_rotated_ok","sessionSecret":"ss_rotated_ok"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
            }
            if url.path.contains("refreshToken.do") {
                let body = #"{"result":0,"accessToken":"at_rotated_new","refreshToken":"rt_rotated_new"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
            }
            throw CloudTuneError.protocolError("Unexpected URL \(url)")
        }

        let persistedIntermediate = SavedBox()
        let tier3Client = Cloud189Client(transport: tier3Transport)
        await #expect(throws: URLError.self) {
            _ = try await tier3Client.restoreSessionProgressive(cred123) { cred in
                await persistedIntermediate.append(cred)
            }
        }
        // Verify auth headers on refreshToken.do AND persist-before-exchange captured rotated tokens!
        let refreshReqs = await tier3Transport.requests(forPathContaining: "refreshToken.do")
        #expect(refreshReqs.count == 1)
        #expect(refreshReqs.first?.value(forHTTPHeaderField: "Origin") == Cloud189Constants.authOrigin)
        #expect(refreshReqs.first?.value(forHTTPHeaderField: "Referer") == Cloud189Constants.authReferer)

        let savedAfterStep1 = try #require(await persistedIntermediate.items.last)
        #expect(savedAfterStep1.refreshToken == "rt_rotated_new")
        #expect(savedAfterStep1.accessToken == "at_rotated_new")
        #expect(savedAfterStep1.accountKey == "acct_tier3")
        #expect(await tier3Client.persistedCredential == savedAfterStep1)

        // Next boot uses savedAfterStep1 -> recovers via Tier 2 with ZERO extra refreshToken.do calls!
        await gate.allowStep2()
        let recovered = try await tier3Client.restoreSessionProgressive(savedAfterStep1)
        #expect(recovered.tierUsed == 2)
        #expect(await tier3Transport.count(forPathContaining: "refreshToken.do") == 1)
        #expect(recovered.payload.activeSession.sessionKey == "sk_rotated_ok")
        #expect(recovered.payload.persistedCredential?.refreshToken == "rt_rotated_new")
    }

    @Test("HTTP 429 Retry-After <= 5s single retry vs > 5s immediate abort preserving credential, and concurrent InvalidSessionKey single-flight renewal")
    func verifyRateLimitRetryAfterAndSingleFlightRenewal() async throws {
        let refNow = Date(timeIntervalSince1970: 1_795_764_600) // Fri, 27 Nov 2026 07:30:00 GMT
        #expect(Cloud189Protocol.parseRetryAfterSeconds("2.5", now: refNow) == 2.5)
        #expect(Cloud189Protocol.parseRetryAfterSeconds("Fri, 27 Nov 2026 07:30:04 GMT", now: refNow) == 4.0)
        #expect(Cloud189Protocol.parseRetryAfterSeconds("-3", now: refNow) == nil)
        #expect(Cloud189Protocol.extractAPIErrorMessage(#"{"result":-1,"msg":"bad refresh token"}"#) == "bad refresh token")
        #expect(Cloud189Protocol.extractAPIErrorMessage(#"{"status":-106,"result":-1}"#) == nil)

        actor SleepRecorder {
            var sleeps: [Double] = []
            func record(_ s: Double) { sleeps.append(s) }
        }
        let cred = try #require(PersistedRefreshCredential(refreshToken: "rt_429", accountName: "rate@example.invalid"))

        // 1) Retry-After: 2 (<= 5s) sleeps once and succeeds
        let recorderShort = SleepRecorder()
        let short429Transport = ScriptedCloudTransport { req, callIndex in
            let url = req.url!
            if url.path.contains("refreshToken.do") {
                if callIndex == 1 {
                    return CloudHTTPResponse(statusCode: 429, headers: ["retry-after": "2"], body: Data(), finalURL: url)
                }
                let b = #"{"accessToken":"at_ok","refreshToken":"rt_ok"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            let b = #"{"res_code":0,"loginName":"rate@example.invalid","sessionKey":"sk_ok","sessionSecret":"ss_ok"}"#
            return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
        }
        let shortClient = Cloud189Client(transport: short429Transport) { secs in
            await recorderShort.record(secs)
        }
        let shortRes = try await shortClient.restoreSessionProgressive(cred)
        #expect(shortRes.tierUsed == 3)
        #expect(await recorderShort.sleeps == [2.0])
        #expect(await short429Transport.count(forPathContaining: "refreshToken.do") == 2)

        // 2) Retry-After: 12 (> 5s) aborts immediately with 0 sleeps and preserves stored credential
        let recorderLong = SleepRecorder()
        let long429Transport = ScriptedCloudTransport { req, _ in
            CloudHTTPResponse(statusCode: 429, headers: ["Retry-After": "12"], body: Data(), finalURL: req.url!)
        }
        let tempRoot = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-429-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempRoot) }
        let backend = MacFileCredentialBackend(rootDirectory: tempRoot)
        try backend.saveCredential(cred)
        let longClient = Cloud189Client(transport: long429Transport) { secs in
            await recorderLong.record(secs)
        }
        do {
            _ = try await longClient.restoreSessionProgressive(cred)
            Issue.record("Expected HTTP 429 error")
        } catch let err as CloudTuneError {
            #expect(err == .httpStatus(429, "刷新登录态触发限流，已保留本地凭据；请稍后重试或使用官方网页登录恢复"))
        }
        #expect(await recorderLong.sleeps.isEmpty)
        #expect(await long429Transport.count(forPathContaining: "refreshToken.do") == 1)
        #expect(backend.readCredential() == .found(cred))

        // 3) Concurrent InvalidSessionKey single-flight renewal (Tier 2 accessToken invalid -> escalates to Tier 3 once)
        actor ConcurrencyGate {
            private var arrived = 0
            private var waiters: [CheckedContinuation<Void, Never>] = []
            var refreshedCredentials: [PersistedRefreshCredential] = []

            func arriveAndWaitForAll(expected: Int) async {
                arrived += 1
                if arrived >= expected {
                    let list = waiters
                    waiters.removeAll()
                    for w in list { w.resume() }
                    return
                }
                await withCheckedContinuation { cont in
                    waiters.append(cont)
                }
            }

            func recordRefreshed(_ cred: PersistedRefreshCredential) {
                refreshedCredentials.append(cred)
            }
        }
        let barrier = ConcurrencyGate()
        let singleFlightTransport = ScriptedCloudTransport { req, _ in
            let url = req.url!
            let query = url.query ?? ""
            if url.path.contains("getSessionForPC.action") {
                if query.contains("redirectURL=") {
                    let b = #"{"res_code":0,"loginName":"sf@example.invalid","accessToken":"at_dead","refreshToken":"rt_live","sessionKey":"sk_stale","sessionSecret":"ss_stale"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                }
                if query.contains("accessToken=at_dead") {
                    let err = #"{"errorCode":"UserInvalidOpenToken","errorMsg":"expired"}"#
                    return CloudHTTPResponse(statusCode: 400, body: Data(err.utf8), finalURL: url)
                }
                let b = #"{"res_code":0,"loginName":"sf@example.invalid","accessToken":"at_renewed","refreshToken":"rt_renewed","sessionKey":"sk_renewed","sessionSecret":"ss_renewed"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            if url.path.contains("refreshToken.do") {
                let b = #"{"accessToken":"at_renewed","refreshToken":"rt_renewed"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            if url.path.contains("getFileDownloadUrl.action") {
                if req.value(forHTTPHeaderField: "SessionKey") == "sk_stale" {
                    await barrier.arriveAndWaitForAll(expected: 5)
                    return CloudHTTPResponse(statusCode: 400, body: Data("InvalidSessionKey".utf8), finalURL: url)
                }
                let b = #"{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/ok.flac"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            throw CloudTuneError.protocolError("Unexpected URL \(url)")
        }
        let sfClient = Cloud189Client(transport: singleFlightTransport)
        await sfClient.setOnCredentialRefreshed { cred, _ in
            await barrier.recordRefreshed(cred)
        }
        _ = try await sfClient.exchangeRedirectForSessionWithEpoch(redirectURL: "https://m.cloud.189.cn/cb?paras=sf")

        let resolvedURLs = try await withThrowingTaskGroup(of: URL.self) { group in
            for idx in 1...5 {
                group.addTask {
                    try await sfClient.resolveDownloadURL(fileId: "track-\(idx)")
                }
            }
            var out: [URL] = []
            for try await u in group { out.append(u) }
            return out
        }
        #expect(resolvedURLs.count == 5)
        #expect(await singleFlightTransport.count(forPathContaining: "refreshToken.do") == 1)
        #expect(await barrier.refreshedCredentials.last?.sessionKey == "sk_renewed")
    }

    @Test("Multi-page sidecar association (.lrc & cover priority), TrackSummary metadata cache merge, and canSkipPrevious >= 3.5s")
    func verifyMultiPageSidecarsMetadataMergeAndSkipPreviousThreshold() async throws {
        // 1) Multi-page folder: page 1 has 1000 files (3 audio + 997 docs), page 2 has .lrc and cover/folder images
        let pageTransport = ScriptedCloudTransport { req, _ in
            let url = req.url!
            let query = url.query ?? ""
            if url.path.contains("getSessionForPC.action") {
                let b = #"{"res_code":0,"loginName":"lib@example.invalid","sessionKey":"sk","sessionSecret":"ss"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            if query.contains("pageNum=1") {
                var files: [[String: Any]] = [
                    ["id": "aud-1", "name": "01. Nocturne.flac", "size": 5000],
                    ["id": "aud-2", "name": "02 - Clair de Lune.flac", "size": 6000],
                    ["id": "aud-3", "name": "Solo.flac", "size": 7000]
                ]
                for i in 0..<997 {
                    files.append(["id": "filler-\(i)", "name": String(format: "note_%03d.txt", i), "size": 10])
                }
                let payload: [String: Any] = ["res_code": 0, "fileListAO": ["count": 1005, "folderList": [], "fileList": files]]
                let data = try JSONSerialization.data(withJSONObject: payload)
                return CloudHTTPResponse(statusCode: 200, body: data, finalURL: url)
            }
            let page2Files: [[String: Any]] = [
                ["id": "lrc-1", "name": "Nocturne.lrc", "size": 200],
                ["id": "lrc-2", "name": "02 - Clair de Lune.LRC", "size": 210],
                ["id": "img-solo", "name": "solo.png", "size": 800],
                ["id": "img-folder", "name": "folder.png", "size": 900],
                ["id": "img-cover", "name": "Cover.JPG", "size": 950]
            ]
            let payload2: [String: Any] = ["res_code": 0, "fileListAO": ["count": 1005, "folderList": [], "fileList": page2Files]]
            let data2 = try JSONSerialization.data(withJSONObject: payload2)
            return CloudHTTPResponse(statusCode: 200, body: data2, finalURL: url)
        }
        let client = Cloud189Client(transport: pageTransport)
        _ = try await client.exchangeRedirectForSessionWithEpoch(redirectURL: "https://m.cloud.189.cn/cb?paras=1")
        let browse = try await client.listRemoteFolder(folderId: "album-dir", folderName: "Chopin", folderPath: "我的云盘/Classical/Chopin")
        let byId = Dictionary(uniqueKeysWithValues: browse.audioFiles.map { ($0.id, $0) })

        let t1 = try #require(byId["aud-1"])
        #expect(t1.lyricsFileId == "lrc-1")
        #expect(t1.coverFileId == "img-cover")
        #expect(t1.displayTitle == "Nocturne")
        #expect(t1.displayAlbum == "Chopin")

        let t2 = try #require(byId["aud-2"])
        #expect(t2.lyricsFileId == "lrc-2")
        #expect(t2.coverFileId == "img-cover")
        #expect(t2.displayTitle == "Clair de Lune")

        let t3 = try #require(byId["aud-3"])
        #expect(t3.lyricsFileId == nil)
        #expect(t3.coverFileId == "img-solo")

        // Numeric song titles like "7 Years" or "1999" must not strip title digits
        let sevenYears = TrackSummary(id: "num-1", name: "7 Years.flac", folderPath: "", sizeBytes: 100)
        #expect(sevenYears.displayTitle == "7 Years")
        #expect(sevenYears.displayAlbum == "CloudTune")

        // 2) TrackSummary.mergingCachedMetadata preserves tags only when (id, sizeBytes, modifiedAt) match
        let cached = [
            TrackSummary(
                id: "aud-1",
                name: "01. Nocturne.flac",
                folderPath: "Classical/Chopin",
                sizeBytes: 5000,
                modifiedAt: "2026-11-01",
                title: "Nocturne Op.9 No.2",
                artist: "Chopin",
                album: "Nocturnes",
                durationSeconds: 272.5,
                qualityBadge: "FLAC 24bit/96kHz",
                coverFileId: "old-cover",
                lyricsFileId: "old-lrc"
            ),
            TrackSummary(
                id: "aud-2",
                name: "02 - Clair de Lune.flac",
                folderPath: "Classical/Debussy",
                sizeBytes: 6000,
                modifiedAt: "2026-10-01",
                title: "Stale Title",
                artist: "Debussy"
            )
        ]
        let fresh = [
            TrackSummary(id: "aud-1", name: "01. Nocturne.flac", folderPath: "Classical/Chopin", sizeBytes: 5000, modifiedAt: "2026-11-01", coverFileId: "new-cover"),
            TrackSummary(id: "aud-2", name: "02 - Clair de Lune.flac", folderPath: "Classical/Debussy", sizeBytes: 6000, modifiedAt: "2026-11-15")
        ]
        let merged = TrackSummary.mergingCachedMetadata(fresh: fresh, cached: cached)
        #expect(merged[0].title == "Nocturne Op.9 No.2")
        #expect(merged[0].artist == "Chopin")
        #expect(merged[0].album == "Nocturnes")
        #expect(merged[0].durationSeconds == 272.5)
        #expect(merged[0].qualityBadge == "FLAC 24bit/96kHz")
        #expect(merged[0].coverFileId == "new-cover")
        #expect(merged[0].lyricsFileId == nil)
        #expect(merged[1].title == nil)
        #expect(merged[1].artist == nil)

        // Ensure HTTP 200 fileListAO with file named "InvalidSessionKey.txt" is NOT misclassified as session expiry
        let benignListBody = #"{"res_code":0,"fileListAO":{"count":1,"fileList":[{"id":1,"name":"InvalidSessionKey.txt","size":12}]}}"#
        #expect(Cloud189Protocol.isInvalidSessionKeyResponse(body: benignListBody, json: Cloud189Protocol.jsonObject(from: benignListBody)) == false)
        let realInvalidSessionBody = #"{"errorCode":"InvalidSessionKey","errorMsg":"Invalid Session Key"}"#
        #expect(Cloud189Protocol.isInvalidSessionKeyResponse(body: realInvalidSessionBody, json: Cloud189Protocol.jsonObject(from: realInvalidSessionBody)) == true)
        #expect(Cloud189Protocol.isInvalidSessionKeyResponse(body: "<error><code>InvalidSessionKey</code></error>", json: nil) == true)

        // 3) PlaybackQueueResolver.canSkipPrevious >= 3.5s restart threshold
        #expect(PlaybackQueueResolver.canSkipPrevious(
            currentTrack: fresh[0],
            libraryTracks: fresh,
            shuffle: false,
            shuffleOrderIds: [],
            loopMode: .off,
            currentTimeSeconds: 3.49
        ) == false)
        #expect(PlaybackQueueResolver.canSkipPrevious(
            currentTrack: fresh[0],
            libraryTracks: fresh,
            shuffle: false,
            shuffleOrderIds: [],
            loopMode: .off,
            currentTimeSeconds: 3.5
        ) == true)
    }
}
