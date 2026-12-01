import Foundation
import Testing
@testable import CloudTuneCore

@Suite("Slice 3: Uninterrupted Playback, RFC 9110 Validator, Link Expiry, ENOSPC Memory Passthrough & Epoch Abort")
struct Slice3UninterruptedPlaybackTests {

    private func readExact(_ session: MediaCacheSession, at offset: UInt64, length: Int) async throws -> Data {
        var out = Data()
        out.reserveCapacity(length)
        var cursor = offset
        while out.count < length {
            let chunk = try await session.readThroughSession(
                at: cursor,
                maxLength: length - out.count,
                windowCapEnd: offset + UInt64(length)
            )
            if chunk.isEmpty { break }
            out.append(chunk)
            cursor += UInt64(chunk.count)
        }
        return out
    }

    @Test("Link expiration parsing matches dual-platform contract for expire/expires/expired and x-oss-expires + x-oss-date")
    func verifyLinkExpirationDualPlatformContract() throws {
        // 1) expired= absolute epoch seconds (2030-01-01T00:00:00Z = 1893456000)
        let expiredSecURL = URL(string: "https://cdn.example.invalid/track.flac?expired=1893456000&sign=abc")!
        let parsedExpiredSec = Cloud189Protocol.parseLinkExpirationEpochSeconds(expiredSecURL, safetyMarginSeconds: 60)
        #expect(parsedExpiredSec == 1_893_455_940.0)
        #expect(Cloud189Protocol.isLinkNearExpiry(expiredSecURL, nowEpochSeconds: 1_893_455_900.0) == false)
        #expect(Cloud189Protocol.isLinkNearExpiry(expiredSecURL, nowEpochSeconds: 1_893_455_950.0) == true)

        // 2) expired= absolute epoch milliseconds
        let expiredMsURL = URL(string: "https://cdn.example.invalid/track.flac?expired=1893456000000")!
        #expect(Cloud189Protocol.parseLinkExpirationEpochSeconds(expiredMsURL, safetyMarginSeconds: 60) == 1_893_455_940.0)

        // 3) x-oss-expires WITHOUT x-oss-date MUST NOT be misparsed as epoch!
        let ossNoDateURL = URL(string: "https://oss.example.invalid/track.flac?x-oss-expires=3600")!
        #expect(Cloud189Protocol.parseLinkExpirationEpochSeconds(ossNoDateURL, safetyMarginSeconds: 60) == nil)

        // 4) x-oss-expires WITH valid ISO8601 basic x-oss-date (2026-06-01T12:00:00Z = 1780315200 + 3600 - 60 = 1780318740)
        let ossWithDateURL = URL(string: "https://oss.example.invalid/track.flac?x-oss-date=20260601T120000Z&x-oss-expires=3600")!
        let parsedOss = Cloud189Protocol.parseLinkExpirationEpochSeconds(ossWithDateURL, safetyMarginSeconds: 60)
        #expect(parsedOss == 1_780_318_740.0)
        #expect(Cloud189Protocol.isLinkNearExpiry(ossWithDateURL, nowEpochSeconds: 1_780_318_700.0) == false)
        #expect(Cloud189Protocol.isLinkNearExpiry(ossWithDateURL, nowEpochSeconds: 1_780_318_750.0) == true)
    }

    @Test("RFC 9110 §15.3.7.3 AssetVersionValidator enforces strong ETag comparison (rejects weak W/ and missing ETag)")
    func verifyCrossCdnValidatorAndNoBlindSpliceOnMissingEtag() async throws {
        // Unit assertions on AssetVersionValidator (RFC 9110 §8.8.3.2 & §15.3.7.3 strong comparison)
        let strongV1 = AssetVersionValidator(etag: "\"v1\"", lastModified: nil)
        let strongV1Copy = AssetVersionValidator(etag: "\"v1\"", lastModified: nil)
        let weakV1 = AssetVersionValidator(etag: "W/\"v1\"", lastModified: nil)
        let lowerWeakV1 = AssetVersionValidator(etag: "w/\"v1\"", lastModified: nil)
        let weakWithLastMod = AssetVersionValidator(etag: "W/\"v1\"", lastModified: "Mon, 01 Jan 2024 00:00:00 GMT")
        let strongWithLastMod = AssetVersionValidator(etag: "\"v1\"", lastModified: "Mon, 01 Jan 2024 00:00:00 GMT")
        let strongV2 = AssetVersionValidator(etag: "\"v2\"", lastModified: nil)
        let noEtag = AssetVersionValidator(etag: nil, lastModified: "Mon, 01 Jan 2024 00:00:00 GMT")

        #expect(strongV1.matches(strongV1Copy) == true)
        #expect(strongV1.matches(weakV1) == false)
        #expect(weakV1.matches(strongV1) == false)
        #expect(weakV1.matches(weakV1) == false)
        #expect(strongV1.matches(lowerWeakV1) == false)
        #expect(weakWithLastMod.matches(strongWithLastMod) == false)
        #expect(strongV1.matches(strongV2) == false)
        #expect(strongV1.matches(noEtag) == false)
        #expect(strongV1.matches(nil) == false)

        // Live MediaCacheSession test: node 1 returns ETag "v1" for slice 0; node 2 returns SAME length with
        // (a) NO ETag and mutated content, then (b) weak W/"v1" ETag -> BOTH MUST reset storageEpoch instead of blind-splicing!
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-rfc9110-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let store = try CacheStore(cacheDirectory: tempDir)
        let sem = GlobalTransferSemaphore(maxPermits: 4)
        let totalLen: UInt64 = 12_000_000
        let v1Bytes = Data(repeating: 0x11, count: Int(totalLen))
        let v2Bytes = Data(repeating: 0x22, count: Int(totalLen))
        let v3Bytes = Data(repeating: 0x33, count: Int(totalLen))
        let nodePhase = LockedBox(0) // 0 = strong "v1", 1 = missing ETag, 2 = weak W/"v1"

        let fetcher = MockUpstreamFetcher { _, rangeHeader in
            let parsed = rangeHeader.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: totalLen) ?? (start: 0, end: totalLen - 1)
            let phase = nodePhase.withValue { $0 }
            let src = phase == 0 ? v1Bytes : (phase == 1 ? v2Bytes : v3Bytes)
            let sub = src.subdata(in: Int(resolved.start)..<Int(resolved.end + 1))
            var hdrs: [String: String] = [
                "content-range": "bytes \(resolved.start)-\(resolved.end)/\(totalLen)",
                "content-length": "\(sub.count)"
            ]
            if phase == 0 {
                hdrs["etag"] = "\"v1\""
            } else if phase == 2 {
                hdrs["etag"] = "W/\"v1\""
            }
            return (206, hdrs, AsyncThrowingStream { $0.yield(sub); $0.finish() })
        }

        let dest = await store.cacheFileURL(trackId: "rfc-track", originalFileName: "rfc.flac")
        let session = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctRfc",
                trackId: "rfc-track",
                remoteURL: URL(string: "https://cdn1.example.invalid/rfc.flac")!,
                cacheDestinationURL: dest,
                expectedSize: totalLen,
                fileName: "rfc.flac",
                cacheLimitBytes: 64 * 1024 * 1024,
                cacheThreads: 1
            ),
            cacheStore: store,
            semaphore: sem,
            fetcher: fetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        defer { session.revokeAndCancelAll() }

        session.attachReader(initialOffset: 0)
        try await session.ensureMetadataProbed()
        let firstChunk = try await readExact(session, at: 0, length: 4096)
        #expect(firstChunk == Data(repeating: 0x11, count: 4096))
        let epochBefore = session.currentStorageEpoch

        // Switch CDN to node 2 (same length, different bytes, missing ETag) beyond initial 8 MiB prefetch window
        nodePhase.withValue { $0 = 1 }
        let laterChunk = try await readExact(session, at: 11_500_000, length: 4096)
        #expect(laterChunk == Data(repeating: 0x22, count: 4096))
        #expect(session.currentStorageEpoch > epochBefore)
        // Old v1 bytes at offset 0 MUST have been wiped (never spliced with v2!)
        let rereadHead = try await readExact(session, at: 0, length: 4096)
        #expect(rereadHead == Data(repeating: 0x22, count: 4096))
        session.detachReader()

        // Second live session: node 1 returns strong "v1", node 2 returns weak W/"v1" with mutated bytes -> MUST reset epoch (no weak ETag splicing!)
        nodePhase.withValue { $0 = 0 }
        let weakDest = await store.cacheFileURL(trackId: "rfc-weak-track", originalFileName: "rfc-weak.flac")
        let weakSession = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctRfc",
                trackId: "rfc-weak-track",
                remoteURL: URL(string: "https://cdn1.example.invalid/rfc-weak.flac")!,
                cacheDestinationURL: weakDest,
                expectedSize: totalLen,
                fileName: "rfc-weak.flac",
                cacheLimitBytes: 64 * 1024 * 1024,
                cacheThreads: 1
            ),
            cacheStore: store,
            semaphore: sem,
            fetcher: fetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        defer { weakSession.revokeAndCancelAll() }

        weakSession.attachReader(initialOffset: 0)
        try await weakSession.ensureMetadataProbed()
        let weakSessionHead = try await readExact(weakSession, at: 0, length: 4096)
        #expect(weakSessionHead == Data(repeating: 0x11, count: 4096))
        let epochStrong = weakSession.currentStorageEpoch

        nodePhase.withValue { $0 = 2 }
        let weakFar = try await readExact(weakSession, at: 11_500_000, length: 4096)
        #expect(weakFar == Data(repeating: 0x33, count: 4096))
        #expect(weakSession.currentStorageEpoch > epochStrong)
        let rereadWeakHead = try await readExact(weakSession, at: 0, length: 4096)
        #expect(rereadWeakHead == Data(repeating: 0x33, count: 4096))
        let epochAfterWeakFallback = weakSession.currentStorageEpoch
        // Subsequent reads across multi-megabyte offsets under a weak ETag must stream smoothly
        // via single sequential fallback without cross-slice epoch-reset livelock!
        #expect(try await readExact(weakSession, at: 1_048_576, length: 4096) == Data(repeating: 0x33, count: 4096))
        #expect(try await readExact(weakSession, at: 6_000_000, length: 4096) == Data(repeating: 0x33, count: 4096))
        #expect(weakSession.currentStorageEpoch == epochAfterWeakFallback)
        weakSession.detachReader()
    }

    @Test("Shared MediaCacheSession: proactive expiry refresh, 503 self-recovery, 200-only skip-from-0 resume, ENOSPC memory passthrough & DOWNLOAD_FIRST->STREAM_CACHE reuse")
    func verifySharedSessionResilienceAndEnospcMemoryPassthrough() async throws {
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let store = try CacheStore(cacheDirectory: tempDir)
        let sem = GlobalTransferSemaphore(maxPermits: 4)

        // 1) Proactive link expiry refresh + 503 origin self-recovery
        let payload = Data((0..<256_000).map { UInt8(($0 * 13) & 0xFF) })
        let refreshCount = LockedBox(0)
        let saw503Count = LockedBox(0)
        let expiredURL = URL(string: "https://cdn.example.invalid/song.flac?expired=1000000000")!
        let freshURL = URL(string: "https://cdn.example.invalid/song.flac?expired=2100000000")!

        let resilientFetcher = MockUpstreamFetcher { url, rangeHeader in
            #expect(url == freshURL, "Expired link should be refreshed proactively BEFORE hitting upstream")
            let should503 = saw503Count.withValue { c -> Bool in
                if c < 1 { c += 1; return true }
                return false
            }
            if should503 {
                return (503, [:], AsyncThrowingStream { $0.finish() })
            }
            let parsed = rangeHeader.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: UInt64(payload.count)) ?? (start: 0, end: UInt64(payload.count - 1))
            let sub = payload.subdata(in: Int(resolved.start)..<Int(resolved.end + 1))
            return (
                206,
                ["content-range": "bytes \(resolved.start)-\(resolved.end)/\(payload.count)", "content-length": "\(sub.count)"],
                AsyncThrowingStream { $0.yield(sub); $0.finish() }
            )
        }

        let dest1 = await store.cacheFileURL(trackId: "resilient-1", originalFileName: "resilient.flac")
        let sess1 = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctS3",
                trackId: "resilient-1",
                remoteURL: expiredURL,
                cacheDestinationURL: dest1,
                expectedSize: UInt64(payload.count),
                fileName: "resilient.flac",
                cacheLimitBytes: 64 * 1024 * 1024,
                cacheThreads: 2
            ),
            cacheStore: store,
            semaphore: sem,
            fetcher: resilientFetcher,
            urlRefresher: { _, _ in
                refreshCount.withValue { $0 += 1 }
                return freshURL
            },
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        defer { sess1.revokeAndCancelAll() }
        let cachedURL = try await sess1.ensureFullyCached(priority: .activeStreamWindow, parallelThreads: 2)
        #expect(refreshCount.withValue { $0 } >= 1)
        #expect(saw503Count.withValue { $0 } == 1)
        #expect(try Data(contentsOf: cachedURL) == payload)

        // 2) 200-only upstream (supportsRange == false) non-zero offset in-place resume via sequential skip-from-0
        let seqPayload = Data((0..<128_000).map { UInt8(($0 * 7 + 3) & 0xFF) })
        let seqFetcher = MockUpstreamFetcher { _, _ in
            return (
                200,
                ["content-length": "\(seqPayload.count)"],
                AsyncThrowingStream { cont in
                    cont.yield(seqPayload.subdata(in: 0..<64_000))
                    cont.yield(seqPayload.subdata(in: 64_000..<128_000))
                    cont.finish()
                }
            )
        }
        let dest2 = await store.cacheFileURL(trackId: "no-range-1", originalFileName: "norange.flac")
        let sess2 = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctS3",
                trackId: "no-range-1",
                remoteURL: freshURL,
                cacheDestinationURL: dest2,
                expectedSize: UInt64(seqPayload.count),
                fileName: "norange.flac",
                cacheLimitBytes: 64 * 1024 * 1024,
                cacheThreads: 1
            ),
            cacheStore: store,
            semaphore: sem,
            fetcher: seqFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        defer { sess2.revokeAndCancelAll() }
        sess2.attachReader(initialOffset: 80_000)
        try await sess2.ensureMetadataProbed()
        #expect(sess2.knownSupportsRange == false)
        let resumedSlice = try await sess2.readThroughSession(at: 80_000, maxLength: 16_384, windowCapEnd: 96_384)
        #expect(resumedSlice == seqPayload.subdata(in: 80_000..<96_384))
        sess2.detachReader()

        // 3) ENOSPC bounded memory passthrough: playback reads exact bytes from RAM, NEVER records into persisted intervals or session.json!
        let enospcPayload = Data((0..<196_608).map { UInt8(($0 * 17) & 0xFF) })
        let enospcFetcher = MockUpstreamFetcher { _, rangeHeader in
            let parsed = rangeHeader.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: UInt64(enospcPayload.count)) ?? (start: 0, end: UInt64(enospcPayload.count - 1))
            let sub = enospcPayload.subdata(in: Int(resolved.start)..<Int(resolved.end + 1))
            return (
                206,
                ["content-range": "bytes \(resolved.start)-\(resolved.end)/\(enospcPayload.count)", "content-length": "\(sub.count)"],
                AsyncThrowingStream { $0.yield(sub); $0.finish() }
            )
        }
        let dest3 = await store.cacheFileURL(trackId: "enospc-1", originalFileName: "enospc.flac")
        let sess3 = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctS3",
                trackId: "enospc-1",
                remoteURL: freshURL,
                cacheDestinationURL: dest3,
                expectedSize: UInt64(enospcPayload.count),
                fileName: "enospc.flac",
                cacheLimitBytes: 64 * 1024 * 1024,
                cacheThreads: 1
            ),
            cacheStore: store,
            semaphore: sem,
            fetcher: enospcFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        defer { sess3.revokeAndCancelAll() }
        sess3.simulateDiskFullOnWriteForTest = true
        sess3.attachReader(initialOffset: 0)
        try await sess3.ensureMetadataProbed()
        let memRead = try await readExact(sess3, at: 0, length: 65_536)
        #expect(memRead == enospcPayload.prefix(65_536))
        #expect(sess3.isMemoryPassthroughActive == true)
        #expect(sess3.memoryPassthroughCoveredBytes >= 65_536)
        // Persisted intervals MUST remain 0 — memory-only bytes are NEVER persisted!
        #expect(sess3.currentCoveredIntervals.totalCoveredBytes == 0)
        sess3.detachReader()
        #expect(await store.existingCachedFile(trackId: "enospc-1") == nil)

        // 4) DOWNLOAD_FIRST partial failure -> hot-fallback to STREAM_CACHE reuses already-downloaded intervals with 0 re-fetch of covered prefix!
        let hotPayload = Data((0..<1_500_000).map { UInt8(($0 * 29) & 0xFF) })
        let failSecondHalfOnce = LockedBox(true)
        let fetchedRanges = LockedBox<[String]>([])
        let hotFetcher = MockUpstreamFetcher { _, rangeHeader in
            if let r = rangeHeader { fetchedRanges.withValue { $0.append(r) } }
            let parsed = rangeHeader.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: UInt64(hotPayload.count)) ?? (start: 0, end: UInt64(hotPayload.count - 1))
            if resolved.start >= 524_288 && failSecondHalfOnce.withValue({ $0 }) {
                throw URLError(.networkConnectionLost)
            }
            let sub = hotPayload.subdata(in: Int(resolved.start)..<Int(resolved.end + 1))
            return (
                206,
                ["content-range": "bytes \(resolved.start)-\(resolved.end)/\(hotPayload.count)", "content-length": "\(sub.count)"],
                AsyncThrowingStream { $0.yield(sub); $0.finish() }
            )
        }
        let dest4 = await store.cacheFileURL(trackId: "hot-switch-1", originalFileName: "hot.flac")
        let hotSess = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctS3",
                trackId: "hot-switch-1",
                remoteURL: freshURL,
                cacheDestinationURL: dest4,
                expectedSize: UInt64(hotPayload.count),
                fileName: "hot.flac",
                cacheLimitBytes: 64 * 1024 * 1024,
                cacheThreads: 1
            ),
            cacheStore: store,
            semaphore: sem,
            fetcher: hotFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        defer { hotSess.revokeAndCancelAll() }
        // First 512 KiB succeeds during DOWNLOAD_FIRST; second slice fails permanently -> DOWNLOAD_FIRST throws while keeping prefix on disk!
        hotSess.attachReader(initialOffset: 0)
        try await hotSess.ensureMetadataProbed()
        let firstPart = try await readExact(hotSess, at: 0, length: 524_288)
        #expect(firstPart == hotPayload.prefix(524_288))
        hotSess.detachReader()
        #expect(hotSess.currentCoveredIntervals.contiguousAvailable(from: 0) >= 524_288)

        // Now hot-fallback to STREAM_CACHE on the SAME session: reading byte 0..524288 makes ZERO upstream requests!
        fetchedRanges.withValue { $0.removeAll() }
        failSecondHalfOnce.withValue { $0 = false }
        hotSess.attachReader(initialOffset: 0)
        let reusedHead = try await readExact(hotSess, at: 0, length: 65_536)
        #expect(reusedHead == hotPayload.prefix(65_536))
        #expect(!fetchedRanges.withValue { $0 }.contains(where: { $0.hasPrefix("bytes=0-") }))
        hotSess.detachReader()
    }

    @Test("NetworkPathMonitor epoch advance cancels stuck active URLSessionDataTask immediately and releases permit")
    func verifyNetworkEpochCancelsActiveUpstreamTask() async throws {
        let hangingUpstream = try OneShotLoopbackServer { _ in
            // Never close quickly; hold connection open by sleeping on accept handler
            Thread.sleep(forTimeInterval: 10.0)
            return Data("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nlate".utf8)
        }
        defer { hangingUpstream.close() }

        let isolatedPool = UpstreamSessionPool(shardCount: 1)
        defer { isolatedPool.invalidateAndCancel() }

        let monitor = NetworkPathMonitor()
        let epochEvents = LockedBox<[(Bool, UInt64, Bool)]>([])
        _ = monitor.addListener { snap, advanced in
            epochEvents.withValue { $0.append((snap.isOnline, snap.networkEpoch, advanced)) }
            if advanced {
                _ = isolatedPool.onNetworkEpochAdvanced(snap.networkEpoch)
            }
        }
        monitor.simulatePathChangeForTest(isOnline: true, interfaceKey: "wifi")
        let initialEpoch = monitor.networkEpoch

        let fetcher = URLSessionUpstreamStreamFetcher(pool: isolatedPool)
        let targetURL = URL(string: "http://127.0.0.1:\(hangingUpstream.port)/slow.flac")!
        let start = ContinuousClock.now
        let fetchTask = Task {
            try await fetcher.openUpstream(url: targetURL, rangeHeader: nil)
        }
        try await Task.sleep(for: .milliseconds(120))
        // Simulate Wi-Fi -> Cellular switch: must advance epoch and abort hanging task in < 2s (not 10s)!
        monitor.simulatePathChangeForTest(isOnline: true, interfaceKey: "cellular")
        #expect(monitor.networkEpoch == initialEpoch + 1)

        var didThrow = false
        var threwNetworkLost = false
        do {
            _ = try await fetchTask.value
        } catch {
            didThrow = true
            if let urlErr = error as? URLError, urlErr.code == .networkConnectionLost {
                threwNetworkLost = true
            }
        }
        let elapsed = start.duration(to: .now)
        #expect(didThrow == true)
        #expect(threwNetworkLost == true, "Epoch abort must surface URLError.networkConnectionLost, not CancellationError")
        #expect(elapsed < .seconds(4))
    }

    @Test("ENOSPC >=4MiB sliding-window memory passthrough never loops infinitely, unknown-length ensureFullyCached promotes, and oversized ensureFullyCached fails fast")
    func verifyLargeTrackEnospcNoThrashAndEnsureFullyCachedEdgeCases() async throws {
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-edge-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let store = try CacheStore(cacheDirectory: tempDir)
        let sem = GlobalTransferSemaphore(maxPermits: 4)
        let freshURL = URL(string: "https://cdn.example.invalid/large.flac?expired=2100000000")!

        // 1) 5 MiB track (>= 4 MiB multiConnectionThresholdBytes) under ENOSPC: read 1.5 MiB and verify bounded upstream hits!
        let largeTotal: UInt64 = 5 * 1024 * 1024
        let upstreamOpens = LockedBox(0)
        let largeFetcher = MockUpstreamFetcher { _, rangeHeader in
            upstreamOpens.withValue { $0 += 1 }
            let parsed = rangeHeader.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: largeTotal) ?? (start: 0, end: largeTotal - 1)
            let len = Int(resolved.end - resolved.start + 1)
            let startByte = UInt8(resolved.start & 0xFF)
            var bytes = Data(count: len)
            bytes.withUnsafeMutableBytes { raw in
                guard let ptr = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
                for i in 0..<len {
                    ptr[i] = startByte &+ UInt8(i & 0xFF)
                }
            }
            return (
                206,
                ["content-range": "bytes \(resolved.start)-\(resolved.end)/\(largeTotal)", "content-length": "\(len)"],
                AsyncThrowingStream { $0.yield(bytes); $0.finish() }
            )
        }
        let destLarge = await store.cacheFileURL(trackId: "enospc-5mb", originalFileName: "enospc5mb.flac")
        let largeSess = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctEdge",
                trackId: "enospc-5mb",
                remoteURL: freshURL,
                cacheDestinationURL: destLarge,
                expectedSize: largeTotal,
                fileName: "enospc5mb.flac",
                cacheLimitBytes: 64 * 1024 * 1024,
                cacheThreads: 2
            ),
            cacheStore: store,
            semaphore: sem,
            fetcher: largeFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        defer { largeSess.revokeAndCancelAll() }
        largeSess.simulateDiskFullOnWriteForTest = true
        largeSess.attachReader(initialOffset: 0)
        try await largeSess.ensureMetadataProbed()
        let readChunk = try await readExact(largeSess, at: 0, length: 1_572_864)
        #expect(readChunk.count == 1_572_864)
        #expect(largeSess.isMemoryPassthroughActive == true)
        #expect(largeSess.currentCoveredIntervals.totalCoveredBytes == 0)
        let opensAfterRead = upstreamOpens.withValue { $0 }
        #expect(opensAfterRead <= 20, "Bounded RAM window must not thrash or loop infinitely, opens=\(opensAfterRead)")
        largeSess.detachReader()

        // 2) Unknown-length 200 OK stream promotes cleanly in ensureFullyCached (does not race async promotion!)
        let unknownPayload = Data((0..<120_000).map { UInt8(($0 * 11) & 0xFF) })
        let unknownFetcher = MockUpstreamFetcher { _, _ in
            return (
                200,
                [:],
                AsyncThrowingStream { cont in
                    cont.yield(unknownPayload.prefix(60_000))
                    cont.yield(unknownPayload.suffix(60_000))
                    cont.finish()
                }
            )
        }
        let destUnknown = await store.cacheFileURL(trackId: "unknown-len-1", originalFileName: "unknown.flac")
        let unknownSess = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctEdge",
                trackId: "unknown-len-1",
                remoteURL: freshURL,
                cacheDestinationURL: destUnknown,
                expectedSize: 0,
                fileName: "unknown.flac",
                cacheLimitBytes: 64 * 1024 * 1024,
                cacheThreads: 1
            ),
            cacheStore: store,
            semaphore: sem,
            fetcher: unknownFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        defer { unknownSess.revokeAndCancelAll() }
        let promotedUnknown = try await unknownSess.ensureFullyCached(priority: .activeStreamWindow, parallelThreads: 1)
        #expect(try Data(contentsOf: promotedUnknown) == unknownPayload)

        // 3) Oversized video session fails fast in ensureFullyCached (< 2s, never hangs 10s waiting for impossible promotion!)
        let oversizedTotal: UInt64 = 20 * 1024 * 1024
        let oversizedFetcher = MockUpstreamFetcher { _, rangeHeader in
            let parsed = rangeHeader.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: oversizedTotal) ?? (start: 0, end: 1)
            let len = Int(min(UInt64(64), resolved.end - resolved.start + 1))
            return (
                206,
                ["content-range": "bytes \(resolved.start)-\(resolved.start + UInt64(len - 1))/\(oversizedTotal)", "content-length": "\(len)"],
                AsyncThrowingStream { $0.yield(Data(repeating: 0xAA, count: len)); $0.finish() }
            )
        }
        let destOversized = await store.cacheFileURL(trackId: "oversized-vid", originalFileName: "movie.mp4")
        let oversizedSess = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctEdge",
                trackId: "oversized-vid",
                remoteURL: freshURL,
                cacheDestinationURL: destOversized,
                expectedSize: oversizedTotal,
                fileName: "movie.mp4",
                cacheLimitBytes: 16 * 1024 * 1024,
                cacheThreads: 1
            ),
            cacheStore: store,
            semaphore: sem,
            fetcher: oversizedFetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        defer { oversizedSess.revokeAndCancelAll() }
        let fastStart = ContinuousClock.now
        var oversizedThrew = false
        do {
            _ = try await oversizedSess.ensureFullyCached(priority: .activeStreamWindow, parallelThreads: 1)
        } catch {
            oversizedThrew = true
        }
        #expect(oversizedThrew == true)
        #expect(fastStart.duration(to: .now) < .seconds(2))
    }

    @Test("MP4 64-bit largesize box overflow terminates estimateMetadataPrefixEnd cleanly without trapping")
    func verifyMP4LargeBoxSizeOverflowTerminatesCleanly() {
        func makeFtypPrefix() -> Data {
            var d = Data()
            d.append(contentsOf: [0x00, 0x00, 0x00, 0x10]) // size = 16
            d.append(contentsOf: Array("ftyp".utf8))
            d.append(contentsOf: Array("M4A ".utf8))
            d.append(contentsOf: [0x00, 0x00, 0x00, 0x00])
            return d
        }
        func makeLargeBox(type: String, largeSize: UInt64) -> Data {
            var d = Data()
            d.append(contentsOf: [0x00, 0x00, 0x00, 0x01]) // sz32 == 1 -> 64-bit largesize
            d.append(contentsOf: Array(type.utf8))
            var be = largeSize.bigEndian
            withUnsafeBytes(of: &be) { d.append(contentsOf: $0) }
            return d
        }

        // 1) Corrupted 64-bit moov box with UInt64.max must return nil cleanly (no arithmetic overflow trap)
        var corruptMoov = makeFtypPrefix()
        corruptMoov.append(makeLargeBox(type: "moov", largeSize: UInt64.max))
        #expect(AudioMetadataReader.estimateMetadataPrefixEnd(from: corruptMoov) == nil)

        // 2) Corrupted 64-bit non-moov box ("free") with UInt64.max must return nil cleanly
        var corruptFree = makeFtypPrefix()
        corruptFree.append(makeLargeBox(type: "free", largeSize: UInt64.max))
        #expect(AudioMetadataReader.estimateMetadataPrefixEnd(from: corruptFree) == nil)

        // 3) Malformed 64-bit box with largesize < 16 must terminate cleanly
        var tooSmallLarge = makeFtypPrefix()
        tooSmallLarge.append(makeLargeBox(type: "free", largeSize: 12))
        #expect(AudioMetadataReader.estimateMetadataPrefixEnd(from: tooSmallLarge) == nil)

        // 4) Valid 64-bit moov box computes exact end offset
        var validLargeMoov = makeFtypPrefix()
        validLargeMoov.append(makeLargeBox(type: "moov", largeSize: 4096))
        #expect(AudioMetadataReader.estimateMetadataPrefixEnd(from: validLargeMoov) == 16 + 4096)
    }

    @Test("DOWNLOAD_FIRST shared MediaCacheSession releases and closes open promoted handles via releaseSharedSessionIfUnreferenced")
    func verifyDownloadFirstSharedSessionReleaseClosesHandles() async throws {
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-release-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let store = try CacheStore(cacheDirectory: tempDir)
        let sem = GlobalTransferSemaphore(maxPermits: 4)
        let payload = Data((0..<131_072).map { UInt8(($0 * 5 + 1) & 0xFF) })
        let fetcher = MockUpstreamFetcher { _, rangeHeader in
            let parsed = rangeHeader.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: UInt64(payload.count)) ?? (start: 0, end: UInt64(payload.count - 1))
            let sub = payload.subdata(in: Int(resolved.start)..<Int(resolved.end + 1))
            return (
                206,
                ["content-range": "bytes \(resolved.start)-\(resolved.end)/\(payload.count)", "content-length": "\(sub.count)"],
                AsyncThrowingStream { $0.yield(sub); $0.finish() }
            )
        }
        let server = try StreamProxyServer(semaphore: sem, fetcher: fetcher)
        defer { server.shutdownImmediate() }

        let dest = await store.cacheFileURL(trackId: "dl-first-1", originalFileName: "song.flac")
        let reg = StreamSourceRegistration(
            accountHash: "acctDL",
            trackId: "dl-first-1",
            remoteURL: URL(string: "https://cdn.example.invalid/song.flac")!,
            cacheDestinationURL: dest,
            expectedSize: UInt64(payload.count),
            fileName: "song.flac",
            cacheLimitBytes: 64 * 1024 * 1024,
            cacheThreads: 2
        )
        let shared = try await server.acquireOrCreateSharedSession(registration: reg, cacheStore: store)
        let promotedURL = try await shared.ensureFullyCached(priority: .activeStreamWindow, parallelThreads: 2)
        #expect(try Data(contentsOf: promotedURL) == payload)
        #expect(await server.hasActiveOrWarmSession(accountHash: "acctDL", trackId: "dl-first-1") == true)

        // While a reader is attached, releaseSharedSessionIfUnreferenced MUST NOT close it
        shared.attachReader(initialOffset: 0)
        #expect(await server.releaseSharedSessionIfUnreferenced(accountHash: "acctDL", trackId: "dl-first-1", session: shared) == false)
        #expect(shared.isSessionRevoked == false)
        shared.detachReader()

        // Once unreferenced (0 readers, 0 proxy sources, not prefetching), release closes all handles
        let released = await server.releaseSharedSessionIfUnreferenced(accountHash: "acctDL", trackId: "dl-first-1", session: shared)
        #expect(released == true)
        #expect(await server.hasActiveOrWarmSession(accountHash: "acctDL", trackId: "dl-first-1") == false)
        #expect(shared.isSessionRevoked == true)
        #expect(shared.hasOpenFileHandles == false)
        // Promoted cache file on disk must remain intact
        #expect(try Data(contentsOf: promotedURL) == payload)
    }

    @Test("ensureFullyCached fails fast on ENOSPC inside read loop without downloading entire track")
    func verifyEnsureFullyCachedFailsFastOnEnospc() async throws {
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-fast-enospc-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let store = try CacheStore(cacheDirectory: tempDir)
        let sem = GlobalTransferSemaphore(maxPermits: 4)
        let totalLen: UInt64 = 8 * 1024 * 1024 // 8 MiB
        let fetchedBytes = LockedBox<UInt64>(0)
        let fetcher = MockUpstreamFetcher { _, rangeHeader in
            let parsed = rangeHeader.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: totalLen) ?? (start: 0, end: totalLen - 1)
            let len = Int(resolved.end - resolved.start + 1)
            fetchedBytes.withValue { $0 += UInt64(len) }
            let startByte = UInt8(resolved.start & 0xFF)
            var bytes = Data(count: len)
            bytes.withUnsafeMutableBytes { raw in
                guard let ptr = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
                for i in 0..<len { ptr[i] = startByte &+ UInt8(i & 0xFF) }
            }
            return (
                206,
                ["content-range": "bytes \(resolved.start)-\(resolved.end)/\(totalLen)", "content-length": "\(len)"],
                AsyncThrowingStream { $0.yield(bytes); $0.finish() }
            )
        }
        let dest = await store.cacheFileURL(trackId: "fast-enospc", originalFileName: "fast.flac")
        let sess = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctEnospc",
                trackId: "fast-enospc",
                remoteURL: URL(string: "https://cdn.example.invalid/fast.flac")!,
                cacheDestinationURL: dest,
                expectedSize: totalLen,
                fileName: "fast.flac",
                cacheLimitBytes: 64 * 1024 * 1024,
                cacheThreads: 1
            ),
            cacheStore: store,
            semaphore: sem,
            fetcher: fetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        defer { sess.revokeAndCancelAll() }
        sess.simulateDiskFullOnWriteForTest = true

        var threwEnospc = false
        do {
            _ = try await sess.ensureFullyCached(priority: .activeStreamWindow, parallelThreads: 1)
        } catch {
            threwEnospc = error.localizedDescription.contains("ENOSPC")
        }
        #expect(threwEnospc == true)
        #expect(sess.isMemoryPassthroughActive == true)
        let bytesDownloaded = fetchedBytes.withValue { $0 }
        #expect(bytesDownloaded < 2 * 1024 * 1024, "Must fail fast on ENOSPC instead of downloading all 8 MiB, downloaded=\(bytesDownloaded)")

        // Live session still serves RAM-buffered initial bytes to hot-fallback STREAM_CACHE
        sess.attachReader(initialOffset: 0)
        let head = try await readExact(sess, at: 0, length: 65_536)
        #expect(head.count == 65_536)
        #expect(head[0] == 0 && head[1] == 1 && head[2] == 2)
        sess.detachReader()
    }

    @Test("Oversized video version mismatch closes oversizedBlockFDs before unlinking so new writes persist to fresh block files")
    func verifyOversizedVersionMismatchClosesBlockFDsBeforeUnlink() async throws {
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s3-oversized-reset-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let store = try CacheStore(cacheDirectory: tempDir)
        let sem = GlobalTransferSemaphore(maxPermits: 4)
        let totalLen: UInt64 = 12 * 1024 * 1024 // 12 MiB > 10 MiB / 2 -> oversized block pool
        let versionPhase = LockedBox(1)

        let fetcher = MockUpstreamFetcher { _, rangeHeader in
            let parsed = rangeHeader.flatMap { RangeHeaderValidator.parseRequestRange($0) }
            let resolved = parsed?.resolve(totalLength: totalLen) ?? (start: 0, end: totalLen - 1)
            let len = Int(resolved.end - resolved.start + 1)
            let ver = versionPhase.withValue { $0 }
            let fill: UInt8 = ver == 1 ? 0x11 : 0x22
            let etag = ver == 1 ? "\"vid-v1\"" : "\"vid-v2\""
            return (
                206,
                [
                    "content-range": "bytes \(resolved.start)-\(resolved.end)/\(totalLen)",
                    "content-length": "\(len)",
                    "etag": etag
                ],
                AsyncThrowingStream { $0.yield(Data(repeating: fill, count: len)); $0.finish() }
            )
        }

        let dest = await store.cacheFileURL(trackId: "vid-reset-1", originalFileName: "movie.mp4")
        let sess = try await MediaCacheSession(
            registration: StreamSourceRegistration(
                accountHash: "acctVid",
                trackId: "vid-reset-1",
                remoteURL: URL(string: "https://cdn.example.invalid/movie.mp4")!,
                cacheDestinationURL: dest,
                expectedSize: totalLen,
                fileName: "movie.mp4",
                cacheLimitBytes: 10 * 1024 * 1024,
                cacheThreads: 1
            ),
            cacheStore: store,
            semaphore: sem,
            fetcher: fetcher,
            urlRefresher: nil,
            onEdgeURLResolved: nil,
            onStatusUpdate: nil,
            onWriteThroughCompleted: nil,
            onEarlyMetadata: nil
        )
        defer { sess.revokeAndCancelAll() }
        #expect(sess.usesOversizedBlockPool == true)

        sess.attachReader(initialOffset: 0)
        try await sess.ensureMetadataProbed()
        let v1Head = try await readExact(sess, at: 0, length: 4096)
        #expect(v1Head == Data(repeating: 0x11, count: 4096))
        let epochBefore = sess.currentStorageEpoch

        // Locate block-000000.bin inside the session staging directory
        let blk0URL = await store.sessionDirectoryURL(for: "vid-reset-1").appendingPathComponent("block-000000.bin")
        #expect(FileManager.default.fileExists(atPath: blk0URL.path) == true)

        // Switch upstream to version 2 and read beyond initial window so reconcileMetadata resets oversized pool
        versionPhase.withValue { $0 = 2 }
        let v2Far = try await readExact(sess, at: 10_000_000, length: 4096)
        #expect(v2Far == Data(repeating: 0x22, count: 4096))
        #expect(sess.currentStorageEpoch > epochBefore)

        // Now write & read block 0 under version 2: MUST create a fresh blk_00000000.bin on disk (NOT write to unlinked FD!)
        let v2Head = try await readExact(sess, at: 0, length: 4096)
        #expect(v2Head == Data(repeating: 0x22, count: 4096))
        #expect(FileManager.default.fileExists(atPath: blk0URL.path) == true, "Block 0 must exist on disk after version mismatch reset")
        let onDiskHead = try Data(contentsOf: blk0URL).prefix(4096)
        #expect(onDiskHead == Data(repeating: 0x22, count: 4096), "On-disk block 0 must contain v2 bytes, not unlinked FD writes")
        sess.detachReader()
    }

    @Test("SingleFlightCoalescer handles cancel-before-register atomically without spawning or hanging")
    func verifySingleFlightCoalescerCancelBeforeRegisterRace() async throws {
        let coalescer = SingleFlightCoalescer<String, Int>()
        let opCalls = LockedBox(0)

        // 1) Already-cancelled task immediately throws CancellationError with 0 operation calls
        let preCancelled = Task<Int, Error> {
            withUnsafeCurrentTask { $0?.cancel() }
            return try await coalescer.run(key: "k-pre") {
                opCalls.withValue { $0 += 1 }
                return 42
            }
        }
        var threwPre = false
        do { _ = try await preCancelled.value } catch is CancellationError { threwPre = true }
        #expect(threwPre == true)
        #expect(opCalls.withValue { $0 } == 0)

        // 2) Deterministic cancel-before-register race (task cancelled & onCancel fires BEFORE registration acquires lock)
        coalescer.beforeRegisterHookForTest = {
            withUnsafeCurrentTask { $0?.cancel() }
        }
        let racedTask = Task<Int, Error> {
            try await coalescer.run(key: "k-race") {
                opCalls.withValue { $0 += 1 }
                return 99
            }
        }
        var threwRace = false
        do { _ = try await racedTask.value } catch is CancellationError { threwRace = true }
        coalescer.beforeRegisterHookForTest = nil
        #expect(threwRace == true)
        #expect(opCalls.withValue { $0 } == 0, "Cancelled waiter must NEVER spawn an upstream flight")

        // Subsequent non-cancelled call on the same key must succeed cleanly
        let cleanResult = try await coalescer.run(key: "k-race") {
            opCalls.withValue { $0 += 1 }
            return 123
        }
        #expect(cleanResult == 123)
        #expect(opCalls.withValue { $0 } == 1)

        // 3) Cancel-before-register for a second waiter while waiter 1 has an active flight in progress
        let gateStarted = AsyncStream<Void>.makeStream()
        let gateRelease = AsyncStream<Void>.makeStream()
        let waiter1 = Task<Int, Error> {
            try await coalescer.run(key: "k-shared") {
                opCalls.withValue { $0 += 1 }
                gateStarted.continuation.yield(())
                var it = gateRelease.stream.makeAsyncIterator()
                _ = await it.next()
                return 777
            }
        }
        var startedIt = gateStarted.stream.makeAsyncIterator()
        _ = await startedIt.next()

        coalescer.beforeRegisterHookForTest = {
            withUnsafeCurrentTask { $0?.cancel() }
        }
        let waiter2 = Task<Int, Error> {
            try await coalescer.run(key: "k-shared") {
                opCalls.withValue { $0 += 1 }
                return 888
            }
        }
        var waiter2Cancelled = false
        do { _ = try await waiter2.value } catch is CancellationError { waiter2Cancelled = true }
        coalescer.beforeRegisterHookForTest = nil
        #expect(waiter2Cancelled == true)

        gateRelease.continuation.yield(())
        let waiter1Result = try await waiter1.value
        #expect(waiter1Result == 777)
        #expect(opCalls.withValue { $0 } == 2)
    }
}
