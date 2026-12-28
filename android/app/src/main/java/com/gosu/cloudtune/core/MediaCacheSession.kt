package com.gosu.cloudtune.core

import com.gosu.cloudtune.media.AudioMetadataHelper
import com.gosu.cloudtune.media.ExtractedAudioMetadata
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.math.exp
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.yield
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
    private val onEarlyMetadata: ((String, String, ExtractedAudioMetadata) -> Unit)? = null,
    private val oversizedIdleGraceMs: Long = DEFAULT_OVERSIZED_IDLE_GRACE_MS,
    private val sequentialIdleGraceMs: Long = DEFAULT_SEQUENTIAL_IDLE_GRACE_MS
) : AutoCloseable {
    private class CoroutineWaiter(
        val id: UUID,
        val offset: Long,
        val cont: kotlinx.coroutines.CancellableContinuation<Unit>
    )

    private class StaleStorageEpochException : IOException("存储世代已过期")

    /** What [pendingWindowSlices] was built for: a plan stays valid until the playhead enters another slice or the target moves. */
    private data class WindowPlan(val cursorSlice: Long, val end: Long)

    private data class ScopedWorkerError(
        val error: Throwable,
        val range: ByteInterval?,
        val epoch: Long
    )

    internal class RevokeFinalizationHandle(
        val seqSnapshot: Long,
        val wasOversized: Boolean,
        val allocatedSnapshot: Long
    )

    private class UrlRefresh(val failedUrl: String, val result: Deferred<String>)

    val sessionId: UUID = UUID.randomUUID()
    val accountHash: String = registration.accountHash
    val trackId: String = registration.trackId
    val fileName: String = registration.fileName
    val cacheDestination: File = registration.cacheDestination
    val cacheLimitBytes: Long = registration.cacheLimitBytes

    private val scopeExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, err ->
        if (err !is CancellationException) {
            logIoWarning("MediaCacheSession.scope", err)
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeExceptionHandler)
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    private val sidecarLock = Any()
    private val blockPoolFileLock = Any()
    private val storageRwLock = java.util.concurrent.locks.ReentrantReadWriteLock()
    private val sessionDir: File
    private val payloadFile: File
    private val metadataFile: File

    private var remoteUrl: String = registration.remoteUrl
    private var lastFailedUpstreamUrlValue: String? = null
    private var registeredExpectedSize: Long = registration.expectedSize
    private var cacheThreads: Int = registration.cacheThreads.coerceIn(1, AccountSettings.MAX_CACHE_THREADS)
    private var payloadRaf: RandomAccessFile? = null
    private var payloadChannel: FileChannel? = null
    /** Set while the complete payload moves into the cache, and kept once it has. */
    private var promotion: Deferred<File>? = null
    private var isPromoted: Boolean = false
    private var isRevoked: Boolean = false
    @Volatile private var isRevokedVolatile: Boolean = false
    private var eofReachedForUnknownTotal: Boolean = false

    private var storageEpoch: Long = 0L
    private var activityTransitionSeq: Long = 0L
    private var intervals = DisjointByteIntervals()
    private val residentBlockAccessSeq = LinkedHashMap<Long, Long>()
    private val oversizedBlockChannels = LinkedHashMap<Long, Pair<RandomAccessFile, FileChannel>>(16, 0.75f, true)
    private var sessionDirEnsured: Boolean = false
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
    private var oversizedIdlePurgeJob: Job? = null
    private var sequentialIdleGraceJob: Job? = null
    private var sequentialGraceResumeSignal: CompletableDeferred<Unit>? = null

    private data class QuotaReserveSnapshot(
        val coveredBytes: Long,
        val countsTowardQuota: Boolean,
        val transitionSeq: Long,
        val quotaSeq: Long
    )

    private var mutationSeq: Long = 0L
    private var persistedSeq: Long = 0L
    private var dirtySidecarBytes: Long = 0L
    private var lastSidecarPersistNs: Long = System.nanoTime()
    private var lastReservedQuotaBytes: Long = 0L

    private var activeReaderCount: Int = 0
    private var isPrefetching: Boolean = false
    private var playheadOffset: Long = 0L
    private var plannedWindow: WindowPlan? = null

    // Read-ahead stops once a slice gives up, and resumes when playback moves on by a slice or an urgent slice
    // succeeds. Without this an offline session would refetch the same gap forever.
    private var windowPausedAtOffset: Long = -1L
    private val coroutineWaiters = HashMap<UUID, CoroutineWaiter>()
    private val idleWaiters = HashMap<UUID, CompletableDeferred<Unit>>()
    private val blockingProbeLatches = HashSet<CountDownLatch>()
    private val scopedWorkerErrors = ArrayDeque<ScopedWorkerError>(MAX_SCOPED_WORKER_ERRORS)
    private var memoryPassthroughMode: Boolean = false
    private var memoryIntervals = DisjointByteIntervals()
    private val memoryChunks = HashMap<Long, ByteArray>()
    private val memoryChunkAccessSeq = HashMap<Long, Long>()
    private var memoryChunkClock: Long = 0L
    @Volatile var simulateDiskFullOnWriteForTest: Boolean = false

    private val inFlightSlices = HashMap<ByteInterval, Job>()
    private val inFlightSliceTokens = HashMap<ByteInterval, Long>()
    private val pendingWindowSlices = ArrayDeque<ByteInterval>()
    private val activeWindowWorkers = HashMap<Int, Job>()
    private var nextWindowWorkerId: Int = 0
    private var nextWorkerToken: Long = 0L
    private var sequentialFallbackJob: Job? = null
    private var sequentialFallbackToken: Long = 0L
    private var tailWarmupScheduled: Boolean = false
    private var urlRefresh: UrlRefresh? = null

    private var windowBytesTransferred: Long = 0L
    private var lastSpeedSampleNs: Long = System.nanoTime()
    private var emaSpeedBps: Double = 0.0
    private var lastPublishedStatus: TransferStatus? = null

    private var nextEarlyMetadataThreshold: Long = EARLY_METADATA_INITIAL_BYTES
    private var earlyMetadataComplete: Boolean = !Cloud189Protocol.isAudioFile(registration.fileName) || onEarlyMetadata == null
    private var lastEmittedMeta: ExtractedAudioMetadata? = null
    private var lastEmittedHadArtwork: Boolean = false
    private var earlyMetadataJob: Job? = null
    private var pendingEarlyMetadataEval: Boolean = false

    init {
        val initialCounts = countsTowardQuota
        val initialSeq = nextTransitionSeq()
        activityTransitionSeq = initialSeq
        sessionDir = cacheManager.markSessionActive(
            trackId = trackId,
            countsTowardQuota = initialCounts,
            transitionSeq = initialSeq,
            sessionId = sessionId,
            allowClaimOwnership = true,
            ensureDirCreated = true
        )
        payloadFile = File(sessionDir, "payload.part")
        metadataFile = File(sessionDir, "session.json")

        var hadConflictingSavedSize = false
        var hadWeakEtagDiscard = false
        if (metadataFile.isFile) {
            runCatching {
                val obj = JSONObject(metadataFile.readText(Charsets.UTF_8))
                if (obj.optString("trackId") == trackId) {
                    val savedTotal = obj.optLong("totalSize", -1L).takeIf { it > 0L }
                    val parsedSpans = DisjointByteIntervals()
                    val arr = obj.optJSONArray("intervals")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val s = item.optLong("start", -1L)
                            val e = item.optLong("endExclusive", -1L)
                            if (s >= 0L && e > s) {
                                parsedSpans.insert(s, e)
                            }
                        }
                    }
                    val totalConflict = savedTotal != null && registration.expectedSize > 0L && savedTotal != registration.expectedSize
                    val boundsConflict = registration.expectedSize > 0L && parsedSpans.upperBoundExclusive > registration.expectedSize
                    if (totalConflict || boundsConflict) {
                        hadConflictingSavedSize = true
                    } else {
                        if (savedTotal != null) totalSize = savedTotal
                        val etag = Cloud189Protocol.optNonBlank(obj, "etag")
                        val lastMod = Cloud189Protocol.optNonBlank(obj, "lastModified")
                        if (etag != null || lastMod != null) {
                            validator = AssetVersionValidator(etag, lastMod)
                        }
                        val isWeakEtag = AssetVersionValidator.isWeakEtag(etag)
                        if (isWeakEtag) {
                            supportsRange = false
                        } else if (obj.has("supportsRange") && !obj.isNull("supportsRange")) {
                            supportsRange = obj.optBoolean("supportsRange")
                        }
                        isOversizedBlockPool = shouldUseOversizedBlockPool(
                            fileName,
                            totalSize ?: registration.expectedSize.takeIf { it > 0L },
                            cacheLimitBytes
                        )
                        countsTowardQuota = !isOversizedBlockPool
                        val isCompletePersisted = !isOversizedBlockPool &&
                            savedTotal != null &&
                            parsedSpans.isComplete(savedTotal) &&
                            payloadFile.isFile &&
                            payloadFile.length() >= savedTotal
                        if (isWeakEtag && !isCompletePersisted) {
                            hadWeakEtagDiscard = true
                            intervals = DisjointByteIntervals()
                        } else {
                            intervals = parsedSpans
                        }
                    }
                }
            }
        }

        if (hadConflictingSavedSize || hadWeakEtagDiscard) {
            metadataFile.delete()
            removeOversizedBlockFiles(sessionDir)
            payloadFile.delete()
        }
        if (countsTowardQuota != initialCounts || ((hadConflictingSavedSize || hadWeakEtagDiscard) && countsTowardQuota)) {
            val syncSeq = nextTransitionSeq()
            activityTransitionSeq = syncSeq
            cacheManager.syncSessionQuotaReset(trackId, countsTowardQuota, cacheLimitBytes, syncSeq, sessionId = sessionId)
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
            // The previous process may have stopped between the last byte and the move into the cache.
            synchronized(lock) { promoteIfCompleteLocked() }
        }
    }

    val knownTotalSize: Long? get() = synchronized(lock) { totalSize }
    val knownSupportsRange: Boolean? get() = synchronized(lock) { supportsRange }
    val currentRemoteUrl: String get() = synchronized(lock) { remoteUrl }
    val lastFailedUpstreamUrl: String? get() = synchronized(lock) { lastFailedUpstreamUrlValue }
    val isSessionRevoked: Boolean get() = synchronized(lock) { isRevoked }
    val isPrefetchingActive: Boolean get() = synchronized(lock) { !isRevoked && isPrefetching }
    val currentStorageEpoch: Long get() = synchronized(lock) { storageEpoch }
    val usesOversizedBlockPool: Boolean get() = synchronized(lock) { isOversizedBlockPool }
    val isMemoryPassthroughActive: Boolean get() = synchronized(lock) { memoryPassthroughMode }
    val memoryPassthroughCoveredBytes: Long get() = synchronized(lock) { memoryIntervals.totalCoveredBytes }
    /** The move into the cache under way, if any; releasing the session now would throw away a finished download. */
    internal val promotionInFlight: Job? get() = synchronized(lock) { promotion?.takeIf { !isRevoked && !isPromoted } }
    val hasActiveActivity: Boolean
        get() = synchronized(lock) { !isRevoked && (activeReaderCount > 0 || isPrefetching || (promotion != null && !isPromoted)) }
    internal val hasOpenFileHandles: Boolean
        get() {
            val hasMain = synchronized(lock) { payloadChannel != null || payloadRaf != null }
            if (hasMain) return true
            return synchronized(blockPoolFileLock) { oversizedBlockChannels.isNotEmpty() }
        }
    val residentOversizedBlockCount: Int get() = synchronized(lock) { residentBlockAccessSeq.size }
    internal val parkedWaiterCount: Int get() = synchronized(lock) { coroutineWaiters.size }
    val hasInFlightTransferWork: Boolean
        get() = synchronized(lock) {
            inFlightSlices.isNotEmpty() || activeWindowWorkers.isNotEmpty() || sequentialFallbackJob != null
        }
    fun currentCoveredIntervals(): DisjointByteIntervals = synchronized(lock) { intervals.copy() }

    fun isCompatibleWithExpectedSize(expectedSize: Long): Boolean = synchronized(lock) {
        if (isRevoked) return@synchronized false
        val known = totalSize
        if (promotion != null && expectedSize > 0L && known != null && known > 0L && known != expectedSize) {
            return@synchronized false
        }
        true
    }

    val hasValidBackingOnDisk: Boolean
        get() = synchronized(lock) {
            when {
                isRevoked -> false
                isPromoted -> cacheDestination.isFile
                promotion != null -> true
                isOversizedBlockPool -> sessionDir.isDirectory
                else -> payloadFile.isFile
            }
        }

    fun updateRegistration(
        registration: StreamSourceRegistration,
        preserveRefreshedUrl: Boolean = false
    ) {
        fun adoptLocked() {
            if (!preserveRefreshedUrl) {
                if (remoteUrl != registration.remoteUrl) scopedWorkerErrors.clear()
                remoteUrl = registration.remoteUrl
                if (lastFailedUpstreamUrlValue != registration.remoteUrl) lastFailedUpstreamUrlValue = null
            }
            cacheThreads = registration.cacheThreads.coerceIn(1, AccountSettings.MAX_CACHE_THREADS)
            registeredExpectedSize = registration.expectedSize
        }
        synchronized(lock) {
            // Only a size conflict touches the files; a plain link update must not wait for readers.
            if (!conflictsWithExpectedSizeLocked(registration.expectedSize)) {
                adoptLocked()
                return
            }
        }

        val jobsToCancel = ArrayList<Job>()
        val waitersToWake = ArrayList<CoroutineWaiter>()
        val counts: Boolean
        val seq: Long
        val wl = storageRwLock.writeLock()
        wl.lock()
        try {
            synchronized(lock) {
                val conflict = conflictsWithExpectedSizeLocked(registration.expectedSize)
                adoptLocked()
                if (!conflict) return
                totalSize = null
                supportsRange = null
                validator = null
                isOversizedBlockPool = shouldUseOversizedBlockPool(fileName, registeredExpectedSize, cacheLimitBytes)
                countsTowardQuota = !isOversizedBlockPool
                stopWorkLocked(jobsToCancel)
                resetStorageLocked(waitersToWake)
                resetEarlyMetadataLocked()
                counts = countsTowardQuota
                seq = nextTransitionSeq()
                activityTransitionSeq = seq
                lock.notifyAll()
            }
            clearStorageFiles()
        } finally {
            wl.unlock()
        }
        for (j in jobsToCancel) j.cancel()
        for (w in waitersToWake) w.cont.resume(Unit)
        cacheManager.syncSessionQuotaReset(trackId, counts, cacheLimitBytes, seq, sessionId = sessionId)
    }

    private fun conflictsWithExpectedSizeLocked(expected: Long): Boolean {
        if (isRevoked || promotion != null || expected <= 0L) return false
        val total = totalSize
        return (total != null && total != expected) ||
            (registeredExpectedSize > 0L && registeredExpectedSize != expected) ||
            intervals.upperBoundExclusive > expected ||
            (total == null && shouldUseOversizedBlockPool(fileName, expected, cacheLimitBytes) != isOversizedBlockPool)
    }

    /** Forgets every stored byte, so two versions are never spliced; [clearStorageFiles] follows under the storage write lock. */
    private fun resetStorageLocked(waitersToWake: ArrayList<CoroutineWaiter>) {
        storageEpoch += 1L
        intervals = DisjointByteIntervals()
        memoryIntervals = DisjointByteIntervals()
        memoryChunks.clear()
        memoryChunkAccessSeq.clear()
        residentBlockAccessSeq.clear()
        scopedWorkerErrors.clear()
        plannedWindow = null
        eofReachedForUnknownTotal = false
        tailWarmupScheduled = false
        lastReservedQuotaBytes = 0L
        dirtySidecarBytes = 0L
        mutationSeq += 1L
        waitersToWake.addAll(coroutineWaiters.values)
        coroutineWaiters.clear()
    }

    private fun resetEarlyMetadataLocked() {
        didAttemptInitialHeaderPass = false
        nextEarlyMetadataThreshold = EARLY_METADATA_INITIAL_BYTES
        lastEmittedMeta = null
        lastEmittedHadArtwork = false
        earlyMetadataComplete = !Cloud189Protocol.isAudioFile(fileName) || onEarlyMetadata == null
    }

    /** Leaves an empty block pool or an empty payload file, whichever the session now uses. Needs the storage write lock. */
    private fun clearStorageFiles() {
        closeAllOversizedBlockChannels()
        removeOversizedBlockFiles(sessionDir)
        metadataFile.delete()
        val pooled = synchronized(lock) { isOversizedBlockPool }
        if (pooled) {
            closePayload()
            payloadFile.delete()
            return
        }
        val existing = synchronized(lock) { payloadChannel }
        if (existing != null) {
            runCatching { existing.truncate(0L) }
            return
        }
        sessionDir.mkdirs()
        val fresh = runCatching { RandomAccessFile(payloadFile, "rw").apply { setLength(0L) } }.getOrNull() ?: return
        val adopted = synchronized(lock) {
            if (!isRevoked) {
                payloadRaf = fresh
                payloadChannel = fresh.channel
            }
            !isRevoked
        }
        if (!adopted) runCatching { fresh.close() }
    }

    private fun closePayload() {
        val ch: FileChannel?
        val raf: RandomAccessFile?
        synchronized(lock) {
            ch = payloadChannel
            raf = payloadRaf
            payloadChannel = null
            payloadRaf = null
        }
        runCatching { ch?.close() }
        runCatching { raf?.close() }
    }

    /** Drops read-ahead and slice downloads; the caller cancels the collected jobs outside the lock. */
    private fun stopRangeWorkLocked(jobsToCancel: ArrayList<Job>, keepSlices: Boolean = false) {
        pendingWindowSlices.clear()
        plannedWindow = null
        jobsToCancel.addAll(activeWindowWorkers.values)
        activeWindowWorkers.clear()
        if (keepSlices) return
        jobsToCancel.addAll(inFlightSlices.values)
        inFlightSlices.clear()
        inFlightSliceTokens.clear()
    }

    private fun stopWorkLocked(jobsToCancel: ArrayList<Job>, keepSlices: Boolean = false) {
        stopRangeWorkLocked(jobsToCancel, keepSlices)
        sequentialFallbackJob?.let { jobsToCancel.add(it) }
        sequentialFallbackJob = null
        sequentialFallbackToken = 0L
        sequentialIdleGraceJob?.let { jobsToCancel.add(it) }
        sequentialIdleGraceJob = null
        sequentialGraceResumeSignal?.complete(Unit)
        sequentialGraceResumeSignal = null
        oversizedIdlePurgeJob?.let { jobsToCancel.add(it) }
        oversizedIdlePurgeJob = null
    }

    /** Collects parked readers that can go on now: bytes arrived at their offset, or the end of the file became known. */
    private fun takeReadyWaitersLocked(into: ArrayList<CoroutineWaiter>) {
        val total = totalSize
        val iter = coroutineWaiters.values.iterator()
        while (iter.hasNext()) {
            val w = iter.next()
            val atEnd = if (total != null) w.offset >= total else eofReachedForUnknownTotal
            if (atEnd || availableBytesLocked(w.offset) > 0L) {
                into.add(w)
                iter.remove()
            }
        }
    }

    fun promoteToActivePlayback() {
        val seq = synchronized(lock) {
            if (isRevoked) null else nextTransitionSeq()
        } ?: return
        promoteToActivePlaybackWithSeq(seq)
    }

    private fun promoteToActivePlaybackWithSeq(seq: Long) {
        limiter.promoteOwner(ownerKey(), TransferPriority.ACTIVE_STREAM_WINDOW, seq)
        limiter.promoteOwner(tailOwnerKey(), TransferPriority.URGENT_PLAYBACK, seq)
    }

    private fun ownerKey(): String = "session:$accountHash:$trackId"
    private fun tailOwnerKey(): String = "${ownerKey()}:tail"

    override fun close() {
        revokeAndCancelAll()
    }

    private fun logIoWarning(context: String, err: Throwable) {
        runCatching {
            android.util.Log.w("CloudTuneCore", "$context failed: ${err.javaClass.simpleName}")
        }
    }

    private fun drainIdleWaitersLocked(): List<CompletableDeferred<Unit>> {
        val busy = !isRevoked && !isPromoted &&
            (activeWindowWorkers.isNotEmpty() || inFlightSlices.isNotEmpty() || sequentialFallbackJob != null)
        if (busy || idleWaiters.isEmpty()) return emptyList()
        val drained = idleWaiters.values.toList()
        idleWaiters.clear()
        return drained
    }

    private fun getOrOpenOversizedBlockChannelLocked(blockIdx: Long, createIfMissing: Boolean): FileChannel? {
        val bf = blockFile(blockIdx)
        if (bf.isDirectory) {
            closeOversizedBlockChannelLocked(blockIdx)
            throw FileNotFoundException("${bf.name} is a directory")
        }
        val existing = oversizedBlockChannels[blockIdx]
        if (existing != null) {
            if (existing.second.isOpen) {
                return existing.second
            }
            oversizedBlockChannels.remove(blockIdx)
            runCatching { existing.second.close() }
            runCatching { existing.first.close() }
        }
        if (!createIfMissing && !bf.isFile) {
            return null
        }
        while (oversizedBlockChannels.size >= MAX_OPEN_OVERSIZED_CHANNELS) {
            val iter = oversizedBlockChannels.entries.iterator()
            if (!iter.hasNext()) break
            val oldest = iter.next()
            iter.remove()
            runCatching { oldest.value.second.close() }
            runCatching { oldest.value.first.close() }
        }
        val raf = RandomAccessFile(bf, "rw")
        val ch = raf.channel
        oversizedBlockChannels[blockIdx] = raf to ch
        return ch
    }

    private fun closeOversizedBlockChannelLocked(blockIdx: Long) {
        val entry = oversizedBlockChannels.remove(blockIdx) ?: return
        runCatching { entry.second.close() }
        runCatching { entry.first.close() }
    }

    private fun closeAllOversizedBlockChannels() {
        synchronized(blockPoolFileLock) {
            for (entry in oversizedBlockChannels.values) {
                runCatching { entry.second.close() }
                runCatching { entry.first.close() }
            }
            oversizedBlockChannels.clear()
            sessionDirEnsured = false
        }
    }

    private fun purgeOversizedPoolIfIdleOrRevoked() {
        val waitersToWake = ArrayList<CoroutineWaiter>()
        val wl = storageRwLock.writeLock()
        wl.lock()
        try {
            synchronized(lock) {
                if (!isOversizedBlockPool || (!isRevoked && (activeReaderCount > 0 || isPrefetching))) return
                resetStorageLocked(waitersToWake)
                lock.notifyAll()
            }
            clearStorageFiles()
        } finally {
            wl.unlock()
        }
        for (w in waitersToWake) w.cont.resume(Unit)
    }

    internal fun markRevokedAndAbortInFlight(): RevokeFinalizationHandle? {
        val waitersToFail: List<CoroutineWaiter>
        val idleToWake: List<CompletableDeferred<Unit>>
        val probeLatchesToWake: List<CountDownLatch>
        val jobsToCancel = ArrayList<Job>()
        val clearStatus: Boolean
        val allocatedSnapshot: Long
        val seqSnapshot: Long
        val wasOversized: Boolean
        val hadPayloadChannel: Boolean

        synchronized(lock) {
            if (isRevoked) return null
            isRevoked = true
            isRevokedVolatile = true
            isPrefetching = false
            activeReaderCount = 0
            seqSnapshot = nextTransitionSeq()
            activityTransitionSeq = seqSnapshot
            wasOversized = isOversizedBlockPool
            hadPayloadChannel = payloadChannel != null
            waitersToFail = coroutineWaiters.values.toList()
            coroutineWaiters.clear()
            idleToWake = idleWaiters.values.toList()
            idleWaiters.clear()
            probeLatchesToWake = blockingProbeLatches.toList()
            blockingProbeLatches.clear()
            stopWorkLocked(jobsToCancel)
            earlyMetadataJob?.let { jobsToCancel.add(it) }
            earlyMetadataJob = null
            urlRefresh?.let { jobsToCancel.add(it.result) }
            urlRefresh = null
            clearStatus = lastPublishedStatus != null
            lastPublishedStatus = null
            allocatedSnapshot = if (isPromoted) 0L else intervals.totalCoveredBytes
            lock.notifyAll()
        }

        limiter.clearPromotedOwner(ownerKey(), seqSnapshot)
        limiter.clearPromotedOwner(tailOwnerKey(), seqSnapshot)
        val cancelErr = CancellationException("流缓存会话已取消")
        for (w in waitersToFail) {
            w.cont.cancel(cancelErr)
        }
        for (w in idleToWake) {
            w.complete(Unit)
        }
        for (latch in probeLatchesToWake) {
            latch.countDown()
        }
        for (j in jobsToCancel) {
            j.cancel()
        }
        if (clearStatus) {
            onStatusUpdate?.invoke("stream:$trackId", accountHash, null)
        }
        cacheManager.markSessionInactiveInMemoryImmediate(
            trackId = trackId,
            allocatedBytes = if (!wasOversized && hadPayloadChannel) allocatedSnapshot.takeIf { it > 0L } else null,
            transitionSeq = seqSnapshot,
            sessionId = sessionId
        )
        return RevokeFinalizationHandle(
            seqSnapshot = seqSnapshot,
            wasOversized = wasOversized,
            allocatedSnapshot = allocatedSnapshot
        )
    }

    internal fun completeRevokeDiskFinalization(handle: RevokeFinalizationHandle) {
        val hasPayloadOnDisk = !handle.wasOversized && payloadFile.isFile
        if (handle.wasOversized) {
            purgeOversizedPoolIfIdleOrRevoked()
        } else if (hasPayloadOnDisk) {
            persistMetadataIfNeeded(allowWhenRevoked = true)
        }
        closeChannels()
        cacheManager.markSessionInactive(
            trackId = trackId,
            allocatedBytes = if (hasPayloadOnDisk) handle.allocatedSnapshot.takeIf { it > 0L } else null,
            transitionSeq = handle.seqSnapshot,
            sessionId = sessionId
        )
        scope.cancel()
    }

    fun revokeAndCancelAll() {
        val handle = markRevokedAndAbortInFlight() ?: return
        completeRevokeDiskFinalization(handle)
    }

    private fun closeChannels() {
        val wl = storageRwLock.writeLock()
        wl.lock()
        try {
            closePayload()
            closeAllOversizedBlockChannels()
        } finally {
            wl.unlock()
        }
    }

    fun attachReader(initialOffset: Long) {
        var reactivateSeq: Long? = null
        var counts = true
        var oversized = false
        var promoteSeq: Long? = null
        var cancelledGraceJob: Job? = null
        var cancelledSequentialGraceJob: Job? = null
        synchronized(lock) {
            val wasIdle = (activeReaderCount == 0 && !isPrefetching && !isRevoked && promotion == null)
            val shouldPromoteOwner = !isRevoked && activeReaderCount == 0
            val wasZeroReaders = (activeReaderCount == 0)
            activeReaderCount += 1
            playheadOffset = initialOffset
            if (wasZeroReaders) {
                scopedWorkerErrors.clear()
                windowPausedAtOffset = -1L
            } else {
                scopedWorkerErrors.removeAll { it.epoch != storageEpoch || (it.range != null && initialOffset >= it.range.start && initialOffset < it.range.endExclusive) }
            }
            oversizedIdlePurgeJob?.let {
                cancelledGraceJob = it
                oversizedIdlePurgeJob = null
            }
            sequentialIdleGraceJob?.let {
                cancelledSequentialGraceJob = it
                sequentialIdleGraceJob = null
            }
            val resumeSeqGrace = sequentialGraceResumeSignal
            sequentialGraceResumeSignal = null
            resumeSeqGrace?.complete(Unit)
            if (wasIdle) {
                val seq = nextTransitionSeq()
                activityTransitionSeq = seq
                reactivateSeq = seq
                counts = countsTowardQuota
                oversized = isOversizedBlockPool
                if (shouldPromoteOwner) {
                    promoteSeq = seq
                }
            } else if (shouldPromoteOwner) {
                promoteSeq = nextTransitionSeq()
            }
        }
        cancelledGraceJob?.cancel()
        cancelledSequentialGraceJob?.cancel()
        promoteSeq?.let { promoteToActivePlaybackWithSeq(it) }
        val seq = reactivateSeq
        if (seq != null) {
            cacheManager.markSessionActive(
                trackId = trackId,
                countsTowardQuota = counts,
                transitionSeq = seq,
                sessionId = sessionId,
                allowClaimOwnership = false,
                ensureDirCreated = oversized,
                isCallerStillValid = { !isRevokedVolatile }
            )
        }
    }

    fun detachReader() {
        val jobsToCancel = ArrayList<Job>()
        var graceJob: Job? = null
        synchronized(lock) {
            activeReaderCount = (activeReaderCount - 1).coerceAtLeast(0)
            if (isRevoked || activeReaderCount > 0 || isPrefetching) return
            // Extractors close and reopen right after probing: a live sequential GET cannot be resumed and a block pool
            // would have to be fetched again, so both survive for a moment.
            val keepSequential = sequentialFallbackJob != null && sequentialIdleGraceMs > 0L
            if (!keepSequential && (!isOversizedBlockPool || oversizedIdleGraceMs <= 0L)) return@synchronized
            if (keepSequential) stopRangeWorkLocked(jobsToCancel) else stopWorkLocked(jobsToCancel)
            val graceMs = if (keepSequential) sequentialIdleGraceMs else oversizedIdleGraceMs
            val job = scope.launch(start = CoroutineStart.LAZY) {
                delay(graceMs)
                settleIfIdle()
            }
            if (keepSequential) sequentialIdleGraceJob = job else oversizedIdlePurgeJob = job
            graceJob = job
        }
        for (j in jobsToCancel) j.cancel()
        val grace = graceJob
        if (grace == null) {
            settleIfIdle(keepSlices = true)
        } else {
            grace.start()
            wakeIdleWaiters()
            publishStatusIfDrained()
        }
    }

    fun deactivateIfIdle() = settleIfIdle()

    /**
     * Ends the last activity: stops the work nobody waits for, saves the sidecar and lets the cache evict this session.
     * [keepSlices] lets range slices under way finish, for a reader that may come right back.
     */
    private fun settleIfIdle(keepSlices: Boolean = false) {
        val jobsToCancel = ArrayList<Job>()
        val seq: Long
        val oversized: Boolean
        val allocated: Long?
        synchronized(lock) {
            if (isRevoked || activeReaderCount > 0 || isPrefetching) return
            stopWorkLocked(jobsToCancel, keepSlices = keepSlices && supportsRange != false && !isOversizedBlockPool)
            seq = nextTransitionSeq()
            activityTransitionSeq = seq
            oversized = isOversizedBlockPool
            // A payload on its way into the cache is accounted for there.
            allocated = if (promotion == null) intervals.totalCoveredBytes else null
            lock.notifyAll()
        }
        for (j in jobsToCancel) j.cancel()
        wakeIdleWaiters()
        limiter.clearPromotedOwner(ownerKey(), seq)
        limiter.clearPromotedOwner(tailOwnerKey(), seq)
        if (oversized) purgeOversizedPoolIfIdleOrRevoked() else persistMetadataIfNeeded()
        if (allocated != null) {
            cacheManager.markSessionInactive(trackId, if (oversized) 0L else allocated, seq, sessionId = sessionId)
        }
        publishStatusIfDrained()
    }

    private fun wakeIdleWaiters() {
        for (w in synchronized(lock) { drainIdleWaitersLocked() }) w.complete(Unit)
    }

    suspend fun startNextTrackPrefetch(): Boolean {
        var activateSeq: Long? = null
        var activateCounts = true
        var activateOversized = false
        var alreadySatisfied = false
        val skip = synchronized(lock) {
            if (isRevoked) return@synchronized true
            if (isPromoted) {
                alreadySatisfied = true
                return@synchronized true
            }
            val t = totalSize
            if (t != null && t > 0L && intervals.isComplete(t)) {
                alreadySatisfied = true
                return@synchronized true
            }
            val wasIdle = (activeReaderCount == 0 && !isPrefetching)
            isPrefetching = true
            if (wasIdle) {
                windowPausedAtOffset = -1L
                val seq = nextTransitionSeq()
                activityTransitionSeq = seq
                activateSeq = seq
                activateCounts = countsTowardQuota
                activateOversized = isOversizedBlockPool
            }
            false
        }
        if (skip) {
            deactivateIfIdle()
            return alreadySatisfied
        }
        activateSeq?.let { seq ->
            cacheManager.markSessionActive(
                trackId = trackId,
                countsTowardQuota = activateCounts,
                transitionSeq = seq,
                sessionId = sessionId,
                allowClaimOwnership = false,
                ensureDirCreated = activateOversized,
                isCallerStillValid = { !isRevokedVolatile }
            )
        }
        var windowSucceeded = false
        try {
            ensureMetadataProbed(TransferPriority.NEXT_TRACK_PREFETCH)
            scheduleSlidingWindowIfNeeded(0L, TransferPriority.NEXT_TRACK_PREFETCH)
            waitUntilWorkersIdleOrCancelled()
            windowSucceeded = synchronized(lock) { windowPausedAtOffset < 0L }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Best-effort prefetch
        } finally {
            synchronized(lock) { isPrefetching = false }
            settleIfIdle()
        }
        return synchronized(lock) {
            !isRevoked && (
                isPromoted ||
                    (windowSucceeded && (intervals.totalCoveredBytes > 1L || (totalSize == 1L && intervals.totalCoveredBytes == 1L)))
                )
        }
    }

    private suspend fun waitUntilWorkersIdleOrCancelled() {
        while (true) {
            val waiterId = UUID.randomUUID()
            val deferred: CompletableDeferred<Unit>? = synchronized(lock) {
                val busy = !isRevoked && !isPromoted &&
                    (activeWindowWorkers.isNotEmpty() || inFlightSlices.isNotEmpty() || sequentialFallbackJob != null)
                if (!busy) {
                    null
                } else {
                    val d = CompletableDeferred<Unit>()
                    idleWaiters[waiterId] = d
                    d
                }
            }
            if (deferred == null) return
            try {
                deferred.await()
            } catch (ce: CancellationException) {
                synchronized(lock) { idleWaiters.remove(waiterId) }
                throw ce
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
        File(sessionDir, String.format(Locale.US, "block-%06d.bin", index))

    private fun isDiskFullError(err: Throwable): Boolean {
        var cur: Throwable? = err
        while (cur != null) {
            if (cur is android.system.ErrnoException &&
                (cur.errno == android.system.OsConstants.ENOSPC || cur.errno == android.system.OsConstants.EDQUOT)
            ) {
                return true
            }
            val msg = cur.message?.lowercase(java.util.Locale.US).orEmpty()
            if (msg.contains("enospc") || msg.contains("no space left") || msg.contains("disk full") || msg.contains("edquot")) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun availableBytesLocked(offset: Long): Long {
        val t = totalSize
        if (isPromoted && t != null && offset < t) {
            return t - offset
        }
        val diskAvail = intervals.contiguousAvailableFrom(offset)
        if (!memoryPassthroughMode) return diskAvail
        val memAvail = memoryIntervals.contiguousAvailableFrom(offset)
        return maxOf(diskAvail, memAvail)
    }

    private fun recordScopedWorkerErrorLocked(error: Throwable, range: ByteInterval?, epoch: Long) {
        scopedWorkerErrors.removeAll { it.epoch != epoch || it.range == range }
        if (scopedWorkerErrors.size >= MAX_SCOPED_WORKER_ERRORS) {
            val nonPlayheadIdx = scopedWorkerErrors.indexOfFirst { entry ->
                val r = entry.range
                r != null && (playheadOffset < r.start || playheadOffset >= r.endExclusive)
            }
            if (nonPlayheadIdx >= 0) {
                scopedWorkerErrors.removeAt(nonPlayheadIdx)
            } else {
                scopedWorkerErrors.removeFirst()
            }
        }
        scopedWorkerErrors.addLast(ScopedWorkerError(error, range, epoch))
    }

    private fun clearScopedErrorsOverlappingLocked(epoch: Long, start: Long, endExclusive: Long) {
        scopedWorkerErrors.removeAll { entry ->
            entry.epoch != epoch || (entry.range != null && entry.range.start < endExclusive && entry.range.endExclusive > start)
        }
    }

    private fun matchingScopedErrorLocked(offset: Long, consume: Boolean = false): Throwable? {
        scopedWorkerErrors.removeAll { it.epoch != storageEpoch }
        if (scopedWorkerErrors.isEmpty()) return null
        if (sequentialFallbackJob != null) return null
        if (inFlightSlices.keys.any { it.start <= offset && it.endExclusive > offset }) return null
        for (i in scopedWorkerErrors.indices.reversed()) {
            val entry = scopedWorkerErrors[i]
            val r = entry.range
            if (r != null && offset >= r.start && offset < r.endExclusive) {
                if (consume) scopedWorkerErrors.removeAt(i)
                return entry.error
            }
        }
        if (inFlightSlices.isNotEmpty() || activeWindowWorkers.isNotEmpty()) return null
        for (i in scopedWorkerErrors.indices.reversed()) {
            val entry = scopedWorkerErrors[i]
            if (entry.range == null) {
                if (consume) scopedWorkerErrors.removeAt(i)
                return entry.error
            }
        }
        return null
    }

    private fun writeBytesToMemoryPassthroughLocked(bytes: ByteArray, offsetInBuf: Int, length: Int, fileOffset: Long) {
        memoryPassthroughMode = true
        var rem = length
        var bufOff = offsetInBuf
        var cursor = fileOffset
        while (rem > 0) {
            val chunkIdx = cursor / MEMORY_CHUNK_BYTES
            val offInChunk = (cursor % MEMORY_CHUNK_BYTES).toInt()
            val take = minOf(rem.toLong(), MEMORY_CHUNK_BYTES - offInChunk.toLong()).toInt()
            val block = memoryChunks.getOrPut(chunkIdx) { ByteArray(MEMORY_CHUNK_BYTES.toInt()) }
            System.arraycopy(bytes, bufOff, block, offInChunk, take)
            memoryChunkClock += 1L
            memoryChunkAccessSeq[chunkIdx] = memoryChunkClock
            memoryIntervals.insertLength(cursor, take.toLong())

            if (memoryChunks.size > MAX_MEMORY_CHUNKS) {
                val curChunk = playheadOffset / MEMORY_CHUNK_BYTES
                val candidates = memoryChunkAccessSeq.entries
                    .filter { (idx, _) -> idx != chunkIdx && idx != curChunk && idx != curChunk + 1L }
                    .sortedWith { a, b ->
                        val aBehind = a.key < curChunk
                        val bBehind = b.key < curChunk
                        if (aBehind != bBehind) if (aBehind) -1 else 1 else a.value.compareTo(b.value)
                    }
                for ((victim, _) in candidates) {
                    if (memoryChunks.size <= MAX_MEMORY_CHUNKS) break
                    memoryChunks.remove(victim)
                    memoryChunkAccessSeq.remove(victim)
                    val vStart = victim * MEMORY_CHUNK_BYTES
                    memoryIntervals = removeSpanInterval(memoryIntervals, vStart, vStart + MEMORY_CHUNK_BYTES)
                }
            }
            cursor += take.toLong()
            bufOff += take
            rem -= take
        }
    }

    private fun readBytesFromMemoryPassthroughLocked(fileOffset: Long, dest: ByteArray, destOffset: Int, maxLength: Int): Int {
        val avail = memoryIntervals.contiguousAvailableFrom(fileOffset)
        if (avail <= 0L) return 0
        val want = minOf(maxLength.toLong(), avail).toInt()
        var cursor = fileOffset
        var remaining = want
        var outOff = destOffset
        var total = 0
        while (remaining > 0) {
            val chunkIdx = cursor / MEMORY_CHUNK_BYTES
            val offInChunk = (cursor % MEMORY_CHUNK_BYTES).toInt()
            val take = minOf(remaining.toLong(), MEMORY_CHUNK_BYTES - offInChunk.toLong()).toInt()
            val block = memoryChunks[chunkIdx] ?: break
            memoryChunkClock += 1L
            memoryChunkAccessSeq[chunkIdx] = memoryChunkClock
            System.arraycopy(block, offInChunk, dest, outOff, take)
            cursor += take.toLong()
            outOff += take
            remaining -= take
            total += take
        }
        return total
    }

    private fun writeBytesToStorage(
        bytes: ByteArray,
        offsetInBuf: Int,
        length: Int,
        fileOffset: Long,
        expectedEpoch: Long? = null
    ) {
        if (length <= 0) return

        val waitersToWake = ArrayList<CoroutineWaiter>()
        var shouldFlushMeta = false
        var reserveRequest: QuotaReserveSnapshot? = null
        var triggerEarlyMeta = false

        fun writeToMemory() {
            synchronized(lock) {
                if (isRevoked || promotion != null) return
                if (expectedEpoch != null && storageEpoch != expectedEpoch) throw StaleStorageEpochException()
                writeBytesToMemoryPassthroughLocked(bytes, offsetInBuf, length, fileOffset)
                takeReadyWaitersLocked(waitersToWake)
                lock.notifyAll()
            }
        }

        val rl = storageRwLock.readLock()
        rl.lock()
        try {
            val useBlockPool: Boolean
            val ch: FileChannel?
            val aborted: Boolean
            val useMemoryOnly: Boolean
            synchronized(lock) {
                if (isRevoked || promotion != null ||
                    (isOversizedBlockPool && activeReaderCount <= 0 && !isPrefetching && sequentialIdleGraceJob == null)
                ) {
                    aborted = true
                    useBlockPool = false
                    ch = null
                    useMemoryOnly = false
                } else {
                    if (expectedEpoch != null && storageEpoch != expectedEpoch) {
                        throw StaleStorageEpochException()
                    }
                    aborted = false
                    useBlockPool = isOversizedBlockPool
                    ch = payloadChannel
                    useMemoryOnly = memoryPassthroughMode || simulateDiskFullOnWriteForTest
                }
            }
            if (aborted) return

            if (useMemoryOnly) {
                writeToMemory()
            } else if (useBlockPool) {
                try {
                    writeBytesToOversizedPoolLockedStorage(
                        bytes,
                        offsetInBuf,
                        length,
                        fileOffset,
                        expectedEpoch,
                        waitersToWake
                    )
                } catch (err: Throwable) {
                    if (!isDiskFullError(err)) throw err
                    logIoWarning("MediaCacheSession.oversizedENOSPCFallback", err)
                    writeToMemory()
                }
            } else {
                val activeCh = ch ?: throw IOException("流缓存会话文件已关闭")
                val diskWriteErr = try {
                    val buf = ByteBuffer.wrap(bytes, offsetInBuf, length)
                    var pos = fileOffset
                    while (buf.hasRemaining()) {
                        val n = activeCh.write(buf, pos)
                        if (n <= 0) throw IOException("写入流缓存返回 $n 字节")
                        pos += n.toLong()
                    }
                    null
                } catch (err: Throwable) {
                    if (!isDiskFullError(err)) throw err
                    err
                }

                if (diskWriteErr != null) {
                    logIoWarning("MediaCacheSession.diskFullFallbackToMemory", diskWriteErr)
                    writeToMemory()
                } else {
                    synchronized(lock) {
                        if (isRevoked || promotion != null ||
                            (isOversizedBlockPool && activeReaderCount <= 0 && !isPrefetching && sequentialIdleGraceJob == null)
                        ) return
                        if (expectedEpoch != null && storageEpoch != expectedEpoch) {
                            throw StaleStorageEpochException()
                        }
                        val wasEmpty = intervals.isEmpty
                        intervals.insertLength(fileOffset, length.toLong())
                        mutationSeq += 1L
                        dirtySidecarBytes += length.toLong()
                        val nowNs = System.nanoTime()
                        if (wasEmpty || (dirtySidecarBytes >= SIDECAR_FLUSH_MIN_BYTES && (nowNs - lastSidecarPersistNs) >= SIDECAR_FLUSH_MIN_INTERVAL_NS)) {
                            dirtySidecarBytes = 0L
                            lastSidecarPersistNs = nowNs
                            shouldFlushMeta = true
                        }
                        val covered = intervals.totalCoveredBytes
                        if (countsTowardQuota && !isRevoked && (covered >= lastReservedQuotaBytes + 524_288L || (totalSize != null && covered == totalSize))) {
                            lastReservedQuotaBytes = covered
                            reserveRequest = QuotaReserveSnapshot(
                                coveredBytes = covered,
                                countsTowardQuota = countsTowardQuota,
                                transitionSeq = activityTransitionSeq,
                                quotaSeq = mutationSeq
                            )
                        }
                        val knownTotal = totalSize
                        promoteIfCompleteLocked()
                        if (!earlyMetadataComplete) {
                            val prefixAvail = intervals.contiguousAvailableFrom(0L)
                            val cap = minOf(knownTotal ?: EARLY_METADATA_MAX_BYTES, EARLY_METADATA_MAX_BYTES)
                            if (prefixAvail >= nextEarlyMetadataThreshold || (prefixAvail >= cap && prefixAvail > 0L)) {
                                triggerEarlyMeta = true
                            }
                        }
                        takeReadyWaitersLocked(waitersToWake)
                        lock.notifyAll()
                    }
                }
            }
        } finally {
            rl.unlock()
        }

        for (w in waitersToWake) {
            w.cont.resume(Unit)
        }
        if (shouldFlushMeta) {
            persistMetadataIfNeeded()
        }
        reserveRequest?.let { snap ->
            cacheManager.reserveSessionBytes(
                trackId = trackId,
                allocatedBytes = snap.coveredBytes,
                limitBytes = cacheLimitBytes,
                countsTowardQuota = snap.countsTowardQuota,
                sessionId = sessionId,
                transitionSeq = snap.transitionSeq,
                quotaSeq = snap.quotaSeq
            )
        }
        if (triggerEarlyMeta) {
            scheduleEarlyMetadataEvaluation()
        }
    }

    private fun writeBytesToOversizedPoolLockedStorage(
        bytes: ByteArray,
        offsetInBuf: Int,
        length: Int,
        fileOffset: Long,
        expectedEpoch: Long?,
        waitersToWake: ArrayList<CoroutineWaiter>
    ) {
        synchronized(blockPoolFileLock) {
            if (!sessionDirEnsured) {
                if (!sessionDir.isDirectory) {
                    sessionDir.mkdirs()
                }
                sessionDirEnsured = true
            }
            var rem = length
            var bufOff = offsetInBuf
            var cursor = fileOffset
            while (rem > 0) {
                val blockIdx = cursor / OVERSIZED_BLOCK_BYTES
                val offsetInBlock = cursor % OVERSIZED_BLOCK_BYTES
                val take = minOf(rem.toLong(), OVERSIZED_BLOCK_BYTES - offsetInBlock).toInt()
                val ch = getOrOpenOversizedBlockChannelLocked(blockIdx, createIfMissing = true)
                    ?: throw IOException("无法打开大视频分块文件")
                val bb = ByteBuffer.wrap(bytes, bufOff, take)
                var pos = offsetInBlock
                while (bb.hasRemaining()) {
                    val n = ch.write(bb, pos)
                    if (n <= 0) throw IOException("写入大视频分块返回 $n 字节")
                    pos += n.toLong()
                }
                val evicted = ArrayList<Long>()
                var abortedInactive = false
                var cleanupUntrackedWrite = false
                synchronized(lock) {
                    if (expectedEpoch != null && storageEpoch != expectedEpoch) {
                        throw StaleStorageEpochException()
                    }
                    if (isRevoked || promotion != null ||
                        (isOversizedBlockPool && activeReaderCount <= 0 && !isPrefetching && sequentialIdleGraceJob == null)
                    ) {
                        abortedInactive = true
                        cleanupUntrackedWrite = !residentBlockAccessSeq.containsKey(blockIdx)
                        return@synchronized
                    }
                    blockAccessClock += 1L
                    residentBlockAccessSeq[blockIdx] = blockAccessClock
                    intervals.insertLength(cursor, take.toLong())
                    mutationSeq += 1L
                    if (residentBlockAccessSeq.size > OVERSIZED_MAX_RESIDENT_BLOCKS) {
                        val tailBlock = totalSize?.let { if (it > 0L) (it - 1L) / OVERSIZED_BLOCK_BYTES else 0L } ?: 0L
                        val currentBlock = playheadOffset / OVERSIZED_BLOCK_BYTES
                        val windowUpperExclusive = currentBlock + OVERSIZED_VIDEO_WINDOW_BLOCKS
                        val candidates = residentBlockAccessSeq.entries
                            .filter { (idx, _) -> idx != 0L && idx != tailBlock && idx != blockIdx && idx != currentBlock && idx != currentBlock + 1L }
                            .sortedWith { a, b ->
                                val aBehind = a.key < currentBlock
                                val bBehind = b.key < currentBlock
                                if (aBehind != bBehind) {
                                    if (aBehind) -1 else 1
                                } else {
                                    val aOutsideWindow = a.key >= windowUpperExclusive
                                    val bOutsideWindow = b.key >= windowUpperExclusive
                                    if (aOutsideWindow != bOutsideWindow) {
                                        if (aOutsideWindow) -1 else 1
                                    } else {
                                        a.value.compareTo(b.value)
                                    }
                                }
                            }
                        for ((victimIdx, _) in candidates) {
                            if (residentBlockAccessSeq.size <= OVERSIZED_MAX_RESIDENT_BLOCKS) break
                            residentBlockAccessSeq.remove(victimIdx)
                            evicted.add(victimIdx)
                        }
                    }
                    for (victim in evicted) {
                        intervals = removeBlockInterval(intervals, victim)
                    }
                }
                if (abortedInactive) {
                    if (cleanupUntrackedWrite) {
                        closeOversizedBlockChannelLocked(blockIdx)
                        blockFile(blockIdx).delete()
                    }
                    return
                }
                for (victim in evicted) {
                    closeOversizedBlockChannelLocked(victim)
                    blockFile(victim).delete()
                }
                cursor += take.toLong()
                bufOff += take
                rem -= take
            }
            synchronized(lock) {
                takeReadyWaitersLocked(waitersToWake)
                lock.notifyAll()
            }
        }
    }

    private var didAttemptInitialHeaderPass: Boolean = false

    private fun readBytesFromStorage(
        fileOffset: Long,
        dest: ByteArray,
        destOffset: Int,
        maxLength: Int,
        expectedEpoch: Long? = null
    ): Int {
        if (maxLength <= 0) return 0
        val memRead = synchronized(lock) {
            if (expectedEpoch != null && storageEpoch != expectedEpoch) {
                OVERSIZED_BLOCK_EVICTED_RETRY
            } else if (memoryPassthroughMode) {
                readBytesFromMemoryPassthroughLocked(fileOffset, dest, destOffset, maxLength)
            } else {
                0
            }
        }
        if (memRead == OVERSIZED_BLOCK_EVICTED_RETRY) return OVERSIZED_BLOCK_EVICTED_RETRY
        if (memRead > 0) return memRead
        val rl = storageRwLock.readLock()
        rl.lock()
        try {
            val (useBlockPool, epochMismatch) = synchronized(lock) {
                isOversizedBlockPool to (expectedEpoch != null && storageEpoch != expectedEpoch)
            }
            if (epochMismatch) return OVERSIZED_BLOCK_EVICTED_RETRY
            if (useBlockPool) {
                return synchronized(blockPoolFileLock) {
                    val blockIdx = fileOffset / OVERSIZED_BLOCK_BYTES
                    val offsetInBlock = fileOffset % OVERSIZED_BLOCK_BYTES
                    val maxInBlock = minOf(maxLength.toLong(), OVERSIZED_BLOCK_BYTES - offsetInBlock).toInt()
                    val allowedToRead: Int = synchronized(lock) {
                        if (expectedEpoch != null && storageEpoch != expectedEpoch) {
                            0
                        } else {
                            val avail = intervals.contiguousAvailableFrom(fileOffset)
                            if (avail <= 0L || !residentBlockAccessSeq.containsKey(blockIdx)) {
                                0
                            } else {
                                blockAccessClock += 1L
                                residentBlockAccessSeq[blockIdx] = blockAccessClock
                                minOf(maxInBlock.toLong(), avail).toInt()
                            }
                        }
                    }
                    if (allowedToRead <= 0) {
                        return@synchronized OVERSIZED_BLOCK_EVICTED_RETRY
                    }
                    try {
                        val ch = getOrOpenOversizedBlockChannelLocked(blockIdx, createIfMissing = false)
                        if (ch == null) {
                            synchronized(lock) {
                                residentBlockAccessSeq.remove(blockIdx)
                                intervals = removeBlockInterval(intervals, blockIdx)
                            }
                            return@synchronized OVERSIZED_BLOCK_EVICTED_RETRY
                        }
                        val bb = ByteBuffer.wrap(dest, destOffset, allowedToRead)
                        var total = 0
                        var pos = offsetInBlock
                        while (bb.hasRemaining()) {
                            val n = ch.read(bb, pos)
                            if (n <= 0) break
                            total += n
                            pos += n.toLong()
                        }
                        total
                    } catch (fnf: FileNotFoundException) {
                        closeOversizedBlockChannelLocked(blockIdx)
                        val bf = blockFile(blockIdx)
                        if (!bf.exists() && Files.notExists(bf.toPath())) {
                            synchronized(lock) {
                                residentBlockAccessSeq.remove(blockIdx)
                                intervals = removeBlockInterval(intervals, blockIdx)
                            }
                            OVERSIZED_BLOCK_EVICTED_RETRY
                        } else {
                            throw fnf
                        }
                    } catch (_: java.nio.channels.ClosedChannelException) {
                        closeOversizedBlockChannelLocked(blockIdx)
                        OVERSIZED_BLOCK_EVICTED_RETRY
                    }
                }
            }
            val ch = synchronized(lock) {
                if ((expectedEpoch != null && storageEpoch != expectedEpoch) ||
                    (!isPromoted && availableBytesLocked(fileOffset) <= 0L)
                ) return OVERSIZED_BLOCK_EVICTED_RETRY
                payloadChannel
            } ?: throw IOException("流缓存文件通道不可用")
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

    private fun persistMetadataIfNeeded(allowWhenRevoked: Boolean = false) {
        synchronized(sidecarLock) {
            val seq: Long
            val jsonText: String
            synchronized(lock) {
                // An abandoned promotion still records its complete payload, so the next session can finish the move.
                if (isPromoted || isOversizedBlockPool || ((isRevoked || promotion != null) && !allowWhenRevoked)) return
                if (mutationSeq <= persistedSeq) return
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
                    .put("isOversizedBlockPool", false)
                    .put("intervals", arr)
                totalSize?.let { obj.put("totalSize", it) }
                supportsRange?.let { obj.put("supportsRange", it) }
                validator?.etag?.let { obj.put("etag", it) }
                validator?.lastModified?.let { obj.put("lastModified", it) }
                jsonText = obj.toString()
            }
            if (!payloadFile.isFile) return
            val writeResult = runCatching { AtomicFileIO.writeText(metadataFile, jsonText, syncToDisk = false) }
            if (writeResult.isSuccess) {
                synchronized(lock) {
                    if (seq > persistedSeq) persistedSeq = seq
                    lastSidecarPersistNs = System.nanoTime()
                }
            } else {
                writeResult.exceptionOrNull()?.let { logIoWarning("MediaCacheSession.persistMetadata", it) }
            }
        }
    }

    /**
     * Starts moving a fully covered payload into the cache, or returns the move already under way or done.
     * Null means there is nothing to promote yet.
     */
    private fun promoteIfCompleteLocked(): Deferred<File>? {
        promotion?.let { return it }
        val size = totalSize ?: return null
        val channel = payloadChannel ?: return null
        if (isRevoked || isOversizedBlockPool || !intervals.isComplete(size)) return null
        val epoch = storageEpoch
        return scope.async { promotePayload(channel, size, epoch) }.also { promotion = it }
    }

    private fun promotePayload(channel: FileChannel, size: Long, epoch: Long): File {
        val failure = runCatching {
            if (channel.size() > size) channel.truncate(size)
            // The index must never point at bytes a power cut can still take back.
            channel.force(false)
            cacheManager.promoteSessionPayloadToCache(
                trackId = trackId,
                stagedPayloadFile = payloadFile,
                destinationFile = cacheDestination,
                sizeBytes = size,
                limitBytes = cacheLimitBytes,
                sourceExpectedSizeBytes = synchronized(lock) { registeredExpectedSize }.takeIf { it > 0L },
                shouldCommit = { synchronized(lock) { !isRevoked && storageEpoch == epoch } }
            )
        }.exceptionOrNull()
        // Even if saving the index failed after the rename, the payload now lives at its cache path.
        val moved = failure == null || (!payloadFile.isFile && cacheDestination.isFile)
        val waitersToWake = ArrayList<CoroutineWaiter>()
        val idleToWake = ArrayList<CompletableDeferred<Unit>>()
        val revoked = synchronized(lock) {
            if (moved) {
                // payloadChannel follows the file across the rename, so readers carry on without a handover.
                isPromoted = true
                waitersToWake.addAll(coroutineWaiters.values)
                coroutineWaiters.clear()
                idleToWake.addAll(drainIdleWaitersLocked())
            } else {
                promotion = null
            }
            lock.notifyAll()
            isRevoked
        }
        for (w in waitersToWake) w.cont.resume(Unit)
        for (w in idleToWake) w.complete(Unit)
        if (!moved) {
            if (failure !is CancellationException) {
                logIoWarning("MediaCacheSession.promote", failure)
            }
            // Readers that left during the attempt skipped the idle bookkeeping.
            deactivateIfIdle()
            throw failure
        }
        if (!revoked) {
            onWriteThroughCompleted?.invoke(accountHash, trackId, cacheDestination)
        }
        return cacheDestination
    }

    private fun scheduleEarlyMetadataEvaluation() {
        val jobToStart: Job? = synchronized(lock) {
            if (earlyMetadataComplete || isRevoked) return@synchronized null
            pendingEarlyMetadataEval = true
            if (earlyMetadataJob != null) return@synchronized null
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    runEarlyMetadataLoop()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    logIoWarning("MediaCacheSession.runEarlyMetadataLoop", err)
                    synchronized(lock) { earlyMetadataJob = null }
                }
            }
            earlyMetadataJob = job
            job
        }
        jobToStart?.start()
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
                    val estimatedEnd = AudioMetadataHelper.estimateMetadataPrefixEnd(slice, EARLY_METADATA_MAX_BYTES.toInt())?.toLong()
                    if (estimatedEnd != null && estimatedEnd > actualRead.toLong()) {
                        nextEarlyMetadataThreshold = minOf(cap, estimatedEnd)
                    } else if (estimatedEnd != null && estimatedEnd <= actualRead.toLong() && parsed.hasExtractedMetadata) {
                        earlyMetadataComplete = true
                    } else {
                        nextEarlyMetadataThreshold = minOf(EARLY_METADATA_MAX_BYTES, actualRead.toLong() + EARLY_METADATA_STEP_BYTES)
                    }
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
        val (avail, epoch) = synchronized(lock) { availableBytesLocked(fileOffset) to storageEpoch }
        if (avail <= 0L) return 0
        val take = minOf(maxLength.toLong(), avail).toInt()
        val n = readBytesFromStorage(fileOffset, dest, destOffset, take, expectedEpoch = epoch)
        return if (n == OVERSIZED_BLOCK_EVICTED_RETRY) 0 else n
    }

    fun applyUpstreamMetadata(
        newTotal: Long?,
        newSupportsRange: Boolean?,
        incomingValidator: AssetVersionValidator?,
        forceDisableRange: Boolean = false,
        requireConfirmedSameVersion: Boolean = false
    ): Long {
        val waitersToWake = ArrayList<CoroutineWaiter>()
        fun adoptLocked() {
            if (newTotal != null && newTotal > 0L) totalSize = newTotal
            if (forceDisableRange || AssetVersionValidator.isWeakEtag(incomingValidator?.etag)) {
                // RFC 9110 §15.3.7.3 forbids combining ranges here, so later reads stream one continuous response.
                supportsRange = false
                pendingWindowSlices.clear()
                plannedWindow = null
            } else if (newSupportsRange == true) {
                supportsRange = true
            } else if (newSupportsRange == false && supportsRange == null) {
                supportsRange = false
            }
            if (incomingValidator != null) validator = incomingValidator
        }
        fun needsPoolLocked() = !isOversizedBlockPool &&
            shouldUseOversizedBlockPool(fileName, newTotal?.takeIf { it > 0L } ?: totalSize, cacheLimitBytes)

        /** Enough when nothing stored has to go; null asks for a reset under the storage write lock. */
        fun settleLocked(): Long? {
            if (promotion == null) {
                if (isOtherVersionLocked(newTotal, incomingValidator, requireConfirmedSameVersion) || needsPoolLocked()) return null
                adoptLocked()
                takeReadyWaitersLocked(waitersToWake)
            }
            lock.notifyAll()
            return storageEpoch
        }

        var epoch = synchronized(lock) { settleLocked() }
        var otherVersion = false
        if (epoch == null) {
            var counts = false
            var resetSeq: Long? = null
            val wl = storageRwLock.writeLock()
            wl.lock()
            try {
                epoch = synchronized(lock) {
                    // A sibling slice may have done the reset while this one waited for the lock.
                    settleLocked() ?: run {
                        otherVersion = isOtherVersionLocked(newTotal, incomingValidator, requireConfirmedSameVersion)
                        if (needsPoolLocked()) {
                            isOversizedBlockPool = true
                            countsTowardQuota = false
                        }
                        adoptLocked()
                        resetStorageLocked(waitersToWake)
                        if (otherVersion) {
                            validator = incomingValidator
                            resetEarlyMetadataLocked()
                        }
                        counts = countsTowardQuota
                        activityTransitionSeq = nextTransitionSeq()
                        resetSeq = activityTransitionSeq
                        lock.notifyAll()
                        storageEpoch
                    }
                }
                if (resetSeq != null) clearStorageFiles()
            } finally {
                wl.unlock()
            }
            resetSeq?.let {
                cacheManager.syncSessionQuotaReset(trackId, counts, cacheLimitBytes, it, sessionId = sessionId)
            }
        }
        for (w in waitersToWake) w.cont.resume(Unit)
        if (otherVersion) {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "cache",
                op = "version_reset",
                reasonCode = "VERSION_RESET",
                fileExt = CloudTuneDiagLog.safeFileExt(fileName)
            )
        }
        return epoch
    }

    /**
     * RFC 9110 §15.3.7.3: a response that omits or mismatches the known validator may carry another version, and so may
     * a sequential or weak-ETag response that nothing ties to the cached bytes. Such responses are never spliced.
     */
    private fun isOtherVersionLocked(newTotal: Long?, incoming: AssetVersionValidator?, requireConfirmedSameVersion: Boolean): Boolean {
        val known = validator
        val total = totalSize
        if (total != null && newTotal != null && newTotal > 0L && newTotal != total) return true
        if (known != null && !known.matches(incoming)) return true
        val mustConfirm = requireConfirmedSameVersion || AssetVersionValidator.isWeakEtag(incoming?.etag)
        if (!mustConfirm || (intervals.isEmpty && memoryIntervals.isEmpty)) return false
        return known == null || (known.etag == null && known.lastModified == null)
    }

    fun recordDirectStreamChunk(
        bytes: ByteArray,
        offsetInBuf: Int,
        length: Int,
        fileOffset: Long,
        expectedEpoch: Long? = null
    ) {
        writeBytesToStorage(bytes, offsetInBuf, length, fileOffset, expectedEpoch)
        recordTransferredWindowBytes(length.toLong(), fileOffset + length.toLong())
    }

    private fun recordTransferredWindowBytes(count: Long, currentOffset: Long) {
        if (count <= 0L || onStatusUpdate == null) return
        val statusToEmit: TransferStatus? = synchronized(lock) {
            if (isRevoked) return@synchronized null
            val nowNs = System.nanoTime()
            if (lastPublishedStatus != null && emaSpeedBps <= 0.0 && windowBytesTransferred == 0L) {
                // First bytes after an idle gap: do not average the gap into the new speed.
                lastSpeedSampleNs = nowNs
            }
            windowBytesTransferred += count
            val elapsedNs = nowNs - lastSpeedSampleNs
            if (lastPublishedStatus != null && elapsedNs < 200_000_000L) {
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
            ).also { lastPublishedStatus = it }
        }
        if (statusToEmit != null) {
            onStatusUpdate.invoke("stream:$trackId", accountHash, statusToEmit)
        }
    }

    /** Once nothing is downloading, report speed 0 while a reader stays attached, or drop the status entry when idle. */
    private fun publishStatusIfDrained() {
        val callback = onStatusUpdate ?: return
        val status: TransferStatus? = synchronized(lock) {
            val last = lastPublishedStatus
            if (last == null || isRevoked || activeWindowWorkers.isNotEmpty() || inFlightSlices.isNotEmpty() || sequentialFallbackJob != null) return
            emaSpeedBps = 0.0
            windowBytesTransferred = 0L
            if (activeReaderCount <= 0 && !isPrefetching) {
                lastPublishedStatus = null
                null
            } else {
                if (last.bytesPerSecond == 0L) return
                val transferred = if (isOversizedBlockPool) last.transferredBytes else intervals.totalCoveredBytes
                last.copy(bytesPerSecond = 0L, transferredBytes = transferred).also { lastPublishedStatus = it }
            }
        }
        callback.invoke("stream:$trackId", accountHash, status)
    }

    suspend fun ensureMetadataProbed(priority: TransferPriority = TransferPriority.URGENT_PLAYBACK) {
        val known = synchronized(lock) { totalSize != null && supportsRange != null }
        if (known) return

        val probeStartNs = System.nanoTime()
        val deadlineMs = System.currentTimeMillis() + RecoveryRetryPolicy.DEFAULT_STREAM_SLICE_DEADLINE_MS
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            var heldPermit: TransferPriority? = null
            try {
                val opened = openUpstreamWithRefresh(
                    rangeHeader = "bytes=0-0",
                    priority = priority,
                    onPermitChanged = { heldPermit = it }
                )
                var retryAfterMs: Long? = null
                var retryableStatus = false
                var statusToFail: Int? = null
                opened.useWithCancelAbort(isExternallyRevoked = { isSessionRevoked }) { _ ->
                    if (opened.statusCode == 206) {
                        val cr = RangeHeaderValidator.parseContentRange(opened.headers["content-range"])
                        if (cr == null || cr.start != 0L) {
                            throw CloudTuneException("上游 206 Content-Range 响应无效", reasonCode = "BAD_CONTENT_RANGE")
                        }
                        val probeEpoch = applyUpstreamMetadata(
                            newTotal = cr.totalLength ?: opened.totalSize,
                            newSupportsRange = true,
                            incomingValidator = opened.validator
                        )
                        val probeHasWeakEtag = AssetVersionValidator.isWeakEtag(opened.validator?.etag)
                        val one = ByteArray(1)
                        val n = opened.bodyStream.read(one, 0, 1)
                        // RFC 9110 §15.3.7.3: Weak-ETag probes establish metadata only; do NOT expose
                        // byte 0 from the probe response before the live sequential GET establishes a single stream.
                        if (n == 1 && !probeHasWeakEtag) {
                            runCatching { writeBytesToStorage(one, 0, 1, 0L, probeEpoch) }
                        }
                    } else if (opened.statusCode == 200) {
                        val fullLen = opened.headers["content-length"]?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                            ?: opened.totalSize
                        applyUpstreamMetadata(
                            newTotal = fullLen,
                            newSupportsRange = false,
                            incomingValidator = opened.validator,
                            forceDisableRange = true
                        )
                    } else if (opened.statusCode in RecoveryRetryPolicy.RETRYABLE_TRANSIENT_STATUS_CODES) {
                        retryableStatus = true
                        statusToFail = opened.statusCode
                        retryAfterMs = if (opened.statusCode == 429) {
                            RecoveryRetryPolicy.parseRetryAfterMillis(opened.headers)
                        } else null
                    } else {
                        throw CloudTuneException("媒体流探测失败 (HTTP ${opened.statusCode})", httpStatusCode = opened.statusCode)
                    }
                }
                if (!retryableStatus) return
                heldPermit?.let { limiter.release(it); heldPermit = null }
                attempt += 1
                val remMs = deadlineMs - System.currentTimeMillis()
                val waitMs = if (attempt <= 4) {
                    RecoveryRetryPolicy.backoffDelayMillis(
                        attempt = attempt,
                        baseMs = 80L,
                        maxMs = 2_000L,
                        retryAfterMs = retryAfterMs,
                        remainingDeadlineMs = remMs
                    )
                } else null
                if (waitMs != null) {
                    delay(waitMs)
                    continue
                }
                throw CloudTuneException("媒体流探测失败 (HTTP ${statusToFail ?: 503})", httpStatusCode = statusToFail)
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                heldPermit?.let { limiter.release(it); heldPermit = null }
                if (RecoveryRetryPolicy.isTerminalNonRetryableError(err)) {
                    val durMs = ((System.nanoTime() - probeStartNs) / 1_000_000L).coerceAtLeast(0L)
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.WARN,
                        stage = "cache",
                        op = "probe",
                        httpStatus = CloudTuneDiagLog.extractHttpStatus(err),
                        reasonCode = CloudTuneDiagLog.classifyThrowableReason(err),
                        exc = CloudTuneDiagLog.describeExceptionChain(err),
                        durMs = durMs,
                        attempt = attempt + 1,
                        fileExt = CloudTuneDiagLog.safeFileExt(fileName)
                    )
                    throw err
                }
                attempt += 1
                val remMs = deadlineMs - System.currentTimeMillis()
                val waitMs = if (attempt <= 4) {
                    RecoveryRetryPolicy.backoffDelayMillis(
                        attempt = attempt,
                        baseMs = 80L,
                        maxMs = 2_000L,
                        remainingDeadlineMs = remMs
                    )
                } else null
                if (waitMs != null) {
                    if (attempt == 1 && urlRefresher != null) {
                        val staleUrl = synchronized(lock) { remoteUrl }
                        runCatching { refreshRemoteUrlSingleFlight(staleUrl) }
                    }
                    delay(waitMs)
                    continue
                }
                val durMs = ((System.nanoTime() - probeStartNs) / 1_000_000L).coerceAtLeast(0L)
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.WARN,
                    stage = "cache",
                    op = "probe",
                    httpStatus = CloudTuneDiagLog.extractHttpStatus(err),
                    reasonCode = CloudTuneDiagLog.classifyThrowableReason(err),
                    exc = CloudTuneDiagLog.describeExceptionChain(err),
                    durMs = durMs,
                    attempt = attempt,
                    fileExt = CloudTuneDiagLog.safeFileExt(fileName)
                )
                throw err
            } finally {
                heldPermit?.let { limiter.release(it) }
            }
        }
    }

    /**
     * Drives this shared [MediaCacheSession] to full completion & cache promotion (used by `DOWNLOAD_FIRST`
     * so incomplete progress survives restart and hot-fallback to `STREAM_CACHE` reuses 100% of downloaded bytes).
     */
    suspend fun ensureFullyCached(
        priority: TransferPriority = TransferPriority.ACTIVE_STREAM_WINDOW,
        parallelThreads: Int
    ): File {
        synchronized(lock) {
            if (isPromoted) return cacheDestination
            cacheThreads = maxOf(cacheThreads, parallelThreads.coerceIn(1, AccountSettings.MAX_CACHE_THREADS))
        }
        attachReader(0L)
        var cancelled = false
        try {
            ensureMetadataProbed(priority)
            val (total, isOversized) = synchronized(lock) { totalSize to isOversizedBlockPool }
            if (isOversized) {
                throw IOException("超大媒体采用滑动块池，不执行整曲落盘晋升")
            }
            val buf = ByteArray(262_144)
            var cursor = 0L
            while (total == null || cursor < total) {
                currentCoroutineContext().ensureActive()
                if (synchronized(lock) { memoryPassthroughMode }) {
                    throw IOException("磁盘空间不足，无法完成完整缓存下载 (ENOSPC)")
                }
                val n = readThroughSession(cursor, buf, 0, buf.size, total)
                if (synchronized(lock) { memoryPassthroughMode }) {
                    throw IOException("磁盘空间不足，无法完成完整缓存下载 (ENOSPC)")
                }
                if (n <= 0) break
                cursor += n.toLong()
            }
            val promotion = synchronized(lock) {
                if (isRevoked) throw CancellationException("流缓存已取消")
                promoteIfCompleteLocked()
            } ?: throw IOException("共享缓存数据不完整")
            return promotion.await()
        } catch (ce: CancellationException) {
            cancelled = true
            throw ce
        } finally {
            detachReader()
            if (cancelled) {
                deactivateIfIdle()
            }
        }
    }

    private fun dropContradictoryCoverageForOffset(offset: Long, expectedEpoch: Long) {
        val rl = storageRwLock.readLock()
        rl.lock()
        try {
            val actualPayloadLen: Long? = runCatching {
                val ch = synchronized(lock) { if (!isOversizedBlockPool) payloadChannel else null }
                ch?.size()?.coerceAtLeast(0L)
            }.getOrNull()
            synchronized(lock) {
                if (isRevoked || storageEpoch != expectedEpoch) return
                if (promotion != null) {
                    throw IOException("本地缓存文件已截断")
                }
                if (memoryPassthroughMode) {
                    val chunkIdx = offset / MEMORY_CHUNK_BYTES
                    val chunkStart = chunkIdx * MEMORY_CHUNK_BYTES
                    memoryChunks.remove(chunkIdx)
                    memoryChunkAccessSeq.remove(chunkIdx)
                    memoryIntervals.removeRange(chunkStart, chunkStart + MEMORY_CHUNK_BYTES)
                }
                if (isOversizedBlockPool) {
                    val blockIdx = offset / OVERSIZED_BLOCK_BYTES
                    residentBlockAccessSeq.remove(blockIdx)
                    intervals = removeBlockInterval(intervals, blockIdx)
                } else {
                    if (actualPayloadLen != null && actualPayloadLen <= offset) {
                        intervals.clamp(actualPayloadLen)
                    } else {
                        val dropEnd = if (Long.MAX_VALUE - offset < URGENT_SLICE_BYTES) Long.MAX_VALUE else offset + URGENT_SLICE_BYTES
                        intervals.removeRange(offset, dropEnd)
                    }
                }
                plannedWindow = null
                mutationSeq += 1L
                lock.notifyAll()
            }
        } finally {
            rl.unlock()
        }
    }

    fun ensureMetadataProbedBlocking(
        isLeaseRevoked: (() -> Boolean)? = null,
        registerCancelHook: ((() -> Unit) -> (() -> Unit))? = null
    ) {
        val done = CountDownLatch(1)
        val skipProbe = synchronized(lock) {
            if (isRevoked || isLeaseRevoked?.invoke() == true) throw InterruptedIOException("媒体流已取消")
            if (totalSize != null && supportsRange != null) {
                true
            } else {
                blockingProbeLatches.add(done)
                false
            }
        }
        if (skipProbe) return
        val probeErr = arrayOfNulls<Throwable>(1)
        val probeJob = scope.launch {
            try {
                ensureMetadataProbed(TransferPriority.URGENT_PLAYBACK)
            } catch (t: Throwable) {
                probeErr[0] = t
            } finally {
                done.countDown()
            }
        }
        val unregisterHook = registerCancelHook?.invoke {
            probeJob.cancel()
            done.countDown()
        }
        try {
            if (Thread.currentThread().isInterrupted || isSessionRevoked || isLeaseRevoked?.invoke() == true) {
                probeJob.cancel()
                throw InterruptedIOException("媒体流已取消")
            }
            done.await()
        } catch (_: InterruptedException) {
            probeJob.cancel()
            Thread.currentThread().interrupt()
            throw InterruptedIOException("媒体流探测中断")
        } finally {
            unregisterHook?.invoke()
            synchronized(lock) {
                blockingProbeLatches.remove(done)
            }
        }
        if (isSessionRevoked || isLeaseRevoked?.invoke() == true || Thread.currentThread().isInterrupted) {
            probeJob.cancel()
            throw InterruptedIOException("媒体流已取消")
        }
        probeErr[0]?.let { err ->
            if (err is CancellationException) {
                throw InterruptedIOException(err.message ?: "媒体流已取消")
            }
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
        var zeroReadRecoveries = 0
        while (true) {
            var shouldReturnZero = false
            var immediateAvail = 0L
            var readEpoch = 0L
            var supports: Boolean? = null
            var fatalErr: Throwable? = null

            synchronized(lock) {
                if (isRevoked) throw CancellationException("流缓存已撤销")
                playheadOffset = offset
                readEpoch = storageEpoch
                val t = totalSize
                val curAvail = availableBytesLocked(offset)
                if ((t != null && t > 0L && offset >= t) || (t == null && eofReachedForUnknownTotal && curAvail <= 0L)) {
                    shouldReturnZero = true
                    return@synchronized
                }
                immediateAvail = curAvail
                supports = supportsRange
                if (immediateAvail <= 0L) {
                    val err = matchingScopedErrorLocked(offset, consume = true)
                    if (err != null) {
                        fatalErr = err
                    }
                }
            }
            if (shouldReturnZero) return -1
            if (immediateAvail > 0L) {
                val capRem = windowCapEnd?.let { (it - offset).coerceAtLeast(0L) } ?: Long.MAX_VALUE
                val toRead = minOf(maxLength.toLong(), minOf(immediateAvail, capRem)).toInt()
                if (toRead <= 0) return -1
                val actual = readBytesFromStorage(offset, dest, destOffset, toRead, expectedEpoch = readEpoch)
                if (actual == OVERSIZED_BLOCK_EVICTED_RETRY) continue
                if (actual == 0) {
                    val stateChanged = synchronized(lock) {
                        storageEpoch != readEpoch || availableBytesLocked(offset) <= 0L
                    }
                    if (stateChanged) continue
                    zeroReadRecoveries += 1
                    if (zeroReadRecoveries > MAX_ZERO_READ_RECOVERIES) {
                        throw IOException("缓存文件截断读取异常 (offset=$offset)")
                    }
                    dropContradictoryCoverageForOffset(offset, readEpoch)
                    continue
                }
                zeroReadRecoveries = 0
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
                    if (availableBytesLocked(offset) > 0L) {
                        cont.resume(Unit)
                        return@suspendCancellableCoroutine
                    }
                    val t = totalSize
                    if ((t != null && t > 0L && offset >= t) || (t == null && eofReachedForUnknownTotal)) {
                        cont.resume(Unit)
                        return@suspendCancellableCoroutine
                    }
                    val err = matchingScopedErrorLocked(offset, consume = true)
                    if (err != null) {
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
        windowCapEnd: Long? = null,
        isLeaseRevoked: (() -> Boolean)? = null,
        registerCancelHook: ((() -> Unit) -> (() -> Unit))? = null,
        expectedDeliveredEpoch: Long? = null,
        onEpochObserved: ((Long) -> Unit)? = null
    ): Int {
        if (maxLength <= 0) return 0
        var zeroReadRecoveries = 0
        val unregisterHook = registerCancelHook?.invoke {
            synchronized(lock) {
                lock.notifyAll()
            }
        }
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedIOException("播放器读取线程中断")
                }
                if (isLeaseRevoked?.invoke() == true) {
                    throw InterruptedIOException("媒体流令牌已失效")
                }
                var eof = false
                var avail = 0L
                var readEpoch = 0L
                var supports: Boolean? = null
                var fatalErr: Throwable? = null

                synchronized(lock) {
                    if (isRevoked || isLeaseRevoked?.invoke() == true) throw InterruptedIOException("流缓存会话已取消")
                    playheadOffset = offset
                    readEpoch = storageEpoch
                    if (expectedDeliveredEpoch != null && readEpoch != expectedDeliveredEpoch) {
                        throw IOException("媒体资源版本已变更，需重新打开流")
                    }
                    val t = totalSize
                    val curAvail = availableBytesLocked(offset)
                    if ((t != null && t > 0L && offset >= t) || (t == null && eofReachedForUnknownTotal && curAvail <= 0L)) {
                        eof = true
                        return@synchronized
                    }
                    avail = curAvail
                    supports = supportsRange
                    if (avail <= 0L) {
                        val err = matchingScopedErrorLocked(offset, consume = true)
                        if (err != null) {
                            fatalErr = err
                        }
                    }
                }
                if (eof) return -1
                if (avail > 0L) {
                    val capRem = windowCapEnd?.let { (it - offset).coerceAtLeast(0L) } ?: Long.MAX_VALUE
                    val toRead = minOf(maxLength.toLong(), minOf(avail, capRem)).toInt()
                    if (toRead <= 0) return -1
                    val n = readBytesFromStorage(offset, dest, destOffset, toRead, expectedEpoch = readEpoch)
                    if (n == OVERSIZED_BLOCK_EVICTED_RETRY) continue
                    if (n == 0) {
                        val stateChanged = synchronized(lock) {
                            storageEpoch != readEpoch || availableBytesLocked(offset) <= 0L
                        }
                        if (stateChanged) continue
                        zeroReadRecoveries += 1
                        if (zeroReadRecoveries > MAX_ZERO_READ_RECOVERIES) {
                            throw IOException("缓存文件截断读取异常 (offset=$offset)")
                        }
                        dropContradictoryCoverageForOffset(offset, readEpoch)
                        continue
                    }
                    zeroReadRecoveries = 0
                    if (n > 0) {
                        onEpochObserved?.invoke(readEpoch)
                        if (supports == true) {
                            scheduleSlidingWindowIfNeeded(offset + n.toLong(), null)
                        }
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
                        isLeaseRevoked?.invoke() != true &&
                        !isPromoted &&
                        !reachedKnownEnd &&
                        availableBytesLocked(offset) <= 0L &&
                        matchingScopedErrorLocked(offset) == null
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
        } finally {
            unregisterHook?.invoke()
        }
    }

    private fun scheduleUrgentSliceIfNeeded(offset: Long) {
        var promoteCoveredWaiter = false
        val jobToStart: Job? = synchronized(lock) {
            if (isRevoked || isPromoted || supportsRange == false) return@synchronized null
            if (availableBytesLocked(offset) > 0L) return@synchronized null
            val total = totalSize ?: Long.MAX_VALUE
            if (offset >= total) return@synchronized null
            val rawEnd = if (Long.MAX_VALUE - offset < URGENT_SLICE_BYTES) total else minOf(total, offset + URGENT_SLICE_BYTES)
            val coveredRef = if (memoryPassthroughMode) memoryIntervals else intervals
            val firstMissing = coveredRef.missingRanges(offset, rawEnd).firstOrNull() ?: return@synchronized null
            val covered = inFlightSlices.keys.any { it.start <= firstMissing.start && it.endExclusive > firstMissing.start }
            if (covered) {
                promoteCoveredWaiter = true
                return@synchronized null
            }
            pendingWindowSlices.removeAll { it.start >= firstMissing.start && it.endExclusive <= firstMissing.endExclusive }
            nextWorkerToken += 1L
            val token = nextWorkerToken
            val job = scope.launch(start = CoroutineStart.LAZY) {
                runRangeSlice(firstMissing, TransferPriority.URGENT_PLAYBACK, sliceToken = token, removeOnExit = true)
            }
            inFlightSliceTokens[firstMissing] = token
            inFlightSlices[firstMissing] = job
            job
        }
        if (promoteCoveredWaiter) {
            limiter.promoteSingleWaiter(ownerKey(), TransferPriority.URGENT_PLAYBACK)
        }
        jobToStart?.start()
    }

    private fun scheduleSlidingWindowIfNeeded(cursor: Long, priorityOverride: TransferPriority?) {
        val jobsToStart = ArrayList<Job>()

        synchronized(lock) {
            if (isRevoked || isPromoted || supportsRange != true) return
            if (matchingScopedErrorLocked(cursor, consume = false) != null) return
            val total = totalSize ?: return
            if (activeReaderCount <= 0 && !isPrefetching) return
            if (windowPausedAtOffset >= 0L) {
                if (kotlin.math.abs(cursor - windowPausedAtOffset) < WINDOW_SLICE_BYTES) return
                windowPausedAtOffset = -1L
            }
            // Once a song is on disk from the playhead to its end, fetch the holes a seek jumped over so it can be promoted.
            val fillsSeekHoles = !isOversizedBlockPool && !memoryPassthroughMode &&
                Cloud189Protocol.isAudioFile(fileName) && intervals.contains(cursor, total)
            if (total < MULTI_CONNECTION_THRESHOLD_BYTES && !fillsSeekHoles) return

            if (!tailWarmupScheduled && !memoryPassthroughMode && isSeekTableTailContainer(fileName) && total >= 2L * WINDOW_SLICE_BYTES) {
                tailWarmupScheduled = true
                val tailStart = (total - SEEK_TAIL_WARMUP_BYTES).coerceAtLeast(0L)
                if (!intervals.contains(tailStart, total)) {
                    val lastSpan = intervals.missingRanges(tailStart, total).lastOrNull()
                    if (lastSpan != null && inFlightSlices.keys.none { it.start <= lastSpan.start && it.endExclusive >= lastSpan.endExclusive }) {
                        val tailPrio = if (activeReaderCount > 0) {
                            TransferPriority.URGENT_PLAYBACK
                        } else {
                            priorityOverride ?: TransferPriority.NEXT_TRACK_PREFETCH
                        }
                        nextWorkerToken += 1L
                        val token = nextWorkerToken
                        val tailJob = scope.launch(start = CoroutineStart.LAZY) {
                            runRangeSlice(
                                lastSpan,
                                tailPrio,
                                sliceToken = token,
                                removeOnExit = true,
                                ownerKeyOverride = tailOwnerKey()
                            )
                        }
                        inFlightSliceTokens[lastSpan] = token
                        inFlightSlices[lastSpan] = tailJob
                        jobsToStart.add(tailJob)
                    }
                }
            }

            // The window end moves in whole slices, so steady playback fetches 1 MiB at a time instead of
            // issuing one tiny request per read.
            val cursorSlice = cursor / WINDOW_SLICE_BYTES
            val windowStart = if (fillsSeekHoles) 0L else cursor
            val windowEnd: Long = if (fillsSeekHoles) {
                total
            } else if (memoryPassthroughMode) {
                minOf(total, cursorSlice * WINDOW_SLICE_BYTES + MEMORY_WINDOW_BYTES)
            } else if (isOversizedBlockPool) {
                val cursorBlock = cursor / OVERSIZED_BLOCK_BYTES
                minOf(total, (cursorBlock + OVERSIZED_VIDEO_WINDOW_BLOCKS) * OVERSIZED_BLOCK_BYTES)
            } else {
                val baseWindow = if (Cloud189Protocol.isVideoFile(fileName)) VIDEO_WINDOW_BYTES else AUDIO_WINDOW_BYTES
                val alignedEnd = cursorSlice * WINDOW_SLICE_BYTES + baseWindow
                if (total - alignedEnd <= TAIL_EXTEND_THRESHOLD_BYTES) total else alignedEnd
            }
            if (windowEnd > windowStart) {
                val coveredRef = if (memoryPassthroughMode) memoryIntervals else intervals
                if (coveredRef.contains(windowStart, windowEnd)) {
                    pendingWindowSlices.clear()
                    return@synchronized
                }
                val nonWindowInFlight = (inFlightSlices.size - activeWindowWorkers.size).coerceAtLeast(0)
                val maxWorkers = (cacheThreads.coerceIn(1, AccountSettings.MAX_CACHE_THREADS) - nonWindowInFlight).coerceAtLeast(0)
                val effectivePrio = priorityOverride ?: if (activeReaderCount > 0) {
                    TransferPriority.ACTIVE_STREAM_WINDOW
                } else {
                    TransferPriority.NEXT_TRACK_PREFETCH
                }
                val plan = WindowPlan(cursorSlice = if (fillsSeekHoles) -1L else cursorSlice, end = windowEnd)
                if (plan != plannedWindow) {
                    plannedWindow = plan
                    val effectiveCovered = coveredRef.copy()
                    for (inflight in inFlightSlices.keys) {
                        effectiveCovered.insert(inflight.start, inflight.endExclusive)
                    }
                    val missing = effectiveCovered.missingRanges(windowStart, windowEnd)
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
                }
                while (activeWindowWorkers.size < maxWorkers && pendingWindowSlices.isNotEmpty()) {
                    nextWindowWorkerId += 1
                    val wid = nextWindowWorkerId
                    val wJob = scope.launch(start = CoroutineStart.LAZY) {
                        runWindowWorkerLoop(wid, effectivePrio)
                    }
                    activeWindowWorkers[wid] = wJob
                    jobsToStart.add(wJob)
                }
            }
        }

        for (j in jobsToStart) {
            j.start()
        }
    }

    private suspend fun runWindowWorkerLoop(workerId: Int, defaultPriority: TransferPriority) {
        try {
            while (true) {
                val claimed: Triple<ByteInterval, TransferPriority, Long>? = synchronized(lock) {
                    if (isRevoked || isPromoted || supportsRange != true) return@synchronized null
                    if (activeReaderCount <= 0 && !isPrefetching) {
                        pendingWindowSlices.clear()
                        return@synchronized null
                    }
                    val selfJob = activeWindowWorkers[workerId] ?: return@synchronized null
                    val coveredRef = if (memoryPassthroughMode) memoryIntervals else intervals
                    while (pendingWindowSlices.isNotEmpty()) {
                        val next = pendingWindowSlices.removeFirst()
                        if (coveredRef.contains(next.start, next.endExclusive)) continue
                        val prio = if (activeReaderCount > 0) TransferPriority.ACTIVE_STREAM_WINDOW else defaultPriority
                        nextWorkerToken += 1L
                        val token = nextWorkerToken
                        inFlightSliceTokens[next] = token
                        inFlightSlices[next] = selfJob
                        return@synchronized Triple(next, prio, token)
                    }
                    null
                }
                val (slice, prio, token) = claimed ?: break
                if (!runRangeSlice(slice, prio, sliceToken = token, removeOnExit = true)) break
                val head = synchronized(lock) { if (activeReaderCount > 0) playheadOffset else -1L }
                if (head >= 0L) {
                    scheduleSlidingWindowIfNeeded(head, null)
                }
                yield()
            }
        } finally {
            val idleToWake = ArrayList<CompletableDeferred<Unit>>()
            synchronized(lock) {
                activeWindowWorkers.remove(workerId)
                idleToWake.addAll(drainIdleWaitersLocked())
                lock.notifyAll()
            }
            for (w in idleToWake) w.complete(Unit)
            publishStatusIfDrained()
        }
    }

    /** Returns false when the slice gave up, so its window worker stops instead of replanning the same gap. */
    private suspend fun runRangeSlice(
        slice: ByteInterval,
        priority: TransferPriority,
        sliceToken: Long,
        removeOnExit: Boolean,
        ownerKeyOverride: String? = null
    ): Boolean {
        val buf = ByteArray(131_072)
        val sliceStartNs = System.nanoTime()
        var sliceDeadlineMs = System.currentTimeMillis() + RecoveryRetryPolicy.DEFAULT_STREAM_SLICE_DEADLINE_MS
        var sliceFailed = false

        fun giveUp(err: Throwable) {
            sliceFailed = true
            synchronized(lock) {
                pendingWindowSlices.clear()
                plannedWindow = null
                windowPausedAtOffset = playheadOffset
                // Read-ahead the reader is not waiting on leaves no error behind; an urgent slice refetches it on arrival.
                val isReadAhead = priority != TransferPriority.URGENT_PLAYBACK || ownerKeyOverride != null
                val playheadWaiting = playheadOffset >= slice.start && playheadOffset < slice.endExclusive &&
                    availableBytesLocked(playheadOffset) <= 0L
                if (!isReadAhead || playheadWaiting) {
                    recordScopedWorkerErrorLocked(err, slice, storageEpoch)
                }
                lock.notifyAll()
            }
        }

        try {
            var cursor = slice.start
            val targetEndExclusive = slice.endExclusive
            var attempt = 0
            var epochResetCount = 0

            while (cursor < targetEndExclusive) {
                val skipAvail: Long? = synchronized(lock) {
                    if (isRevoked || isPromoted) null else availableBytesLocked(cursor)
                }
                if (skipAvail == null) return true
                if (skipAvail > 0L) {
                    cursor = minOf(targetEndExclusive, cursor + skipAvail)
                    if (cursor >= targetEndExclusive) return true
                }

                val knownTotal = synchronized(lock) { totalSize }
                val endInclusive = if (knownTotal != null && knownTotal > 0L) {
                    minOf(targetEndExclusive, knownTotal) - 1L
                } else {
                    targetEndExclusive - 1L
                }
                if (cursor > endInclusive) return true
                val rangeSpec = ParsedByteRange(cursor, endInclusive).headerValue

                try {
                    var heldPermit: TransferPriority? = null
                    var retryAfter429Ms: Long? = null
                    var hit429 = false
                    try {
                        val opened = openUpstreamWithRefresh(
                            rangeHeader = rangeSpec,
                            priority = priority,
                            ownerKeyOverride = ownerKeyOverride,
                            onPermitChanged = { heldPermit = it }
                        )
                        val finishedSlice = opened.useWithCancelAbort(isExternallyRevoked = { isSessionRevoked }) { abortedFlag ->
                            if (opened.statusCode == 200 && cursor == 0L) {
                                val expectedFullLen = opened.headers["content-length"]?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
                                    ?: opened.totalSize
                                val streamEpoch = applyUpstreamMetadata(
                                    newTotal = expectedFullLen,
                                    newSupportsRange = false,
                                    incomingValidator = opened.validator,
                                    forceDisableRange = true,
                                    requireConfirmedSameVersion = true
                                )
                                var seqOff = 0L
                                var stoppedEarly = false
                                while (!isSessionRevoked && !abortedFlag.get() && currentCoroutineContext().isActive) {
                                    val n = opened.bodyStream.read(buf)
                                    if (isSessionRevoked || abortedFlag.get() || !currentCoroutineContext().isActive) {
                                        stoppedEarly = true
                                        break
                                    }
                                    if (n < 0) break
                                    if (n == 0) continue
                                    recordDirectStreamChunk(buf, 0, n, seqOff, streamEpoch)
                                    seqOff += n.toLong()
                                    sliceDeadlineMs = System.currentTimeMillis() + RecoveryRetryPolicy.DEFAULT_STREAM_SLICE_DEADLINE_MS
                                }
                                currentCoroutineContext().ensureActive()
                                if (!stoppedEarly && !isSessionRevoked && !abortedFlag.get() && currentCoroutineContext().isActive) {
                                    if (expectedFullLen != null && seqOff < expectedFullLen) {
                                        throw IOException("无 Range 顺序流提前 EOF ($seqOff / $expectedFullLen)")
                                    }
                                    finalizeUnknownLengthStreamAtEof(seqOff, streamEpoch)
                                }
                                return@useWithCancelAbort true
                            }

                            if (opened.statusCode == 429) {
                                hit429 = true
                                retryAfter429Ms = RecoveryRetryPolicy.parseRetryAfterMillis(opened.headers)
                                return@useWithCancelAbort false
                            }

                            val rawContentRange = Cloud189Protocol.headerValue(opened.headers, "content-range")
                            if (opened.statusCode == 416) {
                                val completeLen = RangeHeaderValidator.parseUnsatisfiableTotalLength(rawContentRange)
                                if (completeLen != null && cursor >= completeLen) {
                                    if (completeLen > 0L) {
                                        val alreadyAtSameSizeNoValidator = opened.validator == null && synchronized(lock) {
                                            totalSize == completeLen
                                        }
                                        if (alreadyAtSameSizeNoValidator) {
                                            val waitersToWake = ArrayList<CoroutineWaiter>()
                                            synchronized(lock) {
                                                takeReadyWaitersLocked(waitersToWake)
                                                lock.notifyAll()
                                            }
                                            for (w in waitersToWake) {
                                                w.cont.resume(Unit)
                                            }
                                        } else {
                                            applyUpstreamMetadata(
                                                newTotal = completeLen,
                                                newSupportsRange = null,
                                                incomingValidator = opened.validator
                                            )
                                        }
                                        return@useWithCancelAbort true
                                    } else {
                                        val epochIfUnknown = synchronized(lock) {
                                            if (totalSize == null) storageEpoch else null
                                        }
                                        if (epochIfUnknown != null) {
                                            finalizeUnknownLengthStreamAtEof(0L, epochIfUnknown)
                                            return@useWithCancelAbort true
                                        }
                                    }
                                }
                            }

                            RangeHeaderValidator.validateResumeResponse(
                                expectedStartOffset = cursor,
                                statusCode = opened.statusCode,
                                contentRangeHeader = rawContentRange
                            )
                            val cr = RangeHeaderValidator.parseContentRange(rawContentRange)
                            val streamEpoch = applyUpstreamMetadata(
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
                            while (!isSessionRevoked && !abortedFlag.get() && currentCoroutineContext().isActive && cursor < clampedStopExclusive) {
                                val maxTake = minOf(buf.size.toLong(), clampedStopExclusive - cursor).toInt()
                                val n = opened.bodyStream.read(buf, 0, maxTake)
                                if (isSessionRevoked || abortedFlag.get() || !currentCoroutineContext().isActive) break
                                if (n < 0) break
                                if (n == 0) continue
                                recordDirectStreamChunk(buf, 0, n, cursor, streamEpoch)
                                cursor += n.toLong()
                                readThisOpen += n.toLong()
                                attempt = 0
                                sliceDeadlineMs = System.currentTimeMillis() + RecoveryRetryPolicy.DEFAULT_STREAM_SLICE_DEADLINE_MS
                                synchronized(lock) {
                                    clearScopedErrorsOverlappingLocked(streamEpoch, slice.start, cursor)
                                }
                            }
                            currentCoroutineContext().ensureActive()
                            if (cursor >= targetEndExclusive) return@useWithCancelAbort true
                            if (!isSessionRevoked && readThisOpen == 0L) {
                                throw IOException("流式分片提前 EOF")
                            }
                            false
                        }
                        if (finishedSlice) return true
                    } finally {
                        heldPermit?.let { limiter.release(it) }
                    }
                    if (hit429) {
                        attempt += 1
                        val remMs = sliceDeadlineMs - System.currentTimeMillis()
                        val waitMs = if (attempt <= 4) {
                            RecoveryRetryPolicy.backoffDelayMillis(
                                attempt = attempt,
                                baseMs = 120L,
                                maxMs = 4_000L,
                                retryAfterMs = retryAfter429Ms,
                                remainingDeadlineMs = remMs
                            )
                        } else null
                        if (waitMs != null) {
                            delay(waitMs)
                            continue
                        }
                        throw CloudTuneException("上游限流 (HTTP 429)", httpStatusCode = 429)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (stale: StaleStorageEpochException) {
                    epochResetCount += 1
                    if (epochResetCount > 4) {
                        val durMs = ((System.nanoTime() - sliceStartNs) / 1_000_000L).coerceAtLeast(0L)
                        CloudTuneDiagLog.record(
                            level = CloudTuneDiagLog.Level.WARN,
                            stage = "cache",
                            op = "slice_read",
                            reasonCode = "STALE_EPOCH",
                            exc = CloudTuneDiagLog.describeExceptionChain(stale),
                            durMs = durMs,
                            attempt = epochResetCount,
                            fileExt = CloudTuneDiagLog.safeFileExt(fileName)
                        )
                        giveUp(stale)
                        return false
                    }
                    cursor = slice.start
                    continue
                } catch (err: Throwable) {
                    val isTerminal = RecoveryRetryPolicy.isTerminalNonRetryableError(err)
                    attempt += 1
                    val remMs = sliceDeadlineMs - System.currentTimeMillis()
                    if (isTerminal || attempt > 4 || remMs <= 0L) {
                        val durMs = ((System.nanoTime() - sliceStartNs) / 1_000_000L).coerceAtLeast(0L)
                        CloudTuneDiagLog.record(
                            level = CloudTuneDiagLog.Level.WARN,
                            stage = "cache",
                            op = "slice_read",
                            httpStatus = CloudTuneDiagLog.extractHttpStatus(err),
                            reasonCode = CloudTuneDiagLog.classifyThrowableReason(err),
                            exc = CloudTuneDiagLog.describeExceptionChain(err),
                            durMs = durMs,
                            attempt = attempt,
                            fileExt = CloudTuneDiagLog.safeFileExt(fileName)
                        )
                        giveUp(err)
                        return false
                    }
                    if (attempt == 2 && urlRefresher != null) {
                        val staleUrl = synchronized(lock) { remoteUrl }
                        runCatching { refreshRemoteUrlSingleFlight(staleUrl) }
                    }
                    val waitMs = RecoveryRetryPolicy.backoffDelayMillis(
                        attempt = attempt,
                        baseMs = 60L,
                        maxMs = 2_000L,
                        remainingDeadlineMs = remMs
                    ) ?: 60L
                    delay(waitMs)
                }
            }
            return true
        } finally {
            if (removeOnExit) {
                val waitersToFail = ArrayList<Pair<CoroutineWaiter, Throwable>>()
                val idleToWake = ArrayList<CompletableDeferred<Unit>>()
                val retryWaiters = ArrayList<CoroutineWaiter>()
                var headForWindowRefill = -1L
                synchronized(lock) {
                    if (inFlightSliceTokens[slice] != sliceToken) return@synchronized
                    inFlightSliceTokens.remove(slice)
                    inFlightSlices.remove(slice)
                    if (!sliceFailed && priority == TransferPriority.URGENT_PLAYBACK &&
                        !isRevoked && !isPromoted && supportsRange == true && (activeReaderCount > 0 || isPrefetching)
                    ) {
                        windowPausedAtOffset = -1L
                        headForWindowRefill = playheadOffset
                    }
                    idleToWake.addAll(drainIdleWaitersLocked())
                    if (!isRevoked && !isPromoted && coroutineWaiters.isNotEmpty()) {
                        // Only fail parked waiters whose offset matches this scoped error & epoch!
                        val iter = coroutineWaiters.entries.iterator()
                        while (iter.hasNext()) {
                            val w = iter.next().value
                            val scopedErr = matchingScopedErrorLocked(w.offset)
                            if (scopedErr != null) {
                                waitersToFail.add(w to scopedErr)
                                iter.remove()
                            } else if (w.offset >= slice.start &&
                                w.offset < slice.endExclusive &&
                                availableBytesLocked(w.offset) <= 0L &&
                                inFlightSlices.keys.none { it.start <= w.offset && it.endExclusive > w.offset }
                            ) {
                                retryWaiters.add(w)
                                iter.remove()
                            }
                        }
                    }
                    lock.notifyAll()
                }
                for (w in idleToWake) w.complete(Unit)
                for ((w, errObj) in waitersToFail) {
                    val ioErr = IOException(errObj.message ?: "流缓存异常", errObj)
                    w.cont.resumeWithException(ioErr)
                }
                for (w in retryWaiters) {
                    w.cont.resume(Unit)
                }
                if (headForWindowRefill >= 0L) {
                    scheduleSlidingWindowIfNeeded(headForWindowRefill, null)
                }
                publishStatusIfDrained()
            }
        }
    }

    fun finalizeDirectStreamAtEof(finalBytes: Long, expectedEpoch: Long?) {
        finalizeUnknownLengthStreamAtEof(finalBytes, expectedEpoch)
    }

    private fun finalizeUnknownLengthStreamAtEof(finalBytes: Long, expectedEpoch: Long? = null) {
        val waitersToWake = ArrayList<CoroutineWaiter>()
        synchronized(lock) {
            if (isRevoked) return
            if (expectedEpoch != null && storageEpoch != expectedEpoch) return
            if (totalSize == null) {
                if (finalBytes > 0L) totalSize = finalBytes else eofReachedForUnknownTotal = true
            }
            promoteIfCompleteLocked()
            takeReadyWaitersLocked(waitersToWake)
            lock.notifyAll()
        }
        for (w in waitersToWake) {
            w.cont.resume(Unit)
        }
    }

    private fun ensureSequentialFallbackRunning() {
        val staleRangeJobs = ArrayList<Job>()
        val jobToStart: Job? = synchronized(lock) {
            if (isRevoked || isPromoted || sequentialFallbackJob != null) return@synchronized null
            stopRangeWorkLocked(staleRangeJobs)
            nextWorkerToken += 1L
            val token = nextWorkerToken
            val job = scope.launch(start = CoroutineStart.LAZY) {
                runSequentialFallback(token)
            }
            sequentialFallbackToken = token
            sequentialFallbackJob = job
            job
        }
        for (j in staleRangeJobs) j.cancel()
        jobToStart?.start()
    }

    private suspend fun runSequentialFallback(fallbackToken: Long) {
        val buf = ByteArray(65_536)
        val fallbackStartNs = System.nanoTime()
        var deadlineMs = System.currentTimeMillis() + RecoveryRetryPolicy.DEFAULT_STREAM_SLICE_DEADLINE_MS
        var attempt = 0
        try {
            while (currentCoroutineContext().isActive && !isSessionRevoked) {
                var heldPermit: TransferPriority? = null
                try {
                    val opened = openUpstreamWithRefresh(
                        rangeHeader = null,
                        priority = TransferPriority.URGENT_PLAYBACK,
                        onPermitChanged = { heldPermit = it }
                    )
                    var retryAfterMs: Long? = null
                    var retryableStatus = false
                    var statusCodeToFail = 0
                    opened.useWithCancelAbort(isExternallyRevoked = { isSessionRevoked }) { abortedFlag ->
                        if (opened.statusCode in RecoveryRetryPolicy.RETRYABLE_TRANSIENT_STATUS_CODES) {
                            retryableStatus = true
                            statusCodeToFail = opened.statusCode
                            retryAfterMs = if (opened.statusCode == 429) {
                                RecoveryRetryPolicy.parseRetryAfterMillis(opened.headers)
                            } else null
                            return@useWithCancelAbort
                        }
                        if (opened.statusCode !in 200..299) {
                            throw CloudTuneException("顺序回退流失败 (HTTP ${opened.statusCode})", httpStatusCode = opened.statusCode)
                        }
                        val expectedFullLen = opened.headers["content-length"]?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
                            ?: opened.totalSize
                        val streamEpoch = applyUpstreamMetadata(
                            newTotal = expectedFullLen,
                            newSupportsRange = false,
                            incomingValidator = opened.validator,
                            forceDisableRange = true,
                            requireConfirmedSameVersion = true
                        )
                        var seqCursor = 0L
                        var stoppedEarly = false
                        while (!isSessionRevoked && !abortedFlag.get() && currentCoroutineContext().isActive) {
                            val pauseSignal: CompletableDeferred<Unit>? = synchronized(lock) {
                                if (!isRevoked &&
                                    isOversizedBlockPool &&
                                    activeReaderCount <= 0 &&
                                    !isPrefetching &&
                                    sequentialIdleGraceJob != null
                                ) {
                                    sequentialGraceResumeSignal ?: CompletableDeferred<Unit>().also {
                                        sequentialGraceResumeSignal = it
                                    }
                                } else {
                                    null
                                }
                            }
                            if (pauseSignal != null) {
                                pauseSignal.await()
                                continue
                            }
                            val n = opened.bodyStream.read(buf)
                            if (isSessionRevoked || abortedFlag.get() || !currentCoroutineContext().isActive) {
                                stoppedEarly = true
                                break
                            }
                            if (n < 0) break
                            if (n == 0) continue
                            recordDirectStreamChunk(buf, 0, n, seqCursor, streamEpoch)
                            seqCursor += n.toLong()
                            deadlineMs = System.currentTimeMillis() + RecoveryRetryPolicy.DEFAULT_STREAM_SLICE_DEADLINE_MS
                        }
                        currentCoroutineContext().ensureActive()
                        if (!stoppedEarly && !isSessionRevoked && !abortedFlag.get() && currentCoroutineContext().isActive) {
                            if (expectedFullLen != null && seqCursor < expectedFullLen) {
                                throw IOException("顺序回退流提前 EOF ($seqCursor / $expectedFullLen)")
                            }
                            finalizeUnknownLengthStreamAtEof(seqCursor, streamEpoch)
                        }
                    }
                    if (!retryableStatus) return
                    heldPermit?.let { limiter.release(it); heldPermit = null }
                    attempt += 1
                    val remMs = deadlineMs - System.currentTimeMillis()
                    val waitMs = if (attempt <= 3) {
                        RecoveryRetryPolicy.backoffDelayMillis(
                            attempt = attempt,
                            baseMs = 100L,
                            maxMs = 2_500L,
                            retryAfterMs = retryAfterMs,
                            remainingDeadlineMs = remMs
                        )
                    } else null
                    if (waitMs != null) {
                        delay(waitMs)
                        continue
                    }
                    throw CloudTuneException("顺序回退流失败 (HTTP $statusCodeToFail)", httpStatusCode = statusCodeToFail)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (stale: StaleStorageEpochException) {
                    val durMs = ((System.nanoTime() - fallbackStartNs) / 1_000_000L).coerceAtLeast(0L)
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.WARN,
                        stage = "cache",
                        op = "slice_read",
                        reasonCode = "STALE_EPOCH",
                        exc = CloudTuneDiagLog.describeExceptionChain(stale),
                        durMs = durMs,
                        fileExt = CloudTuneDiagLog.safeFileExt(fileName)
                    )
                    return
                } catch (t: Throwable) {
                    heldPermit?.let { limiter.release(it); heldPermit = null }
                    val isTerminal = RecoveryRetryPolicy.isTerminalNonRetryableError(t)
                    attempt += 1
                    val remMs = deadlineMs - System.currentTimeMillis()
                    val waitMs = if (!isTerminal && attempt <= 3) {
                        RecoveryRetryPolicy.backoffDelayMillis(
                            attempt = attempt,
                            baseMs = 100L,
                            maxMs = 2_500L,
                            remainingDeadlineMs = remMs
                        )
                    } else null
                    if (waitMs != null) {
                        if (attempt == 1 && urlRefresher != null) {
                            val staleUrl = synchronized(lock) { remoteUrl }
                            runCatching { refreshRemoteUrlSingleFlight(staleUrl) }
                        }
                        delay(waitMs)
                        continue
                    }
                    val durMs = ((System.nanoTime() - fallbackStartNs) / 1_000_000L).coerceAtLeast(0L)
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.WARN,
                        stage = "cache",
                        op = "slice_read",
                        httpStatus = CloudTuneDiagLog.extractHttpStatus(t),
                        reasonCode = CloudTuneDiagLog.classifyThrowableReason(t),
                        exc = CloudTuneDiagLog.describeExceptionChain(t),
                        durMs = durMs,
                        attempt = attempt,
                        fileExt = CloudTuneDiagLog.safeFileExt(fileName)
                    )
                    synchronized(lock) {
                        recordScopedWorkerErrorLocked(t, null, storageEpoch)
                        lock.notifyAll()
                    }
                    return
                } finally {
                    heldPermit?.let { limiter.release(it) }
                }
            }
        } finally {
            var waitersToFail: List<CoroutineWaiter> = emptyList()
            var waitersToWake: List<CoroutineWaiter> = emptyList()
            val idleToWake = ArrayList<CompletableDeferred<Unit>>()
            var failErr: Throwable? = null
            var ended = false
            synchronized(lock) {
                if (sequentialFallbackToken == fallbackToken) {
                    ended = true
                    sequentialFallbackToken = 0L
                    sequentialFallbackJob = null
                    sequentialGraceResumeSignal?.complete(Unit)
                    sequentialGraceResumeSignal = null
                    idleToWake.addAll(drainIdleWaitersLocked())
                    val curErr = scopedWorkerErrors.lastOrNull { it.epoch == storageEpoch && it.range == null }
                    if (curErr != null) {
                        failErr = curErr.error
                        waitersToFail = coroutineWaiters.values.toList()
                        coroutineWaiters.clear()
                    } else if (coroutineWaiters.isNotEmpty()) {
                        waitersToWake = coroutineWaiters.values.toList()
                        coroutineWaiters.clear()
                    }
                    lock.notifyAll()
                }
            }
            for (w in idleToWake) w.complete(Unit)
            val errObj = failErr
            if (errObj != null) {
                val ioErr = IOException(errObj.message ?: "顺序流失败", errObj)
                for (w in waitersToFail) {
                    w.cont.resumeWithException(ioErr)
                }
            } else {
                for (w in waitersToWake) {
                    w.cont.resume(Unit)
                }
            }
            if (ended) settleIfIdle()
            publishStatusIfDrained()
        }
    }

    suspend fun openUpstreamWithRefresh(
        rangeHeader: String?,
        priority: TransferPriority,
        ownerKeyOverride: String? = null,
        onPermitChanged: (TransferPriority?) -> Unit
    ): OpenedUpstreamStream {
        val effectiveOwner = ownerKeyOverride ?: ownerKey()
        var currentUrl = synchronized(lock) { remoteUrl }
        // Proactively refresh near-expired signed CDN URLs BEFORE issuing a doomed slice request!
        if (urlRefresher != null && Cloud189Protocol.isLinkNearExpiry(currentUrl)) {
            currentUrl = refreshRemoteUrlSingleFlight(currentUrl)
        }
        var localPermit: TransferPriority? = limiter.acquire(priority = priority, ownerKey = effectiveOwner)
        onPermitChanged(localPermit)
        try {
            val initial = opener.openWithCancelAbort(currentUrl, rangeHeader)

            if (RecoveryRetryPolicy.shouldTriggerUrlRefresh(initial.statusCode) && urlRefresher != null) {
                val failedUrl = currentUrl
                synchronized(lock) {
                    lastFailedUpstreamUrlValue = failedUrl
                }
                initial.abortImmediately()
                // Release permit BEFORE awaiting single-flight URL refresh to prevent multi-slice deadlock!
                localPermit?.let { limiter.release(it) }
                localPermit = null
                onPermitChanged(null)
                val refreshed = refreshRemoteUrlSingleFlight(failedUrl)
                currentUrl = refreshed
                val g2 = limiter.acquire(priority = priority, ownerKey = effectiveOwner)
                localPermit = g2
                onPermitChanged(g2)
                val reopened = opener.openWithCancelAbort(refreshed, rangeHeader)
                val finalUrl = reopened.finalUrl
                if (reopened.statusCode in 200..299) {
                    var updatedEdge = false
                    synchronized(lock) {
                        lastFailedUpstreamUrlValue = null
                        if (!isRevoked && !finalUrl.isNullOrEmpty() && finalUrl != currentUrl && remoteUrl == currentUrl) {
                            remoteUrl = finalUrl
                            updatedEdge = true
                        }
                    }
                    if (updatedEdge && !finalUrl.isNullOrEmpty()) {
                        onEdgeUrlResolved?.invoke(trackId, finalUrl)
                    }
                } else {
                    synchronized(lock) {
                        lastFailedUpstreamUrlValue = currentUrl
                    }
                }
                return reopened
            }

            val finalUrl = initial.finalUrl
            if (initial.statusCode in 200..299) {
                var updatedEdge = false
                synchronized(lock) {
                    lastFailedUpstreamUrlValue = null
                    if (!isRevoked && !finalUrl.isNullOrEmpty() && finalUrl != currentUrl && remoteUrl == currentUrl) {
                        remoteUrl = finalUrl
                        updatedEdge = true
                    }
                }
                if (updatedEdge && !finalUrl.isNullOrEmpty()) {
                    onEdgeUrlResolved?.invoke(trackId, finalUrl)
                }
            } else {
                synchronized(lock) {
                    lastFailedUpstreamUrlValue = currentUrl
                }
            }
            return initial
        } catch (t: Throwable) {
            if (t !is CancellationException) {
                synchronized(lock) {
                    lastFailedUpstreamUrlValue = currentUrl
                }
            }
            localPermit?.let {
                limiter.release(it)
                localPermit = null
                onPermitChanged(null)
            }
            throw t
        }
    }

    /** Slices failing on the same link share one refresh; whoever arrives later finds the link already replaced. */
    internal suspend fun refreshRemoteUrlSingleFlight(failedUrl: String): String {
        val refresher = urlRefresher ?: return failedUrl
        val refresh = synchronized(lock) {
            if (isRevoked) throw CancellationException("流缓存会话已取消")
            if (remoteUrl != failedUrl) return remoteUrl
            urlRefresh?.takeIf { it.failedUrl == failedUrl && it.result.isActive }
                ?: UrlRefresh(failedUrl, scope.async {
                    val fresh = refresher.invoke(trackId, failedUrl)
                    synchronized(lock) {
                        if (remoteUrl == failedUrl) remoteUrl = fresh
                        remoteUrl
                    }
                }).also { urlRefresh = it }
        }
        return refresh.result.await()
    }

    companion object {
        private val globalTransitionSeq = java.util.concurrent.atomic.AtomicLong(0L)
        private fun nextTransitionSeq(): Long = globalTransitionSeq.incrementAndGet()

        const val MULTI_CONNECTION_THRESHOLD_BYTES = 1_048_576L
        const val URGENT_SLICE_BYTES = 524_288L
        const val WINDOW_SLICE_BYTES = 1_048_576L
        const val AUDIO_WINDOW_BYTES = 16L * 1024L * 1024L
        const val VIDEO_WINDOW_BYTES = 32L * 1024L * 1024L
        const val TAIL_EXTEND_THRESHOLD_BYTES = 8L * 1024L * 1024L
        const val SEEK_TAIL_WARMUP_BYTES = 262_144L
        const val OVERSIZED_BLOCK_BYTES = 4L * 1024L * 1024L
        const val OVERSIZED_MAX_RESIDENT_BLOCKS = 8
        const val MAX_OPEN_OVERSIZED_CHANNELS = 8
        const val DEFAULT_OVERSIZED_IDLE_GRACE_MS = 5_000L
        const val DEFAULT_SEQUENTIAL_IDLE_GRACE_MS = 2_000L
        private const val MAX_SCOPED_WORKER_ERRORS = 8
        private const val MAX_ZERO_READ_RECOVERIES = 2
        const val SIDECAR_FLUSH_MIN_BYTES = 1_572_864L
        const val SIDECAR_FLUSH_MIN_INTERVAL_NS = 2_500_000_000L
        private const val MEMORY_WINDOW_BYTES = 2L * 1024L * 1024L
        private const val MEMORY_CHUNK_BYTES = 65_536L
        private const val MAX_MEMORY_CHUNKS = 64 // 4 MiB bounded in-memory passthrough on ENOSPC
        val OVERSIZED_VIDEO_WINDOW_BLOCKS: Long = maxOf(2, OVERSIZED_MAX_RESIDENT_BLOCKS - 3).toLong()
        private const val OVERSIZED_BLOCK_EVICTED_RETRY = -2
        private const val EARLY_METADATA_INITIAL_BYTES = 65_536L
        private const val EARLY_METADATA_STEP_BYTES = 131_072L
        private const val EARLY_METADATA_MAX_BYTES = 1_572_864L

        private fun removeSpanInterval(intervals: DisjointByteIntervals, vStart: Long, vEnd: Long): DisjointByteIntervals {
            val kept = DisjointByteIntervals()
            for (span in intervals.intervals) {
                if (span.endExclusive <= vStart || span.start >= vEnd) {
                    kept.insert(span.start, span.endExclusive)
                } else {
                    if (span.start < vStart) kept.insert(span.start, vStart)
                    if (span.endExclusive > vEnd) kept.insert(vEnd, span.endExclusive)
                }
            }
            return kept
        }

        private fun removeBlockInterval(intervals: DisjointByteIntervals, blockIndex: Long): DisjointByteIntervals {
            val vStart = blockIndex * OVERSIZED_BLOCK_BYTES
            return removeSpanInterval(intervals, vStart, vStart + OVERSIZED_BLOCK_BYTES)
        }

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

        private fun removeOversizedBlockFiles(dir: File) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                val name = child.name
                if ((name.startsWith("block-") && name.endsWith(".bin")) || name.endsWith(".tmp")) {
                    runCatching {
                        if (child.isDirectory) child.deleteRecursively() else child.delete()
                    }
                }
            }
        }
    }
}
