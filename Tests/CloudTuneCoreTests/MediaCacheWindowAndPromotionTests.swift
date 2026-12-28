import Foundation
import Testing
@testable import CloudTuneCore

@Suite("MediaCacheSession sliding window, seek backfill & promotion lifecycle", .timeLimit(.minutes(1)))
struct MediaCacheWindowAndPromotionTests {

    /// Range-capable in-memory origin that records the Range header of every request it serves.
    private struct RecordingOrigin: Sendable {
        let asset: Data
        let ranges = LockedBox<[String]>([])

        var fetcher: MockUpstreamFetcher {
            MockUpstreamFetcher { _, rangeHeader in
                ranges.withValue { $0.append(rangeHeader ?? "") }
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

        func makeSession(
            trackId: String,
            fileName: String,
            size: Int,
            threads: Int = 6,
            limitBytes: UInt64 = 512 * 1024 * 1024,
            fetcher: MockUpstreamFetcher
        ) async throws -> MediaCacheSession {
            try await MediaCacheSession(
                registration: StreamSourceRegistration(
                    accountHash: "acctWindow",
                    trackId: trackId,
                    remoteURL: URL(string: "https://cdn.example.invalid/\(fileName)")!,
                    cacheDestinationURL: await store.cacheFileURL(trackId: trackId, originalFileName: fileName),
                    expectedSize: UInt64(size),
                    fileName: fileName,
                    cacheLimitBytes: limitBytes,
                    cacheThreads: threads
                ),
                cacheStore: store,
                semaphore: GlobalTransferSemaphore(maxPermits: 36),
                fetcher: fetcher,
                urlRefresher: nil,
                onEdgeURLResolved: nil,
                onStatusUpdate: nil,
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
}
