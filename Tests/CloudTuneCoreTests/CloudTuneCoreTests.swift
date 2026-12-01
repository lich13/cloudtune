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

private struct MockUpstreamFetcher: UpstreamStreamFetcher {
    let handler: @Sendable (URL, String?) async throws -> (Int, [String: String], AsyncThrowingStream<Data, Error>)

    func openStream(url: URL, rangeHeader: String?) async throws -> (
        statusCode: Int,
        headers: [String: String],
        chunks: AsyncThrowingStream<Data, Error>
    ) {
        try await handler(url, rangeHeader)
    }
}

private func repoRootURL() -> URL {
    URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
}

private let periodicDataPrimeModulus: UInt64 = 4093

@inline(__always)
private func periodicByte(at offset: UInt64, mul: UInt64, add: UInt64 = 0) -> UInt8 {
    let phase = offset % periodicDataPrimeModulus
    return UInt8(((phase &* mul) &+ (phase >> 5) &+ add) & 0xFF)
}

private func makePeriodicData(
    count: Int,
    startOffset: UInt64 = 0,
    mul: UInt64,
    add: UInt64 = 0
) -> Data {
    guard count > 0 else { return Data() }
    var out = Data(count: count)
    out.withUnsafeMutableBytes { raw in
        guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return }
        let seedLen = min(count, Int(periodicDataPrimeModulus))
        var idx = 0
        while idx < seedLen {
            base[idx] = periodicByte(at: startOffset &+ UInt64(idx), mul: mul, add: add)
            idx += 1
        }
        var filled = seedLen
        while filled < count {
            let copyLen = min(filled, count - filled)
            memcpy(base.advanced(by: filled), base, copyLen)
            filled += copyLen
        }
    }
    return out
}

@Suite("CloudTuneCore Protocol, Range Proxy, Concurrency & Keychain Tests", .timeLimit(.minutes(3)))
struct CloudTuneCoreTests {
    @Test("Shared protocol-vectors.json parity (100% top-level keys including playbackFallbackPolicy, HMAC-SHA1, QR & session split, Range, account SHA-256)")
    func verifySharedProtocolVectors() async throws {
        let vectorsURL = repoRootURL().appendingPathComponent("contracts/protocol-vectors.json")
        let data = try Data(contentsOf: vectorsURL)
        let root = try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])

        let expectedTopLevelKeys: Set<String> = [
            "hmacSignature",
            "loginHtmlExtraction",
            "qrPollDateFormat",
            "qrPollPayloads",
            "sessionPayloads",
            "webLoginCallbacks",
            "rangeValidation",
            "playbackFallbackPolicy",
            "accountIsolation"
        ]
        #expect(Set(root.keys) == expectedTopLevelKeys)

        // 1) HMAC-SHA1
        let hmacBlock = try #require(root["hmacSignature"] as? [String: Any])
        let sessionKey = try #require(hmacBlock["sessionKey"] as? String)
        let sessionSecret = try #require(hmacBlock["sessionSecret"] as? String)
        let method = try #require(hmacBlock["method"] as? String)
        let urlString = try #require(hmacBlock["url"] as? String)
        let dateHeader = try #require(hmacBlock["date"] as? String)
        let (reqURI, sig) = try Cloud189Protocol.computeSignature(
            sessionKey: sessionKey,
            sessionSecret: sessionSecret,
            method: method,
            urlString: urlString,
            dateHeader: dateHeader
        )
        #expect(reqURI == (hmacBlock["expectedRequestUri"] as? String))
        #expect("SessionKey=\(sessionKey)&Operate=\(method)&RequestURI=\(reqURI)&Date=\(dateHeader)" == (hmacBlock["expectedPayload"] as? String))
        #expect(sig == (hmacBlock["expectedSignature"] as? String))

        // 2) Login HTML extraction avoiding alt="二维码登录成功"
        let htmlBlock = try #require(root["loginHtmlExtraction"] as? [String: Any])
        let extracted = try Cloud189Protocol.extractLoginParameters(from: try #require(htmlBlock["html"] as? String))
        #expect(extracted.lt == (htmlBlock["expectedLt"] as? String))
        #expect(extracted.paramId == (htmlBlock["expectedParamId"] as? String))
        #expect(extracted.reqId == (htmlBlock["expectedReqId"] as? String))

        // 3) QR poll payloads (redirectUrl / redirectURL / toUrl / states)
        let qrPayloads = try #require(root["qrPollPayloads"] as? [[String: Any]])
        for entry in qrPayloads {
            let parsed = try Cloud189Protocol.parseQrPollPayload(try #require(entry["json"] as? String), statusCode: 200)
            #expect(parsed.state.rawValue == (entry["expectedState"] as? String))
            #expect(parsed.redirectURL == (entry["expectedRedirectUrl"] as? String))
        }

        // 4) Strict session split (JSON with refreshToken vs XML without refreshToken)
        let sessionPayloads = try #require(root["sessionPayloads"] as? [[String: Any]])
        for entry in sessionPayloads {
            let parsed = try Cloud189Protocol.parseSessionResponse(try #require(entry["body"] as? String), statusCode: 200)
            #expect(parsed.activeSession.loginName == (entry["expectedAccountName"] as? String))
            #expect(parsed.activeSession.sessionKey == (entry["expectedSessionKey"] as? String))
            #expect(parsed.activeSession.sessionSecret == (entry["expectedSessionSecret"] as? String))
            #expect(parsed.persistedCredential?.refreshToken == (entry["expectedPersistedRefreshToken"] as? String))
        }

        // 5) Web login callback classifier
        let callbacks = try #require(root["webLoginCallbacks"] as? [[String: Any]])
        for entry in callbacks {
            let urlStr = try #require(entry["url"] as? String)
            let url = try #require(URL(string: urlStr))
            let expected = try #require(entry["shouldIntercept"] as? Bool)
            #expect(Cloud189Protocol.isInterceptableWebLoginCallback(url) == expected)
        }

        // 6) Account SHA-256 bucket isolation
        let accounts = try #require(root["accountIsolation"] as? [[String: Any]])
        for entry in accounts {
            let raw = try #require(entry["rawAccountId"] as? String)
            let expectedHash = try #require(entry["expectedBucketHash"] as? String)
            #expect(Cloud189Protocol.accountBucketHash(for: raw) == expectedHash)
        }

        // 6b) Range & Suffix Range validation parity against protocol-vectors.json
        let rangeBlock = try #require(root["rangeValidation"] as? [String: Any])
        let probeHeader = try #require(rangeBlock["probeRangeHeader"] as? String)
        let midSeekHeader = try #require(rangeBlock["midSeekRangeHeader"] as? String)
        let fullOpenHeader = try #require(rangeBlock["fullOpenRangeHeader"] as? String)
        let partialCR = try #require(rangeBlock["partialContentRangeHeader"] as? String)
        let expectedTotal = UInt64(try #require(rangeBlock["expectedTotalFromContentRange"] as? Int))
        let resumeOffset = UInt64(try #require(rangeBlock["resumeOffset"] as? Int))
        let validResumeCR = try #require(rangeBlock["validResumeContentRange"] as? String)
        let mismatchedResumeCR = try #require(rangeBlock["mismatchedResumeContentRange"] as? String)
        let initialNonZeroOffset = UInt64(try #require(rangeBlock["initialNonZeroOffset"] as? Int))
        let validInitialNonZeroCR = try #require(rangeBlock["validInitialNonZeroContentRange"] as? String)
        let mismatchedInitialNonZeroCR = try #require(rangeBlock["mismatchedInitialNonZeroContentRange"] as? String)
        let suffixRangeHeader = try #require(rangeBlock["suffixRangeHeader"] as? String)
        let suffixTotalLength = UInt64(try #require(rangeBlock["suffixTotalLength"] as? Int))
        let expectedSuffixStart = UInt64(try #require(rangeBlock["expectedSuffixStart"] as? Int))
        let expectedSuffixEnd = UInt64(try #require(rangeBlock["expectedSuffixEnd"] as? Int))
        let validSuffixCR = try #require(rangeBlock["validSuffixContentRange"] as? String)
        let mismatchedSuffixCR = try #require(rangeBlock["mismatchedSuffixContentRange"] as? String)

        #expect(RangeHeaderValidator.parseRequestRange(probeHeader) == ParsedByteRange(start: 0, end: 1))
        #expect(RangeHeaderValidator.canWriteThroughToCache(rangeHeader: probeHeader) == false)
        #expect(RangeHeaderValidator.parseRequestRange(midSeekHeader) == ParsedByteRange(start: initialNonZeroOffset, end: nil))
        #expect(RangeHeaderValidator.canWriteThroughToCache(rangeHeader: midSeekHeader) == false)
        #expect(RangeHeaderValidator.parseRequestRange(fullOpenHeader) == ParsedByteRange(start: 0, end: nil))
        #expect(RangeHeaderValidator.canWriteThroughToCache(rangeHeader: fullOpenHeader) == true)
        #expect(RangeHeaderValidator.extractFullAssetLength(
            statusCode: 206,
            requestHadRange: true,
            contentRangeHeader: partialCR,
            contentLengthHeader: "2"
        ) == expectedTotal)

        try RangeHeaderValidator.validateResumeResponse(
            expectedStartOffset: resumeOffset,
            statusCode: 206,
            contentRangeHeader: validResumeCR
        )
        #expect(throws: CloudTuneError.self) {
            try RangeHeaderValidator.validateResumeResponse(
                expectedStartOffset: resumeOffset,
                statusCode: 206,
                contentRangeHeader: mismatchedResumeCR
            )
        }
        try RangeHeaderValidator.validateResumeResponse(
            expectedStartOffset: initialNonZeroOffset,
            statusCode: 206,
            contentRangeHeader: validInitialNonZeroCR
        )
        #expect(throws: CloudTuneError.self) {
            try RangeHeaderValidator.validateResumeResponse(
                expectedStartOffset: initialNonZeroOffset,
                statusCode: 206,
                contentRangeHeader: mismatchedInitialNonZeroCR
            )
        }
        #expect(throws: CloudTuneError.self) {
            try RangeHeaderValidator.validateResumeResponse(
                expectedStartOffset: initialNonZeroOffset,
                statusCode: 200,
                contentRangeHeader: validInitialNonZeroCR
            )
        }

        let parsedSuffix = try #require(RangeHeaderValidator.parseRequestRange(suffixRangeHeader))
        #expect(parsedSuffix.isSuffix == true)
        #expect(parsedSuffix.headerValue == suffixRangeHeader)
        #expect(RangeHeaderValidator.canWriteThroughToCache(rangeHeader: suffixRangeHeader) == false)
        #expect(RangeHeaderValidator.parseRequestRange("bytes=-0") == nil)
        let resolvedSuffix = try #require(parsedSuffix.resolve(totalLength: suffixTotalLength))
        #expect(resolvedSuffix.start == expectedSuffixStart)
        #expect(resolvedSuffix.end == expectedSuffixEnd)

        let suffixLen = try #require(parsedSuffix.suffixLength)
        let validatedSuffix = try RangeHeaderValidator.validateSuffixResponse(
            suffixLength: suffixLen,
            statusCode: 206,
            contentRangeHeader: validSuffixCR
        )
        #expect(validatedSuffix.start == expectedSuffixStart)
        #expect(validatedSuffix.end == expectedSuffixEnd)
        #expect(validatedSuffix.totalLength == suffixTotalLength)
        #expect(throws: CloudTuneError.self) {
            _ = try RangeHeaderValidator.validateSuffixResponse(
                suffixLength: suffixLen,
                statusCode: 206,
                contentRangeHeader: mismatchedSuffixCR
            )
        }
        #expect(throws: CloudTuneError.self) {
            _ = try RangeHeaderValidator.validateSuffixResponse(
                suffixLength: suffixLen,
                statusCode: 200,
                contentRangeHeader: validSuffixCR
            )
        }

        // QR poll date format vector check
        let qrDateBlock = try #require(root["qrPollDateFormat"] as? [String: Any])
        var cal = Calendar(identifier: .gregorian)
        let tz = try #require(TimeZone(secondsFromGMT: 8 * 3600))
        cal.timeZone = tz
        let comps = DateComponents(
            calendar: cal,
            timeZone: tz,
            year: try #require(qrDateBlock["year"] as? Int),
            month: try #require(qrDateBlock["month"] as? Int),
            day: try #require(qrDateBlock["day"] as? Int),
            hour: try #require(qrDateBlock["hour"] as? Int),
            minute: try #require(qrDateBlock["minute"] as? Int),
            second: try #require(qrDateBlock["second"] as? Int),
            nanosecond: (try #require(qrDateBlock["millisecond"] as? Int)) * 1_000_000
        )
        let formattedQrDate = Cloud189Protocol.formatQrPollDate(try #require(cal.date(from: comps)), timeZone: tz)
        #expect(formattedQrDate == (qrDateBlock["expected"] as? String))

        // 6c) Playback fallback & global remote permit policy parity against protocol-vectors.json
        let fallbackBlock = try #require(root["playbackFallbackPolicy"] as? [String: Any])
        let streamCacheDownloadsFirst = try #require(fallbackBlock["streamCacheDownloadsBeforePlayback"] as? Bool)
        let maxRemotePermits = try #require(fallbackBlock["globalMaxRemotePermits"] as? Int)
        let sampleLargeBytes = UInt64(try #require(fallbackBlock["sampleLargeTrackBytes"] as? Int))
        let sampleSmallBytes = UInt64(try #require(fallbackBlock["sampleSmallTrackBytes"] as? Int))

        #expect(streamCacheDownloadsFirst == false)
        #expect(await GlobalTransferSemaphore().maxPermits == maxRemotePermits)
        #expect(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(
            mode: .streamCache,
            sizeBytes: sampleLargeBytes,
            forceStreamProxy: false
        ) == false)
        #expect(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(
            mode: .streamCache,
            sizeBytes: sampleLargeBytes,
            forceStreamProxy: true
        ) == false)
        #expect(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(
            mode: .streamCache,
            sizeBytes: sampleSmallBytes,
            forceStreamProxy: false
        ) == false)
        #expect(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(
            mode: .downloadFirst,
            sizeBytes: sampleSmallBytes,
            forceStreamProxy: false
        ) == true)
        #expect(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(
            mode: .downloadFirst,
            sizeBytes: sampleLargeBytes,
            forceStreamProxy: true
        ) == false)

        // 7) Unified media extension classification & MIME mapping (including AIFF / AIF / DSF / DFF)
        for losslessName in ["Suite.aiff", "Track.AIF", "Master.dsf", "Studio.DFF", "Aria.flac", "Take.wav", "Album.alac", "Concert.ape"] {
            #expect(Cloud189Protocol.isAudioFile(losslessName) == true)
            #expect(Cloud189Protocol.isLosslessAudioFile(losslessName) == true)
            #expect(Cloud189Protocol.isVideoFile(losslessName) == false)
            #expect(TrackSummary(id: "x", name: losslessName, folderPath: "M", sizeBytes: 1).isLosslessAudio == true)
        }
        for lossyName in ["Song.mp3", "Voice.m4a", "Clip.aac", "Stream.ogg", "Podcast.opus", "Legacy.wma"] {
            #expect(Cloud189Protocol.isAudioFile(lossyName) == true)
            #expect(Cloud189Protocol.isLosslessAudioFile(lossyName) == false)
            #expect(Cloud189Protocol.isVideoFile(lossyName) == false)
        }
        for videoName in ["Live.mp4", "Show.mkv", "Stage.mov", "Film.m4v", "Clip.webm", "Old.avi"] {
            #expect(Cloud189Protocol.isVideoFile(videoName) == true)
            #expect(Cloud189Protocol.isAudioFile(videoName) == false)
        }
        #expect(Cloud189Protocol.guessMimeType(for: "Suite.aiff") == "audio/aiff")
        #expect(Cloud189Protocol.guessMimeType(for: "Track.AIF") == "audio/aiff")
        #expect(Cloud189Protocol.guessMimeType(for: "Master.dsf") == "audio/dsf")
        #expect(Cloud189Protocol.guessMimeType(for: "Studio.DFF") == "audio/dff")
        #expect(Cloud189Protocol.guessMimeType(for: "Aria.flac") == "audio/flac")
        #expect(Cloud189Protocol.guessMimeType(for: "Song.mp3") == "audio/mpeg")
        #expect(Cloud189Protocol.guessMimeType(for: "Album.alac") == "audio/mp4")
        #expect(Cloud189Protocol.guessMimeType(for: "Live.mp4") == "video/mp4")
        #expect(Cloud189Protocol.guessMimeType(for: "Show.mkv") == "video/x-matroska")
        #expect(Cloud189Protocol.guessMimeType(for: "Concert.ape") == "audio/x-ape")
        #expect(Cloud189Protocol.guessMimeType(for: "Notes.txt") == "application/octet-stream")
    }

    @Test("Loopback StreamProxyServer: bytes=0-1 probe never writes cache; full stream writes; non-zero 206 resume succeeds & 200 rejected")
    func verifyStreamProxyRangeAndResumeSafety() async throws {
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-proxy-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let cacheStore = try CacheStore(cacheDirectory: tempDir)
        let fullPayload = Data((0..<8192).map { UInt8($0 & 0xFF) })

        // Case A + B + C: probe bytes=0-1, then interrupted stream that resumes cleanly with 206
        actor DropCounter {
            var didDropOnce = false
            func consumeDrop() -> Bool {
                if !didDropOnce {
                    didDropOnce = true
                    return true
                }
                return false
            }
        }
        let dropCounter = DropCounter()
        let semaphore = GlobalTransferSemaphore(maxPermits: 8)
        let server = try StreamProxyServer(
            semaphore: semaphore,
            fetcher: MockUpstreamFetcher { _, rangeHeader in
                if rangeHeader == "bytes=0-1" {
                    let sub = fullPayload.subdata(in: 0..<2)
                    let stream = AsyncThrowingStream<Data, Error> { c in c.yield(sub); c.finish() }
                    return (206, ["content-length": "2", "content-range": "bytes 0-1/\(fullPayload.count)"], stream)
                }
                if let rangeHeader, let parsed = RangeHeaderValidator.parseRequestRange(rangeHeader), parsed.start > 0 {
                    let start = Int(parsed.start)
                    let sub = fullPayload.subdata(in: start..<fullPayload.count)
                    let stream = AsyncThrowingStream<Data, Error> { c in c.yield(sub); c.finish() }
                    return (
                        206,
                        [
                            "content-length": "\(sub.count)",
                            "content-range": "bytes \(start)-\(fullPayload.count - 1)/\(fullPayload.count)"
                        ],
                        stream
                    )
                }
                let shouldDrop = await dropCounter.consumeDrop()
                let stream = AsyncThrowingStream<Data, Error> { c in
                    if shouldDrop {
                        c.yield(fullPayload.subdata(in: 0..<3000))
                        c.finish(throwing: URLError(.networkConnectionLost))
                    } else {
                        c.yield(fullPayload)
                        c.finish()
                    }
                }
                return (200, ["content-length": "\(fullPayload.count)"], stream)
            }
        )
        defer { Task { await server.shutdown() } }

        let destURL = await cacheStore.cacheFileURL(trackId: "track-1", originalFileName: "aria.flac")
        let streamURL = await server.registerSource(
            StreamSourceRegistration(
                accountHash: "acctA",
                trackId: "track-1",
                remoteURL: URL(string: "https://media.example.invalid/aria.flac")!,
                cacheDestinationURL: destURL,
                expectedSize: UInt64(fullPayload.count),
                fileName: "aria.flac",
                cacheLimitBytes: 256 * 1024 * 1024
            ),
            cacheStore: cacheStore
        )

        // 1) AVPlayer-style bytes=0-1 probe MUST NOT cache 2 bytes
        var probeReq = URLRequest(url: streamURL)
        probeReq.setValue("bytes=0-1", forHTTPHeaderField: "Range")
        let (probeData, probeResp) = try await URLSession.shared.data(for: probeReq)
        #expect((probeResp as? HTTPURLResponse)?.statusCode == 206)
        #expect(probeData.count == 2)
        try await Task.sleep(for: .milliseconds(60))
        #expect(await cacheStore.existingCachedFile(trackId: "track-1") == nil)

        // 2) Full stream drops at 3000 bytes, resumes with 206 from 3000, delivers exact 8192 bytes & caches!
        let (fullData, fullResp) = try await URLSession.shared.data(from: streamURL)
        #expect((fullResp as? HTTPURLResponse)?.statusCode == 200)
        #expect(fullData == fullPayload)
        let cacheCommitDeadline = ContinuousClock.now + .seconds(5)
        while await cacheStore.existingCachedFile(trackId: "track-1") == nil && ContinuousClock.now < cacheCommitDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
        let cachedURL = try #require(await cacheStore.existingCachedFile(trackId: "track-1"))
        #expect(try Data(contentsOf: cachedURL) == fullPayload)

        // 3) Upstream ignoring Range and returning 200 OK on non-zero resume MUST be rejected!
        #expect(throws: CloudTuneError.self) {
            try RangeHeaderValidator.validateResumeResponse(
                expectedStartOffset: 4096,
                statusCode: 200,
                contentRangeHeader: nil
            )
        }
        #expect(throws: CloudTuneError.self) {
            try RangeHeaderValidator.validateResumeResponse(
                expectedStartOffset: 4096,
                statusCode: 206,
                contentRangeHeader: "bytes 0-8191/8192"
            )
        }
    }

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

    @Test("Playback policy: streamCache never pre-downloads full track; downloadFirst timeout bypass & immediate stop on unsupported local codec")
    func verifyPlaybackDecisionAndFailurePolicy() {
        let largeSize: UInt64 = 48 * 1024 * 1024
        #expect(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(mode: .streamCache, sizeBytes: largeSize, forceStreamProxy: false) == false)
        #expect(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(mode: .downloadFirst, sizeBytes: largeSize, forceStreamProxy: false) == true)
        #expect(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(mode: .downloadFirst, sizeBytes: largeSize, forceStreamProxy: true) == false)

        let timeoutFallback = PlaybackDecisionPolicy.classifyPlaybackFailure(
            fileName: "symphony.flac",
            wasLoopbackStream: false,
            wasDownloadPhaseTimeout: true,
            isDecodeOrFormatUnsupported: false,
            priorAttemptCount: 0
        )
        #expect(timeoutFallback == .fallbackToStreamProxyOnce)

        let streamDecodeFallback = PlaybackDecisionPolicy.classifyPlaybackFailure(
            fileName: "symphony.flac",
            wasLoopbackStream: true,
            wasDownloadPhaseTimeout: false,
            isDecodeOrFormatUnsupported: true,
            priorAttemptCount: 0
        )
        #expect(streamDecodeFallback == .fallbackToFullDownloadOnce)

        let localUnsupported = PlaybackDecisionPolicy.classifyPlaybackFailure(
            fileName: "archive_session.ape",
            wasLoopbackStream: false,
            wasDownloadPhaseTimeout: false,
            isDecodeOrFormatUnsupported: true,
            priorAttemptCount: 0
        )
        if case let .stopImmediatelyUnsupportedCodec(msg) = localUnsupported {
            #expect(msg.contains(".ape"))
        } else {
            Issue.record("Expected immediate stop for unsupported local .ape file")
        }
    }

    @Test("Account A/B storage isolation and logout stream revocation")
    func verifyAccountIsolationAndLogoutRevocation() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-acct-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }

        let store = try AccountScopedStore(rootDirectory: root)
        let trackA = TrackSummary(id: "a1", name: "AliceSong.flac", folderPath: "MusicA", sizeBytes: 1024)
        let trackB = TrackSummary(id: "b1", name: "BobSong.flac", folderPath: "MusicB", sizeBytes: 2048)

        try await store.saveLibrary([trackA], for: "alice@example.invalid")
        try await store.saveLibrary([trackB], for: "bob@example.invalid")

        let loadedA = try await store.loadLibrary(for: "alice@example.invalid")
        let loadedB = try await store.loadLibrary(for: "bob@example.invalid")
        #expect(loadedA == [trackA])
        #expect(loadedB == [trackB])

        let sem = GlobalTransferSemaphore(maxPermits: 8)
        let server = try StreamProxyServer(
            semaphore: sem,
            fetcher: MockUpstreamFetcher { _, _ in
                let s = AsyncThrowingStream<Data, Error> { c in c.yield(Data("ok".utf8)); c.finish() }
                return (200, ["content-length": "2"], s)
            }
        )
        defer { Task { await server.shutdown() } }

        let pathsA = try await store.paths(for: "alice@example.invalid")
        let cacheA = try CacheStore(cacheDirectory: pathsA.cacheDir)
        let urlA = await server.registerSource(
            StreamSourceRegistration(
                accountHash: pathsA.bucketHash,
                trackId: "a1",
                remoteURL: URL(string: "https://media.example.invalid/a1.flac")!,
                cacheDestinationURL: pathsA.cacheDir.appendingPathComponent("a1.flac"),
                expectedSize: 2,
                fileName: "a1.flac",
                cacheLimitBytes: 256 * 1024 * 1024
            ),
            cacheStore: cacheA
        )

        await server.revokeAllSources(forAccountHash: pathsA.bucketHash)
        let (_, revokedResp) = try await URLSession.shared.data(from: urlA)
        #expect((revokedResp as? HTTPURLResponse)?.statusCode == 404)
    }

    #if DEBUG
    @Test("Keychain CredentialStateMachine handles DarkWake deferral without false logout or retry loops")
    func verifyKeychainStateMachine() throws {
        let backend = InMemoryKeychainBackend()
        var machine = CredentialStateMachine()

        // DarkWake deferred error must NOT mark missing and must suppress non-GUI / cooldown retries
        backend.setNextReadResult(.deferredBySystem(KeychainLoadResult.cssmErrCSPInDarkWake))
        let t0 = Date()
        let first = machine.load(isInteractiveGUI: false, now: t0, backend: backend)
        #expect(first.credential == nil)
        #expect(first.issue == .deferredBySystem(status: KeychainLoadResult.cssmErrCSPInDarkWake))
        #expect(machine.isKnownMissing == false)
        #expect(backend.readCallCount == 1)

        // Cooldown suppresses repeated interactive call 1s later
        let suppressed = machine.load(isInteractiveGUI: true, now: t0.addingTimeInterval(1.0), backend: backend)
        #expect(suppressed.issue == .deferredBySystem(status: KeychainLoadResult.cssmErrCSPInDarkWake))
        #expect(backend.readCallCount == 1)

        // After cooldown expires and system unlocks, credential loads cleanly
        let cred = try #require(PersistedRefreshCredential(refreshToken: "rt_valid", accountName: "alice@example.invalid"))
        backend.setNextReadResult(.found(cred))
        let recovered = machine.load(isInteractiveGUI: true, now: t0.addingTimeInterval(4.0), backend: backend)
        #expect(recovered.credential == cred)
        #expect(recovered.issue == nil)
        #expect(backend.readCallCount == 2)
    }
    #endif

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

        // Pre-stage a 2-part paused manifest where part 00 is 100% done and part 01 is 50% done
        let taskId = "download:resume-test-01"
        let safeKey = Cloud189Protocol.sanitizeFileName(taskId)
        let partsDir = paths.stagingDir.appendingPathComponent("\(safeKey).parts", isDirectory: true)
        try FileManager.default.createDirectory(at: partsDir, withIntermediateDirectories: true)
        try payload.subdata(in: 0..<300_000).write(to: partsDir.appendingPathComponent("00.part"))
        try payload.subdata(in: 300_000..<450_000).write(to: partsDir.appendingPathComponent("01.part"))

        let savedManifest = StagedDownloadManifest(
            taskId: taskId,
            accountHash: Cloud189Protocol.accountBucketHash(for: accountId),
            trackId: "track-resumable",
            fileName: "ResumableConcert.flac",
            relativeExportSubpath: "ResumableConcert.flac",
            totalSize: UInt64(payloadSize),
            partCount: 2,
            state: "running"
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

    @Test("Cross-origin redirect blocks auth header, cookie, and POST token leaks; API status & fileListAO validated")
    func verifyCrossOriginRedirectProtectionAndApiValidation() async throws {
        // 1) Origin classification checks
        #expect(Cloud189Protocol.isTrustedTianyiOrigin(URL(string: "https://api.cloud.189.cn/listFiles.action")!) == true)
        #expect(Cloud189Protocol.isTrustedTianyiOrigin(URL(string: "https://open.e.189.cn/api/oauth2/refreshToken.do")!) == true)
        #expect(Cloud189Protocol.isTrustedTianyiOrigin(URL(string: "http://api.cloud.189.cn/listFiles.action")!) == false)
        #expect(Cloud189Protocol.isTrustedTianyiOrigin(URL(string: "https://cloud.189.cn.evil.invalid/steal")!) == false)
        #expect(Cloud189Protocol.isTrustedTianyiOrigin(URL(string: "https://api.cloud.189.cn:8443/listFiles.action")!) == false)

        // 2) Real loopback redirect server: 307 cross-origin redirect MUST NOT contact untrusted target
        let targetHitCount = LockedBox(0)
        let targetServer = try OneShotLoopbackServer { _ in
            targetHitCount.withValue { $0 += 1 }
            return Data("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".utf8)
        }
        defer { targetServer.close() }

        let originServer = try OneShotLoopbackServer { [targetPort = targetServer.port] _ in
            let resp = "HTTP/1.1 307 Temporary Redirect\r\nLocation: http://127.0.0.1:\(targetPort)/collect\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            return Data(resp.utf8)
        }
        defer { originServer.close() }

        let transport = URLSessionCloudHTTPTransport()
        if let cookie = HTTPCookie(properties: [
            .domain: "127.0.0.1",
            .path: "/",
            .name: "SESSIONID",
            .value: "secret_cookie"
        ]) {
            await transport.importCookies([cookie])
        }
        var postReq = URLRequest(url: URL(string: "http://127.0.0.1:\(originServer.port)/api/oauth2/refreshToken.do")!)
        postReq.httpMethod = "POST"
        postReq.setValue("sk_secret", forHTTPHeaderField: "SessionKey")
        postReq.setValue("sig_secret", forHTTPHeaderField: "Signature")
        postReq.httpBody = Data("refreshToken=rt_super_secret".utf8)

        await #expect(throws: CloudTuneError.self) {
            _ = try await transport.send(postReq)
        }
        #expect(targetHitCount.withValue { $0 } == 0)

        // 3) Non-2xx JSON and missing fileListAO MUST throw in Cloud189Client
        struct MockTransport: CloudHTTPTransport {
            let statusCode: Int
            let bodyText: String
            func send(_ request: URLRequest) async throws -> CloudHTTPResponse {
                if request.url?.path.contains("getSessionForPC.action") == true {
                    let s = #"{"res_code":0,"loginName":"alice@example.invalid","sessionKey":"sk","sessionSecret":"ss","refreshToken":"rt"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(s.utf8), finalURL: request.url!)
                }
                return CloudHTTPResponse(statusCode: statusCode, body: Data(bodyText.utf8), finalURL: request.url!)
            }
            func importCookies(_ cookies: [HTTPCookie]) async {}
            func clearCookies() async {}
        }

        let gateway502Client = Cloud189Client(transport: MockTransport(statusCode: 502, bodyText: "{}"))
        _ = try await gateway502Client.exchangeRedirectForSessionWithEpoch(redirectURL: "https://m.cloud.189.cn/cb?paras=1")
        await #expect(throws: CloudTuneError.self) {
            _ = try await gateway502Client.listRemoteFolder(folderId: nil)
        }

        let missingAOClient = Cloud189Client(transport: MockTransport(statusCode: 200, bodyText: #"{"res_code":0}"#))
        _ = try await missingAOClient.exchangeRedirectForSessionWithEpoch(redirectURL: "https://m.cloud.189.cn/cb?paras=1")
        await #expect(throws: CloudTuneError.self) {
            _ = try await missingAOClient.scanMusicLibrary(folderId: "f1", folderName: "Music")
        }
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

    @Test("Active stream connection tears down immediately on logout without committing cache, and pull fetcher streams cleanly")
    func verifyActiveStreamLogoutTeardownAndPullFetcher() async throws {
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-teardown-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let cacheStore = try CacheStore(cacheDirectory: tempDir)
        let fullPayload = Data((0..<65_536).map { UInt8($0 & 0xFF) })

        // 1) Pull-based URLSessionUpstreamStreamFetcher reads multi-chunk HTTP response accurately
        let upstreamHTTP = try OneShotLoopbackServer { _ in
            var header = Data("HTTP/1.1 200 OK\r\nContent-Length: \(fullPayload.count)\r\nConnection: close\r\n\r\n".utf8)
            header.append(fullPayload)
            return header
        }
        defer { upstreamHTTP.close() }
        let pullFetcher = URLSessionUpstreamStreamFetcher()
        let opened = try await pullFetcher.openStream(
            url: URL(string: "http://127.0.0.1:\(upstreamHTTP.port)/track.flac")!,
            rangeHeader: nil
        )
        #expect(opened.statusCode == 200)
        var assembled = Data()
        for try await chunk in opened.chunks {
            assembled.append(chunk)
        }
        #expect(assembled == fullPayload)

        // 2) Active mid-flight stream tears down immediately on revokeAllSources without writing cache
        let firstChunkSent = LockedBox(false)
        let clientReadFirstByte = LockedBox(false)
        let semaphore = GlobalTransferSemaphore(maxPermits: 8)
        let proxy = try StreamProxyServer(
            semaphore: semaphore,
            fetcher: MockUpstreamFetcher { _, _ in
                let stream = AsyncThrowingStream<Data, Error> { cont in
                    let task = Task {
                        cont.yield(fullPayload.subdata(in: 0..<16_384))
                        firstChunkSent.withValue { $0 = true }
                        try? await Task.sleep(for: .seconds(15))
                        cont.yield(fullPayload.subdata(in: 16_384..<fullPayload.count))
                        cont.finish()
                    }
                    cont.onTermination = { _ in task.cancel() }
                }
                return (200, ["content-length": "\(fullPayload.count)"], stream)
            }
        )
        defer { Task { await proxy.shutdown() } }

        let destURL = await cacheStore.cacheFileURL(trackId: "live-1", originalFileName: "live.flac")
        let streamURL = await proxy.registerSource(
            StreamSourceRegistration(
                accountHash: "acctLive",
                trackId: "live-1",
                remoteURL: URL(string: "https://media.example.invalid/live.flac")!,
                cacheDestinationURL: destURL,
                expectedSize: UInt64(fullPayload.count),
                fileName: "live.flac",
                cacheLimitBytes: 256 * 1024 * 1024
            ),
            cacheStore: cacheStore
        )

        let clientTask = Task<Int, Never> {
            guard let (bytes, _) = try? await URLSession.shared.bytes(from: streamURL) else {
                return 0
            }
            var count = 0
            do {
                for try await _ in bytes {
                    if count == 0 {
                        clientReadFirstByte.withValue { $0 = true }
                    }
                    count += 1
                }
            } catch {
                return count
            }
            return count
        }

        let chunkDeadline = ContinuousClock.now + .seconds(5)
        while (!firstChunkSent.withValue({ $0 }) || !clientReadFirstByte.withValue({ $0 }))
            && ContinuousClock.now < chunkDeadline {
            try await Task.sleep(for: .milliseconds(15))
        }
        let revokeStart = ContinuousClock.now
        await proxy.revokeAllSources(forAccountHash: "acctLive")
        let receivedBytes = await clientTask.value
        let elapsed = revokeStart.duration(to: .now)
        #expect(elapsed < .seconds(5))
        #expect(receivedBytes < fullPayload.count)
        try await Task.sleep(for: .milliseconds(50))
        #expect(await cacheStore.existingCachedFile(trackId: "live-1") == nil)
        #expect(!FileManager.default.fileExists(atPath: destURL.path))
    }

    @Test("Legacy Tauri macOS migration supports flat com.gosu.cloudtune root, threads, and never overwrites existing account data")
    func verifyLegacyTauriFlatRootMigration() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-mig-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)

        let legacySettings = """
        {
          "refreshToken": "rt_legacy_gosu",
          "accountName": "legacy_user@example.invalid",
          "musicFolderId": "f-legacy-99",
          "musicFolderName": "经典无损收藏",
          "cacheLimitMb": 4096,
          "downloadThreads": 12,
          "cacheThreads": 6,
          "playbackMode": "stream_cache"
        }
        """
        let legacyLibrary = """
        [{"id":"t-leg-1","name":"LegacySong.flac","folderPath":"经典无损收藏","sizeBytes":12345}]
        """
        try Data(legacySettings.utf8).write(to: root.appendingPathComponent("settings.json"))
        try Data(legacyLibrary.utf8).write(to: root.appendingPathComponent("library.json"))

        let store = try AccountScopedStore(rootDirectory: root)
        let migratedCred = try #require(await store.migrateLegacyTauriDataIfPresent())
        #expect(migratedCred.refreshToken == "rt_legacy_gosu")
        #expect(migratedCred.accountName == "legacy_user@example.invalid")

        let migratedSettings = try #require(try await store.loadSettingsIfPresent(for: "legacy_user@example.invalid"))
        #expect(migratedSettings.musicFolder == FolderSelection(id: "f-legacy-99", name: "经典无损收藏"))
        #expect(migratedSettings.cacheLimitMb == 4096)
        #expect(migratedSettings.downloadThreads == 12)
        #expect(migratedSettings.cacheThreads == 6)
        #expect(migratedSettings.playbackMode == .streamCache)

        let migratedTracks = try await store.loadLibrary(for: "legacy_user@example.invalid")
        #expect(migratedTracks.count == 1)
        #expect(migratedTracks.first?.name == "LegacySong.flac")

        // Existing account data MUST NOT be overwritten by migration
        let root2 = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-mig2-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root2) }
        let store2 = try AccountScopedStore(rootDirectory: root2)
        let preExistingSettings = AccountSettings(cacheLimitMb: 8192, downloadThreads: 4, cacheThreads: 2, playbackMode: .downloadFirst)
        try await store2.saveSettings(preExistingSettings, for: "legacy_user@example.invalid")
        try await store2.saveLibrary([TrackSummary(id: "new-1", name: "NewTrack.flac", folderPath: "New", sizeBytes: 99)], for: "legacy_user@example.invalid")
        try Data(legacySettings.utf8).write(to: root2.appendingPathComponent("settings.json"))
        try Data(legacyLibrary.utf8).write(to: root2.appendingPathComponent("library.json"))

        _ = await store2.migrateLegacyTauriDataIfPresent()
        #expect(try #require(try await store2.loadSettingsIfPresent(for: "legacy_user@example.invalid")).cacheLimitMb == 8192)
        #expect(try await store2.loadLibrary(for: "legacy_user@example.invalid").first?.id == "new-1")

        // Logged-out flat root settings.json MUST NOT shadow portable candidate that holds live refreshToken
        let root3 = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-mig3-\(UUID().uuidString)")
        let portable3 = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-port3-\(UUID().uuidString)")
        defer {
            try? FileManager.default.removeItem(at: root3)
            try? FileManager.default.removeItem(at: portable3)
        }
        try FileManager.default.createDirectory(at: root3, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: portable3, withIntermediateDirectories: true)
        try Data(#"{"refreshToken":null,"cacheLimitMb":1024}"#.utf8).write(to: root3.appendingPathComponent("settings.json"))
        try Data(legacySettings.utf8).write(to: portable3.appendingPathComponent("settings.json"))
        let store3 = try AccountScopedStore(rootDirectory: root3)
        let picked = try #require(await store3.migrateLegacyTauriDataIfPresent(candidateRoots: [root3, portable3]))
        #expect(picked.refreshToken == "rt_legacy_gosu")
    }

    @Test("Slice 0: AccountSettings appearance backward compatibility, PlaybackQueueResolver, write-through callback, and on-demand TransferEngine notifications")
    func verifyQueueResolverAppearanceCompatWriteThroughCallbackAndTransferActivity() async throws {
        // 1) Legacy settings JSON without appearanceMode/dynamicColorEnabled decodes cleanly; ModuleTab maps legacy "download" -> .transfers
        let legacyJSON = Data(#"{"cacheLimitMb":2048,"downloadThreads":6,"cacheThreads":3,"playbackMode":"stream_cache"}"#.utf8)
        let decodedLegacy = try JSONDecoder().decode(AccountSettings.self, from: legacyJSON)
        #expect(decodedLegacy.appearanceMode == .system)
        #expect(decodedLegacy.dynamicColorEnabled == false)
        #expect(decodedLegacy.cacheLimitMb == 2048)

        let updatedSettings = AccountSettings(
            cacheLimitMb: 4096,
            downloadThreads: 8,
            cacheThreads: 4,
            playbackMode: .streamCache,
            appearanceMode: .dark,
            dynamicColorEnabled: true
        )
        let encodedUpdated = try JSONEncoder().encode(updatedSettings)
        let roundTripped = try JSONDecoder().decode(AccountSettings.self, from: encodedUpdated)
        #expect(roundTripped.appearanceMode == .dark)
        #expect(roundTripped.dynamicColorEnabled == true)

        let legacyTab = try JSONDecoder().decode(ModuleTab.self, from: Data(#""download""#.utf8))
        #expect(legacyTab == .transfers)

        // 2) PlaybackQueueResolver: Play Next FIFO priority, LoopMode.off boundaries, LoopMode.all wrap, and ad-hoc cloud track
        let t1 = TrackSummary(id: "t1", name: "01.flac", folderPath: "A", sizeBytes: 100)
        let t2 = TrackSummary(id: "t2", name: "02.wav", folderPath: "A", sizeBytes: 100)
        let t3 = TrackSummary(id: "t3", name: "03.mp3", folderPath: "A", sizeBytes: 100)
        let cloudOnly = TrackSummary(id: "cloud-x", name: "Preview.flac", folderPath: "Cloud", sizeBytes: 100)
        #expect(t1.isLosslessAudio == true)
        #expect(t2.isLosslessAudio == true)
        #expect(t3.isLosslessAudio == false)

        let lib = [t1, t2, t3]
        var upNext = PlaybackQueueResolver.insertPlayNext(upNext: [], track: t3)
        upNext = PlaybackQueueResolver.insertPlayNext(upNext: upNext, track: t2)
        #expect(upNext.map(\.id) == ["t2", "t3"])

        let step1 = PlaybackQueueResolver.resolveNext(
            currentTrack: t1,
            libraryTracks: lib,
            upNextQueue: upNext,
            shuffle: false,
            shuffleOrderIds: [],
            loopMode: .off
        )
        #expect(step1.track?.id == "t2")
        #expect(step1.remainingUpNext.map(\.id) == ["t3"])

        // At end of list: LoopMode.off disables skip next; LoopMode.all wraps to t1
        #expect(PlaybackQueueResolver.canSkipNext(
            currentTrack: t3,
            libraryTracks: lib,
            upNextQueue: [],
            shuffle: false,
            shuffleOrderIds: [],
            loopMode: .off
        ) == false)
        #expect(PlaybackQueueResolver.canSkipPrevious(
            currentTrack: t1,
            libraryTracks: lib,
            shuffle: false,
            shuffleOrderIds: [],
            loopMode: .off
        ) == false)
        #expect(PlaybackQueueResolver.resolveNext(
            currentTrack: t3,
            libraryTracks: lib,
            upNextQueue: [],
            shuffle: false,
            shuffleOrderIds: [],
            loopMode: .all
        ).track?.id == "t1")

        // Ad-hoc cloud track not in libraryTracks still steps cleanly into libraryTracks
        #expect(PlaybackQueueResolver.resolveNext(
            currentTrack: cloudOnly,
            libraryTracks: lib,
            upNextQueue: [],
            shuffle: false,
            shuffleOrderIds: [],
            loopMode: .off
        ).track?.id == "t1")

        // upcomingPreview anchors library continuation on upNextQueue.last ?? currentTrack (matching resolveNext)
        let previewOff = PlaybackQueueResolver.upcomingPreview(
            currentTrack: t1,
            libraryTracks: lib,
            upNextQueue: [t3],
            shuffle: false,
            shuffleOrderIds: [],
            loopMode: .off
        )
        #expect(previewOff.map(\.id) == ["t3"])

        let previewAll = PlaybackQueueResolver.upcomingPreview(
            currentTrack: t1,
            libraryTracks: lib,
            upNextQueue: [t3],
            shuffle: false,
            shuffleOrderIds: [],
            loopMode: .all
        )
        #expect(previewAll.map(\.id) == ["t3", "t2"])

        // Concurrent AccountScopedStore.mutateSettings serializes read-modify-write without losing fields
        let concurrentRoot = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-mut-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: concurrentRoot) }
        let concurrentStore = try AccountScopedStore(rootDirectory: concurrentRoot)
        let acctId = "concurrent@example.invalid"
        try await withThrowingTaskGroup(of: Void.self) { group in
            group.addTask {
                _ = try await concurrentStore.mutateSettings(for: acctId) { $0.appearanceMode = .dark }
            }
            group.addTask {
                _ = try await concurrentStore.mutateSettings(for: acctId) { $0.playbackMode = .streamCache }
            }
            group.addTask {
                _ = try await concurrentStore.mutateSettings(for: acctId) { $0.cacheLimitMb = 4096 }
            }
            group.addTask {
                _ = try await concurrentStore.mutateSettings(for: acctId) {
                    $0.downloadThreads = 14
                    $0.cacheThreads = 7
                }
            }
            group.addTask {
                _ = try await concurrentStore.mutateSettings(for: acctId) {
                    $0.musicFolder = FolderSelection(id: "m-1", name: "Lossless")
                }
            }
            try await group.waitForAll()
        }
        let merged = try #require(try await concurrentStore.loadSettingsIfPresent(for: acctId))
        #expect(merged.appearanceMode == .dark)
        #expect(merged.playbackMode == .streamCache)
        #expect(merged.cacheLimitMb == 4096)
        #expect(merged.downloadThreads == 14)
        #expect(merged.cacheThreads == 7)
        #expect(merged.musicFolder == FolderSelection(id: "m-1", name: "Lossless"))

        // 3) StreamProxyServer onWriteThroughCompleted fires ONLY on full write-through, never on bytes=0-1 probe
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-wt-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let cacheStore = try CacheStore(cacheDirectory: tempDir.appendingPathComponent("cache"))
        let payload = Data((0..<8192).map { UInt8($0 & 0xFF) })
        let completedEvents = LockedBox<[(String, String, URL)]>([])
        let semaphore = GlobalTransferSemaphore(maxPermits: 8)
        let proxy = try StreamProxyServer(
            semaphore: semaphore,
            fetcher: MockUpstreamFetcher { _, range in
                if range == "bytes=0-1" {
                    return (
                        206,
                        ["content-range": "bytes 0-1/\(payload.count)", "content-length": "2"],
                        AsyncThrowingStream { c in c.yield(payload.prefix(2)); c.finish() }
                    )
                }
                return (
                    200,
                    ["content-length": "\(payload.count)"],
                    AsyncThrowingStream { c in c.yield(payload); c.finish() }
                )
            },
            onWriteThroughCompleted: { acctHash, tid, url in
                completedEvents.withValue { $0.append((acctHash, tid, url)) }
            }
        )
        let destURL = await cacheStore.cacheFileURL(trackId: "wt-1", originalFileName: "Song.flac")
        let streamURL = await proxy.registerSource(
            StreamSourceRegistration(
                accountHash: "hashA",
                trackId: "wt-1",
                remoteURL: URL(string: "https://media.example.invalid/wt-1.flac")!,
                cacheDestinationURL: destURL,
                expectedSize: UInt64(payload.count),
                fileName: "Song.flac",
                cacheLimitBytes: 64 * 1024 * 1024
            ),
            cacheStore: cacheStore
        )

        var probeReq = URLRequest(url: streamURL)
        probeReq.setValue("bytes=0-1", forHTTPHeaderField: "Range")
        let (_, _) = try await URLSession.shared.data(for: probeReq)
        try await Task.sleep(for: .milliseconds(30))
        #expect(completedEvents.withValue { $0.isEmpty })

        let (fullBytes, _) = try await URLSession.shared.data(from: streamURL)
        #expect(fullBytes == payload)
        let eventDeadline = ContinuousClock.now + .seconds(5)
        while completedEvents.withValue({ $0.isEmpty }) && ContinuousClock.now < eventDeadline {
            try await Task.sleep(for: .milliseconds(15))
        }
        let recordedEvents = completedEvents.withValue { $0 }
        #expect(recordedEvents.count == 1)
        #expect(recordedEvents.first?.0 == "hashA")
        #expect(recordedEvents.first?.1 == "wt-1")
        await proxy.shutdown()

        // 4) TransferEngine onActivityChange transitions active -> idle cleanly
        let activityTransitions = LockedBox<[Bool]>([])
        let engine = TransferEngine(
            semaphore: semaphore,
            onActivityChange: { _, active in
                activityTransitions.withValue { $0.append(active) }
            },
            urlResolver: { _ in URL(string: "https://media.example.invalid/x")! }
        )
        await engine.updateExternalTransferStatus(
            id: "stream:t1",
            accountHash: "hashA",
            status: TransferStatus(id: "stream:t1", label: "01.flac", kind: "stream", state: "running", bytesPerSecond: 1024)
        )
        #expect(await engine.snapshot().hasActiveItems == true)
        await engine.updateExternalTransferStatus(id: "stream:t1", accountHash: "hashA", status: nil)
        #expect(await engine.snapshot().hasActiveItems == false)
        #expect(activityTransitions.withValue { $0 } == [true, false])
    }

    @Test("NowPlayingCoordinator off-MainActor MPMediaItemArtwork callback, NowPlayingMetadata artworkDigest sync, and >1024px AudioMetadataReader downsampling")
    func verifyNowPlayingOffMainActorCallbackArtworkDigestAndDownsampling() async throws {
        let largeAlphaPNG = try Self.makeSyntheticPNGData(width: 1536, height: 1152, includeAlpha: true)
        let largeOpaquePNG = try Self.makeSyntheticPNGData(width: 1400, height: 1400, includeAlpha: false)

        // 1) NowPlayingMetadata precomputes artworkDigest in init and keeps it synced in didSet
        var meta = NowPlayingMetadata(title: "Nocturne", artist: "Chopin", album: "Opus 9", artworkData: largeAlphaPNG)
        #expect(meta.artworkDigest == SHA256.hash(data: largeAlphaPNG))
        meta.artworkData = largeOpaquePNG
        #expect(meta.artworkDigest == SHA256.hash(data: largeOpaquePNG))
        meta.artworkData = nil
        #expect(meta.artworkDigest == nil)

        // 2) MPMediaItemArtwork created on @MainActor MUST safely render on DispatchQueue.global() without _swift_task_checkIsolatedSwift trap
        #if canImport(MediaPlayer)
        struct SendableArtworkBox: @unchecked Sendable {
            let artwork: MPMediaItemArtwork
        }
        let artworkBox = try await MainActor.run {
            let created = try #require(NowPlayingCoordinator.makeMediaArtwork(from: largeAlphaPNG))
            #expect(created.bounds.size.width == 1024)
            #expect(created.bounds.size.height == 768)
            return SendableArtworkBox(artwork: created)
        }

        let renderedOnGlobalQueue: (onMainThread: Bool, size: CGSize?) = await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                let isMain = Thread.isMainThread
                let img = artworkBox.artwork.image(at: CGSize(width: 256, height: 256))
                continuation.resume(returning: (isMain, img?.size))
            }
        }
        #expect(renderedOnGlobalQueue.onMainThread == false)
        let renderedSize = try #require(renderedOnGlobalQueue.size)
        #expect(renderedSize.width > 0 && renderedSize.height > 0)
        #endif

        // 3) AudioMetadataReader downsamples >1024px PNG embedded in audio file to <= 1024px thumbnail and computes artworkDigest
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-art-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)

        let mp3URL = tempDir.appendingPathComponent("SyntheticArtwork.mp3")
        let mp3Bytes = Self.makeMinimalID3v23MP3(
            title: "Nocturne Op.9 No.2",
            artist: "Frederic Chopin",
            album: "Complete Nocturnes",
            pngArtwork: largeAlphaPNG
        )
        try mp3Bytes.write(to: mp3URL, options: .atomic)

        let parsedMeta = await AudioMetadataReader.readRichMetadata(
            from: mp3URL,
            fallbackTitle: "Fallback",
            fallbackAlbum: "FallbackAlbum",
            maxArtworkPixelSize: 1024
        ).nowPlaying
        #expect(parsedMeta.title == "Nocturne Op.9 No.2")
        #expect(parsedMeta.artist == "Frederic Chopin")
        #expect(parsedMeta.album == "Complete Nocturnes")
        let compactArtwork = try #require(parsedMeta.artworkData)
        #expect(parsedMeta.artworkDigest == SHA256.hash(data: compactArtwork))

        let compactSrc = try #require(CGImageSourceCreateWithData(compactArtwork as CFData, nil))
        let compactProps = try #require(CGImageSourceCopyPropertiesAtIndex(compactSrc, 0, nil) as? [CFString: Any])
        let outW = try #require((compactProps[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue)
        let outH = try #require((compactProps[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue)
        #expect(outW == 1024)
        #expect(outH == 768)

        // Opaque >1024px artwork re-encodes to compact JPEG <= 1024px
        let compactOpaque = AudioMetadataReader.compactArtworkData(largeOpaquePNG)
        let opaqueSrc = try #require(CGImageSourceCreateWithData(compactOpaque as CFData, nil))
        #expect((CGImageSourceGetType(opaqueSrc) as String?) == UTType.jpeg.identifier)
        let opaqueProps = try #require(CGImageSourceCopyPropertiesAtIndex(opaqueSrc, 0, nil) as? [CFString: Any])
        #expect((opaqueProps[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue == 1024)
    }

    @Test("Cloud189Client sessionEpoch prevents stale clearSession(ifEpoch:) or in-flight restoreFromRefreshCredential from wiping/overwriting newer login, and StreamProxyServer.revokeSource revokes single token")
    func verifySessionEpochAndSingleSourceRevocation() async throws {
        actor EpochGateTransport: CloudHTTPTransport {
            private var enteredRefresh = false
            private var refreshEnteredCont: CheckedContinuation<Void, Never>?
            private var refreshReleaseCont: CheckedContinuation<Void, Never>?
            private(set) var clearCookiesCount = 0

            func waitUntilEnteredRefresh() async {
                if enteredRefresh { return }
                await withCheckedContinuation { cont in refreshEnteredCont = cont }
            }

            func releaseRefresh() {
                refreshReleaseCont?.resume()
                refreshReleaseCont = nil
            }

            func send(_ request: URLRequest) async throws -> CloudHTTPResponse {
                let url = request.url!
                if url.path.contains("refreshToken.do") {
                    enteredRefresh = true
                    refreshEnteredCont?.resume()
                    refreshEnteredCont = nil
                    await withCheckedContinuation { cont in refreshReleaseCont = cont }
                    let body = #"{"accessToken":"at_stale","refreshToken":"rt_stale_next"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
                }
                if url.path.contains("getSessionForPC.action") {
                    let query = url.query ?? ""
                    if query.contains("redirectURL=") {
                        let body = #"{"res_code":0,"loginName":"fresh_login@example.invalid","accessToken":"at_fresh","refreshToken":"rt_fresh","sessionKey":"sk_fresh","sessionSecret":"ss_fresh"}"#
                        return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
                    }
                    let body = #"{"res_code":0,"loginName":"stale_restore@example.invalid","accessToken":"at_stale","refreshToken":"rt_stale_next","sessionKey":"sk_stale","sessionSecret":"ss_stale"}"#
                    return CloudHTTPResponse(statusCode: 200, body: Data(body.utf8), finalURL: url)
                }
                return CloudHTTPResponse(statusCode: 200, body: Data("{}".utf8), finalURL: url)
            }

            func importCookies(_ cookies: [HTTPCookie]) async {}
            func clearCookies() async { clearCookiesCount += 1 }
        }

        let transport = EpochGateTransport()
        let client = Cloud189Client(transport: transport)
        let initialEpoch = await client.currentSessionEpoch
        #expect(initialEpoch == 0)

        let staleCred = try #require(PersistedRefreshCredential(refreshToken: "rt_stale", accountName: "stale_restore@example.invalid"))
        let restoreTask = Task {
            try await client.restoreSessionProgressive(staleCred)
        }
        await transport.waitUntilEnteredRefresh()

        // Newer interactive web login completes while restoreSessionProgressive is suspended
        _ = try await client.exchangeRedirectForSessionWithEpoch(redirectURL: "https://m.cloud.189.cn/cb?paras=fresh")
        let freshEpoch = await client.currentSessionEpoch
        #expect(freshEpoch == 1)
        #expect(await client.activeSession?.loginName == "fresh_login@example.invalid")

        // Stale clearSession(ifEpoch: 0) MUST NOT wipe the newer login
        await client.clearSession(ifEpoch: initialEpoch)
        #expect(await client.isAuthenticated == true)
        #expect(await client.activeSession?.loginName == "fresh_login@example.invalid")
        #expect(await transport.clearCookiesCount == 0)

        // Releasing in-flight restoreFromRefreshCredential MUST throw CancellationError and preserve fresh session
        await transport.releaseRefresh()
        await #expect(throws: CancellationError.self) {
            _ = try await restoreTask.value
        }
        #expect(await client.activeSession?.loginName == "fresh_login@example.invalid")
        #expect(await client.persistedCredential?.refreshToken == "rt_fresh")

        // Matching epoch clearSession(ifEpoch: freshEpoch) DOES clear
        await client.clearSession(ifEpoch: freshEpoch)
        #expect(await client.isAuthenticated == false)
        #expect(await transport.clearCookiesCount == 1)

        // StreamProxyServer.revokeSource(token:) revokes only the targeted registration
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-rev-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let cacheStore = try CacheStore(cacheDirectory: tempDir)
        let proxy = try StreamProxyServer(
            semaphore: GlobalTransferSemaphore(maxPermits: 4),
            fetcher: MockUpstreamFetcher { _, _ in
                (200, ["content-length": "2"], AsyncThrowingStream { $0.yield(Data("ok".utf8)); $0.finish() })
            }
        )
        defer { Task { await proxy.shutdown() } }
        let reg1 = StreamSourceRegistration(
            token: "tok-stale-1",
            accountHash: "acct1",
            trackId: "t1",
            remoteURL: URL(string: "https://media.example.invalid/1.flac")!,
            cacheDestinationURL: tempDir.appendingPathComponent("1.flac"),
            expectedSize: 2,
            fileName: "1.flac",
            cacheLimitBytes: 1024 * 1024
        )
        let reg2 = StreamSourceRegistration(
            token: "tok-live-2",
            accountHash: "acct1",
            trackId: "t2",
            remoteURL: URL(string: "https://media.example.invalid/2.flac")!,
            cacheDestinationURL: tempDir.appendingPathComponent("2.flac"),
            expectedSize: 2,
            fileName: "2.flac",
            cacheLimitBytes: 1024 * 1024
        )
        let url1 = await proxy.registerSource(reg1, cacheStore: cacheStore)
        let url2 = await proxy.registerSource(reg2, cacheStore: cacheStore)
        await proxy.revokeSource(token: "tok-stale-1")
        let (_, resp1) = try await URLSession.shared.data(from: url1)
        let (_, resp2) = try await URLSession.shared.data(from: url2)
        #expect((resp1 as? HTTPURLResponse)?.statusCode == 404)
        #expect((resp2 as? HTTPURLResponse)?.statusCode == 200)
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

    @Test("Slice 2: StreamProxyServer rejects non-zero Range 200 OK, supports bytes=-512 suffix streaming & retry, serves cached tracks locally with zero upstream hits, and caps registered tokens")
    func verifySlice2StreamProxySuffixInitialRangeAndDirectCacheServing() async throws {
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-s2-proxy-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        let cacheStore = try CacheStore(cacheDirectory: tempDir)
        let payload = Data((0..<10_000).map { UInt8(($0 * 11) & 0xFF) })

        let observedRanges = LockedBox<[String?]>([])
        let upstreamMode = LockedBox("200_on_nonzero")
        let suffixPreResolveFailed = LockedBox(false)
        let suffixMidStreamDropped = LockedBox(false)
        let semaphore = GlobalTransferSemaphore(maxPermits: 4)

        let proxy = try StreamProxyServer(
            semaphore: semaphore,
            fetcher: MockUpstreamFetcher { _, rangeHeader in
                observedRanges.withValue { $0.append(rangeHeader) }
                let mode = upstreamMode.withValue { $0 }
                if mode == "200_on_nonzero" {
                    return (
                        200,
                        ["content-length": "\(payload.count)"],
                        AsyncThrowingStream { $0.yield(payload); $0.finish() }
                    )
                }
                if mode == "bad_suffix_cr" {
                    return (
                        206,
                        ["content-range": "bytes 0-511/\(payload.count)", "content-length": "512"],
                        AsyncThrowingStream { $0.yield(payload.prefix(512)); $0.finish() }
                    )
                }
                if rangeHeader == "bytes=-512" {
                    let shouldFailFirst = suffixPreResolveFailed.withValue { flag -> Bool in
                        if !flag { flag = true; return true }
                        return false
                    }
                    if shouldFailFirst {
                        throw URLError(.networkConnectionLost)
                    }
                    let shouldDropMid = suffixMidStreamDropped.withValue { flag -> Bool in
                        if !flag { flag = true; return true }
                        return false
                    }
                    let slice = payload.subdata(in: 9488..<10_000)
                    let stream = AsyncThrowingStream<Data, Error> { cont in
                        if shouldDropMid {
                            cont.yield(slice.prefix(200))
                            cont.finish(throwing: URLError(.networkConnectionLost))
                        } else {
                            cont.yield(slice)
                            cont.finish()
                        }
                    }
                    return (
                        206,
                        ["content-range": "bytes 9488-9999/\(payload.count)", "content-length": "512"],
                        stream
                    )
                }
                if rangeHeader == "bytes=9688-9999" {
                    let rest = payload.subdata(in: 9688..<10_000)
                    return (
                        206,
                        ["content-range": "bytes 9688-9999/\(payload.count)", "content-length": "\(rest.count)"],
                        AsyncThrowingStream { $0.yield(rest); $0.finish() }
                    )
                }
                throw CloudTuneError.protocolError("Unexpected upstream range: \(String(describing: rangeHeader))")
            }
        )
        defer { Task { await proxy.shutdown() } }

        let destURL = await cacheStore.cacheFileURL(trackId: "s2-track", originalFileName: "Suite.flac")
        let streamURL = await proxy.registerSource(
            StreamSourceRegistration(
                accountHash: "acctS2",
                trackId: "s2-track",
                remoteURL: URL(string: "https://media.example.invalid/s2.flac")!,
                cacheDestinationURL: destURL,
                expectedSize: UInt64(payload.count),
                fileName: "Suite.flac",
                cacheLimitBytes: 64 * 1024 * 1024
            ),
            cacheStore: cacheStore
        )

        // 1) Initial non-zero Range (bytes=65536- or bytes=4096-) receiving 200 OK MUST be rejected with 502 Bad Gateway
        var midSeekReq = URLRequest(url: streamURL)
        midSeekReq.setValue("bytes=4096-", forHTTPHeaderField: "Range")
        let (_, midSeekResp) = try await URLSession.shared.data(for: midSeekReq)
        #expect((midSeekResp as? HTTPURLResponse)?.statusCode == 502)

        // 2) Suffix range receiving mismatched Content-Range (bytes 0-511/10000) MUST be rejected with 502
        upstreamMode.withValue { $0 = "bad_suffix_cr" }
        var badSuffixReq = URLRequest(url: streamURL)
        badSuffixReq.setValue("bytes=-512", forHTTPHeaderField: "Range")
        let (_, badSuffixResp) = try await URLSession.shared.data(for: badSuffixReq)
        #expect((badSuffixResp as? HTTPURLResponse)?.statusCode == 502)

        // 3) Valid bytes=-512 retries bytes=-512 on pre-resolution failure (never bytes=0-), resumes mid-stream from 9688, and never writes cache
        observedRanges.withValue { $0.removeAll() }
        upstreamMode.withValue { $0 = "valid_suffix" }
        var suffixReq = URLRequest(url: streamURL)
        suffixReq.setValue("bytes=-512", forHTTPHeaderField: "Range")
        let (suffixData, suffixResp) = try await URLSession.shared.data(for: suffixReq)
        #expect((suffixResp as? HTTPURLResponse)?.statusCode == 206)
        #expect(suffixData == payload.subdata(in: 9488..<10_000))
        let suffixCalls = observedRanges.withValue { $0 }
        #expect(suffixCalls == ["bytes=-512", "bytes=-512", "bytes=9688-9999"])
        #expect(!suffixCalls.contains("bytes=0-"))
        #expect(await cacheStore.existingCachedFile(trackId: "s2-track") == nil)

        // 4) Once cached locally, StreamProxyServer serves 200, 206 (explicit & suffix), 416, and HEAD with ZERO upstream calls or remote permits!
        let localPayload = Data((0..<150_000).map { UInt8(($0 * 5) & 0xFF) })
        try localPayload.write(to: destURL, options: .atomic)
        _ = try await cacheStore.recordCompletedFile(
            trackId: "s2-track",
            fileURL: destURL,
            sizeBytes: UInt64(localPayload.count),
            limitBytes: 64 * 1024 * 1024
        )
        observedRanges.withValue { $0.removeAll() }
        // Exhaust all remote semaphore permits to prove local cache serving bypasses semaphore!
        for _ in 0..<4 { try await semaphore.acquire() }

        let (cachedFull, cachedFullResp) = try await URLSession.shared.data(from: streamURL)
        #expect((cachedFullResp as? HTTPURLResponse)?.statusCode == 200)
        #expect(cachedFull == localPayload)

        var cachedExplicitReq = URLRequest(url: streamURL)
        cachedExplicitReq.setValue("bytes=1000-2047", forHTTPHeaderField: "Range")
        let (cachedExplicit, cachedExplicitResp) = try await URLSession.shared.data(for: cachedExplicitReq)
        #expect((cachedExplicitResp as? HTTPURLResponse)?.statusCode == 206)
        #expect(cachedExplicit == localPayload.subdata(in: 1000..<2048))

        var cachedSuffixReq = URLRequest(url: streamURL)
        cachedSuffixReq.setValue("bytes=-512", forHTTPHeaderField: "Range")
        let (cachedSuffix, cachedSuffixResp) = try await URLSession.shared.data(for: cachedSuffixReq)
        #expect((cachedSuffixResp as? HTTPURLResponse)?.statusCode == 206)
        #expect(cachedSuffix == localPayload.suffix(512))

        var cached416Req = URLRequest(url: streamURL)
        cached416Req.setValue("bytes=999999-", forHTTPHeaderField: "Range")
        let (_, cached416Resp) = try await URLSession.shared.data(for: cached416Req)
        #expect((cached416Resp as? HTTPURLResponse)?.statusCode == 416)

        var cachedHeadReq = URLRequest(url: streamURL)
        cachedHeadReq.httpMethod = "HEAD"
        let (cachedHeadBody, cachedHeadResp) = try await URLSession.shared.data(for: cachedHeadReq)
        #expect((cachedHeadResp as? HTTPURLResponse)?.statusCode == 200)
        #expect((cachedHeadResp as? HTTPURLResponse)?.value(forHTTPHeaderField: "Content-Length") == "\(localPayload.count)")
        #expect(cachedHeadBody.isEmpty)

        #expect(observedRanges.withValue { $0.isEmpty })
        for _ in 0..<4 { await semaphore.release() }

        // 5) sourcesByToken caps history at <= 128 entries
        for idx in 0..<150 {
            _ = await proxy.registerSource(
                StreamSourceRegistration(
                    token: "tok-cap-\(idx)",
                    accountHash: "acctS2",
                    trackId: "t-\(idx)",
                    remoteURL: URL(string: "https://media.example.invalid/\(idx).flac")!,
                    cacheDestinationURL: tempDir.appendingPathComponent("\(idx).flac"),
                    expectedSize: 10,
                    fileName: "\(idx).flac",
                    cacheLimitBytes: 64 * 1024 * 1024
                ),
                cacheStore: cacheStore
            )
        }
        #expect(await proxy.registeredSourceCount <= 128)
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

        // (e1) .migrated-v2 negative marker written even when no legacy Tauri files exist
        let emptyCandidate = root.appendingPathComponent("no-legacy-here", isDirectory: true)
        try FileManager.default.createDirectory(at: emptyCandidate, withIntermediateDirectories: true)
        let migratedNil = await store.migrateLegacyTauriDataIfPresent(candidateRoots: [emptyCandidate])
        #expect(migratedNil == nil)
        #expect(FileManager.default.fileExists(atPath: root.appendingPathComponent(".migrated-v2").path))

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
          {"id":"ok-2","name":"Second.wav","folderPath":"Disc2","sizeBytes":2048}
        ]
        """
        try Data(mixedLibraryJSON.utf8).write(to: paths.libraryURL, options: .atomic)
        let loadedTracks = try await store.loadLibrary(for: accountId)
        #expect(loadedTracks.map(\.id) == ["ok-1", "ok-2"])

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

        // Orphan staging directory cleaned AFTER manifest restore while preserving active manifest partsDir
        let keptTaskId = "download:keep-me"
        let keptPartsDir = paths.stagingDir.appendingPathComponent("\(Cloud189Protocol.sanitizeFileName(keptTaskId)).parts", isDirectory: true)
        let orphanPartsDir = paths.stagingDir.appendingPathComponent("download_orphan_stale.parts", isDirectory: true)
        try FileManager.default.createDirectory(at: keptPartsDir, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: orphanPartsDir, withIntermediateDirectories: true)
        try Data("partial".utf8).write(to: keptPartsDir.appendingPathComponent("00.part"))
        try Data("orphan".utf8).write(to: orphanPartsDir.appendingPathComponent("00.part"))
        let keptManifest = StagedDownloadManifest(
            taskId: keptTaskId,
            accountHash: paths.bucketHash,
            trackId: "t-keep",
            fileName: "Keep.flac",
            relativeExportSubpath: "Keep.flac",
            totalSize: 1000,
            partCount: 1,
            state: "paused"
        )
        try JSONEncoder().encode([keptManifest]).write(to: paths.transfersURL, options: .atomic)
        await exportEngine.restorePersistedDownloads(for: accountId, accountStore: store)
        #expect(FileManager.default.fileExists(atPath: keptPartsDir.appendingPathComponent("00.part").path))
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
                    let folders = (0..<8).map { #"{"id":"sub\#($0)","name":"Disc\#(8 - $0)"}"# }.joined(separator: ",")
                    let b = #"{"res_code":0,"fileListAO":{"count":8,"folderList":[\#(folders)],"fileList":[]}}"#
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
        #expect(throws: CloudTuneError.self) {
            _ = try RangeHeaderValidator.validateSuffixResponse(
                suffixLength: 16,
                statusCode: 206,
                contentRangeHeader: "bytes 0-\(UInt64.max)/\(UInt64.max)"
            )
        }
        let validSuffix = try RangeHeaderValidator.validateSuffixResponse(
            suffixLength: 16,
            statusCode: 206,
            contentRangeHeader: "bytes 84-99/100"
        )
        #expect(validSuffix.start == 84 && validSuffix.end == 99 && validSuffix.totalLength == 100)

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
            let opened = try await fetcher.openStream(url: urlA, rangeHeader: nil)
            var out = Data()
            for try await chunk in opened.chunks { out.append(chunk) }
            return out
        }()
        async let readB: Data = {
            let opened = try await fetcher.openStream(url: urlB, rangeHeader: nil)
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

        await engine.resumeTransfer(id: repickTaskId, explicitDirectoryURL: exportDir2, accountStore: store)
        let okDeadline = ContinuousClock.now + .seconds(5)
        while await engine.snapshot().hasActiveItems && ContinuousClock.now < okDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let recoveredItem = try #require(await engine.snapshot().items.first { $0.id == repickTaskId })
        #expect(recoveredItem.state == "completed")
        #expect(try Data(contentsOf: exportDir2.appendingPathComponent("Recovered.flac")) == Data(repeating: 0x22, count: 32))
    }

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
            urlRefresherWithFailedURL: { _, _ in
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
        var holdPaused = try await Self.openPausedRangeSocket(url: proxyOversizedURL, rangeSpec: "bytes=0-4194303", initialBodyBytesToRead: 4096)
        defer { if holdPaused.fd >= 0 { Darwin.close(holdPaused.fd) } }

        var warmReq = URLRequest(url: proxyOversizedURL)
        warmReq.setValue("bytes=0-\(twoBlockLen - 1)", forHTTPHeaderField: "Range")
        let (warmBody, warmResp) = try await URLSession.shared.data(for: warmReq)
        #expect((warmResp as? HTTPURLResponse)?.statusCode == 206)
        #expect(warmBody.count == twoBlockLen)
        #expect(FileManager.default.fileExists(atPath: proxyBlock1URL.path))

        // Start c1 for [0, 8 MiB) while BOTH block 0 & block 1 are cached, pause c1 inside block 0, then evict block 1 via blocks 2..9
        var c1Paused = try await Self.openPausedRangeSocket(url: proxyOversizedURL, rangeSpec: "bytes=0-\(twoBlockLen - 1)", initialBodyBytesToRead: 32_768)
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
        let c1FullBody = try await Self.drainSocketRemaining(fd: c1Paused.fd, prefix: c1Paused.bodyPrefix)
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

    private static func makeSyntheticPNGData(width: Int, height: Int, includeAlpha: Bool) throws -> Data {
        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        let bitmapInfo: UInt32 = includeAlpha
            ? CGImageAlphaInfo.premultipliedLast.rawValue
            : CGImageAlphaInfo.noneSkipLast.rawValue
        let ctx = try #require(CGContext(
            data: nil,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: bitmapInfo
        ))
        ctx.setFillColor(red: 0.12, green: 0.28, blue: 0.22, alpha: includeAlpha ? 0.85 : 1.0)
        ctx.fill(CGRect(x: 0, y: 0, width: width, height: height))
        ctx.setFillColor(red: 0.92, green: 0.86, blue: 0.74, alpha: 1.0)
        ctx.fill(CGRect(x: width / 6, y: height / 6, width: (width * 2) / 3, height: (height * 2) / 3))
        let cgImage = try #require(ctx.makeImage())
        let out = NSMutableData()
        let dest = try #require(CGImageDestinationCreateWithData(out, UTType.png.identifier as CFString, 1, nil))
        CGImageDestinationAddImage(dest, cgImage, nil)
        #expect(CGImageDestinationFinalize(dest))
        return out as Data
    }

    private static func makeMinimalID3v23MP3(
        title: String,
        artist: String,
        album: String,
        pngArtwork: Data
    ) -> Data {
        func makeTextFrame(id: String, text: String) -> Data {
            var payload = Data([0x00]) // ISO-8859-1 / ASCII
            payload.append(Data(text.utf8))
            return wrapID3v23Frame(id: id, payload: payload)
        }

        func wrapID3v23Frame(id: String, payload: Data) -> Data {
            var frame = Data(id.utf8.prefix(4))
            var sizeBE = UInt32(payload.count).bigEndian
            withUnsafeBytes(of: &sizeBE) { frame.append(contentsOf: $0) }
            frame.append(contentsOf: [0x00, 0x00])
            frame.append(payload)
            return frame
        }

        var apicPayload = Data([0x00]) // ISO-8859-1
        apicPayload.append(Data("image/png".utf8))
        apicPayload.append(0x00)
        apicPayload.append(0x03) // Front cover
        apicPayload.append(0x00) // Empty description
        apicPayload.append(pngArtwork)

        var frames = Data()
        frames.append(makeTextFrame(id: "TIT2", text: title))
        frames.append(makeTextFrame(id: "TPE1", text: artist))
        frames.append(makeTextFrame(id: "TALB", text: album))
        frames.append(wrapID3v23Frame(id: "APIC", payload: apicPayload))

        let tagSize = frames.count
        let synchsafe: [UInt8] = [
            UInt8((tagSize >> 21) & 0x7F),
            UInt8((tagSize >> 14) & 0x7F),
            UInt8((tagSize >> 7) & 0x7F),
            UInt8(tagSize & 0x7F)
        ]
        var mp3 = Data([0x49, 0x44, 0x33, 0x03, 0x00, 0x00])
        mp3.append(contentsOf: synchsafe)
        mp3.append(frames)

        // Append valid silent MPEG-1 Layer 3 frames (128kbps, 44.1kHz -> 417 bytes/frame)
        var silentFrame = Data([0xFF, 0xFB, 0x90, 0x64])
        silentFrame.append(Data(repeating: 0, count: 413))
        for _ in 0..<6 {
            mp3.append(silentFrame)
        }
        return mp3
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
        let rawWire = try await Self.fetchRawHTTPWireResponse(url: clLessURL)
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

        // 6) Oversized video session detachReader immediately deletes 4 MiB block-*.bin files; prefetch marks session inactive on finish & reactivates on attachReader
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
            onEarlyMetadata: nil
        )
        liveVidSession.attachReader(initialOffset: 0)
        _ = try await liveVidSession.readThroughSession(at: 0, maxLength: 65_536, windowCapEnd: 65_536)
        #expect(liveVidSession.residentOversizedBlockCount >= 1)
        liveVidSession.detachReader()
        #expect(liveVidSession.residentOversizedBlockCount == 0)
        let liveVidDir = await restartedStore.sessionDirectoryURL(for: "live-big-vid")
        let vidPurgeDeadline = ContinuousClock.now + .seconds(5)
        while FileManager.default.fileExists(atPath: liveVidDir.path) && ContinuousClock.now < vidPurgeDeadline {
            try await Task.sleep(for: .milliseconds(10))
        }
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
        await pfSession.startNextTrackPrefetch()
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
        await pfSessionGen1.startNextTrackPrefetch()
        pfSessionGen1.attachReader(initialOffset: 0)
        pfSessionGen1.detachReader()
        pfSessionGen1.attachReader(initialOffset: 0)
        pfSessionGen1.detachReader()
        pfSessionGen1.revokeAndCancelAll()
        let pfGen1Deadline = ContinuousClock.now + .seconds(5)
        while await pfStore.isSessionActive(trackId: "pf-recreated") && ContinuousClock.now < pfGen1Deadline {
            try await Task.sleep(for: .milliseconds(10))
        }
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
        await pfSessionGen2.startNextTrackPrefetch()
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
        let mutWire = try await Self.fetchRawHTTPWireResponse(url: mutateURL)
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
            _ = try await Self.fetchRawHTTPWireResponse(
                url: URL(string: "http://127.0.0.1:\(hangPort)/hang")!,
                receiveTimeoutMs: 120
            )
            Issue.record("Expected fetchRawHTTPWireResponse to throw on SO_RCVTIMEO without peer EOF")
        } catch {
            #expect(String(describing: error).contains("timed out"))
        }
        #expect(acceptedBox.withValue { $0 } >= 0)
    }

    private struct PausedRangeSocket: Sendable {
        var fd: Int32
        var headerText: String
        var bodyPrefix: Data
    }

    private static func openPausedRangeSocket(
        url: URL,
        rangeSpec: String,
        initialBodyBytesToRead: Int
    ) async throws -> PausedRangeSocket {
        try await withCheckedThrowingContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                do {
                    let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
                    guard fd >= 0 else { throw CloudTuneError.storageError("socket failed") }
                    var ownershipTransferred = false
                    defer {
                        if !ownershipTransferred {
                            Darwin.close(fd)
                        }
                    }
                    var rcvBuf: Int32 = 16_384
                    _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcvBuf, socklen_t(MemoryLayout<Int32>.size))
                    var timeout = timeval(tv_sec: 10, tv_usec: 0)
                    _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
                    _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
                    var noSigPipe: Int32 = 1
                    _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
                    var addr = sockaddr_in()
                    addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                    addr.sin_family = sa_family_t(AF_INET)
                    addr.sin_port = UInt16(url.port ?? 80).bigEndian
                    addr.sin_addr.s_addr = inet_addr("127.0.0.1")
                    let connRes = withUnsafePointer(to: &addr) { ptr in
                        ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                            Darwin.connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                        }
                    }
                    guard connRes == 0 else { throw CloudTuneError.storageError("connect failed") }
                    let reqText = "GET \(url.path) HTTP/1.1\r\nHost: 127.0.0.1:\(url.port ?? 80)\r\nRange: \(rangeSpec)\r\nConnection: close\r\n\r\n"
                    try reqText.utf8CString.withUnsafeBytes { raw in
                        guard let base = raw.baseAddress else { return }
                        let count = raw.count - 1
                        var sent = 0
                        while sent < count {
                            let n = Darwin.send(fd, base.advanced(by: sent), count - sent, 0)
                            if n < 0 && errno == EINTR { continue }
                            if n <= 0 { throw CloudTuneError.storageError("send failed") }
                            sent += n
                        }
                    }

                    var raw = Data()
                    let delimiter = Data("\r\n\r\n".utf8)
                    var headerEndIndex: Int?
                    var tmp = [UInt8](repeating: 0, count: 4096)
                    while headerEndIndex == nil {
                        let n = Darwin.recv(fd, &tmp, tmp.count, 0)
                        if n == 0 { throw CloudTuneError.storageError("premature EOF before HTTP header end") }
                        if n < 0 {
                            let err = errno
                            if err == EINTR { continue }
                            throw CloudTuneError.storageError("recv header failed (errno=\(err))")
                        }
                        raw.append(tmp, count: n)
                        if let r = raw.range(of: delimiter) {
                            headerEndIndex = r.upperBound
                        }
                    }
                    let bodyStart = headerEndIndex!
                    let headerText = String(decoding: raw.prefix(bodyStart), as: UTF8.self)
                    var bodyPrefix = Data(raw.dropFirst(bodyStart))
                    while bodyPrefix.count < initialBodyBytesToRead {
                        let want = min(tmp.count, initialBodyBytesToRead - bodyPrefix.count)
                        let n = Darwin.recv(fd, &tmp, want, 0)
                        if n == 0 { break }
                        if n < 0 {
                            let err = errno
                            if err == EINTR { continue }
                            throw CloudTuneError.storageError("recv body prefix failed (errno=\(err))")
                        }
                        bodyPrefix.append(tmp, count: n)
                    }
                    ownershipTransferred = true
                    continuation.resume(returning: PausedRangeSocket(fd: fd, headerText: headerText, bodyPrefix: bodyPrefix))
                } catch {
                    continuation.resume(throwing: error)
                }
            }
        }
    }

    private static func drainSocketRemaining(fd: Int32, prefix: Data) async throws -> Data {
        try await withCheckedThrowingContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                do {
                    var out = prefix
                    var buf = [UInt8](repeating: 0, count: 65_536)
                    while true {
                        let n = Darwin.recv(fd, &buf, buf.count, 0)
                        if n == 0 { break }
                        if n < 0 {
                            let err = errno
                            if err == EINTR { continue }
                            throw CloudTuneError.storageError("drainSocketRemaining recv failed (errno=\(err))")
                        }
                        out.append(buf, count: n)
                    }
                    continuation.resume(returning: out)
                } catch {
                    continuation.resume(throwing: error)
                }
            }
        }
    }

    private static func fetchRawHTTPWireResponse(url: URL, receiveTimeoutMs: Int = 10_000) async throws -> Data {
        try await withCheckedThrowingContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                do {
                    let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
                    guard fd >= 0 else { throw CloudTuneError.storageError("socket failed") }
                    defer { Darwin.close(fd) }
                    let clampedMs = max(1, receiveTimeoutMs)
                    var rcvTimeout = timeval(
                        tv_sec: clampedMs / 1000,
                        tv_usec: __darwin_suseconds_t((clampedMs % 1000) * 1000)
                    )
                    var sndTimeout = timeval(tv_sec: 10, tv_usec: 0)
                    _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &rcvTimeout, socklen_t(MemoryLayout<timeval>.size))
                    _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &sndTimeout, socklen_t(MemoryLayout<timeval>.size))
                    var noSigPipe: Int32 = 1
                    _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
                    var addr = sockaddr_in()
                    addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                    addr.sin_family = sa_family_t(AF_INET)
                    addr.sin_port = UInt16(url.port ?? 80).bigEndian
                    addr.sin_addr.s_addr = inet_addr("127.0.0.1")
                    let connRes = withUnsafePointer(to: &addr) { ptr in
                        ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                            Darwin.connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                        }
                    }
                    guard connRes == 0 else { throw CloudTuneError.storageError("connect failed") }
                    let reqText = "GET \(url.path) HTTP/1.1\r\nHost: 127.0.0.1:\(url.port ?? 80)\r\nConnection: keep-alive\r\n\r\n"
                    try reqText.utf8CString.withUnsafeBytes { raw in
                        guard let base = raw.baseAddress else { return }
                        let count = raw.count - 1
                        var sent = 0
                        while sent < count {
                            let n = Darwin.send(fd, base.advanced(by: sent), count - sent, 0)
                            if n < 0 && errno == EINTR { continue }
                            if n <= 0 { throw CloudTuneError.storageError("send failed") }
                            sent += n
                        }
                    }
                    var out = Data()
                    var buf = [UInt8](repeating: 0, count: 16_384)
                    while true {
                        let n = Darwin.recv(fd, &buf, buf.count, 0)
                        if n == 0 { break }
                        if n < 0 {
                            let err = errno
                            if err == EINTR { continue }
                            if err == EAGAIN || err == EWOULDBLOCK {
                                throw CloudTuneError.storageError("recv timed out waiting for peer EOF")
                            }
                            throw CloudTuneError.storageError("recv failed (errno=\(err))")
                        }
                        out.append(buf, count: n)
                    }
                    continuation.resume(returning: out)
                } catch {
                    continuation.resume(throwing: error)
                }
            }
        }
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
                apiCallCount.withValue { $0 += 1 }
                await resolveGate.enterAndWaitIfClosed()
                let exp = Int(Date().timeIntervalSince1970) + 600
                let body = #"{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/shared.m4a?expired=\#(exp)"}"#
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
        let pfTask = Task { await tailSess.startNextTrackPrefetch() }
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
        let pausedClient = try await Self.openPausedRangeSocket(url: oldStreamURL, rangeSpec: "bytes=0-65535", initialBodyBytesToRead: 256)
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
        let remAfterOverwrite = (try? await Self.drainSocketRemaining(fd: pausedClient.fd, prefix: pausedClient.bodyPrefix)) ?? pausedClient.bodyPrefix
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
            let keptPartsDir = paths.stagingDir.appendingPathComponent("\(Cloud189Protocol.sanitizeFileName(keptTaskId)).parts", isDirectory: true)
            try FileManager.default.createDirectory(at: keptPartsDir, withIntermediateDirectories: true)
            try Data("partial-\(round)".utf8).write(to: keptPartsDir.appendingPathComponent("00.part"))
            let keptManifest = StagedDownloadManifest(
                taskId: keptTaskId,
                accountHash: paths.bucketHash,
                trackId: "t-keep-\(round)",
                fileName: "Keep.flac",
                relativeExportSubpath: "Keep.flac",
                totalSize: 1000,
                partCount: 1,
                state: "paused"
            )
            try JSONEncoder().encode([keptManifest]).write(to: paths.transfersURL, options: .atomic)
            await engine.restorePersistedDownloads(for: accountId, accountStore: store)
            #expect(
                FileManager.default.fileExists(atPath: keptPartsDir.appendingPathComponent("00.part").path),
                "round \(round): late persistManifests must not overwrite transfers.json and orphan keptPartsDir"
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
}

private extension Task where Success == Never, Failure == Never {
    static func WhenReadyRelease(gate: CoreAsyncGate, session: MediaCacheSession) async throws {
        await gate.open()
        try await session.ensureMetadataProbed()
    }
}

private actor CoreAsyncGate {
    private var isOpen: Bool
    private var entered = false
    private var waiters: [CheckedContinuation<Void, Never>] = []
    private var enteredWaiters: [CheckedContinuation<Void, Never>] = []

    init(initiallyOpen: Bool = false) {
        self.isOpen = initiallyOpen
    }

    func reset(open: Bool = false) {
        isOpen = open
        entered = false
        if open {
            let pending = waiters
            waiters.removeAll()
            for w in pending { w.resume() }
        }
    }

    func enterAndWaitIfClosed() async {
        entered = true
        let pendingEntered = enteredWaiters
        enteredWaiters.removeAll()
        for w in pendingEntered { w.resume() }
        guard !isOpen else { return }
        await withCheckedContinuation { cont in
            if isOpen {
                cont.resume()
            } else {
                waiters.append(cont)
            }
        }
    }

    func waitUntilEntered() async {
        if entered { return }
        await withCheckedContinuation { cont in
            if entered {
                cont.resume()
            } else {
                enteredWaiters.append(cont)
            }
        }
    }

    func open() {
        isOpen = true
        let pending = waiters
        waiters.removeAll()
        for w in pending {
            w.resume()
        }
    }
}

private final class LockedBox<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: T
    init(_ value: T) { self.value = value }
    func withValue<R>(_ body: (inout T) -> R) -> R {
        lock.withLock { body(&value) }
    }
}

private final class OneShotLoopbackServer: @unchecked Sendable {
    let port: UInt16
    private let listenFD: Int32
    private let acceptQueue: DispatchQueue
    private let clientQueue: DispatchQueue

    init(responder: @escaping @Sendable (String) -> Data) throws {
        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { throw CloudTuneError.storageError("socket failed") }
        var one: Int32 = 1
        _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")
        let bindRes = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bindRes == 0, Darwin.listen(fd, 32) == 0 else {
            Darwin.close(fd)
            throw CloudTuneError.storageError("bind failed")
        }
        var bound = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        _ = withUnsafeMutablePointer(to: &bound) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.getsockname(fd, $0, &len)
            }
        }
        self.listenFD = fd
        self.port = UInt16(bigEndian: bound.sin_port)
        let acceptQ = DispatchQueue(label: "test.loopback.accept.\(self.port)")
        let clientQ = DispatchQueue(label: "test.loopback.client.\(self.port)", attributes: .concurrent)
        self.acceptQueue = acceptQ
        self.clientQueue = clientQ
        acceptQ.async {
            while true {
                var cAddr = sockaddr_in()
                var cLen = socklen_t(MemoryLayout<sockaddr_in>.size)
                let cfd = withUnsafeMutablePointer(to: &cAddr) { ptr in
                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        Darwin.accept(fd, $0, &cLen)
                    }
                }
                if cfd < 0 {
                    if errno == EINTR { continue }
                    break
                }
                clientQ.async {
                    var noSigPipe: Int32 = 1
                    _ = Darwin.setsockopt(cfd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
                    var ioTimeout = timeval(tv_sec: 5, tv_usec: 0)
                    _ = Darwin.setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &ioTimeout, socklen_t(MemoryLayout<timeval>.size))
                    _ = Darwin.setsockopt(cfd, SOL_SOCKET, SO_SNDTIMEO, &ioTimeout, socklen_t(MemoryLayout<timeval>.size))
                    var reqData = Data()
                    var reqBuf = [UInt8](repeating: 0, count: 4096)
                    let headerEnd = Data("\r\n\r\n".utf8)
                    while reqData.count < 65_536 && reqData.range(of: headerEnd) == nil {
                        let n = Darwin.recv(cfd, &reqBuf, reqBuf.count, 0)
                        if n < 0 && errno == EINTR { continue }
                        if n <= 0 { break }
                        reqData.append(reqBuf, count: n)
                    }
                    let reqText = String(decoding: reqData, as: UTF8.self)
                    let reply = responder(reqText)
                    reply.withUnsafeBytes { raw in
                        guard let base = raw.baseAddress else { return }
                        var sent = 0
                        while sent < raw.count {
                            let n = Darwin.send(cfd, base.advanced(by: sent), raw.count - sent, 0)
                            if n < 0 && errno == EINTR { continue }
                            if n <= 0 { break }
                            sent += n
                        }
                    }
                    _ = Darwin.shutdown(cfd, SHUT_RDWR)
                    Darwin.close(cfd)
                }
            }
        }
    }

    func close() {
        _ = Darwin.shutdown(listenFD, SHUT_RDWR)
        Darwin.close(listenFD)
    }
}
