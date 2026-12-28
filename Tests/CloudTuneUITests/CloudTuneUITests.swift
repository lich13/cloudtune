import CloudTuneCore
import CloudTuneUI
import Foundation
import Observation
import SwiftUI
import Testing
#if os(macOS)
import AppKit
import ImageIO
import WebKit
#endif

#if DEBUG
private func repoRootURL() -> URL {
    URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
}

/// Shared suspension gate replacing per-test duplicate continuation boilerplate across UI tests.
actor AsyncTestGate {
    private var isOpen: Bool
    private var hasEntered = false
    private var releaseWaiters: [CheckedContinuation<Void, Never>] = []

    init(initiallyOpen: Bool = false) {
        self.isOpen = initiallyOpen
    }

    func reset(open: Bool = false) {
        isOpen = open
        hasEntered = false
        if open {
            let pendingRelease = releaseWaiters
            releaseWaiters.removeAll()
            for w in pendingRelease { w.resume() }
        }
    }

    func enterAndWaitIfClosed() async {
        hasEntered = true
        if !isOpen {
            await withCheckedContinuation { cont in
                if isOpen {
                    cont.resume()
                } else {
                    releaseWaiters.append(cont)
                }
            }
        }
    }

    /// Gives up after a while, so that a request which never comes fails the test instead of hanging the whole run.
    func waitUntilEntered() async {
        let deadline = ContinuousClock.now + .seconds(20)
        while !hasEntered {
            guard ContinuousClock.now < deadline, !Task.isCancelled else {
                Issue.record("nothing entered the gate")
                return
            }
            try? await Task.sleep(for: .milliseconds(2))
        }
    }

    func open() {
        isOpen = true
        let pending = releaseWaiters
        releaseWaiters.removeAll()
        for w in pending { w.resume() }
    }
}

/// Shared configurable `CloudHTTPTransport` actor replacing the 7 duplicate inline mock transport actors.
actor ConfigurableMockCloudTransport: CloudHTTPTransport {
    private let handler: @Sendable (URLRequest) async throws -> CloudHTTPResponse

    init(handler: @escaping @Sendable (URLRequest) async throws -> CloudHTTPResponse) {
        self.handler = handler
    }

    func send(_ request: URLRequest) async throws -> CloudHTTPResponse {
        try await handler(request)
    }

    func importCookies(_ cookies: [HTTPCookie]) async {}
    func clearCookies() async {}
}

final class MutableTestState<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Value

    init(_ initial: Value) {
        self.value = initial
    }

    func withValue<R>(_ body: (inout Value) -> R) -> R {
        lock.withLock { body(&value) }
    }
}

private struct StaticAudioStreamFetcher: UpstreamStreamFetcher {
    let payload: Data

    func openUpstream(url: URL, rangeHeader: String?) async throws -> OpenedUpstreamStream {
        if let rangeHeader,
           let parsed = RangeHeaderValidator.parseRequestRange(rangeHeader),
           let resolved = parsed.resolve(totalLength: UInt64(payload.count)) {
            let slice = payload.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
            return OpenedUpstreamStream(
                statusCode: 206,
                headers: [
                    "accept-ranges": "bytes",
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(payload.count)",
                    "content-length": "\(slice.count)"
                ],
                finalURL: url,
                requestHadRange: true,
                chunks: AsyncThrowingStream {
                    $0.yield(slice)
                    $0.finish()
                }
            )
        }
        let body = payload
        return OpenedUpstreamStream(
            statusCode: 200,
            headers: ["accept-ranges": "bytes", "content-length": "\(body.count)"],
            finalURL: url,
            requestHadRange: false,
            chunks: AsyncThrowingStream {
                $0.yield(body)
                $0.finish()
            }
        )
    }
}

private struct PendingUntilCancelledStreamFetcher: UpstreamStreamFetcher {
    func openUpstream(url: URL, rangeHeader: String?) async throws -> OpenedUpstreamStream {
        try Task.checkCancellation()
        while !Task.isCancelled {
            try await Task.sleep(for: .seconds(60))
        }
        throw CancellationError()
    }
}

private func makeSilentWAVData(pcmByteCount: Int = 160_000) -> Data {
    let evenDataBytes = max(2, pcmByteCount & ~1)
    let riffChunkSize = UInt32(36 + evenDataBytes)
    let dataChunkSize = UInt32(evenDataBytes)
    var out = Data(capacity: 44 + evenDataBytes)
    out.append(contentsOf: [0x52, 0x49, 0x46, 0x46])
    withUnsafeBytes(of: riffChunkSize.littleEndian) { out.append(contentsOf: $0) }
    out.append(contentsOf: [
        0x57, 0x41, 0x56, 0x45, 0x66, 0x6D, 0x74, 0x20,
        0x10, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00,
        0x40, 0x1F, 0x00, 0x00, 0x80, 0x3E, 0x00, 0x00,
        0x02, 0x00, 0x10, 0x00, 0x64, 0x61, 0x74, 0x61
    ])
    withUnsafeBytes(of: dataChunkSize.littleEndian) { out.append(contentsOf: $0) }
    out.append(Data(count: evenDataBytes))
    return out
}

@Suite("CloudTuneUI Draft Isolation & Offscreen Light/Dark Snapshot Verification", .serialized, .timeLimit(.minutes(3)))
struct CloudTuneUITests {
    @Test("Settings draft edits stay isolated from committedSettings across module switches and validate on commit")
    @MainActor
    func verifyDraftSettingsIsolation() async throws {
        let fixtureURL = repoRootURL().appendingPathComponent("contracts/representative-state.json")
        let fixture = try RepresentativeFixture.load(from: fixtureURL)
        let vm = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)

        #expect(vm.committedSettings.cacheLimitMb == 2048)
        #expect(vm.committedSettings.downloadThreads == 8)

        // Invalid draft must NOT overwrite committedSettings and must survive tab switches
        vm.cacheLimitDraft = "128"
        vm.activeModule = .video
        vm.activeModule = .music
        #expect(vm.cacheLimitDraft == "128")
        #expect(vm.committedSettings.cacheLimitMb == 2048)

        let rejected = await vm.commitCacheLimitDraft()
        #expect(rejected == false)
        #expect(vm.settingsValidationError != nil)
        #expect(vm.statusMessage == vm.settingsValidationError)
        #expect(vm.committedSettings.cacheLimitMb == 2048)

        // Editing draft resets both settingsValidationError AND stale validation statusMessage immediately
        vm.cacheLimitDraft = "4096"
        vm.noteDraftEdited()
        #expect(vm.settingsValidationError == nil)
        #expect(vm.statusMessage == nil)

        let accepted = await vm.commitCacheLimitDraft()
        #expect(accepted == true)
        #expect(vm.committedSettings.cacheLimitMb == 4096)

        // Remote pause command must be idempotent (never start playing when already paused)
        vm.pauseIfPlaying()
        #expect(vm.isPlaying == false)
        vm.pauseIfPlaying()
        #expect(vm.isPlaying == false)

        // Unsupported local .ape codec failure must immediately stop playback and show guidance
        let apeTrack = TrackSummary(id: "ape-1", name: "Archive.ape", folderPath: "Lossless", sizeBytes: 1024)
        vm.isPlaying = true
        await vm.handlePlaybackPreparationFailure(
            track: apeTrack,
            error: CloudTuneError.unsupportedLocalMediaFormat("decode failed"),
            wasLoopback: false,
            resumeTime: 0
        )
        #expect(vm.isPlaying == false)
        #expect(vm.statusMessage?.contains(".ape") == true)
    }

    @Test("Anonymous loginName accounts keep isolated accountStorageKeys, preserve real subfolder export paths, and enforce retry cap")
    @MainActor
    func verifyAnonymousAccountIsolationSubfolderExportAndRetryCap() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-vm-reg-\(UUID().uuidString)")
        let exportDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-vm-exp-\(UUID().uuidString)")
        defer {
            try? FileManager.default.removeItem(at: root)
            try? FileManager.default.removeItem(at: exportDir)
        }
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)

        struct DynamicTransportState {
            var sessionIndex = 0
            var failDownloadUrlCalls = false
            var downloadUrlCallCount = 0
        }
        let dynState = MutableTestState(DynamicTransportState())
        let transport = ConfigurableMockCloudTransport { request in
            let url = request.url!
            let path = url.path
            let query = url.query ?? ""
            if path.contains("getSessionForPC.action") {
                let idx = dynState.withValue { $0.sessionIndex }
                let body = """
                {"res_code":0,"accessToken":"at_\(idx)","refreshToken":"rt_unique_\(idx)","sessionKey":"sk_\(idx)","sessionSecret":"ss_\(idx)"}
                """
                return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
            }
            if path.contains("listFiles.action") {
                if query.contains("folderId=cd1") {
                    let b = #"{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"f-cd1-01","name":"01. Track.flac","size":4}]}}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                }
                if query.contains("folderId=cd2") {
                    let b = #"{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"f-cd2-01","name":"01. Track.flac","size":4}]}}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                }
                let rootBody = #"{"res_code":0,"fileListAO":{"count":2,"folderList":[{"id":"cd1","name":"CD 1"},{"id":"cd2","name":"CD 2"}],"fileList":[]}}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(rootBody.utf8), finalURL: url)
            }
            if path.contains("getFileDownloadUrl.action") {
                if query.contains("fileId=f-transient") {
                    let shouldFail = dynState.withValue { s -> Bool in
                        s.downloadUrlCallCount += 1
                        return s.failDownloadUrlCalls
                    }
                    if shouldFail {
                        throw URLError(.cannotFindHost)
                    }
                }
                return CloudHTTPResponse(statusCode: 200, body: Data(#"{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/t.flac"}"#.utf8), finalURL: url)
            }
            return CloudHTTPResponse(statusCode: 200, body: Data("{}".utf8), finalURL: url)
        }
        func waitUntilDownloadUrlCalls(atLeast target: Int, timeout: Duration = .seconds(30)) async -> Bool {
            let deadline = ContinuousClock.now + timeout
            while dynState.withValue({ $0.downloadUrlCallCount }) < target && ContinuousClock.now < deadline {
                try? await Task.sleep(for: .milliseconds(10))
            }
            return dynState.withValue { $0.downloadUrlCallCount >= target }
        }

        let client = Cloud189Client(transport: transport)
        let store = try AccountScopedStore(rootDirectory: root)
        let isolatedKC = InMemoryKeychainBackend()
        let vm = CloudTuneViewModel(
            cloudClient: client,
            accountStore: store,
            keychainBackend: isolatedKC,
            upstreamFetcher: PendingUntilCancelledStreamFetcher(),
            enableLiveObservers: false
        )
        defer { vm.shutdownForTermination() }
        vm.retryBaseDelayMs = 5

        // 1) Two accounts that both omit loginName MUST NOT share storage bucket
        dynState.withValue { $0.sessionIndex = 1 }
        await vm.completeEmbeddedWebLogin(callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=1")!, cookies: [])
        #expect(vm.accountName == "天翼云盘用户")
        let key1 = try #require(vm.accountStorageKey)
        #expect(key1 != "天翼云盘用户")
        try await store.saveLibrary([TrackSummary(id: "u1-song", name: "User1Only.flac", folderPath: "CD 1", sizeBytes: 100)], for: key1)

        await vm.logout()
        dynState.withValue { $0.sessionIndex = 2 }
        await vm.completeEmbeddedWebLogin(callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=2")!, cookies: [])
        #expect(vm.accountName == "天翼云盘用户")
        let key2 = try #require(vm.accountStorageKey)
        #expect(key2 != key1)
        #expect(vm.tracks.isEmpty)

        // 2) Browsing into CD 1 and CD 2 preserves real folder names (never "当前目录")
        await vm.browseTo(folderId: "cd1", nextBreadcrumbs: [.root, BreadcrumbItem(id: "cd1", name: "CD 1")])
        #expect(vm.cloudBrowser.payload?.currentFolderName == "CD 1")
        #expect(vm.cloudBrowser.payload?.audioFiles.first?.folderPath == "CD 1")

        await vm.saveExportDirectoryBookmark(exportDir)
        await vm.enqueueFolderDownload(from: vm.cloudBrowser, explicitDirectoryURL: exportDir)
        let cd1Subpath = vm.transferSnapshot.items.first?.path
        #expect(cd1Subpath == "CD 1/01. Track.flac")

        await vm.browseTo(folderId: "cd2", nextBreadcrumbs: [.root, BreadcrumbItem(id: "cd2", name: "CD 2")])
        #expect(vm.cloudBrowser.payload?.currentFolderName == "CD 2")
        await vm.enqueueFolderDownload(from: vm.cloudBrowser, explicitDirectoryURL: exportDir)
        let allPaths = Set(vm.transferSnapshot.items.compactMap(\.path))
        #expect(allPaths.contains("CD 1/01. Track.flac"))
        #expect(allPaths.contains("CD 2/01. Track.flac"))

        // 3) Transient playback failure with resumeTime == 0 enforces maxRecoveryAttempts (1 initial + 6 retries = 7 total)
        await vm.updatePlaybackMode(.streamCache)
        dynState.withValue {
            $0.failDownloadUrlCalls = true
            $0.downloadUrlCallCount = 0
        }
        let smallTrack = TrackSummary(id: "f-transient", name: "Transient.mp3", folderPath: "CD 2", sizeBytes: 1024)
        await vm.playTrack(smallTrack)
        #expect(dynState.withValue { $0.downloadUrlCallCount } == 1 + PlaybackDecisionPolicy.maxRecoveryAttempts)
        #expect(vm.statusMessage?.contains("已停止自动重试") == true)

        // 4) Manual logout or opening video in-app during retry backoff cancels stale retry
        @MainActor
        func waitForRetryBackoffEntry() async throws {
            let deadline = ContinuousClock.now + .seconds(30)
            while vm.statusMessage?.contains("正在重试") != true {
                guard ContinuousClock.now < deadline else {
                    break
                }
                await Task.yield()
                if vm.statusMessage?.contains("正在重试") != true {
                    try await Task.sleep(for: .milliseconds(2))
                }
            }
            #expect(vm.statusMessage?.contains("正在重试") == true)
        }

        vm.retryBaseDelayMs = 60_000
        dynState.withValue {
            $0.failDownloadUrlCalls = true
            $0.downloadUrlCallCount = 0
        }
        let videoInterruptTask = Task { @MainActor in
            await vm.playTrack(smallTrack)
        }
        #expect(await waitUntilDownloadUrlCalls(atLeast: 1))
        try await waitForRetryBackoffEntry()
        await vm.openVideoInApp(TrackSummary(id: "vid-1", name: "Concert.mp4", folderPath: "CD 2", sizeBytes: 4096))
        await videoInterruptTask.value
        #expect(dynState.withValue { $0.downloadUrlCallCount } == 1)

        // Formats AVFoundation can never decode are refused up front, without a single request
        dynState.withValue { $0.downloadUrlCallCount = 0 }
        await vm.playTrack(TrackSummary(id: "f-transient", name: "Concert.ape", folderPath: "CD 2", sizeBytes: 1024))
        #expect(dynState.withValue { $0.downloadUrlCallCount } == 0)
        #expect(vm.recoveryState == .failedPermanent)
        #expect(vm.statusKind == .error)
        #expect(vm.statusMessage?.contains(".ape") == true)

        vm.retryBaseDelayMs = 60_000
        dynState.withValue {
            $0.failDownloadUrlCalls = true
            $0.downloadUrlCallCount = 0
        }
        let retryTask = Task { @MainActor in
            await vm.playTrack(smallTrack)
        }
        #expect(await waitUntilDownloadUrlCalls(atLeast: 1))
        try await waitForRetryBackoffEntry()
        await vm.logout()
        await retryTask.value
        #expect(dynState.withValue { $0.downloadUrlCallCount } == 1)
        vm.retryBaseDelayMs = 5

        // 5) Bootstrap must NOT overwrite an existing native Keychain credential with legacy Tauri settings.json
        let migRoot = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-boot-mig-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: migRoot) }
        try FileManager.default.createDirectory(at: migRoot, withIntermediateDirectories: true)
        try Data(#"{"refreshToken":"rt_old_legacy","accountName":"old@example.invalid","cacheLimitMb":1024}"#.utf8)
            .write(to: migRoot.appendingPathComponent("settings.json"))
        let nativeCred = try #require(PersistedRefreshCredential(refreshToken: "rt_native_keep", accountName: "native@example.invalid"))
        let kc = InMemoryKeychainBackend(nativeCred)
        let migStore = try AccountScopedStore(rootDirectory: migRoot)
        let bootVM = CloudTuneViewModel(
            cloudClient: client,
            accountStore: migStore,
            keychainBackend: kc,
            upstreamFetcher: PendingUntilCancelledStreamFetcher(),
            enableLiveObservers: false
        )
        defer { bootVM.shutdownForTermination() }
        await bootVM.bootstrap()
        #expect(kc.current?.refreshToken != "rt_old_legacy")
    }

    @Test("Cloud/Video browser decoupling, activeTrack survival across folder navigation, checked settings write failure, and paired observer lifecycle")
    @MainActor
    func verifyDecoupledBrowsersActiveTrackSurvivalAndCheckedSettings() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-vm-s1a-\(UUID().uuidString)")
        let suiteName = root.appendingPathComponent("Preferences").path
        let isolatedDefaults = try #require(UserDefaults(suiteName: suiteName))
        defer {
            isolatedDefaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
        }

        let silentWavPayload = makeSilentWAVData()
        let makeFolderTransport = {
            ConfigurableMockCloudTransport { request in
                let url = request.url!
                let path = url.path
                let query = url.query ?? ""
                if path.contains("getSessionForPC.action") {
                    let body = #"{"res_code":0,"loginName":"listener@example.invalid","accessToken":"at","refreshToken":"rt","sessionKey":"sk","sessionSecret":"ss"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
                }
                if path.contains("listFiles.action") {
                    if query.contains("folderId=jazz") {
                        let b = #"{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"cloud-jazz-1","name":"Waltz.wav","size":\#(silentWavPayload.count)}]}}"#
                        return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                    }
                    if query.contains("folderId=concerts") {
                        let b = #"{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"vid-live-1","name":"Live4K.mp4","size":8192}]}}"#
                        return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                    }
                    let b = #"{"res_code":0,"fileListAO":{"count":2,"folderList":[{"id":"jazz","name":"Jazz"},{"id":"concerts","name":"Concerts"}],"fileList":[]}}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                }
                if path.contains("getFileDownloadUrl.action") {
                    let b = #"{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/asset.wav"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                }
                return CloudHTTPResponse(statusCode: 200, body: Data("{}".utf8), finalURL: url)
            }
        }

        let store = try AccountScopedStore(rootDirectory: root)
        let vmKeychain = InMemoryKeychainBackend()
        let vm = CloudTuneViewModel(
            cloudClient: Cloud189Client(transport: makeFolderTransport()),
            accountStore: store,
            keychainBackend: vmKeychain,
            upstreamFetcher: StaticAudioStreamFetcher(payload: silentWavPayload),
            upstreamSessionPool: UpstreamSessionPool(),
            userDefaults: isolatedDefaults,
            enableLiveObservers: true
        )
        defer { vm.shutdownForTermination() }
        vm.setVolume(0)
        #expect(vm.hasActivePlayerObservers == true)

        await vm.completeEmbeddedWebLogin(
            callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=ok")!,
            cookies: []
        )
        #expect(vm.isAuthenticated == true)

        // 1) Browse cloudBrowser to Jazz, play ad-hoc cloud track (library `tracks` is empty!), then switch cloudBrowser to Concerts
        await vm.browseTo(scope: .cloud, folderId: "jazz", nextBreadcrumbs: [.root, BreadcrumbItem(id: "jazz", name: "Jazz")])
        await vm.browseTo(scope: .video, folderId: "concerts", nextBreadcrumbs: [.root, BreadcrumbItem(id: "concerts", name: "Concerts")])
        #expect(vm.cloudBrowser.payload?.currentFolderId == "jazz")
        #expect(vm.videoBrowser.payload?.currentFolderId == "concerts")

        let jazzTrack = try #require(vm.cloudBrowser.payload?.audioFiles.first)
        await vm.updatePlaybackMode(.streamCache)
        await vm.playTrack(jazzTrack)
        #expect(vm.currentTrack?.id == "cloud-jazz-1")

        // Navigating cloudBrowser away MUST NOT drop activeTrack / currentTrack
        await vm.browseTo(scope: .cloud, folderId: nil, nextBreadcrumbs: [.root])
        #expect(vm.cloudBrowser.payload?.audioFiles.isEmpty == true)
        #expect(vm.currentTrack?.id == "cloud-jazz-1")
        #expect(vm.videoBrowser.payload?.currentFolderId == "concerts")

        // 2) Uncached external video request NEVER returns raw https:// URL; sets pendingExternalVideoChoice with loopback proxy URL
        let concertVideo = try #require(vm.videoBrowser.payload?.videoFiles.first)
        let directURL = await vm.requestExternalVideoPlayback(concertVideo)
        #expect(directURL == nil)
        let choice = try #require(vm.pendingExternalVideoChoice)
        #expect(choice.video.id == "vid-live-1")
        #expect(choice.streamURL?.host == "127.0.0.1")

        // 2b) When streamServer is unavailable (enableLiveObservers: false), external video choice MUST NOT leak raw https:// URL
        let freshStore = try AccountScopedStore(rootDirectory: root.appendingPathComponent("fresh-acct"))
        let noProxyVM = CloudTuneViewModel(
            cloudClient: Cloud189Client(transport: makeFolderTransport()),
            accountStore: freshStore,
            keychainBackend: InMemoryKeychainBackend(),
            upstreamFetcher: StaticAudioStreamFetcher(payload: silentWavPayload),
            userDefaults: isolatedDefaults,
            enableLiveObservers: false
        )
        defer { noProxyVM.shutdownForTermination() }
        noProxyVM.appearancePreference = .dark
        await noProxyVM.completeEmbeddedWebLogin(
            callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=noproxy")!,
            cookies: []
        )
        // Fresh account without settings.json preserves pre-login appearancePreference (.dark)
        // AND saveExportDirectoryBookmark persists .dark to settings.json instead of clobbering to .system
        #expect(noProxyVM.appearancePreference == .dark)
        #expect(noProxyVM.committedSettings.appearanceMode == .dark)
        let freshExportDir = root.appendingPathComponent("fresh-export-folder", isDirectory: true)
        try FileManager.default.createDirectory(at: freshExportDir, withIntermediateDirectories: true)
        await noProxyVM.saveExportDirectoryBookmark(freshExportDir)
        let freshAccountKey = try #require(noProxyVM.accountStorageKey)
        let persistedFreshSettings = try #require(try await freshStore.loadSettingsIfPresent(for: freshAccountKey))
        #expect(persistedFreshSettings.appearanceMode == .dark)
        #expect(persistedFreshSettings.exportFolderDisplayName == "fresh-export-folder")
        let noProxyDirect = await noProxyVM.requestExternalVideoPlayback(concertVideo)
        #expect(noProxyDirect == nil)
        let noProxyChoice = try #require(noProxyVM.pendingExternalVideoChoice)
        #expect(noProxyChoice.streamURL == nil)

        // 2c) Dirty settings close guard blocks silent Cmd+W / window close while preserving draft
        noProxyVM.isShowingSettingsSheet = true
        noProxyVM.cacheLimitDraft = "4096"
        #expect(noProxyVM.canCloseSettingsSurface() == false)
        #expect(noProxyVM.isShowingSettingsSheet == true)
        #expect(noProxyVM.cacheLimitDraft == "4096")
        #expect(noProxyVM.settingsValidationError != nil)
        #expect(await noProxyVM.commitPendingSettingsDraftsIfNeeded() == true)
        #expect(noProxyVM.committedSettings.cacheLimitMb == 4096)
        #expect(noProxyVM.canCloseSettingsSurface() == true)
        #expect(noProxyVM.isShowingSettingsSheet == false)

        // 2d) External video request & download completing after logout() MUST NOT mutate pendingExternalVideoChoice, shareFileURL, or leave busyLabel stuck
        let videoGate = AsyncTestGate()
        let gatedTransport = ConfigurableMockCloudTransport { request in
            let url = request.url!
            if url.path.contains("getSessionForPC.action") {
                let body = #"{"res_code":0,"loginName":"race@example.invalid","accessToken":"at","refreshToken":"rt","sessionKey":"sk","sessionSecret":"ss"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
            }
            if url.path.contains("getFileDownloadUrl.action") {
                await videoGate.enterAndWaitIfClosed()
                let body = #"{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/slow.mp4"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
            }
            return CloudHTTPResponse(statusCode: 200, body: Data("{}".utf8), finalURL: url)
        }
        let raceVM = CloudTuneViewModel(
            cloudClient: Cloud189Client(transport: gatedTransport),
            accountStore: freshStore,
            keychainBackend: InMemoryKeychainBackend(),
            upstreamFetcher: StaticAudioStreamFetcher(payload: silentWavPayload),
            userDefaults: isolatedDefaults,
            enableLiveObservers: false
        )
        defer { raceVM.shutdownForTermination() }
        await raceVM.completeEmbeddedWebLogin(
            callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=race")!,
            cookies: []
        )
        let inFlightExternalTask = Task { @MainActor in
            await raceVM.requestExternalVideoPlayback(concertVideo)
        }
        await videoGate.waitUntilEntered()
        #expect(raceVM.busyLabel != nil)
        await raceVM.logout()
        #expect(raceVM.busyLabel == nil)
        await videoGate.open()
        let lateExternalResult = await inFlightExternalTask.value
        #expect(lateExternalResult == nil)
        #expect(raceVM.pendingExternalVideoChoice == nil)
        #expect(raceVM.shareFileURL == nil)
        #expect(raceVM.busyLabel == nil)

        // Also test downloadVideoAndPrepareLocalFile racing against logout()
        await videoGate.reset(open: false)
        await raceVM.completeEmbeddedWebLogin(
            callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=race2")!,
            cookies: []
        )
        let smallUncachedVideo = TrackSummary(id: "vid-dl-race", name: "Clip.mp4", folderPath: "Videos", sizeBytes: 128)
        let inFlightDownloadVideoTask = Task { @MainActor in
            await raceVM.downloadVideoAndPrepareLocalFile(smallUncachedVideo)
        }
        await videoGate.waitUntilEntered()
        #expect(raceVM.busyLabel != nil)
        await raceVM.logout()
        #expect(raceVM.busyLabel == nil)
        await videoGate.open()
        let lateDownloadResult = await inFlightDownloadVideoTask.value
        #expect(lateDownloadResult == nil)
        #expect(raceVM.shareFileURL == nil)
        #expect(raceVM.busyLabel == nil)
        #expect(raceVM.statusMessage == "已退出登录并清理当前会话")

        // 3) Logout tears down observers, closes sheets/modals, resets module, and re-login re-registers idempotently
        vm.isShowingSettingsSheet = true
        vm.isShowingWebLoginSheet = true
        vm.activeModule = .settings
        await vm.logout()
        #expect(vm.hasActivePlayerObservers == false)
        #expect(vm.isShowingSettingsSheet == false)
        #expect(vm.isShowingWebLoginSheet == false)
        #expect(vm.activeModule == .music)
        await vm.completeEmbeddedWebLogin(
            callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=ok2")!,
            cookies: []
        )
        #expect(vm.hasActivePlayerObservers == true)

        // 4) Disk write failure on settings.json MUST NOT claim "已更新" or overwrite committedSettings, and MUST keep draft for retry
        let acctKey = try #require(vm.accountStorageKey)
        let acctPaths = try await store.paths(for: acctKey)
        try? FileManager.default.removeItem(at: acctPaths.settingsURL)
        try FileManager.default.createDirectory(at: acctPaths.settingsURL, withIntermediateDirectories: true)

        vm.cacheLimitDraft = "4096"
        let saved = await vm.commitCacheLimitDraft()
        #expect(saved == false)
        #expect(vm.committedSettings.cacheLimitMb == 1024)
        #expect(vm.cacheLimitDraft == "4096")
        #expect(vm.hasUnsavedSettingsDrafts == true)
        #expect(vm.statusMessage?.contains("保存设置失败") == true)

        #if os(macOS)
        // 5) MacShortcutFocusGuard blocks Spacebar playback shortcut when NSTextField or WKWebView is first responder
        let win = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 320, height: 200),
            styleMask: [.titled],
            backing: .buffered,
            defer: false
        )
        let container = NSView(frame: NSRect(x: 0, y: 0, width: 320, height: 200))
        let textField = NSTextField(frame: NSRect(x: 10, y: 10, width: 200, height: 24))
        let webView = WKWebView(frame: NSRect(x: 10, y: 50, width: 200, height: 100))
        container.addSubview(textField)
        container.addSubview(webView)
        win.contentView = container
        _ = win.makeFirstResponder(nil)
        #expect(MacShortcutFocusGuard.shouldAllowSingleKeyPlaybackShortcut(in: win) == true)
        _ = win.makeFirstResponder(textField)
        #expect(MacShortcutFocusGuard.shouldAllowSingleKeyPlaybackShortcut(in: win) == false)
        _ = win.makeFirstResponder(webView)
        #expect(MacShortcutFocusGuard.shouldAllowSingleKeyPlaybackShortcut(in: win) == false)
        #endif
    }

    @Test("Browser generation guard, simultaneous draft commit, concurrent settings mutation, login warning preservation, decoupled external video, and queue consumption")
    @MainActor
    func verifyBrowserGenerationSettingsAtomicityExternalVideoAndQueueConsumption() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-vm-r14-\(UUID().uuidString)")
        let suiteName = root.appendingPathComponent("Preferences").path
        let isolatedDefaults = try #require(UserDefaults(suiteName: suiteName))
        defer {
            isolatedDefaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
        }

        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let localSilentWavURL = root.appendingPathComponent("silent.wav")
        try makeSilentWAVData().write(to: localSilentWavURL, options: .atomic)
        let localSilentWavURLString = localSilentWavURL.absoluteString

        let videoFixtureBytes = Data(repeating: 0x5A, count: 64)

        let slowFolderGate = AsyncTestGate()
        let videoUrlGate = AsyncTestGate()
        let authGate = AsyncTestGate(initiallyOpen: true)
        let downloadUrlCountBox = MutableTestState(0)

        let transport = ConfigurableMockCloudTransport { request in
            let url = request.url!
            let path = url.path
            let query = url.query ?? ""
            if path.contains("getSessionForPC.action") {
                await authGate.enterAndWaitIfClosed()
                let b = #"{"res_code":0,"loginName":"r14@example.invalid","accessToken":"at","refreshToken":"rt_r14","sessionKey":"sk","sessionSecret":"ss"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            if path.contains("listFiles.action") {
                if query.contains("folderId=slow-a") {
                    await slowFolderGate.enterAndWaitIfClosed()
                    let b = #"{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"a-1","name":"OldFolder.flac","size":1024}]}}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                }
                if query.contains("folderId=fast-b") {
                    let b = #"{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"b-1","name":"NewFolder.flac","size":1024}]}}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                }
                let rootBody = #"{"res_code":0,"fileListAO":{"count":2,"folderList":[{"id":"slow-a","name":"SlowA"},{"id":"fast-b","name":"FastB"}],"fileList":[]}}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(rootBody.utf8), finalURL: url)
            }
            if path.contains("getFileDownloadUrl.action") {
                downloadUrlCountBox.withValue { $0 += 1 }
                if query.contains("fileId=vid-gated") || query.contains("fileId=vid-dl-gated") {
                    await videoUrlGate.enterAndWaitIfClosed()
                    if query.contains("fileId=vid-dl-gated") {
                        throw CloudTuneError.protocolError("模拟视频缓存源波动")
                    }
                }
                let b = #"{"res_code":0,"fileDownloadUrl":"\#(localSilentWavURLString)"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            return CloudHTTPResponse(statusCode: 200, body: Data("{}".utf8), finalURL: url)
        }
        let store = try AccountScopedStore(rootDirectory: root)
        let preseedPaths = try await store.paths(for: "r14@example.invalid")
        let preseedCache = try CacheStore(cacheDirectory: preseedPaths.cacheDir, indexURL: preseedPaths.cacheIndexURL)
        let preseededVideoURL = await preseedCache.cacheFileURL(trackId: "vid-dl-cached", originalFileName: "CachedShow.mp4")
        try videoFixtureBytes.write(to: preseededVideoURL, options: .atomic)
        _ = try await preseedCache.recordCompletedFile(
            trackId: "vid-dl-cached",
            fileURL: preseededVideoURL,
            sizeBytes: UInt64(videoFixtureBytes.count),
            limitBytes: 64 * 1024 * 1024
        )
        let keychain = InMemoryKeychainBackend(simulatedSaveError: CloudTuneError.storageError("模拟钥匙串拒绝写入"))
        let vm = CloudTuneViewModel(
            cloudClient: Cloud189Client(transport: transport),
            accountStore: store,
            keychainBackend: keychain,
            userDefaults: isolatedDefaults,
            enableLiveObservers: false
        )
        defer { vm.shutdownForTermination() }
        vm.setVolume(0)

        // Issue 8: Credential save failure warning MUST be preserved in final completeEmbeddedWebLogin statusMessage
        await vm.completeEmbeddedWebLogin(
            callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=warn")!,
            cookies: []
        )
        #expect(vm.isAuthenticated == true)
        #expect(vm.statusMessage?.contains("天翼官方网页登录成功") == true)
        #expect(vm.statusMessage?.contains("登录凭据保存失败") == true)
        keychain.setSaveError(nil)

        // Issue 3: Out-of-order folder navigation must keep newer folder, and post-logout completion must never mutate state
        let slowBrowseTask = Task { @MainActor in
            await vm.browseTo(scope: .cloud, folderId: "slow-a", nextBreadcrumbs: [.root, BreadcrumbItem(id: "slow-a", name: "SlowA")])
        }
        await slowFolderGate.waitUntilEntered()
        await vm.browseTo(scope: .cloud, folderId: "fast-b", nextBreadcrumbs: [.root, BreadcrumbItem(id: "fast-b", name: "FastB")])
        #expect(vm.cloudBrowser.payload?.currentFolderId == "fast-b")
        await slowFolderGate.open()
        await slowBrowseTask.value
        #expect(vm.cloudBrowser.payload?.currentFolderId == "fast-b")
        #expect(vm.busyLabel == nil)

        await slowFolderGate.reset(open: false)
        let logoutBrowseTask = Task { @MainActor in
            await vm.browseTo(scope: .video, folderId: "slow-a", nextBreadcrumbs: [.root, BreadcrumbItem(id: "slow-a", name: "SlowA")])
        }
        await slowFolderGate.waitUntilEntered()
        await vm.logout()
        await slowFolderGate.open()
        await logoutBrowseTask.value
        #expect(vm.videoBrowser.payload == nil)
        #expect(vm.busyLabel == nil)

        // Re-login cleanly for settings, write-through, video, and queue checks
        await vm.completeEmbeddedWebLogin(
            callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=clean")!,
            cookies: []
        )
        #expect(vm.statusMessage == "天翼官方网页登录成功")

        // Issue 6: Simultaneous dirty cacheLimitDraft + thread drafts must NOT clobber each other
        vm.cacheLimitDraft = "3072"
        vm.downloadThreadsDraft = "12"
        vm.cacheThreadsDraft = "6"
        #expect(await vm.commitCacheLimitDraft() == true)
        #expect(vm.committedSettings.cacheLimitMb == 3072)
        #expect(vm.downloadThreadsDraft == "12")
        #expect(vm.cacheThreadsDraft == "6")
        #expect(vm.hasUnsavedSettingsDrafts == true)

        // Invalid thread draft rejects upfront in commitPendingSettingsDraftsIfNeeded without partial save
        vm.cacheLimitDraft = "4096"
        vm.downloadThreadsDraft = "99"
        #expect(await vm.commitPendingSettingsDraftsIfNeeded() == false)
        #expect(vm.committedSettings.cacheLimitMb == 3072)
        #expect(vm.cacheLimitDraft == "4096")

        // Valid simultaneous dirty cacheLimitDraft + thread drafts persist together atomically
        vm.downloadThreadsDraft = "14"
        vm.cacheThreadsDraft = "7"
        #expect(await vm.commitPendingSettingsDraftsIfNeeded() == true)
        #expect(vm.committedSettings.cacheLimitMb == 4096)
        #expect(vm.committedSettings.downloadThreads == 14)
        #expect(vm.committedSettings.cacheThreads == 7)
        #expect(vm.hasUnsavedSettingsDrafts == false)

        // Issue 7: Overlapping setAppearanceMode + updatePlaybackMode preserve both fields
        async let appearanceTask: Void = vm.setAppearanceMode(.dark)
        async let modeTask: Void = vm.updatePlaybackMode(.streamCache)
        _ = await (appearanceTask, modeTask)
        let acctKey = try #require(vm.accountStorageKey)
        let diskSettings = try #require(try await store.loadSettingsIfPresent(for: acctKey))
        #expect(vm.committedSettings.appearanceMode == .dark)
        #expect(vm.committedSettings.playbackMode == .streamCache)
        #expect(diskSettings.appearanceMode == .dark)
        #expect(diskSettings.playbackMode == .streamCache)
        #expect(diskSettings.cacheLimitMb == 4096)
        #expect(diskSettings.downloadThreads == 14)

        // Issue 11: prepareLoopbackStream: false skips getFileDownloadUrl.action on iOS external video prompt
        downloadUrlCountBox.withValue { $0 = 0 }
        let iosVideo = TrackSummary(id: "vid-ios-prompt", name: "ConcertIOS.mp4", folderPath: "Videos", sizeBytes: 4096)
        let iosDirect = await vm.requestExternalVideoPlayback(iosVideo, prepareLoopbackStream: false)
        #expect(iosDirect == nil)
        #expect(downloadUrlCountBox.withValue { $0 } == 0)
        #expect(vm.pendingExternalVideoChoice == PendingExternalVideoChoice(video: iosVideo, streamURL: nil))
        vm.pendingExternalVideoChoice = nil

        // Issue 10: Background audio track auto-advance (incrementing playbackGeneration) MUST NOT abort external video prep
        let gatedVideo = TrackSummary(id: "vid-gated", name: "Stage4K.mp4", folderPath: "Videos", sizeBytes: 8192)
        let extTask = Task { @MainActor in
            await vm.requestExternalVideoPlayback(gatedVideo, prepareLoopbackStream: true)
        }
        await videoUrlGate.waitUntilEntered()
        await vm.playTrack(TrackSummary(id: "bg-song-1", name: "AutoAdvance.flac", folderPath: "Music", sizeBytes: 1024))
        await videoUrlGate.open()
        _ = await extTask.value
        #expect(vm.pendingExternalVideoChoice?.video.id == "vid-gated")

        // Issue 10b: downloadVideoAndPrepareLocalFile MUST ALSO stay active across background audio playTrack (incrementing playbackGeneration)
        await videoUrlGate.reset(open: false)
        let dlGatedVideo = TrackSummary(
            id: "vid-dl-gated",
            name: "GatedShow.mp4",
            folderPath: "Videos",
            sizeBytes: UInt64(videoFixtureBytes.count)
        )
        let dlVideoTask = Task { @MainActor in
            await vm.downloadVideoAndPrepareLocalFile(dlGatedVideo)
        }
        await videoUrlGate.waitUntilEntered()
        await vm.playTrack(TrackSummary(id: "bg-song-2", name: "AutoAdvance2.flac", folderPath: "Music", sizeBytes: 64))
        #expect(vm.currentTrackId == "bg-song-2")
        await videoUrlGate.open()
        _ = await dlVideoTask.value
        #expect(vm.statusMessage?.contains("模拟视频缓存源波动") == true)

        let dlCachedVideo = TrackSummary(
            id: "vid-dl-cached",
            name: "CachedShow.mp4",
            folderPath: "Videos",
            sizeBytes: UInt64(videoFixtureBytes.count)
        )
        let preparedLocalVideoURL = await vm.downloadVideoAndPrepareLocalFile(dlCachedVideo)
        #expect(preparedLocalVideoURL == preseededVideoURL)
        #expect(vm.shareFileURL == preseededVideoURL)

        // Conversely, openVideoInApp MUST invalidate in-flight external video preparation
        vm.pendingExternalVideoChoice = nil
        await videoUrlGate.reset(open: false)
        let cancelledByInAppTask = Task { @MainActor in
            await vm.requestExternalVideoPlayback(gatedVideo, prepareLoopbackStream: true)
        }
        await videoUrlGate.waitUntilEntered()
        let inAppTask = Task { @MainActor in
            await vm.openVideoInApp(TrackSummary(id: "vid-inapp", name: "InApp.mp4", folderPath: "Videos", sizeBytes: 64))
        }
        await videoUrlGate.open()
        _ = await cancelledByInAppTask.value
        await inAppTask.value
        #expect(vm.pendingExternalVideoChoice == nil)
        #expect(vm.activeVideoTrack?.id == "vid-inapp")

        // Issue 5: Write-through callback updates cacheUsageBytes & metadata for active track,
        // and rejects stale track/generation
        let songA = TrackSummary(id: "wt-song-a", name: "SongA.flac", folderPath: "AlbumA", sizeBytes: 64)
        let songB = TrackSummary(id: "wt-song-b", name: "SongB.flac", folderPath: "AlbumB", sizeBytes: 64)
        await vm.playTrack(songA)
        #expect(vm.currentTrackId == "wt-song-a")
        vm.cacheUsageBytes = 0
        let cachedFileForProbe = try #require(preparedLocalVideoURL)
        await vm.handleWriteThroughCompleted(
            accountHash: Cloud189Protocol.accountBucketHash(for: acctKey),
            trackId: songA.id,
            localFileURL: cachedFileForProbe
        )
        #expect(vm.cacheUsageBytes >= UInt64(videoFixtureBytes.count))
        #expect(vm.nowPlayingMetadata?.title == "SongA")

        await vm.playTrack(songB)
        #expect(vm.currentTrackId == "wt-song-b")
        await vm.handleWriteThroughCompleted(
            accountHash: Cloud189Protocol.accountBucketHash(for: acctKey),
            trackId: songA.id,
            localFileURL: cachedFileForProbe
        )
        #expect(vm.nowPlayingMetadata?.title == "SongB")

        // Issue 12 & 13: togglePlayback() when currentTrack == nil consumes upNextQueue first; playFromUpcomingQueue removes manual item
        vm.activeTrack = nil
        vm.currentTrackId = nil
        let lib1 = TrackSummary(id: "lib-1", name: "Lib1.flac", folderPath: "Music", sizeBytes: 64)
        let lib2 = TrackSummary(id: "lib-2", name: "Lib2.flac", folderPath: "Music", sizeBytes: 64)
        let queuedCloud = TrackSummary(id: "queued-cloud", name: "QueuedCloud.flac", folderPath: "Cloud", sizeBytes: 64)
        let manualSecond = TrackSummary(id: "manual-2", name: "Manual2.flac", folderPath: "Cloud", sizeBytes: 64)
        vm.tracks = [lib1, lib2]
        vm.shuffle = false
        vm.loopMode = .off
        vm.playNext(manualSecond)
        vm.playNext(queuedCloud)
        #expect(vm.upNextQueue.map(\.id) == ["queued-cloud", "manual-2"])

        await vm.togglePlayback()
        #expect(vm.currentTrack?.id == "queued-cloud")
        #expect(vm.upNextQueue.map(\.id) == ["manual-2"])

        await vm.playFromUpcomingQueue(manualSecond)
        #expect(vm.currentTrack?.id == "manual-2")
        #expect(vm.upNextQueue.isEmpty)
        await vm.playAdjacent(direction: 1)
        #expect(vm.currentTrack?.id == "lib-1")

        // Auth generation guard: completeEmbeddedWebLogin suspended across logout() MUST NOT resurrect session
        await vm.logout()
        await authGate.reset(open: false)
        let racingLoginTask = Task { @MainActor in
            await vm.completeEmbeddedWebLogin(
                callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=aborted")!,
                cookies: []
            )
        }
        await authGate.waitUntilEntered()
        await vm.logout()
        await authGate.open()
        await racingLoginTask.value
        #expect(vm.isAuthenticated == false)
        #expect(vm.accountStorageKey == nil)
    }

    @Test("StatusKind contract transitions (.info / .error / nil reset) across fixture scenes, validation, and playback failures")
    @MainActor
    func verifyStatusKindContractTransitions() async throws {
        let fixtureURL = repoRootURL().appendingPathComponent("contracts/representative-state.json")
        let fixture = try RepresentativeFixture.load(from: fixtureURL)

        let errorVM = CloudTuneViewModel.fixture(scene: .errorBanner, fixture: fixture)
        #expect(errorVM.statusKind == .error)
        #expect(errorVM.statusMessage == fixture.errorBanner.statusMessage)

        let musicVM = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
        #expect(musicVM.statusKind == .info)

        // Validation failure sets .error; clearing statusMessage resets statusKind to .info
        musicVM.cacheLimitDraft = "64"
        #expect(await musicVM.commitCacheLimitDraft() == false)
        #expect(musicVM.statusKind == .error)
        musicVM.statusMessage = nil
        #expect(musicVM.statusKind == .info)

        // Normal queue operations keep .info even if track title contains words like "失败"
        let trickyTrack = TrackSummary(id: "tricky-1", name: "永不失败的序曲.flac", folderPath: "Music", sizeBytes: 1024)
        musicVM.playNext(trickyTrack)
        #expect(musicVM.statusKind == .info)
        #expect(musicVM.statusMessage?.contains("永不失败的序曲") == true)

        // Unsupported codec failure sets .error
        await musicVM.handlePlaybackPreparationFailure(
            track: TrackSummary(id: "ape-err", name: "Broken.ape", folderPath: "Music", sizeBytes: 512),
            error: CloudTuneError.unsupportedLocalMediaFormat("decode failed"),
            wasLoopback: false,
            resumeTime: 0
        )
        #expect(musicVM.statusKind == .error)
    }

    @Test("QRCodeGenerator maintains high-contrast dark-on-light substrate")
    func verifyQRCodeRendering() throws {
        let png = try #require(QRCodeGenerator.generatePNGData(content: "https://open.e.189.cn/qr/test", dimension: 320))
        let metrics = try SnapshotRenderer.analyzePNGData(png)
        #expect(metrics.width >= 300)
        #expect(metrics.meanLuminance > 0.45)
        #expect(metrics.highContrastPixelCount > 400)
    }

    @Test("playTrack coalesces onto in-flight prefetchTask without cancelling it, and bootstrap vs web login race preserves newer session")
    @MainActor
    func verifyPrefetchPlaybackCoalescingAndBootstrapEpochProtection() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-vm-coal-\(UUID().uuidString)")
        let suiteName = root.appendingPathComponent("Preferences").path
        let isolatedDefaults = try #require(UserDefaults(suiteName: suiteName))
        defer {
            isolatedDefaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
        }

        let mediaPayload = makeSilentWAVData(pcmByteCount: 16_000)

        actor GatedUpstreamStream: UpstreamStreamFetcher {
            let payload: Data
            private(set) var probeCount = 0
            private(set) var bodyStreamCount = 0
            private(set) var cancelledBodyStreamCount = 0
            private var enteredBody = false
            private var isBodyReleased = false
            private var bodyEnteredCont: CheckedContinuation<Void, Never>?
            private var bodyReleaseCont: CheckedContinuation<Void, Never>?

            init(payload: Data) {
                self.payload = payload
            }

            func waitUntilEnteredBodyStream() async {
                if enteredBody { return }
                await withCheckedContinuation { cont in bodyEnteredCont = cont }
            }

            func releaseBodyStream() {
                isBodyReleased = true
                bodyReleaseCont?.resume()
                bodyReleaseCont = nil
            }

            func recordCancelledBody() {
                // A reader that has all its bytes may drop the stream before `finish()` runs; that is no cancelled download.
                if !isBodyReleased { cancelledBodyStreamCount += 1 }
            }

            func openUpstream(url: URL, rangeHeader: String?) async throws -> OpenedUpstreamStream {
                if rangeHeader == "bytes=0-0" {
                    probeCount += 1
                    let probeData = payload.prefix(1)
                    return OpenedUpstreamStream(
                        statusCode: 206,
                        headers: ["content-range": "bytes 0-0/\(payload.count)", "content-length": "1"],
                        finalURL: url,
                        requestHadRange: true,
                        chunks: AsyncThrowingStream { $0.yield(probeData); $0.finish() }
                    )
                }
                bodyStreamCount += 1
                enteredBody = true
                bodyEnteredCont?.resume()
                bodyEnteredCont = nil
                let fullData = payload
                let stream = AsyncThrowingStream<Data, Error> { continuation in
                    let producer = Task {
                        await self.waitForBodyRelease()
                        if Task.isCancelled {
                            self.recordCancelledBody()
                            continuation.finish(throwing: CancellationError())
                            return
                        }
                        continuation.yield(fullData)
                        continuation.finish()
                    }
                    continuation.onTermination = { termination in
                        if case .cancelled = termination {
                            producer.cancel()
                            Task { await self.recordCancelledBody() }
                        }
                    }
                }
                return OpenedUpstreamStream(
                    statusCode: 200,
                    headers: ["content-length": "\(payload.count)"],
                    finalURL: url,
                    requestHadRange: rangeHeader != nil,
                    chunks: stream
                )
            }

            private func waitForBodyRelease() async {
                if isBodyReleased { return }
                await withCheckedContinuation { cont in bodyReleaseCont = cont }
            }
        }

        let gatedStream = GatedUpstreamStream(payload: mediaPayload)
        let refreshGate = AsyncTestGate()
        let resolveCallsState = MutableTestState<[String: Int]>([:])
        let transport = ConfigurableMockCloudTransport { request in
            let url = request.url!
            let query = url.query ?? ""
            if url.path.contains("refreshToken.do") {
                await refreshGate.enterAndWaitIfClosed()
                let body = #"{"accessToken":"at_boot","refreshToken":"rt_boot_next"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
            }
            if url.path.contains("getSessionForPC.action") {
                if query.contains("redirectURL=") {
                    let body = #"{"res_code":0,"loginName":"fresh_web@example.invalid","accessToken":"at_web","refreshToken":"rt_web","sessionKey":"sk_web","sessionSecret":"ss_web"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
                }
                let body = #"{"res_code":0,"loginName":"stale_boot@example.invalid","accessToken":"at_boot","refreshToken":"rt_boot","sessionKey":"sk_boot","sessionSecret":"ss_boot"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
            }
            if url.path.contains("getFileDownloadUrl.action") {
                if let comps = URLComponents(url: url, resolvingAgainstBaseURL: false),
                   let fid = comps.queryItems?.first(where: { $0.name == "fileId" })?.value {
                    resolveCallsState.withValue { $0[fid, default: 0] += 1 }
                }
                let b = #"{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/upcoming.wav"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            return CloudHTTPResponse(statusCode: 200, body: Data("{}".utf8), finalURL: url)
        }
        let staleSeed = try #require(PersistedRefreshCredential(refreshToken: "rt_boot_seed", accountName: "stale_boot@example.invalid"))
        let keychain = InMemoryKeychainBackend(staleSeed)
        let store = try AccountScopedStore(rootDirectory: root)
        let vm = CloudTuneViewModel(
            cloudClient: Cloud189Client(transport: transport),
            accountStore: store,
            keychainBackend: keychain,
            upstreamFetcher: gatedStream,
            userDefaults: isolatedDefaults,
            enableLiveObservers: false
        )
        defer { vm.shutdownForTermination() }
        vm.setVolume(0)

        // 1) Logged-out saveExportDirectoryBookmark returns false
        #expect(await vm.saveExportDirectoryBookmark(root) == false)

        // 2) bootstrap() suspended in restoreSessionWithEpoch while completeEmbeddedWebLogin succeeds MUST NOT wipe web session
        let bootTask = Task { @MainActor in
            await vm.bootstrap()
        }
        await refreshGate.waitUntilEntered()
        await vm.completeEmbeddedWebLogin(
            callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=fresh")!,
            cookies: []
        )
        #expect(vm.isAuthenticated == true)
        #expect(vm.accountName == "fresh_web@example.invalid")

        await refreshGate.open()
        await bootTask.value
        #expect(vm.isAuthenticated == true)
        #expect(vm.accountName == "fresh_web@example.invalid")
        #expect(await vm.cloudClient.activeSession?.loginName == "fresh_web@example.invalid")

        // 3) playTrack(t2) hitting in-flight prefetchingTrackId == t2.id coalesces onto prefetch download without cancelling it
        await vm.updatePlaybackMode(.streamCache)
        let t1 = TrackSummary(id: "coal-1", name: "Current.wav", folderPath: "Music", sizeBytes: UInt64(mediaPayload.count))
        let t2 = TrackSummary(id: "coal-2", name: "Upcoming.wav", folderPath: "Music", sizeBytes: UInt64(mediaPayload.count))
        vm.tracks = [t1, t2]
        vm.shuffle = false
        vm.loopMode = .all
        vm.activeTrack = t1
        vm.currentTrackId = t1.id
        vm.duration = 120
        vm.currentTime = 100

        vm.triggerPrefetchIfNeeded()
        await gatedStream.waitUntilEnteredBodyStream()

        let acctKey = try #require(vm.accountStorageKey)
        let paths = try await store.paths(for: acctKey)
        let expectedCacheURL = paths.cacheDir.appendingPathComponent(
            "\(t2.id)-\(Cloud189Protocol.sanitizeFileName(t2.name))"
        )
        #expect(await vm.transferEngine.hasInFlightCacheDownload(for: expectedCacheURL) == true)

        let playUpcomingTask = Task { @MainActor in
            await vm.playTrack(t2)
        }
        // Deterministically wait for playTrack(t2) to attach as coalesced playback waiter before releasing the body stream
        let coalesceDeadline = ContinuousClock.now + .seconds(30)
        while !(await vm.transferEngine.snapshot().items.contains { $0.kind == "playback" && $0.state == "running" })
            && ContinuousClock.now < coalesceDeadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        #expect(await vm.transferEngine.snapshot().items.contains { $0.kind == "playback" && $0.state == "running" })
        await gatedStream.releaseBodyStream()
        await playUpcomingTask.value

        #expect(vm.currentTrackId == t2.id)
        #expect(resolveCallsState.withValue { $0[t2.id, default: 0] } == 1)
        #expect(await gatedStream.probeCount == 1)
        #expect(await gatedStream.bodyStreamCount == 1)
        #expect(await gatedStream.cancelledBodyStreamCount == 0)
        #expect(try Data(contentsOf: expectedCacheURL) == mediaPayload)
    }

    @Test("Slice 3: PlaybackTimeline observation isolation, visibleTracks/tracksById memoization, rapid playTrack switch + logout race, and MacPopUpMenuButton geometry")
    @MainActor
    func verifyPlaybackTimelineIsolationMemoizationAndRapidPlayLogoutRace() async throws {
        let fixtureURL = repoRootURL().appendingPathComponent("contracts/representative-state.json")
        let fixture = try RepresentativeFixture.load(from: fixtureURL)
        let vm = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)

        // 1) PlaybackTimeline reactive isolation: mutating timeline.currentTime / duration MUST NOT invalidate workspace/table observation
        final class FlagBox: @unchecked Sendable {
            var fired = false
        }
        let workspaceFlag = FlagBox()
        let timelineFlag = FlagBox()

        withObservationTracking {
            _ = vm.isAuthenticated
            _ = vm.activeModule
            _ = vm.visibleTracks
            _ = vm.currentTrackId
            _ = vm.currentTrack
            _ = vm.isPlaying
            _ = vm.shuffle
            _ = vm.loopMode
            _ = vm.upcomingTracks(limit: 200)
            _ = vm.canSkipNext
            _ = vm.canSkipPrevious
        } onChange: {
            workspaceFlag.fired = true
        }

        withObservationTracking {
            _ = vm.timeline.currentTime
            _ = vm.timeline.duration
        } onChange: {
            timelineFlag.fired = true
        }

        vm.timeline.currentTime = 142.75
        vm.timeline.duration = 416.0
        vm.currentTime = 185.25
        #expect(timelineFlag.fired == true)
        #expect(workspaceFlag.fired == false)

        // 2) O(1) tracksById / trackIndexById, fixture nowPlaying artist/album backfill, & memoized visibleTracks
        #expect(vm.tracksById.count == fixture.libraryTracks.count)
        for (idx, item) in vm.tracks.enumerated() {
            #expect(vm.tracksById[item.id] == item)
            #expect(vm.trackIndexById[item.id] == idx)
            if item.id == fixture.nowPlaying.trackId {
                #expect(item.artist == fixture.nowPlaying.artist)
                #expect(item.album == fixture.nowPlaying.album)
                #expect(item.displayArtist == fixture.nowPlaying.artist)
            } else {
                #expect(item == fixture.libraryTracks[idx])
            }
        }
        #expect(vm.activeTrack?.displayArtist == fixture.nowPlaying.artist)
        #expect(vm.activeTrack?.displayAlbum == fixture.nowPlaying.album)
        vm.searchQuery = "   "
        #expect(vm.visibleTracks.count == fixture.libraryTracks.count)
        let visibleQueryFlag = FlagBox()
        withObservationTracking {
            _ = vm.visibleTracks
        } onChange: {
            visibleQueryFlag.fired = true
        }
        // Whitespace-equivalent query change does NOT re-trigger visibleTracks observers
        vm.searchQuery = " "
        #expect(visibleQueryFlag.fired == false)

        vm.searchQuery = "waltz"
        #expect(visibleQueryFlag.fired == true)
        #expect(vm.visibleTracks.map(\.id) == ["track-waltz-02"])
        vm.searchQuery = ""
        #expect(vm.visibleTracks.count == fixture.libraryTracks.count)

        #if os(macOS)
        // 3) MacPopUpMenuButton PopUpTriggerNSView coordinate orientation, accessibilityPerformPress, and hover reset
        let triggerView = MacPopUpMenuButton.PopUpTriggerNSView(frame: NSRect(x: 0, y: 0, width: 28, height: 28))
        triggerView.configure(systemImage: "ellipsis.circle", accessibilityTitle: "账户操作")
        #expect(triggerView.isFlipped == true)
        #expect(triggerView.menuPopUpAnchorPoint == NSPoint(x: 0, y: 32))
        var pressedViaAccessibility = false
        triggerView.onTrigger = { view in
            pressedViaAccessibility = true
            view.resetInteractionState()
        }
        triggerView.mouseEntered(with: NSEvent())
        #expect(triggerView.isHovered == true)
        #expect(triggerView.accessibilityPerformPress() == true)
        #expect(pressedViaAccessibility == true)
        #expect(triggerView.isHovered == false)
        #endif

        // 4) Rapid playTrack switching + concurrent logout race + live ViewModel off-MainActor remote command dispatch
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-race-\(UUID().uuidString)")
        let suiteName = root.appendingPathComponent("Preferences").path
        let defaults = try #require(UserDefaults(suiteName: suiteName))
        defer {
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
        }

        let rapidGate = AsyncTestGate(initiallyOpen: true)
        let enteredCountState = MutableTestState<Int>(0)
        let waitUntilEnteredAtLeast: @Sendable (Int) async -> Void = { target in
            let deadline = ContinuousClock.now + .seconds(30)
            while enteredCountState.withValue({ $0 }) < target && ContinuousClock.now < deadline {
                try? await Task.sleep(for: .milliseconds(5))
            }
        }
        let silentWavPayload = makeSilentWAVData()
        let transport = ConfigurableMockCloudTransport { request in
            let url = request.url!
            if url.path.contains("getSessionForPC.action") {
                let b = #"{"res_code":0,"loginName":"rapid@example.invalid","accessToken":"at","refreshToken":"rt","sessionKey":"sk","sessionSecret":"ss"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            if url.path.contains("getFileDownloadUrl.action") {
                enteredCountState.withValue { $0 += 1 }
                await rapidGate.enterAndWaitIfClosed()
                let fid = URLComponents(url: url, resolvingAgainstBaseURL: false)?
                    .queryItems?.first(where: { $0.name == "fileId" })?.value ?? "x"
                let b = #"{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/\#(fid).wav"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            return CloudHTTPResponse(statusCode: 200, body: Data("{}".utf8), finalURL: url)
        }
        let store = try AccountScopedStore(rootDirectory: root)
        let liveVM = CloudTuneViewModel(
            cloudClient: Cloud189Client(transport: transport),
            accountStore: store,
            keychainBackend: InMemoryKeychainBackend(),
            upstreamFetcher: StaticAudioStreamFetcher(payload: silentWavPayload),
            upstreamSessionPool: UpstreamSessionPool(),
            userDefaults: defaults,
            enableLiveObservers: true
        )
        defer { liveVM.shutdownForTermination() }
        liveVM.setVolume(0)

        await liveVM.completeEmbeddedWebLogin(
            callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=rapid")!,
            cookies: []
        )
        await liveVM.updatePlaybackMode(.streamCache)
        let r1 = TrackSummary(id: "r-1", name: "Rapid1.wav", folderPath: "Music", sizeBytes: UInt64(silentWavPayload.count))
        let r2 = TrackSummary(id: "r-2", name: "Rapid2.wav", folderPath: "Music", sizeBytes: UInt64(silentWavPayload.count))
        let r3 = TrackSummary(id: "r-3", name: "Rapid3.wav", folderPath: "Music", sizeBytes: UInt64(silentWavPayload.count))
        liveVM.tracks = [r1, r2, r3]

        await rapidGate.reset(open: false)
        let switch1 = Task { @MainActor in await liveVM.playTrack(r1) }
        await waitUntilEnteredAtLeast(1)
        let switch2 = Task { @MainActor in await liveVM.playTrack(r2) }
        await waitUntilEnteredAtLeast(2)
        let switch3 = Task { @MainActor in await liveVM.playTrack(r3) }
        await waitUntilEnteredAtLeast(3)
        await rapidGate.open()
        await switch1.value
        await switch2.value
        await switch3.value

        #expect(liveVM.currentTrackId == r3.id)
        #expect(liveVM.activeTrack?.id == r3.id)
        #expect(await liveVM.streamServer?.registeredSourceCount == 1)

        // Invoke liveVM's remote command target off-MainActor
        #if canImport(MediaPlayer)
        let remotePauseResult = await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                continuation.resume(returning: (!Thread.isMainThread, liveVM.invokeRemoteCommandForTesting(.pause)))
            }
        }
        #expect(remotePauseResult.0 == true)
        #expect(remotePauseResult.1 == true)
        #endif

        // Rapid playTrack burst raced concurrently with logout()
        await rapidGate.reset(open: false)
        let racePlayA = Task { @MainActor in await liveVM.playTrack(r1) }
        await waitUntilEnteredAtLeast(4)
        let racePlayB = Task { @MainActor in await liveVM.playTrack(r2) }
        await waitUntilEnteredAtLeast(5)
        async let logoutOp: Void = liveVM.logout()
        await rapidGate.open()
        _ = await logoutOp
        await racePlayA.value
        await racePlayB.value

        #expect(liveVM.isAuthenticated == false)
        #expect(liveVM.currentTrack == nil)
        #expect(liveVM.activeTrack == nil)
        #expect(liveVM.isPlaying == false)
        #expect(liveVM.loadingTrackId == nil)
        #expect(liveVM.timeline.currentTime == 0)
        #expect(await liveVM.streamServer?.registeredSourceCount == 0)
        #expect(liveVM.transferSnapshot.items.isEmpty)
    }

    #if os(macOS)
    @Test("macOS full-state Light & Dark offscreen PNG rendering and glyph pixel contrast")
    @MainActor
    func verifyMacOSLightAndDarkSnapshots() async throws {
        let root = repoRootURL()
        let fixture = try RepresentativeFixture.load(from: root.appendingPathComponent("contracts/representative-state.json"))
        let shouldWriteDisk = ProcessInfo.processInfo.environment["CLOUDTUNE_RENDER_SNAPSHOTS"] == "1"
        let outRoot = URL(
            fileURLWithPath: ProcessInfo.processInfo.environment["CLOUDTUNE_SNAPSHOT_DIR"]
                ?? root.appendingPathComponent("artifacts/snapshots/macos").path
        )
        if shouldWriteDisk {
            try FileManager.default.createDirectory(at: outRoot.appendingPathComponent("light"), withIntermediateDirectories: true)
            try FileManager.default.createDirectory(at: outRoot.appendingPathComponent("dark"), withIntermediateDirectories: true)
        }

        let analyzeAndPersistOffMain: @Sendable (Data, URL?) async throws -> SnapshotPixelMetrics = { pngData, destinationURL in
            try await Task.detached(priority: .userInitiated) {
                if let destinationURL {
                    try pngData.write(to: destinationURL, options: .atomic)
                }
                return try SnapshotRenderer.analyzePNGData(pngData)
            }.value
        }

        #expect(SnapshotScene.allCases.count == 9)

        for scene in SnapshotScene.allCases {
            await Task.yield()
            let lightPNG = try SnapshotRenderer.renderMacScenePNG(scene: scene, fixture: fixture, isDark: false)
            let lightMetrics = try await analyzeAndPersistOffMain(
                lightPNG,
                shouldWriteDisk ? outRoot.appendingPathComponent("light/\(scene.rawValue).png") : nil
            )

            await Task.yield()
            let darkPNG = try SnapshotRenderer.renderMacScenePNG(scene: scene, fixture: fixture, isDark: true)
            let darkMetrics = try await analyzeAndPersistOffMain(
                darkPNG,
                shouldWriteDisk ? outRoot.appendingPathComponent("dark/\(scene.rawValue).png") : nil
            )

            #expect(lightMetrics.isNonBlankAndLegible, "Light snapshot \(scene.rawValue) failed pixel contrast check")
            #expect(darkMetrics.isNonBlankAndLegible, "Dark snapshot \(scene.rawValue) failed pixel contrast check")
            #expect(lightMetrics.meanLuminance > 0.65, "Light snapshot \(scene.rawValue) should have warm light luminance")
            #expect(darkMetrics.meanLuminance < 0.35, "Dark snapshot \(scene.rawValue) should have pine-night dark luminance")
        }

        // Verify v1.3 macOS Mini Player, Album Grid / Album Stage + Synced Lyrics, and Immersive Full-Screen Player surfaces
        for isDark in [false, true] {
            let folder = isDark ? "dark" : "light"
            let mode: AppearanceMode = isDark ? .dark : .light

            // 10-mini-player-square.png (300×300)
            await Task.yield()
            let squareVM = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
            squareVM.appearancePreference = mode
            squareVM.isShowingMiniPlayer = true
            squareVM.isPlaying = false // paused keeps the overlay controls visible without a pointer
            let squarePNG = try SnapshotRenderer.renderMacCustomViewPNG(
                MacMiniPlayerView(
                    viewModel: squareVM,
                    initialStyle: .artworkSquare
                ),
                isDark: isDark,
                size: CGSize(width: 300, height: 300)
            )
            let squareMetrics = try await analyzeAndPersistOffMain(
                squarePNG,
                shouldWriteDisk ? outRoot.appendingPathComponent("\(folder)/10-mini-player-square.png") : nil
            )
            #expect(squareMetrics.isCompactSurfaceLegible, "\(folder) 10-mini-player-square failed compact legibility")
            if isDark {
                #expect(squareMetrics.meanLuminance < 0.36)
            } else {
                #expect(squareMetrics.meanLuminance > 0.52)
            }

            // 11-mini-player-strip.png (380×440)
            await Task.yield()
            let stripVM = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
            stripVM.appearancePreference = mode
            stripVM.isShowingMiniPlayer = true
            let stripPNG = try SnapshotRenderer.renderMacCustomViewPNG(
                MacMiniPlayerView(
                    viewModel: stripVM,
                    initialStyle: .compactStrip,
                    initialDrawerExpanded: true,
                    initialDrawerTab: .lyrics
                ),
                isDark: isDark,
                size: CGSize(width: 380, height: 440)
            )
            let stripMetrics = try await analyzeAndPersistOffMain(
                stripPNG,
                shouldWriteDisk ? outRoot.appendingPathComponent("\(folder)/11-mini-player-strip.png") : nil
            )
            #expect(stripMetrics.isCompactSurfaceLegible, "\(folder) 11-mini-player-strip failed compact legibility")
            if isDark {
                #expect(stripMetrics.meanLuminance < 0.35)
            } else {
                #expect(stripMetrics.meanLuminance > 0.65)
            }

            // Verify Apple Music Album Grid view mode legibility before switching to Album Stage
            await Task.yield()
            let gridVM = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
            gridVM.appearancePreference = mode
            gridVM.libraryViewMode = .albums
            #expect(!gridVM.visibleAlbumGroups.isEmpty)
            let gridPNG = try SnapshotRenderer.renderMacCustomViewPNG(
                MacWorkspaceView(viewModel: gridVM),
                isDark: isDark,
                size: CGSize(width: 1460, height: 930)
            )
            let gridMetrics = try await analyzeAndPersistOffMain(gridPNG, nil)
            #expect(gridMetrics.isNonBlankAndLegible, "\(folder) albums grid failed legibility check")
            if isDark {
                #expect(gridMetrics.meanLuminance < 0.35)
            } else {
                #expect(gridMetrics.meanLuminance > 0.65)
            }

            // 12-album-stage-lyrics.png (1460×930)
            await Task.yield()
            let stageVM = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
            stageVM.appearancePreference = mode
            stageVM.libraryViewMode = .albums
            stageVM.isShowingAlbumStage = true
            stageVM.isShowingNowPlaying = true
            stageVM.inspectorTab = .lyrics
            let stagePNG = try SnapshotRenderer.renderMacCustomViewPNG(
                MacWorkspaceView(viewModel: stageVM),
                isDark: isDark,
                size: CGSize(width: 1460, height: 930)
            )
            let stageMetrics = try await analyzeAndPersistOffMain(
                stagePNG,
                shouldWriteDisk ? outRoot.appendingPathComponent("\(folder)/12-album-stage-lyrics.png") : nil
            )
            #expect(stageMetrics.isNonBlankAndLegible, "\(folder) 12-album-stage-lyrics failed legibility")
            if isDark {
                #expect(stageMetrics.meanLuminance < 0.35)
            } else {
                #expect(stageMetrics.meanLuminance > 0.60)
            }

            // 13-fullscreen-player.png (1460×930, dark fluid theater in both themes)
            await Task.yield()
            let fullVM = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
            fullVM.appearancePreference = mode
            fullVM.isShowingFullScreenPlayer = true
            let fullPNG = try SnapshotRenderer.renderMacCustomViewPNG(
                MacWorkspaceView(viewModel: fullVM),
                isDark: isDark,
                size: CGSize(width: 1460, height: 930)
            )
            let fullMetrics = try await analyzeAndPersistOffMain(
                fullPNG,
                shouldWriteDisk ? outRoot.appendingPathComponent("\(folder)/13-fullscreen-player.png") : nil
            )
            #expect(fullMetrics.isNonBlankAndLegible, "\(folder) 13-fullscreen-player failed legibility")
            #expect(fullMetrics.meanLuminance < 0.35, "\(folder) 13-fullscreen-player must maintain dark theater contrast")
        }
    }

    @Test("macOS live mainWindow and preferencesWindow NSAppearance Light/Dark runtime switching")
    @MainActor
    func verifyMacOSLiveWindowAppearanceSwitching() throws {
        let root = repoRootURL()
        let fixture = try RepresentativeFixture.load(from: root.appendingPathComponent("contracts/representative-state.json"))
        let vm = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)

        let mainWindow = MacWindowChrome.makeMainWindow(
            viewModel: vm,
            size: NSSize(width: 1280, height: 820)
        )
        let prefsWindow = MacWindowChrome.makePreferencesWindow(viewModel: vm)

        defer {
            prefsWindow.orderOut(nil)
            mainWindow.orderOut(nil)
        }

        func captureLuminance(of window: NSWindow) throws -> Double {
            let contentView = try #require(window.contentView)
            contentView.layoutSubtreeIfNeeded()
            let bounds = contentView.bounds
            let rep = try #require(contentView.bitmapImageRepForCachingDisplay(in: bounds))
            contentView.cacheDisplay(in: bounds, to: rep)
            let png = try #require(rep.representation(using: .png, properties: [:]))
            return try SnapshotRenderer.analyzePNGData(png).meanLuminance
        }

        // 1) Switch both windows to explicit Light (.aqua)
        vm.appearancePreference = .light
        let aqua = try #require(MacWindowChrome.resolvedAppearance(for: .light))
        MacWindowChrome.applyMainWindowAppearance(to: mainWindow, viewModel: vm)
        prefsWindow.appearance = aqua
        RunLoop.main.run(until: Date().addingTimeInterval(0.04))
        #expect(mainWindow.effectiveAppearance.bestMatch(from: [.aqua, .darkAqua]) == .aqua)
        #expect(prefsWindow.effectiveAppearance.bestMatch(from: [.aqua, .darkAqua]) == .aqua)
        let mainLightLum = try captureLuminance(of: mainWindow)
        let prefsLightLum = try captureLuminance(of: prefsWindow)
        #expect(mainLightLum > 0.65)
        #expect(prefsLightLum > 0.65)

        // 2) Switch both windows live to Dark (.darkAqua)
        vm.appearancePreference = .dark
        let darkAqua = try #require(MacWindowChrome.resolvedAppearance(for: .dark))
        MacWindowChrome.applyMainWindowAppearance(to: mainWindow, viewModel: vm)
        prefsWindow.appearance = darkAqua
        RunLoop.main.run(until: Date().addingTimeInterval(0.04))
        #expect(mainWindow.effectiveAppearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua)
        #expect(prefsWindow.effectiveAppearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua)
        let mainDarkLum = try captureLuminance(of: mainWindow)
        let prefsDarkLum = try captureLuminance(of: prefsWindow)
        #expect(mainDarkLum < 0.35)
        #expect(prefsDarkLum < 0.35)
    }

    @Test("macOS status bar template icon isTemplate == true, bright on dark menu bar, and dark on light menu bar")
    @MainActor
    func verifyMacOSStatusBarTemplateIconLegibility() throws {
        let idleImage = MacMenuBarIconFactory.makeStatusBarTemplateImage(isPlaying: false)
        let playingImage = MacMenuBarIconFactory.makeStatusBarTemplateImage(isPlaying: true)
        #expect(idleImage.isTemplate == true)
        #expect(playingImage.isTemplate == true)
        #expect(idleImage.size == NSSize(width: 18, height: 18))
        #expect(playingImage.size == NSSize(width: 18, height: 18))

        func decodePixelLuminances(_ pngData: Data) throws -> [Double] {
            let src = try #require(CGImageSourceCreateWithData(pngData as CFData, nil))
            let cgImg = try #require(CGImageSourceCreateImageAtIndex(src, 0, nil))
            let w = cgImg.width
            let h = cgImg.height
            let bytesPerRow = w * 4
            var raw = [UInt8](repeating: 0, count: h * bytesPerRow)
            let space = CGColorSpaceCreateDeviceRGB()
            let ctx = try #require(CGContext(
                data: &raw,
                width: w,
                height: h,
                bitsPerComponent: 8,
                bytesPerRow: bytesPerRow,
                space: space,
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
            ))
            ctx.draw(cgImg, in: CGRect(x: 0, y: 0, width: w, height: h))
            var lums: [Double] = []
            lums.reserveCapacity(w * h)
            for idx in stride(from: 0, to: raw.count, by: 4) {
                let r = Double(raw[idx]) / 255.0
                let g = Double(raw[idx + 1]) / 255.0
                let b = Double(raw[idx + 2]) / 255.0
                lums.append(0.2126 * r + 0.7152 * g + 0.0722 * b)
            }
            return lums
        }

        for isPlaying in [false, true] {
            let darkBarPNG = try SnapshotRenderer.renderMacStatusBarIconSamplePNG(
                isPlaying: isPlaying,
                isDarkMenuBar: true
            )
            let lightBarPNG = try SnapshotRenderer.renderMacStatusBarIconSamplePNG(
                isPlaying: isPlaying,
                isDarkMenuBar: false
            )
            let darkLums = try decodePixelLuminances(darkBarPNG)
            let lightLums = try decodePixelLuminances(lightBarPNG)

            // Dark menu bar (#141619, lum ~0.085): foreground template icon pixels must be bright white/silver (> 0.55)
            // and must NEVER render pitch-black pixels (< 0.04)
            let brightOnDarkCount = darkLums.filter { $0 > 0.55 }.count
            let pitchBlackOnDarkCount = darkLums.filter { $0 < 0.04 }.count
            let maxDarkBarLum = darkLums.max() ?? 0
            #expect(brightOnDarkCount >= 36, "Expected bright foreground glyph pixels on dark menu bar (playing=\(isPlaying)), got \(brightOnDarkCount)")
            #expect(maxDarkBarLum > 0.70, "Expected crisp bright highlight on dark menu bar, max luminance=\(maxDarkBarLum)")
            #expect(pitchBlackOnDarkCount == 0, "Template icon must never draw pure black pixels on dark menu bar")

            // Light menu bar (#EFF1F5, lum ~0.945): foreground template icon pixels must be deep charcoal (< 0.40)
            let darkOnLightCount = lightLums.filter { $0 < 0.40 }.count
            let minLightBarLum = lightLums.min() ?? 1.0
            #expect(darkOnLightCount >= 36, "Expected dark foreground glyph pixels on light menu bar (playing=\(isPlaying)), got \(darkOnLightCount)")
            #expect(minLightBarLum < 0.25, "Expected deep charcoal ink on light menu bar, min luminance=\(minLightBarLum)")
        }

        // Playing state draws acoustic wave arcs distinct from idle state
        let idleDarkLums = try decodePixelLuminances(
            SnapshotRenderer.renderMacStatusBarIconSamplePNG(isPlaying: false, isDarkMenuBar: true)
        )
        let playDarkLums = try decodePixelLuminances(
            SnapshotRenderer.renderMacStatusBarIconSamplePNG(isPlaying: true, isDarkMenuBar: true)
        )
        #expect(idleDarkLums.count == playDarkLums.count)
        let changedPixelCount = zip(idleDarkLums, playDarkLums).filter { abs($0 - $1) > 0.15 }.count
        #expect(changedPixelCount >= 20)
    }

    @Test("macOS ViewModel uses MacFileCredentialBackend by default, restarts >3.5s on previous, toggles mute, and auto-queues cloud folder")
    @MainActor
    func verifyMacOSDefaultCredentialBackendRestartMuteAndFolderQueue() async throws {
        let tempRoot = FileManager.default.temporaryDirectory
            .appendingPathComponent("cloudtune-mac-v13-\(UUID().uuidString)", isDirectory: true)
        let suiteName = tempRoot.appendingPathComponent("Preferences").path
        let isolatedDefaults = try #require(UserDefaults(suiteName: suiteName))
        defer {
            isolatedDefaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: tempRoot)
        }
        let isolatedStore = try AccountScopedStore(rootDirectory: tempRoot)

        // 1) Default macOS init (keychainBackend: nil) must wire MacFileCredentialBackend
        let defaultMacVM = CloudTuneViewModel(
            accountStore: isolatedStore,
            keychainBackend: nil,
            userDefaults: isolatedDefaults,
            enableLiveObservers: false
        )
        let usesMacFileBackend = Mirror(reflecting: defaultMacVM).children.contains { child in
            child.value is MacFileCredentialBackend
        }
        #expect(usesMacFileBackend == true)

        // 2) Mute toggle preserves & restores saved unmuted volume
        defaultMacVM.setVolume(0.72)
        #expect(defaultMacVM.isMuted == false)
        defaultMacVM.toggleMute()
        #expect(defaultMacVM.isMuted == true)
        #expect(defaultMacVM.volume == 0.0)
        defaultMacVM.toggleMute()
        #expect(defaultMacVM.isMuted == false)
        #expect(abs(defaultMacVM.volume - 0.72) < 0.001)

        // 3) >= 3.5s previous restarts at 0:00; < 3.5s skips to previous track; playTrackFromCloudFolder queues trailing folder tracks
        let fixture = try RepresentativeFixture.load(
            from: repoRootURL().appendingPathComponent("contracts/representative-state.json")
        )
        let restartVM = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
        restartVM.shuffle = false
        restartVM.loopMode = .all
        let restartTrackId = try #require(restartVM.currentTrackId)
        restartVM.timeline.duration = 240.0
        restartVM.timeline.currentTime = 12.5
        await restartVM.playAdjacent(direction: -1)
        #expect(restartVM.currentTrackId == restartTrackId)
        #expect(restartVM.timeline.currentTime == 0.0)

        try FileManager.default.createDirectory(at: tempRoot, withIntermediateDirectories: true)
        let localSilentWavURL = tempRoot.appendingPathComponent("silent.wav")
        try makeSilentWAVData().write(to: localSilentWavURL, options: .atomic)
        let localWavURLString = localSilentWavURL.absoluteString

        let folderTransport = ConfigurableMockCloudTransport { request in
            let url = request.url ?? URL(string: "https://cloud.189.cn/")!
            if url.path.contains("getSessionForPC.action") {
                let b = #"{"res_code":0,"loginName":"macv13@example.invalid","accessToken":"at","refreshToken":"rt","sessionKey":"sk","sessionSecret":"ss"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            if url.path.contains("getFileDownloadUrl.action") {
                let body = #"{"res_code":0,"fileDownloadUrl":"\#(localWavURLString)"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
            }
            return CloudHTTPResponse(statusCode: 200, body: Data("{}".utf8), finalURL: url)
        }

        let vm = CloudTuneViewModel(
            cloudClient: Cloud189Client(transport: folderTransport),
            accountStore: isolatedStore,
            keychainBackend: InMemoryKeychainBackend(),
            userDefaults: isolatedDefaults,
            enableLiveObservers: false
        )
        defer { vm.shutdownForTermination() }
        vm.setVolume(0)
        vm.retryBaseDelayMs = 0
        await vm.completeEmbeddedWebLogin(
            callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=macv13")!,
            cookies: []
        )
        await vm.updatePlaybackMode(.streamCache)

        let largeBytes: UInt64 = 32 * 1024 * 1024
        let lib = [
            TrackSummary(id: "t-01", name: "01. Prelude.flac", folderPath: "Chamber", sizeBytes: largeBytes),
            TrackSummary(id: "t-02", name: "02. Waltz.flac", folderPath: "Chamber", sizeBytes: largeBytes),
            TrackSummary(id: "t-03", name: "03. Finale.flac", folderPath: "Chamber", sizeBytes: largeBytes)
        ]
        vm.shuffle = false
        vm.loopMode = .all
        vm.tracks = lib

        await vm.playTrack(lib[1])
        #expect(vm.currentTrackId == lib[1].id)

        // < 3.5s: pressing Previous steps to lib[0]
        vm.timeline.currentTime = 1.4
        await vm.playAdjacent(direction: -1)
        #expect(vm.currentTrackId == lib[0].id)

        // playTrackFromCloudFolder plays target and queues remaining audio files in the same folder
        let folderAudios = [
            TrackSummary(id: "f-01", name: "01. Aria.flac", folderPath: "FolderA", sizeBytes: largeBytes),
            TrackSummary(id: "f-02", name: "02. Variation I.flac", folderPath: "FolderA", sizeBytes: largeBytes),
            TrackSummary(id: "f-03", name: "03. Variation II.flac", folderPath: "FolderA", sizeBytes: largeBytes),
            TrackSummary(id: "f-04", name: "04. Variation III.flac", folderPath: "FolderA", sizeBytes: largeBytes)
        ]
        await vm.playTrackFromCloudFolder(folderAudios[1], folderAudioFiles: folderAudios)
        #expect(vm.currentTrackId == folderAudios[1].id)
        #expect(vm.upNextQueue.map(\.id) == [folderAudios[2].id, folderAudios[3].id])

        // A folder track has no place in the library order: Previous returns to what was playing before it, Next comes back
        vm.timeline.currentTime = 1.4
        await vm.playAdjacent(direction: -1)
        #expect(vm.currentTrackId == lib[0].id)
        #expect(vm.upNextQueue.map(\.id) == folderAudios.dropFirst().map(\.id))
    }

    @Test("Slice 5: table header sort drives next/previous, transfer ticks keep the rows, ImageIO bucket downsampling, and activeLyricLineIndex stability")
    @MainActor
    func verifyMacLibrarySortDrivesQueueAndDownsampledArtwork() throws {
        let fixture = try RepresentativeFixture.load(
            from: repoRootURL().appendingPathComponent("contracts/representative-state.json")
        )
        let vm = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
        vm.tracks = (0..<250).map { idx in
            TrackSummary(
                id: "sort-track-\(idx)",
                name: String(format: "%03d - Sonata Movement.flac", 250 - idx),
                folderPath: "Music/Album \(idx % 12)",
                sizeBytes: UInt64(18 * 1024 * 1024),
                title: String(format: "Sonata No. %03d", 250 - idx),
                artist: "Artist \(idx % 17)",
                album: "Album \(idx % 12)"
            )
        }

        let hosting = NSHostingView(
            rootView: MacWorkspaceView(viewModel: vm)
                .frame(width: 1180, height: 760)
        )
        let window = NSWindow(
            contentRect: NSRect(x: -4000, y: -4000, width: 1180, height: 760),
            styleMask: [.titled, .closable, .resizable],
            backing: .buffered,
            defer: false
        )
        window.isReleasedWhenClosed = false
        window.contentView = hosting
        hosting.layoutSubtreeIfNeeded()
        RunLoop.main.run(until: Date().addingTimeInterval(0.03))
        defer { window.close() }

        // The table opens in library order; header clicks sort it, and next/previous follow what is on screen.
        func nextTitles() -> [String] { vm.upcomingTracks(limit: 2).map(\.displayTitle) }
        func settle() {
            hosting.layoutSubtreeIfNeeded()
            RunLoop.main.run(until: Date().addingTimeInterval(0.05))
        }
        func libraryTable() -> NSTableView? {
            var views: [NSView] = [hosting]
            while let view = views.popLast() {
                if let table = view as? NSTableView, table.numberOfColumns >= 4 { return table }
                views.append(contentsOf: view.subviews)
            }
            return nil
        }
        vm.shuffle = false
        vm.upNextQueue = []
        vm.currentTrackId = "sort-track-0"
        #expect(nextTitles() == ["Sonata No. 249", "Sonata No. 248"])

        let titleSort = try #require(libraryTable()?.tableColumns.first?.sortDescriptorPrototype)
        libraryTable()?.sortDescriptors = [titleSort]
        settle()
        vm.currentTrackId = "sort-track-249"
        #expect(nextTitles() == ["Sonata No. 002", "Sonata No. 003"])
        // Tags read while a search narrows the table move the track in the play order as well.
        vm.searchQuery = "Sonata No. 00"
        settle()
        vm.tracks[249].title = "Sonata No. 005 bis"
        settle()
        #expect(nextTitles() == ["Sonata No. 006", "Sonata No. 007"])
        vm.tracks[249].title = "Sonata No. 001"
        vm.searchQuery = ""
        settle()

        libraryTable()?.sortDescriptors = [try #require(titleSort.reversedSortDescriptor as? NSSortDescriptor)]
        settle()
        #expect(libraryTable()?.sortDescriptors.first?.ascending == false)
        vm.currentTrackId = "sort-track-248"
        #expect(nextTitles().first == "Sonata No. 001")

        libraryTable()?.sortDescriptors = [titleSort]
        settle()
        #expect(libraryTable()?.sortDescriptors.isEmpty == true)
        vm.currentTrackId = "sort-track-0"
        #expect(nextTitles() == ["Sonata No. 249", "Sonata No. 248"])

        let generation = vm.visibleTracksGeneration
        for tick in 1...30 {
            let speed = UInt64(6_500_000 + tick * 42_000)
            let item = TransferStatus(
                id: "xfer-tick-1",
                label: "Symphony.flac",
                kind: "cache",
                state: "running",
                bytesPerSecond: speed,
                transferredBytes: UInt64(tick * 524_288),
                totalBytes: 32 * 1024 * 1024
            )
            vm.transferProgress.snapshot = TransferSnapshotPayload(
                totalSpeedBytesPerSecond: speed,
                items: [item]
            )
            hosting.layoutSubtreeIfNeeded()
            RunLoop.main.run(until: Date().addingTimeInterval(0.004))
        }
        #expect(vm.visibleTracksGeneration == generation)

        // ImageIO bucket downsampling: 1600x1600 PNG decodes into exact 64 / 96 / 256 / 768 cached pixel buckets
        let rep = try #require(
            NSBitmapImageRep(
                bitmapDataPlanes: nil,
                pixelsWide: 1600,
                pixelsHigh: 1600,
                bitsPerSample: 8,
                samplesPerPixel: 4,
                hasAlpha: true,
                isPlanar: false,
                colorSpaceName: .deviceRGB,
                bytesPerRow: 0,
                bitsPerPixel: 0
            )
        )
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
        NSColor.systemTeal.setFill()
        NSRect(x: 0, y: 0, width: 1600, height: 1600).fill()
        NSGraphicsContext.restoreGraphicsState()
        let largePNG = try #require(rep.representation(using: .png, properties: [:]))

        #expect(DecodedImageCache.pixelBucket(forPointSize: 30, displayScale: 2.0) == 64)
        #expect(DecodedImageCache.pixelBucket(forPointSize: 112, displayScale: 2.0) == 256)
        #expect(DecodedImageCache.pixelBucket(forPointSize: 300, displayScale: 2.0) == 768)

        for bucket in [64, DecodedImageCache.backdropPixelBucket, 256, 768] {
            let decoded = try #require(DecodedImageCache.shared.cgImage(for: largePNG, maxPixelSize: bucket))
            #expect(decoded.width == bucket)
            #expect(decoded.height == bucket)
        }

        // PlaybackTimeline.activeLyricLineIndex only mutates when crossing lyric timestamps
        let lyrics = LyricsParser.parse(data: Data("[00:00.00] Intro\n[00:10.00] Verse One\n[00:20.00] Chorus".utf8))
        let timeline = PlaybackTimeline(currentTime: 1.0, duration: 60.0)
        timeline.updateLyricsDocument(lyrics)
        #expect(timeline.activeLyricLineIndex == 0)

        var lyricInvalidations = 0
        for step in 1...8 {
            let fired = MutableTestState(false)
            withObservationTracking {
                _ = timeline.activeLyricLineIndex
            } onChange: {
                fired.withValue { $0 = true }
            }
            timeline.currentTime = 1.0 + Double(step) * 0.5 // stays in [0.0, 10.0)
            if fired.withValue({ $0 }) { lyricInvalidations += 1 }
        }
        #expect(lyricInvalidations == 0)
        #expect(timeline.activeLyricLineIndex == 0)

        let crossedLineFired = MutableTestState(false)
        withObservationTracking {
            _ = timeline.activeLyricLineIndex
        } onChange: {
            crossedLineFired.withValue { $0 = true }
        }
        timeline.currentTime = 11.2
        #expect(crossedLineFired.withValue { $0 } == true)
        #expect(timeline.activeLyricLineIndex == 1)

        // MacWorkspaceView music table "歌手" column fallback to nowPlayingMetadata?.artist when track.artist is nil
        let backfilledVM = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
        backfilledVM.appearancePreference = .light
        let fallbackOnlyVM = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
        fallbackOnlyVM.appearancePreference = .light
        var stripped = fallbackOnlyVM.tracks
        if let activeIdx = stripped.firstIndex(where: { $0.id == fixture.nowPlaying.trackId }) {
            stripped[activeIdx].artist = nil
        }
        fallbackOnlyVM.tracks = stripped
        #expect(fallbackOnlyVM.tracks.first(where: { $0.id == fixture.nowPlaying.trackId })?.displayArtist == nil)

        // Compares what lies below the toolbar: AppKit does not antialias the search field's prompt the same way every time.
        func renderTable(_ viewModel: CloudTuneViewModel) throws -> Data {
            let png = try SnapshotRenderer.renderMacCustomViewPNG(
                MacWorkspaceView(viewModel: viewModel),
                isDark: false,
                size: CGSize(width: 1280, height: 820)
            )
            let image = try #require(NSBitmapImageRep(data: png)?.cgImage)
            let toolbarHeight = image.height / 10
            let table = try #require(image.cropping(to: CGRect(
                x: 0, y: toolbarHeight, width: image.width, height: image.height - toolbarHeight
            )))
            return try #require(NSBitmapImageRep(cgImage: table).tiffRepresentation)
        }
        let backfilledTable = try renderTable(backfilledVM)
        let fallbackTable = try renderTable(fallbackOnlyVM)
        #expect(fallbackTable == backfilledTable)

        fallbackOnlyVM.nowPlayingMetadata = NowPlayingMetadata(
            title: fixture.nowPlaying.title,
            artist: nil,
            album: fixture.nowPlaying.album,
            artworkData: nil,
            qualityBadge: fixture.nowPlaying.qualityBadge
        )
        #expect(try renderTable(fallbackOnlyVM) != fallbackTable)
    }

    @Test("v1.4.1 UI concurrency: 5x rapid track switch + same-track 403 export survival, stream prefetch reuse, and openVideoInApp audio resume position")
    @MainActor
    func verifyV141RapidFiveTrackSwitchExport403SurvivalAndVideoResumePosition() async throws {
        let tempRoot = FileManager.default.temporaryDirectory
            .appendingPathComponent("cloudtune-v141-ui-\(UUID().uuidString)", isDirectory: true)
        let exportDir = tempRoot.appendingPathComponent("exports", isDirectory: true)
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempRoot) }

        let fullSize = 1_048_576
        var trackPayloads: [String: Data] = [:]
        for idx in 1...6 {
            trackPayloads["trk-\(idx)"] = Data((0..<fullSize).map { UInt8(($0 * 17 + idx * 31) & 0xFF) })
        }
        // Build a valid 2-second 48kHz stereo 16-bit WAV for AVPlayer position resume verification
        let sampleCount = 48_000 * 2
        let pcmByteCount = sampleCount * 4
        var wavHeader = Data("RIFF".utf8)
        func appendU32LE(_ d: inout Data, _ v: UInt32) {
            var le = v.littleEndian
            withUnsafeBytes(of: &le) { d.append(contentsOf: $0) }
        }
        func appendU16LE(_ d: inout Data, _ v: UInt16) {
            var le = v.littleEndian
            withUnsafeBytes(of: &le) { d.append(contentsOf: $0) }
        }
        appendU32LE(&wavHeader, UInt32(36 + pcmByteCount))
        wavHeader.append(contentsOf: "WAVEfmt ".utf8)
        appendU32LE(&wavHeader, 16)
        appendU16LE(&wavHeader, 1)
        appendU16LE(&wavHeader, 2)
        appendU32LE(&wavHeader, 48_000)
        appendU32LE(&wavHeader, 48_000 * 4)
        appendU16LE(&wavHeader, 4)
        appendU16LE(&wavHeader, 16)
        wavHeader.append(contentsOf: "data".utf8)
        appendU32LE(&wavHeader, UInt32(pcmByteCount))
        wavHeader.append(Data(repeating: 0, count: pcmByteCount))
        trackPayloads["trk-wav-resume"] = wavHeader

        let openedStreams = MutableTestState<[String: Int]>([:])
        let terminatedStreams = MutableTestState<[String: Int]>([:])
        let readBytes = MutableTestState<[String: Int]>([:])
        let refreshGate = AsyncTestGate(initiallyOpen: false)
        let slowBodyGate = AsyncTestGate(initiallyOpen: false)
        let urlCallCounts = MutableTestState<[String: Int]>([:])

        let transport = ConfigurableMockCloudTransport { req in
            let url = req.url!
            let urlStr = url.absoluteString
            if urlStr.contains("getSessionForPC.action") {
                let b = #"{"res_code":0,"loginName":"storm@example.invalid","accessToken":"at","refreshToken":"rt","sessionKey":"sk","sessionSecret":"ss"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            let comps = URLComponents(string: urlStr)
            let fileId = comps?.queryItems?.first(where: { $0.name == "fileId" })?.value ?? "unknown"
            let callNum = urlCallCounts.withValue { dict -> Int in
                let next = (dict[fileId] ?? 0) + 1
                dict[fileId] = next
                return next
            }
            if fileId == "trk-1" && callNum >= 2 {
                await refreshGate.enterAndWaitIfClosed()
            }
            let ver = (fileId == "trk-1" && callNum == 1) ? "stale" : "fresh"
            let exp = Int(Date().timeIntervalSince1970) + 600
            let dl = "https://cdn.example.invalid/\(fileId)?v=\(ver)&expired=\(exp)"
            let body = #"{"res_code":0,"fileDownloadUrl":"\#(dl)"}"#
            return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
        }

        struct StormUpstreamFetcher: UpstreamStreamFetcher {
            let payloads: [String: Data]
            let openedStreams: MutableTestState<[String: Int]>
            let terminatedStreams: MutableTestState<[String: Int]>
            let readBytes: MutableTestState<[String: Int]>
            let slowBodyGate: AsyncTestGate

            func openUpstream(url: URL, rangeHeader: String?) async throws -> OpenedUpstreamStream {
                let key = url.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
                openedStreams.withValue { $0[key, default: 0] += 1 }
                if key == "trk-1", url.query?.contains("v=stale") == true {
                    terminatedStreams.withValue { $0[key, default: 0] += 1 }
                    return OpenedUpstreamStream(
                        statusCode: 403,
                        headers: [:],
                        finalURL: url,
                        requestHadRange: rangeHeader != nil,
                        chunks: AsyncThrowingStream { $0.finish() }
                    )
                }
                guard let payload = payloads[key] else {
                    terminatedStreams.withValue { $0[key, default: 0] += 1 }
                    return OpenedUpstreamStream(
                        statusCode: 404,
                        headers: [:],
                        finalURL: url,
                        requestHadRange: rangeHeader != nil,
                        chunks: AsyncThrowingStream { $0.finish() }
                    )
                }
                let parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)
                let resolved = parsed?.resolve(totalLength: UInt64(payload.count)) ?? (0, UInt64(payload.count - 1))
                let slice = payload.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
                let isProbe = (slice.count <= 1)
                let isSlowSuperseded = ["trk-2", "trk-3", "trk-4", "trk-5"].contains(key) && !isProbe
                let termState = terminatedStreams
                let readState = readBytes
                let gate = slowBodyGate
                return OpenedUpstreamStream(
                    statusCode: 206,
                    headers: [
                        "content-range": "bytes \(resolved.start)-\(resolved.end)/\(payload.count)",
                        "content-length": "\(slice.count)",
                    ],
                    finalURL: url,
                    requestHadRange: rangeHeader != nil,
                    chunks: AsyncThrowingStream { cont in
                        cont.onTermination = { _ in
                            termState.withValue { $0[key, default: 0] += 1 }
                        }
                        if isSlowSuperseded {
                            let head = slice.prefix(min(16_384, slice.count))
                            readState.withValue { $0[key, default: 0] += head.count }
                            cont.yield(Data(head))
                            Task {
                                await gate.enterAndWaitIfClosed()
                                cont.finish()
                            }
                        } else {
                            readState.withValue { $0[key, default: 0] += slice.count }
                            cont.yield(slice)
                            cont.finish()
                        }
                    }
                )
            }
        }

        let defaultsDirectory = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-v141-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: defaultsDirectory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: defaultsDirectory) }
        let defaults = try #require(UserDefaults(suiteName: defaultsDirectory.appendingPathComponent("Preferences").path))
        let sem = GlobalTransferSemaphore(urgentPermits: 2, sharedPermits: 6)
        let fetcher = StormUpstreamFetcher(
            payloads: trackPayloads,
            openedStreams: openedStreams,
            terminatedStreams: terminatedStreams,
            readBytes: readBytes,
            slowBodyGate: slowBodyGate
        )
        let vm = CloudTuneViewModel(
            cloudClient: Cloud189Client(transport: transport),
            accountStore: try AccountScopedStore(rootDirectory: tempRoot.appendingPathComponent("accounts", isDirectory: true)),
            keychainBackend: InMemoryKeychainBackend(),
            semaphore: sem,
            upstreamFetcher: fetcher,
            userDefaults: defaults,
            enableLiveObservers: false
        )
        defer { vm.shutdownForTermination() }
        vm.setVolume(0)

        await vm.completeEmbeddedWebLogin(
            callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=storm")!,
            cookies: []
        )
        await vm.updatePlaybackMode(.downloadFirst)

        let tracks = (1...6).map { idx in
            TrackSummary(id: "trk-\(idx)", name: "Song\(idx).m4a", folderPath: "Music", sizeBytes: UInt64(fullSize))
        }
        vm.tracks = tracks

        // 1) Start playTrack(t1) AND enqueueTrackDownload(t1): both hit 403 and coalesce onto refreshTrackURL
        let p1 = Task { @MainActor in await vm.playTrack(tracks[0]) }
        await vm.enqueueTrackDownload(tracks[0], explicitDirectoryURL: exportDir)
        await refreshGate.waitUntilEntered()

        // Rapidly switch 5 times (t1 -> t2 -> t3 -> t4 -> t5 -> t6) while upstream for t2..t5 blocks!
        var supersededTasks: [Task<Void, Never>] = [p1]
        for idx in 1...4 {
            let nextTrack = tracks[idx]
            let t = Task { @MainActor in await vm.playTrack(nextTrack) }
            supersededTasks.append(t)
            let waitDeadline = ContinuousClock.now + .seconds(5)
            while openedStreams.withValue({ $0[nextTrack.id, default: 0] }) < 2 && ContinuousClock.now < waitDeadline {
                try await Task.sleep(for: .milliseconds(5))
            }
        }
        let p6 = Task { @MainActor in await vm.playTrack(tracks[5]) }
        await refreshGate.open()
        await p6.value
        for st in supersededTasks {
            await st.value
        }

        // Wait for t1 USER_EXPORT_DOWNLOAD to finish writing to exportDir
        let exportedT1URL = exportDir.appendingPathComponent(tracks[0].name, isDirectory: false)
        let exportDeadline = ContinuousClock.now + .seconds(10)
        while !FileManager.default.fileExists(atPath: exportedT1URL.path) && ContinuousClock.now < exportDeadline {
            try await Task.sleep(for: .milliseconds(15))
        }
        #expect(vm.currentTrackId == "trk-6")
        #expect(try Data(contentsOf: exportedT1URL) == trackPayloads["trk-1"])

        for superseded in ["trk-2", "trk-3", "trk-4", "trk-5"] {
            let bytes = readBytes.withValue { $0[superseded, default: 0] }
            #expect(bytes < fullSize, "Superseded \(superseded) must abort early without full download")
            let termDeadline = ContinuousClock.now + .seconds(3)
            while terminatedStreams.withValue({ $0[superseded, default: 0] }) < openedStreams.withValue({ $0[superseded, default: 0] })
                && ContinuousClock.now < termDeadline {
                try await Task.sleep(for: .milliseconds(10))
            }
            #expect(terminatedStreams.withValue { $0[superseded, default: 0] } == openedStreams.withValue { $0[superseded, default: 0] })
        }
        #expect(await sem.activePermits == 0)
        await slowBodyGate.open()

        // 2) Music playing at 1.25s -> openVideoInApp -> close video (activeVideoURL = nil) -> togglePlayback resumes at >= 1.2s
        let resumeSong = TrackSummary(
            id: "trk-wav-resume",
            name: "ResumeSong.wav",
            folderPath: "Music",
            sizeBytes: UInt64(wavHeader.count)
        )
        await vm.playTrack(resumeSong)
        #expect(vm.isPlaying == true)
        await vm.seekPlayback(to: 1.25)
        #expect(abs(vm.currentTime - 1.25) < 0.1)
        let heldAudioItem = vm.player.currentItem
        #expect(heldAudioItem != nil)

        await vm.openVideoInApp(TrackSummary(id: "trk-6", name: "ConcertClip.mp4", folderPath: "Videos", sizeBytes: UInt64(fullSize)))
        #expect(vm.activeVideoURL != nil)
        #expect(vm.isPlaying == false)
        #expect(vm.player.currentItem === heldAudioItem, "openVideoInApp must preserve paused audio AVPlayerItem")
        #expect(vm.currentTime >= 1.20)

        vm.activeVideoURL = nil
        await vm.togglePlayback()
        #expect(vm.isPlaying == true)
        #expect(vm.player.currentItem === heldAudioItem)
        #expect(vm.currentTime >= 1.20, "Resuming music after closing video must preserve position")
    }

    @Test("v1.4.2 macOS real-window & popover chrome: NSPopover sizing/appearance, fullscreen titlebar seam, borderless mini player, and dynamic preferences height")
    @MainActor
    func verifyMacOSRealWindowAndPopoverChrome() throws {
        let root = repoRootURL()
        let fixture = try RepresentativeFixture.load(from: root.appendingPathComponent("contracts/representative-state.json"))
        let shouldWriteDisk = ProcessInfo.processInfo.environment["CLOUDTUNE_RENDER_SNAPSHOTS"] == "1"
        let outRoot = URL(
            fileURLWithPath: ProcessInfo.processInfo.environment["CLOUDTUNE_SNAPSHOT_DIR"]
                ?? root.appendingPathComponent("artifacts/snapshots/macos").path
        )
        if shouldWriteDisk {
            try FileManager.default.createDirectory(at: outRoot.appendingPathComponent("light"), withIntermediateDirectories: true)
            try FileManager.default.createDirectory(at: outRoot.appendingPathComponent("dark"), withIntermediateDirectories: true)
        }

        // 0) Single source of truth for mainWindow appearance & AirPlayRoutePicker proposal compliance & compact badge
        #expect(MacWindowChrome.effectiveMainWindowColorScheme(isAuthenticated: false, isShowingFullScreenPlayer: true, preference: .light) == .light)
        #expect(MacWindowChrome.effectiveMainWindowColorScheme(isAuthenticated: true, isShowingFullScreenPlayer: true, preference: .light) == .dark)
        #expect(MacWindowChrome.effectiveMainWindowColorScheme(isAuthenticated: true, isShowingFullScreenPlayer: true, preference: .system) == .dark)
        #expect(MacWindowChrome.effectiveMainWindowColorScheme(isAuthenticated: true, isShowingFullScreenPlayer: false, preference: .light) == .light)
        #expect(MacWindowChrome.resolvedMainWindowAppearance(isAuthenticated: true, isShowingFullScreenPlayer: true, preference: .light)?.name == .darkAqua)
        #expect(MacWindowChrome.resolvedMainWindowAppearance(isAuthenticated: true, isShowingFullScreenPlayer: false, preference: .light)?.name == .aqua)
        #expect(MacWindowChrome.resolvedMainWindowAppearance(isAuthenticated: false, isShowingFullScreenPlayer: true, preference: .light)?.name == .aqua)

        let compactBadge = QualitySpecBadge(
            qualityBadge: "24-bit / 96 kHz · FLAC",
            track: fixture.libraryTracks.first,
            compact: true,
            palette: CloudTunePalette(isDark: false)
        )
        #expect(compactBadge.resolvedLabel == "FLAC")
        let fullBadge = QualitySpecBadge(
            qualityBadge: "24-bit / 96 kHz · FLAC",
            track: fixture.libraryTracks.first,
            compact: false,
            palette: CloudTunePalette(isDark: false)
        )
        #expect(fullBadge.resolvedLabel == "24-bit / 96 kHz · FLAC")

        let pickerHost = NSHostingView(rootView: AirPlayRoutePicker().frame(width: 24, height: 24))
        pickerHost.layoutSubtreeIfNeeded()
        #expect(pickerHost.fittingSize == CGSize(width: 24, height: 24))
        let defaultPickerHost = NSHostingView(rootView: AirPlayRoutePicker())
        defaultPickerHost.layoutSubtreeIfNeeded()
        #expect(defaultPickerHost.fittingSize == CGSize(width: 28, height: 28))

        let app = NSApplication.shared
        if app.activationPolicy() == .prohibited {
            _ = app.setActivationPolicy(.accessory)
        }

        @MainActor
        func waitUntil(
            timeout: TimeInterval = 2.0,
            step: TimeInterval = 0.02,
            layout window: NSWindow? = nil,
            condition: () -> Bool
        ) -> Bool {
            window?.contentView?.layoutSubtreeIfNeeded()
            if condition() {
                return true
            }
            let deadline = Date().addingTimeInterval(timeout)
            while Date() < deadline {
                RunLoop.main.run(until: Date().addingTimeInterval(step))
                window?.contentView?.layoutSubtreeIfNeeded()
                if condition() {
                    return true
                }
            }
            return condition()
        }

        @MainActor
        func findCenteredAirPlayContainer(in root: NSView) -> CenteredAirPlayRoutePickerContainer? {
            var stack: [NSView] = [root]
            while let v = stack.popLast() {
                if let container = v as? CenteredAirPlayRoutePickerContainer {
                    return container
                }
                stack.append(contentsOf: v.subviews)
            }
            return nil
        }

        @MainActor
        func findEditableTextFields(in window: NSWindow) -> [NSTextField] {
            guard let contentRoot = window.contentView else { return [] }
            var found: [NSTextField] = []
            var stack: [NSView] = [contentRoot]
            while let v = stack.popLast() {
                if let tf = v as? NSTextField, tf.isEditable, !tf.isHiddenOrHasHiddenAncestor {
                    found.append(tf)
                }
                stack.append(contentsOf: v.subviews)
            }
            return found
        }

        @MainActor
        func countEditableTextFields(in window: NSWindow) -> Int {
            findEditableTextFields(in: window).count
        }

        // AirPlayRoutePicker inside a compact 26x26 slot must horizontally center its picker container (and icon view when present)
        let centeredPickerHost = NSHostingController(rootView: AirPlayRoutePicker().frame(width: 26, height: 26))
        let pickerWin = NSWindow(contentViewController: centeredPickerHost)
        pickerWin.setContentSize(NSSize(width: 26, height: 26))
        pickerWin.orderFront(nil)
        defer { pickerWin.orderOut(nil) }
        let pickerRoot = try #require(pickerWin.contentView)
        #expect(
            waitUntil(timeout: 2.0, layout: pickerWin) {
                guard let container = findCenteredAirPlayContainer(in: pickerRoot) else { return false }
                return container.picker.bounds.width > 1
            },
            "AirPlayRoutePicker must mount and lay out inside 26pt slot"
        )
        let pickerContainer = try #require(findCenteredAirPlayContainer(in: pickerRoot), "AirPlayRoutePicker must mount CenteredAirPlayRoutePickerContainer")
        let pickerMidX = pickerContainer.picker.convert(pickerContainer.picker.bounds, to: pickerRoot).midX
        #expect(abs(pickerMidX - 13.0) <= 1.5, "AirPlayRoutePicker AVRoutePickerView must be centered in 26pt slot (got midX=\(pickerMidX))")
        var innerIconMidX: CGFloat?
        var innerStack: [NSView] = [pickerContainer.picker]
        while let v = innerStack.popLast() {
            if (v is NSImageView || v is NSButton), v.bounds.width >= 10 {
                innerIconMidX = v.convert(v.bounds, to: pickerRoot).midX
                break
            }
            innerStack.append(contentsOf: v.subviews)
        }
        if let innerIconMidX {
            #expect(abs(innerIconMidX - 13.0) <= 1.5, "AirPlayRoutePicker icon view must be centered in 26pt slot (got midX=\(innerIconMidX))")
        }

        // 1) Real NSPopover: production MacWindowChrome sizing/appearance across Light/Dark & empty->playing->badge->empty transitions
        let anchorWindow = NSWindow(
            contentRect: NSRect(x: 400, y: 500, width: 80, height: 32),
            styleMask: [.borderless],
            backing: .buffered,
            defer: false
        )
        let anchorView = NSView(frame: NSRect(x: 0, y: 0, width: 80, height: 32))
        anchorWindow.contentView = anchorView
        anchorWindow.orderFront(nil)
        defer { anchorWindow.orderOut(nil) }

        for (isDark, folder, expectedName) in [(false, "light", NSAppearance.Name.aqua), (true, "dark", NSAppearance.Name.darkAqua)] {
            let popVM = CloudTuneViewModel.fixture(scene: .authIdle, fixture: fixture)
            popVM.appearancePreference = isDark ? .dark : .light
            let (popover, hosting) = MacWindowChrome.makeMenuBarPopover(viewModel: popVM, animates: false)
            #expect(popover.appearance?.name == expectedName)
            #expect(hosting.view.appearance?.name == expectedName)

            // First open (unauthenticated / empty state)
            popover.show(relativeTo: anchorView.bounds, of: anchorView, preferredEdge: .minY)
            #expect(
                waitUntil(timeout: 2.0) {
                    MacWindowChrome.syncPopoverContentSize(popover: popover, hostingController: hosting)
                    let fit = hosting.view.fittingSize
                    return hosting.view.window != nil
                        && fit.height > 100
                        && findCenteredAirPlayContainer(in: hosting.view) != nil
                        && abs(popover.contentSize.width - MacWindowChrome.menuBarPopoverWidth) <= 1.5
                        && abs(popover.contentSize.height - ceil(fit.height)) <= 2.0
                },
                "\(folder) initial unauthenticated popover must mount empty state and sync height"
            )
            let emptyFit = hosting.view.fittingSize
            #expect(abs(popover.contentSize.width - MacWindowChrome.menuBarPopoverWidth) <= 1.5)
            #expect(abs(popover.contentSize.height - ceil(emptyFit.height)) <= 2.0)
            #expect(popover.contentSize.height < 280, "\(folder) empty popover must not fall back to 320pt height")

            // Transition to playing state with quality badge while popover stays shown
            let playingFixtureVM = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
            popVM.isAuthenticated = true
            popVM.tracks = playingFixtureVM.tracks
            popVM.activeTrack = playingFixtureVM.activeTrack
            popVM.currentTrackId = playingFixtureVM.currentTrackId
            popVM.nowPlayingMetadata = playingFixtureVM.nowPlayingMetadata
            popVM.isPlaying = true
            #expect(
                waitUntil(timeout: 2.0) {
                    MacWindowChrome.syncPopoverContentSize(popover: popover, hostingController: hosting)
                    let fit = hosting.view.fittingSize
                    return hosting.view.window != nil
                        && fit.height > emptyFit.height + 2.0
                        && abs(popover.contentSize.width - MacWindowChrome.menuBarPopoverWidth) <= 1.5
                        && abs(popover.contentSize.height - ceil(fit.height)) <= 2.0
                        && popover.contentSize.height < 285
                },
                "\(folder) playing popover with quality badge must expand beyond empty height and sync"
            )
            RunLoop.main.run(until: Date().addingTimeInterval(0.03))
            let playFit = hosting.view.fittingSize
            #expect(playFit.height > emptyFit.height + 2.0)
            #expect(abs(popover.contentSize.width - MacWindowChrome.menuBarPopoverWidth) <= 1.5)
            #expect(abs(popover.contentSize.height - ceil(playFit.height)) <= 2.0)
            #expect(popover.contentSize.height < 285, "\(folder) playing popover must fit tightly without thick top/bottom bands")

            let popWin = try #require(hosting.view.window)
            #expect(popWin.frame.height < popover.contentSize.height + 40)
            let popCap = try SnapshotRenderer.captureWindowFramePNG(popWin)
            if shouldWriteDisk {
                try popCap.pngData.write(to: outRoot.appendingPathComponent("\(folder)/14-menubar-popover.png"), options: .atomic)
            }
            let popMetrics = try SnapshotRenderer.analyzePNGData(popCap.pngData)
            #expect(popMetrics.isCompactSurfaceLegible, "\(folder) real NSPopoverFrame failed legibility")
            // Sample inner body band (avoiding arrow & rounded outer edge) to verify theme matches appearancePreference
            let bodyBand = try SnapshotRenderer.analyzePNGRegion(
                popCap.pngData,
                pointRect: CGRect(x: 32, y: 40, width: popCap.frameSizePoints.width - 64, height: popCap.frameSizePoints.height - 80),
                scaleFactor: popCap.backingScaleFactor
            )
            if isDark {
                #expect(bodyBand.meanLuminance < 0.38, "\(folder) dark popover body should stay dark (got \(bodyBand.meanLuminance))")
            } else {
                #expect(bodyBand.meanLuminance > 0.62, "\(folder) light popover body should stay light (got \(bodyBand.meanLuminance))")
            }

            // Live appearance toggle while popover remains open must update popover window effectiveAppearance immediately
            let oppositeMode: AppearanceMode = isDark ? .light : .dark
            let oppositeExpected: NSAppearance.Name = isDark ? .aqua : .darkAqua
            popVM.appearancePreference = oppositeMode
            MacWindowChrome.applyPopoverAppearance(
                MacWindowChrome.resolvedAppearance(for: oppositeMode),
                popover: popover,
                hostingController: hosting
            )
            #expect(
                waitUntil(timeout: 2.0, layout: popWin) {
                    popWin.effectiveAppearance.bestMatch(from: [.aqua, .darkAqua]) == oppositeExpected
                },
                "\(folder) live appearance toggle must update popover effectiveAppearance"
            )
            #expect(popWin.effectiveAppearance.bestMatch(from: [.aqua, .darkAqua]) == oppositeExpected)

            // Transition back to unauthenticated/empty state while shown must shrink popover height cleanly
            popVM.isAuthenticated = false
            popVM.currentTrackId = nil
            popVM.activeTrack = nil
            popVM.nowPlayingMetadata = nil
            popVM.isPlaying = false
            #expect(
                waitUntil(timeout: 2.0) {
                    MacWindowChrome.syncPopoverContentSize(popover: popover, hostingController: hosting)
                    let fit = hosting.view.fittingSize
                    return fit.height > 100
                        && fit.height < playFit.height - 2.0
                        && abs(popover.contentSize.height - ceil(fit.height)) <= 2.0
                        && abs(popover.contentSize.height - ceil(emptyFit.height)) <= 2.0
                },
                "\(folder) returning popover to empty state must shrink back to empty height"
            )
            let shrunkFit = hosting.view.fittingSize
            #expect(shrunkFit.height < playFit.height - 2.0)
            #expect(abs(popover.contentSize.height - ceil(shrunkFit.height)) <= 2.0)
            #expect(abs(popover.contentSize.height - ceil(emptyFit.height)) <= 2.0)
            popover.close()
        }

        // 2) Real mainWindow (NSThemeFrame): workbench -> fullscreen transition, titlebar seam & appearance restoration, narrow 900pt, scroll preservation, and authStage
        func hasMountedSplitView(in rootView: NSView) -> Bool {
            var stack = [rootView]
            while let v = stack.popLast() {
                if v is NSSplitView {
                    return true
                }
                stack.append(contentsOf: v.subviews)
            }
            return false
        }

        func findMusicTableScrollView(in window: NSWindow) -> (NSScrollView, NSClipView, NSTableView)? {
            guard let contentRoot = window.contentView else { return nil }
            var stack: [NSView] = [contentRoot]
            while let v = stack.popLast() {
                if let table = v as? NSTableView,
                   table.numberOfColumns >= 4,
                   let clip = table.superview as? NSClipView,
                   let scrollView = clip.superview as? NSScrollView {
                    return (scrollView, clip, table)
                }
                stack.append(contentsOf: v.subviews)
            }
            return nil
        }

        MacWorkspaceStageProbe.reset()
        defer { MacWorkspaceStageProbe.reset() }

        func hasMountedFullScreenPlayer(in window: NSWindow) -> Bool {
            guard let contentRoot = window.contentView,
                  let themeFrame = contentRoot.superview else { return false }
            return !hasMountedSplitView(in: themeFrame)
                && findMusicTableScrollView(in: window) == nil
                && findCenteredAirPlayContainer(in: contentRoot) != nil
        }

        func hasMountedAuthStage(in window: NSWindow, for viewModel: CloudTuneViewModel) -> Bool {
            guard let contentRoot = window.contentView,
                  let themeFrame = contentRoot.superview else { return false }
            let authFrame = MacWorkspaceStageProbe.authStageFrames[ObjectIdentifier(viewModel)] ?? .zero
            return !hasMountedSplitView(in: themeFrame)
                && findMusicTableScrollView(in: window) == nil
                && findCenteredAirPlayContainer(in: contentRoot) == nil
                && authFrame.width > 400
                && authFrame.height > 200
        }

        for (isDark, folder) in [(false, "light"), (true, "dark")] {
            let vm = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
            vm.appearancePreference = isDark ? .dark : .light
            vm.isShowingFullScreenPlayer = false

            let mainWin = MacWindowChrome.makeMainWindow(viewModel: vm)
            app.activate()
            mainWin.makeKeyAndOrderFront(nil)
            defer { mainWin.orderOut(nil) }
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    findMusicTableScrollView(in: mainWin) != nil && countEditableTextFields(in: mainWin) == 1
                },
                "\(folder) initial workbench must mount music table and single search TextField"
            )
            #expect(mainWin.titlebarAppearsTransparent == true)
            #expect(countEditableTextFields(in: mainWin) == 1, "\(folder) wide detailHeaderBar must mount exactly one search TextField")
            let wideSearchField = try #require(findEditableTextFields(in: mainWin).first)
            let wideSearchMidY = wideSearchField.convert(wideSearchField.bounds, to: nil).midY
            let wideTableWidth = try #require(findMusicTableScrollView(in: mainWin)).0.bounds.width

            // Default 1460pt window with inspector open (09-now-playing geometry): detailHeaderBar must stay single-row
            // wide and reuse the exact same NSTextField instance without wrapping to 2 rows.
            vm.isShowingNowPlaying = true
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    guard let (sv, _, _) = findMusicTableScrollView(in: mainWin) else { return false }
                    return sv.bounds.width < wideTableWidth - 200
                },
                "\(folder) opening inspector at 1460pt must narrow music table"
            )
            let wideInspectorFields = findEditableTextFields(in: mainWin)
            #expect(wideInspectorFields.count == 1, "\(folder) 1460pt with inspector must keep exactly one search TextField")
            let wideInspectorField = try #require(wideInspectorFields.first)
            #expect(wideInspectorField === wideSearchField, "\(folder) toggling inspector at 1460pt must preserve NSTextField identity")
            let wideInspectorSearchMidY = wideInspectorField.convert(wideInspectorField.bounds, to: nil).midY
            #expect(
                abs(wideInspectorSearchMidY - wideSearchMidY) <= 4.0,
                "\(folder) 1460pt workbench with inspector (09-now-playing) must stay single-row wide without wrapping search to row 2 (beforeY=\(wideSearchMidY), afterY=\(wideInspectorSearchMidY))"
            )
            vm.isShowingNowPlaying = false
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    guard let (sv, _, _) = findMusicTableScrollView(in: mainWin) else { return false }
                    return sv.bounds.width > wideTableWidth - 40
                },
                "\(folder) closing inspector at 1460pt must restore full table width"
            )

            // Enter immersive full-screen player from live workbench
            vm.isShowingFullScreenPlayer = true
            MacWindowChrome.applyMainWindowAppearance(to: mainWin, viewModel: vm)
            let themeFrame = try #require(mainWin.contentView?.superview)
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    hasMountedFullScreenPlayer(in: mainWin)
                        && mainWin.appearance?.name == .darkAqua
                        && mainWin.effectiveAppearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua
                },
                "\(folder) entering immersive full-screen player must mount MacFullScreenPlayerView with darkAqua appearance"
            )
            RunLoop.main.run(until: Date().addingTimeInterval(0.04))

            #expect(!hasMountedSplitView(in: themeFrame), "Conditional fullscreen switch must unmount NavigationSplitView")
            #expect(mainWin.titlebarAppearsTransparent == true)
            #expect(mainWin.appearance?.name == .darkAqua)
            #expect(mainWin.effectiveAppearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua)

            // Check top titlebar bands (left of old x=224 split, across x=224 seam, right of split) avoiding traffic lights (0..84pt)
            let fullCap = try SnapshotRenderer.captureWindowFramePNG(mainWin)
            if shouldWriteDisk {
                try fullCap.pngData.write(to: outRoot.appendingPathComponent("\(folder)/13b-fullscreen-window-frame.png"), options: .atomic)
            }
            let leftBand = try SnapshotRenderer.analyzePNGRegion(fullCap.pngData, pointRect: CGRect(x: 96, y: 6, width: 112, height: 18), scaleFactor: fullCap.backingScaleFactor)
            let seamBand = try SnapshotRenderer.analyzePNGRegion(fullCap.pngData, pointRect: CGRect(x: 214, y: 6, width: 28, height: 18), scaleFactor: fullCap.backingScaleFactor)
            let rightBand = try SnapshotRenderer.analyzePNGRegion(fullCap.pngData, pointRect: CGRect(x: 260, y: 6, width: fullCap.frameSizePoints.width - 380, height: 18), scaleFactor: fullCap.backingScaleFactor)
            #expect(leftBand.meanLuminance < 0.25, "\(folder) fullscreen left top band must be dark (got \(leftBand.meanLuminance))")
            #expect(seamBand.meanLuminance < 0.25, "\(folder) fullscreen seam top band must be dark (got \(seamBand.meanLuminance))")
            #expect(rightBand.meanLuminance < 0.25, "\(folder) fullscreen right top band must be dark (got \(rightBand.meanLuminance))")
            #expect(abs(leftBand.meanLuminance - rightBand.meanLuminance) < 0.08, "\(folder) fullscreen top bar must have no light/dark split step")
            #expect(abs(seamBand.meanLuminance - rightBand.meanLuminance) < 0.08, "\(folder) fullscreen top bar seam must match right band")

            // Fullscreen at 900x620 minimum width with long ALAC badge — verify uncropped brand + badge & dark top band
            let alacLabel = "24-bit / 192 kHz · ALAC"
            let originalBadge = vm.nowPlayingMetadata?.qualityBadge
            MacFullScreenLayoutProbe.reset()
            if let meta = vm.nowPlayingMetadata {
                vm.nowPlayingMetadata = NowPlayingMetadata(
                    title: meta.title,
                    artist: meta.artist,
                    album: meta.album,
                    artworkData: meta.artworkData,
                    qualityBadge: alacLabel
                )
            }
            mainWin.setContentSize(MacWindowChrome.mainWindowMinSize)
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    MacFullScreenLayoutProbe.badgeLabel == alacLabel
                        && MacFullScreenLayoutProbe.badgeFrame.width > 1
                        && MacFullScreenLayoutProbe.modeBarFrame.width > 120
                        && MacFullScreenLayoutProbe.exitButtonFrame.width > 60
                        && abs((mainWin.contentView?.bounds.width ?? 0) - MacWindowChrome.mainWindowMinSize.width) <= 2.0
                },
                "\(folder) 900pt fullscreen window must lay out ALAC badge, mode bar, and exit button"
            )
            RunLoop.main.run(until: Date().addingTimeInterval(0.04))
            let narrowFullCap = try SnapshotRenderer.captureWindowFramePNG(mainWin)
            if shouldWriteDisk {
                try narrowFullCap.pngData.write(to: outRoot.appendingPathComponent("\(folder)/13c-fullscreen-window-900.png"), options: .atomic)
            }
            let narrowRightBand = try SnapshotRenderer.analyzePNGRegion(narrowFullCap.pngData, pointRect: CGRect(x: 260, y: 6, width: narrowFullCap.frameSizePoints.width - 380, height: 18), scaleFactor: narrowFullCap.backingScaleFactor)
            #expect(narrowRightBand.meanLuminance < 0.25)

            // Verify the full "24-bit / 192 kHz · ALAC" badge is actually visible and unclipped inside the 900pt top bar
            let expectedAlacBadgeHost = NSHostingView(
                rootView: QualitySpecBadge(
                    qualityBadge: alacLabel,
                    track: vm.currentTrack,
                    compact: false,
                    palette: CloudTunePalette(isDark: true)
                )
            )
            expectedAlacBadgeHost.layoutSubtreeIfNeeded()
            let naturalAlacBadgeWidth = expectedAlacBadgeHost.fittingSize.width
            #expect(MacFullScreenLayoutProbe.badgeLabel == alacLabel, "\(folder) 900pt fullscreen badge must keep full '\(alacLabel)' label (got \(String(describing: MacFullScreenLayoutProbe.badgeLabel)))")
            let badgeFrame = MacFullScreenLayoutProbe.badgeFrame
            let modeBarFrame = MacFullScreenLayoutProbe.modeBarFrame
            let exitButtonFrame = MacFullScreenLayoutProbe.exitButtonFrame
            #expect(badgeFrame.width >= naturalAlacBadgeWidth - 1.5, "\(folder) 900pt ALAC badge must not be horizontally clipped (width=\(badgeFrame.width), natural=\(naturalAlacBadgeWidth))")
            #expect(badgeFrame.minX >= 36.0 && badgeFrame.maxX <= narrowFullCap.frameSizePoints.width - 36.0, "\(folder) 900pt ALAC badge must lie inside 900pt window bounds (rect=\(badgeFrame))")
            #expect(modeBarFrame.width > 120.0 && badgeFrame.maxX < modeBarFrame.minX, "\(folder) 900pt ALAC badge must not overlap layout mode pills (badgeMaxX=\(badgeFrame.maxX), modeMinX=\(modeBarFrame.minX))")
            #expect(exitButtonFrame.width > 60.0 && modeBarFrame.maxX < exitButtonFrame.minX && exitButtonFrame.maxX <= narrowFullCap.frameSizePoints.width - 20.0, "\(folder) 900pt top bar controls must stay unclipped inside 900pt window (modeMaxX=\(modeBarFrame.maxX), exit=\(exitButtonFrame))")

            // Verify rendered interior glyph pixels (inset inside capsule border) across BOTH the left half ("24-bit")
            // and right half ("ALAC") of the badge in the captured PNG
            let badgeInsetX: CGFloat = 6.0
            let badgeInsetY: CGFloat = 3.0
            let badgeLeftHalf = CGRect(
                x: badgeFrame.minX + badgeInsetX,
                y: badgeFrame.minY + badgeInsetY,
                width: max(8, badgeFrame.width * 0.5 - badgeInsetX),
                height: max(4, badgeFrame.height - badgeInsetY * 2)
            )
            let badgeRightHalf = CGRect(
                x: badgeFrame.midX,
                y: badgeFrame.minY + badgeInsetY,
                width: max(8, badgeFrame.width * 0.5 - badgeInsetX),
                height: max(4, badgeFrame.height - badgeInsetY * 2)
            )
            let badgeLeftPixels = try SnapshotRenderer.analyzePNGRegion(narrowFullCap.pngData, pointRect: badgeLeftHalf, scaleFactor: narrowFullCap.backingScaleFactor)
            let badgeRightPixels = try SnapshotRenderer.analyzePNGRegion(narrowFullCap.pngData, pointRect: badgeRightHalf, scaleFactor: narrowFullCap.backingScaleFactor)
            #expect(badgeLeftPixels.maxLuminance > 0.40 && (badgeLeftPixels.maxLuminance - badgeLeftPixels.minLuminance) > 0.20, "\(folder) 900pt ALAC badge left half ('24-bit') must paint high-contrast glyphs (min=\(badgeLeftPixels.minLuminance), max=\(badgeLeftPixels.maxLuminance))")
            #expect(badgeRightPixels.maxLuminance > 0.40 && (badgeRightPixels.maxLuminance - badgeRightPixels.minLuminance) > 0.20, "\(folder) 900pt ALAC badge right half ('ALAC') must paint high-contrast unclipped glyphs (min=\(badgeRightPixels.minLuminance), max=\(badgeRightPixels.maxLuminance))")

            if let meta = vm.nowPlayingMetadata {
                vm.nowPlayingMetadata = NowPlayingMetadata(
                    title: meta.title,
                    artist: meta.artist,
                    album: meta.album,
                    artworkData: meta.artworkData,
                    qualityBadge: originalBadge
                )
            }

            // Theme toggle while in fullscreen stays dark, then restores new preference on exit; Cmd+F exits fullscreen cleanly
            vm.appearancePreference = isDark ? .light : .dark
            MacWindowChrome.applyMainWindowAppearance(to: mainWin, viewModel: vm)
            #expect(mainWin.appearance?.name == .darkAqua)
            vm.appearancePreference = isDark ? .dark : .light

            app.activate()
            mainWin.makeKeyAndOrderFront(nil)
            NotificationCenter.default.post(name: .cloudTuneFocusSearch, object: nil)
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    !vm.isShowingFullScreenPlayer
                        && vm.activeModule == .music
                        && (mainWin.firstResponder is NSText)
                        && findMusicTableScrollView(in: mainWin) != nil
                        && countEditableTextFields(in: mainWin) == 1
                },
                "\(folder) Cmd+F from fullscreen must exit to .music and focus search TextField"
            )
            // Allow an additional runloop settle turn to confirm NavigationSplitView/NSTableView does not steal focus back.
            RunLoop.main.run(until: Date().addingTimeInterval(0.06))
            #expect(vm.isShowingFullScreenPlayer == false)
            #expect(vm.activeModule == .music)
            #expect(countEditableTextFields(in: mainWin) == 1, "\(folder) medium detailHeaderBar must mount exactly one search TextField")
            #expect(mainWin.firstResponder is NSText, "\(folder) Cmd+F from fullscreen must focus search NSText field editor")
            MacWindowChrome.applyMainWindowAppearance(to: mainWin, viewModel: vm)
            #expect(mainWin.appearance?.name == (isDark ? .darkAqua : .aqua))
            let mediumSearchField = try #require(findEditableTextFields(in: mainWin).first)
            let mediumTableWidth = try #require(findMusicTableScrollView(in: mainWin)).0.bounds.width

            // Capture narrow 900x620 workbench with sidebar + inspector open (detailHeaderBar narrow wrapping)
            vm.isShowingNowPlaying = true
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    guard let (scrollView, clip, _) = findMusicTableScrollView(in: mainWin) else { return false }
                    let expectedOriginX = -scrollView.contentInsets.left
                    return scrollView.bounds.width < mediumTableWidth - 200
                        && abs(clip.bounds.origin.x - expectedOriginX) <= 2.0
                        && countEditableTextFields(in: mainWin) == 1
                        && (mainWin.firstResponder is NSText)
                },
                "\(folder) opening inspector at 900pt must narrow table while keeping search focused"
            )
            RunLoop.main.run(until: Date().addingTimeInterval(0.06))
            let narrowSearchFields = findEditableTextFields(in: mainWin)
            #expect(narrowSearchFields.count == 1, "\(folder) narrow detailHeaderBar must mount exactly one search TextField")
            #expect(narrowSearchFields.first === mediumSearchField, "\(folder) medium -> narrow inspector toggle must keep the same NSTextField instance without recreation")
            #expect(mainWin.firstResponder is NSText, "\(folder) search focus must survive medium -> narrow inspector layout switch")
            func assertMusicTableNotHorizontallyClipped(in window: NSWindow, context: String) {
                let resolved = findMusicTableScrollView(in: window)
                #expect(resolved != nil, "\(context) expected mounted NSTableView")
                if let (scrollView, clip, _) = resolved {
                    let expectedOriginX = -scrollView.contentInsets.left
                    #expect(
                        abs(clip.bounds.origin.x - expectedOriginX) <= 2.0,
                        "\(context) music Table must stay flush-left without horizontal left-clipping (clip.bounds.minX=\(clip.bounds.origin.x), expected=\(expectedOriginX))"
                    )
                }
            }
            assertMusicTableNotHorizontallyClipped(in: mainWin, context: "\(folder) narrow workbench after fullscreen exit")

            let narrowWorkbenchCap = try SnapshotRenderer.captureWindowFramePNG(mainWin)
            if shouldWriteDisk {
                try narrowWorkbenchCap.pngData.write(to: outRoot.appendingPathComponent("\(folder)/16-workbench-narrow-900.png"), options: .atomic)
            }
            let narrowWbMetrics = try SnapshotRenderer.analyzePNGData(narrowWorkbenchCap.pngData)
            #expect(narrowWbMetrics.isNonBlankAndLegible)

            // Populate a tall track list, scroll away from row 0 (currentTrackId), roundtrip fullscreen normally,
            // and verify actual vertical scroll position is preserved (not jumping to currentTrackId) while staying flush-left.
            let originalTracks = vm.tracks
            let originalCurrentId = vm.currentTrackId
            let originalActiveTrack = vm.activeTrack
            let topSortedTrack = TrackSummary(
                id: "scroll-track-top-00",
                name: "00. Aaa Prelude Top Track.flac",
                folderPath: "无损古典与爵士精选/ScrollFixture",
                sizeBytes: 31_000_000,
                modifiedAt: "2026-10-25 12:00:00"
            )
            var tallTracks = [topSortedTrack] + originalTracks
            for idx in 1...60 {
                let padded = String(format: "%02d", idx + 10)
                tallTracks.append(
                    TrackSummary(
                        id: "scroll-track-\(idx)",
                        name: "\(padded). Scroll Preservation Etude No.\(idx).flac",
                        folderPath: "无损古典与爵士精选/ScrollFixture",
                        sizeBytes: 32_000_000 + UInt64(idx) * 1024,
                        modifiedAt: "2026-10-25 12:00:00"
                    )
                )
            }
            vm.tracks = tallTracks
            vm.currentTrackId = topSortedTrack.id
            vm.activeTrack = topSortedTrack
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    guard let (sv, clip, table) = findMusicTableScrollView(in: mainWin) else { return false }
                    let docH = sv.documentView?.bounds.height ?? 0
                    return table.numberOfRows == tallTracks.count && docH > clip.bounds.height + 400
                },
                "\(folder) tall track list must populate NSTableView with scrollable height"
            )

            let (initialScrollView, initialClip, _) = try #require(findMusicTableScrollView(in: mainWin))
            initialScrollView.layoutSubtreeIfNeeded()
            let initialMinY = -initialClip.contentInsets.top
            let desiredOffsetY: CGFloat = 360.0
            initialClip.scroll(to: NSPoint(x: -initialClip.contentInsets.left + 64.0, y: initialMinY + desiredOffsetY))
            initialScrollView.reflectScrolledClipView(initialClip)
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    abs((initialClip.bounds.origin.y + initialClip.contentInsets.top) - desiredOffsetY) <= 4.0
                },
                "\(folder) initial scroll to \(desiredOffsetY)pt must take effect before fullscreen roundtrip"
            )
            RunLoop.main.run(until: Date().addingTimeInterval(0.04))
            let beforeFullscreenOffsetY = initialClip.bounds.origin.y + initialClip.contentInsets.top
            #expect(abs(beforeFullscreenOffsetY - desiredOffsetY) <= 4.0, "\(folder) precondition: table should scroll to ~360pt before entering fullscreen (got \(beforeFullscreenOffsetY))")

            // Normal fullscreen roundtrip (unmounts authenticatedWorkbench, then remounts on exit)
            vm.isShowingFullScreenPlayer = true
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    hasMountedFullScreenPlayer(in: mainWin)
                },
                "\(folder) entering fullscreen must mount MacFullScreenPlayerView and unmount music NSTableView"
            )
            #expect(findMusicTableScrollView(in: mainWin) == nil, "\(folder) entering fullscreen must unmount music NSTableView")

            vm.isShowingFullScreenPlayer = false
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    guard let (sv, clip, _) = findMusicTableScrollView(in: mainWin) else { return false }
                    let offsetY = clip.bounds.origin.y + clip.contentInsets.top
                    let expectedOriginX = -sv.contentInsets.left
                    return abs(offsetY - beforeFullscreenOffsetY) <= 8.0
                        && abs(clip.bounds.origin.x - expectedOriginX) <= 2.0
                },
                "\(folder) normal fullscreen exit must remount music table at preserved offset"
            )
            let (restoredScrollView, restoredClip, _) = try #require(findMusicTableScrollView(in: mainWin))
            let restoredOffsetY = restoredClip.bounds.origin.y + restoredClip.contentInsets.top
            #expect(
                abs(restoredOffsetY - beforeFullscreenOffsetY) <= 8.0,
                "\(folder) normal fullscreen exit must preserve scrolled vertical offset (expected ~\(beforeFullscreenOffsetY), got \(restoredOffsetY))"
            )
            assertMusicTableNotHorizontallyClipped(in: mainWin, context: "\(folder) normal fullscreen exit scroll restore")

            // Re-enter fullscreen with currentTrackId near the bottom (row ~50, NOT row 0!) and verify Cmd+L
            // actually scrolls down to that track while keeping Table flush-left (non-vacuous proof!).
            let deepTrack = try #require(tallTracks.first(where: { $0.id == "scroll-track-50" }))
            vm.currentTrackId = deepTrack.id
            vm.activeTrack = deepTrack
            vm.isShowingFullScreenPlayer = true
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    hasMountedFullScreenPlayer(in: mainWin)
                },
                "\(folder) entering fullscreen before Cmd+L must mount MacFullScreenPlayerView"
            )
            vm.searchQuery = "no such track"
            NotificationCenter.default.post(name: .cloudTuneLocateCurrentTrack, object: nil)
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    guard !vm.isShowingFullScreenPlayer,
                          let (sv, clip, _) = findMusicTableScrollView(in: mainWin) else { return false }
                    let offsetY = clip.bounds.origin.y + clip.contentInsets.top
                    let expectedOriginX = -sv.contentInsets.left
                    return offsetY > 700.0 && abs(clip.bounds.origin.x - expectedOriginX) <= 2.0
                },
                "\(folder) Cmd+L from fullscreen must exit and scroll to deep track"
            )
            #expect(vm.isShowingFullScreenPlayer == false)
            #expect(vm.activeModule == .music)
            #expect(vm.libraryViewMode == .list)
            let (locatedScrollView, locatedClip, _) = try #require(findMusicTableScrollView(in: mainWin))
            let locatedOffsetY = locatedClip.bounds.origin.y + locatedClip.contentInsets.top
            #expect(
                locatedOffsetY > 700.0,
                "\(folder) Cmd+L from fullscreen must actively scroll to deep currentTrackId (got offsetY=\(locatedOffsetY))"
            )
            _ = (restoredScrollView, locatedScrollView)
            assertMusicTableNotHorizontallyClipped(in: mainWin, context: "\(folder) narrow workbench after Cmd+L to deep track")

            // Entering fullscreen from a non-music module (.video) must NOT arm a stale music-table scroll restore
            vm.activeModule = .video
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    findMusicTableScrollView(in: mainWin) == nil && hasMountedSplitView(in: themeFrame)
                },
                "\(folder) switching to .video must unmount music table while keeping workbench mounted"
            )
            vm.isShowingFullScreenPlayer = true
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    hasMountedFullScreenPlayer(in: mainWin)
                },
                "\(folder) entering fullscreen from .video must mount MacFullScreenPlayerView"
            )
            vm.isShowingFullScreenPlayer = false
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    hasMountedSplitView(in: themeFrame)
                },
                "\(folder) exiting fullscreen back to .video must remount workbench"
            )
            vm.activeModule = .music
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    findMusicTableScrollView(in: mainWin) != nil
                },
                "\(folder) returning to .music must remount music table"
            )
            // Allow any spurious restore timers to fire before asserting the table stays at top.
            RunLoop.main.run(until: Date().addingTimeInterval(0.15))
            let (_, afterVideoClip, _) = try #require(findMusicTableScrollView(in: mainWin))
            let afterVideoOffsetY = afterVideoClip.bounds.origin.y + afterVideoClip.contentInsets.top
            #expect(
                afterVideoOffsetY < 40.0,
                "\(folder) fullscreen roundtrip from .video must not jump music Table to old offset (got offsetY=\(afterVideoOffsetY))"
            )

            // Verify Cmd+F edge cases:
            // (a) from .video switches to .music and focuses search;
            // (b) explicitly blurring search then toggling inspector (.narrow -> .medium) must NOT steal focus back;
            // (c) Cmd+F while already in .music re-focuses the already-mounted search NSTextField;
            // (d) Cmd+F cancelled immediately by module switch (.video) does NOT leak pending focus back into .music;
            // (e) Cmd+F while a modal settings overlay is open is ignored without stealing focus.
            vm.activeModule = .video
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    findMusicTableScrollView(in: mainWin) == nil
                },
                "\(folder) switching to .video before Cmd+F must unmount music table"
            )
            NotificationCenter.default.post(name: .cloudTuneFocusSearch, object: nil)
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    vm.activeModule == .music
                        && findMusicTableScrollView(in: mainWin) != nil
                        && (mainWin.firstResponder is NSText)
                },
                "\(folder) Cmd+F from .video must switch to .music and focus search TextField"
            )
            #expect(vm.activeModule == .music)
            #expect(mainWin.firstResponder is NSText, "\(folder) Cmd+F from .video must focus search NSText field editor")
            let narrowFocusedField = try #require(findEditableTextFields(in: mainWin).first)
            _ = mainWin.makeFirstResponder(mainWin)
            #expect(
                waitUntil(timeout: 1.0, layout: mainWin) {
                    !(mainWin.firstResponder is NSText)
                },
                "\(folder) blurring search field before inspector close must clear NSText responder"
            )
            #expect(!(mainWin.firstResponder is NSText), "\(folder) precondition: blur search field before layout change")
            let narrowWidthBeforeClose = try #require(findMusicTableScrollView(in: mainWin)).0.bounds.width
            vm.isShowingNowPlaying = false
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    guard let (sv, _, _) = findMusicTableScrollView(in: mainWin) else { return false }
                    return sv.bounds.width > narrowWidthBeforeClose + 200
                },
                "\(folder) closing inspector must expand music table width"
            )
            RunLoop.main.run(until: Date().addingTimeInterval(0.06))
            #expect(findEditableTextFields(in: mainWin).first === narrowFocusedField, "\(folder) narrow -> medium inspector toggle must keep the same NSTextField instance")
            #expect(!(mainWin.firstResponder is NSText), "\(folder) layout switch after user blur must not steal focus back to search")
            NotificationCenter.default.post(name: .cloudTuneFocusSearch, object: nil)
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    mainWin.firstResponder is NSText
                },
                "\(folder) Cmd+F while already in .music must re-focus search NSText field editor"
            )
            #expect(mainWin.firstResponder is NSText, "\(folder) Cmd+F while already in .music must re-focus search NSText field editor")

            // Rapid Cmd+F immediately superseded by switching away to .video must cancel pending focus
            _ = mainWin.makeFirstResponder(mainWin)
            #expect(
                waitUntil(timeout: 1.0, layout: mainWin) {
                    !(mainWin.firstResponder is NSText)
                },
                "\(folder) precondition: blur search field before cancelled Cmd+F test"
            )
            vm.isShowingFullScreenPlayer = true
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    hasMountedFullScreenPlayer(in: mainWin)
                },
                "\(folder) entering fullscreen before cancelled Cmd+F must mount MacFullScreenPlayerView"
            )
            NotificationCenter.default.post(name: .cloudTuneFocusSearch, object: nil)
            vm.activeModule = .video
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    !vm.isShowingFullScreenPlayer && vm.activeModule == .video && hasMountedSplitView(in: themeFrame)
                },
                "\(folder) cancelled Cmd+F switch to .video must mount workbench in .video"
            )
            RunLoop.main.run(until: Date().addingTimeInterval(0.08))
            vm.activeModule = .music
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    findMusicTableScrollView(in: mainWin) != nil && countEditableTextFields(in: mainWin) == 1
                },
                "\(folder) returning to .music after cancelled Cmd+F must remount music table and search field"
            )
            RunLoop.main.run(until: Date().addingTimeInterval(0.10))
            #expect(!(mainWin.firstResponder is NSText), "\(folder) cancelled Cmd+F must not leak pending focus when returning to .music later")

            // macOS unifies preferences on the standalone NSWindow (redundant embedded sheet removed);
            // Cmd+F while a blocking modal sheet (e.g. external video choice) is open must NOT focus the underlying search field.
            vm.isShowingSettingsSheet = true
            RunLoop.main.run(until: Date().addingTimeInterval(0.05))
            #expect(countEditableTextFields(in: mainWin) == 1, "\(folder) macOS workspace must not mount redundant embedded settings sheet")
            vm.isShowingSettingsSheet = false

            vm.pendingExternalVideoChoice = PendingExternalVideoChoice(
                video: TrackSummary(id: "vid-modal", name: "Concert.mp4", folderPath: "Videos", sizeBytes: 4096),
                streamURL: nil
            )
            RunLoop.main.run(until: Date().addingTimeInterval(0.08))
            _ = mainWin.makeFirstResponder(mainWin)
            NotificationCenter.default.post(name: .cloudTuneFocusSearch, object: nil)
            RunLoop.main.run(until: Date().addingTimeInterval(0.08))
            #expect(!(mainWin.firstResponder is NSText), "\(folder) Cmd+F must not steal focus behind blocking modal sheet")
            vm.pendingExternalVideoChoice = nil
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    countEditableTextFields(in: mainWin) == 1
                },
                "\(folder) closing modal sheet must leave only the search TextField"
            )

            let widthBeforeReopen = try #require(findMusicTableScrollView(in: mainWin)).0.bounds.width
            vm.isShowingNowPlaying = true
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    guard let (sv, _, _) = findMusicTableScrollView(in: mainWin) else { return false }
                    return sv.bounds.width < widthBeforeReopen - 200 && countEditableTextFields(in: mainWin) == 1
                },
                "\(folder) re-opening inspector must narrow table before pre-logout test"
            )

            // Logout while in fullscreen must NOT leak previous session's saved scroll offset into the next login
            let (preLogoutScrollView, preLogoutClip, _) = try #require(findMusicTableScrollView(in: mainWin))
            preLogoutClip.scroll(to: NSPoint(x: -preLogoutClip.contentInsets.left, y: -preLogoutClip.contentInsets.top + 360.0))
            preLogoutScrollView.reflectScrolledClipView(preLogoutClip)
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    abs((preLogoutClip.bounds.origin.y + preLogoutClip.contentInsets.top) - 360.0) <= 4.0
                },
                "\(folder) precondition: table must scroll to ~360pt before entering fullscreen for logout test"
            )
            RunLoop.main.run(until: Date().addingTimeInterval(0.04))
            let preLogoutOffsetY = preLogoutClip.bounds.origin.y + preLogoutClip.contentInsets.top
            #expect(abs(preLogoutOffsetY - 360.0) <= 4.0, "\(folder) precondition: pre-logout scroll offset must stay at ~360pt (got \(preLogoutOffsetY))")
            vm.isShowingFullScreenPlayer = true
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    hasMountedFullScreenPlayer(in: mainWin)
                },
                "\(folder) entering fullscreen before logout must mount MacFullScreenPlayerView"
            )
            vm.isAuthenticated = false
            vm.isShowingFullScreenPlayer = false
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    hasMountedAuthStage(in: mainWin, for: vm)
                },
                "\(folder) logging out from fullscreen must actually mount authStage before re-login"
            )
            // Pump one RunLoop turn while unauthenticated so .onChange(of: viewModel.isAuthenticated) settles cleanly.
            RunLoop.main.run(until: Date().addingTimeInterval(0.02))
            #expect(vm.isAuthenticated == false)
            #expect(hasMountedAuthStage(in: mainWin, for: vm))
            vm.isAuthenticated = true
            #expect(
                waitUntil(timeout: 2.0, layout: mainWin) {
                    findMusicTableScrollView(in: mainWin) != nil && !hasMountedAuthStage(in: mainWin, for: vm)
                },
                "\(folder) re-logging in after fullscreen logout must remount music table"
            )
            // Allow any spurious restore timers to fire before asserting fresh login starts at top.
            RunLoop.main.run(until: Date().addingTimeInterval(0.15))
            let (_, reloginClip, _) = try #require(findMusicTableScrollView(in: mainWin))
            let reloginOffsetY = reloginClip.bounds.origin.y + reloginClip.contentInsets.top
            #expect(
                reloginOffsetY < 40.0,
                "\(folder) fresh login after fullscreen logout must start at top, not jump to stale offset (got offsetY=\(reloginOffsetY))"
            )

            vm.tracks = originalTracks
            vm.currentTrackId = originalCurrentId
            vm.activeTrack = originalActiveTrack

            // Login authStage real NSThemeFrame — top bar must blend seamlessly with canvas (no opaque gray titlebar)
            let authVM = CloudTuneViewModel.fixture(scene: .authIdle, fixture: fixture)
            authVM.appearancePreference = isDark ? .dark : .light
            let authWin = MacWindowChrome.makeMainWindow(viewModel: authVM, size: NSSize(width: 960, height: 640))
            authWin.makeKeyAndOrderFront(nil)
            defer { authWin.orderOut(nil) }
            #expect(
                waitUntil(timeout: 2.0, layout: authWin) {
                    (authWin.contentView?.bounds.width ?? 0) >= MacWindowChrome.mainWindowMinSize.width - 1
                        && hasMountedAuthStage(in: authWin, for: authVM)
                },
                "\(folder) standalone authWin must mount authStage within visible display bounds (width=\(authWin.contentView?.bounds.width ?? 0))"
            )
            RunLoop.main.run(until: Date().addingTimeInterval(0.06))
            let authCap = try SnapshotRenderer.captureWindowFramePNG(authWin)
            if shouldWriteDisk {
                try authCap.pngData.write(to: outRoot.appendingPathComponent("\(folder)/15-auth-window-frame.png"), options: .atomic)
            }
            let authSampleWidth = max(200, authCap.frameSizePoints.width - 240)
            let authTop = try SnapshotRenderer.analyzePNGRegion(authCap.pngData, pointRect: CGRect(x: 160, y: 6, width: authSampleWidth, height: 18), scaleFactor: authCap.backingScaleFactor)
            let authBelow = try SnapshotRenderer.analyzePNGRegion(authCap.pngData, pointRect: CGRect(x: 160, y: 44, width: authSampleWidth, height: 18), scaleFactor: authCap.backingScaleFactor)
            #expect(abs(authTop.meanLuminance - authBelow.meanLuminance) < 0.04, "\(folder) authStage top titlebar must match canvas seamlessly")
        }

        // 3) Real KeyableBorderlessWindow mini player across all 3 sizes: zero +32pt dead zone, zero vertical jump, keyable for shortcuts
        for (isDark, folder) in [(false, "light"), (true, "dark")] {
            let miniVM = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
            miniVM.appearancePreference = isDark ? .dark : .light
            miniVM.isPlaying = false // paused keeps the overlay controls visible without a pointer
            let miniWin = MacWindowChrome.makeMiniPlayerWindow(
                viewModel: miniVM,
                initialStyle: .artworkSquare
            )
            miniWin.setFrameOrigin(NSPoint(x: 200, y: 300))
            miniWin.makeKeyAndOrderFront(nil)
            defer { miniWin.orderOut(nil) }
            RunLoop.main.run(until: Date().addingTimeInterval(0.06))

            #expect(miniWin.styleMask == [.borderless])
            #expect(miniWin.canBecomeKey == true)
            #expect(miniWin.canBecomeMain == true)
            #expect(miniWin.isMovableByWindowBackground == true)
            #expect(miniWin.isOpaque == false)
            #expect(miniWin.backgroundColor == .clear)
            #expect(miniWin.hasShadow == true)
            #expect(miniWin.frame.size == MacMiniPlayerView.artworkSquareSize)
            #expect(MacShortcutFocusGuard.shouldAllowSingleKeyPlaybackShortcut(in: miniWin) == true)

            let squareCap = try SnapshotRenderer.captureWindowFramePNG(miniWin)
            if shouldWriteDisk {
                try squareCap.pngData.write(to: outRoot.appendingPathComponent("\(folder)/17-mini-window-square.png"), options: .atomic)
            }
            #expect(squareCap.frameSizePoints == MacMiniPlayerView.artworkSquareSize)

            // Resize square -> compact collapsed -> compact expanded: exact sizes and top-anchored (no 32pt jump)
            let initialMaxY = miniWin.frame.maxY
            MacWindowChrome.resizeMiniPlayerWindow(miniWin, to: MacMiniPlayerView.compactCollapsedSize, animated: false)
            #expect(miniWin.frame.size == MacMiniPlayerView.compactCollapsedSize)
            if let visible = (miniWin.screen ?? NSScreen.main)?.visibleFrame, initialMaxY <= visible.maxY - 8 {
                #expect(abs(miniWin.frame.maxY - initialMaxY) <= 1.0)
            }

            let collapsedWin = MacWindowChrome.makeMiniPlayerWindow(
                viewModel: miniVM,
                initialStyle: .compactStrip,
                initialDrawerExpanded: false
            )
            collapsedWin.orderFront(nil)
            defer { collapsedWin.orderOut(nil) }
            RunLoop.main.run(until: Date().addingTimeInterval(0.06))
            #expect(collapsedWin.frame.size == MacMiniPlayerView.compactCollapsedSize)
            let collapsedCap = try SnapshotRenderer.captureWindowFramePNG(collapsedWin)
            if shouldWriteDisk {
                try collapsedCap.pngData.write(to: outRoot.appendingPathComponent("\(folder)/18-mini-window-strip-collapsed.png"), options: .atomic)
            }

            let expandedWin = MacWindowChrome.makeMiniPlayerWindow(
                viewModel: miniVM,
                initialStyle: .compactStrip,
                initialDrawerExpanded: true,
                initialDrawerTab: .lyrics
            )
            expandedWin.orderFront(nil)
            defer { expandedWin.orderOut(nil) }
            RunLoop.main.run(until: Date().addingTimeInterval(0.06))
            #expect(expandedWin.frame.size == MacMiniPlayerView.compactExpandedSize)
            let expandedCap = try SnapshotRenderer.captureWindowFramePNG(expandedWin)
            if shouldWriteDisk {
                try expandedCap.pngData.write(to: outRoot.appendingPathComponent("\(folder)/19-mini-window-strip-expanded.png"), options: .atomic)
            }
        }

        // 4) Real preferencesWindow: dynamic height on validation error appear/clear (top-left anchored, bottom row unclipped)
        for (isDark, folder) in [(false, "light"), (true, "dark")] {
            let prefsVM = CloudTuneViewModel.fixture(scene: .music, fixture: fixture)
            prefsVM.appearancePreference = isDark ? .dark : .light
            let prefsWin = MacWindowChrome.makePreferencesWindow(viewModel: prefsVM)
            if let visible = (prefsWin.screen ?? NSScreen.main)?.visibleFrame {
                let topY = min(visible.maxY - 24, visible.minY + 680)
                let originY = max(visible.minY + 80, topY - prefsWin.frame.height)
                prefsWin.setFrameOrigin(NSPoint(x: min(240, max(visible.minX + 20, visible.maxX - prefsWin.frame.width - 20)), y: originY))
            } else {
                prefsWin.setFrameOrigin(NSPoint(x: 240, y: 200))
            }
            prefsWin.orderFront(nil)
            defer { prefsWin.orderOut(nil) }
            let contentView = try #require(prefsWin.contentView)
            #expect(
                waitUntil(timeout: 2.0, layout: prefsWin) {
                    countEditableTextFields(in: prefsWin) >= 1
                        && contentView.fittingSize.height > 200
                        && contentView.bounds.height + 1.0 >= contentView.fittingSize.height
                },
                "\(folder) preferencesWindow must mount MacPreferencesView and fit initial content height"
            )

            let baseFrame = prefsWin.frame
            contentView.layoutSubtreeIfNeeded()
            let baseFit = contentView.fittingSize
            #expect(contentView.bounds.height + 1.0 >= baseFit.height)

            // Trigger validation error while preferencesWindow is open — must resize AUTOMATICALLY via observation loop
            prefsVM.settingsValidationError = "缓存上限必须为 256 至 65536 MB 之间的整数，请修正后再保存。"
            #expect(
                waitUntil(timeout: 2.0, layout: prefsWin) {
                    prefsWin.frame.height > baseFrame.height + 20
                        && contentView.bounds.height + 1.0 >= contentView.fittingSize.height
                },
                "\(folder) preferencesWindow must auto-expand when validation error appears"
            )

            let errFrame = prefsWin.frame
            contentView.layoutSubtreeIfNeeded()
            let errFit = contentView.fittingSize
            #expect(errFrame.height > baseFrame.height + 20, "\(folder) preferencesWindow must auto-expand when error banner appears")
            #expect(contentView.bounds.height + 1.0 >= errFit.height, "\(folder) preferencesWindow bottom row must not be clipped")
            #expect(abs(errFrame.minX - baseFrame.minX) <= 1.0)
            let visibleForAnchor = (prefsWin.screen ?? NSScreen.main)?.visibleFrame
            let hasDownwardRoom = visibleForAnchor.map { baseFrame.maxY - errFrame.height >= $0.minY + 8 } ?? true
            if hasDownwardRoom {
                #expect(abs(errFrame.maxY - baseFrame.maxY) <= 1.0, "\(folder) preferencesWindow must anchor top-left when expanding")
            }

            let prefsCap = try SnapshotRenderer.captureWindowFramePNG(prefsWin)
            if shouldWriteDisk {
                try prefsCap.pngData.write(to: outRoot.appendingPathComponent("\(folder)/20-preferences-window-error.png"), options: .atomic)
            }

            // Clearing error automatically restores original height while keeping top-left anchor
            prefsVM.settingsValidationError = nil
            #expect(
                waitUntil(timeout: 2.0, layout: prefsWin) {
                    abs(prefsWin.frame.height - baseFrame.height) <= 2.0
                },
                "\(folder) clearing validation error must restore preferencesWindow base height"
            )
            #expect(abs(prefsWin.frame.height - baseFrame.height) <= 2.0)
            if hasDownwardRoom {
                #expect(abs(prefsWin.frame.maxY - baseFrame.maxY) <= 1.0)
            }

            // Fallback in-window modal card (`isShowingSettingsSheet = true`) stays compact (< full window height)
            let fallbackHosting = NSHostingController(rootView: MacPreferencesView(viewModel: prefsVM).frame(width: 520))
            fallbackHosting.view.layoutSubtreeIfNeeded()
            let fallbackHeight = fallbackHosting.view.fittingSize.height
            #expect(fallbackHeight > 300 && fallbackHeight < 640, "\(folder) fallback MacPreferencesView card must not stretch to full window height (got \(fallbackHeight))")
        }
    }
    #endif

    @Test("v1.4.2 iOS settings presentation synchronization survives compact <-> regular breakpoint roundtrips with unsaved drafts")
    @MainActor
    func verifyIOSSettingsPresentationSynchronizationAcrossBreakpoints() throws {
        let root = repoRootURL()
        let fixture = try RepresentativeFixture.load(from: root.appendingPathComponent("contracts/representative-state.json"))
        let vm = CloudTuneViewModel.fixture(scene: .video, fixture: fixture)

        // 1) Compact -> Regular -> Compact while settings is open with unsaved drafts
        vm.openIOSSettings(usesRegularSplitLayout: false)
        #expect(vm.isIOSSettingsPresented == true)
        #expect(vm.activeModule == .settings)
        #expect(vm.isShowingSettingsSheet == true)
        #expect(vm.lastNonSettingsModule == .video)

        vm.cacheLimitDraft = "4096"
        vm.noteDraftEdited()
        #expect(vm.hasUnsavedSettingsDrafts == true)

        vm.synchronizeIOSSettingsPresentation(usesRegularSplitLayout: true)
        #expect(vm.isIOSSettingsPresented == true)
        #expect(vm.isShowingSettingsSheet == true)
        #expect(vm.activeModule == .video)
        #expect(vm.effectiveRegularDetailModule == .video)
        #expect(vm.cacheLimitDraft == "4096")
        #expect(vm.hasUnsavedSettingsDrafts == true)

        vm.synchronizeIOSSettingsPresentation(usesRegularSplitLayout: false)
        #expect(vm.isIOSSettingsPresented == true)
        #expect(vm.isShowingSettingsSheet == true)
        #expect(vm.activeModule == .settings)
        #expect(vm.cacheLimitDraft == "4096")
        #expect(vm.closeIOSSettings() == false)
        #expect(vm.settingsValidationError != nil)

        vm.syncDraftsFromCommitted()
        #expect(vm.closeIOSSettings() == true)
        #expect(vm.isIOSSettingsPresented == false)
        #expect(vm.isShowingSettingsSheet == false)
        #expect(vm.activeModule == .video)

        // 2) Regular -> Compact -> Regular from .cloud with unsaved drafts
        vm.activeModule = .cloud
        vm.openIOSSettings(usesRegularSplitLayout: true)
        #expect(vm.isIOSSettingsPresented == true)
        #expect(vm.isShowingSettingsSheet == true)
        #expect(vm.activeModule == .cloud)

        vm.downloadThreadsDraft = "12"
        vm.noteDraftEdited()

        vm.synchronizeIOSSettingsPresentation(usesRegularSplitLayout: false)
        #expect(vm.isIOSSettingsPresented == true)
        #expect(vm.isShowingSettingsSheet == true)
        #expect(vm.activeModule == .settings)
        #expect(vm.downloadThreadsDraft == "12")
        // Teardown sheet dismissal callbacks (both fresh usesRegularSplitLayout=false and stale captured true)
        // must be ignored once narrowed to compact layout — keeping settings open with zero spurious error.
        #expect(vm.handleRegularSettingsSheetDismissal(usesRegularSplitLayout: false) == false)
        #expect(vm.handleRegularSettingsSheetDismissal(usesRegularSplitLayout: true) == false)
        #expect(vm.isIOSSettingsPresented == true)
        #expect(vm.isShowingSettingsSheet == true)
        #expect(vm.settingsValidationError == nil)
        #expect(vm.downloadThreadsDraft == "12")

        vm.synchronizeIOSSettingsPresentation(usesRegularSplitLayout: true)
        #expect(vm.isIOSSettingsPresented == true)
        #expect(vm.isShowingSettingsSheet == true)
        #expect(vm.activeModule == .cloud)
        #expect(vm.downloadThreadsDraft == "12")
        // Genuine user dismissal in regular layout with unsaved drafts is blocked and surfaces validation error.
        #expect(vm.handleRegularSettingsSheetDismissal(usesRegularSplitLayout: true) == false)
        #expect(vm.settingsValidationError != nil)
        #expect(vm.isIOSSettingsPresented == true)

        // 3) Direct compact `activeModule = .settings` (with isShowingSettingsSheet == false) upgrades cleanly to regular sheet
        vm.syncDraftsFromCommitted()
        #expect(vm.closeIOSSettings() == true)
        vm.activeModule = .transfers
        vm.activeModule = .settings
        #expect(vm.isShowingSettingsSheet == false)
        #expect(vm.isIOSSettingsPresented == true)
        vm.synchronizeIOSSettingsPresentation(usesRegularSplitLayout: true)
        #expect(vm.isShowingSettingsSheet == true)
        #expect(vm.activeModule == .transfers)

        // 4) Closing via force restores prior non-settings module cleanly
        #expect(vm.closeIOSSettings(force: true) == true)
        #expect(vm.isIOSSettingsPresented == false)
        #expect(vm.activeModule == .transfers)
    }
}
#endif
