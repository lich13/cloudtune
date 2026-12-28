package com.gosu.cloudtune.core

import java.io.File
import java.util.UUID
import org.json.JSONObject

data class CacheEntry(
    val fileName: String,
    val sizeBytes: Long,
    val lastAccessedMs: Long,
    val sourceExpectedSizeBytes: Long? = null
)

class CacheManager(
    val cacheDir: File,
    val indexFile: File = File(cacheDir, "index.json"),
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class SessionLedgerEntry(
        val dirName: String,
        var allocatedBytes: Long,
        var lastAccessedMs: Long,
        var isActive: Boolean,
        var countsTowardQuota: Boolean,
        var transitionSeq: Long = 0L,
        var ownerSessionId: UUID? = null,
        var quotaReserveSeq: Long = 0L
    )

    val sessionsRootDir: File = File(cacheDir, SESSIONS_DIR_NAME)
    private val lock = Any()
    private val entries = mutableMapOf<String, CacheEntry>()
    private val sessionLedger = mutableMapOf<String, SessionLedgerEntry>()
    private val protectedTrackIds = mutableSetOf<String>()
    private var totalBytes: Long = 0L
    private var sessionQuotaBytes: Long = 0L
    private var indexDirty: Boolean = false
    private var dirtyHits: Int = 0
    private var lastFlushMs: Long = clockMs()
    private var rebuiltFromCorruptIndex: Boolean = false

    init {
        cacheDir.mkdirs()
        var didRebuildCorruptIndex = false
        synchronized(lock) {
            if (indexFile.isFile) {
                var hadMissingOrStale = false
                val parsedOk = runCatching {
                    val root = JSONObject(indexFile.readText(Charsets.UTF_8))
                    for (key in root.keys()) {
                        val obj = root.getJSONObject(key)
                        val fileName = obj.getString("fileName")
                        val file = File(cacheDir, fileName)
                        val actualSize = if (file.isFile) file.length() else 0L
                        val recordedSize = obj.optLong("sizeBytes", 0L)
                        val sourceExpected = obj.optLong("sourceExpectedSizeBytes", 0L).takeIf { it > 0L }
                        val lastAccessedMs = obj.getLong("lastAccessedMs")
                        if (actualSize <= 0L) {
                            hadMissingOrStale = true
                        } else if (recordedSize > 0L && actualSize != recordedSize) {
                            val removedFromDisk = runCatching { file.delete() }.getOrDefault(false) || !file.exists()
                            if (removedFromDisk) {
                                hadMissingOrStale = true
                            } else {
                                // Keep disk accounting accurate while preserving recordedSize so hits still fail validation
                                entries[key] = CacheEntry(
                                    fileName = fileName,
                                    sizeBytes = recordedSize,
                                    lastAccessedMs = lastAccessedMs,
                                    sourceExpectedSizeBytes = sourceExpected
                                )
                            }
                        } else {
                            entries[key] = CacheEntry(
                                fileName = fileName,
                                sizeBytes = if (recordedSize > 0L) recordedSize else actualSize,
                                lastAccessedMs = lastAccessedMs,
                                sourceExpectedSizeBytes = sourceExpected
                            )
                        }
                    }
                    true
                }.getOrDefault(false)

                if (!parsedOk) {
                    entries.clear()
                    rebuildEntriesFromDiskLocked()
                    rebuiltFromCorruptIndex = true
                    didRebuildCorruptIndex = true
                    cleanupOrphanedFiles()
                    recomputeTotalBytesLocked()
                    persistIndexLocked()
                } else {
                    cleanupOrphanedFiles()
                    recomputeTotalBytesLocked()
                    if (hadMissingOrStale) {
                        persistIndexLocked()
                    }
                }
            } else {
                cleanupOrphanedFiles()
                recomputeTotalBytesLocked()
            }
            scanPersistedSessionsLocked()
        }
        if (didRebuildCorruptIndex) {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "cache",
                op = "index_rebuild",
                reasonCode = "INDEX_CORRUPT"
            )
        }
    }

    fun setProtectedTrackIds(ids: Set<String>) {
        synchronized(lock) {
            protectedTrackIds.clear()
            protectedTrackIds.addAll(ids)
            Unit
        }
    }

    fun cacheFile(trackId: String, originalFileName: String): File =
        File(cacheDir, "$trackId-${Cloud189Protocol.sanitizeFileName(originalFileName)}")

    /** Read-only lookup for thumbnails and prefetch checks: never touches LRU order or the index file. */
    fun peekCachedFile(trackId: String): File? {
        val fileName = synchronized(lock) { entries[trackId]?.fileName } ?: return null
        return File(cacheDir, fileName).takeIf { it.isFile && it.length() > 0L }
    }

    fun existingCachedFile(trackId: String, expectedSizeBytes: Long? = null): File? {
        var evictedDiag: Pair<String, String?>? = null
        val hitFile = synchronized(lock) {
            var resolvedKey = trackId
            var entry = entries[trackId]
            if (entry == null && rebuiltFromCorruptIndex) {
                val prefix = "$trackId-"
                val match = entries.entries.firstOrNull { (_, v) -> v.fileName.startsWith(prefix) }
                if (match != null) {
                    resolvedKey = match.key
                    entry = match.value
                }
            }
            val found = entry ?: return@synchronized null
            val file = File(cacheDir, found.fileName)
            val actualLen = if (file.isFile) file.length() else 0L
            val onDiskCorrupt = actualLen <= 0L || (found.sizeBytes > 0L && actualLen != found.sizeBytes)
            val expectedMismatch = expectedSizeBytes != null &&
                expectedSizeBytes > 0L &&
                actualLen != expectedSizeBytes &&
                found.sourceExpectedSizeBytes != expectedSizeBytes
            if (onDiskCorrupt || expectedMismatch) {
                val removedFromDisk = !file.exists() || runCatching { file.delete() }.getOrDefault(false) || !file.exists()
                if (removedFromDisk) {
                    val removed = entries.remove(resolvedKey)
                    if (removed != null) {
                        totalBytes = (totalBytes - removed.sizeBytes).coerceAtLeast(0L)
                    }
                    persistIndexLocked()
                }
                evictedDiag = (if (onDiskCorrupt) "CACHE_CORRUPT" else "SIZE_MISMATCH") to
                    CloudTuneDiagLog.safeFileExt(found.fileName)
                return@synchronized null
            }
            val now = clockMs()
            if (resolvedKey != trackId) {
                entries.remove(resolvedKey)
            }
            entries[trackId] = found.copy(
                sizeBytes = actualLen,
                lastAccessedMs = now
            )
            indexDirty = true
            dirtyHits += 1
            if (dirtyHits >= DIRTY_FLUSH_HITS || (now - lastFlushMs) >= DIRTY_FLUSH_INTERVAL_MS) {
                persistIndexLocked(now)
            }
            file
        }
        evictedDiag?.let { (reason, ext) ->
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "cache",
                op = "cache_evict",
                reasonCode = reason,
                fileExt = ext
            )
        }
        return hitFile
    }

    fun recordCompletedFile(
        trackId: String,
        file: File,
        sizeBytes: Long,
        limitBytes: Long,
        sourceExpectedSizeBytes: Long? = null
    ): Long = synchronized(lock) {
        recordCompletedFileLocked(
            trackId = trackId,
            file = file,
            sizeBytes = sizeBytes,
            limitBytes = limitBytes,
            sourceExpectedSizeBytes = sourceExpectedSizeBytes
        )
    }

    private fun recordCompletedFileLocked(
        trackId: String,
        file: File,
        sizeBytes: Long,
        limitBytes: Long,
        sourceExpectedSizeBytes: Long?
    ): Long {
        val effectiveSize = if (sizeBytes > 0L) sizeBytes else file.takeIf(File::isFile)?.length()?.coerceAtLeast(0L) ?: 0L
        val prev = entries.put(
            trackId,
            CacheEntry(
                fileName = file.name,
                sizeBytes = effectiveSize,
                lastAccessedMs = clockMs(),
                sourceExpectedSizeBytes = sourceExpectedSizeBytes?.takeIf { it > 0L }
            )
        )
        if (prev != null) {
            totalBytes = (totalBytes - prev.sizeBytes).coerceAtLeast(0L)
            if (prev.fileName != file.name) {
                File(cacheDir, prev.fileName).delete()
            }
        }
        val removedSession = sessionLedger.remove(trackId)
        if (removedSession != null) {
            if (removedSession.countsTowardQuota) {
                sessionQuotaBytes = (sessionQuotaBytes - removedSession.allocatedBytes).coerceAtLeast(0L)
            }
            File(sessionsRootDir, removedSession.dirName).deleteRecursively()
        }
        totalBytes += effectiveSize
        val evictOutcome = evictIfNeededLocked(limitBytes, setOf(trackId))
        persistIndexLocked()
        return evictOutcome.first
    }

    fun sessionDir(trackId: String): File =
        File(sessionsRootDir, sessionDirName(trackId))

    fun markSessionActive(
        trackId: String,
        countsTowardQuota: Boolean,
        transitionSeq: Long? = null,
        sessionId: UUID? = null,
        allowClaimOwnership: Boolean = true,
        ensureDirCreated: Boolean = false,
        isCallerStillValid: (() -> Boolean)? = null
    ): File = synchronized(lock) {
        val dirName = sessionDirName(trackId)
        val dirFile = File(sessionsRootDir, dirName)
        if (isCallerStillValid != null && !isCallerStillValid()) {
            return@synchronized dirFile
        }
        val now = clockMs()
        val existing = sessionLedger[trackId]
        if (existing != null) {
            val differentOwner = sessionId != null &&
                existing.ownerSessionId != null &&
                existing.ownerSessionId != sessionId
            if (differentOwner) {
                if (!allowClaimOwnership) {
                    return@synchronized File(sessionsRootDir, existing.dirName)
                }
                if (existing.countsTowardQuota && !countsTowardQuota) {
                    sessionQuotaBytes = (sessionQuotaBytes - existing.allocatedBytes).coerceAtLeast(0L)
                } else if (!existing.countsTowardQuota && countsTowardQuota) {
                    sessionQuotaBytes += existing.allocatedBytes
                }
                existing.ownerSessionId = sessionId
                existing.isActive = true
                existing.countsTowardQuota = countsTowardQuota
                existing.lastAccessedMs = now
                existing.transitionSeq = transitionSeq ?: 0L
                existing.quotaReserveSeq = 0L
            } else {
                if (transitionSeq != null && transitionSeq < existing.transitionSeq) {
                    return@synchronized File(sessionsRootDir, existing.dirName)
                }
                if (existing.countsTowardQuota && !countsTowardQuota) {
                    sessionQuotaBytes = (sessionQuotaBytes - existing.allocatedBytes).coerceAtLeast(0L)
                } else if (!existing.countsTowardQuota && countsTowardQuota) {
                    sessionQuotaBytes += existing.allocatedBytes
                }
                if (sessionId != null) {
                    existing.ownerSessionId = sessionId
                }
                existing.isActive = true
                existing.countsTowardQuota = countsTowardQuota
                existing.lastAccessedMs = now
                if (transitionSeq != null) {
                    existing.transitionSeq = transitionSeq
                }
            }
        } else {
            sessionLedger[trackId] = SessionLedgerEntry(
                dirName = dirName,
                allocatedBytes = 0L,
                lastAccessedMs = now,
                isActive = true,
                countsTowardQuota = countsTowardQuota,
                transitionSeq = transitionSeq ?: 0L,
                ownerSessionId = sessionId
            )
        }
        if (ensureDirCreated) {
            dirFile.mkdirs()
        }
        dirFile
    }

    fun markSessionInactive(
        trackId: String,
        allocatedBytes: Long? = null,
        transitionSeq: Long? = null,
        sessionId: UUID? = null
    ) = synchronized(lock) {
        val existing = sessionLedger[trackId]
        if (existing == null) {
            if (allocatedBytes == 0L && sessionId == null) {
                File(sessionsRootDir, sessionDirName(trackId)).deleteRecursively()
            }
            return@synchronized
        }
        if (sessionId != null && existing.ownerSessionId != null && existing.ownerSessionId != sessionId) {
            return@synchronized
        }
        if (transitionSeq != null && transitionSeq < existing.transitionSeq) {
            return@synchronized
        }
        if (!existing.countsTowardQuota) {
            sessionLedger.remove(trackId)
            File(sessionsRootDir, existing.dirName).deleteRecursively()
            return@synchronized
        }
        if (allocatedBytes != null) {
            val safeAlloc = allocatedBytes.coerceAtLeast(0L)
            if (existing.countsTowardQuota) {
                sessionQuotaBytes = (sessionQuotaBytes - existing.allocatedBytes + safeAlloc).coerceAtLeast(0L)
            }
            existing.allocatedBytes = safeAlloc
        }
        existing.isActive = false
        existing.lastAccessedMs = clockMs()
        if (transitionSeq != null) {
            existing.transitionSeq = transitionSeq
        }
    }

    internal fun markSessionInactiveInMemoryImmediate(
        trackId: String,
        allocatedBytes: Long? = null,
        transitionSeq: Long? = null,
        sessionId: UUID? = null
    ) = synchronized(lock) {
        val existing = sessionLedger[trackId] ?: return@synchronized
        if (sessionId != null && existing.ownerSessionId != null && existing.ownerSessionId != sessionId) {
            return@synchronized
        }
        if (transitionSeq != null && transitionSeq < existing.transitionSeq) {
            return@synchronized
        }
        if (!existing.countsTowardQuota) {
            existing.isActive = false
            if (transitionSeq != null) {
                existing.transitionSeq = transitionSeq
            }
            return@synchronized
        }
        if (allocatedBytes != null) {
            val safeAlloc = allocatedBytes.coerceAtLeast(0L)
            sessionQuotaBytes = (sessionQuotaBytes - existing.allocatedBytes + safeAlloc).coerceAtLeast(0L)
            existing.allocatedBytes = safeAlloc
        }
        existing.isActive = false
        existing.lastAccessedMs = clockMs()
        if (transitionSeq != null) {
            existing.transitionSeq = transitionSeq
        }
    }

    fun isSessionActive(trackId: String): Boolean = synchronized(lock) {
        sessionLedger[trackId]?.isActive == true
    }

    internal fun activeSessionOwnerIdForTest(trackId: String): UUID? = synchronized(lock) {
        sessionLedger[trackId]?.takeIf { it.isActive }?.ownerSessionId
    }

    fun reserveSessionBytes(
        trackId: String,
        allocatedBytes: Long,
        limitBytes: Long,
        countsTowardQuota: Boolean,
        sessionId: UUID? = null,
        transitionSeq: Long? = null,
        quotaSeq: Long? = null
    ): Long = synchronized(lock) {
        val safeAlloc = allocatedBytes.coerceAtLeast(0L)
        val now = clockMs()
        val existing = sessionLedger[trackId]
        if (sessionId != null) {
            if (existing == null || !existing.isActive || existing.ownerSessionId != sessionId) {
                return@synchronized totalBytes + sessionQuotaBytes
            }
            if (transitionSeq != null && transitionSeq < existing.transitionSeq) {
                return@synchronized totalBytes + sessionQuotaBytes
            }
        }
        if (existing != null) {
            if (quotaSeq != null && quotaSeq < existing.quotaReserveSeq) {
                return@synchronized totalBytes + sessionQuotaBytes
            }
            if (existing.countsTowardQuota) {
                sessionQuotaBytes = (sessionQuotaBytes - existing.allocatedBytes).coerceAtLeast(0L)
            }
            existing.allocatedBytes = safeAlloc
            existing.countsTowardQuota = countsTowardQuota
            existing.lastAccessedMs = now
            if (quotaSeq != null) {
                existing.quotaReserveSeq = quotaSeq
            }
            if (countsTowardQuota) {
                sessionQuotaBytes += safeAlloc
            }
        } else {
            sessionLedger[trackId] = SessionLedgerEntry(
                dirName = sessionDirName(trackId),
                allocatedBytes = safeAlloc,
                lastAccessedMs = now,
                isActive = true,
                countsTowardQuota = countsTowardQuota,
                quotaReserveSeq = quotaSeq ?: 0L
            )
            if (countsTowardQuota) {
                sessionQuotaBytes += safeAlloc
            }
        }
        val (usage, evictedCompleted) = evictIfNeededLocked(limitBytes, setOf(trackId))
        if (evictedCompleted) {
            persistIndexLocked(now)
        }
        usage
    }

    fun syncSessionQuotaReset(
        trackId: String,
        countsTowardQuota: Boolean,
        limitBytes: Long,
        transitionSeq: Long,
        sessionId: UUID? = null
    ) = synchronized(lock) {
        val existing = sessionLedger[trackId] ?: return@synchronized
        if (sessionId != null && existing.ownerSessionId != null && existing.ownerSessionId != sessionId) {
            return@synchronized
        }
        if (transitionSeq < existing.transitionSeq) return@synchronized
        if (existing.countsTowardQuota) {
            sessionQuotaBytes = (sessionQuotaBytes - existing.allocatedBytes).coerceAtLeast(0L)
        }
        existing.allocatedBytes = 0L
        existing.countsTowardQuota = countsTowardQuota
        existing.lastAccessedMs = clockMs()
        existing.transitionSeq = transitionSeq
        existing.quotaReserveSeq = 0L
        if (!existing.isActive && !countsTowardQuota) {
            sessionLedger.remove(trackId)
            File(sessionsRootDir, existing.dirName).deleteRecursively()
            return@synchronized
        }
        val (_, evictedCompleted) = evictIfNeededLocked(limitBytes, setOf(trackId))
        if (evictedCompleted) {
            persistIndexLocked(existing.lastAccessedMs)
        }
    }

    fun promoteSessionPayloadToCache(
        trackId: String,
        stagedPayloadFile: File,
        destinationFile: File,
        sizeBytes: Long,
        limitBytes: Long,
        sourceExpectedSizeBytes: Long? = null,
        shouldCommit: (() -> Boolean)? = null
    ): Long {
        return try {
            synchronized(lock) {
                if (shouldCommit != null && !shouldCommit()) {
                    runCatching { stagedPayloadFile.delete() }
                    throw kotlinx.coroutines.CancellationException("缓存晋升已取消")
                }
                AtomicFileIO.replaceAtomically(stagedPayloadFile, destinationFile)
                recordCompletedFileLocked(
                    trackId = trackId,
                    file = destinationFile,
                    sizeBytes = sizeBytes,
                    limitBytes = limitBytes,
                    sourceExpectedSizeBytes = sourceExpectedSizeBytes
                )
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (err: Throwable) {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "cache",
                op = "promote_fail",
                reasonCode = CloudTuneDiagLog.classifyThrowableReason(err).takeIf { it != "UNKNOWN_ERROR" } ?: "PROMOTE_FAILED",
                exc = CloudTuneDiagLog.describeExceptionChain(err),
                fileExt = CloudTuneDiagLog.safeFileExt(destinationFile.name)
            )
            throw err
        }
    }

    fun usageBytes(): Long = synchronized(lock) {
        totalBytes + sessionQuotaBytes
    }

    fun completedUsageBytes(): Long = synchronized(lock) {
        totalBytes
    }

    fun hasIncompleteSession(trackId: String): Boolean = synchronized(lock) {
        sessionLedger.containsKey(trackId)
    }

    fun pruneToLimit(limitBytes: Long, extraProtected: Set<String> = emptySet()): Long = synchronized(lock) {
        val (usage, _) = evictIfNeededLocked(limitBytes, extraProtected)
        persistIndexLocked()
        usage
    }

    fun clearAll() {
        synchronized(lock) {
            for ((trackId, entry) in entries.entries.toList()) {
                File(cacheDir, entry.fileName).delete()
                entries.remove(trackId)
            }
            for ((sid, sess) in sessionLedger.entries.toList()) {
                if (sess.isActive) continue
                File(sessionsRootDir, sess.dirName).deleteRecursively()
                sessionLedger.remove(sid)
            }
            if (sessionLedger.isEmpty()) {
                sessionsRootDir.deleteRecursively()
            }
            recomputeTotalBytesLocked()
            cleanupOrphanedFiles()
            persistIndexLocked()
        }
    }

    fun flushIndexIfDirty() {
        synchronized(lock) {
            if (indexDirty) {
                persistIndexLocked()
            }
        }
    }

    private fun evictIfNeededLocked(limitBytes: Long, extraProtected: Set<String>): Pair<Long, Boolean> {
        val idleOversized = sessionLedger.entries.filter { !it.value.isActive && !it.value.countsTowardQuota }
        for ((sid, sess) in idleOversized) {
            File(sessionsRootDir, sess.dirName).deleteRecursively()
            sessionLedger.remove(sid)
        }

        if ((totalBytes + sessionQuotaBytes) <= limitBytes) {
            return (totalBytes + sessionQuotaBytes) to false
        }
        val protectedAll = protectedTrackIds + extraProtected

        // 1) Evict inactive incomplete sessions FIRST so unfinished sessions never evict completed music files.
        val inactiveSessions = sessionLedger.entries
            .filter { !it.value.isActive && it.key !in protectedAll && it.value.countsTowardQuota }
            .sortedBy { it.value.lastAccessedMs }
        for ((sid, sess) in inactiveSessions) {
            if ((totalBytes + sessionQuotaBytes) <= limitBytes) break
            File(sessionsRootDir, sess.dirName).deleteRecursively()
            if (sessionLedger.remove(sid) != null && sess.countsTowardQuota) {
                sessionQuotaBytes = (sessionQuotaBytes - sess.allocatedBytes).coerceAtLeast(0L)
            }
        }

        // 2) Evict oldest unprotected completed LRU cache entries if still over limitBytes.
        var evictedCompleted = false
        if ((totalBytes + sessionQuotaBytes) > limitBytes) {
            val sorted = entries.entries.sortedBy { it.value.lastAccessedMs }
            for ((trackId, entry) in sorted) {
                if ((totalBytes + sessionQuotaBytes) <= limitBytes) break
                if (trackId in protectedAll) continue
                File(cacheDir, entry.fileName).delete()
                if (entries.remove(trackId) != null) {
                    totalBytes = (totalBytes - entry.sizeBytes).coerceAtLeast(0L)
                    evictedCompleted = true
                }
            }
        }
        return (totalBytes + sessionQuotaBytes) to evictedCompleted
    }

    private fun scanPersistedSessionsLocked() {
        sessionLedger.clear()
        sessionQuotaBytes = 0L
        if (!sessionsRootDir.isDirectory) return
        val fallbackNow = clockMs()
        for (dir in sessionsRootDir.listFiles().orEmpty()) {
            if (!dir.isDirectory) {
                dir.deleteRecursively()
                continue
            }
            val metaFile = File(dir, "session.json")
            val parsed = runCatching {
                val obj = JSONObject(metaFile.readText(Charsets.UTF_8))
                val tid = obj.optString("trackId").trim()
                val accessed = obj.optLong("lastAccessedMs", fallbackNow)
                val counts = obj.optBoolean("countsTowardQuota", true)
                val oversized = obj.optBoolean("isOversizedBlockPool", false)
                val intervalsArr = obj.optJSONArray("intervals")
                var savedIntervals: DisjointByteIntervals? = null
                if (intervalsArr != null) {
                    val rebuilt = DisjointByteIntervals()
                    for (i in 0 until intervalsArr.length()) {
                        val item = intervalsArr.optJSONObject(i) ?: continue
                        val s = item.optLong("start", -1L)
                        val e = item.optLong("endExclusive", -1L)
                        if (s >= 0L && e > s) {
                            rebuilt.insert(s, e)
                        }
                    }
                    savedIntervals = rebuilt
                }
                Triple(tid, accessed, Triple(counts, oversized, savedIntervals))
            }.getOrNull()
            if (parsed == null || parsed.first.isEmpty() || entries.containsKey(parsed.first)) {
                dir.deleteRecursively()
                continue
            }
            val (counts, oversized, savedIntervals) = parsed.third
            if (oversized || !counts) {
                dir.deleteRecursively()
                continue
            }
            for (f in dir.listFiles().orEmpty()) {
                if (f.name.endsWith(".tmp")) {
                    f.deleteRecursively()
                }
            }
            val payloadFile = File(dir, "payload.part")
            val payloadLen = if (payloadFile.isFile) payloadFile.length().coerceAtLeast(0L) else 0L
            if (payloadLen <= 0L) {
                dir.deleteRecursively()
                continue
            }
            val coveredBytes = if (savedIntervals != null) {
                savedIntervals.clamp(payloadLen)
                savedIntervals.totalCoveredBytes
            } else {
                payloadLen
            }
            if (coveredBytes <= 0L) {
                dir.deleteRecursively()
                continue
            }
            sessionLedger[parsed.first] = SessionLedgerEntry(
                dirName = dir.name,
                allocatedBytes = coveredBytes,
                lastAccessedMs = parsed.second,
                isActive = false,
                countsTowardQuota = true
            )
            sessionQuotaBytes += coveredBytes
        }
    }

    private fun recomputeTotalBytesLocked() {
        var sum = 0L
        for (entry in entries.values) {
            sum += entry.sizeBytes.coerceAtLeast(0L)
        }
        totalBytes = sum
        var sessSum = 0L
        for (sess in sessionLedger.values) {
            if (sess.countsTowardQuota) {
                sessSum += sess.allocatedBytes.coerceAtLeast(0L)
            }
        }
        sessionQuotaBytes = sessSum
    }

    private fun rebuildEntriesFromDiskLocked() {
        val children = cacheDir.listFiles()?.sortedBy { it.name } ?: return
        for (child in children) {
            val name = child.name
            if (!child.isFile || name == indexFile.name || name.startsWith(".")) continue
            if (name.endsWith(".part") || name.endsWith(".parts") || name.endsWith(".tmp")) continue
            val len = child.length()
            if (len <= 0L) continue
            var dash = name.indexOf('-')
            if (dash <= 0 || dash >= name.lastIndex) continue
            var inferredId = name.substring(0, dash)
            while (entries.containsKey(inferredId)) {
                val nextDash = name.indexOf('-', dash + 1)
                if (nextDash <= 0 || nextDash >= name.lastIndex) {
                    inferredId = "$inferredId#${entries.size}"
                    break
                }
                dash = nextDash
                inferredId = name.substring(0, dash)
            }
            entries[inferredId] = CacheEntry(
                fileName = name,
                sizeBytes = len,
                lastAccessedMs = child.lastModified().coerceAtLeast(0L)
            )
        }
    }

    private fun cleanupOrphanedFiles() {
        val valid = entries.values.map { it.fileName }.toSet()
        val children = cacheDir.listFiles() ?: return
        for (child in children) {
            if (child.name == indexFile.name || child.name in valid) continue
            if (child.name.endsWith(".part") || child.name.endsWith(".parts") || child.name.endsWith(".tmp")) {
                child.deleteRecursively()
            }
        }
    }

    private fun persistIndexLocked(nowMs: Long = clockMs()) {
        val root = JSONObject()
        for ((k, v) in entries) {
            val item = JSONObject()
                .put("fileName", v.fileName)
                .put("sizeBytes", v.sizeBytes)
                .put("lastAccessedMs", v.lastAccessedMs)
            v.sourceExpectedSizeBytes?.takeIf { it > 0L }?.let {
                item.put("sourceExpectedSizeBytes", it)
            }
            root.put(k, item)
        }
        AtomicFileIO.writeText(indexFile, root.toString())
        indexDirty = false
        dirtyHits = 0
        lastFlushMs = nowMs
    }

    companion object {
        const val DIRTY_FLUSH_HITS = 16
        const val DIRTY_FLUSH_INTERVAL_MS = 5_000L
        const val SESSIONS_DIR_NAME = ".sessions"

        fun sessionDirName(trackId: String): String {
            val safe = Cloud189Protocol.sanitizeFileName(trackId).take(40)
            val hash = Cloud189Protocol.accountBucketHash(trackId).take(12)
            return "$safe-$hash"
        }
    }
}
