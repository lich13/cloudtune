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


@Suite("CloudTuneCore MediaCacheSession & Concurrency Tests", .timeLimit(.minutes(3)))
struct MediaCacheSessionConcurrencyTests {
    @Test("MediaCacheSession isolates .sessions on corrupt index rebuild, clamps short crash writes, refreshes 403 single-flight without permit deadlock, falls back on 200 OK, and enforces unified quota & 4MiB oversized block pool")
    func verifyUnifiedMediaCacheSessionRecoveryQuota403RefreshAnd200Fallback() async throws {
        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent("cloudtune-slice5-core-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)

        let cacheDir = root.appendingPathComponent("media-cache", isDirectory: true)
        let store1 = try CacheStore(cacheDirectory: cacheDir)
        let completedPayload = makePeriodicData(count: 1_500_000, mul: 17, add: 3)
        let completedURL = await store1.cacheFileURL(trackId: "track-completed", originalFileName: "done.flac")
        try completedPayload.write(to: completedURL, options: .atomic)
        _ = try await store1.recordCompletedFile(
            trackId: "track-completed",
            fileURL: completedURL,
            sizeBytes: UInt64(completedPayload.count),
            limitBytes: 64 * 1024 * 1024
        )

        // 1) Corrupt index.json rebuild MUST NEVER promote incomplete .sessions/<trackId>/ into completed cache entries
        let partialDir = await store1.markSessionActive(trackId: "track-partial", countsTowardQuota: true)
        try FileManager.default.createDirectory(at: partialDir, withIntermediateDirectories: true)
        try Data(repeating: 0x42, count: 65_536).write(to: partialDir.appendingPathComponent("payload.part"), options: .atomic)
        try Data(#"{"schemaVersion":1,"trackId":"track-partial","fileName":"p.flac","totalSize":1500000,"lastAccessedMs":1,"countsTowardQuota":true,"isOversizedBlockPool":false,"intervals":[{"start":0,"endExclusive":65536}]}"#.utf8)
            .write(to: partialDir.appendingPathComponent("session.json"), options: .atomic)
        await store1.markSessionInactive(trackId: "track-partial", allocatedBytes: 65_536)
        try Data("{corrupt-index!".utf8).write(to: cacheDir.appendingPathComponent("index.json"), options: .atomic)

        let store2 = try CacheStore(cacheDirectory: cacheDir)
        #expect(await store2.existingCachedFile(trackId: "track-partial") == nil)
        #expect(await store2.hasIncompleteSession(trackId: "track-partial") == true)
        #expect(await store2.existingCachedFile(trackId: "track-completed") != nil)

        // 2) Out-of-order range writes + truncated/short payload.part crash recovery -> byte-exact promotion
        let fullAsset = makePeriodicData(count: 1_600_000, mul: 29, add: 11)
        let crashSessDir = await store2.markSessionActive(trackId: "track-crash-recover", countsTowardQuota: true)
        try FileManager.default.createDirectory(at: crashSessDir, withIntermediateDirectories: true)
        let crashPayloadURL = crashSessDir.appendingPathComponent("payload.part")
        FileManager.default.createFile(atPath: crashPayloadURL.path, contents: nil)
        do {
            let fh = try FileHandle(forUpdating: crashPayloadURL)
            try fh.seek(toOffset: 1_048_576)
            try fh.write(contentsOf: fullAsset.subdata(in: 1_048_576..<1_400_000))
            try fh.seek(toOffset: 0)
            try fh.write(contentsOf: fullAsset.subdata(in: 0..<262_144))
            // Simulate power-loss short write leaving disk file shorter than session.json's [1_048_576, 1_400_000)
            try fh.truncate(atOffset: 1_150_000)
            try fh.close()
        }
        var savedIntervals = DisjointByteIntervals()
        savedIntervals.insert(start: 0, endExclusive: 262_144)
        savedIntervals.insert(start: 1_048_576, endExclusive: 1_400_000)
        let savedMeta = MediaCacheSessionMetadata(
            trackId: "track-crash-recover",
            fileName: "crash.flac",
            totalSize: UInt64(fullAsset.count),
            supportsRange: true,
            validator: AssetVersionValidator(etag: "\"v1\"", lastModified: nil),
            lastAccessedMs: 1000,
            countsTowardQuota: true,
            isOversizedBlockPool: false,
            intervals: savedIntervals
        )
        try JSONEncoder().encode(savedMeta).write(to: crashSessDir.appendingPathComponent("session.json"), options: .atomic)
        await store2.markSessionInactive(trackId: "track-crash-recover", allocatedBytes: 0)

        let fetcher = MockUpstreamFetcher { url, rangeHdr in
            let s = url.absoluteString
            if s.contains("expired") {
                return (403, [:], AsyncThrowingStream { $0.finish() })
            }
            if s.contains("no-range") {
                return (
                    200,
                    ["content-length": "\(fullAsset.count)"],
                    AsyncThrowingStream { cont in
                        cont.yield(fullAsset)
                        cont.finish()
                    }
                )
            }
            let parsed = rangeHdr.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: UInt64(fullAsset.count))
                ?? (start: 0, end: UInt64(fullAsset.count - 1))
            let slice = fullAsset.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(fullAsset.count)",
                    "content-length": "\(slice.count)",
                    "etag": "\"v1\""
                ],
                AsyncThrowingStream { cont in
                    cont.yield(slice)
                    cont.finish()
                }
            )
        }

        let crashDest = await store2.cacheFileURL(trackId: "track-crash-recover", originalFileName: "crash.flac")
        let crashReg = StreamSourceRegistration(
            accountHash: "acctCrash",
            trackId: "track-crash-recover",
            remoteURL: URL(string: "https://cdn.example.invalid/crash.flac")!,
            cacheDestinationURL: crashDest,
            expectedSize: UInt64(fullAsset.count),
            fileName: "crash.flac",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 4
        )
        let sem = GlobalTransferSemaphore(maxPermits: 4)
        let inspectSession = try await MediaCacheSession(
            registration: crashReg,
            cacheStore: store2,
            semaphore: sem,
            fetcher: fetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        let clamped = inspectSession.currentCoveredIntervals
        #expect(clamped.contains(start: 0, endExclusive: 262_144))
        #expect(clamped.contains(start: 1_048_576, endExclusive: 1_150_000))
        #expect(!clamped.contains(start: 1_150_000, endExclusive: 1_400_000))
        inspectSession.revokeAndCancelAll()

        let proxy = try StreamProxyServer(semaphore: sem, fetcher: fetcher)
        defer {
            Task {
                await proxy.revokeAllSources(forAccountHash: "acctCrash")
                await proxy.revokeAllSources(forAccountHash: "acct200")
            }
        }
        let crashURL = await proxy.registerSource(crashReg, cacheStore: store2)
        let (crashBytes, crashResp) = try await URLSession.shared.data(from: crashURL)
        #expect((crashResp as? HTTPURLResponse)?.statusCode == 200)
        #expect(crashBytes == fullAsset)
        let promoteDeadline = ContinuousClock.now + .seconds(10)
        while await store2.existingCachedFile(trackId: "track-crash-recover") == nil && ContinuousClock.now < promoteDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let promotedCrashURL = try #require(await store2.existingCachedFile(trackId: "track-crash-recover"))
        #expect(try Data(contentsOf: promotedCrashURL) == fullAsset)

        // 3) Concurrent slices hitting 403 under saturated permits -> 0 permit deadlock + single-flight refreshCount == 1
        final class RefreshCountBox: @unchecked Sendable {
            private let lock = NSLock()
            private var count = 0
            func increment() { lock.withLock { count += 1 } }
            func get() -> Int { lock.withLock { count } }
        }
        let refreshCounter = RefreshCountBox()
        let tightSem = GlobalTransferSemaphore(maxPermits: 2)
        let proxy403 = try StreamProxyServer(
            semaphore: tightSem,
            fetcher: fetcher,
            urlRefresher: { _, _ in
                refreshCounter.increment()
                try await Task.sleep(for: .milliseconds(50))
                return URL(string: "https://cdn.example.invalid/refreshed.flac")!
            }
        )
        defer { Task { await proxy403.revokeAllSources(forAccountHash: "acct403") } }
        let reg403 = StreamSourceRegistration(
            accountHash: "acct403",
            trackId: "track-all-403",
            remoteURL: URL(string: "https://cdn.example.invalid/expired.flac")!,
            cacheDestinationURL: await store2.cacheFileURL(trackId: "track-all-403", originalFileName: "all403.flac"),
            expectedSize: UInt64(fullAsset.count),
            fileName: "all403.flac",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 6
        )
        let url403 = await proxy403.registerSource(reg403, cacheStore: store2)
        let (bytes403, resp403) = try await URLSession.shared.data(from: url403)
        #expect((resp403 as? HTTPURLResponse)?.statusCode == 200)
        #expect(bytes403 == fullAsset)
        #expect(refreshCounter.get() == 1)

        // 4) Upstream ignoring Range and returning 200 OK falls back to sequential streaming & 1.0x promotion
        let reg200 = StreamSourceRegistration(
            accountHash: "acct200",
            trackId: "track-200-fallback",
            remoteURL: URL(string: "https://cdn.example.invalid/no-range.flac")!,
            cacheDestinationURL: await store2.cacheFileURL(trackId: "track-200-fallback", originalFileName: "fallback.flac"),
            expectedSize: UInt64(fullAsset.count),
            fileName: "fallback.flac",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 4
        )
        let url200 = await proxy.registerSource(reg200, cacheStore: store2)
        let (bytes200, resp200) = try await URLSession.shared.data(from: url200)
        #expect((resp200 as? HTTPURLResponse)?.statusCode == 200)
        #expect(bytes200 == fullAsset)
        let fbDeadline = ContinuousClock.now + .seconds(10)
        while await store2.existingCachedFile(trackId: "track-200-fallback") == nil && ContinuousClock.now < fbDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let promoted200URL = try #require(await store2.existingCachedFile(trackId: "track-200-fallback"))
        #expect(try Data(contentsOf: promoted200URL) == fullAsset)

        // 5) Unified quota ledger evicts inactive .sessions/ BEFORE completed LRU music, and oversized video uses <= 8 4MiB blocks
        let quotaDir = root.appendingPathComponent("quota-cache", isDirectory: true)
        let quotaStore = try CacheStore(cacheDirectory: quotaDir)
        let quotaLimit: UInt64 = 12 * 1024 * 1024
        let keepURL = await quotaStore.cacheFileURL(trackId: "music-keep", originalFileName: "keep.flac")
        try Data(repeating: 0x11, count: 5 * 1024 * 1024).write(to: keepURL, options: .atomic)
        _ = try await quotaStore.recordCompletedFile(
            trackId: "music-keep",
            fileURL: keepURL,
            sizeBytes: 5 * 1024 * 1024,
            limitBytes: quotaLimit
        )
        let abandonedDir = await quotaStore.markSessionActive(trackId: "abandoned-session", countsTowardQuota: true)
        try FileManager.default.createDirectory(at: abandonedDir, withIntermediateDirectories: true)
        try Data(repeating: 0x22, count: 5 * 1024 * 1024).write(to: abandonedDir.appendingPathComponent("payload.part"), options: .atomic)
        await quotaStore.markSessionInactive(trackId: "abandoned-session", allocatedBytes: 5 * 1024 * 1024)

        let postReserveUsage = await quotaStore.reserveSessionBytes(
            trackId: "active-music",
            allocatedBytes: 4 * 1024 * 1024,
            limitBytes: quotaLimit,
            countsTowardQuota: true
        )
        #expect(postReserveUsage <= quotaLimit)
        #expect(!FileManager.default.fileExists(atPath: abandonedDir.path))
        #expect(await quotaStore.existingCachedFile(trackId: "music-keep") != nil)
        await quotaStore.markSessionInactive(trackId: "active-music", allocatedBytes: 0)

        let bigVideoSize: UInt64 = 40 * 1024 * 1024 // 40 MiB > 12 MiB / 2 -> 4 MiB sliding block pool
        let videoUpstreamRequests = LockedBox(0)
        let videoFetcher = MockUpstreamFetcher { _, rangeHdr in
            videoUpstreamRequests.withValue { $0 += 1 }
            let parsed = try #require(RangeHeaderValidator.parseRequestRange(rangeHdr))
            let resolved = try #require(parsed.resolve(totalLength: bigVideoSize))
            let len = Int(resolved.end - resolved.start + 1)
            let chunk = makePeriodicData(count: len, startOffset: resolved.start, mul: 13)
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(bigVideoSize)",
                    "content-length": "\(len)"
                ],
                AsyncThrowingStream { cont in
                    cont.yield(chunk)
                    cont.finish()
                }
            )
        }
        let videoReg = StreamSourceRegistration(
            accountHash: "acctVid",
            trackId: "oversized-video",
            remoteURL: URL(string: "https://cdn.example.invalid/concert.mp4")!,
            cacheDestinationURL: await quotaStore.cacheFileURL(trackId: "oversized-video", originalFileName: "concert.mp4"),
            expectedSize: bigVideoSize,
            fileName: "concert.mp4",
            cacheLimitBytes: quotaLimit,
            cacheThreads: 4
        )
        let vidSession = try await MediaCacheSession(
            registration: videoReg,
            cacheStore: quotaStore,
            semaphore: sem,
            fetcher: videoFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        vidSession.attachReader(initialOffset: 0)
        let headData = try await vidSession.readThroughSession(at: 0, maxLength: 131_072, windowCapEnd: 131_072)
        #expect(headData.count == 131_072)
        #expect(headData[0] == periodicByte(at: 0, mul: 13))
        #expect(headData[headData.count / 2] == periodicByte(at: UInt64(headData.count / 2), mul: 13))
        #expect(headData[headData.count - 1] == periodicByte(at: UInt64(headData.count - 1), mul: 13))
        // Oversized video sliding window MUST fit within oversizedMaxResidentBlocks and settle to idle without eviction-refetch thrashing
        let settleDeadline = ContinuousClock.now + .seconds(10)
        while vidSession.hasInFlightTransferWork && ContinuousClock.now < settleDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(!vidSession.hasInFlightTransferWork)
        #expect(vidSession.residentOversizedBlockCount <= MediaCacheSession.oversizedMaxResidentBlocks)
        for blk in 1..<10 {
            let off = UInt64(blk) * (4 * 1024 * 1024)
            let data = try await vidSession.readThroughSession(at: off, maxLength: 131_072, windowCapEnd: off + 131_072)
            #expect(data.count == 131_072)
            #expect(data[0] == periodicByte(at: off, mul: 13))
            #expect(data[data.count / 2] == periodicByte(at: off + UInt64(data.count / 2), mul: 13))
            #expect(data[data.count - 1] == periodicByte(at: off + UInt64(data.count - 1), mul: 13))
        }
        #expect(vidSession.residentOversizedBlockCount <= MediaCacheSession.oversizedMaxResidentBlocks)
        #expect(videoUpstreamRequests.withValue { $0 } <= 64)

        // Rapid backward seeks + cross-boundary tailUrgentSlice (totalSize % 4 MiB < 262_144) + multi-block eviction invariant
        let boundaryVideoSize: UInt64 = 10 * (4 * 1024 * 1024) + 65_536 // tailUrgentSlice (256 KiB) spans block 9 and block 10
        let boundaryRequests = LockedBox(0)
        let boundaryFetcher = MockUpstreamFetcher { _, rangeHdr in
            boundaryRequests.withValue { $0 += 1 }
            let parsed = try #require(RangeHeaderValidator.parseRequestRange(rangeHdr))
            let resolved = try #require(parsed.resolve(totalLength: boundaryVideoSize))
            let len = Int(resolved.end - resolved.start + 1)
            let chunk = makePeriodicData(count: len, startOffset: resolved.start, mul: 19, add: 5)
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(boundaryVideoSize)",
                    "content-length": "\(len)",
                ],
                AsyncThrowingStream { cont in
                    cont.yield(chunk)
                    cont.finish()
                }
            )
        }
        let boundaryReg = StreamSourceRegistration(
            accountHash: "acctVid",
            trackId: "oversized-boundary-video",
            remoteURL: URL(string: "https://cdn.example.invalid/concert-boundary.mp4")!,
            cacheDestinationURL: await quotaStore.cacheFileURL(trackId: "oversized-boundary-video", originalFileName: "concert-boundary.mp4"),
            expectedSize: boundaryVideoSize,
            fileName: "concert-boundary.mp4",
            cacheLimitBytes: quotaLimit,
            cacheThreads: 4
        )
        let boundarySession = try await MediaCacheSession(
            registration: boundaryReg,
            cacheStore: quotaStore,
            semaphore: sem,
            fetcher: boundaryFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        boundarySession.attachReader(initialOffset: 0)
        // Multi-block write spanning 9 blocks (> 8 resident ceiling) must never leave phantom intervals for evicted blocks
        let nineBlocksBytes = 9 * 4 * 1024 * 1024
        try boundarySession.recordDirectStreamChunk(
            makePeriodicData(count: nineBlocksBytes, startOffset: 0, mul: 19, add: 5),
            at: 0
        )
        #expect(boundarySession.residentOversizedBlockCount <= MediaCacheSession.oversizedMaxResidentBlocks)
        let evictedBlockOffset: UInt64 = 5 * (4 * 1024 * 1024)
        #expect(try boundarySession.readCachedImmediate(at: evictedBlockOffset, maxLength: 4096) == nil)
        for seekBlock in [5, 9, 2, 8, 1, 0, 7, 3] {
            let seekOff = UInt64(seekBlock) * (4 * 1024 * 1024) + (seekBlock == 5 ? (4 * 1024 * 1024 - 65_536) : 0)
            let chunk = try await boundarySession.readThroughSession(at: seekOff, maxLength: 65_536, windowCapEnd: seekOff + 65_536)
            #expect(chunk.count == 65_536)
            #expect(chunk[0] == periodicByte(at: seekOff, mul: 19, add: 5))
            #expect(chunk[chunk.count / 2] == periodicByte(at: seekOff + UInt64(chunk.count / 2), mul: 19, add: 5))
            #expect(chunk[chunk.count - 1] == periodicByte(at: seekOff + UInt64(chunk.count - 1), mul: 19, add: 5))
        }
        // Concurrent dual-reader forward/backward seeks racing with block-pool eviction must never throw ENOENT
        boundarySession.attachReader(initialOffset: 0)
        try await withThrowingTaskGroup(of: Void.self) { group in
            group.addTask {
                for blk in [1, 3, 2, 4, 1, 5, 2, 3] {
                    let off = UInt64(blk) * (4 * 1024 * 1024)
                    let data = try await boundarySession.readThroughSession(at: off, maxLength: 32_768, windowCapEnd: off + 32_768)
                    #expect(data.count == 32_768)
                    #expect(data[0] == periodicByte(at: off, mul: 19, add: 5))
                    #expect(data[data.count / 2] == periodicByte(at: off + UInt64(data.count / 2), mul: 19, add: 5))
                    #expect(data[data.count - 1] == periodicByte(at: off + UInt64(data.count - 1), mul: 19, add: 5))
                }
            }
            group.addTask {
                for blk in [9, 7, 8, 6, 9, 5, 8, 7] {
                    let off = UInt64(blk) * (4 * 1024 * 1024)
                    let data = try await boundarySession.readThroughSession(at: off, maxLength: 32_768, windowCapEnd: off + 32_768)
                    #expect(data.count == 32_768)
                    #expect(data[0] == periodicByte(at: off, mul: 19, add: 5))
                    #expect(data[data.count / 2] == periodicByte(at: off + UInt64(data.count / 2), mul: 19, add: 5))
                    #expect(data[data.count - 1] == periodicByte(at: off + UInt64(data.count - 1), mul: 19, add: 5))
                }
            }
            try await group.waitForAll()
        }
        boundarySession.detachReader()
        let boundarySettleDeadline = ContinuousClock.now + .seconds(10)
        while boundarySession.hasInFlightTransferWork && ContinuousClock.now < boundarySettleDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(!boundarySession.hasInFlightTransferWork)
        #expect(boundarySession.residentOversizedBlockCount <= MediaCacheSession.oversizedMaxResidentBlocks)
        boundarySession.detachReader()
        boundarySession.revokeAndCancelAll()

        // In-flight slice prefix eviction MUST wake parked waiters upon slice exit so readThroughSession re-enters urgent fetch
        let prefixTargetOff: UInt64 = 4 * 1024 * 1024 // Block 1 (non-pinned; block 0 & tailBlock are pinned)
        let prefixGate = CoreAsyncGate()
        let prefixPausedAt64K = LockedBox(false)
        let prefixPauseOnce = LockedBox(true)
        let prefixEvictFetcher = MockUpstreamFetcher { _, rangeHdr in
            let parsed = try #require(RangeHeaderValidator.parseRequestRange(rangeHdr))
            let resolved = try #require(parsed.resolve(totalLength: boundaryVideoSize))
            let len = Int(resolved.end - resolved.start + 1)
            let chunk = makePeriodicData(count: len, startOffset: resolved.start, mul: 23, add: 11)
            let shouldGate = resolved.start == prefixTargetOff && len > 65_536 && prefixPauseOnce.withValue { flag in
                let cur = flag
                flag = false
                return cur
            }
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(boundaryVideoSize)",
                    "content-length": "\(len)",
                ],
                AsyncThrowingStream { cont in
                    if shouldGate {
                        Task {
                            cont.yield(chunk.prefix(65_536))
                            prefixPausedAt64K.withValue { $0 = true }
                            await prefixGate.enterAndWaitIfClosed()
                            cont.yield(chunk.dropFirst(65_536))
                            cont.finish()
                        }
                    } else {
                        cont.yield(chunk)
                        cont.finish()
                    }
                }
            )
        }
        let prefixReg = StreamSourceRegistration(
            accountHash: "acctVid",
            trackId: "oversized-prefix-wake",
            remoteURL: URL(string: "https://cdn.example.invalid/prefix-wake.mp4")!,
            cacheDestinationURL: await quotaStore.cacheFileURL(trackId: "oversized-prefix-wake", originalFileName: "prefix-wake.mp4"),
            expectedSize: boundaryVideoSize,
            fileName: "prefix-wake.mp4",
            cacheLimitBytes: quotaLimit,
            cacheThreads: 1
        )
        let prefixSession = try await MediaCacheSession(
            registration: prefixReg,
            cacheStore: quotaStore,
            semaphore: sem,
            fetcher: prefixEvictFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        _ = try prefixSession.applyUpstreamMetadata(totalSize: boundaryVideoSize, supportsRange: true, validator: nil)
        prefixSession.attachReader(initialOffset: prefixTargetOff)
        let firstPrefix = try await prefixSession.readThroughSession(at: prefixTargetOff, maxLength: 65_536, windowCapEnd: prefixTargetOff + 65_536)
        #expect(firstPrefix.count == 65_536)
        let pauseAt64KDeadline = ContinuousClock.now + .seconds(5)
        while !prefixPausedAt64K.withValue({ $0 }) && ContinuousClock.now < pauseAt64KDeadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        // Move playhead to block 9 and write blocks 2..9 (8 blocks) so block 1 is evicted while [4 MiB, 4.5 MiB) is still in-flight!
        prefixSession.attachReader(initialOffset: 9 * 4 * 1024 * 1024)
        let eightOtherBlocks = 8 * 4 * 1024 * 1024
        try prefixSession.recordDirectStreamChunk(
            makePeriodicData(count: eightOtherBlocks, startOffset: 2 * 4 * 1024 * 1024, mul: 23, add: 11),
            at: 2 * 4 * 1024 * 1024
        )
        #expect(try prefixSession.readCachedImmediate(at: prefixTargetOff, maxLength: 4096) == nil)
        let parkedBlockOneTask = Task<Data, Error> {
            try await prefixSession.readThroughSession(at: prefixTargetOff, maxLength: 65_536, windowCapEnd: prefixTargetOff + 65_536)
        }
        let prefixParkDeadline = ContinuousClock.now + .seconds(5)
        while prefixSession.parkedWaiterCount < 1 && ContinuousClock.now < prefixParkDeadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        #expect(prefixSession.parkedWaiterCount >= 1)
        await prefixGate.open()
        let recoveredBlockOne = try await parkedBlockOneTask.value
        #expect(recoveredBlockOne.count == 65_536)
        #expect(recoveredBlockOne[0] == periodicByte(at: prefixTargetOff, mul: 23, add: 11))
        #expect(recoveredBlockOne[recoveredBlockOne.count / 2] == periodicByte(at: prefixTargetOff + UInt64(recoveredBlockOne.count / 2), mul: 23, add: 11))
        #expect(recoveredBlockOne[recoveredBlockOne.count - 1] == periodicByte(at: prefixTargetOff + UInt64(recoveredBlockOne.count - 1), mul: 23, add: 11))
        prefixSession.detachReader()
        prefixSession.detachReader()
        prefixSession.revokeAndCancelAll()

        // ABA race: idle-purged cancelled slice's defer MUST NOT delete a newly re-attached reader's inFlightSlices[slice] entry
        let abaCancelGate = CoreAsyncGate()
        let abaExitGate = CoreAsyncGate()
        let abaFirstEntered = LockedBox(false)
        let abaOnce = LockedBox(true)
        let abaFetcher = MockUpstreamFetcher { _, rangeHdr in
            let parsed = try #require(RangeHeaderValidator.parseRequestRange(rangeHdr))
            let resolved = try #require(parsed.resolve(totalLength: boundaryVideoSize))
            let len = Int(resolved.end - resolved.start + 1)
            let chunk = makePeriodicData(count: len, startOffset: resolved.start, mul: 17, add: 3)
            let isFirstUrgent = resolved.start == 0 && abaOnce.withValue { flag in
                let cur = flag
                flag = false
                return cur
            }
            if isFirstUrgent {
                abaFirstEntered.withValue { $0 = true }
                await abaCancelGate.enterAndWaitIfClosed()
                throw CancellationError()
            }
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(boundaryVideoSize)",
                    "content-length": "\(len)",
                ],
                AsyncThrowingStream { cont in
                    if resolved.start == 0 {
                        Task {
                            await abaExitGate.enterAndWaitIfClosed()
                            cont.yield(chunk)
                            cont.finish()
                        }
                    } else {
                        cont.yield(chunk)
                        cont.finish()
                    }
                }
            )
        }
        let abaSem = GlobalTransferSemaphore(maxPermits: 4)
        let abaSession = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctVid",
                trackId: "oversized-aba-slice",
                remoteURL: URL(string: "https://cdn.example.invalid/aba-slice.mp4")!,
                cacheDestinationURL: await quotaStore.cacheFileURL(trackId: "oversized-aba-slice", originalFileName: "aba-slice.mp4"),
                expectedSize: boundaryVideoSize,
                fileName: "aba-slice.mp4",
                cacheLimitBytes: quotaLimit,
                cacheThreads: 1
            ),
            cacheStore: quotaStore,
            semaphore: abaSem,
            fetcher: abaFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        _ = try abaSession.applyUpstreamMetadata(totalSize: boundaryVideoSize, supportsRange: true, validator: nil)
        abaSession.attachReader(initialOffset: 0)
        let abaRead1 = Task<Data, Error> {
            try await abaSession.readThroughSession(at: 0, maxLength: 65_536, windowCapEnd: 65_536)
        }
        let abaEnterDeadline = ContinuousClock.now + .seconds(5)
        while !abaFirstEntered.withValue({ $0 }) && ContinuousClock.now < abaEnterDeadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        abaRead1.cancel()
        abaSession.detachReader() // Purges oversized pool & clears inFlightSlices while Task1 is still suspended at abaCancelGate
        // Immediately re-attach Reader 2 at offset 0 (same [0, 524_288) ByteInterval key!)
        abaSession.attachReader(initialOffset: 0)
        let abaRead2 = Task<Data, Error> {
            try await abaSession.readThroughSession(at: 0, maxLength: 65_536, windowCapEnd: 65_536)
        }
        let abaParkDeadline = ContinuousClock.now + .seconds(5)
        while abaSession.parkedWaiterCount < 1 && ContinuousClock.now < abaParkDeadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        await abaExitGate.waitUntilEntered()
        // Let stale Task1 exit its defer BEFORE Task2 delivers bytes: Task2 MUST remain in inFlightSlices!
        await abaCancelGate.open()
        let abaStaleUnwindDeadline = ContinuousClock.now + .seconds(5)
        while await abaSem.activePermits > 1 && ContinuousClock.now < abaStaleUnwindDeadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        await Task.yield()
        #expect(await abaSem.activePermits == 1)
        #expect(abaSession.hasInFlightTransferWork == true)
        await abaExitGate.open()
        let abaRecovered = try await abaRead2.value
        #expect(abaRecovered.count == 65_536)
        #expect(abaRecovered[0] == periodicByte(at: 0, mul: 17, add: 3))
        abaSession.detachReader()
        abaSession.revokeAndCancelAll()

        // HTTP proxy on oversized block pool MUST NOT take reader-less serveFromSessionCacheIfSatisfied fast path and truncate 206 on mid-response block eviction
        let proxyOversized = try StreamProxyServer(semaphore: sem, fetcher: boundaryFetcher)
        let proxyOversizedURL = await proxyOversized.registerSource(
            StreamSourceRegistration(
                token: "tok-oversized-proxy",
                accountHash: "acctVid",
                trackId: "oversized-proxy-video",
                remoteURL: URL(string: "https://cdn.example.invalid/proxy-concert.mp4")!,
                cacheDestinationURL: await quotaStore.cacheFileURL(trackId: "oversized-proxy-video", originalFileName: "proxy-concert.mp4"),
                expectedSize: boundaryVideoSize,
                fileName: "proxy-concert.mp4",
                cacheLimitBytes: quotaLimit,
                cacheThreads: 3
            ),
            cacheStore: quotaStore
        )
        let twoBlockLen = 8_388_608
        let proxySessDir = await quotaStore.sessionDirectoryURL(for: "oversized-proxy-video")
        let proxyBlock1URL = proxySessDir.appendingPathComponent("block-000001.bin", isDirectory: false)
        // Hold one slow client open so activeReaderCount >= 1 prevents detachReader() from purging cached blocks after warmReq
        var holdPaused = try await openPausedRangeSocket(url: proxyOversizedURL, rangeSpec: "bytes=0-4194303", initialBodyBytesToRead: 4096)
        defer { if holdPaused.fd >= 0 { Darwin.close(holdPaused.fd) } }

        var warmReq = URLRequest(url: proxyOversizedURL)
        warmReq.setValue("bytes=0-\(twoBlockLen - 1)", forHTTPHeaderField: "Range")
        let (warmBody, warmResp) = try await URLSession.shared.data(for: warmReq)
        #expect((warmResp as? HTTPURLResponse)?.statusCode == 206)
        #expect(warmBody.count == twoBlockLen)
        #expect(FileManager.default.fileExists(atPath: proxyBlock1URL.path))

        // Start c1 for [0, 8 MiB) while BOTH block 0 & block 1 are cached, pause c1 inside block 0, then evict block 1 via blocks 2..9
        var c1Paused = try await openPausedRangeSocket(url: proxyOversizedURL, rangeSpec: "bytes=0-\(twoBlockLen - 1)", initialBodyBytesToRead: 32_768)
        defer { if c1Paused.fd >= 0 { Darwin.close(c1Paused.fd) } }
        #expect(c1Paused.headerText.hasPrefix("HTTP/1.1 206"))
        #expect(c1Paused.headerText.lowercased().contains("content-length: \(twoBlockLen)"))
        try await Task.sleep(for: .milliseconds(80))

        for blk in 2..<10 {
            let off = UInt64(blk) * (4 * 1024 * 1024)
            var r = URLRequest(url: proxyOversizedURL)
            r.setValue("bytes=\(off)-\(off + 65_535)", forHTTPHeaderField: "Range")
            let (d, resp) = try await URLSession.shared.data(for: r)
            #expect((resp as? HTTPURLResponse)?.statusCode == 206)
            #expect(d.count == 65_536)
            #expect(d[0] == periodicByte(at: off, mul: 19, add: 5))
            #expect(d[32_768] == periodicByte(at: off + 32_768, mul: 19, add: 5))
            #expect(d[65_535] == periodicByte(at: off + 65_535, mul: 19, add: 5))
        }
        #expect(!FileManager.default.fileExists(atPath: proxyBlock1URL.path))

        // Drain c1 to EOF: reader-attached readThroughSession MUST seamlessly refetch evicted block 1 and deliver all 8 MiB
        let c1FullBody = try await drainSocketRemaining(fd: c1Paused.fd, prefix: c1Paused.bodyPrefix)
        Darwin.close(c1Paused.fd)
        c1Paused.fd = -1
        #expect(c1FullBody.count == twoBlockLen)
        #expect(c1FullBody[0] == periodicByte(at: 0, mul: 19, add: 5))
        #expect(c1FullBody[4_194_304] == periodicByte(at: 4_194_304, mul: 19, add: 5))
        #expect(c1FullBody[6_291_456] == periodicByte(at: 6_291_456, mul: 19, add: 5))
        #expect(c1FullBody[twoBlockLen - 1] == periodicByte(at: UInt64(twoBlockLen - 1), mul: 19, add: 5))
        Darwin.close(holdPaused.fd)
        holdPaused.fd = -1
        await proxyOversized.shutdown()

        vidSession.detachReader()
        vidSession.revokeAndCancelAll()
        #expect(await quotaStore.existingCachedFile(trackId: "music-keep") != nil)
    }

    @Test
    func mediaCacheSessionPromotionRaceLengthlessStreamStaleEvictionOddLeaseAndPoolMetrics() async throws {
        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent("cloudtune-boost-core-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)

        // 1) Concurrent reader loop + completion promotion race (storageRWLock & isPromoting guard)
        let raceCacheStore = try CacheStore(cacheDirectory: root.appendingPathComponent("race-cache", isDirectory: true))
        let raceAsset = makePeriodicData(count: 1_572_864, mul: 31, add: 7)
        let raceFetcher = MockUpstreamFetcher { _, rangeHdr in
            let parsed = rangeHdr.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: UInt64(raceAsset.count))
                ?? (start: 0, end: UInt64(raceAsset.count - 1))
            let slice = raceAsset.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(raceAsset.count)",
                    "content-length": "\(slice.count)"
                ],
                AsyncThrowingStream { cont in
                    let _ = Task<Void, Never> {
                        var off = 0
                        while off < slice.count {
                            let end = min(slice.count, off + 65_536)
                            cont.yield(slice.subdata(in: off..<end))
                            off = end
                            try? await Task.sleep(for: .milliseconds(2))
                        }
                        cont.finish()
                    }
                }
            )
        }
        let raceSem = GlobalTransferSemaphore(maxPermits: 8)
        let raceReg = StreamSourceRegistration(
            accountHash: "acctRace",
            trackId: "track-race",
            remoteURL: URL(string: "https://cdn.example.invalid/race.flac")!,
            cacheDestinationURL: await raceCacheStore.cacheFileURL(trackId: "track-race", originalFileName: "race.flac"),
            expectedSize: UInt64(raceAsset.count),
            fileName: "race.flac",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 6
        )
        let raceSession = try await MediaCacheSession(
            registration: raceReg,
            cacheStore: raceCacheStore,
            semaphore: raceSem,
            fetcher: raceFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        try await withThrowingTaskGroup(of: Data.self) { group in
            for _ in 0..<4 {
                group.addTask {
                    raceSession.attachReader(initialOffset: 0)
                    defer { raceSession.detachReader() }
                    var acc = Data()
                    acc.reserveCapacity(raceAsset.count)
                    var off: UInt64 = 0
                    while off < UInt64(raceAsset.count) {
                        let chunk = try await raceSession.readThroughSession(
                            at: off,
                            maxLength: 32_768,
                            windowCapEnd: UInt64(raceAsset.count)
                        )
                        if chunk.isEmpty { break }
                        acc.append(chunk)
                        off += UInt64(chunk.count)
                    }
                    return acc
                }
            }
            for try await collected in group {
                #expect(collected == raceAsset)
            }
        }
        let racePromoDeadline = ContinuousClock.now + .seconds(10)
        while await raceCacheStore.existingCachedFile(trackId: "track-race") == nil && ContinuousClock.now < racePromoDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        let promotedRaceURL = try #require(await raceCacheStore.existingCachedFile(trackId: "track-race"))
        #expect(try Data(contentsOf: promotedRaceURL) == raceAsset)
        let postPromoSlice = try raceSession.readCachedImmediate(at: 524_288, maxLength: 4096)
        #expect(postPromoSlice == raceAsset.subdata(in: 524_288..<(524_288 + 4096)))
        raceSession.revokeAndCancelAll()

        // 2) Unknown-length (no Content-Length) 200 OK EOF wakes suspended reader & promotes to CacheStore
        let unknownAsset = Data((0..<180_000).map { UInt8(($0 * 19 + 5) & 0xFF) })
        let unknownFetcher = MockUpstreamFetcher { _, _ in
            (
                200,
                [:], // No Content-Length / Accept-Ranges
                AsyncThrowingStream { cont in
                    let _ = Task<Void, Never> {
                        cont.yield(unknownAsset.prefix(90_000))
                        try? await Task.sleep(for: .milliseconds(25))
                        cont.yield(unknownAsset.suffix(90_000))
                        try? await Task.sleep(for: .milliseconds(25))
                        cont.finish()
                    }
                }
            )
        }
        let unknownStore = try CacheStore(cacheDirectory: root.appendingPathComponent("unknown-cache", isDirectory: true))
        let unknownReg = StreamSourceRegistration(
            accountHash: "acctUnk",
            trackId: "track-unknown-len",
            remoteURL: URL(string: "https://cdn.example.invalid/live.mp3")!,
            cacheDestinationURL: await unknownStore.cacheFileURL(trackId: "track-unknown-len", originalFileName: "live.mp3"),
            expectedSize: 0,
            fileName: "live.mp3",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 2
        )
        let unknownSession = try await MediaCacheSession(
            registration: unknownReg,
            cacheStore: unknownStore,
            semaphore: raceSem,
            fetcher: unknownFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        unknownSession.attachReader(initialOffset: 0)
        var readUnknown = Data()
        var unkCursor: UInt64 = 0
        while true {
            let chunk = try await unknownSession.readThroughSession(at: unkCursor, maxLength: 65_536)
            if chunk.isEmpty { break }
            readUnknown.append(chunk)
            unkCursor += UInt64(chunk.count)
        }
        unknownSession.detachReader()
        #expect(readUnknown == unknownAsset)
        let unkPromoDeadline = ContinuousClock.now + .seconds(5)
        while await unknownStore.existingCachedFile(trackId: "track-unknown-len") == nil && ContinuousClock.now < unkPromoDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(await unknownStore.existingCachedFile(trackId: "track-unknown-len") != nil)
        unknownSession.revokeAndCancelAll()

        // 3) Stale MediaCacheSession recovery after CacheStore quota evicts .sessions/<trackId>/
        let evictStore = try CacheStore(cacheDirectory: root.appendingPathComponent("evict-cache", isDirectory: true))
        let server = try StreamProxyServer(semaphore: raceSem, fetcher: raceFetcher)
        let staleReg = StreamSourceRegistration(
            token: "tok-stale",
            accountHash: "acctStale",
            trackId: "track-stale",
            remoteURL: URL(string: "https://cdn.example.invalid/stale.flac")!,
            cacheDestinationURL: await evictStore.cacheFileURL(trackId: "track-stale", originalFileName: "stale.flac"),
            expectedSize: UInt64(raceAsset.count),
            fileName: "stale.flac",
            cacheLimitBytes: 2 * 1024 * 1024,
            cacheThreads: 2
        )
        let s1 = try await server.obtainOrCreateSession(for: staleReg, cacheStore: evictStore)
        try s1.recordDirectStreamChunk(Data(repeating: 0xAA, count: 65_536), at: 0)
        await evictStore.markSessionInactive(trackId: "track-stale", allocatedBytes: 65_536)
        // Force quota eviction of inactive .sessions/track-stale
        _ = await evictStore.reserveSessionBytes(
            trackId: "other-active",
            allocatedBytes: 2 * 1024 * 1024,
            limitBytes: 2 * 1024 * 1024,
            countsTowardQuota: true
        )
        #expect(!s1.hasValidBackingOnDisk)
        let s2 = try await server.obtainOrCreateSession(for: staleReg, cacheStore: evictStore)
        #expect(s2 !== s1)
        #expect(s1.isSessionRevoked)
        #expect(s2.hasValidBackingOnDisk)
        s2.revokeAndCancelAll()
        await server.shutdown()

        // 4) Odd-size (3_145_731 B) DynamicLeaseCoordinator work-stealing + URLSession pool transaction metrics
        let oddAsset = makePeriodicData(count: 3_145_731, mul: 43, add: 9)
        let baselineMetrics = URLSessionUpstreamStreamFetcher.connectionMetricsSnapshot()
        let loopback = try OneShotLoopbackServer { reqText in
            let parsed = reqText
                .split(separator: "\r\n")
                .first { $0.lowercased().hasPrefix("range:") }
                .flatMap { line -> ParsedByteRange? in
                    let raw = line.dropFirst("range:".count).trimmingCharacters(in: .whitespaces)
                    return RangeHeaderValidator.parseRequestRange(raw)
                }
            let resolved = parsed?.resolve(totalLength: UInt64(oddAsset.count))
                ?? (start: 0, end: UInt64(oddAsset.count - 1))
            let slice = oddAsset.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
            let hdr = "HTTP/1.1 206 Partial Content\r\nAccept-Ranges: bytes\r\nContent-Range: bytes \(resolved.start)-\(resolved.end)/\(oddAsset.count)\r\nContent-Length: \(slice.count)\r\nConnection: close\r\n\r\n"
            var resp = Data(hdr.utf8)
            resp.append(slice)
            return resp
        }
        defer { loopback.close() }

        let realPoolFetcher = URLSessionUpstreamStreamFetcher()
        let oddEngine = TransferEngine(
            semaphore: GlobalTransferSemaphore(maxPermits: 12),
            fetcher: realPoolFetcher
        ) { _ in
            URL(string: "http://127.0.0.1:\(loopback.port)/odd.flac")!
        }
        let accountStore = try AccountScopedStore(rootDirectory: root.appendingPathComponent("acct-odd", isDirectory: true))
        let exportDir = root.appendingPathComponent("exported-odd", isDirectory: true)
        try FileManager.default.createDirectory(at: exportDir, withIntermediateDirectories: true)
        let oddTrack = TrackSummary(
            id: "odd-track",
            name: "odd.flac",
            folderPath: "/Music",
            sizeBytes: UInt64(oddAsset.count)
        )
        _ = try await oddEngine.enqueueExportDownload(
            accountId: "user-odd",
            track: oddTrack,
            relativeExportSubpath: "odd.flac",
            parallelThreads: 6,
            explicitDirectoryURL: exportDir,
            accountStore: accountStore
        )
        let exportedOddFile = exportDir.appendingPathComponent("odd.flac")
        let oddDeadline = ContinuousClock.now + .seconds(10)
        while !FileManager.default.fileExists(atPath: exportedOddFile.path) && ContinuousClock.now < oddDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        #expect(try Data(contentsOf: exportedOddFile) == oddAsset)
        let metrics = URLSessionUpstreamStreamFetcher.connectionMetricsSnapshot()
        let deltaTx = (metrics.reusedConnectionCount + metrics.freshConnectionCount) -
            (baselineMetrics.reusedConnectionCount + baselineMetrics.freshConnectionCount)
        #expect(deltaTx >= 2)
    }


    @Test
    func storageEpochIsolationStagedExportRollbackSizeConflictSparseQuotaIdleOversizedAndPrefetchDeactivation() async throws {
        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent("cloudtune-fix10-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)

        // 1) Storage epoch isolation: stale concurrent v1 slice MUST NOT write or register intervals after v2 ETag reset
        let v1Asset = Data(repeating: 0x11, count: 1_200_000)
        let v2Asset = makePeriodicData(count: 1_200_000, mul: 37, add: 13)
        let useV2Box = LockedBox(false)
        let v1SliceGate = CoreAsyncGate()
        let v1EnteredBox = LockedBox(false)
        let epochStore = try CacheStore(cacheDirectory: root.appendingPathComponent("epoch-cache", isDirectory: true))
        let epochSem = GlobalTransferSemaphore(maxPermits: 8)
        let epochFetcher = MockUpstreamFetcher { _, rangeHdr in
            let parsed = rangeHdr.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let isV2 = useV2Box.withValue { $0 }
            let sourceData = isV2 ? v2Asset : v1Asset
            let etag = isV2 ? "\"v2\"" : "\"v1\""
            let resolved = parsed?.resolve(totalLength: UInt64(sourceData.count))
                ?? (start: 0, end: UInt64(sourceData.count - 1))
            let slice = sourceData.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
            if !isV2 && resolved.start == 0 && slice.count > 1 {
                return (
                    206,
                    [
                        "content-range": "bytes \(resolved.start)-\(resolved.end)/\(sourceData.count)",
                        "content-length": "\(slice.count)",
                        "etag": etag
                    ],
                    AsyncThrowingStream { cont in
                        let _ = Task<Void, Never> {
                            cont.yield(slice.prefix(65_536))
                            v1EnteredBox.withValue { $0 = true }
                            await v1SliceGate.enterAndWaitIfClosed()
                            cont.yield(slice.dropFirst(65_536))
                            cont.finish()
                        }
                    }
                )
            }
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(sourceData.count)",
                    "content-length": "\(slice.count)",
                    "etag": etag
                ],
                AsyncThrowingStream { cont in
                    cont.yield(slice)
                    cont.finish()
                }
            )
        }
        let epochReg = StreamSourceRegistration(
            accountHash: "acctEpoch",
            trackId: "track-epoch",
            remoteURL: URL(string: "https://cdn.example.invalid/epoch.flac")!,
            cacheDestinationURL: await epochStore.cacheFileURL(trackId: "track-epoch", originalFileName: "epoch.flac"),
            expectedSize: UInt64(v2Asset.count),
            fileName: "epoch.flac",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 1
        )
        let epochSession = try await MediaCacheSession(
            registration: epochReg,
            cacheStore: epochStore,
            semaphore: epochSem,
            fetcher: epochFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        epochSession.attachReader(initialOffset: 0)
        let headTask = Task<Data, Error> {
            try await epochSession.readThroughSession(at: 0, maxLength: 65_536)
        }
        _ = try await headTask.value
        let v1EnterDeadline = ContinuousClock.now + .seconds(5)
        while !v1EnteredBox.withValue({ $0 }) && ContinuousClock.now < v1EnterDeadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        let oldEpoch = epochSession.currentStorageEpoch
        // Switch upstream to v2; reading offset 600_000 triggers v2 ETag reset while v1 [0, 524288) slice is still paused mid-body!
        useV2Box.withValue { $0 = true }
        let midChunk = try await epochSession.readThroughSession(at: 600_000, maxLength: 65_536)
        #expect(midChunk == v2Asset.subdata(in: 600_000..<665_536))
        #expect(epochSession.currentStorageEpoch > oldEpoch)
        // Direct stale-epoch write MUST throw and leave intervals untouched
        #expect(throws: Error.self) {
            try epochSession.recordDirectStreamChunk(Data(repeating: 0xEE, count: 4096), at: 200_000, expectedEpoch: oldEpoch)
        }
        #expect(!epochSession.hasCachedSpan(start: 200_000, endExclusive: 204_096))
        // Release paused v1 slice: it catches StaleStorageEpochError, restarts from 0 against v2, and completes pure v2!
        await v1SliceGate.open()
        var fullV2Read = Data()
        var readCur: UInt64 = 0
        while readCur < UInt64(v2Asset.count) {
            let ch = try await epochSession.readThroughSession(at: readCur, maxLength: 131_072)
            if ch.isEmpty { break }
            fullV2Read.append(ch)
            readCur += UInt64(ch.count)
        }
        epochSession.detachReader()
        #expect(fullV2Read == v2Asset)
        let v2PromoDeadline = ContinuousClock.now + .seconds(5)
        while await epochStore.existingCachedFile(trackId: "track-epoch") == nil && ContinuousClock.now < v2PromoDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        let promotedEpochURL = try #require(await epochStore.existingCachedFile(trackId: "track-epoch"))
        #expect(try Data(contentsOf: promotedEpochURL) == v2Asset)
        epochSession.revokeAndCancelAll()

        // 2) Single-file staged export failure (target is directory OR immutable file) MUST preserve partURLs[0]
        let expStore = try AccountScopedStore(rootDirectory: root.appendingPathComponent("acct-exp", isDirectory: true))
        let stagingDir = root.appendingPathComponent("staging-exp", isDirectory: true)
        let exportDestDir = root.appendingPathComponent("dest-exp", isDirectory: true)
        try FileManager.default.createDirectory(at: stagingDir, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: exportDestDir, withIntermediateDirectories: true)
        let stagedSingle = stagingDir.appendingPathComponent("single-complete.part")
        let stagedBytes = Data((0..<98_304).map { UInt8(($0 * 7 + 1) & 0xFF) })
        try stagedBytes.write(to: stagedSingle, options: .atomic)
        // Colliding directory at target leaf forces export failure
        let collidingDir = exportDestDir.appendingPathComponent("song.flac", isDirectory: true)
        try FileManager.default.createDirectory(at: collidingDir, withIntermediateDirectories: true)
        await #expect(throws: Error.self) {
            _ = try await expStore.exportStagedParts(
                partURLs: [stagedSingle],
                expectedTotalBytes: UInt64(stagedBytes.count),
                relativeSubpath: "song.flac",
                explicitDirectoryURL: exportDestDir,
                consumeSingleStagedFile: true,
                for: "acct-exp-user"
            )
        }
        #expect(FileManager.default.fileExists(atPath: stagedSingle.path))
        #expect(try Data(contentsOf: stagedSingle) == stagedBytes)
        // Also test UF_IMMUTABLE existing target file causing replaceItemAt to throw
        let lockedLeaf = exportDestDir.appendingPathComponent("locked.flac", isDirectory: false)
        try Data("old".utf8).write(to: lockedLeaf)
        _ = Darwin.chflags(lockedLeaf.path, UInt32(UF_IMMUTABLE))
        defer { _ = Darwin.chflags(lockedLeaf.path, 0) }
        await #expect(throws: Error.self) {
            _ = try await expStore.exportStagedParts(
                partURLs: [stagedSingle],
                expectedTotalBytes: UInt64(stagedBytes.count),
                relativeSubpath: "locked.flac",
                explicitDirectoryURL: exportDestDir,
                consumeSingleStagedFile: true,
                for: "acct-exp-user"
            )
        }
        #expect(FileManager.default.fileExists(atPath: stagedSingle.path))
        #expect(try Data(contentsOf: stagedSingle) == stagedBytes)

        // 3) Persisted resume & updateRegistration with conflicting expectedSize resets stale intervals/payload and re-probes
        let conflictStore = try CacheStore(cacheDirectory: root.appendingPathComponent("conflict-cache", isDirectory: true))
        let oldConflictDir = await conflictStore.markSessionActive(trackId: "track-size-chg", countsTowardQuota: true)
        try FileManager.default.createDirectory(at: oldConflictDir, withIntermediateDirectories: true)
        try Data(repeating: 0x99, count: 131_072).write(to: oldConflictDir.appendingPathComponent("payload.part"))
        var staleSpans = DisjointByteIntervals()
        staleSpans.insert(start: 0, endExclusive: 131_072)
        let staleMeta = MediaCacheSessionMetadata(
            trackId: "track-size-chg",
            fileName: "remaster.flac",
            totalSize: 1_100_000,
            supportsRange: true,
            validator: AssetVersionValidator(etag: "\"old-size\"", lastModified: nil),
            lastAccessedMs: 10,
            countsTowardQuota: true,
            isOversizedBlockPool: false,
            intervals: staleSpans
        )
        try JSONEncoder().encode(staleMeta).write(to: oldConflictDir.appendingPathComponent("session.json"))
        let newSizedAsset = makePeriodicData(count: 1_350_000, mul: 23, add: 5)
        let sizeProbeCount = LockedBox(0)
        let sizeFetcher = MockUpstreamFetcher { _, rangeHdr in
            if rangeHdr == "bytes=0-0" {
                sizeProbeCount.withValue { $0 += 1 }
            }
            let parsed = rangeHdr.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: UInt64(newSizedAsset.count))
                ?? (start: 0, end: UInt64(newSizedAsset.count - 1))
            let slice = newSizedAsset.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(newSizedAsset.count)",
                    "content-length": "\(slice.count)",
                    "etag": "\"new-size\""
                ],
                AsyncThrowingStream { cont in
                    cont.yield(slice)
                    cont.finish()
                }
            )
        }
        let newSizeReg = StreamSourceRegistration(
            accountHash: "acctChg",
            trackId: "track-size-chg",
            remoteURL: URL(string: "https://cdn.example.invalid/remaster-v2.flac")!,
            cacheDestinationURL: await conflictStore.cacheFileURL(trackId: "track-size-chg", originalFileName: "remaster.flac"),
            expectedSize: UInt64(newSizedAsset.count),
            fileName: "remaster.flac",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 4
        )
        let resumedChgSession = try await MediaCacheSession(
            registration: newSizeReg,
            cacheStore: conflictStore,
            semaphore: epochSem,
            fetcher: sizeFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        #expect(resumedChgSession.currentCoveredIntervals.isEmpty)
        #expect(resumedChgSession.knownTotalSize == nil)
        try await resumedChgSession.ensureMetadataProbed()
        #expect(sizeProbeCount.withValue { $0 } == 1)
        #expect(resumedChgSession.knownTotalSize == UInt64(newSizedAsset.count))
        try resumedChgSession.recordDirectStreamChunk(Data(repeating: 0x77, count: 32_768), at: 0, expectedEpoch: resumedChgSession.currentStorageEpoch)
        #expect(!resumedChgSession.currentCoveredIntervals.isEmpty)
        // Now trigger updateRegistration with a third expectedSize -> must wipe intervals & force re-probe!
        let thirdReg = StreamSourceRegistration(
            accountHash: "acctChg",
            trackId: "track-size-chg",
            remoteURL: URL(string: "https://cdn.example.invalid/remaster-v3.flac")!,
            cacheDestinationURL: await conflictStore.cacheFileURL(trackId: "track-size-chg", originalFileName: "remaster.flac"),
            expectedSize: 1_500_000,
            fileName: "remaster.flac",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 4
        )
        resumedChgSession.updateRegistration(thirdReg)
        #expect(resumedChgSession.currentCoveredIntervals.isEmpty)
        #expect(resumedChgSession.knownTotalSize == nil)
        #expect(resumedChgSession.knownSupportsRange == nil)
        resumedChgSession.revokeAndCancelAll()

        // 4) StreamProxyServer direct 200 OK without Content-Length omits Content-Length, sends Connection: close, and never corrupts framing when actual bytes != expectedSize
        let actualBody = Data((0..<74_500).map { UInt8(($0 * 11 + 3) & 0xFF) })
        let clLessFetcher = MockUpstreamFetcher { _, _ in
            (
                200,
                [:], // Missing Content-Length!
                AsyncThrowingStream { cont in
                    cont.yield(actualBody.prefix(30_000))
                    cont.yield(actualBody.dropFirst(30_000))
                    cont.finish()
                }
            )
        }
        let clLessStore = try CacheStore(cacheDirectory: root.appendingPathComponent("clless-cache", isDirectory: true))
        let clLessProxy = try StreamProxyServer(semaphore: epochSem, fetcher: clLessFetcher)
        let clLessURL = await clLessProxy.registerSource(
            StreamSourceRegistration(
                token: "tok-clless",
                accountHash: "acctCl",
                trackId: "track-clless",
                remoteURL: URL(string: "https://cdn.example.invalid/clless.mp3")!,
                cacheDestinationURL: await clLessStore.cacheFileURL(trackId: "track-clless", originalFileName: "clless.mp3"),
                expectedSize: 120_000, // Stale library size != 74_500!
                fileName: "clless.mp3",
                cacheLimitBytes: 64 * 1024 * 1024,
                cacheThreads: 2
            ),
            cacheStore: clLessStore
        )
        let rawWire = try await fetchRawHTTPWireResponse(url: clLessURL)
        let headerSep = try #require(rawWire.range(of: Data("\r\n\r\n".utf8)))
        let headerString = String(decoding: rawWire[..<headerSep.lowerBound], as: UTF8.self).lowercased()
        let wireBody = rawWire.subdata(in: headerSep.upperBound..<rawWire.count)
        #expect(headerString.contains("200 ok"))
        #expect(!headerString.contains("content-length:"))
        #expect(headerString.contains("connection: close"))
        #expect(wireBody == actualBody)
        await clLessProxy.shutdown()

        // 5) Sparse payload.part restart scan charges intervals.totalCoveredBytes (not logical st_size) + purges idle oversized pool
        let sparseCacheDir = root.appendingPathComponent("sparse-cache", isDirectory: true)
        do {
            let storeInit = try CacheStore(cacheDirectory: sparseCacheDir)
            let songURL = await storeInit.cacheFileURL(trackId: "keep-song", originalFileName: "keep.flac")
            let songData = Data(repeating: 0x5A, count: 2_000_000)
            try songData.write(to: songURL)
            _ = try await storeInit.recordCompletedFile(trackId: "keep-song", fileURL: songURL, sizeBytes: UInt64(songData.count), limitBytes: 10 * 1024 * 1024)

            let sparseDir = await storeInit.markSessionActive(trackId: "sparse-m4a", countsTowardQuota: true)
            try FileManager.default.createDirectory(at: sparseDir, withIntermediateDirectories: true)
            let sparsePayload = sparseDir.appendingPathComponent("payload.part")
            FileManager.default.createFile(atPath: sparsePayload.path, contents: nil)
            let fh = try FileHandle(forUpdating: sparsePayload)
            try fh.write(contentsOf: Data(repeating: 0x21, count: 65_536))
            try fh.seek(toOffset: 30 * 1024 * 1024) // 30 MiB sparse jump!
            try fh.write(contentsOf: Data(repeating: 0x22, count: 65_536))
            try fh.close()
            var sparseIntervals = DisjointByteIntervals()
            sparseIntervals.insert(start: 0, endExclusive: 65_536)
            sparseIntervals.insert(start: 30 * 1024 * 1024, endExclusive: 30 * 1024 * 1024 + 65_536)
            let sparseMeta = MediaCacheSessionMetadata(
                trackId: "sparse-m4a",
                fileName: "sparse.m4a",
                totalSize: 30 * 1024 * 1024 + 65_536,
                supportsRange: true,
                validator: nil,
                lastAccessedMs: 500,
                countsTowardQuota: true,
                isOversizedBlockPool: false,
                intervals: sparseIntervals
            )
            try JSONEncoder().encode(sparseMeta).write(to: sparseDir.appendingPathComponent("session.json"))

            // Seed an orphaned oversized video session on disk before restart
            let overDir = await storeInit.markSessionActive(trackId: "idle-big-vid", countsTowardQuota: false)
            try FileManager.default.createDirectory(at: overDir, withIntermediateDirectories: true)
            try Data(repeating: 0x33, count: 262_144).write(to: overDir.appendingPathComponent("block-000000.bin"))
            let overMeta = MediaCacheSessionMetadata(
                trackId: "idle-big-vid",
                fileName: "movie.mp4",
                totalSize: 500 * 1024 * 1024,
                supportsRange: true,
                validator: nil,
                lastAccessedMs: 500,
                countsTowardQuota: false,
                isOversizedBlockPool: true,
                intervals: DisjointByteIntervals(intervals: [ByteInterval(start: 0, endExclusive: 262_144)])
            )
            try JSONEncoder().encode(overMeta).write(to: overDir.appendingPathComponent("session.json"))
        }
        let restartedStore = try CacheStore(cacheDirectory: sparseCacheDir)
        #expect(await restartedStore.usageBytes() == UInt64(2_000_000 + 131_072))
        let idleVidDir = await restartedStore.sessionDirectoryURL(for: "idle-big-vid")
        #expect(!FileManager.default.fileExists(atPath: idleVidDir.path))
        _ = try await restartedStore.pruneToLimit(limitBytes: 8 * 1024 * 1024)
        #expect(await restartedStore.existingCachedFile(trackId: "keep-song") != nil)

        // 6) Oversized video session detachReader keeps blocks warm during brief reconnect grace window (and reuses on re-attach),
        // then deletes 4 MiB block-*.bin files & session dir once grace expires (or immediately on revokeAndCancelAll).
        let liveVidSession = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctVid2",
                trackId: "live-big-vid",
                remoteURL: URL(string: "https://cdn.example.invalid/live.mp4")!,
                cacheDestinationURL: await restartedStore.cacheFileURL(trackId: "live-big-vid", originalFileName: "live.mp4"),
                expectedSize: 40 * 1024 * 1024,
                fileName: "live.mp4",
                cacheLimitBytes: 16 * 1024 * 1024,
                cacheThreads: 2
            ),
            cacheStore: restartedStore,
            semaphore: epochSem,
            fetcher: sizeFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil,
            oversizedIdleGraceDuration: .milliseconds(120)
        )
        liveVidSession.attachReader(initialOffset: 0)
        _ = try await liveVidSession.readThroughSession(at: 0, maxLength: 65_536, windowCapEnd: 65_536)
        #expect(liveVidSession.residentOversizedBlockCount >= 1)
        liveVidSession.detachReader()
        // Brief reconnect grace preserves blocks when reader immediately re-attaches
        #expect(liveVidSession.residentOversizedBlockCount >= 1)
        liveVidSession.attachReader(initialOffset: 0)
        #expect(liveVidSession.residentOversizedBlockCount >= 1)
        liveVidSession.detachReader()
        let liveVidDir = await restartedStore.sessionDirectoryURL(for: "live-big-vid")
        let vidPurgeDeadline = ContinuousClock.now + .seconds(5)
        while (liveVidSession.residentOversizedBlockCount > 0 || FileManager.default.fileExists(atPath: liveVidDir.path))
            && ContinuousClock.now < vidPurgeDeadline {
            try await Task.sleep(for: .milliseconds(15))
        }
        #expect(liveVidSession.residentOversizedBlockCount == 0)
        #expect(!FileManager.default.fileExists(atPath: liveVidDir.path))
        liveVidSession.revokeAndCancelAll()

        // Prefetch deactivation & attachReader reactivation (28 MiB > 16 MiB window + 8 MiB tail threshold so prefetch stays incomplete at 16 MiB)
        let bigPrefetchTotal: UInt64 = 28 * 1024 * 1024
        let pfFetcher = MockUpstreamFetcher { _, rangeHdr in
            let parsed = rangeHdr.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: bigPrefetchTotal) ?? (start: 0, end: bigPrefetchTotal - 1)
            let len = Int(resolved.end - resolved.start + 1)
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(bigPrefetchTotal)",
                    "content-length": "\(len)"
                ],
                AsyncThrowingStream { cont in
                    cont.yield(Data(repeating: 0x44, count: len))
                    cont.finish()
                }
            )
        }
        let pfStore = try CacheStore(cacheDirectory: root.appendingPathComponent("pf-cache", isDirectory: true))
        let pfSongURL = await pfStore.cacheFileURL(trackId: "pf-keep-song", originalFileName: "keep.flac")
        try Data(repeating: 0x66, count: 4_000_000).write(to: pfSongURL)
        _ = try await pfStore.recordCompletedFile(trackId: "pf-keep-song", fileURL: pfSongURL, sizeBytes: 4_000_000, limitBytes: 32 * 1024 * 1024)
        let pfSession = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctPf",
                trackId: "pf-skipped",
                remoteURL: URL(string: "https://cdn.example.invalid/pf.flac")!,
                cacheDestinationURL: await pfStore.cacheFileURL(trackId: "pf-skipped", originalFileName: "pf.flac"),
                expectedSize: bigPrefetchTotal,
                fileName: "pf.flac",
                cacheLimitBytes: 32 * 1024 * 1024,
                cacheThreads: 2
            ),
            cacheStore: pfStore,
            semaphore: epochSem,
            fetcher: pfFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        _ = await pfSession.runNextTrackPrefetch()
        // Prefetch cached 16 MiB window (< 24 MiB total) and exited with activeReaderCount == 0 -> must be INACTIVE!
        #expect(await pfStore.isSessionActive(trackId: "pf-skipped") == false)
        pfSession.attachReader(initialOffset: 0)
        let pfActiveDeadline = ContinuousClock.now + .seconds(5)
        while !(await pfStore.isSessionActive(trackId: "pf-skipped")) && ContinuousClock.now < pfActiveDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(await pfStore.isSessionActive(trackId: "pf-skipped") == true)
        pfSession.detachReader()
        let pfInactiveDeadline = ContinuousClock.now + .seconds(5)
        while await pfStore.isSessionActive(trackId: "pf-skipped") && ContinuousClock.now < pfInactiveDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(await pfStore.isSessionActive(trackId: "pf-skipped") == false)
        // Pruning to 6 MiB must evict the inactive 16 MiB skipped prefetch session and KEEP the 4 MiB completed song!
        _ = try await pfStore.pruneToLimit(limitBytes: 6 * 1024 * 1024)
        #expect(await pfStore.existingCachedFile(trackId: "pf-keep-song") != nil)
        #expect(await pfStore.hasIncompleteSession(trackId: "pf-skipped") == false)
        pfSession.revokeAndCancelAll()

        // 7) Recreated session after high transitionSeq still deactivates cleanly, shrinking totalSize wakes parked EOF waiters, and ETag-less reconnect total-length change aborts splicing
        let pfRecreatedReg = StreamSourceRegistration(
            accountHash: "acctPf",
            trackId: "pf-recreated",
            remoteURL: URL(string: "https://cdn.example.invalid/pf-re.flac")!,
            cacheDestinationURL: await pfStore.cacheFileURL(trackId: "pf-recreated", originalFileName: "pf-re.flac"),
            expectedSize: bigPrefetchTotal,
            fileName: "pf-re.flac",
            cacheLimitBytes: 32 * 1024 * 1024,
            cacheThreads: 2
        )
        let pfSessionGen1 = try await MediaCacheSession(
            registration: pfRecreatedReg,
            cacheStore: pfStore,
            semaphore: epochSem,
            fetcher: pfFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        _ = await pfSessionGen1.runNextTrackPrefetch()
        pfSessionGen1.attachReader(initialOffset: 0)
        pfSessionGen1.detachReader()
        pfSessionGen1.attachReader(initialOffset: 0)
        pfSessionGen1.detachReader()
        await pfSessionGen1.revokeAndCancelAll().value
        #expect(await pfStore.hasIncompleteSession(trackId: "pf-recreated") == true)
        #expect(await pfStore.isSessionActive(trackId: "pf-recreated") == false)

        let pfSessionGen2 = try await MediaCacheSession(
            registration: pfRecreatedReg,
            cacheStore: pfStore,
            semaphore: epochSem,
            fetcher: pfFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        _ = await pfSessionGen2.runNextTrackPrefetch()
        #expect(await pfStore.isSessionActive(trackId: "pf-recreated") == false)
        pfSessionGen2.revokeAndCancelAll()

        // Parked waiter at offset >= newly discovered shorter totalSize wakes immediately with EOF (Data())
        let probeHoldGate = CoreAsyncGate()
        let shortAsset = Data(repeating: 0x3C, count: 400_000)
        let shortWakeFetcher = MockUpstreamFetcher { _, rangeHdr in
            await probeHoldGate.enterAndWaitIfClosed()
            let parsed = rangeHdr.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            guard let resolved = parsed?.resolve(totalLength: UInt64(shortAsset.count)) else {
                return (416, ["content-range": "bytes */\(shortAsset.count)"], AsyncThrowingStream { $0.finish() })
            }
            let slice = shortAsset.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(shortAsset.count)",
                    "content-length": "\(slice.count)"
                ],
                AsyncThrowingStream { cont in
                    cont.yield(slice)
                    cont.finish()
                }
            )
        }
        let shortWakeSession = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctShort",
                trackId: "track-short-wake",
                remoteURL: URL(string: "https://cdn.example.invalid/short.flac")!,
                cacheDestinationURL: await pfStore.cacheFileURL(trackId: "track-short-wake", originalFileName: "short.flac"),
                expectedSize: 0,
                fileName: "short.flac",
                cacheLimitBytes: 32 * 1024 * 1024,
                cacheThreads: 2
            ),
            cacheStore: pfStore,
            semaphore: epochSem,
            fetcher: shortWakeFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        shortWakeSession.attachReader(initialOffset: 600_000)
        let eofWaiterTask = Task<Data, Error> {
            try await shortWakeSession.readThroughSession(at: 600_000, maxLength: 4096)
        }
        let eofParkDeadline = ContinuousClock.now + .seconds(5)
        while shortWakeSession.parkedWaiterCount < 1 && ContinuousClock.now < eofParkDeadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        #expect(shortWakeSession.parkedWaiterCount >= 1)
        try await Task.WhenReadyRelease(gate: probeHoldGate, session: shortWakeSession)
        let eofResult = try await eofWaiterTask.value
        #expect(eofResult.isEmpty)
        shortWakeSession.detachReader()
        shortWakeSession.revokeAndCancelAll()

        // Direct 200 OK reconnect without ETag where Content-Range total length mutates MUST abort instead of splicing v2 onto v1
        let v1Direct = Data(repeating: 0x1A, count: 80_000)
        let v2Direct = Data(repeating: 0x2B, count: 90_000)
        let directDropCalls = LockedBox(0)
        let mutateNoEtagFetcher = MockUpstreamFetcher { _, rangeHdr in
            let callNum = directDropCalls.withValue { val -> Int in
                val += 1
                return val
            }
            if callNum == 1 && rangeHdr == nil {
                return (
                    200,
                    ["content-length": "\(v1Direct.count)"], // No ETag!
                    AsyncThrowingStream { cont in
                        cont.yield(v1Direct.prefix(32_768))
                        cont.finish(throwing: CloudTuneError.protocolError("dropped mid-stream"))
                    }
                )
            }
            let parsed = rangeHdr.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: UInt64(v2Direct.count)) ?? (start: 0, end: UInt64(v2Direct.count - 1))
            let slice = v2Direct.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(v2Direct.count)", // Total changed 80k -> 90k with no ETag!
                    "content-length": "\(slice.count)"
                ],
                AsyncThrowingStream { cont in
                    cont.yield(slice)
                    cont.finish()
                }
            )
        }
        let mutateProxy = try StreamProxyServer(semaphore: epochSem, fetcher: mutateNoEtagFetcher)
        let mutateURL = await mutateProxy.registerSource(
            StreamSourceRegistration(
                token: "tok-mutate",
                accountHash: "acctMut",
                trackId: "track-mutate",
                remoteURL: URL(string: "https://cdn.example.invalid/mutate.mp3")!,
                cacheDestinationURL: await pfStore.cacheFileURL(trackId: "track-mutate", originalFileName: "mutate.mp3"),
                expectedSize: 80_000,
                fileName: "mutate.mp3",
                cacheLimitBytes: 32 * 1024 * 1024,
                cacheThreads: 2
            ),
            cacheStore: pfStore
        )
        let mutWire = try await fetchRawHTTPWireResponse(url: mutateURL)
        let mutSep = try #require(mutWire.range(of: Data("\r\n\r\n".utf8)))
        let mutBody = mutWire.subdata(in: mutSep.upperBound..<mutWire.count)
        #expect(mutBody == v1Direct.prefix(32_768))
        #expect(!mutBody.contains(0x2B))
        await mutateProxy.shutdown()

        // Promotion vs concurrent revokeAndCancelAll + conflicting expectedSize registration must never leave 0-byte promoted cache
        let promRaceStore = try CacheStore(cacheDirectory: root.appendingPathComponent("prom-race-cache", isDirectory: true))
        let promRaceBytes = Data((0..<131_072).map { UInt8(($0 * 19 + 7) & 0xFF) })
        let promRaceReg = StreamSourceRegistration(
            accountHash: "acctPromRace",
            trackId: "track-prom-race",
            remoteURL: URL(string: "https://cdn.example.invalid/prom-race.flac")!,
            cacheDestinationURL: await promRaceStore.cacheFileURL(trackId: "track-prom-race", originalFileName: "prom-race.flac"),
            expectedSize: UInt64(promRaceBytes.count),
            fileName: "prom-race.flac",
            cacheLimitBytes: 32 * 1024 * 1024,
            cacheThreads: 2
        )
        let promRaceSess = try await MediaCacheSession(
            registration: promRaceReg,
            cacheStore: promRaceStore,
            semaphore: epochSem,
            fetcher: sizeFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        _ = try promRaceSess.applyUpstreamMetadata(totalSize: UInt64(promRaceBytes.count), supportsRange: true, validator: nil)
        try promRaceSess.recordDirectStreamChunk(promRaceBytes, at: 0, expectedEpoch: promRaceSess.currentStorageEpoch)
        promRaceSess.updateRegistration(
            StreamSourceRegistration(
                accountHash: "acctPromRace",
                trackId: "track-prom-race",
                remoteURL: promRaceReg.remoteURL,
                cacheDestinationURL: promRaceReg.cacheDestinationURL,
                expectedSize: UInt64(promRaceBytes.count) + 65_536,
                fileName: "prom-race.flac",
                cacheLimitBytes: 32 * 1024 * 1024,
                cacheThreads: 2
            )
        )
        if !promRaceSess.currentCoveredIntervals.isEmpty {
            let promRaceDeadline = ContinuousClock.now + .seconds(10)
            while await promRaceStore.existingCachedFile(trackId: "track-prom-race") == nil && ContinuousClock.now < promRaceDeadline {
                try await Task.sleep(for: .milliseconds(10))
            }
            let promCached = try #require(await promRaceStore.existingCachedFile(trackId: "track-prom-race"))
            #expect(try Data(contentsOf: promCached) == promRaceBytes)
            #expect(promRaceSess.isCompatible(withExpectedSize: UInt64(promRaceBytes.count) + 65_536) == false)
        } else {
            #expect(await promRaceStore.existingCachedFile(trackId: "track-prom-race") == nil)
        }
        promRaceSess.revokeAndCancelAll()

        // fetchRawHTTPWireResponse MUST throw on SO_RCVTIMEO (EAGAIN) if peer leaves connection open without EOF
        let listenFD = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        #expect(listenFD >= 0)
        defer { if listenFD >= 0 { Darwin.close(listenFD) } }
        var reuse: Int32 = 1
        _ = Darwin.setsockopt(listenFD, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
        var acceptTimeout = timeval(tv_sec: 5, tv_usec: 0)
        _ = Darwin.setsockopt(listenFD, SOL_SOCKET, SO_RCVTIMEO, &acceptTimeout, socklen_t(MemoryLayout<timeval>.size))
        var bindAddr = sockaddr_in()
        bindAddr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        bindAddr.sin_family = sa_family_t(AF_INET)
        bindAddr.sin_port = 0
        bindAddr.sin_addr.s_addr = inet_addr("127.0.0.1")
        let boundOK = withUnsafePointer(to: &bindAddr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(listenFD, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) == 0
            }
        }
        #expect(boundOK)
        #expect(Darwin.listen(listenFD, 1) == 0)
        var actualAddr = sockaddr_in()
        var addrLen = socklen_t(MemoryLayout<sockaddr_in>.size)
        _ = withUnsafeMutablePointer(to: &actualAddr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.getsockname(listenFD, $0, &addrLen)
            }
        }
        let hangPort = Int(UInt16(bigEndian: actualAddr.sin_port))
        let acceptedBox = LockedBox<Int32>(-1)
        defer {
            let fd = acceptedBox.withValue { cur -> Int32 in
                let old = cur
                cur = -1
                return old
            }
            if fd >= 0 { Darwin.close(fd) }
        }
        DispatchQueue.global(qos: .userInitiated).async {
            let clientFD = Darwin.accept(listenFD, nil, nil)
            if clientFD >= 0 {
                acceptedBox.withValue { $0 = clientFD }
                var noPipe: Int32 = 1
                _ = Darwin.setsockopt(clientFD, SOL_SOCKET, SO_NOSIGPIPE, &noPipe, socklen_t(MemoryLayout<Int32>.size))
                let partial = "HTTP/1.1 200 OK\r\n\r\nhello"
                _ = partial.withCString { Darwin.send(clientFD, $0, strlen($0), 0) }
            }
        }
        do {
            _ = try await fetchRawHTTPWireResponse(
                url: URL(string: "http://127.0.0.1:\(hangPort)/hang")!,
                receiveTimeoutMs: 120
            )
            Issue.record("Expected fetchRawHTTPWireResponse to throw on SO_RCVTIMEO without peer EOF")
        } catch {
            #expect(String(describing: error).contains("timed out"))
        }
        #expect(acceptedBox.withValue { $0 } >= 0)
    }


    @Test("v1.4.1 Core concurrency: single-slot semaphore handoff cancel, single-flight waiter refcount, active revokeSource, HTTP 200 cancel guard & prefetch tail priority")
    func verifyV141SemaphoreHandoffSingleFlightRevokeHttp200GuardAndTailPriority() async throws {
        // 1) Single-slot GlobalTransferSemaphore handoff-window cancellation MUST NEVER leak permits
        let oneSlot = GlobalTransferSemaphore(maxPermits: 1)
        for iter in 0..<60 {
            let held = try await oneSlot.acquire(priority: .activeStreamWindow)
            let waiterStarted = CoreAsyncGate()
            let waiter1 = Task {
                await waiterStarted.open()
                try await oneSlot.withPermit(priority: .activeStreamWindow) {
                    try await Task.sleep(for: .milliseconds(5))
                }
            }
            while await oneSlot.queuedWaiterCount < 1 {
                await waiterStarted.enterAndWaitIfClosed()
                try await Task.sleep(for: .milliseconds(1))
            }
            let releaser = Task.detached {
                await oneSlot.release(priority: held)
            }
            waiter1.cancel()
            await releaser.value
            _ = await waiter1.result

            try await oneSlot.withPermit(priority: .activeStreamWindow) {
                #expect(await oneSlot.activePermits == 1, "Iter \(iter) activePermits inside permit")
            }
            #expect(await oneSlot.activePermits == 0, "Iter \(iter) leaked permit")
        }

        // 2) Cloud189Client.resolveDownloadURL waiter refcounting: cancelling play waiter MUST NOT cancel shared export waiter
        let resolveGate = CoreAsyncGate()
        let apiCallCount = LockedBox(0)
        struct SingleFlightGateTransport: CloudHTTPTransport {
            let resolveGate: CoreAsyncGate
            let apiCallCount: LockedBox<Int>
            func send(_ request: URLRequest) async throws -> CloudHTTPResponse {
                let url = request.url!
                if url.path.contains("getSessionForPC.action") {
                    let s = #"{"res_code":0,"loginName":"sf@example.invalid","sessionKey":"sk","sessionSecret":"ss","refreshToken":"rt"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(s.utf8), finalURL: url)
                }
                let serial = apiCallCount.withValue { $0 += 1; return $0 }
                await resolveGate.enterAndWaitIfClosed()
                let exp = Int(Date().timeIntervalSince1970) + 600
                let body = #"{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/shared.m4a?expired=\#(exp)&n=\#(serial)"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
            }
            func importCookies(_ cookies: [HTTPCookie]) async {}
            func clearCookies() async {}
        }
        let sfClient = Cloud189Client(transport: SingleFlightGateTransport(resolveGate: resolveGate, apiCallCount: apiCallCount))
        _ = try await sfClient.exchangeRedirectForSessionWithEpoch(
            redirectURL: "https://m.cloud.189.cn/cb?paras=sf"
        )
        let playWaiter = Task<URL, Error> {
            try await sfClient.resolveDownloadURL(fileId: "shared-track")
        }
        await resolveGate.waitUntilEntered()
        let exportWaiter = Task<URL, Error> {
            try await sfClient.resolveDownloadURL(fileId: "shared-track")
        }
        try await Task.sleep(for: .milliseconds(20))
        playWaiter.cancel()
        let cancelledResult = await playWaiter.result
        if case .success = cancelledResult {
            Issue.record("Cancelled playWaiter must throw CancellationError")
        }
        await resolveGate.open()
        let exportedURL = try await exportWaiter.value
        #expect(exportedURL.absoluteString.hasPrefix("https://media.example.invalid/shared.m4a"))
        #expect(apiCallCount.withValue { $0 } == 1)

        // Playback and export workers hitting 403 on the same link together must cost one refresh request
        let refreshedURLs = try await withThrowingTaskGroup(of: URL.self, returning: [URL].self) { group in
            for _ in 0..<6 {
                group.addTask { try await sfClient.refreshDownloadURL(fileId: "shared-track", failedURL: exportedURL) }
            }
            return try await group.reduce(into: []) { $0.append($1) }
        }
        #expect(refreshedURLs.count == 6)
        #expect(Set(refreshedURLs).count == 1)
        #expect(refreshedURLs.first != exportedURL)
        #expect(apiCallCount.withValue { $0 } == 2)

        // Refreshing one link over and over must not push other valid links out of the cache
        for _ in 0..<520 {
            _ = try await sfClient.refreshDownloadURL(fileId: "flaky-track")
        }
        #expect(try await sfClient.resolveDownloadURL(fileId: "shared-track") == refreshedURLs.first)
        #expect(apiCallCount.withValue { $0 } == 522)

        // 3) StreamProxyServer.revokeSource immediately revokes active-reader MediaCacheSession when no other token references it
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-v141-core-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let store = try CacheStore(
            cacheDirectory: tempDir.appendingPathComponent("cache", isDirectory: true),
            indexURL: tempDir.appendingPathComponent("index.json", isDirectory: false)
        )
        let sem = GlobalTransferSemaphore(urgentPermits: 1, sharedPermits: 3)
        let hangBodyGate = CoreAsyncGate()
        let fetcher = MockUpstreamFetcher { _, rangeHdr in
            let total: UInt64 = 1_048_576
            let parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
            let resolved = parsed?.resolve(totalLength: total) ?? (0, total - 1)
            let len = Int(resolved.end - resolved.start + 1)
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(total)",
                    "content-length": "\(len)",
                ],
                AsyncThrowingStream { cont in
                    cont.yield(Data(repeating: 0x33, count: min(16_384, len)))
                    Task {
                        await hangBodyGate.enterAndWaitIfClosed()
                        cont.finish()
                    }
                }
            )
        }
        let proxy = try StreamProxyServer(semaphore: sem, fetcher: fetcher)
        defer { proxy.shutdownImmediate() }
        let reg = StreamSourceRegistration(
            token: "tok-active-revoke",
            accountHash: "acctRev",
            trackId: "trk-active-revoke",
            remoteURL: URL(string: "https://cdn.example.invalid/active.m4a")!,
            cacheDestinationURL: await store.cacheFileURL(trackId: "trk-active-revoke", originalFileName: "active.m4a"),
            expectedSize: 1_048_576,
            fileName: "active.m4a",
            cacheLimitBytes: 32 * 1024 * 1024,
            cacheThreads: 2
        )
        _ = await proxy.registerSource(reg, cacheStore: store)
        let activeSession = try await proxy.obtainOrCreateSession(for: reg, cacheStore: store)
        activeSession.attachReader(initialOffset: 0)
        _ = try await activeSession.readThroughSession(at: 0, maxLength: 4096, windowCapEnd: 65_536)
        #expect(activeSession.isSessionRevoked == false)
        await proxy.revokeSource(token: reg.token)
        #expect(activeSession.isSessionRevoked == true, "revokeSource must immediately revoke active reader session")
        await hangBodyGate.open()

        // 4) Unknown-length HTTP 200 detached/cancelled mid-transfer MUST NOT promote truncated payload + prefetch tail priority
        let chunkDelivered = CoreAsyncGate()
        let hold200 = CoreAsyncGate()
        let fallbackCancelled = LockedBox(false)
        let unknown200Fetcher = MockUpstreamFetcher { _, _ in
            (
                200,
                [:],
                AsyncThrowingStream { cont in
                    cont.onTermination = { _ in
                        fallbackCancelled.withValue { $0 = true }
                    }
                    cont.yield(Data(repeating: 0x5A, count: 32_768))
                    Task {
                        await chunkDelivered.open()
                        await hold200.enterAndWaitIfClosed()
                        cont.finish()
                    }
                }
            )
        }
        let seqSess = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acct200",
                trackId: "trk-200-guard",
                remoteURL: URL(string: "https://cdn.example.invalid/live200.mp3")!,
                cacheDestinationURL: await store.cacheFileURL(trackId: "trk-200-guard", originalFileName: "live200.mp3"),
                expectedSize: 0,
                fileName: "live200.mp3",
                cacheLimitBytes: 32 * 1024 * 1024,
                cacheThreads: 2
            ),
            cacheStore: store,
            semaphore: sem,
            fetcher: unknown200Fetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        seqSess.attachReader(initialOffset: 0)
        let firstSlice = try await seqSess.readThroughSession(at: 0, maxLength: 16_384, windowCapEnd: 65_536)
        #expect(firstSlice.count == 16_384)
        await chunkDelivered.enterAndWaitIfClosed()
        seqSess.detachReader()
        let cancelDeadline = ContinuousClock.now + .seconds(3)
        while !fallbackCancelled.withValue({ $0 }) && ContinuousClock.now < cancelDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        #expect(fallbackCancelled.withValue { $0 } == true, "detachReader must cancel sequentialFallbackTask")
        #expect(await store.existingCachedFile(trackId: "trk-200-guard") == nil, "Truncated HTTP 200 stream MUST NOT promote")
        await hold200.open()
        seqSess.revokeAndCancelAll()

        // Background prefetch tail warmup must NOT steal reserved urgentPlayback slot when shared permits are busy
        let prioSem = GlobalTransferSemaphore(urgentPermits: 1, sharedPermits: 1)
        let heldShared = try await prioSem.acquire(priority: .userExportDownload)
        let urgentStolen = LockedBox(false)
        let tailPayload = Data((0..<(2 * 1024 * 1024)).map { UInt8($0 & 0xFF) })
        let tailFetcher = MockUpstreamFetcher { _, rangeHdr in
            if await prioSem.activePermits > 1 {
                urgentStolen.withValue { $0 = true }
            }
            let parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
            let resolved = parsed?.resolve(totalLength: UInt64(tailPayload.count)) ?? (0, UInt64(tailPayload.count - 1))
            let sub = tailPayload.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(tailPayload.count)",
                    "content-length": "\(sub.count)",
                ],
                AsyncThrowingStream { cont in
                    cont.yield(sub)
                    cont.finish()
                }
            )
        }
        let tailSess = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctTail",
                trackId: "trk-tail-prio",
                remoteURL: URL(string: "https://cdn.example.invalid/tail.m4a")!,
                cacheDestinationURL: await store.cacheFileURL(trackId: "trk-tail-prio", originalFileName: "tail.m4a"),
                expectedSize: UInt64(tailPayload.count),
                fileName: "tail.m4a",
                cacheLimitBytes: 32 * 1024 * 1024,
                cacheThreads: 2
            ),
            cacheStore: store,
            semaphore: prioSem,
            fetcher: tailFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        let pfTask = Task { _ = await tailSess.runNextTrackPrefetch() }
        try await Task.sleep(for: .milliseconds(80))
        #expect(urgentStolen.withValue { $0 } == false, "Prefetch tail warmup must not steal urgentPlayback slot")
        // Dynamic promotion on playback start: while shared slot is STILL occupied by heldShared,
        // attaching a reader & reading head + tail MUST immediately promote into the free urgentPlayback slot!
        tailSess.attachReader(initialOffset: 0)
        let headChunk = try await tailSess.readThroughSession(at: 0, maxLength: 4096)
        let tailChunk = try await tailSess.readThroughSession(at: UInt64(tailPayload.count - 1024), maxLength: 1024)
        #expect(headChunk.count == 4096)
        #expect(tailChunk.count == 1024)
        #expect(urgentStolen.withValue { $0 } == true, "Promoted reader must claim reserved urgentPlayback slot while shared slot is held")
        tailSess.detachReader()
        await prioSem.release(priority: heldShared)
        await pfTask.value
        await tailSess.deactivateIfIdle()
        tailSess.revokeAndCancelAll()
    }

    @Test("Round 2: revoked detachReader metadata/owner guard, session creation coalescing, multi-URL single-flight refresh & export isolation, stale link resolution guard, failed prefetch false return, and same-token overwrite revocation")
    func verifyRound2RevokeDetachCoalesceMultiUrlRefreshTokenOverwriteAndStaleCacheGuard() async throws {
        let tempRoot = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-r2-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempRoot, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempRoot) }

        let store = try CacheStore(cacheDirectory: tempRoot.appendingPathComponent("cache", isDirectory: true))
        let payload = makePeriodicData(count: 2 * 1024 * 1024, mul: 13)
        let largeTotal: UInt64 = 32 * 1024 * 1024
        let rangeFetcher = MockUpstreamFetcher { _, rangeHdr in
            let parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
            let resolved = parsed?.resolve(totalLength: largeTotal) ?? (0, largeTotal - 1)
            let len = Int(resolved.end - resolved.start + 1)
            let sub = makePeriodicData(count: len, startOffset: resolved.start, mul: 13)
            return (
                206,
                [
                    "accept-ranges": "bytes",
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(largeTotal)",
                    "content-length": "\(sub.count)",
                ],
                AsyncThrowingStream { cont in
                    cont.yield(sub)
                    cont.finish()
                }
            )
        }

        // 1) Item 2: Revoked session's late detachReader() MUST NOT clobber reopened session's session.json or promoted owner
        let r2Sem = GlobalTransferSemaphore(urgentPermits: 1, sharedPermits: 2)
        let proxy = try StreamProxyServer(semaphore: r2Sem, fetcher: rangeFetcher)
        defer { proxy.shutdownImmediate() }

        let reg1 = StreamSourceRegistration(
            token: "tok-r2-1",
            accountHash: "acctR2",
            trackId: "trk-detach-clobber",
            remoteURL: URL(string: "https://cdn.example.invalid/a.m4a")!,
            cacheDestinationURL: await store.cacheFileURL(trackId: "trk-detach-clobber", originalFileName: "a.m4a"),
            expectedSize: largeTotal,
            fileName: "a.m4a",
            cacheLimitBytes: 128 * 1024 * 1024,
            cacheThreads: 1
        )
        _ = await proxy.registerSource(reg1, cacheStore: store)
        let s1 = try await proxy.obtainOrCreateSession(for: reg1, cacheStore: store)
        s1.attachReader(initialOffset: 0)
        let head1 = try await s1.readThroughSession(at: 0, maxLength: 4096)
        #expect(head1.count == 4096)
        await proxy.revokeSource(token: reg1.token)
        try await Task.sleep(for: .milliseconds(30))

        let reg2 = StreamSourceRegistration(
            token: "tok-r2-2",
            accountHash: "acctR2",
            trackId: "trk-detach-clobber",
            remoteURL: URL(string: "https://cdn.example.invalid/a.m4a")!,
            cacheDestinationURL: await store.cacheFileURL(trackId: "trk-detach-clobber", originalFileName: "a.m4a"),
            expectedSize: largeTotal,
            fileName: "a.m4a",
            cacheLimitBytes: 128 * 1024 * 1024,
            cacheThreads: 1
        )
        _ = await proxy.registerSource(reg2, cacheStore: store)
        let s2 = try await proxy.obtainOrCreateSession(for: reg2, cacheStore: store)
        #expect(s1 !== s2)
        s2.attachReader(initialOffset: 20_971_520)
        let mid2 = try await s2.readThroughSession(at: 20_971_520, maxLength: 4096)
        #expect(mid2.count == 4096)
        try await Task.sleep(for: .milliseconds(30))

        let pShared1 = try await r2Sem.acquire(priority: .userExportDownload)
        let pShared2 = try await r2Sem.acquire(priority: .userExportDownload)
        // Late detachReader() from already-revoked s1 arrives now (its async Task must NOT clear s2's promoted tail/window owner!)
        s1.detachReader()
        try await Task.sleep(for: .milliseconds(50))
        let promotedGrant = try await r2Sem.acquire(priority: .nextTrackPrefetch, ownerKey: "session:acctR2:trk-detach-clobber:tail")
        #expect(promotedGrant == .urgentPlayback)
        await r2Sem.release(priority: promotedGrant)
        await r2Sem.release(priority: pShared1)
        await r2Sem.release(priority: pShared2)

        s2.detachReader()
        try await Task.sleep(for: .milliseconds(30))
        let sidecarURL = await store.sessionDirectoryURL(for: "trk-detach-clobber").appendingPathComponent("session.json")
        #expect(FileManager.default.fileExists(atPath: sidecarURL.path))
        s1.detachReader()
        let savedMetaText = try String(contentsOf: sidecarURL, encoding: .utf8)
        #expect(savedMetaText.contains("20971520"), "Late revoked detachReader must NOT overwrite s2's 20971520 interval")

        // 2) Item 4: Concurrent obtainOrCreateSession calls for the same key coalesce onto the exact same instance
        let coalesceReg = StreamSourceRegistration(
            token: "tok-coalesce",
            accountHash: "acctR2",
            trackId: "trk-coalesce-swift",
            remoteURL: URL(string: "https://cdn.example.invalid/c.m4a")!,
            cacheDestinationURL: await store.cacheFileURL(trackId: "trk-coalesce-swift", originalFileName: "c.m4a"),
            expectedSize: UInt64(payload.count),
            fileName: "c.m4a",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 2
        )
        let instances = try await withThrowingTaskGroup(of: MediaCacheSession.self) { group in
            for _ in 0..<8 {
                group.addTask {
                    try await proxy.obtainOrCreateSession(for: coalesceReg, cacheStore: store)
                }
            }
            var out: [MediaCacheSession] = []
            for try await inst in group {
                out.append(inst)
            }
            return out
        }
        for inst in instances.dropFirst() {
            #expect(inst === instances[0])
        }
        #expect(!instances[0].isSessionRevoked)

        // 3) Item 5: MediaCacheSession overlapping 403 refreshes on urlA and urlB both resume cleanly without hanging
        let urlA = URL(string: "https://cdn.example.invalid/exp-a.m4a")!
        let urlB = URL(string: "https://cdn.example.invalid/exp-b.m4a")!
        let urlC = URL(string: "https://cdn.example.invalid/fresh-c.m4a")!
        let gateA = CoreAsyncGate(initiallyOpen: false)
        let gateB = CoreAsyncGate(initiallyOpen: false)
        let multiRefreshFetcher = MockUpstreamFetcher { reqURL, rangeHdr in
            if reqURL == urlA || reqURL == urlB {
                return (403, [:], AsyncThrowingStream { $0.finish() })
            }
            let parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
            let resolved = parsed?.resolve(totalLength: 65_536) ?? (0, 65_535)
            let sub = payload.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
            return (
                206,
                [
                    "accept-ranges": "bytes",
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/65536",
                    "content-length": "\(sub.count)",
                ],
                AsyncThrowingStream { cont in
                    cont.yield(sub)
                    cont.finish()
                }
            )
        }
        let multiRefreshReg = StreamSourceRegistration(
            token: "tok-multi-ref",
            accountHash: "acctR2",
            trackId: "trk-multi-ref",
            remoteURL: urlA,
            cacheDestinationURL: await store.cacheFileURL(trackId: "trk-multi-ref", originalFileName: "m.m4a"),
            expectedSize: 65_536,
            fileName: "m.m4a",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 2
        )
        let multiSem = GlobalTransferSemaphore(urgentPermits: 2, sharedPermits: 4)
        let multiSess = try await MediaCacheSession(
            registration: multiRefreshReg,
            cacheStore: store,
            semaphore: multiSem,
            fetcher: multiRefreshFetcher,
            urlRefresher: { _, failed in
                if failed == urlA {
                    await gateA.enterAndWaitIfClosed()
                    return urlC
                } else {
                    await gateB.enterAndWaitIfClosed()
                    return urlC
                }
            },
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        let openTaskA = Task { () -> Int in
            var permit: TransferPriority?
            defer {
                if let p = permit {
                    Task { await multiSem.release(priority: p) }
                }
            }
            let opened = try await multiSess.openUpstreamWithRefresh(
                rangeHeader: "bytes=0-1023",
                priority: .urgentPlayback,
                ownerKey: "session:acctR2:trk-multi-ref",
                heldPermit: &permit
            )
            return opened.statusCode
        }
        await gateA.waitUntilEntered()
        // Move session remoteURL to urlB while entry1 (urlA) is still refreshing, then trigger 403 on urlB!
        var updatedRegB = multiRefreshReg
        updatedRegB.remoteURL = urlB
        multiSess.updateRegistration(updatedRegB)
        let openTaskB = Task { () -> Int in
            var permit: TransferPriority?
            defer {
                if let p = permit {
                    Task { await multiSem.release(priority: p) }
                }
            }
            let opened = try await multiSess.openUpstreamWithRefresh(
                rangeHeader: "bytes=1024-2047",
                priority: .urgentPlayback,
                ownerKey: "session:acctR2:trk-multi-ref",
                heldPermit: &permit
            )
            return opened.statusCode
        }
        await gateB.waitUntilEntered()
        await gateB.open()
        await gateA.open()
        #expect(try await openTaskB.value == 206)
        #expect(try await openTaskA.value == 206)
        multiSess.revokeAndCancelAll()

        // 4) Item 6: TransferEngine concurrent 403 refreshes on different failedURLs never cancel active export
        let expGate = CoreAsyncGate(initiallyOpen: false)
        let playGate = CoreAsyncGate(initiallyOpen: false)
        let expExpiredURL = URL(string: "https://gw-expired.example.invalid/song.flac")!
        let playExpiredURL = URL(string: "https://edge-expired.example.invalid/song.flac")!
        let expFreshURL = URL(string: "https://edge-fresh.example.invalid/song.flac?Expires=4102444800")!
        let teFetcher = MockUpstreamFetcher { reqURL, rangeHdr in
            if reqURL == expExpiredURL || reqURL == playExpiredURL {
                return (403, [:], AsyncThrowingStream { $0.finish() })
            }
            let parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
            let resolved = parsed?.resolve(totalLength: 65_536) ?? (0, 65_535)
            let sub = payload.subdata(in: Int(resolved.start)..<(Int(resolved.end) + 1))
            return (
                206,
                [
                    "accept-ranges": "bytes",
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/65536",
                    "content-length": "\(sub.count)",
                ],
                AsyncThrowingStream { cont in
                    cont.yield(sub)
                    cont.finish()
                }
            )
        }
        let resolverCounter = LockedBox(0)
        let te = TransferEngine(
            semaphore: multiSem,
            fetcher: teFetcher,
            urlRefresher: { _, failed in
                if failed == expExpiredURL {
                    await expGate.enterAndWaitIfClosed()
                    return expFreshURL
                } else {
                    await playGate.enterAndWaitIfClosed()
                    return expFreshURL
                }
            },
            urlResolver: { _ in
                let idx = resolverCounter.withValue {
                    $0 += 1
                    return $0
                }
                return idx == 1 ? expExpiredURL : playExpiredURL
            }
        )
        let expDestURL = tempRoot.appendingPathComponent("exported-song.flac")
        let expTrack = TrackSummary(id: "trk-te-multi403", name: "Song.flac", folderPath: "Music", sizeBytes: 65_536)
        let expTask = Task {
            try await te.downloadTrackToStandaloneFile(
                track: expTrack,
                destinationURL: expDestURL,
                parallelThreads: 1,
                accountHash: "acctMulti"
            )
        }
        await expGate.waitUntilEntered()
        let playTask = Task {
            try await te.downloadTrackToCache(
                track: expTrack,
                cacheStore: store,
                parallelThreads: 1,
                cacheLimitBytes: 64 * 1024 * 1024,
                kind: "playback",
                accountHash: "acctMulti"
            )
        }
        await playGate.waitUntilEntered()
        playTask.cancel()
        await playGate.open()
        _ = try? await playTask.value
        await expGate.open()
        _ = try await expTask.value
        #expect(try Data(contentsOf: expDestURL) == payload.subdata(in: 0..<65_536))

        // 5) Item 7: Cloud189Client detached/cancelled single-flight finishing late must NOT overwrite newer URL or wipe edgeURL
        actor StaleLinkTransport: CloudHTTPTransport {
            private var callCount = 0
            private let firstEntered = CoreAsyncGate(initiallyOpen: true)
            private let releaseFirst = CoreAsyncGate(initiallyOpen: false)

            func waitFirstEntered() async { await firstEntered.waitUntilEntered() }
            func allowFirstFinish() async { await releaseFirst.open() }

            func send(_ request: URLRequest) async throws -> CloudHTTPResponse {
                let u = request.url!
                if u.path.contains("getSessionForPC.action") {
                    let body = #"{"res_code":0,"loginName":"sf@example.invalid","accessToken":"at","refreshToken":"rt","sessionKey":"sk","sessionSecret":"ss"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: u)
                }
                callCount += 1
                if callCount == 1 {
                    await firstEntered.enterAndWaitIfClosed()
                    await releaseFirst.enterAndWaitIfClosed()
                    let body = #"{"res_code":0,"fileDownloadUrl":"https://stale-gw.example.invalid/a.m4a?Expires=4102444800"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: u)
                }
                let body = #"{"res_code":0,"fileDownloadUrl":"https://fresh-gw2.example.invalid/a.m4a?Expires=4102444800"}"#
                return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: u)
            }

            func importCookies(_ cookies: [HTTPCookie]) async {}
            func clearCookies() async {}
        }
        let slTransport = StaleLinkTransport()
        let slClient = Cloud189Client(transport: slTransport)
        _ = try await slClient.exchangeRedirectForSessionWithEpoch(redirectURL: "https://m.cloud.189.cn/cb?paras=sl")
        let cancelledResolve = Task { try await slClient.resolveDownloadURL(fileId: "file-sl-1") }
        await slTransport.waitFirstEntered()
        cancelledResolve.cancel()
        _ = try? await cancelledResolve.value
        let freshResolved = try await slClient.resolveDownloadURL(fileId: "file-sl-1")
        #expect(freshResolved.absoluteString == "https://fresh-gw2.example.invalid/a.m4a?Expires=4102444800")
        let edgeURL2 = URL(string: "https://edge2.example.invalid/a.m4a?Expires=4102444800")!
        await slClient.recordResolvedEdgeURL(fileId: "file-sl-1", finalURL: edgeURL2)
        await slTransport.allowFirstFinish()
        try await Task.sleep(for: .milliseconds(50))
        let postStale = try await slClient.resolveDownloadURL(fileId: "file-sl-1")
        #expect(postStale == edgeURL2, "Detached single-flight must NOT overwrite edgeURL2 with stale-gw")

        // Out-of-order clearPromotedOwner(transitionSeq: 10) arriving AFTER promoteOwner(transitionSeq: 11) must NOT clear active promotion
        let seqSem = GlobalTransferSemaphore(urgentPermits: 1, sharedPermits: 1)
        let heldSemShared = try await seqSem.acquire(priority: .userExportDownload)
        await seqSem.promoteOwner("session:acct:seq-test:tail", to: .urgentPlayback, transitionSeq: 11)
        await seqSem.clearPromotedOwner("session:acct:seq-test:tail", transitionSeq: 10)
        let seqGranted = try await seqSem.acquire(priority: .nextTrackPrefetch, ownerKey: "session:acct:seq-test:tail")
        #expect(seqGranted == .urgentPlayback)
        await seqSem.release(priority: seqGranted)
        await seqSem.release(priority: heldSemShared)

        // 6) Item 10 & Item 11: startNextTrackPrefetch returns false on failure, and registerSource same-token overwrite revokes active connection
        let failFetcher = MockUpstreamFetcher { _, _ in
            throw CloudTuneError.protocolError("upstream unreachable")
        }
        let failSess = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctR2",
                trackId: "trk-pf-fail-swift",
                remoteURL: URL(string: "https://cdn.example.invalid/fail.m4a")!,
                cacheDestinationURL: await store.cacheFileURL(trackId: "trk-pf-fail-swift", originalFileName: "fail.m4a"),
                expectedSize: 2_097_152,
                fileName: "fail.m4a",
                cacheLimitBytes: 64 * 1024 * 1024,
                cacheThreads: 2
            ),
            cacheStore: store,
            semaphore: multiSem,
            fetcher: failFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        let pfOk = await failSess.runNextTrackPrefetch()
        #expect(pfOk == false)
        failSess.revokeAndCancelAll()

        let overwriteHold = CoreAsyncGate(initiallyOpen: false)
        let overwriteFetcher = MockUpstreamFetcher { reqURL, _ in
            if reqURL.host == "slow-old.example.invalid" {
                return (
                    206,
                    [
                        "accept-ranges": "bytes",
                        "content-range": "bytes 0-65535/65536",
                        "content-length": "65536",
                    ],
                    AsyncThrowingStream { cont in
                        cont.yield(Data(repeating: 0xAA, count: 1024))
                        let t = Task {
                            await overwriteHold.enterAndWaitIfClosed()
                            cont.finish()
                        }
                        cont.onTermination = { _ in t.cancel() }
                    }
                )
            }
            return (
                206,
                [
                    "accept-ranges": "bytes",
                    "content-range": "bytes 0-15/16",
                    "content-length": "16",
                ],
                AsyncThrowingStream { cont in
                    cont.yield(Data(repeating: 0xBB, count: 16))
                    cont.finish()
                }
            )
        }
        let overwriteProxy = try StreamProxyServer(semaphore: multiSem, fetcher: overwriteFetcher)
        defer { overwriteProxy.shutdownImmediate() }
        let oldTokenReg = StreamSourceRegistration(
            token: "shared-tok-overwrite",
            accountHash: "acctR2",
            trackId: "trk-old-tok",
            remoteURL: URL(string: "https://slow-old.example.invalid/old.mp3")!,
            cacheDestinationURL: await store.cacheFileURL(trackId: "trk-old-tok", originalFileName: "old.mp3"),
            expectedSize: 65_536,
            fileName: "old.mp3",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 1
        )
        let oldStreamURL = await overwriteProxy.registerSource(oldTokenReg, cacheStore: store)
        let pausedClient = try await openPausedRangeSocket(url: oldStreamURL, rangeSpec: "bytes=0-65535", initialBodyBytesToRead: 256)
        defer { Darwin.close(pausedClient.fd) }
        await overwriteHold.waitUntilEntered()
        // Overwrite the SAME token with a new StreamSourceRegistration -> must immediately revoke & shutdown old client socket!
        let newTokenReg = StreamSourceRegistration(
            token: "shared-tok-overwrite",
            accountHash: "acctR2",
            trackId: "trk-new-tok",
            remoteURL: URL(string: "https://fast-new.example.invalid/new.mp3")!,
            cacheDestinationURL: await store.cacheFileURL(trackId: "trk-new-tok", originalFileName: "new.mp3"),
            expectedSize: 16,
            fileName: "new.mp3",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 1
        )
        #expect(oldTokenReg.registrationID != newTokenReg.registrationID)
        _ = await overwriteProxy.registerSource(newTokenReg, cacheStore: store)
        let remAfterOverwrite = (try? await drainSocketRemaining(fd: pausedClient.fd, prefix: pausedClient.bodyPrefix)) ?? pausedClient.bodyPrefix
        #expect(remAfterOverwrite.count < 65_536, "Overwriting token must revoke active connection without waiting for full 65536 body")
        await overwriteHold.open()

        // Externally revoked session in sessionsByKey must be replaced on registerSource rather than kept alive
        let extRevokedSession = try await overwriteProxy.obtainOrCreateSession(for: newTokenReg, cacheStore: store)
        extRevokedSession.revokeAndCancelAll()
        #expect(extRevokedSession.isSessionRevoked)
        let reregReg = StreamSourceRegistration(
            token: "shared-tok-overwrite-2",
            accountHash: "acctR2",
            trackId: "trk-new-tok",
            remoteURL: URL(string: "https://fast-new.example.invalid/new.mp3")!,
            cacheDestinationURL: await store.cacheFileURL(trackId: "trk-new-tok", originalFileName: "new.mp3"),
            expectedSize: 16,
            fileName: "new.mp3",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 1
        )
        _ = await overwriteProxy.registerSource(reregReg, cacheStore: store)
        let reopenedAfterExtRevoke = try await overwriteProxy.obtainOrCreateSession(for: reregReg, cacheStore: store)
        #expect(reopenedAfterExtRevoke !== extRevokedSession)
        #expect(!reopenedAfterExtRevoke.isSessionRevoked)
    }

}
