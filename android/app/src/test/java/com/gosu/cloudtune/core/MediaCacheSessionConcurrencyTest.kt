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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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

            // 7b) RFC 9110 HTTP 416 Content-Range: bytes */<total> past EOF resolves cleanly without ensureMetadataProbed,
            // while bogus 416 (completeLen > cursor or missing Content-Range) still fails fast in 1 request.
            assertEquals(400_000L, RangeHeaderValidator.parseUnsatisfiableTotalLength("bytes */400000"))
            assertEquals(0L, RangeHeaderValidator.parseUnsatisfiableTotalLength("BYTES */0"))
            assertNull(RangeHeaderValidator.parseUnsatisfiableTotalLength("bytes */*"))
            assertNull(RangeHeaderValidator.parseUnsatisfiableTotalLength("bytes 0-99/100"))
            assertNull(RangeHeaderValidator.parseUnsatisfiableTotalLength("bytes */-1"))
            assertNull(RangeHeaderValidator.parseUnsatisfiableTotalLength(null))

            val eof416Calls = AtomicInteger(0)
            MediaCacheSession(
                StreamSourceRegistration(
                    accountHash = "acctShort416",
                    trackId = "track-short-416-eof",
                    remoteUrl = "https://cdn.example.invalid/short416.flac",
                    cacheDestination = pfCm.cacheFile("track-short-416-eof", "short416.flac"),
                    expectedSize = 0L,
                    fileName = "short416.flac",
                    cacheLimitBytes = 32L * 1024 * 1024,
                    cacheThreads = 2
                ),
                pfCm,
                limiter,
                UpstreamStreamOpener { _, _ ->
                    eof416Calls.incrementAndGet()
                    OpenedUpstreamStream(
                        statusCode = 416,
                        headers = mapOf("content-range" to "bytes */400000"),
                        bodyStream = ByteArrayInputStream(ByteArray(0))
                    )
                }
            ).use { eof416Sess ->
                eof416Sess.attachReader(600_000L)
                val n = withTimeout(10_000L) {
                    eof416Sess.readThroughSession(600_000L, ByteArray(4096), 0, 4096)
                }
                assertEquals(-1, n)
                assertEquals(400_000L, eof416Sess.knownTotalSize)
                assertNull("416 EOF must not lock supportsRange before a 206/200 probe", eof416Sess.knownSupportsRange)
                assertEquals(1, eof416Calls.get())
                eof416Sess.detachReader()
            }

            val bogus416Calls = AtomicInteger(0)
            MediaCacheSession(
                StreamSourceRegistration(
                    accountHash = "acctBogus416",
                    trackId = "track-bogus-416",
                    remoteUrl = "https://cdn.example.invalid/bogus416.flac",
                    cacheDestination = pfCm.cacheFile("track-bogus-416", "bogus416.flac"),
                    expectedSize = 900_000L,
                    fileName = "bogus416.flac",
                    cacheLimitBytes = 32L * 1024 * 1024,
                    cacheThreads = 2
                ),
                pfCm,
                limiter,
                UpstreamStreamOpener { _, _ ->
                    bogus416Calls.incrementAndGet()
                    OpenedUpstreamStream(
                        statusCode = 416,
                        headers = mapOf("content-range" to "bytes */900000"),
                        bodyStream = ByteArrayInputStream(ByteArray(0))
                    )
                }
            ).use { bogus416Sess ->
                bogus416Sess.attachReader(100_000L)
                val err = runCatching {
                    withTimeout(10_000L) {
                        bogus416Sess.readThroughSession(100_000L, ByteArray(4096), 0, 4096)
                    }
                }.exceptionOrNull()
                assertNotNull("Bogus 416 with completeLen > cursor must fail fast", err)
                assertEquals(416, CloudTuneDiagLog.extractHttpStatus(err))
                assertEquals("Bogus 416 must fail fast in 1 request", 1, bogus416Calls.get())
                bogus416Sess.detachReader()
            }

            // 7c) 416 Content-Range: bytes */<smallerTotal> with NO ETag header MUST NOT fabricate the old validator:
            //     both unknown-total (cached with ETag "v1") and shrunk-total (500KB -> 300KB) MUST bump storageEpoch
            //     and discard stale cached bytes so mixed-version data can never be served.
            val unkReset = CompletableDeferred<Unit>()
            val unknownTotal416Opener = UpstreamStreamOpener { _, rangeHdr ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                val reqStart = parsed?.start ?: 0L
                // This mock answers instantly, so read-ahead would reach the 416 before the reader detaches.
                if (reqStart > 0L) unkReset.await()
                if (!unkReset.isCompleted) {
                    val end = reqStart + 65_535L
                    val len = (end - reqStart + 1L).toInt()
                    OpenedUpstreamStream(
                        statusCode = 206,
                        headers = mapOf(
                            "content-range" to "bytes $reqStart-$end/*",
                            "content-length" to len.toString(),
                            "etag" to "\"v1-unknown\""
                        ),
                        bodyStream = ByteArrayInputStream(ByteArray(len) { 0x11 }),
                        totalSize = null,
                        supportsRange = true,
                        validator = AssetVersionValidator(etag = "\"v1-unknown\"")
                    )
                } else {
                    OpenedUpstreamStream(
                        statusCode = 416,
                        headers = mapOf("content-range" to "bytes */300000"),
                        bodyStream = ByteArrayInputStream(ByteArray(0)),
                        validator = null
                    )
                }
            }
            MediaCacheSession(
                StreamSourceRegistration(
                    accountHash = "acct416NoEtag",
                    trackId = "track-416-unknown-total-reset",
                    remoteUrl = "https://cdn.example.invalid/416-unk.flac",
                    cacheDestination = pfCm.cacheFile("track-416-unknown-total-reset", "416-unk.flac"),
                    expectedSize = 0L,
                    fileName = "416-unk.flac",
                    cacheLimitBytes = 32L * 1024 * 1024,
                    cacheThreads = 1
                ),
                pfCm,
                limiter,
                unknownTotal416Opener
            ).use { unk416Sess ->
                unk416Sess.attachReader(0L)
                val head = ByteArray(4096)
                val gotHead = withTimeout(10_000L) { unk416Sess.readThroughSession(0L, head, 0, head.size) }
                assertTrue(gotHead > 0)
                unk416Sess.detachReader()
                unk416Sess.deactivateIfIdle()
                assertNull("Initial 206 bytes 0-65535/* must keep totalSize unknown", unk416Sess.knownTotalSize)
                assertTrue(unk416Sess.currentCoveredIntervals().totalCoveredBytes > 0L)
                val epochBefore416 = unk416Sess.currentStorageEpoch
                unkReset.complete(Unit)
                unk416Sess.attachReader(450_000L)
                val eofRes = withTimeout(10_000L) { unk416Sess.readThroughSession(450_000L, ByteArray(4096), 0, 4096) }
                assertEquals(-1, eofRes)
                assertEquals(300_000L, unk416Sess.knownTotalSize)
                assertTrue(
                    "416 with no ETag on cached unknown-total session holding ETag v1 MUST bump storageEpoch",
                    unk416Sess.currentStorageEpoch > epochBefore416
                )
                assertEquals(
                    "Stale cached bytes must be discarded on unconfirmed 416 version reset",
                    0L,
                    unk416Sess.currentCoveredIntervals().totalCoveredBytes
                )
                unk416Sess.detachReader()
            }

            val shrunkReset = CompletableDeferred<Unit>()
            val shrunk416Opener = UpstreamStreamOpener { _, rangeHdr ->
                val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                val reqStart = parsed?.start ?: 0L
                if (reqStart > 0L) shrunkReset.await()
                if (!shrunkReset.isCompleted) {
                    val end = reqStart + 65_535L
                    val len = (end - reqStart + 1L).toInt()
                    OpenedUpstreamStream(
                        statusCode = 206,
                        headers = mapOf(
                            "content-range" to "bytes $reqStart-$end/500000",
                            "content-length" to len.toString(),
                            "etag" to "\"v1-shrunk\""
                        ),
                        bodyStream = ByteArrayInputStream(ByteArray(len) { 0x22 }),
                        totalSize = 500_000L,
                        supportsRange = true,
                        validator = AssetVersionValidator(etag = "\"v1-shrunk\"")
                    )
                } else {
                    OpenedUpstreamStream(
                        statusCode = 416,
                        headers = mapOf("content-range" to "bytes */300000"),
                        bodyStream = ByteArrayInputStream(ByteArray(0)),
                        validator = null
                    )
                }
            }
            MediaCacheSession(
                StreamSourceRegistration(
                    accountHash = "acct416Shrunk",
                    trackId = "track-416-shrunk-reset",
                    remoteUrl = "https://cdn.example.invalid/416-shrunk.flac",
                    cacheDestination = pfCm.cacheFile("track-416-shrunk-reset", "416-shrunk.flac"),
                    expectedSize = 500_000L,
                    fileName = "416-shrunk.flac",
                    cacheLimitBytes = 32L * 1024 * 1024,
                    cacheThreads = 1
                ),
                pfCm,
                limiter,
                shrunk416Opener
            ).use { shrunkSess ->
                shrunkSess.attachReader(0L)
                var deliveredEpoch: Long? = null
                val head = ByteArray(4096)
                val gotHead = shrunkSess.readThroughSessionBlocking(
                    offset = 0L,
                    dest = head,
                    destOffset = 0,
                    maxLength = head.size,
                    onEpochObserved = { ep -> deliveredEpoch = ep }
                )
                assertTrue(gotHead > 0)
                shrunkSess.detachReader()
                shrunkSess.deactivateIfIdle()
                assertNotNull(deliveredEpoch)
                assertEquals(500_000L, shrunkSess.knownTotalSize)
                shrunkReset.complete(Unit)
                shrunkSess.attachReader(450_000L)
                // Epoch-bound reader seeking to 450KB receives version-changed IOException after 416 reveals shrink to 300KB
                val epochErr = runCatching {
                    shrunkSess.readThroughSessionBlocking(
                        offset = 450_000L,
                        dest = ByteArray(4096),
                        destOffset = 0,
                        maxLength = 4096,
                        expectedDeliveredEpoch = deliveredEpoch
                    )
                }.exceptionOrNull()
                assertTrue("Epoch-bound reader must receive IOException on shrunk-asset 416 reset, got $epochErr", epochErr is java.io.IOException)
                assertEquals(300_000L, shrunkSess.knownTotalSize)
                assertTrue("Shrunk-asset 416 must bump storageEpoch", shrunkSess.currentStorageEpoch > deliveredEpoch!!)
                assertEquals("Shrunk-asset 416 must clear stale cached bytes", 0L, shrunkSess.currentCoveredIntervals().totalCoveredBytes)
                // Fresh reader at 450KB sees clean EOF (-1)
                assertEquals(-1, withTimeout(10_000L) { shrunkSess.readThroughSession(450_000L, ByteArray(4096), 0, 4096) })
                shrunkSess.detachReader()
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

    @Test
    fun verifyS2S3S4S5S7S8CacheSessionHardeningInvariants() = runBlocking {
        val tempDir = Files.createTempDirectory("cloudtune-s2-s8").toFile()
        try {
            val cm = CacheManager(File(tempDir, "cache"))
            val limiter = GlobalTransferLimiter(maxPermits = 8)

            // === S2: 403/404 terminal fail-fast on probe, range slice, and sequential paths (blocking & coroutine readers) ===
            run {
                // S2a) Probe 403 fail-fast (initial + 1 URL refresh = 2 opens, NOT 4x retries!)
                val probeOpens = AtomicInteger(0)
                val probeRefreshes = AtomicInteger(0)
                val s2Probe = MediaCacheSession(
                    StreamSourceRegistration(
                        accountHash = "acctS2",
                        trackId = "s2-probe-403",
                        remoteUrl = "https://cdn.example.invalid/s2a.flac",
                        cacheDestination = cm.cacheFile("s2-probe-403", "s2a.flac"),
                        expectedSize = 1024L,
                        fileName = "s2a.flac",
                        cacheLimitBytes = 32L * 1024 * 1024,
                        cacheThreads = 1
                    ),
                    cm,
                    limiter,
                    opener = { _, _ ->
                        probeOpens.incrementAndGet()
                        OpenedUpstreamStream(403, emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    },
                    urlRefresher = { _, _ ->
                        val n = probeRefreshes.incrementAndGet()
                        "https://cdn.example.invalid/s2a-refreshed-$n.flac"
                    }
                )
                try {
                    val err = runCatching { s2Probe.ensureMetadataProbed() }.exceptionOrNull()
                    assertNotNull("Expected terminal 403 failure on probe", err)
                    assertEquals(403, CloudTuneDiagLog.extractHttpStatus(err))
                    assertEquals("Probe 403 must fail fast after initial + 1 refresh", 2, probeOpens.get())
                    assertEquals(1, probeRefreshes.get())
                } finally {
                    s2Probe.revokeAndCancelAll()
                }

                // S2b) Range slice 404 fail-fast on BOTH coroutine and blocking readers
                val sliceOpens = AtomicInteger(0)
                val s2Slice = MediaCacheSession(
                    StreamSourceRegistration(
                        accountHash = "acctS2",
                        trackId = "s2-slice-404",
                        remoteUrl = "https://cdn.example.invalid/s2b.flac",
                        cacheDestination = cm.cacheFile("s2-slice-404", "s2b.flac"),
                        expectedSize = 2_000_000L,
                        fileName = "s2b.flac",
                        cacheLimitBytes = 32L * 1024 * 1024,
                        cacheThreads = 1
                    ),
                    cm,
                    limiter,
                    opener = { _, rangeHdr ->
                        if (rangeHdr == "bytes=0-0") {
                            OpenedUpstreamStream(
                                206,
                                mapOf("content-range" to "bytes 0-0/2000000", "content-length" to "1"),
                                ByteArrayInputStream(byteArrayOf(0x11)),
                                totalSize = 2_000_000L,
                                supportsRange = true
                            )
                        } else {
                            sliceOpens.incrementAndGet()
                            OpenedUpstreamStream(404, emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        }
                    }
                )
                try {
                    s2Slice.attachReader(0L)
                    s2Slice.ensureMetadataProbed()
                    val buf = ByteArray(1024)
                    val corErr = runCatching { s2Slice.readThroughSession(500_000L, buf, 0, buf.size) }.exceptionOrNull()
                    assertNotNull("Coroutine reader must fail fast on 404 slice", corErr)
                    assertEquals(404, CloudTuneDiagLog.extractHttpStatus(corErr))
                    assertEquals("Range slice 404 must not retry 4x", 1, sliceOpens.get())

                    val blkErr = runCatching { s2Slice.readThroughSessionBlocking(1_200_000L, buf, 0, buf.size) }.exceptionOrNull()
                    assertNotNull("Blocking reader must fail fast on 404 slice", blkErr)
                    assertEquals(404, CloudTuneDiagLog.extractHttpStatus(blkErr))
                    assertEquals("Blocking range slice 404 must not retry 4x", 2, sliceOpens.get())
                    s2Slice.detachReader()
                } finally {
                    s2Slice.revokeAndCancelAll()
                }

                // S2c) Sequential fallback 403 fail-fast preserves httpStatusCode (CloudTuneException, not bare IOException)
                val seqOpens = AtomicInteger(0)
                val s2Seq = MediaCacheSession(
                    StreamSourceRegistration(
                        accountHash = "acctS2",
                        trackId = "s2-seq-403",
                        remoteUrl = "https://cdn.example.invalid/s2c.flac",
                        cacheDestination = cm.cacheFile("s2-seq-403", "s2c.flac"),
                        expectedSize = 1024L,
                        fileName = "s2c.flac",
                        cacheLimitBytes = 32L * 1024 * 1024,
                        cacheThreads = 1
                    ),
                    cm,
                    limiter,
                    opener = { _, _ ->
                        seqOpens.incrementAndGet()
                        OpenedUpstreamStream(403, emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    }
                )
                try {
                    s2Seq.applyUpstreamMetadata(1024L, false, null, forceDisableRange = true)
                    s2Seq.attachReader(0L)
                    val buf = ByteArray(64)
                    val seqErr = runCatching { s2Seq.readThroughSession(0L, buf, 0, buf.size) }.exceptionOrNull()
                    assertNotNull("Sequential fallback must propagate 403 promptly", seqErr)
                    assertEquals(403, CloudTuneDiagLog.extractHttpStatus(seqErr))
                    assertEquals("Sequential 403 must fail fast without 3x retries", 1, seqOpens.get())
                    s2Seq.detachReader()
                } finally {
                    s2Seq.revokeAndCancelAll()
                }
            }

            // === S3: Playhead error preserved when concurrent background window workers fail at later offsets ===
            run {
                val totalLen = 10L * 1024L * 1024L
                val windowFailedLatch = java.util.concurrent.CountDownLatch(1)
                val s3Sess = MediaCacheSession(
                    StreamSourceRegistration(
                        accountHash = "acctS3",
                        trackId = "s3-playhead",
                        remoteUrl = "https://cdn.example.invalid/s3.flac",
                        cacheDestination = cm.cacheFile("s3-playhead", "s3.flac"),
                        expectedSize = totalLen,
                        fileName = "s3.flac",
                        cacheLimitBytes = 64L * 1024 * 1024,
                        cacheThreads = 3
                    ),
                    cm,
                    limiter,
                    opener = { _, rangeHdr ->
                        val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                        val start = parsed?.start ?: 0L
                        when {
                            rangeHdr == "bytes=0-0" -> OpenedUpstreamStream(
                                206,
                                mapOf("content-range" to "bytes 0-0/$totalLen", "content-length" to "1"),
                                ByteArrayInputStream(byteArrayOf(0x01)),
                                totalSize = totalLen,
                                supportsRange = true
                            )
                            start == 512L -> {
                                // Urgent playhead slice answers 403 only after a background window slice already failed
                                windowFailedLatch.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                                OpenedUpstreamStream(403, emptyMap(), ByteArrayInputStream(ByteArray(0)))
                            }
                            else -> OpenedUpstreamStream(
                                404,
                                emptyMap(),
                                ByteArrayInputStream(ByteArray(0)),
                                onClose = { windowFailedLatch.countDown() }
                            )
                        }
                    }
                )
                try {
                    s3Sess.attachReader(512L)
                    s3Sess.ensureMetadataProbed()
                    val buf = ByteArray(256)
                    val playheadErr = runCatching { s3Sess.readThroughSession(512L, buf, 0, buf.size) }.exceptionOrNull()
                    assertNotNull("Playhead error must be preserved and reported to reader", playheadErr)
                    assertEquals(403, CloudTuneDiagLog.extractHttpStatus(playheadErr))
                    assertEquals("A background window slice must have failed first", 0L, windowFailedLatch.count)
                    s3Sess.detachReader()
                } finally {
                    s3Sess.revokeAndCancelAll()
                }
            }

            // === S4: 200 OK on bytes=0-0 probe sets supportsRange=false (forceDisableRange=true) & accepts Content-Length ===
            run {
                val s4Sess = MediaCacheSession(
                    StreamSourceRegistration(
                        accountHash = "acctS4",
                        trackId = "s4-200-probe",
                        remoteUrl = "https://cdn.example.invalid/s4.flac",
                        cacheDestination = cm.cacheFile("s4-200-probe", "s4.flac"),
                        expectedSize = 0L,
                        fileName = "s4.flac",
                        cacheLimitBytes = 32L * 1024 * 1024,
                        cacheThreads = 2
                    ),
                    cm,
                    limiter,
                    opener = { _, _ ->
                        // Upstream replies 200 OK with Accept-Ranges: bytes (lying) and Content-Length=123456
                        OpenedUpstreamStream(
                            statusCode = 200,
                            headers = mapOf("content-length" to "123456", "accept-ranges" to "bytes"),
                            bodyStream = ByteArrayInputStream(ByteArray(123_456) { 0x22 }),
                            totalSize = null,
                            supportsRange = true
                        )
                    }
                )
                try {
                    s4Sess.ensureMetadataProbed()
                    assertEquals(123_456L, s4Sess.knownTotalSize)
                    assertEquals(false, s4Sess.knownSupportsRange)
                } finally {
                    s4Sess.revokeAndCancelAll()
                }
            }

            // === S5: Weak-ETag immediate close/reopen reuses live GET stream; two weak-ETag GETs with different bytes never mix ===
            run {
                val weakGets = AtomicInteger(0)
                val weakTotal = 65_536L
                val holdSecondHalf = CompletableDeferred<Unit>()
                val weakReopenSess = MediaCacheSession(
                    StreamSourceRegistration(
                        accountHash = "acctS5",
                        trackId = "s5-weak-reuse",
                        remoteUrl = "https://cdn.example.invalid/s5.flac",
                        cacheDestination = cm.cacheFile("s5-weak-reuse", "s5.flac"),
                        expectedSize = weakTotal,
                        fileName = "s5.flac",
                        cacheLimitBytes = 32L * 1024 * 1024,
                        cacheThreads = 1
                    ),
                    cm,
                    limiter,
                    opener = { _, rangeHdr ->
                        if (rangeHdr == "bytes=0-0") {
                            OpenedUpstreamStream(
                                206,
                                mapOf("content-range" to "bytes 0-0/$weakTotal", "content-length" to "1", "etag" to "W/\"weak-v1\""),
                                ByteArrayInputStream(byteArrayOf(0x41)),
                                totalSize = weakTotal,
                                supportsRange = true,
                                validator = AssetVersionValidator(etag = "W/\"weak-v1\"")
                            )
                        } else {
                            val n = weakGets.incrementAndGet()
                            val fill = if (n == 1) 0x41.toByte() else 0x42.toByte()
                            OpenedUpstreamStream(
                                200,
                                mapOf("content-length" to weakTotal.toString(), "etag" to "W/\"weak-v1\""),
                                object : InputStream() {
                                    private var pos = 0
                                    override fun read(): Int {
                                        val b = ByteArray(1)
                                        val r = read(b, 0, 1)
                                        return if (r == 1) (b[0].toInt() and 0xFF) else -1
                                    }
                                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                                        if (pos >= weakTotal.toInt()) return -1
                                        if (pos >= 16_384 && !holdSecondHalf.isCompleted) {
                                            runBlocking { holdSecondHalf.await() }
                                        }
                                        val cap = if (pos < 16_384) 16_384 - pos else weakTotal.toInt() - pos
                                        val take = minOf(len, cap)
                                        java.util.Arrays.fill(b, off, off + take, fill)
                                        pos += take
                                        return take
                                    }
                                },
                                totalSize = weakTotal,
                                supportsRange = false,
                                validator = AssetVersionValidator(etag = "W/\"weak-v1\"")
                            )
                        }
                    },
                    sequentialIdleGraceMs = 1_500L
                )
                try {
                    weakReopenSess.attachReader(0L)
                    weakReopenSess.ensureMetadataProbed()
                    assertEquals(false, weakReopenSess.knownSupportsRange)
                    val b1 = ByteArray(4096)
                    assertTrue(weakReopenSess.readThroughSession(0L, b1, 0, b1.size) > 0)
                    // Extractor immediately closes & reopens -> MUST reuse the exact same live sequential GET (still 1 GET!)
                    weakReopenSess.detachReader()
                    delay(40L)
                    weakReopenSess.attachReader(4096L)
                    holdSecondHalf.complete(Unit)
                    val b2 = ByteArray(4096)
                    val n2 = weakReopenSess.readThroughSession(32_768L, b2, 0, b2.size)
                    assertTrue(n2 > 0)
                    assertEquals("Immediate reopen within grace window must reuse single live GET", 1, weakGets.get())
                    assertEquals(0x41.toByte(), b2[0])
                    weakReopenSess.detachReader()
                } finally {
                    holdSecondHalf.complete(Unit)
                    weakReopenSess.revokeAndCancelAll()
                }

                // Second weak-ETag check: if a new GET occurs with mutated bytes under same W/"weak-v1", epoch MUST reset (zero mixing!)
                val mixGets = AtomicInteger(0)
                val weakMixSess = MediaCacheSession(
                    StreamSourceRegistration(
                        accountHash = "acctS5",
                        trackId = "s5-weak-nomix",
                        remoteUrl = "https://cdn.example.invalid/s5m.flac",
                        cacheDestination = cm.cacheFile("s5-weak-nomix", "s5m.flac"),
                        expectedSize = 32_768L,
                        fileName = "s5m.flac",
                        cacheLimitBytes = 32L * 1024 * 1024,
                        cacheThreads = 1
                    ),
                    cm,
                    limiter,
                    opener = { _, _ ->
                        val g = mixGets.incrementAndGet()
                        if (g == 1) {
                            // First GET delivers 8 KiB of 0xAA then fails mid-stream
                            OpenedUpstreamStream(
                                200,
                                mapOf("content-length" to "32768", "etag" to "W/\"same\""),
                                object : InputStream() {
                                    private var sent = 0
                                    override fun read(): Int {
                                        if (sent >= 8192) throw IOException("mid-stream drop")
                                        sent++
                                        return 0xAA
                                    }
                                },
                                totalSize = 32_768L,
                                supportsRange = false,
                                validator = AssetVersionValidator(etag = "W/\"same\"")
                            )
                        } else {
                            // Second GET has SAME weak ETag and SAME length, but ALL 0xBB bytes
                            OpenedUpstreamStream(
                                200,
                                mapOf("content-length" to "32768", "etag" to "W/\"same\""),
                                ByteArrayInputStream(ByteArray(32_768) { 0xBB.toByte() }),
                                totalSize = 32_768L,
                                supportsRange = false,
                                validator = AssetVersionValidator(etag = "W/\"same\"")
                            )
                        }
                    },
                    sequentialIdleGraceMs = 0L
                )
                try {
                    weakMixSess.applyUpstreamMetadata(32_768L, false, AssetVersionValidator(etag = "W/\"same\""), forceDisableRange = true)
                    weakMixSess.attachReader(0L)
                    val tailBuf = ByteArray(4096)
                    val nTail = weakMixSess.readThroughSession(28_672L, tailBuf, 0, tailBuf.size)
                    assertTrue(nTail > 0)
                    assertTrue("New weak-ETag GET must have reset epoch and populated 0xBB", tailBuf.take(nTail).all { it == 0xBB.toByte() })
                    val headAfter = ByteArray(4096)
                    val nHead = weakMixSess.readThroughSession(0L, headAfter, 0, headAfter.size)
                    assertTrue(nHead > 0)
                    assertTrue("Head bytes MUST also be 0xBB (never mixed 0xAA + 0xBB!)", headAfter.take(nHead).all { it == 0xBB.toByte() })
                    weakMixSess.detachReader()
                } finally {
                    weakMixSess.revokeAndCancelAll()
                }
            }

            // === S7: Stale session attachReader / reserveSessionBytes racing newer session for same trackId ===
            run {
                val s7Cm = CacheManager(File(tempDir, "s7-cache"))
                val idA = java.util.UUID.randomUUID()
                val idB = java.util.UUID.randomUUID()
                val dirA = s7Cm.markSessionActive("trk-race", countsTowardQuota = true, transitionSeq = 1L, sessionId = idA, allowClaimOwnership = true, ensureDirCreated = true)
                assertEquals(idA, s7Cm.activeSessionOwnerIdForTest("trk-race"))
                s7Cm.markSessionInactive("trk-race", allocatedBytes = 0L, transitionSeq = 2L, sessionId = idA)

                // Session B takes ownership of trk-race
                val dirB = s7Cm.markSessionActive("trk-race", countsTowardQuota = true, transitionSeq = 1L, sessionId = idB, allowClaimOwnership = true, ensureDirCreated = true)
                assertEquals(dirA, dirB)
                assertEquals(idB, s7Cm.activeSessionOwnerIdForTest("trk-race"))
                s7Cm.reserveSessionBytes("trk-race", 1_048_576L, 32L * 1024 * 1024, countsTowardQuota = true, sessionId = idB, transitionSeq = 1L)
                assertEquals(1_048_576L, s7Cm.usageBytes())

                // Stale Session A attempts reactivation (allowClaimOwnership=false) and stale reserveSessionBytes / markSessionInactive
                s7Cm.markSessionActive("trk-race", countsTowardQuota = false, transitionSeq = 99L, sessionId = idA, allowClaimOwnership = false, ensureDirCreated = true)
                assertEquals("Stale Session A MUST NOT steal ledger ownership from Session B", idB, s7Cm.activeSessionOwnerIdForTest("trk-race"))
                s7Cm.reserveSessionBytes("trk-race", 99_999L, 32L * 1024 * 1024, countsTowardQuota = true, sessionId = idA, transitionSeq = 99L)
                assertEquals("Stale Session A MUST NOT overwrite Session B quota reservation", 1_048_576L, s7Cm.usageBytes())
                s7Cm.markSessionInactive("trk-race", allocatedBytes = 0L, transitionSeq = 99L, sessionId = idA)
                assertTrue("Stale Session A MUST NOT deactivate Session B", s7Cm.isSessionActive("trk-race"))
                assertEquals(1_048_576L, s7Cm.usageBytes())

                // Revoked session A with isCallerStillValid={false} MUST NOT recreate deleted dir when ledger is empty
                s7Cm.markSessionInactive("trk-race", allocatedBytes = 0L, transitionSeq = 2L, sessionId = idB)
                val idC = java.util.UUID.randomUUID()
                val ghostDir = s7Cm.sessionDir("trk-ghost")
                assertFalse(ghostDir.exists())
                s7Cm.markSessionActive(
                    trackId = "trk-ghost",
                    countsTowardQuota = false,
                    transitionSeq = 1L,
                    sessionId = idC,
                    allowClaimOwnership = false,
                    ensureDirCreated = true,
                    isCallerStillValid = { false }
                )
                assertFalse("Revoked caller MUST NOT create sessionDir on disk", ghostDir.exists())
                assertFalse("Revoked caller MUST NOT reactivate ledger entry", s7Cm.isSessionActive("trk-ghost"))
            }

            // === S8: Truncated 0-byte read recovers without busy-looping + single lease revocation wakes blocked probe ===
            run {
                // S8a) Truncated payload file triggers recovery re-fetch (instead of premature -1 EOF or infinite busy-loop)
                val fullData = ByteArray(500_000) { ((it * 7 + 3) and 0xFF).toByte() }
                val s8Opens = AtomicInteger(0)
                val firstSliceClosed = java.util.concurrent.CountDownLatch(1)
                val s8Sess = MediaCacheSession(
                    StreamSourceRegistration(
                        accountHash = "acctS8",
                        trackId = "s8-trunc",
                        remoteUrl = "https://cdn.example.invalid/s8.flac",
                        cacheDestination = cm.cacheFile("s8-trunc", "s8.mkv"),
                        expectedSize = fullData.size.toLong(),
                        fileName = "s8.mkv",
                        cacheLimitBytes = 32L * 1024 * 1024,
                        cacheThreads = 1
                    ),
                    cm,
                    limiter,
                    opener = { _, rangeHdr ->
                        val openNum = s8Opens.incrementAndGet()
                        val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                        val resolved = parsed?.resolve(fullData.size.toLong()) ?: (0L to (fullData.size - 1L))
                        val slice = fullData.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                        val bodyStream: java.io.InputStream = if (openNum == 2) {
                            object : java.io.FilterInputStream(ByteArrayInputStream(slice)) {
                                override fun close() {
                                    super.close()
                                    firstSliceClosed.countDown()
                                }
                            }
                        } else {
                            ByteArrayInputStream(slice)
                        }
                        OpenedUpstreamStream(
                            206,
                            mapOf(
                                "content-range" to "bytes ${resolved.first}-${resolved.second}/${fullData.size}",
                                "content-length" to slice.size.toString()
                            ),
                            bodyStream,
                            totalSize = fullData.size.toLong(),
                            supportsRange = true
                        )
                    }
                )
                try {
                    s8Sess.attachReader(4096L)
                    s8Sess.ensureMetadataProbed()
                    val firstChunk = ByteArray(4096)
                    val firstRead = s8Sess.readThroughSession(4096L, firstChunk, 0, 4096)
                    assertTrue("Initial cached slice read must return > 0 bytes", firstRead > 0)
                    org.junit.Assert.assertArrayEquals(fullData.copyOfRange(4096, 4096 + firstRead), firstChunk.copyOf(firstRead))
                    assertTrue(
                        "Initial slice must complete before truncating payload.part",
                        firstSliceClosed.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    )
                    // Wait briefly for in-flight chunk write to finish committing intervals
                    val deadlineWait = System.currentTimeMillis() + 3_000L
                    while (!s8Sess.hasCachedSpan(4096L, fullData.size.toLong()) && System.currentTimeMillis() < deadlineWait) {
                        delay(10)
                    }
                    assertTrue("Interval [4096, fullData.size) must be covered prior to truncation", s8Sess.hasCachedSpan(4096L, fullData.size.toLong()))
                    val opensBeforeTruncate = s8Opens.get()
                    // Externally truncate payload.part to 0 bytes while intervals still claim [4096, 500000) is covered!
                    val payloadPart = File(cm.sessionDir("s8-trunc"), "payload.part")
                    assertTrue("payload.part must still exist (not yet promoted)", payloadPart.isFile)
                    java.io.RandomAccessFile(payloadPart, "rw").use { it.setLength(0L) }
                    val recovered = ByteArray(4096)
                    val nRec = s8Sess.readThroughSession(8192L, recovered, 0, 4096)
                    assertTrue("Truncated 0-byte read must drop contradictory interval and re-fetch", nRec > 0)
                    org.junit.Assert.assertArrayEquals(fullData.copyOfRange(8192, 8192 + nRec), recovered.copyOf(nRec))
                    assertTrue("Recovery must have triggered an upstream re-fetch", s8Opens.get() > opensBeforeTruncate)
                    s8Sess.detachReader()
                } finally {
                    s8Sess.revokeAndCancelAll()
                }

                // S8b) Revoking 1 of 2 InProcessStreamLeases wakes the revoked lease's blocked probe immediately without disturbing lease 2!
                val probeGate = CompletableDeferred<Unit>()
                val probeEntered = java.util.concurrent.CountDownLatch(1)
                val data2 = ByteArray(4096) { 0x5E }
                LocalStreamServer(
                    limiter = limiter,
                    opener = { _, rangeHdr ->
                        probeEntered.countDown()
                        probeGate.await()
                        val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                        val resolved = parsed?.resolve(data2.size.toLong()) ?: (0L to (data2.size - 1L))
                        val slice = data2.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                        OpenedUpstreamStream(
                            206,
                            mapOf(
                                "content-range" to "bytes ${resolved.first}-${resolved.second}/${data2.size}",
                                "content-length" to slice.size.toString()
                            ),
                            ByteArrayInputStream(slice),
                            totalSize = data2.size.toLong(),
                            supportsRange = true
                        )
                    }
                ).use { srv ->
                    val reg1 = StreamSourceRegistration(
                        token = "lease-tok-1",
                        accountHash = "acctS8L",
                        trackId = "s8-lease-trk",
                        remoteUrl = "https://cdn.example.invalid/s8l.flac",
                        cacheDestination = cm.cacheFile("s8-lease-trk", "s8l.flac"),
                        expectedSize = data2.size.toLong(),
                        fileName = "s8l.flac",
                        cacheLimitBytes = 32L * 1024 * 1024
                    )
                    val reg2 = reg1.copy(token = "lease-tok-2")
                    srv.registerInProcessSource(reg1, cm)
                    srv.registerInProcessSource(reg2, cm)
                    val lease1 = requireNotNull(srv.acquireInProcessLease("acctS8L", "lease-tok-1"))
                    val lease2 = requireNotNull(srv.acquireInProcessLease("acctS8L", "lease-tok-2"))
                    val sess1 = lease1.bindAndAttachSession(0L)
                    val sess2 = lease2.bindAndAttachSession(0L)
                    assertTrue("Both leases share the same MediaCacheSession", sess1 === sess2)

                    val lease1WokeMs = AtomicLong(-1L)
                    val lease1Err = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
                    val t1 = Thread {
                        val t0 = System.nanoTime()
                        try {
                            sess1.ensureMetadataProbedBlocking(
                                isLeaseRevoked = { lease1.isRevoked },
                                registerCancelHook = { cb -> lease1.registerRevokeHook(cb) }
                            )
                        } catch (t: Throwable) {
                            lease1Err.set(t)
                        } finally {
                            lease1WokeMs.set((System.nanoTime() - t0) / 1_000_000L)
                        }
                    }.apply { isDaemon = true; start() }

                    assertTrue("Lease 1 must enter probe", probeEntered.await(5L, java.util.concurrent.TimeUnit.SECONDS))
                    val revokeT0 = System.nanoTime()
                    srv.revokeSource("lease-tok-1")
                    t1.join(3_000L)
                    val wakeElapsed = (System.nanoTime() - revokeT0) / 1_000_000L
                    assertFalse("Revoked lease 1 thread must exit promptly", t1.isAlive)
                    assertTrue("Revoking lease 1 must wake its blocked probe fast (< 1500ms), got ${wakeElapsed}ms", wakeElapsed < 1500L)
                    assertNotNull("Revoked lease 1 must throw InterruptedIOException", lease1Err.get())
                    assertFalse("Shared MediaCacheSession MUST NOT be revoked while lease 2 is active", sess2.isSessionRevoked)

                    // Lease 2 continues cleanly once probe gate opens
                    probeGate.complete(Unit)
                    sess2.ensureMetadataProbedBlocking(
                        isLeaseRevoked = { lease2.isRevoked },
                        registerCancelHook = { cb -> lease2.registerRevokeHook(cb) }
                    )
                    val buf2 = ByteArray(1024)
                    var totalRead = 0
                    while (totalRead < buf2.size) {
                        val n = sess2.readThroughSessionBlocking(
                            totalRead.toLong(), buf2, totalRead, buf2.size - totalRead,
                            isLeaseRevoked = { lease2.isRevoked },
                            registerCancelHook = { cb -> lease2.registerRevokeHook(cb) }
                        )
                        assertTrue("Lease 2 blocking read must not hit premature EOF", n > 0)
                        totalRead += n
                    }
                    assertEquals(1024, totalRead)
                    assertEquals(0x5E.toByte(), buf2[0])
                    assertEquals(0x5E.toByte(), buf2[1023])
                    lease1.close()
                    lease2.close()
                }
            }

            // === Codex Review Hardening Regressions ===
            // R1) Old unvalidated tail intervals + new same-length weak-ETag / 200 sequential response MUST reset before promotion
            run {
                val r1Cm = CacheManager(File(tempDir, "r1-cache"))
                val totalLen = 65_536
                val oldTail = ByteArray(totalLen) { 0xAA.toByte() }
                val newFull = ByteArray(totalLen) { 0xCC.toByte() }
                val dest = r1Cm.cacheFile("r1-unval", "r1.flac")
                val r1Calls = AtomicInteger(0)
                val r1Sess = MediaCacheSession(
                    StreamSourceRegistration(
                        accountHash = "acctR1",
                        trackId = "r1-unval",
                        remoteUrl = "https://cdn.example.invalid/r1.flac",
                        cacheDestination = dest,
                        expectedSize = totalLen.toLong(),
                        fileName = "r1.flac",
                        cacheLimitBytes = 32L * 1024 * 1024,
                        cacheThreads = 1
                    ),
                    r1Cm,
                    limiter,
                    opener = { _, rangeHdr ->
                        val c = r1Calls.incrementAndGet()
                        if (c == 1 && rangeHdr != null) {
                            // Unvalidated tail slice with NO validator
                            OpenedUpstreamStream(
                                206,
                                mapOf("content-range" to "bytes 32768-65535/$totalLen", "content-length" to "32768"),
                                ByteArrayInputStream(oldTail.copyOfRange(32_768, totalLen)),
                                totalSize = totalLen.toLong(),
                                supportsRange = true,
                                validator = null
                            )
                        } else {
                            // New same-length 200 response carrying weak ETag and 0xCC bytes
                            OpenedUpstreamStream(
                                200,
                                mapOf("content-length" to totalLen.toString(), "etag" to "W/\"v2\""),
                                ByteArrayInputStream(newFull),
                                totalSize = totalLen.toLong(),
                                supportsRange = false,
                                validator = AssetVersionValidator(etag = "W/\"v2\"")
                            )
                        }
                    },
                    sequentialIdleGraceMs = 0L
                )
                try {
                    // Populate unvalidated tail [32768, 65536) with 0xAA
                    val ep0 = r1Sess.applyUpstreamMetadata(totalLen.toLong(), true, null)
                    r1Sess.recordDirectStreamChunk(oldTail, 32_768, 32_768, 32_768L, ep0)
                    assertTrue(r1Sess.hasCachedSpan(32_768L, totalLen.toLong()))

                    // Trigger weak-ETag 200 sequential stream -> MUST reset old unvalidated tail and promote pure 0xCC
                    r1Sess.applyUpstreamMetadata(totalLen.toLong(), false, AssetVersionValidator(etag = "W/\"v2\""), forceDisableRange = true)
                    r1Sess.attachReader(0L)
                    val out = ByteArray(totalLen)
                    var off = 0
                    while (off < totalLen) {
                        val n = r1Sess.readThroughSession(off.toLong(), out, off, totalLen - off)
                        assertTrue("Sequential read must make progress", n > 0)
                        off += n
                    }
                    org.junit.Assert.assertArrayEquals("Streamed bytes MUST be 100% 0xCC (zero old 0xAA tail mixed!)", newFull, out)
                    val waitPromote = System.currentTimeMillis() + 3_000L
                    while (!dest.isFile && System.currentTimeMillis() < waitPromote) {
                        delay(15)
                    }
                    assertTrue("Completed sequential payload should promote to permanent cache", dest.isFile)
                    org.junit.Assert.assertArrayEquals("Promoted cache file MUST be 100% 0xCC", newFull, dest.readBytes())
                    r1Sess.detachReader()
                } finally {
                    r1Sess.revokeAndCancelAll()
                }
            }

            // R2) Weak-ETag bytes=0-0 probe does NOT expose probe byte 0; mid-stream epoch change fails blocking reader
            run {
                val r2Cm = CacheManager(File(tempDir, "r2-cache"))
                val totalLen = 8192
                val v2Data = ByteArray(totalLen) { 0xBB.toByte() }
                val releaseTailGate = java.util.concurrent.CountDownLatch(1)
                val r2Sess = MediaCacheSession(
                    StreamSourceRegistration(
                        accountHash = "acctR2",
                        trackId = "r2-weak-probe",
                        remoteUrl = "https://cdn.example.invalid/r2.flac",
                        cacheDestination = r2Cm.cacheFile("r2-weak-probe", "r2.flac"),
                        expectedSize = totalLen.toLong(),
                        fileName = "r2.flac",
                        cacheLimitBytes = 32L * 1024 * 1024,
                        cacheThreads = 1
                    ),
                    r2Cm,
                    limiter,
                    opener = { _, rangeHdr ->
                        if (rangeHdr == "bytes=0-0") {
                            OpenedUpstreamStream(
                                206,
                                mapOf("content-range" to "bytes 0-0/$totalLen", "content-length" to "1", "etag" to "W/\"weak\""),
                                ByteArrayInputStream(byteArrayOf(0xAA.toByte())),
                                totalSize = totalLen.toLong(),
                                supportsRange = true,
                                validator = AssetVersionValidator(etag = "W/\"weak\"")
                            )
                        } else {
                            // Deliver first 2048 bytes immediately, then pause before tail so session stays genuinely
                            // mid-stream (not yet promoted) while we trigger the mid-stream version/epoch change.
                            val gatedStream = object : java.io.InputStream() {
                                private var pos = 0
                                override fun read(): Int {
                                    val b = ByteArray(1)
                                    val n = read(b, 0, 1)
                                    return if (n < 0) -1 else (b[0].toInt() and 0xFF)
                                }
                                override fun read(b: ByteArray, off: Int, len: Int): Int {
                                    if (pos >= v2Data.size) return -1
                                    if (pos == 2048) {
                                        runCatching { releaseTailGate.await(5L, java.util.concurrent.TimeUnit.SECONDS) }
                                    }
                                    val limit = if (pos < 2048) 2048 else v2Data.size
                                    val take = minOf(len, limit - pos)
                                    System.arraycopy(v2Data, pos, b, off, take)
                                    pos += take
                                    return take
                                }
                            }
                            OpenedUpstreamStream(
                                200,
                                mapOf("content-length" to totalLen.toString(), "etag" to "W/\"weak\""),
                                gatedStream,
                                totalSize = totalLen.toLong(),
                                supportsRange = false,
                                validator = AssetVersionValidator(etag = "W/\"weak\"")
                            )
                        }
                    },
                    sequentialIdleGraceMs = 0L
                )
                try {
                    r2Sess.attachReader(0L)
                    r2Sess.ensureMetadataProbed()
                    assertFalse("Weak-ETag probe MUST NOT cache byte 0 before sequential GET", r2Sess.hasCachedSpan(0L, 1L))
                    var observedEpoch: Long? = null
                    val buf = ByteArray(totalLen)
                    var readOff = 0
                    while (readOff < 1024) {
                        val n = r2Sess.readThroughSessionBlocking(
                            offset = readOff.toLong(),
                            dest = buf,
                            destOffset = readOff,
                            maxLength = 1024 - readOff,
                            expectedDeliveredEpoch = observedEpoch,
                            onEpochObserved = { ep -> if (observedEpoch == null) observedEpoch = ep }
                        )
                        assertTrue(n > 0)
                        readOff += n
                    }
                    assertEquals("Byte 0 MUST come from live sequential stream (0xBB), NOT probe (0xAA)", 0xBB.toByte(), buf[0])
                    assertNotNull(observedEpoch)
                    // Mid-stream epoch switch MUST cause next blocking read with old expectedDeliveredEpoch to throw IOException
                    val bumpedEpoch = r2Sess.applyUpstreamMetadata(totalLen.toLong(), false, AssetVersionValidator(etag = "\"new-strong\""), forceDisableRange = true)
                    assertTrue("Mid-stream validator change must advance storageEpoch", bumpedEpoch > observedEpoch!!)
                    val epochErr = runCatching {
                        r2Sess.readThroughSessionBlocking(
                            offset = readOff.toLong(),
                            dest = buf,
                            destOffset = readOff,
                            maxLength = 256,
                            expectedDeliveredEpoch = observedEpoch
                        )
                    }.exceptionOrNull()
                    assertTrue("Mid-stream version/epoch change MUST fail active reader so DataSource reopens, got $epochErr", epochErr is java.io.IOException)
                    r2Sess.detachReader()
                } finally {
                    releaseTailGate.countDown()
                    r2Sess.revokeAndCancelAll()
                }
            }

            // R3) Oversized sequential stream pauses cleanly during grace window without dropping chunks or leaving holes
            run {
                val r3Cm = CacheManager(File(tempDir, "r3-cache"))
                val totalLen = 2 * 1024 * 1024 // 2 MiB > 1 MiB cacheLimit -> oversized block pool
                val videoData = ByteArray(totalLen) { ((it * 13 + 5) and 0xFF).toByte() }
                val firstChunkDelivered = java.util.concurrent.CountDownLatch(1)
                val openCount = AtomicInteger(0)
                val r3Sess = MediaCacheSession(
                    StreamSourceRegistration(
                        accountHash = "acctR3",
                        trackId = "r3-oversized-grace",
                        remoteUrl = "https://cdn.example.invalid/r3.mp4",
                        cacheDestination = r3Cm.cacheFile("r3-oversized-grace", "r3.mp4"),
                        expectedSize = totalLen.toLong(),
                        fileName = "r3.mp4",
                        cacheLimitBytes = 1024L * 1024L,
                        cacheThreads = 1
                    ),
                    r3Cm,
                    limiter,
                    opener = { _, _ ->
                        openCount.incrementAndGet()
                        val slowStream = object : java.io.InputStream() {
                            private var pos = 0
                            override fun read(): Int {
                                val b = ByteArray(1)
                                val n = read(b, 0, 1)
                                return if (n < 0) -1 else (b[0].toInt() and 0xFF)
                            }
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (pos >= videoData.size) return -1
                                val chunk = minOf(len, 16_384, videoData.size - pos)
                                System.arraycopy(videoData, pos, b, off, chunk)
                                pos += chunk
                                firstChunkDelivered.countDown()
                                Thread.sleep(5L)
                                return chunk
                            }
                        }
                        OpenedUpstreamStream(
                            200,
                            mapOf("content-length" to totalLen.toString(), "etag" to "W/\"vid\""),
                            slowStream,
                            totalSize = totalLen.toLong(),
                            supportsRange = false,
                            validator = AssetVersionValidator(etag = "W/\"vid\"")
                        )
                    },
                    sequentialIdleGraceMs = 2_000L
                )
                try {
                    assertTrue(r3Sess.usesOversizedBlockPool)
                    r3Sess.applyUpstreamMetadata(totalLen.toLong(), false, AssetVersionValidator(etag = "W/\"vid\""), forceDisableRange = true)
                    r3Sess.attachReader(0L)
                    val head = ByteArray(16_384)
                    val nHead = r3Sess.readThroughSession(0L, head, 0, head.size)
                    assertTrue(nHead > 0)
                    // Detach last reader during sequential stream (enters grace window) and reopen 120ms later
                    r3Sess.detachReader()
                    delay(120L)
                    r3Sess.attachReader(nHead.toLong())
                    // Read next 128 KiB continuously -> MUST reuse same stream (openCount == 1) with zero hole!
                    val contLen = 131_072
                    val contBuf = ByteArray(contLen)
                    var got = 0
                    while (got < contLen) {
                        val n = r3Sess.readThroughSession(nHead.toLong() + got, contBuf, got, contLen - got)
                        assertTrue("Reopened oversized stream MUST NOT have missing hole", n > 0)
                        got += n
                    }
                    org.junit.Assert.assertArrayEquals(
                        videoData.copyOfRange(nHead, nHead + contLen),
                        contBuf
                    )
                    assertEquals("Immediate reopen during grace MUST reuse the single live GET stream", 1, openCount.get())
                    r3Sess.detachReader()
                } finally {
                    r3Sess.revokeAndCancelAll()
                }
            }

            // R8) CacheManager.reserveSessionBytes rejects out-of-order older quotaSeq snapshot
            run {
                val r8Cm = CacheManager(File(tempDir, "r8-cache"))
                val sid = java.util.UUID.randomUUID()
                r8Cm.markSessionActive("trk-qseq", countsTowardQuota = true, transitionSeq = 1L, sessionId = sid)
                r8Cm.reserveSessionBytes("trk-qseq", 1_048_576L, 32L * 1024 * 1024, countsTowardQuota = true, sessionId = sid, transitionSeq = 1L, quotaSeq = 10L)
                assertEquals(1_048_576L, r8Cm.usageBytes())
                // Older snapshot (quotaSeq = 5 < 10) arrives late -> MUST NOT regress usageBytes to 524_288!
                r8Cm.reserveSessionBytes("trk-qseq", 524_288L, 32L * 1024 * 1024, countsTowardQuota = true, sessionId = sid, transitionSeq = 1L, quotaSeq = 5L)
                assertEquals("Stale lower quotaSeq snapshot MUST NOT regress CacheManager usage", 1_048_576L, r8Cm.usageBytes())
                // Explicit quota reset clears quotaReserveSeq and resets usage cleanly
                r8Cm.syncSessionQuotaReset("trk-qseq", countsTowardQuota = true, limitBytes = 32L * 1024 * 1024, transitionSeq = 2L, sessionId = sid)
                assertEquals(0L, r8Cm.usageBytes())
            }

            // R9) Closing 1 of 2 leases wakes its blocked reader immediately (isClosedOrRevoked) while lease 2 keeps session alive
            run {
                val holdGate = CompletableDeferred<Unit>()
                val readEntered = java.util.concurrent.CountDownLatch(1)
                LocalStreamServer(
                    limiter = limiter,
                    opener = { _, rangeHdr ->
                        if (rangeHdr == "bytes=0-0") {
                            OpenedUpstreamStream(
                                206,
                                mapOf("content-range" to "bytes 0-0/4096", "content-length" to "1"),
                                ByteArrayInputStream(byteArrayOf(0x42)),
                                totalSize = 4096L,
                                supportsRange = true
                            )
                        } else {
                            readEntered.countDown()
                            holdGate.await()
                            OpenedUpstreamStream(
                                206,
                                mapOf("content-range" to "bytes 1-4095/4096", "content-length" to "4095"),
                                ByteArrayInputStream(ByteArray(4095) { 0x42 }),
                                totalSize = 4096L,
                                supportsRange = true
                            )
                        }
                    }
                ).use { srv ->
                    val reg1 = StreamSourceRegistration(
                        token = "close-tok-1",
                        accountHash = "acctR9",
                        trackId = "r9-close-trk",
                        remoteUrl = "https://cdn.example.invalid/r9.flac",
                        cacheDestination = cm.cacheFile("r9-close-trk", "r9.flac"),
                        expectedSize = 4096L,
                        fileName = "r9.flac",
                        cacheLimitBytes = 32L * 1024 * 1024
                    )
                    val reg2 = reg1.copy(token = "close-tok-2")
                    srv.registerInProcessSource(reg1, cm)
                    srv.registerInProcessSource(reg2, cm)
                    val l1 = requireNotNull(srv.acquireInProcessLease("acctR9", "close-tok-1"))
                    val l2 = requireNotNull(srv.acquireInProcessLease("acctR9", "close-tok-2"))
                    val s1 = l1.bindAndAttachSession(0L)
                    val s2 = l2.bindAndAttachSession(0L)
                    s1.ensureMetadataProbed()

                    val errRef = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
                    val readerThread = Thread {
                        try {
                            val b = ByteArray(1024)
                            s1.readThroughSessionBlocking(
                                offset = 1L,
                                dest = b,
                                destOffset = 0,
                                maxLength = b.size,
                                isLeaseRevoked = { l1.isClosedOrRevoked },
                                registerCancelHook = { cb -> l1.registerRevokeHook(cb) }
                            )
                        } catch (t: Throwable) {
                            errRef.set(t)
                        }
                    }.apply { isDaemon = true; start() }

                    assertTrue(readEntered.await(5L, java.util.concurrent.TimeUnit.SECONDS))
                    l1.close()
                    readerThread.join(3_000L)
                    assertFalse("Closing lease 1 MUST wake its blocked reader immediately", readerThread.isAlive)
                    assertNotNull("Closed lease 1 MUST fail with InterruptedIOException", errRef.get())
                    assertFalse("Shared session MUST remain alive for lease 2", s2.isSessionRevoked)
                    holdGate.complete(Unit)
                    val b2 = ByteArray(64)
                    val n2 = s2.readThroughSessionBlocking(
                        offset = 1L,
                        dest = b2,
                        destOffset = 0,
                        maxLength = b2.size,
                        isLeaseRevoked = { l2.isClosedOrRevoked },
                        registerCancelHook = { cb -> l2.registerRevokeHook(cb) }
                    )
                    assertTrue(n2 > 0)
                    assertEquals(0x42.toByte(), b2[0])
                    l2.close()
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifyWeakEtagColdStartLocaleBlockNamesAndCacheDiagLogs(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("cloudtune-v152-cache-test").toFile()
        val prevLocale = java.util.Locale.getDefault()
        try {
            // 1) Weak ETag cold start disables supportsRange AND still triggers version_reset on mutated content (zero byte mixing!)
            CloudTuneDiagLog.clear()
            val cmWeak = CacheManager(File(tempDir, "weak-cold-cache"))
            val limiter = GlobalTransferLimiter(2, 4)
            val trackId = "weak-cold-trk"
            val totalLen = 32_768L
            val sessionDir = cmWeak.sessionDir(trackId).apply { mkdirs() }
            // Seed persisted partial session with weak ETag W/"same" and legacy supportsRange=true + 8 KiB of 0xAA
            File(sessionDir, "payload.part").writeBytes(ByteArray(8_192) { 0xAA.toByte() })
            File(sessionDir, "session.json").writeText(
                """{"trackId":"$trackId","totalSize":$totalLen,"supportsRange":true,"etag":"W/\"same\"","intervals":[{"start":0,"endExclusive":8192}]}""",
                Charsets.UTF_8
            )
            val rangeHeadersSeen = Collections.synchronizedList(mutableListOf<String?>())
            val coldWeakSession = MediaCacheSession(
                registration = StreamSourceRegistration(
                    accountHash = "acctWeakCold",
                    trackId = trackId,
                    remoteUrl = "https://cdn.example.invalid/weak-cold.flac",
                    cacheDestination = cmWeak.cacheFile(trackId, "weak-cold.flac"),
                    expectedSize = totalLen,
                    fileName = "weak-cold.flac",
                    cacheLimitBytes = 32L * 1024 * 1024,
                    cacheThreads = 2
                ),
                cacheManager = cmWeak,
                limiter = limiter,
                opener = { _, range ->
                    rangeHeadersSeen.add(range)
                    // Same length, SAME weak ETag W/"same", but content mutated to ALL 0xBB!
                    OpenedUpstreamStream(
                        statusCode = 200,
                        headers = mapOf("content-length" to totalLen.toString(), "etag" to "W/\"same\""),
                        bodyStream = ByteArrayInputStream(ByteArray(totalLen.toInt()) { 0xBB.toByte() }),
                        totalSize = totalLen,
                        supportsRange = false,
                        validator = AssetVersionValidator(etag = "W/\"same\"")
                    )
                },
                sequentialIdleGraceMs = 0L
            )
            try {
                assertEquals("Weak ETag cold start MUST disable supportsRange", false, coldWeakSession.knownSupportsRange)
                val promotedFile = coldWeakSession.ensureFullyCached(parallelThreads = 2)
                assertTrue("Cold-started weak ETag MUST NEVER issue Range requests", rangeHeadersSeen.all { it == null })
                val finalBytes = promotedFile.readBytes()
                assertEquals(totalLen.toInt(), finalBytes.size)
                assertTrue(
                    "Same-length same-weak-ETag mutated content MUST reset cleanly with ZERO 0xAA/0xBB byte mixing",
                    finalBytes.all { it == 0xBB.toByte() }
                )
                assertTrue(
                    "Version reset MUST emit WARN stage=cache op=version_reset",
                    CloudTuneDiagLog.snapshot().any { it.stage == "cache" && it.op == "version_reset" && it.reasonCode == "VERSION_RESET" }
                )
            } finally {
                coldWeakSession.revokeAndCancelAll()
            }

            // 1b) Weak ETag cold start via streaming readThroughSessionBlocking MUST discard stale partial bytes on init
            //     so the VERY FIRST read from offset 0 serves ONLY fresh 0xBB content (zero stale 0xAA bytes served!)
            CloudTuneDiagLog.clear()
            val weakStreamCacheRoot = File(tempDir, "weak-cold-stream-cache")
            val streamTrackId = "weak-cold-stream-trk"
            // Seed stale partial session BEFORE creating CacheManager so cold-start quota scan observes 8 KiB on disk
            val seedCmWeakStream = CacheManager(weakStreamCacheRoot)
            val streamSessionDir = seedCmWeakStream.sessionDir(streamTrackId).apply { mkdirs() }
            File(streamSessionDir, "payload.part").writeBytes(ByteArray(8_192) { 0xAA.toByte() })
            File(streamSessionDir, "session.json").writeText(
                """{"trackId":"$streamTrackId","totalSize":$totalLen,"supportsRange":true,"etag":"W/\"same\"","intervals":[{"start":0,"endExclusive":8192}]}""",
                Charsets.UTF_8
            )
            val cmWeakStream = CacheManager(weakStreamCacheRoot)
            assertEquals("Cold-start CacheManager scan should observe seeded 8 KiB partial session", 8_192L, cmWeakStream.usageBytes())
            val streamRangesSeen = Collections.synchronizedList(mutableListOf<String?>())
            val coldWeakStreamSess = MediaCacheSession(
                registration = StreamSourceRegistration(
                    accountHash = "acctWeakColdStream",
                    trackId = streamTrackId,
                    remoteUrl = "https://cdn.example.invalid/weak-cold-stream.flac",
                    cacheDestination = cmWeakStream.cacheFile(streamTrackId, "weak-cold-stream.flac"),
                    expectedSize = totalLen,
                    fileName = "weak-cold-stream.flac",
                    cacheLimitBytes = 32L * 1024 * 1024,
                    cacheThreads = 1
                ),
                cacheManager = cmWeakStream,
                limiter = limiter,
                opener = { _, range ->
                    streamRangesSeen.add(range)
                    OpenedUpstreamStream(
                        statusCode = 200,
                        headers = mapOf("content-length" to totalLen.toString(), "etag" to "W/\"same\""),
                        bodyStream = ByteArrayInputStream(ByteArray(totalLen.toInt()) { 0xBB.toByte() }),
                        totalSize = totalLen,
                        supportsRange = false,
                        validator = AssetVersionValidator(etag = "W/\"same\"")
                    )
                },
                sequentialIdleGraceMs = 0L
            )
            try {
                assertEquals("Weak ETag cold start MUST disable supportsRange", false, coldWeakStreamSess.knownSupportsRange)
                assertEquals(
                    "Weak ETag cold start MUST discard stale incomplete intervals before serving readers",
                    0L,
                    coldWeakStreamSess.currentCoveredIntervals().totalCoveredBytes
                )
                assertEquals(
                    "Weak ETag cold start MUST reset discarded partial session quota cleanly",
                    0L,
                    cmWeakStream.usageBytes()
                )
                coldWeakStreamSess.attachReader(0L)
                var observedEpoch: Long? = null
                val fullStreamed = ByteArray(totalLen.toInt())
                var cursor = 0
                while (cursor < fullStreamed.size) {
                    val got = coldWeakStreamSess.readThroughSessionBlocking(
                        offset = cursor.toLong(),
                        dest = fullStreamed,
                        destOffset = cursor,
                        maxLength = fullStreamed.size - cursor,
                        expectedDeliveredEpoch = observedEpoch,
                        onEpochObserved = { ep -> if (observedEpoch == null) observedEpoch = ep }
                    )
                    assertTrue("Expected positive bytes from fresh sequential GET, got $got", got > 0)
                    cursor += got
                }
                assertNotNull("Fresh sequential stream must establish delivered epoch", observedEpoch)
                assertTrue("Weak ETag cold start MUST NEVER issue Range requests", streamRangesSeen.all { it == null })
                assertTrue(
                    "Very first read from offset 0 MUST receive 100% fresh 0xBB content (zero stale 0xAA bytes served!)",
                    fullStreamed.all { it == 0xBB.toByte() }
                )
                assertTrue(
                    "First sequential GET on weak-ETag cold start MUST still emit WARN stage=cache op=version_reset",
                    CloudTuneDiagLog.snapshot().any { it.stage == "cache" && it.op == "version_reset" && it.reasonCode == "VERSION_RESET" }
                )
                coldWeakStreamSess.detachReader()
            } finally {
                coldWeakStreamSess.revokeAndCancelAll()
            }

            // 2) Non-Latin locale (ar-EG) MUST still generate ASCII block-000000.bin filenames
            val arabicLocale = java.util.Locale.forLanguageTag("ar-EG")
            java.util.Locale.setDefault(arabicLocale)
            try {
                val cmLocale = CacheManager(File(tempDir, "locale-cache"))
                val oversizedSize = 40L * 1024 * 1024
                val localeSess = MediaCacheSession(
                    registration = StreamSourceRegistration(
                        accountHash = "acctLocale",
                        trackId = "locale-vid",
                        remoteUrl = "https://cdn.example.invalid/movie.mp4",
                        cacheDestination = cmLocale.cacheFile("locale-vid", "movie.mp4"),
                        expectedSize = oversizedSize,
                        fileName = "movie.mp4",
                        cacheLimitBytes = 8L * 1024 * 1024,
                        cacheThreads = 1
                    ),
                    cacheManager = cmLocale,
                    limiter = limiter,
                    opener = { _, _ ->
                        OpenedUpstreamStream(
                            206,
                            mapOf("content-range" to "bytes 0-1023/$oversizedSize", "content-length" to "1024"),
                            ByteArrayInputStream(ByteArray(1024) { 0x55 }),
                            totalSize = oversizedSize,
                            supportsRange = true
                        )
                    }
                )
                try {
                    assertTrue(localeSess.usesOversizedBlockPool)
                    localeSess.attachReader(0L)
                    localeSess.recordDirectStreamChunk(ByteArray(1024) { 0x55 }, 0, 1024, 0L, localeSess.currentStorageEpoch)
                    val sDir = cmLocale.sessionDir("locale-vid")
                    val files = sDir.listFiles()?.map { it.name }.orEmpty()
                    assertTrue("Oversized block filename MUST be ASCII block-000000.bin under ar-EG locale, got=$files", "block-000000.bin" in files)
                    localeSess.detachReader()
                } finally {
                    localeSess.revokeAndCancelAll()
                }
            } finally {
                java.util.Locale.setDefault(prevLocale)
            }

            // 3) Retry exhaustion in probe records WARN stage=cache op=probe
            CloudTuneDiagLog.clear()
            val cmRetry = CacheManager(File(tempDir, "retry-exhaust-cache"))
            val retrySess = MediaCacheSession(
                registration = StreamSourceRegistration(
                    accountHash = "acctRetry",
                    trackId = "retry-trk",
                    remoteUrl = "https://cdn.example.invalid/retry.m4a",
                    cacheDestination = cmRetry.cacheFile("retry-trk", "retry.m4a"),
                    expectedSize = 4096L,
                    fileName = "retry.m4a",
                    cacheLimitBytes = 8L * 1024 * 1024,
                    cacheThreads = 1
                ),
                cacheManager = cmRetry,
                limiter = limiter,
                opener = { _, _ -> throw IOException("simulated transient probe failure") }
            )
            try {
                val probeErr = runCatching { retrySess.ensureMetadataProbed() }.exceptionOrNull()
                assertNotNull(probeErr)
                val probeLog = CloudTuneDiagLog.snapshot().lastOrNull { it.stage == "cache" && it.op == "probe" }
                assertNotNull("Probe retry exhaustion must record WARN stage=cache op=probe", probeLog)
                assertEquals(CloudTuneDiagLog.Level.WARN, probeLog!!.level)
                assertEquals("IO_ERROR", probeLog.reasonCode)
                assertEquals("IOException", probeLog.exc)
                assertNotNull(probeLog.durMs)
            } finally {
                retrySess.revokeAndCancelAll()
            }

            // 4) CacheManager index rebuild, corrupt eviction, and promote failure emit WARN stage=cache
            CloudTuneDiagLog.clear()
            val cmDiagDir = File(tempDir, "cm-diag").apply { mkdirs() }
            File(cmDiagDir, "index.json").writeText("{corrupt-json", Charsets.UTF_8)
            val cmDiag = CacheManager(cmDiagDir)
            assertTrue(
                "Corrupt index.json rebuild must emit stage=cache op=index_rebuild",
                CloudTuneDiagLog.snapshot().any { it.stage == "cache" && it.op == "index_rebuild" && it.reasonCode == "INDEX_CORRUPT" }
            )

            val goodFile = cmDiag.cacheFile("trk-evict", "Evict.m4a")
            goodFile.writeBytes(ByteArray(512) { 0x11 })
            cmDiag.recordCompletedFile("trk-evict", goodFile, 512L, 8L * 1024 * 1024)
            // Corrupt file size on disk -> existingCachedFile evicts & logs cache_evict
            goodFile.writeBytes(ByteArray(100) { 0x22 })
            CloudTuneDiagLog.clear()
            assertNull(cmDiag.existingCachedFile("trk-evict"))
            assertTrue(
                "Corrupt cache eviction must emit stage=cache op=cache_evict",
                CloudTuneDiagLog.snapshot().any { it.stage == "cache" && it.op == "cache_evict" && it.reasonCode == "CACHE_CORRUPT" && it.fileExt == ".m4a" }
            )

            // Promotion failure (non-existent staged payload) logs promote_fail
            CloudTuneDiagLog.clear()
            val promoErr = runCatching {
                cmDiag.promoteSessionPayloadToCache(
                    trackId = "trk-promo-fail",
                    stagedPayloadFile = File(cmDiagDir, "does-not-exist.part"),
                    destinationFile = cmDiag.cacheFile("trk-promo-fail", "Fail.m4a"),
                    sizeBytes = 100L,
                    limitBytes = 8L * 1024 * 1024
                )
            }.exceptionOrNull()
            assertNotNull(promoErr)
            assertTrue(
                "Promotion failure must emit stage=cache op=promote_fail",
                CloudTuneDiagLog.snapshot().any { it.stage == "cache" && it.op == "promote_fail" && it.fileExt == ".m4a" }
            )
        } finally {
            java.util.Locale.setDefault(prevLocale)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifyRefreshRemoteUrlSingleFlightDispatchesOffCallerThreadAndCancelsCleanlyOnRevokeRace(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("cloudtune-refresh-singleflight-race").toFile()
        val callerExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "cloudtune-refresh-caller").apply { isDaemon = true }
        }
        val callerDispatcher = callerExecutor.asCoroutineDispatcher()
        try {
            val callerThread = withContext(callerDispatcher) { Thread.currentThread() }
            val cm = CacheManager(File(tempDir, "cache"))
            val limiter = GlobalTransferLimiter(maxPermits = 4)
            val staleUrl = "https://cdn.example.invalid/stale.m4a?expires=1000"
            val freshUrl = "https://cdn.example.invalid/fresh.m4a?expires=1893456000"

            // 1) Direct refreshRemoteUrlSingleFlight AND openUpstreamWithRefresh near-expiry path MUST execute urlRefresher off caller thread
            val refresherCalls = AtomicInteger(0)
            val refresherThreads = Collections.synchronizedList(mutableListOf<Thread>())
            val ioBlockThreads = Collections.synchronizedList(mutableListOf<Thread>())
            val reg1 = StreamSourceRegistration(
                token = "tok-off-caller",
                accountHash = "acct-refresh-sf",
                trackId = "trk-off-caller",
                remoteUrl = staleUrl,
                cacheDestination = cm.cacheFile("trk-off-caller", "OffCaller.m4a"),
                expectedSize = 64L,
                fileName = "OffCaller.m4a",
                cacheLimitBytes = 16L * 1024L * 1024L
            )
            val session1 = MediaCacheSession(
                registration = reg1,
                cacheManager = cm,
                limiter = limiter,
                opener = UpstreamStreamOpener { url, _ ->
                    OpenedUpstreamStream(200, emptyMap(), ByteArrayInputStream(ByteArray(64)), totalSize = 64L, supportsRange = true, finalUrl = url)
                },
                urlRefresher = { _, _ ->
                    refresherCalls.incrementAndGet()
                    refresherThreads.add(Thread.currentThread())
                    withContext(Dispatchers.IO) {
                        ioBlockThreads.add(Thread.currentThread())
                        freshUrl
                    }
                }
            )
            try {
                val refreshedDirect = withContext(callerDispatcher) {
                    session1.refreshRemoteUrlSingleFlight(staleUrl)
                }
                assertEquals(freshUrl, refreshedDirect)
                assertEquals(1, refresherCalls.get())
                assertTrue("urlRefresher must run off caller thread", refresherThreads.all { it !== callerThread })
                assertTrue("nested withContext(Dispatchers.IO) inside urlRefresher must run off caller thread", ioBlockThreads.all { it !== callerThread })
                assertEquals(0, session1.inFlightRefreshCountForTest())

                // Also verify openUpstreamWithRefresh near-expiry refresh dispatches urlRefresher off caller thread
                refresherThreads.clear()
                ioBlockThreads.clear()
                val nearExpiryUrl = "https://cdn.example.invalid/near-expiry.m4a?expires=1700000000"
                session1.updateRegistration(reg1.copy(remoteUrl = nearExpiryUrl), preserveRefreshedUrl = false)
                var heldPermit: TransferPriority? = null
                try {
                    val opened = withContext(callerDispatcher) {
                        session1.openUpstreamWithRefresh(rangeHeader = "bytes=0-63", priority = TransferPriority.URGENT_PLAYBACK) { p ->
                            heldPermit = p
                        }
                    }
                    opened.closeGracefully()
                } finally {
                    heldPermit?.let { limiter.release(it) }
                }
                assertEquals(2, refresherCalls.get())
                assertTrue("openUpstreamWithRefresh urlRefresher must run off caller thread", refresherThreads.all { it !== callerThread })
                assertTrue("openUpstreamWithRefresh nested IO block must run off caller thread", ioBlockThreads.all { it !== callerThread })
                assertEquals(0, session1.inFlightRefreshCountForTest())
            } finally {
                session1.revokeAndCancelAll()
            }

            // 2) Pre-attach revoke race (regression for old self-defeating `&& !entry.deferred.isCompleted` bug):
            //    markRevokedAndAbortInFlight() cancels entry.deferred while entry.job is still null;
            //    refreshJob MUST still be cancelled without starting, urlRefresher MUST NOT run, and await() MUST NOT hang!
            refresherCalls.set(0)
            val regPreRevoke = reg1.copy(token = "tok-pre-revoke", trackId = "trk-pre-revoke")
            val preRevokeSession = MediaCacheSession(
                registration = regPreRevoke,
                cacheManager = cm,
                limiter = limiter,
                opener = UpstreamStreamOpener { _, _ -> error("opener should not run") },
                urlRefresher = { _, _ ->
                    refresherCalls.incrementAndGet()
                    freshUrl
                }
            )
            try {
                preRevokeSession.onBeforeRefreshAttachJobForTest = {
                    preRevokeSession.onBeforeRefreshAttachJobForTest = null
                    preRevokeSession.markRevokedAndAbortInFlight()
                }
                val err = withTimeout(5_000L) {
                    runCatching {
                        withContext(callerDispatcher) { preRevokeSession.refreshRemoteUrlSingleFlight(staleUrl) }
                    }.exceptionOrNull()
                }
                assertTrue("Pre-attach revoke race must fail with CancellationException, got $err", err is CancellationException)
                assertEquals("Pre-attach revoke must cancel lazy refreshJob before invoking urlRefresher", 0, refresherCalls.get())
                assertEquals(0, preRevokeSession.inFlightRefreshCountForTest())
            } finally {
                preRevokeSession.revokeAndCancelAll()
            }

            // 3) Post-attach pre-start revoke race (both markRevokedAndAbortInFlight and full revokeAndCancelAll)
            for (fullRevoke in listOf(false, true)) {
                refresherCalls.set(0)
                val regPostRevoke = reg1.copy(token = "tok-post-revoke-$fullRevoke", trackId = "trk-post-revoke-$fullRevoke")
                val postRevokeSession = MediaCacheSession(
                    registration = regPostRevoke,
                    cacheManager = cm,
                    limiter = limiter,
                    opener = UpstreamStreamOpener { _, _ -> error("opener should not run") },
                    urlRefresher = { _, _ ->
                        refresherCalls.incrementAndGet()
                        freshUrl
                    }
                )
                try {
                    postRevokeSession.onBeforeRefreshStartForTest = {
                        postRevokeSession.onBeforeRefreshStartForTest = null
                        if (fullRevoke) postRevokeSession.revokeAndCancelAll() else postRevokeSession.markRevokedAndAbortInFlight()
                    }
                    val err = withTimeout(5_000L) {
                        runCatching {
                            withContext(callerDispatcher) { postRevokeSession.refreshRemoteUrlSingleFlight(staleUrl) }
                        }.exceptionOrNull()
                    }
                    assertTrue("Post-attach pre-start revoke (full=$fullRevoke) must fail with CancellationException, got $err", err is CancellationException)
                    assertEquals("Post-attach pre-start revoke (full=$fullRevoke) must not invoke urlRefresher", 0, refresherCalls.get())
                    assertEquals(0, postRevokeSession.inFlightRefreshCountForTest())
                } finally {
                    postRevokeSession.revokeAndCancelAll()
                }
            }

            // 4) Sole waiter cancellation while refreshJob is in flight MUST cancel refreshJob and clear inFlightRefreshes
            val enteredRefresher = CompletableDeferred<Unit>()
            val refresherCancelled = CompletableDeferred<Unit>()
            val regWaiterCancel = reg1.copy(token = "tok-waiter-cancel", trackId = "trk-waiter-cancel")
            val cancelSession = MediaCacheSession(
                registration = regWaiterCancel,
                cacheManager = cm,
                limiter = limiter,
                opener = UpstreamStreamOpener { _, _ -> error("opener should not run") },
                urlRefresher = { _, _ ->
                    enteredRefresher.complete(Unit)
                    try {
                        delay(30_000L)
                    } catch (ce: CancellationException) {
                        refresherCancelled.complete(Unit)
                        throw ce
                    }
                    freshUrl
                }
            )
            try {
                val waiterJob = launch(callerDispatcher) {
                    cancelSession.refreshRemoteUrlSingleFlight(staleUrl)
                }
                withTimeout(5_000L) { enteredRefresher.await() }
                waiterJob.cancelAndJoin()
                withTimeout(5_000L) { refresherCancelled.await() }
                assertEquals(0, cancelSession.inFlightRefreshCountForTest())
            } finally {
                cancelSession.revokeAndCancelAll()
            }

            // 5) Multi-thread concurrent revoke race stress: must never hang or leak refresh entries
            repeat(20) { round ->
                val regStress = reg1.copy(token = "tok-stress-$round", trackId = "trk-stress-$round")
                val stressSess = MediaCacheSession(
                    registration = regStress,
                    cacheManager = cm,
                    limiter = limiter,
                    opener = UpstreamStreamOpener { _, _ -> error("opener should not run") },
                    urlRefresher = { _, _ ->
                        delay(5L)
                        freshUrl
                    }
                )
                try {
                    withTimeout(5_000L) {
                        val rJob = async(callerDispatcher) {
                            runCatching { stressSess.refreshRemoteUrlSingleFlight(staleUrl) }
                        }
                        val revokeJob = async(Dispatchers.Default) {
                            stressSess.markRevokedAndAbortInFlight()
                        }
                        rJob.await()
                        revokeJob.await()
                    }
                    assertEquals(0, stressSess.inFlightRefreshCountForTest())
                } finally {
                    stressSess.revokeAndCancelAll()
                }
            }

            // 6) Shared waiter survives sibling cancellation on refreshRemoteUrlSingleFlight
            val sharedEntered = CompletableDeferred<Unit>()
            val sharedRelease = CompletableDeferred<Unit>()
            val sharedRefreshCalls = AtomicInteger(0)
            val sharedSess = MediaCacheSession(
                registration = reg1.copy(token = "tok-shared-ref", trackId = "trk-shared-ref"),
                cacheManager = cm,
                limiter = limiter,
                opener = UpstreamStreamOpener { _, _ -> error("opener should not run") },
                urlRefresher = { _, _ ->
                    sharedRefreshCalls.incrementAndGet()
                    sharedEntered.complete(Unit)
                    sharedRelease.await()
                    freshUrl
                }
            )
            try {
                val w1 = async(callerDispatcher) { sharedSess.refreshRemoteUrlSingleFlight(staleUrl) }
                withTimeout(5_000L) { sharedEntered.await() }
                val w2 = async(callerDispatcher) { sharedSess.refreshRemoteUrlSingleFlight(staleUrl) }
                withTimeout(5_000L) {
                    withContext(callerDispatcher) {}
                    w1.cancelAndJoin()
                    sharedRelease.complete(Unit)
                    assertEquals(freshUrl, w2.await())
                }
                assertEquals(1, sharedRefreshCalls.get())
                assertEquals(0, sharedSess.inFlightRefreshCountForTest())
            } finally {
                sharedSess.revokeAndCancelAll()
            }

            // 7) Post-start pre-entry external scope cancellation (refreshJob.start()==true, queued before entering try):
            //    invokeOnCompletion must complete deferred and evict map entry without invoking urlRefresher or hanging!
            refresherCalls.set(0)
            val queuedRefresh = CompletableDeferred<Runnable>()
            val preEntrySess = MediaCacheSession(
                registration = reg1.copy(token = "tok-pre-entry-ref", trackId = "trk-pre-entry-ref"),
                cacheManager = cm,
                limiter = limiter,
                opener = UpstreamStreamOpener { _, _ -> error("opener should not run") },
                urlRefresher = { _, _ ->
                    refresherCalls.incrementAndGet()
                    freshUrl
                }
            )
            try {
                preEntrySess.refreshDispatcherForTest = object : kotlinx.coroutines.CoroutineDispatcher() {
                    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                        queuedRefresh.complete(block)
                    }
                }
                val preEntryCall = async(callerDispatcher) {
                    runCatching { preEntrySess.refreshRemoteUrlSingleFlight(staleUrl) }.exceptionOrNull()
                }
                val heldRefresh = withTimeout(5_000L) { queuedRefresh.await() }
                preEntrySess.cancelScopeChildrenForTest()
                // Simulate IO worker picking up the already-cancelled queued runnable before entering try
                heldRefresh.run()
                val preEntryErr = withTimeout(5_000L) { preEntryCall.await() }
                assertTrue("Post-start pre-entry cancel must fail with CancellationException, got $preEntryErr", preEntryErr is CancellationException)
                assertEquals("Post-start pre-entry cancel must never invoke urlRefresher", 0, refresherCalls.get())
                assertEquals(0, preEntrySess.inFlightRefreshCountForTest())
            } finally {
                preEntrySess.revokeAndCancelAll()
            }

            // 8) Post-start pre-entry non-cancellation dispatch failure (RejectedExecutionException):
            //    invokeOnCompletion must evict UUID entry from inFlightRefreshes (zero permanent leak!)
            refresherCalls.set(0)
            val rejectSess = MediaCacheSession(
                registration = reg1.copy(token = "tok-reject-ref", trackId = "trk-reject-ref"),
                cacheManager = cm,
                limiter = limiter,
                opener = UpstreamStreamOpener { _, _ -> error("opener should not run") },
                urlRefresher = { _, _ ->
                    refresherCalls.incrementAndGet()
                    freshUrl
                }
            )
            try {
                rejectSess.refreshDispatcherForTest = object : kotlinx.coroutines.CoroutineDispatcher() {
                    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                        throw java.util.concurrent.RejectedExecutionException("simulated refresh pool rejection")
                    }
                }
                val rejectErr = withTimeout(5_000L) {
                    runCatching {
                        withContext(callerDispatcher) { rejectSess.refreshRemoteUrlSingleFlight(staleUrl) }
                    }.exceptionOrNull()
                }
                assertTrue("Dispatch rejection must propagate failure without hanging, got $rejectErr", rejectErr != null)
                assertEquals(0, refresherCalls.get())
                assertEquals("Dispatch rejection must evict UUID entry from inFlightRefreshes", 0, rejectSess.inFlightRefreshCountForTest())
            } finally {
                rejectSess.revokeAndCancelAll()
            }

            // 9) Sole waiter cancelled in pre-start window (after shouldStart=true, before refreshJob.start()):
            //    immediate cancellation observer must cancel attached lazy refreshJob so urlRefresher NEVER runs!
            refresherCalls.set(0)
            val preStartSoleSess = MediaCacheSession(
                registration = reg1.copy(token = "tok-pre-start-sole-ref", trackId = "trk-pre-start-sole-ref"),
                cacheManager = cm,
                limiter = limiter,
                opener = UpstreamStreamOpener { _, _ -> error("opener should not run") },
                urlRefresher = { _, _ ->
                    refresherCalls.incrementAndGet()
                    freshUrl
                }
            )
            try {
                val soleJobRef = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Job?>(null)
                preStartSoleSess.onBeforeRefreshStartForTest = {
                    preStartSoleSess.onBeforeRefreshStartForTest = null
                    soleJobRef.get()?.cancel()
                }
                val soleJob = launch(callerDispatcher, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    preStartSoleSess.refreshRemoteUrlSingleFlight(staleUrl)
                }
                soleJobRef.set(soleJob)
                soleJob.start()
                withTimeout(5_000L) { soleJob.join() }
                assertTrue("Sole waiter cancelled before refreshJob.start() must finish cancelled", soleJob.isCancelled)
                assertEquals("Sole waiter cancelled before refreshJob.start() must NEVER invoke urlRefresher", 0, refresherCalls.get())
                assertEquals(0, preStartSoleSess.inFlightRefreshCountForTest())
            } finally {
                preStartSoleSess.revokeAndCancelAll()
            }

            // 9b) Launching waiter cancelled in pre-start window WHILE a coalesced sibling waiter has joined:
            //     launching waiter cancels cleanly, shared refreshJob still starts for sibling waiter (zero hang)!
            refresherCalls.set(0)
            val preStartSharedExec = Executors.newSingleThreadExecutor { r ->
                Thread(r, "cloudtune-pre-start-shared-ref").apply { isDaemon = true }
            }
            val preStartSharedDispatcher = preStartSharedExec.asCoroutineDispatcher()
            val preStartSharedSess = MediaCacheSession(
                registration = reg1.copy(token = "tok-pre-start-shared-ref", trackId = "trk-pre-start-shared-ref"),
                cacheManager = cm,
                limiter = limiter,
                opener = UpstreamStreamOpener { _, _ -> error("opener should not run") },
                urlRefresher = { _, _ ->
                    refresherCalls.incrementAndGet()
                    freshUrl
                }
            )
            try {
                val w1PausedBeforeStart = java.util.concurrent.CountDownLatch(1)
                val releaseW1BeforeStart = java.util.concurrent.CountDownLatch(1)
                preStartSharedSess.onBeforeRefreshStartForTest = {
                    preStartSharedSess.onBeforeRefreshStartForTest = null
                    w1PausedBeforeStart.countDown()
                    releaseW1BeforeStart.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                }
                val w1 = launch(preStartSharedDispatcher) {
                    preStartSharedSess.refreshRemoteUrlSingleFlight(staleUrl)
                }
                assertTrue(
                    "Launching waiter w1 must pause in pre-start window",
                    w1PausedBeforeStart.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                )
                val w2 = async(callerDispatcher) {
                    preStartSharedSess.refreshRemoteUrlSingleFlight(staleUrl)
                }
                // Wait for w2 to join entry.waiterIds and suspend on entry.deferred.await() on single-threaded callerDispatcher
                withTimeout(5_000L) { withContext(callerDispatcher) {} }
                w1.cancel()
                releaseW1BeforeStart.countDown()
                withTimeout(5_000L) { w1.join() }
                assertTrue("Launching waiter w1 must finish cancelled", w1.isCancelled)
                assertEquals(freshUrl, withTimeout(5_000L) { w2.await() })
                assertEquals("Coalesced sibling waiter must trigger exactly 1 urlRefresher call", 1, refresherCalls.get())
                assertEquals(0, preStartSharedSess.inFlightRefreshCountForTest())

                // 9c) markRevokedAndAbortInFlight() with TWO concurrent unstarted lazy refresh jobs:
                //     must NEVER throw ConcurrentModificationException, must not invoke urlRefresher,
                //     and must cancel deferred with descriptive "流缓存会话已取消" reason!
                refresherCalls.set(0)
                val multiRefreshExec = Executors.newFixedThreadPool(2) { r ->
                    Thread(r, "cloudtune-multi-lazy-ref").apply { isDaemon = true }
                }
                val multiRefreshDispatcher = multiRefreshExec.asCoroutineDispatcher()
                val staleUrl2 = "https://cdn.example.invalid/stale-2.m4a?expires=1000"
                val multiRefreshSess = MediaCacheSession(
                    registration = reg1.copy(token = "tok-multi-lazy-ref", trackId = "trk-multi-lazy-ref", remoteUrl = staleUrl),
                    cacheManager = cm,
                    limiter = limiter,
                    opener = UpstreamStreamOpener { _, _ -> error("opener should not run") },
                    urlRefresher = { _, _ ->
                        refresherCalls.incrementAndGet()
                        freshUrl
                    }
                )
                try {
                    val firstPaused = java.util.concurrent.CountDownLatch(1)
                    val bothPaused = java.util.concurrent.CountDownLatch(2)
                    val releaseBoth = java.util.concurrent.CountDownLatch(1)
                    multiRefreshSess.onBeforeRefreshStartForTest = {
                        firstPaused.countDown()
                        bothPaused.countDown()
                        releaseBoth.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    val refA = async(multiRefreshDispatcher) {
                        runCatching { multiRefreshSess.refreshRemoteUrlSingleFlight(staleUrl) }.exceptionOrNull()
                    }
                    assertTrue(
                        "First lazy refresh must reach pre-start hook",
                        firstPaused.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                    )
                    // Switch remoteUrl so second refresh creates a second distinct InFlightSessionUrlRefresh entry
                    multiRefreshSess.updateRegistration(
                        reg1.copy(token = "tok-multi-lazy-ref", trackId = "trk-multi-lazy-ref", remoteUrl = staleUrl2),
                        preserveRefreshedUrl = false
                    )
                    val refB = async(multiRefreshDispatcher) {
                        runCatching { multiRefreshSess.refreshRemoteUrlSingleFlight(staleUrl2) }.exceptionOrNull()
                    }
                    assertTrue(
                        "Both concurrent lazy refreshes must reach pre-start hook",
                        bothPaused.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                    )
                    assertEquals(2, multiRefreshSess.inFlightRefreshCountForTest())
                    try {
                        multiRefreshSess.markRevokedAndAbortInFlight()
                    } finally {
                        releaseBoth.countDown()
                    }
                    assertEquals(0, multiRefreshSess.inFlightRefreshCountForTest())
                    val refErrA = withTimeout(5_000L) { refA.await() }
                    val refErrB = withTimeout(5_000L) { refB.await() }
                    assertTrue("Refresh A must fail with CancellationException, got $refErrA", refErrA is CancellationException)
                    assertTrue("Refresh B must fail with CancellationException, got $refErrB", refErrB is CancellationException)
                    assertEquals("流缓存会话已取消", refErrA?.message)
                    assertEquals("流缓存会话已取消", refErrB?.message)
                    assertEquals(0, refresherCalls.get())
                } finally {
                    multiRefreshSess.revokeAndCancelAll()
                    multiRefreshDispatcher.close()
                    multiRefreshExec.shutdownNow()
                }

                // 9d) Calling callerJob.cancelChildren() while caller coroutine remains active MUST NOT spuriously
                //     detach/abort refreshRemoteUrlSingleFlight!
                refresherCalls.set(0)
                val cancelChildrenSess = MediaCacheSession(
                    registration = reg1.copy(token = "tok-cancel-children-ref", trackId = "trk-cancel-children-ref"),
                    cacheManager = cm,
                    limiter = limiter,
                    opener = UpstreamStreamOpener { _, _ -> error("opener should not run") },
                    urlRefresher = { _, _ ->
                        refresherCalls.incrementAndGet()
                        freshUrl
                    }
                )
                try {
                    val refreshedOk = withTimeout(5_000L) {
                        async(callerDispatcher) {
                            val selfJob = coroutineContext[kotlinx.coroutines.Job]!!
                            cancelChildrenSess.onBeforeRefreshStartForTest = {
                                cancelChildrenSess.onBeforeRefreshStartForTest = null
                                selfJob.cancelChildren()
                            }
                            cancelChildrenSess.refreshRemoteUrlSingleFlight(staleUrl)
                        }.await()
                    }
                    assertEquals(freshUrl, refreshedOk)
                    assertEquals(1, refresherCalls.get())
                    assertEquals(0, cancelChildrenSess.inFlightRefreshCountForTest())
                } finally {
                    cancelChildrenSess.revokeAndCancelAll()
                }

                // 9e) Launching waiter cancelled BEFORE entry.job is attached while coalesced sibling has joined:
                //     shared refreshJob must still attach and start for sibling waiter (zero hang)!
                refresherCalls.set(0)
                val preAttachSharedSess = MediaCacheSession(
                    registration = reg1.copy(token = "tok-pre-attach-shared-ref", trackId = "trk-pre-attach-shared-ref"),
                    cacheManager = cm,
                    limiter = limiter,
                    opener = UpstreamStreamOpener { _, _ -> error("opener should not run") },
                    urlRefresher = { _, _ ->
                        refresherCalls.incrementAndGet()
                        freshUrl
                    }
                )
                try {
                    val w1PausedBeforeAttach = java.util.concurrent.CountDownLatch(1)
                    val releaseW1BeforeAttach = java.util.concurrent.CountDownLatch(1)
                    preAttachSharedSess.onBeforeRefreshAttachJobForTest = {
                        preAttachSharedSess.onBeforeRefreshAttachJobForTest = null
                        w1PausedBeforeAttach.countDown()
                        releaseW1BeforeAttach.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    val attachW1 = launch(preStartSharedDispatcher) {
                        preAttachSharedSess.refreshRemoteUrlSingleFlight(staleUrl)
                    }
                    assertTrue(
                        "Launching refresh waiter must pause before attaching job",
                        w1PausedBeforeAttach.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                    )
                    val attachW2 = async(callerDispatcher) {
                        preAttachSharedSess.refreshRemoteUrlSingleFlight(staleUrl)
                    }
                    withTimeout(5_000L) { withContext(callerDispatcher) {} }
                    attachW1.cancel()
                    releaseW1BeforeAttach.countDown()
                    withTimeout(5_000L) { attachW1.join() }
                    assertTrue("Pre-attach cancelled launching refresh waiter must finish cancelled", attachW1.isCancelled)
                    assertEquals(freshUrl, withTimeout(5_000L) { attachW2.await() })
                    assertEquals(1, refresherCalls.get())
                    assertEquals(0, preAttachSharedSess.inFlightRefreshCountForTest())
                } finally {
                    preAttachSharedSess.revokeAndCancelAll()
                }
            } finally {
                preStartSharedSess.revokeAndCancelAll()
                preStartSharedDispatcher.close()
                preStartSharedExec.shutdownNow()
            }
        } finally {
            callerDispatcher.close()
            callerExecutor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }
}
