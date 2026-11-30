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
private actor AsyncTestGate {
    private var isOpen: Bool
    private var hasEntered = false
    private var enteredWaiters: [CheckedContinuation<Void, Never>] = []
    private var releaseWaiters: [CheckedContinuation<Void, Never>] = []

    init(initiallyOpen: Bool = false) {
        self.isOpen = initiallyOpen
    }

    func reset(open: Bool = false) {
        isOpen = open
        hasEntered = false
        let pendingEntered = enteredWaiters
        enteredWaiters.removeAll()
        for w in pendingEntered { w.resume() }
        if open {
            let pendingRelease = releaseWaiters
            releaseWaiters.removeAll()
            for w in pendingRelease { w.resume() }
        }
    }

    func enterAndWaitIfClosed() async {
        hasEntered = true
        let pendingEntered = enteredWaiters
        enteredWaiters.removeAll()
        for w in pendingEntered { w.resume() }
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

    func waitUntilEntered() async {
        if hasEntered { return }
        await withCheckedContinuation { cont in
            if hasEntered {
                cont.resume()
            } else {
                enteredWaiters.append(cont)
            }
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
private actor ConfigurableMockCloudTransport: CloudHTTPTransport {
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

private final class MutableTestState<Value>: @unchecked Sendable {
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

    func openStream(url: URL, rangeHeader: String?) async throws -> (
        statusCode: Int,
        headers: [String: String],
        chunks: AsyncThrowingStream<Data, Error>
    ) {
        if let rangeHeader,
           let parsed = RangeHeaderValidator.parseRequestRange(rangeHeader),
           let resolved = parsed.resolve(totalLength: UInt64(payload.count)) {
            let slice = payload.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
            return (
                206,
                [
                    "accept-ranges": "bytes",
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(payload.count)",
                    "content-length": "\(slice.count)"
                ],
                AsyncThrowingStream {
                    $0.yield(slice)
                    $0.finish()
                }
            )
        }
        let body = payload
        return (
            200,
            ["accept-ranges": "bytes", "content-length": "\(body.count)"],
            AsyncThrowingStream {
                $0.yield(body)
                $0.finish()
            }
        )
    }
}

private struct PendingUntilCancelledStreamFetcher: UpstreamStreamFetcher {
    func openStream(url: URL, rangeHeader: String?) async throws -> (
        statusCode: Int,
        headers: [String: String],
        chunks: AsyncThrowingStream<Data, Error>
    ) {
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

@Suite("CloudTuneUI Draft Isolation & Offscreen Light/Dark Snapshot Verification", .timeLimit(.minutes(3)))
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
        let cd1Subpath = vm.downloadTransfers.first?.path
        #expect(cd1Subpath == "CD 1/01. Track.flac")

        await vm.browseTo(folderId: "cd2", nextBreadcrumbs: [.root, BreadcrumbItem(id: "cd2", name: "CD 2")])
        #expect(vm.cloudBrowser.payload?.currentFolderName == "CD 2")
        await vm.enqueueFolderDownload(from: vm.cloudBrowser, explicitDirectoryURL: exportDir)
        let allPaths = Set(vm.downloadTransfers.compactMap(\.path))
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

        // Network DNS failure on .ape track MUST NOT misclassify as unsupported local codec
        dynState.withValue {
            $0.failDownloadUrlCalls = true
            $0.downloadUrlCallCount = 0
        }
        vm.retryBaseDelayMs = 2
        let apeNetworkTrack = TrackSummary(id: "f-transient", name: "Concert.ape", folderPath: "CD 2", sizeBytes: 1024)
        await vm.playTrack(apeNetworkTrack)
        #expect(dynState.withValue { $0.downloadUrlCallCount } == 1 + PlaybackDecisionPolicy.maxRecoveryAttempts)
        #expect(vm.statusMessage?.contains("已停止自动重试") == true)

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
        let suiteName = "com.gosu.cloudtune.test.\(UUID().uuidString)"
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
        #expect(TransferStatus(id: "d1", label: "a.flac", kind: "download", state: "running").localizedStateLabel == "传输中")
        #expect(TransferStatus(id: "d2", label: "a.flac", kind: "download", state: "paused").localizedStateLabel == "已暂停")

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
        let suiteName = "com.gosu.cloudtune.test.r14.\(UUID().uuidString)"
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
        let suiteName = "com.gosu.cloudtune.test.coal.\(UUID().uuidString)"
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
                cancelledBodyStreamCount += 1
            }

            func openStream(url: URL, rangeHeader: String?) async throws -> (
                statusCode: Int,
                headers: [String: String],
                chunks: AsyncThrowingStream<Data, Error>
            ) {
                if rangeHeader == "bytes=0-0" {
                    probeCount += 1
                    let probeData = payload.prefix(1)
                    return (
                        206,
                        ["content-range": "bytes 0-0/\(payload.count)", "content-length": "1"],
                        AsyncThrowingStream { $0.yield(probeData); $0.finish() }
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
                return (200, ["content-length": "\(payload.count)"], stream)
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
            _ = vm.upcomingTracks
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
        let suiteName = "com.gosu.cloudtune.s3.race.\(UUID().uuidString)"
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
            let squarePNG = try SnapshotRenderer.renderMacCustomViewPNG(
                MacMiniPlayerView(
                    viewModel: squareVM,
                    initialStyle: .artworkSquare,
                    alwaysShowOverlayControls: true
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

        let mainHosting = NSHostingController(rootView: MacWorkspaceView(viewModel: vm))
        let mainWindow = NSWindow(contentViewController: mainHosting)
        mainWindow.styleMask = [.titled, .closable, .resizable, .fullSizeContentView]
        mainWindow.setContentSize(NSSize(width: 1280, height: 820))
        mainWindow.isReleasedWhenClosed = false

        let prefsHosting = NSHostingController(rootView: MacPreferencesView(viewModel: vm).frame(width: 520))
        let prefsWindow = NSWindow(contentViewController: prefsHosting)
        prefsWindow.styleMask = [.titled, .closable]
        prefsWindow.setContentSize(NSSize(width: 520, height: 500))
        prefsWindow.isReleasedWhenClosed = false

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
        let aqua = try #require(NSAppearance(named: .aqua))
        mainWindow.appearance = aqua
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
        let darkAqua = try #require(NSAppearance(named: .darkAqua))
        mainWindow.appearance = darkAqua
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
        let suiteName = "com.gosu.cloudtune.tests.\(UUID().uuidString)"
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
    }

    @Test("Slice 5: MacWorkspaceView 0 table re-sorts across 30 transfer ticks, ImageIO bucket downsampling, and activeLyricLineIndex stability")
    @MainActor
    func verifyMacLibrarySortZeroExecutionsDuringTransferTicksAndDownsampledArtwork() throws {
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

        #expect(MacLibrarySortCache.sortExecutionCountForTesting >= 1)
        MacLibrarySortCache.sortExecutionCountForTesting = 0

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
        #expect(MacLibrarySortCache.sortExecutionCountForTesting == 0)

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
            let rendered = DecodedImageCache.shared.image(for: largePNG, maxPixelSize: bucket)
            #expect(rendered != nil)
            let dims = try #require(DecodedImageCache.shared.cachedPixelDimensions(for: largePNG, maxPixelSize: bucket))
            #expect(dims.width == bucket)
            #expect(dims.height == bucket)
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

        let backfilledPNG = try SnapshotRenderer.renderMacCustomViewPNG(
            MacWorkspaceView(viewModel: backfilledVM),
            isDark: false,
            size: CGSize(width: 1280, height: 820)
        )
        let fallbackPNG = try SnapshotRenderer.renderMacCustomViewPNG(
            MacWorkspaceView(viewModel: fallbackOnlyVM),
            isDark: false,
            size: CGSize(width: 1280, height: 820)
        )
        #expect(fallbackPNG == backfilledPNG)

        fallbackOnlyVM.nowPlayingMetadata = NowPlayingMetadata(
            title: fixture.nowPlaying.title,
            artist: nil,
            album: fixture.nowPlaying.album,
            artworkData: nil,
            qualityBadge: fixture.nowPlaying.qualityBadge
        )
        let dashPNG = try SnapshotRenderer.renderMacCustomViewPNG(
            MacWorkspaceView(viewModel: fallbackOnlyVM),
            isDark: false,
            size: CGSize(width: 1280, height: 820)
        )
        #expect(fallbackPNG != dashPNG)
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

            func openStream(url: URL, rangeHeader: String?) async throws -> (
                statusCode: Int,
                headers: [String: String],
                chunks: AsyncThrowingStream<Data, Error>
            ) {
                let opened = try await openUpstream(url: url, rangeHeader: rangeHeader)
                return (opened.statusCode, opened.headers, opened.chunks)
            }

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

        let suiteName = "com.gosu.cloudtune.v141.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }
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
    #endif
}
#endif
