package com.gosu.cloudtune.core

import com.gosu.cloudtune.media.AudioMetadataHelper
import com.gosu.cloudtune.media.ExtractedAudioMetadata
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID
import kotlin.math.exp
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import org.json.JSONArray
import org.json.JSONObject

class MediaCacheSession(
    registration: StreamSourceRegistration,
    private val cacheManager: CacheManager,
    private val limiter: GlobalTransferLimiter,
    private val opener: UpstreamStreamOpener,
    private val urlRefresher: (suspend (String, String?) -> String)? = null,
    private val onEdgeUrlResolved: ((String, String) -> Unit)? = null,
    private val onStatusUpdate: ((String, String, TransferStatus?) -> Unit)? = null,
    private val onWriteThroughCompleted: ((String, String, File) -> Unit)? = null,
    private val onEarlyMetadata: ((String, String, ExtractedAudioMetadata) -> Unit)? = null
) : AutoCloseable {
    private class CoroutineWaiter(
        val id: UUID,
        val offset: Long,
        val cont: kotlinx.coroutines.CancellableContinuation<Unit>
    )

    val accountHash: String = registration.accountHash
    val trackId: String = registration.trackId
    val fileName: String = registration.fileName
    val cacheDestination: File = registration.cacheDestination
    val cacheLimitBytes: Long = registration.cacheLimitBytes

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Object()
    private val sidecarLock = Any()
    private val storageRwLock = java.util.concurrent.locks.ReentrantReadWriteLock()
    private val sessionDir: File
    private val payloadFile: File
    private val metadataFile: File

    private var remoteUrl: String = registration.remoteUrl
    private var cacheThreads: Int = registration.cacheThreads.coerceIn(1, AccountSettings.MAX_CACHE_THREADS)
    private var payloadRaf: RandomAccessFile? = null
    private var payloadChannel: FileChannel? = null
    private var promotedRaf: RandomAccessFile? = null
    private var promotedChannel: FileChannel? = null
    private var promotedFile: File? = null
    private var isPromoted: Boolean = false
    private var isPromoting: Boolean = false
    private var isRevoked: Boolean = false
    private var eofReachedForUnknownTotal: Boolean = false

    private var intervals = DisjointByteIntervals()
    private val residentBlockAccessSeq = LinkedHashMap<Long, Long>()
    private var blockAccessClock: Long = 0L
    private var totalSize: Long? = null
    private var supportsRange: Boolean? = null
    private var validator: AssetVersionValidator? = null
    private var isOversizedBlockPool: Boolean = shouldUseOversizedBlockPool(
        registration.fileName,
        registration.expectedSize.takeIf { it > 0L },
        registration.cacheLimitBytes
    )
    private var countsTowardQuota: Boolean = !isOversizedBlockPool

    private var mutationSeq: Long = 0L
    private var persistedSeq: Long = 0L
    private var dirtySidecarBytes: Long = 0L
    private var lastReservedQuotaBytes: Long = 0L

    private var activeReaderCount: Int = 0
    private var isPrefetching: Boolean = false
    private var playheadOffset: Long = 0L
    private val coroutineWaiters = HashMap<UUID, CoroutineWaiter>()
    private var lastWorkerError: Throwable? = null

    private val inFlightSlices = HashMap<ByteInterval, Job>()
    private val pendingWindowSlices = ArrayDeque<ByteInterval>()
    private val activeWindowWorkers = HashMap<Int, Job>()
    private var nextWindowWorkerId: Int = 0
    private var sequentialFallbackJob: Job? = null
    private var tailWarmupScheduled: Boolean = false
    private var inFlightRefresh: Pair<String, CompletableDeferred<String>>? = null

    private var windowBytesTransferred: Long = 0L
    private var lastSpeedSampleNs: Long = System.nanoTime()
    private var emaSpeedBps: Double = 0.0
    private var didPublishRunningStatus: Boolean = false

    private var nextEarlyMetadataThreshold: Long = EARLY_METADATA_INITIAL_BYTES
    private var earlyMetadataComplete: Boolean = !Cloud189Protocol.isAudioFile(registration.fileName) || onEarlyMetadata == null
    private var lastEmittedMeta: ExtractedAudioMetadata? = null
    private var lastEmittedHadArtwork: Boolean = false
    private var earlyMetadataJob: Job? = null
    private var pendingEarlyMetadataEval: Boolean = false

    init {
        sessionDir = cacheManager.markSessionActive(trackId, countsTowardQuota)
        sessionDir.mkdirs()
        payloadFile = File(sessionDir, "payload.part")
        metadataFile = File(sessionDir, "session.json")

        if (metadataFile.isFile) {
            runCatching {
                val obj = JSONObject(metadataFile.readText(Charsets.UTF_8))
                if (obj.optString("trackId") == trackId) {
                    val savedTotal = obj.optLong("totalSize", -1L).takeIf { it > 0L }
                    if (savedTotal != null) totalSize = savedTotal
                    if (obj.has("supportsRange") && !obj.isNull("supportsRange")) {
                        supportsRange = obj.optBoolean("supportsRange")
                    }
                    val etag = Cloud189Protocol.optNonBlank(obj, "etag")
                    val lastMod = Cloud189Protocol.optNonBlank(obj, "lastModified")
                    if (etag != null || lastMod != null) {
                        validator = AssetVersionValidator(etag, lastMod)
                    }
                    isOversizedBlockPool = shouldUseOversizedBlockPool(fileName, totalSize, cacheLimitBytes)
                    countsTowardQuota = !isOversizedBlockPool
                    val arr = obj.optJSONArray("intervals")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val s = item.optLong("start", -1L)
                            val e = item.optLong("endExclusive", -1L)
                            if (s >= 0L && e > s) {
                                intervals.insert(s, e)
                            }
                        }
                    }
                }
            }
        }

        if (isOversizedBlockPool) {
            rebuildOversizedBlockInventoryLocked()
        } else {
            val raf = RandomAccessFile(payloadFile, "rw")
            val ch = raf.channel
            payloadRaf = raf
            payloadChannel = ch
            val diskLen = runCatching { ch.size().coerceAtLeast(0L) }.getOrDefault(0L)
            if (diskLen <= 0L) {
                intervals.clamp(0L)
            } else {
                intervals.clamp(diskLen)
            }
            lastReservedQuotaBytes = intervals.totalCoveredBytes
        }
    }

    val knownTotalSize: Long? get() = synchronized(lock) { totalSize }
    val knownSupportsRange: Boolean? get() = synchronized(lock) { supportsRange }
    val isSessionRevoked: Boolean get() = synchronized(lock) { isRevoked }
    val residentOversizedBlockCount: Int get() = synchronized(lock) { residentBlockAccessSeq.size }
    fun currentCoveredIntervals(): DisjointByteIntervals = synchronized(lock) { intervals.copy() }

    val hasValidBackingOnDisk: Boolean
        get() {
            val revoked: Boolean
            val promoted: Boolean
            val promotedPath: File?
            val oversized: Boolean
            synchronized(lock) {
                revoked = isRevoked
                promoted = isPromoted
                promotedPath = promotedFile
                oversized = isOversizedBlockPool
            }
            if (revoked) return false
            if (promoted) return (promotedPath ?: cacheDestination).isFile
            if (oversized) return sessionDir.isDirectory
            return payloadFile.isFile
        }

    fun updateRegistration(registration: StreamSourceRegistration) = synchronized(lock) {
        remoteUrl = registration.remoteUrl
        cacheThreads = registration.cacheThreads.coerceIn(1, AccountSettings.MAX_CACHE_THREADS)
    }

    fun promoteToActivePlayback() {
        limiter.promoteOwner(ownerKey(), TransferPriority.ACTIVE_STREAM_WINDOW)
    }

    private fun ownerKey(): String = "session:$accountHash:$trackId"

    override fun close() {
        revokeAndCancelAll()
    }

    fun revokeAndCancelAll() {
        val waitersToFail: List<CoroutineWaiter>
        val jobsToCancel = ArrayList<Job>()
        val earlyJob: Job?
        val clearStatus: Boolean
        val allocatedSnapshot: Long

        synchronized(lock) {
            if (isRevoked) return
            isRevoked = true
            isPrefetching = false
            activeReaderCount = 0
            waitersToFail = coroutineWaiters.values.toList()
            coroutineWaiters.clear()
            jobsToCancel.addAll(inFlightSlices.values)
            inFlightSlices.clear()
            jobsToCancel.addAll(activeWindowWorkers.values)
            activeWindowWorkers.clear()
            pendingWindowSlices.clear()
            sequentialFallbackJob?.let { jobsToCancel.add(it) }
            sequentialFallbackJob = null
            earlyJob = earlyMetadataJob
            earlyMetadataJob = null
            clearStatus = didPublishRunningStatus
            didPublishRunningStatus = false
            allocatedSnapshot = if (isPromoted) 0L else intervals.totalCoveredBytes
            lock.notifyAll()
        }

        val cancelErr = CancellationException("流缓存会话已取消")
        for (w in waitersToFail) {
            w.cont.cancel(cancelErr)
        }
        for (j in jobsToCancel) {
            j.cancel()
        }
        earlyJob?.cancel()
        persistMetadataIfNeeded(force = true)
        closeChannels()
        cacheManager.markSessionInactive(trackId, allocatedSnapshot.takeIf { it > 0L })
        if (clearStatus) {
            onStatusUpdate?.invoke("stream:$trackId", accountHash, null)
        }
        scope.cancel()
    }

    private fun closeChannels() {
        val wl = storageRwLock.writeLock()
        wl.lock()
        try {
            val pCh: FileChannel?
            val pRaf: RandomAccessFile?
            val cCh: FileChannel?
            val cRaf: RandomAccessFile?
            synchronized(lock) {
                pCh = payloadChannel
                pRaf = payloadRaf
                cCh = promotedChannel
                cRaf = promotedRaf
                payloadChannel = null
                payloadRaf = null
                promotedChannel = null
                promotedRaf = null
            }
            runCatching { pCh?.close() }
            runCatching { pRaf?.close() }
            runCatching { cCh?.close() }
            runCatching { cRaf?.close() }
        } finally {
            wl.unlock()
        }
    }

    fun attachReader(initialOffset: Long) = synchronized(lock) {
        activeReaderCount += 1
        playheadOffset = initialOffset
        lastWorkerError = null
    }

    fun detachReader() {
        val idleWorkers: List<Job>
        var clearStatus = false
        var allocated: Long? = null
        synchronized(lock) {
            activeReaderCount = (activeReaderCount - 1).coerceAtLeast(0)
            if (activeReaderCount == 0 && !isPrefetching) {
                pendingWindowSlices.clear()
                idleWorkers = activeWindowWorkers.values.toList()
                activeWindowWorkers.clear()
                if (inFlightSlices.isEmpty() && sequentialFallbackJob == null && didPublishRunningStatus) {
                    didPublishRunningStatus = false
                    clearStatus = true
                }
                if (!isPromoted) {
                    allocated = intervals.totalCoveredBytes
                }
            } else {
                idleWorkers = emptyList()
            }
        }
        for (j in idleWorkers) {
            j.cancel()
        }
        persistMetadataIfNeeded(force = true)
        if (allocated != null) {
            cacheManager.markSessionInactive(trackId, allocated)
        }
        if (clearStatus) {
            onStatusUpdate?.invoke("stream:$trackId", accountHash, null)
        }
    }

    suspend fun startNextTrackPrefetch() {
        val skip = synchronized(lock) {
            if (isRevoked || isPromoted) return@synchronized true
            val t = totalSize
            if (t != null && t > 0L && intervals.isComplete(t)) return@synchronized true
            isPrefetching = true
            false
        }
        if (skip) return
        try {
            ensureMetadataProbed(TransferPriority.NEXT_TRACK_PREFETCH)
            scheduleSlidingWindowIfNeeded(0L, TransferPriority.NEXT_TRACK_PREFETCH)
            while (true) {
                val busy = synchronized(lock) {
                    !isRevoked && !isPromoted &&
                        (activeWindowWorkers.isNotEmpty() || inFlightSlices.isNotEmpty() || sequentialFallbackJob != null)
                }
                if (!busy) break
                delay(40L)
            }
        } catch (_: Throwable) {
            // Best-effort prefetch
        } finally {
            var clearStatus = false
            synchronized(lock) {
                isPrefetching = false
                if (activeReaderCount == 0) {
                    pendingWindowSlices.clear()
                    if (inFlightSlices.isEmpty() && activeWindowWorkers.isEmpty() && sequentialFallbackJob == null && didPublishRunningStatus) {
                        didPublishRunningStatus = false
                        clearStatus = true
                    }
                }
            }
            persistMetadataIfNeeded(force = true)
            if (clearStatus) {
                onStatusUpdate?.invoke("stream:$trackId", accountHash, null)
            }
        }
    }

    private fun rebuildOversizedBlockInventoryLocked() {
        val rebuilt = DisjointByteIntervals()
        residentBlockAccessSeq.clear()
        val files = sessionDir.listFiles()?.sortedBy { it.name }.orEmpty()
        for (f in files) {
            val name = f.name
            if (!f.isFile || !name.startsWith("block-") || !name.endsWith(".bin")) continue
            val idx = name.removePrefix("block-").removeSuffix(".bin").toLongOrNull()
            val len = f.length()
            if (idx == null || len <= 0L) {
                f.delete()
                continue
            }
            val blockStart = idx * OVERSIZED_BLOCK_BYTES
            val clampedLen = minOf(len, OVERSIZED_BLOCK_BYTES)
            blockAccessClock += 1L
            residentBlockAccessSeq[idx] = blockAccessClock
            for (span in intervals.intervals) {
                val s = maxOf(span.start, blockStart)
                val e = minOf(span.endExclusive, blockStart + clampedLen)
                if (e > s) {
                    rebuilt.insert(s, e)
                }
            }
        }
        intervals = rebuilt
    }

    private fun blockFile(index: Long): File =
        File(sessionDir, String.format("block-%06d.bin", index))

    private fun writeBytesToStorage(bytes: ByteArray, offsetInBuf: Int, length: Int, fileOffset: Long) {
        if (length <= 0) return
        val useBlockPool = synchronized(lock) { isOversizedBlockPool }
        if (useBlockPool) {
            writeBytesToOversizedPool(bytes, offsetInBuf, length, fileOffset)
        } else {
            val rl = storageRwLock.readLock()
            rl.lock()
            try {
                val ch = synchronized(lock) { payloadChannel }
                    ?: throw IOException("流缓存会话文件已关闭")
                val buf = ByteBuffer.wrap(bytes, offsetInBuf, length)
                var pos = fileOffset
                while (buf.hasRemaining()) {
                    val n = ch.write(buf, pos)
                    if (n <= 0) throw IOException("写入流缓存返回 $n 字节")
                    pos += n.toLong()
                }
            } finally {
                rl.unlock()
            }
        }

        val waitersToWake = ArrayList<CoroutineWaiter>()
        var shouldFlushMeta = false
        var reserveRequest: Pair<Long, Boolean>? = null
        var shouldPromoteSize: Long? = null
        var triggerEarlyMeta = false

        synchronized(lock) {
            val wasEmpty = intervals.isEmpty
            intervals.insertLength(fileOffset, length.toLong())
            mutationSeq += 1L
            dirtySidecarBytes += length.toLong()
            if (wasEmpty || dirtySidecarBytes >= 65_536L) {
                dirtySidecarBytes = 0L
                shouldFlushMeta = true
            }
            val covered = intervals.totalCoveredBytes
            if (countsTowardQuota && (covered >= lastReservedQuotaBytes + 524_288L || (totalSize != null && covered == totalSize))) {
                lastReservedQuotaBytes = covered
                reserveRequest = covered to countsTowardQuota
            }
            val knownTotal = totalSize
            if (!isOversizedBlockPool && !isPromoted && !isPromoting && knownTotal != null && knownTotal > 0L && intervals.isComplete(knownTotal)) {
                shouldPromoteSize = knownTotal
            }
            if (!earlyMetadataComplete) {
                val prefixAvail = intervals.contiguousAvailableFrom(0L)
                val cap = minOf(knownTotal ?: EARLY_METADATA_MAX_BYTES, EARLY_METADATA_MAX_BYTES)
                if (prefixAvail >= nextEarlyMetadataThreshold || (prefixAvail >= cap && prefixAvail > 0L)) {
                    triggerEarlyMeta = true
                }
            }
            val iter = coroutineWaiters.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (intervals.contiguousAvailableFrom(entry.value.offset) > 0L) {
                    waitersToWake.add(entry.value)
                    iter.remove()
                }
            }
            lock.notifyAll()
        }

        for (w in waitersToWake) {
            w.cont.resume(Unit)
        }
        if (shouldFlushMeta) {
            persistMetadataIfNeeded(force = false)
        }
        reserveRequest?.let { (covered, counts) ->
            cacheManager.reserveSessionBytes(trackId, covered, cacheLimitBytes, counts)
        }
        if (triggerEarlyMeta) {
            scheduleEarlyMetadataEvaluation()
        }
        shouldPromoteSize?.let { promoteSize ->
            promoteCompletedPayloadIfReady(promoteSize)
        }
    }

    private fun writeBytesToOversizedPool(bytes: ByteArray, offsetInBuf: Int, length: Int, fileOffset: Long) {
        var rem = length
        var bufOff = offsetInBuf
        var cursor = fileOffset
        while (rem > 0) {
            val blockIdx = cursor / OVERSIZED_BLOCK_BYTES
            val offsetInBlock = cursor % OVERSIZED_BLOCK_BYTES
            val take = minOf(rem.toLong(), OVERSIZED_BLOCK_BYTES - offsetInBlock).toInt()
            val bf = blockFile(blockIdx)
            RandomAccessFile(bf, "rw").use { raf ->
                val ch = raf.channel
                val bb = ByteBuffer.wrap(bytes, bufOff, take)
                var pos = offsetInBlock
                while (bb.hasRemaining()) {
                    val n = ch.write(bb, pos)
                    if (n <= 0) throw IOException("写入大视频分块返回 $n 字节")
                    pos += n.toLong()
                }
            }
            val evicted = ArrayList<Long>()
            synchronized(lock) {
                blockAccessClock += 1L
                residentBlockAccessSeq[blockIdx] = blockAccessClock
                if (residentBlockAccessSeq.size > OVERSIZED_MAX_RESIDENT_BLOCKS) {
                    val tailBlock = totalSize?.let { if (it > 0L) (it - 1L) / OVERSIZED_BLOCK_BYTES else 0L } ?: 0L
                    val currentBlock = playheadOffset / OVERSIZED_BLOCK_BYTES
                    val candidates = residentBlockAccessSeq.entries
                        .filter { (idx, _) -> idx != 0L && idx != tailBlock && idx != blockIdx && idx != currentBlock && idx != currentBlock + 1L }
                        .sortedWith { a, b ->
                            val aBehind = a.key < currentBlock
                            val bBehind = b.key < currentBlock
                            if (aBehind != bBehind) {
                                if (aBehind) -1 else 1
                            } else {
                                a.value.compareTo(b.value)
                            }
                        }
                    for ((victimIdx, _) in candidates) {
                        if (residentBlockAccessSeq.size <= OVERSIZED_MAX_RESIDENT_BLOCKS) break
                        residentBlockAccessSeq.remove(victimIdx)
                        evicted.add(victimIdx)
                    }
                }
                for (victim in evicted) {
                    val vStart = victim * OVERSIZED_BLOCK_BYTES
                    val vEnd = vStart + OVERSIZED_BLOCK_BYTES
                    val kept = DisjointByteIntervals()
                    for (span in intervals.intervals) {
                        if (span.endExclusive <= vStart || span.start >= vEnd) {
                            kept.insert(span.start, span.endExclusive)
                        } else {
                            if (span.start < vStart) kept.insert(span.start, vStart)
                            if (span.endExclusive > vEnd) kept.insert(vEnd, span.endExclusive)
                        }
                    }
                    intervals = kept
                }
            }
            for (victim in evicted) {
                blockFile(victim).delete()
            }
            cursor += take.toLong()
            bufOff += take
            rem -= take
        }
    }

    private var didAttemptInitialHeaderPass: Boolean = false

    private fun readBytesFromStorage(fileOffset: Long, dest: ByteArray, destOffset: Int, maxLength: Int): Int {
        if (maxLength <= 0) return 0
        val useBlockPool = synchronized(lock) { isOversizedBlockPool }
        if (useBlockPool) {
            val blockIdx = fileOffset / OVERSIZED_BLOCK_BYTES
            val offsetInBlock = fileOffset % OVERSIZED_BLOCK_BYTES
            val toRead = minOf(maxLength.toLong(), OVERSIZED_BLOCK_BYTES - offsetInBlock).toInt()
            val bf = blockFile(blockIdx)
            RandomAccessFile(bf, "r").use { raf ->
                val bb = ByteBuffer.wrap(dest, destOffset, toRead)
                var total = 0
                var pos = offsetInBlock
                while (bb.hasRemaining()) {
                    val n = raf.channel.read(bb, pos)
                    if (n <= 0) break
                    total += n
                    pos += n.toLong()
                }
                synchronized(lock) {
                    blockAccessClock += 1L
                    residentBlockAccessSeq[blockIdx] = blockAccessClock
                }
                return total
            }
        }

        val rl = storageRwLock.readLock()
        rl.lock()
        try {
            var activeCh: FileChannel?
            val promotedPath: File?
            synchronized(lock) {
                activeCh = promotedChannel ?: payloadChannel
                promotedPath = promotedFile
            }
            if (activeCh == null && promotedPath != null && promotedPath.isFile) {
                val reopened = runCatching { RandomAccessFile(promotedPath, "r") }.getOrNull()
                if (reopened != null) {
                    var closeReopened = false
                    synchronized(lock) {
                        if (promotedChannel == null && !isRevoked) {
                            promotedRaf = reopened
                            promotedChannel = reopened.channel
                            activeCh = reopened.channel
                        } else {
                            activeCh = promotedChannel
                            closeReopened = true
                        }
                    }
                    if (closeReopened) runCatching { reopened.close() }
                }
            }
            val ch = activeCh ?: throw IOException("流缓存文件通道不可用")
            val bb = ByteBuffer.wrap(dest, destOffset, maxLength)
            var total = 0
            var pos = fileOffset
            while (bb.hasRemaining()) {
                val n = ch.read(bb, pos)
                if (n <= 0) break
                total += n
                pos += n.toLong()
            }
            return total
        } finally {
            rl.unlock()
        }
    }

    private fun persistMetadataIfNeeded(force: Boolean) {
        synchronized(sidecarLock) {
            val seq: Long
            val jsonText: String
            synchronized(lock) {
                if (isPromoted) return
                if (!force && mutationSeq <= persistedSeq) return
                if (intervals.isEmpty && totalSize == null) return
                dirtySidecarBytes = 0L
                seq = mutationSeq
                val arr = JSONArray()
                for (span in intervals.intervals) {
                    arr.put(JSONObject().put("start", span.start).put("endExclusive", span.endExclusive))
                }
                val obj = JSONObject()
                    .put("schemaVersion", 1)
                    .put("trackId", trackId)
                    .put("fileName", fileName)
                    .put("lastAccessedMs", System.currentTimeMillis())
                    .put("countsTowardQuota", countsTowardQuota)
                    .put("isOversizedBlockPool", isOversizedBlockPool)
                    .put("intervals", arr)
                totalSize?.let { obj.put("totalSize", it) }
                supportsRange?.let { obj.put("supportsRange", it) }
                validator?.etag?.let { obj.put("etag", it) }
                validator?.lastModified?.let { obj.put("lastModified", it) }
                jsonText = obj.toString()
            }
            if (runCatching { AtomicFileIO.writeText(metadataFile, jsonText) }.isSuccess) {
                synchronized(lock) {
                    if (seq > persistedSeq) persistedSeq = seq
                }
            }
        }
    }

    private fun promoteCompletedPayloadIfReady(expectedSize: Long) {
        val shouldStart = synchronized(lock) {
            if (isRevoked || isPromoted || isPromoting || isOversizedBlockPool || !intervals.isComplete(expectedSize) || payloadChannel == null) {
                false
            } else {
                isPromoting = true
                true
            }
        }
        if (!shouldStart) return
        scope.launch {
            // Pre-flush data under readLock so concurrent readers are not blocked during fsync.
            val rl = storageRwLock.readLock()
            rl.lock()
            try {
                val ch = synchronized(lock) { if (isRevoked) null else payloadChannel }
                runCatching { ch?.force(false) }
            } finally {
                rl.unlock()
            }

            var didPromote = false
            val wl = storageRwLock.writeLock()
            wl.lock()
            try {
                val pCh: FileChannel?
                val pRaf: RandomAccessFile?
                val aborted = synchronized(lock) {
                    if (isRevoked || isPromoted || isOversizedBlockPool || payloadChannel == null) {
                        isPromoting = false
                        true
                    } else {
                        false
                    }
                }
                if (aborted) return@launch
                synchronized(lock) {
                    pCh = payloadChannel
                    pRaf = payloadRaf
                    payloadChannel = null
                    payloadRaf = null
                }
                try {
                    if (expectedSize > 0L) {
                        runCatching { pCh?.truncate(expectedSize) }
                    }
                    runCatching { pCh?.force(false) }
                    runCatching { pCh?.close() }
                    runCatching { pRaf?.close() }
                    cacheManager.promoteSessionPayloadToCache(
                        trackId = trackId,
                        stagedPayloadFile = payloadFile,
                        destinationFile = cacheDestination,
                        sizeBytes = expectedSize,
                        limitBytes = cacheLimitBytes
                    )
                    val reopened = runCatching { RandomAccessFile(cacheDestination, "r") }.getOrNull()
                    var closeExtra = false
                    synchronized(lock) {
                        promotedFile = cacheDestination
                        isPromoting = false
                        isPromoted = true
                        if (reopened != null && !isRevoked) {
                            promotedRaf = reopened
                            promotedChannel = reopened.channel
                        } else {
                            closeExtra = true
                        }
                        didPromote = !isRevoked
                        lock.notifyAll()
                    }
                    if (closeExtra) runCatching { reopened?.close() }
                } catch (_: Throwable) {
                    // Restore staging channel if payloadFile was not moved yet, or promotedFile if move succeeded.
                    val restoredPayload = if (payloadFile.isFile) runCatching { RandomAccessFile(payloadFile, "rw") }.getOrNull() else null
                    val restoredPromoted = if (restoredPayload == null && cacheDestination.isFile) {
                        runCatching { RandomAccessFile(cacheDestination, "r") }.getOrNull()
                    } else null
                    var closePayload = false
                    var closePromoted = false
                    synchronized(lock) {
                        isPromoting = false
                        if (!isRevoked && restoredPayload != null) {
                            payloadRaf = restoredPayload
                            payloadChannel = restoredPayload.channel
                        } else {
                            closePayload = true
                        }
                        if (!isRevoked && restoredPromoted != null) {
                            promotedFile = cacheDestination
                            promotedRaf = restoredPromoted
                            promotedChannel = restoredPromoted.channel
                            isPromoted = true
                        } else {
                            closePromoted = true
                        }
                        lock.notifyAll()
                    }
                    if (closePayload) runCatching { restoredPayload?.close() }
                    if (closePromoted) runCatching { restoredPromoted?.close() }
                }
            } finally {
                wl.unlock()
            }
            if (didPromote && !isSessionRevoked) {
                onWriteThroughCompleted?.invoke(accountHash, trackId, cacheDestination)
            }
        }
    }

    private fun scheduleEarlyMetadataEvaluation() {
        val shouldStart = synchronized(lock) {
            if (earlyMetadataComplete || isRevoked) return@synchronized false
            pendingEarlyMetadataEval = true
            earlyMetadataJob == null
        }
        if (!shouldStart) return
        val job = scope.launch {
            runEarlyMetadataLoop()
        }
        synchronized(lock) {
            earlyMetadataJob = job
        }
    }

    private fun runEarlyMetadataLoop() {
        while (true) {
            val prefixToRead: Int = synchronized(lock) {
                if (isRevoked || earlyMetadataComplete || !pendingEarlyMetadataEval) {
                    earlyMetadataJob = null
                    return@synchronized 0
                }
                val avail = intervals.contiguousAvailableFrom(0L)
                val cap = minOf(totalSize ?: EARLY_METADATA_MAX_BYTES, EARLY_METADATA_MAX_BYTES)
                val clamped = minOf(avail, EARLY_METADATA_MAX_BYTES)
                if (clamped < nextEarlyMetadataThreshold && (clamped < cap || clamped <= 0L)) {
                    pendingEarlyMetadataEval = false
                    earlyMetadataJob = null
                    return@synchronized 0
                }
                if (!didAttemptInitialHeaderPass && clamped > EARLY_METADATA_INITIAL_BYTES) {
                    didAttemptInitialHeaderPass = true
                    pendingEarlyMetadataEval = true
                    return@synchronized EARLY_METADATA_INITIAL_BYTES.toInt()
                }
                didAttemptInitialHeaderPass = true
                pendingEarlyMetadataEval = false
                clamped.toInt()
            }
            if (prefixToRead <= 0) return
            val prefixBuf = ByteArray(prefixToRead)
            val actualRead = runCatching { readBytesFromStorage(0L, prefixBuf, 0, prefixToRead) }.getOrDefault(0)
            if (actualRead <= 0) {
                synchronized(lock) { earlyMetadataJob = null }
                return
            }
            val slice = if (actualRead == prefixBuf.size) prefixBuf else prefixBuf.copyOf(actualRead)
            val parsed = AudioMetadataHelper.parsePrefixForStreaming(slice, fileName)
            val meta = parsed.metadata
            val richlyComplete = parsed.hasArtwork && meta.title.isNotBlank() && meta.qualityBadge != null

            val toEmit: ExtractedAudioMetadata? = synchronized(lock) {
                if (isRevoked) return@synchronized null
                val cap = minOf(totalSize ?: EARLY_METADATA_MAX_BYTES, EARLY_METADATA_MAX_BYTES)
                val hitCap = actualRead.toLong() >= cap
                var emit: ExtractedAudioMetadata? = null
                val prev = lastEmittedMeta
                if (prev == null) {
                    if (parsed.hasExtractedMetadata) {
                        lastEmittedMeta = meta
                        lastEmittedHadArtwork = parsed.hasArtwork
                        emit = meta
                    }
                } else {
                    val hasNew = (parsed.hasArtwork && !lastEmittedHadArtwork) ||
                        (meta.title.isNotBlank() && meta.title != prev.title) ||
                        (!meta.artist.isNullOrBlank() && meta.artist != prev.artist) ||
                        (meta.album.isNotBlank() && meta.album != prev.album) ||
                        (!meta.embeddedLyrics.isNullOrBlank() && meta.embeddedLyrics != prev.embeddedLyrics) ||
                        (!meta.qualityBadge.isNullOrBlank() && meta.qualityBadge != prev.qualityBadge) ||
                        (meta.durationSeconds != null && prev.durationSeconds == null)
                    if (hasNew) {
                        lastEmittedMeta = meta
                        lastEmittedHadArtwork = parsed.hasArtwork
                        emit = meta
                    }
                }
                if (richlyComplete || hitCap) {
                    earlyMetadataComplete = true
                } else {
                    nextEarlyMetadataThreshold = minOf(EARLY_METADATA_MAX_BYTES, actualRead.toLong() + EARLY_METADATA_STEP_BYTES)
                }
                emit
            }
            if (toEmit != null && !isSessionRevoked) {
                onEarlyMetadata?.invoke(accountHash, trackId, toEmit)
            }
        }
    }

    suspend fun flushPendingEarlyMetadata(forceFinal: Boolean) {
        if (!Cloud189Protocol.isAudioFile(fileName) || onEarlyMetadata == null) return
        if (forceFinal) {
            val shouldForce = synchronized(lock) {
                if (earlyMetadataComplete || isRevoked || intervals.contiguousAvailableFrom(0L) <= 0L) {
                    false
                } else {
                    nextEarlyMetadataThreshold = 1L
                    true
                }
            }
            if (shouldForce) {
                scheduleEarlyMetadataEvaluation()
            }
        }
        val job = synchronized(lock) { earlyMetadataJob }
        job?.join()
    }

    fun hasCachedSpan(start: Long, endExclusive: Long): Boolean = synchronized(lock) {
        if (isPromoted) true else intervals.contains(start, endExclusive)
    }

    fun readCachedImmediate(fileOffset: Long, dest: ByteArray, destOffset: Int, maxLength: Int): Int {
        val avail = synchronized(lock) {
            val t = totalSize
            if (isPromoted && t != null && fileOffset < t) {
                t - fileOffset
            } else {
                intervals.contiguousAvailableFrom(fileOffset)
            }
        }
        if (avail <= 0L) return 0
        val take = minOf(maxLength.toLong(), avail).toInt()
        return readBytesFromStorage(fileOffset, dest, destOffset, take)
    }

    fun applyUpstreamMetadata(
        newTotal: Long?,
        newSupportsRange: Boolean,
        incomingValidator: AssetVersionValidator?
    ) {
        var resetStorage = false
        var switchToOversized = false
        synchronized(lock) {
            val existingVal = validator
            if (existingVal != null && incomingValidator != null && !existingVal.matches(incomingValidator)) {
                resetStorage = true
            }
            val existingTotal = totalSize
            if (existingTotal != null && existingTotal > 0L &&
                newTotal != null && newTotal > 0L &&
                existingTotal != newTotal &&
                !intervals.isEmpty
            ) {
                resetStorage = true
            }
            if (newTotal != null && newTotal > 0L) {
                totalSize = newTotal
            }
            if (newSupportsRange) {
                supportsRange = true
            } else if (supportsRange == null) {
                supportsRange = false
            }
            if (incomingValidator != null) {
                validator = incomingValidator
            }
            val wantOversized = shouldUseOversizedBlockPool(fileName, totalSize, cacheLimitBytes)
            if (wantOversized && !isOversizedBlockPool) {
                isOversizedBlockPool = true
                countsTowardQuota = false
                switchToOversized = true
            }
            if (resetStorage) {
                intervals = DisjointByteIntervals()
                residentBlockAccessSeq.clear()
                eofReachedForUnknownTotal = false
                mutationSeq += 1L
            }
            lock.notifyAll()
        }
        if (switchToOversized) {
            val wl = storageRwLock.writeLock()
            wl.lock()
            try {
                val pCh: FileChannel?
                val pRaf: RandomAccessFile?
                synchronized(lock) {
                    pCh = payloadChannel
                    pRaf = payloadRaf
                    payloadChannel = null
                    payloadRaf = null
                }
                runCatching { pCh?.close() }
                runCatching { pRaf?.close() }
                payloadFile.delete()
            } finally {
                wl.unlock()
            }
            cacheManager.markSessionActive(trackId, countsTowardQuota = false)
        } else if (resetStorage) {
            val wl = storageRwLock.writeLock()
            wl.lock()
            try {
                val ch = synchronized(lock) { payloadChannel }
                runCatching { ch?.truncate(0L) }
            } finally {
                wl.unlock()
            }
        }
    }

    fun recordDirectStreamChunk(bytes: ByteArray, offsetInBuf: Int, length: Int, fileOffset: Long) {
        writeBytesToStorage(bytes, offsetInBuf, length, fileOffset)
        recordTransferredWindowBytes(length.toLong(), fileOffset + length.toLong())
    }

    private fun recordTransferredWindowBytes(count: Long, currentOffset: Long) {
        if (count <= 0L || onStatusUpdate == null) return
        val statusToEmit: TransferStatus? = synchronized(lock) {
            if (isRevoked) return@synchronized null
            windowBytesTransferred += count
            val nowNs = System.nanoTime()
            val elapsedNs = nowNs - lastSpeedSampleNs
            if (didPublishRunningStatus && elapsedNs < 200_000_000L) {
                return@synchronized null
            }
            val secs = (elapsedNs.coerceAtLeast(20_000_000L)).toDouble() / 1_000_000_000.0
            val instBps = windowBytesTransferred.toDouble() / secs
            emaSpeedBps = if (emaSpeedBps <= 0.0) {
                instBps
            } else {
                val alpha = 1.0 - exp(-secs / 2.0)
                alpha * instBps + (1.0 - alpha) * emaSpeedBps
            }
            didPublishRunningStatus = true
            windowBytesTransferred = 0L
            lastSpeedSampleNs = nowNs
            val covered = if (isOversizedBlockPool) {
                minOf(currentOffset, totalSize ?: currentOffset)
            } else {
                intervals.totalCoveredBytes
            }
            TransferStatus(
                id = "stream:$trackId",
                label = fileName,
                kind = "stream",
                state = "running",
                bytesPerSecond = emaSpeedBps.roundToLong().coerceAtLeast(0L),
                transferredBytes = totalSize?.let { minOf(covered, it) } ?: covered,
                totalBytes = totalSize
            )
        }
        if (statusToEmit != null) {
            onStatusUpdate.invoke("stream:$trackId", accountHash, statusToEmit)
        }
    }

    suspend fun ensureMetadataProbed(priority: TransferPriority = TransferPriority.URGENT_PLAYBACK) {
        val known = synchronized(lock) { totalSize != null && supportsRange != null }
        if (known) return

        var heldPermit: TransferPriority? = null
        try {
            val opened = openUpstreamWithRefresh(
                rangeHeader = "bytes=0-0",
                priority = priority,
                onPermitChanged = { heldPermit = it }
            )
            try {
                if (opened.statusCode == 206) {
                    val cr = RangeHeaderValidator.parseContentRange(opened.headers["content-range"])
                    if (cr == null || cr.start != 0L) {
                        throw CloudTuneException("上游 206 Content-Range 响应无效")
                    }
                    applyUpstreamMetadata(
                        newTotal = cr.totalLength ?: opened.totalSize,
                        newSupportsRange = true,
                        incomingValidator = opened.validator
                    )
                    val one = ByteArray(1)
                    val n = opened.bodyStream.read(one, 0, 1)
                    if (n == 1) {
                        runCatching { writeBytesToStorage(one, 0, 1, 0L) }
                    }
                } else if (opened.statusCode == 200) {
                    applyUpstreamMetadata(
                        newTotal = opened.totalSize,
                        newSupportsRange = opened.supportsRange,
                        incomingValidator = opened.validator
                    )
                } else {
                    throw CloudTuneException("媒体流探测失败 (HTTP ${opened.statusCode})")
                }
            } finally {
                runCatching { opened.bodyStream.close(); opened.onClose() }
            }
        } finally {
            heldPermit?.let { limiter.release(it) }
        }
    }

    fun ensureMetadataProbedBlocking() {
        val known = synchronized(lock) { totalSize != null && supportsRange != null }
        if (known) return
        val probeErr = arrayOfNulls<Throwable>(1)
        val done = java.util.concurrent.CountDownLatch(1)
        val probeJob = scope.launch {
            try {
                ensureMetadataProbed(TransferPriority.URGENT_PLAYBACK)
            } catch (t: Throwable) {
                probeErr[0] = t
            } finally {
                done.countDown()
            }
        }
        while (done.count > 0L) {
            if (Thread.currentThread().isInterrupted || isSessionRevoked) {
                probeJob.cancel()
                throw InterruptedIOException("媒体流已取消")
            }
            try {
                if (done.await(150L, java.util.concurrent.TimeUnit.MILLISECONDS)) break
            } catch (_: InterruptedException) {
                probeJob.cancel()
                Thread.currentThread().interrupt()
                throw InterruptedIOException("媒体流探测中断")
            }
        }
        probeErr[0]?.let { err ->
            throw IOException(err.message ?: "媒体流探测失败", err)
        }
    }

    suspend fun readThroughSession(
        offset: Long,
        dest: ByteArray,
        destOffset: Int,
        maxLength: Int,
        windowCapEnd: Long? = null
    ): Int {
        if (maxLength <= 0) return 0
        while (true) {
            var shouldReturnZero = false
            var immediateAvail = 0L
            var supports: Boolean? = null
            var fatalErr: Throwable? = null

            synchronized(lock) {
                if (isRevoked) throw CancellationException("流缓存已撤销")
                playheadOffset = offset
                val t = totalSize
                val curAvail = if (isPromoted && t != null && offset < t) {
                    t - offset
                } else {
                    intervals.contiguousAvailableFrom(offset)
                }
                if ((t != null && t > 0L && offset >= t) || (t == null && eofReachedForUnknownTotal && curAvail <= 0L)) {
                    shouldReturnZero = true
                    return@synchronized
                }
                immediateAvail = curAvail
                supports = supportsRange
                if (immediateAvail <= 0L &&
                    lastWorkerError != null &&
                    inFlightSlices.isEmpty() &&
                    activeWindowWorkers.isEmpty() &&
                    sequentialFallbackJob == null
                ) {
                    fatalErr = lastWorkerError
                    lastWorkerError = null
                }
            }
            if (shouldReturnZero) return -1
            if (immediateAvail > 0L) {
                val capRem = windowCapEnd?.let { (it - offset).coerceAtLeast(0L) } ?: Long.MAX_VALUE
                val toRead = minOf(maxLength.toLong(), minOf(immediateAvail, capRem)).toInt()
                if (toRead <= 0) return -1
                val actual = readBytesFromStorage(offset, dest, destOffset, toRead)
                if (actual > 0 && supports == true) {
                    scheduleSlidingWindowIfNeeded(offset + actual.toLong(), null)
                }
                return if (actual > 0) actual else -1
            }
            val errToThrow = fatalErr
            if (errToThrow != null) {
                throw IOException(errToThrow.message ?: "流缓存读取失败", errToThrow)
            }

            if (supports == false) {
                ensureSequentialFallbackRunning()
            } else {
                scheduleUrgentSliceIfNeeded(offset)
                scheduleSlidingWindowIfNeeded(offset, null)
            }

            val wid = UUID.randomUUID()
            suspendCancellableCoroutine<Unit> { cont ->
                synchronized(lock) {
                    if (isRevoked) {
                        cont.cancel(CancellationException("流缓存已撤销"))
                        return@suspendCancellableCoroutine
                    }
                    if (isPromoted || intervals.contiguousAvailableFrom(offset) > 0L) {
                        cont.resume(Unit)
                        return@suspendCancellableCoroutine
                    }
                    val t = totalSize
                    if ((t != null && t > 0L && offset >= t) || (t == null && eofReachedForUnknownTotal)) {
                        cont.resume(Unit)
                        return@suspendCancellableCoroutine
                    }
                    val err = lastWorkerError
                    if (err != null && inFlightSlices.isEmpty() && activeWindowWorkers.isEmpty() && sequentialFallbackJob == null) {
                        lastWorkerError = null
                        cont.resumeWithException(IOException(err.message ?: "流缓存分片异常", err))
                        return@suspendCancellableCoroutine
                    }
                    coroutineWaiters[wid] = CoroutineWaiter(wid, offset, cont)
                }
                cont.invokeOnCancellation {
                    synchronized(lock) { coroutineWaiters.remove(wid) }
                }
            }
        }
    }

    fun readThroughSessionBlocking(
        offset: Long,
        dest: ByteArray,
        destOffset: Int,
        maxLength: Int,
        windowCapEnd: Long? = null
    ): Int {
        if (maxLength <= 0) return 0
        while (true) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("播放器读取线程中断")
            }
            var eof = false
            var avail = 0L
            var supports: Boolean? = null
            var fatalErr: Throwable? = null

            synchronized(lock) {
                if (isRevoked) throw IOException("流缓存会话已取消")
                playheadOffset = offset
                val t = totalSize
                val curAvail = if (isPromoted && t != null && offset < t) {
                    t - offset
                } else {
                    intervals.contiguousAvailableFrom(offset)
                }
                if ((t != null && t > 0L && offset >= t) || (t == null && eofReachedForUnknownTotal && curAvail <= 0L)) {
                    eof = true
                    return@synchronized
                }
                avail = curAvail
                supports = supportsRange
                if (avail <= 0L &&
                    lastWorkerError != null &&
                    inFlightSlices.isEmpty() &&
                    activeWindowWorkers.isEmpty() &&
                    sequentialFallbackJob == null
                ) {
                    fatalErr = lastWorkerError
                    lastWorkerError = null
                }
            }
            if (eof) return -1
            if (avail > 0L) {
                val capRem = windowCapEnd?.let { (it - offset).coerceAtLeast(0L) } ?: Long.MAX_VALUE
                val toRead = minOf(maxLength.toLong(), minOf(avail, capRem)).toInt()
                if (toRead <= 0) return -1
                val n = readBytesFromStorage(offset, dest, destOffset, toRead)
                if (n > 0 && supports == true) {
                    scheduleSlidingWindowIfNeeded(offset + n.toLong(), null)
                }
                return if (n > 0) n else -1
            }
            val blockingErr = fatalErr
            if (blockingErr != null) {
                throw IOException(blockingErr.message ?: "流缓存读取异常", blockingErr)
            }
            if (supports == false) {
                ensureSequentialFallbackRunning()
            } else {
                scheduleUrgentSliceIfNeeded(offset)
                scheduleSlidingWindowIfNeeded(offset, null)
            }
            synchronized(lock) {
                val curTotal = totalSize
                val reachedKnownEnd = (curTotal != null && curTotal > 0L && offset >= curTotal) ||
                    (curTotal == null && eofReachedForUnknownTotal)
                if (!isRevoked &&
                    !isPromoted &&
                    !reachedKnownEnd &&
                    intervals.contiguousAvailableFrom(offset) <= 0L &&
                    !(lastWorkerError != null && inFlightSlices.isEmpty() && activeWindowWorkers.isEmpty() && sequentialFallbackJob == null)
                ) {
                    try {
                        lock.wait(200L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("播放器读取中断")
                    }
                }
            }
        }
    }

    private fun scheduleUrgentSliceIfNeeded(offset: Long) {
        var sliceToSpawn: ByteInterval? = null
        synchronized(lock) {
            if (isRevoked || isPromoted || supportsRange == false) return
            if (intervals.contiguousAvailableFrom(offset) > 0L) return
            val total = totalSize ?: Long.MAX_VALUE
            if (offset >= total) return
            val rawEnd = if (Long.MAX_VALUE - offset < URGENT_SLICE_BYTES) total else minOf(total, offset + URGENT_SLICE_BYTES)
            val firstMissing = intervals.missingRanges(offset, rawEnd).firstOrNull() ?: return
            val covered = inFlightSlices.keys.any { it.start <= firstMissing.start && it.endExclusive > firstMissing.start }
            if (covered) return
            pendingWindowSlices.removeAll { it.start >= firstMissing.start && it.endExclusive <= firstMissing.endExclusive }
            sliceToSpawn = firstMissing
            inFlightSlices[firstMissing] = Job()
        }
        val slice = sliceToSpawn ?: return
        val job = scope.launch {
            runRangeSlice(slice, TransferPriority.URGENT_PLAYBACK, removeOnExit = true)
        }
        synchronized(lock) {
            if (isRevoked) {
                inFlightSlices.remove(slice)
                job.cancel()
            } else {
                inFlightSlices[slice] = job
            }
        }
    }

    private fun scheduleSlidingWindowIfNeeded(cursor: Long, priorityOverride: TransferPriority?) {
        val workersToStart = ArrayList<Pair<Int, TransferPriority>>()
        var tailUrgentSlice: ByteInterval? = null

        synchronized(lock) {
            if (isRevoked || isPromoted || supportsRange != true) return
            val total = totalSize ?: return
            if (total < MULTI_CONNECTION_THRESHOLD_BYTES) return
            if (activeReaderCount <= 0 && !isPrefetching) return

            if (!tailWarmupScheduled && isSeekTableTailContainer(fileName) && total >= 2L * WINDOW_SLICE_BYTES) {
                tailWarmupScheduled = true
                val tailStart = (total - SEEK_TAIL_WARMUP_BYTES).coerceAtLeast(0L)
                if (!intervals.contains(tailStart, total)) {
                    val lastSpan = intervals.missingRanges(tailStart, total).lastOrNull()
                    if (lastSpan != null && inFlightSlices.keys.none { it.start <= lastSpan.start && it.endExclusive >= lastSpan.endExclusive }) {
                        tailUrgentSlice = lastSpan
                        inFlightSlices[lastSpan] = Job()
                    }
                }
            }

            val baseWindow = if (Cloud189Protocol.isVideoFile(fileName)) VIDEO_WINDOW_BYTES else AUDIO_WINDOW_BYTES
            var windowEnd = minOf(total, cursor + baseWindow)
            if (!isOversizedBlockPool && total > windowEnd && (total - windowEnd) <= TAIL_EXTEND_THRESHOLD_BYTES) {
                windowEnd = total
            }
            if (windowEnd <= cursor) return

            val effectiveCovered = intervals.copy()
            for (inflight in inFlightSlices.keys) {
                effectiveCovered.insert(inflight.start, inflight.endExclusive)
            }
            val missing = effectiveCovered.missingRanges(cursor, windowEnd)
            val desired = ArrayList<ByteInterval>()
            for (span in missing) {
                var pos = span.start
                while (pos < span.endExclusive) {
                    val gridEnd = ((pos / WINDOW_SLICE_BYTES) + 1L) * WINDOW_SLICE_BYTES
                    val nextEnd = minOf(span.endExclusive, maxOf(pos + 1L, gridEnd))
                    val cand = ByteInterval(pos, nextEnd)
                    if (inFlightSlices.keys.none { it.start <= cand.start && it.endExclusive >= cand.endExclusive }) {
                        desired.add(cand)
                    }
                    pos = nextEnd
                }
            }
            pendingWindowSlices.clear()
            pendingWindowSlices.addAll(desired)

            val nonWindowInFlight = (inFlightSlices.size - activeWindowWorkers.size).coerceAtLeast(0)
            val maxWorkers = (cacheThreads.coerceIn(1, AccountSettings.MAX_CACHE_THREADS) - nonWindowInFlight).coerceAtLeast(0)
            val effectivePrio = priorityOverride ?: if (activeReaderCount > 0) {
                TransferPriority.ACTIVE_STREAM_WINDOW
            } else {
                TransferPriority.NEXT_TRACK_PREFETCH
            }
            while (activeWindowWorkers.size < maxWorkers && pendingWindowSlices.isNotEmpty()) {
                nextWindowWorkerId += 1
                val wid = nextWindowWorkerId
                activeWindowWorkers[wid] = Job()
                workersToStart.add(wid to effectivePrio)
            }
        }

        tailUrgentSlice?.let { tailSlice ->
            val tailJob = scope.launch {
                runRangeSlice(tailSlice, TransferPriority.URGENT_PLAYBACK, removeOnExit = true)
            }
            synchronized(lock) {
                if (isRevoked) {
                    inFlightSlices.remove(tailSlice)
                    tailJob.cancel()
                } else {
                    inFlightSlices[tailSlice] = tailJob
                }
            }
        }

        for ((wid, prio) in workersToStart) {
            val wJob = scope.launch {
                runWindowWorkerLoop(wid, prio)
            }
            synchronized(lock) {
                if (isRevoked) {
                    activeWindowWorkers.remove(wid)
                    wJob.cancel()
                } else {
                    activeWindowWorkers[wid] = wJob
                }
            }
        }
    }

    private suspend fun runWindowWorkerLoop(workerId: Int, defaultPriority: TransferPriority) {
        try {
            while (true) {
                val claimed: Pair<ByteInterval, TransferPriority>? = synchronized(lock) {
                    if (isRevoked || isPromoted || supportsRange != true) return@synchronized null
                    if (activeReaderCount <= 0 && !isPrefetching) {
                        pendingWindowSlices.clear()
                        return@synchronized null
                    }
                    while (pendingWindowSlices.isNotEmpty()) {
                        val next = pendingWindowSlices.removeFirst()
                        if (intervals.contains(next.start, next.endExclusive)) continue
                        val prio = if (activeReaderCount > 0) TransferPriority.ACTIVE_STREAM_WINDOW else defaultPriority
                        activeWindowWorkers[workerId]?.let { inFlightSlices[next] = it }
                        return@synchronized next to prio
                    }
                    null
                }
                val (slice, prio) = claimed ?: break
                runRangeSlice(slice, prio, removeOnExit = true)
                val head = synchronized(lock) { if (activeReaderCount > 0) playheadOffset else -1L }
                if (head >= 0L) {
                    scheduleSlidingWindowIfNeeded(head, null)
                }
            }
        } finally {
            var clearStatus = false
            synchronized(lock) {
                activeWindowWorkers.remove(workerId)
                if (activeReaderCount <= 0 && !isPrefetching && activeWindowWorkers.isEmpty() && inFlightSlices.isEmpty() && sequentialFallbackJob == null && didPublishRunningStatus) {
                    didPublishRunningStatus = false
                    clearStatus = true
                }
                lock.notifyAll()
            }
            if (clearStatus) {
                onStatusUpdate?.invoke("stream:$trackId", accountHash, null)
            }
        }
    }

    private suspend fun runRangeSlice(
        slice: ByteInterval,
        priority: TransferPriority,
        removeOnExit: Boolean
    ) {
        val buf = ByteArray(65_536)
        try {
            var cursor = slice.start
            val targetEndExclusive = slice.endExclusive
            var attempt = 0

            while (cursor < targetEndExclusive) {
                val skipAvail: Long? = synchronized(lock) {
                    if (isRevoked || isPromoted) null else intervals.contiguousAvailableFrom(cursor)
                }
                if (skipAvail == null) return
                if (skipAvail > 0L) {
                    cursor = minOf(targetEndExclusive, cursor + skipAvail)
                    if (cursor >= targetEndExclusive) return
                }

                val knownTotal = synchronized(lock) { totalSize }
                val endInclusive = if (knownTotal != null && knownTotal > 0L) {
                    minOf(targetEndExclusive, knownTotal) - 1L
                } else {
                    targetEndExclusive - 1L
                }
                if (cursor > endInclusive) return
                val rangeSpec = ParsedByteRange(cursor, endInclusive).headerValue

                try {
                    var heldPermit: TransferPriority? = null
                    try {
                        val opened = openUpstreamWithRefresh(
                            rangeHeader = rangeSpec,
                            priority = priority,
                            onPermitChanged = { heldPermit = it }
                        )
                        try {
                            if (opened.statusCode == 200 && cursor == 0L) {
                                applyUpstreamMetadata(
                                    newTotal = opened.totalSize,
                                    newSupportsRange = false,
                                    incomingValidator = opened.validator
                                )
                                var seqOff = 0L
                                while (!isSessionRevoked) {
                                    val n = opened.bodyStream.read(buf)
                                    if (n < 0) break
                                    if (n == 0) continue
                                    recordDirectStreamChunk(buf, 0, n, seqOff)
                                    seqOff += n.toLong()
                                }
                                if (!isSessionRevoked) {
                                    finalizeUnknownLengthStreamAtEof(seqOff)
                                }
                                return
                            }

                            RangeHeaderValidator.validateResumeResponse(
                                expectedStartOffset = cursor,
                                statusCode = opened.statusCode,
                                contentRangeHeader = opened.headers["content-range"]
                            )
                            val cr = RangeHeaderValidator.parseContentRange(opened.headers["content-range"])
                            applyUpstreamMetadata(
                                newTotal = cr?.totalLength ?: opened.totalSize,
                                newSupportsRange = true,
                                incomingValidator = opened.validator
                            )
                            val clampedStopExclusive = if (cr != null) {
                                minOf(targetEndExclusive, cr.end + 1L)
                            } else {
                                targetEndExclusive
                            }

                            var readThisOpen = 0L
                            while (!isSessionRevoked && cursor < clampedStopExclusive) {
                                val maxTake = minOf(buf.size.toLong(), clampedStopExclusive - cursor).toInt()
                                val n = opened.bodyStream.read(buf, 0, maxTake)
                                if (n < 0) break
                                if (n == 0) continue
                                recordDirectStreamChunk(buf, 0, n, cursor)
                                cursor += n.toLong()
                                readThisOpen += n.toLong()
                                attempt = 0
                            }
                            if (cursor >= targetEndExclusive) return
                            if (readThisOpen == 0L) {
                                throw IOException("流式分片提前 EOF")
                            }
                        } finally {
                            runCatching { opened.bodyStream.close(); opened.onClose() }
                        }
                    } finally {
                        heldPermit?.let { limiter.release(it) }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    attempt += 1
                    if (attempt > 4) {
                        synchronized(lock) {
                            lastWorkerError = err
                            lock.notifyAll()
                        }
                        return
                    }
                    delay(50L * attempt)
                }
            }
        } finally {
            if (removeOnExit) {
                var waitersToFail: List<CoroutineWaiter> = emptyList()
                var failErr: Throwable? = null
                var clearStatus = false
                var headForWindowRefill = -1L
                synchronized(lock) {
                    inFlightSlices.remove(slice)
                    if (priority == TransferPriority.URGENT_PLAYBACK &&
                        !isRevoked && !isPromoted && supportsRange == true && activeReaderCount > 0
                    ) {
                        headForWindowRefill = playheadOffset
                    }
                    if (inFlightSlices.isEmpty() && activeWindowWorkers.isEmpty() && sequentialFallbackJob == null) {
                        if (lastWorkerError != null) {
                            failErr = lastWorkerError
                            waitersToFail = coroutineWaiters.values.toList()
                            coroutineWaiters.clear()
                        }
                        if (activeReaderCount <= 0 && !isPrefetching && didPublishRunningStatus) {
                            didPublishRunningStatus = false
                            clearStatus = true
                        }
                    }
                    lock.notifyAll()
                }
                val errObj = failErr
                if (errObj != null) {
                    val ioErr = IOException(errObj.message ?: "流缓存异常", errObj)
                    for (w in waitersToFail) {
                        w.cont.resumeWithException(ioErr)
                    }
                }
                if (headForWindowRefill >= 0L) {
                    scheduleSlidingWindowIfNeeded(headForWindowRefill, null)
                }
                if (clearStatus) {
                    onStatusUpdate?.invoke("stream:$trackId", accountHash, null)
                }
            }
        }
    }

    private fun finalizeUnknownLengthStreamAtEof(finalBytes: Long) {
        val waitersToWake = ArrayList<CoroutineWaiter>()
        var promoteSize: Long? = null
        synchronized(lock) {
            if (isRevoked) return
            if (totalSize == null) {
                if (finalBytes > 0L) {
                    totalSize = finalBytes
                    if (!isOversizedBlockPool && !isPromoted && !isPromoting && intervals.isComplete(finalBytes)) {
                        promoteSize = finalBytes
                    }
                } else {
                    eofReachedForUnknownTotal = true
                }
            } else {
                val knownTotal = totalSize
                if (!isOversizedBlockPool && !isPromoted && !isPromoting && knownTotal != null && knownTotal > 0L && intervals.isComplete(knownTotal)) {
                    promoteSize = knownTotal
                }
            }
            val effectiveTotal = totalSize
            val iter = coroutineWaiters.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val wOff = entry.value.offset
                if (eofReachedForUnknownTotal ||
                    (effectiveTotal != null && wOff >= effectiveTotal) ||
                    intervals.contiguousAvailableFrom(wOff) > 0L
                ) {
                    waitersToWake.add(entry.value)
                    iter.remove()
                }
            }
            lock.notifyAll()
        }
        for (w in waitersToWake) {
            w.cont.resume(Unit)
        }
        promoteSize?.let { promoteCompletedPayloadIfReady(it) }
    }

    private fun ensureSequentialFallbackRunning() {
        val shouldStart = synchronized(lock) {
            if (isRevoked || isPromoted || sequentialFallbackJob != null) return@synchronized false
            sequentialFallbackJob = Job()
            true
        }
        if (!shouldStart) return
        val job = scope.launch {
            runSequentialFallback()
        }
        synchronized(lock) {
            if (isRevoked) {
                sequentialFallbackJob = null
                job.cancel()
            } else {
                sequentialFallbackJob = job
            }
        }
    }

    private suspend fun runSequentialFallback() {
        var heldPermit: TransferPriority? = null
        val buf = ByteArray(65_536)
        try {
            val opened = openUpstreamWithRefresh(
                rangeHeader = null,
                priority = TransferPriority.URGENT_PLAYBACK,
                onPermitChanged = { heldPermit = it }
            )
            try {
                if (opened.statusCode !in 200..299) {
                    throw IOException("顺序回退流失败 (HTTP ${opened.statusCode})")
                }
                applyUpstreamMetadata(
                    newTotal = opened.totalSize,
                    newSupportsRange = opened.supportsRange,
                    incomingValidator = opened.validator
                )
                var seqCursor = 0L
                while (!isSessionRevoked) {
                    val n = opened.bodyStream.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    recordDirectStreamChunk(buf, 0, n, seqCursor)
                    seqCursor += n.toLong()
                }
                if (!isSessionRevoked) {
                    finalizeUnknownLengthStreamAtEof(seqCursor)
                }
            } finally {
                runCatching { opened.bodyStream.close(); opened.onClose() }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            synchronized(lock) {
                lastWorkerError = t
                lock.notifyAll()
            }
        } finally {
            heldPermit?.let { limiter.release(it) }
            var waitersToFail: List<CoroutineWaiter> = emptyList()
            var failErr: Throwable? = null
            synchronized(lock) {
                sequentialFallbackJob = null
                if (lastWorkerError != null) {
                    failErr = lastWorkerError
                    waitersToFail = coroutineWaiters.values.toList()
                    coroutineWaiters.clear()
                }
                lock.notifyAll()
            }
            val errObj = failErr
            if (errObj != null) {
                val ioErr = IOException(errObj.message ?: "顺序流失败", errObj)
                for (w in waitersToFail) {
                    w.cont.resumeWithException(ioErr)
                }
            }
        }
    }

    suspend fun openUpstreamWithRefresh(
        rangeHeader: String?,
        priority: TransferPriority,
        onPermitChanged: (TransferPriority?) -> Unit
    ): OpenedUpstreamStream {
        var currentUrl = synchronized(lock) { remoteUrl }
        val g1 = limiter.acquire(priority = priority, ownerKey = ownerKey())
        onPermitChanged(g1)
        val initial = opener.open(currentUrl, rangeHeader)

        if (initial.statusCode in listOf(403, 404, 410) && urlRefresher != null) {
            val failedUrl = currentUrl
            runCatching { initial.bodyStream.close(); initial.onClose() }
            // Release permit BEFORE awaiting single-flight URL refresh to prevent multi-slice deadlock!
            limiter.release(g1)
            onPermitChanged(null)
            val refreshed = refreshRemoteUrlSingleFlight(failedUrl)
            currentUrl = refreshed
            val g2 = limiter.acquire(priority = priority, ownerKey = ownerKey())
            onPermitChanged(g2)
            val reopened = opener.open(refreshed, rangeHeader)
            val finalUrl = reopened.finalUrl
            if (reopened.statusCode in 200..299 && !finalUrl.isNullOrEmpty() && finalUrl != currentUrl) {
                synchronized(lock) { remoteUrl = finalUrl }
                onEdgeUrlResolved?.invoke(trackId, finalUrl)
            }
            return reopened
        }

        val finalUrl = initial.finalUrl
        if (initial.statusCode in 200..299 && !finalUrl.isNullOrEmpty() && finalUrl != currentUrl) {
            synchronized(lock) { remoteUrl = finalUrl }
            onEdgeUrlResolved?.invoke(trackId, finalUrl)
        }
        return initial
    }

    private suspend fun refreshRemoteUrlSingleFlight(failedUrl: String): String {
        val refresher = urlRefresher ?: return failedUrl
        var existing: CompletableDeferred<String>? = null
        var owned: CompletableDeferred<String>? = null
        synchronized(lock) {
            if (remoteUrl != failedUrl) {
                return remoteUrl
            }
            val active = inFlightRefresh
            if (active != null && active.first == failedUrl) {
                existing = active.second
            } else {
                val created = CompletableDeferred<String>()
                inFlightRefresh = failedUrl to created
                owned = created
            }
        }
        val existingDeferred = existing
        if (existingDeferred != null) {
            return existingDeferred.await()
        }
        val deferred = owned ?: return failedUrl
        try {
            val fresh = refresher.invoke(trackId, failedUrl)
            synchronized(lock) {
                if (inFlightRefresh?.second === deferred) {
                    inFlightRefresh = null
                }
                remoteUrl = fresh
            }
            deferred.complete(fresh)
            return fresh
        } catch (t: Throwable) {
            synchronized(lock) {
                if (inFlightRefresh?.second === deferred) {
                    inFlightRefresh = null
                }
            }
            deferred.completeExceptionally(t)
            throw t
        }
    }

    companion object {
        const val MULTI_CONNECTION_THRESHOLD_BYTES = 1_048_576L
        const val URGENT_SLICE_BYTES = 524_288L
        const val WINDOW_SLICE_BYTES = 1_048_576L
        const val AUDIO_WINDOW_BYTES = 16L * 1024L * 1024L
        const val VIDEO_WINDOW_BYTES = 32L * 1024L * 1024L
        const val TAIL_EXTEND_THRESHOLD_BYTES = 8L * 1024L * 1024L
        const val SEEK_TAIL_WARMUP_BYTES = 262_144L
        const val OVERSIZED_BLOCK_BYTES = 4L * 1024L * 1024L
        const val OVERSIZED_MAX_RESIDENT_BLOCKS = 8
        private const val EARLY_METADATA_INITIAL_BYTES = 65_536L
        private const val EARLY_METADATA_STEP_BYTES = 131_072L
        private const val EARLY_METADATA_MAX_BYTES = 1_572_864L

        fun shouldUseOversizedBlockPool(
            fileName: String,
            totalSize: Long?,
            cacheLimitBytes: Long
        ): Boolean =
            Cloud189Protocol.isVideoFile(fileName) &&
                cacheLimitBytes > 0L &&
                totalSize != null &&
                totalSize > (cacheLimitBytes / 2L)

        fun isSeekTableTailContainer(fileName: String): Boolean {
            val ext = fileName.substringAfterLast('.', "").lowercase(java.util.Locale.US)
            return ext in setOf("mp4", "m4a", "m4v", "mov", "alac", "mkv", "webm")
        }
    }
}
