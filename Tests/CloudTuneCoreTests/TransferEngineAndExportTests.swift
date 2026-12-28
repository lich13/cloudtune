import CloudTuneCore
import CoreGraphics
import CryptoKit
import Darwin
import Foundation
import ImageIO
import Testing
import UniformTypeIdentifiers
#if canImport(MediaPlayer)
import MediaPlayer
#endif


@Suite("CloudTuneCore TransferEngine, Semaphore & Export Safety Tests", .timeLimit(.minutes(3)))
struct TransferEngineAndExportTests {
    @Test("GlobalTransferSemaphore enforces <= 8 peak concurrent permits under 24 parallel tasks")
    func verifyGlobalConcurrencyCap() async throws {
        let semaphore = GlobalTransferSemaphore(maxPermits: 8)
        try await withThrowingTaskGroup(of: Void.self) { group in
            for _ in 0..<24 {
                group.addTask {
                    try await semaphore.acquire()
                    do {
                        try await Task.sleep(for: .milliseconds(15))
                        await semaphore.release()
                    } catch {
                        await semaphore.release()
                        throw error
                    }
                }
            }
            try await group.waitForAll()
        }
        let peak = await semaphore.peakObservedPermits
        let remaining = await semaphore.activePermits
        #expect(peak <= 8)
        #expect(peak >= 2)
        #expect(remaining == 0)
    }


    @Test("GlobalTransferSemaphore never leaks permits when queued waiters cancel or release is called extra times")
    func verifySemaphoreWaiterCancellationNoPermitLeak() async throws {
        let semaphore = GlobalTransferSemaphore(maxPermits: 8)
        for _ in 0..<8 {
            try await semaphore.acquire()
        }
        #expect(await semaphore.activePermits == 8)

        var waiterTasks: [Task<Void, Error>] = []
        for _ in 0..<16 {
            waiterTasks.append(Task {
                try await semaphore.acquire()
                await semaphore.release()
            })
        }
        let waiterQueueDeadline = ContinuousClock.now + .seconds(5)
        while await semaphore.queuedWaiterCount < 16 && ContinuousClock.now < waiterQueueDeadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        #expect(await semaphore.queuedWaiterCount == 16)
        for task in waiterTasks {
            task.cancel()
        }
        for task in waiterTasks {
            _ = await task.result
        }

        for _ in 0..<10 {
            await semaphore.release()
        }
        #expect(await semaphore.activePermits == 0)

        // All 8 permits must still be acquirable without deadlock
        for _ in 0..<8 {
            try await semaphore.acquire()
        }
        #expect(await semaphore.activePermits == 8)
        for _ in 0..<8 {
            await semaphore.release()
        }
        #expect(await semaphore.activePermits == 0)
    }

    @Test("TransferEngine restores cross-restart partial downloads, refreshes 403 URLs without double-releasing permits, and tracks stream speed")
    func verifyTransferEngineCrossRestartResumeAnd403Refresh() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-transfer-\(UUID().uuidString)")
        let exportDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-export-\(UUID().uuidString)")
        defer {
            try? FileManager.default.removeItem(at: root)
            try? FileManager.default.removeItem(at: exportDir)
        }
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)

        let store = try AccountScopedStore(rootDirectory: root)
        let accountId = "alice@example.invalid"
        let paths = try await store.paths(for: accountId)
        let payloadSize = 600_000
        let payload = Data((0..<payloadSize).map { UInt8(($0 * 7) & 0xFF) })

        // Pre-stage a 2-part paused manifest where bytes 0..<450_000 are already persisted in .part + sidecar
        let taskId = "download:resume-test-01"
        let safeKey = Cloud189Protocol.sanitizeFileName(taskId)
        let stagedFileURL = paths.stagingDir.appendingPathComponent("\(safeKey).part", isDirectory: false)
        let sidecarURL = paths.stagingDir.appendingPathComponent("\(safeKey).part.intervals.json", isDirectory: false)
        let initialIntervals = DisjointByteIntervals(intervals: [ByteInterval(start: 0, endExclusive: 450_000)])
        try payload.subdata(in: 0..<450_000).write(to: stagedFileURL)
        try JSONEncoder().encode(initialIntervals).write(to: sidecarURL)

        let savedManifest = StagedDownloadManifest(
            schemaVersion: StagedDownloadManifest.currentSchemaVersion,
            taskId: taskId,
            accountHash: Cloud189Protocol.accountBucketHash(for: accountId),
            trackId: "track-resumable",
            fileName: "ResumableConcert.flac",
            relativeExportSubpath: "ResumableConcert.flac",
            totalSize: UInt64(payloadSize),
            partCount: 2,
            state: "running",
            completedIntervals: initialIntervals
        )
        try JSONEncoder().encode([savedManifest]).write(to: paths.transfersURL)

        actor RefreshTracker {
            var resolverCalls = 0
            var returned403Once = false
            var observedRanges: [String] = []
            func nextURL() -> URL {
                resolverCalls += 1
                if resolverCalls == 1 {
                    return URL(string: "https://media.example.invalid/expired/track.flac")!
                }
                return URL(string: "https://media.example.invalid/fresh/track.flac")!
            }
            func recordRange(_ range: String?) {
                if let range { observedRanges.append(range) }
            }
            func shouldReturn403(for url: URL, range: String?) -> Bool {
                if range != "bytes=0-0", url.absoluteString.contains("expired"), !returned403Once {
                    returned403Once = true
                    return true
                }
                return false
            }
        }
        let tracker = RefreshTracker()
        let semaphore = GlobalTransferSemaphore(maxPermits: 8)
        let engine = TransferEngine(
            semaphore: semaphore,
            fetcher: MockUpstreamFetcher { url, rangeHeader in
                await tracker.recordRange(rangeHeader)
                if await tracker.shouldReturn403(for: url, range: rangeHeader) {
                    let empty = AsyncThrowingStream<Data, Error> { $0.finish() }
                    return (403, [:], empty)
                }
                if rangeHeader == "bytes=0-0" {
                    let s = AsyncThrowingStream<Data, Error> { $0.yield(payload.subdata(in: 0..<1)); $0.finish() }
                    return (206, ["content-range": "bytes 0-0/\(payloadSize)", "content-length": "1"], s)
                }
                let parsed = try #require(RangeHeaderValidator.parseRequestRange(rangeHeader))
                let start = Int(parsed.start)
                let end = Int(parsed.end ?? UInt64(payloadSize - 1))
                let slice = payload.subdata(in: start..<(end + 1))
                let s = AsyncThrowingStream<Data, Error> { $0.yield(slice); $0.finish() }
                return (
                    206,
                    ["content-range": "bytes \(start)-\(end)/\(payloadSize)", "content-length": "\(slice.count)"],
                    s
                )
            },
            urlResolver: { _ in
                await tracker.nextURL()
            }
        )

        await engine.restorePersistedDownloads(for: accountId, accountStore: store)
        let restoredSnap = await engine.snapshot()
        let restoredItem = try #require(restoredSnap.items.first { $0.id == taskId })
        #expect(restoredItem.state == "paused")
        #expect(restoredItem.canResume == true)
        #expect(restoredItem.transferredBytes == 450_000)

        await engine.resumeTransfer(id: taskId, explicitDirectoryURL: exportDir, accountStore: store)
        let resumeDeadline = ContinuousClock.now + .seconds(10)
        while ContinuousClock.now < resumeDeadline {
            let snap = await engine.snapshot()
            if snap.items.first(where: { $0.id == taskId })?.state == "completed" {
                break
            }
            try await Task.sleep(for: .milliseconds(20))
        }

        let finalSnap = await engine.snapshot()
        let finalItem = try #require(finalSnap.items.first { $0.id == taskId })
        #expect(finalItem.state == "completed")
        #expect(await semaphore.activePermits == 0)
        #expect(await semaphore.peakObservedPermits <= 8)

        let exportedData = try Data(contentsOf: exportDir.appendingPathComponent("ResumableConcert.flac"))
        #expect(exportedData == payload)
        #expect(await tracker.returned403Once == true)
        #expect(await tracker.resolverCalls == 2)
        let ranges = await tracker.observedRanges
        #expect(ranges.contains("bytes=450000-599999"))
        #expect(!ranges.contains("bytes=0-299999"))
    }

    @Test("Export target safety: rejects directory targets and preserves existing file when copy fails")
    func verifyExportTargetSafety() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-exp-safe-\(UUID().uuidString)")
        let exportDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-exp-out-\(UUID().uuidString)")
        defer {
            try? FileManager.default.removeItem(at: root)
            try? FileManager.default.removeItem(at: exportDir)
        }
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)
        let store = try AccountScopedStore(rootDirectory: root)
        let staged = root.appendingPathComponent("staged.flac")
        let newContent = Data("new-audio-payload".utf8)
        try newContent.write(to: staged)

        // 1) Directory collision MUST throw and NEVER delete the directory or its child files
        let dirCollision = exportDir.appendingPathComponent("Collision.flac", isDirectory: true)
        try FileManager.default.createDirectory(at: dirCollision, withIntermediateDirectories: true)
        let childInsideDir = dirCollision.appendingPathComponent("keep.txt")
        try Data("precious".utf8).write(to: childInsideDir)

        await #expect(throws: CloudTuneError.self) {
            _ = try await store.exportStagedParts(
                partURLs: [staged],
                relativeSubpath: "Collision.flac",
                explicitDirectoryURL: exportDir,
                for: "alice@example.invalid"
            )
        }
        #expect(FileManager.default.fileExists(atPath: childInsideDir.path))

        // 2) Copy failure (missing staged file) MUST preserve existing destination file intact
        let existingTarget = exportDir.appendingPathComponent("Existing.flac")
        let oldContent = Data("original-intact-file".utf8)
        try oldContent.write(to: existingTarget)
        let missingStaged = root.appendingPathComponent("nonexistent-source.flac")

        await #expect(throws: CloudTuneError.self) {
            _ = try await store.exportStagedParts(
                partURLs: [missingStaged],
                relativeSubpath: "Existing.flac",
                explicitDirectoryURL: exportDir,
                for: "alice@example.invalid"
            )
        }
        #expect(try Data(contentsOf: existingTarget) == oldContent)

        // 3) Valid staged replacement atomically updates target and leaves no temporary sibling files
        let replacedURL = try await store.exportStagedParts(
            partURLs: [staged],
            relativeSubpath: "Existing.flac",
            explicitDirectoryURL: exportDir,
            for: "alice@example.invalid"
        )
        #expect(try Data(contentsOf: replacedURL) == newContent)
        let children = try FileManager.default.contentsOfDirectory(atPath: exportDir.path)
        #expect(!children.contains { $0.contains(".tmp") })
        #expect(try Data(contentsOf: staged) == newContent)

        // A cached track keeps its private mode in the cache but not in the exported copy; a wrong size is refused
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: staged.path)
        let copiedURL = try await store.exportStagedParts(
            partURLs: [staged],
            expectedTotalBytes: UInt64(newContent.count),
            relativeSubpath: "Copied.flac",
            explicitDirectoryURL: exportDir,
            for: "alice@example.invalid"
        )
        #expect(try Data(contentsOf: copiedURL) == newContent)
        #expect(try FileManager.default.attributesOfItem(atPath: copiedURL.path)[.posixPermissions] as? Int == 0o644)
        #expect(try FileManager.default.attributesOfItem(atPath: staged.path)[.posixPermissions] as? Int == 0o600)
        await #expect(throws: CloudTuneError.self) {
            _ = try await store.exportStagedParts(
                partURLs: [staged],
                expectedTotalBytes: UInt64(newContent.count) + 1,
                relativeSubpath: "WrongSize.flac",
                explicitDirectoryURL: exportDir,
                for: "alice@example.invalid"
            )
        }
        #expect(!FileManager.default.fileExists(atPath: exportDir.appendingPathComponent("WrongSize.flac").path))

        // An explicitly chosen folder that cannot be bookmarked is reported instead of silently using the default one
        await #expect(throws: CloudTuneError.self) {
            _ = try await store.captureExportBookmarkData(
                explicitDirectoryURL: root.appendingPathComponent("missing-folder", isDirectory: true),
                for: "alice@example.invalid"
            )
        }

        // 4) Path traversal segments (".." / ".") are neutralized and NEVER escape exportDir
        #expect(Cloud189Protocol.sanitizeFileName("..") == "_")
        #expect(Cloud189Protocol.sanitizeFileName(".") == "_")
        let parentCanary = exportDir.deletingLastPathComponent().appendingPathComponent("cloudtune-outside-\(UUID().uuidString).flac")
        defer { try? FileManager.default.removeItem(at: parentCanary) }
        let safeExported = try await store.exportStagedParts(
            partURLs: [staged],
            relativeSubpath: "../../\(parentCanary.lastPathComponent)",
            explicitDirectoryURL: exportDir,
            for: "alice@example.invalid"
        )
        #expect(safeExported.standardizedFileURL.path.hasPrefix(exportDir.standardizedFileURL.path + "/"))
        #expect(!FileManager.default.fileExists(atPath: parentCanary.path))
    }


    @Test("Completed download status isolation across accounts, zero PII in transfers.json, and coalesced prefetch+playback")
    func verifyCompletedDownloadIsolationZeroPiiAndCoalescing() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-iso-\(UUID().uuidString)")
        let exportDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-iso-exp-\(UUID().uuidString)")
        defer {
            try? FileManager.default.removeItem(at: root)
            try? FileManager.default.removeItem(at: exportDir)
        }
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)
        let store = try AccountScopedStore(rootDirectory: root)
        let payload = Data((0..<4096).map { UInt8($0 & 0xFF) })
        let probeCalls = LockedBox(0)
        let bodyGate = CoreAsyncGate(initiallyOpen: true)

        let semaphore = GlobalTransferSemaphore(maxPermits: 8)
        let engine = TransferEngine(
            semaphore: semaphore,
            fetcher: MockUpstreamFetcher { _, rangeHeader in
                if rangeHeader == "bytes=0-0" {
                    probeCalls.withValue { $0 += 1 }
                    let s = AsyncThrowingStream<Data, Error> {
                        $0.yield(payload.subdata(in: 0..<1))
                        $0.finish()
                    }
                    return (206, ["content-range": "bytes 0-0/\(payload.count)", "content-length": "1"], s)
                }
                let s = AsyncThrowingStream<Data, Error> { cont in
                    let producer = Task {
                        await bodyGate.enterAndWaitIfClosed()
                        if Task.isCancelled {
                            cont.finish(throwing: CancellationError())
                            return
                        }
                        cont.yield(payload)
                        cont.finish()
                    }
                    cont.onTermination = { _ in producer.cancel() }
                }
                return (200, ["content-length": "\(payload.count)"], s)
            },
            urlResolver: { _ in URL(string: "https://media.example.invalid/song.flac")! }
        )

        // 1) Enqueue download for Alice, check transfers.json contains ZERO PII before completion
        let aliceId = "alice_private_13800138000@example.invalid"
        let track = TrackSummary(id: "t-coalesce", name: "SharedTrack.flac", folderPath: "Music", sizeBytes: UInt64(payload.count))
        let taskId = try await engine.enqueueExportDownload(
            accountId: aliceId,
            track: track,
            relativeExportSubpath: "SharedTrack.flac",
            parallelThreads: 2,
            explicitDirectoryURL: exportDir,
            accountStore: store
        )
        let alicePaths = try await store.paths(for: aliceId)
        if let rawTransfers = try? String(contentsOf: alicePaths.transfersURL, encoding: .utf8) {
            #expect(!rawTransfers.contains("alice_private"))
            #expect(!rawTransfers.contains("13800138000"))
        }

        let exportDeadline = ContinuousClock.now + .seconds(10)
        while ContinuousClock.now < exportDeadline {
            if await engine.snapshot().items.first(where: { $0.id == taskId })?.state == "completed" {
                break
            }
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(await engine.snapshot().items.first(where: { $0.id == taskId })?.state == "completed")

        // Purging Alice on logout MUST remove completed downloads too so Bob never sees them
        await engine.cancelAll(forAccountId: aliceId)
        #expect(await engine.snapshot().items.isEmpty)

        // 2) Concurrent prefetch + playback downloadTrackToCache coalesces onto a single upstream download
        probeCalls.withValue { $0 = 0 }
        let cacheStore = try CacheStore(cacheDirectory: alicePaths.cacheDir)
        await bodyGate.reset(open: false)
        let prefetchTask = Task {
            try await engine.downloadTrackToCache(
                track: track,
                cacheStore: cacheStore,
                parallelThreads: 4,
                cacheLimitBytes: 256 * 1024 * 1024,
                kind: "prefetch",
                accountHash: alicePaths.bucketHash
            )
        }
        await bodyGate.waitUntilEntered()
        let playbackTask = Task {
            try await engine.downloadTrackToCache(
                track: track,
                cacheStore: cacheStore,
                parallelThreads: 8,
                cacheLimitBytes: 256 * 1024 * 1024,
                kind: "playback",
                accountHash: alicePaths.bucketHash
            )
        }
        let coalesceDeadline = ContinuousClock.now + .seconds(5)
        while !(await engine.snapshot().items.contains { $0.kind == "playback" && $0.state == "running" })
            && ContinuousClock.now < coalesceDeadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        await bodyGate.open()
        let u1 = try await prefetchTask.value
        let u2 = try await playbackTask.value
        #expect(u1 == u2)
        #expect(try Data(contentsOf: u1) == payload)
        #expect(probeCalls.withValue { $0 } == 1)

        // 3) Cancelling prefetch right before starting playback MUST NOT delete new worker's .parts shards
        let raceTrack = TrackSummary(id: "t-cancel-race", name: "CancelRace.flac", folderPath: "Music", sizeBytes: UInt64(payload.count))
        await bodyGate.reset(open: false)
        let cancelledPrefetch = Task {
            try await engine.downloadTrackToCache(
                track: raceTrack,
                cacheStore: cacheStore,
                parallelThreads: 2,
                cacheLimitBytes: 256 * 1024 * 1024,
                kind: "prefetch",
                accountHash: alicePaths.bucketHash
            )
        }
        await bodyGate.waitUntilEntered()
        cancelledPrefetch.cancel()
        await bodyGate.open()
        let immediatePlaybackURL = try await engine.downloadTrackToCache(
            track: raceTrack,
            cacheStore: cacheStore,
            parallelThreads: 4,
            cacheLimitBytes: 256 * 1024 * 1024,
            kind: "playback",
            accountHash: alicePaths.bucketHash
        )
        _ = await cancelledPrefetch.result
        #expect(try Data(contentsOf: immediatePlaybackURL) == payload)
    }


    @Test("StagedDownloadManifest pins exportBookmarkData at enqueue time so changing default export folder only redirects subsequent tasks")
    func verifyPinnedExportBookmarkInStagedDownloadManifest() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-pin-root-\(UUID().uuidString)")
        let dirA = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-pin-dirA-\(UUID().uuidString)")
        let dirB = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-pin-dirB-\(UUID().uuidString)")
        defer {
            try? FileManager.default.removeItem(at: root)
            try? FileManager.default.removeItem(at: dirA)
            try? FileManager.default.removeItem(at: dirB)
        }
        try FileManager.default.createDirectory(at: dirA, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: dirB, withIntermediateDirectories: true)

        let store = try AccountScopedStore(rootDirectory: root)
        let accountId = "bookmark_pin@example.invalid"
        let payload1 = Data("track-one-audio-bytes".utf8)
        let payload2 = Data("track-two-audio-bytes".utf8)

        actor DownloadReleaseGate {
            private var isReleased = false
            private var waiters: [CheckedContinuation<Void, Never>] = []

            func waitIfNeeded() async {
                if isReleased { return }
                await withCheckedContinuation { cont in waiters.append(cont) }
            }

            func releaseAll() {
                isReleased = true
                let current = waiters
                waiters.removeAll()
                for cont in current {
                    cont.resume()
                }
            }
        }

        let gate = DownloadReleaseGate()
        let engine = TransferEngine(
            semaphore: GlobalTransferSemaphore(maxPermits: 4),
            fetcher: MockUpstreamFetcher { url, rangeHeader in
                let data = url.lastPathComponent == "one.flac" ? payload1 : payload2
                if rangeHeader == "bytes=0-0" {
                    return (
                        206,
                        ["content-range": "bytes 0-0/\(data.count)", "content-length": "1"],
                        AsyncThrowingStream { $0.yield(data.prefix(1)); $0.finish() }
                    )
                }
                await gate.waitIfNeeded()
                return (
                    200,
                    ["content-length": "\(data.count)"],
                    AsyncThrowingStream { $0.yield(data); $0.finish() }
                )
            },
            urlResolver: { trackId in
                URL(string: "https://media.example.invalid/\(trackId == "t-1" ? "one.flac" : "two.flac")")!
            }
        )

        // 1) Set default export directory to dirA and enqueue task 1 without explicitDirectoryURL
        _ = try await store.saveExportDirectoryBookmarkAndSettings(dirA, for: accountId)
        let task1 = try await engine.enqueueExportDownload(
            accountId: accountId,
            track: TrackSummary(id: "t-1", name: "Track1.flac", folderPath: "Music", sizeBytes: UInt64(payload1.count)),
            relativeExportSubpath: "Track1.flac",
            parallelThreads: 1,
            explicitDirectoryURL: nil,
            accountStore: store
        )

        let paths = try await store.paths(for: accountId)
        let persistedManifests = try JSONDecoder().decode([StagedDownloadManifest].self, from: Data(contentsOf: paths.transfersURL))
        #expect(persistedManifests.first(where: { $0.taskId == task1 })?.exportBookmarkData != nil)

        // 2) Switch default export directory to dirB while task 1 is still in-flight, then enqueue task 2
        _ = try await store.saveExportDirectoryBookmarkAndSettings(dirB, for: accountId)
        let task2 = try await engine.enqueueExportDownload(
            accountId: accountId,
            track: TrackSummary(id: "t-2", name: "Track2.flac", folderPath: "Music", sizeBytes: UInt64(payload2.count)),
            relativeExportSubpath: "Track2.flac",
            parallelThreads: 1,
            explicitDirectoryURL: nil,
            accountStore: store
        )

        await gate.releaseAll()
        let deadline = ContinuousClock.now + .seconds(5)
        while await engine.snapshot().hasActiveItems && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(25))
        }

        let snap = await engine.snapshot()
        #expect(snap.items.first(where: { $0.id == task1 })?.state == "completed")
        #expect(snap.items.first(where: { $0.id == task2 })?.state == "completed")

        #expect(try Data(contentsOf: dirA.appendingPathComponent("Track1.flac")) == payload1)
        #expect(!FileManager.default.fileExists(atPath: dirB.appendingPathComponent("Track1.flac").path))
        #expect(try Data(contentsOf: dirB.appendingPathComponent("Track2.flac")) == payload2)
        #expect(!FileManager.default.fileExists(atPath: dirA.appendingPathComponent("Track2.flac").path))
    }


    @Test("Slice 2: Premature 0-byte EOF retry cap, corrupt index.json rebuild & throttled flush, zero-merge single/multi-part export, resilient loadLibrary, .migrated-v2 marker, and 4-way scan")
    func verifySlice2TransferCacheStoreAndScanOptimizations() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s2-core-\(UUID().uuidString)")
        let exportDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s2-export-\(UUID().uuidString)")
        defer {
            try? FileManager.default.removeItem(at: root)
            try? FileManager.default.removeItem(at: exportDir)
        }
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)
        let store = try AccountScopedStore(rootDirectory: root)

        // (e2) Resilient per-item loadLibrary skips malformed elements and keeps valid tracks
        let accountId = "s2_user@example.invalid"
        let paths = try await store.paths(for: accountId)
        let mixedLibraryJSON = """
        [
          {"id":"ok-1","name":"First.flac","folderPath":"Disc1","sizeBytes":1024},
          "corrupt-string-element",
          null,
          {"id":99999,"name":"WrongIdType.flac","folderPath":"Disc1","sizeBytes":10},
          {"id":"","name":"","folderPath":"Empty"},
          {"id":"ok-1","name":"First again.flac","folderPath":"Disc1","sizeBytes":1024},
          {"id":"ok-2","name":"Second.wav","folderPath":"Disc2","sizeBytes":2048}
        ]
        """
        try Data(mixedLibraryJSON.utf8).write(to: paths.libraryURL, options: .atomic)
        let loadedTracks = try await store.loadLibrary(for: accountId)
        #expect(loadedTracks.map(\.name) == ["First.flac", "Second.wav"])
        try await store.saveLibrary(loadedTracks + loadedTracks, for: accountId)
        #expect(try await store.loadLibrary(for: accountId) == loadedTracks)

        // Re-downloadable media must not fill the user's backups; the account's own JSON files still belong there
        for (dir, excluded) in [(paths.cacheDir, true), (paths.stagingDir, true), (paths.accountDir, false)] {
            let freshURL = URL(fileURLWithPath: dir.path, isDirectory: true)
            #expect(try freshURL.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == excluded)
        }

        // (c) Corrupt index.json rebuilds valid <trackId>-<name> entries, deletes temp files, and throttles flush until 16 hits
        let cacheDir = root.appendingPathComponent("corrupt-cache-test", isDirectory: true)
        try FileManager.default.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        let validBytesA = Data(repeating: 0x41, count: 4096)
        let validBytesB = Data(repeating: 0x42, count: 2048)
        let mediaA = cacheDir.appendingPathComponent("987654321-01 - Aria.flac")
        let mediaB = cacheDir.appendingPathComponent("track-2-Sonata.flac")
        let orphanPart = cacheDir.appendingPathComponent("orphan.flac.part")
        let orphanTmp = cacheDir.appendingPathComponent("orphan.tmp")
        try validBytesA.write(to: mediaA)
        try validBytesB.write(to: mediaB)
        try Data("temp".utf8).write(to: orphanPart)
        try Data("temp2".utf8).write(to: orphanTmp)
        let indexURL = cacheDir.appendingPathComponent("index.json")
        try Data("{corrupt-json!!!".utf8).write(to: indexURL)

        let rebuiltCache = try CacheStore(cacheDirectory: cacheDir, indexURL: indexURL)
        #expect(await rebuiltCache.usageBytes() == UInt64(validBytesA.count + validBytesB.count))
        #expect(!FileManager.default.fileExists(atPath: orphanPart.path))
        #expect(!FileManager.default.fileExists(atPath: orphanTmp.path))
        let initialRepairedData = try Data(contentsOf: indexURL)
        let repairedDecoded = try JSONDecoder().decode([String: CacheEntry].self, from: initialRepairedData)
        #expect(repairedDecoded.count == 2)

        // Overwrite index.json with a sentinel marker in-place to observe throttled flush on 16th existingCachedFile call
        try Data("{}".utf8).write(to: indexURL)
        for _ in 0..<15 {
            #expect(await rebuiltCache.existingCachedFile(trackId: "987654321")?.lastPathComponent == "987654321-01 - Aria.flac")
        }
        #expect(try String(contentsOf: indexURL, encoding: .utf8) == "{}")
        #expect(await rebuiltCache.existingCachedFile(trackId: "track-2")?.lastPathComponent == "track-2-Sonata.flac")
        let flushedAfter16 = try JSONDecoder().decode([String: CacheEntry].self, from: Data(contentsOf: indexURL))
        #expect(flushedAfter16.count == 2)

        // (b) Premature 0-byte EOF hits retry cap instead of looping infinitely
        let eofAttempts = LockedBox(0)
        let eofEngine = TransferEngine(
            semaphore: GlobalTransferSemaphore(maxPermits: 4),
            fetcher: MockUpstreamFetcher { _, rangeHeader in
                if rangeHeader == "bytes=0-0" {
                    return (
                        206,
                        ["content-range": "bytes 0-0/4096", "content-length": "1"],
                        AsyncThrowingStream { $0.yield(Data([0x00])); $0.finish() }
                    )
                }
                eofAttempts.withValue { $0 += 1 }
                return (
                    206,
                    ["content-range": "bytes 0-4095/4096", "content-length": "4096"],
                    AsyncThrowingStream { $0.finish() }
                )
            },
            retryBaseDelayMs: 2,
            urlResolver: { _ in URL(string: "https://media.example.invalid/eof.flac")! }
        )
        let eofCache = try CacheStore(cacheDirectory: root.appendingPathComponent("eof-cache", isDirectory: true))
        await #expect(throws: Error.self) {
            _ = try await eofEngine.downloadTrackToCache(
                track: TrackSummary(id: "eof-1", name: "ShortEOF.flac", folderPath: "M", sizeBytes: 4096),
                cacheStore: eofCache,
                parallelThreads: 1,
                cacheLimitBytes: 16 * 1024 * 1024
            )
        }
        #expect(eofAttempts.withValue { $0 } == 5)

        // (d) Single-part & multi-part export write exact bytes without creating any .merged file, and orphan staging cleanup preserves manifests
        let singlePayload = Data((0..<120_000).map { UInt8(($0 * 3) & 0xFF) })
        let multiPayload = Data((0..<700_000).map { UInt8(($0 * 13) & 0xFF) })
        let sawMergedInStaging = LockedBox(false)
        let exportEngine = TransferEngine(
            semaphore: GlobalTransferSemaphore(maxPermits: 8),
            fetcher: MockUpstreamFetcher { url, rangeHeader in
                let data = url.lastPathComponent == "single.flac" ? singlePayload : multiPayload
                if let entries = try? FileManager.default.contentsOfDirectory(atPath: paths.stagingDir.path),
                   entries.contains(where: { $0.contains(".merged") }) {
                    sawMergedInStaging.withValue { $0 = true }
                }
                if rangeHeader == "bytes=0-0" {
                    return (
                        206,
                        ["content-range": "bytes 0-0/\(data.count)", "content-length": "1"],
                        AsyncThrowingStream { $0.yield(data.prefix(1)); $0.finish() }
                    )
                }
                if let rangeHeader, let parsed = RangeHeaderValidator.parseRequestRange(rangeHeader) {
                    let start = Int(parsed.start)
                    let end = Int(parsed.end ?? UInt64(data.count - 1))
                    let sub = data.subdata(in: start..<(end + 1))
                    return (
                        206,
                        ["content-range": "bytes \(start)-\(end)/\(data.count)", "content-length": "\(sub.count)"],
                        AsyncThrowingStream { $0.yield(sub); $0.finish() }
                    )
                }
                return (
                    200,
                    ["content-length": "\(data.count)"],
                    AsyncThrowingStream { $0.yield(data); $0.finish() }
                )
            },
            urlResolver: { tid in
                URL(string: "https://media.example.invalid/\(tid == "single" ? "single.flac" : "multi.flac")")!
            }
        )

        let batchIds = try await exportEngine.enqueueExportDownloads(
            accountId: accountId,
            items: [
                (TrackSummary(id: "single", name: "Single.flac", folderPath: "Album", sizeBytes: UInt64(singlePayload.count)), "Album/Single.flac"),
                (TrackSummary(id: "multi", name: "Multi.flac", folderPath: "Album", sizeBytes: UInt64(multiPayload.count)), "Album/Multi.flac")
            ],
            parallelThreads: 4,
            explicitDirectoryURL: exportDir,
            accountStore: store
        )
        #expect(batchIds.count == 2)
        let deadline = ContinuousClock.now + .seconds(5)
        while await exportEngine.snapshot().hasActiveItems && ContinuousClock.now < deadline {
            if let entries = try? FileManager.default.contentsOfDirectory(atPath: paths.stagingDir.path),
               entries.contains(where: { $0.contains(".merged") }) {
                sawMergedInStaging.withValue { $0 = true }
            }
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(sawMergedInStaging.withValue { $0 } == false)
        #expect(try Data(contentsOf: exportDir.appendingPathComponent("Album/Single.flac")) == singlePayload)
        #expect(try Data(contentsOf: exportDir.appendingPathComponent("Album/Multi.flac")) == multiPayload)
        #expect((try FileManager.default.contentsOfDirectory(atPath: paths.stagingDir.path)).isEmpty)

        // Orphan staging directory cleaned AFTER manifest restore while preserving active manifest .part + sidecar
        let keptTaskId = "download:keep-me"
        let keptSafe = Cloud189Protocol.sanitizeFileName(keptTaskId)
        let keptPartURL = paths.stagingDir.appendingPathComponent("\(keptSafe).part", isDirectory: false)
        let keptSidecarURL = paths.stagingDir.appendingPathComponent("\(keptSafe).part.intervals.json", isDirectory: false)
        let orphanPartsDir = paths.stagingDir.appendingPathComponent("download_orphan_stale.parts", isDirectory: true)
        try FileManager.default.createDirectory(at: orphanPartsDir, withIntermediateDirectories: true)
        try Data("partial".utf8).write(to: keptPartURL)
        try JSONEncoder().encode(DisjointByteIntervals(intervals: [ByteInterval(start: 0, endExclusive: 7)])).write(to: keptSidecarURL)
        try Data("orphan".utf8).write(to: orphanPartsDir.appendingPathComponent("00.part"))
        let keptManifest = StagedDownloadManifest(
            schemaVersion: StagedDownloadManifest.currentSchemaVersion,
            taskId: keptTaskId,
            accountHash: paths.bucketHash,
            trackId: "t-keep",
            fileName: "Keep.flac",
            relativeExportSubpath: "Keep.flac",
            totalSize: 1000,
            partCount: 1,
            state: "paused",
            completedIntervals: DisjointByteIntervals(intervals: [ByteInterval(start: 0, endExclusive: 7)])
        )
        try JSONEncoder().encode([keptManifest]).write(to: paths.transfersURL, options: .atomic)
        await exportEngine.restorePersistedDownloads(for: accountId, accountStore: store)
        #expect(FileManager.default.fileExists(atPath: keptPartURL.path))
        #expect(FileManager.default.fileExists(atPath: keptSidecarURL.path))
        #expect(!FileManager.default.fileExists(atPath: orphanPartsDir.path))

        // Bounded 4-way concurrent scanAllFiles with deterministic sorted output
        actor ConcurrencyTrackingTransport: CloudHTTPTransport {
            private var active = 0
            private(set) var peak = 0
            func send(_ request: URLRequest) async throws -> CloudHTTPResponse {
                let url = request.url!
                if url.path.contains("getSessionForPC.action") {
                    let b = #"{"res_code":0,"loginName":"scan@example.invalid","sessionKey":"sk","sessionSecret":"ss","refreshToken":"rt"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                }
                active += 1
                peak = max(peak, active)
                try await Task.sleep(for: .milliseconds(20))
                active -= 1
                let q = url.query ?? ""
                if q.contains("folderId=root") {
                    let folders = (0..<9).map { #"{"id":"sub\#($0 % 8)","name":"Disc\#(8 - $0 % 8)"}"# }.joined(separator: ",")
                    let b = #"{"res_code":0,"fileListAO":{"count":8,"folderList":[\#(folders)],"fileList":[]}}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                }
                if q.contains("folderId=paged") {
                    // The folder gained a file between the two requests, pushing p-999 onto page 2 as well
                    let ids = q.contains("pageNum=2") ? 999...1000 : 0...999
                    let files = ids.map { #"{"id":"p-\#($0)","name":"\#($0).flac","size":100}"# }.joined(separator: ",")
                    let b = #"{"res_code":0,"fileListAO":{"count":1001,"folderList":[],"fileList":[\#(files)]}}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
                }
                let subId = q.split(separator: "&").first { $0.hasPrefix("folderId=") }.map { String($0.dropFirst("folderId=".count)) } ?? "x"
                let b = #"{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"f-\#(subId)","name":"Track.flac","size":100}]}}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(b.utf8), finalURL: url)
            }
            func importCookies(_ cookies: [HTTPCookie]) async {}
            func clearCookies() async {}
        }
        let scanTransport = ConcurrencyTrackingTransport()
        let scanClient = Cloud189Client(transport: scanTransport)
        _ = try await scanClient.exchangeRedirectForSessionWithEpoch(redirectURL: "https://m.cloud.189.cn/cb?paras=1")
        let scanned = try await scanClient.scanAllFiles(folderId: "root", folderName: "BoxSet")
        let observedPeak = await scanTransport.peak
        #expect(observedPeak <= 4)
        #expect(observedPeak >= 2)
        #expect(scanned.count == 8)
        #expect(scanned.map(\.folderPath) == (1...8).map { "BoxSet/Disc\($0)" })
        let pagedNames = try await scanClient.listRemoteFolder(folderId: "paged").audioFiles.map(\.name)
        #expect(pagedNames.count == 1001)
        #expect(Set(pagedNames).count == 1001)
    }

    @Test("Slice 3: Off-MainActor NowPlayingCoordinator remote command handler invocation and live 4-part cross-restart byte-exact export resume")
    func verifyOffMainActorRemoteCommandsAndFourPartCrossRestartExportResume() async throws {
        // 1) Invoke NowPlayingCoordinator remote command handler targets directly on DispatchQueue.global()
        #if canImport(MediaPlayer) && DEBUG
        let recordedEvents = LockedBox<[String]>([])
        let coordinator = await MainActor.run {
            let c = NowPlayingCoordinator()
            c.registerRemoteCommands(RemoteCommandCallbacks(
                onPlay: { recordedEvents.withValue { $0.append("play") } },
                onPause: { recordedEvents.withValue { $0.append("pause") } },
                onTogglePlayPause: { recordedEvents.withValue { $0.append("toggle") } },
                onNextTrack: { recordedEvents.withValue { $0.append("next") } },
                onPreviousTrack: { recordedEvents.withValue { $0.append("prev") } },
                onSeekDelta: { delta in recordedEvents.withValue { $0.append("delta:\(Int(delta))") } },
                onSeekToPosition: { pos in recordedEvents.withValue { $0.append("pos:\(Int(pos))") } }
            ))
            return c
        }

        let globalInvocation: (ranOffMain: Bool, statuses: [Bool]) = await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                let offMain = !Thread.isMainThread
                let statuses = [
                    coordinator.invokeRemoteCommandForTesting(.play),
                    coordinator.invokeRemoteCommandForTesting(.pause),
                    coordinator.invokeRemoteCommandForTesting(.togglePlayPause),
                    coordinator.invokeRemoteCommandForTesting(.nextTrack),
                    coordinator.invokeRemoteCommandForTesting(.previousTrack),
                    coordinator.invokeRemoteCommandForTesting(.skipForward(15)),
                    coordinator.invokeRemoteCommandForTesting(.skipBackward(10)),
                    coordinator.invokeRemoteCommandForTesting(.changePlaybackPosition(42)),
                    coordinator.invokeRemoteCommandForTesting(.changePlaybackPosition(nil))
                ]
                continuation.resume(returning: (offMain, statuses))
            }
        }
        #expect(globalInvocation.ranOffMain == true)
        #expect(globalInvocation.statuses == [true, true, true, true, true, true, true, true, false])
        #expect(recordedEvents.withValue { $0 } == [
            "play", "pause", "toggle", "next", "prev", "delta:15", "delta:-10", "pos:42"
        ])

        await MainActor.run {
            coordinator.unregisterRemoteCommands()
        }
        let postUnregister = await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                continuation.resume(returning: coordinator.invokeRemoteCommandForTesting(.play))
            }
        }
        #expect(postUnregister == false)
        #endif

        // 2) Live 4-part export download interrupted mid-stream across process restart resumes strictly remaining byte spans
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-res-\(UUID().uuidString)")
        let exportDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-out-\(UUID().uuidString)")
        defer {
            try? FileManager.default.removeItem(at: root)
            try? FileManager.default.removeItem(at: exportDir)
        }
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)

        let store = try AccountScopedStore(rootDirectory: root)
        let accountId = "multipart_resume@example.invalid"
        _ = try await store.saveExportDirectoryBookmarkAndSettings(exportDir, for: accountId)

        let totalBytes = 1_200_000
        let sourcePayload = Data((0..<totalBytes).map { idx in
            UInt8(((idx &* 31) ^ (idx >> 7) ^ 0xA5) & 0xFF)
        })
        let expectedDigest = SHA256.hash(data: sourcePayload)

        // Run 1: Let part 00 complete (0..<300_000), part 01 stall after 120_000 bytes, part 02 stall at 0 bytes, part 03 stall after 90_000 bytes
        let stalledParts = LockedBox(0)
        let semaphore1 = GlobalTransferSemaphore(maxPermits: 8)
        let engine1 = TransferEngine(
            semaphore: semaphore1,
            fetcher: MockUpstreamFetcher { _, rangeHeader in
                if rangeHeader == "bytes=0-0" {
                    return (
                        206,
                        ["content-range": "bytes 0-0/\(totalBytes)", "content-length": "1"],
                        AsyncThrowingStream { $0.yield(sourcePayload.prefix(1)); $0.finish() }
                    )
                }
                let parsed = try #require(RangeHeaderValidator.parseRequestRange(rangeHeader))
                let start = Int(parsed.start)
                let end = Int(parsed.end ?? UInt64(totalBytes - 1))
                if start == 0 {
                    let fullPart0 = sourcePayload.subdata(in: start..<(end + 1))
                    return (
                        206,
                        ["content-range": "bytes \(start)-\(end)/\(totalBytes)", "content-length": "\(fullPart0.count)"],
                        AsyncThrowingStream { $0.yield(fullPart0); $0.finish() }
                    )
                }
                let partialCount: Int = switch start {
                case 300_000: 120_000
                case 600_000: 0
                default: 90_000
                }
                let slice = partialCount > 0 ? sourcePayload.subdata(in: start..<(start + partialCount)) : Data()
                let stream = AsyncThrowingStream<Data, Error> { cont in
                    let producer = Task {
                        if !slice.isEmpty {
                            cont.yield(slice)
                        }
                        stalledParts.withValue { $0 += 1 }
                        try? await Task.sleep(for: .seconds(15))
                        cont.finish(throwing: CancellationError())
                    }
                    cont.onTermination = { _ in producer.cancel() }
                }
                return (
                    206,
                    ["content-range": "bytes \(start)-\(end)/\(totalBytes)", "content-length": "\(end - start + 1)"],
                    stream
                )
            },
            urlResolver: { _ in URL(string: "https://media.example.invalid/live4part.flac")! }
        )

        let track = TrackSummary(
            id: "t-4part",
            name: "FourPartMaster.flac",
            folderPath: "Masters",
            sizeBytes: UInt64(totalBytes)
        )
        let taskId = try await engine1.enqueueExportDownload(
            accountId: accountId,
            track: track,
            relativeExportSubpath: "Masters/FourPartMaster.flac",
            parallelThreads: 4,
            explicitDirectoryURL: nil,
            accountStore: store
        )

        let acctPaths = try await store.paths(for: accountId)
        let safeKey = Cloud189Protocol.sanitizeFileName(taskId)
        let stagedFileURL = acctPaths.stagingDir.appendingPathComponent("\(safeKey).part", isDirectory: false)
        let sidecarURL = acctPaths.stagingDir.appendingPathComponent("\(safeKey).part.intervals.json", isDirectory: false)

        let stallDeadline = ContinuousClock.now + .seconds(10)
        var persistedCoveredBytes: UInt64 = 0
        while ContinuousClock.now < stallDeadline {
            let allStalled = stalledParts.withValue { $0 >= 3 }
            let hasManifest = FileManager.default.fileExists(atPath: acctPaths.transfersURL.path)
            let diskSize = ((try? FileManager.default.attributesOfItem(atPath: stagedFileURL.path))?[.size] as? NSNumber)?.uint64Value ?? 0
            let covered = (try? Data(contentsOf: sidecarURL))
                .flatMap { try? JSONDecoder().decode(DisjointByteIntervals.self, from: $0) }?
                .totalCoveredBytes ?? 0
            persistedCoveredBytes = covered
            if allStalled && hasManifest && diskSize >= 990_000 && covered == 510_000 {
                break
            }
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(persistedCoveredBytes == 510_000)
        engine1.cancelAllImmediate()
        let cancelUnwindDeadline = ContinuousClock.now + .seconds(10)
        while ContinuousClock.now < cancelUnwindDeadline {
            let activePermits = await semaphore1.activePermits
            let hasRunningExports = await engine1.hasRunningExportTasks
            if activePermits == 0 && !hasRunningExports {
                break
            }
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(await semaphore1.activePermits == 0)
        #expect(await engine1.hasRunningExportTasks == false)

        // Run 2: Fresh TransferEngine restores persisted manifest + partial .part files and resumes to byte-exact completion
        let run2Ranges = LockedBox<[String]>([])
        let engine2 = TransferEngine(
            semaphore: GlobalTransferSemaphore(maxPermits: 8),
            fetcher: MockUpstreamFetcher { _, rangeHeader in
                if let rangeHeader {
                    run2Ranges.withValue { $0.append(rangeHeader) }
                }
                if rangeHeader == "bytes=0-0" {
                    return (
                        206,
                        ["content-range": "bytes 0-0/\(totalBytes)", "content-length": "1"],
                        AsyncThrowingStream { $0.yield(sourcePayload.prefix(1)); $0.finish() }
                    )
                }
                let parsed = try #require(RangeHeaderValidator.parseRequestRange(rangeHeader))
                let start = Int(parsed.start)
                let end = Int(parsed.end ?? UInt64(totalBytes - 1))
                let sub = sourcePayload.subdata(in: start..<(end + 1))
                return (
                    206,
                    ["content-range": "bytes \(start)-\(end)/\(totalBytes)", "content-length": "\(sub.count)"],
                    AsyncThrowingStream { $0.yield(sub); $0.finish() }
                )
            },
            urlResolver: { _ in URL(string: "https://media.example.invalid/live4part-fresh.flac")! }
        )

        await engine2.restorePersistedDownloads(for: accountId, accountStore: store)
        let restored = try #require(await engine2.snapshot().items.first { $0.id == taskId })
        #expect(restored.state == "paused")
        #expect(restored.transferredBytes == 510_000)

        await engine2.resumeTransfer(id: taskId, explicitDirectoryURL: nil, accountStore: store)
        let resumeDeadline = ContinuousClock.now + .seconds(10)
        while await engine2.snapshot().hasActiveItems && ContinuousClock.now < resumeDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }

        let completed = try #require(await engine2.snapshot().items.first { $0.id == taskId })
        #expect(completed.state == "completed")
        let exportedFileURL = exportDir.appendingPathComponent("Masters/FourPartMaster.flac")
        let exportedData = try Data(contentsOf: exportedFileURL)
        #expect(exportedData.count == totalBytes)
        #expect(SHA256.hash(data: exportedData) == expectedDigest)
        #expect(exportedData == sourcePayload)

        let observedRun2Ranges = Set(run2Ranges.withValue { $0 })
        #expect(!observedRun2Ranges.contains("bytes=0-299999"))
        #expect(observedRun2Ranges.contains("bytes=420000-599999"))
        #expect(observedRun2Ranges.contains("bytes=600000-899999"))
        #expect(observedRun2Ranges.contains("bytes=990000-1199999"))
    }

    @Test("Codex review hardening: UInt64.max Content-Range guard, concurrent pooled streams, manifest write rollback, export cancellation & directory re-pick resume")
    func verifyReviewHardeningGuards() async throws {
        // 1) UInt64.max Content-Range overflow protection
        #expect(RangeHeaderValidator.parseContentRange("bytes 0-\(UInt64.max)/100") == nil)
        #expect(RangeHeaderValidator.parseContentRange("bytes 0-100/100") == nil)
        #expect(RangeHeaderValidator.parseContentRange("bytes \(UInt64.max)-\(UInt64.max)/\(UInt64.max)") == nil)

        // 2) Concurrent URLSessionUpstreamStreamFetcher reads of two distinct loopback streams
        let payloadA = Data((0..<65_536).map { UInt8(($0 &* 7) & 0xFF) })
        let payloadB = Data((0..<65_536).map { UInt8((($0 &* 13) ^ 0x5A) & 0xFF) })
        let serverA = try OneShotLoopbackServer { _ in
            var resp = Data("HTTP/1.1 200 OK\r\nContent-Length: \(payloadA.count)\r\n\r\n".utf8)
            resp.append(payloadA)
            return resp
        }
        let serverB = try OneShotLoopbackServer { _ in
            var resp = Data("HTTP/1.1 200 OK\r\nContent-Length: \(payloadB.count)\r\n\r\n".utf8)
            resp.append(payloadB)
            return resp
        }
        defer {
            serverA.close()
            serverB.close()
        }

        let urlA = URL(string: "http://127.0.0.1:\(serverA.port)/a.bin")!
        let urlB = URL(string: "http://127.0.0.1:\(serverB.port)/b.bin")!
        let fetcher = URLSessionUpstreamStreamFetcher(highWaterMarkBytes: 16 * 1024, lowWaterMarkBytes: 4 * 1024)
        async let readA: Data = {
            let opened = try await fetcher.openUpstream(url: urlA, rangeHeader: nil)
            var out = Data()
            for try await chunk in opened.chunks { out.append(chunk) }
            return out
        }()
        async let readB: Data = {
            let opened = try await fetcher.openUpstream(url: urlB, rangeHeader: nil)
            var out = Data()
            for try await chunk in opened.chunks { out.append(chunk) }
            return out
        }()
        let (gotA, gotB) = try await (readA, readB)
        #expect(gotA == payloadA)
        #expect(gotB == payloadB)

        // 3) enqueueExportDownloads rolls back memory state if transfers.json cannot be persisted
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-rev-\(UUID().uuidString)")
        let exportDir1 = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-exp1-\(UUID().uuidString)")
        let exportDir2 = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-exp2-\(UUID().uuidString)")
        defer {
            try? FileManager.default.removeItem(at: root)
            try? FileManager.default.removeItem(at: exportDir1)
            try? FileManager.default.removeItem(at: exportDir2)
        }
        try FileManager.default.createDirectory(at: exportDir1, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: exportDir2, withIntermediateDirectories: true)

        let store = try AccountScopedStore(rootDirectory: root)
        let badAccount = "unwritable_manifest@example.invalid"
        let badPaths = try await store.paths(for: badAccount)
        try FileManager.default.createDirectory(at: badPaths.transfersURL, withIntermediateDirectories: true)

        let engine = TransferEngine(
            semaphore: GlobalTransferSemaphore(maxPermits: 4),
            fetcher: MockUpstreamFetcher { _, _ in
                (200, ["content-length": "32"], AsyncThrowingStream { $0.yield(Data(repeating: 0x22, count: 32)); $0.finish() })
            },
            urlResolver: { _ in URL(string: "https://media.example.invalid/t.flac")! }
        )
        await #expect(throws: Error.self) {
            _ = try await engine.enqueueExportDownload(
                accountId: badAccount,
                track: TrackSummary(id: "t-fail", name: "Fail.flac", folderPath: "M", sizeBytes: 32),
                relativeExportSubpath: "Fail.flac",
                parallelThreads: 1,
                explicitDirectoryURL: exportDir1,
                accountStore: store
            )
        }
        #expect(await engine.snapshot().items.isEmpty)

        // 4) Pre-cancelled exportStagedParts never overwrites destination; deleted pinned folder recovers via explicitDirectoryURL on resumeTransfer
        let goodAccount = "repick_export@example.invalid"
        let preExisting = exportDir2.appendingPathComponent("Keep.flac")
        let preciousBytes = Data("precious-existing-content".utf8)
        try preciousBytes.write(to: preExisting)
        let dummyPart = root.appendingPathComponent("dummy.part")
        try Data(repeating: 0x7F, count: 512 * 1024).write(to: dummyPart)

        let cancelledTask = Task {
            try await store.exportStagedParts(
                partURLs: [dummyPart],
                expectedTotalBytes: 512 * 1024,
                relativeSubpath: "Keep.flac",
                explicitDirectoryURL: exportDir2,
                for: goodAccount
            )
        }
        cancelledTask.cancel()
        await #expect(throws: CancellationError.self) {
            _ = try await cancelledTask.value
        }
        #expect(try Data(contentsOf: preExisting) == preciousBytes)

        // Enqueue with exportDir1 bookmark, delete exportDir1 before export, then resume with exportDir2
        _ = try await store.saveExportDirectoryBookmarkAndSettings(exportDir1, for: goodAccount)
        try FileManager.default.removeItem(at: exportDir1)
        // Create a file at exportDir1's path so createDirectory fails deterministically during export
        try Data("blocker".utf8).write(to: exportDir1)

        let repickTaskId = try await engine.enqueueExportDownload(
            accountId: goodAccount,
            track: TrackSummary(id: "t-repick", name: "Recovered.flac", folderPath: "M", sizeBytes: 32),
            relativeExportSubpath: "Recovered.flac",
            parallelThreads: 1,
            explicitDirectoryURL: nil,
            accountStore: store
        )
        let failDeadline = ContinuousClock.now + .seconds(5)
        while await engine.snapshot().hasActiveItems && ContinuousClock.now < failDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let failedItem = try #require(await engine.snapshot().items.first { $0.id == repickTaskId })
        #expect(failedItem.state.hasPrefix("failed"))
        #expect(failedItem.canResume == true)

        // A folder whose access cannot be saved leaves the task paused; a restart would otherwise export to the old one.
        let missingDir = exportDir2.appendingPathComponent("missing", isDirectory: true)
        await engine.resumeTransfer(id: repickTaskId, explicitDirectoryURL: missingDir, accountStore: store)
        let refusedItem = try #require(await engine.snapshot().items.first { $0.id == repickTaskId })
        #expect(refusedItem.state.hasPrefix("failed") && refusedItem.state.contains("授权"))
        #expect(refusedItem.canResume)
        #expect(!FileManager.default.fileExists(atPath: missingDir.path))

        await engine.resumeTransfer(id: repickTaskId, explicitDirectoryURL: exportDir2, accountStore: store)
        let okDeadline = ContinuousClock.now + .seconds(5)
        while await engine.snapshot().hasActiveItems && ContinuousClock.now < okDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let recoveredItem = try #require(await engine.snapshot().items.first { $0.id == repickTaskId })
        #expect(recoveredItem.state == "completed")
        #expect(try Data(contentsOf: exportDir2.appendingPathComponent("Recovered.flac")) == Data(repeating: 0x22, count: 32))
    }


    @Test("Export completion flushes transfers.json before hasActiveItems becomes false (normal and cached fast-path)")
    func verifyExportCompletionFlushesManifestBeforeHasActiveItemsBecomesFalse() async throws {
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-export-flush-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)

        let store = try AccountScopedStore(rootDirectory: tempDir.appendingPathComponent("app-support", isDirectory: true))
        let accountId = "export-flush-acct"
        let paths = try await store.paths(for: accountId)
        let exportDir = tempDir.appendingPathComponent("exports", isDirectory: true)
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)

        let payloadA = Data(repeating: 0x31, count: 48 * 1024)
        let payloadB = Data(repeating: 0x32, count: 64 * 1024)
        let cachedFileURL = tempDir.appendingPathComponent("cached.flac")
        let cachedPayload = Data(repeating: 0x44, count: 32 * 1024)
        try cachedPayload.write(to: cachedFileURL)

        let engine = TransferEngine(
            semaphore: GlobalTransferSemaphore(maxPermits: 4),
            fetcher: MockUpstreamFetcher { url, rangeHeader in
                let data = url.lastPathComponent == "a.flac" ? payloadA : payloadB
                if rangeHeader == "bytes=0-0" {
                    return (
                        206,
                        ["content-range": "bytes 0-0/\(data.count)", "content-length": "1"],
                        AsyncThrowingStream { $0.yield(data.prefix(1)); $0.finish() }
                    )
                }
                if let rangeHeader, let parsed = RangeHeaderValidator.parseRequestRange(rangeHeader) {
                    let start = Int(parsed.start)
                    let end = Int(parsed.end ?? UInt64(data.count - 1))
                    let sub = data.subdata(in: start..<(end + 1))
                    return (
                        206,
                        ["content-range": "bytes \(start)-\(end)/\(data.count)", "content-length": "\(sub.count)"],
                        AsyncThrowingStream { $0.yield(sub); $0.finish() }
                    )
                }
                return (
                    200,
                    ["content-length": "\(data.count)"],
                    AsyncThrowingStream { $0.yield(data); $0.finish() }
                )
            },
            cachedFileResolver: { _, trackId in
                trackId == "cached-track" ? cachedFileURL : nil
            },
            urlResolver: { trackId in
                URL(string: "https://media.example.invalid/\(trackId == "a" ? "a.flac" : "b.flac")")!
            }
        )

        for round in 0..<10 {
            let roundDir = exportDir.appendingPathComponent("round-\(round)", isDirectory: true)
            try FileManager.default.createDirectory(at: roundDir, withIntermediateDirectories: true)
            let isCachedRound = (round % 2 == 1)
            let items: [(TrackSummary, String)] = isCachedRound
                ? [(TrackSummary(id: "cached-track", name: "Cached.flac", folderPath: "Album", sizeBytes: UInt64(cachedPayload.count)), "Cached.flac")]
                : [
                    (TrackSummary(id: "a", name: "A.flac", folderPath: "Album", sizeBytes: UInt64(payloadA.count)), "A.flac"),
                    (TrackSummary(id: "b", name: "B.flac", folderPath: "Album", sizeBytes: UInt64(payloadB.count)), "B.flac")
                ]

            _ = try await engine.enqueueExportDownloads(
                accountId: accountId,
                items: items,
                parallelThreads: 2,
                explicitDirectoryURL: roundDir,
                accountStore: store
            )
            let deadline = ContinuousClock.now + .seconds(5)
            while await engine.snapshot().hasActiveItems && ContinuousClock.now < deadline {
                await Task.yield()
            }
            #expect(await engine.snapshot().hasActiveItems == false)

            // Immediately upon hasActiveItems == false, transfers.json must ALREADY be flushed to []
            // so a subsequent write + restorePersistedDownloads cannot be overwritten by a late persistManifests.
            let persistedBeforeWrite = try JSONDecoder().decode([StagedDownloadManifest].self, from: Data(contentsOf: paths.transfersURL))
            #expect(persistedBeforeWrite.isEmpty, "round \(round): transfers.json must be empty as soon as hasActiveItems becomes false")

            let keptTaskId = "download:keep-\(round)"
            let keptSafe = Cloud189Protocol.sanitizeFileName(keptTaskId)
            let keptPartFile = paths.stagingDir.appendingPathComponent("\(keptSafe).part", isDirectory: false)
            let keptSidecarFile = paths.stagingDir.appendingPathComponent("\(keptSafe).part.intervals.json", isDirectory: false)
            try FileManager.default.createDirectory(at: paths.stagingDir, withIntermediateDirectories: true)
            let partialData = Data("partial-\(round)".utf8)
            try partialData.write(to: keptPartFile)
            try JSONEncoder().encode(
                DisjointByteIntervals(intervals: [ByteInterval(start: 0, endExclusive: UInt64(partialData.count))])
            ).write(to: keptSidecarFile)
            let keptManifest = StagedDownloadManifest(
                schemaVersion: StagedDownloadManifest.currentSchemaVersion,
                taskId: keptTaskId,
                accountHash: paths.bucketHash,
                trackId: "t-keep-\(round)",
                fileName: "Keep.flac",
                relativeExportSubpath: "Keep.flac",
                totalSize: 1000,
                partCount: 1,
                state: "paused",
                completedIntervals: DisjointByteIntervals(intervals: [ByteInterval(start: 0, endExclusive: UInt64(partialData.count))])
            )
            try JSONEncoder().encode([keptManifest]).write(to: paths.transfersURL, options: .atomic)
            await engine.restorePersistedDownloads(for: accountId, accountStore: store)
            #expect(
                FileManager.default.fileExists(atPath: keptPartFile.path),
                "round \(round): late persistManifests must not overwrite transfers.json and orphan keptPartFile"
            )
            await engine.deleteTransfer(id: keptTaskId, accountStore: store)
        }
    }

    @Test("Concurrent cancelAll during export completion never wipes persisted paused manifests")
    func verifyCancelAllDuringExportCompletionPreservesPausedManifests() async throws {
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-cancel-persist-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)

        let store = try AccountScopedStore(rootDirectory: tempDir.appendingPathComponent("app-support", isDirectory: true))
        let accountId = "cancel-persist-acct"
        let paths = try await store.paths(for: accountId)
        let exportDir = tempDir.appendingPathComponent("exports", isDirectory: true)
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)

        let cachedFileURL = tempDir.appendingPathComponent("cached.flac")
        let cachedPayload = Data(repeating: 0x55, count: 16 * 1024)
        try cachedPayload.write(to: cachedFileURL)

        let pausedManifest = StagedDownloadManifest(
            taskId: "download:paused-keep",
            accountHash: paths.bucketHash,
            trackId: "t-paused",
            fileName: "Paused.flac",
            relativeExportSubpath: "Paused.flac",
            totalSize: 1024,
            partCount: 1,
            state: "paused"
        )

        // Create a dummy staging marker for the export task right after enqueue; runExportWorkflow
        // deletes `<safeKey>.part` right AFTER passing `guard isActiveExportRun` and right BEFORE
        // suspending on `await persistManifests(...)`. Meanwhile, keep AccountScopedStore busy with
        // a heavy directory/export workload on a second account so `await accountStore.paths(for:)`
        // deterministically suspends the completion task!
        let busyBlob = Data(repeating: 0xAA, count: 4 * 1024 * 1024)
        let busySrcURL = tempDir.appendingPathComponent("busy-src.bin")
        try busyBlob.write(to: busySrcURL)
        let busyExportDir = tempDir.appendingPathComponent("busy-exports", isDirectory: true)
        try FileManager.default.createDirectory(at: busyExportDir, withIntermediateDirectories: true)

        let keepHammering = LockedBox(true)
        let hammerTasks = (0..<4).map { workerIdx in
            Task.detached {
                var iter = 0
                while keepHammering.withValue({ $0 }) {
                    _ = try? await store.exportStagedParts(
                        partURLs: [busySrcURL],
                        expectedTotalBytes: UInt64(busyBlob.count),
                        relativeSubpath: "busy-\(workerIdx)-\(iter % 2).bin",
                        explicitDirectoryURL: busyExportDir,
                        manifestBookmarkData: nil,
                        consumeSingleStagedFile: false,
                        for: "other-busy-acct"
                    )
                    iter += 1
                }
            }
        }
        defer {
            keepHammering.withValue { $0 = false }
            for t in hammerTasks { t.cancel() }
        }

        for round in 0..<10 {
            let roundDir = exportDir.appendingPathComponent("round-\(round)", isDirectory: true)
            try FileManager.default.createDirectory(at: roundDir, withIntermediateDirectories: true)
            try JSONEncoder().encode([pausedManifest]).write(to: paths.transfersURL, options: .atomic)

            let resolverGate = CoreAsyncGate()
            let gatingEngine = TransferEngine(
                semaphore: GlobalTransferSemaphore(maxPermits: 4),
                fetcher: MockUpstreamFetcher { _, _ in
                    (200, ["content-length": "0"], AsyncThrowingStream { $0.finish() })
                },
                cachedFileResolver: { _, _ in
                    await resolverGate.enterAndWaitIfClosed()
                    return cachedFileURL
                },
                urlResolver: { _ in URL(string: "https://media.example.invalid/unused.flac")! }
            )
            await gatingEngine.restorePersistedDownloads(for: accountId, accountStore: store)

            let exportedId = try await gatingEngine.enqueueExportDownload(
                accountId: accountId,
                track: TrackSummary(id: "cached-\(round)", name: "Cached.flac", folderPath: "Album", sizeBytes: UInt64(cachedPayload.count)),
                relativeExportSubpath: "Cached.flac",
                parallelThreads: 1,
                explicitDirectoryURL: roundDir,
                accountStore: store
            )
            let safeKey = Cloud189Protocol.sanitizeFileName(exportedId)
            let markerPartURL = paths.stagingDir.appendingPathComponent("\(safeKey).part")
            try Data("marker".utf8).write(to: markerPartURL)
            await resolverGate.open()

            // Spin until runExportWorkflow removes markerPartURL (meaning it passed isActiveExportRun
            // and reached manifest completion), then immediately fire logout cancelAll!
            let waitDeadline = ContinuousClock.now + .seconds(5)
            while FileManager.default.fileExists(atPath: markerPartURL.path) && ContinuousClock.now < waitDeadline {
                await Task.yield()
            }
            await gatingEngine.cancelAll(forAccountId: accountId)
            try await Task.sleep(for: .milliseconds(30))

            let persisted = try JSONDecoder().decode([StagedDownloadManifest].self, from: Data(contentsOf: paths.transfersURL))
            #expect(
                persisted.contains(where: { $0.taskId == pausedManifest.taskId }),
                "round \(round): logout cancelAll must never allow an in-flight persistManifests to wipe persisted paused manifests (got \(persisted.map(\.taskId)))"
            )
        }

        // Also verify pauseTransfer & deleteTransfer flush transfers.json BEFORE hasActiveItems becomes false under contention.
        for op in ["pause", "delete"] {
            try JSONEncoder().encode([StagedDownloadManifest]()).write(to: paths.transfersURL, options: .atomic)
            let holdGate = CoreAsyncGate()
            let opEngine = TransferEngine(
                semaphore: GlobalTransferSemaphore(maxPermits: 4),
                fetcher: MockUpstreamFetcher { _, _ in
                    await holdGate.enterAndWaitIfClosed()
                    return (200, ["content-length": "0"], AsyncThrowingStream { $0.finish() })
                },
                urlResolver: { _ in URL(string: "https://media.example.invalid/hold.flac")! }
            )
            let taskId = try await opEngine.enqueueExportDownload(
                accountId: accountId,
                track: TrackSummary(id: "op-\(op)", name: "Hold.flac", folderPath: "Album", sizeBytes: 4096),
                relativeExportSubpath: "Hold.flac",
                parallelThreads: 1,
                explicitDirectoryURL: exportDir,
                accountStore: store
            )
            await holdGate.waitUntilEntered()
            let opTask = Task {
                if op == "pause" {
                    await opEngine.pauseTransfer(id: taskId, accountStore: store)
                } else {
                    await opEngine.deleteTransfer(id: taskId, accountStore: store)
                }
            }
            let opDeadline = ContinuousClock.now + .seconds(5)
            while await opEngine.snapshot().hasActiveItems && ContinuousClock.now < opDeadline {
                await Task.yield()
            }
            #expect(await opEngine.snapshot().hasActiveItems == false)
            let persistedOnInactive = try? JSONDecoder().decode([StagedDownloadManifest].self, from: Data(contentsOf: paths.transfersURL))
            await holdGate.open()
            await opTask.value
            await opEngine.cancelAll(forAccountId: accountId)
            if op == "pause" {
                #expect(persistedOnInactive?.first(where: { $0.taskId == taskId })?.state == "paused")
            } else {
                #expect(persistedOnInactive?.isEmpty == true)
            }
        }

        keepHammering.withValue { $0 = false }
        for t in hammerTasks {
            await t.value
        }
    }

    private static func rangeResponse(_ data: Data, _ rangeHeader: String?) throws -> (Int, [String: String], AsyncThrowingStream<Data, Error>) {
        let parsed = try #require(RangeHeaderValidator.parseRequestRange(rangeHeader))
        let start = Int(parsed.start)
        let end = Int(parsed.end ?? UInt64(data.count - 1))
        let sub = data.subdata(in: start..<(end + 1))
        return (
            206,
            ["content-range": "bytes \(start)-\(end)/\(data.count)", "content-length": "\(sub.count)"],
            AsyncThrowingStream { $0.yield(sub); $0.finish() }
        )
    }

    private static func waitUntilIdle(_ engine: TransferEngine) async throws {
        let deadline = ContinuousClock.now + .seconds(10)
        while await engine.snapshot().hasActiveItems && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
    }

    @Test("Export completes when another worker finishes a range one worker gave up on, and a failed export folder resumes without re-downloading")
    func verifyExportSurvivesWorkerExhaustionAndExportFailureKeepsBytes() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-worker-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let blockedDir = root.appendingPathComponent("blocked")
        let exportDir = root.appendingPathComponent("exports", isDirectory: true)
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)
        try Data("not a folder".utf8).write(to: blockedDir)
        let store = try AccountScopedStore(rootDirectory: root.appendingPathComponent("store", isDirectory: true))

        let payload = makePeriodicData(count: 1_048_576, mul: 7)
        let secondHalfFailures = LockedBox(0)
        let offline = LockedBox(false)
        let engine = TransferEngine(
            semaphore: GlobalTransferSemaphore(maxPermits: 4),
            fetcher: MockUpstreamFetcher { _, rangeHeader in
                if rangeHeader == "bytes=524288-1048575", secondHalfFailures.withValue({ $0 += 1; return $0 <= 5 }) {
                    throw CloudTuneError.httpStatus(500, "flaky range")
                }
                if rangeHeader == "bytes=0-524287" {
                    let deadline = ContinuousClock.now + .seconds(5)
                    while secondHalfFailures.withValue({ $0 }) < 5 && ContinuousClock.now < deadline {
                        try await Task.sleep(for: .milliseconds(5))
                    }
                    try await Task.sleep(for: .milliseconds(150))
                }
                return try Self.rangeResponse(payload, rangeHeader)
            },
            retryBaseDelayMs: 1,
            urlResolver: { _ in
                if offline.withValue({ $0 }) { throw URLError(.notConnectedToInternet) }
                return URL(string: "https://media.example.invalid/flaky.flac")!
            }
        )

        let taskId = try await engine.enqueueExportDownload(
            accountId: "worker@example.invalid",
            track: TrackSummary(id: "t-flaky", name: "Flaky.flac", folderPath: "M", sizeBytes: UInt64(payload.count)),
            relativeExportSubpath: "sub/Flaky.flac",
            parallelThreads: 2,
            explicitDirectoryURL: blockedDir,
            accountStore: store
        )
        try await Self.waitUntilIdle(engine)
        #expect(secondHalfFailures.withValue { $0 } == 6)
        let failed = try #require(await engine.snapshot().items.first { $0.id == taskId })
        #expect(failed.state.hasPrefix("failed"))
        #expect(failed.canResume)

        // Every byte arrived before the export folder was rejected, so picking another one works even without a network.
        offline.withValue { $0 = true }
        await engine.resumeTransfer(id: taskId, explicitDirectoryURL: exportDir, accountStore: store)
        try await Self.waitUntilIdle(engine)
        #expect(await engine.snapshot().items.first { $0.id == taskId }?.state == "completed")
        let exported = exportDir.appendingPathComponent("sub/Flaky.flac")
        #expect(try Data(contentsOf: exported) == payload)
        let mode = try FileManager.default.attributesOfItem(atPath: exported.path)[.posixPermissions] as? NSNumber
        #expect(mode?.intValue == 0o644)
    }

    @Test("A drained stream pushes its zero speed inside the throttle window without clearing a concurrent export's speed")
    func verifyDrainedStreamSpeedResetsImmediately() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-speed-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let store = try AccountScopedStore(rootDirectory: root.appendingPathComponent("store", isDirectory: true))
        let hold = CoreAsyncGate()
        let chunk = Data(repeating: 0x5A, count: 300_000)
        let pushes = LockedBox<[TransferSnapshotPayload]>([])
        let engine = TransferEngine(
            semaphore: GlobalTransferSemaphore(maxPermits: 4),
            fetcher: MockUpstreamFetcher { _, rangeHeader in
                if rangeHeader == "bytes=0-0" {
                    return (200, [:], AsyncThrowingStream { $0.finish() })
                }
                return (200, [:], AsyncThrowingStream { cont in
                    let producer = Task {
                        for _ in 0..<2 {
                            try? await Task.sleep(for: .milliseconds(220))
                            cont.yield(chunk)
                        }
                        await hold.enterAndWaitIfClosed()
                        cont.finish()
                    }
                    cont.onTermination = { _ in producer.cancel() }
                })
            },
            onActivityChange: { snapshot, _ in pushes.withValue { $0.append(snapshot) } },
            urlResolver: { _ in URL(string: "https://media.example.invalid/speed.flac")! }
        )
        func push(speed: UInt64) async {
            await engine.updateExternalTransferStatus(
                id: "stream:t1",
                accountHash: "hashA",
                status: TransferStatus(id: "stream:t1", label: "01.flac", kind: "stream", state: "streaming", bytesPerSecond: speed, transferredBytes: 4096)
            )
        }

        await push(speed: 2_000_000)
        #expect(pushes.withValue { $0.last }?.totalSpeedBytesPerSecond == 2_000_000)
        await push(speed: 0)
        #expect(pushes.withValue { $0.last }?.totalSpeedBytesPerSecond == 0)

        _ = try await engine.enqueueExportDownload(
            accountId: "speed@example.invalid",
            track: TrackSummary(id: "t-speed", name: "Speed.flac", folderPath: "M", sizeBytes: 900_000),
            relativeExportSubpath: "Speed.flac",
            parallelThreads: 1,
            explicitDirectoryURL: root,
            accountStore: store
        )
        await hold.waitUntilEntered()
        await push(speed: 2_000_000)
        await push(speed: 0)
        let latest = try #require(pushes.withValue { $0.last })
        let exportSpeed = try #require(latest.items.first { $0.kind == "download" }).bytesPerSecond
        #expect(exportSpeed > 0)
        #expect(latest.totalSpeedBytesPerSecond == exportSpeed)
        await engine.cancelAll(forAccountId: "speed@example.invalid")
        await hold.open()
    }

    @Test("Going offline parks running exports without permits or failures, keeps the queue waiting, and resumes from the staged bytes")
    func verifyOfflineExportsWaitAndResume() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-offline-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let exportDir = root.appendingPathComponent("exports", isDirectory: true)
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)
        let store = try AccountScopedStore(rootDirectory: root.appendingPathComponent("store", isDirectory: true))
        let payload = makePeriodicData(count: 600_000, mul: 11)
        let offline = LockedBox(false)
        let droppedBodies = LockedBox(0)
        let ranges = LockedBox<[String]>([])
        let onlineGate = CoreAsyncGate()
        let semaphore = GlobalTransferSemaphore(maxPermits: 8)
        let engine = TransferEngine(
            semaphore: semaphore,
            fetcher: MockUpstreamFetcher { _, rangeHeader in
                if offline.withValue({ $0 }) { throw URLError(.notConnectedToInternet) }
                if rangeHeader == "bytes=0-599999", droppedBodies.withValue({ $0 += 1; return $0 <= 3 }) {
                    return (206, ["content-range": "bytes 0-599999/600000"], AsyncThrowingStream { cont in
                        cont.yield(payload.prefix(300_000))
                        // The link drops only once all three running exports hold half of their file.
                        Task {
                            while droppedBodies.withValue({ $0 }) < 3 { try? await Task.sleep(for: .milliseconds(5)) }
                            offline.withValue { $0 = true }
                            cont.finish(throwing: URLError(.networkConnectionLost))
                        }
                    })
                }
                if let rangeHeader, rangeHeader != "bytes=0-0" { ranges.withValue { $0.append(rangeHeader) } }
                return try Self.rangeResponse(payload, rangeHeader)
            },
            retryBaseDelayMs: 1,
            waitUntilOnline: {
                if offline.withValue({ $0 }) { await onlineGate.enterAndWaitIfClosed() }
            },
            urlResolver: { trackId in
                if offline.withValue({ $0 }) { throw URLError(.notConnectedToInternet) }
                return URL(string: "https://media.example.invalid/\(trackId).flac")!
            }
        )
        func states() async -> [String: Int] {
            Dictionary(grouping: await engine.snapshot().items, by: \.state).mapValues(\.count)
        }

        _ = try await engine.enqueueExportDownloads(
            accountId: "offline@example.invalid",
            items: (0..<5).map { (TrackSummary(id: "t\($0)", name: "\($0).flac", folderPath: "M", sizeBytes: 600_000), "\($0).flac") },
            parallelThreads: 1,
            explicitDirectoryURL: exportDir,
            accountStore: store
        )
        #expect(await states() == ["running": 3, "queued": 2])

        let deadline = ContinuousClock.now + .seconds(5)
        while await states() != ["waiting_network": 3, "queued": 2] && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(await states() == ["waiting_network": 3, "queued": 2])
        #expect(await engine.snapshot().hasActiveItems)
        #expect(await engine.snapshot().totalSpeedBytesPerSecond == 0)
        #expect(await semaphore.activePermits == 0)

        offline.withValue { $0 = false }
        await onlineGate.open()
        try await Self.waitUntilIdle(engine)
        #expect(await states() == ["completed": 5])
        #expect(ranges.withValue { $0.filter { $0 == "bytes=300000-599999" }.count } == 3)
        for index in 0..<5 {
            #expect(try Data(contentsOf: exportDir.appendingPathComponent("\(index).flac")) == payload)
        }

        // Starting while already offline waits in the resolve step instead of failing.
        offline.withValue { $0 = true }
        await onlineGate.reset()
        _ = try await engine.enqueueExportDownload(
            accountId: "offline@example.invalid",
            track: TrackSummary(id: "late", name: "late.flac", folderPath: "M", sizeBytes: 600_000),
            relativeExportSubpath: "late.flac",
            parallelThreads: 2,
            explicitDirectoryURL: exportDir,
            accountStore: store
        )
        await onlineGate.waitUntilEntered()
        let lateDeadline = ContinuousClock.now + .seconds(5)
        while await states()["waiting_network"] != 1 && ContinuousClock.now < lateDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(await states() == ["completed": 5, "waiting_network": 1])
        offline.withValue { $0 = false }
        await onlineGate.open()
        try await Self.waitUntilIdle(engine)
        #expect(await states() == ["completed": 6])
    }

    private static func export(
        _ name: String,
        listedSize: Int,
        with engine: TransferEngine,
        to exportDir: URL,
        store: AccountScopedStore
    ) async throws -> String {
        let taskId = try await engine.enqueueExportDownload(
            accountId: "export@example.invalid",
            track: TrackSummary(id: name, name: name, folderPath: "M", sizeBytes: UInt64(listedSize)),
            relativeExportSubpath: name,
            parallelThreads: 1,
            explicitDirectoryURL: exportDir,
            accountStore: store
        )
        try await waitUntilIdle(engine)
        return taskId
    }

    @Test("Exports from a server that ignores ranges take its real length, and a retry leaves no tail of the previous attempt")
    func verifyWholeFileExportsFollowTheServer() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-whole-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let exportDir = root.appendingPathComponent("exports", isDirectory: true)
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)
        let store = try AccountScopedStore(rootDirectory: root.appendingPathComponent("store", isDirectory: true))

        let payload = makePeriodicData(count: 1_000_000, mul: 7)
        for listedSize in [800_000, 1_200_000] {
            for headers in [["content-length": "1000000"], ["content-length": "1000000", "accept-ranges": "bytes"]] {
                let engine = TransferEngine(
                    semaphore: GlobalTransferSemaphore(maxPermits: 4),
                    fetcher: MockUpstreamFetcher { _, _ in (200, headers, AsyncThrowingStream { $0.yield(payload); $0.finish() }) },
                    retryBaseDelayMs: 1,
                    urlResolver: { _ in URL(string: "https://media.example.invalid/whole.flac")! }
                )
                let name = "\(listedSize)-\(headers.count).flac"
                let taskId = try await Self.export(name, listedSize: listedSize, with: engine, to: exportDir, store: store)
                let item = try #require(await engine.snapshot().items.first { $0.id == taskId })
                #expect(item.state == "completed")
                #expect(item.totalBytes == 1_000_000)
                #expect(try Data(contentsOf: exportDir.appendingPathComponent(name)) == payload)
            }
        }

        // The file shrinks while the first attempt is cut off, and the server never says how long it is.
        let shorter = makePeriodicData(count: 300_000, mul: 13)
        let bodies = LockedBox(0)
        let engine = TransferEngine(
            semaphore: GlobalTransferSemaphore(maxPermits: 4),
            fetcher: MockUpstreamFetcher { _, rangeHeader in
                guard rangeHeader == nil else { return (200, [:], AsyncThrowingStream { $0.finish() }) }
                if bodies.withValue({ $0 += 1; return $0 == 1 }) {
                    return (200, [:], AsyncThrowingStream { $0.yield(payload); $0.finish(throwing: URLError(.networkConnectionLost)) })
                }
                return (200, [:], AsyncThrowingStream { $0.yield(shorter); $0.finish() })
            },
            retryBaseDelayMs: 1,
            urlResolver: { _ in URL(string: "https://media.example.invalid/shrunk.flac")! }
        )
        _ = try await Self.export("shrunk.flac", listedSize: 0, with: engine, to: exportDir, store: store)
        #expect(bodies.withValue { $0 } == 2)
        #expect(try Data(contentsOf: exportDir.appendingPathComponent("shrunk.flac")) == shorter)
    }

    @Test("Exports never join two versions of a file: a new version starts over, an unchanged one keeps the staged bytes")
    func verifyExportsNeverSpliceTwoVersions() async throws {
        struct Version: Sendable {
            var data: Data
            var etag: String?
        }
        let old = makePeriodicData(count: 600_000, mul: 7)
        let sameLength = makePeriodicData(count: 600_000, mul: 13)
        let longer = makePeriodicData(count: 700_000, mul: 13)
        let cases: [(name: String, before: Version, after: Version, keepsBytes: Bool)] = [
            ("etag", Version(data: old, etag: "\"v1\""), Version(data: sameLength, etag: "\"v2\""), false),
            ("length", Version(data: old), Version(data: longer), false),
            ("weak", Version(data: old, etag: "W/\"v1\""), Version(data: old, etag: "W/\"v1\""), true)
        ]
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-version-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let exportDir = root.appendingPathComponent("exports", isDirectory: true)
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)

        for (name, before, after, keepsBytes) in cases {
            for restartsApp in [false, true] {
                let store = try AccountScopedStore(rootDirectory: root.appendingPathComponent("\(name)-\(restartsApp)", isDirectory: true))
                let server = LockedBox(before)
                let cutOff = LockedBox(false)
                let refusing = LockedBox(false)
                let ranges = LockedBox<[String]>([])
                let makeEngine = {
                    TransferEngine(
                        semaphore: GlobalTransferSemaphore(maxPermits: 4),
                        fetcher: MockUpstreamFetcher { _, rangeHeader in
                            if refusing.withValue({ $0 }) { throw CloudTuneError.httpStatus(500, "down") }
                            let version = server.withValue { $0 }
                            var (status, headers, chunks) = try Self.rangeResponse(version.data, rangeHeader)
                            headers["etag"] = version.etag
                            guard let rangeHeader, rangeHeader != "bytes=0-0" else { return (status, headers, chunks) }
                            ranges.withValue { $0.append(rangeHeader) }
                            // The first body breaks off halfway, and the file is replaced before the next request.
                            if cutOff.withValue({ let first = !$0; $0 = true; return first }) {
                                chunks = AsyncThrowingStream { cont in
                                    cont.yield(version.data.prefix(300_000))
                                    server.withValue { $0 = after }
                                    refusing.withValue { $0 = restartsApp }
                                    cont.finish(throwing: URLError(.networkConnectionLost))
                                }
                            }
                            return (status, headers, chunks)
                        },
                        retryBaseDelayMs: 1,
                        urlResolver: { _ in URL(string: "https://media.example.invalid/replaced.flac")! }
                    )
                }
                var engine = makeEngine()
                let fileName = "\(name)-\(restartsApp).flac"
                let taskId = try await Self.export(fileName, listedSize: 600_000, with: engine, to: exportDir, store: store)
                if restartsApp {
                    #expect(await engine.snapshot().items.first { $0.id == taskId }?.state.hasPrefix("failed") == true)
                    refusing.withValue { $0 = false }
                    engine = makeEngine()
                    await engine.restorePersistedDownloads(for: "export@example.invalid", accountStore: store)
                    await engine.resumeTransfer(id: taskId, accountStore: store)
                    try await Self.waitUntilIdle(engine)
                }
                #expect(await engine.snapshot().items.first { $0.id == taskId }?.state == "completed", "\(fileName)")
                #expect(try Data(contentsOf: exportDir.appendingPathComponent(fileName)) == after.data, "\(fileName)")
                #expect(ranges.withValue { $0.filter { $0.hasPrefix("bytes=0-") }.count } == (keepsBytes ? 1 : 2), "\(fileName)")
            }
        }
    }

    @Test("Quitting while the finished file is being exported keeps every downloaded byte for the next launch")
    func verifyQuittingDuringExportKeepsTheDownload() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-quit-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let exportDir = root.appendingPathComponent("exports", isDirectory: true)
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)
        let storeRoot = root.appendingPathComponent("store", isDirectory: true)
        let store = try AccountScopedStore(rootDirectory: storeRoot)
        let accountId = "quit@example.invalid"
        let payload = makePeriodicData(count: 600_000, mul: 7)
        let engine = TransferEngine(
            semaphore: GlobalTransferSemaphore(maxPermits: 4),
            fetcher: MockUpstreamFetcher { _, rangeHeader in try Self.rangeResponse(payload, rangeHeader) },
            urlResolver: { _ in URL(string: "https://media.example.invalid/quit.flac")! }
        )

        // Another app holding the target keeps the export waiting after the last byte has been downloaded.
        let release = DispatchSemaphore(value: 0)
        defer { release.signal() }
        await withCheckedContinuation { held in
            DispatchQueue.global().async {
                NSFileCoordinator().coordinate(writingItemAt: exportDir.appendingPathComponent("Quit.flac"), options: .forReplacing, error: nil) { _ in
                    held.resume()
                    _ = release.wait(timeout: .now() + 10)
                }
            }
        }
        let taskId = try await engine.enqueueExportDownload(
            accountId: accountId,
            track: TrackSummary(id: "quit", name: "Quit.flac", folderPath: "M", sizeBytes: UInt64(payload.count)),
            relativeExportSubpath: "Quit.flac",
            parallelThreads: 2,
            explicitDirectoryURL: exportDir,
            accountStore: store
        )
        let sidecarURL = try await store.paths(for: accountId).stagingDir
            .appendingPathComponent("\(Cloud189Protocol.sanitizeFileName(taskId)).part.intervals.json")
        let deadline = ContinuousClock.now + .seconds(5)
        while ContinuousClock.now < deadline {
            if let data = try? Data(contentsOf: sidecarURL),
               try JSONDecoder().decode(DisjointByteIntervals.self, from: data).isComplete(totalSize: UInt64(payload.count)) { break }
            try await Task.sleep(for: .milliseconds(10))
        }

        // What is on disk now is what the next launch would find.
        let restartedRoot = root.appendingPathComponent("restarted", isDirectory: true)
        try FileManager.default.copyItem(at: storeRoot, to: restartedRoot)
        let restartedStore = try AccountScopedStore(rootDirectory: restartedRoot)
        let restarted = TransferEngine(
            semaphore: GlobalTransferSemaphore(maxPermits: 4),
            fetcher: MockUpstreamFetcher { _, _ in throw URLError(.notConnectedToInternet) },
            retryBaseDelayMs: 1,
            urlResolver: { _ in throw URLError(.notConnectedToInternet) }
        )
        await restarted.restorePersistedDownloads(for: accountId, accountStore: restartedStore)
        let otherDir = root.appendingPathComponent("other", isDirectory: true)
        try FileManager.default.createDirectory(at: otherDir, withIntermediateDirectories: true)
        await restarted.resumeTransfer(id: taskId, explicitDirectoryURL: otherDir, accountStore: restartedStore)
        try await Self.waitUntilIdle(restarted)
        #expect(await restarted.snapshot().items.first { $0.id == taskId }?.state == "completed")
        #expect(try Data(contentsOf: otherDir.appendingPathComponent("Quit.flac")) == payload)

        release.signal()
        try await Self.waitUntilIdle(engine)
        #expect(try Data(contentsOf: exportDir.appendingPathComponent("Quit.flac")) == payload)
    }

    @Test("waitUntilOnline returns at once while online, resumes on reconnect and stops waiting when cancelled")
    func verifyWaitUntilOnline() async throws {
        let monitor = NetworkPathMonitor()
        try await monitor.waitUntilOnline()

        monitor.simulatePathChangeForTest(isOnline: false, interfaceKey: "offline")
        let resumed = Task { try await monitor.waitUntilOnline() }
        let cancelled = Task { try await monitor.waitUntilOnline() }
        try await Task.sleep(for: .milliseconds(30))
        cancelled.cancel()
        await #expect(throws: CancellationError.self) { try await cancelled.value }
        monitor.simulatePathChangeForTest(isOnline: true, interfaceKey: "wifi")
        try await resumed.value
    }
}
