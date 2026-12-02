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
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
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
        val suffixLen = parsedSuffix.suffixLength!!
        val validatedSuffixCr = RangeHeaderValidator.validateSuffixResponse(
            suffixLen,
            206,
            validSuffixCr
        )
        assertEquals(expectedSuffixStart, validatedSuffixCr.start)
        assertEquals(expectedSuffixEnd, validatedSuffixCr.end)
        assertEquals(suffixTotal, validatedSuffixCr.totalLength)
        assertThrows(CloudTuneException::class.java) {
            RangeHeaderValidator.validateSuffixResponse(suffixLen, 206, mismatchedSuffixCr)
        }
        assertThrows(CloudTuneException::class.java) {
            RangeHeaderValidator.validateSuffixResponse(suffixLen, 200, validSuffixCr)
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
            assertTrue(target.parentFile?.list().orEmpty().none { it.endsWith(".tmp") })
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

    @Test
    fun verifyNormalizeMediaStreamUrlExpirationBoundsOkHttpFailoverAndExternalProxyParity(): Unit = runBlocking {
        // 1) normalizeMediaStreamUrl preserves %XX percent-encoding (no %25 double-escaping), upgrades non-loopback http://
        val signedHttp = "http://cdn.cloud.189.cn/music/%E4%B8%AD%E6%96%87%20Track.flac?Signature=abc%2Bdef%3Dghi%2Fjkl&amp;Expires=1893456000"
        val upgraded = Cloud189Protocol.normalizeMediaStreamUrl(signedHttp)
        assertEquals(
            "https://cdn.cloud.189.cn/music/%E4%B8%AD%E6%96%87%20Track.flac?Signature=abc%2Bdef%3Dghi%2Fjkl&Expires=1893456000",
            upgraded
        )
        assertFalse("Must NEVER double-escape % into %25", upgraded.contains("%25"))

        val explicitPort80 = Cloud189Protocol.normalizeMediaStreamUrl("http://cdn.cloud.189.cn:80/a%20b.flac?sig=x%2By%3Dz")
        assertEquals("https://cdn.cloud.189.cn/a%20b.flac?sig=x%2By%3Dz", explicitPort80)

        val customPort8080 = Cloud189Protocol.normalizeMediaStreamUrl("http://cdn.cloud.189.cn:8080/a%20b.flac?sig=x%2By%3Dz")
        assertEquals("https://cdn.cloud.189.cn:8080/a%20b.flac?sig=x%2By%3Dz", customPort8080)

        val unescapedChars = Cloud189Protocol.normalizeMediaStreamUrl("http://cdn.cloud.189.cn/Live [2026] Set.flac?sig=a%2Bb%3Dc")
        assertTrue("Unescaped brackets/spaces must still upgrade to https://", unescapedChars.startsWith("https://cdn.cloud.189.cn/"))
        assertTrue("Query %2B/%3D signature must stay untouched", unescapedChars.contains("sig=a%2Bb%3Dc"))
        assertFalse("Must never contain %25", unescapedChars.contains("%25"))

        val loopbackHttp = "http://127.0.0.1:18080/stream/tok/a%20b.flac?sig=a%2Bb"
        assertEquals(loopbackHttp, Cloud189Protocol.normalizeMediaStreamUrl(loopbackHttp))
        val localhostHttp = "http://localhost:8080/stream/tok/a.flac"
        assertEquals(localhostHttp, Cloud189Protocol.normalizeMediaStreamUrl(localhostHttp))

        // 2) parseLinkExpirationEpochMillis rejects relative TTLs (< 946_684_800L) and accepts epoch >= 946_684_800L
        assertNull(Cloud189Protocol.parseLinkExpirationEpochMillis("https://cdn.example.invalid/a.flac?expires=3600"))
        assertNull(Cloud189Protocol.parseLinkExpirationEpochMillis("https://cdn.example.invalid/a.flac?expire=946684799"))
        assertEquals(
            946_684_800_000L - 60_000L,
            Cloud189Protocol.parseLinkExpirationEpochMillis("https://cdn.example.invalid/a.flac?expires=946684800", 60_000L)
        )

        // 3) OkHttpUpstreamStreamOpener: http -> http 302 & 307 redirects preserve %XX signatures and Range header
        val capturedPaths = Collections.synchronizedList(mutableListOf<String>())
        val capturedRanges = Collections.synchronizedList(mutableListOf<String?>())
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { redirectSrv ->
            val srvThread = Thread {
                while (!redirectSrv.isClosed) {
                    val sock = runCatching { redirectSrv.accept() }.getOrNull() ?: break
                    runCatching {
                        sock.use { s ->
                            val r = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            val reqLine = r.readLine() ?: return@use
                            val path = reqLine.split(' ').getOrNull(1).orEmpty()
                            var rangeHdr: String? = null
                            while (true) {
                                val line = r.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.lowercase(java.util.Locale.US).startsWith("range:")) {
                                    rangeHdr = line.substringAfter(':').trim()
                                }
                            }
                            capturedPaths += path
                            capturedRanges += rangeHdr
                            val out = s.getOutputStream()
                            when {
                                path.startsWith("/hop1") -> {
                                    val loc = "/hop2/%E4%B8%AD%E6%96%87.flac?sig=a%2Bb%3Dc%2Fd"
                                    out.write("HTTP/1.1 302 Found\r\nLocation: $loc\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                }
                                path.startsWith("/hop2") -> {
                                    val loc = "http://127.0.0.1:${redirectSrv.localPort}/final/%E6%AD%8C.flac?sig=x%2By%3Dz%2Fw"
                                    out.write("HTTP/1.1 307 Temporary Redirect\r\nLocation: $loc\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                }
                                else -> {
                                    val body = "0123456789ABCDEF".toByteArray(Charsets.US_ASCII)
                                    out.write(
                                        ("HTTP/1.1 206 Partial Content\r\n" +
                                            "Content-Range: bytes 0-15/16\r\n" +
                                            "Content-Length: ${body.size}\r\n" +
                                            "Connection: close\r\n\r\n").toByteArray()
                                    )
                                    out.write(body)
                                }
                            }
                            out.flush()
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val opener = OkHttpUpstreamStreamOpener()
            val opened = opener.open(
                "http://127.0.0.1:${redirectSrv.localPort}/hop1?sig=init%2B1%3D2",
                "bytes=0-15"
            )
            val data = opened.useWithCancelAbort { opened.bodyStream.readBytes() }
            assertEquals("0123456789ABCDEF", data.toString(Charsets.US_ASCII))
            assertEquals(3, capturedPaths.size)
            assertEquals("/hop1?sig=init%2B1%3D2", capturedPaths[0])
            assertEquals("/hop2/%E4%B8%AD%E6%96%87.flac?sig=a%2Bb%3Dc%2Fd", capturedPaths[1])
            assertEquals("/final/%E6%AD%8C.flac?sig=x%2By%3Dz%2Fw", capturedPaths[2])
            assertEquals(listOf("bytes=0-15", "bytes=0-15", "bytes=0-15"), capturedRanges.toList())
            assertFalse(capturedPaths.any { it.contains("%25") })
            srvThread.interrupt()
        }

        // 4) Stale server-closed keep-alive socket recovers automatically on GET for mediaClient & OkHttpCloudTransport,
        //    while POST does NOT duplicate after bytes are transmitted, and same-origin 307/308 POST forwards body cleanly
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { kaSrv ->
            val acceptCount = AtomicInteger(0)
            val getCount = AtomicInteger(0)
            val postCount = AtomicInteger(0)
            val redirect307PostBody = AtomicReference<String?>(null)
            val srvThread = Thread {
                while (!kaSrv.isClosed) {
                    val sock = runCatching { kaSrv.accept() }.getOrNull() ?: break
                    val connNum = acceptCount.incrementAndGet()
                    Thread {
                        runCatching {
                            sock.use { s ->
                                val input = s.getInputStream()
                                val out = s.getOutputStream()
                                val reqLine = readAsciiLine(input) ?: return@use
                                val parts = reqLine.split(' ')
                                val method = parts.getOrNull(0).orEmpty()
                                val path = parts.getOrNull(1).orEmpty()
                                var contentLen = 0
                                while (true) {
                                    val h = readAsciiLine(input) ?: break
                                    if (h.isEmpty()) break
                                    if (h.lowercase(java.util.Locale.US).startsWith("content-length:")) {
                                        contentLen = h.substringAfter(':').trim().toIntOrNull() ?: 0
                                    }
                                }
                                val bodyBytes = if (contentLen > 0) ByteArray(contentLen).also { buf ->
                                    var off = 0
                                    while (off < contentLen) {
                                        val n = input.read(buf, off, contentLen - off)
                                        if (n <= 0) break
                                        off += n
                                    }
                                } else ByteArray(0)

                                when {
                                    path == "/stale-ka-get" -> {
                                        val c = getCount.incrementAndGet()
                                        out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: keep-alive\r\n\r\nok".toByteArray())
                                        out.flush()
                                        if (c == 1) {
                                            // Immediately close keep-alive socket after response so next pooled reuse sees stale EOF!
                                            Thread.sleep(30L)
                                        }
                                    }
                                    path == "/post-drop" -> {
                                        postCount.incrementAndGet()
                                        // Drop connection AFTER reading POST bytes -> retryOnConnectionFailure(false) MUST NOT duplicate POST!
                                    }
                                    path == "/post-307" -> {
                                        out.write("HTTP/1.1 307 Temporary Redirect\r\nLocation: /post-307-target\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                        out.flush()
                                    }
                                    path == "/post-307-target" -> {
                                        redirect307PostBody.set("$method:${bodyBytes.toString(Charsets.UTF_8)}")
                                        out.write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\ndone".toByteArray())
                                        out.flush()
                                    }
                                }
                            }
                        }
                    }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }

            val isolatedPool = okhttp3.ConnectionPool(4, 25L, java.util.concurrent.TimeUnit.SECONDS)
            val testMediaClient = CloudTuneHttp.mediaClient.newBuilder().connectionPool(isolatedPool).build()
            val mediaOpener = OkHttpUpstreamStreamOpener(client = testMediaClient, evictPoolOnClose = true)
            val kaUrl = "http://127.0.0.1:${kaSrv.localPort}/stale-ka-get"
            val r1 = mediaOpener.open(kaUrl, null)
            assertEquals("ok", r1.useWithCancelAbort { r1.bodyStream.readBytes().toString(Charsets.US_ASCII) })
            delay(80L) // Let server close idle keep-alive socket
            val r2 = mediaOpener.open(kaUrl, null)
            assertEquals("ok", r2.useWithCancelAbort { r2.bodyStream.readBytes().toString(Charsets.US_ASCII) })
            assertEquals(2, getCount.get())
            mediaOpener.close()

            val transport = OkHttpCloudTransport()
            // POST failure after bytes transmitted MUST NOT retry / duplicate POST
            var postFailed = false
            try {
                transport.send(
                    url = "http://127.0.0.1:${kaSrv.localPort}/post-drop",
                    method = "POST",
                    formBody = listOf("action" to "commit")
                )
            } catch (_: IOException) {
                postFailed = true
            }
            assertTrue("Dropped POST must fail instead of silently duplicating", postFailed)
            assertEquals("Non-idempotent POST must be sent exactly once", 1, postCount.get())

            // Same-origin 307 POST preserves method and body explicitly
            val resp307 = transport.send(
                url = "http://127.0.0.1:${kaSrv.localPort}/post-307",
                method = "POST",
                formBody = listOf("k" to "v1")
            )
            assertEquals(200, resp307.statusCode)
            assertEquals("done", resp307.text)
            assertEquals("POST:k=v1", redirect307PostBody.get())
            srvThread.interrupt()
        }

        // 5) External HTTP proxy Path 3 / Path 4 / ranged HEAD parity tests (independent of in-process audio tests)
        val tempRoot = Files.createTempDirectory("cloudtune-ext-proxy-parity").toFile()
        try {
            val cm = CacheManager(File(tempRoot, "cache"))
            val limiter = GlobalTransferLimiter(4)
            val smallPayload = ByteArray(10_000) { ((it * 17 + 3) and 0xFF).toByte() }
            val large200Payload = ByteArray(MediaCacheSession.MULTI_CONNECTION_THRESHOLD_BYTES.toInt() + 16_384) {
                ((it * 13 + 5) and 0xFF).toByte()
            }

            LocalStreamServer(
                limiter = limiter,
                opener = { url, rangeHeader ->
                    when {
                        url.contains("ranged-head") -> {
                            val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)
                            val resolved = parsed?.resolve(smallPayload.size.toLong())
                            if (parsed != null && resolved == null) {
                                OpenedUpstreamStream(
                                    statusCode = 416,
                                    headers = mapOf("content-range" to "bytes */${smallPayload.size}", "content-length" to "0"),
                                    bodyStream = ByteArrayInputStream(ByteArray(0))
                                )
                            } else {
                                val (s, e) = resolved ?: (0L to (smallPayload.size - 1L))
                                val slice = smallPayload.copyOfRange(s.toInt(), e.toInt() + 1)
                                OpenedUpstreamStream(
                                    statusCode = 206,
                                    headers = mapOf(
                                        "content-range" to "bytes $s-$e/${smallPayload.size}",
                                        "content-length" to slice.size.toString(),
                                        "accept-ranges" to "bytes"
                                    ),
                                    bodyStream = ByteArrayInputStream(slice),
                                    totalSize = smallPayload.size.toLong(),
                                    supportsRange = true
                                )
                            }
                        }
                        url.contains("large-200-only") -> {
                            // Upstream ignores Range header and ALWAYS replies 200 OK with full Content-Length
                            OpenedUpstreamStream(
                                statusCode = 200,
                                headers = mapOf("content-length" to large200Payload.size.toString()),
                                bodyStream = ByteArrayInputStream(large200Payload),
                                totalSize = null,
                                supportsRange = false
                            )
                        }
                        else -> {
                            // Unknown-length 200-only stream
                            OpenedUpstreamStream(
                                statusCode = 200,
                                headers = emptyMap(),
                                bodyStream = ByteArrayInputStream(large200Payload.copyOf(65_536)),
                                totalSize = null,
                                supportsRange = false
                            )
                        }
                    }
                }
            ).use { server ->
                // 5a) Path 4 ranged HEAD returns 206 + Content-Range + slice Content-Length, and 416 on OOB HEAD
                val headUrl = server.registerSource(
                    StreamSourceRegistration(
                        accountHash = "acctParity",
                        trackId = "trk-head",
                        remoteUrl = "https://cdn.example.invalid/ranged-head.flac",
                        cacheDestination = cm.cacheFile("trk-head", "ranged-head.flac"),
                        expectedSize = smallPayload.size.toLong(),
                        fileName = "ranged-head.flac",
                        cacheLimitBytes = 64L * 1024L * 1024L
                    ),
                    cm
                )
                val rangedHeadConn = (URL(headUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    setRequestProperty("Range", "bytes=100-199")
                }
                assertEquals(206, rangedHeadConn.responseCode)
                assertEquals("bytes 100-199/10000", rangedHeadConn.getHeaderField("Content-Range"))
                assertEquals("100", rangedHeadConn.getHeaderField("Content-Length"))

                val oobHeadConn = (URL(headUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    setRequestProperty("Range", "bytes=20000-20099")
                }
                assertEquals(416, oobHeadConn.responseCode)

                // 5b) Path 3 handles >= 4 MiB 200-only upstream with non-zero Range (skip-from-0 via MediaCacheSession, NOT 502!)
                val large200Url = server.registerSource(
                    StreamSourceRegistration(
                        accountHash = "acctParity",
                        trackId = "trk-large-200",
                        remoteUrl = "https://cdn.example.invalid/large-200-only.flac",
                        cacheDestination = cm.cacheFile("trk-large-200", "large-200-only.flac"),
                        expectedSize = large200Payload.size.toLong(),
                        fileName = "large-200-only.flac",
                        cacheLimitBytes = 64L * 1024L * 1024L
                    ),
                    cm
                )
                val seek200Conn = (URL(large200Url).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Range", "bytes=4096-8191")
                }
                assertEquals(206, seek200Conn.responseCode)
                assertEquals("bytes 4096-8191/${large200Payload.size}", seek200Conn.getHeaderField("Content-Range"))
                val sliceRead = seek200Conn.inputStream.use { it.readBytes() }
                assertArrayEquals(large200Payload.copyOfRange(4096, 8192), sliceRead)

                // 5c) Path 3 handles unknown-length 200-only asset sequentially without falling back to 502
                val unk200Url = server.registerSource(
                    StreamSourceRegistration(
                        accountHash = "acctParity",
                        trackId = "trk-unk-200",
                        remoteUrl = "https://cdn.example.invalid/unknown-200-only.flac",
                        cacheDestination = cm.cacheFile("trk-unk-200", "unknown-200-only.flac"),
                        expectedSize = MediaCacheSession.MULTI_CONNECTION_THRESHOLD_BYTES,
                        fileName = "unknown-200-only.flac",
                        cacheLimitBytes = 64L * 1024L * 1024L
                    ),
                    cm
                )
                val unkConn = URL(unk200Url).openConnection() as HttpURLConnection
                assertEquals(200, unkConn.responseCode)
                val unkBytes = unkConn.inputStream.use { it.readBytes() }
                assertArrayEquals(large200Payload.copyOf(65_536), unkBytes)

                // 5d) Path 3 unknown-length 200 OK with a client Range header MUST still transmit from offset 0 (RFC 9110)
                // Use a fresh trackId so 5c's completed EOF cache/length discovery cannot convert this request into a cached 206.
                val unkRanged200Url = server.registerSource(
                    StreamSourceRegistration(
                        accountHash = "acctParity",
                        trackId = "trk-unk-200-ranged",
                        remoteUrl = "https://cdn.example.invalid/unknown-200-only-ranged.flac",
                        cacheDestination = cm.cacheFile("trk-unk-200-ranged", "unknown-200-only-ranged.flac"),
                        expectedSize = MediaCacheSession.MULTI_CONNECTION_THRESHOLD_BYTES,
                        fileName = "unknown-200-only-ranged.flac",
                        cacheLimitBytes = 64L * 1024L * 1024L
                    ),
                    cm
                )
                val unkRangedConn = (URL(unkRanged200Url).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Range", "bytes=1000-1999")
                }
                assertEquals(200, unkRangedConn.responseCode)
                val unkRangedBytes = unkRangedConn.inputStream.use { it.readBytes() }
                assertArrayEquals(
                    "200 OK unknown-length response MUST start at byte 0 rather than reqStart",
                    large200Payload.copyOf(65_536),
                    unkRangedBytes
                )
            }

            // 6) OkHttpCloudTransport follows lenient Location containing raw brackets `[ ]` without URI failure
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { apiServer ->
                val bracketThread = Thread {
                    while (!apiServer.isClosed) {
                        val sock = runCatching { apiServer.accept() }.getOrNull() ?: break
                        runCatching {
                            sock.use { s ->
                                val reqLine = readAsciiLine(s.getInputStream()).orEmpty()
                                while (true) {
                                    val l = readAsciiLine(s.getInputStream()) ?: break
                                    if (l.isEmpty()) break
                                }
                                val resp = if (reqLine.startsWith("GET /start-bracket ")) {
                                    "HTTP/1.1 302 Found\r\nLocation: /api/v1/[bracket]/target?ok=1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                } else {
                                    val body = "{\"res_code\":0}"
                                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                                }
                                s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                                s.getOutputStream().flush()
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }

                val transport = OkHttpCloudTransport(CloudTuneHttp.apiClient)
                val resp = transport.send(
                    url = "http://127.0.0.1:${apiServer.localPort}/start-bracket",
                    method = "GET"
                )
                assertEquals(200, resp.statusCode)
                assertEquals("{\"res_code\":0}", resp.text)
            }

            // 7) Cloud189Client signed GET preserves httpStatusCode when 403/404 response carries JSON error body
            val fake403Transport = ScriptedHttpTransport { url, _, _, _, _ ->
                if (url.contains("getSessionForPC.action")) {
                    CloudHttpResponse(
                        statusCode = 200,
                        headers = emptyMap(),
                        body = """{"res_code":0,"loginName":"user@example.invalid","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray(Charsets.UTF_8)
                    )
                } else {
                    CloudHttpResponse(
                        statusCode = 403,
                        headers = mapOf("content-type" to "application/json"),
                        body = """{"res_code":"FileForbidden","res_message":"无权访问该文件"}""".toByteArray(Charsets.UTF_8)
                    )
                }
            }
            val fakeClient = Cloud189Client(transport = fake403Transport)
            fakeClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=f403")
            val err403 = runCatching { fakeClient.resolveDownloadUrl("file-403") }.exceptionOrNull()
            assertTrue("Expected CloudTuneException, got $err403", err403 is CloudTuneException)
            assertEquals(
                "Non-2xx JSON business error MUST preserve httpStatusCode=403",
                403,
                (err403 as CloudTuneException).httpStatusCode
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyCookieSanitizationHeaderUrlBoundariesSignDiagAndServerCloseRace(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-v152-proto-test").toFile()
        try {
            // 1) Cookie sanitization on Set-Cookie & importCookieHeader + strict header rejection (INVALID_HEADER)
            CloudTuneDiagLog.clear()
            val receivedCookieHeaders = Collections.synchronizedList(mutableListOf<String>())
            val serverHits = AtomicInteger(0)
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { srv ->
                val srvThread = Thread {
                    while (!srv.isClosed) {
                        val sock = runCatching { srv.accept() }.getOrNull() ?: break
                        runCatching {
                            sock.use { s ->
                                serverHits.incrementAndGet()
                                val reqLine = readAsciiLine(s.getInputStream()) ?: return@use
                                var cookieHdr = ""
                                while (true) {
                                    val line = readAsciiLine(s.getInputStream()) ?: break
                                    if (line.isEmpty()) break
                                    if (line.startsWith("Cookie:", ignoreCase = true)) {
                                        cookieHdr = line.substringAfter(':').trim()
                                    }
                                }
                                if (reqLine.startsWith("GET /check-cookie")) {
                                    receivedCookieHeaders.add(cookieHdr)
                                    val body = "{\"ok\":true}"
                                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                                    s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                                } else if (reqLine.startsWith("GET /set-cookie")) {
                                    val body = "{\"ok\":true}"
                                    val headerPrefix = (
                                        "HTTP/1.1 200 OK\r\n" +
                                            "Set-Cookie: GOOD_ASCII=abc123; Path=/\r\n" +
                                            "Set-Cookie: BAD_CTRL=foo\u0007bar; Path=/\r\n" +
                                            "Set-Cookie: BAD_CN="
                                        ).toByteArray(Charsets.ISO_8859_1)
                                    val cnBytes = "中文用户".toByteArray(Charsets.UTF_8)
                                    val headerSuffix = (
                                        "; Path=/\r\n" +
                                            "Content-Length: ${body.length}\r\n" +
                                            "Connection: close\r\n\r\n$body"
                                        ).toByteArray(Charsets.ISO_8859_1)
                                    s.getOutputStream().write(headerPrefix)
                                    s.getOutputStream().write(cnBytes)
                                    s.getOutputStream().write(headerSuffix)
                                } else if (reqLine.startsWith("GET /bad-redirect")) {
                                    val resp = "HTTP/1.1 302 Found\r\nLocation: javascript:alert(1)\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                                } else if (reqLine.startsWith("GET /proto-rel-redirect")) {
                                    val resp = "HTTP/1.1 302 Found\r\nLocation: //127.0.0.1:${srv.localPort}/check-cookie\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                                } else {
                                    val body = "{\"ok\":true}"
                                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                                    s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                                }
                                s.getOutputStream().flush()
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }

                val baseUrl = "http://127.0.0.1:${srv.localPort}"
                val transport = OkHttpCloudTransport(CloudTuneHttp.apiClient)

                // Set-Cookie containing non-ASCII & control char: stored by CookieManager, skipped cleanly on next request
                val setResp = transport.send("$baseUrl/set-cookie")
                assertEquals(200, setResp.statusCode)
                val checkResp = transport.send("$baseUrl/check-cookie")
                assertEquals(200, checkResp.statusCode)
                assertEquals(1, receivedCookieHeaders.size)
                assertTrue("Valid ASCII cookie must be sent verbatim", receivedCookieHeaders[0].contains("GOOD_ASCII=abc123"))
                assertFalse("Non-ASCII cookie must be skipped completely", receivedCookieHeaders[0].contains("BAD_CN"))
                assertFalse("Control-char cookie must be skipped completely", receivedCookieHeaders[0].contains("BAD_CTRL"))
                val cookieDiag1 = CloudTuneDiagLog.snapshot().lastOrNull { it.stage == "api" && it.op == "cookie_sanitize" }
                assertNotNull("Set-Cookie sanitization must emit op=cookie_sanitize", cookieDiag1)
                assertFalse(cookieDiag1!!.formattedLine.contains("GOOD_ASCII"))
                assertFalse(cookieDiag1.formattedLine.contains("BAD_CN"))

                // importCookieHeader with Chinese, embedded & trailing control chars (CRLF/BEL/NUL), and invalid cookie name
                CloudTuneDiagLog.clear()
                transport.clearCookies()
                transport.importCookieHeader(
                    baseUrl,
                    "GOOD_IMPORT=val_1; CN_COOKIE=中文值; CTRL_COOKIE=a\u0001b; TRAILING_CRLF=val\r\n; BELL_ONLY=\u0007; BAD\nNAME=x; BAD\u007FNAME=x; GOOD_TWO=val_2"
                )
                assertTrue(
                    "importCookieHeader skipping invalid pairs must emit op=cookie_sanitize",
                    CloudTuneDiagLog.snapshot().any { it.stage == "api" && it.op == "cookie_sanitize" }
                )
                receivedCookieHeaders.clear()
                val importCheck = transport.send("$baseUrl/check-cookie")
                assertEquals(200, importCheck.statusCode)
                assertTrue(receivedCookieHeaders[0].contains("GOOD_IMPORT=val_1"))
                assertTrue(receivedCookieHeaders[0].contains("GOOD_TWO=val_2"))
                assertFalse(receivedCookieHeaders[0].contains("CN_COOKIE"))
                assertFalse(receivedCookieHeaders[0].contains("CTRL_COOKIE"))
                assertFalse("Trailing CRLF cookie MUST be rejected whole-pair, not trimmed", receivedCookieHeaders[0].contains("TRAILING_CRLF"))
                assertFalse("BEL-only cookie MUST be rejected whole-pair, not trimmed to empty", receivedCookieHeaders[0].contains("BELL_ONLY"))
                assertFalse("Newline in cookie name MUST be rejected whole-pair", receivedCookieHeaders[0].contains("BAD"))

                // Protocol-relative Location redirect resolves cleanly on same origin
                val protoRelResp = transport.send("$baseUrl/proto-rel-redirect")
                assertEquals(200, protoRelResp.statusCode)

                // Invalid required auth header MUST fail immediately with INVALID_HEADER (never silently drop)
                val hitsBeforeBadHeader = serverHits.get()
                val badHeaderErr = runCatching {
                    transport.send(
                        url = "$baseUrl/check-cookie",
                        headers = mapOf("SessionKey" to "非法中文Key")
                    )
                }.exceptionOrNull()
                assertTrue("Expected CloudTuneException, got $badHeaderErr", badHeaderErr is CloudTuneException)
                assertEquals("INVALID_HEADER", (badHeaderErr as CloudTuneException).reasonCode)
                assertEquals("Request with invalid required header must NOT hit network", hitsBeforeBadHeader, serverHits.get())

                // Boundary 1: Initial malformed URL -> INVALID_MEDIA_URL
                val badInitErr = runCatching { transport.send("not-a-valid-url://bad host") }.exceptionOrNull()
                assertTrue(badInitErr is CloudTuneException)
                assertEquals("INVALID_MEDIA_URL", (badInitErr as CloudTuneException).reasonCode)

                // Boundary 2: Redirect target malformed / non-HTTP scheme -> INVALID_MEDIA_URL
                val badRedirErr = runCatching { transport.send("$baseUrl/bad-redirect") }.exceptionOrNull()
                assertTrue("Expected CloudTuneException on bad redirect, got $badRedirErr", badRedirErr is CloudTuneException)
                assertEquals("INVALID_MEDIA_URL", (badRedirErr as CloudTuneException).reasonCode)
            }

            // 2) normalizeMediaStreamUrl protocol-relative // + :8080 retention + %XX fidelity
            assertEquals(
                "https://cdn.example.invalid:8080/a%20b.flac?sig=a%2Bb%3Dc",
                Cloud189Protocol.normalizeMediaStreamUrl("http://cdn.example.invalid:8080/a%20b.flac?sig=a%2Bb%3Dc")
            )
            val protoRel = Cloud189Protocol.normalizeMediaStreamUrl(
                "//cdn.example.invalid/music/%E4%B8%AD%E6%96%87%20Track.flac?sig=a%2Bb%3Dc&amp;Expires=1893456000"
            )
            assertEquals(
                "https://cdn.example.invalid/music/%E4%B8%AD%E6%96%87%20Track.flac?sig=a%2Bb%3Dc&Expires=1893456000",
                protoRel
            )
            assertFalse("Protocol-relative normalization must never double-escape %", protoRel.contains("%25"))
            assertEquals(
                "https://cdn.example.invalid/a%20b.flac?sig=a%2Bb",
                Cloud189Protocol.normalizeMediaStreamUrl("//cdn.example.invalid:80/a%20b.flac?sig=a%2Bb")
            )
            assertEquals(
                "http://127.0.0.1:18080/stream/a%20b.flac?sig=a%2Bb",
                Cloud189Protocol.normalizeMediaStreamUrl("//127.0.0.1:18080/stream/a%20b.flac?sig=a%2Bb")
            )
            assertEquals(
                "http://[::1]:8080/stream/a.flac",
                Cloud189Protocol.normalizeMediaStreamUrl("//[::1]:8080/stream/a.flac")
            )
            assertEquals("//[", Cloud189Protocol.normalizeMediaStreamUrl("//["))
            assertEquals("//[]", Cloud189Protocol.normalizeMediaStreamUrl("//[]"))
            assertEquals("///path", Cloud189Protocol.normalizeMediaStreamUrl("///path"))

            // 3) Boundary 3 & 4: fetchDownloadUrlSingleFlight & recordResolvedEdgeUrl reject invalid URLs
            CloudTuneDiagLog.clear()
            val urlReturn = AtomicReference("not-a-valid-download-url")
            val apiTransport = ScriptedHttpTransport { url, _, _, _, _ ->
                if (url.contains("getSessionForPC.action")) {
                    CloudHttpResponse(
                        200,
                        emptyMap(),
                        """{"res_code":0,"loginName":"u@example.invalid","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray()
                    )
                } else {
                    CloudHttpResponse(
                        200,
                        emptyMap(),
                        """{"res_code":0,"fileDownloadUrl":"${urlReturn.get()}"}""".toByteArray()
                    )
                }
            }
            val apiClient = Cloud189Client(transport = apiTransport)
            apiClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=urltest")
            val invalidResolvedErr = runCatching { apiClient.resolveDownloadUrl("f-bad-url") }.exceptionOrNull()
            assertTrue("Expected CloudTuneException, got $invalidResolvedErr", invalidResolvedErr is CloudTuneException)
            assertEquals("INVALID_MEDIA_URL", (invalidResolvedErr as CloudTuneException).reasonCode)
            val urlResolveLog = CloudTuneDiagLog.snapshot().lastOrNull { it.stage == "api" && it.op == "url_resolve" }
            assertNotNull("fetchDownloadUrlSingleFlight failure must log stage=api op=url_resolve", urlResolveLog)
            assertEquals("api.cloud.189.cn", urlResolveLog!!.hostCategory)
            assertEquals("INVALID_MEDIA_URL", urlResolveLog.reasonCode)
            assertNotNull(urlResolveLog.durMs)

            // recordResolvedEdgeUrl ignores invalid URL so resolvedLinks is never poisoned
            apiClient.recordResolvedEdgeUrl("f-edge", ":::bad-edge-url")
            urlReturn.set("https://cdn.example.invalid/valid.m4a?expires=1893456000")
            assertEquals(
                "https://cdn.example.invalid/valid.m4a?expires=1893456000",
                apiClient.resolveDownloadUrl("f-edge")
            )

            // 4) sendSignedGetRaw signature exceptions record op=api_sign with CRYPTO_ERROR / URI_SYNTAX
            CloudTuneDiagLog.clear()
            apiClient.signatureComputer = { _, _, _, _, _ -> throw java.security.InvalidKeyException("empty key") }
            val cryptoErr = runCatching { apiClient.resolveDownloadUrl("f-sign-crypto") }.exceptionOrNull()
            assertTrue(cryptoErr is java.security.InvalidKeyException)
            val signCryptoLog = CloudTuneDiagLog.snapshot().lastOrNull { it.stage == "api" && it.op == "api_sign" }
            assertNotNull(signCryptoLog)
            assertEquals("CRYPTO_ERROR", signCryptoLog!!.reasonCode)
            assertEquals("InvalidKeyException", signCryptoLog.exc)
            assertNotNull(signCryptoLog.durMs)

            CloudTuneDiagLog.clear()
            apiClient.signatureComputer = { _, _, _, _, _ -> throw java.net.URISyntaxException("bad", "syntax") }
            val uriSignErr = runCatching { apiClient.resolveDownloadUrl("f-sign-uri") }.exceptionOrNull()
            assertTrue(uriSignErr is java.net.URISyntaxException)
            val signUriLog = CloudTuneDiagLog.snapshot().lastOrNull { it.stage == "api" && it.op == "api_sign" }
            assertNotNull(signUriLog)
            assertEquals("URI_SYNTAX", signUriLog!!.reasonCode)
            assertEquals("URISyntaxException", signUriLog.exc)

            // 5) OkHttpUpstreamStreamOpener invalid URL records stage=upstream with INVALID_MEDIA_URL + exc + durMs
            CloudTuneDiagLog.clear()
            val opener = OkHttpUpstreamStreamOpener(CloudTuneHttp.mediaClient)
            val upstreamBadErr = runCatching { opener.open("ftp://bad.example.invalid/song.m4a", null) }.exceptionOrNull()
            assertTrue("Expected CloudTuneException, got $upstreamBadErr", upstreamBadErr is CloudTuneException)
            assertEquals("INVALID_MEDIA_URL", (upstreamBadErr as CloudTuneException).reasonCode)
            val upstreamLog = CloudTuneDiagLog.snapshot().lastOrNull { it.stage == "upstream" }
            assertNotNull("Invalid upstream URL must record stage=upstream", upstreamLog)
            assertEquals("INVALID_MEDIA_URL", upstreamLog!!.reasonCode)
            assertEquals("CloudTuneException", upstreamLog.exc)
            assertNotNull(upstreamLog.durMs)

            // 6) LocalStreamServer close() concurrent race with registerInProcessSource / acquireInProcessLease / obtainOrCreateSession
            val cm = CacheManager(File(tempRoot, "close-race-cache"))
            val limiter = GlobalTransferLimiter(2, 4)
            repeat(12) { round ->
                val srv = LocalStreamServer(
                    limiter = limiter,
                    opener = { _, _ ->
                        OpenedUpstreamStream(200, emptyMap(), ByteArrayInputStream(ByteArray(16)), totalSize = 16L, supportsRange = true)
                    }
                )
                val reg = StreamSourceRegistration(
                    token = "race-tok-$round",
                    accountHash = "acct-race",
                    trackId = "trk-race-$round",
                    remoteUrl = "https://cdn.example.invalid/race.m4a",
                    cacheDestination = cm.cacheFile("trk-race-$round", "race.m4a"),
                    expectedSize = 16L,
                    fileName = "race.m4a",
                    cacheLimitBytes = 8L * 1024 * 1024
                )
                val jobs = listOf(
                    async(Dispatchers.IO) {
                        runCatching { srv.registerInProcessSource(reg, cm) }
                    },
                    async(Dispatchers.IO) {
                        runCatching { srv.obtainOrCreateSession(reg, cm) }
                    },
                    async(Dispatchers.IO) {
                        runCatching { srv.acquireInProcessLease("acct-race", reg.token)?.close() }
                    },
                    async(Dispatchers.IO) {
                        runCatching { srv.resolveInProcessSource("acct-race", reg.token) }
                    },
                    async(Dispatchers.IO) {
                        srv.close()
                        Result.success(Unit)
                    }
                )
                val outcomes = jobs.awaitAll()
                for (outcome in outcomes) {
                    val ex = outcome.exceptionOrNull()
                    if (ex != null) {
                        assertTrue("Concurrent close race must only throw CloudTuneException(SERVER_CLOSED), got $ex", ex is CloudTuneException)
                        val ce = ex as CloudTuneException
                        assertEquals("SERVER_CLOSED", ce.reasonCode)
                        assertFalse("SERVER_CLOSED must NEVER set isSessionExpired=true", ce.isSessionExpired)
                        assertFalse(ce.message.orEmpty().contains("会话已失效"))
                        assertFalse(ce.message.orEmpty().contains("请重新登录"))
                    }
                }
                // Post-close deterministic checks
                assertTrue(srv.isServerClosed)
                assertNull(srv.acquireInProcessLease("acct-race", reg.token))
                assertNull(srv.resolveInProcessSource("acct-race", reg.token))
                val regAfterClose = runCatching { srv.registerInProcessSource(reg, cm) }.exceptionOrNull()
                assertTrue(regAfterClose is CloudTuneException && regAfterClose.reasonCode == "SERVER_CLOSED")
                val sessAfterClose = runCatching { srv.obtainOrCreateSession(reg, cm) }.exceptionOrNull()
                assertTrue(sessAfterClose is CloudTuneException && sessAfterClose.reasonCode == "SERVER_CLOSED")
            }

            // 7) Chained session revokes racing with LocalStreamServer.close() must NEVER deadlock or drop completionGate
            withTimeout(10_000L) {
                repeat(20) { round ->
                    val srv = LocalStreamServer(
                        limiter = limiter,
                        opener = { _, _ ->
                            OpenedUpstreamStream(200, emptyMap(), ByteArrayInputStream(ByteArray(32)), totalSize = 32L, supportsRange = true)
                        }
                    )
                    val reg1 = StreamSourceRegistration(
                        token = "chain-tok-a-$round",
                        accountHash = "acct-chain",
                        trackId = "trk-chain-$round",
                        remoteUrl = "https://cdn.example.invalid/chain.m4a",
                        cacheDestination = cm.cacheFile("trk-chain-$round", "chain.m4a"),
                        expectedSize = 32L,
                        fileName = "chain.m4a",
                        cacheLimitBytes = 8L * 1024 * 1024
                    )
                    val reg2 = reg1.copy(token = "chain-tok-b-$round", expectedSize = 64L)
                    srv.registerInProcessSource(reg1, cm)
                    val s1 = srv.obtainOrCreateSession(reg1, cm)
                    val registerJob = async(Dispatchers.IO) { runCatching { srv.registerInProcessSource(reg2, cm) } }
                    val revoke1Job = async(Dispatchers.IO) { srv.revokeSource(reg1.token) }
                    val revoke2Job = async(Dispatchers.IO) { srv.revokeSource(reg2.token) }
                    val closeJob = async(Dispatchers.IO) { srv.close() }
                    val regOutcome = registerJob.await()
                    revoke1Job.await()
                    revoke2Job.await()
                    closeJob.await()
                    val regErr = regOutcome.exceptionOrNull()
                    if (regErr != null) {
                        assertTrue(
                            "registerInProcessSource racing with close() must only throw CloudTuneException(SERVER_CLOSED), got $regErr",
                            regErr is CloudTuneException
                        )
                        val ce = regErr as CloudTuneException
                        assertEquals("SERVER_CLOSED", ce.reasonCode)
                        assertFalse("SERVER_CLOSED must NEVER set isSessionExpired=true", ce.isSessionExpired)
                    }
                    assertTrue(srv.isServerClosed)
                    assertTrue("Previously obtained session s1 must be revoked after close()", s1.isSessionRevoked)
                }
            }

            // 8) Concurrent session replacement/revocation on an OPEN server must retry acquireOrCreateSessionCore and NEVER misreport SERVER_CLOSED
            withTimeout(10_000L) {
                val srvOpen = LocalStreamServer(
                    limiter = limiter,
                    opener = { _, _ ->
                        OpenedUpstreamStream(200, emptyMap(), ByteArrayInputStream(ByteArray(32)), totalSize = 32L, supportsRange = true)
                    }
                )
                try {
                    val regDeterministic = StreamSourceRegistration(
                        token = "replace-det-tok",
                        accountHash = "acct-replace",
                        trackId = "trk-replace-det",
                        remoteUrl = "https://cdn.example.invalid/replace-det.m4a",
                        cacheDestination = cm.cacheFile("trk-replace-det", "replace-det.m4a"),
                        expectedSize = 32L,
                        fileName = "replace-det.m4a",
                        cacheLimitBytes = 8L * 1024 * 1024
                    )
                    srvOpen.registerInProcessSource(regDeterministic, cm)
                    var firstCreated: MediaCacheSession? = null
                    val triggered = AtomicBoolean(false)
                    srvOpen.onPostCreateBeforeValidateForTest = { created ->
                        if (triggered.compareAndSet(false, true)) {
                            firstCreated = created
                            // Simulate concurrent revoke/replacement between put() and stillValidAfterCreate on an OPEN server
                            srvOpen.revokeSource(regDeterministic.token)
                        }
                    }
                    val recovered = srvOpen.obtainOrCreateSession(regDeterministic, cm)
                    srvOpen.onPostCreateBeforeValidateForTest = null
                    assertTrue("Deterministic post-create revoke hook must have fired", triggered.get())
                    assertNotNull(firstCreated)
                    assertTrue("Revoked first session must be marked revoked", firstCreated!!.isSessionRevoked)
                    assertNotSame("obtainOrCreateSession must loop and create a fresh replacement session instead of returning null/SERVER_CLOSED", firstCreated, recovered)
                    assertFalse("Replacement session on open server must remain active", recovered.isSessionRevoked)
                    assertFalse("Server must remain open", srvOpen.isServerClosed)
                    srvOpen.releaseSharedSessionIfUnreferenced(regDeterministic.accountHash, regDeterministic.trackId, recovered)
                    srvOpen.awaitPendingSessionFinalizerForTest(regDeterministic.accountHash, regDeterministic.trackId)

                    // Multi-threaded concurrent replacement & revoke stress on open server must never throw SERVER_CLOSED
                    repeat(25) { round ->
                        val regA = StreamSourceRegistration(
                            token = "replace-race-a-$round",
                            accountHash = "acct-replace-race",
                            trackId = "trk-replace-race-$round",
                            remoteUrl = "https://cdn.example.invalid/replace-race.m4a",
                            cacheDestination = cm.cacheFile("trk-replace-race-$round", "replace-race.m4a"),
                            expectedSize = 32L,
                            fileName = "replace-race.m4a",
                            cacheLimitBytes = 8L * 1024 * 1024
                        )
                        val regB = regA.copy(token = "replace-race-b-$round")
                        srvOpen.registerInProcessSource(regA, cm)
                        val obtainJob = async(Dispatchers.IO) { srvOpen.obtainOrCreateSession(regA, cm) }
                        val replaceJob = async(Dispatchers.IO) {
                            srvOpen.revokeSource(regA.token)
                            srvOpen.registerInProcessSource(regB, cm)
                            srvOpen.revokeSource(regB.token)
                        }
                        val obtained = obtainJob.await()
                        replaceJob.await()
                        assertNotNull(obtained)
                        assertFalse(srvOpen.isServerClosed)
                        srvOpen.releaseSharedSessionIfUnreferenced(regA.accountHash, regA.trackId)
                    }
                } finally {
                    srvOpen.close()
                }
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifySingleFlightUrlResolveDispatchesOffCallerThreadAndCancelsCleanlyOnPreStartRevoke(): Unit = runBlocking {
        val callerExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "cloudtune-fake-main-caller").apply { isDaemon = true }
        }
        val callerDispatcher = callerExecutor.asCoroutineDispatcher()
        try {
            val callerThread = withContext(callerDispatcher) { Thread.currentThread() }
            val sendCalls = AtomicInteger(0)
            val observedTransportThreads = Collections.synchronizedList(mutableListOf<Thread>())
            val observedIoBlockThreads = Collections.synchronizedList(mutableListOf<Thread>())

            val transport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    return when {
                        url.contains("getSessionForPC.action") -> CloudHttpResponse(
                            200,
                            emptyMap(),
                            """{"res_code":0,"loginName":"sf-thread@example.invalid","sessionKey":"sk-sf","sessionSecret":"ss-sf"}""".toByteArray()
                        )
                        url.contains("getFileDownloadUrl.action") -> {
                            sendCalls.incrementAndGet()
                            observedTransportThreads.add(Thread.currentThread())
                            withContext(Dispatchers.IO) {
                                observedIoBlockThreads.add(Thread.currentThread())
                                CloudHttpResponse(
                                    200,
                                    emptyMap(),
                                    """{"res_code":0,"fileDownloadUrl":"https://cdn.example.invalid/sf.m4a?expires=1893456000"}""".toByteArray()
                                )
                            }
                        }
                        else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
                    }
                }

                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }

            // 1) resolveDownloadUrl and refreshDownloadUrl MUST dispatch off the caller thread (even with nested withContext(Dispatchers.IO))
            val client = Cloud189Client(transport = transport)
            client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=sf1")
            val resolved = withContext(callerDispatcher) {
                client.resolveDownloadUrl("file-off-main-1")
            }
            assertEquals("https://cdn.example.invalid/sf.m4a?expires=1893456000", resolved)
            assertEquals(1, sendCalls.get())
            assertTrue("transport.send must execute off caller thread", observedTransportThreads.all { it !== callerThread })
            assertTrue("nested withContext(Dispatchers.IO) must execute off caller thread", observedIoBlockThreads.all { it !== callerThread })

            observedTransportThreads.clear()
            observedIoBlockThreads.clear()
            val refreshed = withContext(callerDispatcher) {
                client.refreshDownloadUrl("file-off-main-1", failedUrl = resolved)
            }
            assertEquals("https://cdn.example.invalid/sf.m4a?expires=1893456000", refreshed)
            assertEquals(2, sendCalls.get())
            assertTrue("refreshDownloadUrl transport.send must execute off caller thread", observedTransportThreads.all { it !== callerThread })
            assertTrue("refreshDownloadUrl nested withContext(Dispatchers.IO) must execute off caller thread", observedIoBlockThreads.all { it !== callerThread })
            assertEquals(0, client.inFlightLinkResolutionCountForTest())

            // 2) Real OkHttpCloudTransport path: OkHttp interceptor executes off caller thread (no NetworkOnMainThreadException)
            val okHttpInterceptorThread = AtomicReference<Thread?>(null)
            val okClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    okHttpInterceptorThread.set(Thread.currentThread())
                    val req = chain.request()
                    val bodyJson = if (req.url.encodedPath.contains("getSessionForPC.action")) {
                        """{"res_code":0,"loginName":"okhttp@example.invalid","sessionKey":"sk-ok","sessionSecret":"ss-ok"}"""
                    } else {
                        """{"res_code":0,"fileDownloadUrl":"https://cdn.example.invalid/okhttp-off-main.m4a?expires=1893456000"}"""
                    }
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(bodyJson.toByteArray(Charsets.UTF_8).toResponseBody(null))
                        .build()
                }
                .build()
            val realTransportClient = Cloud189Client(transport = OkHttpCloudTransport(client = okClient, getClient = okClient))
            realTransportClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=ok")
            okHttpInterceptorThread.set(null)
            val realResolved = withContext(callerDispatcher) {
                realTransportClient.resolveDownloadUrl("file-real-okhttp")
            }
            assertEquals("https://cdn.example.invalid/okhttp-off-main.m4a?expires=1893456000", realResolved)
            val actualOkThread = okHttpInterceptorThread.get()
            assertTrue(
                "OkHttpCloudTransport.send -> call.execute() must run off caller thread (caller=${callerThread.name}, actual=${actualOkThread?.name})",
                actualOkThread != null && actualOkThread !== callerThread
            )

            // 3) Pre-attach logout/revoke race (clearSessionImmediate & invalidateInFlightAuth) must never invoke transport or hang
            for (useInvalidate in listOf(false, true)) {
                sendCalls.set(0)
                val raceClient = Cloud189Client(transport = transport)
                raceClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=race-pre")
                raceClient.onBeforeSingleFlightAttachJobForTest = {
                    raceClient.onBeforeSingleFlightAttachJobForTest = null
                    if (useInvalidate) raceClient.invalidateInFlightAuth() else raceClient.clearSessionImmediate()
                }
                val err = withTimeout(5_000L) {
                    runCatching {
                        withContext(callerDispatcher) { raceClient.resolveDownloadUrl("file-pre-attach-$useInvalidate") }
                    }.exceptionOrNull()
                }
                assertTrue("Pre-attach revoke must throw CloudTuneException(isSessionExpired=true), got $err", err is CloudTuneException && err.isSessionExpired)
                assertEquals("Pre-attach revoke must not invoke transport.send", 0, sendCalls.get())
                assertEquals(0, raceClient.inFlightLinkResolutionCountForTest())
            }

            // 4) Post-attach pre-start logout race must cancel lazy job cleanly, never invoke transport, and never hang
            sendCalls.set(0)
            val postAttachClient = Cloud189Client(transport = transport)
            postAttachClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=race-post")
            postAttachClient.onBeforeSingleFlightStartForTest = {
                postAttachClient.onBeforeSingleFlightStartForTest = null
                postAttachClient.clearSessionImmediate()
            }
            val postErr = withTimeout(5_000L) {
                runCatching {
                    withContext(callerDispatcher) { postAttachClient.resolveDownloadUrl("file-post-attach") }
                }.exceptionOrNull()
            }
            assertTrue("Post-attach pre-start logout must throw CloudTuneException(isSessionExpired=true), got $postErr", postErr is CloudTuneException && postErr.isSessionExpired)
            assertEquals("Post-attach pre-start logout must not invoke transport.send", 0, sendCalls.get())
            assertEquals(0, postAttachClient.inFlightLinkResolutionCountForTest())

            // 5) Sole waiter cancellation aborts in-flight job cleanly without leaking map entry; shared waiter survives sibling cancel
            val entered = CompletableDeferred<Unit>()
            val jobCancelled = CompletableDeferred<Unit>()
            val gateTransport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    if (url.contains("getSessionForPC.action")) {
                        return CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"waiter@example.invalid","sessionKey":"sk-w","sessionSecret":"ss-w"}""".toByteArray())
                    }
                    entered.complete(Unit)
                    try {
                        delay(30_000L)
                    } catch (ce: CancellationException) {
                        jobCancelled.complete(Unit)
                        throw ce
                    }
                    return CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileDownloadUrl":"https://cdn.example.invalid/never.m4a"}""".toByteArray())
                }

                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }
            val cancelClient = Cloud189Client(transport = gateTransport)
            cancelClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=cancel")
            val soleWaiter = launch(callerDispatcher) {
                cancelClient.resolveDownloadUrl("file-cancel-sole")
            }
            withTimeout(5_000L) { entered.await() }
            soleWaiter.cancelAndJoin()
            withTimeout(5_000L) { jobCancelled.await() }
            assertEquals(0, cancelClient.inFlightLinkResolutionCountForTest())

            // 5b) Shared waiter survives sibling cancellation without aborting in-flight single-flight resolution
            val sharedEntered = CompletableDeferred<Unit>()
            val sharedRelease = CompletableDeferred<Unit>()
            val sharedCalls = AtomicInteger(0)
            val sharedTransport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    if (url.contains("getSessionForPC.action")) {
                        return CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"shared@example.invalid","sessionKey":"sk-sh","sessionSecret":"ss-sh"}""".toByteArray())
                    }
                    sharedCalls.incrementAndGet()
                    sharedEntered.complete(Unit)
                    sharedRelease.await()
                    return CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileDownloadUrl":"https://cdn.example.invalid/shared-ok.m4a?expires=1893456000"}""".toByteArray())
                }

                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }
            val sharedClient = Cloud189Client(transport = sharedTransport)
            sharedClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=shared")
            val w1 = async(callerDispatcher) { sharedClient.resolveDownloadUrl("file-shared-1") }
            withTimeout(5_000L) { sharedEntered.await() }
            val w2 = async(callerDispatcher) { sharedClient.resolveDownloadUrl("file-shared-1") }
            // FIFO single-threaded callerDispatcher guarantees w2 has entered entry.deferred.await() before this runs
            withTimeout(5_000L) {
                withContext(callerDispatcher) {}
                w1.cancelAndJoin()
                sharedRelease.complete(Unit)
                assertEquals("https://cdn.example.invalid/shared-ok.m4a?expires=1893456000", w2.await())
            }
            assertEquals("Shared waiters must coalesce into 1 upstream call", 1, sharedCalls.get())
            assertEquals(0, sharedClient.inFlightLinkResolutionCountForTest())

            // 6) Post-start pre-entry external scope cancellation (job.start()==true, queued before entering try):
            //    invokeOnCompletion must complete deferred and evict map entry without invoking transport or hanging!
            sendCalls.set(0)
            val queuedRunnable = CompletableDeferred<Runnable>()
            val preEntryClient = Cloud189Client(transport = transport)
            preEntryClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=pre-entry")
            preEntryClient.singleFlightDispatcherForTest = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    queuedRunnable.complete(block)
                }
            }
            val preEntryCall = async(callerDispatcher) {
                runCatching { preEntryClient.resolveDownloadUrl("file-pre-entry-cancel") }.exceptionOrNull()
            }
            val heldBlock = withTimeout(5_000L) { queuedRunnable.await() }
            preEntryClient.cancelSingleFlightChildrenForTest()
            // Simulate IO worker picking up the already-cancelled queued runnable before entering try
            heldBlock.run()
            val preEntryErr = withTimeout(5_000L) { preEntryCall.await() }
            assertTrue("Post-start pre-entry cancel must fail with session-expired CloudTuneException, got $preEntryErr", preEntryErr is CloudTuneException && preEntryErr.isSessionExpired)
            assertEquals("Post-start pre-entry cancel must never invoke transport.send", 0, sendCalls.get())
            assertEquals(0, preEntryClient.inFlightLinkResolutionCountForTest())

            // 7) Post-start pre-entry non-cancellation dispatch failure (RejectedExecutionException):
            //    invokeOnCompletion must evict map entry (zero leak!) and wake waiter without hanging!
            sendCalls.set(0)
            val rejectClient = Cloud189Client(transport = transport)
            rejectClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=reject")
            rejectClient.singleFlightDispatcherForTest = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    throw java.util.concurrent.RejectedExecutionException("simulated pool rejection")
                }
            }
            val rejectErr = withTimeout(5_000L) {
                runCatching {
                    withContext(callerDispatcher) { rejectClient.resolveDownloadUrl("file-reject-dispatch") }
                }.exceptionOrNull()
            }
            assertTrue("Dispatch rejection must propagate failure without hanging, got $rejectErr", rejectErr != null)
            assertEquals(0, sendCalls.get())
            assertEquals("Dispatch rejection must evict inFlightLinkResolutions entry", 0, rejectClient.inFlightLinkResolutionCountForTest())

            // 8) signedGetJson must fail fast on terminal IOException wrapping NetworkOnMainThreadException (no retries)
            val nomtApiCalls = AtomicInteger(0)
            val nomtTransport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    if (url.contains("getSessionForPC.action")) {
                        return CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"nomt@example.invalid","sessionKey":"sk-n","sessionSecret":"ss-n"}""".toByteArray())
                    }
                    nomtApiCalls.incrementAndGet()
                    throw java.io.IOException("wrapped nomt", android.os.NetworkOnMainThreadException())
                }

                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }
            val nomtClient = Cloud189Client(transport = nomtTransport)
            nomtClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=nomt")
            val nomtErr = runCatching { nomtClient.listRemoteFolder("-11", "root", "") }.exceptionOrNull()
            assertTrue("Expected wrapped NetworkOnMainThreadException, got $nomtErr", nomtErr is java.io.IOException && nomtErr.cause is android.os.NetworkOnMainThreadException)
            assertEquals("Terminal wrapped NetworkOnMainThreadException must not be retried by signedGetJson", 1, nomtApiCalls.get())

            // 9) Regression for CME in clearResolvedLinkStateLocked(): TWO concurrent unstarted lazy single-flight resolutions
            //    for different files while clearSessionImmediate() runs must NEVER throw ConcurrentModificationException and
            //    must clear activeSession, persistedCredential, cookies, and inFlightLinkResolutions cleanly.
            val multiLazySendCalls = AtomicInteger(0)
            val multiLazyClearCookiesCalls = AtomicInteger(0)
            val multiLazyTransport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    if (url.contains("getSessionForPC.action")) {
                        return CloudHttpResponse(
                            200,
                            emptyMap(),
                            """{"res_code":0,"loginName":"multilazy@example.invalid","sessionKey":"sk-ml","sessionSecret":"ss-ml","accessToken":"at-ml","refreshToken":"rt-ml"}""".toByteArray()
                        )
                    }
                    multiLazySendCalls.incrementAndGet()
                    return CloudHttpResponse(
                        200,
                        emptyMap(),
                        """{"res_code":0,"fileDownloadUrl":"https://cdn.example.invalid/multilazy.m4a?expires=1893456000"}""".toByteArray()
                    )
                }

                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {
                    multiLazyClearCookiesCalls.incrementAndGet()
                }
            }
            val twoThreadExec = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
                Thread(r, "cloudtune-multi-lazy-caller").apply { isDaemon = true }
            }
            val twoThreadDispatcher = twoThreadExec.asCoroutineDispatcher()
            try {
                val multiLazyClient = Cloud189Client(transport = multiLazyTransport)
                multiLazyClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=multilazy")
                assertNotNull("Expected activeSession before clearSessionImmediate", multiLazyClient.activeSession)
                assertNotNull("Expected persistedCredential before clearSessionImmediate", multiLazyClient.persistedCredential)

                val bothPausedBeforeStart = java.util.concurrent.CountDownLatch(2)
                val releaseAfterClear = java.util.concurrent.CountDownLatch(1)
                multiLazyClient.onBeforeSingleFlightStartForTest = {
                    bothPausedBeforeStart.countDown()
                    releaseAfterClear.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                }
                val callA = async(twoThreadDispatcher) {
                    runCatching { multiLazyClient.resolveDownloadUrl("file-multi-lazy-A") }.exceptionOrNull()
                }
                val callB = async(twoThreadDispatcher) {
                    runCatching { multiLazyClient.resolveDownloadUrl("file-multi-lazy-B") }.exceptionOrNull()
                }
                assertTrue(
                    "Both concurrent lazy single-flight resolutions must reach pre-start hook",
                    bothPausedBeforeStart.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                )
                assertEquals(2, multiLazyClient.inFlightLinkResolutionCountForTest())
                try {
                    // Must NOT throw ConcurrentModificationException when cancelling 2+ unstarted lazy jobs
                    multiLazyClient.clearSessionImmediate()
                } finally {
                    releaseAfterClear.countDown()
                }
                assertNull("activeSession must be cleared by clearSessionImmediate()", multiLazyClient.activeSession)
                assertNull("persistedCredential must be cleared by clearSessionImmediate()", multiLazyClient.persistedCredential)
                assertFalse("isAuthenticated must be false after clearSessionImmediate()", multiLazyClient.isAuthenticated)
                assertEquals("transport.clearCookies() must be invoked", 1, multiLazyClearCookiesCalls.get())
                assertEquals("inFlightLinkResolutions must be empty after clearSessionImmediate()", 0, multiLazyClient.inFlightLinkResolutionCountForTest())
                val errA = withTimeout(5_000L) { callA.await() }
                val errB = withTimeout(5_000L) { callB.await() }
                assertTrue("Call A must fail with session-expired CloudTuneException, got $errA", errA is CloudTuneException && errA.isSessionExpired)
                assertTrue("Call B must fail with session-expired CloudTuneException, got $errB", errB is CloudTuneException && errB.isSessionExpired)
                assertEquals("Unstarted lazy jobs cancelled by clearSessionImmediate must not call transport.send", 0, multiLazySendCalls.get())

                // 10) Sole waiter cancelled in pre-start window (after shouldStart=true, before launchedJob.start()):
                //     immediate cancellation observer must cancel attached lazy job so transport.send is NEVER invoked!
                sendCalls.set(0)
                val preStartSoleClient = Cloud189Client(transport = transport)
                preStartSoleClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=pre-start-sole")
                val preStartSoleJobRef = AtomicReference<kotlinx.coroutines.Job?>(null)
                preStartSoleClient.onBeforeSingleFlightStartForTest = {
                    preStartSoleClient.onBeforeSingleFlightStartForTest = null
                    preStartSoleJobRef.get()?.cancel()
                }
                val preStartSoleJob = launch(callerDispatcher, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    preStartSoleClient.resolveDownloadUrl("file-pre-start-sole-cancel")
                }
                preStartSoleJobRef.set(preStartSoleJob)
                preStartSoleJob.start()
                withTimeout(5_000L) { preStartSoleJob.join() }
                assertTrue("Sole waiter cancelled before start() must finish cancelled", preStartSoleJob.isCancelled)
                assertEquals("Sole waiter cancelled before start() must NEVER invoke transport.send", 0, sendCalls.get())
                assertEquals(0, preStartSoleClient.inFlightLinkResolutionCountForTest())

                // 10b) Launching waiter cancelled in pre-start window WHILE a coalesced sibling waiter has joined:
                //      launching waiter cancels cleanly, shared job still starts for sibling waiter (zero hang)!
                sendCalls.set(0)
                val preStartSharedClient = Cloud189Client(transport = transport)
                preStartSharedClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=pre-start-shared")
                val w1PausedBeforeStart = java.util.concurrent.CountDownLatch(1)
                val releaseW1BeforeStart = java.util.concurrent.CountDownLatch(1)
                preStartSharedClient.onBeforeSingleFlightStartForTest = {
                    preStartSharedClient.onBeforeSingleFlightStartForTest = null
                    w1PausedBeforeStart.countDown()
                    releaseW1BeforeStart.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                }
                val preStartW1 = launch(twoThreadDispatcher) {
                    preStartSharedClient.resolveDownloadUrl("file-pre-start-shared-cancel")
                }
                assertTrue(
                    "Launching waiter w1 must pause in pre-start window",
                    w1PausedBeforeStart.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                )
                val preStartW2 = async(callerDispatcher) {
                    preStartSharedClient.resolveDownloadUrl("file-pre-start-shared-cancel")
                }
                // Wait for w2 to join entry.waiterIds and suspend on entry.deferred.await() on single-threaded callerDispatcher
                withTimeout(5_000L) { withContext(callerDispatcher) {} }
                preStartW1.cancel()
                releaseW1BeforeStart.countDown()
                withTimeout(5_000L) { preStartW1.join() }
                assertTrue("Launching waiter w1 must finish cancelled", preStartW1.isCancelled)
                val w2Resolved = withTimeout(5_000L) { preStartW2.await() }
                assertEquals("https://cdn.example.invalid/sf.m4a?expires=1893456000", w2Resolved)
                assertEquals("Coalesced sibling waiter must trigger exactly 1 upstream resolve", 1, sendCalls.get())
                assertEquals(0, preStartSharedClient.inFlightLinkResolutionCountForTest())

                // 9b) invalidateInFlightAuth() with TWO concurrent unstarted lazy single-flight resolutions
                //     must NEVER throw ConcurrentModificationException and must clear inFlightLinkResolutions cleanly.
                multiLazySendCalls.set(0)
                val invClient = Cloud189Client(transport = multiLazyTransport)
                invClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=invlazy")
                val invBothPaused = java.util.concurrent.CountDownLatch(2)
                val invRelease = java.util.concurrent.CountDownLatch(1)
                invClient.onBeforeSingleFlightStartForTest = {
                    invBothPaused.countDown()
                    invRelease.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                }
                val invCallA = async(twoThreadDispatcher) {
                    runCatching { invClient.resolveDownloadUrl("file-inv-lazy-A") }.exceptionOrNull()
                }
                val invCallB = async(twoThreadDispatcher) {
                    runCatching { invClient.resolveDownloadUrl("file-inv-lazy-B") }.exceptionOrNull()
                }
                assertTrue(
                    "Both concurrent lazy single-flight resolutions must reach pre-start hook for invalidateInFlightAuth",
                    invBothPaused.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                )
                assertEquals(2, invClient.inFlightLinkResolutionCountForTest())
                try {
                    invClient.invalidateInFlightAuth()
                } finally {
                    invRelease.countDown()
                }
                assertEquals(0, invClient.inFlightLinkResolutionCountForTest())
                val invErrA = withTimeout(5_000L) { invCallA.await() }
                val invErrB = withTimeout(5_000L) { invCallB.await() }
                assertTrue("invalidateInFlightAuth Call A must fail with session-expired CloudTuneException, got $invErrA", invErrA is CloudTuneException && invErrA.isSessionExpired)
                assertTrue("invalidateInFlightAuth Call B must fail with session-expired CloudTuneException, got $invErrB", invErrB is CloudTuneException && invErrB.isSessionExpired)
                assertEquals("invalidateInFlightAuth cancelled lazy jobs must not call transport.send", 0, multiLazySendCalls.get())

                // 10c) Calling callerJob.cancelChildren() while caller coroutine remains active MUST NOT spuriously
                //      detach/abort single-flight resolution (or throw false SESSION_EXPIRED)!
                sendCalls.set(0)
                val cancelChildrenClient = Cloud189Client(transport = transport)
                cancelChildrenClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=cancel-children")
                val cancelChildrenResolved = withTimeout(5_000L) {
                    async(callerDispatcher) {
                        val selfJob = coroutineContext[kotlinx.coroutines.Job]!!
                        cancelChildrenClient.onBeforeSingleFlightStartForTest = {
                            cancelChildrenClient.onBeforeSingleFlightStartForTest = null
                            kotlinx.coroutines.Job(selfJob) // sibling child
                            selfJob.cancelChildren()
                        }
                        cancelChildrenClient.resolveDownloadUrl("file-cancel-children")
                    }.await()
                }
                assertEquals("https://cdn.example.invalid/sf.m4a?expires=1893456000", cancelChildrenResolved)
                assertEquals(1, sendCalls.get())
                assertEquals(0, cancelChildrenClient.inFlightLinkResolutionCountForTest())

                // 10d) Launching waiter cancelled BEFORE entry.job is attached while coalesced sibling has joined:
                //      shared job must still attach and start for sibling waiter (zero hang)!
                sendCalls.set(0)
                val preAttachSharedClient = Cloud189Client(transport = transport)
                preAttachSharedClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=pre-attach-shared")
                val w1PausedBeforeAttach = java.util.concurrent.CountDownLatch(1)
                val releaseW1BeforeAttach = java.util.concurrent.CountDownLatch(1)
                preAttachSharedClient.onBeforeSingleFlightAttachJobForTest = {
                    preAttachSharedClient.onBeforeSingleFlightAttachJobForTest = null
                    w1PausedBeforeAttach.countDown()
                    releaseW1BeforeAttach.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                }
                val attachW1 = launch(twoThreadDispatcher) {
                    preAttachSharedClient.resolveDownloadUrl("file-pre-attach-shared")
                }
                assertTrue(
                    "Launching waiter must pause before attaching job",
                    w1PausedBeforeAttach.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                )
                val attachW2 = async(callerDispatcher) {
                    preAttachSharedClient.resolveDownloadUrl("file-pre-attach-shared")
                }
                withTimeout(5_000L) { withContext(callerDispatcher) {} }
                attachW1.cancel()
                releaseW1BeforeAttach.countDown()
                withTimeout(5_000L) { attachW1.join() }
                assertTrue("Pre-attach cancelled launching waiter must finish cancelled", attachW1.isCancelled)
                assertEquals("https://cdn.example.invalid/sf.m4a?expires=1893456000", withTimeout(5_000L) { attachW2.await() })
                assertEquals(1, sendCalls.get())
                assertEquals(0, preAttachSharedClient.inFlightLinkResolutionCountForTest())

                // 10e) Multi-thread concurrent cancel stress on resolveDownloadUrl: zero hangs, zero leaked map entries
                val stressClient = Cloud189Client(transport = transport)
                stressClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=stress-cancel")
                repeat(40) { round ->
                    withTimeout(5_000L) {
                        val j = launch(twoThreadDispatcher) {
                            runCatching { stressClient.resolveDownloadUrl("file-stress-cancel-$round") }
                        }
                        val c = launch(Dispatchers.Default) {
                            j.cancel()
                        }
                        j.join()
                        c.join()
                    }
                    assertEquals("Round $round must not leak inFlightLinkResolutions entry", 0, stressClient.inFlightLinkResolutionCountForTest())
                }
            } finally {
                twoThreadDispatcher.close()
                twoThreadExec.shutdownNow()
            }
        } finally {
            callerDispatcher.close()
            callerExecutor.shutdownNow()
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }
}
