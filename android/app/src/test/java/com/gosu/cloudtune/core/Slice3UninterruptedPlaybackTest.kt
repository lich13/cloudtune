package com.gosu.cloudtune.core

import com.gosu.cloudtune.data.AccountStore
import com.gosu.cloudtune.media.AudioMetadataHelper
import com.gosu.cloudtune.ui.CloudTuneAppRuntime
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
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
            val n = session.readThroughSession(offset + filled.toLong(), out, filled, length - filled)
            if (n <= 0) break
            filled += n
        }
        return if (filled == length) out else out.copyOf(filled)
    }

    private fun rangeAssetStream(rangeHeader: String?, total: Long, mul: Long = 17L): OpenedUpstreamStream {
        val resolved = RangeHeaderValidator.parseRequestRange(rangeHeader)?.resolve(total) ?: (0L to (total - 1L))
        val len = (resolved.second - resolved.first + 1L).toInt()
        return OpenedUpstreamStream(
            statusCode = 206,
            headers = mapOf(
                "content-range" to "bytes ${resolved.first}-${resolved.second}/$total",
                "content-length" to len.toString()
            ),
            bodyStream = ByteArrayInputStream(makePeriodicBytes(len, startOffset = resolved.first, mul = mul)),
            totalSize = total,
            supportsRange = true
        )
    }

    private fun trackRegistration(cm: CacheManager, trackId: String, fileName: String, total: Long) = StreamSourceRegistration(
        accountHash = "acctWindow",
        trackId = trackId,
        remoteUrl = "https://cdn.example.invalid/$fileName",
        cacheDestination = cm.cacheFile(trackId, fileName),
        expectedSize = total,
        fileName = fileName,
        cacheLimitBytes = 256L * 1024 * 1024,
        cacheThreads = 4
    )

    @Test
    fun verifySequentialReadKeepsRequestCountBoundedAndReportsZeroSpeedOnceDrained(): Unit = runBlocking {
        val root = Files.createTempDirectory("cloudtune-window-count").toFile()
        try {
            val cm = CacheManager(root)
            val total = 32L * 1024 * 1024
            val opens = AtomicInteger(0)
            val statuses = java.util.concurrent.CopyOnWriteArrayList<TransferStatus?>()
            MediaCacheSession(
                registration = trackRegistration(cm, "seq-count", "seq.flac", total),
                cacheManager = cm,
                limiter = GlobalTransferLimiter(),
                opener = { _, rangeHeader ->
                    opens.incrementAndGet()
                    rangeAssetStream(rangeHeader, total)
                },
                onStatusUpdate = { _, _, status -> statuses.add(status) }
            ).use { sess ->
                sess.attachReader(0L)
                sess.ensureMetadataProbed()
                val buf = ByteArray(32_768)
                var off = 0L
                while (off < total) {
                    val n = sess.readThroughSession(off, buf, 0, buf.size)
                    assertTrue(n > 0)
                    assertEquals(periodicByte(off, 17L), buf[0])
                    off += n
                }
                assertTrue("Reading a 32 MiB track in 32 KiB steps must not issue a request per read, opens=${opens.get()}", opens.get() <= 40)
                awaitUntil { cm.peekCachedFile("seq-count") != null && !sess.hasInFlightTransferWork }
                awaitUntil { statuses.lastOrNull()?.bytesPerSecond == 0L }
                assertEquals("running", statuses.last()?.state)
                sess.detachReader()
                assertNull(statuses.last())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyFailedReadAheadStopsRetryingAndLeavesNoStaleErrorBehind(): Unit = runBlocking {
        val root = Files.createTempDirectory("cloudtune-window-offline").toFile()
        try {
            val cm = CacheManager(root)
            val total = 12L * 1024 * 1024
            val offline = AtomicBoolean(true)
            val failedOpens = AtomicInteger(0)
            MediaCacheSession(
                registration = trackRegistration(cm, "offline-window", "offline.flac", total),
                cacheManager = cm,
                limiter = GlobalTransferLimiter(),
                opener = { _, rangeHeader ->
                    val start = RangeHeaderValidator.parseRequestRange(rangeHeader)?.start ?: 0L
                    if (offline.get() && start >= 1_048_576L) {
                        failedOpens.incrementAndGet()
                        throw IOException("network unreachable")
                    }
                    rangeAssetStream(rangeHeader, total)
                }
            ).use { sess ->
                sess.attachReader(0L)
                sess.ensureMetadataProbed()
                assertEquals(65_536, readExact(sess, 0L, 65_536).size)
                awaitUntil { failedOpens.get() > 0 && !sess.hasInFlightTransferWork }
                val settled = failedOpens.get()
                assertEquals(65_536, readExact(sess, 65_536L, 65_536).size)
                delay(300L)
                assertEquals("Read-ahead must stay paused while the playhead has not moved on", settled, failedOpens.get())
                assertFalse(sess.hasInFlightTransferWork)

                offline.set(false)
                val resumed = readExact(sess, 0L, 4 * 1024 * 1024)
                assertArrayEquals("Playback reaching the failed gap must refetch it, not replay the old error", makePeriodicBytes(4 * 1024 * 1024, mul = 17L), resumed)
                sess.detachReader()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifySeekHolesAreBackfilledForAudioOnly(): Unit = runBlocking {
        val root = Files.createTempDirectory("cloudtune-window-backfill").toFile()
        try {
            val cm = CacheManager(root)
            val total = 12L * 1024 * 1024
            val seekTo = 6L * 1024 * 1024
            suspend fun playFromMiddle(
                trackId: String,
                fileName: String,
                total: Long,
                seekTo: Long,
                check: suspend (MediaCacheSession) -> Unit
            ) {
                MediaCacheSession(
                    registration = trackRegistration(cm, trackId, fileName, total),
                    cacheManager = cm,
                    limiter = GlobalTransferLimiter(),
                    opener = { _, rangeHeader -> rangeAssetStream(rangeHeader, total) }
                ).use { sess ->
                    sess.attachReader(seekTo)
                    sess.ensureMetadataProbed()
                    assertEquals(65_536, readExact(sess, seekTo, 65_536).size)
                    check(sess)
                    sess.detachReader()
                }
            }
            playFromMiddle("hole-short", "short.mp3", total = 900_000L, seekTo = 600_000L) {
                awaitUntil { cm.peekCachedFile("hole-short") != null }
            }
            playFromMiddle("hole-audio", "hole.flac", total, seekTo) {
                awaitUntil { cm.peekCachedFile("hole-audio") != null }
                assertArrayEquals(makePeriodicBytes(total.toInt(), mul = 17L), cm.peekCachedFile("hole-audio")!!.readBytes())
            }
            playFromMiddle("hole-video", "hole.mkv", total, seekTo) { sess ->
                awaitUntil { sess.hasCachedSpan(seekTo, total) && !sess.hasInFlightTransferWork }
                assertFalse("Video must not download the part the user skipped", sess.hasCachedSpan(0L, 1_048_576L))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyReplacedCloudFileNeverServesOldBytesHeldInMemory(): Unit = runBlocking {
        val root = Files.createTempDirectory("cloudtune-memory-reset").toFile()
        try {
            val cm = CacheManager(root)
            val oldReg = trackRegistration(cm, "mem-reset", "old.flac", 200_000L)
            MediaCacheSession(oldReg, cm, GlobalTransferLimiter(4), opener = { url, rangeHeader ->
                if (url.endsWith("old.flac")) rangeAssetStream(rangeHeader, 200_000L) else rangeAssetStream(rangeHeader, 180_000L, mul = 29L)
            }).use { sess ->
                sess.simulateDiskFullOnWriteForTest = true
                sess.attachReader(0L)
                assertArrayEquals(makePeriodicBytes(4096, mul = 17L), readExact(sess, 0L, 4096))
                assertTrue(sess.isMemoryPassthroughActive)
                sess.updateRegistration(oldReg.copy(remoteUrl = "https://cdn.example.invalid/new.flac", expectedSize = 180_000L))
                assertArrayEquals(makePeriodicBytes(4096, mul = 29L), readExact(sess, 0L, 4096))
                sess.detachReader()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyBytesArrivingAfterTheLastReaderLeftAreCountedAndSaved(): Unit = runBlocking {
        val root = Files.createTempDirectory("cloudtune-late-bytes").toFile()
        try {
            val cm = CacheManager(root)
            val total = 6L * 1024 * 1024
            val lookahead = CompletableDeferred<Unit>()
            val heldBack = AtomicInteger(0)
            MediaCacheSession(
                registration = trackRegistration(cm, "late-bytes", "late.flac", total),
                cacheManager = cm,
                limiter = GlobalTransferLimiter(),
                opener = { _, rangeHeader ->
                    if (RangeHeaderValidator.parseRequestRange(rangeHeader)!!.start >= 1_048_576L) {
                        heldBack.incrementAndGet()
                        lookahead.await()
                    }
                    rangeAssetStream(rangeHeader, total)
                }
            ).use { sess ->
                sess.attachReader(0L)
                assertEquals(65_536, readExact(sess, 0L, 65_536).size)
                awaitUntil { heldBack.get() >= 2 && sess.hasCachedSpan(0L, 1_048_576L) }
                sess.detachReader()
                assertFalse(cm.isSessionActive("late-bytes"))
                lookahead.complete(Unit)
                awaitUntil { !sess.hasInFlightTransferWork }

                val stored = sess.currentCoveredIntervals().totalCoveredBytes
                assertTrue(stored >= 3L * 1_048_576L)
                awaitUntil(timeoutMs = 3_000L) { cm.usageBytes() == stored }
                assertEquals("The next start must find every stored byte", stored, CacheManager(root).usageBytes())
                assertFalse(cm.isSessionActive("late-bytes"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifyBytesOfUnknownVersionNeverJoinAnIdentifiedOne(): Unit = runBlocking {
        val root = Files.createTempDirectory("cloudtune-late-etag").toFile()
        try {
            val cm = CacheManager(root)
            val total = 900_000L
            val identified = AtomicBoolean(false)
            MediaCacheSession(
                registration = trackRegistration(cm, "late-etag", "late.flac", total),
                cacheManager = cm,
                limiter = GlobalTransferLimiter(),
                opener = { _, rangeHeader ->
                    if (!identified.get()) {
                        rangeAssetStream(rangeHeader, total)
                    } else {
                        rangeAssetStream(rangeHeader, total, mul = 29L).copy(validator = AssetVersionValidator(etag = "\"v2\""))
                    }
                }
            ).use { sess ->
                sess.attachReader(0L)
                assertArrayEquals(makePeriodicBytes(4096, mul = 17L), readExact(sess, 0L, 4096))
                awaitUntil { !sess.hasInFlightTransferWork }
                val servedEpoch = sess.currentStorageEpoch
                identified.set(true)
                assertEquals(1, sess.readThroughSession(total - 1L, ByteArray(1), 0, 1))
                val resumed = runCatching { sess.readThroughSession(4096L, ByteArray(1), 0, 1, expectedDeliveredEpoch = servedEpoch) }
                assertTrue("A response that began with the unidentified bytes must stop", resumed.exceptionOrNull() is IOException)
                assertArrayEquals(makePeriodicBytes(total.toInt(), mul = 29L), readExact(sess, 0L, total.toInt()))
                awaitUntil { cm.peekCachedFile("late-etag") != null }
                assertArrayEquals(makePeriodicBytes(total.toInt(), mul = 29L), cm.peekCachedFile("late-etag")!!.readBytes())
                sess.detachReader()
            }

            // A probe that names no version leaves nothing behind, so the first tagged slice does not cut playback short.
            MediaCacheSession(
                registration = trackRegistration(cm, "untagged-probe", "untagged.flac", total),
                cacheManager = cm,
                limiter = GlobalTransferLimiter(),
                opener = { _, rangeHeader ->
                    val answer = rangeAssetStream(rangeHeader, total)
                    if (rangeHeader == "bytes=0-0") answer else answer.copy(validator = AssetVersionValidator(etag = "\"v1\""))
                }
            ).use { sess ->
                sess.attachReader(0L)
                sess.ensureMetadataProbed()
                val epoch = sess.currentStorageEpoch
                assertArrayEquals(makePeriodicBytes(4096, mul = 17L), readExact(sess, 0L, 4096))
                assertEquals(epoch, sess.currentStorageEpoch)
                sess.detachReader()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** Holds the cache manager's lock on another thread, so a promotion can be frozen right before it commits. */
    private class CacheLockGate(private val cm: () -> CacheManager) {
        @Volatile private var armed = false
        private val entered = java.util.concurrent.CountDownLatch(1)
        private val release = java.util.concurrent.CountDownLatch(1)
        private lateinit var holder: Thread

        fun clockMs(): Long {
            if (armed && Thread.currentThread() === holder) {
                entered.countDown()
                release.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
            return System.currentTimeMillis()
        }

        fun close() {
            holder = Thread { cm().pruneToLimit(Long.MAX_VALUE) }
            armed = true
            holder.start()
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }

        fun open() {
            release.countDown()
            holder.join(5_000L)
        }
    }

    @Test
    fun verifyPromotionSurvivesReleaseButIsAbandonedOnInvalidation(): Unit = runBlocking {
        val root = Files.createTempDirectory("cloudtune-promotion").toFile()
        try {
            val total = 300_000L
            val expected = makePeriodicBytes(total.toInt(), mul = 17L)

            // 1) Logout-style revoke while the promotion is about to commit: nothing reaches the cache, and the payload
            //    stays for the next session, which finishes the move on startup without any request.
            lateinit var cm: CacheManager
            val revokeGate = CacheLockGate { cm }
            cm = CacheManager(File(root, "revoke"), clockMs = revokeGate::clockMs)
            val bodyGate = CompletableDeferred<Unit>()
            val opens = AtomicInteger(0)
            val reg = trackRegistration(cm, "promo-revoke", "revoke.flac", total)
            val doomed = MediaCacheSession(reg, cm, GlobalTransferLimiter(4), opener = { _, rangeHeader ->
                opens.incrementAndGet()
                if (rangeHeader != "bytes=0-0") bodyGate.await()
                rangeAssetStream(rangeHeader, total)
            })
            doomed.attachReader(0L)
            val reader = async(Dispatchers.IO) { runCatching { readExact(doomed, 0L, total.toInt()) } }
            awaitUntil { doomed.hasInFlightTransferWork }
            revokeGate.close()
            bodyGate.complete(Unit)
            awaitUntil { doomed.promotionInFlight != null }
            val promotion = doomed.promotionInFlight!!
            val revoker = Thread { doomed.revokeAndCancelAll() }.apply { start() }
            awaitUntil { doomed.isSessionRevoked }
            revokeGate.open()
            revoker.join(5_000L)
            promotion.join()
            reader.await()
            assertNull("A revoked session must not write into the cache", cm.peekCachedFile("promo-revoke"))
            assertFalse(reg.cacheDestination.exists())

            val opensBefore = opens.get()
            val resumed = MediaCacheSession(reg, cm, GlobalTransferLimiter(4), opener = { _, rangeHeader ->
                opens.incrementAndGet()
                rangeAssetStream(rangeHeader, total)
            })
            try {
                awaitUntil { cm.peekCachedFile("promo-revoke") != null }
                assertArrayEquals(expected, cm.peekCachedFile("promo-revoke")!!.readBytes())
                assertEquals("A complete payload on disk needs no request", opensBefore, opens.get())
            } finally {
                resumed.revokeAndCancelAll()
            }

            // 2) Switching tracks during the promotion: the session is only released once the file is in the cache and
            //    the player has let go of it, in whichever order that happens.
            for (closesFirst in listOf(true, false)) {
                lateinit var releaseCm: CacheManager
                val releaseGate = CacheLockGate { releaseCm }
                releaseCm = CacheManager(File(root, "release-$closesFirst"), clockMs = releaseGate::clockMs)
                val releaseBody = CompletableDeferred<Unit>()
                val completions = AtomicInteger(0)
                val server = LocalStreamServer(
                    limiter = GlobalTransferLimiter(4),
                    opener = { _, rangeHeader ->
                        if (rangeHeader != "bytes=0-0") releaseBody.await()
                        rangeAssetStream(rangeHeader, total)
                    },
                    onWriteThroughCompleted = { _, _, _ -> completions.incrementAndGet() }
                )
                try {
                    val releaseReg = trackRegistration(releaseCm, "promo-release", "release.flac", total)
                    server.registerInProcessSource(releaseReg, releaseCm)
                    val lease = server.acquireInProcessLease(releaseReg.accountHash, releaseReg.token)!!
                    val session = lease.bindAndAttachSession(0L)
                    val releaseReader = async(Dispatchers.IO) { runCatching { readExact(session, 0L, total.toInt()) } }
                    awaitUntil { session.hasInFlightTransferWork }
                    releaseGate.close()
                    releaseBody.complete(Unit)
                    awaitUntil { session.promotionInFlight != null }
                    val promotion = session.promotionInFlight!!
                    releaseReader.await()
                    if (closesFirst) lease.close()
                    server.revokeSource(releaseReg.token)
                    assertFalse("Releasing must not abandon a finished download", session.isSessionRevoked)
                    releaseGate.open()
                    if (!closesFirst) {
                        promotion.join()
                        delay(100L)
                        assertFalse("The player still reads this session", session.isSessionRevoked)
                        lease.close()
                    }
                    awaitUntil(timeoutMs = 3_000L) { !server.hasActiveOrWarmSession(releaseReg.accountHash, "promo-release") }
                    awaitUntil(timeoutMs = 3_000L) { !session.hasOpenFileHandles }
                    assertArrayEquals(expected, releaseCm.peekCachedFile("promo-release")!!.readBytes())
                    assertEquals(1, completions.get())
                } finally {
                    server.close()
                }
            }
        } finally {
            root.deleteRecursively()
        }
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
    fun verifyRfc9110CrossCdnValidatorRefusesBlindSpliceOnMissingOrWeakEtag() = runBlocking {
        val strongV1 = AssetVersionValidator(etag = "\"v1\"", lastModified = null)
        val strongV1Copy = AssetVersionValidator(etag = "\"v1\"", lastModified = null)
        val weakV1 = AssetVersionValidator(etag = "W/\"v1\"", lastModified = null)
        val lowerWeakV1 = AssetVersionValidator(etag = "w/\"v1\"", lastModified = null)
        val weakWithLastMod = AssetVersionValidator(etag = "W/\"v1\"", lastModified = "Mon, 01 Jan 2024 00:00:00 GMT")
        val strongWithLastMod = AssetVersionValidator(etag = "\"v1\"", lastModified = "Mon, 01 Jan 2024 00:00:00 GMT")
        val strongV2 = AssetVersionValidator(etag = "\"v2\"", lastModified = null)
        val noEtag = AssetVersionValidator(etag = null, lastModified = "Mon, 01 Jan 2024 00:00:00 GMT")

        assertTrue(strongV1.matches(strongV1Copy))
        assertFalse(strongV1.matches(weakV1))
        assertFalse(weakV1.matches(strongV1))
        assertFalse(weakV1.matches(weakV1))
        assertFalse(strongV1.matches(lowerWeakV1))
        assertFalse(weakWithLastMod.matches(strongWithLastMod))
        assertFalse(strongV1.matches(strongV2))
        assertFalse(strongV1.matches(noEtag))
        assertFalse(strongV1.matches(null))

        val root = Files.createTempDirectory("cloudtune-s3-rfc").toFile()
        try {
            val cm = CacheManager(root)
            val limiter = GlobalTransferLimiter(maxPermits = 4)
            val totalLen = 28_000_000L
            val nodePhase = AtomicInteger(0) // 0 = strong "v1", 1 = missing ETag, 2 = weak W/"v1"

            val opener = UpstreamStreamOpener { _, rangeHeader ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)
                val resolved = parsed?.resolve(totalLen) ?: (0L to (totalLen - 1L))
                val phase = nodePhase.get()
                val fillByte: Byte = when (phase) {
                    0 -> 0x11
                    1 -> 0x22
                    else -> 0x33
                }
                val sliceLen = (resolved.second - resolved.first + 1L).coerceAtLeast(0L)
                val bodyStream = object : java.io.InputStream() {
                    private var remaining = sliceLen
                    override fun read(): Int {
                        if (remaining <= 0L) return -1
                        remaining -= 1L
                        return fillByte.toInt() and 0xFF
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (remaining <= 0L) return -1
                        val n = minOf(len.toLong(), remaining).toInt()
                        java.util.Arrays.fill(b, off, off + n, fillByte)
                        remaining -= n.toLong()
                        return n
                    }
                }
                val hdrs = LinkedHashMap<String, String>()
                hdrs["content-range"] = "bytes ${resolved.first}-${resolved.second}/$totalLen"
                hdrs["content-length"] = sliceLen.toString()
                if (phase == 0) {
                    hdrs["etag"] = "\"v1\""
                } else if (phase == 2) {
                    hdrs["etag"] = "W/\"v1\""
                }
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = hdrs,
                    bodyStream = bodyStream,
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

                // Switch to node 2 (same length, mutated bytes, NO ETag) beyond the 16 MiB + 8 MiB prefetch window
                // -> MUST reset epoch, never blind-splice!
                nodePhase.set(1)
                val farBuf = readExact(session, 27_000_000L, 4096)
                assertArrayEquals(ByteArray(4096) { 0x22 }, farBuf)
                assertTrue(session.currentStorageEpoch > epochBefore)

                val rereadHead = readExact(session, 0L, 4096)
                assertArrayEquals(ByteArray(4096) { 0x22 }, rereadHead)
                session.detachReader()
            }

            // Second live session: node 1 returns strong "v1", node 2 returns weak W/"v1" with mutated bytes
            // -> MUST reset epoch, never blind-splice weak ETags!
            nodePhase.set(0)
            MediaCacheSession(
                registration = StreamSourceRegistration(
                    accountHash = "acctRfc",
                    trackId = "rfc-weak-track",
                    remoteUrl = "https://cdn1.example.invalid/rfc-weak.flac",
                    cacheDestination = cm.cacheFile("rfc-weak-track", "rfc-weak.flac"),
                    expectedSize = totalLen,
                    fileName = "rfc-weak.flac",
                    cacheLimitBytes = 64L * 1024 * 1024,
                    cacheThreads = 1
                ),
                cacheManager = cm,
                limiter = limiter,
                opener = opener
            ).use { weakSession ->
                weakSession.attachReader(0L)
                weakSession.ensureMetadataProbed()
                assertArrayEquals(ByteArray(4096) { 0x11 }, readExact(weakSession, 0L, 4096))
                val epochStrong = weakSession.currentStorageEpoch

                nodePhase.set(2)
                val weakFarBuf = readExact(weakSession, 27_000_000L, 4096)
                assertArrayEquals(ByteArray(4096) { 0x33 }, weakFarBuf)
                assertTrue(weakSession.currentStorageEpoch > epochStrong)
                assertArrayEquals(ByteArray(4096) { 0x33 }, readExact(weakSession, 0L, 4096))
                val epochAfterWeakFallback = weakSession.currentStorageEpoch
                // Subsequent reads across multi-megabyte offsets under a weak ETag must stream smoothly
                // via single sequential fallback without cross-slice epoch-reset livelock!
                assertArrayEquals(ByteArray(4096) { 0x33 }, readExact(weakSession, 1_048_576L, 4096))
                assertArrayEquals(ByteArray(4096) { 0x33 }, readExact(weakSession, 6_000_000L, 4096))
                assertEquals(epochAfterWeakFallback, weakSession.currentStorageEpoch)
                weakSession.detachReader()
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
                assertEquals(16_384, sess2.readThroughSession(80_000L, out, 0, out.size))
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
                // Switch Wi-Fi -> 5G: advances networkEpoch -> CloudTuneHttp.advanceNetworkEpoch cancels old Call immediately!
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
    fun verifyEveryWaiterResumesWhenTheNetworkReturns(): Unit = runBlocking {
        val monitor = CloudTuneNetworkMonitor(null)
        repeat(200) {
            monitor.simulateNetworkTransitionForTest(online = false)
            val waiters = List(16) {
                async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { monitor.awaitOnline() }
            }
            monitor.simulateNetworkTransitionForTest(online = true)
            withTimeout(10_000L) { waiters.awaitAll() }
        }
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
                ioDispatcher = Dispatchers.IO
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

    @Test
    fun verifyMp4LargeBoxSizeOverflowTerminatesCleanly() {
        fun makeFtypPrefix(): ByteArray = ByteBuffer.allocate(16)
            .putInt(16)
            .put("ftyp".toByteArray(Charsets.US_ASCII))
            .put("M4A ".toByteArray(Charsets.US_ASCII))
            .putInt(0)
            .array()

        fun makeLargeBox(type: String, largeSize: Long): ByteArray = ByteBuffer.allocate(16)
            .putInt(1)
            .put(type.toByteArray(Charsets.US_ASCII))
            .putLong(largeSize)
            .array()

        // 1) Corrupted 64-bit moov with Long.MAX_VALUE must NOT overflow to negative
        val corruptMoovMaxLong = makeFtypPrefix() + makeLargeBox("moov", Long.MAX_VALUE)
        assertNull(AudioMetadataHelper.estimateMetadataPrefixEnd(corruptMoovMaxLong))

        // 2) Corrupted 64-bit moov with unsigned 0xFFFF_FFFF_FFFF_FFFF (-1L) must terminate cleanly
        val corruptMoovUnsignedMax = makeFtypPrefix() + makeLargeBox("moov", -1L)
        assertNull(AudioMetadataHelper.estimateMetadataPrefixEnd(corruptMoovUnsignedMax))

        // 3) Corrupted 64-bit non-moov ("free") with Long.MAX_VALUE must terminate cleanly
        val corruptFree = makeFtypPrefix() + makeLargeBox("free", Long.MAX_VALUE)
        assertNull(AudioMetadataHelper.estimateMetadataPrefixEnd(corruptFree))

        // 4) Valid 64-bit moov returns exact end offset
        val validLargeMoov = makeFtypPrefix() + makeLargeBox("moov", 4096L)
        assertEquals(16 + 4096, AudioMetadataHelper.estimateMetadataPrefixEnd(validLargeMoov))
    }

    @Test
    fun verifyDownloadFirstSharedSessionReleaseEnsureFullyCachedEnospcFastFailAndOversizedReset() = runBlocking {
        val root = Files.createTempDirectory("cloudtune-s3-review-fixes").toFile()
        try {
            val cm = CacheManager(root)
            val limiter = GlobalTransferLimiter(maxPermits = 4)

            // 1) DOWNLOAD_FIRST shared session release closes open promoted handles
            val payload = ByteArray(131_072) { idx -> ((idx * 5 + 1) and 0xFF).toByte() }
            val dlOpener = UpstreamStreamOpener { _, rangeHeader ->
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
            val server = LocalStreamServer(limiter = limiter, opener = dlOpener)
            try {
                val reg = StreamSourceRegistration(
                    accountHash = "acctDL",
                    trackId = "dl-first-1",
                    remoteUrl = "https://cdn.example.invalid/song.flac",
                    cacheDestination = cm.cacheFile("dl-first-1", "song.flac"),
                    expectedSize = payload.size.toLong(),
                    fileName = "song.flac",
                    cacheLimitBytes = 64L * 1024 * 1024,
                    cacheThreads = 2
                )
                val shared = server.obtainOrCreateSession(reg, cm)
                val promoted = shared.ensureFullyCached(TransferPriority.ACTIVE_STREAM_WINDOW, parallelThreads = 2)
                assertArrayEquals(payload, promoted.readBytes())
                assertTrue(server.hasActiveOrWarmSession("acctDL", "dl-first-1"))

                // While reader is attached, releaseSharedSessionIfUnreferenced MUST NOT close it
                shared.attachReader(0L)
                assertFalse(server.releaseSharedSessionIfUnreferenced("acctDL", "dl-first-1", shared))
                assertFalse(shared.isSessionRevoked)
                shared.detachReader()

                // Once unreferenced, releaseSharedSessionIfUnreferenced removes session & closes handles
                assertTrue(server.releaseSharedSessionIfUnreferenced("acctDL", "dl-first-1", shared))
                server.awaitPendingSessionFinalizerForTest("acctDL", "dl-first-1")
                assertFalse(server.hasActiveOrWarmSession("acctDL", "dl-first-1"))
                assertTrue(shared.isSessionRevoked)
                assertFalse(shared.hasOpenFileHandles)
                // Promoted cache file remains intact
                assertArrayEquals(payload, promoted.readBytes())
            } finally {
                server.close()
            }

            // 2) ensureFullyCached fails fast on ENOSPC inside read loop without downloading entire 8 MiB track
            val totalLen = 8L * 1024L * 1024L
            val fetchedBytes = AtomicLong(0L)
            val enospcOpener = UpstreamStreamOpener { _, rangeHeader ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)
                val resolved = parsed?.resolve(totalLen) ?: (0L to (totalLen - 1L))
                val len = (resolved.second - resolved.first + 1L).toInt()
                fetchedBytes.addAndGet(len.toLong())
                val startByte = (resolved.first and 0xFFL).toInt()
                val slice = ByteArray(len) { i -> ((startByte + i) and 0xFF).toByte() }
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/$totalLen",
                        "content-length" to len.toString()
                    ),
                    bodyStream = ByteArrayInputStream(slice),
                    totalSize = totalLen,
                    supportsRange = true
                )
            }
            MediaCacheSession(
                registration = StreamSourceRegistration(
                    accountHash = "acctEnospc",
                    trackId = "fast-enospc",
                    remoteUrl = "https://cdn.example.invalid/fast.flac",
                    cacheDestination = cm.cacheFile("fast-enospc", "fast.flac"),
                    expectedSize = totalLen,
                    fileName = "fast.flac",
                    cacheLimitBytes = 64L * 1024 * 1024,
                    cacheThreads = 1
                ),
                cacheManager = cm,
                limiter = limiter,
                opener = enospcOpener
            ).use { sess ->
                sess.simulateDiskFullOnWriteForTest = true
                var threwEnospc = false
                try {
                    sess.ensureFullyCached(TransferPriority.ACTIVE_STREAM_WINDOW, parallelThreads = 1)
                } catch (ioe: IOException) {
                    threwEnospc = ioe.message.orEmpty().contains("ENOSPC")
                }
                assertTrue("ensureFullyCached must fail fast with ENOSPC", threwEnospc)
                assertTrue(sess.isMemoryPassthroughActive)
                assertTrue(
                    "Must fail fast without downloading entire 8 MiB track, fetched=${fetchedBytes.get()}",
                    fetchedBytes.get() < 2L * 1024L * 1024L
                )
                // Live session serves RAM-buffered head bytes to STREAM_CACHE hot-fallback
                sess.attachReader(0L)
                val head = readExact(sess, 0L, 65_536)
                assertEquals(65_536, head.size)
                assertEquals(0.toByte(), head[0])
                assertEquals(1.toByte(), head[1])
                sess.detachReader()
            }

            // 3) Oversized video updateRegistration size-conflict reset closes oversizedBlockChannels before unlink
            val vidLen1 = 12L * 1024L * 1024L
            val vidLen2 = 14L * 1024L * 1024L
            val vidPhase = AtomicInteger(1)
            val vidOpener = UpstreamStreamOpener { _, rangeHeader ->
                val curLen = if (vidPhase.get() == 1) vidLen1 else vidLen2
                val fill = if (vidPhase.get() == 1) 0x11.toByte() else 0x22.toByte()
                val etag = if (vidPhase.get() == 1) "\"vid-v1\"" else "\"vid-v2\""
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)
                val resolved = parsed?.resolve(curLen) ?: (0L to (curLen - 1L))
                val len = (resolved.second - resolved.first + 1L).toInt()
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf(
                        "content-range" to "bytes ${resolved.first}-${resolved.second}/$curLen",
                        "content-length" to len.toString(),
                        "etag" to etag
                    ),
                    bodyStream = ByteArrayInputStream(ByteArray(len) { fill }),
                    totalSize = curLen,
                    supportsRange = true,
                    validator = AssetVersionValidator(etag = etag, lastModified = null)
                )
            }
            val vidReg1 = StreamSourceRegistration(
                accountHash = "acctVid",
                trackId = "vid-reset-android",
                remoteUrl = "https://cdn.example.invalid/movie.mp4",
                cacheDestination = cm.cacheFile("vid-reset-android", "movie.mp4"),
                expectedSize = vidLen1,
                fileName = "movie.mp4",
                cacheLimitBytes = 10L * 1024 * 1024,
                cacheThreads = 1
            )
            MediaCacheSession(
                registration = vidReg1,
                cacheManager = cm,
                limiter = limiter,
                opener = vidOpener
            ).use { vidSess ->
                assertTrue(vidSess.usesOversizedBlockPool)
                vidSess.attachReader(0L)
                vidSess.ensureMetadataProbed()
                assertArrayEquals(ByteArray(4096) { 0x11 }, readExact(vidSess, 0L, 4096))
                val blk0 = File(cm.sessionDir("vid-reset-android"), "block-000000.bin")
                assertTrue(blk0.isFile)

                vidPhase.set(2)
                vidSess.updateRegistration(vidReg1.copy(expectedSize = vidLen2))
                vidSess.ensureMetadataProbed()
                assertArrayEquals(ByteArray(4096) { 0x22 }, readExact(vidSess, 0L, 4096))
                assertTrue("Block 0 must exist on disk after size-conflict reset", blk0.isFile)
                assertArrayEquals(ByteArray(4096) { 0x22 }, blk0.readBytes().copyOf(4096))
                vidSess.detachReader()
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
