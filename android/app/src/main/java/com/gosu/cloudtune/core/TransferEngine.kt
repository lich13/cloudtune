package com.gosu.cloudtune.core

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.exp
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject

data class ExportDownloadItem(
    val track: TrackSummary,
    val relativeSubpath: String
)

fun interface StagedFileExporter {
    suspend fun export(
        stagedFile: File,
        relativeSubpath: String,
        accountId: String,
        exportTreeUri: String?
    ): String
}

data class StagedDownloadManifest(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val taskId: String,
    val accountHash: String,
    val trackId: String,
    val fileName: String,
    val relativeSubpath: String,
    val totalSize: Long,
    val partCount: Int,
    val state: String,
    val exportTreeUri: String? = null,
    val completedIntervals: List<ByteInterval> = emptyList(),
    /** Queue position; persisted as the array order of transfers.json. */
    val order: Long = 0L
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
    }
}

private class PositionedStagingFile(
    val file: File,
    private val sidecarFile: File?,
    initialIntervals: List<ByteInterval> = emptyList()
) : AutoCloseable {
    private val lock = Any()
    private val sidecarLock = Any()
    private val raf: RandomAccessFile
    private val channel: FileChannel
    private val completed: DisjointByteIntervals
    private var dirtyBytesSincePersist: Long = 0L
    private var lastSidecarPersistNs: Long = System.nanoTime()
    private var mutationSeq: Long = 0L
    private var persistedSeq: Long = 0L
    private var closed = false

    init {
        file.parentFile?.mkdirs()
        raf = RandomAccessFile(file, "rw")
        channel = raf.channel
        val merged = DisjointByteIntervals(initialIntervals)
        if (sidecarFile != null && sidecarFile.isFile) {
            for (span in TransferIntervalCodec.readFromFile(sidecarFile)) {
                merged.insert(span.start, span.endExclusive)
            }
        }
        val diskLen = runCatching { channel.size().coerceAtLeast(0L) }.getOrDefault(0L)
        if (diskLen <= 0L) {
            merged.clamp(0L)
        } else {
            merged.clamp(diskLen)
        }
        completed = merged
    }

    fun currentIntervalsSnapshot(): DisjointByteIntervals = synchronized(lock) {
        completed.copy()
    }

    private fun persistLatestSidecar() {
        val sidecar = sidecarFile ?: return
        synchronized(sidecarLock) {
            val (seq, snapshot) = synchronized(lock) {
                if (mutationSeq <= persistedSeq) {
                    return
                }
                dirtyBytesSincePersist = 0L
                mutationSeq to completed.intervals
            }
            val writeResult = runCatching { TransferIntervalCodec.writeToFile(sidecar, snapshot) }
            if (writeResult.isSuccess) {
                synchronized(lock) {
                    if (seq > persistedSeq) persistedSeq = seq
                    lastSidecarPersistNs = System.nanoTime()
                }
            } else {
                val err = writeResult.exceptionOrNull()
                runCatching {
                    android.util.Log.w(
                        "CloudTuneCore",
                        "PositionedStagingFile.persistSidecar failed: ${err?.javaClass?.simpleName}"
                    )
                }
            }
        }
    }

    fun writePositioned(bytes: ByteArray, offsetInBuf: Int, length: Int, filePosition: Long) {
        if (length <= 0) return
        val buf = ByteBuffer.wrap(bytes, offsetInBuf, length)
        var pos = filePosition
        while (buf.hasRemaining()) {
            val n = channel.write(buf, pos)
            if (n <= 0) throw IOException("定位写入暂存文件返回 $n 字节")
            pos += n.toLong()
        }
        var shouldPersist = false
        synchronized(lock) {
            val wasEmpty = completed.isEmpty
            completed.insertLength(filePosition, length.toLong())
            mutationSeq += 1L
            dirtyBytesSincePersist += length.toLong()
            val nowNs = System.nanoTime()
            if (sidecarFile != null && (wasEmpty || (dirtyBytesSincePersist >= SIDECAR_FLUSH_MIN_BYTES && (nowNs - lastSidecarPersistNs) >= SIDECAR_FLUSH_MIN_INTERVAL_NS))) {
                dirtyBytesSincePersist = 0L
                lastSidecarPersistNs = nowNs
                shouldPersist = true
            }
        }
        if (shouldPersist) {
            persistLatestSidecar()
        }
    }

    fun flushSidecarNow() {
        persistLatestSidecar()
    }

    fun syncAndClose(expectedTotalBytes: Long?) {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        try {
            if (expectedTotalBytes != null && expectedTotalBytes > 0L) {
                channel.truncate(expectedTotalBytes)
            }
            channel.force(false)
        } finally {
            runCatching { channel.close() }
            runCatching { raf.close() }
        }
        // A failed export retries from the sidecar, so it has to say the download is complete.
        persistLatestSidecar()
    }

    override fun close() {
        val alreadyClosed = synchronized(lock) {
            if (closed) true else {
                closed = true
                false
            }
        }
        if (alreadyClosed) return
        persistLatestSidecar()
        runCatching { channel.close() }
        runCatching { raf.close() }
    }

    private companion object {
        const val SIDECAR_FLUSH_MIN_BYTES = 1_572_864L
        const val SIDECAR_FLUSH_MIN_INTERVAL_NS = 2_500_000_000L
    }
}

private object TransferIntervalCodec {
    fun toJsonArray(intervals: List<ByteInterval>): JSONArray {
        val arr = JSONArray()
        for (span in intervals) {
            if (span.endExclusive > span.start) {
                arr.put(JSONObject().put("start", span.start).put("endExclusive", span.endExclusive))
            }
        }
        return arr
    }

    fun fromJsonArray(arr: JSONArray?): List<ByteInterval> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<ByteInterval>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val start = obj.optLong("start", -1L)
            val end = obj.optLong("endExclusive", -1L)
            if (start >= 0L && end > start) {
                out.add(ByteInterval(start, end))
            }
        }
        return out
    }

    fun writeToFile(file: File, intervals: List<ByteInterval>) {
        AtomicFileIO.writeText(file, toJsonArray(intervals).toString(), syncToDisk = false)
    }

    fun readFromFile(file: File): List<ByteInterval> {
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        return fromJsonArray(runCatching { JSONArray(raw) }.getOrNull())
    }
}

private class DynamicLeaseCoordinator(
    missingRanges: List<ByteInterval>,
    leaseSize: Long,
    private val nanoClock: () -> Long
) {
    sealed interface LeaseClaimOutcome {
        data class Claimed(val interval: ByteInterval) : LeaseClaimOutcome
        data class WaitForCooldown(val delayMs: Long) : LeaseClaimOutcome
        data object Exhausted : LeaseClaimOutcome
    }

    private class ActiveWorkerLease(
        var cursor: Long,
        var endExclusive: Long,
        var lastSplitNs: Long
    )

    private val lock = Any()
    private val pendingLeases = ArrayDeque<ByteInterval>()
    private val activeWorkers = HashMap<Int, ActiveWorkerLease>()
    private var splitCount = 0

    init {
        val step = leaseSize.coerceAtLeast(65_536L)
        for (range in missingRanges) {
            if (range.endExclusive <= range.start) continue
            var cursor = range.start
            while (cursor < range.endExclusive) {
                val gridNext = ((cursor / step) + 1L) * step
                val nextEnd = minOf(range.endExclusive, maxOf(cursor + 1L, gridNext))
                pendingLeases.addLast(ByteInterval(cursor, nextEnd))
                cursor = nextEnd
            }
        }
    }

    fun hasPendingLeases(): Boolean = synchronized(lock) { pendingLeases.isNotEmpty() }

    fun claimNextLease(workerId: Int, allowStealing: Boolean): LeaseClaimOutcome = synchronized(lock) {
        activeWorkers.remove(workerId)
        if (pendingLeases.isNotEmpty()) {
            val next = pendingLeases.removeFirst()
            activeWorkers[workerId] = ActiveWorkerLease(next.start, next.endExclusive, nanoClock())
            return LeaseClaimOutcome.Claimed(next)
        }
        if (!allowStealing || splitCount >= MAX_SPLITS_PER_TASK) return LeaseClaimOutcome.Exhausted
        val nowNs = nanoClock()
        var targetId: Int? = null
        var largestRemaining = 0L
        var shortestCooldownNs = Long.MAX_VALUE
        for ((otherId, state) in activeWorkers) {
            val rem = state.endExclusive - state.cursor
            if (rem < MIN_SPLIT_REMAINING_BYTES) continue
            val elapsedNs = (nowNs - state.lastSplitNs).coerceAtLeast(0L)
            if (elapsedNs < SPLIT_COOLDOWN_NS) {
                val remNs = SPLIT_COOLDOWN_NS - elapsedNs
                if (remNs < shortestCooldownNs) shortestCooldownNs = remNs
                continue
            }
            if (rem > largestRemaining) {
                largestRemaining = rem
                targetId = otherId
            }
        }
        val victim = targetId?.let { activeWorkers[it] }
        if (victim == null) {
            if (shortestCooldownNs < Long.MAX_VALUE) {
                val waitMs = ((shortestCooldownNs + 999_999L) / 1_000_000L).coerceIn(10L, 250L)
                return LeaseClaimOutcome.WaitForCooldown(waitMs)
            }
            return LeaseClaimOutcome.Exhausted
        }
        val rem = victim.endExclusive - victim.cursor
        val mid = victim.cursor + (rem / 2L)
        if (mid <= victim.cursor || mid >= victim.endExclusive) return LeaseClaimOutcome.Exhausted
        val stolen = ByteInterval(mid, victim.endExclusive)
        victim.endExclusive = mid
        victim.lastSplitNs = nowNs
        splitCount += 1
        activeWorkers[workerId] = ActiveWorkerLease(stolen.start, stolen.endExclusive, nowNs)
        LeaseClaimOutcome.Claimed(stolen)
    }

    /** Publishes the worker's progress and returns where its lease currently ends (it shrinks when stolen from). */
    fun advanceAndReadLimit(workerId: Int, cursor: Long): Long = synchronized(lock) {
        val state = activeWorkers[workerId] ?: return cursor
        state.cursor = minOf(cursor, state.endExclusive)
        state.endExclusive
    }

    companion object {
        private const val MIN_SPLIT_REMAINING_BYTES = 1_048_576L
        private const val SPLIT_COOLDOWN_NS = 250_000_000L
        private const val MAX_SPLITS_PER_TASK = 32
    }
}

class TransferEngine(
    private val limiter: GlobalTransferLimiter,
    private val opener: UpstreamStreamOpener = OkHttpUpstreamStreamOpener(),
    private val onActivityChangeInitial: ((TransferSnapshotPayload, Boolean) -> Unit)? = null,
    private val nanoClock: () -> Long = { System.nanoTime() },
    private val urlRefresher: (suspend (String, String?) -> String)? = null,
    private val edgeUrlRecorder: ((String, String) -> Unit)? = null,
    private val cachedFileResolver: ((String, String, Long?) -> File?)? = null,
    private val isOnline: () -> Boolean = { true },
    private val awaitOnline: suspend () -> Unit = {},
    private val urlResolver: suspend (String) -> String
) {
    /** Media URL shared by the workers of one download: a redirect is adopted once, a burst of 403s refreshes once. */
    private inner class TaskUrl(val trackId: String, resolved: String) {
        private val refreshLock = Mutex()
        private val currentUrl = AtomicReference(resolved)
        val current: String get() = currentUrl.get()

        fun adoptRedirect(requestedUrl: String, finalUrl: String?) {
            if (finalUrl.isNullOrEmpty() || finalUrl == requestedUrl) return
            if (currentUrl.compareAndSet(requestedUrl, finalUrl)) {
                edgeUrlRecorder?.invoke(trackId, finalUrl)
            }
        }

        suspend fun refresh(failedUrl: String) = refreshLock.withLock {
            if (current == failedUrl) {
                currentUrl.set(urlRefresher?.invoke(trackId, failedUrl) ?: urlResolver(trackId))
            }
        }
    }

    private class InFlightCacheDownload(
        val workerId: UUID,
        val cacheKey: String,
        val statusId: String,
        val accountHash: String?,
        val expectedSizeBytes: Long?,
        val waiterIds: MutableSet<UUID>,
        val deferred: Deferred<File>
    )

    private class TaskSpeedCounter(initialBytes: Long, startNs: Long) {
        val transferredBytes = AtomicLong(initialBytes)
        val windowDeltaBytes = AtomicLong(0L)
        @Volatile var lastSampleNs: Long = startNs
        @Volatile var emaSpeedBps: Double = 0.0
        @Volatile var currentSpeedBps: Long = 0L

        fun addDelta(delta: Long, nowNs: Long): Boolean {
            transferredBytes.addAndGet(delta)
            windowDeltaBytes.addAndGet(delta)
            return sampleIfElapsed(nowNs, minWindowNs = SPEED_SAMPLE_WINDOW_NS, allowProvisional = true)
        }

        fun sampleForSnapshot(nowNs: Long): Long {
            sampleIfElapsed(nowNs, minWindowNs = SPEED_SAMPLE_WINDOW_NS, allowProvisional = true)
            return currentSpeedBps
        }

        private fun sampleIfElapsed(nowNs: Long, minWindowNs: Long, allowProvisional: Boolean): Boolean {
            synchronized(this) {
                val elapsedNs = nowNs - lastSampleNs
                if (elapsedNs >= minWindowNs) {
                    val delta = windowDeltaBytes.getAndSet(0L)
                    lastSampleNs = nowNs
                    val dtSec = elapsedNs.toDouble() / 1_000_000_000.0
                    if (delta > 0L && dtSec > 0.0) {
                        val instRate = delta.toDouble() / dtSec
                        emaSpeedBps = if (emaSpeedBps <= 0.0) {
                            instRate
                        } else {
                            val alpha = 1.0 - exp(-dtSec / EMA_TAU_SECONDS)
                            alpha * instRate + (1.0 - alpha) * emaSpeedBps
                        }
                        currentSpeedBps = emaSpeedBps.roundToLong().coerceAtLeast(0L)
                    } else if (delta == 0L && elapsedNs >= 1_500_000_000L) {
                        val decayed = emaSpeedBps * exp(-dtSec / EMA_TAU_SECONDS)
                        emaSpeedBps = if (decayed < 1024.0) 0.0 else decayed
                        currentSpeedBps = emaSpeedBps.roundToLong().coerceAtLeast(0L)
                    }
                    return true
                } else if (allowProvisional && currentSpeedBps == 0L) {
                    val pending = windowDeltaBytes.get()
                    if (pending > 0L) {
                        val safeElapsed = elapsedNs.coerceAtLeast(10_000_000L)
                        val initial = (pending.toDouble() * 1_000_000_000.0) / safeElapsed.toDouble()
                        emaSpeedBps = initial
                        currentSpeedBps = initial.roundToLong().coerceAtLeast(0L)
                        return true
                    }
                }
                return false
            }
        }
    }

    private val scopeExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, err ->
        if (err !is CancellationException) {
            runCatching { android.util.Log.w("CloudTuneCore", "TransferEngine uncaught: ${err.javaClass.simpleName}") }
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeExceptionHandler)
    private val persistLock = Any()
    private val cacheDownloadLock = Any()
    private val notifyLock = Any()
    private val statuses = ConcurrentHashMap<String, TransferStatus>()
    private val statusAccountHashes = ConcurrentHashMap<String, String>()
    private val manifests = ConcurrentHashMap<String, StagedDownloadManifest>()
    private val manifestAccountKeys = ConcurrentHashMap<String, String>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val activeStagingFiles = ConcurrentHashMap<String, PositionedStagingFile>()
    private val speedCounters = ConcurrentHashMap<String, TaskSpeedCounter>()
    private val exportTaskSemaphore = Semaphore(MAX_CONCURRENT_EXPORT_JOBS)
    private val exportOrder = AtomicLong(0L)
    private val inFlightCacheDownloads = HashMap<String, InFlightCacheDownload>()
    @Volatile private var onActivityChange: ((TransferSnapshotPayload, Boolean) -> Unit)? = onActivityChangeInitial
    private var lastNotifiedHasActive: Boolean = false
    private var lastThrottledPushNs: Long = 0L
    internal var retryDelayBaseMs: Long = 250L

    fun setOnActivityChange(listener: ((TransferSnapshotPayload, Boolean) -> Unit)?) {
        val snap = snapshot()
        synchronized(notifyLock) {
            onActivityChange = listener
            lastNotifiedHasActive = snap.hasActiveItems
            lastThrottledPushNs = nanoClock()
        }
    }

    fun hasActiveTransfers(): Boolean = statuses.values.any { it.isActive }

    private fun notifyActivityChanged(force: Boolean = false) {
        val listener = onActivityChange ?: return
        val nowNs = nanoClock()
        var allowPush = force
        if (!allowPush) {
            synchronized(notifyLock) {
                if (nowNs - lastThrottledPushNs >= SPEED_SAMPLE_WINDOW_NS) {
                    allowPush = true
                }
            }
        }
        if (!allowPush) return
        val snap = snapshot()
        val active = snap.hasActiveItems
        val shouldDispatch = synchronized(notifyLock) {
            val transitioned = active != lastNotifiedHasActive
            lastNotifiedHasActive = active
            val timedReady = active && (nowNs - lastThrottledPushNs >= SPEED_SAMPLE_WINDOW_NS)
            if (force || transitioned || timedReady) {
                lastThrottledPushNs = nowNs
                true
            } else {
                false
            }
        }
        if (shouldDispatch) {
            listener.invoke(snap, active)
        }
    }

    fun snapshot(): TransferSnapshotPayload {
        val nowNs = nanoClock()
        for ((taskId, counter) in speedCounters.entries) {
            val sampledBps = counter.sampleForSnapshot(nowNs)
            val totalDone = counter.transferredBytes.get()
            statuses.computeIfPresent(taskId) { _, prev ->
                if (prev.state == "running") {
                    val clamped = prev.totalBytes?.let { minOf(totalDone, it) } ?: totalDone
                    prev.copy(transferredBytes = maxOf(prev.transferredBytes, clamped), bytesPerSecond = sampledBps)
                } else {
                    prev
                }
            }
        }
        val list = statuses.values.sortedWith(compareBy({ it.state == "completed" }, { it.order }, { it.id }))
        val speed = list.filter { it.state == "running" || it.state == "streaming" }
            .sumOf { it.bytesPerSecond }
        return TransferSnapshotPayload(speed, list)
    }

    fun updateExternalTransferStatus(id: String, status: TransferStatus?, accountHash: String? = null) {
        val prev = statuses[id]
        if (status != null) {
            statuses[id] = status
            if (accountHash != null) {
                statusAccountHashes[id] = accountHash
            }
            // Nothing follows a drop to zero speed, so throttling it would leave the old speed on screen.
            val stalled = prev != null && prev.bytesPerSecond > 0L && status.bytesPerSecond == 0L
            notifyActivityChanged(force = prev == null || prev.state != status.state || stalled)
        } else {
            val removed = statuses.remove(id) != null
            statusAccountHashes.remove(id)
            if (removed) {
                notifyActivityChanged(force = true)
            }
        }
    }

    fun restorePersistedDownloads(accountId: String, stagingRootDir: File, manifestsFile: File) {
        val targetHash = Cloud189Protocol.accountBucketHash(accountId)
        val (fileExisted, rawText) = synchronized(persistLock) {
            if (!manifestsFile.isFile) {
                false to null
            } else {
                true to runCatching { manifestsFile.readText(Charsets.UTF_8) }.getOrNull()
            }
        }

        var canCleanOrphanedStaging = !fileExisted
        if (rawText != null) {
            val parsedArr = runCatching { JSONArray(rawText) }.getOrNull()
            if (parsedArr != null) {
                canCleanOrphanedStaging = true
                for (i in 0 until parsedArr.length()) {
                    runCatching {
                        val o = parsedArr.optJSONObject(i) ?: return@runCatching
                        val savedHash = o.optString("accountHash").trim()
                        val legacyAccountId = o.optString("accountId").trim()
                        if (savedHash.isNotEmpty() && savedHash != targetHash) return@runCatching
                        if (legacyAccountId.isNotEmpty() && Cloud189Protocol.accountBucketHash(legacyAccountId) != targetHash) return@runCatching

                        val taskId = Cloud189Protocol.optNonBlank(o, "taskId") ?: return@runCatching
                        val trackId = Cloud189Protocol.optNonBlank(o, "trackId") ?: return@runCatching
                        val fileName = Cloud189Protocol.optNonBlank(o, "fileName") ?: return@runCatching
                        val rawState = o.optString("state", "paused")
                        val restoredState = if (rawState == "running") "paused" else rawState
                        val baseManifest = StagedDownloadManifest(
                            schemaVersion = StagedDownloadManifest.CURRENT_SCHEMA_VERSION,
                            taskId = taskId,
                            accountHash = targetHash,
                            trackId = trackId,
                            fileName = fileName,
                            relativeSubpath = o.optString("relativeSubpath", fileName).ifEmpty { fileName },
                            totalSize = o.optLong("totalSize", 0L).coerceAtLeast(0L),
                            partCount = o.optInt("partCount", 1).coerceAtLeast(1),
                            state = restoredState,
                            exportTreeUri = o.optString("exportTreeUri").takeIf { it.isNotEmpty() },
                            completedIntervals = TransferIntervalCodec.fromJsonArray(o.optJSONArray("completedIntervals")),
                            order = exportOrder.incrementAndGet()
                        )
                        val resolvedIntervals = loadEffectiveIntervalsForManifest(baseManifest, stagingRootDir)
                        val manifest = baseManifest.copy(completedIntervals = resolvedIntervals.intervals)
                        manifests[manifest.taskId] = manifest
                        manifestAccountKeys[manifest.taskId] = accountId
                        statusAccountHashes[manifest.taskId] = targetHash
                        val completed = if (manifest.totalSize > 0L) {
                            minOf(resolvedIntervals.totalCoveredBytes, manifest.totalSize)
                        } else {
                            resolvedIntervals.totalCoveredBytes
                        }
                        statuses[manifest.taskId] = TransferStatus(
                            id = manifest.taskId,
                            label = manifest.fileName,
                            kind = "download",
                            state = restoredState,
                            path = manifest.relativeSubpath,
                            canPause = false,
                            canResume = restoredState == "paused" || restoredState.startsWith("failed"),
                            canDelete = true,
                            bytesPerSecond = 0L,
                            transferredBytes = completed,
                            totalBytes = manifest.totalSize.takeIf { it > 0L },
                            order = manifest.order
                        )
                    }
                }
            }
        }

        // Clean unreferenced staging/ entries ONLY AFTER manifests are loaded!
        if (canCleanOrphanedStaging && stagingRootDir.isDirectory) {
            val referencedNames = HashSet<String>()
            for (m in manifests.values) {
                if (m.accountHash == targetHash) {
                    val safe = Cloud189Protocol.sanitizeFileName(m.taskId)
                    referencedNames.add("$safe.part")
                    referencedNames.add("$safe.part.intervals.json")
                }
            }
            val children = stagingRootDir.listFiles()
            if (children != null) {
                for (child in children) {
                    if (child.name !in referencedNames) {
                        child.deleteRecursively()
                    }
                }
            }
        }

        if (fileExisted) {
            notifyActivityChanged(force = true)
        }
    }

    fun cancelAll(accountId: String) {
        val targetHash = Cloud189Protocol.accountBucketHash(accountId)
        val manifestIter = manifests.entries.iterator()
        while (manifestIter.hasNext()) {
            val (id, m) = manifestIter.next()
            if (m.accountHash == targetHash) {
                jobs[id]?.cancel()
                speedCounters.remove(id)
                statuses.remove(id)
                statusAccountHashes.remove(id)
                manifests.remove(id)
                manifestAccountKeys.remove(id)
            }
        }
        val cacheTasksToCancel = ArrayList<InFlightCacheDownload>()
        synchronized(cacheDownloadLock) {
            val iter = inFlightCacheDownloads.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next().value
                if (entry.accountHash == null || entry.accountHash == targetHash) {
                    cacheTasksToCancel.add(entry)
                    iter.remove()
                }
            }
        }
        for (entry in cacheTasksToCancel) {
            entry.deferred.cancel()
            speedCounters.remove(entry.statusId)
            statuses.remove(entry.statusId)
            statusAccountHashes.remove(entry.statusId)
        }
        val hashIter = statusAccountHashes.entries.iterator()
        while (hashIter.hasNext()) {
            val (id, ownerHash) = hashIter.next()
            if (ownerHash == targetHash) {
                jobs[id]?.cancel()
                speedCounters.remove(id)
                statuses.remove(id)
                statusAccountHashes.remove(id)
            }
        }
        for (key in statuses.keys().toList()) {
            if (key.startsWith("stream:") || key.startsWith("prefetch:") || key.startsWith("playback:")) {
                val owner = statusAccountHashes[key]
                if (owner == null || owner == targetHash) {
                    speedCounters.remove(key)
                    statuses.remove(key)
                    statusAccountHashes.remove(key)
                }
            }
        }
        notifyActivityChanged(force = true)
    }

    fun hasInFlightCacheDownload(cacheFile: File, expectedSizeBytes: Long? = null): Boolean {
        val cacheKey = runCatching { cacheFile.canonicalPath }.getOrDefault(cacheFile.absolutePath)
        return synchronized(cacheDownloadLock) {
            val existing = inFlightCacheDownloads[cacheKey] ?: return@synchronized false
            existing.deferred.isActive &&
                (expectedSizeBytes == null || expectedSizeBytes <= 0L || existing.expectedSizeBytes == expectedSizeBytes)
        }
    }

    suspend fun downloadTrackToCache(
        track: TrackSummary,
        cacheManager: CacheManager,
        parallelThreads: Int,
        cacheLimitBytes: Long,
        kind: String = "playback",
        accountHash: String? = null
    ): File = withContext(Dispatchers.IO) {
        val expectedSize = track.sizeBytes.takeIf { it > 0L }
        cacheManager.existingCachedFile(track.id, expectedSizeBytes = expectedSize)?.let { return@withContext it }
        val dest = cacheManager.cacheFile(track.id, track.name)
        val cacheKey = runCatching { dest.canonicalPath }.getOrDefault(dest.absolutePath)
        val waiterId = UUID.randomUUID()

        while (true) {
            ensureActive()
            var incompatibleInFlight: Deferred<File>? = null
            var sharedDeferred: Deferred<File>? = null
            synchronized(cacheDownloadLock) {
                cacheManager.existingCachedFile(track.id, expectedSizeBytes = expectedSize)?.let { cached ->
                    return@withContext cached
                }
                val existing = inFlightCacheDownloads[cacheKey]
                if (existing != null && expectedSize != null && existing.expectedSizeBytes != expectedSize) {
                    incompatibleInFlight = existing.deferred
                } else if (existing != null) {
                    existing.waiterIds.add(waiterId)
                    if (kind == "playback") {
                        limiter.promoteOwner(cacheKey, TransferPriority.ACTIVE_STREAM_WINDOW)
                        statuses.computeIfPresent(existing.statusId) { _, prev -> prev.copy(kind = "playback") }
                    }
                    sharedDeferred = existing.deferred
                } else {
                    val initialPriority = if (kind == "prefetch") {
                        TransferPriority.NEXT_TRACK_PREFETCH
                    } else {
                        TransferPriority.ACTIVE_STREAM_WINDOW
                    }
                    val workerId = UUID.randomUUID()
                    val statusId = "$kind:${track.id}:$workerId"
                    statuses[statusId] = TransferStatus(
                        id = statusId,
                        label = track.name,
                        kind = kind,
                        state = "running",
                        totalBytes = track.sizeBytes.takeIf { it > 0L }
                    )
                    if (accountHash != null) {
                        statusAccountHashes[statusId] = accountHash
                    }
                    val created = scope.async(Dispatchers.IO) {
                        performCacheDownload(
                            workerId = workerId,
                            cacheKey = cacheKey,
                            statusId = statusId,
                            track = track,
                            dest = dest,
                            cacheManager = cacheManager,
                            parallelThreads = parallelThreads,
                            cacheLimitBytes = cacheLimitBytes,
                            priority = initialPriority
                        )
                    }
                    inFlightCacheDownloads[cacheKey] = InFlightCacheDownload(
                        workerId = workerId,
                        cacheKey = cacheKey,
                        statusId = statusId,
                        accountHash = accountHash,
                        expectedSizeBytes = expectedSize,
                        waiterIds = mutableSetOf(waiterId),
                        deferred = created
                    )
                    sharedDeferred = created
                }
            }
            val waitIncompatible = incompatibleInFlight
            if (waitIncompatible != null) {
                waitIncompatible.join()
                continue
            }
            notifyActivityChanged(force = true)

            val activeDeferred = requireNotNull(sharedDeferred)
            return@withContext try {
                activeDeferred.await()
            } catch (ce: CancellationException) {
                detachCacheDownloadWaiter(cacheKey, waiterId)
                throw ce
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    private fun detachCacheDownloadWaiter(cacheKey: String, waiterId: UUID) {
        var toCancel: InFlightCacheDownload? = null
        synchronized(cacheDownloadLock) {
            val existing = inFlightCacheDownloads[cacheKey] ?: return
            existing.waiterIds.remove(waiterId)
            if (existing.waiterIds.isEmpty()) {
                inFlightCacheDownloads.remove(cacheKey)
                toCancel = existing
            }
        }
        toCancel?.let {
            limiter.clearPromotedOwner(cacheKey)
            speedCounters.remove(it.statusId)
            statuses.remove(it.statusId)
            statusAccountHashes.remove(it.statusId)
            it.deferred.cancel()
            notifyActivityChanged(force = true)
        }
    }

    private suspend fun performCacheDownload(
        workerId: UUID,
        cacheKey: String,
        statusId: String,
        track: TrackSummary,
        dest: File,
        cacheManager: CacheManager,
        parallelThreads: Int,
        cacheLimitBytes: Long,
        priority: TransferPriority
    ): File = withContext(Dispatchers.IO) {
        val stagedFile = File(dest.parentFile, ".${dest.name}.$workerId.part")
        speedCounters[statusId] = TaskSpeedCounter(initialBytes = 0L, startNs = nanoClock())
        try {
            val totalSize = downloadToStagedFile(
                track = track,
                statusId = statusId,
                stagedFile = stagedFile,
                maxWorkers = parallelThreads.coerceIn(1, AccountSettings.MAX_CACHE_THREADS),
                priority = priority,
                ownerKey = cacheKey
            )
            cacheManager.promoteSessionPayloadToCache(
                trackId = track.id,
                stagedPayloadFile = stagedFile,
                destinationFile = dest,
                sizeBytes = totalSize,
                limitBytes = cacheLimitBytes,
                sourceExpectedSizeBytes = track.sizeBytes.takeIf { it > 0L }
            )
            dest
        } finally {
            limiter.clearPromotedOwner(cacheKey)
            synchronized(cacheDownloadLock) {
                if (inFlightCacheDownloads[cacheKey]?.workerId == workerId) {
                    inFlightCacheDownloads.remove(cacheKey)
                }
            }
            speedCounters.remove(statusId)
            statuses.remove(statusId)
            statusAccountHashes.remove(statusId)
            stagedFile.delete()
            notifyActivityChanged(force = true)
        }
    }

    /** Downloads the whole track without resume support and returns the verified file length. */
    private suspend fun downloadToStagedFile(
        track: TrackSummary,
        statusId: String,
        stagedFile: File,
        maxWorkers: Int,
        priority: TransferPriority,
        ownerKey: String
    ): Long {
        val url = TaskUrl(track.id, urlResolver(track.id))
        val (totalSize, supportsRange) = probeTarget(url, track.sizeBytes, priority, ownerKey)
        if (totalSize > 0L) {
            statuses.computeIfPresent(statusId) { _, prev -> prev.copy(totalBytes = totalSize) }
        }
        stagedFile.delete()
        PositionedStagingFile(stagedFile, sidecarFile = null).use { staging ->
            downloadWithDynamicLeases(
                taskId = statusId,
                url = url,
                totalSize = totalSize,
                supportsRange = supportsRange,
                workerCount = workerCountFor(totalSize, supportsRange, maxWorkers),
                priority = priority,
                ownerKey = ownerKey,
                stagingFile = staging
            )
            currentCoroutineContext().ensureActive()
            staging.syncAndClose(totalSize.takeIf { it > 0L })
        }
        return verifiedLength(stagedFile, totalSize)
    }

    private fun workerCountFor(totalSize: Long, supportsRange: Boolean, maxWorkers: Int): Int =
        if (supportsRange && totalSize >= 524_288L) maxWorkers else 1

    private fun verifiedLength(stagedFile: File, totalSize: Long): Long {
        val length = stagedFile.length()
        if (!stagedFile.isFile || (totalSize > 0L && length != totalSize)) {
            throw CloudTuneException("暂存文件长度不匹配：$length != $totalSize", reasonCode = "SIZE_MISMATCH")
        }
        return length
    }

    fun promoteInFlightCacheDownload(cacheFile: File) {
        val cacheKey = cacheFile.canonicalPath
        val statusIdToPromote = synchronized(cacheDownloadLock) {
            inFlightCacheDownloads[cacheKey]?.statusId
        } ?: return
        limiter.promoteOwner(cacheKey, TransferPriority.ACTIVE_STREAM_WINDOW)
        statuses.computeIfPresent(statusIdToPromote) { _, prev ->
            if (prev.kind == "prefetch") prev.copy(kind = "playback") else prev
        }
        notifyActivityChanged(force = true)
    }

    suspend fun downloadTrackToStandaloneFile(
        track: TrackSummary,
        destinationFile: File,
        parallelThreads: Int,
        accountHash: String? = null
    ): File = withContext(Dispatchers.IO) {
        val statusId = "playback:${track.id}"
        val ownerKey = "standalone:${destinationFile.canonicalPath}"
        if (!accountHash.isNullOrEmpty()) {
            statusAccountHashes[statusId] = accountHash
        }
        statuses[statusId] = TransferStatus(
            id = statusId,
            label = track.name,
            kind = "playback",
            state = "running",
            bytesPerSecond = 0L,
            transferredBytes = 0L,
            totalBytes = track.sizeBytes.takeIf { it > 0L }
        )
        speedCounters[statusId] = TaskSpeedCounter(initialBytes = 0L, startNs = nanoClock())
        notifyActivityChanged(force = true)

        destinationFile.parentFile?.mkdirs()
        val stagedFile = File(destinationFile.parentFile, ".${destinationFile.name}.${UUID.randomUUID()}.part")
        try {
            downloadToStagedFile(
                track = track,
                statusId = statusId,
                stagedFile = stagedFile,
                maxWorkers = parallelThreads.coerceIn(1, AccountSettings.MAX_DOWNLOAD_THREADS),
                priority = TransferPriority.ACTIVE_STREAM_WINDOW,
                ownerKey = ownerKey
            )
            AtomicFileIO.replaceAtomically(stagedFile, destinationFile)
            destinationFile
        } finally {
            speedCounters.remove(statusId)
            statuses.remove(statusId)
            statusAccountHashes.remove(statusId)
            stagedFile.delete()
            notifyActivityChanged(force = true)
        }
    }

    fun enqueueExportDownload(
        accountId: String,
        track: TrackSummary,
        relativeSubpath: String,
        parallelThreads: Int,
        stagingRootDir: File,
        manifestsFile: File,
        exportTreeUri: String? = null,
        exporter: StagedFileExporter
    ): String {
        return enqueueExportDownloads(
            accountId = accountId,
            items = listOf(ExportDownloadItem(track = track, relativeSubpath = relativeSubpath)),
            parallelThreads = parallelThreads,
            stagingRootDir = stagingRootDir,
            manifestsFile = manifestsFile,
            exportTreeUri = exportTreeUri,
            exporter = exporter
        ).first()
    }

    fun enqueueExportDownloads(
        accountId: String,
        items: List<ExportDownloadItem>,
        parallelThreads: Int,
        stagingRootDir: File,
        manifestsFile: File,
        exportTreeUri: String? = null,
        exporter: StagedFileExporter
    ): List<String> {
        if (items.isEmpty()) return emptyList()
        val partCount = parallelThreads.coerceIn(1, AccountSettings.MAX_DOWNLOAD_THREADS)
        val accountHash = Cloud189Protocol.accountBucketHash(accountId)
        val normalizedTreeUri = exportTreeUri?.takeIf { it.isNotBlank() }
        val taskIds = ArrayList<String>(items.size)

        for (entry in items) {
            val taskId = "download:${UUID.randomUUID()}"
            val manifest = StagedDownloadManifest(
                taskId = taskId,
                accountHash = accountHash,
                trackId = entry.track.id,
                fileName = entry.track.name,
                relativeSubpath = entry.relativeSubpath,
                totalSize = entry.track.sizeBytes,
                partCount = partCount,
                state = "running",
                exportTreeUri = normalizedTreeUri,
                order = exportOrder.incrementAndGet()
            )
            manifests[taskId] = manifest
            manifestAccountKeys[taskId] = accountId
            statusAccountHashes[taskId] = accountHash
            statuses[taskId] = TransferStatus(
                id = taskId,
                label = entry.track.name,
                kind = "download",
                state = "queued",
                path = entry.relativeSubpath,
                canPause = true,
                canResume = false,
                canDelete = true,
                totalBytes = entry.track.sizeBytes.takeIf { it > 0L },
                order = manifest.order
            )
            taskIds.add(taskId)
        }

        try {
            persistManifests(accountHash, manifestsFile)
        } catch (err: Throwable) {
            for (id in taskIds) {
                manifests.remove(id)
                manifestAccountKeys.remove(id)
                statuses.remove(id)
                statusAccountHashes.remove(id)
            }
            throw err
        }
        notifyActivityChanged(force = true)
        for (id in taskIds) {
            launchExport(id, accountId, stagingRootDir, manifestsFile, exporter)
        }
        return taskIds
    }

    fun pauseTransfer(id: String, manifestsFile: File) {
        val m = manifests[id] ?: return
        val liveStaging = activeStagingFiles[id]
        liveStaging?.flushSidecarNow()
        val stagingDir = manifestsFile.parentFile?.let { File(it, "staging") }
        val resolvedIntervalsObj = liveStaging?.currentIntervalsSnapshot()
            ?: if (stagingDir != null && stagingDir.isDirectory) {
                loadEffectiveIntervalsForManifest(m, stagingDir)
            } else {
                DisjointByteIntervals(m.completedIntervals)
            }
        val intervals = resolvedIntervalsObj.intervals
        val completedBytes = if (m.totalSize > 0L) {
            minOf(resolvedIntervalsObj.totalCoveredBytes, m.totalSize)
        } else {
            resolvedIntervalsObj.totalCoveredBytes
        }
        val previousStatus = statuses[id]
        val previousAccountHash = statusAccountHashes[id]
        val pausedManifest = m.copy(state = "paused", completedIntervals = intervals)
        manifests[id] = pausedManifest
        statusAccountHashes[id] = m.accountHash
        previousStatus?.let {
            statuses[id] = it.copy(
                state = "paused",
                canPause = false,
                canResume = true,
                bytesPerSecond = 0L,
                transferredBytes = maxOf(it.transferredBytes, completedBytes)
            )
        }
        try {
            persistManifests(m.accountHash, manifestsFile)
        } catch (err: Throwable) {
            // Disk full (ENOSPC): the job was not cancelled yet, so roll back and let it keep running.
            manifests[id] = m
            if (previousStatus != null) statuses[id] = previousStatus else statuses.remove(id)
            if (previousAccountHash != null) statusAccountHashes[id] = previousAccountHash else statusAccountHashes.remove(id)
            notifyActivityChanged(force = true)
            throw err
        }
        jobs[id]?.cancel()
        speedCounters.remove(id)
        notifyActivityChanged(force = true)
    }

    fun resumeTransfer(
        id: String,
        stagingRootDir: File,
        manifestsFile: File,
        updatedExportTreeUri: String? = null,
        exporter: StagedFileExporter
    ) {
        val current = manifests[id] ?: return
        val previousStatus = statuses[id]
        val previousAccountHash = statusAccountHashes[id]
        val nextTreeUri = updatedExportTreeUri?.takeIf { it.isNotBlank() } ?: current.exportTreeUri
        val m = current.copy(state = "running", exportTreeUri = nextTreeUri)
        val accountKey = manifestAccountKeys[id] ?: m.accountHash
        manifests[id] = m
        statusAccountHashes[id] = m.accountHash
        previousStatus?.let {
            statuses[id] = it.copy(state = "queued", canPause = true, canResume = false)
        }
        try {
            persistManifests(m.accountHash, manifestsFile)
        } catch (err: Throwable) {
            manifests[id] = current
            if (previousStatus != null) statuses[id] = previousStatus else statuses.remove(id)
            if (previousAccountHash != null) statusAccountHashes[id] = previousAccountHash else statusAccountHashes.remove(id)
            notifyActivityChanged(force = true)
            throw err
        }
        notifyActivityChanged(force = true)
        launchExport(id, accountKey, stagingRootDir, manifestsFile, exporter)
    }

    fun deleteTransfer(id: String, stagingRootDir: File, manifestsFile: File) {
        val removedManifest = manifests.remove(id)
        val removedAccountKey = manifestAccountKeys.remove(id)
        val removedStatus = statuses.remove(id)
        val removedStatusHash = statusAccountHashes.remove(id)
        if (removedManifest != null) {
            try {
                // Persist updated manifest BEFORE removing staging files so ENOSPC rolls back cleanly without orphan loss!
                persistManifests(removedManifest.accountHash, manifestsFile)
            } catch (err: Throwable) {
                manifests[id] = removedManifest
                if (removedAccountKey != null) manifestAccountKeys[id] = removedAccountKey
                if (removedStatus != null) statuses[id] = removedStatus
                if (removedStatusHash != null) statusAccountHashes[id] = removedStatusHash
                notifyActivityChanged(force = true)
                throw err
            }
        }
        speedCounters.remove(id)
        val job = jobs[id]
        job?.cancel()
        // The cancelled job writes its sidecar one last time while closing, so delete after it ended.
        val deleteStagedFiles = {
            val safe = Cloud189Protocol.sanitizeFileName(id)
            File(stagingRootDir, "$safe.part").delete()
            File(stagingRootDir, "$safe.part.intervals.json").delete()
        }
        if (job != null) job.invokeOnCompletion { deleteStagedFiles() } else deleteStagedFiles()
        notifyActivityChanged(force = true)
    }

    /** The semaphore is FIFO, so one suspended coroutine per waiting task is the whole queue. */
    private fun launchExport(
        id: String,
        accountKey: String,
        stagingRootDir: File,
        manifestsFile: File,
        exporter: StagedFileExporter
    ) {
        val previous = jobs[id]
        // UNDISPATCHED joins the semaphore queue on the caller thread, so tasks start in enqueue order.
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            previous?.cancelAndJoin()
            while (true) {
                val finished = exportTaskSemaphore.withPermit {
                    yield() // move off the caller thread before any blocking IO
                    val manifest = manifests[id]?.takeIf { it.state == "running" } ?: return@launch
                    updateActiveExportState(id, "running")
                    runExportWorkflow(manifest, accountKey, stagingRootDir, manifestsFile, exporter)
                }
                if (finished) return@launch
                updateActiveExportState(id, "waiting_network")
                awaitOnline()
                updateActiveExportState(id, "queued")
            }
        }
        jobs[id] = job
        job.invokeOnCompletion { jobs.remove(id, job) }
    }

    private fun updateActiveExportState(id: String, state: String) {
        statuses.computeIfPresent(id) { _, prev ->
            // A pause that landed first owns the state.
            if (prev.canPause) prev.copy(state = state, bytesPerSecond = 0L) else prev
        }
        notifyActivityChanged(force = true)
    }

    /** Returns false when the task must wait for the network before running again. */
    private suspend fun runExportWorkflow(
        manifest: StagedDownloadManifest,
        accountKey: String,
        stagingRootDir: File,
        manifestsFile: File,
        exporter: StagedFileExporter
    ): Boolean {
        val id = manifest.taskId
        val safe = Cloud189Protocol.sanitizeFileName(id)
        val stagedFile = File(stagingRootDir, "$safe.part")
        val sidecarFile = File(stagingRootDir, "$safe.part.intervals.json")
        stagingRootDir.mkdirs()
        var inNetworkPhase = false
        try {
            // Fast-path: if the track is already present in local media cache, export directly with 0 network bytes!
            val cachedFile = cachedFileResolver?.invoke(
                accountKey,
                manifest.trackId,
                manifest.totalSize.takeIf { it > 0L }
            )
            if (cachedFile != null && cachedFile.isFile && cachedFile.length() > 0L) {
                val cachedLen = cachedFile.length()
                exporter.export(
                    stagedFile = cachedFile,
                    relativeSubpath = manifest.relativeSubpath,
                    accountId = accountKey,
                    exportTreeUri = manifest.exportTreeUri
                )
                stagedFile.delete()
                sidecarFile.delete()
                markExportCompleted(manifest, cachedLen, manifestsFile)
                return true
            }

            if (!isOnline()) return false
            inNetworkPhase = true
            val url = TaskUrl(manifest.trackId, urlResolver(manifest.trackId))
            val (totalSize, supportsRange) = probeTarget(
                url = url,
                fallbackSize = manifest.totalSize,
                priority = TransferPriority.USER_EXPORT_DOWNLOAD,
                ownerKey = id
            )
            val workerCount = workerCountFor(
                totalSize,
                supportsRange,
                maxWorkers = manifest.partCount.coerceIn(1, AccountSettings.MAX_DOWNLOAD_THREADS)
            )

            var knownIntervals = manifest.completedIntervals
            if (!supportsRange && !DisjointByteIntervals(knownIntervals).isComplete(totalSize)) {
                knownIntervals = emptyList()
                stagedFile.delete()
                sidecarFile.delete()
            }

            PositionedStagingFile(stagedFile, sidecarFile, knownIntervals).use { staging ->
                activeStagingFiles[id] = staging
                try {
                    val initialIntervals = staging.currentIntervalsSnapshot()
                    // Memory only: a restart re-probes the size and takes its progress from the sidecar.
                    manifests.computeIfPresent(id) { _, latest ->
                        latest.copy(
                            totalSize = totalSize,
                            completedIntervals = initialIntervals.intervals
                        )
                    }
                    val resumedCompleted = if (totalSize > 0L) {
                        minOf(initialIntervals.totalCoveredBytes, totalSize)
                    } else {
                        initialIntervals.totalCoveredBytes
                    }
                    speedCounters[id] = TaskSpeedCounter(initialBytes = resumedCompleted, startNs = nanoClock())
                    statuses.computeIfPresent(id) { _, prev ->
                        prev.copy(
                            transferredBytes = resumedCompleted,
                            totalBytes = totalSize.takeIf { it > 0L }
                        )
                    }

                    downloadWithDynamicLeases(
                        taskId = id,
                        url = url,
                        totalSize = totalSize,
                        supportsRange = supportsRange,
                        workerCount = workerCount,
                        priority = TransferPriority.USER_EXPORT_DOWNLOAD,
                        ownerKey = id,
                        stagingFile = staging
                    )
                    currentCoroutineContext().ensureActive()
                    staging.syncAndClose(totalSize.takeIf { it > 0L })
                } finally {
                    activeStagingFiles.remove(id, staging)
                }
            }
            inNetworkPhase = false

            verifiedLength(stagedFile, totalSize)

            exporter.export(
                stagedFile = stagedFile,
                relativeSubpath = manifest.relativeSubpath,
                accountId = accountKey,
                exportTreeUri = manifest.exportTreeUri
            )
            stagedFile.delete()
            sidecarFile.delete()

            markExportCompleted(manifest, totalSize, manifestsFile)
        } catch (err: Exception) {
            // Errors raised by our own cancellation must not overwrite the paused state.
            currentCoroutineContext().ensureActive()
            if (inNetworkPhase && !isOnline() &&
                generateSequence<Throwable>(err) { it.cause }.take(8).any { it is IOException }
            ) {
                return false
            }
            manifests.computeIfPresent(id) { _, latest ->
                latest.copy(
                    state = "paused",
                    completedIntervals = loadEffectiveIntervalsForManifest(latest, stagingRootDir).intervals
                )
            }
            statuses.computeIfPresent(id) { _, prev ->
                prev.copy(
                    state = "failed: ${err.message ?: "导出失败"}",
                    canPause = false,
                    canResume = true,
                    bytesPerSecond = 0L
                )
            }
            persistFinishedExport(manifest.accountHash, manifestsFile)
        } finally {
            speedCounters.remove(id)
        }
        return true
    }

    private fun markExportCompleted(manifest: StagedDownloadManifest, totalBytes: Long, manifestsFile: File) {
        val id = manifest.taskId
        manifests.remove(id) ?: return // deleted or logged out while exporting
        manifestAccountKeys.remove(id)
        statuses.computeIfPresent(id) { _, prev ->
            prev.copy(
                state = "completed",
                canPause = false,
                canResume = false,
                bytesPerSecond = 0L,
                transferredBytes = totalBytes,
                totalBytes = totalBytes.takeIf { it > 0L }
            )
        }
        persistFinishedExport(manifest.accountHash, manifestsFile)
    }

    /** The outcome is already in memory; a full disk must neither hide it nor turn a success into a failure. */
    private fun persistFinishedExport(accountHash: String, manifestsFile: File) {
        try {
            persistManifests(accountHash, manifestsFile)
        } catch (err: IOException) {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "cache",
                op = "cache_download",
                reasonCode = CloudTuneDiagLog.classifyThrowableReason(err),
                exc = CloudTuneDiagLog.describeExceptionChain(err)
            )
        }
        notifyActivityChanged(force = true)
    }

    /** Returns the total size and whether the upstream honours Range. */
    private suspend fun probeTarget(
        url: TaskUrl,
        fallbackSize: Long,
        priority: TransferPriority,
        ownerKey: String?
    ): Pair<Long, Boolean> = withContext(Dispatchers.IO) {
        for (attempt in 0 until 2) {
            val requestUrl = url.current
            val outcome: Pair<Long, Boolean>? = limiter.withPermit(priority = priority, ownerKey = ownerKey) {
                val opened = opener.openWithCancelAbort(requestUrl, "bytes=0-0")
                opened.useWithCancelAbort { abortedFlag ->
                    if (opened.statusCode in EXPIRED_URL_STATUS_CODES && attempt == 0) {
                        opened.abortImmediately()
                        null
                    } else {
                        if (opened.statusCode != 200 && opened.statusCode != 206) {
                            throw CloudTuneException(
                                "探测媒体长度失败 (HTTP ${opened.statusCode})",
                                httpStatusCode = opened.statusCode
                            )
                        }
                        val probeContentLength = Cloud189Protocol.headerValue(opened.headers, "content-length")
                        val probeContentRange = Cloud189Protocol.headerValue(opened.headers, "content-range")
                        if (opened.statusCode == 206 && probeContentLength == "1") {
                            runCatching { while (opened.bodyStream.read() >= 0) { /* drain 1-byte probe for keep-alive */ } }
                        }
                        val total = opened.totalSize
                            ?: RangeHeaderValidator.extractFullAssetLength(
                                statusCode = opened.statusCode,
                                requestHadRange = opened.statusCode == 206,
                                contentRangeHeader = probeContentRange,
                                contentLengthHeader = probeContentLength
                            )
                            ?: fallbackSize
                        if (!abortedFlag.get()) url.adoptRedirect(requestUrl, opened.finalUrl)
                        maxOf(total, fallbackSize) to opened.supportsRange
                    }
                }
            }
            if (outcome != null) return@withContext outcome
            url.refresh(requestUrl)
        }
        throw CloudTuneException("探测媒体长度失败")
    }

    private suspend fun downloadWithDynamicLeases(
        taskId: String,
        url: TaskUrl,
        totalSize: Long,
        supportsRange: Boolean,
        workerCount: Int,
        priority: TransferPriority,
        ownerKey: String?,
        stagingFile: PositionedStagingFile
    ) = withContext(Dispatchers.IO) {
        if (!supportsRange || totalSize <= 0L) {
            val end = totalSize.takeIf { it > 0L } ?: Long.MAX_VALUE
            downloadLease(0, ByteInterval(0L, end), null, taskId, url, priority, ownerKey, stagingFile, ByteArray(131_072))
            return@withContext
        }

        val missing = stagingFile.currentIntervalsSnapshot().missingRanges(0L, totalSize)
        if (missing.isEmpty()) return@withContext

        val clampedWorkers = workerCount.coerceAtLeast(1)
        val fairShare = (totalSize + clampedWorkers.toLong() - 1L) / clampedWorkers.toLong()
        val leaseSize = minOf(BOUNDED_RANGE_SLICE_BYTES, maxOf(65_536L, fairShare))
        val coordinator = DynamicLeaseCoordinator(missing, leaseSize, nanoClock)

        coroutineScope {
            (0 until clampedWorkers).map { workerId ->
                async(Dispatchers.IO) {
                    val buf = ByteArray(131_072)
                    while (true) {
                        ensureActive()
                        val allowSteal = if (coordinator.hasPendingLeases()) {
                            false
                        } else {
                            limiter.availableSharedPermits() > 0 && !limiter.hasHigherPriorityWaiters(priority)
                        }
                        when (val outcome = coordinator.claimNextLease(workerId, allowSteal)) {
                            is DynamicLeaseCoordinator.LeaseClaimOutcome.Claimed -> {
                                downloadLease(
                                    workerId, outcome.interval, coordinator, taskId, url, priority, ownerKey, stagingFile, buf
                                )
                            }
                            is DynamicLeaseCoordinator.LeaseClaimOutcome.WaitForCooldown -> {
                                delay(outcome.delayMs)
                            }
                            DynamicLeaseCoordinator.LeaseClaimOutcome.Exhausted -> break
                        }
                    }
                }
            }.awaitAll()
        }

        val remainingMissing = stagingFile.currentIntervalsSnapshot().missingRanges(0L, totalSize)
        if (remainingMissing.isNotEmpty()) {
            throw CloudTuneException("动态分片未完整覆盖目标区间（剩余 ${remainingMissing.size} 段缺口）")
        }
    }

    /**
     * Downloads [lease] in bounded Range requests. Without a [coordinator] the upstream ignores Range,
     * so a single request covers everything and every retry starts over ([Long.MAX_VALUE] = unknown length).
     */
    private suspend fun downloadLease(
        workerId: Int,
        lease: ByteInterval,
        coordinator: DynamicLeaseCoordinator?,
        taskId: String,
        url: TaskUrl,
        priority: TransferPriority,
        ownerKey: String?,
        stagingFile: PositionedStagingFile,
        buf: ByteArray
    ) {
        var cursor = lease.start
        var attempt = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            if (coordinator == null) cursor = lease.start
            val leaseEnd = coordinator?.advanceAndReadLimit(workerId, cursor) ?: lease.endExclusive
            if (cursor >= leaseEnd) return
            val requestStart = cursor
            val requestEnd = if (coordinator != null) minOf(leaseEnd, cursor + BOUNDED_RANGE_SLICE_BYTES) else leaseEnd
            val rangeSpec = if (coordinator != null) ParsedByteRange(cursor, requestEnd - 1L).headerValue else null
            val requestUrl = url.current

            try {
                val expiredStatus: Int? = limiter.withPermit(priority = priority, ownerKey = ownerKey) {
                    val opened = opener.openWithCancelAbort(requestUrl, rangeSpec)
                    opened.useWithCancelAbort { abortedFlag ->
                        if (opened.statusCode in EXPIRED_URL_STATUS_CODES) {
                            opened.abortImmediately()
                            opened.statusCode
                        } else {
                            if (!abortedFlag.get()) url.adoptRedirect(requestUrl, opened.finalUrl)
                            RangeHeaderValidator.validateResumeResponse(
                                expectedStartOffset = requestStart,
                                statusCode = opened.statusCode,
                                contentRangeHeader = Cloud189Protocol.headerValue(opened.headers, "content-range")
                            )
                            while (!abortedFlag.get()) {
                                currentCoroutineContext().ensureActive()
                                val stop = coordinator?.let { minOf(requestEnd, it.advanceAndReadLimit(workerId, cursor)) }
                                    ?: requestEnd
                                if (cursor >= stop) break
                                val n = opened.bodyStream.read(buf)
                                if (abortedFlag.get() || !currentCoroutineContext().isActive) {
                                    currentCoroutineContext().ensureActive()
                                    break
                                }
                                if (n < 0) break
                                if (n == 0) continue
                                val toWrite = minOf(n.toLong(), stop - cursor).toInt()
                                stagingFile.writePositioned(buf, 0, toWrite, cursor)
                                cursor += toWrite.toLong()
                                recordProgressDelta(taskId, toWrite.toLong())
                                if (coordinator != null) {
                                    attempt = 0
                                    if (priority == TransferPriority.USER_EXPORT_DOWNLOAD &&
                                        cursor - requestStart >= 524_288L &&
                                        limiter.hasHigherPriorityWaiters(priority)
                                    ) {
                                        break
                                    }
                                }
                            }
                            null
                        }
                    }
                }

                when {
                    expiredStatus != null -> {
                        if (attempt >= MAX_PART_RETRIES) {
                            throw CloudTuneException(
                                "下载地址刷新后仍不可用 (HTTP $expiredStatus)",
                                httpStatusCode = expiredStatus
                            )
                        }
                        attempt += 1
                        url.refresh(requestUrl)
                    }
                    coordinator == null -> {
                        if (cursor >= leaseEnd || leaseEnd == Long.MAX_VALUE) return
                        throw IOException("无 Range 上游提前 EOF ($cursor / $leaseEnd)")
                    }
                    cursor == requestStart -> throw IOException("上游分片提前 EOF")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                attempt += 1
                if (attempt > MAX_PART_RETRIES || RecoveryRetryPolicy.isTerminalNonRetryableError(err)) {
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.WARN,
                        stage = "cache",
                        op = "cache_download",
                        httpStatus = CloudTuneDiagLog.extractHttpStatus(err),
                        reasonCode = CloudTuneDiagLog.classifyThrowableReason(err),
                        exc = CloudTuneDiagLog.describeExceptionChain(err),
                        attempt = attempt
                    )
                    throw err
                }
                delay(retryDelayBaseMs * attempt)
            }
        }
    }

    private fun recordProgressDelta(taskId: String, delta: Long) {
        if (delta <= 0L) return
        val nowNs = nanoClock()
        val counter = speedCounters[taskId]
        if (counter != null) {
            val sampledNow = counter.addDelta(delta, nowNs)
            if (sampledNow) {
                val total = counter.transferredBytes.get()
                val speed = counter.currentSpeedBps
                statuses.computeIfPresent(taskId) { _, prev ->
                    val clamped = prev.totalBytes?.let { minOf(total, it) } ?: total
                    prev.copy(transferredBytes = maxOf(prev.transferredBytes, clamped), bytesPerSecond = speed)
                }
                notifyActivityChanged(force = false)
            }
        } else {
            statuses.computeIfPresent(taskId) { _, prev ->
                val nextTransferred = prev.totalBytes?.let { minOf(prev.transferredBytes + delta, it) }
                    ?: (prev.transferredBytes + delta)
                prev.copy(transferredBytes = nextTransferred)
            }
            notifyActivityChanged(force = false)
        }
    }

    private fun loadEffectiveIntervalsForManifest(
        manifest: StagedDownloadManifest,
        stagingRootDir: File
    ): DisjointByteIntervals {
        val safe = Cloud189Protocol.sanitizeFileName(manifest.taskId)
        val stagedFile = File(stagingRootDir, "$safe.part")
        val sidecarFile = File(stagingRootDir, "$safe.part.intervals.json")
        val resolved = DisjointByteIntervals(manifest.completedIntervals)

        if (sidecarFile.isFile) {
            for (span in TransferIntervalCodec.readFromFile(sidecarFile)) {
                resolved.insert(span.start, span.endExclusive)
            }
        }
        if (stagedFile.isFile) {
            val diskLen = stagedFile.length().coerceAtLeast(0L)
            val clampLimit = if (manifest.totalSize > 0L) minOf(diskLen, manifest.totalSize) else diskLen
            resolved.clamp(clampLimit)
        } else if (!resolved.isEmpty) {
            resolved.clamp(0L)
        }
        if (manifest.totalSize > 0L) {
            resolved.clamp(manifest.totalSize)
        }
        return resolved
    }

    private fun persistManifests(accountHash: String, manifestsFile: File) {
        synchronized(persistLock) {
            val arr = JSONArray()
            manifests.values.filter { it.accountHash == accountHash }.sortedBy { it.order }.forEach { m ->
                val obj = JSONObject()
                    .put("schemaVersion", StagedDownloadManifest.CURRENT_SCHEMA_VERSION)
                    .put("taskId", m.taskId)
                    .put("trackId", m.trackId)
                    .put("fileName", m.fileName)
                    .put("relativeSubpath", m.relativeSubpath)
                    .put("totalSize", m.totalSize)
                    .put("partCount", m.partCount)
                    .put("state", m.state)
                if (m.accountHash.isNotEmpty()) {
                    obj.put("accountHash", m.accountHash)
                }
                if (!m.exportTreeUri.isNullOrEmpty()) {
                    obj.put("exportTreeUri", m.exportTreeUri)
                }
                if (m.completedIntervals.isNotEmpty()) {
                    obj.put("completedIntervals", TransferIntervalCodec.toJsonArray(m.completedIntervals))
                }
                arr.put(obj)
            }
            AtomicFileIO.writeText(manifestsFile, arr.toString())
        }
    }

    companion object {
        const val MAX_PART_RETRIES = 4
        const val MAX_CONCURRENT_EXPORT_JOBS = 3
        private val EXPIRED_URL_STATUS_CODES = setOf(403, 404, 410)
        private const val BOUNDED_RANGE_SLICE_BYTES = 2L * 1024L * 1024L
        private const val SPEED_SAMPLE_WINDOW_NS = 200_000_000L
        private const val EMA_TAU_SECONDS = 2.0
    }
}
