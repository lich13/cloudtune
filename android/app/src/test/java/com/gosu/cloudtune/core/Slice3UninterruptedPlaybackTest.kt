package com.gosu.cloudtune.core

import com.gosu.cloudtune.data.AccountStore
import com.gosu.cloudtune.ui.CloudTuneAppRuntime
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Slice3UninterruptedPlaybackTest {

    private suspend fun readExact(session: MediaCacheSession, offset: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val n = session.readThroughSession(offset + filled.toLong(), out, filled, length - filled, offset + length.toLong())
            if (n <= 0) break
            filled += n
        }
        return if (filled == length) out else out.copyOf(filled)
    }

    @Test
    fun verifyLinkExpirationDualPlatformContract() {
        // 1) expired= absolute epoch seconds (2030-01-01T00:00:00Z = 1893456000)
        val expiredSecUrl = "https://cdn.example.invalid/track.flac?expired=1893456000&sign=abc"
        assertEquals(1_893_455_940_000L, Cloud189Protocol.parseLinkExpirationEpochMillis(expiredSecUrl, 60_000L))
        assertFalse(Cloud189Protocol.isLinkNearExpiry(expiredSecUrl, nowEpochMillis = 1_893_455_900_000L))
        assertTrue(Cloud189Protocol.isLinkNearExpiry(expiredSecUrl, nowEpochMillis = 1_893_455_950_000L))

        // 2) expired= absolute epoch millis
        val expiredMsUrl = "https://cdn.example.invalid/track.flac?expired=1893456000000"
        assertEquals(1_893_455_940_000L, Cloud189Protocol.parseLinkExpirationEpochMillis(expiredMsUrl, 60_000L))

        // 3) x-oss-expires WITHOUT x-oss-date MUST NOT be treated as epoch
        val ossNoDateUrl = "https://oss.example.invalid/track.flac?x-oss-expires=3600"
        assertNull(Cloud189Protocol.parseLinkExpirationEpochMillis(ossNoDateUrl, 60_000L))

        // 4) x-oss-expires WITH valid ISO8601 basic x-oss-date (2026-06-01T12:00:00Z = 1780315200000 + 3600000 - 60000)
        val ossWithDateUrl = "https://oss.example.invalid/track.flac?x-oss-date=20260601T120000Z&x-oss-expires=3600"
        assertEquals(1_780_318_740_000L, Cloud189Protocol.parseLinkExpirationEpochMillis(ossWithDateUrl, 60_000L))
        assertFalse(Cloud189Protocol.isLinkNearExpiry(ossWithDateUrl, nowEpochMillis = 1_780_318_700_000L))
        assertTrue(Cloud189Protocol.isLinkNearExpiry(ossWithDateUrl, nowEpochMillis = 1_780_318_750_000L))
    }

    @Test
    fun verifyRfc9110CrossCdnValidatorRefusesBlindSpliceOnMissingEtag() = runBlocking {
        val strongV1 = AssetVersionValidator(etag = "\"v1\"", lastModified = null)
        val weakV1 = AssetVersionValidator(etag = "W/\"v1\"", lastModified = null)
        val strongV2 = AssetVersionValidator(etag = "\"v2\"", lastModified = null)
        val noEtag = AssetVersionValidator(etag = null, lastModified = "Mon, 01 Jan 2024 00:00:00 GMT")

        assertTrue(strongV1.matches(weakV1))
        assertFalse(strongV1.matches(strongV2))
        assertFalse(strongV1.matches(noEtag))
        assertFalse(strongV1.matches(null))

        val root = Files.createTempDirectory("cloudtune-s3-rfc").toFile()
        try {
            val cm = CacheManager(root)
            val limiter = GlobalTransferLimiter(maxPermits = 4)
            val totalLen = 12_000_000L
            val v1Bytes = ByteArray(totalLen.toInt()) { 0x11 }
            val v2Bytes = ByteArray(totalLen.toInt()) { 0x22 }
            val switchedToNode2 = AtomicBoolean(false)

            val opener = UpstreamStreamOpener { _, rangeHeader ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)
                val resolved = parsed?.resolve(totalLen) ?: (0L to (totalLen - 1L))
                val isNode2 = switchedToNode2.get()
                val src = if (isNode2) v2Bytes else v1Bytes
                val slice = src.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                val hdrs = LinkedHashMap<String, String>()
                hdrs["content-range"] = "bytes ${resolved.first}-${resolved.second}/$totalLen"
                hdrs["content-length"] = slice.size.toString()
                if (!isNode2) {
                    hdrs["etag"] = "\"v1\""
                }
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = hdrs,
                    bodyStream = ByteArrayInputStream(slice),
                    totalSize = totalLen,
                    supportsRange = true,
                    validator = AssetVersionValidator.fromHeaders(hdrs)
                )
            }

            MediaCacheSession(
                registration = StreamSourceRegistration(
                    accountHash = "acctRfc",
                    trackId = "rfc-track",
                    remoteUrl = "https://cdn1.example.invalid/rfc.flac",
                    cacheDestination = cm.cacheFile("rfc-track", "rfc.flac"),
                    expectedSize = totalLen,
                    fileName = "rfc.flac",
                    cacheLimitBytes = 64L * 1024 * 1024,
                    cacheThreads = 1
                ),
                cacheManager = cm,
                limiter = limiter,
                opener = opener
            ).use { session ->
                session.attachReader(0L)
                session.ensureMetadataProbed()
                val headBuf = readExact(session, 0L, 4096)
                assertArrayEquals(ByteArray(4096) { 0x11 }, headBuf)
                val epochBefore = session.currentStorageEpoch

                // Switch to node 2 (same length, mutated bytes, NO ETag) beyond the initial 8 MiB prefetch window
                // -> MUST reset epoch, never blind-splice!
                switchedToNode2.set(true)
                val farBuf = readExact(session, 11_500_000L, 4096)
                assertArrayEquals(ByteArray(4096) { 0x22 }, farBuf)
                assertTrue(session.currentStorageEpoch > epochBefore)

                val rereadHead = readExact(session, 0L, 4096)
                assertArrayEquals(ByteArray(4096) { 0x22 }, rereadHead)
                session.detachReader()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyProactiveRefresh503RecoveryNoRangeSkipEnospcMemoryAndSharedReuse() = runBlocking {
        val root = Files.createTempDirectory("cloudtune-s3-core").toFile()
        try {
            val cm = CacheManager(root)
            val limiter = GlobalTransferLimiter(maxPermits = 4)
            val expiredUrl = "https://cdn.example.invalid/song.flac?expired=1000000000"
            val freshUrl = "https://cdn.example.invalid/song.flac?expired=2100000000"

            // 1) Proactive link refresh + 503 origin self-recovery + shared ensureFullyCached
            val payload = ByteArray(256_000) { idx -> ((idx * 13) and 0xFF).toByte() }
            val refreshCalls = AtomicInteger(0)
            val saw503 = AtomicInteger(0)
            val opener1 = UpstreamStreamOpener { url, rangeHeader ->
                assertEquals("Expired URL must be proactively refreshed before hitting upstream", freshUrl, url)
                if (saw503.getAndIncrement() == 0) {
                    return@UpstreamStreamOpener OpenedUpstreamStream(
                        statusCode = 503,
                        headers = emptyMap(),
                        bodyStream = ByteArrayInputStream(ByteArray(0))
                    )
                }
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)
                val resolved = parsed?.resolve(payload.size.toLong()) ?: (0L to (payload.size - 1L))
                val slice = payload.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/${payload.size}",
                        "content-length" to slice.size.toString()
                    ),
                    bodyStream = ByteArrayInputStream(slice),
                    totalSize = payload.size.toLong(),
                    supportsRange = true
                )
            }
            MediaCacheSession(
                registration = StreamSourceRegistration(
                    accountHash = "acctS3",
                    trackId = "resilient-1",
                    remoteUrl = expiredUrl,
                    cacheDestination = cm.cacheFile("resilient-1", "resilient.flac"),
                    expectedSize = payload.size.toLong(),
                    fileName = "resilient.flac",
                    cacheLimitBytes = 64L * 1024 * 1024,
                    cacheThreads = 2
                ),
                cacheManager = cm,
                limiter = limiter,
                opener = opener1,
                urlRefresher = { _, _ ->
                    refreshCalls.incrementAndGet()
                    freshUrl
                }
            ).use { sess1 ->
                val cached = sess1.ensureFullyCached(TransferPriority.ACTIVE_STREAM_WINDOW, parallelThreads = 2)
                assertTrue(refreshCalls.get() >= 1)
                assertTrue(saw503.get() >= 1)
                assertArrayEquals(payload, cached.readBytes())
            }

            // 2) 200-only upstream (supportsRange == false) non-zero offset resume via sequential skip-from-0
            val seqPayload = ByteArray(128_000) { idx -> ((idx * 7 + 3) and 0xFF).toByte() }
            val seqOpener = UpstreamStreamOpener { _, _ ->
                OpenedUpstreamStream(
                    statusCode = 200,
                    headers = mapOf("content-length" to seqPayload.size.toString()),
                    bodyStream = ByteArrayInputStream(seqPayload),
                    totalSize = seqPayload.size.toLong(),
                    supportsRange = false
                )
            }
            MediaCacheSession(
                registration = StreamSourceRegistration(
                    accountHash = "acctS3",
                    trackId = "no-range-1",
                    remoteUrl = freshUrl,
                    cacheDestination = cm.cacheFile("no-range-1", "norange.flac"),
                    expectedSize = seqPayload.size.toLong(),
                    fileName = "norange.flac",
                    cacheLimitBytes = 64L * 1024 * 1024,
                    cacheThreads = 1
                ),
                cacheManager = cm,
                limiter = limiter,
                opener = seqOpener
            ).use { sess2 ->
                sess2.attachReader(80_000L)
                sess2.ensureMetadataProbed()
                assertEquals(false, sess2.knownSupportsRange)
                val out = ByteArray(16_384)
                assertEquals(16_384, sess2.readThroughSession(80_000L, out, 0, out.size, 96_384L))
                assertArrayEquals(seqPayload.copyOfRange(80_000, 96_384), out)
                sess2.detachReader()
            }

            // 3) ENOSPC bounded memory passthrough: reads exact bytes from RAM and NEVER marks persisted intervals!
            val memPayload = ByteArray(196_608) { idx -> ((idx * 17) and 0xFF).toByte() }
            val memOpener = UpstreamStreamOpener { _, rangeHeader ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)
                val resolved = parsed?.resolve(memPayload.size.toLong()) ?: (0L to (memPayload.size - 1L))
                val slice = memPayload.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/${memPayload.size}",
                        "content-length" to slice.size.toString()
                    ),
                    bodyStream = ByteArrayInputStream(slice),
                    totalSize = memPayload.size.toLong(),
                    supportsRange = true
                )
            }
            MediaCacheSession(
                registration = StreamSourceRegistration(
                    accountHash = "acctS3",
                    trackId = "enospc-1",
                    remoteUrl = freshUrl,
                    cacheDestination = cm.cacheFile("enospc-1", "enospc.flac"),
                    expectedSize = memPayload.size.toLong(),
                    fileName = "enospc.flac",
                    cacheLimitBytes = 64L * 1024 * 1024,
                    cacheThreads = 1
                ),
                cacheManager = cm,
                limiter = limiter,
                opener = memOpener
            ).use { sess3 ->
                sess3.simulateDiskFullOnWriteForTest = true
                sess3.attachReader(0L)
                sess3.ensureMetadataProbed()
                val out = readExact(sess3, 0L, 65_536)
                assertArrayEquals(memPayload.copyOfRange(0, 65_536), out)
                assertTrue(sess3.isMemoryPassthroughActive)
                assertTrue(sess3.memoryPassthroughCoveredBytes >= 65_536L)
                // Persisted intervals MUST remain 0
                assertEquals(0L, sess3.currentCoveredIntervals().totalCoveredBytes)
                sess3.detachReader()
                assertNull(cm.existingCachedFile("enospc-1"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyNetworkEpochCancelsActiveOkHttpCallAndOfflineRecoveryWakes() = runBlocking {
        // 1) Network switch cancels active OkHttp Call tagged with older networkEpoch immediately!
        ServerSocket(0).use { server ->
            val acceptThread = Thread {
                runCatching {
                    val sock = server.accept()
                    Thread.sleep(10_000L)
                    sock.close()
                }
            }.apply { isDaemon = true; start() }

            val monitor = CloudTuneNetworkMonitor(null)
            monitor.simulateNetworkTransitionForTest(online = true, transportKey = "wifi", networkHandle = 101L)
            val opener = OkHttpUpstreamStreamOpener()
            val startNs = System.nanoTime()
            var threw = false
            supervisorScope {
                val pending = async {
                    opener.open("http://127.0.0.1:${server.localPort}/hang.flac", null)
                }
                delay(150L)
                // Switch Wi-Fi -> 5G: advances networkEpoch -> CloudTuneHttp.onNetworkEpochAdvanced cancels old Call immediately!
                monitor.simulateNetworkTransitionForTest(online = true, transportKey = "cellular", networkHandle = 202L)

                try {
                    pending.await().closeGracefully()
                } catch (_: Throwable) {
                    threw = true
                }
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("Hanging OkHttp call must be aborted immediately on network epoch advance", threw)
            assertTrue("Abort must complete quickly (< 4000ms), actual=${elapsedMs}ms", elapsedMs < 4_000L)
            acceptThread.interrupt()
        }

        // 2) Offline -> WAITING_FOR_NETWORK -> online wakes recovery in-place (preserving position & obeying user pause!)
        val root = Files.createTempDirectory("cloudtune-s3-vm").toFile()
        try {
            val runtime = CloudTuneAppRuntime(
                appContext = null,
                accountStore = AccountStore(root),
                credentialStore = null,
                enableLiveLoops = false
            )
            runtime.retryBaseDelayMs = 10L
            runtime.isAuthenticated = true
            runtime.accountStorageKey = "s3-android@example.invalid"
            val track = TrackSummary("t-off", "Elevator.flac", "Music", 2_000_000L)
            runtime.activeTrack = track
            runtime.currentTrackId = track.id
            runtime.currentTime = 57.25

            runtime.networkMonitor.simulateNetworkTransitionForTest(online = false, transportKey = "offline", networkHandle = null)
            runtime.handlePlaybackError(
                track = track,
                message = "socket closed",
                wasLoopback = true,
                explicitIsDecode = false,
                resumePositionMs = 57_250L
            )
            assertEquals(PlaybackRecoveryState.WAITING_FOR_NETWORK, runtime.recoveryState)
            // Position MUST NOT reset to 0.0 during recovery!
            assertEquals(57.25, runtime.currentTime, 0.01)

            // User explicitly pauses during WAITING_FOR_NETWORK -> cancels recovery and stays IDLE even when network returns!
            runtime.togglePlayback()
            assertEquals(PlaybackRecoveryState.IDLE, runtime.recoveryState)
            assertFalse(runtime.isPlaying)

            runtime.networkMonitor.simulateNetworkTransitionForTest(online = true, transportKey = "wifi", networkHandle = 303L)
            delay(50L)
            assertEquals(PlaybackRecoveryState.IDLE, runtime.recoveryState)
            assertFalse(runtime.isPlaying)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyDefaultMobileConcurrencyLimitsAndGlobalPermitContract() {
        assertEquals(4, AccountSettings.DEFAULT_CACHE_THREADS)
        assertEquals(8, AccountSettings.DEFAULT_DOWNLOAD_THREADS)
        assertEquals(16, AccountSettings.MAX_CACHE_THREADS)
        assertEquals(32, AccountSettings.MAX_DOWNLOAD_THREADS)
        val limiter = GlobalTransferLimiter()
        assertEquals(36, limiter.maxPermits)
    }

    @Test
    fun verifyOnlineBackoffRetryModeAndDualStateHandoffPreservesActiveToken() = runBlocking {
        val root = Files.createTempDirectory("cloudtune-s3-handoff").toFile()
        try {
            val blockResolve = CompletableDeferred<Unit>()
            val failCount = AtomicInteger(0)
            val transport = ScriptedHttpTransport { url, _, _, _, _ ->
                when {
                    url.contains("getSessionForPC.action") ->
                        CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"s3@example.invalid","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray())
                    url.contains("getFileDownloadUrl.action") -> {
                        if (url.contains("fileId=track-slow")) {
                            blockResolve.await()
                        }
                        if (url.contains("fileId=track-503")) {
                            failCount.incrementAndGet()
                            return@ScriptedHttpTransport CloudHttpResponse(503, emptyMap(), ByteArray(0))
                        }
                        CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileDownloadUrl":"https://cdn.example.invalid/ok.flac"}""".toByteArray())
                    }
                    else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
                }
            }
            val client = Cloud189Client(transport)
            client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=s3")
            val rt = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = client,
                accountStore = AccountStore(root),
                credentialStore = null,
                enableLiveLoops = true,
                dispatcher = kotlinx.coroutines.Dispatchers.Default,
                ioDispatcher = kotlinx.coroutines.Dispatchers.IO
            )
            try {
                rt.activateAccount("s3@example.invalid", "s3@example.invalid")
                rt.retryBaseDelayMs = 5L
                rt.allowIndefiniteOnlineBackoff = true
                rt.networkMonitor.simulateNetworkTransitionForTest(online = true, transportKey = "wifi", networkHandle = 11L)

                // 1) Online origin 503 after maxRecoveryAttempts MUST enter ONLINE_BACKOFF_RETRY (not permanent fail or waitingForNetwork)
                val track503 = TrackSummary("track-503", "Origin503.flac", "Music", 1_048_576L)
                rt.activeTrack = track503
                rt.currentTrackId = track503.id
                rt.currentTime = 19.5
                repeat(PlaybackDecisionPolicy.MAX_RECOVERY_ATTEMPTS + 1) {
                    rt.handlePlaybackError(
                        track = track503,
                        message = "HTTP 503",
                        wasLoopback = true,
                        explicitIsDecode = false,
                        resumePositionMs = 19_500L
                    )
                }
                assertEquals(PlaybackRecoveryState.ONLINE_BACKOFF_RETRY, rt.recoveryState)
                assertEquals(19.5, rt.currentTime, 0.01)

                // 2) Dual-state handoff: starting a slow next track MUST NOT revoke activeAudioSourceToken before new track is ready!
                val trackA = TrackSummary("track-a", "A.flac", "Music", 1_048_576L)
                val trackSlow = TrackSummary("track-slow", "Slow.flac", "Music", 1_048_576L)
                rt.playTrack(trackA, modeOverride = PlaybackMode.STREAM_CACHE)
                val waitA = System.nanoTime() + 5_000_000_000L
                while (rt.activeAudioSourceToken == null && System.nanoTime() < waitA) {
                    delay(10L)
                }
                val tokenA = rt.activeAudioSourceToken
                assertNotNull("Expected activeAudioSourceToken for track A", tokenA)

                // Now trigger trackSlow (whose resolveDownloadUrl hangs on blockResolve)
                rt.playTrack(trackSlow, modeOverride = PlaybackMode.STREAM_CACHE)
                delay(50L)
                assertEquals("Dual-state handoff must keep prior activeAudioSourceToken alive until new track is ready", tokenA, rt.activeAudioSourceToken)

                // Cancel via logout cleanly cleans up
                blockResolve.complete(Unit)
                rt.logout()
                assertNull(rt.activeAudioSourceToken)
            } finally {
                blockResolve.complete(Unit)
                rt.streamServer?.close()
                rt.networkMonitor.stop()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyLargeTrackEnospcBoundedRequestsOversizedFastFailStaleEpochCancelAndBoundedOnlineBackoff() = runBlocking {
        // 1) Stale-epoch registerActiveCall immediately cancels the Call (prevents concurrent epoch-advance race)
        val curEpoch = CloudTuneHttp.currentNetworkEpoch
        val dummyCall = CloudTuneHttp.mediaClient.newCall(
            okhttp3.Request.Builder().url("http://127.0.0.1:1/never").build()
        )
        CloudTuneHttp.registerActiveCall(dummyCall, epoch = curEpoch - 1L)
        assertTrue("Call registered with stale epoch must be cancelled immediately", dummyCall.isCanceled())

        val root = Files.createTempDirectory("cloudtune-s3-edge-android").toFile()
        try {
            val cm = CacheManager(root)
            val limiter = GlobalTransferLimiter(maxPermits = 4)
            val freshUrl = "https://cdn.example.invalid/large.flac?expired=2100000000"

            // 2) 5 MiB track (>= 4 MiB MULTI_CONNECTION_THRESHOLD_BYTES) under ENOSPC must NOT loop infinitely!
            val largeTotal = 5L * 1024L * 1024L
            val upstreamOpens = AtomicInteger(0)
            val largeOpener = UpstreamStreamOpener { _, rangeHeader ->
                upstreamOpens.incrementAndGet()
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)
                val resolved = parsed?.resolve(largeTotal) ?: (0L to (largeTotal - 1L))
                val len = (resolved.second - resolved.first + 1L).toInt()
                val startByte = (resolved.first and 0xFFL).toInt()
                val slice = ByteArray(len) { i -> ((startByte + i) and 0xFF).toByte() }
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/$largeTotal",
                        "content-length" to len.toString()
                    ),
                    bodyStream = ByteArrayInputStream(slice),
                    totalSize = largeTotal,
                    supportsRange = true
                )
            }
            MediaCacheSession(
                registration = StreamSourceRegistration(
                    accountHash = "acctEdge",
                    trackId = "enospc-5mb",
                    remoteUrl = freshUrl,
                    cacheDestination = cm.cacheFile("enospc-5mb", "enospc5mb.flac"),
                    expectedSize = largeTotal,
                    fileName = "enospc5mb.flac",
                    cacheLimitBytes = 64L * 1024L * 1024L,
                    cacheThreads = 2
                ),
                cacheManager = cm,
                limiter = limiter,
                opener = largeOpener
            ).use { sess ->
                sess.simulateDiskFullOnWriteForTest = true
                sess.attachReader(0L)
                sess.ensureMetadataProbed()
                val chunk = readExact(sess, 0L, 1_572_864)
                assertEquals(1_572_864, chunk.size)
                assertTrue(sess.isMemoryPassthroughActive)
                assertEquals(0L, sess.currentCoveredIntervals().totalCoveredBytes)
                assertTrue("Bounded RAM window must not loop/thrash, opens=${upstreamOpens.get()}", upstreamOpens.get() <= 20)
                sess.detachReader()
            }

            // 3) Oversized video ensureFullyCached fails fast (< 2s, never hangs 10s!)
            val oversizedTotal = 20L * 1024L * 1024L
            val oversizedOpener = UpstreamStreamOpener { _, rangeHeader ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)
                val resolved = parsed?.resolve(oversizedTotal) ?: (0L to 1L)
                val len = minOf(64L, resolved.second - resolved.first + 1L).toInt()
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.first + len - 1}/$oversizedTotal",
                        "content-length" to len.toString()
                    ),
                    bodyStream = ByteArrayInputStream(ByteArray(len) { 0x55 }),
                    totalSize = oversizedTotal,
                    supportsRange = true
                )
            }
            MediaCacheSession(
                registration = StreamSourceRegistration(
                    accountHash = "acctEdge",
                    trackId = "oversized-vid",
                    remoteUrl = freshUrl,
                    cacheDestination = cm.cacheFile("oversized-vid", "movie.mp4"),
                    expectedSize = oversizedTotal,
                    fileName = "movie.mp4",
                    cacheLimitBytes = 16L * 1024L * 1024L,
                    cacheThreads = 1
                ),
                cacheManager = cm,
                limiter = limiter,
                opener = oversizedOpener
            ).use { oversizedSess ->
                val startNs = System.nanoTime()
                var threw = false
                try {
                    oversizedSess.ensureFullyCached(TransferPriority.ACTIVE_STREAM_WINDOW, parallelThreads = 1)
                } catch (_: IOException) {
                    threw = true
                }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                assertTrue("Oversized ensureFullyCached must throw fast", threw)
                assertTrue("Oversized ensureFullyCached must fail fast (<2000ms), actual=${elapsedMs}ms", elapsedMs < 2_000L)
            }

            // 4) Bounded ONLINE_BACKOFF_RETRY transitions to FAILED_PERMANENT once MAX_ONLINE_BACKOFF_ATTEMPTS is exceeded
            val rt = CloudTuneAppRuntime(
                appContext = null,
                accountStore = AccountStore(root),
                credentialStore = null,
                enableLiveLoops = false
            )
            rt.isAuthenticated = true
            rt.accountStorageKey = "s3-bound@example.invalid"
            rt.allowIndefiniteOnlineBackoff = true
            rt.retryBaseDelayMs = 1L
            rt.networkMonitor.simulateNetworkTransitionForTest(online = true, transportKey = "wifi", networkHandle = 77L)
            val track = TrackSummary("t-bound", "Bound.flac", "Music", 1_048_576L)
            rt.activeTrack = track
            rt.currentTrackId = track.id
            val totalToExceed = PlaybackDecisionPolicy.MAX_RECOVERY_ATTEMPTS + RecoveryRetryPolicy.MAX_ONLINE_BACKOFF_ATTEMPTS + 2
            repeat(totalToExceed) {
                if (rt.recoveryState != PlaybackRecoveryState.FAILED_PERMANENT) {
                    rt.handlePlaybackError(
                        track = track,
                        message = "HTTP 503",
                        wasLoopback = true,
                        explicitIsDecode = false,
                        resumePositionMs = 5_000L
                    )
                }
            }
            assertEquals(PlaybackRecoveryState.FAILED_PERMANENT, rt.recoveryState)
        } finally {
            root.deleteRecursively()
        }
    }
}
