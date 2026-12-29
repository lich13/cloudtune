import Foundation
import MediaPlayer
import Observation
import Testing
@testable import CloudTuneCore
@testable import CloudTuneUI

/// Valid 44.1kHz 16-bit mono WAV of silence.
private func makeSilentWAV(pcmBytes: Int) -> Data {
    var wav = Data()
    func append<T: FixedWidthInteger>(_ value: T) {
        withUnsafeBytes(of: value.littleEndian) { wav.append(contentsOf: $0) }
    }
    wav.append(contentsOf: Array("RIFF".utf8))
    append(UInt32(36 + pcmBytes))
    wav.append(contentsOf: Array("WAVEfmt ".utf8))
    append(UInt32(16))
    append(UInt16(1))
    append(UInt16(1))
    append(UInt32(44100))
    append(UInt32(88200))
    append(UInt16(2))
    append(UInt16(16))
    wav.append(contentsOf: Array("data".utf8))
    append(UInt32(pcmBytes))
    wav.append(Data(repeating: 0, count: pcmBytes))
    return wav
}

private struct LocalTransport: CloudHTTPTransport {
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

private struct LocalFetcher: UpstreamStreamFetcher {
    let payload: Data
    var onOpen: (@Sendable (String) async -> Void)?
    func openUpstream(url: URL, rangeHeader: String?) async throws -> OpenedUpstreamStream {
        await onOpen?(rangeHeader ?? "")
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

@MainActor
private func makeLoggedInLiveViewModel(
    root: URL,
    defaults: UserDefaults,
    transport: any CloudHTTPTransport = LocalTransport(),
    payload: Data,
    onUpstreamOpen: (@Sendable (String) async -> Void)? = nil
) async throws -> CloudTuneViewModel {
    let vm = CloudTuneViewModel(
        cloudClient: Cloud189Client(transport: transport),
        accountStore: try AccountScopedStore(rootDirectory: root),
        keychainBackend: InMemoryKeychainBackend(),
        upstreamFetcher: LocalFetcher(payload: payload, onOpen: onUpstreamOpen),
        upstreamSessionPool: UpstreamSessionPool(),
        userDefaults: defaults,
        enableLiveObservers: true
    )
    vm.setVolume(0)
    await vm.completeEmbeddedWebLogin(
        callbackURL: URL(string: "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=s3")!,
        cookies: []
    )
    return vm
}

@Suite("Slice 3: Apple Recovery State Machine, Network Wakeup & Interruption Obedience")
struct Slice3PlaybackRecoveryUITests {

    @MainActor
    @Test("Offline WAITING_FOR_NETWORK wakes on network regain; phone interruption (shouldResume=false) & headphone unplug never auto-resume")
    func verifyOfflineWakeupAndInterruptionObedience() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-ui-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let store = try AccountScopedStore(rootDirectory: root)
        let isolatedPool = UpstreamSessionPool()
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
        #expect(vm.isPlaybackPending)
        #expect(vm.timeline.currentTime == 42.5)
        // A remote Play while recovering must not cancel the recovery it asks for
        await vm.playIfPaused()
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
        vm.onlineBackoffEnabled = true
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
        let suiteName = root.appendingPathComponent("Preferences").path
        let defaults = try #require(UserDefaults(suiteName: suiteName))
        defer {
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
        }

        let wav = makeSilentWAV(pcmBytes: 8192)
        let vm = try await makeLoggedInLiveViewModel(root: root, defaults: defaults, payload: wav)
        defer { vm.shutdownForTermination() }
        let track = TrackSummary(id: "t-dlfirst-1", name: "dlfirst.wav", folderPath: "Music", sizeBytes: UInt64(wav.count))
        await vm.playTrack(track, modeOverride: .downloadFirst)

        let acctHash = Cloud189Protocol.accountBucketHash(for: "dlfirst@example.invalid")
        let stillHeld = await vm.streamServer?.hasActiveOrWarmSession(accountHash: acctHash, trackId: track.id) ?? false
        #expect(stillHeld == false, "DOWNLOAD_FIRST must release its shared MediaCacheSession after promotion")
        let verifyPaths = try await vm.accountStore.paths(for: "dlfirst@example.invalid")
        let verifyStore = try CacheStore(cacheDirectory: verifyPaths.cacheDir)
        let cachedURL = await verifyStore.existingCachedFile(trackId: track.id)
        #expect(cachedURL != nil)
    }

    @MainActor
    @Test("Playing the track being prefetched reuses its requests, and its MediaCacheSession closes once fully cached", .timeLimit(.minutes(1)))
    func verifyPrefetchHandoverAndRelease() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-prefetch-\(UUID().uuidString)")
        let suiteName = root.appendingPathComponent("Preferences").path
        let defaults = try #require(UserDefaults(suiteName: suiteName))
        defer {
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
        }
        let wav = makeSilentWAV(pcmBytes: 1_500_000)
        let bodyGate = AsyncTestGate(initiallyOpen: true)
        let openedRanges = MutableTestState<[String]>([])
        let vm = try await makeLoggedInLiveViewModel(root: root, defaults: defaults, payload: wav) { range in
            guard range != "bytes=0-0" else { return }
            openedRanges.withValue { $0.append(range) }
            await bodyGate.enterAndWaitIfClosed()
        }
        defer { vm.shutdownForTermination() }
        await vm.updatePlaybackMode(.streamCache)
        // Only the queue state matters here; without observers the trigger does not wait for a live player.
        vm.teardownPlayerAndRemoteCommands()
        let tracks = (1...3).map {
            TrackSummary(id: "t-prefetch-\($0)", name: "prefetch\($0).wav", folderPath: "Music", sizeBytes: UInt64(wav.count))
        }
        vm.shuffle = false
        // Otherwise the last track would go on to prefetch the first one, which has the same ranges.
        vm.loopMode = .off
        vm.tracks = tracks
        @MainActor func startPrefetch(after track: TrackSummary) {
            vm.activeTrack = track
            vm.currentTrackId = track.id
            vm.duration = 100
            vm.currentTime = 90
            vm.triggerPrefetchIfNeeded()
        }

        startPrefetch(after: tracks[0])
        let server = try #require(vm.streamServer)
        let acctHash = Cloud189Protocol.accountBucketHash(for: "dlfirst@example.invalid")
        let deadline = ContinuousClock.now + .seconds(10)
        var completed = false
        while ContinuousClock.now < deadline {
            completed = vm.cacheUsageBytes >= UInt64(wav.count)
            if completed, await !server.hasActiveOrWarmSession(accountHash: acctHash, trackId: tracks[1].id) { break }
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(completed)
        #expect(await server.hasActiveOrWarmSession(accountHash: acctHash, trackId: tracks[1].id) == false)

        await bodyGate.reset(open: false)
        openedRanges.withValue { $0.removeAll() }
        startPrefetch(after: tracks[1])
        await bodyGate.waitUntilEntered()
        let playing = Task { @MainActor in await vm.playTrackFromCloudFolder(tracks[2], folderAudioFiles: tracks) }
        while await server.registeredSourceCount == 0 { try await Task.sleep(for: .milliseconds(5)) }
        await bodyGate.open()
        await playing.value
        while vm.cacheUsageBytes < UInt64(wav.count) * 2, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        let ranges = openedRanges.withValue { $0 }
        #expect(Set(ranges).count == ranges.count, "a range was fetched twice: \(ranges)")
    }

    @MainActor
    @Test("A pause during loading keeps the track silent, and Previous during loading leaves the loading track", .timeLimit(.minutes(1)))
    func verifyPauseAndPreviousWhileLoading() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-loading-\(UUID().uuidString)")
        let suiteName = root.appendingPathComponent("Preferences").path
        let defaults = try #require(UserDefaults(suiteName: suiteName))
        defer {
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
        }
        let gate = AsyncTestGate()
        let transport = ConfigurableMockCloudTransport { request in
            if request.url?.query?.contains("fileId=t-gated") == true {
                await gate.enterAndWaitIfClosed()
            }
            return try await LocalTransport().send(request)
        }
        let wav = makeSilentWAV(pcmBytes: 882_000)
        let vm = try await makeLoggedInLiveViewModel(root: root, defaults: defaults, transport: transport, payload: wav)
        defer { vm.shutdownForTermination() }
        await vm.updatePlaybackMode(.streamCache)
        let first = TrackSummary(id: "t-first", name: "first.wav", folderPath: "Music", sizeBytes: UInt64(wav.count))
        let gated = TrackSummary(id: "t-gated", name: "gated.wav", folderPath: "Music", sizeBytes: UInt64(wav.count), durationSeconds: 10)
        vm.shuffle = false
        vm.tracks = [first, gated]

        await vm.playTrack(first)
        await vm.seekPlayback(to: 6)
        let loading = Task { @MainActor in await vm.playTrack(gated) }
        await gate.waitUntilEntered()
        #expect(vm.timeline.currentTime == 0)
        #expect(vm.timeline.duration == 10)
        #expect(vm.isPlaybackPending)
        vm.pauseIfPlaying()
        #expect(vm.isPlaybackPending == false)
        await gate.open()
        await loading.value
        #expect(vm.player.currentItem != nil)
        #expect(vm.player.rate == 0)
        #expect(vm.isPlaying == false)
        await vm.togglePlayback()
        #expect(vm.isPlaying == true)
        // The system pauses the player before the interruption notification arrives; the call must still resume
        vm.player.pause()
        #expect(vm.isPlaying == false)
        vm.handleAudioInterruptionBegan()
        await vm.handleAudioInterruptionEnded(shouldResume: true)
        #expect(vm.isPlaying == true)

        await vm.playTrack(first)
        await vm.seekPlayback(to: 6)
        let reloading = Task { @MainActor in await vm.playTrack(gated) }
        while vm.currentTrackId != gated.id { await Task.yield() }
        await vm.playAdjacent(direction: -1)
        await reloading.value
        #expect(vm.currentTrackId == first.id)

        // Repeat-one replays the loaded item instead of preparing the track again
        vm.loopMode = .one
        while vm.player.currentItem?.status != .readyToPlay { try await Task.sleep(for: .milliseconds(5)) }
        let loadedItem = vm.player.currentItem
        await vm.seekPlayback(to: 6)
        #expect(vm.timeline.displaySecond == 6)
        await vm.playAdjacent(direction: 1, autoAdvanceAtEnd: true)
        #expect(vm.player.currentItem === loadedItem)
        #expect(vm.timeline.displaySecond == 0)
        #expect(vm.isPlaying)

        // macOS 15 drops about half of the seeks issued right after another one
        for _ in 0..<5 {
            await vm.seekPlayback(to: 6)
            #expect(abs(vm.player.currentTime().seconds - 6) < 1)
            await vm.seekPlayback(to: 0)
            #expect(vm.player.currentTime().seconds < 1)
        }
    }

    @MainActor
    @Test("Once started, a track no longer counts as loading, shows the tags its prefetch read, and the media center never keeps showing the previous one", .timeLimit(.minutes(1)))
    func verifyStartedTrackState() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-started-\(UUID().uuidString)")
        let suiteName = root.appendingPathComponent("Preferences").path
        let defaults = try #require(UserDefaults(suiteName: suiteName))
        defer {
            defaults.removePersistentDomain(forName: suiteName)
            try? FileManager.default.removeItem(at: root)
        }
        let wav = makeSilentWAV(pcmBytes: 1_500_000)
        let vm = try await makeLoggedInLiveViewModel(root: root, defaults: defaults, payload: wav)
        defer { vm.shutdownForTermination() }
        await vm.updatePlaybackMode(.streamCache)
        let first = TrackSummary(id: "t-started-1", name: "started1.wav", folderPath: "Music", sizeBytes: UInt64(wav.count))

        await vm.playTrack(first)
        #expect(vm.canSkipPrevious == false)
        while vm.cacheUsageBytes < UInt64(wav.count) { try await Task.sleep(for: .milliseconds(5)) }

        // The cached file starts at once; an interruption while its tags are still being read must resume it.
        let streamedItem = vm.player.currentItem
        let replaying = Task { @MainActor in await vm.playTrack(first) }
        while !vm.isPlaying || vm.player.currentItem === streamedItem {
            try Task.checkCancellation()
            await Task.yield()
        }
        #expect(vm.loadingTrackId == nil)
        vm.handleAudioInterruptionBegan()
        #expect(vm.isPlaying == false)
        await vm.handleAudioInterruptionEnded(shouldResume: true)
        #expect(vm.isPlaying)
        await replaying.value

        // A prefetch reports the tags once, while the previous track still plays.
        let second = TrackSummary(id: "t-started-2", name: "started2.wav", folderPath: "Music", sizeBytes: UInt64(wav.count))
        let accountHash = Cloud189Protocol.accountBucketHash(for: "dlfirst@example.invalid")
        let tags = ParsedAudioMetadata(
            title: "Tagged", artist: "Artist", album: "Album", artworkData: Data([1]), durationSeconds: 17, qualityBadge: "WAV"
        )
        await vm.handleEarlyStreamMetadata(accountHash: accountHash, trackId: second.id, parsed: tags)
        #expect(vm.nowPlayingMetadata?.artworkData == nil)
        await vm.playTrack(second)
        #expect(vm.nowPlayingMetadata?.title == "Tagged")
        #expect(vm.nowPlayingMetadata?.artworkData == tags.artworkData)
        // Neither track is in the (empty) library, so the play history leads back.
        #expect(vm.canSkipPrevious)
        // Lyrics may lie beyond the prefix a stream parses; only the finished file has them for sure.
        await vm.handleEarlyStreamMetadata(accountHash: accountHash, trackId: second.id, parsed: tags)
        let lyricsText = Data([3]) + Data("eng".utf8) + Data([0]) + Data("[00:01.00]Late line".utf8)
        let lyricsFrame = Data("USLT".utf8) + Data([0, 0, 0, UInt8(lyricsText.count), 0, 0]) + lyricsText
        let finishedFile = root.appendingPathComponent("finished.mp3")
        try (Data("ID3".utf8) + Data([4, 0, 0, 0, 0, 0, UInt8(lyricsFrame.count)]) + lyricsFrame).write(to: finishedFile)
        await vm.handleWriteThroughCompleted(accountHash: accountHash, trackId: second.id, localFileURL: finishedFile)
        #expect(vm.lyricsDocument.lines.map(\.primaryText) == ["Late line"])

        // Sorting the library moves the current track away from its end, and the buttons have to notice.
        vm.shuffle = false
        vm.loopMode = .off
        vm.tracks = [first, second]
        let noticed = MutableTestState(false)
        withObservationTracking { #expect(vm.canSkipNext == false) } onChange: { noticed.withValue { $0 = true } }
        vm.setLibraryOrder(ids: [second.id, first.id])
        #expect(noticed.withValue { $0 })
        #expect(vm.canSkipNext)

        await vm.playTrack(TrackSummary(id: "t-started-ape", name: "Archive.ape", folderPath: "Music", sizeBytes: 1024))
        let published = MPNowPlayingInfoCenter.default().nowPlayingInfo
        #expect(published?[MPMediaItemPropertyTitle] as? String == "Archive")
        #expect(published?[MPNowPlayingInfoPropertyPlaybackRate] as? Double == 0)
    }

    @MainActor
    @Test("A reconnect restores the stored session, the newest folder scan wins, and logout aborts an external video download", .timeLimit(.minutes(1)))
    func verifyReconnectRestoreScanOrderAndVideoCancellation() async throws {
        struct PendingFetcher: UpstreamStreamFetcher {
            func openUpstream(url: URL, rangeHeader: String?) async throws -> OpenedUpstreamStream {
                try await Task.sleep(for: .seconds(3600))
                throw CancellationError()
            }
        }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-reconnect-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let isOffline = MutableTestState(true)
        let slowScan = AsyncTestGate()
        let transport = ConfigurableMockCloudTransport { request in
            if isOffline.withValue({ $0 }) { throw URLError(.notConnectedToInternet) }
            let url = request.url!
            if url.path.contains("refreshToken.do") {
                return CloudHTTPResponse(statusCode: 200, body: Data(#"{"accessToken":"at","refreshToken":"rt"}"#.utf8), finalURL: url)
            }
            if url.path.contains("listFiles.action") {
                let folder = url.query?.contains("folderId=slow") == true ? "slow" : "fast"
                if folder == "slow" { await slowScan.enterAndWaitIfClosed() }
                let b = #"{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"\#(folder)-1","name":"\#(folder).flac","size":1024}]}}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            return try await LocalTransport().send(request)
        }
        let vm = CloudTuneViewModel(
            cloudClient: Cloud189Client(transport: transport),
            accountStore: try AccountScopedStore(rootDirectory: root),
            keychainBackend: InMemoryKeychainBackend(
                PersistedRefreshCredential(refreshToken: "rt", accountName: "dlfirst@example.invalid")
            ),
            upstreamFetcher: PendingFetcher(),
            enableLiveObservers: false
        )
        defer { vm.shutdownForTermination() }

        vm.networkMonitor.simulatePathChangeForTest(isOnline: false, interfaceKey: "offline")
        await vm.bootstrap()
        #expect(vm.isAuthenticated == false)
        #expect(vm.canRetryStoredSessionRestore)
        isOffline.withValue { $0 = false }
        vm.networkMonitor.simulatePathChangeForTest(isOnline: true, interfaceKey: "wifi")
        while !vm.isAuthenticated || vm.cloudBrowser.payload == nil {
            try await Task.sleep(for: .milliseconds(5))
        }

        func pane(_ id: String) -> BrowserPaneState {
            BrowserPaneState(
                breadcrumbs: [.root, BreadcrumbItem(id: id, name: id)],
                payload: FolderBrowsePayload(
                    currentFolderId: id, currentFolderName: id, isRoot: false,
                    folders: [], audioFiles: [], videoFiles: [], otherFiles: []
                )
            )
        }
        let slowTask = Task { @MainActor in await vm.setFolderAsMusicLibrary(from: pane("slow")) }
        await slowScan.waitUntilEntered()
        await vm.setFolderAsMusicLibrary(from: pane("fast"))
        await slowScan.open()
        await slowTask.value
        #expect(vm.tracks.map(\.id) == ["fast-1"])

        let video = TrackSummary(id: "vid-big", name: "Big.mp4", folderPath: "Videos", sizeBytes: 600_000_000)
        let download = Task { @MainActor in await vm.downloadVideoAndPrepareLocalFile(video) }
        while await vm.transferEngine.snapshot().items.isEmpty {
            try await Task.sleep(for: .milliseconds(5))
        }
        await vm.logout()
        #expect(await download.value == nil)
    }

    @MainActor
    @Test("A reconnect during a failing restore retries it, and a finished restore closes the other logins", .timeLimit(.minutes(1)))
    func verifyRestoreRacingReconnectAndOtherLogins() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-restore-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let isOffline = MutableTestState(true)
        let gate = AsyncTestGate()
        let transport = ConfigurableMockCloudTransport { request in
            guard request.url!.path.contains("refreshToken.do") else { return try await LocalTransport().send(request) }
            let sentOffline = isOffline.withValue { $0 }
            await gate.enterAndWaitIfClosed()
            if sentOffline { throw URLError(.notConnectedToInternet) }
            return CloudHTTPResponse(
                statusCode: 200,
                body: Data(#"{"accessToken":"at","refreshToken":"rt"}"#.utf8),
                finalURL: request.url!
            )
        }
        func makeViewModel() throws -> CloudTuneViewModel {
            CloudTuneViewModel(
                cloudClient: Cloud189Client(transport: transport),
                accountStore: try AccountScopedStore(rootDirectory: root),
                keychainBackend: InMemoryKeychainBackend(
                    PersistedRefreshCredential(refreshToken: "rt", accountName: "dlfirst@example.invalid")
                ),
                enableLiveObservers: false
            )
        }

        let reconnecting = try makeViewModel()
        reconnecting.networkMonitor.simulatePathChangeForTest(isOnline: false, interfaceKey: "offline")
        let failing = Task { @MainActor in await reconnecting.bootstrap() }
        await gate.waitUntilEntered()
        isOffline.withValue { $0 = false }
        reconnecting.networkMonitor.simulatePathChangeForTest(isOnline: true, interfaceKey: "wifi")
        await gate.open()
        await failing.value
        #expect(reconnecting.isAuthenticated)

        await gate.reset(open: false)
        let impatient = try makeViewModel()
        let restoring = Task { @MainActor in await impatient.bootstrap() }
        await gate.waitUntilEntered()
        impatient.isShowingWebLoginSheet = true
        impatient.qrContent = "https://example.invalid/qr"
        await gate.open()
        await restoring.value
        #expect(impatient.isAuthenticated)
        #expect(impatient.isShowingWebLoginSheet == false)
        #expect(impatient.qrContent == nil)
    }
}
