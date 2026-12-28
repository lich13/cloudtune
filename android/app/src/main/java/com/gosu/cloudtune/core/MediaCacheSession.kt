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
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.exp
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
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

    private class InFlightSessionUrlRefresh(
        val id: UUID = UUID.randomUUID(),
        val failedUrl: String,
        val waiterIds: HashSet<UUID> = HashSet(),
        val deferred: CompletableDeferred<String> = CompletableDeferred()
    ) {
        @Volatile var job: Job? = null
    }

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
    private var promotedRaf: RandomAccessFile? = null
    private var promotedChannel: FileChannel? = null
    private var promotedFile: File? = null
    private var isPromoted: Boolean = false
    private var isPromoting: Boolean = false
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
    private val inFlightRefreshes = HashMap<UUID, InFlightSessionUrlRefresh>()
    @Volatile internal var onBeforeRefreshAttachJobForTest: (() -> Unit)? = null
    @Volatile internal var onBeforeRefreshStartForTest: (() -> Unit)? = null
    @Volatile internal var refreshDispatcherForTest: CoroutineDispatcher? = null
    internal fun cancelScopeChildrenForTest() {
        scope.coroutineContext.cancelChildren()
    }
    internal fun inFlightRefreshCountForTest(): Int = synchronized(lock) { inFlightRefreshes.size }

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
    val hasActiveActivity: Boolean get() = synchronized(lock) { !isRevoked && (activeReaderCount > 0 || isPrefetching) }
    internal val hasOpenFileHandles: Boolean
        get() {
            val hasMain = synchronized(lock) {
                payloadChannel != null || payloadRaf != null || promotedChannel != null || promotedRaf != null
            }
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
        if ((isPromoted || isPromoting) && expectedSize > 0L && known != null && known > 0L && known != expectedSize) {
            return@synchronized false
        }
        true
    }

    val hasValidBackingOnDisk: Boolean
        get() {
            val revoked: Boolean
            val promoted: Boolean
            val promoting: Boolean
            val promotedPath: File?
            val oversized: Boolean
            synchronized(lock) {
                revoked = isRevoked
                promoted = isPromoted
                promoting = isPromoting
                promotedPath = promotedFile
                oversized = isOversizedBlockPool
            }
            if (revoked) return false
            if (promoted) return (promotedPath ?: cacheDestination).isFile
            if (promoting) return true
            if (oversized) return sessionDir.isDirectory
            return payloadFile.isFile
        }

    fun updateRegistration(
        registration: StreamSourceRegistration,
        preserveRefreshedUrl: Boolean = false
    ) {
        val clampedThreads = registration.cacheThreads.coerceIn(1, AccountSettings.MAX_CACHE_THREADS)
        val fastHandled = synchronized(lock) {
            if (isRevoked || isPromoted || isPromoting) {
                if (!preserveRefreshedUrl) {
                    val urlChanged = remoteUrl != registration.remoteUrl
                    remoteUrl = registration.remoteUrl
                    if (urlChanged) {
                        scopedWorkerErrors.clear()
                    }
                    if (lastFailedUpstreamUrlValue != null && lastFailedUpstreamUrlValue != registration.remoteUrl) {
                        lastFailedUpstreamUrlValue = null
                    }
                }
                cacheThreads = clampedThreads
                registeredExpectedSize = registration.expectedSize
                return@synchronized true
            }
            val incomingExp = registration.expectedSize
            val curTotal = totalSize
            val wantOversized = shouldUseOversizedBlockPool(
                fileName,
                incomingExp.takeIf { it > 0L },
                cacheLimitBytes
            )
            val sizeConflict = incomingExp > 0L && (
                (curTotal != null && curTotal > 0L && curTotal != incomingExp) ||
                    (registeredExpectedSize > 0L && registeredExpectedSize != incomingExp) ||
                    (intervals.upperBoundExclusive > incomingExp) ||
                    (curTotal == null && wantOversized != isOversizedBlockPool)
                )
            if (!sizeConflict) {
                if (!preserveRefreshedUrl) {
                    val urlChanged = remoteUrl != registration.remoteUrl
                    remoteUrl = registration.remoteUrl
                    if (urlChanged) {
                        scopedWorkerErrors.clear()
                    }
                    if (lastFailedUpstreamUrlValue != null && lastFailedUpstreamUrlValue != registration.remoteUrl) {
                        lastFailedUpstreamUrlValue = null
                    }
                }
                cacheThreads = clampedThreads
                registeredExpectedSize = incomingExp
                true
            } else {
                false
            }
        }
        if (fastHandled) return

        val jobsToCancel = ArrayList<Job>()
        val waitersToWake = ArrayList<CoroutineWaiter>()
        var newCountsTowardQuota = true
        var resetTransitionSeq = 0L
        var didReset = false

        val wl = storageRwLock.writeLock()
        wl.lock()
        try {
            var oldCh: FileChannel? = null
            var oldRaf: RandomAccessFile? = null
            var reopenPayload = false
            var truncateExisting = false
            synchronized(lock) {
                if (!preserveRefreshedUrl) {
                    val urlChanged = remoteUrl != registration.remoteUrl
                    remoteUrl = registration.remoteUrl
                    if (urlChanged) {
                        scopedWorkerErrors.clear()
                    }
                    if (lastFailedUpstreamUrlValue != null && lastFailedUpstreamUrlValue != registration.remoteUrl) {
                        lastFailedUpstreamUrlValue = null
                    }
                }
                cacheThreads = clampedThreads
                val incomingExp = registration.expectedSize
                val curTotal = totalSize
                val wantOversized = shouldUseOversizedBlockPool(
                    fileName,
                    incomingExp.takeIf { it > 0L },
                    cacheLimitBytes
                )
                val sizeConflict = !isRevoked && !isPromoted && !isPromoting && incomingExp > 0L && (
                    (curTotal != null && curTotal > 0L && curTotal != incomingExp) ||
                        (registeredExpectedSize > 0L && registeredExpectedSize != incomingExp) ||
                        (intervals.upperBoundExclusive > incomingExp) ||
                        (curTotal == null && wantOversized != isOversizedBlockPool)
                    )
                registeredExpectedSize = incomingExp
                if (!sizeConflict) return@synchronized

                didReset = true
                storageEpoch += 1L
                resetTransitionSeq = nextTransitionSeq()
                activityTransitionSeq = resetTransitionSeq
                totalSize = null
                supportsRange = null
                validator = null
                intervals = DisjointByteIntervals()
                scopedWorkerErrors.clear()
                residentBlockAccessSeq.clear()
                eofReachedForUnknownTotal = false
                tailWarmupScheduled = false
                lastReservedQuotaBytes = 0L
                dirtySidecarBytes = 0L
                mutationSeq += 1L
                didAttemptInitialHeaderPass = false
                nextEarlyMetadataThreshold = EARLY_METADATA_INITIAL_BYTES
                lastEmittedMeta = null
                lastEmittedHadArtwork = false
                earlyMetadataComplete = !Cloud189Protocol.isAudioFile(fileName) || onEarlyMetadata == null

                pendingWindowSlices.clear()
                jobsToCancel.addAll(inFlightSlices.values)
                inFlightSlices.clear()
                inFlightSliceTokens.clear()
                jobsToCancel.addAll(activeWindowWorkers.values)
                activeWindowWorkers.clear()
                sequentialFallbackJob?.let { jobsToCancel.add(it) }
                sequentialFallbackJob = null
                sequentialFallbackToken = 0L
                sequentialIdleGraceJob?.let { jobsToCancel.add(it) }
                sequentialIdleGraceJob = null
                sequentialGraceResumeSignal?.complete(Unit)
                sequentialGraceResumeSignal = null
                waitersToWake.addAll(coroutineWaiters.values)
                coroutineWaiters.clear()

                if (wantOversized && !isOversizedBlockPool) {
                    isOversizedBlockPool = true
                    countsTowardQuota = false
                    oldCh = payloadChannel
                    oldRaf = payloadRaf
                    payloadChannel = null
                    payloadRaf = null
                } else if (!wantOversized && isOversizedBlockPool) {
                    isOversizedBlockPool = false
                    countsTowardQuota = true
                    reopenPayload = true
                } else if (!isOversizedBlockPool) {
                    truncateExisting = true
                }
                newCountsTowardQuota = countsTowardQuota
                lock.notifyAll()
            }
            if (didReset) {
                if (oldCh != null || oldRaf != null) {
                    runCatching { oldCh?.close() }
                    runCatching { oldRaf?.close() }
                    payloadFile.delete()
                }
                closeAllOversizedBlockChannels()
                removeOversizedBlockFiles(sessionDir)
                metadataFile.delete()
                if (reopenPayload) {
                    sessionDir.mkdirs()
                    val freshRaf = runCatching { RandomAccessFile(payloadFile, "rw") }.getOrNull()
                    if (freshRaf != null) {
                        runCatching { freshRaf.setLength(0L) }
                        var closeDup = false
                        synchronized(lock) {
                            if (!isRevoked && payloadChannel == null && !isOversizedBlockPool) {
                                payloadRaf = freshRaf
                                payloadChannel = freshRaf.channel
                            } else {
                                closeDup = true
                            }
                        }
                        if (closeDup) runCatching { freshRaf.close() }
                    }
                } else if (truncateExisting) {
                    val ch = synchronized(lock) { payloadChannel }
                    runCatching { ch?.truncate(0L) }
                }
            }
        } finally {
            wl.unlock()
        }

        for (j in jobsToCancel) {
            j.cancel()
        }
        for (w in waitersToWake) {
            w.cont.resume(Unit)
        }
        if (didReset) {
            cacheManager.syncSessionQuotaReset(trackId, newCountsTowardQuota, cacheLimitBytes, resetTransitionSeq, sessionId = sessionId)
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

    private fun purgeOversizedPoolIfIdleOrRevoked(): List<Job> {
        val cancelled = ArrayList<Job>()
        val idleToWake = ArrayList<CompletableDeferred<Unit>>()
        val wl = storageRwLock.writeLock()
        wl.lock()
        try {
            val shouldPurge = synchronized(lock) {
                if (!isOversizedBlockPool || (!isRevoked && (activeReaderCount > 0 || isPrefetching))) {
                    return@synchronized false
                }
                storageEpoch += 1L
                intervals = DisjointByteIntervals()
                residentBlockAccessSeq.clear()
                pendingWindowSlices.clear()
                plannedWindow = null
                cancelled.addAll(inFlightSlices.values)
                inFlightSlices.clear()
                inFlightSliceTokens.clear()
                cancelled.addAll(activeWindowWorkers.values)
                activeWindowWorkers.clear()
                sequentialFallbackJob?.let { cancelled.add(it) }
                sequentialFallbackJob = null
                sequentialFallbackToken = 0L
                mutationSeq += 1L
                idleToWake.addAll(drainIdleWaitersLocked())
                lock.notifyAll()
                true
            }
            if (shouldPurge) {
                closeAllOversizedBlockChannels()
                removeOversizedBlockFiles(sessionDir)
                metadataFile.delete()
            }
        } finally {
            wl.unlock()
        }
        for (w in idleToWake) w.complete(Unit)
        return cancelled
    }

    internal fun markRevokedAndAbortInFlight(): RevokeFinalizationHandle? {
        val waitersToFail: List<CoroutineWaiter>
        val idleToWake: List<CompletableDeferred<Unit>>
        val probeLatchesToWake: List<CountDownLatch>
        val jobsToCancel = ArrayList<Job>()
        val earlyJob: Job?
        val refreshesToCancel: List<InFlightSessionUrlRefresh>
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
            jobsToCancel.addAll(inFlightSlices.values)
            inFlightSlices.clear()
            inFlightSliceTokens.clear()
            jobsToCancel.addAll(activeWindowWorkers.values)
            activeWindowWorkers.clear()
            pendingWindowSlices.clear()
            plannedWindow = null
            sequentialFallbackJob?.let { jobsToCancel.add(it) }
            sequentialFallbackJob = null
            sequentialFallbackToken = 0L
            sequentialIdleGraceJob?.let { jobsToCancel.add(it) }
            sequentialIdleGraceJob = null
            sequentialGraceResumeSignal?.complete(Unit)
            sequentialGraceResumeSignal = null
            oversizedIdlePurgeJob?.let { jobsToCancel.add(it) }
            oversizedIdlePurgeJob = null
            earlyJob = earlyMetadataJob
            earlyMetadataJob = null
            refreshesToCancel = inFlightRefreshes.values.toList()
            inFlightRefreshes.clear()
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
        earlyJob?.cancel()
        for (r in refreshesToCancel) {
            r.deferred.cancel(cancelErr)
            r.job?.cancel(cancelErr)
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
            for (j in purgeOversizedPoolIfIdleOrRevoked()) {
                j.cancel()
            }
        } else if (hasPayloadOnDisk) {
            persistMetadataIfNeeded(force = true, allowWhenRevoked = true)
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
            val wasIdle = (activeReaderCount == 0 && !isPrefetching && !isRevoked && !isPromoted)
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
        val idleWorkers: List<Job>
        val idleToWake: List<CompletableDeferred<Unit>>
        var clearStatus = false
        var allocated: Long? = null
        var seqSnapshot: Long? = null
        var becameIdleOversized = false
        var keepingSequentialGrace = false
        var wasRevoked = false
        var graceToStart: Job? = null
        var oldGraceToCancel: Job? = null
        var seqGraceToStart: Job? = null
        var oldSeqGraceToCancel: Job? = null
        synchronized(lock) {
            activeReaderCount = (activeReaderCount - 1).coerceAtLeast(0)
            if (isRevoked) {
                wasRevoked = true
                idleWorkers = emptyList()
                idleToWake = emptyList()
            } else if (activeReaderCount == 0 && !isPrefetching) {
                pendingWindowSlices.clear()
                plannedWindow = null
                val collected = ArrayList<Job>(activeWindowWorkers.size + inFlightSlices.size + 1)
                collected.addAll(activeWindowWorkers.values)
                activeWindowWorkers.clear()
                if (supportsRange == false || isOversizedBlockPool) {
                    collected.addAll(inFlightSlices.values)
                    inFlightSlices.clear()
                    inFlightSliceTokens.clear()
                }
                val hasLiveSequential = sequentialFallbackJob != null
                if (hasLiveSequential && sequentialIdleGraceMs > 0L) {
                    // Keep sequential fallback alive briefly (~2s) so immediate extractor close/reopen
                    // (e.g. weak-ETag or 200-only stream probe->play) reuses the exact same live GET stream.
                    keepingSequentialGrace = true
                } else {
                    sequentialFallbackJob?.let { collected.add(it) }
                    sequentialFallbackJob = null
                    sequentialFallbackToken = 0L
                }
                idleWorkers = collected
                if (inFlightSlices.isEmpty() && sequentialFallbackJob == null && lastPublishedStatus != null) {
                    lastPublishedStatus = null
                    clearStatus = true
                }
                idleToWake = drainIdleWaitersLocked()
                val seq = nextTransitionSeq()
                activityTransitionSeq = seq
                seqSnapshot = seq
                becameIdleOversized = isOversizedBlockPool
                if (!isPromoted) {
                    allocated = intervals.totalCoveredBytes
                }
                if (keepingSequentialGrace) {
                    oldSeqGraceToCancel = sequentialIdleGraceJob
                    val graceSeq = seq
                    val graceMs = sequentialIdleGraceMs
                    val job = scope.launch(start = CoroutineStart.LAZY) {
                        delay(graceMs)
                        var seqJobToCancel: Job? = null
                        var clearStatusAfterGrace = false
                        var purgeSeq: Long? = null
                        var allocAfterGrace: Long? = null
                        var oversizedAfterGrace = false
                        val graceIdleWake = ArrayList<CompletableDeferred<Unit>>()
                        synchronized(lock) {
                            if (isRevoked || activeReaderCount > 0 || isPrefetching || activityTransitionSeq != graceSeq) {
                                return@synchronized
                            }
                            sequentialIdleGraceJob = null
                            sequentialGraceResumeSignal?.complete(Unit)
                            sequentialGraceResumeSignal = null
                            seqJobToCancel = sequentialFallbackJob
                            sequentialFallbackJob = null
                            sequentialFallbackToken = 0L
                            if (inFlightSlices.isEmpty() && activeWindowWorkers.isEmpty() && lastPublishedStatus != null) {
                                lastPublishedStatus = null
                                clearStatusAfterGrace = true
                            }
                            val nextSeq = nextTransitionSeq()
                            activityTransitionSeq = nextSeq
                            purgeSeq = nextSeq
                            oversizedAfterGrace = isOversizedBlockPool
                            if (!isPromoted) {
                                allocAfterGrace = intervals.totalCoveredBytes
                            }
                            graceIdleWake.addAll(drainIdleWaitersLocked())
                            lock.notifyAll()
                        }
                        seqJobToCancel?.cancel()
                        for (w in graceIdleWake) w.complete(Unit)
                        val finalSeq = purgeSeq ?: return@launch
                        limiter.clearPromotedOwner(ownerKey(), finalSeq)
                        limiter.clearPromotedOwner(tailOwnerKey(), finalSeq)
                        if (oversizedAfterGrace) {
                            for (j in purgeOversizedPoolIfIdleOrRevoked()) {
                                j.cancel()
                            }
                            cacheManager.markSessionInactive(trackId, 0L, finalSeq, sessionId = sessionId)
                        } else {
                            persistMetadataIfNeeded(force = true)
                            if (allocAfterGrace != null) {
                                cacheManager.markSessionInactive(trackId, allocAfterGrace, finalSeq, sessionId = sessionId)
                            }
                        }
                        if (clearStatusAfterGrace) {
                            onStatusUpdate?.invoke("stream:$trackId", accountHash, null)
                        }
                    }
                    sequentialIdleGraceJob = job
                    seqGraceToStart = job
                } else if (isOversizedBlockPool && oversizedIdleGraceMs > 0L) {
                    oldGraceToCancel = oversizedIdlePurgeJob
                    val graceSeq = seq
                    val graceMs = oversizedIdleGraceMs
                    val job = scope.launch(start = CoroutineStart.LAZY) {
                        delay(graceMs)
                        val purgeSeq = synchronized(lock) {
                            if (isRevoked || activeReaderCount > 0 || isPrefetching || activityTransitionSeq != graceSeq) {
                                return@synchronized null
                            }
                            oversizedIdlePurgeJob = null
                            val nextSeq = nextTransitionSeq()
                            activityTransitionSeq = nextSeq
                            nextSeq
                        } ?: return@launch
                        for (j in purgeOversizedPoolIfIdleOrRevoked()) {
                            j.cancel()
                        }
                        cacheManager.markSessionInactive(trackId, 0L, purgeSeq, sessionId = sessionId)
                    }
                    oversizedIdlePurgeJob = job
                    graceToStart = job
                }
            } else {
                idleWorkers = emptyList()
                idleToWake = emptyList()
            }
        }
        oldGraceToCancel?.cancel()
        oldSeqGraceToCancel?.cancel()
        graceToStart?.start()
        seqGraceToStart?.start()
        for (w in idleToWake) w.complete(Unit)
        if (wasRevoked) return
        for (j in idleWorkers) {
            j.cancel()
        }
        if (seqSnapshot != null) {
            if (!keepingSequentialGrace) {
                limiter.clearPromotedOwner(ownerKey(), seqSnapshot)
                limiter.clearPromotedOwner(tailOwnerKey(), seqSnapshot)
                if (becameIdleOversized) {
                    if (oversizedIdleGraceMs <= 0L) {
                        for (j in purgeOversizedPoolIfIdleOrRevoked()) {
                            j.cancel()
                        }
                        cacheManager.markSessionInactive(trackId, 0L, seqSnapshot, sessionId = sessionId)
                    }
                } else {
                    persistMetadataIfNeeded(force = true)
                    if (allocated != null) {
                        cacheManager.markSessionInactive(trackId, allocated, seqSnapshot, sessionId = sessionId)
                    }
                }
            } else {
                persistMetadataIfNeeded(force = true)
            }
        } else {
            persistMetadataIfNeeded(force = true)
        }
        if (clearStatus) {
            onStatusUpdate?.invoke("stream:$trackId", accountHash, null)
        }
    }

    fun deactivateIfIdle() {
        val jobsToCancel = ArrayList<Job>()
        val idleToWake = ArrayList<CompletableDeferred<Unit>>()
        var clearStatus = false
        var allocated: Long? = null
        var seqSnapshot: Long? = null
        var oversized = false
        synchronized(lock) {
            if (isRevoked || isPromoted || activeReaderCount > 0 || isPrefetching) return@synchronized
            pendingWindowSlices.clear()
            plannedWindow = null
            jobsToCancel.addAll(activeWindowWorkers.values)
            activeWindowWorkers.clear()
            jobsToCancel.addAll(inFlightSlices.values)
            inFlightSlices.clear()
            inFlightSliceTokens.clear()
            sequentialFallbackJob?.let { jobsToCancel.add(it) }
            sequentialFallbackJob = null
            sequentialFallbackToken = 0L
            sequentialIdleGraceJob?.let { jobsToCancel.add(it) }
            sequentialIdleGraceJob = null
            sequentialGraceResumeSignal?.complete(Unit)
            sequentialGraceResumeSignal = null
            oversizedIdlePurgeJob?.let { jobsToCancel.add(it) }
            oversizedIdlePurgeJob = null
            if (lastPublishedStatus != null) {
                lastPublishedStatus = null
                clearStatus = true
            }
            val seq = nextTransitionSeq()
            activityTransitionSeq = seq
            seqSnapshot = seq
            allocated = intervals.totalCoveredBytes
            oversized = isOversizedBlockPool
            idleToWake.addAll(drainIdleWaitersLocked())
            lock.notifyAll()
        }
        for (w in idleToWake) w.complete(Unit)
        for (j in jobsToCancel) {
            j.cancel()
        }
        val seq = seqSnapshot ?: return
        limiter.clearPromotedOwner(ownerKey(), seq)
        limiter.clearPromotedOwner(tailOwnerKey(), seq)
        if (oversized) {
            for (j in purgeOversizedPoolIfIdleOrRevoked()) {
                j.cancel()
            }
        } else {
            persistMetadataIfNeeded(force = true)
        }
        cacheManager.markSessionInactive(trackId, allocated, seq, sessionId = sessionId)
        if (clearStatus) {
            onStatusUpdate?.invoke("stream:$trackId", accountHash, null)
        }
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
            val jobsToCancel = ArrayList<Job>()
            val idleToWake = ArrayList<CompletableDeferred<Unit>>()
            var clearStatus = false
            var allocated: Long? = null
            var seqSnapshot: Long? = null
            var becameIdleOversized = false
            var wasRevoked = false
            synchronized(lock) {
                isPrefetching = false
                wasRevoked = isRevoked
                if (activeReaderCount == 0 && !isRevoked) {
                    pendingWindowSlices.clear()
                    plannedWindow = null
                    jobsToCancel.addAll(activeWindowWorkers.values)
                    activeWindowWorkers.clear()
                    jobsToCancel.addAll(inFlightSlices.values)
                    inFlightSlices.clear()
                    inFlightSliceTokens.clear()
                    sequentialFallbackJob?.let { jobsToCancel.add(it) }
                    sequentialFallbackJob = null
                    sequentialFallbackToken = 0L
                    sequentialIdleGraceJob?.let { jobsToCancel.add(it) }
                    sequentialIdleGraceJob = null
                    sequentialGraceResumeSignal?.complete(Unit)
                    sequentialGraceResumeSignal = null
                    if (lastPublishedStatus != null) {
                        lastPublishedStatus = null
                        clearStatus = true
                    }
                    if (!isPromoted) {
                        val seq = nextTransitionSeq()
                        activityTransitionSeq = seq
                        seqSnapshot = seq
                        allocated = intervals.totalCoveredBytes
                        becameIdleOversized = isOversizedBlockPool
                    }
                    idleToWake.addAll(drainIdleWaitersLocked())
                    lock.notifyAll()
                }
            }
            for (w in idleToWake) w.complete(Unit)
            for (j in jobsToCancel) {
                j.cancel()
            }
            if (!wasRevoked) {
                if (seqSnapshot != null) {
                    limiter.clearPromotedOwner(ownerKey(), seqSnapshot)
                    limiter.clearPromotedOwner(tailOwnerKey(), seqSnapshot)
                    if (becameIdleOversized) {
                        for (j in purgeOversizedPoolIfIdleOrRevoked()) {
                            j.cancel()
                        }
                    } else {
                        persistMetadataIfNeeded(force = true)
                    }
                    cacheManager.markSessionInactive(trackId, allocated, seqSnapshot, sessionId = sessionId)
                } else {
                    persistMetadataIfNeeded(force = true)
                }
            }
            if (clearStatus) {
                onStatusUpdate?.invoke("stream:$trackId", accountHash, null)
            }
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
        var shouldPromote: Pair<Long, Long>? = null
        var triggerEarlyMeta = false

        val rl = storageRwLock.readLock()
        rl.lock()
        try {
            val useBlockPool: Boolean
            val ch: FileChannel?
            val aborted: Boolean
            val useMemoryOnly: Boolean
            synchronized(lock) {
                if (isRevoked || isPromoted || isPromoting ||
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
                synchronized(lock) {
                    if (isRevoked || isPromoted || isPromoting) return
                    if (expectedEpoch != null && storageEpoch != expectedEpoch) {
                        throw StaleStorageEpochException()
                    }
                    writeBytesToMemoryPassthroughLocked(bytes, offsetInBuf, length, fileOffset)
                    val iter = coroutineWaiters.entries.iterator()
                    while (iter.hasNext()) {
                        val entry = iter.next()
                        if (availableBytesLocked(entry.value.offset) > 0L) {
                            waitersToWake.add(entry.value)
                            iter.remove()
                        }
                    }
                    lock.notifyAll()
                }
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
                    synchronized(lock) {
                        if (isRevoked || isPromoted || isPromoting) return
                        if (expectedEpoch != null && storageEpoch != expectedEpoch) {
                            throw StaleStorageEpochException()
                        }
                        writeBytesToMemoryPassthroughLocked(bytes, offsetInBuf, length, fileOffset)
                        val iter = coroutineWaiters.entries.iterator()
                        while (iter.hasNext()) {
                            val entry = iter.next()
                            if (availableBytesLocked(entry.value.offset) > 0L) {
                                waitersToWake.add(entry.value)
                                iter.remove()
                            }
                        }
                        lock.notifyAll()
                    }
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
                    synchronized(lock) {
                        if (isRevoked || isPromoted || isPromoting) return
                        if (expectedEpoch != null && storageEpoch != expectedEpoch) {
                            throw StaleStorageEpochException()
                        }
                        writeBytesToMemoryPassthroughLocked(bytes, offsetInBuf, length, fileOffset)
                        val iter = coroutineWaiters.entries.iterator()
                        while (iter.hasNext()) {
                            val entry = iter.next()
                            if (availableBytesLocked(entry.value.offset) > 0L) {
                                waitersToWake.add(entry.value)
                                iter.remove()
                            }
                        }
                        lock.notifyAll()
                    }
                } else {
                    synchronized(lock) {
                        if (isRevoked || isPromoted || isPromoting ||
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
                        if (!isOversizedBlockPool && !memoryPassthroughMode && !isPromoted && !isPromoting && knownTotal != null && knownTotal > 0L && intervals.isComplete(knownTotal)) {
                            shouldPromote = knownTotal to storageEpoch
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
                            if (availableBytesLocked(entry.value.offset) > 0L) {
                                waitersToWake.add(entry.value)
                                iter.remove()
                            }
                        }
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
            persistMetadataIfNeeded(force = false)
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
        shouldPromote?.let { (promoteSize, promoteEpoch) ->
            promoteCompletedPayloadIfReady(promoteSize, promoteEpoch)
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
                    if (isRevoked || isPromoted || isPromoting ||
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
                if (!isRevoked) {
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
            var activeCh: FileChannel?
            val promotedPath: File?
            var retryNeeded = false
            synchronized(lock) {
                if ((expectedEpoch != null && storageEpoch != expectedEpoch) ||
                    (!isPromoted && availableBytesLocked(fileOffset) <= 0L)
                ) {
                    retryNeeded = true
                    activeCh = null
                    promotedPath = null
                } else {
                    activeCh = promotedChannel ?: payloadChannel
                    promotedPath = promotedFile
                }
            }
            if (retryNeeded) return OVERSIZED_BLOCK_EVICTED_RETRY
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

    private fun persistMetadataIfNeeded(force: Boolean, allowWhenRevoked: Boolean = false) {
        synchronized(sidecarLock) {
            val seq: Long
            val jsonText: String
            synchronized(lock) {
                if ((isRevoked && !allowWhenRevoked) || isPromoted || isPromoting || isOversizedBlockPool) return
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

    private fun promoteCompletedPayloadIfReady(expectedSize: Long, expectedEpoch: Long) {
        val shouldStart = synchronized(lock) {
            if (isRevoked || isPromoted || isPromoting || isOversizedBlockPool || storageEpoch != expectedEpoch || !intervals.isComplete(expectedSize) || payloadChannel == null) {
                false
            } else {
                isPromoting = true
                true
            }
        }
        if (!shouldStart) return
        scope.launch {
            // Step 0: Pre-flush data under readLock so concurrent readers are never blocked during fsync.
            val rl = storageRwLock.readLock()
            rl.lock()
            try {
                val ch = synchronized(lock) { if (isRevoked || storageEpoch != expectedEpoch) null else payloadChannel }
                runCatching { ch?.force(false) }
            } finally {
                rl.unlock()
            }

            // Step 1: Under narrow storageRwLock.writeLock(), close payload, rename payload -> .promote-*.tmp in sessionDir,
            // and install a read-only FileChannel on the staged file so concurrent readers continue uninterrupted while
            // CacheManager performs index flush, eviction, and directory cleanup OUTSIDE writeLock.
            val stagedPromoteFile = File(sessionDir, ".promote-$expectedEpoch-${UUID.randomUUID()}.tmp")
            var stagedRaf: RandomAccessFile? = null
            var sourceHint: Long? = null
            val stageReady: Boolean
            val wl = storageRwLock.writeLock()
            wl.lock()
            try {
                val pCh: FileChannel?
                val pRaf: RandomAccessFile?
                val aborted = synchronized(lock) {
                    if (isRevoked || isPromoted || isOversizedBlockPool || storageEpoch != expectedEpoch || !intervals.isComplete(expectedSize) || payloadChannel == null) {
                        isPromoting = false
                        true
                    } else {
                        sourceHint = registeredExpectedSize.takeIf { it > 0L }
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
                stageReady = try {
                    if (expectedSize > 0L) {
                        runCatching { pCh?.truncate(expectedSize) }
                    }
                    runCatching { pCh?.force(false) }
                    runCatching { pCh?.close() }
                    runCatching { pRaf?.close() }
                    AtomicFileIO.replaceAtomically(payloadFile, stagedPromoteFile)
                    val roRaf = RandomAccessFile(stagedPromoteFile, "r")
                    stagedRaf = roRaf
                    synchronized(lock) {
                        promotedFile = stagedPromoteFile
                        promotedRaf = roRaf
                        promotedChannel = roRaf.channel
                    }
                    true
                } catch (err: Throwable) {
                    logIoWarning("MediaCacheSession.stagePromote", err)
                    runCatching { stagedRaf?.close() }
                    stagedRaf = null
                    if (!payloadFile.isFile && stagedPromoteFile.isFile) {
                        runCatching { AtomicFileIO.replaceAtomically(stagedPromoteFile, payloadFile) }
                    }
                    val restored = if (payloadFile.isFile) runCatching { RandomAccessFile(payloadFile, "rw") }.getOrNull() else null
                    var closeRestored = false
                    synchronized(lock) {
                        isPromoting = false
                        if (!isRevoked && restored != null) {
                            payloadRaf = restored
                            payloadChannel = restored.channel
                        } else {
                            closeRestored = true
                        }
                        lock.notifyAll()
                    }
                    if (closeRestored) runCatching { restored?.close() }
                    false
                }
            } finally {
                wl.unlock()
            }
            if (!stageReady) return@launch

            // Step 2: OUTSIDE storageRwLock.writeLock() — atomic move to cacheDestination, LRU eviction & index.json sync!
            val promoteOutcome = runCatching {
                cacheManager.promoteSessionPayloadToCache(
                    trackId = trackId,
                    stagedPayloadFile = stagedPromoteFile,
                    destinationFile = cacheDestination,
                    sizeBytes = expectedSize,
                    limitBytes = cacheLimitBytes,
                    sourceExpectedSizeBytes = sourceHint,
                    shouldCommit = {
                        synchronized(lock) { !isRevoked && storageEpoch == expectedEpoch }
                    }
                )
            }

            // Step 3: Brief writeLock to swap read handle to cacheDestination (or roll back on error/revoke) & wake waiters.
            var didPromote = false
            val waitersToWake = ArrayList<CoroutineWaiter>()
            val idleToWake = ArrayList<CompletableDeferred<Unit>>()
            val wl2 = storageRwLock.writeLock()
            wl2.lock()
            try {
                if (promoteOutcome.isSuccess) {
                    val finalRaf = runCatching { RandomAccessFile(cacheDestination, "r") }.getOrNull()
                    var oldStagedRaf: RandomAccessFile? = null
                    var oldStagedCh: FileChannel? = null
                    var closeExtraFinal = false
                    synchronized(lock) {
                        oldStagedRaf = promotedRaf
                        oldStagedCh = promotedChannel
                        promotedFile = cacheDestination
                        if (totalSize == null) {
                            totalSize = expectedSize
                        }
                        isPromoting = false
                        isPromoted = true
                        waitersToWake.addAll(coroutineWaiters.values)
                        coroutineWaiters.clear()
                        idleToWake.addAll(drainIdleWaitersLocked())
                        if (finalRaf != null && !isRevoked) {
                            promotedRaf = finalRaf
                            promotedChannel = finalRaf.channel
                        } else {
                            promotedRaf = null
                            promotedChannel = null
                            closeExtraFinal = true
                        }
                        didPromote = !isRevoked
                        lock.notifyAll()
                    }
                    runCatching { oldStagedCh?.close() }
                    runCatching { oldStagedRaf?.close() }
                    if (closeExtraFinal) runCatching { finalRaf?.close() }
                } else {
                    val err = promoteOutcome.exceptionOrNull()
                    if (err != null && err !is CancellationException) {
                        logIoWarning("MediaCacheSession.promoteCommit", err)
                    }
                    var oldStagedRaf: RandomAccessFile? = null
                    var oldStagedCh: FileChannel? = null
                    synchronized(lock) {
                        oldStagedRaf = promotedRaf
                        oldStagedCh = promotedChannel
                        promotedRaf = null
                        promotedChannel = null
                        promotedFile = null
                    }
                    runCatching { oldStagedCh?.close() }
                    runCatching { oldStagedRaf?.close() }

                    val stillValid = synchronized(lock) { !isRevoked && storageEpoch == expectedEpoch }
                    if (stillValid && stagedPromoteFile.isFile && !payloadFile.isFile) {
                        runCatching { AtomicFileIO.replaceAtomically(stagedPromoteFile, payloadFile) }
                    } else if (stagedPromoteFile.isFile) {
                        runCatching { stagedPromoteFile.delete() }
                    }

                    val restoredPayload = if (stillValid && payloadFile.isFile) {
                        runCatching { RandomAccessFile(payloadFile, "rw") }.getOrNull()
                    } else null
                    val restoredPromoted = if (stillValid && restoredPayload == null && cacheDestination.isFile) {
                        runCatching { RandomAccessFile(cacheDestination, "r") }.getOrNull()
                    } else null
                    var closePayload = false
                    var closePromoted = false
                    synchronized(lock) {
                        isPromoting = false
                        if (!isRevoked && storageEpoch == expectedEpoch && restoredPayload != null) {
                            payloadRaf = restoredPayload
                            payloadChannel = restoredPayload.channel
                        } else {
                            closePayload = true
                        }
                        if (!isRevoked && storageEpoch == expectedEpoch && restoredPromoted != null) {
                            promotedFile = cacheDestination
                            if (totalSize == null) {
                                totalSize = expectedSize
                            }
                            promotedRaf = restoredPromoted
                            promotedChannel = restoredPromoted.channel
                            isPromoted = true
                            waitersToWake.addAll(coroutineWaiters.values)
                            coroutineWaiters.clear()
                            idleToWake.addAll(drainIdleWaitersLocked())
                        } else {
                            closePromoted = true
                        }
                        lock.notifyAll()
                    }
                    if (closePayload) runCatching { restoredPayload?.close() }
                    if (closePromoted) runCatching { restoredPromoted?.close() }
                }
            } finally {
                wl2.unlock()
            }
            for (w in waitersToWake) {
                w.cont.resume(Unit)
            }
            for (w in idleToWake) {
                w.complete(Unit)
            }
            if (didPromote && !isSessionRevoked) {
                onWriteThroughCompleted?.invoke(accountHash, trackId, cacheDestination)
            }
        }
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
        val incomingHasWeakEtag = AssetVersionValidator.isWeakEtag(incomingValidator?.etag)
        val fastWaitersToWake = ArrayList<CoroutineWaiter>()
        val fastEpoch: Long? = synchronized(lock) {
            var needsReset = false
            val existingVal = validator
            val hasCachedBytes = intervals.totalCoveredBytes > 0L || memoryIntervals.totalCoveredBytes > 0L
            // RFC 9110 §15.3.7.3: if a strong validator existed previously and incoming omits or mismatches it,
            // or if cached intervals cannot be proven to belong to the same version as a new sequential/weak-ETag
            // response, NEVER blind-splice — reset storage conservatively!
            if (existingVal != null && !existingVal.matches(incomingValidator)) {
                needsReset = true
            } else if (hasCachedBytes && (incomingHasWeakEtag || requireConfirmedSameVersion)) {
                val confirmedSame = existingVal != null &&
                    (existingVal.etag != null || existingVal.lastModified != null) &&
                    existingVal.matches(incomingValidator)
                if (!confirmedSame) {
                    needsReset = true
                }
            }
            val existingTotal = totalSize
            if (existingTotal != null && existingTotal > 0L &&
                newTotal != null && newTotal > 0L &&
                existingTotal != newTotal
            ) {
                needsReset = true
            }
            val resolvedTotal = if (newTotal != null && newTotal > 0L) newTotal else totalSize
            val wantOversized = shouldUseOversizedBlockPool(fileName, resolvedTotal, cacheLimitBytes)
            if (!isPromoted && !isPromoting && (needsReset || (wantOversized && !isOversizedBlockPool))) {
                return@synchronized null
            }
            if (!isPromoted && !isPromoting) {
                if (newTotal != null && newTotal > 0L) {
                    totalSize = newTotal
                    val iter = coroutineWaiters.entries.iterator()
                    while (iter.hasNext()) {
                        val entry = iter.next()
                        if (entry.value.offset >= newTotal) {
                            fastWaitersToWake.add(entry.value)
                            iter.remove()
                        }
                    }
                }
                if (incomingHasWeakEtag || forceDisableRange) {
                    // RFC 9110 §15.3.7.3 & 200-only probe downgrade: disable multi-range splicing so
                    // subsequent reads stream continuously via sequential fallback.
                    supportsRange = false
                    pendingWindowSlices.clear()
                    plannedWindow = null
                } else if (newSupportsRange == true) {
                    supportsRange = true
                } else if (newSupportsRange == false && supportsRange == null) {
                    supportsRange = false
                }
                if (incomingValidator != null) {
                    validator = incomingValidator
                }
            }
            lock.notifyAll()
            storageEpoch
        }
        if (fastEpoch != null) {
            for (w in fastWaitersToWake) {
                w.cont.resume(Unit)
            }
            return fastEpoch
        }

        var didSyncQuota = false
        var didVersionReset = false
        var syncedCountsTowardQuota = true
        var syncTransitionSeq = 0L
        var cancelledSeqGraceJob: Job? = null
        val waitersToWake = ArrayList<CoroutineWaiter>()
        val updatedEpoch: Long
        val wl = storageRwLock.writeLock()
        wl.lock()
        try {
            var oldCh: FileChannel? = null
            var oldRaf: RandomAccessFile? = null
            var shouldTruncate = false
            var shouldDeleteBlocksAndMeta = false
            synchronized(lock) {
                if (isPromoted || isPromoting) {
                    updatedEpoch = storageEpoch
                    return@synchronized
                }
                var resetStorage = false
                val existingVal = validator
                val hasCachedBytes = intervals.totalCoveredBytes > 0L || memoryIntervals.totalCoveredBytes > 0L
                if (existingVal != null && !existingVal.matches(incomingValidator)) {
                    resetStorage = true
                } else if (hasCachedBytes && (incomingHasWeakEtag || requireConfirmedSameVersion)) {
                    val confirmedSame = existingVal != null &&
                        (existingVal.etag != null || existingVal.lastModified != null) &&
                        existingVal.matches(incomingValidator)
                    if (!confirmedSame) {
                        resetStorage = true
                    }
                }
                val existingTotal = totalSize
                if (existingTotal != null && existingTotal > 0L &&
                    newTotal != null && newTotal > 0L &&
                    existingTotal != newTotal
                ) {
                    resetStorage = true
                }
                if (newTotal != null && newTotal > 0L) {
                    totalSize = newTotal
                }
                if (incomingHasWeakEtag || forceDisableRange) {
                    supportsRange = false
                    pendingWindowSlices.clear()
                    plannedWindow = null
                } else if (newSupportsRange == true) {
                    supportsRange = true
                } else if (newSupportsRange == false && supportsRange == null) {
                    supportsRange = false
                }
                if (resetStorage) {
                    validator = incomingValidator
                } else if (incomingValidator != null) {
                    validator = incomingValidator
                }
                val wantOversized = shouldUseOversizedBlockPool(fileName, totalSize, cacheLimitBytes)
                var switchToOversized = false
                if (wantOversized && !isOversizedBlockPool) {
                    isOversizedBlockPool = true
                    countsTowardQuota = false
                    switchToOversized = true
                    oldCh = payloadChannel
                    oldRaf = payloadRaf
                    payloadChannel = null
                    payloadRaf = null
                }
                if (resetStorage || switchToOversized) {
                    storageEpoch += 1L
                    intervals = DisjointByteIntervals()
                    memoryIntervals = DisjointByteIntervals()
                    memoryChunks.clear()
                    memoryChunkAccessSeq.clear()
                    scopedWorkerErrors.clear()
                    residentBlockAccessSeq.clear()
                    plannedWindow = null
                    eofReachedForUnknownTotal = false
                    tailWarmupScheduled = false
                    lastReservedQuotaBytes = 0L
                    dirtySidecarBytes = 0L
                    mutationSeq += 1L
                    sequentialIdleGraceJob?.let {
                        cancelledSeqGraceJob = it
                        sequentialIdleGraceJob = null
                    }
                    sequentialGraceResumeSignal?.complete(Unit)
                    sequentialGraceResumeSignal = null
                    waitersToWake.addAll(coroutineWaiters.values)
                    coroutineWaiters.clear()
                    if (resetStorage) {
                        didVersionReset = true
                        didAttemptInitialHeaderPass = false
                        nextEarlyMetadataThreshold = EARLY_METADATA_INITIAL_BYTES
                        lastEmittedMeta = null
                        lastEmittedHadArtwork = false
                        earlyMetadataComplete = !Cloud189Protocol.isAudioFile(fileName) || onEarlyMetadata == null
                    }
                    shouldDeleteBlocksAndMeta = true
                    if (!isOversizedBlockPool) {
                        shouldTruncate = true
                    }
                    if (switchToOversized || countsTowardQuota) {
                        didSyncQuota = true
                        syncedCountsTowardQuota = countsTowardQuota
                        syncTransitionSeq = nextTransitionSeq()
                        activityTransitionSeq = syncTransitionSeq
                    }
                } else {
                    val curTotal = totalSize
                    if (curTotal != null && curTotal > 0L) {
                        val iter = coroutineWaiters.entries.iterator()
                        while (iter.hasNext()) {
                            val entry = iter.next()
                            if (entry.value.offset >= curTotal) {
                                waitersToWake.add(entry.value)
                                iter.remove()
                            }
                        }
                    }
                }
                updatedEpoch = storageEpoch
                lock.notifyAll()
            }
            if (oldCh != null || oldRaf != null) {
                runCatching { oldCh?.close() }
                runCatching { oldRaf?.close() }
                runCatching { payloadFile.delete() }
            }
            if (shouldDeleteBlocksAndMeta) {
                runCatching { closeAllOversizedBlockChannels() }
                runCatching { removeOversizedBlockFiles(sessionDir) }
                runCatching { metadataFile.delete() }
            }
            if (shouldTruncate) {
                val ch = synchronized(lock) { payloadChannel }
                runCatching { ch?.truncate(0L) }
            }
        } finally {
            wl.unlock()
            for (w in waitersToWake) {
                w.cont.resume(Unit)
            }
        }

        cancelledSeqGraceJob?.cancel()
        if (didSyncQuota) {
            cacheManager.syncSessionQuotaReset(trackId, syncedCountsTowardQuota, cacheLimitBytes, syncTransitionSeq, sessionId = sessionId)
        }
        if (didVersionReset) {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "cache",
                op = "version_reset",
                reasonCode = "VERSION_RESET",
                fileExt = CloudTuneDiagLog.safeFileExt(fileName)
            )
        }
        return updatedEpoch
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
        val cacheStartNs = System.nanoTime()
        synchronized(lock) {
            if (isPromoted) return promotedFile ?: cacheDestination
            cacheThreads = maxOf(cacheThreads, parallelThreads.coerceIn(1, AccountSettings.MAX_DOWNLOAD_THREADS))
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
            if (synchronized(lock) { memoryPassthroughMode }) {
                throw IOException("磁盘空间不足，无法完成完整缓存下载 (ENOSPC)")
            }
            val waitDeadline = System.nanoTime() + 10_000_000_000L
            while (System.nanoTime() < waitDeadline) {
                val doneFile = synchronized(lock) {
                    if (isRevoked) throw CancellationException("流缓存已取消")
                    if (isPromoted) (promotedFile ?: cacheDestination) else null
                }
                if (doneFile != null) return doneFile
                val (complete, targetSize, ep) = synchronized(lock) {
                    val t = totalSize ?: cursor
                    Triple(t > 0L && intervals.isComplete(t), t, storageEpoch)
                }
                if (complete) {
                    promoteCompletedPayloadIfReady(targetSize, ep)
                }
                delay(25L)
            }
            val durMs = ((System.nanoTime() - cacheStartNs) / 1_000_000L).coerceAtLeast(0L)
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "cache",
                op = "promote_fail",
                reasonCode = "PROMOTE_TIMEOUT",
                durMs = durMs,
                fileExt = CloudTuneDiagLog.safeFileExt(fileName)
            )
            throw IOException("等待共享缓存晋升超时")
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
                val ch = synchronized(lock) { if (!isOversizedBlockPool && !isPromoted) payloadChannel else null }
                ch?.size()?.coerceAtLeast(0L)
            }.getOrNull()
            synchronized(lock) {
                if (isRevoked || storageEpoch != expectedEpoch) return
                if (isPromoted) {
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
                                                val iter = coroutineWaiters.entries.iterator()
                                                while (iter.hasNext()) {
                                                    val entry = iter.next()
                                                    if (entry.value.offset >= completeLen) {
                                                        waitersToWake.add(entry.value)
                                                        iter.remove()
                                                    }
                                                }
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
        var promoteTarget: Pair<Long, Long>? = null
        synchronized(lock) {
            if (isRevoked) return
            if (expectedEpoch != null && storageEpoch != expectedEpoch) return
            if (totalSize == null) {
                if (finalBytes > 0L) {
                    totalSize = finalBytes
                    if (!isOversizedBlockPool && !memoryPassthroughMode && !isPromoted && !isPromoting && intervals.isComplete(finalBytes)) {
                        promoteTarget = finalBytes to storageEpoch
                    }
                } else {
                    eofReachedForUnknownTotal = true
                }
            } else {
                val knownTotal = totalSize
                if (!isOversizedBlockPool && !memoryPassthroughMode && !isPromoted && !isPromoting && knownTotal != null && knownTotal > 0L && intervals.isComplete(knownTotal)) {
                    promoteTarget = knownTotal to storageEpoch
                }
            }
            val effectiveTotal = totalSize
            val iter = coroutineWaiters.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val wOff = entry.value.offset
                if (eofReachedForUnknownTotal ||
                    (effectiveTotal != null && wOff >= effectiveTotal) ||
                    availableBytesLocked(wOff) > 0L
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
        promoteTarget?.let { (sz, ep) -> promoteCompletedPayloadIfReady(sz, ep) }
    }

    private fun ensureSequentialFallbackRunning() {
        val staleRangeJobs = ArrayList<Job>()
        val jobToStart: Job? = synchronized(lock) {
            if (isRevoked || isPromoted || sequentialFallbackJob != null) return@synchronized null
            pendingWindowSlices.clear()
            plannedWindow = null
            staleRangeJobs.addAll(inFlightSlices.values)
            inFlightSlices.clear()
            inFlightSliceTokens.clear()
            staleRangeJobs.addAll(activeWindowWorkers.values)
            activeWindowWorkers.clear()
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
            var graceJobToCancel: Job? = null
            var idleDeactivateSeq: Long? = null
            var idleAllocated: Long? = null
            var idleOversized = false
            synchronized(lock) {
                if (sequentialFallbackToken == fallbackToken) {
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
                    if (!isRevoked && activeReaderCount == 0 && !isPrefetching && inFlightSlices.isEmpty() && activeWindowWorkers.isEmpty()) {
                        sequentialIdleGraceJob?.let {
                            graceJobToCancel = it
                            sequentialIdleGraceJob = null
                        }
                        if (!isPromoted) {
                            val seq = nextTransitionSeq()
                            activityTransitionSeq = seq
                            idleDeactivateSeq = seq
                            idleAllocated = intervals.totalCoveredBytes
                            idleOversized = isOversizedBlockPool
                        }
                    }
                    lock.notifyAll()
                }
            }
            graceJobToCancel?.cancel()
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
            val deactSeq = idleDeactivateSeq
            if (deactSeq != null) {
                limiter.clearPromotedOwner(ownerKey(), deactSeq)
                limiter.clearPromotedOwner(tailOwnerKey(), deactSeq)
                if (idleOversized) {
                    for (j in purgeOversizedPoolIfIdleOrRevoked()) {
                        j.cancel()
                    }
                    cacheManager.markSessionInactive(trackId, 0L, deactSeq, sessionId = sessionId)
                } else {
                    persistMetadataIfNeeded(force = true)
                    cacheManager.markSessionInactive(trackId, idleAllocated, deactSeq, sessionId = sessionId)
                }
            }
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

    private fun detachRefreshWaiter(entry: InFlightSessionUrlRefresh, waiterId: UUID) {
        var jobToCancel: Job? = null
        var cancelDeferred = false
        synchronized(lock) {
            if (entry.waiterIds.remove(waiterId) && entry.waiterIds.isEmpty()) {
                inFlightRefreshes.remove(entry.id, entry)
                jobToCancel = entry.job
                cancelDeferred = true
            }
        }
        if (cancelDeferred) {
            entry.deferred.cancel(CancellationException("流缓存会话已取消"))
        }
        jobToCancel?.cancel()
    }

    internal suspend fun refreshRemoteUrlSingleFlight(failedUrl: String): String {
        val refresher = urlRefresher ?: return failedUrl
        val callerContext = currentCoroutineContext()
        callerContext.ensureActive()
        val waiterId = UUID.randomUUID()
        val entry: InFlightSessionUrlRefresh
        val shouldLaunch: Boolean
        synchronized(lock) {
            if (isRevoked) throw CancellationException("流缓存会话已取消")
            if (remoteUrl != failedUrl) {
                return remoteUrl
            }
            val active = inFlightRefreshes.values.firstOrNull { it.failedUrl == failedUrl && it.deferred.isActive }
            if (active != null) {
                active.waiterIds.add(waiterId)
                entry = active
                shouldLaunch = false
            } else {
                val created = InFlightSessionUrlRefresh(failedUrl = failedUrl)
                created.waiterIds.add(waiterId)
                inFlightRefreshes[created.id] = created
                entry = created
                shouldLaunch = true
            }
        }
        // Attach a child Job to observe immediate parent cancellation (Cancelling state) before await().
        // Only detach when callerContext itself is no longer active (ignore callerJob.cancelChildren() on active caller).
        val cancelObserver = callerContext[Job]?.let { Job(it) }
        var cancelHandle: kotlinx.coroutines.DisposableHandle? = null
        var createdJob: Job? = null
        var jobStarted = false
        try {
            cancelHandle = cancelObserver?.invokeOnCompletion { cause ->
                if (cause != null && !callerContext.isActive) {
                    detachRefreshWaiter(entry, waiterId)
                }
            }
            if (shouldLaunch) {
                val refreshJob = scope.launch(
                    context = refreshDispatcherForTest ?: EmptyCoroutineContext,
                    start = CoroutineStart.LAZY
                ) {
                    try {
                        synchronized(lock) {
                            if (isRevoked || inFlightRefreshes[entry.id] !== entry || entry.waiterIds.isEmpty()) {
                                throw CancellationException("流缓存会话已取消")
                            }
                        }
                        val fresh = refresher.invoke(trackId, failedUrl)
                        synchronized(lock) {
                            val wasActive = (inFlightRefreshes.remove(entry.id) === entry)
                            if (wasActive && !isRevoked && remoteUrl == failedUrl) {
                                remoteUrl = fresh
                            }
                        }
                        entry.deferred.complete(fresh)
                    } catch (t: Throwable) {
                        synchronized(lock) {
                            inFlightRefreshes.remove(entry.id, entry)
                        }
                        entry.deferred.completeExceptionally(t)
                    }
                }
                createdJob = refreshJob
                refreshJob.invokeOnCompletion { cause ->
                    if (cause != null) {
                        synchronized(lock) {
                            inFlightRefreshes.remove(entry.id, entry)
                        }
                        if (!entry.deferred.isCompleted) {
                            entry.deferred.completeExceptionally(cause)
                        }
                    }
                }
                onBeforeRefreshAttachJobForTest?.invoke()
                val shouldStart: Boolean
                synchronized(lock) {
                    entry.job = refreshJob
                    if (!callerContext.isActive) {
                        entry.waiterIds.remove(waiterId)
                    }
                    shouldStart = inFlightRefreshes[entry.id] === entry &&
                        !isRevoked &&
                        entry.waiterIds.isNotEmpty() &&
                        entry.deferred.isActive
                    if (!shouldStart) {
                        inFlightRefreshes.remove(entry.id, entry)
                    }
                }
                if (shouldStart) {
                    onBeforeRefreshStartForTest?.invoke()
                    val stillShouldStart: Boolean
                    synchronized(lock) {
                        if (!callerContext.isActive) {
                            entry.waiterIds.remove(waiterId)
                        }
                        stillShouldStart = inFlightRefreshes[entry.id] === entry &&
                            !isRevoked &&
                            entry.waiterIds.isNotEmpty() &&
                            entry.deferred.isActive
                        if (!stillShouldStart) {
                            inFlightRefreshes.remove(entry.id, entry)
                        }
                    }
                    if (stillShouldStart) {
                        jobStarted = true
                        if (!refreshJob.start()) {
                            synchronized(lock) {
                                inFlightRefreshes.remove(entry.id, entry)
                            }
                            if (!entry.deferred.isCompleted) {
                                entry.deferred.cancel(CancellationException("流缓存会话已取消"))
                            }
                        }
                    } else {
                        val cancelErr = CancellationException("流缓存会话已取消")
                        entry.deferred.cancel(cancelErr)
                        refreshJob.cancel(cancelErr)
                    }
                } else {
                    val cancelErr = CancellationException("流缓存会话已取消")
                    entry.deferred.cancel(cancelErr)
                    refreshJob.cancel(cancelErr)
                }
            }
            return try {
                entry.deferred.await()
            } catch (ce: CancellationException) {
                detachRefreshWaiter(entry, waiterId)
                throw ce
            }
        } finally {
            if (shouldLaunch && !jobStarted) {
                val unstarted = createdJob
                synchronized(lock) {
                    inFlightRefreshes.remove(entry.id, entry)
                }
                val cancelErr = CancellationException("流缓存会话已取消")
                if (!entry.deferred.isCompleted) {
                    entry.deferred.cancel(cancelErr)
                }
                if (unstarted != null && !unstarted.isCompleted) {
                    unstarted.cancel(cancelErr)
                }
            }
            cancelHandle?.dispose()
            cancelObserver?.complete()
        }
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
