package com.gosu.cloudtune.core

import java.util.Locale
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine

enum class TransferPriority(val rank: Int) {
    URGENT_PLAYBACK(0),
    ACTIVE_STREAM_WINDOW(1),
    USER_EXPORT_DOWNLOAD(2),
    NEXT_TRACK_PREFETCH(3)
}

/**
 * Priority remote transfer scheduler (`4` dedicated `P0 URGENT_PLAYBACK` slots + `32` shared fair slots = `36` default)
 * governing media cache sessions, active stream windows, user export downloads, and next-track prefetches.
 */
class GlobalTransferLimiter internal constructor(
    val urgentPermits: Int,
    val sharedPermits: Int
) {
    constructor() : this(DEFAULT_URGENT_PERMITS, DEFAULT_SHARED_PERMITS)

    constructor(maxPermits: Int) : this(0, maxPermits.coerceAtLeast(1))

    val maxPermits: Int = urgentPermits + sharedPermits

    private class Waiter(
        val id: UUID = UUID.randomUUID(),
        @Volatile var priority: TransferPriority,
        val ownerKey: String?,
        val continuation: CancellableContinuation<TransferPriority>
    )

    private val lock = Any()
    private var activeCount = 0
    private var activeUrgentCount = 0
    private var activeNonUrgentCount = 0
    private var peakCount = 0
    private val waiters = ArrayList<Waiter>()
    private val promotedOwners = HashMap<String, TransferPriority>()
    private val ownerPromotionSeq = LinkedHashMap<String, Long>(64, 0.75f, true)
    private val lastDispatchedOwnerByPriority = HashMap<TransferPriority, String>()

    val activePermits: Int get() = synchronized(lock) { activeCount }
    val peakObservedPermits: Int get() = synchronized(lock) { peakCount }

    private fun canGrantLocked(priority: TransferPriority): Boolean {
        if (activeCount >= maxPermits) return false
        if (priority == TransferPriority.URGENT_PLAYBACK) return true
        return activeNonUrgentCount < sharedPermits
    }

    private fun recordGrantLocked(priority: TransferPriority) {
        activeCount += 1
        if (priority == TransferPriority.URGENT_PLAYBACK) {
            activeUrgentCount += 1
        } else {
            activeNonUrgentCount += 1
        }
        if (activeCount > peakCount) {
            peakCount = activeCount
        }
    }

    private val onPermitCancelled: (Throwable, TransferPriority, CoroutineContext) -> Unit =
        { _, grantedPriority, _ -> release(grantedPriority) }

    @OptIn(InternalCoroutinesApi::class)
    suspend fun acquire(
        priority: TransferPriority = TransferPriority.ACTIVE_STREAM_WINDOW,
        ownerKey: String? = null
    ): TransferPriority {
        currentCoroutineContext().ensureActive()
        var immediateGrant: TransferPriority? = null
        synchronized(lock) {
            val promoted = ownerKey?.let { promotedOwners[it] }
            val effective = if (promoted != null && promoted.rank < priority.rank) promoted else priority
            if (canGrantLocked(effective)) {
                recordGrantLocked(effective)
                immediateGrant = effective
            }
        }
        if (immediateGrant != null) {
            return immediateGrant
        }

        return suspendCancellableCoroutine { cont ->
            var immediateToken: Any? = null
            var queuedWaiter: Waiter? = null
            synchronized(lock) {
                val promoted = ownerKey?.let { promotedOwners[it] }
                val effective = if (promoted != null && promoted.rank < priority.rank) promoted else priority
                if (canGrantLocked(effective)) {
                    val token = cont.tryResume(effective, null, onPermitCancelled)
                    if (token != null) {
                        recordGrantLocked(effective)
                    }
                    immediateToken = token
                } else {
                    val w = Waiter(priority = effective, ownerKey = ownerKey, continuation = cont)
                    waiters.add(w)
                    queuedWaiter = w
                }
            }
            if (immediateToken != null) {
                cont.completeResume(immediateToken)
                return@suspendCancellableCoroutine
            }
            val waiter = queuedWaiter ?: return@suspendCancellableCoroutine
            cont.invokeOnCancellation {
                synchronized(lock) {
                    waiters.removeIf { it.id == waiter.id }
                }
            }
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private fun dispatchEligibleWaitersLocked(
        toComplete: MutableList<Pair<CancellableContinuation<TransferPriority>, Any>>
    ) {
        while (waiters.isNotEmpty() && activeCount < maxPermits) {
            val idx = selectNextEligibleWaiterIndexLocked() ?: break
            val next = waiters.removeAt(idx)
            val token = next.continuation.tryResume(next.priority, null, onPermitCancelled) ?: continue
            if (next.ownerKey != null) {
                lastDispatchedOwnerByPriority[next.priority] = next.ownerKey
            }
            recordGrantLocked(next.priority)
            toComplete.add(next.continuation to token)
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    fun release(priority: TransferPriority = TransferPriority.ACTIVE_STREAM_WINDOW) {
        val toComplete = ArrayList<Pair<CancellableContinuation<TransferPriority>, Any>>(2)
        synchronized(lock) {
            if (activeCount <= 0) return
            activeCount -= 1
            if (priority == TransferPriority.URGENT_PLAYBACK) {
                if (activeUrgentCount > 0) activeUrgentCount -= 1
                else if (activeNonUrgentCount > 0) activeNonUrgentCount -= 1
            } else {
                if (activeNonUrgentCount > 0) activeNonUrgentCount -= 1
                else if (activeUrgentCount > 0) activeUrgentCount -= 1
            }
            dispatchEligibleWaitersLocked(toComplete)
        }
        for ((cont, token) in toComplete) {
            cont.completeResume(token)
        }
    }

    private fun selectNextEligibleWaiterIndexLocked(): Int? {
        for (tier in TransferPriority.entries) {
            if (!canGrantLocked(tier)) continue
            var firstMatch: Int? = null
            val lastOwner = lastDispatchedOwnerByPriority[tier]
            for (i in waiters.indices) {
                val w = waiters[i]
                if (w.priority != tier) continue
                if (firstMatch == null) firstMatch = i
                if (lastOwner != null && w.ownerKey != null && w.ownerKey != lastOwner) {
                    return i
                }
            }
            if (firstMatch != null) return firstMatch
        }
        return null
    }

    private fun recordOwnerSeqLocked(ownerKey: String, transitionSeq: Long?): Boolean {
        if (transitionSeq == null) return true
        val prevSeq = ownerPromotionSeq[ownerKey]
        if (prevSeq != null && transitionSeq < prevSeq) {
            return false
        }
        ownerPromotionSeq[ownerKey] = transitionSeq
        if (ownerPromotionSeq.size > MAX_TRACKED_OWNER_SEQS) {
            val iter = ownerPromotionSeq.entries.iterator()
            while (ownerPromotionSeq.size > MAX_TRACKED_OWNER_SEQS && iter.hasNext()) {
                val candidate = iter.next()
                if (!promotedOwners.containsKey(candidate.key)) {
                    iter.remove()
                }
            }
        }
        return true
    }

    @OptIn(InternalCoroutinesApi::class)
    fun promoteOwner(ownerKey: String, newPriority: TransferPriority, transitionSeq: Long? = null) {
        val toComplete = ArrayList<Pair<CancellableContinuation<TransferPriority>, Any>>(2)
        synchronized(lock) {
            if (!recordOwnerSeqLocked(ownerKey, transitionSeq)) return
            val prev = promotedOwners[ownerKey]
            if (prev == null || newPriority.rank < prev.rank) {
                promotedOwners[ownerKey] = newPriority
            }
            for (w in waiters) {
                if (w.ownerKey == ownerKey && newPriority.rank < w.priority.rank) {
                    w.priority = newPriority
                }
            }
            dispatchEligibleWaitersLocked(toComplete)
        }
        for ((cont, token) in toComplete) {
            cont.completeResume(token)
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    fun promoteSingleWaiter(ownerKey: String, newPriority: TransferPriority) {
        val toComplete = ArrayList<Pair<CancellableContinuation<TransferPriority>, Any>>(1)
        synchronized(lock) {
            val alreadyAtTarget = waiters.any { it.ownerKey == ownerKey && it.priority.rank <= newPriority.rank }
            if (!alreadyAtTarget) {
                val candidate = waiters.firstOrNull { it.ownerKey == ownerKey && newPriority.rank < it.priority.rank }
                if (candidate != null) {
                    candidate.priority = newPriority
                }
            }
            dispatchEligibleWaitersLocked(toComplete)
        }
        for ((cont, token) in toComplete) {
            cont.completeResume(token)
        }
    }

    fun clearPromotedOwner(ownerKey: String, transitionSeq: Long? = null) {
        synchronized(lock) {
            if (!recordOwnerSeqLocked(ownerKey, transitionSeq)) return
            promotedOwners.remove(ownerKey)
        }
    }

    fun availableSharedPermits(): Int = synchronized(lock) {
        minOf(maxPermits - activeCount, sharedPermits - activeNonUrgentCount).coerceAtLeast(0)
    }

    fun hasHigherPriorityWaiters(than: TransferPriority): Boolean = synchronized(lock) {
        waiters.any { it.priority.rank < than.rank }
    }

    suspend fun <T> withPermit(
        priority: TransferPriority = TransferPriority.ACTIVE_STREAM_WINDOW,
        ownerKey: String? = null,
        block: suspend () -> T
    ): T {
        val granted = acquire(priority = priority, ownerKey = ownerKey)
        return try {
            block()
        } finally {
            release(priority = granted)
        }
    }

    companion object {
        const val DEFAULT_URGENT_PERMITS = 4
        const val DEFAULT_SHARED_PERMITS = 32
        private const val MAX_TRACKED_OWNER_SEQS = 512
    }
}

data class ByteInterval(
    val start: Long,
    val endExclusive: Long
) {
    val length: Long get() = (endExclusive - start).coerceAtLeast(0L)
}

class DisjointByteIntervals(initial: List<ByteInterval> = emptyList()) {
    private val spans = ArrayList<ByteInterval>()
    private var cachedTotalCoveredBytes: Long = 0L

    init {
        for (s in initial) {
            if (s.endExclusive > s.start && s.start >= 0L) {
                insert(s.start, s.endExclusive)
            }
        }
    }

    private constructor(copySpans: ArrayList<ByteInterval>, total: Long) : this() {
        spans.addAll(copySpans)
        cachedTotalCoveredBytes = total
    }

    val intervals: List<ByteInterval> get() = spans.toList()
    val isEmpty: Boolean get() = spans.isEmpty()
    val upperBoundExclusive: Long get() = spans.lastOrNull()?.endExclusive ?: 0L
    val totalCoveredBytes: Long get() = cachedTotalCoveredBytes

    fun copy(): DisjointByteIntervals = DisjointByteIntervals(spans, cachedTotalCoveredBytes)

    fun insertLength(start: Long, length: Long) {
        if (length <= 0L || start < 0L) return
        val end = if (Long.MAX_VALUE - start < length) Long.MAX_VALUE else start + length
        insert(start, end)
    }

    fun insert(start: Long, endExclusive: Long) {
        if (start < 0L || endExclusive <= start) return
        val count = spans.size
        if (count == 0) {
            spans.add(ByteInterval(start, endExclusive))
            cachedTotalCoveredBytes = endExclusive - start
            return
        }

        // O(1) fast path for sequential appends & tail extensions
        val lastIdx = count - 1
        val last = spans[lastIdx]
        if (start > last.endExclusive) {
            spans.add(ByteInterval(start, endExclusive))
            cachedTotalCoveredBytes += (endExclusive - start)
            return
        }
        if (start >= last.start) {
            if (endExclusive <= last.endExclusive) return
            val added = endExclusive - last.endExclusive
            spans[lastIdx] = ByteInterval(last.start, endExclusive)
            cachedTotalCoveredBytes += added
            return
        }

        // Binary search for first index with spans[idx].endExclusive >= start
        var lo = 0
        var hi = count
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (spans[mid].endExclusive < start) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }

        // Fast-path: strictly before spans[lo] with no overlap/touch
        if (lo < count && endExclusive < spans[lo].start) {
            spans.add(lo, ByteInterval(start, endExclusive))
            cachedTotalCoveredBytes += (endExclusive - start)
            return
        }

        var newStart = start
        var newEnd = endExclusive
        var mergeEnd = lo
        var removedBytes = 0L
        while (mergeEnd < count && spans[mergeEnd].start <= newEnd) {
            val cur = spans[mergeEnd]
            if (cur.start < newStart) newStart = cur.start
            if (cur.endExclusive > newEnd) newEnd = cur.endExclusive
            removedBytes += cur.length
            mergeEnd += 1
        }

        val merged = ByteInterval(newStart, newEnd)
        if (mergeEnd == lo + 1) {
            spans[lo] = merged
        } else {
            spans[lo] = merged
            spans.subList(lo + 1, mergeEnd).clear()
        }
        cachedTotalCoveredBytes = (cachedTotalCoveredBytes - removedBytes + merged.length).coerceAtLeast(0L)
    }

    fun clamp(totalSize: Long) {
        if (totalSize <= 0L) {
            spans.clear()
            cachedTotalCoveredBytes = 0L
            return
        }
        val last = spans.lastOrNull() ?: return
        if (last.endExclusive <= totalSize) return

        var lo = 0
        var hi = spans.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (spans[mid].start < totalSize) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        if (lo < spans.size) {
            for (i in lo until spans.size) {
                cachedTotalCoveredBytes -= spans[i].length
            }
            spans.subList(lo, spans.size).clear()
        }
        if (spans.isNotEmpty()) {
            val tailIdx = spans.size - 1
            val tail = spans[tailIdx]
            if (tail.endExclusive > totalSize) {
                cachedTotalCoveredBytes -= (tail.endExclusive - totalSize)
                spans[tailIdx] = ByteInterval(tail.start, totalSize)
            }
        }
        if (cachedTotalCoveredBytes < 0L) cachedTotalCoveredBytes = 0L
    }

    fun removeRange(start: Long, endExclusive: Long) {
        if (endExclusive <= start || spans.isEmpty()) return
        val rebuilt = ArrayList<ByteInterval>(spans.size + 1)
        var newTotal = 0L
        for (span in spans) {
            if (span.endExclusive <= start || span.start >= endExclusive) {
                rebuilt.add(span)
                newTotal += span.length
            } else {
                if (span.start < start) {
                    val left = ByteInterval(span.start, start)
                    rebuilt.add(left)
                    newTotal += left.length
                }
                if (span.endExclusive > endExclusive) {
                    val right = ByteInterval(endExclusive, span.endExclusive)
                    rebuilt.add(right)
                    newTotal += right.length
                }
            }
        }
        spans.clear()
        spans.addAll(rebuilt)
        cachedTotalCoveredBytes = newTotal.coerceAtLeast(0L)
    }

    fun contiguousAvailableFrom(offset: Long): Long {
        if (offset < 0L) return 0L
        var low = 0
        var high = spans.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val cur = spans[mid]
            when {
                offset < cur.start -> high = mid - 1
                offset >= cur.endExclusive -> low = mid + 1
                else -> return cur.endExclusive - offset
            }
        }
        return 0L
    }

    fun contains(start: Long, endExclusive: Long): Boolean {
        if (endExclusive <= start) return true
        return contiguousAvailableFrom(start) >= (endExclusive - start)
    }

    fun isComplete(totalSize: Long): Boolean =
        totalSize > 0L && spans.size == 1 && spans[0].start == 0L && spans[0].endExclusive >= totalSize

    fun missingRanges(start: Long, endExclusive: Long): List<ByteInterval> {
        if (endExclusive <= start) return emptyList()
        var cursor = start.coerceAtLeast(0L)
        val missing = ArrayList<ByteInterval>()
        var lo = 0
        var hi = spans.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (spans[mid].endExclusive <= cursor) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        var idx = lo
        while (idx < spans.size) {
            val s = spans[idx]
            if (s.start >= endExclusive) break
            if (s.start > cursor) {
                missing.add(ByteInterval(cursor, minOf(s.start, endExclusive)))
            }
            if (s.endExclusive > cursor) {
                cursor = s.endExclusive
            }
            if (cursor >= endExclusive) break
            idx += 1
        }
        if (cursor < endExclusive) {
            missing.add(ByteInterval(cursor, endExclusive))
        }
        return missing
    }
}

data class ParsedByteRange(
    val start: Long,
    val end: Long?,
    val suffixLength: Long? = null
) {
    val isSuffix: Boolean get() = suffixLength != null

    val headerValue: String
        get() = when {
            suffixLength != null -> "bytes=-$suffixLength"
            end != null -> "bytes=$start-$end"
            else -> "bytes=$start-"
        }

    fun resolve(totalLength: Long): Pair<Long, Long>? {
        if (totalLength <= 0L) return null
        val sfx = suffixLength
        if (sfx != null) {
            if (sfx <= 0L) return null
            val resolvedStart = if (totalLength > sfx) totalLength - sfx else 0L
            return resolvedStart to (totalLength - 1L)
        }
        if (start < 0L || start >= totalLength) return null
        val resolvedEnd = end?.let { minOf(it, totalLength - 1L) } ?: (totalLength - 1L)
        if (resolvedEnd < start) return null
        return start to resolvedEnd
    }
}

data class ParsedContentRange(val start: Long, val end: Long, val totalLength: Long?)

object RangeHeaderValidator {
    fun parseRequestRange(rawHeader: String?): ParsedByteRange? {
        val raw = rawHeader?.trim() ?: return null
        if (!raw.lowercase(Locale.US).startsWith("bytes=") || raw.contains(",")) return null
        val spec = raw.substring("bytes=".length).trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        if (dash == 0) {
            val suffixPart = spec.substring(1)
            if (suffixPart.isEmpty() || !suffixPart.all { it.isDigit() }) return null
            val suffixLen = suffixPart.toLongOrNull() ?: return null
            if (suffixLen <= 0L) return null
            return ParsedByteRange(start = 0L, end = null, suffixLength = suffixLen)
        }
        val startPart = spec.substring(0, dash)
        if (startPart.isEmpty() || !startPart.all { it.isDigit() }) return null
        val start = startPart.toLongOrNull() ?: return null
        val endPart = spec.substring(dash + 1)
        val end = if (endPart.isEmpty()) {
            null
        } else {
            if (!endPart.all { it.isDigit() }) return null
            endPart.toLongOrNull() ?: return null
        }
        if (start < 0L || (end != null && end < start)) return null
        return ParsedByteRange(start = start, end = end, suffixLength = null)
    }

    fun parseContentRange(rawHeader: String?): ParsedContentRange? {
        val raw = rawHeader?.trim() ?: return null
        if (!raw.lowercase(Locale.US).startsWith("bytes ")) return null
        val rest = raw.substring("bytes ".length).trim()
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val span = rest.substring(0, slash)
        val totalPart = rest.substring(slash + 1)
        val dash = span.indexOf('-')
        if (dash <= 0) return null
        val startPart = span.substring(0, dash)
        val endPart = span.substring(dash + 1)
        if (!startPart.all { it.isDigit() } || !endPart.all { it.isDigit() }) return null
        val start = startPart.toLongOrNull() ?: return null
        val end = endPart.toLongOrNull() ?: return null
        if (start < 0L || end < start) return null
        val total = if (totalPart == "*") {
            null
        } else {
            if (!totalPart.all { it.isDigit() }) return null
            val parsedTotal = totalPart.toLongOrNull() ?: return null
            if (parsedTotal <= end) return null
            parsedTotal
        }
        return ParsedContentRange(start, end, total)
    }

    fun parseUnsatisfiableTotalLength(rawHeader: String?): Long? {
        val raw = rawHeader?.trim() ?: return null
        if (!raw.lowercase(Locale.US).startsWith("bytes ")) return null
        val rest = raw.substring("bytes ".length).trim()
        if (!rest.startsWith("*/")) return null
        val totalPart = rest.substring(2).trim()
        if (totalPart.isEmpty() || !totalPart.all { it.isDigit() }) return null
        return totalPart.toLongOrNull()?.takeIf { it >= 0L }
    }

    fun extractFullAssetLength(
        statusCode: Int,
        requestHadRange: Boolean,
        contentRangeHeader: String?,
        contentLengthHeader: String?
    ): Long? {
        if (statusCode == 206) {
            return parseContentRange(contentRangeHeader)?.totalLength
        }
        if (statusCode == 200 && !requestHadRange) {
            return contentLengthHeader?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        }
        return null
    }

    fun validateResumeResponse(
        expectedStartOffset: Long,
        statusCode: Int,
        contentRangeHeader: String?
    ) {
        if (expectedStartOffset == 0L) {
            if (statusCode != 200 && statusCode != 206) {
                throw CloudTuneException("上游流响应状态异常 (HTTP $statusCode)", httpStatusCode = statusCode)
            }
            val rawCr = contentRangeHeader?.trim().orEmpty()
            if (statusCode == 206 && rawCr.isNotEmpty()) {
                val cr = parseContentRange(rawCr)
                if (cr == null || cr.start != 0L) {
                    throw CloudTuneException("上游 206 Content-Range 起点与偏移 0 不匹配", reasonCode = "BAD_CONTENT_RANGE")
                }
            }
            return
        }
        if (statusCode != 206) {
            throw CloudTuneException("断点续传要求 HTTP 206，但上游返回 $statusCode，已中止以防缓存错位拼接", httpStatusCode = statusCode)
        }
        val cr = parseContentRange(contentRangeHeader)
        if (cr == null || cr.start != expectedStartOffset) {
            throw CloudTuneException("上游 Content-Range 起点与续传偏移 $expectedStartOffset 不匹配", reasonCode = "BAD_CONTENT_RANGE")
        }
    }

    fun validateSuffixResponse(
        suffixLength: Long,
        statusCode: Int,
        contentRangeHeader: String?
    ): ParsedContentRange {
        if (suffixLength <= 0L) {
            throw CloudTuneException("无效的后缀 Range 长度: $suffixLength", reasonCode = "BAD_CONTENT_RANGE")
        }
        if (statusCode != 206) {
            throw CloudTuneException("后缀 Range 请求要求 HTTP 206，但上游返回 $statusCode", httpStatusCode = statusCode)
        }
        val cr = parseContentRange(contentRangeHeader)
            ?: throw CloudTuneException("上游缺少有效的 Content-Range 响应头", reasonCode = "BAD_CONTENT_RANGE")
        val total = cr.totalLength
            ?: throw CloudTuneException("上游后缀 Range 响应缺少总字节长度", reasonCode = "BAD_CONTENT_RANGE")
        if (total <= 0L || cr.end != total - 1L) {
            throw CloudTuneException("上游后缀 Content-Range 终点不匹配: $contentRangeHeader", reasonCode = "BAD_CONTENT_RANGE")
        }
        val expectedStart = if (total > suffixLength) total - suffixLength else 0L
        if (cr.start != expectedStart) {
            throw CloudTuneException("上游后缀 Content-Range 起点与期望偏移 $expectedStart 不匹配", reasonCode = "BAD_CONTENT_RANGE")
        }
        return cr
    }

    fun splitByteRanges(totalSize: Long, partCount: Int): List<Pair<Long, Long>> {
        if (totalSize <= 0L) return emptyList()
        val parts = partCount.coerceAtLeast(1)
        val partSize = (totalSize + parts - 1L) / parts
        val out = mutableListOf<Pair<Long, Long>>()
        var start = 0L
        while (start < totalSize) {
            val end = minOf(start + partSize - 1L, totalSize - 1L)
            out += start to end
            start = end + 1L
        }
        return out
    }
}

enum class PlaybackRecoveryState {
    IDLE,
    PLAYING,
    BUFFERING_RETRY,
    WAITING_FOR_NETWORK,
    ONLINE_BACKOFF_RETRY,
    RECOVERING_POSITION,
    FAILED_PERMANENT
}

object RecoveryRetryPolicy {
    const val DEFAULT_STREAM_SLICE_DEADLINE_MS: Long = 18_000L
    const val DEFAULT_API_DEADLINE_MS: Long = 12_000L
    const val MAX_ONLINE_BACKOFF_ATTEMPTS: Int = 12
    val URL_REFRESH_TRIGGER_STATUS_CODES: Set<Int> = setOf(401, 403, 404, 410, 502, 503, 504)
    val RETRYABLE_TRANSIENT_STATUS_CODES: Set<Int> = setOf(408, 429, 500, 502, 503, 504)
    val NON_RETRYABLE_TERMINAL_HTTP_STATUS_CODES: Set<Int> = setOf(400, 401, 403, 404, 410, 416)
    val NON_RETRYABLE_TERMINAL_REASON_CODES: Set<String> = setOf(
        "INVALID_MEDIA_URL",
        "INVALID_HEADER",
        "REDIRECT_BLOCKED",
        "SERVER_CLOSED",
        "NETWORK_ON_MAIN"
    )

    fun shouldTriggerUrlRefresh(statusCode: Int): Boolean =
        statusCode in URL_REFRESH_TRIGGER_STATUS_CODES

    fun isTerminalNonRetryableError(err: Throwable?): Boolean {
        var cur: Throwable? = err
        var depth = 0
        val visited = ArrayList<Throwable>(8)
        while (cur != null && depth < 8) {
            if (visited.any { it === cur }) break
            visited.add(cur)
            if (cur is CloudTuneException) {
                if (cur.isSessionExpired) return true
                val rc = cur.reasonCode
                if (rc != null && rc in NON_RETRYABLE_TERMINAL_REASON_CODES) return true
                val code = cur.httpStatusCode
                if (code != null && code in NON_RETRYABLE_TERMINAL_HTTP_STATUS_CODES) return true
            }
            if (cur is android.os.NetworkOnMainThreadException) return true
            if (cur is java.net.UnknownServiceException) return true
            if (cur is java.io.FileNotFoundException) return true
            if (cur is IllegalArgumentException) return true
            if (cur is SecurityException) return true
            if (cur is UnsupportedOperationException) return true
            if (cur is java.net.URISyntaxException) return true
            val next = cur.cause
            if (next === cur) break
            cur = next
            depth += 1
        }
        return false
    }

    fun parseRetryAfterMillis(headers: Map<String, String>, maxCapMs: Long = 10_000L): Long? {
        val raw = Cloud189Protocol.headerValue(headers, "retry-after") ?: return null
        val secs = raw.toDoubleOrNull() ?: return null
        if (!secs.isFinite() || secs < 0.0) return null
        return minOf((secs * 1000.0).toLong(), maxCapMs)
    }

    fun backoffDelayMillis(
        attempt: Int,
        baseMs: Long = 250L,
        maxMs: Long = 4_000L,
        retryAfterMs: Long? = null,
        remainingDeadlineMs: Long
    ): Long? {
        if (remainingDeadlineMs <= 0L) return null
        val clamped = attempt.coerceIn(1, 8)
        val expMs = minOf(maxMs, baseMs * (1L shl (clamped - 1)))
        val jitterSpan = maxOf(1L, expMs / 4L)
        val jittered = expMs - jitterSpan / 2L + kotlin.random.Random.nextLong(0L, jitterSpan + 1L)
        val requested = retryAfterMs ?: jittered
        return minOf(maxOf(50L, requested), remainingDeadlineMs)
    }

    fun onlineBackoffDelayMillis(attempt: Int, baseMs: Long = 2_000L, maxMs: Long = 30_000L): Long {
        val clamped = attempt.coerceIn(1, 6)
        return minOf(maxMs, baseMs * (1L shl (clamped - 1)))
    }
}

sealed interface PlaybackFailureAction {
    data object FallbackToStreamProxyOnce : PlaybackFailureAction
    data object FallbackToFullDownloadOnce : PlaybackFailureAction
    data class StopImmediatelyUnsupportedCodec(val userMessage: String) : PlaybackFailureAction
    data class RetryTransientAfterDelay(val attempt: Int) : PlaybackFailureAction
    data object StopAfterMaxRetries : PlaybackFailureAction
}

object PlaybackDecisionPolicy {
    const val MAX_RECOVERY_ATTEMPTS: Int = 6

    fun shouldDownloadBeforePlayback(
        mode: PlaybackMode,
        sizeBytes: Long,
        forceStreamProxy: Boolean
    ): Boolean {
        if (forceStreamProxy) return false
        return mode == PlaybackMode.DOWNLOAD_FIRST
    }

    private fun buildUnsupportedCodecStop(
        fileName: String,
        wasLoopbackStream: Boolean,
        isDecodeOrContainerCorrupt: Boolean = false,
        diagnosticDetail: String? = null
    ): PlaybackFailureAction.StopImmediatelyUnsupportedCodec {
        val dot = fileName.lastIndexOf('.')
        val ext = if (dot >= 0) fileName.substring(dot).lowercase(Locale.ROOT) else "当前格式"
        val suffix = diagnosticDetail?.trim()?.takeIf { it.isNotEmpty() }?.let { " [$it]" }.orEmpty()
        if (isDecodeOrContainerCorrupt) {
            val corruptPrefix = if (wasLoopbackStream) "音频流解码或封装异常" else "本地完整文件解码或封装异常"
            return PlaybackFailureAction.StopImmediatelyUnsupportedCodec(
                "$corruptPrefix（$ext），已停止自动重试，请确认文件完整或使用外部播放器打开。$suffix"
            )
        }
        val prefix = if (wasLoopbackStream) "音频编码不受系统解码器支持" else "本地完整文件编码不受系统解码器支持"
        return PlaybackFailureAction.StopImmediatelyUnsupportedCodec(
            "$prefix（$ext），已停止自动重试，请使用外部播放器打开。$suffix"
        )
    }

    fun classifyPlaybackFailure(
        fileName: String,
        wasLoopbackStream: Boolean,
        wasDownloadPhaseTimeout: Boolean,
        isDecodeOrFormatUnsupported: Boolean,
        priorAttemptCount: Int,
        isDefinitiveCodecUnsupported: Boolean = false,
        isDecodeOrContainerCorrupt: Boolean = false,
        diagnosticDetail: String? = null
    ): PlaybackFailureAction {
        if (wasDownloadPhaseTimeout && !wasLoopbackStream && priorAttemptCount == 0) {
            return PlaybackFailureAction.FallbackToStreamProxyOnce
        }
        if (isDefinitiveCodecUnsupported) {
            return buildUnsupportedCodecStop(
                fileName = fileName,
                wasLoopbackStream = wasLoopbackStream,
                isDecodeOrContainerCorrupt = false,
                diagnosticDetail = diagnosticDetail
            )
        }
        if (isDecodeOrFormatUnsupported) {
            if (wasLoopbackStream && priorAttemptCount == 0) {
                return PlaybackFailureAction.FallbackToFullDownloadOnce
            }
            return buildUnsupportedCodecStop(
                fileName = fileName,
                wasLoopbackStream = wasLoopbackStream,
                isDecodeOrContainerCorrupt = isDecodeOrContainerCorrupt,
                diagnosticDetail = diagnosticDetail
            )
        }
        if (priorAttemptCount >= MAX_RECOVERY_ATTEMPTS) {
            return PlaybackFailureAction.StopAfterMaxRetries
        }
        return PlaybackFailureAction.RetryTransientAfterDelay(priorAttemptCount + 1)
    }
}
