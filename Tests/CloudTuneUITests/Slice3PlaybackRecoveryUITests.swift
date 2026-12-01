import Foundation
import Testing
@testable import CloudTuneCore
@testable import CloudTuneUI

@Suite("Slice 3: Apple Recovery State Machine, Network Wakeup & Interruption Obedience")
struct Slice3PlaybackRecoveryUITests {

    @MainActor
    @Test("Offline WAITING_FOR_NETWORK wakes on network regain; phone interruption (shouldResume=false) & headphone unplug never auto-resume")
    func verifyOfflineWakeupAndInterruptionObedience() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-ui-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let store = try AccountScopedStore(rootDirectory: root)
        let isolatedPool = UpstreamSessionPool(shardCount: 1)
        let sharedEpochBefore = UpstreamSessionPool.shared.currentNetworkEpoch()
        let vm = CloudTuneViewModel(
            accountStore: store,
            upstreamSessionPool: isolatedPool,
            enableLiveObservers: false
        )
        vm.retryBaseDelayMs = 10
        await vm.activateAuthenticatedAccount(storageKey: "s3-apple@example.invalid", displayName: "s3-apple@example.invalid")

        let track = TrackSummary(id: "t-s3-1", name: "OfflineResume.flac", folderPath: "Music", sizeBytes: 1_048_576)
        vm.currentTrackId = track.id
        vm.activeTrack = track

        // 1) Simulate device going offline -> transient playback failure enters .waitingForNetwork (zero polling!)
        vm.networkMonitor.simulatePathChangeForTest(isOnline: false, interfaceKey: "offline")
        #expect(vm.networkMonitor.isOnline == false)

        let waitTask = Task { @MainActor in
            await vm.handlePlaybackPreparationFailure(
                track: track,
                error: URLError(.notConnectedToInternet),
                wasLoopback: true,
                resumeTime: 42.5
            )
        }
        let enterDeadline = ContinuousClock.now + .seconds(2)
        while vm.recoveryState != .waitingForNetwork && ContinuousClock.now < enterDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(vm.recoveryState == .waitingForNetwork)

        // 2) Headphone unplug while waiting for network MUST immediately cancel recovery and NEVER auto-resume on network regain!
        vm.handleOldAudioDeviceUnavailable()
        #expect(vm.recoveryState == .idle)
        #expect(vm.isPlaying == false)

        // Network returns online -> MUST remain paused / idle because user unplugged headphones!
        vm.networkMonitor.simulatePathChangeForTest(isOnline: true, interfaceKey: "wifi")
        #expect(isolatedPool.currentNetworkEpoch() == vm.networkMonitor.networkEpoch)
        #expect(UpstreamSessionPool.shared.currentNetworkEpoch() == sharedEpochBefore)
        await waitTask.value
        #expect(vm.isPlaying == false)
        #expect(vm.recoveryState == .idle)

        // 3) AVAudioSession interruption with shouldResume == false MUST NEVER auto-resume AND must clear wasPlayingBeforeInterruption!
        vm.isPlaying = true
        vm.recoveryState = .playing
        vm.handleAudioInterruptionBegan()
        #expect(vm.isPlaying == false)
        #expect(vm.recoveryState == .idle)
        await vm.handleAudioInterruptionEnded(shouldResume: false)
        #expect(vm.isPlaying == false)
        #expect(vm.recoveryState == .idle)
        // A stray later ended(shouldResume: true) without a new began must NOT resume because the prior false cleared state!
        await vm.handleAudioInterruptionEnded(shouldResume: true)
        #expect(vm.isPlaying == false)

        // 4) Bounded ONLINE_BACKOFF_RETRY transitions to .failedPermanent once maxOnlineBackoffAttempts is exceeded!
        vm.networkMonitor.simulatePathChangeForTest(isOnline: true, interfaceKey: "wifi")
        vm.allowIndefiniteOnlineBackoff = true
        vm.retryBaseDelayMs = 0
        await vm.playTrack(track)
        let totalAttemptsToExceedBound = PlaybackDecisionPolicy.maxRecoveryAttempts + RecoveryRetryPolicy.maxOnlineBackoffAttempts + 2
        for _ in 0..<totalAttemptsToExceedBound {
            if vm.recoveryState == .failedPermanent { break }
            await vm.handlePlaybackPreparationFailure(
                track: track,
                error: URLError(.timedOut),
                wasLoopback: true,
                resumeTime: 10.0
            )
        }
        #expect(vm.recoveryState == .failedPermanent)
    }

    @MainActor
    @Test("DOWNLOAD_FIRST via CloudTuneViewModel releases shared MediaCacheSession after promotion so promoted FD is not leaked")
    func verifyDownloadFirstReleasesSharedSessionAfterCompletion() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-dlfirst-release-\(UUID().uuidString)")
        let suiteName = "com.gosu.cloudtune.s3.dlfirst.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suiteName))
        defer {
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
        }

        // Valid 44.1kHz 16-bit mono WAV header + 8 KiB PCM silence
        var wav = Data()
        let pcmCount: UInt32 = 8192
        let riffSize: UInt32 = 36 + pcmCount
        wav.append(contentsOf: Array("RIFF".utf8))
        var rs = riffSize.littleEndian
        withUnsafeBytes(of: &rs) { wav.append(contentsOf: $0) }
        wav.append(contentsOf: Array("WAVEfmt ".utf8))
        var fmtLen: UInt32 = 16
        withUnsafeBytes(of: &fmtLen) { wav.append(contentsOf: $0) }
        var audioFmt: UInt16 = 1
        withUnsafeBytes(of: &audioFmt) { wav.append(contentsOf: $0) }
        var ch: UInt16 = 1
        withUnsafeBytes(of: &ch) { wav.append(contentsOf: $0) }
        var sr: UInt32 = 44100
        withUnsafeBytes(of: &sr) { wav.append(contentsOf: $0) }
        var br: UInt32 = 88200
        withUnsafeBytes(of: &br) { wav.append(contentsOf: $0) }
        var ba: UInt16 = 2
        withUnsafeBytes(of: &ba) { wav.append(contentsOf: $0) }
        var bps: UInt16 = 16
        withUnsafeBytes(of: &bps) { wav.append(contentsOf: $0) }
        wav.append(contentsOf: Array("data".utf8))
        var ds = pcmCount.littleEndian
        withUnsafeBytes(of: &ds) { wav.append(contentsOf: $0) }
        wav.append(Data(repeating: 0, count: Int(pcmCount)))

        struct LocalTransport: CloudHTTPTransport {
            func send(_ request: URLRequest) async throws -> CloudHTTPResponse {
                let url = request.url!
                if url.path.contains("getSessionForPC.action") {
                    let b = #"{"res_code":0,"loginName":"dlfirst@example.invalid","accessToken":"at","refreshToken":"rt","sessionKey":"sk","sessionSecret":"ss"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                }
                if url.path.contains("getFileDownloadUrl.action") {
                    let b = #"{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/dlfirst.wav"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                }
                return CloudHTTPResponse(statusCode: 200, body: Data("{}".utf8), finalURL: url)
            }
            func importCookies(_ cookies: [HTTPCookie]) async {}
            func clearCookies() async {}
        }
        struct LocalFetcher: UpstreamStreamFetcher {
            let payload: Data
            func openUpstream(url: URL, rangeHeader: String?) async throws -> OpenedUpstreamStream {
                let total = UInt64(payload.count)
                let parsed = rangeHeader.flatMap { RangeHeaderValidator.parseRequestRange($0) }
                let resolved = parsed?.resolve(totalLength: total) ?? (start: 0, end: total - 1)
                let slice = payload.subdata(in: Int(resolved.start)..<Int(resolved.end + 1))
                return OpenedUpstreamStream(
                    statusCode: 206,
                    headers: [
                        "content-range": "bytes \(resolved.start)-\(resolved.end)/\(total)",
                        "content-length": "\(slice.count)"
                    ],
                    finalURL: url,
                    requestHadRange: true,
                    chunks: AsyncThrowingStream { $0.yield(slice); $0.finish() }
                )
            }
        }

        let store = try AccountScopedStore(rootDirectory: root)
        let vm = CloudTuneViewModel(
            cloudClient: Cloud189Client(transport: LocalTransport()),
            accountStore: store,
            keychainBackend: InMemoryKeychainBackend(),
            upstreamFetcher: LocalFetcher(payload: wav),
            upstreamSessionPool: UpstreamSessionPool(shardCount: 1),
            userDefaults: defaults,
            enableLiveObservers: true
        )
        defer { vm.shutdownForTermination() }
        vm.setVolume(0)

        await vm.completeEmbeddedWebLogin(
            callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=dlfirst")!,
            cookies: []
        )
        let track = TrackSummary(id: "t-dlfirst-1", name: "dlfirst.wav", folderPath: "Music", sizeBytes: UInt64(wav.count))
        await vm.playTrack(track, modeOverride: .downloadFirst)

        let acctHash = Cloud189Protocol.accountBucketHash(for: "dlfirst@example.invalid")
        let stillHeld = await vm.streamServer?.hasActiveOrWarmSession(accountHash: acctHash, trackId: track.id) ?? false
        #expect(stillHeld == false, "DOWNLOAD_FIRST must release its shared MediaCacheSession after promotion")
        let verifyPaths = try await store.paths(for: "dlfirst@example.invalid")
        let verifyStore = try CacheStore(cacheDirectory: verifyPaths.cacheDir)
        let cachedURL = await verifyStore.existingCachedFile(trackId: track.id)
        #expect(cachedURL != nil)
    }
}
