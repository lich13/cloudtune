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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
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
    val completedIntervals: List<ByteInterval> = emptyList()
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
            dirtyBytesSincePersist = 0L
            persistedSeq = mutationSeq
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

    fun advanceAndReadLimit(workerId: Int, newCursor: Long): Long = synchronized(lock) {
        val state = activeWorkers[workerId] ?: return newCursor
        state.cursor = minOf(newCursor, state.endExclusive)
        state.endExclusive
    }

    fun currentEndExclusive(workerId: Int, fallback: Long): Long = synchronized(lock) {
        activeWorkers[workerId]?.endExclusive ?: fallback
    }

    fun requeueUnfinished(workerId: Int, fromOffset: Long, fallbackEnd: Long) = synchronized(lock) {
        val end = activeWorkers.remove(workerId)?.endExclusive ?: fallbackEnd
        if (end > fromOffset) {
            pendingLeases.addFirst(ByteInterval(fromOffset, end))
        }
    }

    fun finishLease(workerId: Int): Unit = synchronized(lock) {
        activeWorkers.remove(workerId)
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
    private val urlResolver: suspend (String) -> String
) {
    private class InFlightTrackRefresh(
        val failedUrl: String?,
        val waiterIds: HashSet<UUID> = HashSet(),
        val deferred: kotlinx.coroutines.CompletableDeferred<String> = kotlinx.coroutines.CompletableDeferred()
    ) {
        @Volatile var job: Job? = null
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

    private data class PendingExportWork(
        val taskId: String,
        val accountHash: String,
        val accountKey: String,
        val stagingRootDir: File,
        val manifestsFile: File,
        val exporter: StagedFileExporter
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
    private val pendingExports = ConcurrentLinkedQueue<PendingExportWork>()
    private val exportTaskSemaphore = Semaphore(MAX_CONCURRENT_EXPORT_JOBS)
    private val exportPumpRunning = AtomicBoolean(false)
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

    fun hasActiveTransfers(): Boolean =
        statuses.values.any { it.state == "running" || it.state == "streaming" }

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
        val list = statuses.values.sortedBy { it.id }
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
            notifyActivityChanged(force = (prev == null || prev.state != status.state))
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
                            completedIntervals = TransferIntervalCodec.fromJsonArray(o.optJSONArray("completedIntervals"))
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
                            totalBytes = manifest.totalSize.takeIf { it > 0L }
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
        pendingExports.removeIf { it.accountHash == targetHash }
        val manifestIter = manifests.entries.iterator()
        while (manifestIter.hasNext()) {
            val (id, m) = manifestIter.next()
            if (m.accountHash == targetHash) {
                jobs.remove(id)?.cancel()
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
                jobs.remove(id)?.cancel()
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
        synchronized(trackRefreshLock) {
            for (entry in inFlightTrackRefreshes.values) {
                entry.job?.cancel()
                entry.deferred.cancel()
            }
            inFlightTrackRefreshes.clear()
            latestTrackUrls.clear()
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
            val remoteUrl = urlResolver(track.id)
            val (probedFinalUrl, totalSize, supportsRange) = probeTarget(
                trackId = track.id,
                url = remoteUrl,
                fallbackSize = track.sizeBytes,
                priority = priority,
                ownerKey = cacheKey
            )
            val workerCount = if (supportsRange && totalSize >= 524_288L) {
                parallelThreads.coerceIn(1, AccountSettings.MAX_CACHE_THREADS)
            } else {
                1
            }
            if (totalSize > 0L) {
                statuses.computeIfPresent(statusId) { _, prev -> prev.copy(totalBytes = totalSize) }
            }

            stagedFile.delete()
            PositionedStagingFile(stagedFile, sidecarFile = null).use { staging ->
                downloadWithDynamicLeases(
                    taskId = statusId,
                    trackId = track.id,
                    initialUrl = probedFinalUrl,
                    totalSize = totalSize,
                    supportsRange = supportsRange,
                    workerCount = workerCount,
                    priority = priority,
                    ownerKey = cacheKey,
                    stagingFile = staging
                )
                ensureActive()
                staging.syncAndClose(totalSize.takeIf { it > 0L })
            }

            if (!stagedFile.isFile || (totalSize > 0L && stagedFile.length() != totalSize)) {
                throw CloudTuneException("缓存文件长度不匹配：${stagedFile.length()} != $totalSize", reasonCode = "SIZE_MISMATCH")
            }
            cacheManager.promoteSessionPayloadToCache(
                trackId = track.id,
                stagedPayloadFile = stagedFile,
                destinationFile = dest,
                sizeBytes = if (totalSize > 0L) totalSize else stagedFile.length(),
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
            val remoteUrl = urlResolver(track.id)
            val (probedFinalUrl, totalSize, supportsRange) = probeTarget(
                trackId = track.id,
                url = remoteUrl,
                fallbackSize = track.sizeBytes,
                priority = TransferPriority.ACTIVE_STREAM_WINDOW,
                ownerKey = ownerKey
            )
            val workerCount = if (supportsRange && totalSize >= 524_288L) {
                parallelThreads.coerceIn(1, AccountSettings.MAX_DOWNLOAD_THREADS)
            } else {
                1
            }
            if (totalSize > 0L) {
                statuses.computeIfPresent(statusId) { _, prev -> prev.copy(totalBytes = totalSize) }
            }
            PositionedStagingFile(stagedFile, sidecarFile = null).use { staging ->
                downloadWithDynamicLeases(
                    taskId = statusId,
                    trackId = track.id,
                    initialUrl = probedFinalUrl,
                    totalSize = totalSize,
                    supportsRange = supportsRange,
                    workerCount = workerCount,
                    priority = TransferPriority.ACTIVE_STREAM_WINDOW,
                    ownerKey = ownerKey,
                    stagingFile = staging
                )
                ensureActive()
                staging.syncAndClose(totalSize.takeIf { it > 0L })
            }
            if (!stagedFile.isFile || (totalSize > 0L && stagedFile.length() != totalSize)) {
                throw CloudTuneException("独立视频文件长度不匹配：${stagedFile.length()} != $totalSize", reasonCode = "SIZE_MISMATCH")
            }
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
        val workBatch = ArrayList<PendingExportWork>(items.size)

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
                exportTreeUri = normalizedTreeUri
            )
            manifests[taskId] = manifest
            manifestAccountKeys[taskId] = accountId
            statusAccountHashes[taskId] = accountHash
            statuses[taskId] = TransferStatus(
                id = taskId,
                label = entry.track.name,
                kind = "download",
                state = "running",
                path = entry.relativeSubpath,
                canPause = true,
                canResume = false,
                canDelete = true,
                totalBytes = entry.track.sizeBytes.takeIf { it > 0L }
            )
            taskIds.add(taskId)
            workBatch.add(
                PendingExportWork(
                    taskId = taskId,
                    accountHash = accountHash,
                    accountKey = accountId,
                    stagingRootDir = stagingRootDir,
                    manifestsFile = manifestsFile,
                    exporter = exporter
                )
            )
        }

        persistManifests(accountHash, manifestsFile)
        notifyActivityChanged(force = true)
        pendingExports.addAll(workBatch)
        ensureExportPumpRunning()
        return taskIds
    }

    fun pauseTransfer(id: String, manifestsFile: File) {
        pendingExports.removeIf { it.taskId == id }
        val liveStaging = activeStagingFiles[id]
        liveStaging?.flushSidecarNow()
        jobs.remove(id)?.cancel()
        speedCounters.remove(id)
        val m = manifests[id] ?: return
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
            // Rollback manifest on disk-full (ENOSPC) so in-memory state stays consistent with disk.
            manifests[id] = m
            if (previousStatus != null) statuses[id] = previousStatus else statuses.remove(id)
            if (previousAccountHash != null) statusAccountHashes[id] = previousAccountHash else statusAccountHashes.remove(id)
            notifyActivityChanged(force = true)
            throw err
        }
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
            statuses[id] = it.copy(state = "running", canPause = true, canResume = false)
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
        pendingExports.add(
            PendingExportWork(
                taskId = m.taskId,
                accountHash = m.accountHash,
                accountKey = accountKey,
                stagingRootDir = stagingRootDir,
                manifestsFile = manifestsFile,
                exporter = exporter
            )
        )
        ensureExportPumpRunning()
    }

    fun deleteTransfer(id: String, stagingRootDir: File, manifestsFile: File) {
        pendingExports.removeIf { it.taskId == id }
        jobs.remove(id)?.cancel()
        speedCounters.remove(id)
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
        val safe = Cloud189Protocol.sanitizeFileName(id)
        File(stagingRootDir, "$safe.part").delete()
        File(stagingRootDir, "$safe.part.intervals.json").delete()
        File(stagingRootDir, "$safe.merged").delete()
        notifyActivityChanged(force = true)
    }

    private fun ensureExportPumpRunning() {
        if (pendingExports.isEmpty()) return
        if (!exportPumpRunning.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                while (true) {
                    if (pendingExports.isEmpty()) break
                    exportTaskSemaphore.acquire()
                    val next = pendingExports.poll()
                    if (next == null) {
                        exportTaskSemaphore.release()
                        break
                    }
                    val activeManifest = manifests[next.taskId]
                    if (activeManifest == null || activeManifest.state != "running") {
                        exportTaskSemaphore.release()
                        continue
                    }
                    jobs.remove(next.taskId)?.cancel()
                    val permitReleased = java.util.concurrent.atomic.AtomicBoolean(false)
                    fun releaseExportPermitOnce() {
                        if (permitReleased.compareAndSet(false, true)) {
                            exportTaskSemaphore.release()
                            ensureExportPumpRunning()
                        }
                    }
                    val taskJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                        runExportWorkflow(
                            manifest = activeManifest,
                            accountKey = next.accountKey,
                            stagingRootDir = next.stagingRootDir,
                            manifestsFile = next.manifestsFile,
                            exporter = next.exporter
                        )
                    }
                    taskJob.invokeOnCompletion {
                        speedCounters.remove(next.taskId)
                        jobs.remove(next.taskId, taskJob)
                        releaseExportPermitOnce()
                    }
                    jobs[next.taskId] = taskJob
                    val stillRunning = manifests[next.taskId]?.state == "running"
                    if (!stillRunning) {
                        jobs.remove(next.taskId, taskJob)
                        taskJob.cancel()
                        releaseExportPermitOnce()
                    } else if (!taskJob.start()) {
                        jobs.remove(next.taskId, taskJob)
                        releaseExportPermitOnce()
                    }
                }
            } finally {
                exportPumpRunning.set(false)
                if (pendingExports.isNotEmpty()) {
                    ensureExportPumpRunning()
                }
            }
        }
    }

    private suspend fun runExportWorkflow(
        manifest: StagedDownloadManifest,
        accountKey: String,
        stagingRootDir: File,
        manifestsFile: File,
        exporter: StagedFileExporter
    ) {
        val id = manifest.taskId
        val safe = Cloud189Protocol.sanitizeFileName(id)
        val stagedFile = File(stagingRootDir, "$safe.part")
        val sidecarFile = File(stagingRootDir, "$safe.part.intervals.json")
        stagingRootDir.mkdirs()
        try {
            // Fast-path: if the track is already present in local media cache, export directly with 0 network bytes!
            val cachedFile = cachedFileResolver?.invoke(
                accountKey,
                manifest.trackId,
                manifest.totalSize.takeIf { it > 0L }
            )
            if (cachedFile != null && cachedFile.isFile && cachedFile.length() > 0L) {
                val cachedLen = cachedFile.length()
                val exportedDisplay = exporter.export(
                    stagedFile = cachedFile,
                    relativeSubpath = manifest.relativeSubpath,
                    accountId = accountKey,
                    exportTreeUri = manifest.exportTreeUri
                )
                stagedFile.delete()
                sidecarFile.delete()
                if (!manifests.containsKey(id)) return
                manifests.remove(id)
                manifestAccountKeys.remove(id)
                speedCounters.remove(id)
                statusAccountHashes[id] = manifest.accountHash
                statuses[id] = TransferStatus(
                    id = id,
                    label = manifest.fileName,
                    kind = "download",
                    state = "completed",
                    path = exportedDisplay,
                    canPause = false,
                    canResume = false,
                    canDelete = true,
                    bytesPerSecond = 0L,
                    transferredBytes = cachedLen,
                    totalBytes = cachedLen
                )
                persistManifests(manifest.accountHash, manifestsFile)
                notifyActivityChanged(force = true)
                return
            }

            val remoteUrl = urlResolver(manifest.trackId)
            val (probedFinalUrl, probedTotal, supportsRange) = probeTarget(
                trackId = manifest.trackId,
                url = remoteUrl,
                fallbackSize = manifest.totalSize,
                priority = TransferPriority.USER_EXPORT_DOWNLOAD,
                ownerKey = id
            )
            val totalSize = maxOf(probedTotal, manifest.totalSize)
            val effectiveParts = if (supportsRange && totalSize >= 524_288L) {
                manifest.partCount.coerceIn(1, AccountSettings.MAX_DOWNLOAD_THREADS)
            } else {
                1
            }

            if (!manifests.containsKey(id)) return
            var updatedManifest = (manifests[id] ?: manifest).copy(
                schemaVersion = StagedDownloadManifest.CURRENT_SCHEMA_VERSION,
                totalSize = totalSize,
                partCount = effectiveParts
            )
            if (!supportsRange && !DisjointByteIntervals(updatedManifest.completedIntervals).isComplete(totalSize)) {
                updatedManifest = updatedManifest.copy(completedIntervals = emptyList())
                stagedFile.delete()
                sidecarFile.delete()
            }

            PositionedStagingFile(stagedFile, sidecarFile, updatedManifest.completedIntervals).use { staging ->
                activeStagingFiles[id] = staging
                try {
                    val initialIntervals = staging.currentIntervalsSnapshot()
                    updatedManifest = updatedManifest.copy(completedIntervals = initialIntervals.intervals)
                    manifests[id] = updatedManifest
                    persistManifests(manifest.accountHash, manifestsFile)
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
                        trackId = manifest.trackId,
                        initialUrl = probedFinalUrl,
                        totalSize = totalSize,
                        supportsRange = supportsRange,
                        workerCount = effectiveParts,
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

            if (!stagedFile.isFile || (totalSize > 0L && stagedFile.length() != totalSize)) {
                throw CloudTuneException("暂存文件长度不匹配：${stagedFile.length()} != $totalSize", reasonCode = "SIZE_MISMATCH")
            }

            val exportedDisplay = exporter.export(
                stagedFile = stagedFile,
                relativeSubpath = updatedManifest.relativeSubpath,
                accountId = accountKey,
                exportTreeUri = updatedManifest.exportTreeUri
            )
            stagedFile.delete()
            sidecarFile.delete()

            if (!manifests.containsKey(id)) return
            manifests.remove(id)
            manifestAccountKeys.remove(id)
            speedCounters.remove(id)
            statusAccountHashes[id] = manifest.accountHash
            statuses[id] = TransferStatus(
                id = id,
                label = manifest.fileName,
                kind = "download",
                state = "completed",
                path = exportedDisplay,
                canPause = false,
                canResume = false,
                canDelete = true,
                bytesPerSecond = 0L,
                transferredBytes = totalSize,
                totalBytes = totalSize.takeIf { it > 0L }
            )
            persistManifests(manifest.accountHash, manifestsFile)
            notifyActivityChanged(force = true)
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Exception) {
            speedCounters.remove(id)
            if (manifests.containsKey(id)) {
                val latest = manifests[id] ?: manifest
                val savedIntervals = loadEffectiveIntervalsForManifest(latest, stagingRootDir).intervals
                manifests[id] = latest.copy(state = "paused", completedIntervals = savedIntervals)
                persistManifests(manifest.accountHash, manifestsFile)
            }
            statusAccountHashes[id] = manifest.accountHash
            statuses[id]?.let {
                statuses[id] = it.copy(
                    state = "failed: ${err.message ?: "导出失败"}",
                    canPause = false,
                    canResume = true,
                    bytesPerSecond = 0L
                )
            }
            notifyActivityChanged(force = true)
        }
    }

    private data class TrackRefreshKey(
        val trackId: String,
        val failedUrl: String?
    )

    private val trackRefreshLock = Any()
    private val latestTrackUrls = HashMap<String, String>()
    private val inFlightTrackRefreshes = HashMap<TrackRefreshKey, InFlightTrackRefresh>()

    private suspend fun refreshTrackUrl(trackId: String, failedUrl: String?): String {
        currentCoroutineContext().ensureActive()
        val refreshKey = TrackRefreshKey(trackId = trackId, failedUrl = failedUrl)
        val waiterId = UUID.randomUUID()
        val entry: InFlightTrackRefresh
        val shouldLaunch: Boolean
        synchronized(trackRefreshLock) {
            val cached = latestTrackUrls[trackId]
            if (!cached.isNullOrEmpty() && cached != failedUrl) {
                return cached
            }
            val current = inFlightTrackRefreshes[refreshKey]
            if (current != null && current.deferred.isActive) {
                current.waiterIds.add(waiterId)
                entry = current
                shouldLaunch = false
            } else {
                val created = InFlightTrackRefresh(failedUrl = failedUrl)
                created.waiterIds.add(waiterId)
                inFlightTrackRefreshes[refreshKey] = created
                entry = created
                shouldLaunch = true
            }
        }
        if (shouldLaunch) {
            val launchedJob = scope.launch(Dispatchers.IO) {
                try {
                    val fresh = if (urlRefresher != null) {
                        urlRefresher.invoke(trackId, failedUrl)
                    } else {
                        urlResolver(trackId)
                    }
                    synchronized(trackRefreshLock) {
                        if (inFlightTrackRefreshes[refreshKey] === entry) {
                            inFlightTrackRefreshes.remove(refreshKey)
                            val curCached = latestTrackUrls[trackId]
                            if (curCached.isNullOrEmpty() || curCached == failedUrl) {
                                latestTrackUrls[trackId] = fresh
                            }
                        }
                    }
                    entry.deferred.complete(fresh)
                } catch (t: Throwable) {
                    synchronized(trackRefreshLock) {
                        if (inFlightTrackRefreshes[refreshKey] === entry) {
                            inFlightTrackRefreshes.remove(refreshKey)
                        }
                    }
                    entry.deferred.completeExceptionally(t)
                }
            }
            var cancelImmediately = false
            synchronized(trackRefreshLock) {
                entry.job = launchedJob
                if ((entry.waiterIds.isEmpty() || inFlightTrackRefreshes[refreshKey] !== entry) && !entry.deferred.isCompleted) {
                    inFlightTrackRefreshes.remove(refreshKey, entry)
                    cancelImmediately = true
                }
            }
            if (cancelImmediately) {
                launchedJob.cancel()
            }
        }
        return try {
            entry.deferred.await()
        } catch (ce: CancellationException) {
            var jobToCancel: Job? = null
            synchronized(trackRefreshLock) {
                if (entry.waiterIds.remove(waiterId) && entry.waiterIds.isEmpty()) {
                    if (inFlightTrackRefreshes[refreshKey] === entry) {
                        inFlightTrackRefreshes.remove(refreshKey)
                    }
                    jobToCancel = entry.job
                }
            }
            jobToCancel?.cancel()
            throw ce
        }
    }

    private suspend fun probeTarget(
        trackId: String,
        url: String,
        fallbackSize: Long,
        priority: TransferPriority,
        ownerKey: String?
    ): Triple<String, Long, Boolean> =
        withContext(Dispatchers.IO) {
            var candidateUrl = url
            for (attempt in 0 until 2) {
                var needsRefresh = false
                val probeOutcome: Triple<String, Long, Boolean>? = limiter.withPermit(priority = priority, ownerKey = ownerKey) {
                    val opened = opener.openWithCancelAbort(candidateUrl, "bytes=0-0")
                    opened.useWithCancelAbort { _ ->
                        if (opened.statusCode in listOf(403, 404, 410) && attempt == 0) {
                            opened.abortImmediately()
                            needsRefresh = true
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
                            val resolvedFinal = opened.finalUrl?.takeIf { it.isNotEmpty() } ?: candidateUrl
                            Triple(resolvedFinal, maxOf(total, fallbackSize), opened.supportsRange)
                        }
                    }
                }
                if (needsRefresh) {
                    candidateUrl = refreshTrackUrl(trackId, candidateUrl)
                    continue
                }
                if (probeOutcome != null) {
                    val finalUrl = probeOutcome.first
                    var updatedUrl = false
                    synchronized(trackRefreshLock) {
                        val cur = latestTrackUrls[trackId]
                        if (isActive && (cur.isNullOrEmpty() || cur == candidateUrl || cur == finalUrl)) {
                            latestTrackUrls[trackId] = finalUrl
                            updatedUrl = true
                        }
                    }
                    if (updatedUrl && finalUrl != candidateUrl) {
                        edgeUrlRecorder?.invoke(trackId, finalUrl)
                    }
                    return@withContext probeOutcome
                }
            }
            throw CloudTuneException("探测媒体长度失败")
        }

    private suspend fun downloadWithDynamicLeases(
        taskId: String,
        trackId: String,
        initialUrl: String,
        totalSize: Long,
        supportsRange: Boolean,
        workerCount: Int,
        priority: TransferPriority,
        ownerKey: String?,
        stagingFile: PositionedStagingFile
    ) = withContext(Dispatchers.IO) {
        if (!supportsRange || totalSize <= 0L) {
            downloadUnboundedStream(
                taskId = taskId,
                trackId = trackId,
                initialUrl = initialUrl,
                expectedTotal = totalSize.takeIf { it > 0L },
                priority = priority,
                ownerKey = ownerKey,
                stagingFile = stagingFile
            )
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
                    while (true) {
                        ensureActive()
                        val allowSteal = if (coordinator.hasPendingLeases()) {
                            false
                        } else {
                            limiter.availableSharedPermits() > 0 && !limiter.hasHigherPriorityWaiters(priority)
                        }
                        when (val outcome = coordinator.claimNextLease(workerId, allowSteal)) {
                            is DynamicLeaseCoordinator.LeaseClaimOutcome.Claimed -> {
                                executeDynamicLease(
                                    workerId = workerId,
                                    lease = outcome.interval,
                                    coordinator = coordinator,
                                    taskId = taskId,
                                    trackId = trackId,
                                    initialUrl = initialUrl,
                                    priority = priority,
                                    ownerKey = ownerKey,
                                    stagingFile = stagingFile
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

    private suspend fun executeDynamicLease(
        workerId: Int,
        lease: ByteInterval,
        coordinator: DynamicLeaseCoordinator,
        taskId: String,
        trackId: String,
        initialUrl: String,
        priority: TransferPriority,
        ownerKey: String?,
        stagingFile: PositionedStagingFile
    ) {
        var cursor = lease.start
        var currentUrl = synchronized(trackRefreshLock) { latestTrackUrls[trackId] } ?: initialUrl
        var attempt = 0
        val buf = ByteArray(131_072)

        while (true) {
            currentCoroutineContext().ensureActive()
            val activeLimit = coordinator.currentEndExclusive(workerId, lease.endExclusive)
            if (cursor >= activeLimit) {
                coordinator.finishLease(workerId)
                return
            }

            val sliceEndExclusive = minOf(activeLimit, cursor + BOUNDED_RANGE_SLICE_BYTES)
            val rangeSpec = ParsedByteRange(cursor, sliceEndExclusive - 1L).headerValue
            var bytesThisSlice = 0L
            var refreshExhaustedErr: CloudTuneException? = null

            try {
                var needsRefresh = false
                var refreshStatusCode = 403
                val failedUrlSnapshot = currentUrl
                limiter.withPermit(priority = priority, ownerKey = ownerKey) {
                    val opened = opener.openWithCancelAbort(currentUrl, rangeSpec)
                    try {
                        opened.useWithCancelAbort { abortedFlag ->
                            if (opened.statusCode in listOf(403, 404, 410)) {
                                opened.abortImmediately()
                                refreshStatusCode = opened.statusCode
                                needsRefresh = true
                            } else {
                                val resolvedFinal = opened.finalUrl?.takeIf { it.isNotEmpty() }
                                if (resolvedFinal != null && resolvedFinal != currentUrl) {
                                    val preRedirectUrl = currentUrl
                                    currentUrl = resolvedFinal
                                    var updatedUrl = false
                                    synchronized(trackRefreshLock) {
                                        val cur = latestTrackUrls[trackId]
                                        if (!abortedFlag.get() && (cur.isNullOrEmpty() || cur == preRedirectUrl || cur == resolvedFinal)) {
                                            latestTrackUrls[trackId] = resolvedFinal
                                            updatedUrl = true
                                        }
                                    }
                                    if (updatedUrl) {
                                        edgeUrlRecorder?.invoke(trackId, resolvedFinal)
                                    }
                                }
                                RangeHeaderValidator.validateResumeResponse(
                                    expectedStartOffset = cursor,
                                    statusCode = opened.statusCode,
                                    contentRangeHeader = Cloud189Protocol.headerValue(opened.headers, "content-range")
                                )

                                while (!abortedFlag.get()) {
                                    currentCoroutineContext().ensureActive()
                                    val currentLimit = coordinator.currentEndExclusive(workerId, sliceEndExclusive)
                                    val targetStop = minOf(sliceEndExclusive, currentLimit)
                                    if (cursor >= targetStop) break
                                    val n = opened.bodyStream.read(buf)
                                    if (abortedFlag.get() || !currentCoroutineContext().isActive) {
                                        currentCoroutineContext().ensureActive()
                                        break
                                    }
                                    if (n < 0) break
                                    if (n == 0) continue
                                    val toWrite = minOf(n.toLong(), targetStop - cursor).toInt()
                                    if (toWrite <= 0) break
                                    stagingFile.writePositioned(buf, 0, toWrite, cursor)
                                    cursor += toWrite.toLong()
                                    bytesThisSlice += toWrite.toLong()
                                    val updatedEnd = coordinator.advanceAndReadLimit(workerId, cursor)
                                    recordProgressDelta(taskId, toWrite.toLong())
                                    attempt = 0
                                    if (cursor >= minOf(sliceEndExclusive, updatedEnd)) {
                                        break
                                    }
                                    if (priority == TransferPriority.USER_EXPORT_DOWNLOAD &&
                                        bytesThisSlice >= 524_288L &&
                                        limiter.hasHigherPriorityWaiters(priority)
                                    ) {
                                        break
                                    }
                                }
                                stagingFile.flushSidecarNow()
                            }
                        }
                    } finally {
                        stagingFile.flushSidecarNow()
                    }
                }

                if (needsRefresh) {
                    attempt += 1
                    if (attempt > MAX_PART_RETRIES) {
                        refreshExhaustedErr = CloudTuneException(
                            "下载地址刷新后仍不可用 (HTTP $refreshStatusCode)",
                            httpStatusCode = refreshStatusCode
                        )
                    } else {
                        currentUrl = refreshTrackUrl(trackId, failedUrlSnapshot)
                        continue
                    }
                } else {
                    val latestEnd = coordinator.currentEndExclusive(workerId, lease.endExclusive)
                    if (cursor >= latestEnd) {
                        coordinator.finishLease(workerId)
                        return
                    }
                    if (bytesThisSlice > 0L) {
                        attempt = 0
                        continue
                    }
                    throw IOException("上游分片提前 EOF")
                }
            } catch (ce: CancellationException) {
                coordinator.requeueUnfinished(workerId, cursor, lease.endExclusive)
                throw ce
            } catch (err: Exception) {
                val isTerminal = RecoveryRetryPolicy.isTerminalNonRetryableError(err)
                attempt += 1
                if (isTerminal || attempt > MAX_PART_RETRIES) {
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.WARN,
                        stage = "cache",
                        op = "cache_download",
                        httpStatus = CloudTuneDiagLog.extractHttpStatus(err),
                        reasonCode = CloudTuneDiagLog.classifyThrowableReason(err),
                        exc = CloudTuneDiagLog.describeExceptionChain(err),
                        attempt = attempt
                    )
                    coordinator.requeueUnfinished(workerId, cursor, lease.endExclusive)
                    throw err
                }
                val backoff = retryDelayBaseMs.coerceAtLeast(0L) * attempt
                if (backoff > 0L) delay(backoff)
            }
            refreshExhaustedErr?.let { err ->
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.WARN,
                    stage = "cache",
                    op = "cache_download",
                    httpStatus = CloudTuneDiagLog.extractHttpStatus(err),
                    reasonCode = CloudTuneDiagLog.classifyThrowableReason(err),
                    exc = CloudTuneDiagLog.describeExceptionChain(err),
                    attempt = attempt
                )
                coordinator.requeueUnfinished(workerId, cursor, lease.endExclusive)
                throw err
            }
        }
    }

    private suspend fun downloadUnboundedStream(
        taskId: String,
        trackId: String,
        initialUrl: String,
        expectedTotal: Long?,
        priority: TransferPriority,
        ownerKey: String?,
        stagingFile: PositionedStagingFile
    ) {
        var currentUrl = synchronized(trackRefreshLock) { latestTrackUrls[trackId] } ?: initialUrl
        var attempt = 0
        val buf = ByteArray(131_072)

        while (true) {
            currentCoroutineContext().ensureActive()
            var written = 0L
            var refreshExhaustedErr: CloudTuneException? = null
            try {
                var needsRefresh = false
                var refreshStatusCode = 403
                val failedUrlSnapshot = currentUrl
                limiter.withPermit(priority = priority, ownerKey = ownerKey) {
                    val opened = opener.openWithCancelAbort(currentUrl, null)
                    try {
                        opened.useWithCancelAbort { abortedFlag ->
                            if (opened.statusCode in listOf(403, 404, 410)) {
                                opened.abortImmediately()
                                refreshStatusCode = opened.statusCode
                                needsRefresh = true
                            } else {
                                val resolvedFinal = opened.finalUrl?.takeIf { it.isNotEmpty() }
                                if (resolvedFinal != null && resolvedFinal != currentUrl) {
                                    val preRedirectUrl = currentUrl
                                    currentUrl = resolvedFinal
                                    var updatedUrl = false
                                    synchronized(trackRefreshLock) {
                                        val cur = latestTrackUrls[trackId]
                                        if (!abortedFlag.get() && (cur.isNullOrEmpty() || cur == preRedirectUrl || cur == resolvedFinal)) {
                                            latestTrackUrls[trackId] = resolvedFinal
                                            updatedUrl = true
                                        }
                                    }
                                    if (updatedUrl) {
                                        edgeUrlRecorder?.invoke(trackId, resolvedFinal)
                                    }
                                }
                                RangeHeaderValidator.validateResumeResponse(
                                    expectedStartOffset = 0L,
                                    statusCode = opened.statusCode,
                                    contentRangeHeader = Cloud189Protocol.headerValue(opened.headers, "content-range")
                                )
                                while (!abortedFlag.get()) {
                                    currentCoroutineContext().ensureActive()
                                    val n = opened.bodyStream.read(buf)
                                    if (abortedFlag.get() || !currentCoroutineContext().isActive) {
                                        currentCoroutineContext().ensureActive()
                                        break
                                    }
                                    if (n < 0) break
                                    if (n == 0) continue
                                    val toWrite = if (expectedTotal != null) {
                                        minOf(n.toLong(), expectedTotal - written).toInt()
                                    } else n
                                    if (toWrite <= 0) break
                                    stagingFile.writePositioned(buf, 0, toWrite, written)
                                    written += toWrite.toLong()
                                    recordProgressDelta(taskId, toWrite.toLong())
                                    if (expectedTotal != null && written >= expectedTotal) break
                                }
                                stagingFile.flushSidecarNow()
                            }
                        }
                    } finally {
                        stagingFile.flushSidecarNow()
                    }
                }
                if (needsRefresh) {
                    attempt += 1
                    if (attempt > MAX_PART_RETRIES) {
                        refreshExhaustedErr = CloudTuneException(
                            "下载地址刷新后仍不可用 (HTTP $refreshStatusCode)",
                            httpStatusCode = refreshStatusCode
                        )
                    } else {
                        currentUrl = refreshTrackUrl(trackId, failedUrlSnapshot)
                        continue
                    }
                } else {
                    if (expectedTotal != null && written < expectedTotal) {
                        throw IOException("无 Range 上游提前 EOF ($written / $expectedTotal)")
                    }
                    return
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                val isTerminal = RecoveryRetryPolicy.isTerminalNonRetryableError(err)
                attempt += 1
                if (isTerminal || attempt > MAX_PART_RETRIES) {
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
                val backoff = retryDelayBaseMs.coerceAtLeast(0L) * attempt
                if (backoff > 0L) delay(backoff)
            }
            refreshExhaustedErr?.let { err ->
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
            manifests.values.filter { it.accountHash == accountHash }.sortedBy { it.taskId }.forEach { m ->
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
        private const val BOUNDED_RANGE_SLICE_BYTES = 2L * 1024L * 1024L
        private const val SPEED_SAMPLE_WINDOW_NS = 200_000_000L
        private const val EMA_TAU_SECONDS = 2.0
    }
}
