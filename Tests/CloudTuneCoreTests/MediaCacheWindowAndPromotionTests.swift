import Darwin
import Foundation
import Testing
@testable import CloudTuneCore

private extension CacheStore {
    func occupy(isOccupied: LockedBox<Bool>, until release: DispatchSemaphore) {
        isOccupied.withValue { $0 = true }
        release.wait()
    }
}

@available(macOS 15, *)
private final class DedicatedThreadExecutor: TaskExecutor {
    private let queue = DispatchQueue(label: "cloudtune.tests.dedicated-thread")

    func enqueue(_ job: consuming ExecutorJob) {
        let job = UnownedJob(job)
        queue.async { [self] in job.runSynchronously(on: asUnownedTaskExecutor()) }
    }
}

@Suite("MediaCacheSession sliding window, seek backfill & promotion lifecycle", .timeLimit(.minutes(1)))
struct MediaCacheWindowAndPromotionTests {

    /// Range-capable in-memory origin that records the Range header of every request it serves.
    private struct RecordingOrigin: Sendable {
        let asset: Data
        var isOpen: LockedBox<Bool>?
        let ranges = LockedBox<[String]>([])

        var fetcher: MockUpstreamFetcher {
            MockUpstreamFetcher { _, rangeHeader in
                ranges.withValue { $0.append(rangeHeader ?? "") }
                while let isOpen, !isOpen.withValue({ $0 }) {
                    try await Task.sleep(for: .milliseconds(1))
                }
                let total = UInt64(asset.count)
                let parsed = rangeHeader.flatMap { RangeHeaderValidator.parseRequestRange($0) }
                let span = parsed?.resolve(totalLength: total) ?? (start: 0, end: total - 1)
                return (
                    206,
                    ["content-range": "bytes \(span.start)-\(span.end)/\(total)", "etag": "\"v1\""],
                    AsyncThrowingStream { cont in
                        cont.yield(asset.subdata(in: Int(span.start)..<(Int(span.end) + 1)))
                        cont.finish()
                    }
                )
            }
        }
    }

    private struct Harness {
        let root: URL
        let store: CacheStore

        init() throws {
            root = FileManager.default.temporaryDirectory
                .appendingPathComponent("cloudtune-window-\(UUID().uuidString)", isDirectory: true)
            store = try CacheStore(cacheDirectory: root)
        }

        func registration(
            trackId: String,
            fileName: String,
            size: Int,
            threads: Int = 6,
            limitBytes: UInt64 = 512 * 1024 * 1024
        ) async -> StreamSourceRegistration {
            StreamSourceRegistration(
                accountHash: "acctWindow",
                trackId: trackId,
                remoteURL: URL(string: "https://cdn.example.invalid/\(fileName)")!,
                cacheDestinationURL: await store.cacheFileURL(trackId: trackId, originalFileName: fileName),
                expectedSize: UInt64(size),
                fileName: fileName,
                cacheLimitBytes: limitBytes,
                cacheThreads: threads
            )
        }

        /// Blocks the store actor, so a finished download is parked right before its commit until the result is signalled.
        func occupyStore() async throws -> DispatchSemaphore {
            let release = DispatchSemaphore(value: 0)
            let isOccupied = LockedBox(false)
            guard #available(macOS 15, *) else { throw CloudTuneError.storageError("needs a task executor") }
            // Blocking a thread of the shared pool would starve the other tests on a machine with few cores.
            Task(executorPreference: DedicatedThreadExecutor()) { [store] in
                await store.occupy(isOccupied: isOccupied, until: release)
            }
            while !isOccupied.withValue({ $0 }) {
                try await Task.sleep(for: .milliseconds(1))
            }
            return release
        }

        func makeSession(
            trackId: String,
            fileName: String,
            size: Int,
            threads: Int = 6,
            limitBytes: UInt64 = 512 * 1024 * 1024,
            fetcher: MockUpstreamFetcher,
            onStatusUpdate: (@Sendable (String, String, TransferStatus?) async -> Void)? = nil
        ) async throws -> MediaCacheSession {
            try await MediaCacheSession(
                registration: await registration(
                    trackId: trackId, fileName: fileName, size: size, threads: threads, limitBytes: limitBytes
                ),
                cacheStore: store,
                semaphore: GlobalTransferSemaphore(maxPermits: 36),
                fetcher: fetcher,
                urlRefresher: nil,
                onEdgeURLResolved: nil,
                onStatusUpdate: onStatusUpdate,
                onWriteThroughCompleted: nil,
                onEarlyMetadata: nil
            )
        }

        func cleanUp() {
            try? FileManager.default.removeItem(at: root)
        }
    }

    private func readThrough(
        _ session: MediaCacheSession,
        from start: UInt64,
        to end: UInt64,
        settlingDownloadsBetweenReads: Bool = false,
        pauseBetweenReads: Duration = .zero
    ) async throws -> Data {
        var out = Data(capacity: Int(end - start))
        var cursor = start
        while cursor < end {
            let chunk = try await session.readThroughSession(at: cursor, maxLength: 65_536, windowCapEnd: end)
            if chunk.isEmpty { break }
            out.append(chunk)
            cursor += UInt64(chunk.count)
            if pauseBetweenReads > .zero {
                try await Task.sleep(for: pauseBetweenReads)
            }
            while settlingDownloadsBetweenReads && session.hasInFlightTransferWork {
                try await Task.sleep(for: .microseconds(200))
            }
        }
        return out
    }

    private func waitForCachedFile(_ harness: Harness, trackId: String) async throws -> URL {
        let deadline = ContinuousClock.now + .seconds(5)
        while ContinuousClock.now < deadline {
            if let file = await harness.store.peekCachedFile(trackId: trackId) { return file }
            try await Task.sleep(for: .milliseconds(5))
        }
        return try #require(await harness.store.peekCachedFile(trackId: trackId))
    }

    @Test("Sequential playback of a 60 MiB track costs about one upstream request per MiB")
    func sequentialReadKeepsUpstreamRequestCountBounded() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let mib = 60
        let origin = RecordingOrigin(asset: makePeriodicData(count: mib * 1_048_576, mul: 17, add: 5))
        let session = try await harness.makeSession(
            trackId: "seq60", fileName: "seq60.flac", size: origin.asset.count, fetcher: origin.fetcher
        )
        session.attachReader(initialOffset: 0)
        // Playback is slower than the network, so the window is already full whenever the reader advances.
        let played = try await readThrough(
            session, from: 0, to: UInt64(origin.asset.count), settlingDownloadsBetweenReads: true
        )
        session.detachReader()
        await session.revokeAndCancelAll().value

        #expect(played == origin.asset)
        // An unaligned window end used to cost one 64 KiB request per 64 KiB read (~600 here).
        let requests = origin.ranges.withValue { $0.count }
        #expect(requests <= mib * 3 / 2, "60 MiB took \(requests) upstream requests")
    }

    @Test("A player that drops its connection and opens the next one does not make the window download twice", arguments: [
        ("gap1.flac", 6 * 1_048_576, 512 * 1_048_576),
        ("gap1.mp4", 24 * 1_048_576, 16 * 1_048_576), // larger than the cache limit: kept in the evicting block pool
    ])
    func reconnectingReaderKeepsWindowSlicesInFlight(fileName: String, size: Int, limitBytes: Int) async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let asset = makePeriodicData(count: size, mul: 61, add: 7)
        let readEnd = 6 * 1_048_576
        let origin = RecordingOrigin(asset: asset)
        let lookaheadIsOpen = LockedBox(false)
        let session = try await harness.makeSession(
            trackId: "gap1", fileName: fileName, size: size, threads: 4, limitBytes: UInt64(limitBytes),
            fetcher: MockUpstreamFetcher { url, rangeHeader in
                let start = rangeHeader.flatMap { RangeHeaderValidator.parseRequestRange($0) }?.start ?? 0
                let response = try await origin.fetcher.handler(url, rangeHeader)
                while start >= 1_048_576, !lookaheadIsOpen.withValue({ $0 }) {
                    try await Task.sleep(for: .milliseconds(1))
                }
                return response
            }
        )
        session.attachReader(initialOffset: 0)
        _ = try await readThrough(session, from: 0, to: 65_536)
        let deadline = ContinuousClock.now + .seconds(5)
        while origin.ranges.withValue({ $0.count }) < 4 && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(1))
        }
        session.detachReader()
        try await Task.sleep(for: .milliseconds(20))
        session.attachReader(initialOffset: 65_536)
        lookaheadIsOpen.withValue { $0 = true }
        #expect(try await readThrough(session, from: 0, to: UInt64(readEnd)) == asset.prefix(readEnd))
        session.detachReader()
        await session.revokeAndCancelAll().value

        let ranges = origin.ranges.withValue { $0 }
        #expect(Set(ranges).count == ranges.count, "fetched twice: \(ranges)")
    }

    @Test("Seeking back in a large film gives up the blocks of the old position, not those its second connection still reads")
    func interleavedReadersAfterSeekDoNotEvictEachOther() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let mib: UInt64 = 1_048_576
        let origin = RecordingOrigin(asset: makePeriodicData(count: 80 * Int(mib), mul: 67, add: 9))
        let session = try await harness.makeSession(
            trackId: "pool1", fileName: "pool1.mp4", size: origin.asset.count, limitBytes: 96 * mib, fetcher: origin.fetcher
        )
        session.attachReader(initialOffset: 48 * mib)
        _ = try await readThrough(session, from: 48 * mib, to: 49 * mib, settlingDownloadsBetweenReads: true)
        origin.ranges.withValue { $0.removeAll() }
        for step in UInt64(0)..<8 {
            for start in [6 * mib, 12 * mib] {
                let from = start + step * 131_072
                let chunk = try await readThrough(session, from: from, to: from + 131_072, settlingDownloadsBetweenReads: true)
                #expect(chunk == origin.asset.subdata(in: Int(from)..<Int(from + 131_072)))
            }
        }
        let refetched = Dictionary(grouping: origin.ranges.withValue { $0 }, by: { $0 }).filter { $0.value.count > 1 }.keys
        #expect(refetched.isEmpty, "fetched twice: \(refetched.sorted())")
        session.detachReader()
        await session.revokeAndCancelAll().value
    }

    @Test("Single-connection M4A prefetch still loads the head after the seek-table tail")
    func singleThreadPrefetchLoadsHeadAfterTailWarmup() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let origin = RecordingOrigin(asset: makePeriodicData(count: 3 * 1_048_576, mul: 13, add: 3))
        let session = try await harness.makeSession(
            trackId: "tail1", fileName: "tail1.m4a", size: origin.asset.count, threads: 1, fetcher: origin.fetcher
        )
        #expect(await session.runNextTrackPrefetch())
        #expect(session.hasCachedSpan(start: 0, endExclusive: UInt64(origin.asset.count)))
        await session.revokeAndCancelAll().value
    }

    @Test("Audio played from the middle is backfilled and promoted to a complete cache entry")
    func seekHoleIsBackfilledAndPromoted() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let origin = RecordingOrigin(asset: makePeriodicData(count: 20 * 1_048_576 + 777, mul: 23, add: 7))
        let total = UInt64(origin.asset.count)
        let session = try await harness.makeSession(
            trackId: "seek1", fileName: "seek1.flac", size: origin.asset.count, fetcher: origin.fetcher
        )
        let start: UInt64 = 12 * 1_048_576 + 4096
        session.attachReader(initialOffset: start)
        let tail = try await readThrough(session, from: start, to: total)
        #expect(tail == origin.asset.suffix(from: Int(start)))

        let cached = try await waitForCachedFile(harness, trackId: "seek1")
        #expect(try Data(contentsOf: cached) == origin.asset)
        session.detachReader()
        await session.revokeAndCancelAll().value
    }

    @Test("A complete payload left over from an earlier launch is promoted when its session is reopened")
    func completePersistedSessionIsPromotedOnReopen() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let asset = makePeriodicData(count: 1_572_864, mul: 31, add: 9)
        let dir = await harness.store.sessionDirectoryURL(for: "left1")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try asset.write(to: dir.appendingPathComponent("payload.part"))
        let sidecar = MediaCacheSessionMetadata(
            trackId: "left1", fileName: "left1.flac", totalSize: UInt64(asset.count), supportsRange: true,
            validator: nil, lastAccessedMs: 1, countsTowardQuota: true, isOversizedBlockPool: false,
            intervals: DisjointByteIntervals(intervals: [ByteInterval(start: 0, endExclusive: UInt64(asset.count))])
        )
        try JSONEncoder().encode(sidecar).write(to: dir.appendingPathComponent("session.json"))

        let origin = RecordingOrigin(asset: asset)
        let session = try await harness.makeSession(
            trackId: "left1", fileName: "left1.flac", size: asset.count, fetcher: origin.fetcher
        )
        let cached = try await waitForCachedFile(harness, trackId: "left1")
        #expect(try Data(contentsOf: cached) == asset)
        #expect(origin.ranges.withValue { $0.isEmpty })
        await session.revokeAndCancelAll().value
    }

    @Test("Reconnecting keeps the downloaded bytes and the refreshed link even if the library's size is outdated")
    func reconnectKeepsBytesAndRefreshedLink() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let origin = RecordingOrigin(asset: makePeriodicData(count: 3 * 1_048_576, mul: 61, add: 3))
        let expiredLinkHits = LockedBox(0)
        let freshURL = URL(string: "https://cdn.example.invalid/fresh.flac")!
        let server = try StreamProxyServer(
            semaphore: GlobalTransferSemaphore(),
            fetcher: MockUpstreamFetcher { url, rangeHeader in
                guard url == freshURL else {
                    expiredLinkHits.withValue { $0 += 1 }
                    return (403, [:], AsyncThrowingStream { $0.finish() })
                }
                return try await origin.fetcher.handler(url, rangeHeader)
            },
            urlRefresher: { _, _ in freshURL }
        )
        let registration = await harness.registration(trackId: "rec1", fileName: "rec1.flac", size: 2 * 1_048_576)
        let session = try await server.obtainOrCreateSession(for: registration, cacheStore: harness.store)
        session.attachReader(initialOffset: 0)
        _ = try await readThrough(session, from: 0, to: 65_536)
        session.detachReader()
        let expiredLinkHitsBefore = expiredLinkHits.withValue { $0 }

        let reconnected = try await server.obtainOrCreateSession(for: registration, cacheStore: harness.store)
        #expect(reconnected === session)
        #expect(reconnected.hasCachedSpan(start: 0, endExclusive: 65_536))
        #expect(reconnected.knownTotalSize == UInt64(origin.asset.count))
        reconnected.attachReader(initialOffset: 2_500_000)
        let tail = try await readThrough(reconnected, from: 2_500_000, to: UInt64(origin.asset.count))
        reconnected.detachReader()
        #expect(tail == origin.asset.suffix(from: 2_500_000))
        #expect(expiredLinkHits.withValue { $0 } == expiredLinkHitsBefore)
        await server.shutdown()
    }

    @Test("Logging out while a finished download is being promoted leaves the cache untouched")
    func revocationDuringPromotionNeverCommits() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let origin = RecordingOrigin(asset: makePeriodicData(count: 3 * 1_048_576, mul: 37, add: 1))
        let total = UInt64(origin.asset.count)
        let session = try await harness.makeSession(
            trackId: "out1", fileName: "out1.flac", size: origin.asset.count, fetcher: origin.fetcher
        )
        let release = try await harness.occupyStore()
        session.attachReader(initialOffset: 0)
        _ = try await readThrough(session, from: 0, to: total)
        let promotion = try #require(session.pendingPromotion)
        let ledger = session.revokeAndCancelAll()
        release.signal()
        await promotion.value
        await ledger.value
        #expect(await harness.store.peekCachedFile(trackId: "out1") == nil)
        #expect(!FileManager.default.fileExists(atPath: session.cacheDestinationURL.path))

        // The download itself is not lost: the next session for this track finishes the promotion without the network.
        let requestsBefore = origin.ranges.withValue { $0.count }
        let reopened = try await harness.makeSession(
            trackId: "out1", fileName: "out1.flac", size: origin.asset.count, fetcher: origin.fetcher
        )
        let cached = try await waitForCachedFile(harness, trackId: "out1")
        #expect(try Data(contentsOf: cached) == origin.asset)
        #expect(origin.ranges.withValue { $0.count } == requestsBefore)
        await reopened.revokeAndCancelAll().value
    }

    @Test("A session rebuilt for a new file size is not damaged by the old session's late promotion")
    func incompatibleRebuildDuringPromotionKeepsNewSession() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let old = RecordingOrigin(asset: makePeriodicData(count: 2 * 1_048_576, mul: 41, add: 1))
        let new = RecordingOrigin(asset: makePeriodicData(count: 3 * 1_048_576, mul: 43, add: 2))
        let server = try StreamProxyServer(
            semaphore: GlobalTransferSemaphore(),
            fetcher: MockUpstreamFetcher { url, range in
                try await (url.lastPathComponent == "old.flac" ? old : new).fetcher.handler(url, range)
            }
        )
        let first = try await server.obtainOrCreateSession(
            for: await harness.registration(trackId: "size1", fileName: "old.flac", size: old.asset.count),
            cacheStore: harness.store
        )
        let newRegistration = await harness.registration(trackId: "size1", fileName: "new.flac", size: new.asset.count)
        let release = try await harness.occupyStore()
        first.attachReader(initialOffset: 0)
        _ = try await readThrough(first, from: 0, to: UInt64(old.asset.count))
        let promotion = try #require(first.pendingPromotion)
        let rebuild = Task { try await server.obtainOrCreateSession(for: newRegistration, cacheStore: harness.store) }
        while !first.isSessionRevoked {
            try await Task.sleep(for: .milliseconds(1))
        }
        release.signal()
        let second = try await rebuild.value
        await promotion.value
        #expect(second !== first)
        #expect(await harness.store.peekCachedFile(trackId: "size1") == nil)

        second.attachReader(initialOffset: 0)
        let played = try await readThrough(second, from: 0, to: UInt64(new.asset.count))
        #expect(played == new.asset)
        let cached = try await waitForCachedFile(harness, trackId: "size1")
        #expect(try Data(contentsOf: cached) == new.asset)
        second.detachReader()
        await server.shutdown()
    }

    @Test("Releasing a session whose download just finished still caches the track, then closes the session")
    func releaseDuringPromotionCachesThenCloses() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let origin = RecordingOrigin(asset: makePeriodicData(count: 2 * 1_048_576, mul: 47, add: 3))
        let server = try StreamProxyServer(semaphore: GlobalTransferSemaphore(), fetcher: origin.fetcher)
        let session = try await server.obtainOrCreateSession(
            for: await harness.registration(trackId: "rel1", fileName: "rel1.flac", size: origin.asset.count),
            cacheStore: harness.store
        )
        let release = try await harness.occupyStore()
        session.attachReader(initialOffset: 0)
        _ = try await readThrough(session, from: 0, to: UInt64(origin.asset.count))
        session.detachReader()
        #expect(await server.releaseSharedSessionIfUnreferenced(accountHash: "acctWindow", trackId: "rel1", session: session) == false)
        release.signal()

        let cached = try await waitForCachedFile(harness, trackId: "rel1")
        #expect(try Data(contentsOf: cached) == origin.asset)
        let deadline = ContinuousClock.now + .seconds(5)
        while !session.isSessionRevoked && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(2))
        }
        #expect(session.isSessionRevoked)
        #expect(await server.hasActiveOrWarmSession(accountHash: "acctWindow", trackId: "rel1") == false)
        await server.shutdown()
    }

    @Test("A prefetch released while its track is still being promoted closes the session once the track is cached")
    func prefetchReleasedDuringPromotionStillCloses() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let isOpen = LockedBox(false)
        let origin = RecordingOrigin(asset: makePeriodicData(count: 2 * 1_048_576, mul: 59, add: 3), isOpen: isOpen)
        let server = try StreamProxyServer(semaphore: GlobalTransferSemaphore(), fetcher: origin.fetcher)
        let session = try await server.obtainOrCreateSession(
            for: await harness.registration(trackId: "pre1", fileName: "pre1.flac", size: origin.asset.count),
            cacheStore: harness.store
        )
        let deadline = ContinuousClock.now + .seconds(10)
        let prefetch = Task { await session.runNextTrackPrefetch() }
        while origin.ranges.withValue({ $0.isEmpty }) && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(1))
        }
        let release = try await harness.occupyStore()
        isOpen.withValue { $0 = true }
        while session.pendingPromotion == nil && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(1))
        }
        #expect(session.pendingPromotion != nil)
        while session.isPrefetchingActive && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(1))
        }
        #expect(await server.releaseSharedSessionIfUnreferenced(accountHash: "acctWindow", trackId: "pre1", session: session) == false)
        release.signal()

        #expect(await prefetch.value)
        let cached = try await waitForCachedFile(harness, trackId: "pre1")
        #expect(try Data(contentsOf: cached) == origin.asset)
        while await server.hasActiveOrWarmSession(accountHash: "acctWindow", trackId: "pre1"), ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(2))
        }
        #expect(await server.hasActiveOrWarmSession(accountHash: "acctWindow", trackId: "pre1") == false)
        #expect(session.isSessionRevoked && !session.hasOpenFileHandles)
        await server.shutdown()
    }

    @Test("Transfer status drops to zero speed while playing from the buffer and disappears once the track is cached")
    func statusSettlesWhenDownloadsDrain() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let origin = RecordingOrigin(asset: makePeriodicData(count: 48 * 1_048_576, mul: 53, add: 3))
        let total = UInt64(origin.asset.count)
        let statuses = LockedBox<[TransferStatus?]>([])
        let session = try await harness.makeSession(
            trackId: "stat1", fileName: "stat1.mp4", size: origin.asset.count, fetcher: origin.fetcher,
            onStatusUpdate: { _, _, status in statuses.withValue { $0.append(status) } }
        )
        func waitForLastStatus(_ matches: (TransferStatus?) -> Bool) async throws -> Bool {
            let deadline = ContinuousClock.now + .seconds(5)
            while ContinuousClock.now < deadline {
                if let last = statuses.withValue({ $0.last }), matches(last) { return true }
                try await Task.sleep(for: .milliseconds(5))
            }
            return false
        }
        session.attachReader(initialOffset: 0)
        _ = try await readThrough(session, from: 0, to: 65_536, settlingDownloadsBetweenReads: true)
        #expect(session.pendingPromotion == nil)
        #expect(try await waitForLastStatus { $0 != nil && $0?.bytesPerSecond == 0 })
        #expect(statuses.withValue { $0.contains { ($0?.bytesPerSecond ?? 0) > 0 } })

        _ = try await readThrough(session, from: 65_536, to: total)
        #expect(try await waitForLastStatus { $0 == nil })
        session.detachReader()
        await session.revokeAndCancelAll().value
    }

    @Test("Unvalidated partial bytes are dropped when the upstream answers a ranged request with a full 200")
    func fullResponseNeverJoinsUnvalidatedPartialBytes() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let session = try await harness.makeSession(
            trackId: "mix1", fileName: "mix1.flac", size: 4 * 1_048_576,
            fetcher: MockUpstreamFetcher { _, _ in throw URLError(.notConnectedToInternet) }
        )
        let rangedEpoch = try session.applyUpstreamMetadata(totalSize: 4 * 1_048_576, supportsRange: true, validator: nil)
        try session.recordDirectStreamChunk(Data(repeating: 0xA1, count: 65_536), at: 1_048_576, expectedEpoch: rangedEpoch)

        let fullEpoch = try session.applyUpstreamMetadata(totalSize: nil, supportsRange: false, validator: nil, ignoredRange: true)
        #expect(fullEpoch != rangedEpoch)
        #expect(!session.hasCachedSpan(start: 1_048_576, endExclusive: 1_048_577))
        #expect(session.knownSupportsRange == false)
        await session.revokeAndCancelAll().value
    }

    /// Serves 206 slices of one version until `isReplaced` flips; slices past the first MiB wait for that moment.
    private func replaceableOrigin(old: Data, new: Data, isReplaced: LockedBox<Bool>) -> MockUpstreamFetcher {
        MockUpstreamFetcher { _, rangeHeader in
            let total = UInt64(old.count)
            let span = rangeHeader
                .flatMap { RangeHeaderValidator.parseRequestRange($0) }?
                .resolve(totalLength: total) ?? (start: 0, end: total - 1)
            while span.start >= 1_048_576 && !isReplaced.withValue({ $0 }) {
                try await Task.sleep(for: .milliseconds(2))
            }
            let replaced = isReplaced.withValue { $0 }
            let asset = replaced ? new : old
            return (
                206,
                ["content-range": "bytes \(span.start)-\(span.end)/\(total)", "etag": replaced ? "\"v2\"" : "\"v1\""],
                AsyncThrowingStream { cont in
                    cont.yield(asset.subdata(in: Int(span.start)..<(Int(span.end) + 1)))
                    cont.finish()
                }
            )
        }
    }

    @Test("The proxy cuts a response short instead of splicing in a replaced upstream asset")
    func proxyNeverSplicesReplacedAssetIntoRunningResponse() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let old = makePeriodicData(count: 4 * 1_048_576, mul: 59, add: 1)
        let new = makePeriodicData(count: 4 * 1_048_576, mul: 61, add: 2)
        let isReplaced = LockedBox(false)
        let server = try StreamProxyServer(
            semaphore: GlobalTransferSemaphore(),
            fetcher: replaceableOrigin(old: old, new: new, isReplaced: isReplaced)
        )
        let url = await server.registerSource(
            await harness.registration(trackId: "swap1", fileName: "swap1.flac", size: old.count),
            cacheStore: harness.store
        )
        let client = try await openPausedRangeSocket(url: url, rangeSpec: "bytes=0-", initialBodyBytesToRead: 65_536)
        #expect(client.headerText.hasPrefix("HTTP/1.1 206"))
        isReplaced.withValue { $0 = true }
        let received = try await drainSocketRemaining(fd: client.fd, prefix: client.bodyPrefix)
        Darwin.close(client.fd)
        #expect(received.count < old.count)
        #expect(received == old.prefix(received.count))
        await server.shutdown()
    }

    @Test("A stream restarted after a lost connection never joins a version that only now carries an ETag")
    func restartedStreamNeverJoinsNewlyTaggedVersion() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let old = makePeriodicData(count: 2 * 1_048_576, mul: 83, add: 1)
        let new = makePeriodicData(count: 2 * 1_048_576, mul: 89, add: 2)
        let opens = LockedBox(0)
        let clientHasOldBytes = LockedBox(false)
        let server = try StreamProxyServer(
            semaphore: GlobalTransferSemaphore(),
            fetcher: MockUpstreamFetcher { _, _ in
                let isFirst = opens.withValue { count -> Bool in
                    count += 1
                    return count == 1
                }
                while !isFirst && !clientHasOldBytes.withValue({ $0 }) {
                    try await Task.sleep(for: .milliseconds(1))
                }
                var headers = ["content-length": "\(old.count)"]
                if !isFirst { headers["etag"] = "\"v2\"" }
                return (200, headers, AsyncThrowingStream { cont in
                    cont.yield(isFirst ? old.prefix(1_048_576) : new)
                    cont.finish(throwing: isFirst ? URLError(.networkConnectionLost) : nil)
                })
            }
        )
        let url = await server.registerSource(
            await harness.registration(trackId: "tag1", fileName: "tag1.flac", size: old.count),
            cacheStore: harness.store
        )
        let client = try await openPausedRangeSocket(url: url, rangeSpec: "bytes=0-", initialBodyBytesToRead: 65_536)
        clientHasOldBytes.withValue { $0 = true }
        let received = try await drainSocketRemaining(fd: client.fd, prefix: client.bodyPrefix)
        Darwin.close(client.fd)
        #expect(received.count < old.count)
        #expect(received == old.prefix(received.count))
        await server.shutdown()
    }

    @Test("AVPlayer's two-byte probe already starts the first slice, and playback continues from it")
    func probeAndPlaybackShareTheFirstUpstreamRequest() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let origin = RecordingOrigin(asset: makePeriodicData(count: 3 * 1_048_576, mul: 73, add: 1))
        // As on a real network, the two bytes are answered long before the slice they belong to is complete.
        let probeIsAnswered = LockedBox(false)
        let server = try StreamProxyServer(
            semaphore: GlobalTransferSemaphore(),
            fetcher: MockUpstreamFetcher { url, rangeHeader in
                let (status, headers, chunks) = try await origin.fetcher.handler(url, rangeHeader)
                let body = try await chunks.reduce(into: Data()) { $0.append($1) }
                let cursor = LockedBox(0)
                return (status, headers, AsyncThrowingStream(unfolding: {
                    let start = cursor.withValue { next in
                        defer { next += 65_536 }
                        return next
                    }
                    while start > 0 && !probeIsAnswered.withValue({ $0 }) {
                        try await Task.sleep(for: .milliseconds(1))
                    }
                    return start < body.count ? body.subdata(in: start..<min(body.count, start + 65_536)) : nil
                }))
            }
        )
        let url = await server.registerSource(
            await harness.registration(trackId: "cold1", fileName: "cold1.flac", size: origin.asset.count),
            cacheStore: harness.store
        )
        var probe = URLRequest(url: url)
        probe.setValue("bytes=0-1", forHTTPHeaderField: "Range")
        let (probeBody, probeResponse) = try await URLSession.shared.data(for: probe)
        let probeHTTP = try #require(probeResponse as? HTTPURLResponse)
        #expect(probeHTTP.statusCode == 206)
        #expect(probeHTTP.value(forHTTPHeaderField: "Content-Range") == "bytes 0-1/\(origin.asset.count)")
        #expect(probeBody == origin.asset.prefix(2))
        #expect(origin.ranges.withValue { $0 } == ["bytes=0-524287"])
        probeIsAnswered.withValue { $0 = true }

        let (body, response) = try await URLSession.shared.data(from: url)
        #expect((response as? HTTPURLResponse)?.statusCode == 200)
        #expect(body == origin.asset)
        let ranges = origin.ranges.withValue { $0 }
        #expect(Set(ranges).count == ranges.count, "a range was fetched twice: \(ranges)")
        #expect(!ranges.contains("bytes=0-0"))
        await server.shutdown()
    }

    @Test("A weakly tagged asset reaches the player as one uninterrupted response after the probe", arguments: [false, true])
    func weaklyTaggedAssetIsServedFromOneUpstreamResponse(startsWithHead: Bool) async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let asset = makePeriodicData(count: 2 * 1_048_576, mul: 79, add: 1)
        let server = try StreamProxyServer(
            semaphore: GlobalTransferSemaphore(),
            fetcher: MockUpstreamFetcher { _, rangeHeader in
                let total = UInt64(asset.count)
                let span = RangeHeaderValidator.parseRequestRange(rangeHeader)?.resolve(totalLength: total)
                let cursor = LockedBox(Int(span?.start ?? 0))
                let end = Int(span?.end ?? total - 1) + 1
                var headers = ["etag": "W/\"v1\"", "content-length": "\(end - Int(span?.start ?? 0))"]
                if let span { headers["content-range"] = "bytes \(span.start)-\(span.end)/\(total)" }
                return (span == nil ? 200 : 206, headers, AsyncThrowingStream(unfolding: {
                    try await Task.sleep(for: .milliseconds(1))
                    return cursor.withValue { start in
                        guard start < end else { return nil }
                        defer { start = min(end, start + 65_536) }
                        return asset.subdata(in: start..<min(end, start + 65_536))
                    }
                }))
            }
        )
        let url = await server.registerSource(
            await harness.registration(trackId: "weak1", fileName: "weak1.flac", size: asset.count),
            cacheStore: harness.store
        )
        if startsWithHead {
            var head = URLRequest(url: url)
            head.httpMethod = "HEAD"
            _ = try await URLSession.shared.data(for: head)
        }
        var probe = URLRequest(url: url)
        probe.setValue("bytes=0-1", forHTTPHeaderField: "Range")
        let (probeBody, _) = try await URLSession.shared.data(for: probe)
        #expect(probeBody == asset.prefix(2))
        let (body, _) = try await URLSession.shared.data(from: url)
        #expect(body == asset)
        await server.shutdown()
    }

    @Test("A client that disconnects while its reader waits for upstream releases the session at once")
    func proxyNoticesDisconnectWhileWaitingForUpstream() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let asset = makePeriodicData(count: 4 * 1_048_576, mul: 67, add: 1)
        let server = try StreamProxyServer(
            semaphore: GlobalTransferSemaphore(),
            fetcher: replaceableOrigin(old: asset, new: asset, isReplaced: LockedBox(false))
        )
        let registration = await harness.registration(trackId: "gone1", fileName: "gone1.flac", size: asset.count)
        let url = await server.registerSource(registration, cacheStore: harness.store)
        // Everything up to the slices the origin holds back is read, so the proxy is waiting for upstream and not for this socket.
        let client = try await openPausedRangeSocket(url: url, rangeSpec: "bytes=1048000-", initialBodyBytesToRead: 524_288)
        let session = try await server.obtainOrCreateSession(for: registration, cacheStore: harness.store)
        #expect(session.hasActiveActivity)
        Darwin.close(client.fd)
        let deadline = ContinuousClock.now + .seconds(5)
        while session.hasActiveActivity && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        #expect(!session.hasActiveActivity)
        await server.shutdown()
    }

    @Test("A mid-file range is refused when the upstream neither honours ranges nor declares a length")
    func proxyRefusesMidFileRangeWithoutTotalLength() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let asset = makePeriodicData(count: 2 * 1_048_576, mul: 71, add: 1)
        let server = try StreamProxyServer(
            semaphore: GlobalTransferSemaphore(),
            fetcher: MockUpstreamFetcher { _, _ in
                (200, [:], AsyncThrowingStream { cont in
                    cont.yield(asset)
                    cont.finish()
                })
            }
        )
        let url = await server.registerSource(
            await harness.registration(trackId: "nolen1", fileName: "nolen1.flac", size: asset.count),
            cacheStore: harness.store
        )
        var request = URLRequest(url: url)
        request.setValue("bytes=1000-", forHTTPHeaderField: "Range")
        let (_, response) = try await URLSession.shared.data(for: request)
        #expect((response as? HTTPURLResponse)?.statusCode == 502)
        await server.shutdown()
    }

    @Test("A 200-only upstream that declares its length serves cold mid-file, suffix and HEAD requests")
    func proxyServesColdMidFileRequestsFromFullResponses() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let asset = makePeriodicData(count: 2 * 1_048_576, mul: 97, add: 1)
        let server = try StreamProxyServer(
            semaphore: GlobalTransferSemaphore(),
            fetcher: MockUpstreamFetcher { _, _ in
                (200, ["content-length": "\(asset.count)", "accept-ranges": "bytes"], AsyncThrowingStream { cont in
                    cont.yield(asset)
                    cont.finish()
                })
            }
        )
        // The library's size is outdated on purpose: only the upstream knows how long the file is now.
        func coldRequest(_ trackId: String, range: String? = nil, method: String = "GET") async throws -> (Data, HTTPURLResponse) {
            var request = URLRequest(url: await server.registerSource(
                await harness.registration(trackId: trackId, fileName: "\(trackId).flac", size: asset.count / 2),
                cacheStore: harness.store
            ))
            request.httpMethod = method
            if let range { request.setValue(range, forHTTPHeaderField: "Range") }
            let (body, response) = try await URLSession.shared.data(for: request)
            return (body, try #require(response as? HTTPURLResponse))
        }
        let (tail, tailResponse) = try await coldRequest("full1", range: "bytes=1500000-")
        #expect(tailResponse.statusCode == 206)
        #expect(tail == asset.suffix(from: 1_500_000))
        let (suffix, suffixResponse) = try await coldRequest("full2", range: "bytes=-512")
        #expect(suffixResponse.statusCode == 206)
        #expect(suffix == asset.suffix(512))
        let (_, headResponse) = try await coldRequest("full3", method: "HEAD")
        #expect(headResponse.value(forHTTPHeaderField: "Content-Length") == "\(asset.count)")
        await server.shutdown()
    }

    @Test("A cold mid-file request made while offline is answered once the network is back")
    func coldMidFileRequestOutlastsOutage() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let origin = RecordingOrigin(asset: makePeriodicData(count: 2 * 1_048_576, mul: 101, add: 1))
        let failuresLeft = LockedBox(5)
        let server = try StreamProxyServer(
            semaphore: GlobalTransferSemaphore(),
            fetcher: MockUpstreamFetcher { url, rangeHeader in
                let isOffline = failuresLeft.withValue { left -> Bool in
                    defer { left -= 1 }
                    return left > 0
                }
                if isOffline { throw URLError(.notConnectedToInternet) }
                return try await origin.fetcher.handler(url, rangeHeader)
            }
        )
        var request = URLRequest(url: await server.registerSource(
            await harness.registration(trackId: "off1", fileName: "off1.flac", size: origin.asset.count),
            cacheStore: harness.store
        ))
        request.setValue("bytes=1500000-", forHTTPHeaderField: "Range")
        let (body, response) = try await URLSession.shared.data(for: request)
        #expect((response as? HTTPURLResponse)?.statusCode == 206)
        #expect(body == origin.asset.suffix(from: 1_500_000))
        await server.shutdown()
    }

    @Test("A 200-only upstream feeding the block pool is paced by the reader instead of stranding it")
    func sequentialStreamDoesNotOutrunBlockPoolReader() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let asset = makePeriodicData(count: 48 * 1_048_576, mul: 29, add: 11)
        let opens = LockedBox<Int>(0)
        let fetcher = MockUpstreamFetcher { _, _ in
            opens.withValue { $0 += 1 }
            let cursor = LockedBox<Int>(0)
            return (
                200,
                ["content-length": "\(asset.count)"],
                AsyncThrowingStream(unfolding: {
                    cursor.withValue { start -> Data? in
                        guard start < asset.count else { return nil }
                        let end = min(asset.count, start + 262_144)
                        defer { start = end }
                        return asset.subdata(in: start..<end)
                    }
                })
            )
        }
        let session = try await harness.makeSession(
            trackId: "vid200", fileName: "vid200.mp4", size: asset.count, limitBytes: 64 * 1024 * 1024, fetcher: fetcher
        )
        #expect(session.usesOversizedBlockPool)
        session.attachReader(initialOffset: 0)
        let played = try await readThrough(session, from: 0, to: UInt64(asset.count), pauseBetweenReads: .microseconds(300))
        session.detachReader()
        await session.revokeAndCancelAll().value

        #expect(played == asset)
        #expect(opens.withValue { $0 } == 1)
    }

    /// Ignores ranges: every request is answered with the whole asset, 256 KiB at a time as fast as it is read.
    private func fullResponse(_ asset: Data) -> (Int, [String: String], AsyncThrowingStream<Data, Error>) {
        let cursor = LockedBox(0)
        return (200, ["content-length": "\(asset.count)"], AsyncThrowingStream(unfolding: {
            cursor.withValue { start in
                guard start < asset.count else { return nil }
                defer { start = min(asset.count, start + 262_144) }
                return asset.subdata(in: start..<min(asset.count, start + 262_144))
            }
        }))
    }

    @Test("A full 200 that arrives after the last reader left is not downloaded for nobody")
    func lateFullResponseIsDroppedWithoutReaders() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let asset = makePeriodicData(count: 8 * 1_048_576, mul: 103, add: 1)
        let requests = LockedBox(0)
        let isOpen = LockedBox(false)
        let session = try await harness.makeSession(
            trackId: "late1", fileName: "late1.flac", size: asset.count,
            fetcher: MockUpstreamFetcher { _, _ in
                requests.withValue { $0 += 1 }
                while !isOpen.withValue({ $0 }) {
                    try await Task.sleep(for: .milliseconds(1))
                }
                return fullResponse(asset)
            }
        )
        session.attachReader(initialOffset: 0)
        let read = Task { try await session.readThroughSession(at: 0, maxLength: 65_536) }
        let deadline = ContinuousClock.now + .seconds(5)
        while requests.withValue({ $0 }) == 0 && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(1))
        }
        read.cancel()
        _ = try? await read.value
        session.detachReader()
        isOpen.withValue { $0 = true }
        while session.hasInFlightTransferWork && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(1))
        }
        #expect(!session.hasInFlightTransferWork)
        #expect(session.currentCoveredIntervals.isEmpty)

        session.attachReader(initialOffset: 0)
        #expect(try await readThrough(session, from: 0, to: UInt64(asset.count)) == asset)
        session.detachReader()
        await session.revokeAndCancelAll().value
    }

    @Test("A 200-only upstream buffers a film no further than its window, unless the whole file is asked for")
    func sequentialStreamKeepsFilmWithinWindow() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let asset = makePeriodicData(count: 48 * 1_048_576, mul: 107, add: 1)
        let opens = LockedBox(0)
        let session = try await harness.makeSession(
            trackId: "film200", fileName: "film200.mp4", size: asset.count,
            fetcher: MockUpstreamFetcher { _, _ in
                opens.withValue { $0 += 1 }
                return fullResponse(asset)
            }
        )
        #expect(!session.usesOversizedBlockPool)
        session.attachReader(initialOffset: 0)
        _ = try await readThrough(session, from: 0, to: 65_536)
        let deadline = ContinuousClock.now + .seconds(5)
        while session.currentCoveredIntervals.totalCoveredBytes < 32 * 1_048_576 && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(1))
        }
        try await Task.sleep(for: .milliseconds(50))
        #expect(session.currentCoveredIntervals.totalCoveredBytes == 32 * 1_048_576)

        let file = try await session.ensureFullyCached(parallelThreads: 1)
        #expect(try Data(contentsOf: file) == asset)
        #expect(opens.withValue { $0 } == 1)
        session.detachReader()
        await session.revokeAndCancelAll().value
    }

    @Test("Giving up while a session is being created does not cost the next caller its session")
    func abandonedSessionCreationLeavesNextSessionIntact() async throws {
        let harness = try Harness()
        defer { harness.cleanUp() }
        let store = harness.store
        let origin = RecordingOrigin(asset: makePeriodicData(count: 24 * 1_048_576, mul: 109, add: 1))
        let server = try StreamProxyServer(semaphore: GlobalTransferSemaphore(), fetcher: origin.fetcher)
        // Kept in the block pool, whose directory is deleted together with its session.
        let registration = await harness.registration(
            trackId: "quit1", fileName: "quit1.mp4", size: origin.asset.count, limitBytes: 16 * 1_048_576
        )
        let release = try await harness.occupyStore()
        let abandoned = Task { try await server.obtainOrCreateSession(for: registration, cacheStore: store) }
        try await Task.sleep(for: .milliseconds(20))
        abandoned.cancel()
        let next = Task { try await server.obtainOrCreateSession(for: registration, cacheStore: store) }
        try await Task.sleep(for: .milliseconds(20))
        release.signal()
        let session = try await next.value
        _ = try? await abandoned.value
        try await Task.sleep(for: .milliseconds(50))
        #expect(!session.isSessionRevoked)
        #expect(session.hasValidBackingOnDisk)
        #expect(await store.isSessionActive(trackId: "quit1"))
        await server.shutdown()
    }
}
