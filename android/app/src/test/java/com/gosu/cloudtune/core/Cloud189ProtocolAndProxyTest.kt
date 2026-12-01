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

}
