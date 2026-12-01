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


class MediaCacheSessionConcurrencyTest {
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
