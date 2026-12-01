package com.gosu.cloudtune.core

import com.gosu.cloudtune.data.AccountStore
import com.gosu.cloudtune.data.CredentialStore
import com.gosu.cloudtune.media.PlaybackSessionBridge
import com.gosu.cloudtune.ui.CloudTuneAppRuntime
import com.gosu.cloudtune.ui.CloudTuneViewModel
import com.gosu.cloudtune.ui.StatusKind
import com.gosu.cloudtune.ui.fixture
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Cloud189ProtocolAndProxyTest {
    private val periodicPrimeModulus = 4093L

    private fun periodicByte(offset: Long, mul: Long, add: Long = 0L): Byte {
        val phase = offset % periodicPrimeModulus
        return (((phase * mul) + (phase ushr 5) + add) and 0xFFL).toByte()
    }

    private fun makePeriodicBytes(count: Int, startOffset: Long = 0L, mul: Long, add: Long = 0L): ByteArray {
        if (count <= 0) return ByteArray(0)
        val out = ByteArray(count)
        val seedLen = minOf(count, periodicPrimeModulus.toInt())
        for (i in 0 until seedLen) {
            out[i] = periodicByte(startOffset + i.toLong(), mul, add)
        }
        var filled = seedLen
        while (filled < count) {
            val copyLen = minOf(filled, count - filled)
            System.arraycopy(out, 0, out, filled, copyLen)
            filled += copyLen
        }
        return out
    }

    private fun locateContractsFile(name: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            val candidate = File(dir, "contracts/$name")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("Could not locate contracts/$name from ${System.getProperty("user.dir")}")
    }

    private suspend fun awaitUntil(
        timeoutMs: Long = 10_000L,
        stepMs: Long = 15L,
        predicate: () -> Boolean
    ) {
        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(1L) * 1_000_000L
        while (!predicate()) {
            if (System.nanoTime() >= deadlineNs) {
                throw AssertionError("Condition was not satisfied within ${timeoutMs}ms")
            }
            delay(stepMs.coerceAtLeast(1L))
        }
    }

    private class PausedRangeSocket(
        val socket: java.net.Socket,
        val headerText: String,
        val bodyPrefix: ByteArray
    ) : AutoCloseable {
        override fun close() {
            runCatching { socket.close() }
        }
    }

    private fun openPausedRangeSocket(
        url: String,
        rangeSpec: String,
        initialBodyBytesToRead: Int
    ): PausedRangeSocket {
        val parsed = URI(url)
        val sock = java.net.Socket()
        var transferred = false
        try {
            sock.receiveBufferSize = 16_384
            sock.soTimeout = 10_000
            sock.tcpNoDelay = true
            sock.connect(java.net.InetSocketAddress("127.0.0.1", parsed.port), 5_000)
            val req = "GET ${parsed.rawPath} HTTP/1.1\r\nHost: 127.0.0.1:${parsed.port}\r\nRange: $rangeSpec\r\nConnection: close\r\n\r\n"
            sock.getOutputStream().apply {
                write(req.toByteArray(Charsets.UTF_8))
                flush()
            }
            val input = sock.getInputStream()
            val raw = java.io.ByteArrayOutputStream()
            val tmp = ByteArray(4096)
            var headerEnd = -1
            while (headerEnd < 0) {
                val n = input.read(tmp)
                if (n <= 0) throw IOException("Premature EOF before HTTP header end")
                raw.write(tmp, 0, n)
                val cur = raw.toByteArray()
                for (i in 0..(cur.size - 4)) {
                    if (cur[i] == '\r'.code.toByte() &&
                        cur[i + 1] == '\n'.code.toByte() &&
                        cur[i + 2] == '\r'.code.toByte() &&
                        cur[i + 3] == '\n'.code.toByte()
                    ) {
                        headerEnd = i + 4
                        break
                    }
                }
            }
            val snapshot = raw.toByteArray()
            val headerText = String(snapshot, 0, headerEnd, Charsets.UTF_8)
            val bodyOut = java.io.ByteArrayOutputStream()
            if (snapshot.size > headerEnd) {
                bodyOut.write(snapshot, headerEnd, snapshot.size - headerEnd)
            }
            while (bodyOut.size() < initialBodyBytesToRead) {
                val want = minOf(tmp.size, initialBodyBytesToRead - bodyOut.size())
                val n = input.read(tmp, 0, want)
                if (n < 0) break
                if (n > 0) bodyOut.write(tmp, 0, n)
            }
            transferred = true
            return PausedRangeSocket(sock, headerText, bodyOut.toByteArray())
        } finally {
            if (!transferred) {
                runCatching { sock.close() }
            }
        }
    }

    private fun drainSocketRemaining(paused: PausedRangeSocket): ByteArray {
        val out = java.io.ByteArrayOutputStream(paused.bodyPrefix.size + 65_536)
        out.write(paused.bodyPrefix)
        val buf = ByteArray(65_536)
        val input = paused.socket.getInputStream()
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun verifySharedProtocolVectors() {
        val root = JSONObject(locateContractsFile("protocol-vectors.json").readText(Charsets.UTF_8))

        // 1) HMAC-SHA1
        val hmac = root.getJSONObject("hmacSignature")
        val (reqUri, sig) = Cloud189Protocol.computeSignature(
            sessionKey = hmac.getString("sessionKey"),
            sessionSecret = hmac.getString("sessionSecret"),
            method = hmac.getString("method"),
            urlString = hmac.getString("url"),
            dateHeader = hmac.getString("date")
        )
        assertEquals(hmac.getString("expectedRequestUri"), reqUri)
        assertEquals(
            hmac.getString("expectedPayload"),
            "SessionKey=${hmac.getString("sessionKey")}&Operate=${hmac.getString("method")}&RequestURI=$reqUri&Date=${hmac.getString("date")}"
        )
        assertEquals(hmac.getString("expectedSignature"), sig)

        // 2) Login HTML extraction avoiding alt="二维码登录成功"
        val htmlBlock = root.getJSONObject("loginHtmlExtraction")
        val extracted = Cloud189Protocol.extractLoginParameters(htmlBlock.getString("html"))
        assertEquals(htmlBlock.getString("expectedLt"), extracted.lt)
        assertEquals(htmlBlock.getString("expectedParamId"), extracted.paramId)
        assertEquals(htmlBlock.getString("expectedReqId"), extracted.reqId)

        // 2b) QR poll timestamp formatting vector
        val qrDate = root.getJSONObject("qrPollDateFormat")
        val qrInstant = java.time.ZonedDateTime.of(
            qrDate.getInt("year"),
            qrDate.getInt("month"),
            qrDate.getInt("day"),
            qrDate.getInt("hour"),
            qrDate.getInt("minute"),
            qrDate.getInt("second"),
            qrDate.getInt("millisecond") * 1_000_000,
            java.time.ZoneOffset.UTC
        ).toInstant()
        assertEquals(
            qrDate.getString("expected"),
            Cloud189Protocol.formatQrPollDate(qrInstant, java.time.ZoneOffset.UTC)
        )

        // 3) QR poll payloads
        val qrArr = root.getJSONArray("qrPollPayloads")
        for (i in 0 until qrArr.length()) {
            val entry = qrArr.getJSONObject(i)
            val parsed = Cloud189Protocol.parseQrPollPayload(entry.getString("json"), 200)
            assertEquals(entry.getString("expectedState"), parsed.state.wireValue)
            val expectedRedirect = if (entry.isNull("expectedRedirectUrl")) null else entry.getString("expectedRedirectUrl")
            assertEquals(expectedRedirect, parsed.redirectUrl)
        }

        // 4) Strict session split (JSON vs XML)
        val sessArr = root.getJSONArray("sessionPayloads")
        for (i in 0 until sessArr.length()) {
            val entry = sessArr.getJSONObject(i)
            val parsed = Cloud189Protocol.parseSessionResponse(entry.getString("body"), 200)
            assertEquals(entry.getString("expectedAccountName"), parsed.activeSession.loginName)
            assertEquals(entry.getString("expectedSessionKey"), parsed.activeSession.sessionKey)
            assertEquals(entry.getString("expectedSessionSecret"), parsed.activeSession.sessionSecret)
            val expectedRt = if (entry.isNull("expectedPersistedRefreshToken")) null else entry.getString("expectedPersistedRefreshToken")
            assertEquals(expectedRt, parsed.persistedCredential?.refreshToken)
        }

        // 5) Web login callback classifier
        val cbArr = root.getJSONArray("webLoginCallbacks")
        for (i in 0 until cbArr.length()) {
            val entry = cbArr.getJSONObject(i)
            assertEquals(
                entry.getBoolean("shouldIntercept"),
                Cloud189Protocol.isInterceptableWebLoginCallback(entry.getString("url"))
            )
        }

        // 6) Range validation vectors (probe, mid-seek, full-open, initial non-zero, resume, and suffix ranges)
        val rv = root.getJSONObject("rangeValidation")
        val probeHeader = rv.getString("probeRangeHeader")
        val midSeekHeader = rv.getString("midSeekRangeHeader")
        val fullOpenHeader = rv.getString("fullOpenRangeHeader")
        val partialCrHeader = rv.getString("partialContentRangeHeader")
        val expectedTotalFromCr = rv.getLong("expectedTotalFromContentRange")
        assertEquals(ParsedByteRange(0L, 1L), RangeHeaderValidator.parseRequestRange(probeHeader))
        assertEquals(ParsedByteRange(65536L, null), RangeHeaderValidator.parseRequestRange(midSeekHeader))
        assertEquals(ParsedByteRange(0L, null), RangeHeaderValidator.parseRequestRange(fullOpenHeader))
        assertEquals(
            expectedTotalFromCr,
            RangeHeaderValidator.extractFullAssetLength(206, true, partialCrHeader, "2")
        )

        val resumeOffset = rv.getLong("resumeOffset")
        val validResumeCr = rv.getString("validResumeContentRange")
        val mismatchedResumeCr = rv.getString("mismatchedResumeContentRange")
        RangeHeaderValidator.validateResumeResponse(resumeOffset, 206, validResumeCr)
        assertThrows(CloudTuneException::class.java) {
            RangeHeaderValidator.validateResumeResponse(resumeOffset, 206, mismatchedResumeCr)
        }
        assertThrows(CloudTuneException::class.java) {
            RangeHeaderValidator.validateResumeResponse(resumeOffset, 200, validResumeCr)
        }

        val initialNonZeroOffset = rv.getLong("initialNonZeroOffset")
        val validInitialNonZeroCr = rv.getString("validInitialNonZeroContentRange")
        val mismatchedInitialNonZeroCr = rv.getString("mismatchedInitialNonZeroContentRange")
        RangeHeaderValidator.validateResumeResponse(initialNonZeroOffset, 206, validInitialNonZeroCr)
        assertThrows(CloudTuneException::class.java) {
            RangeHeaderValidator.validateResumeResponse(initialNonZeroOffset, 206, mismatchedInitialNonZeroCr)
        }
        assertThrows(CloudTuneException::class.java) {
            RangeHeaderValidator.validateResumeResponse(initialNonZeroOffset, 200, validInitialNonZeroCr)
        }

        val suffixHeader = rv.getString("suffixRangeHeader")
        val suffixTotal = rv.getLong("suffixTotalLength")
        val expectedSuffixStart = rv.getLong("expectedSuffixStart")
        val expectedSuffixEnd = rv.getLong("expectedSuffixEnd")
        val validSuffixCr = rv.getString("validSuffixContentRange")
        val mismatchedSuffixCr = rv.getString("mismatchedSuffixContentRange")
        val parsedSuffix = RangeHeaderValidator.parseRequestRange(suffixHeader)
        assertNotNull(parsedSuffix)
        assertTrue(parsedSuffix!!.isSuffix)
        assertEquals(suffixHeader, parsedSuffix.headerValue)
        assertEquals(expectedSuffixStart to expectedSuffixEnd, parsedSuffix.resolve(suffixTotal))
        val validatedSuffixCr = RangeHeaderValidator.validateSuffixResponse(
            parsedSuffix.suffixLength!!,
            206,
            validSuffixCr
        )
        assertEquals(expectedSuffixStart, validatedSuffixCr.start)
        assertEquals(expectedSuffixEnd, validatedSuffixCr.end)
        assertEquals(suffixTotal, validatedSuffixCr.totalLength)
        assertThrows(CloudTuneException::class.java) {
            RangeHeaderValidator.validateSuffixResponse(parsedSuffix.suffixLength!!, 206, mismatchedSuffixCr)
        }
        assertThrows(CloudTuneException::class.java) {
            RangeHeaderValidator.validateSuffixResponse(parsedSuffix.suffixLength!!, 200, validSuffixCr)
        }
        assertNull(RangeHeaderValidator.parseRequestRange("bytes=-0"))

        // 6b) Playback fallback policy & global remote permit cap vectors
        val fallbackPolicy = root.getJSONObject("playbackFallbackPolicy")
        val streamCacheDownloadsFirst = fallbackPolicy.getBoolean("streamCacheDownloadsBeforePlayback")
        val expectedMaxPermits = fallbackPolicy.getInt("globalMaxRemotePermits")
        val sampleLargeBytes = fallbackPolicy.getLong("sampleLargeTrackBytes")
        val sampleSmallBytes = fallbackPolicy.getLong("sampleSmallTrackBytes")
        assertFalse(streamCacheDownloadsFirst)
        assertEquals(expectedMaxPermits, GlobalTransferLimiter().maxPermits)
        assertFalse(
            PlaybackDecisionPolicy.shouldDownloadBeforePlayback(
                mode = PlaybackMode.STREAM_CACHE,
                sizeBytes = sampleLargeBytes,
                forceStreamProxy = false
            )
        )
        assertFalse(
            PlaybackDecisionPolicy.shouldDownloadBeforePlayback(
                mode = PlaybackMode.STREAM_CACHE,
                sizeBytes = sampleLargeBytes,
                forceStreamProxy = true
            )
        )
        assertFalse(
            PlaybackDecisionPolicy.shouldDownloadBeforePlayback(
                mode = PlaybackMode.STREAM_CACHE,
                sizeBytes = sampleSmallBytes,
                forceStreamProxy = false
            )
        )
        assertTrue(
            PlaybackDecisionPolicy.shouldDownloadBeforePlayback(
                mode = PlaybackMode.DOWNLOAD_FIRST,
                sizeBytes = sampleSmallBytes,
                forceStreamProxy = false
            )
        )
        assertFalse(
            PlaybackDecisionPolicy.shouldDownloadBeforePlayback(
                mode = PlaybackMode.DOWNLOAD_FIRST,
                sizeBytes = sampleLargeBytes,
                forceStreamProxy = true
            )
        )

        // 7) Account SHA-256 bucket isolation
        val acctTempRoot = Files.createTempDirectory("cloudtune-acct-vectors").toFile()
        try {
            val acctStore = AccountStore(acctTempRoot)
            val acctArr = root.getJSONArray("accountIsolation")
            for (i in 0 until acctArr.length()) {
                val entry = acctArr.getJSONObject(i)
                val rawAcct = entry.getString("rawAccountId")
                val paths = acctStore.paths(rawAcct)
                assertEquals(entry.getString("normalizedAccountId"), paths.accountId)
                assertEquals(
                    entry.getString("expectedBucketHash"),
                    Cloud189Protocol.accountBucketHash(rawAcct)
                )
            }
        } finally {
            acctTempRoot.deleteRecursively()
        }

        // 7) Unified media format table (.aiff/.aif/.dsf/.dff lossless parity & MIME types) + AtomicFileIO
        for ((name, expectedMime) in listOf(
            "Studio Master.aiff" to "audio/aiff",
            "Archive.AIF" to "audio/aiff",
            "SACD Layer.dsf" to "audio/dsf",
            "DirectStream.DFF" to "audio/dff",
            "Concert.flac" to "audio/flac",
            "Album.alac" to "audio/mp4"
        )) {
            assertTrue("Expected audio file for $name", Cloud189Protocol.isAudioFile(name))
            assertFalse("Expected non-video file for $name", Cloud189Protocol.isVideoFile(name))
            assertTrue("Expected lossless audio for $name", TrackSummary("id", name, "Music", 1024L).isLosslessAudio)
            assertEquals(expectedMime, Cloud189Protocol.guessMimeType(name))
        }
        assertTrue(Cloud189Protocol.isVideoFile("Live.mkv"))
        assertFalse(Cloud189Protocol.isAudioFile("Live.mkv"))
        assertEquals("video/x-matroska", Cloud189Protocol.guessMimeType("Live.mkv"))
        assertEquals("application/octet-stream", Cloud189Protocol.guessMimeType("notes.pdf"))

        val atomicRoot = Files.createTempDirectory("cloudtune-atomic-io").toFile()
        try {
            val target = File(atomicRoot, "nested/state.json")
            AtomicFileIO.writeText(target, """{"v":1}""")
            assertEquals("""{"v":1}""", target.readText(Charsets.UTF_8))
            AtomicFileIO.writeText(target, """{"v":2}""")
            assertEquals("""{"v":2}""", target.readText(Charsets.UTF_8))
            assertTrue(target.parentFile.list().orEmpty().none { it.endsWith(".tmp") })
        } finally {
            atomicRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyLocalStreamServerProbeResumeAndRevocation(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-stream-test").toFile()
        try {
            val cacheManager = CacheManager(tempRoot)
            val fullPayload = ByteArray(8192) { (it and 0xFF).toByte() }
            val didDropOnce = AtomicBoolean(false)

            val limiter = GlobalTransferLimiter(8)
            LocalStreamServer(
                limiter = limiter,
                opener = { _, rangeHeader ->
                    when {
                        rangeHeader == "bytes=0-1" -> OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-length" to "2", "content-range" to "bytes 0-1/${fullPayload.size}"),
                            bodyStream = ByteArrayInputStream(fullPayload.copyOfRange(0, 2))
                        )
                        rangeHeader != null && (RangeHeaderValidator.parseRequestRange(rangeHeader)?.start ?: 0L) > 0L -> {
                            val start = RangeHeaderValidator.parseRequestRange(rangeHeader)!!.start.toInt()
                            val slice = fullPayload.copyOfRange(start, fullPayload.size)
                            OpenedUpstreamStream(
                                statusCode = 206,
                                headers = mapOf(
                                    "content-length" to slice.size.toString(),
                                    "content-range" to "bytes $start-${fullPayload.size - 1}/${fullPayload.size}"
                                ),
                                bodyStream = ByteArrayInputStream(slice)
                            )
                        }
                        didDropOnce.compareAndSet(false, true) -> {
                            val failingStream = object : InputStream() {
                                private var pos = 0
                                override fun read(): Int {
                                    if (pos >= 3000) throw java.io.IOException("simulated mid-stream drop")
                                    return fullPayload[pos++].toInt() and 0xFF
                                }
                            }
                            OpenedUpstreamStream(
                                statusCode = 200,
                                headers = mapOf("content-length" to fullPayload.size.toString()),
                                bodyStream = failingStream
                            )
                        }
                        else -> OpenedUpstreamStream(
                            statusCode = 200,
                            headers = mapOf("content-length" to fullPayload.size.toString()),
                            bodyStream = ByteArrayInputStream(fullPayload)
                        )
                    }
                }
            ).use { server ->
                val dest = cacheManager.cacheFile("track-1", "aria.flac")
                val streamUrl = server.registerSource(
                    StreamSourceRegistration(
                        accountHash = "acctA",
                        trackId = "track-1",
                        remoteUrl = "https://media.example.invalid/aria.flac",
                        cacheDestination = dest,
                        expectedSize = fullPayload.size.toLong(),
                        fileName = "aria.flac",
                        cacheLimitBytes = 256L * 1024L * 1024L
                    ),
                    cacheManager = cacheManager
                )

                // 1) bytes=0-1 probe MUST NOT cache 2 bytes
                val probeConn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Range", "bytes=0-1")
                }
                assertEquals(206, probeConn.responseCode)
                assertEquals(2, probeConn.inputStream.use { it.readBytes().size })
                delay(50L)
                assertNull(cacheManager.existingCachedFile("track-1"))

                // 2) Full stream drops at 3000 bytes, resumes cleanly via 206, and writes full cache
                val fullConn = URL(streamUrl).openConnection() as HttpURLConnection
                assertEquals(200, fullConn.responseCode)
                val received = fullConn.inputStream.use { it.readBytes() }
                assertArrayEquals(fullPayload, received)
                delay(60L)
                val cached = cacheManager.existingCachedFile("track-1")
                assertNotNull(cached)
                assertArrayEquals(fullPayload, cached!!.readBytes())

                // 3) Upstream returning 200 OK or wrong start offset on non-zero resume MUST throw
                assertThrows(CloudTuneException::class.java) {
                    RangeHeaderValidator.validateResumeResponse(4096L, 200, null)
                }
                assertThrows(CloudTuneException::class.java) {
                    RangeHeaderValidator.validateResumeResponse(4096L, 206, "bytes 0-8191/8192")
                }

                // 4) Account logout revokes stream URL -> 404
                server.revokeAllSources("acctA")
                val revokedConn = URL(streamUrl).openConnection() as HttpURLConnection
                assertEquals(404, revokedConn.responseCode)
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyGlobalConcurrencyCapAccountIsolationAndDraftSafety(): Unit = runBlocking {
        // 1) GlobalTransferLimiter <= 8 peak concurrency
        val limiter = GlobalTransferLimiter(maxPermits = 8)
        val jobs = (0 until 24).map {
            async {
                limiter.withPermit {
                    delay(15L)
                }
            }
        }
        jobs.awaitAll()
        assertTrue(limiter.peakObservedPermits in 1..8)
        assertEquals(0, limiter.activePermits)

        // 2) streamCache never pre-downloads full track; downloadFirst timeout bypass + immediate stop on unsupported local codec
        val largeBytes = 48L * 1024L * 1024L
        assertFalse(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(PlaybackMode.STREAM_CACHE, largeBytes, forceStreamProxy = false))
        assertTrue(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(PlaybackMode.DOWNLOAD_FIRST, largeBytes, forceStreamProxy = false))
        assertFalse(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(PlaybackMode.DOWNLOAD_FIRST, largeBytes, forceStreamProxy = true))

        val unsupported = PlaybackDecisionPolicy.classifyPlaybackFailure(
            fileName = "archive.ape",
            wasLoopbackStream = false,
            wasDownloadPhaseTimeout = false,
            isDecodeOrFormatUnsupported = true,
            priorAttemptCount = 0
        )
        assertTrue(unsupported is PlaybackFailureAction.StopImmediatelyUnsupportedCodec)

        // 3) Account A/B isolation
        val root = Files.createTempDirectory("cloudtune-acct-store").toFile()
        try {
            val store = AccountStore(root)
            val tA = listOf(TrackSummary("a1", "Alice.flac", "A", 100L))
            val tB = listOf(TrackSummary("b1", "Bob.flac", "B", 200L))
            store.saveLibrary("alice@example.invalid", tA)
            store.saveLibrary("bob@example.invalid", tB)
            assertEquals(tA, store.loadLibrary("alice@example.invalid"))
            assertEquals(tB, store.loadLibrary("bob@example.invalid"))
        } finally {
            root.deleteRecursively()
        }

        // 4) Draft settings isolation across module switches & converged theme state
        val fixture = RepresentativeFixture.fromJsonString(locateContractsFile("representative-state.json").readText(Charsets.UTF_8))
        val runtime = CloudTuneAppRuntime.fixture(SnapshotScene.MUSIC, fixture)
        assertEquals(2048L, runtime.committedSettings.cacheLimitMb)
        runtime.cacheLimitDraft = "64"
        runtime.activeModule = ModuleTab.VIDEO
        runtime.activeModule = ModuleTab.SETTINGS
        assertEquals("64", runtime.cacheLimitDraft)
        assertEquals(2048L, runtime.committedSettings.cacheLimitMb)
        assertFalse(runtime.commitCacheLimitDraftAsync())
        assertNotNull(runtime.settingsValidationError)
        assertEquals(runtime.settingsValidationError, runtime.statusMessage)
        assertEquals(2048L, runtime.committedSettings.cacheLimitMb)

        runtime.cacheLimitDraft = "4096"
        runtime.downloadThreadsDraft = "12"
        runtime.cacheThreadsDraft = "6"
        runtime.noteDraftEdited()
        assertNull(runtime.settingsValidationError)
        assertNull(runtime.statusMessage)
        assertTrue(runtime.commitCacheLimitDraftAsync())
        assertEquals(4096L, runtime.committedSettings.cacheLimitMb)
        assertEquals("12", runtime.downloadThreadsDraft)
        assertEquals("6", runtime.cacheThreadsDraft)
        assertTrue(runtime.commitTransferThreadsDraftAsync())
        assertEquals(12, runtime.committedSettings.downloadThreads)
        assertEquals(6, runtime.committedSettings.cacheThreads)

        runtime.updateAppearanceMode(AppearanceMode.DARK)
        runtime.updateDynamicColorEnabled(true)
        assertEquals(AppearanceMode.DARK, runtime.themeMode)
        assertEquals(AppearanceMode.DARK, runtime.committedSettings.appearanceMode)
        assertTrue(runtime.dynamicColorEnabled)
        assertTrue(runtime.committedSettings.dynamicColorEnabled)
        runtime.logout()
        assertEquals(AppearanceMode.DARK, runtime.themeMode)
        assertTrue(runtime.dynamicColorEnabled)

        // 5) PlaybackQueueResolver.upcomingPreview anchors library continuation on upNextQueue.last ?? currentTrack
        val qa = TrackSummary("qa", "01.flac", "A", 100L)
        val qb = TrackSummary("qb", "02.flac", "A", 100L)
        val qc = TrackSummary("qc", "03.flac", "A", 100L)
        val libABC = listOf(qa, qb, qc)
        val previewOff = PlaybackQueueResolver.upcomingPreview(
            currentTrack = qa,
            libraryTracks = libABC,
            upNextQueue = listOf(qc),
            shuffle = false,
            shuffleOrderIds = emptyList(),
            loopMode = LoopMode.OFF
        )
        assertEquals(listOf("qc"), previewOff.map { it.id })

        val previewAll = PlaybackQueueResolver.upcomingPreview(
            currentTrack = qa,
            libraryTracks = libABC,
            upNextQueue = listOf(qc),
            shuffle = false,
            shuffleOrderIds = emptyList(),
            loopMode = LoopMode.ALL
        )
        assertEquals(listOf("qc", "qb"), previewAll.map { it.id })
    }

    @Test
    fun verifyCrossRestartResumeAndMultiOriginWebCookieSync(): Unit = runBlocking {
        // 1) Multi-origin WebView cookies must reach api.cloud.189.cn during actual exchangeRedirectForSession
        var capturedApiCookieHeader: String? = null
        val innerTransport = OkHttpCloudTransport()
        val client = Cloud189Client(
            transport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    val outgoingCookies = innerTransport.cookieHeaderFor(URI(url))
                    if (url.startsWith(Cloud189Constants.API_URL)) {
                        capturedApiCookieHeader = outgoingCookies
                    }
                    val body = """{"res_code":0,"loginName":"alice@example.invalid","sessionKey":"sk_web","sessionSecret":"ss_web","refreshToken":"rt_web"}"""
                    return CloudHttpResponse(200, emptyMap(), body.toByteArray(Charsets.UTF_8))
                }

                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {
                    innerTransport.importCookieHeader(domainUrl, cookieHeader)
                }

                override fun clearCookies() {
                    innerTransport.clearCookies()
                }
            }
        )
        client.importWebCookies("https://open.e.189.cn", "SONORK=sonork_01")
        client.importWebCookies("https://cloud.189.cn", "SESSIONID=sess_cloud_01")
        val exchanged = client.exchangeRedirectForSessionWithEpoch(
            "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=CB_01"
        ).first
        assertEquals("sk_web", exchanged.activeSession.sessionKey)
        assertEquals("alice@example.invalid", client.accountName)
        assertNotNull(capturedApiCookieHeader)
        assertTrue(capturedApiCookieHeader!!.contains("SESSIONID=sess_cloud_01"))
        assertEquals("sonork_01", innerTransport.cookieHeaderFor(URI("https://open.e.189.cn/api/logbox")).substringAfter("SONORK=").substringBefore(";"))

        // 2) Cross-restart partial multi-part download restoration & resume
        val tempRoot = Files.createTempDirectory("cloudtune-resume-test").toFile()
        try {
            val store = AccountStore(tempRoot)
            val accountId = "alice@example.invalid"
            val paths = store.paths(accountId)
            val totalBytes = 600_000
            val fullData = ByteArray(totalBytes) { ((it * 13) and 0xFF).toByte() }
            val taskId = "download:android-resume-01"
            val safeKey = Cloud189Protocol.sanitizeFileName(taskId)
            val stagedPart = File(paths.stagingDir, "$safeKey.part")
            stagedPart.writeBytes(fullData.copyOfRange(0, 420_000))
            File(paths.stagingDir, "$safeKey.part.intervals.json").writeText(
                """[{"start":0,"endExclusive":420000}]""",
                Charsets.UTF_8
            )

            paths.transfersFile.writeText(
                """[{"schemaVersion":2,"taskId":"$taskId","accountId":"$accountId","trackId":"t1","fileName":"Concert.flac","relativeSubpath":"Concert.flac","totalSize":$totalBytes,"partCount":2,"state":"running","completedIntervals":[{"start":0,"endExclusive":420000}]}]""",
                Charsets.UTF_8
            )

            val observedRanges = Collections.synchronizedList(mutableListOf<String>())
            val limiter = GlobalTransferLimiter(8)
            val engine = TransferEngine(
                limiter = limiter,
                opener = { _, rangeHeader ->
                    if (rangeHeader != null) observedRanges += rangeHeader
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/$totalBytes", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(fullData.copyOfRange(0, 1))
                        )
                    } else {
                        val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)!!
                        val start = parsed.start.toInt()
                        val end = (parsed.end ?: (totalBytes - 1).toLong()).toInt()
                        val slice = fullData.copyOfRange(start, end + 1)
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes $start-$end/$totalBytes", "content-length" to slice.size.toString()),
                            bodyStream = ByteArrayInputStream(slice)
                        )
                    }
                },
                urlResolver = { "https://media.example.invalid/concert.flac" }
            )

            engine.restorePersistedDownloads(accountId, paths.stagingDir, paths.transfersFile)
            val restored = engine.snapshot().items.first { it.id == taskId }
            assertEquals("paused", restored.state)
            assertTrue(restored.canResume)
            assertEquals(420_000L, restored.transferredBytes)

            val exportedOut = File(tempRoot, "exported-Concert.flac")
            engine.resumeTransfer(taskId, paths.stagingDir, paths.transfersFile) { staged, _, _, _ ->
                staged.copyTo(exportedOut, overwrite = true)
                exportedOut.absolutePath
            }

            awaitUntil {
                engine.snapshot().items.firstOrNull { it.id == taskId }?.state == "completed"
            }
            val finished = engine.snapshot().items.first { it.id == taskId }
            assertEquals("completed", finished.state)
            assertArrayEquals(fullData, exportedOut.readBytes())
            assertTrue(observedRanges.contains("bytes=420000-599999"))
            assertFalse(observedRanges.contains("bytes=0-299999"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyRedirectCredentialGuardAndApiStatusValidation(): Unit = runBlocking {
        assertTrue(Cloud189Protocol.isTrustedTianyiOrigin(URI("https://api.cloud.189.cn/listFiles.action")))
        assertTrue(Cloud189Protocol.isTrustedTianyiOrigin(URI("https://open.e.189.cn/api/oauth2/refreshToken.do")))
        assertFalse(Cloud189Protocol.isTrustedTianyiOrigin(URI("http://api.cloud.189.cn/listFiles.action")))
        assertFalse(Cloud189Protocol.isTrustedTianyiOrigin(URI("https://cloud.189.cn.evil.invalid/steal")))
        assertFalse(Cloud189Protocol.isTrustedTianyiOrigin(URI("https://api.cloud.189.cn:8443/listFiles.action")))

        // Cross-origin 307 redirect on HttpUrlConnectionTransport MUST NOT forward headers, cookies, or POST body
        val evilHits = AtomicInteger(0)
        val evilServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val originServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val evilThread = Thread {
            runCatching {
                evilServer.accept().use { sock ->
                    evilHits.incrementAndGet()
                    sock.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray())
                }
            }
        }.apply { isDaemon = true; start() }
        val originThread = Thread {
            runCatching {
                originServer.accept().use { sock ->
                    val buf = ByteArray(2048)
                    sock.getInputStream().read(buf)
                    val redirect = "HTTP/1.1 307 Temporary Redirect\r\nLocation: http://127.0.0.1:${evilServer.localPort}/steal\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(redirect.toByteArray())
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val transport = OkHttpCloudTransport()
            transport.importCookieHeader("http://127.0.0.1:${originServer.localPort}", "SESSIONID=secret_sess")
            var threw = false
            try {
                transport.send(
                    url = "http://127.0.0.1:${originServer.localPort}/api/oauth2/refreshToken.do",
                    method = "POST",
                    headers = mapOf("SessionKey" to "sk_secret", "Signature" to "sig_secret"),
                    formBody = listOf("refreshToken" to "rt_super_secret")
                )
            } catch (_: CloudTuneException) {
                threw = true
            }
            assertTrue("Cross-origin untrusted redirect must throw CloudTuneException", threw)
            assertEquals(0, evilHits.get())
        } finally {
            runCatching { originServer.close() }
            runCatching { evilServer.close() }
            originThread.join(200)
            evilThread.join(200)
        }

        // Non-2xx JSON and missing fileListAO MUST throw in Cloud189Client
        fun mockClientReturning(status: Int, body: String): Cloud189Client = Cloud189Client(
            transport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    if (url.contains("getSessionForPC.action")) {
                        val s = """{"res_code":0,"loginName":"alice@example.invalid","sessionKey":"sk","sessionSecret":"ss","refreshToken":"rt"}"""
                        return CloudHttpResponse(200, emptyMap(), s.toByteArray(Charsets.UTF_8))
                    }
                    return CloudHttpResponse(status, emptyMap(), body.toByteArray(Charsets.UTF_8))
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }
        )

        val client502 = mockClientReturning(502, "{}")
        client502.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=1")
        var threw502 = false
        try {
            client502.listRemoteFolder(null)
        } catch (_: CloudTuneException) {
            threw502 = true
        }
        assertTrue(threw502)

        val clientMissingAo = mockClientReturning(200, """{"res_code":0}""")
        clientMissingAo.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=1")
        var threwMissingAo = false
        try {
            clientMissingAo.scanMusicLibrary("f1", "Music")
        } catch (_: CloudTuneException) {
            threwMissingAo = true
        }
        assertTrue(threwMissingAo)
    }

    @Test
    fun verifyCompletedDownloadIsolationZeroPiiCoalescingAndActiveStreamTeardown(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-isolation-coalesce").toFile()
        try {
            val store = AccountStore(tempRoot)
            val payload = ByteArray(32_768) { (it and 0xFF).toByte() }
            val probeCalls = AtomicInteger(0)
            val limiter = GlobalTransferLimiter(8)
            val engine = TransferEngine(
                limiter = limiter,
                opener = { _, rangeHeader ->
                    if (rangeHeader == "bytes=0-0") {
                        probeCalls.incrementAndGet()
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/${payload.size}", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(payload.copyOfRange(0, 1))
                        )
                    } else {
                        delay(50L)
                        OpenedUpstreamStream(
                            statusCode = 200,
                            headers = mapOf("content-length" to payload.size.toString()),
                            bodyStream = ByteArrayInputStream(payload)
                        )
                    }
                },
                urlResolver = { "https://media.example.invalid/shared.flac" }
            )

            // 1) Zero PII in transfers.json and completed download purged on cancelAll
            val aliceId = "alice_private_13800138000@example.invalid"
            val alicePaths = store.paths(aliceId)
            val track = TrackSummary("t-shared", "Shared.flac", "Music", payload.size.toLong())
            val outFile = File(tempRoot, "out-Shared.flac")
            val dlId = engine.enqueueExportDownload(
                accountId = aliceId,
                track = track,
                relativeSubpath = "Shared.flac",
                parallelThreads = 2,
                stagingRootDir = alicePaths.stagingDir,
                manifestsFile = alicePaths.transfersFile
            ) { staged, _, _, _ ->
                staged.copyTo(outFile, overwrite = true)
                outFile.absolutePath
            }
            if (alicePaths.transfersFile.isFile) {
                val raw = alicePaths.transfersFile.readText(Charsets.UTF_8)
                assertFalse(raw.contains("alice_private"))
                assertFalse(raw.contains("13800138000"))
            }
            awaitUntil {
                engine.snapshot().items.firstOrNull { it.id == dlId }?.state == "completed"
            }
            assertEquals("completed", engine.snapshot().items.first { it.id == dlId }.state)
            engine.cancelAll(aliceId)
            assertTrue("Completed downloads for Alice must be cleared on logout", engine.snapshot().items.isEmpty())

            // 2) Concurrent prefetch + playback downloadTrackToCache coalesces onto single upstream download
            probeCalls.set(0)
            val cm = CacheManager(alicePaths.cacheDir)
            val d1 = async {
                engine.downloadTrackToCache(track, cm, 4, 256L * 1024L * 1024L, "prefetch", alicePaths.bucketHash)
            }
            delay(15L)
            val d2 = async {
                engine.downloadTrackToCache(track, cm, 8, 256L * 1024L * 1024L, "playback", alicePaths.bucketHash)
            }
            val f1 = d1.await()
            val f2 = d2.await()
            assertEquals(f1.canonicalPath, f2.canonicalPath)
            assertArrayEquals(payload, f1.readBytes())
            assertEquals(1, probeCalls.get())

            // Cancelling prefetch right before starting playback MUST NOT delete active .parts shards
            val cancelRaceTrack = TrackSummary("t-cancel-race", "CancelRace.flac", "Music", payload.size.toLong())
            val isolatedScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
            val cancelledPrefetch = isolatedScope.async {
                engine.downloadTrackToCache(cancelRaceTrack, cm, 2, 256L * 1024L * 1024L, "prefetch", alicePaths.bucketHash)
            }
            delay(15L)
            cancelledPrefetch.cancel()
            val freshPlaybackFile = engine.downloadTrackToCache(
                cancelRaceTrack,
                cm,
                4,
                256L * 1024L * 1024L,
                "playback",
                alicePaths.bucketHash
            )
            runCatching { cancelledPrefetch.await() }
            assertArrayEquals(payload, freshPlaybackFile.readBytes())

            // 3) LocalStreamServer accept-loop isolation on opener error + immediate active stream teardown on revokeAllSources
            val failNextOpen = AtomicBoolean(true)
            val firstChunkRead = AtomicBoolean(false)
            LocalStreamServer(
                limiter = limiter,
                opener = { _, _ ->
                    if (failNextOpen.compareAndSet(true, false)) {
                        throw IOException("upstream connect failure")
                    }
                    OpenedUpstreamStream(
                        statusCode = 200,
                        headers = mapOf("content-length" to payload.size.toString()),
                        bodyStream = object : InputStream() {
                            private var idx = 0
                            override fun read(): Int {
                                if (idx < 4096) {
                                    val b = payload[idx++].toInt() and 0xFF
                                    if (idx == 4096) firstChunkRead.set(true)
                                    return b
                                }
                                Thread.sleep(15_000L)
                                return if (idx < payload.size) (payload[idx++].toInt() and 0xFF) else -1
                            }
                        }
                    )
                }
            ).use { server ->
                val liveDest = cm.cacheFile("live-2", "live2.flac")
                val liveUrl = server.registerSource(
                    StreamSourceRegistration(
                        accountHash = "acctLive",
                        trackId = "live-2",
                        remoteUrl = "https://media.example.invalid/live2.flac",
                        cacheDestination = liveDest,
                        expectedSize = payload.size.toLong(),
                        fileName = "live2.flac",
                        cacheLimitBytes = 256L * 1024L * 1024L
                    ),
                    cacheManager = cm
                )
                // First request hits IOException -> 502 without killing accept loop
                val errConn = URL(liveUrl).openConnection() as HttpURLConnection
                assertEquals(502, errConn.responseCode)

                // Second request streams 4096 bytes then blocks; revokeAllSources tears it down immediately without caching
                val readerJob = async(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        (URL(liveUrl).openConnection() as HttpURLConnection).inputStream.use { it.readBytes().size }
                    }.getOrDefault(0)
                }
                awaitUntil { firstChunkRead.get() }
                val t0 = System.nanoTime()
                server.revokeAllSources("acctLive")
                val received = readerJob.await()
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                assertTrue("Active stream should tear down promptly (< 3000ms, elapsed=${elapsedMs}ms)", elapsedMs < 3000L)
                assertTrue(received < payload.size)
                delay(50L)
                assertNull(cm.existingCachedFile("live-2"))
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyAnonymousAccountKeySubfolderExportRetryCapAndServiceSurvival(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-vm-android").toFile()
        try {
            val sessionIdx = AtomicInteger(1)
            val failDownloadUrl = AtomicBoolean(false)
            val downloadUrlCalls = AtomicInteger(0)

            val mockTransport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    return when {
                        url.contains("getSessionForPC.action") -> {
                            val idx = sessionIdx.get()
                            val b = """{"res_code":0,"accessToken":"at_$idx","refreshToken":"rt_$idx","sessionKey":"sk_$idx","sessionSecret":"ss_$idx"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("listFiles.action") -> {
                            val b = when {
                                url.contains("folderId=cd1") ->
                                    """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"t-cd1","name":"01. Song.flac","size":1024}]}}"""
                                url.contains("folderId=cd2") ->
                                    """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"t-cd2","name":"01. Song.flac","size":1024}]}}"""
                                else ->
                                    """{"res_code":0,"fileListAO":{"count":2,"folderList":[{"id":"cd1","name":"CD 1"},{"id":"cd2","name":"CD 2"}],"fileList":[]}}"""
                            }
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getFileDownloadUrl.action") -> {
                            if (url.contains("fileId=t-fail")) {
                                downloadUrlCalls.incrementAndGet()
                                if (failDownloadUrl.get()) {
                                    throw CloudTuneException("transient network glitch")
                                }
                            }
                            val b = """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/song.mp3"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    }
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }

            val store = AccountStore(tempRoot)
            val runtime = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = Cloud189Client(mockTransport),
                accountStore = store,
                limiter = GlobalTransferLimiter(8),
                enableLiveLoops = true
            )
            runtime.retryBaseDelayMs = 5L
            val primaryVm = CloudTuneViewModel(runtime = runtime)

            // 1) Two accounts omitting loginName get display "天翼云盘用户" with distinct storage keys
            sessionIdx.set(1)
            runtime.completeEmbeddedWebLogin("https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=1", emptyMap())
            awaitUntil { runtime.isAuthenticated && runtime.cloudBrowser.payload != null }
            assertEquals("天翼云盘用户", runtime.accountName)
            val key1 = runtime.accountStorageKey
            assertNotNull("key1 should be assigned", key1)
            assertFalse("key1 should not be default display name", key1 == "天翼云盘用户")
            store.saveLibrary(key1!!, listOf(TrackSummary("u1", "User1.flac", "CD 1", 100L)))

            runtime.logout()
            sessionIdx.set(2)
            runtime.completeEmbeddedWebLogin("https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=2", emptyMap())
            awaitUntil { runtime.isAuthenticated && runtime.cloudBrowser.payload != null }
            val key2 = runtime.accountStorageKey
            assertNotNull("key2 should be assigned", key2)
            assertFalse("key1 and key2 must differ: $key1 vs $key2", key1 == key2)
            assertTrue("Account 2 library must be empty, got ${runtime.tracks}", runtime.tracks.isEmpty())

            // 2) Real subfolder names & distinct relative export subpaths
            runtime.browseTo("cd1", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("cd1", "CD 1")))
            awaitUntil { runtime.cloudBrowser.payload?.currentFolderId == "cd1" }
            assertEquals("CD 1", runtime.cloudBrowser.payload?.currentFolderName)
            assertEquals("CD 1", runtime.cloudBrowser.payload?.audioFiles?.firstOrNull()?.folderPath)

            runtime.enqueueCurrentFolderDownloadWithExporter { _, subpath, _, _ -> subpath }
            awaitUntil { runtime.downloadTransfers.any { it.path == "CD 1/01. Song.flac" } }
            runtime.browseTo("cd2", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("cd2", "CD 2")))
            awaitUntil { runtime.cloudBrowser.payload?.currentFolderId == "cd2" }
            assertEquals("CD 2", runtime.cloudBrowser.payload?.currentFolderName)
            runtime.enqueueCurrentFolderDownloadWithExporter { _, subpath, _, _ -> subpath }
            awaitUntil { runtime.downloadTransfers.any { it.path == "CD 2/01. Song.flac" } }
            val queuedPaths = runtime.downloadTransfers.mapNotNull { it.path }.toSet()
            assertTrue("Expected CD 1 subpath in $queuedPaths", queuedPaths.contains("CD 1/01. Song.flac"))
            assertTrue("Expected CD 2 subpath in $queuedPaths", queuedPaths.contains("CD 2/01. Song.flac"))

            // 3) Retry cap enforcement (1 initial + 6 retries = 7 total, never infinite)
            runtime.updatePlaybackMode(PlaybackMode.STREAM_CACHE)
            failDownloadUrl.set(true)
            downloadUrlCalls.set(0)
            val transientTrack = TrackSummary("t-fail", "Transient.mp3", "CD 2", 1024L)
            runtime.playTrack(transientTrack)
            awaitUntil { runtime.statusMessage?.contains("已停止自动重试") == true }
            assertEquals(1 + PlaybackDecisionPolicy.MAX_RECOVERY_ATTEMPTS, downloadUrlCalls.get())
            assertTrue("Expected retry stop status, got: ${runtime.statusMessage}", runtime.statusMessage?.contains("已停止自动重试") == true)

            // ExoPlayer network "Source error" MUST NOT be misclassified as unsupported local codec
            runtime.handlePlaybackError(TrackSummary("t-src", "Network.flac", "CD 1", 1024L), "Source error", wasLoopback = false)
            assertFalse("Source error must not claim codec unsupported: ${runtime.statusMessage}", runtime.statusMessage?.contains("不受系统解码器支持") == true)
            runtime.openVideoInApp(TrackSummary("v-1", "Clip.mp4", "CD 1", 2048L))

            // 4) Multi-ViewModel attach/detach ref-counting + ViewModel.onCleared() survival
            val secondaryVm = CloudTuneViewModel(runtime = runtime)
            secondaryVm.onCleared()
            failDownloadUrl.set(false)
            val q1 = TrackSummary("q1", "Queue1.mp3", "CD 1", 1024L)
            val q2 = TrackSummary("q2", "Queue2.mp3", "CD 1", 1024L)
            runtime.tracks = listOf(q1, q2)
            runtime.shuffle = false
            runtime.playTrack(q1)
            awaitUntil { runtime.currentTrackId == "q1" }

            primaryVm.onCleared()
            assertNotNull("SkipNext callback must survive ViewModel.onCleared()", PlaybackSessionBridge.onSkipNext)
            assertNotNull("LocalStreamServer must remain open after ViewModel.onCleared()", runtime.streamServer)
            // Verify LocalStreamServer port is still actively accepting TCP connections after onCleared()
            val probeAfterClear = URL("http://127.0.0.1:${runtime.streamServer!!.port}/not-a-token").openConnection() as HttpURLConnection
            assertEquals(404, probeAfterClear.responseCode)

            PlaybackSessionBridge.onSkipNext?.invoke()
            awaitUntil { runtime.currentTrackId == "q2" }
            assertEquals("q2", runtime.currentTrackId)
            assertTrue(
                "Expected in-process cloudtune stream URI, got ${runtime.lastPreparedPlaybackUrl}",
                runtime.lastPreparedPlaybackUrl?.startsWith("cloudtune://stream/") == true
            )

            runtime.logout()
            runtime.streamServer?.close()
            Unit
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyBootstrapSingleFlightDecoupledBrowsersActiveTrackAndCheckedSettings(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-s1b-contract").toFile()
        try {
            val refreshCalls = AtomicInteger(0)
            val transport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    return when {
                        url.contains("refreshToken.do") -> {
                            refreshCalls.incrementAndGet()
                            delay(40L)
                            val b = """{"res_code":0,"accessToken":"at_boot","refreshToken":"rt_boot_2"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getSessionForPC.action") -> {
                            val b = """{"res_code":0,"loginName":"audiophile@example.invalid","sessionKey":"sk_boot","sessionSecret":"ss_boot","refreshToken":"rt_boot_2"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("listFiles.action") -> {
                            val b = when {
                                url.contains("folderId=jazz") ->
                                    """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"cloud-jazz","name":"Solo.flac","size":2048}]}}"""
                                url.contains("folderId=video") ->
                                    """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"vid-live","name":"Live.mp4","size":4096}]}}"""
                                else ->
                                    """{"res_code":0,"fileListAO":{"count":2,"folderList":[{"id":"jazz","name":"Jazz"},{"id":"video","name":"Video"}],"fileList":[]}}"""
                            }
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getFileDownloadUrl.action") -> {
                            val b = """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/solo.flac"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    }
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }

            var savedCred = PersistedRefreshCredential.createOrNull("rt_boot_1", "audiophile@example.invalid")
            val memCredStore = object : CredentialStore {
                override fun loadCredential(): PersistedRefreshCredential? = savedCred
                override fun saveCredential(credential: PersistedRefreshCredential) { savedCred = credential }
                override fun clearCredential() { savedCred = null }
            }

            val store = AccountStore(tempRoot)
            val runtime = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = Cloud189Client(transport),
                accountStore = store,
                credentialStore = memCredStore,
                limiter = GlobalTransferLimiter(8),
                enableLiveLoops = true
            )

            // 1) Concurrent cold-start bootstrap() from MainActivity + PlaybackService exchanges token ONCE
            listOf(
                runtime.bootstrap(),
                runtime.bootstrap(),
                runtime.bootstrap(),
                runtime.bootstrap()
            ).awaitAll()
            assertEquals("Concurrent bootstrap must refresh token only once", 1, refreshCalls.get())
            assertTrue(runtime.isAuthenticated)

            // 2) Cloud & Video browsers stay decoupled; playing ad-hoc cloud track survives folder changes and NEVER uses accountName as artist
            runtime.browseTo(BrowserScope.CLOUD, "jazz", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("jazz", "Jazz")))
            runtime.browseTo(BrowserScope.VIDEO, "video", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("video", "Video")))
            awaitUntil {
                runtime.cloudBrowser.payload?.currentFolderId == "jazz" && runtime.videoBrowser.payload?.currentFolderId == "video"
            }
            val jazzTrack = runtime.cloudBrowser.payload!!.audioFiles.first()
            runtime.updatePlaybackMode(PlaybackMode.STREAM_CACHE)
            runtime.playTrack(jazzTrack)
            awaitUntil { runtime.currentTrackId == "cloud-jazz" }
            assertEquals("cloud-jazz", runtime.currentTrack?.id)
            assertNull("Account email must never be used as artist fallback", runtime.nowPlayingArtist)

            runtime.browseTo(BrowserScope.CLOUD, null, listOf(BreadcrumbItem.ROOT))
            awaitUntil { runtime.cloudBrowser.payload?.isRoot == true }
            assertEquals("Active track must survive cloud folder navigation", "cloud-jazz", runtime.currentTrack?.id)
            assertEquals("Video browser must stay on video folder", "video", runtime.videoBrowser.payload?.currentFolderId)

            // 3) Queue availability syncs with LoopMode.OFF vs Play Next queue
            val s1 = TrackSummary("s1", "01.flac", "Album", 100L)
            val s2 = TrackSummary("s2", "02.flac", "Album", 100L)
            runtime.tracks = listOf(s1, s2)
            runtime.shuffle = false
            runtime.loopMode = LoopMode.OFF
            runtime.playTrack(s2)
            awaitUntil { runtime.currentTrackId == "s2" }
            assertFalse("End of queue with LoopMode.OFF must disable skip next", PlaybackSessionBridge.canSkipNext)
            assertTrue("Second item must allow skip previous", PlaybackSessionBridge.canSkipPrevious)
            runtime.playNext(s1)
            assertTrue("Enqueuing Play Next must enable skip next immediately", PlaybackSessionBridge.canSkipNext)

            // 4) Settings write failure keeps draft & committedSettings intact and reports error instead of claiming success
            val acctPaths = store.paths(runtime.accountStorageKey!!)
            acctPaths.settingsFile.delete()
            acctPaths.settingsFile.mkdirs()
            val prevLimit = runtime.committedSettings.cacheLimitMb
            runtime.cacheLimitDraft = "4096"
            runtime.commitCacheLimitDraft()
            assertTrue(runtime.statusMessage?.contains("保存设置失败") == true)
            runtime.statusMessage = null
            assertFalse("Async write failure must return false", runtime.commitCacheLimitDraftAsync())
            assertEquals(prevLimit, runtime.committedSettings.cacheLimitMb)
            assertEquals("4096", runtime.cacheLimitDraft)
            assertTrue(runtime.statusMessage?.contains("保存设置失败") == true)
            runtime.downloadThreadsDraft = "10"
            runtime.cacheThreadsDraft = "5"
            assertFalse("Async thread write failure must return false", runtime.commitTransferThreadsDraftAsync())
            assertEquals("传输中", TransferStatus("d1", "a.flac", "download", "running").localizedStateLabel)
            assertEquals("已暂停", TransferStatus("d2", "a.flac", "download", "paused").localizedStateLabel)

            // 5) No-proxy external video never leaks raw https:// URL, and logout resets UI dialog/module state
            val noProxyRuntime = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = Cloud189Client(transport),
                accountStore = store,
                credentialStore = memCredStore,
                limiter = GlobalTransferLimiter(8),
                enableLiveLoops = false,
                ioDispatcher = Dispatchers.IO
            )
            noProxyRuntime.bootstrap().await()
            noProxyRuntime.cacheLimitDraft = "8192"
            assertFalse("Dispatchers.IO write failure must return false", noProxyRuntime.commitCacheLimitDraftAsync())

            runtime.activeModule = ModuleTab.SETTINGS
            runtime.isShowingWebLoginDialog = true
            runtime.logout()
            assertEquals(ModuleTab.MUSIC, runtime.activeModule)
            assertFalse(runtime.isShowingWebLoginDialog)
            runtime.streamServer?.close()
            Unit
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyLogoutBootstrapRaceBrowserGenerationLoginWarningWriteThroughAndQueueConsumption(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-r14-android").toFile()
        try {
            var slowFolderEntered = CompletableDeferred<Unit>()
            var slowFolderRelease = CompletableDeferred<Unit>()
            val transport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    return when {
                        url.contains("refreshToken.do") -> {
                            val b = """{"res_code":0,"accessToken":"at_r14","refreshToken":"rt_r14_next"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getSessionForPC.action") -> {
                            val b = """{"res_code":0,"loginName":"r14@example.invalid","sessionKey":"sk_r14","sessionSecret":"ss_r14","refreshToken":"rt_r14_next"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("listFiles.action") -> {
                            when {
                                url.contains("folderId=slow-a") -> {
                                    slowFolderEntered.complete(Unit)
                                    slowFolderRelease.await()
                                    val b = """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"slow-1","name":"Slow.flac","size":1024}]}}"""
                                    CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                                }
                                url.contains("folderId=fast-b") -> {
                                    val b = """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"fast-1","name":"Fast.flac","size":1024}]}}"""
                                    CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                                }
                                else -> {
                                    val b = """{"res_code":0,"fileListAO":{"count":0,"folderList":[],"fileList":[]}}"""
                                    CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                                }
                            }
                        }
                        url.contains("getFileDownloadUrl.action") -> {
                            val b = """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/track.flac"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    }
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }

            val savedCred = java.util.concurrent.atomic.AtomicReference(
                PersistedRefreshCredential.createOrNull("rt_r14_init", "r14@example.invalid")
            )
            val failSave = AtomicBoolean(false)
            val delayClearMs = AtomicInteger(0)
            val gatedCredStore = object : CredentialStore {
                override fun loadCredential(): PersistedRefreshCredential? = savedCred.get()
                override fun saveCredential(credential: PersistedRefreshCredential) {
                    if (failSave.get()) {
                        throw CloudTuneException("Keystore 写入受阻")
                    }
                    savedCred.set(credential)
                }
                override fun clearCredential() {
                    val waitMs = delayClearMs.get()
                    if (waitMs > 0) {
                        Thread.sleep(waitMs.toLong())
                    }
                    savedCred.set(null)
                }
            }

            val store = AccountStore(tempRoot)
            val ioRuntime = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = Cloud189Client(transport),
                accountStore = store,
                credentialStore = gatedCredStore,
                limiter = GlobalTransferLimiter(8),
                enableLiveLoops = false,
                ioDispatcher = Dispatchers.IO
            )

            // Issue 2a: logout() followed immediately by bootstrap() awaits cookieCleanupDeferred and NEVER restores logged-out session
            ioRuntime.bootstrap().await()
            assertTrue(ioRuntime.isAuthenticated)
            delayClearMs.set(80)
            ioRuntime.logout()
            val racingBoot = ioRuntime.bootstrap()
            racingBoot.await()
            ioRuntime.cookieCleanupDeferred?.await()
            assertFalse("Immediate bootstrap() after logout() must not resurrect session", ioRuntime.isAuthenticated)
            assertNull(savedCred.get())

            // Issue 2b: logout() with slow cookieCleanupDeferred followed immediately by completeEmbeddedWebLogin()
            // MUST NOT let stale cookieCleanupDeferred wipe the newly saved login credential or let bootstrap() race
            savedCred.set(PersistedRefreshCredential.createOrNull("rt_r14_seed2", "r14@example.invalid"))
            delayClearMs.set(0)
            ioRuntime.bootstrap().await()
            assertTrue(ioRuntime.isAuthenticated)
            delayClearMs.set(80)
            ioRuntime.logout()
            val supersededBoot = ioRuntime.bootstrap()
            ioRuntime.completeEmbeddedWebLogin(
                "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=relogin",
                emptyMap()
            )
            awaitUntil { ioRuntime.isAuthenticated }
            runCatching { supersededBoot.await() }
            ioRuntime.cookieCleanupDeferred?.await()
            assertTrue("Rapid re-login after logout must stay authenticated", ioRuntime.isAuthenticated)
            assertNotNull("Prior logout cleanup must NOT delete newly saved login credential", savedCred.get())
            delayClearMs.set(0)

            // Issue 8: Credential save warning preserved in completeEmbeddedWebLogin statusMessage
            val rt = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = Cloud189Client(transport),
                accountStore = store,
                credentialStore = gatedCredStore,
                limiter = GlobalTransferLimiter(8),
                enableLiveLoops = false
            )
            failSave.set(true)
            rt.completeEmbeddedWebLogin(
                "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=warn",
                emptyMap()
            )
            awaitUntil { rt.isAuthenticated }
            assertTrue("Expected login success prefix, got: ${rt.statusMessage}", rt.statusMessage?.contains("天翼官方网页一键登录成功") == true)
            assertTrue("Expected credential warning in statusMessage, got: ${rt.statusMessage}", rt.statusMessage?.contains("登录凭据保存异常") == true)
            failSave.set(false)

            // Issue 3: Out-of-order browseTo keeps newer folder, and post-logout completion does not mutate state
            rt.browseTo(BrowserScope.CLOUD, "slow-a", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("slow-a", "SlowA")))
            withTimeout(5000L) { slowFolderEntered.await() }
            rt.browseTo(BrowserScope.CLOUD, "fast-b", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("fast-b", "FastB")))
            assertEquals("fast-b", rt.cloudBrowser.payload?.currentFolderId)
            slowFolderRelease.complete(Unit)
            delay(30L)
            assertEquals("Older folder response must not overwrite newer folder", "fast-b", rt.cloudBrowser.payload?.currentFolderId)
            assertNull(rt.busyLabel)

            slowFolderEntered = CompletableDeferred()
            slowFolderRelease = CompletableDeferred()
            rt.browseTo(BrowserScope.VIDEO, "slow-a", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("slow-a", "SlowA")))
            withTimeout(5000L) { slowFolderEntered.await() }
            rt.logout()
            slowFolderRelease.complete(Unit)
            rt.cookieCleanupDeferred?.await()
            delay(30L)
            assertNull(rt.videoBrowser.payload)
            assertNull(rt.busyLabel)

            // Re-login for write-through and queue consumption checks
            rt.completeEmbeddedWebLogin(
                "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=ok",
                emptyMap()
            )
            awaitUntil { rt.isAuthenticated }
            val acctKey = rt.accountStorageKey!!

            // Issue 5: handleWriteThroughCompleted refreshes cacheUsageBytes & metadata for active track, and rejects stale track/generation
            val songA = TrackSummary("wt-a", "SongA.flac", "AlbumA", 128L)
            val songB = TrackSummary("wt-b", "CurrentSongB.flac", "AlbumB", 1024L)
            rt.updatePlaybackMode(PlaybackMode.STREAM_CACHE)
            rt.playTrack(songA)
            awaitUntil { rt.currentTrackId == "wt-a" }
            rt.cacheUsageBytes = 999_999L
            val missingOrRawFile = File(tempRoot, "wt-a.flac")
            rt.handleWriteThroughCompleted(
                accountHash = Cloud189Protocol.accountBucketHash(acctKey),
                trackId = "wt-a",
                localFile = missingOrRawFile
            )
            assertEquals(0L, rt.cacheUsageBytes)
            assertEquals("SongA.flac", rt.nowPlayingTitle)

            rt.playTrack(songB)
            awaitUntil { rt.currentTrackId == "wt-b" }
            rt.handleWriteThroughCompleted(
                accountHash = Cloud189Protocol.accountBucketHash(acctKey),
                trackId = "wt-a",
                localFile = missingOrRawFile
            )
            assertEquals("CurrentSongB.flac", rt.nowPlayingTitle)

            // Issue 12 & 13: togglePlayback() consumes upNextQueue first when currentTrack == null; playFromUpcomingQueue removes manual item
            rt.activeTrack = null
            rt.currentTrackId = null
            val lib1 = TrackSummary("lib-1", "Lib1.flac", "Music", 512L)
            val lib2 = TrackSummary("lib-2", "Lib2.flac", "Music", 512L)
            val queuedCloud = TrackSummary("q-cloud", "QueuedCloud.flac", "Cloud", 512L)
            val manual2 = TrackSummary("manual-2", "Manual2.flac", "Cloud", 512L)
            rt.tracks = listOf(lib1, lib2)
            rt.shuffle = false
            rt.loopMode = LoopMode.OFF
            rt.playNext(manual2)
            rt.playNext(queuedCloud)
            assertEquals(listOf("q-cloud", "manual-2"), rt.upNextQueue.map { it.id })

            rt.togglePlayback()
            awaitUntil { rt.currentTrackId == "q-cloud" }
            assertEquals("q-cloud", rt.currentTrack?.id)
            assertEquals(listOf("manual-2"), rt.upNextQueue.map { it.id })

            rt.playFromUpcomingQueue(manual2)
            awaitUntil { rt.currentTrackId == "manual-2" }
            assertEquals("manual-2", rt.currentTrack?.id)
            assertTrue(rt.upNextQueue.isEmpty())

            rt.playAdjacent(1)
            awaitUntil { rt.currentTrackId == "lib-1" }
            assertEquals("lib-1", rt.currentTrack?.id)
            Unit
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifySessionEpochGuardSingleSourceRevokeAndPinnedExportTreeUri(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-slice0-parity").toFile()
        try {
            // 1) Cloud189Client sessionEpoch guard prevents stale expectedEpoch cleanup from wiping a newer session
            val currentLogin = java.util.concurrent.atomic.AtomicReference("alice@example.invalid")
            val epochClient = Cloud189Client(
                transport = object : CloudHttpTransport {
                    override suspend fun send(
                        url: String,
                        method: String,
                        headers: Map<String, String>,
                        formBody: List<Pair<String, String>>?
                    ): CloudHttpResponse {
                        val user = currentLogin.get()
                        val body = """{"res_code":0,"loginName":"$user","sessionKey":"sk_$user","sessionSecret":"ss_$user","refreshToken":"rt_$user"}"""
                        return CloudHttpResponse(200, emptyMap(), body.toByteArray(Charsets.UTF_8))
                    }
                    override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                    override fun clearCookies() {}
                }
            )
            epochClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=alice")
            val aliceEpoch = epochClient.sessionEpoch
            assertTrue(epochClient.isAuthenticated)
            assertEquals("alice@example.invalid", epochClient.accountName)

            currentLogin.set("bob@example.invalid")
            epochClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=bob")
            val bobEpoch = epochClient.sessionEpoch
            assertTrue(bobEpoch > aliceEpoch)
            assertEquals("bob@example.invalid", epochClient.accountName)

            // Stale cleanup for aliceEpoch MUST NOT clear Bob's active session
            epochClient.clearSessionImmediate(expectedEpoch = aliceEpoch)
            assertTrue("Stale expectedEpoch must not wipe newer session", epochClient.isAuthenticated)
            assertEquals("bob@example.invalid", epochClient.accountName)
            assertEquals(bobEpoch, epochClient.sessionEpoch)

            // Matching expectedEpoch clears Bob's session cleanly
            epochClient.clearSessionImmediate(expectedEpoch = bobEpoch)
            assertFalse(epochClient.isAuthenticated)
            assertNull(epochClient.activeSession)
            assertTrue(epochClient.sessionEpoch > bobEpoch)

            // 2) LocalStreamServer.revokeSource revokes only the superseded token without disturbing sibling streams
            val limiter = GlobalTransferLimiter(8)
            val cm = CacheManager(File(tempRoot, "stream-cache"))
            val sampleBytes = ByteArray(1024) { (it and 0x7F).toByte() }
            LocalStreamServer(
                limiter = limiter,
                opener = { _, _ ->
                    OpenedUpstreamStream(
                        statusCode = 200,
                        headers = mapOf("content-length" to sampleBytes.size.toString()),
                        bodyStream = ByteArrayInputStream(sampleBytes)
                    )
                }
            ).use { server ->
                val regA = StreamSourceRegistration(
                    accountHash = "sameAcct",
                    trackId = "t-a",
                    remoteUrl = "https://media.example.invalid/a.flac",
                    cacheDestination = cm.cacheFile("t-a", "a.flac"),
                    expectedSize = sampleBytes.size.toLong(),
                    fileName = "a.flac",
                    cacheLimitBytes = 64L * 1024L * 1024L
                )
                val regB = StreamSourceRegistration(
                    accountHash = "sameAcct",
                    trackId = "t-b",
                    remoteUrl = "https://media.example.invalid/b.flac",
                    cacheDestination = cm.cacheFile("t-b", "b.flac"),
                    expectedSize = sampleBytes.size.toLong(),
                    fileName = "b.flac",
                    cacheLimitBytes = 64L * 1024L * 1024L
                )
                val urlA = server.registerSource(regA, cm)
                val urlB = server.registerSource(regB, cm)
                server.revokeSource(regA.token)
                assertEquals(404, (URL(urlA).openConnection() as HttpURLConnection).responseCode)
                assertEquals(200, (URL(urlB).openConnection() as HttpURLConnection).responseCode)
            }

            // 3) Pinned exportTreeUri in StagedDownloadManifest survives transfers.json persistence & resumeTransfer
            val store = AccountStore(tempRoot)
            val accountId = "bob@example.invalid"
            val paths = store.paths(accountId)
            val pinnedUri = "content://com.android.externalstorage.documents/tree/primary%3APinnedMusicExport"
            val changedDefaultUri = "content://com.android.externalstorage.documents/tree/primary%3AChangedLaterFolder"
            val filePayload = ByteArray(64_000) { ((it * 7) and 0xFF).toByte() }
            val holdDownload = CompletableDeferred<Unit>()
            val enteredDownload = CompletableDeferred<Unit>()

            val engine1 = TransferEngine(
                limiter = limiter,
                opener = { _, rangeHeader ->
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/${filePayload.size}", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(filePayload.copyOfRange(0, 1))
                        )
                    } else {
                        enteredDownload.complete(Unit)
                        holdDownload.await()
                        OpenedUpstreamStream(
                            statusCode = 200,
                            headers = mapOf("content-length" to filePayload.size.toString()),
                            bodyStream = ByteArrayInputStream(filePayload)
                        )
                    }
                },
                urlResolver = { "https://media.example.invalid/pinned.flac" }
            )

            val track = TrackSummary("trk-pin", "Pinned.flac", "Lossless", filePayload.size.toLong())
            val taskId = engine1.enqueueExportDownload(
                accountId = accountId,
                track = track,
                relativeSubpath = "Lossless/Pinned.flac",
                parallelThreads = 1,
                stagingRootDir = paths.stagingDir,
                manifestsFile = paths.transfersFile,
                exportTreeUri = pinnedUri
            ) { _, _, _, uri -> uri ?: "missing" }

            withTimeout(5000L) { enteredDownload.await() }
            engine1.pauseTransfer(taskId, paths.transfersFile)
            holdDownload.complete(Unit)

            val persistedJson = paths.transfersFile.readText(Charsets.UTF_8)
            assertTrue("transfers.json must persist exportTreeUri", persistedJson.contains(pinnedUri))

            // Simulate app restart with a new TransferEngine and a changed default SAF export folder
            val engine2 = TransferEngine(
                limiter = limiter,
                opener = { _, rangeHeader ->
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/${filePayload.size}", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(filePayload.copyOfRange(0, 1))
                        )
                    } else {
                        OpenedUpstreamStream(
                            statusCode = 200,
                            headers = mapOf("content-length" to filePayload.size.toString()),
                            bodyStream = ByteArrayInputStream(filePayload)
                        )
                    }
                },
                urlResolver = { "https://media.example.invalid/pinned.flac" }
            )
            engine2.restorePersistedDownloads(accountId, paths.stagingDir, paths.transfersFile)
            val observedUri = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val exportedFile = File(tempRoot, "resumed-Pinned.flac")
            engine2.resumeTransfer(taskId, paths.stagingDir, paths.transfersFile) { staged, _, _, manifestTreeUri ->
                val effective = manifestTreeUri ?: changedDefaultUri
                observedUri.set(effective)
                staged.copyTo(exportedFile, overwrite = true)
                effective
            }

            awaitUntil {
                engine2.snapshot().items.firstOrNull { it.id == taskId }?.state == "completed"
            }
            assertEquals("completed", engine2.snapshot().items.first { it.id == taskId }.state)
            assertEquals("Resumed task must keep its pinned exportTreeUri", pinnedUri, observedUri.get())
            assertArrayEquals(filePayload, exportedFile.readBytes())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyProxyNonZeroRangeRejectionSuffixStreamingAndDirectLocalCache(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-slice2-proxy").toFile()
        try {
            val cacheManager = CacheManager(File(tempRoot, "cache"))
            val fullPayload = ByteArray(10_000) { ((it * 31 + 7) and 0xFF).toByte() }
            val limiter = GlobalTransferLimiter(1)
            val observedRanges = Collections.synchronizedList(mutableListOf<String?>())
            val nonZeroMode = AtomicInteger(0) // 0 -> 200 OK, 1 -> mismatched 206, 2 -> valid 206
            val suffixStep = AtomicInteger(0)

            LocalStreamServer(
                limiter = limiter,
                opener = { _, rangeHeader ->
                    observedRanges += rangeHeader
                    when {
                        rangeHeader == "bytes=65536-" -> when (nonZeroMode.get()) {
                            0 -> OpenedUpstreamStream(
                                statusCode = 200,
                                headers = mapOf("content-length" to fullPayload.size.toString()),
                                bodyStream = ByteArrayInputStream(fullPayload)
                            )
                            else -> OpenedUpstreamStream(
                                statusCode = 206,
                                headers = mapOf(
                                    "content-length" to fullPayload.size.toString(),
                                    "content-range" to "bytes 0-9999/48234496"
                                ),
                                bodyStream = ByteArrayInputStream(fullPayload)
                            )
                        }
                        rangeHeader == "bytes=-512" -> {
                            val step = suffixStep.getAndIncrement()
                            if (step == 0) {
                                // Fail before S is resolved -> proxy MUST retry bytes=-512 (never bytes=0-)!
                                throw IOException("transient upstream open drop before S resolved")
                            }
                            val slice = fullPayload.copyOfRange(9488, 10_000)
                            OpenedUpstreamStream(
                                statusCode = 206,
                                headers = mapOf(
                                    "content-length" to slice.size.toString(),
                                    "content-range" to "bytes 9488-9999/10000"
                                ),
                                bodyStream = object : InputStream() {
                                    private var pos = 0
                                    override fun read(): Int {
                                        if (pos >= 200) throw IOException("mid-suffix drop")
                                        return slice[pos++].toInt() and 0xFF
                                    }
                                }
                            )
                        }
                        rangeHeader == "bytes=9688-9999" -> {
                            val tail = fullPayload.copyOfRange(9688, 10_000)
                            OpenedUpstreamStream(
                                statusCode = 206,
                                headers = mapOf(
                                    "content-length" to tail.size.toString(),
                                    "content-range" to "bytes 9688-9999/10000"
                                ),
                                bodyStream = ByteArrayInputStream(tail)
                            )
                        }
                        else -> error("Unexpected upstream range call: $rangeHeader")
                    }
                },
                maxRegisteredSources = 4
            ).use { server ->
                val remoteTrackUrl = server.registerSource(
                    StreamSourceRegistration(
                        accountHash = "acctS2",
                        trackId = "track-remote",
                        remoteUrl = "https://media.example.invalid/remote.flac",
                        cacheDestination = cacheManager.cacheFile("track-remote", "remote.flac"),
                        expectedSize = fullPayload.size.toLong(),
                        fileName = "remote.flac",
                        cacheLimitBytes = 64L * 1024L * 1024L
                    ),
                    cacheManager = cacheManager
                )

                // 1a) Initial non-zero Range returning 200 OK MUST be rejected with 502 Bad Gateway
                nonZeroMode.set(0)
                val seek200Conn = (URL(remoteTrackUrl).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Range", "bytes=65536-")
                }
                assertEquals(502, seek200Conn.responseCode)

                // 1b) Initial non-zero Range returning mismatched Content-Range bytes 0-... MUST be rejected with 502
                nonZeroMode.set(1)
                val seekMismatchConn = (URL(remoteTrackUrl).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Range", "bytes=65536-")
                }
                assertEquals(502, seekMismatchConn.responseCode)

                // 1c) Invalid suffix bytes=-0 rejected with 416 without touching opener
                val beforeInvalidCount = observedRanges.size
                val invalidSuffixConn = (URL(remoteTrackUrl).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Range", "bytes=-0")
                }
                assertEquals(416, invalidSuffixConn.responseCode)
                assertEquals(beforeInvalidCount, observedRanges.size)

                // 2) Suffix bytes=-512 retries bytes=-512 on pre-S failure, resumes at 9488+200=9688, and never caches
                observedRanges.clear()
                val suffixConn = (URL(remoteTrackUrl).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Range", "bytes=-512")
                }
                assertEquals(206, suffixConn.responseCode)
                assertEquals("bytes 9488-9999/10000", suffixConn.getHeaderField("Content-Range"))
                val suffixReceived = suffixConn.inputStream.use { it.readBytes() }
                assertArrayEquals(fullPayload.copyOfRange(9488, 10_000), suffixReceived)
                assertEquals(listOf<String?>("bytes=-512", "bytes=-512", "bytes=9688-9999"), observedRanges.toList())
                assertFalse(observedRanges.contains("bytes=0-"))
                delay(40L)
                assertNull(cacheManager.existingCachedFile("track-remote"))

                // 3) Direct local-cache serving (200, explicit 206, suffix 206, 416, HEAD) without opener or remote permit!
                val cachedFile = cacheManager.cacheFile("track-cached", "cached.flac").apply {
                    writeBytes(fullPayload)
                }
                cacheManager.recordCompletedFile(
                    trackId = "track-cached",
                    file = cachedFile,
                    sizeBytes = fullPayload.size.toLong(),
                    limitBytes = 64L * 1024L * 1024L
                )
                val cachedStreamUrl = server.registerSource(
                    StreamSourceRegistration(
                        accountHash = "acctS2",
                        trackId = "track-cached",
                        remoteUrl = "https://media.example.invalid/never-open.flac",
                        cacheDestination = cachedFile,
                        expectedSize = fullPayload.size.toLong(),
                        fileName = "cached.flac",
                        cacheLimitBytes = 64L * 1024L * 1024L
                    ),
                    cacheManager = cacheManager
                )
                observedRanges.clear()
                // Hold the ONLY remote permit in limiter(1) to prove local cache serving acquires 0 permits
                limiter.withPermit {
                    val fullCachedConn = URL(cachedStreamUrl).openConnection() as HttpURLConnection
                    assertEquals(200, fullCachedConn.responseCode)
                    assertArrayEquals(fullPayload, fullCachedConn.inputStream.use { it.readBytes() })

                    val explicitCachedConn = (URL(cachedStreamUrl).openConnection() as HttpURLConnection).apply {
                        setRequestProperty("Range", "bytes=100-299")
                    }
                    assertEquals(206, explicitCachedConn.responseCode)
                    assertArrayEquals(fullPayload.copyOfRange(100, 300), explicitCachedConn.inputStream.use { it.readBytes() })

                    val suffixCachedConn = (URL(cachedStreamUrl).openConnection() as HttpURLConnection).apply {
                        setRequestProperty("Range", "bytes=-512")
                    }
                    assertEquals(206, suffixCachedConn.responseCode)
                    assertEquals("bytes 9488-9999/10000", suffixCachedConn.getHeaderField("Content-Range"))
                    assertArrayEquals(fullPayload.copyOfRange(9488, 10_000), suffixCachedConn.inputStream.use { it.readBytes() })

                    val oobCachedConn = (URL(cachedStreamUrl).openConnection() as HttpURLConnection).apply {
                        setRequestProperty("Range", "bytes=10000-")
                    }
                    assertEquals(416, oobCachedConn.responseCode)

                    val headCachedConn = (URL(cachedStreamUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "HEAD"
                    }
                    assertEquals(200, headCachedConn.responseCode)
                    assertEquals(fullPayload.size.toString(), headCachedConn.getHeaderField("Content-Length"))
                }
                assertTrue("Direct local-cache serving must never invoke upstream opener", observedRanges.isEmpty())

                // 4) Bounded sources map evicts oldest inactive tokens beyond maxRegisteredSources (4)
                val urls = (0 until 5).map { idx ->
                    server.registerSource(
                        StreamSourceRegistration(
                            token = "tok-$idx",
                            accountHash = "acctCap",
                            trackId = "track-cached",
                            remoteUrl = "https://media.example.invalid/$idx.flac",
                            cacheDestination = cachedFile,
                            expectedSize = fullPayload.size.toLong(),
                            fileName = "$idx.flac",
                            cacheLimitBytes = 64L * 1024L * 1024L
                        ),
                        cacheManager = cacheManager
                    )
                }
                assertEquals(4, server.registeredSourceCount())
                assertEquals(404, (URL(urls[0]).openConnection() as HttpURLConnection).responseCode)
                assertEquals(200, (URL(urls[4]).openConnection() as HttpURLConnection).responseCode)
            }

            // 5) HttpUrlConnectionTransport propagates IOException on truncated 2xx response body instead of ByteArray(0)
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { truncServer ->
                val serverThread = Thread {
                    runCatching {
                        truncServer.accept().use { sock ->
                            val reqBuf = ByteArray(1024)
                            sock.getInputStream().read(reqBuf)
                            val partial = "HTTP/1.1 200 OK\r\nContent-Length: 4096\r\n\r\n{\"res_code\":0"
                            sock.getOutputStream().write(partial.toByteArray(Charsets.UTF_8))
                            sock.getOutputStream().flush()
                        }
                    }
                }.apply { isDaemon = true; start() }

                val transport = OkHttpCloudTransport()
                var caughtIo = false
                try {
                    transport.send("http://127.0.0.1:${truncServer.localPort}/listFiles.action")
                } catch (_: IOException) {
                    caughtIo = true
                }
                serverThread.join(500)
                assertTrue("Truncated 200 OK body must throw IOException, never return empty ByteArray", caughtIo)
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyPrematureZeroByteEofRetryCapCorruptIndexRebuildAndResilientLibrary(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-slice2-engines").toFile()
        try {
            // 1) Premature 0-byte EOF retry cap in TransferEngine (1 initial + 4 retries = 5 part opens, never infinite)
            val partOpens = AtomicInteger(0)
            val limiter = GlobalTransferLimiter(4)
            val eofEngine = TransferEngine(
                limiter = limiter,
                opener = { _, rangeHeader ->
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/4096", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(byteArrayOf(0x11))
                        )
                    } else {
                        partOpens.incrementAndGet()
                        // Immediate EOF (-1) with 0 bytes read while current <= endInclusive!
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-4095/4096", "content-length" to "4096"),
                            bodyStream = ByteArrayInputStream(ByteArray(0))
                        )
                    }
                },
                urlResolver = { "https://media.example.invalid/eof.flac" }
            ).also { it.retryDelayBaseMs = 2L }

            val eofCache = CacheManager(File(tempRoot, "eof-cache"))
            var failedCleanly = false
            withTimeout(5_000L) {
                try {
                    eofEngine.downloadTrackToCache(
                        track = TrackSummary("trk-eof", "Eof.flac", "Music", 4096L),
                        cacheManager = eofCache,
                        parallelThreads = 1,
                        cacheLimitBytes = 64L * 1024L * 1024L
                    )
                } catch (_: IOException) {
                    failedCleanly = true
                }
            }
            assertTrue("Premature 0-byte EOF must fail cleanly after retry cap", failedCleanly)
            assertEquals(1 + TransferEngine.MAX_PART_RETRIES, partOpens.get())
            assertNull(eofCache.existingCachedFile("trk-eof"))

            // 2) Corrupt index.json rebuild preserving valid cached tracks + throttled index.json flushes
            val rebuildDir = File(tempRoot, "rebuild-cache")
            val fakeClock = AtomicLong(1_700_000_000_000L)
            val cmSeed = CacheManager(rebuildDir, clockMs = { fakeClock.get() })
            val bytesA = ByteArray(2048) { 0x3A }
            val bytesB = ByteArray(3072) { 0x5B }
            val fileA = cmSeed.cacheFile("track-1", "Aria - Take 1.flac").apply { writeBytes(bytesA) }
            val fileB = cmSeed.cacheFile("31384910", "Waltz.wav").apply { writeBytes(bytesB) }
            cmSeed.recordCompletedFile("track-1", fileA, bytesA.size.toLong(), 64L * 1024L * 1024L)
            cmSeed.recordCompletedFile("31384910", fileB, bytesB.size.toLong(), 64L * 1024L * 1024L)

            val strayPart = File(rebuildDir, "orphan.flac.part").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val strayTmp = File(rebuildDir, ".index.json.stale.tmp").apply { writeText("stale") }
            cmSeed.indexFile.writeText("{corrupt-json-payload", Charsets.UTF_8)

            val cmRebuilt = CacheManager(rebuildDir, clockMs = { fakeClock.get() })
            assertFalse(strayPart.exists())
            assertFalse(strayTmp.exists())
            assertEquals((bytesA.size + bytesB.size).toLong(), cmRebuilt.usageBytes())
            val repairedJson = JSONObject(cmRebuilt.indexFile.readText(Charsets.UTF_8))
            assertEquals(2, repairedJson.length())
            assertArrayEquals(bytesA, cmRebuilt.existingCachedFile("track-1")!!.readBytes())
            assertArrayEquals(bytesB, cmRebuilt.existingCachedFile("31384910")!!.readBytes())

            // Throttled flush check: < 16 hits within < 5_000ms does NOT rewrite index.json; >= 5_000ms flushes
            cmRebuilt.flushIndexIfDirty()
            val baselineIndexText = cmRebuilt.indexFile.readText(Charsets.UTF_8)
            fakeClock.addAndGet(200L)
            repeat(5) {
                assertNotNull(cmRebuilt.existingCachedFile("31384910"))
            }
            assertEquals("Under-threshold hits must throttle index.json disk writes", baselineIndexText, cmRebuilt.indexFile.readText(Charsets.UTF_8))
            fakeClock.addAndGet(CacheManager.DIRTY_FLUSH_INTERVAL_MS + 10L)
            assertNotNull(cmRebuilt.existingCachedFile("31384910"))
            val flushedJson = JSONObject(cmRebuilt.indexFile.readText(Charsets.UTF_8))
            assertEquals(fakeClock.get(), flushedJson.getJSONObject("31384910").getLong("lastAccessedMs"))

            // 3) Resilient per-item AccountStore.loadLibrary decoding + .migrated-v2 marker
            val storeRoot = File(tempRoot, "acct-store")
            val store = AccountStore(storeRoot)
            assertTrue(File(storeRoot, AccountStore.MIGRATED_V2_MARKER).isFile)
            val acct = "resilient@example.invalid"
            val acctPaths = store.paths(acct)
            acctPaths.libraryFile.writeText(
                """[
                    {"id":"ok-1","name":"First.flac","folderPath":"Disc 1","sizeBytes":1024,"modifiedAt":"2026-11-01"},
                    null,
                    "not-an-object",
                    {"name":"MissingId.flac","sizeBytes":512},
                    {"id":"","name":"BlankId.flac","sizeBytes":512},
                    {"id":"ok-2","name":"Second.wav","folderPath":"Disc 2","sizeBytes":2048,"modifiedAt":null}
                ]""",
                Charsets.UTF_8
            )
            val loadedTracks = store.loadLibrary(acct)
            assertEquals(listOf("ok-1", "ok-2"), loadedTracks.map { it.id })
            assertEquals("2026-11-01", loadedTracks[0].modifiedAt)
            assertNull(loadedTracks[1].modifiedAt)

            // 4) Orphaned staging/ cleanup AFTER loading manifests + batch enqueueExportDownloads without .merged
            val refTaskId = "download:keep-01"
            val refSafe = Cloud189Protocol.sanitizeFileName(refTaskId)
            val refPartFile = File(acctPaths.stagingDir, "$refSafe.part").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val refSidecarFile = File(acctPaths.stagingDir, "$refSafe.part.intervals.json").apply {
                writeText("""[{"start":0,"endExclusive":4}]""", Charsets.UTF_8)
            }
            val orphanPartsDir = File(acctPaths.stagingDir, "download_orphan-99.parts").apply { mkdirs() }
            File(orphanPartsDir, "0000.part").writeBytes(byteArrayOf(9, 9))
            val staleMerged = File(acctPaths.stagingDir, "download_old.merged").apply { writeBytes(byteArrayOf(7)) }
            acctPaths.transfersFile.writeText(
                """[{"schemaVersion":2,"taskId":"$refTaskId","trackId":"t-keep","fileName":"Keep.flac","relativeSubpath":"Keep.flac","totalSize":16,"partCount":1,"state":"paused","completedIntervals":[{"start":0,"endExclusive":4}]}]""",
                Charsets.UTF_8
            )

            val batchPayload = ByteArray(1024) { (it and 0x7F).toByte() }
            val batchEngine = TransferEngine(
                limiter = GlobalTransferLimiter(8),
                opener = { _, rangeHeader ->
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/${batchPayload.size}", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(batchPayload.copyOfRange(0, 1))
                        )
                    } else {
                        OpenedUpstreamStream(
                            statusCode = 200,
                            headers = mapOf("content-length" to batchPayload.size.toString()),
                            bodyStream = ByteArrayInputStream(batchPayload)
                        )
                    }
                },
                urlResolver = { "https://media.example.invalid/$it.flac" }
            )
            batchEngine.restorePersistedDownloads(acct, acctPaths.stagingDir, acctPaths.transfersFile)
            assertTrue("Referenced .part file must survive staging cleanup", refPartFile.isFile)
            assertTrue("Referenced .part.intervals.json sidecar must survive staging cleanup", refSidecarFile.isFile)
            assertFalse("Unreferenced .parts directory must be cleaned up", orphanPartsDir.exists())
            assertFalse("Stale .merged file must be cleaned up", staleMerged.exists())

            val exportedFiles = ConcurrentHashMap<String, ByteArray>()
            val batchIds = batchEngine.enqueueExportDownloads(
                accountId = acct,
                items = (1..3).map { idx ->
                    ExportDownloadItem(
                        track = TrackSummary("b-$idx", "Batch$idx.flac", "Batch", batchPayload.size.toLong()),
                        relativeSubpath = "Batch/Batch$idx.flac"
                    )
                },
                parallelThreads = 2,
                stagingRootDir = acctPaths.stagingDir,
                manifestsFile = acctPaths.transfersFile,
                exporter = StagedFileExporter { stagedFile, relativeSubpath, _, _ ->
                    exportedFiles[relativeSubpath] = stagedFile.readBytes()
                    relativeSubpath
                }
            )
            assertEquals(3, batchIds.size)
            awaitUntil {
                batchIds.all { id -> batchEngine.snapshot().items.firstOrNull { it.id == id }?.state == "completed" }
            }
            assertEquals(3, exportedFiles.size)
            exportedFiles.values.forEach { assertArrayEquals(batchPayload, it) }
            assertTrue(acctPaths.stagingDir.list().orEmpty().none { it.endsWith(".merged") })

            // 5) Explicit StatusKind (never guessing from "失败" in song titles)
            val fixture = RepresentativeFixture.fromJsonString(locateContractsFile("representative-state.json").readText(Charsets.UTF_8))
            val errFixtureRt = CloudTuneAppRuntime.fixture(SnapshotScene.ERROR_BANNER, fixture)
            assertEquals(StatusKind.ERROR, errFixtureRt.statusKind)
            val musicFixtureRt = CloudTuneAppRuntime.fixture(SnapshotScene.MUSIC, fixture)
            assertEquals(StatusKind.INFO, musicFixtureRt.statusKind)
            musicFixtureRt.playNext(TrackSummary("song-fail-word", "失败者的飞翔.flac", "Music", 1024L))
            assertEquals(StatusKind.INFO, musicFixtureRt.statusKind)
            musicFixtureRt.cacheLimitDraft = "10"
            assertFalse(musicFixtureRt.commitCacheLimitDraftAsync())
            assertEquals(StatusKind.ERROR, musicFixtureRt.statusKind)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyRapidPlayTrackSwitchLogoutRaceAndDerivedStateIsolation(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-slice3-race").toFile()
        try {
            val gateByTrackId = ConcurrentHashMap<String, Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>>()
            val transport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    return when {
                        url.contains("refreshToken.do") -> {
                            val b = """{"res_code":0,"accessToken":"at_s3","refreshToken":"rt_s3"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getSessionForPC.action") -> {
                            val b = """{"res_code":0,"loginName":"race@example.invalid","sessionKey":"sk_s3","sessionSecret":"ss_s3","refreshToken":"rt_s3"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("listFiles.action") -> {
                            val b = """{"res_code":0,"fileListAO":{"count":0,"folderList":[],"fileList":[]}}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getFileDownloadUrl.action") -> {
                            val fileId = url.substringAfter("fileId=").substringBefore("&")
                            gateByTrackId[fileId]?.let { (entered, release) ->
                                entered.complete(Unit)
                                release.await()
                            }
                            val b = """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/$fileId.flac"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    }
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }

            var savedCred = PersistedRefreshCredential.createOrNull("rt_s3_init", "race@example.invalid")
            val memCredStore = object : CredentialStore {
                override fun loadCredential(): PersistedRefreshCredential? = savedCred
                override fun saveCredential(credential: PersistedRefreshCredential) { savedCred = credential }
                override fun clearCredential() { savedCred = null }
            }
            val runtime = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = Cloud189Client(transport),
                accountStore = AccountStore(tempRoot),
                credentialStore = memCredStore,
                limiter = GlobalTransferLimiter(8),
                enableLiveLoops = true,
                ioDispatcher = Dispatchers.IO
            )
            try {
                runtime.bootstrap().await()
                assertTrue(runtime.isAuthenticated)
                runtime.updatePlaybackMode(PlaybackMode.STREAM_CACHE)

                val tracks = (1..4).map { idx ->
                    TrackSummary("rapid-$idx", "0$idx. Rapid.flac", "Album", 2048L)
                }
                runtime.tracks = tracks
                runtime.shuffle = true
                runtime.shuffleOrderIds = listOf("rapid-3", "rapid-1", "rapid-4", "rapid-2")

                // 1) derivedStateOf memoization: 5 Hz currentTime ticks never rebuild visibleTracks/orderedBaseTracks/upcomingTracks
                val visibleBefore = runtime.visibleTracks
                val orderedBefore = runtime.orderedBaseTracks
                val upcomingBefore = runtime.upcomingTracks
                for (tick in 1..20) {
                    runtime.currentTime = tick * 0.2
                }
                assertSame(visibleBefore, runtime.visibleTracks)
                assertSame(orderedBefore, runtime.orderedBaseTracks)
                assertSame(upcomingBefore, runtime.upcomingTracks)
                assertFalse(runtime.hasUncommittedCacheDraft)
                assertFalse(runtime.hasUncommittedThreadDrafts)
                runtime.cacheLimitDraft = "2048"
                assertTrue(runtime.hasUncommittedCacheDraft)
                runtime.downloadThreadsDraft = "12"
                assertTrue(runtime.hasUncommittedThreadDrafts)
                runtime.syncDraftsFromCommitted()
                assertFalse(runtime.hasUncommittedCacheDraft)
                assertFalse(runtime.hasUncommittedThreadDrafts)

                // 2) Rapid playTrack(t1..t4) switching while earlier URL resolutions finish out-of-order
                val g1 = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
                val g2 = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
                val g3 = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
                gateByTrackId["rapid-1"] = g1
                gateByTrackId["rapid-2"] = g2
                gateByTrackId["rapid-3"] = g3

                runtime.playTrack(tracks[0])
                withTimeout(10_000L) { g1.first.await() }
                runtime.playTrack(tracks[1])
                withTimeout(10_000L) { g2.first.await() }
                runtime.playTrack(tracks[2])
                withTimeout(10_000L) { g3.first.await() }
                runtime.playTrack(tracks[3])

                awaitUntil { runtime.nowPlayingTitle == "04. Rapid.flac" && runtime.loadingTrackId == null }
                // Now release stale tracks 1..3 in reverse order; none may overwrite track 4 or leak stream sources
                g3.second.complete(Unit)
                g2.second.complete(Unit)
                g1.second.complete(Unit)
                delay(40L)
                assertEquals("rapid-4", runtime.currentTrackId)
                assertEquals("04. Rapid.flac", runtime.nowPlayingTitle)
                assertEquals(1, runtime.streamServer!!.registeredSourceCount())

                // 3) Rapid playTrack switch immediately racing against logout()
                val gLogout = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
                gateByTrackId["rapid-logout"] = gLogout
                val raceTrack = TrackSummary("rapid-logout", "LogoutRace.flac", "Album", 2048L)
                runtime.playTrack(tracks[0])
                runtime.playTrack(raceTrack)
                withTimeout(10_000L) { gLogout.first.await() }
                runtime.logout()
                gLogout.second.complete(Unit)
                runtime.cookieCleanupDeferred?.await()
                delay(40L)

                assertFalse(runtime.isAuthenticated)
                assertNull(runtime.currentTrack)
                assertNull(runtime.currentTrackId)
                assertNull(runtime.activeTrack)
                assertNull(runtime.nowPlayingTitle)
                assertNull(runtime.loadingTrackId)
                assertFalse(runtime.isPlaying)
                assertFalse(runtime.canTogglePlayback)
                assertEquals(0, runtime.streamServer!!.registeredSourceCount())
                assertEquals("已退出登录并清理当前会话", runtime.statusMessage)
            } finally {
                runtime.streamServer?.close()
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyCrossRestartFourPartMidwayPauseAndByteExactResume(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-4part-resume").toFile()
        try {
            val store = AccountStore(tempRoot)
            val accountId = "multipart@example.invalid"
            val paths = store.paths(accountId)
            val totalBytes = 800_000
            val fullData = ByteArray(totalBytes) { idx ->
                ((idx * 73 + (idx ushr 8) * 19 + 11) and 0xFF).toByte()
            }
            val midwayReachedCount = AtomicInteger(0)
            val closedPartsCount = AtomicInteger(0)
            val releaseBlockedParts = CompletableDeferred<Unit>()

            val engine1 = TransferEngine(
                limiter = GlobalTransferLimiter(8),
                opener = { _, rangeHeader ->
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/$totalBytes", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(fullData.copyOfRange(0, 1))
                        )
                    } else {
                        val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)!!
                        val start = parsed.start.toInt()
                        val end = (parsed.end ?: (totalBytes - 1).toLong()).toInt()
                        val slice = fullData.copyOfRange(start, end + 1)
                        if (start == 0) {
                            // Part 0 completes fully before pause
                            OpenedUpstreamStream(
                                statusCode = 206,
                                headers = mapOf(
                                    "content-range" to "bytes $start-$end/$totalBytes",
                                    "content-length" to slice.size.toString()
                                ),
                                bodyStream = ByteArrayInputStream(slice)
                            )
                        } else {
                            // Parts 1, 2, 3 each flush 75_000 bytes to disk then stall mid-way until paused
                            OpenedUpstreamStream(
                                statusCode = 206,
                                headers = mapOf(
                                    "content-range" to "bytes $start-$end/$totalBytes",
                                    "content-length" to slice.size.toString()
                                ),
                                bodyStream = object : InputStream() {
                                    private var pos = 0
                                    private var counted = false
                                    override fun read(): Int {
                                        val single = ByteArray(1)
                                        val n = read(single, 0, 1)
                                        return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
                                    }
                                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                                        if (pos >= 75_000) {
                                            if (!counted) {
                                                counted = true
                                                midwayReachedCount.incrementAndGet()
                                            }
                                            runBlocking {
                                                withTimeout(15_000L) { releaseBlockedParts.await() }
                                            }
                                            throw IOException("paused mid-part")
                                        }
                                        val allowed = minOf(len, 75_000 - pos, slice.size - pos)
                                        if (allowed <= 0) return -1
                                        System.arraycopy(slice, pos, b, off, allowed)
                                        pos += allowed
                                        return allowed
                                    }
                                },
                                onClose = { closedPartsCount.incrementAndGet() }
                            )
                        }
                    }
                },
                urlResolver = { "https://media.example.invalid/4part.flac" }
            )

            val track = TrackSummary("trk-4p", "Symphony_4Part.flac", "Classical", totalBytes.toLong())
            val taskId = engine1.enqueueExportDownload(
                accountId = accountId,
                track = track,
                relativeSubpath = "Classical/Symphony_4Part.flac",
                parallelThreads = 4,
                stagingRootDir = paths.stagingDir,
                manifestsFile = paths.transfersFile
            ) { staged, _, _, _ -> staged.absolutePath }

            awaitUntil {
                midwayReachedCount.get() == 3 &&
                    (engine1.snapshot().items.firstOrNull { it.id == taskId }?.transferredBytes ?: 0L) >= 425_000L
            }
            engine1.pauseTransfer(taskId, paths.transfersFile)
            releaseBlockedParts.complete(Unit)
            awaitUntil { closedPartsCount.get() == 3 }
            assertEquals("paused", engine1.snapshot().items.first { it.id == taskId }.state)

            // Simulate process restart with a brand-new TransferEngine
            val resumedRanges = Collections.synchronizedList(mutableListOf<String>())
            val engine2 = TransferEngine(
                limiter = GlobalTransferLimiter(8),
                opener = { _, rangeHeader ->
                    if (rangeHeader != null) resumedRanges += rangeHeader
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/$totalBytes", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(fullData.copyOfRange(0, 1))
                        )
                    } else {
                        val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)!!
                        val start = parsed.start.toInt()
                        val end = (parsed.end ?: (totalBytes - 1).toLong()).toInt()
                        val slice = fullData.copyOfRange(start, end + 1)
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf(
                                "content-range" to "bytes $start-$end/$totalBytes",
                                "content-length" to slice.size.toString()
                            ),
                            bodyStream = ByteArrayInputStream(slice)
                        )
                    }
                },
                urlResolver = { "https://media.example.invalid/4part-resumed.flac" }
            )

            engine2.restorePersistedDownloads(accountId, paths.stagingDir, paths.transfersFile)
            val restored = engine2.snapshot().items.first { it.id == taskId }
            assertEquals("paused", restored.state)
            assertTrue(restored.canResume)
            assertEquals(425_000L, restored.transferredBytes)

            val exportedFile = File(tempRoot, "Symphony_4Part_Exported.flac")
            engine2.resumeTransfer(taskId, paths.stagingDir, paths.transfersFile) { staged, _, _, _ ->
                staged.copyTo(exportedFile, overwrite = true)
                exportedFile.absolutePath
            }

            awaitUntil {
                engine2.snapshot().items.firstOrNull { it.id == taskId }?.state == "completed"
            }
            assertArrayEquals("4-part cross-restart resume must produce byte-exact output", fullData, exportedFile.readBytes())
            assertFalse("Completed part 0 must not be re-downloaded", resumedRanges.contains("bytes=0-199999"))
            assertTrue(resumedRanges.contains("bytes=275000-399999"))
            assertTrue(resumedRanges.contains("bytes=475000-599999"))
            assertTrue(resumedRanges.contains("bytes=675000-799999"))
            val safeKey = Cloud189Protocol.sanitizeFileName(taskId)
            assertFalse("Staging .parts must be removed after export", File(paths.stagingDir, "$safeKey.parts").exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyAnonymousAccountSwitchBlocksCrossAccountRetryAndExportPermitNeverLeaks(): Unit = runBlocking {
        // 1) Switching between two anonymous (loginName == null) accounts must NOT retry stale Account 1 request under Account 2
        val firstListEntered = CompletableDeferred<Unit>()
        val allowFirstListReturn = CompletableDeferred<Unit>()
        val usedSessionKeys = java.util.Collections.synchronizedList(mutableListOf<String>())

        val client = Cloud189Client(transport = object : CloudHttpTransport {
            override suspend fun send(
                url: String,
                method: String,
                headers: Map<String, String>,
                formBody: List<Pair<String, String>>?
            ): CloudHttpResponse {
                return when {
                    url.contains("anon1") -> CloudHttpResponse(
                        statusCode = 200,
                        headers = emptyMap(),
                        body = """{"res_code":0,"accessToken":"at_anon1","refreshToken":"rt_anon1","sessionKey":"sk_anon1","sessionSecret":"ss_anon1"}""".toByteArray()
                    )
                    url.contains("anon2") -> CloudHttpResponse(
                        statusCode = 200,
                        headers = emptyMap(),
                        body = """{"res_code":0,"accessToken":"at_anon2","refreshToken":"rt_anon2","sessionKey":"sk_anon2","sessionSecret":"ss_anon2"}""".toByteArray()
                    )
                    url.contains("listFiles.action") -> {
                        val sk = headers["SessionKey"].orEmpty()
                        usedSessionKeys.add(sk)
                        if (sk == "sk_anon1") {
                            firstListEntered.complete(Unit)
                            allowFirstListReturn.await()
                            CloudHttpResponse(200, emptyMap(), """{"res_code":-1,"errorCode":"InvalidSessionKey"}""".toByteArray())
                        } else {
                            CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileListAO":{"folderList":[],"fileList":[]}}""".toByteArray())
                        }
                    }
                    else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
                }
            }

            override fun importCookieHeader(domainUrl: String, cookieHeader: String?) = Unit
            override fun clearCookies() = Unit
        })

        val (s1, _) = client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=anon1")
        assertNull(s1.activeSession.loginName)

        val staleRequest = async(Dispatchers.IO) {
            runCatching { client.listRemoteFolder(folderId = null) }
        }
        firstListEntered.await()

        // Switch to a DIFFERENT anonymous account (also loginName == null) while staleRequest is in flight
        client.clearSessionImmediate()
        val (s2, _) = client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=anon2")
        assertNull(s2.activeSession.loginName)

        allowFirstListReturn.complete(Unit)
        val staleOutcome = staleRequest.await()
        assertTrue("Stale anonymous request must fail rather than retrying under Account 2", staleOutcome.isFailure)
        assertEquals("Account 2 credentials must never be used by Account 1 retry", listOf("sk_anon1"), usedSessionKeys.toList())

        // 2) Rapid enqueue + pause burst across 12 export tasks must never leak exportTaskSemaphore permits, and updatedExportTreeUri updates manifest
        val tempRoot = Files.createTempDirectory("cloudtune-permit-test").toFile()
        try {
            val payload = ByteArray(1024) { 0x33 }
            val engine = TransferEngine(
                limiter = GlobalTransferLimiter(8),
                opener = { _, rangeHeader ->
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(206, mapOf("content-range" to "bytes 0-0/1024", "content-length" to "1"), ByteArrayInputStream(payload, 0, 1))
                    } else {
                        OpenedUpstreamStream(200, mapOf("content-length" to "1024"), ByteArrayInputStream(payload))
                    }
                },
                urlResolver = { "https://media.example.invalid/permit.flac" }
            )
            val store = AccountStore(tempRoot)
            val acct = "permit@example.invalid"
            val paths = store.paths(acct)
            val batch = (1..12).map { idx ->
                ExportDownloadItem(TrackSummary("p-$idx", "Permit$idx.flac", "M", 1024L), "Permit$idx.flac")
            }
            val ids = engine.enqueueExportDownloads(
                accountId = acct,
                items = batch,
                parallelThreads = 1,
                stagingRootDir = paths.stagingDir,
                manifestsFile = paths.transfersFile,
                exportTreeUri = "content://old.invalid/tree/1"
            ) { staged, _, _, _ ->
                Thread.sleep(25)
                staged.absolutePath
            }
            // Immediately pause the first 8 tasks to exercise cancellation race around LAZY start()
            ids.take(8).forEach { id -> engine.pauseTransfer(id, paths.transfersFile) }

            // Resume all paused tasks with a newly selected SAF tree URI — all 12 must reach completed (proving 0 leaked permits!)
            val observedTreeUris = java.util.Collections.synchronizedSet(mutableSetOf<String>())
            ids.take(8).forEach { id ->
                if (engine.snapshot().items.firstOrNull { it.id == id }?.state != "completed") {
                    engine.resumeTransfer(
                        id = id,
                        stagingRootDir = paths.stagingDir,
                        manifestsFile = paths.transfersFile,
                        updatedExportTreeUri = "content://new.invalid/tree/2"
                    ) { staged, _, _, treeUri ->
                        if (treeUri != null) observedTreeUris.add(treeUri)
                        staged.absolutePath
                    }
                }
            }
            awaitUntil {
                engine.snapshot().items.count { it.state == "completed" } == 12
            }
            assertTrue(observedTreeUris.contains("content://new.invalid/tree/2"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyUnifiedMediaCacheSessionRecoveryQuota403RefreshAnd200Fallback(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-slice5-cache-session").toFile()
        try {
            val cacheDir = File(tempRoot, "media-cache")
            val cm1 = CacheManager(cacheDir)
            val completedBytes = ByteArray(1_500_000) { ((it * 17 + 3) and 0xFF).toByte() }
            val completedDest = cm1.cacheFile("track-completed", "done.flac").apply {
                parentFile?.mkdirs()
                writeBytes(completedBytes)
            }
            cm1.recordCompletedFile("track-completed", completedDest, completedBytes.size.toLong(), 64L * 1024 * 1024)

            // 1) Corrupt cache-index.json rebuild MUST NEVER mistake incomplete .sessions/<trackId>/ for completed media
            val partialDir = cm1.markSessionActive("track-partial", countsTowardQuota = true).apply { mkdirs() }
            File(partialDir, "payload.part").writeBytes(ByteArray(65_536) { 0x42 })
            File(partialDir, "session.json").writeText(
                """{"trackId":"track-partial","totalSize":1500000,"countsTowardQuota":true,"intervals":[{"start":0,"endExclusive":65536}]}""",
                Charsets.UTF_8
            )
            cm1.markSessionInactive("track-partial", 65_536L)
            File(cacheDir, "cache-index.json").writeText("{corrupt-json!", Charsets.UTF_8)

            val cm2 = CacheManager(cacheDir)
            assertNull("Incomplete .sessions/ entry must never be promoted on index rebuild", cm2.existingCachedFile("track-partial"))
            org.junit.Assert.assertNotNull("Completed cache file must survive index rebuild", cm2.existingCachedFile("track-completed"))

            // 2) Out-of-order range writes + truncated/short payload.part crash recovery -> byte-exact promotion
            val fullAsset = ByteArray(1_600_000) { ((it * 29 + 11) and 0xFF).toByte() }
            val limiter = GlobalTransferLimiter(4)
            val crashReg = StreamSourceRegistration(
                accountHash = "acctCrash",
                trackId = "track-crash-recover",
                remoteUrl = "https://cdn.example.invalid/crash.flac",
                cacheDestination = cm2.cacheFile("track-crash-recover", "crash.flac"),
                expectedSize = fullAsset.size.toLong(),
                fileName = "crash.flac",
                cacheLimitBytes = 64L * 1024 * 1024,
                cacheThreads = 4
            )

            // Seed out-of-order intervals [1_048_576, 1_400_000) and [0, 262_144) on disk, then truncate payload.part to 1_150_000
            val crashSessDir = cm2.markSessionActive("track-crash-recover", countsTowardQuota = true).apply { mkdirs() }
            cm2.markSessionInactive("track-crash-recover", 0L)
            java.io.RandomAccessFile(File(crashSessDir, "payload.part"), "rw").use { raf ->
                raf.seek(1_048_576L)
                raf.write(fullAsset, 1_048_576, 351_424)
                raf.seek(0L)
                raf.write(fullAsset, 0, 262_144)
                // Simulate sudden power loss leaving file shorter than session.json's [1_048_576, 1_400_000)
                raf.setLength(1_150_000L)
            }
            File(crashSessDir, "session.json").writeText(
                """{"trackId":"track-crash-recover","fileName":"crash.flac","totalSize":${fullAsset.size},"supportsRange":true,"countsTowardQuota":true,"isOversizedBlockPool":false,"intervals":[{"start":0,"endExclusive":262144},{"start":1048576,"endExclusive":1400000}]}""",
                Charsets.UTF_8
            )

            val openerRange: UpstreamStreamOpener = { url, rangeHdr ->
                if (url.contains("expired")) {
                    OpenedUpstreamStream(statusCode = 403, headers = emptyMap(), bodyStream = ByteArrayInputStream(ByteArray(0)))
                } else if (url.contains("no-range")) {
                    OpenedUpstreamStream(
                        statusCode = 200,
                        headers = mapOf("content-length" to fullAsset.size.toString()),
                        bodyStream = ByteArrayInputStream(fullAsset),
                        totalSize = fullAsset.size.toLong(),
                        supportsRange = false
                    )
                } else {
                    val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                    val resolved = parsed?.resolve(fullAsset.size.toLong()) ?: (0L to (fullAsset.size.toLong() - 1L))
                    val slice = fullAsset.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                    OpenedUpstreamStream(
                        statusCode = 206,
                        headers = mapOf(
                            "content-range" to "bytes ${resolved.first}-${resolved.second}/${fullAsset.size}",
                            "content-length" to slice.size.toString(),
                            "etag" to "\"v1\""
                        ),
                        bodyStream = ByteArrayInputStream(slice),
                        totalSize = fullAsset.size.toLong(),
                        supportsRange = true,
                        validator = AssetVersionValidator(etag = "\"v1\"", lastModified = null)
                    )
                }
            }

            val refreshCount = AtomicInteger(0)
            LocalStreamServer(
                limiter = limiter,
                opener = openerRange,
                urlRefresher = { _, failed ->
                    if (failed?.contains("expired") == true) {
                        val c = refreshCount.incrementAndGet()
                        delay(40L) // Hold refresh so all concurrent slices pile onto single-flight without permit deadlock
                        "https://cdn.example.invalid/fresh-$c.flac"
                    } else {
                        "https://cdn.example.invalid/fresh.flac"
                    }
                }
            ).use { server ->
                val recoveredSession = MediaCacheSession(crashReg, cm2, limiter, openerRange)
                val clamped = recoveredSession.currentCoveredIntervals()
                assertTrue(clamped.contains(0L, 262_144L))
                assertTrue(clamped.contains(1_048_576L, 1_150_000L))
                assertFalse("Truncated tail beyond disk length must be discarded", clamped.contains(1_150_000L, 1_400_000L))
                recoveredSession.close()

                val crashStreamUrl = server.registerSource(crashReg, cm2)
                val crashRead = URL(crashStreamUrl).openStream().use { it.readBytes() }
                assertArrayEquals(fullAsset, crashRead)
                awaitUntil { cm2.existingCachedFile("track-crash-recover") != null }
                assertArrayEquals(fullAsset, cm2.existingCachedFile("track-crash-recover")!!.readBytes())

                // 3) All concurrent slices hitting 403 simultaneously -> zero permit deadlock + single-flight refreshCount == 1
                val saturatedLimiter = GlobalTransferLimiter(2)
                LocalStreamServer(
                    limiter = saturatedLimiter,
                    opener = openerRange,
                    urlRefresher = { _, _ ->
                        refreshCount.incrementAndGet()
                        delay(50L)
                        "https://cdn.example.invalid/refreshed-ok.flac"
                    }
                ).use { server403 ->
                    refreshCount.set(0)
                    val reg403 = StreamSourceRegistration(
                        accountHash = "acct403",
                        trackId = "track-all-403",
                        remoteUrl = "https://cdn.example.invalid/expired.flac",
                        cacheDestination = cm2.cacheFile("track-all-403", "all403.flac"),
                        expectedSize = fullAsset.size.toLong(),
                        fileName = "all403.flac",
                        cacheLimitBytes = 64L * 1024 * 1024,
                        cacheThreads = 6
                    )
                    val url403 = server403.registerSource(reg403, cm2)
                    val bytes403 = withTimeout(15_000L) {
                        URL(url403).openStream().use { it.readBytes() }
                    }
                    assertArrayEquals(fullAsset, bytes403)
                    assertEquals("Concurrent 403 slices must coalesce into 1 refresh", 1, refreshCount.get())
                }

                // 4) Upstream ignoring Range and returning 200 OK falls back to sequential streaming & 1.0x promotion
                val reg200 = StreamSourceRegistration(
                    accountHash = "acct200",
                    trackId = "track-200-fallback",
                    remoteUrl = "https://cdn.example.invalid/no-range.flac",
                    cacheDestination = cm2.cacheFile("track-200-fallback", "fallback.flac"),
                    expectedSize = fullAsset.size.toLong(),
                    fileName = "fallback.flac",
                    cacheLimitBytes = 64L * 1024 * 1024,
                    cacheThreads = 4
                )
                val url200 = server.registerSource(reg200, cm2)
                val bytes200 = URL(url200).openStream().use { it.readBytes() }
                assertArrayEquals(fullAsset, bytes200)
                awaitUntil { cm2.existingCachedFile("track-200-fallback") != null }
                assertArrayEquals(fullAsset, cm2.existingCachedFile("track-200-fallback")!!.readBytes())
            }

            // 5) Unified quota ledger evicts inactive .sessions/ BEFORE completed LRU music, and oversized video uses <= 8 4MiB blocks
            val quotaDir = File(tempRoot, "quota-cache")
            val qcm = CacheManager(quotaDir)
            val quotaLimit = 12L * 1024 * 1024 // 12 MiB
            val musicFile = qcm.cacheFile("music-keep", "keep.flac").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(5 * 1024 * 1024) { 0x11 })
            }
            qcm.recordCompletedFile("music-keep", musicFile, musicFile.length(), quotaLimit)

            val abandonedDir = qcm.markSessionActive("abandoned-session", countsTowardQuota = true).apply { mkdirs() }
            File(abandonedDir, "payload.part").writeBytes(ByteArray(5 * 1024 * 1024) { 0x22 })
            qcm.markSessionInactive("abandoned-session", 5L * 1024 * 1024)

            val okReserve = qcm.reserveSessionBytes("active-music", 4L * 1024 * 1024, quotaLimit, countsTowardQuota = true)
            assertTrue(okReserve <= quotaLimit)
            assertFalse("Inactive .sessions/ must be evicted first", abandonedDir.exists())
            org.junit.Assert.assertNotNull("Completed LRU music file must survive when inactive session eviction suffices", qcm.existingCachedFile("music-keep"))
            qcm.markSessionInactive("active-music", 0L)

            val bigVideoSize = 40L * 1024 * 1024 // 40 MiB > 12 MiB / 2 -> 4 MiB block pool!
            val videoUpstreamRequests = java.util.concurrent.atomic.AtomicInteger(0)
            val videoOpener: UpstreamStreamOpener = { _, rangeHdr ->
                videoUpstreamRequests.incrementAndGet()
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)!!
                val resolved = parsed.resolve(bigVideoSize)!!
                val len = (resolved.second - resolved.first + 1L).toInt()
                val chunk = makePeriodicBytes(len, startOffset = resolved.first, mul = 13L)
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/$bigVideoSize",
                        "content-length" to len.toString()
                    ),
                    bodyStream = ByteArrayInputStream(chunk),
                    totalSize = bigVideoSize,
                    supportsRange = true
                )
            }
            val videoReg = StreamSourceRegistration(
                accountHash = "acctVid",
                trackId = "oversized-video",
                remoteUrl = "https://cdn.example.invalid/concert.mp4",
                cacheDestination = qcm.cacheFile("oversized-video", "concert.mp4"),
                expectedSize = bigVideoSize,
                fileName = "concert.mp4",
                cacheLimitBytes = quotaLimit,
                cacheThreads = 4
            )
            MediaCacheSession(videoReg, qcm, limiter, videoOpener).use { vidSession ->
                vidSession.attachReader(0L)
                val readBuf = ByteArray(131_072)
                val headN = vidSession.readThroughSession(0L, readBuf, 0, readBuf.size, readBuf.size.toLong())
                assertEquals(readBuf.size, headN)
                assertEquals(periodicByte(0L, 13L), readBuf[0])
                assertEquals(periodicByte((readBuf.size / 2).toLong(), 13L), readBuf[readBuf.size / 2])
                assertEquals(periodicByte((readBuf.size - 1).toLong(), 13L), readBuf[readBuf.size - 1])
                val settleDeadlineNs = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15)
                while (vidSession.hasInFlightTransferWork && System.nanoTime() < settleDeadlineNs) {
                    kotlinx.coroutines.delay(10)
                }
                assertFalse("Oversized video window workers must settle to idle without eviction-refetch thrashing", vidSession.hasInFlightTransferWork)
                assertTrue(vidSession.residentOversizedBlockCount <= MediaCacheSession.OVERSIZED_MAX_RESIDENT_BLOCKS)
                // Read across remaining distinct 4 MiB blocks to force sliding eviction while keeping <= 8 resident blocks
                for (blk in 1 until 10) {
                    val off = blk * (4L * 1024 * 1024)
                    val n = vidSession.readThroughSession(off, readBuf, 0, readBuf.size, off + readBuf.size)
                    assertEquals(readBuf.size, n)
                    assertEquals(periodicByte(off, 13L), readBuf[0])
                    assertEquals(periodicByte(off + (readBuf.size / 2).toLong(), 13L), readBuf[readBuf.size / 2])
                    assertEquals(periodicByte(off + (readBuf.size - 1).toLong(), 13L), readBuf[readBuf.size - 1])
                }
                assertTrue(
                    "Oversized video block pool must cap resident blocks at <= 8 (got ${vidSession.residentOversizedBlockCount})",
                    vidSession.residentOversizedBlockCount <= MediaCacheSession.OVERSIZED_MAX_RESIDENT_BLOCKS
                )
                assertTrue(
                    "Oversized video upstream slice count must stay bounded without thrashing (got ${videoUpstreamRequests.get()})",
                    videoUpstreamRequests.get() <= 64
                )
                vidSession.detachReader()
            }

            // Cross-boundary tailUrgentSlice (totalSize % 4 MiB < 262_144), multi-block eviction invariant, and rapid backward seeks
            val boundaryVideoSize = 10L * (4L * 1024 * 1024) + 65_536L
            val boundaryOpener: UpstreamStreamOpener = { _, rangeHdr ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)!!
                val resolved = parsed.resolve(boundaryVideoSize)!!
                val len = (resolved.second - resolved.first + 1L).toInt()
                val chunk = makePeriodicBytes(len, startOffset = resolved.first, mul = 19L, add = 5L)
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/$boundaryVideoSize",
                        "content-length" to len.toString()
                    ),
                    bodyStream = ByteArrayInputStream(chunk),
                    totalSize = boundaryVideoSize,
                    supportsRange = true
                )
            }
            val boundaryReg = StreamSourceRegistration(
                accountHash = "acctVid",
                trackId = "oversized-boundary-video",
                remoteUrl = "https://cdn.example.invalid/concert-boundary.mp4",
                cacheDestination = qcm.cacheFile("oversized-boundary-video", "concert-boundary.mp4"),
                expectedSize = boundaryVideoSize,
                fileName = "concert-boundary.mp4",
                cacheLimitBytes = quotaLimit,
                cacheThreads = 4
            )
            MediaCacheSession(boundaryReg, qcm, limiter, boundaryOpener).use { boundarySession ->
                boundarySession.attachReader(0L)
                val nineBlocks = makePeriodicBytes(9 * 4 * 1024 * 1024, startOffset = 0L, mul = 19L, add = 5L)
                boundarySession.recordDirectStreamChunk(nineBlocks, 0, nineBlocks.size, 0L)
                assertTrue(boundarySession.residentOversizedBlockCount <= MediaCacheSession.OVERSIZED_MAX_RESIDENT_BLOCKS)
                val evictedCheckBuf = ByteArray(4096)
                assertEquals(0, boundarySession.readCachedImmediate(5L * 4L * 1024 * 1024, evictedCheckBuf, 0, evictedCheckBuf.size))
                val seekBuf = ByteArray(65_536)
                for (seekBlock in intArrayOf(5, 9, 2, 8, 1, 0, 7, 3)) {
                    val seekOff = seekBlock.toLong() * (4L * 1024 * 1024) + if (seekBlock == 5) (4L * 1024 * 1024 - 65_536L) else 0L
                    val got = boundarySession.readThroughSession(seekOff, seekBuf, 0, seekBuf.size, seekOff + seekBuf.size)
                    assertEquals(65_536, got)
                    assertEquals(periodicByte(seekOff, 19L, 5L), seekBuf[0])
                    assertEquals(periodicByte(seekOff + (seekBuf.size / 2).toLong(), 19L, 5L), seekBuf[seekBuf.size / 2])
                    assertEquals(periodicByte(seekOff + (seekBuf.size - 1).toLong(), 19L, 5L), seekBuf[seekBuf.size - 1])
                }
                boundarySession.attachReader(0L)
                val r1 = async(Dispatchers.IO) {
                    val buf1 = ByteArray(32_768)
                    for (blk in intArrayOf(1, 3, 2, 4, 1, 5, 2, 3)) {
                        val off = blk.toLong() * (4L * 1024 * 1024)
                        val got = boundarySession.readThroughSession(off, buf1, 0, buf1.size, off + buf1.size)
                        assertEquals(32_768, got)
                        assertEquals(periodicByte(off, 19L, 5L), buf1[0])
                        assertEquals(periodicByte(off + (buf1.size / 2).toLong(), 19L, 5L), buf1[buf1.size / 2])
                        assertEquals(periodicByte(off + (buf1.size - 1).toLong(), 19L, 5L), buf1[buf1.size - 1])
                    }
                }
                val r2 = async(Dispatchers.IO) {
                    val buf2 = ByteArray(32_768)
                    for (blk in intArrayOf(9, 7, 8, 6, 9, 5, 8, 7)) {
                        val off = blk.toLong() * (4L * 1024 * 1024)
                        val got = boundarySession.readThroughSession(off, buf2, 0, buf2.size, off + buf2.size)
                        assertEquals(32_768, got)
                        assertEquals(periodicByte(off, 19L, 5L), buf2[0])
                        assertEquals(periodicByte(off + (buf2.size / 2).toLong(), 19L, 5L), buf2[buf2.size / 2])
                        assertEquals(periodicByte(off + (buf2.size - 1).toLong(), 19L, 5L), buf2[buf2.size - 1])
                    }
                }
                awaitAll(r1, r2)
                boundarySession.detachReader()
                val boundaryDeadlineNs = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15)
                while (boundarySession.hasInFlightTransferWork && System.nanoTime() < boundaryDeadlineNs) {
                    delay(10)
                }
                assertFalse(boundarySession.hasInFlightTransferWork)
                assertTrue(boundarySession.residentOversizedBlockCount <= MediaCacheSession.OVERSIZED_MAX_RESIDENT_BLOCKS)

                // Directory collision on block-000000.bin (EISDIR -> FileNotFoundException while bf.exists() == true) must rethrow, not loop
                val oneBlock = makePeriodicBytes(65_536, startOffset = 0L, mul = 19L, add = 5L)
                boundarySession.recordDirectStreamChunk(oneBlock, 0, oneBlock.size, 0L)
                val sessDir = qcm.sessionDir("oversized-boundary-video")
                val blockZeroFile = File(sessDir, "block-000000.bin")
                assertTrue(blockZeroFile.delete())
                assertTrue(blockZeroFile.mkdir())
                assertThrows(IOException::class.java) {
                    val failBuf = ByteArray(4096)
                    boundarySession.readCachedImmediate(0L, failBuf, 0, failBuf.size)
                }
                blockZeroFile.deleteRecursively()

                boundarySession.detachReader()
            }

            // In-flight slice prefix eviction MUST wake parked coroutineWaiters upon slice exit so readThroughSession re-enters urgent fetch
            val prefixTargetOff = 4L * 1024 * 1024 // Block 1 (non-pinned; block 0 & tailBlock are pinned)
            val prefixGate = CompletableDeferred<Unit>()
            val prefixPaused = AtomicBoolean(false)
            val prefixPauseOnce = AtomicBoolean(true)
            val prefixOpener: UpstreamStreamOpener = { _, rangeHdr ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)!!
                val resolved = parsed.resolve(boundaryVideoSize)!!
                val len = (resolved.second - resolved.first + 1L).toInt()
                val chunk = makePeriodicBytes(len, startOffset = resolved.first, mul = 23L, add = 11L)
                val gateThis = resolved.first == prefixTargetOff && len > 65_536 && prefixPauseOnce.compareAndSet(true, false)
                val body: InputStream = if (gateThis) {
                    object : InputStream() {
                        private var pos = 0
                        override fun read(): Int {
                            val single = ByteArray(1)
                            val r = read(single, 0, 1)
                            return if (r <= 0) -1 else (single[0].toInt() and 0xFF)
                        }
                        override fun read(b: ByteArray, off: Int, reqLen: Int): Int {
                            if (pos >= chunk.size) return -1
                            if (pos >= 65_536 && !prefixGate.isCompleted) {
                                prefixPaused.set(true)
                                runBlocking { prefixGate.await() }
                            }
                            val cap = if (pos < 65_536) minOf(reqLen, 65_536 - pos) else minOf(reqLen, chunk.size - pos)
                            System.arraycopy(chunk, pos, b, off, cap)
                            pos += cap
                            return cap
                        }
                    }
                } else {
                    ByteArrayInputStream(chunk)
                }
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/$boundaryVideoSize",
                        "content-length" to len.toString()
                    ),
                    bodyStream = body,
                    totalSize = boundaryVideoSize,
                    supportsRange = true
                )
            }
            val prefixReg = StreamSourceRegistration(
                accountHash = "acctVid",
                trackId = "oversized-prefix-wake",
                remoteUrl = "https://cdn.example.invalid/prefix-wake.mp4",
                cacheDestination = qcm.cacheFile("oversized-prefix-wake", "prefix-wake.mp4"),
                expectedSize = boundaryVideoSize,
                fileName = "prefix-wake.mp4",
                cacheLimitBytes = quotaLimit,
                cacheThreads = 1
            )
            try {
                MediaCacheSession(prefixReg, qcm, limiter, prefixOpener).use { prefixSession ->
                    prefixSession.applyUpstreamMetadata(boundaryVideoSize, true, null)
                    prefixSession.attachReader(prefixTargetOff)
                    val firstBuf = ByteArray(65_536)
                    assertEquals(65_536, prefixSession.readThroughSession(prefixTargetOff, firstBuf, 0, firstBuf.size, prefixTargetOff + 65_536L))
                    awaitUntil(10_000L) { prefixPaused.get() }
                    prefixSession.attachReader(9L * 4L * 1024 * 1024)
                    val eightOther = makePeriodicBytes(8 * 4 * 1024 * 1024, startOffset = 2L * 4L * 1024 * 1024, mul = 23L, add = 11L)
                    prefixSession.recordDirectStreamChunk(eightOther, 0, eightOther.size, 2L * 4L * 1024 * 1024)
                    val checkEvicted = ByteArray(4096)
                    assertEquals(0, prefixSession.readCachedImmediate(prefixTargetOff, checkEvicted, 0, checkEvicted.size))
                    val parked = async(Dispatchers.IO) {
                        val out = ByteArray(65_536)
                        val got = prefixSession.readThroughSession(prefixTargetOff, out, 0, out.size, prefixTargetOff + 65_536L)
                        assertEquals(65_536, got)
                        out
                    }
                    awaitUntil(10_000L) { prefixSession.parkedWaiterCount >= 1 }
                    prefixGate.complete(Unit)
                    val recovered = withTimeout(10_000L) { parked.await() }
                    assertEquals(periodicByte(prefixTargetOff, 23L, 11L), recovered[0])
                    assertEquals(periodicByte(prefixTargetOff + 32_768L, 23L, 11L), recovered[32_768])
                    assertEquals(periodicByte(prefixTargetOff + 65_535L, 23L, 11L), recovered[65_535])
                    prefixSession.detachReader()
                    prefixSession.detachReader()
                }
            } finally {
                prefixGate.complete(Unit)
            }

            // ABA race: idle-purged cancelled slice's finally MUST NOT remove a newly re-attached reader's inFlightSlices[slice] entry
            val abaCancelGate = CompletableDeferred<Unit>()
            val abaExitGate = CompletableDeferred<Unit>()
            val abaFirstEntered = AtomicBoolean(false)
            val abaOnce = AtomicBoolean(true)
            val abaOpener: UpstreamStreamOpener = UpstreamStreamOpener { _, rangeHdr ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)!!
                val resolved = parsed.resolve(boundaryVideoSize)!!
                val len = (resolved.second - resolved.first + 1L).toInt()
                val chunk = makePeriodicBytes(len, startOffset = resolved.first, mul = 17L, add = 3L)
                if (resolved.first == 0L && abaOnce.compareAndSet(true, false)) {
                    abaFirstEntered.set(true)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        abaCancelGate.await()
                    }
                    throw kotlinx.coroutines.CancellationException("ABA stale worker exit")
                }
                if (resolved.first == 0L) {
                    abaExitGate.await()
                }
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/$boundaryVideoSize",
                        "content-length" to len.toString()
                    ),
                    bodyStream = ByteArrayInputStream(chunk),
                    totalSize = boundaryVideoSize,
                    supportsRange = true
                )
            }
            try {
                MediaCacheSession(
                    StreamSourceRegistration(
                        accountHash = "acctVid",
                        trackId = "oversized-aba-slice",
                        remoteUrl = "https://cdn.example.invalid/aba-slice.mp4",
                        cacheDestination = qcm.cacheFile("oversized-aba-slice", "aba-slice.mp4"),
                        expectedSize = boundaryVideoSize,
                        fileName = "aba-slice.mp4",
                        cacheLimitBytes = quotaLimit,
                        cacheThreads = 1
                    ),
                    qcm,
                    limiter,
                    abaOpener
                ).use { abaSession ->
                    abaSession.applyUpstreamMetadata(boundaryVideoSize, true, null)
                    abaSession.attachReader(0L)
                    val abaRead1 = async(Dispatchers.IO) {
                        val b = ByteArray(65_536)
                        abaSession.readThroughSession(0L, b, 0, b.size, 65_536L)
                    }
                    awaitUntil(10_000L) { abaFirstEntered.get() }
                    abaRead1.cancel()
                    abaSession.detachReader()
                    abaSession.attachReader(0L)
                    val abaRead2 = async(Dispatchers.IO) {
                        val b = ByteArray(65_536)
                        val got = abaSession.readThroughSession(0L, b, 0, b.size, 65_536L)
                        assertEquals(65_536, got)
                        b
                    }
                    awaitUntil(10_000L) { abaSession.parkedWaiterCount >= 1 }
                    abaCancelGate.complete(Unit)
                    delay(20)
                    assertTrue(abaSession.hasInFlightTransferWork)
                    abaExitGate.complete(Unit)
                    val abaRecovered = withTimeout(10_000L) { abaRead2.await() }
                    assertEquals(periodicByte(0L, 17L, 3L), abaRecovered[0])
                    abaSession.detachReader()
                }
            } finally {
                abaCancelGate.complete(Unit)
                abaExitGate.complete(Unit)
            }

            // LocalStreamServer on oversized block pool MUST skip reader-less serveFromSessionCacheIfSatisfied and never truncate 206 on mid-response block eviction
            LocalStreamServer(limiter = limiter, opener = boundaryOpener).use { proxyServer ->
                val proxyOversizedUrl = proxyServer.registerSource(
                    StreamSourceRegistration(
                        token = "tok-oversized-proxy",
                        accountHash = "acctVid",
                        trackId = "oversized-proxy-video",
                        remoteUrl = "https://cdn.example.invalid/proxy-concert.mp4",
                        cacheDestination = qcm.cacheFile("oversized-proxy-video", "proxy-concert.mp4"),
                        expectedSize = boundaryVideoSize,
                        fileName = "proxy-concert.mp4",
                        cacheLimitBytes = quotaLimit,
                        cacheThreads = 3
                    ),
                    cacheManager = qcm
                )
                val twoBlocksBytes = 2 * 4 * 1024 * 1024
                val proxyBlock1File = File(qcm.sessionDir("oversized-proxy-video"), "block-000001.bin")

                openPausedRangeSocket(proxyOversizedUrl, "bytes=0-4194303", 4096).use { _ ->
                    val warmConn = (URL(proxyOversizedUrl).openConnection() as HttpURLConnection).apply {
                        setRequestProperty("Range", "bytes=0-${twoBlocksBytes - 1}")
                    }
                    assertEquals(206, warmConn.responseCode)
                    assertEquals(twoBlocksBytes, warmConn.inputStream.use { it.readBytes().size })
                    assertTrue(proxyBlock1File.isFile)

                    openPausedRangeSocket(proxyOversizedUrl, "bytes=0-${twoBlocksBytes - 1}", 32_768).use { c1Paused ->
                        assertTrue(c1Paused.headerText.startsWith("HTTP/1.1 206"))
                        assertTrue(c1Paused.headerText.lowercase().contains("content-length: $twoBlocksBytes"))
                        // Let c1Paused's server writer fill the loopback socket buffer inside block 0 and park before seeking ahead
                        delay(80)

                        for (blk in 2 until 10) {
                            val off = blk.toLong() * (4L * 1024 * 1024)
                            val conn = (URL(proxyOversizedUrl).openConnection() as HttpURLConnection).apply {
                                setRequestProperty("Range", "bytes=$off-${off + 65_535L}")
                            }
                            assertEquals(206, conn.responseCode)
                            val body = conn.inputStream.use { it.readBytes() }
                            assertEquals(65_536, body.size)
                            assertEquals(periodicByte(off, 19L, 5L), body[0])
                            assertEquals(periodicByte(off + 32_768L, 19L, 5L), body[32_768])
                            assertEquals(periodicByte(off + 65_535L, 19L, 5L), body[65_535])
                        }
                        assertFalse(proxyBlock1File.exists())

                        val c1FullBody = drainSocketRemaining(c1Paused)
                        assertEquals(twoBlocksBytes, c1FullBody.size)
                        assertEquals(periodicByte(0L, 19L, 5L), c1FullBody[0])
                        assertEquals(periodicByte(4_194_304L, 19L, 5L), c1FullBody[4_194_304])
                        assertEquals(periodicByte(6_291_456L, 19L, 5L), c1FullBody[6_291_456])
                        assertEquals(periodicByte((twoBlocksBytes - 1).toLong(), 19L, 5L), c1FullBody[twoBlocksBytes - 1])
                    }
                }
            }
            org.junit.Assert.assertNotNull("Oversized streaming video must NOT evict completed music cache", qcm.existingCachedFile("music-keep"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyMediaCacheSessionPromotionRaceLengthlessStreamStaleEvictionKeepAliveDrainAndOddLeases() = kotlinx.coroutines.runBlocking {
        val tempRoot = java.nio.file.Files.createTempDirectory("cloudtune-boost-kt").toFile()
        try {
            val limiter = GlobalTransferLimiter(12)

            // 1) Concurrent readThroughSessionBlocking + completion promotion race (zero ClosedChannelException)
            val raceAsset = ByteArray(1_572_864) { ((it * 31 + 7) and 0xFF).toByte() }
            val raceCm = CacheManager(File(tempRoot, "race-cache"))
            val raceOpener: UpstreamStreamOpener = { _, rangeHdr ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                val resolved = parsed?.resolve(raceAsset.size.toLong()) ?: (0L to (raceAsset.size - 1).toLong())
                val slice = raceAsset.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/${raceAsset.size}",
                        "content-length" to slice.size.toString()
                    ),
                    bodyStream = object : ByteArrayInputStream(slice) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            Thread.sleep(1L)
                            return super.read(b, off, minOf(len, 65_536))
                        }
                    },
                    totalSize = raceAsset.size.toLong(),
                    supportsRange = true
                )
            }
            val raceReg = StreamSourceRegistration(
                accountHash = "acctRace",
                trackId = "track-race",
                remoteUrl = "https://cdn.example.invalid/race.flac",
                cacheDestination = raceCm.cacheFile("track-race", "race.flac"),
                expectedSize = raceAsset.size.toLong(),
                fileName = "race.flac",
                cacheLimitBytes = 64L * 1024 * 1024,
                cacheThreads = 6
            )
            MediaCacheSession(raceReg, raceCm, limiter, raceOpener).use { session ->
                val readerResults = (0 until 4).map {
                    async(Dispatchers.IO) {
                        session.attachReader(0L)
                        try {
                            val out = java.io.ByteArrayOutputStream(raceAsset.size)
                            val buf = ByteArray(32_768)
                            var off = 0L
                            while (off < raceAsset.size.toLong()) {
                                val n = session.readThroughSessionBlocking(off, buf, 0, buf.size, raceAsset.size.toLong())
                                if (n < 0) break
                                out.write(buf, 0, n)
                                off += n.toLong()
                            }
                            out.toByteArray()
                        } finally {
                            session.detachReader()
                        }
                    }
                }
                for (deferred in readerResults) {
                    assertArrayEquals(raceAsset, deferred.await())
                }
                awaitUntil { raceCm.existingCachedFile("track-race") != null }
                assertArrayEquals(raceAsset, raceCm.existingCachedFile("track-race")!!.readBytes())
                val checkPostPromo = ByteArray(4096)
                val postN = session.readCachedImmediate(524_288L, checkPostPromo, 0, checkPostPromo.size)
                assertEquals(4096, postN)
                assertArrayEquals(raceAsset.copyOfRange(524_288, 524_288 + 4096), checkPostPromo)
            }

            // 2) Unknown-length (no Content-Length) 200 OK EOF wakes reader & promotes to CacheManager
            val unkAsset = ByteArray(180_000) { ((it * 19 + 5) and 0xFF).toByte() }
            val unkCm = CacheManager(File(tempRoot, "unk-cache"))
            val unkOpener: UpstreamStreamOpener = { _, _ ->
                OpenedUpstreamStream(
                    statusCode = 200,
                    headers = emptyMap(),
                    bodyStream = object : ByteArrayInputStream(unkAsset) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            Thread.sleep(2L)
                            return super.read(b, off, minOf(len, 45_000))
                        }
                    },
                    totalSize = null,
                    supportsRange = false
                )
            }
            val unkReg = StreamSourceRegistration(
                accountHash = "acctUnk",
                trackId = "track-unk",
                remoteUrl = "https://cdn.example.invalid/live.mp3",
                cacheDestination = unkCm.cacheFile("track-unk", "live.mp3"),
                expectedSize = 0L,
                fileName = "live.mp3",
                cacheLimitBytes = 64L * 1024 * 1024,
                cacheThreads = 2
            )
            MediaCacheSession(unkReg, unkCm, limiter, unkOpener).use { unkSession ->
                unkSession.attachReader(0L)
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(65_536)
                var cur = 0L
                while (true) {
                    val n = unkSession.readThroughSession(cur, buf, 0, buf.size)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    cur += n.toLong()
                }
                unkSession.detachReader()
                assertArrayEquals(unkAsset, out.toByteArray())
                awaitUntil { unkCm.existingCachedFile("track-unk") != null }
                assertArrayEquals(unkAsset, unkCm.existingCachedFile("track-unk")!!.readBytes())
            }

            // 3) Stale MediaCacheSession recovery after CacheManager evicts .sessions/<trackId>/
            val staleCm = CacheManager(File(tempRoot, "stale-cache"))
            LocalStreamServer(limiter = limiter, opener = raceOpener).use { srv ->
                val staleReg = StreamSourceRegistration(
                    token = "tok-stale",
                    accountHash = "acctStale",
                    trackId = "track-stale",
                    remoteUrl = "https://cdn.example.invalid/stale.flac",
                    cacheDestination = staleCm.cacheFile("track-stale", "stale.flac"),
                    expectedSize = raceAsset.size.toLong(),
                    fileName = "stale.flac",
                    cacheLimitBytes = 2L * 1024 * 1024,
                    cacheThreads = 2
                )
                val s1 = srv.obtainOrCreateSession(staleReg, staleCm)
                val dummyChunk = ByteArray(65_536) { 0x33 }
                s1.recordDirectStreamChunk(dummyChunk, 0, dummyChunk.size, 0L)
                staleCm.markSessionInactive("track-stale", 65_536L)
                staleCm.reserveSessionBytes("evictor", 2L * 1024 * 1024, 2L * 1024 * 1024, countsTowardQuota = true)
                assertFalse("Evicted session must report invalid backing on disk", s1.hasValidBackingOnDisk)
                val s2 = srv.obtainOrCreateSession(staleReg, staleCm)
                assertTrue("LocalStreamServer must replace stale session after eviction", s2 !== s1)
                assertTrue(s1.isSessionRevoked)
                assertTrue(s2.hasValidBackingOnDisk)
            }

            // 4) HttpUrlConnectionStreamOpener <= 32 KiB residual drain before close preserves HTTP/1.1 Keep-Alive socket reuse
            val acceptedSockets = java.util.concurrent.atomic.AtomicInteger(0)
            val kaPayload = ByteArray(48_000) { (it and 0xFF).toByte() }
            java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1")).use { kaServer ->
                val kaThread = Thread {
                    while (!kaServer.isClosed) {
                        val sock = runCatching { kaServer.accept() }.getOrNull() ?: break
                        acceptedSockets.incrementAndGet()
                        Thread {
                            runCatching {
                                sock.use { s ->
                                    val inp = s.getInputStream()
                                    val out = s.getOutputStream()
                                    while (true) {
                                        // Read HTTP request header up to \r\n\r\n
                                        var state = 0
                                        var sawByte = false
                                        while (state < 4) {
                                            val b = runCatching { inp.read() }.getOrDefault(-1)
                                            if (b < 0) return@use
                                            sawByte = true
                                            state = when {
                                                (state == 0 || state == 2) && b == '\r'.code -> state + 1
                                                (state == 1 || state == 3) && b == '\n'.code -> state + 1
                                                b == '\r'.code -> 1
                                                else -> 0
                                            }
                                        }
                                        if (!sawByte) break
                                        val hdr = "HTTP/1.1 200 OK\r\nContent-Length: ${kaPayload.size}\r\nConnection: keep-alive\r\n\r\n"
                                        out.write(hdr.toByteArray())
                                        out.write(kaPayload)
                                        out.flush()
                                    }
                                }
                            }
                        }.apply { isDaemon = true; start() }
                    }
                }.apply { isDaemon = true; start() }
                val kaPool = okhttp3.ConnectionPool(4, 30L, java.util.concurrent.TimeUnit.SECONDS)
                val kaClient = CloudTuneHttp.mediaClient.newBuilder().connectionPool(kaPool).build()
                val kaOpener = OkHttpUpstreamStreamOpener(client = kaClient, evictPoolOnClose = true)
                try {
                    val targetUrl = "http://127.0.0.1:${kaServer.localPort}/keepalive.bin"
                    val firstOpen = kaOpener.open(targetUrl, null)
                    val partialRead = ByteArray(24_000) // Leaves 24,000 bytes (<= 32 KiB) unread!
                    var got = 0
                    while (got < partialRead.size) {
                        val r = firstOpen.bodyStream.read(partialRead, got, partialRead.size - got)
                        if (r <= 0) break
                        got += r
                    }
                    assertEquals(24_000, got)
                    firstOpen.bodyStream.close()
                    firstOpen.onClose()

                    val secondOpen = kaOpener.open(targetUrl, null)
                    val fullSecond = secondOpen.bodyStream.use { it.readBytes() }
                    secondOpen.onClose()
                    assertArrayEquals(kaPayload, fullSecond)
                    assertEquals("<= 32 KiB early close must drain and reuse single Keep-Alive TCP socket", 1, acceptedSockets.get())
                } finally {
                    kaOpener.close()
                    kaServer.close()
                    kaThread.join(1000L)
                }
            }

            // 5) Odd-size (3_145_731 B) TransferEngine dynamic lease work-stealing
            val oddAsset = ByteArray(3_145_731) { ((it * 43 + 9) and 0xFF).toByte() }
            val oddOpener: UpstreamStreamOpener = { _, rangeHdr ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                val resolved = parsed?.resolve(oddAsset.size.toLong()) ?: (0L to (oddAsset.size - 1).toLong())
                val slice = oddAsset.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/${oddAsset.size}",
                        "content-length" to slice.size.toString()
                    ),
                    bodyStream = ByteArrayInputStream(slice),
                    totalSize = oddAsset.size.toLong(),
                    supportsRange = true
                )
            }
            val oddExportDir = File(tempRoot, "odd-exported").apply { mkdirs() }
            val oddStagingDir = File(tempRoot, "odd-staging").apply { mkdirs() }
            val oddManifestsFile = File(tempRoot, "odd-transfers.json")
            val oddEngine = TransferEngine(limiter = limiter, opener = oddOpener) { "https://cdn.example.invalid/odd.flac" }
            val oddExporter = StagedFileExporter { stagedFile, relativeSubpath, _, _ ->
                val dest = File(oddExportDir, relativeSubpath)
                dest.parentFile?.mkdirs()
                stagedFile.copyTo(dest, overwrite = true)
                dest.absolutePath
            }
            oddEngine.enqueueExportDownloads(
                accountId = "acct-odd",
                items = listOf(
                    ExportDownloadItem(
                        track = TrackSummary(id = "odd-1", name = "odd.flac", folderPath = "/Music", sizeBytes = oddAsset.size.toLong()),
                        relativeSubpath = "odd.flac"
                    )
                ),
                parallelThreads = 6,
                exportTreeUri = null,
                stagingRootDir = oddStagingDir,
                manifestsFile = oddManifestsFile,
                exporter = oddExporter
            )
            val oddDest = File(oddExportDir, "odd.flac")
            awaitUntil { oddDest.isFile && oddDest.length() == oddAsset.size.toLong() }
            assertArrayEquals(oddAsset, oddDest.readBytes())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyStorageEpochIsolationSizeConflictDirectClLessSparseQuotaOversizedIdlePrefetchAndOrphanRevoke() = kotlinx.coroutines.runBlocking {
        val tempRoot = java.nio.file.Files.createTempDirectory("cloudtune-fix10-kt").toFile()
        try {
            val limiter = GlobalTransferLimiter(8)

            // 1) Storage epoch isolation: stale v1 slice paused mid-body MUST NOT corrupt v2 after ETag reset
            val v1Bytes = ByteArray(1_200_000) { 0x11 }
            val v2Bytes = ByteArray(1_200_000) { ((it * 37 + 13) and 0xFF).toByte() }
            val useV2 = java.util.concurrent.atomic.AtomicBoolean(false)
            val v1PausedLatch = java.util.concurrent.CountDownLatch(1)
            val releaseV1Latch = java.util.concurrent.CountDownLatch(1)
            val epochCm = CacheManager(File(tempRoot, "epoch-cache"))
            val epochOpener: UpstreamStreamOpener = { _, rangeHdr ->
                val isV2 = useV2.get()
                val src = if (isV2) v2Bytes else v1Bytes
                val etag = if (isV2) "\"v2\"" else "\"v1\""
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                val resolved = parsed?.resolve(src.size.toLong()) ?: (0L to (src.size - 1).toLong())
                val slice = src.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                val stream = if (!isV2 && resolved.first == 0L && slice.size > 1) {
                    object : java.io.InputStream() {
                        private var pos = 0
                        private var pausedOnce = false
                        override fun read(): Int {
                            val one = ByteArray(1)
                            val n = read(one, 0, 1)
                            return if (n == 1) (one[0].toInt() and 0xFF) else -1
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos >= slice.size) return -1
                            if (pos >= 65_536 && !pausedOnce) {
                                pausedOnce = true
                                v1PausedLatch.countDown()
                                releaseV1Latch.await(15L, java.util.concurrent.TimeUnit.SECONDS)
                            }
                            val cap = if (!pausedOnce) minOf(len, 65_536 - pos) else minOf(len, slice.size - pos)
                            System.arraycopy(slice, pos, b, off, cap)
                            pos += cap
                            return cap
                        }
                    }
                } else {
                    ByteArrayInputStream(slice)
                }
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/${src.size}",
                        "content-length" to slice.size.toString(),
                        "etag" to etag
                    ),
                    bodyStream = stream,
                    totalSize = src.size.toLong(),
                    supportsRange = true,
                    validator = AssetVersionValidator(etag, null)
                )
            }
            val epochReg = StreamSourceRegistration(
                accountHash = "acctEpoch",
                trackId = "track-epoch",
                remoteUrl = "https://cdn.example.invalid/epoch.flac",
                cacheDestination = epochCm.cacheFile("track-epoch", "epoch.flac"),
                expectedSize = v2Bytes.size.toLong(),
                fileName = "epoch.flac",
                cacheLimitBytes = 64L * 1024 * 1024,
                cacheThreads = 1
            )
            MediaCacheSession(epochReg, epochCm, limiter, epochOpener).use { sess ->
                sess.attachReader(0L)
                val headBuf = ByteArray(65_536)
                assertEquals(65_536, sess.readThroughSession(0L, headBuf, 0, headBuf.size))
                assertTrue(v1PausedLatch.await(10L, java.util.concurrent.TimeUnit.SECONDS))
                val oldEpoch = sess.currentStorageEpoch
                useV2.set(true)
                val midBuf = ByteArray(65_536)
                assertEquals(65_536, sess.readThroughSession(600_000L, midBuf, 0, midBuf.size))
                assertArrayEquals(v2Bytes.copyOfRange(600_000, 665_536), midBuf)
                assertTrue(sess.currentStorageEpoch > oldEpoch)
                val threwStale = runCatching {
                    sess.recordDirectStreamChunk(ByteArray(4096) { 0x7E }, 0, 4096, 200_000L, oldEpoch)
                }.isFailure
                assertTrue("Stale epoch chunk write must throw", threwStale)
                assertFalse(sess.hasCachedSpan(200_000L, 204_096L))
                releaseV1Latch.countDown()
                val fullOut = java.io.ByteArrayOutputStream(v2Bytes.size)
                val readChunk = ByteArray(131_072)
                var cur = 0L
                while (cur < v2Bytes.size.toLong()) {
                    val n = sess.readThroughSession(cur, readChunk, 0, readChunk.size)
                    if (n < 0) break
                    fullOut.write(readChunk, 0, n)
                    cur += n.toLong()
                }
                sess.detachReader()
                assertArrayEquals(v2Bytes, fullOut.toByteArray())
                awaitUntil { epochCm.existingCachedFile("track-epoch") != null }
                assertArrayEquals(v2Bytes, epochCm.existingCachedFile("track-epoch")!!.readBytes())
            }

            // 2) Persisted resume & updateRegistration with conflicting expectedSize resets stale intervals and re-probes
            val chgCm = CacheManager(File(tempRoot, "chg-cache"))
            val chgDir = chgCm.markSessionActive("track-chg", countsTowardQuota = true).apply { mkdirs() }
            File(chgDir, "payload.part").writeBytes(ByteArray(131_072) { 0x45 })
            File(chgDir, "session.json").writeText(
                """{"trackId":"track-chg","fileName":"chg.flac","totalSize":1100000,"supportsRange":true,"etag":"\"v-old\"","countsTowardQuota":true,"isOversizedBlockPool":false,"intervals":[{"start":0,"endExclusive":131072}]}""",
                Charsets.UTF_8
            )
            val newAsset = ByteArray(1_350_000) { ((it * 23 + 5) and 0xFF).toByte() }
            val probeCalls = AtomicInteger(0)
            val chgOpener: UpstreamStreamOpener = { _, rangeHdr ->
                if (rangeHdr == "bytes=0-0") probeCalls.incrementAndGet()
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                val resolved = parsed?.resolve(newAsset.size.toLong()) ?: (0L to (newAsset.size - 1).toLong())
                val slice = newAsset.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/${newAsset.size}",
                        "content-length" to slice.size.toString(),
                        "etag" to "\"v-new\""
                    ),
                    bodyStream = ByteArrayInputStream(slice),
                    totalSize = newAsset.size.toLong(),
                    supportsRange = true,
                    validator = AssetVersionValidator("\"v-new\"", null)
                )
            }
            val chgReg = StreamSourceRegistration(
                accountHash = "acctChg",
                trackId = "track-chg",
                remoteUrl = "https://cdn.example.invalid/chg-v2.flac",
                cacheDestination = chgCm.cacheFile("track-chg", "chg.flac"),
                expectedSize = newAsset.size.toLong(),
                fileName = "chg.flac",
                cacheLimitBytes = 64L * 1024 * 1024,
                cacheThreads = 4
            )
            MediaCacheSession(chgReg, chgCm, limiter, chgOpener).use { chgSess ->
                assertTrue(chgSess.currentCoveredIntervals().isEmpty)
                assertNull(chgSess.knownTotalSize)
                chgSess.ensureMetadataProbed()
                assertEquals(1, probeCalls.get())
                assertEquals(newAsset.size.toLong(), chgSess.knownTotalSize)
                chgSess.recordDirectStreamChunk(ByteArray(16_384) { 0x33 }, 0, 16_384, 0L, chgSess.currentStorageEpoch)
                assertFalse(chgSess.currentCoveredIntervals().isEmpty)
                chgSess.updateRegistration(chgReg.copy(expectedSize = 1_600_000L))
                assertTrue(chgSess.currentCoveredIntervals().isEmpty)
                assertNull(chgSess.knownTotalSize)
                assertNull(chgSess.knownSupportsRange)
            }

            // 3) LocalStreamServer direct 200 OK without Content-Length omits Content-Length and delivers exact body when expectedSize != actual
            val actualDirect = ByteArray(74_500) { ((it * 11 + 3) and 0xFF).toByte() }
            val clLessOpener: UpstreamStreamOpener = { _, _ ->
                OpenedUpstreamStream(
                    statusCode = 200,
                    headers = emptyMap(),
                    bodyStream = ByteArrayInputStream(actualDirect),
                    totalSize = null,
                    supportsRange = false
                )
            }
            val clLessCm = CacheManager(File(tempRoot, "clless-cache"))
            LocalStreamServer(limiter = limiter, opener = clLessOpener).use { srv ->
                val urlStr = srv.registerSource(
                    StreamSourceRegistration(
                        token = "tok-clless",
                        accountHash = "acctCl",
                        trackId = "track-clless",
                        remoteUrl = "https://cdn.example.invalid/clless.mp3",
                        cacheDestination = clLessCm.cacheFile("track-clless", "clless.mp3"),
                        expectedSize = 120_000L,
                        fileName = "clless.mp3",
                        cacheLimitBytes = 64L * 1024 * 1024,
                        cacheThreads = 2
                    ),
                    clLessCm
                )
                val u = java.net.URI(urlStr)
                java.net.Socket("127.0.0.1", u.port).use { sock ->
                    sock.getOutputStream().write("GET ${u.rawPath} HTTP/1.1\r\nHost: 127.0.0.1:${u.port}\r\n\r\n".toByteArray())
                    sock.getOutputStream().flush()
                    val rawBytes = sock.getInputStream().readBytes()
                    val rawStr = String(rawBytes, 0, minOf(rawBytes.size, 512), Charsets.ISO_8859_1)
                    val sepIdx = rawStr.indexOf("\r\n\r\n")
                    assertTrue(sepIdx > 0)
                    val hdrLower = rawStr.substring(0, sepIdx).lowercase(java.util.Locale.US)
                    assertTrue(hdrLower.contains("200 ok"))
                    assertFalse("Content-Length must be omitted when upstream 200 OK has no Content-Length", hdrLower.contains("content-length:"))
                    val bodyBytes = rawBytes.copyOfRange(sepIdx + 4, rawBytes.size)
                    assertArrayEquals(actualDirect, bodyBytes)
                }
            }

            // 4) Sparse payload.part restart scan charges intervals.totalCoveredBytes + purges idle oversized video pool
            val sparseDirRoot = File(tempRoot, "sparse-cache")
            run {
                val cmInit = CacheManager(sparseDirRoot)
                val songFile = cmInit.cacheFile("keep-song", "keep.flac").apply {
                    parentFile?.mkdirs()
                    writeBytes(ByteArray(2_000_000) { 0x5A })
                }
                cmInit.recordCompletedFile("keep-song", songFile, 2_000_000L, 10L * 1024 * 1024)

                val spSess = cmInit.markSessionActive("sparse-m4a", countsTowardQuota = true).apply { mkdirs() }
                java.io.RandomAccessFile(File(spSess, "payload.part"), "rw").use { raf ->
                    raf.write(ByteArray(65_536) { 0x21 })
                    raf.seek(30L * 1024 * 1024)
                    raf.write(ByteArray(65_536) { 0x22 })
                }
                val tailStart = 30L * 1024 * 1024
                File(spSess, "session.json").writeText(
                    """{"trackId":"sparse-m4a","fileName":"sparse.m4a","countsTowardQuota":true,"isOversizedBlockPool":false,"intervals":[{"start":0,"endExclusive":65536},{"start":$tailStart,"endExclusive":${tailStart + 65_536}}]}""",
                    Charsets.UTF_8
                )

                val overSess = cmInit.markSessionActive("idle-big-vid", countsTowardQuota = false).apply { mkdirs() }
                File(overSess, "block-000000.bin").writeBytes(ByteArray(262_144) { 0x33 })
                File(overSess, "session.json").writeText(
                    """{"trackId":"idle-big-vid","fileName":"movie.mp4","countsTowardQuota":false,"isOversizedBlockPool":true,"intervals":[{"start":0,"endExclusive":262144}]}""",
                    Charsets.UTF_8
                )
            }
            val restartedCm = CacheManager(sparseDirRoot)
            assertEquals(2_000_000L + 131_072L, restartedCm.usageBytes())
            assertFalse(restartedCm.sessionDir("idle-big-vid").exists())
            restartedCm.pruneToLimit(8L * 1024 * 1024)
            org.junit.Assert.assertNotNull(restartedCm.existingCachedFile("keep-song"))

            // 5) Oversized video detachReader preserves blocks during brief reconnect grace window (reusable on re-attach),
            // then purges blocks & session dir once grace expires; prefetch deactivates on completion & reactivates on attachReader
            MediaCacheSession(
                StreamSourceRegistration(
                    accountHash = "acctVid2",
                    trackId = "live-big-vid",
                    remoteUrl = "https://cdn.example.invalid/live.mp4",
                    cacheDestination = restartedCm.cacheFile("live-big-vid", "live.mp4"),
                    expectedSize = 40L * 1024 * 1024,
                    fileName = "live.mp4",
                    cacheLimitBytes = 16L * 1024 * 1024,
                    cacheThreads = 2
                ),
                restartedCm,
                limiter,
                chgOpener,
                oversizedIdleGraceMs = 120L
            ).use { vidSess ->
                vidSess.attachReader(0L)
                val vbuf = ByteArray(65_536)
                assertTrue(vidSess.readThroughSession(0L, vbuf, 0, vbuf.size, 65_536L) > 0)
                assertTrue(vidSess.residentOversizedBlockCount >= 1)
                vidSess.detachReader()
                // Brief reconnect grace preserves blocks on immediate re-attach
                assertTrue(vidSess.residentOversizedBlockCount >= 1)
                vidSess.attachReader(0L)
                assertTrue(vidSess.residentOversizedBlockCount >= 1)
                vidSess.detachReader()
                val liveVidDir = restartedCm.sessionDir("live-big-vid")
                val deadlineNs = System.nanoTime() + 5_000_000_000L
                while ((vidSess.residentOversizedBlockCount > 0 || liveVidDir.exists()) && System.nanoTime() < deadlineNs) {
                    delay(15L)
                }
                assertEquals(0, vidSess.residentOversizedBlockCount)
                assertFalse(liveVidDir.exists())
            }

            val pfTotal = 28L * 1024 * 1024
            val pfOpener: UpstreamStreamOpener = { _, rangeHdr ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                val resolved = parsed?.resolve(pfTotal) ?: (0L to (pfTotal - 1L))
                val len = (resolved.second - resolved.first + 1L).toInt()
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/$pfTotal",
                        "content-length" to len.toString()
                    ),
                    bodyStream = ByteArrayInputStream(ByteArray(len) { 0x44 }),
                    totalSize = pfTotal,
                    supportsRange = true
                )
            }
            val pfCm = CacheManager(File(tempRoot, "pf-cache"))
            val pfKeep = pfCm.cacheFile("pf-keep", "keep.flac").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(4_000_000) { 0x66 })
            }
            pfCm.recordCompletedFile("pf-keep", pfKeep, 4_000_000L, 32L * 1024 * 1024)
            MediaCacheSession(
                StreamSourceRegistration(
                    accountHash = "acctPf",
                    trackId = "pf-skipped",
                    remoteUrl = "https://cdn.example.invalid/pf.flac",
                    cacheDestination = pfCm.cacheFile("pf-skipped", "pf.flac"),
                    expectedSize = pfTotal,
                    fileName = "pf.flac",
                    cacheLimitBytes = 32L * 1024 * 1024,
                    cacheThreads = 2
                ),
                pfCm,
                limiter,
                pfOpener
            ).use { pfSess ->
                pfSess.startNextTrackPrefetch()
                assertFalse("Completed prefetch with 0 readers must mark session inactive", pfCm.isSessionActive("pf-skipped"))
                pfSess.attachReader(0L)
                assertTrue("attachReader must reactivate session", pfCm.isSessionActive("pf-skipped"))
                pfSess.detachReader()
                assertFalse(pfCm.isSessionActive("pf-skipped"))
                pfCm.pruneToLimit(6L * 1024 * 1024)
                org.junit.Assert.assertNotNull("Completed song must survive eviction of skipped prefetch", pfCm.existingCachedFile("pf-keep"))
                assertFalse(pfCm.hasIncompleteSession("pf-skipped"))
            }

            // 6) LocalStreamServer registerInProcessSource & registerSource revoke orphaned MediaCacheSession on source cap eviction
            val orphanCm = CacheManager(File(tempRoot, "orphan-cache"))
            LocalStreamServer(limiter = limiter, opener = pfOpener, maxRegisteredSources = 2).use { srv ->
                val reg1 = StreamSourceRegistration(
                    token = "tok-1",
                    accountHash = "acctOrph",
                    trackId = "track-orph-1",
                    remoteUrl = "https://cdn.example.invalid/o1.flac",
                    cacheDestination = orphanCm.cacheFile("track-orph-1", "o1.flac"),
                    expectedSize = pfTotal,
                    fileName = "o1.flac",
                    cacheLimitBytes = 32L * 1024 * 1024,
                    cacheThreads = 2
                )
                srv.registerInProcessSource(reg1, orphanCm)
                val orphSess1 = srv.obtainOrCreateSession(reg1, orphanCm)
                assertTrue(orphanCm.isSessionActive("track-orph-1"))

                val reg2 = reg1.copy(token = "tok-2", trackId = "track-orph-2", cacheDestination = orphanCm.cacheFile("track-orph-2", "o2.flac"))
                srv.registerSource(reg2, orphanCm)
                val orphSess2 = srv.obtainOrCreateSession(reg2, orphanCm)
                assertTrue(orphanCm.isSessionActive("track-orph-2"))

                val reg3 = reg1.copy(token = "tok-3", trackId = "track-orph-3", cacheDestination = orphanCm.cacheFile("track-orph-3", "o3.flac"))
                srv.registerInProcessSource(reg3, orphanCm)
                assertTrue("Orphaned session evicted by registerInProcessSource must be revoked", orphSess1.isSessionRevoked)
                assertFalse("Revoked orphaned session must be marked inactive in CacheManager", orphanCm.isSessionActive("track-orph-1"))

                val reg4 = reg1.copy(token = "tok-4", trackId = "track-orph-4", cacheDestination = orphanCm.cacheFile("track-orph-4", "o4.flac"))
                srv.registerSource(reg4, orphanCm)
                assertTrue("Orphaned session evicted by registerSource must be revoked", orphSess2.isSessionRevoked)
                assertFalse("Revoked orphaned session must be marked inactive in CacheManager", orphanCm.isSessionActive("track-orph-2"))

                // Overwriting an existing token with a different trackId must also revoke the overwritten orphaned session
                val orphSess4 = srv.obtainOrCreateSession(reg4, orphanCm)
                assertTrue(orphanCm.isSessionActive("track-orph-4"))
                val reg4Overwrite = reg4.copy(trackId = "track-orph-5", cacheDestination = orphanCm.cacheFile("track-orph-5", "o5.flac"))
                srv.registerSource(reg4Overwrite, orphanCm)
                assertTrue("Overwritten token's orphaned session must be revoked", orphSess4.isSessionRevoked)
                assertFalse(orphanCm.isSessionActive("track-orph-4"))
            }

            // 7) Recreated session after high transitionSeq still deactivates cleanly, shrinking totalSize wakes parked coroutine waiters, and ETag-less reconnect length mutation aborts splicing
            val pfRecreatedReg = StreamSourceRegistration(
                accountHash = "acctPf",
                trackId = "pf-recreated",
                remoteUrl = "https://cdn.example.invalid/pf-re.flac",
                cacheDestination = pfCm.cacheFile("pf-recreated", "pf-re.flac"),
                expectedSize = pfTotal,
                fileName = "pf-re.flac",
                cacheLimitBytes = 32L * 1024 * 1024,
                cacheThreads = 2
            )
            MediaCacheSession(pfRecreatedReg, pfCm, limiter, pfOpener).use { gen1 ->
                gen1.startNextTrackPrefetch()
                gen1.attachReader(0L)
                gen1.detachReader()
                gen1.attachReader(0L)
                gen1.detachReader()
            }
            assertTrue(pfCm.hasIncompleteSession("pf-recreated"))
            assertFalse(pfCm.isSessionActive("pf-recreated"))
            MediaCacheSession(pfRecreatedReg, pfCm, limiter, pfOpener).use { gen2 ->
                gen2.startNextTrackPrefetch()
                assertFalse("Second-generation session must still deactivate cleanly after prefetch", pfCm.isSessionActive("pf-recreated"))
            }

            val probeGate = java.util.concurrent.CountDownLatch(1)
            val shortAsset = ByteArray(400_000) { 0x3C }
            val shortWakeOpener: UpstreamStreamOpener = { _, rangeHdr ->
                probeGate.await(15L, java.util.concurrent.TimeUnit.SECONDS)
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                val resolved = parsed?.resolve(shortAsset.size.toLong())
                if (resolved == null) {
                    OpenedUpstreamStream(416, mapOf("content-range" to "bytes */${shortAsset.size}"), ByteArrayInputStream(ByteArray(0)))
                } else {
                    val slice = shortAsset.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                    OpenedUpstreamStream(
                        statusCode = 206,
                        headers = mapOf(
                            "content-range" to "bytes ${resolved.first}-${resolved.second}/${shortAsset.size}",
                            "content-length" to slice.size.toString()
                        ),
                        bodyStream = ByteArrayInputStream(slice),
                        totalSize = shortAsset.size.toLong(),
                        supportsRange = true
                    )
                }
            }
            MediaCacheSession(
                StreamSourceRegistration(
                    accountHash = "acctShort",
                    trackId = "track-short-wake",
                    remoteUrl = "https://cdn.example.invalid/short.flac",
                    cacheDestination = pfCm.cacheFile("track-short-wake", "short.flac"),
                    expectedSize = 0L,
                    fileName = "short.flac",
                    cacheLimitBytes = 32L * 1024 * 1024,
                    cacheThreads = 2
                ),
                pfCm,
                limiter,
                shortWakeOpener
            ).use { shortSess ->
                shortSess.attachReader(600_000L)
                val waiterDeferred = async {
                    shortSess.readThroughSession(600_000L, ByteArray(4096), 0, 4096)
                }
                delay(25L)
                probeGate.countDown()
                shortSess.ensureMetadataProbed()
                assertEquals(-1, withTimeout(10_000L) { waiterDeferred.await() })
                shortSess.detachReader()
            }

            val v1Direct = ByteArray(80_000) { 0x1A }
            val v2Direct = ByteArray(90_000) { 0x2B }
            val mutateCalls = AtomicInteger(0)
            val mutateNoEtagOpener: UpstreamStreamOpener = { _, rangeHdr ->
                val c = mutateCalls.incrementAndGet()
                if (c == 1 && rangeHdr == null) {
                    OpenedUpstreamStream(
                        statusCode = 200,
                        headers = mapOf("content-length" to v1Direct.size.toString()),
                        bodyStream = object : java.io.InputStream() {
                            private var pos = 0
                            override fun read(): Int {
                                val one = ByteArray(1)
                                val n = read(one, 0, 1)
                                return if (n == 1) (one[0].toInt() and 0xFF) else -1
                            }
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (pos >= 32_768) throw java.io.IOException("dropped mid-stream")
                                val take = minOf(len, 32_768 - pos)
                                System.arraycopy(v1Direct, pos, b, off, take)
                                pos += take
                                return take
                            }
                        },
                        totalSize = v1Direct.size.toLong(),
                        supportsRange = true
                    )
                } else {
                    val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                    val resolved = parsed?.resolve(v2Direct.size.toLong()) ?: (0L to (v2Direct.size - 1).toLong())
                    val slice = v2Direct.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                    OpenedUpstreamStream(
                        statusCode = 206,
                        headers = mapOf(
                            "content-range" to "bytes ${resolved.first}-${resolved.second}/${v2Direct.size}",
                            "content-length" to slice.size.toString()
                        ),
                        bodyStream = ByteArrayInputStream(slice),
                        totalSize = v2Direct.size.toLong(),
                        supportsRange = true
                    )
                }
            }
            LocalStreamServer(limiter = limiter, opener = mutateNoEtagOpener).use { srv ->
                val mutUrl = srv.registerSource(
                    StreamSourceRegistration(
                        token = "tok-mutate",
                        accountHash = "acctMut",
                        trackId = "track-mutate",
                        remoteUrl = "https://cdn.example.invalid/mutate.mp3",
                        cacheDestination = pfCm.cacheFile("track-mutate", "mutate.mp3"),
                        expectedSize = 80_000L,
                        fileName = "mutate.mp3",
                        cacheLimitBytes = 32L * 1024 * 1024,
                        cacheThreads = 2
                    ),
                    pfCm
                )
                val u = java.net.URI(mutUrl)
                java.net.Socket("127.0.0.1", u.port).use { sock ->
                    sock.getOutputStream().write("GET ${u.rawPath} HTTP/1.1\r\nHost: 127.0.0.1:${u.port}\r\n\r\n".toByteArray())
                    sock.getOutputStream().flush()
                    val rawBytes = sock.getInputStream().readBytes()
                    val rawStr = String(rawBytes, 0, minOf(rawBytes.size, 512), Charsets.ISO_8859_1)
                    val sepIdx = rawStr.indexOf("\r\n\r\n")
                    assertTrue(sepIdx > 0)
                    val bodyBytes = rawBytes.copyOfRange(sepIdx + 4, rawBytes.size)
                    assertArrayEquals(v1Direct.copyOfRange(0, 32_768), bodyBytes)
                    assertFalse("v2 bytes must never be spliced onto v1 response", bodyBytes.any { it == 0x2B.toByte() })
                }
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyLimiterHandoffCancelRapidFiveTrackSwitchExport403SurvivalAndHttp200CancelGuard() = runBlocking {
        // 1) Single-slot GlobalTransferLimiter handoff-window cancellation MUST NEVER leak permits
        val oneSlotLimiter = GlobalTransferLimiter(maxPermits = 1)
        repeat(60) { iter ->
            val p0 = oneSlotLimiter.acquire(TransferPriority.ACTIVE_STREAM_WINDOW)
            val waiterEntered = CompletableDeferred<Unit>()
            val waiter1 = async(Dispatchers.Default) {
                waiterEntered.complete(Unit)
                oneSlotLimiter.withPermit(TransferPriority.ACTIVE_STREAM_WINDOW) {
                    delay(5L)
                }
            }
            waiterEntered.await()
            delay(2L)
            // Race release() and waiter1.cancel() concurrently on separate threads to hit handoff window
            val releaser = async(Dispatchers.IO) { oneSlotLimiter.release(p0) }
            waiter1.cancel()
            releaser.await()
            runCatching { waiter1.await() }

            // Subsequent waiter2 MUST acquire without deadlock, and activePermits MUST return to 0
            withTimeout(10_000L) {
                oneSlotLimiter.withPermit(TransferPriority.ACTIVE_STREAM_WINDOW) {
                    assertEquals("Iter $iter activePermits inside permit", 1, oneSlotLimiter.activePermits)
                }
            }
            assertEquals("Iter $iter leaked permit!", 0, oneSlotLimiter.activePermits)
        }

        // 2) Controlled blocked upstream: 5 rapid track switches -> 6th track + concurrent t1 USER_EXPORT_DOWNLOAD surviving 403 refresh
        val tempDir = Files.createTempDirectory("cloudtune-rapid-storm").toFile()
        val fullSize = 1_048_576 // 1 MiB per track
        val trackPayloads = (1..6).associate { idx ->
            "trk-$idx" to ByteArray(fullSize) { pos -> ((pos * 17 + idx * 31) and 0xFF).toByte() }
        }
        val openedConns = ConcurrentHashMap<String, AtomicInteger>()
        val closedConns = ConcurrentHashMap<String, AtomicInteger>()
        val activeServerHandlers = AtomicInteger(0)
        val readBytesByTrack = ConcurrentHashMap<String, AtomicLong>()
        val bothStale403Arrived = java.util.concurrent.CountDownLatch(2)
        val refreshEntered = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        val unblockSlowTracks = CompletableDeferred<Unit>()

        val upstreamServer = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val upstreamAcceptThread = Thread {
            while (!upstreamServer.isClosed) {
                val client = runCatching { upstreamServer.accept() }.getOrNull() ?: break
                activeServerHandlers.incrementAndGet()
                Thread {
                    var currentTrackKey = "unknown"
                    var countedOpen = false
                    try {
                        runCatching {
                            client.use { sock ->
                                val rdr = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                                val reqLine = rdr.readLine() ?: return@use
                                val path = reqLine.split(' ').getOrNull(1).orEmpty()
                                var rangeHdr: String? = null
                                while (true) {
                                    val line = rdr.readLine() ?: break
                                    if (line.isEmpty()) break
                                    if (line.lowercase(java.util.Locale.US).startsWith("range:")) {
                                        rangeHdr = line.substringAfter(':').trim()
                                    }
                                }
                                val trackKey = path.substringAfter('/').substringBefore('?')
                                currentTrackKey = trackKey
                                openedConns.computeIfAbsent(trackKey) { AtomicInteger(0) }.incrementAndGet()
                                countedOpen = true
                                val isStaleToken = path.contains("v=stale")
                                val out = sock.getOutputStream()
                                if (trackKey == "trk-1" && isStaleToken) {
                                    bothStale403Arrived.countDown()
                                    bothStale403Arrived.await(15L, java.util.concurrent.TimeUnit.SECONDS)
                                    out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                    out.flush()
                                    return@use
                                }
                                val payload = trackPayloads[trackKey] ?: return@use
                                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                                val resolved = parsed?.resolve(payload.size.toLong()) ?: (0L to (payload.size - 1).toLong())
                                val len = (resolved.second - resolved.first + 1L).toInt()
                                val hdr = "HTTP/1.1 206 Partial Content\r\nAccept-Ranges: bytes\r\n" +
                                    "Content-Range: bytes ${resolved.first}-${resolved.second}/${payload.size}\r\n" +
                                    "Content-Length: $len\r\nConnection: close\r\n\r\n"
                                out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                                out.flush()

                                val isProbe = (len <= 1)
                                val isSlowSuperseded = trackKey in setOf("trk-2", "trk-3", "trk-4", "trk-5") && !isProbe
                                var pos = resolved.first.toInt()
                                val endExcl = resolved.second.toInt() + 1
                                while (pos < endExcl) {
                                    val step = minOf(16_384, endExcl - pos)
                                    out.write(payload, pos, step)
                                    out.flush()
                                    pos += step
                                    readBytesByTrack.computeIfAbsent(trackKey) { AtomicLong(0L) }.addAndGet(step.toLong())
                                    if (isSlowSuperseded) {
                                        // Block body stream until client aborts socket on track switch (or test cleanup unblocks).
                                        val prevTimeout = sock.soTimeout
                                        sock.soTimeout = 50
                                        val deadline = System.nanoTime() + 30_000_000_000L
                                        while (!unblockSlowTracks.isCompleted && System.nanoTime() < deadline) {
                                            try {
                                                if (rdr.read() < 0) break
                                            } catch (_: java.net.SocketTimeoutException) {
                                                // Continue waiting until client closes socket or unblockSlowTracks completes
                                            } catch (_: IOException) {
                                                break
                                            }
                                        }
                                        runCatching { sock.soTimeout = prevTimeout }
                                        break
                                    }
                                }
                            }
                        }
                    } finally {
                        runCatching { client.close() }
                        if (countedOpen) {
                            closedConns.computeIfAbsent(currentTrackKey) { AtomicInteger(0) }.incrementAndGet()
                        }
                        activeServerHandlers.decrementAndGet()
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val stormLimiter = GlobalTransferLimiter(urgentPermits = 2, sharedPermits = 6)
        val urlCallCounts = ConcurrentHashMap<String, AtomicInteger>()
        val stormTransport = ScriptedHttpTransport { url, _, _, _, _ ->
            if (url.contains("getSessionForPC.action")) {
                CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"storm@example.invalid","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray())
            } else {
                val fileId = url.substringAfter("fileId=").substringBefore('&')
                val n = urlCallCounts.computeIfAbsent(fileId) { AtomicInteger(0) }.incrementAndGet()
                if (fileId == "trk-1" && n >= 2) {
                    refreshEntered.complete(Unit)
                    releaseRefresh.await()
                }
                val ver = if (fileId == "trk-1" && n == 1) "stale" else "fresh"
                val exp = java.time.Instant.now().epochSecond + 600
                val dl = "http://127.0.0.1:${upstreamServer.localPort}/$fileId?v=$ver&expired=$exp"
                CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileDownloadUrl":"$dl"}""".toByteArray())
            }
        }

        val stormRt = CloudTuneAppRuntime(
            cloudClient = Cloud189Client(stormTransport),
            accountStore = AccountStore(File(tempDir, "store")),
            credentialStore = null,
            limiter = stormLimiter,
            enableLiveLoops = true,
            dispatcher = Dispatchers.Default,
            ioDispatcher = Dispatchers.IO
        )
        try {
            stormRt.cloudClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=storm")
            stormRt.activateAccount("storm@example.invalid", "storm@example.invalid")
            stormRt.mutateAccountSettings { it.copy(playbackMode = PlaybackMode.DOWNLOAD_FIRST, downloadThreads = 4) }

            val tracks = (1..6).map { idx -> TrackSummary("trk-$idx", "Song$idx.m4a", "Music", fullSize.toLong()) }
            stormRt.tracks = tracks
            stormRt.loopMode = LoopMode.ONE

            val exportedBytesRef = java.util.concurrent.atomic.AtomicReference<ByteArray?>()
            // Start BOTH playTrack(t1) and USER_EXPORT_DOWNLOAD(t1) so both hit 403 and coalesce onto 403 refresh!
            stormRt.playTrack(tracks[0])
            stormRt.enqueueDownloadWithExporter(
                track = tracks[0],
                exportTreeUri = "saf://exports",
                exporter = { staged, rel, _, _ ->
                    exportedBytesRef.set(staged.readBytes())
                    "saf://exports/$rel"
                }
            )
            withTimeout(15_000L) { refreshEntered.await() }

            // Rapidly switch 5 times (t1 -> t2 -> t3 -> t4 -> t5 -> t6) while t1 refresh & t2..t5 bodies are blocked!
            for (idx in 1..4) {
                stormRt.playTrack(tracks[idx])
                withTimeout(15_000L) {
                    while ((openedConns["trk-${idx + 1}"]?.get() ?: 0) < 2) {
                        delay(10L)
                    }
                }
            }
            // Switch to final target 6th track (trk-6)!
            stormRt.playTrack(tracks[5])
            releaseRefresh.complete(Unit)

            // Wait for 6th track to finish playback preparation AND t1 USER_EXPORT_DOWNLOAD to complete!
            try {
                withTimeout(20_000L) {
                    while (stormRt.lastPreparedPlaybackUrl == null ||
                        stormRt.currentTrackId != "trk-6" ||
                        exportedBytesRef.get() == null ||
                        stormLimiter.activePermits > 0
                    ) {
                        delay(15L)
                    }
                }
            } catch (te: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError(
                    "Timed out: lastUrl=${stormRt.lastPreparedPlaybackUrl}, curr=${stormRt.currentTrackId}, status=${stormRt.statusMessage}, exported=${exportedBytesRef.get() != null}, permits=${stormLimiter.activePermits}",
                    te
                )
            }
            assertEquals("trk-6", stormRt.currentTrackId)
            assertArrayEquals("t1 USER_EXPORT_DOWNLOAD must survive 403 refresh + track switch intact", trackPayloads["trk-1"], exportedBytesRef.get())
            withTimeout(15_000L) {
                while (activeServerHandlers.get() > 0) {
                    delay(10L)
                }
            }
            for (superseded in listOf("trk-2", "trk-3", "trk-4", "trk-5")) {
                val readB = readBytesByTrack[superseded]?.get() ?: 0L
                assertTrue(
                    "Superseded $superseded must abort early without downloading full 1 MiB (read=$readB)",
                    readB < fullSize.toLong()
                )
                val waitClose = System.nanoTime() + 10_000_000_000L
                while (((closedConns[superseded]?.get() ?: 0) < (openedConns[superseded]?.get() ?: 0) || activeServerHandlers.get() > 0) && System.nanoTime() < waitClose) {
                    delay(10L)
                }
                val openedSnap = openedConns[superseded]?.get() ?: 0
                val closedSnap = closedConns[superseded]?.get() ?: 0
                assertEquals(
                    "All upstream sockets for $superseded must close promptly on cancel",
                    openedSnap,
                    closedSnap
                )
            }
            assertEquals("Zero leaked permits after rapid 5x switch", 0, stormLimiter.activePermits)

            // 3) Unknown-length HTTP 200 cancelled mid-transfer MUST NOT promote truncated file + detachReader cancels sequentialFallback + prefetch tail priority
            val guardCm = CacheManager(File(tempDir, "guard-cm"))
            val chunkDelivered = CompletableDeferred<Unit>()
            val holdHttp200 = CompletableDeferred<Unit>()
            val http200Aborted = AtomicBoolean(false)
            val unknown200Opener: UpstreamStreamOpener = { _, _ ->
                OpenedUpstreamStream(
                    statusCode = 200,
                    headers = emptyMap(),
                    bodyStream = object : InputStream() {
                        private var sent = 0
                        override fun read(): Int {
                            val b = ByteArray(1)
                            val n = read(b, 0, 1)
                            return if (n == 1) (b[0].toInt() and 0xFF) else -1
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (http200Aborted.get()) throw IOException("aborted")
                            if (sent < 32_768) {
                                val take = minOf(len, 32_768 - sent)
                                for (i in 0 until take) b[off + i] = 0x5A
                                sent += take
                                if (sent >= 32_768) chunkDelivered.complete(Unit)
                                return take
                            }
                            val waitEnd = System.nanoTime() + 30_000_000_000L
                            while (!http200Aborted.get() && !holdHttp200.isCompleted && System.nanoTime() < waitEnd) {
                                Thread.sleep(10L)
                            }
                            return -1
                        }
                    },
                    totalSize = null,
                    supportsRange = false,
                    onClose = { http200Aborted.set(true) }
                )
            }
            val seqSession = MediaCacheSession(
                StreamSourceRegistration(
                    accountHash = "acct200",
                    trackId = "trk-unknown-200",
                    remoteUrl = "https://cdn.example.invalid/live200.mp3",
                    cacheDestination = guardCm.cacheFile("trk-unknown-200", "live200.mp3"),
                    expectedSize = 0L,
                    fileName = "live200.mp3",
                    cacheLimitBytes = 32L * 1024 * 1024,
                    cacheThreads = 2
                ),
                guardCm,
                stormLimiter,
                unknown200Opener
            )
            try {
                seqSession.attachReader(0L)
                val firstBuf = ByteArray(16_384)
                val nRead = seqSession.readThroughSession(0L, firstBuf, 0, firstBuf.size)
                assertTrue(nRead > 0)
                withTimeout(15_000L) { chunkDelivered.await() }
                // Detaching last reader must cancel sequentialFallbackJob & abort upstream without promoting truncated 32 KiB!
                seqSession.detachReader()
                withTimeout(15_000L) {
                    while (!http200Aborted.get()) delay(10L)
                }
                assertNull("Truncated unknown-length HTTP 200 stream MUST NOT be promoted to completed cache", guardCm.existingCachedFile("trk-unknown-200"))
            } finally {
                seqSession.revokeAndCancelAll()
                holdHttp200.complete(Unit)
            }

            // Verify background prefetch tail warmup inherits NEXT_TRACK_PREFETCH (does not steal reserved URGENT_PLAYBACK slot)
            val prioLimiter = GlobalTransferLimiter(urgentPermits = 1, sharedPermits = 1)
            val heldShared = prioLimiter.acquire(TransferPriority.USER_EXPORT_DOWNLOAD)
            val tailBytes = ByteArray(2 * 1024 * 1024) { (it and 0xFF).toByte() }
            val urgentSlotStolenByPrefetch = AtomicBoolean(false)
            val tailOpener: UpstreamStreamOpener = { _, rangeHdr ->
                if (prioLimiter.activePermits > 1) {
                    urgentSlotStolenByPrefetch.set(true)
                }
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                val resolved = parsed?.resolve(tailBytes.size.toLong()) ?: (0L to (tailBytes.size - 1).toLong())
                val slice = tailBytes.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/${tailBytes.size}",
                        "content-length" to slice.size.toString()
                    ),
                    bodyStream = ByteArrayInputStream(slice),
                    totalSize = tailBytes.size.toLong(),
                    supportsRange = true
                )
            }
            val tailSess = MediaCacheSession(
                StreamSourceRegistration(
                    accountHash = "acctTail",
                    trackId = "trk-tail-prio",
                    remoteUrl = "https://cdn.example.invalid/tail.m4a",
                    cacheDestination = guardCm.cacheFile("trk-tail-prio", "tail.m4a"),
                    expectedSize = tailBytes.size.toLong(),
                    fileName = "tail.m4a",
                    cacheLimitBytes = 32L * 1024 * 1024,
                    cacheThreads = 2
                ),
                guardCm,
                prioLimiter,
                tailOpener
            )
            val pfJob = async(Dispatchers.IO) { tailSess.startNextTrackPrefetch() }
            delay(80L)
            assertFalse("Background prefetch tail warmup must NOT steal reserved URGENT_PLAYBACK slot while shared slot is full", urgentSlotStolenByPrefetch.get())
            // Dynamic promotion on playback start: while shared slot is STILL occupied by heldShared,
            // attaching a reader & reading head + tail MUST immediately promote into the free URGENT_PLAYBACK slot!
            tailSess.attachReader(0L)
            val headBuf = ByteArray(4096)
            val tailReadBuf = ByteArray(1024)
            withTimeout(15_000L) {
                assertEquals(4096, tailSess.readThroughSession(0L, headBuf, 0, headBuf.size))
                assertEquals(1024, tailSess.readThroughSession((tailBytes.size - 1024).toLong(), tailReadBuf, 0, tailReadBuf.size))
            }
            assertTrue("Promoted reader must claim reserved URGENT_PLAYBACK slot while shared slot is held", urgentSlotStolenByPrefetch.get())
            tailSess.detachReader()
            prioLimiter.release(heldShared)
            withTimeout(15_000L) { pfJob.await() }
            tailSess.deactivateIfIdle()
            tailSess.revokeAndCancelAll()

            // Verify SocketTrackingSslSocketFactory aborts blocked HTTPS mid-body read in < 3000ms
            // AND LocalStreamServer.close() races cleanly with concurrent revokeSource / lease close
            val p12File = File(tempDir, "loopback-tls.p12")
            val javaHome = System.getProperty("java.home")
            val keytoolBin = File(javaHome, "bin/keytool")
            if (keytoolBin.canExecute()) {
                val ktRc = ProcessBuilder(
                    keytoolBin.absolutePath,
                    "-genkeypair", "-alias", "tls", "-keyalg", "RSA", "-keysize", "2048",
                    "-storetype", "PKCS12", "-keystore", p12File.absolutePath,
                    "-storepass", "changeit", "-dname", "CN=127.0.0.1", "-validity", "1"
                ).redirectErrorStream(true).start().waitFor()
                assertEquals(0, ktRc)
                val ks = java.security.KeyStore.getInstance("PKCS12")
                p12File.inputStream().use { ks.load(it, "changeit".toCharArray()) }
                val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()).apply {
                    init(ks, "changeit".toCharArray())
                }
                val tmf = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).apply {
                    init(ks)
                }
                val sslCtx = javax.net.ssl.SSLContext.getInstance("TLS").apply {
                    init(kmf.keyManagers, tmf.trustManagers, null)
                }
                val sslServer = sslCtx.serverSocketFactory.createServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1")) as javax.net.ssl.SSLServerSocket
                val midTlsBody = java.util.concurrent.CountDownLatch(1)
                val tlsSrvThread = Thread {
                    runCatching {
                        (sslServer.accept() as javax.net.ssl.SSLSocket).use { client ->
                            val r = client.inputStream.bufferedReader(Charsets.ISO_8859_1)
                            while (true) {
                                val l = r.readLine() ?: break
                                if (l.isEmpty()) break
                            }
                            val out = client.outputStream
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: 1048576\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                            out.write(ByteArray(4096) { 0x5A })
                            out.flush()
                            Thread.sleep(15_000L)
                        }
                    }
                }.apply { isDaemon = true; start() }

                val x509TrustManager = tmf.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
                val tlsTestClient = CloudTuneHttp.mediaClient.newBuilder()
                    .connectionPool(okhttp3.ConnectionPool(4, 30L, java.util.concurrent.TimeUnit.SECONDS))
                    .sslSocketFactory(sslCtx.socketFactory, x509TrustManager)
                    .hostnameVerifier { _, _ -> true }
                    .build()
                try {
                    val httpsOpener = OkHttpUpstreamStreamOpener(client = tlsTestClient, evictPoolOnClose = true)
                    val tlsJob = async(Dispatchers.IO) {
                        val opened = httpsOpener.openWithCancelAbort("https://127.0.0.1:${sslServer.localPort}/stall.m4a", null)
                        opened.useWithCancelAbort { flag ->
                            val scratch = ByteArray(8192)
                            val n1 = opened.bodyStream.read(scratch)
                            if (n1 > 0) midTlsBody.countDown()
                            while (!flag.get()) {
                                val n2 = opened.bodyStream.read(scratch)
                                if (n2 < 0) break
                            }
                        }
                    }
                    assertTrue("Expected first TLS body chunk", midTlsBody.await(15L, java.util.concurrent.TimeUnit.SECONDS))
                    delay(40L)
                    val tAbort0 = System.nanoTime()
                    tlsJob.cancel()
                    runCatching { tlsJob.await() }
                    val tlsAbortMs = (System.nanoTime() - tAbort0) / 1_000_000L
                    assertTrue("HTTPS mid-body cancel must abort in < 3000ms, got ${tlsAbortMs}ms", tlsAbortMs < 3000L)
                    httpsOpener.close()
                } finally {
                    runCatching { sslServer.close() }
                    tlsSrvThread.interrupt()
                }
            }

            // Rapid LocalStreamServer.close() racing with revokeSource & releaseInProcessLease
            repeat(12) { iter ->
                val raceSrv = LocalStreamServer(stormLimiter, { _, _ ->
                    OpenedUpstreamStream(200, mapOf("content-length" to "64"), ByteArrayInputStream(ByteArray(64)), totalSize = 64L, supportsRange = true)
                })
                val reg = StreamSourceRegistration(
                    token = "close-race-$iter",
                    accountHash = "acctCloseRace",
                    trackId = "trk-close-$iter",
                    remoteUrl = "https://cdn.example.invalid/r.m4a",
                    cacheDestination = guardCm.cacheFile("trk-close-$iter", "r.m4a"),
                    expectedSize = 64L,
                    fileName = "r.m4a",
                    cacheLimitBytes = 16L * 1024 * 1024,
                    cacheThreads = 2
                )
                raceSrv.registerInProcessSource(reg, guardCm)
                val lease = requireNotNull(raceSrv.acquireInProcessLease("acctCloseRace", reg.token))
                val sess = lease.bindAndAttachSession(0L)
                val tmp = ByteArray(64)
                assertTrue(sess.readThroughSessionBlocking(0L, tmp, 0, 16) > 0)
                val j1 = async(Dispatchers.IO) { raceSrv.revokeSource(reg.token) }
                val j2 = async(Dispatchers.IO) { raceSrv.close() }
                val j3 = async(Dispatchers.IO) { lease.close() }
                j1.join(); j2.join(); j3.join()
            }
        } finally {
            repeat(2) { bothStale403Arrived.countDown() }
            unblockSlowTracks.complete(Unit)
            releaseRefresh.complete(Unit)
            stormRt.streamServer?.close()
            stormRt.scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            runCatching { upstreamServer.close() }
            upstreamAcceptThread.join(1000L)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifyRound2RevokeDetachFinalizerCoalesceSingleFlightHttpsKeepAliveAndCancelGap() = runBlocking {
        val tempDir = Files.createTempDirectory("cloudtune-round2").toFile()
        try {
            val cm = CacheManager(File(tempDir, "cache"))
            val limiter = GlobalTransferLimiter(urgentPermits = 1, sharedPermits = 2)
            val payload = makePeriodicBytes(2 * 1024 * 1024, mul = 13)
            val largeTotal = 32L * 1024L * 1024L
            val rangeOpener = UpstreamStreamOpener { _, rangeHdr ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                val resolved = parsed?.resolve(largeTotal) ?: (0L to (largeTotal - 1L))
                val len = (resolved.second - resolved.first + 1L).toInt()
                val slice = makePeriodicBytes(len, startOffset = resolved.first, mul = 13)
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "accept-ranges" to "bytes",
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/$largeTotal",
                        "content-length" to slice.size.toString()
                    ),
                    bodyStream = ByteArrayInputStream(slice),
                    totalSize = largeTotal,
                    supportsRange = true
                )
            }

            // 1) Item 2: Revoked session's late detachReader() MUST NOT clobber reopened session's metadata or promoted owner
            val srv = LocalStreamServer(limiter = limiter, opener = rangeOpener)
            try {
                val reg1 = StreamSourceRegistration(
                    token = "tok-r2-1",
                    accountHash = "acctR2",
                    trackId = "trk-detach-clobber",
                    remoteUrl = "https://cdn.example.invalid/a.m4a",
                    cacheDestination = cm.cacheFile("trk-detach-clobber", "a.m4a"),
                    expectedSize = largeTotal,
                    fileName = "a.m4a",
                    cacheLimitBytes = 128L * 1024 * 1024,
                    cacheThreads = 1
                )
                srv.registerInProcessSource(reg1, cm)
                val s1 = srv.obtainOrCreateSession(reg1, cm)
                s1.attachReader(0L)
                val scratch = ByteArray(4096)
                assertEquals(4096, s1.readThroughSession(0L, scratch, 0, 4096))
                // Revoke s1 BEFORE reader calls detachReader()
                srv.revokeSource(reg1.token)
                // Reopen a brand new session s2 on the exact same (acctR2, trk-detach-clobber) and cache offset 20 MiB
                val reg2 = reg1.copy(token = "tok-r2-2")
                srv.registerInProcessSource(reg2, cm)
                val s2 = srv.obtainOrCreateSession(reg2, cm)
                org.junit.Assert.assertNotSame(s1, s2)
                s2.attachReader(20_971_520L)
                assertEquals(4096, s2.readThroughSession(20_971_520L, scratch, 0, 4096))
                // Occupy both shared permits so only a promoted owner can claim the reserved urgent permit
                val sh1 = limiter.acquire(TransferPriority.USER_EXPORT_DOWNLOAD)
                val sh2 = limiter.acquire(TransferPriority.USER_EXPORT_DOWNLOAD)
                try {
                    // Late detachReader() from already-revoked s1 arrives now!
                    s1.detachReader()
                    // s2's tail owner promotion MUST still be intact (acquiring reserved urgent permit immediately without deadlocking)
                    val promotedGrant = kotlinx.coroutines.withTimeout(10_000L) {
                        limiter.acquire(TransferPriority.NEXT_TRACK_PREFETCH, ownerKey = "session:acctR2:trk-detach-clobber:tail")
                    }
                    assertEquals(TransferPriority.URGENT_PLAYBACK, promotedGrant)
                    limiter.release(promotedGrant)
                } finally {
                    limiter.release(sh1)
                    limiter.release(sh2)
                }
                s2.detachReader()
                val sidecar = File(cm.sessionDir("trk-detach-clobber"), "session.json")
                assertTrue(sidecar.isFile)
                // Late s1.detachReader() AFTER s2 wrote its sidecar MUST NOT overwrite s2's 20 MiB interval!
                s1.detachReader()
                val savedJson = sidecar.readText(Charsets.UTF_8)
                assertTrue("Expected s2's 20971520 interval in session.json, got: $savedJson", savedJson.contains("20971520"))

                // 2) Item 3 & Item 4: Concurrent obtainOrCreateSession / lease binds coalesce to a single MediaCacheSession instance
                val coalesceReg = StreamSourceRegistration(
                    token = "tok-coalesce",
                    accountHash = "acctR2",
                    trackId = "trk-coalesce-1",
                    remoteUrl = "https://cdn.example.invalid/c.m4a",
                    cacheDestination = cm.cacheFile("trk-coalesce-1", "c.m4a"),
                    expectedSize = payload.size.toLong(),
                    fileName = "c.m4a",
                    cacheLimitBytes = 64L * 1024 * 1024,
                    cacheThreads = 2
                )
                srv.registerInProcessSource(coalesceReg, cm)
                val startGun = java.util.concurrent.CountDownLatch(1)
                val obtained = (0 until 8).map { idx ->
                    async(Dispatchers.IO) {
                        startGun.await(10L, java.util.concurrent.TimeUnit.SECONDS)
                        if (idx % 2 == 0) {
                            srv.obtainOrCreateSession(coalesceReg, cm)
                        } else {
                            val l = requireNotNull(srv.acquireInProcessLease("acctR2", coalesceReg.token))
                            try {
                                l.bindAndAttachSession(0L)
                            } finally {
                                l.close()
                            }
                        }
                    }
                }
                startGun.countDown()
                val instances = obtained.map { it.await() }
                for (inst in instances.drop(1)) {
                    org.junit.Assert.assertSame("Concurrent opens must coalesce onto identical MediaCacheSession", instances[0], inst)
                }
                assertFalse(instances[0].isSessionRevoked)
            } finally {
                srv.close()
            }

            // 3) Item 6 & Item 7: Concurrent refreshes on different failedUrls never cancel export + detached single-flight never overwrites newer cache
            val refreshAEntered = CompletableDeferred<Unit>()
            val releaseRefreshA = CompletableDeferred<Unit>()
            val refreshBEntered = CompletableDeferred<Unit>()
            val releaseRefreshB = CompletableDeferred<Unit>()
            val freshExportUrl = "https://edge-fresh.example.invalid/exp.flac?Expires=4102444800"
            val multiUrlLimiter = GlobalTransferLimiter(urgentPermits = 2, sharedPermits = 4)
            val resolverIdx = java.util.concurrent.atomic.AtomicInteger(0)
            val multiUrlEngine = TransferEngine(
                limiter = multiUrlLimiter,
                opener = { u, rangeHdr ->
                    if (u.contains("expired-gw") || u.contains("expired-edge")) {
                        OpenedUpstreamStream(
                            statusCode = 403,
                            headers = mapOf("content-length" to "4096"),
                            bodyStream = object : java.io.InputStream() {
                                override fun read(): Int {
                                    Thread.sleep(15_000L)
                                    return -1
                                }
                            }
                        )
                    } else {
                        val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                        val resolved = parsed?.resolve(65_536L) ?: (0L to 65_535L)
                        val len = (resolved.second - resolved.first + 1L).toInt()
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf(
                                "accept-ranges" to "bytes",
                                "content-range" to "bytes ${resolved.first}-${resolved.second}/65536",
                                "content-length" to len.toString()
                            ),
                            bodyStream = ByteArrayInputStream(payload.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)),
                            totalSize = 65_536L,
                            supportsRange = true
                        )
                    }
                },
                urlRefresher = { _, failed ->
                    if (failed?.contains("expired-gw") == true) {
                        refreshAEntered.complete(Unit)
                        releaseRefreshA.await()
                        freshExportUrl
                    } else {
                        refreshBEntered.complete(Unit)
                        releaseRefreshB.await()
                        freshExportUrl
                    }
                },
                urlResolver = {
                    if (resolverIdx.incrementAndGet() == 1) {
                        "https://expired-gw.example.invalid/exp.flac"
                    } else {
                        "https://expired-edge.example.invalid/exp.flac"
                    }
                }
            )
            val expDest = File(tempDir, "exp-out.flac")
            val expTrack = TrackSummary("trk-multi-403", "Exp.flac", "Music", 65_536L)
            val expJob = async(Dispatchers.IO) {
                multiUrlEngine.downloadTrackToStandaloneFile(
                    track = expTrack,
                    destinationFile = expDest,
                    parallelThreads = 1,
                    accountHash = "acctMulti"
                )
            }
            refreshAEntered.await()
            val playJob = async(Dispatchers.IO) {
                multiUrlEngine.downloadTrackToCache(
                    track = expTrack,
                    cacheManager = cm,
                    parallelThreads = 1,
                    cacheLimitBytes = 64L * 1024 * 1024,
                    kind = "playback",
                    accountHash = "acctMulti"
                )
            }
            refreshBEntered.await()
            playJob.cancel()
            releaseRefreshB.complete(Unit)
            runCatching { playJob.await() }
            val t403Start = System.nanoTime()
            releaseRefreshA.complete(Unit)
            expJob.await()
            val elapsed403Ms = (System.nanoTime() - t403Start) / 1_000_000L
            assertTrue("Stalled 403 body must abort immediately without 15s drain (took ${elapsed403Ms}ms)", elapsed403Ms < 3000L)
            org.junit.Assert.assertArrayEquals(payload.copyOfRange(0, 65_536), expDest.readBytes())

            // Item 7: Cloud189Client cancelled single-flight finishing late must NOT overwrite newer URL / edgeUrl
            val callIdx = java.util.concurrent.atomic.AtomicInteger(0)
            val firstEntered = CompletableDeferred<Unit>()
            val allowFirstFinish = CompletableDeferred<Unit>()
            val clientTransport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    if (url.contains("getSessionForPC.action")) {
                        return CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"sf@example.invalid","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray())
                    }
                    val n = callIdx.incrementAndGet()
                    if (n == 1) {
                        firstEntered.complete(Unit)
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { allowFirstFinish.await() }
                        return CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileDownloadUrl":"https://stale-gw.example.invalid/f.m4a?Expires=4102444800"}""".toByteArray())
                    }
                    return CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileDownloadUrl":"https://fresh-gw2.example.invalid/f.m4a?Expires=4102444800"}""".toByteArray())
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) = Unit
                override fun clearCookies() = Unit
            }
            val sfClient = Cloud189Client(clientTransport)
            sfClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=sf")
            val w1 = async(Dispatchers.IO) { sfClient.resolveDownloadUrl("file-sf-1") }
            firstEntered.await()
            w1.cancel()
            runCatching { w1.await() }
            val resolved2 = sfClient.resolveDownloadUrl("file-sf-1")
            assertEquals("https://fresh-gw2.example.invalid/f.m4a?Expires=4102444800", resolved2)
            sfClient.recordResolvedEdgeUrl("file-sf-1", "https://edge2.example.invalid/f.m4a?Expires=4102444800")
            allowFirstFinish.complete(Unit)
            delay(50L)
            assertEquals(
                "Detached first single-flight must NOT overwrite edge2 with stale-gw",
                "https://edge2.example.invalid/f.m4a?Expires=4102444800",
                sfClient.resolveDownloadUrl("file-sf-1")
            )
            // Out-of-order clearPromotedOwner(seq=10) arriving AFTER promoteOwner(seq=11) must NOT clobber active promotion
            val seqLimiter = GlobalTransferLimiter(urgentPermits = 1, sharedPermits = 1)
            val heldShared = seqLimiter.acquire(TransferPriority.USER_EXPORT_DOWNLOAD)
            try {
                seqLimiter.promoteOwner("session:acct:seq-test:tail", TransferPriority.URGENT_PLAYBACK, transitionSeq = 11L)
                seqLimiter.clearPromotedOwner("session:acct:seq-test:tail", transitionSeq = 10L)
                val seqGrant = kotlinx.coroutines.withTimeout(10_000L) {
                    seqLimiter.acquire(TransferPriority.NEXT_TRACK_PREFETCH, ownerKey = "session:acct:seq-test:tail")
                }
                assertEquals(TransferPriority.URGENT_PLAYBACK, seqGrant)
                seqLimiter.release(seqGrant)
            } finally {
                seqLimiter.release(heldShared)
            }

            // 4) Item 9: useWithCancelAbort on pre-cancelled coroutine MUST still abort/close handed-off OpenedUpstreamStream
            val closedOnPreCancel = java.util.concurrent.atomic.AtomicBoolean(false)
            val preCancelledJob = async(Dispatchers.IO) {
                val preOpened = OpenedUpstreamStream(
                    statusCode = 200,
                    headers = emptyMap(),
                    bodyStream = ByteArrayInputStream(ByteArray(16)),
                    onClose = { closedOnPreCancel.set(true) }
                )
                kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.cancel()
                preOpened.useWithCancelAbort { _ -> }
            }
            runCatching { preCancelledJob.await() }
            assertTrue("useWithCancelAbort must close stream even when cancelled before entry", closedOnPreCancel.get())

            // 5) Item 10: Failed prefetch returns false & successful prefetch returns true
            val failPrefetchSess = MediaCacheSession(
                registration = StreamSourceRegistration(
                    accountHash = "acctPf",
                    trackId = "trk-pf-fail",
                    remoteUrl = "https://cdn.example.invalid/fail.m4a",
                    cacheDestination = cm.cacheFile("trk-pf-fail", "fail.m4a"),
                    expectedSize = 2_097_152L,
                    fileName = "fail.m4a",
                    cacheLimitBytes = 64L * 1024 * 1024,
                    cacheThreads = 2
                ),
                cacheManager = cm,
                limiter = multiUrlLimiter,
                opener = { _, _ -> throw IOException("upstream down") },
                urlRefresher = null,
                onEdgeUrlResolved = null,
                onStatusUpdate = null,
                onWriteThroughCompleted = null,
                onEarlyMetadata = null
            )
            assertFalse("Failed probe must return false from startNextTrackPrefetch()", failPrefetchSess.startNextTrackPrefetch())
            failPrefetchSess.revokeAndCancelAll()

            // 6) Item 8: HTTPS Keep-Alive reuses 1 TLS handshake across 2 Range slices AND aborts reused stalled TLS stream in < 3000ms,
            //            plus HttpUrlConnectionStreamOpener.close() cleans idlePlainPool
            val p12 = File(tempDir, "r2-ka-tls.p12")
            val keytool = File(System.getProperty("java.home"), "bin/keytool")
            if (keytool.canExecute()) {
                assertEquals(
                    0,
                    ProcessBuilder(
                        keytool.absolutePath, "-genkeypair", "-alias", "ka", "-keyalg", "EC", "-groupname", "secp256r1",
                        "-storetype", "PKCS12", "-keystore", p12.absolutePath, "-storepass", "changeit",
                        "-dname", "CN=127.0.0.1", "-validity", "1"
                    ).redirectErrorStream(true).start().waitFor()
                )
                val ks = java.security.KeyStore.getInstance("PKCS12").apply {
                    p12.inputStream().use { load(it, "changeit".toCharArray()) }
                }
                val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()).apply {
                    init(ks, "changeit".toCharArray())
                }
                val tmf = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).apply {
                    init(ks)
                }
                val sslCtx = javax.net.ssl.SSLContext.getInstance("TLS").apply {
                    init(kmf.keyManagers, tmf.trustManagers, null)
                }
                val sslSrv = sslCtx.serverSocketFactory.createServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1")) as javax.net.ssl.SSLServerSocket
                val tlsAcceptCount = java.util.concurrent.atomic.AtomicInteger(0)
                val tlsHandshakeCount = java.util.concurrent.atomic.AtomicInteger(0)
                val req3ChunkRead = java.util.concurrent.CountDownLatch(1)
                val srvThread = Thread {
                    runCatching {
                        while (!sslSrv.isClosed) {
                            val client = (sslSrv.accept() as javax.net.ssl.SSLSocket)
                            tlsAcceptCount.incrementAndGet()
                            client.addHandshakeCompletedListener { tlsHandshakeCount.incrementAndGet() }
                            client.use { sock ->
                                val rdr = sock.inputStream.bufferedReader(Charsets.ISO_8859_1)
                                val out = sock.outputStream
                                var reqNumOnConn = 0
                                while (!sock.isClosed) {
                                    val first = rdr.readLine() ?: break
                                    if (first.isEmpty()) continue
                                    while (true) {
                                        val hdr = rdr.readLine() ?: return@use
                                        if (hdr.isEmpty()) break
                                    }
                                    reqNumOnConn += 1
                                    if (reqNumOnConn <= 2) {
                                        val startOff = (reqNumOnConn - 1) * 1024
                                        val body = payload.copyOfRange(startOff, startOff + 1024)
                                        val respHdr = "HTTP/1.1 206 Partial Content\r\n" +
                                            "Accept-Ranges: bytes\r\n" +
                                            "Content-Range: bytes $startOff-${startOff + 1023}/${payload.size}\r\n" +
                                            "Content-Length: 1024\r\n" +
                                            "Connection: keep-alive\r\n\r\n"
                                        out.write(respHdr.toByteArray(Charsets.ISO_8859_1))
                                        out.write(body)
                                        out.flush()
                                    } else {
                                        val respHdr = "HTTP/1.1 206 Partial Content\r\n" +
                                            "Accept-Ranges: bytes\r\n" +
                                            "Content-Range: bytes 2048-67583/${payload.size}\r\n" +
                                            "Content-Length: 65536\r\n" +
                                            "Connection: keep-alive\r\n\r\n"
                                        out.write(respHdr.toByteArray(Charsets.ISO_8859_1))
                                        out.write(payload.copyOfRange(2048, 3072))
                                        out.flush()
                                        Thread.sleep(20_000L)
                                        break
                                    }
                                }
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }

                val kaTrustManager = tmf.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
                val kaTlsPool = okhttp3.ConnectionPool(4, 30L, java.util.concurrent.TimeUnit.SECONDS)
                val kaTlsClient = CloudTuneHttp.mediaClient.newBuilder()
                    .connectionPool(kaTlsPool)
                    .sslSocketFactory(sslCtx.socketFactory, kaTrustManager)
                    .hostnameVerifier { _, _ -> true }
                    .build()
                val kaOpener = OkHttpUpstreamStreamOpener(client = kaTlsClient, evictPoolOnClose = true)
                try {
                    val httpsUrl = "https://127.0.0.1:${sslSrv.localPort}/ka.m4a"

                    val o1 = kaOpener.openWithCancelAbort(httpsUrl, "bytes=0-1023")
                    val slice1 = o1.useWithCancelAbort { o1.bodyStream.readBytes() }
                    val o2 = kaOpener.openWithCancelAbort(httpsUrl, "bytes=1024-2047")
                    val slice2 = o2.useWithCancelAbort { o2.bodyStream.readBytes() }
                    org.junit.Assert.assertArrayEquals(payload.copyOfRange(0, 1024), slice1)
                    org.junit.Assert.assertArrayEquals(payload.copyOfRange(1024, 2048), slice2)
                    assertEquals("Two sequential HTTPS Range slices must reuse 1 TCP accept", 1, tlsAcceptCount.get())
                    awaitUntil(10_000L) { tlsHandshakeCount.get() >= 1 }
                    assertEquals("Two sequential HTTPS Range slices must reuse 1 TLS handshake", 1, tlsHandshakeCount.get())

                    // Third request reuses that SAME Keep-Alive TLS socket, stalls for 20s mid-body, and must abort in < 3000ms
                    val stalledReusedJob = async(Dispatchers.IO) {
                        val opened3 = kaOpener.openWithCancelAbort(httpsUrl, "bytes=2048-67583")
                        opened3.useWithCancelAbort { flag ->
                            val buf = ByteArray(4096)
                            val n1 = opened3.bodyStream.read(buf)
                            if (n1 > 0) req3ChunkRead.countDown()
                            while (!flag.get()) {
                                if (opened3.bodyStream.read(buf) < 0) break
                            }
                        }
                    }
                    assertTrue("Expected first chunk on reused TLS socket", req3ChunkRead.await(15L, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals("Third request must still reuse the original TLS handshake", 1, tlsHandshakeCount.get())
                    val tCancel = System.nanoTime()
                    stalledReusedJob.cancel()
                    runCatching { stalledReusedJob.await() }
                    val abortElapsedMs = (System.nanoTime() - tCancel) / 1_000_000L
                    assertTrue("Mid-body cancel on Keep-Alive reused HTTPS socket must abort in < 3000ms (got ${abortElapsedMs}ms)", abortElapsedMs < 3000L)
                } finally {
                    kaOpener.close()
                    runCatching { sslSrv.close() }
                    srvThread.interrupt()
                }
            }

            // OkHttp idle pool cleanup on close() + LocalStreamServer lazy ServerSocket verification
            val plainSrv = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
            val plainThread = Thread {
                runCatching {
                    plainSrv.accept().use { s ->
                        val r = s.inputStream.bufferedReader(Charsets.ISO_8859_1)
                        while (true) {
                            val l = r.readLine() ?: break
                            if (l.isEmpty()) break
                        }
                        s.outputStream.write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: keep-alive\r\n\r\ntest".toByteArray(Charsets.ISO_8859_1))
                        s.outputStream.flush()
                        Thread.sleep(15_000L)
                    }
                }
            }.apply { isDaemon = true; start() }
            val isolatedPool = okhttp3.ConnectionPool(4, 30L, java.util.concurrent.TimeUnit.SECONDS)
            val plainClient = CloudTuneHttp.mediaClient.newBuilder().connectionPool(isolatedPool).build()
            val plainOpener = OkHttpUpstreamStreamOpener(client = plainClient, evictPoolOnClose = true)
            try {
                val po = plainOpener.openWithCancelAbort("http://127.0.0.1:${plainSrv.localPort}/p.bin", null)
                val b = po.useWithCancelAbort { po.bodyStream.readBytes() }
                assertEquals(4, b.size)
                assertTrue("OkHttp ConnectionPool should retain idle keep-alive socket", isolatedPool.idleConnectionCount() >= 1)
                plainOpener.close()
                assertEquals("OkHttpUpstreamStreamOpener.close() must evict idle connections when configured", 0, isolatedPool.idleConnectionCount())
            } finally {
                plainOpener.close()
                runCatching { plainSrv.close() }
                plainThread.interrupt()
            }

            // Lazy ServerSocket verification: registerInProcessSource never binds TCP port; registerSource starts it on demand
            LocalStreamServer(limiter = limiter, opener = plainOpener).use { lazySrv ->
                assertFalse("LocalStreamServer must not bind TCP port before registerSource()", lazySrv.isLoopbackServerRunning)
                val inProcUrl = lazySrv.registerInProcessSource(
                    StreamSourceRegistration(
                        accountHash = "acctLazy",
                        trackId = "trk-lazy-1",
                        remoteUrl = "https://cdn.example.invalid/lazy.flac",
                        cacheDestination = cm.cacheFile("trk-lazy-1", "lazy.flac"),
                        expectedSize = 1024L,
                        fileName = "lazy.flac",
                        cacheLimitBytes = 64L * 1024 * 1024
                    ),
                    cm
                )
                assertTrue(inProcUrl.startsWith("cloudtune://stream/"))
                assertFalse("registerInProcessSource() must keep loopback TCP ServerSocket stopped", lazySrv.isLoopbackServerRunning)
                val extUrl = lazySrv.registerSource(
                    StreamSourceRegistration(
                        accountHash = "acctLazy",
                        trackId = "trk-lazy-2",
                        remoteUrl = "https://cdn.example.invalid/lazy.mp4",
                        cacheDestination = cm.cacheFile("trk-lazy-2", "lazy.mp4"),
                        expectedSize = 1024L,
                        fileName = "lazy.mp4",
                        cacheLimitBytes = 64L * 1024 * 1024
                    ),
                    cm
                )
                assertTrue(extUrl.startsWith("http://127.0.0.1:"))
                assertTrue("registerSource() must lazily start loopback TCP ServerSocket", lazySrv.isLoopbackServerRunning)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
