import Foundation

package struct CacheEntry: Codable, Equatable, Sendable {
    package var fileName: String
    package var sizeBytes: UInt64
    package var lastAccessedMs: Int64

    package init(fileName: String, sizeBytes: UInt64, lastAccessedMs: Int64) {
        self.fileName = fileName
        self.sizeBytes = sizeBytes
        self.lastAccessedMs = lastAccessedMs
    }
}

package actor CacheStore {
    private struct SessionLedgerEntry: Sendable {
        var dirName: String
        var allocatedBytes: UInt64
        var lastAccessedMs: Int64
        var isActive: Bool
        var countsTowardQuota: Bool
        var transitionSeq: UInt64 = 0
    }

    private static let flushDirtyThreshold = 16
    private static let flushInterval: Duration = .seconds(30)
    package static let sessionsSubdirectoryName = ".sessions"

    package nonisolated let cacheDirectory: URL
    package nonisolated let sessionsRootDirectory: URL
    package nonisolated let indexURL: URL
    private var entries: [String: CacheEntry] = [:]
    private var sessionLedger: [String: SessionLedgerEntry] = [:]
    private var totalBytes: UInt64 = 0
    private var sessionQuotaBytes: UInt64 = 0
    private var dirtyAccessCount: Int = 0
    private var lastIndexFlushTime: ContinuousClock.Instant = .now
    private var protectedTrackIDs: Set<String> = []
    private let fm = FileManager.default

    package init(cacheDirectory: URL, indexURL: URL? = nil) throws {
        self.cacheDirectory = cacheDirectory
        self.sessionsRootDirectory = cacheDirectory.appendingPathComponent(Self.sessionsSubdirectoryName, isDirectory: true)
        let resolvedIndexURL = indexURL ?? cacheDirectory.appendingPathComponent("index.json")
        self.indexURL = resolvedIndexURL
        try fm.createDirectory(at: cacheDirectory, withIntermediateDirectories: true)

        let indexExistsOnDisk = fm.fileExists(atPath: resolvedIndexURL.path)
        var shouldPersistRepairedIndex = false

        if indexExistsOnDisk,
           let data = try? Data(contentsOf: resolvedIndexURL),
           let decoded = try? JSONDecoder().decode([String: CacheEntry].self, from: data) {
            // Batch-read directory file sizes once instead of N individual stat() syscalls
            var diskSizesByName: [String: UInt64] = [:]
            if let urls = try? fm.contentsOfDirectory(
                at: cacheDirectory,
                includingPropertiesForKeys: [.fileSizeKey, .isRegularFileKey],
                options: []
            ) {
                for url in urls {
                    if let vals = try? url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey]),
                       vals.isRegularFile == true,
                       let sz = vals.fileSize, sz > 0 {
                        diskSizesByName[url.lastPathComponent] = UInt64(sz)
                    }
                }
            }
            var verified: [String: CacheEntry] = [:]
            verified.reserveCapacity(decoded.count)
            var sum: UInt64 = 0
            for (trackId, var entry) in decoded {
                if let diskSize = diskSizesByName[entry.fileName], diskSize > 0 {
                    if entry.sizeBytes != diskSize {
                        entry.sizeBytes = diskSize
                        shouldPersistRepairedIndex = true
                    }
                    verified[trackId] = entry
                    sum += diskSize
                } else {
                    shouldPersistRepairedIndex = true
                }
            }
            self.entries = verified
            self.totalBytes = sum
        } else if indexExistsOnDisk {
            let rebuilt = Self.rebuildIndexFromDisk(
                in: cacheDirectory,
                indexFileName: resolvedIndexURL.lastPathComponent
            )
            self.entries = rebuilt.entries
            self.totalBytes = rebuilt.totalBytes
            shouldPersistRepairedIndex = true
        }

        Self.cleanupOrphanedTemporaryFiles(
            in: cacheDirectory,
            indexFileName: resolvedIndexURL.lastPathComponent,
            validNames: Set(self.entries.values.map(\.fileName))
        )

        let loadedSessions = Self.scanPersistedSessions(
            sessionsRoot: self.sessionsRootDirectory,
            completedTrackIDs: Set(self.entries.keys)
        )
        self.sessionLedger = loadedSessions.ledger
        self.sessionQuotaBytes = loadedSessions.quotaBytes

        if shouldPersistRepairedIndex {
            do {
                try Self.writeIndex(self.entries, to: resolvedIndexURL)
            } catch {
                CoreDiagLog.ioWarning("CacheStore.writeRepairedIndex", error: error)
            }
        }
    }

    package func setProtectedTrackIDs(_ ids: Set<String>) {
        protectedTrackIDs = ids
    }

    package func cacheFileURL(trackId: String, originalFileName: String) -> URL {
        let safe = Cloud189Protocol.sanitizeFileName(originalFileName)
        return cacheDirectory.appendingPathComponent("\(trackId)-\(safe)")
    }

    /// Read-only lookup for thumbnails and prefetch checks: never touches LRU order or the index file.
    package func peekCachedFile(trackId: String) -> URL? {
        guard let entry = entries[trackId] else { return nil }
        let path = cacheDirectory.appendingPathComponent(entry.fileName)
        let diskSize = (try? fm.attributesOfItem(atPath: path.path))?[.size] as? NSNumber
        return entry.sizeBytes > 0 && diskSize?.uint64Value == entry.sizeBytes ? path : nil
    }

    package func existingCachedFile(trackId: String) -> URL? {
        guard var entry = entries[trackId] else { return nil }
        let path = cacheDirectory.appendingPathComponent(entry.fileName)
        guard let attrs = try? fm.attributesOfItem(atPath: path.path),
              let fileSize = attrs[.size] as? NSNumber,
              fileSize.uint64Value > 0 else {
            entries.removeValue(forKey: trackId)
            totalBytes = totalBytes >= entry.sizeBytes ? (totalBytes - entry.sizeBytes) : 0
            do {
                try flushIndexNow()
            } catch {
                CoreDiagLog.ioWarning("CacheStore.flushIndexOnMissingFile", error: error)
            }
            return nil
        }
        let diskSize = fileSize.uint64Value
        if diskSize != entry.sizeBytes {
            totalBytes = (totalBytes >= entry.sizeBytes ? (totalBytes - entry.sizeBytes) : 0) + diskSize
            entry.sizeBytes = diskSize
        }
        entry.lastAccessedMs = Self.nowMs()
        entries[trackId] = entry
        dirtyAccessCount += 1

        let now = ContinuousClock.now
        if dirtyAccessCount >= Self.flushDirtyThreshold
            || lastIndexFlushTime.duration(to: now) >= Self.flushInterval {
            do {
                try flushIndexNow(at: now)
            } catch {
                CoreDiagLog.ioWarning("CacheStore.flushIndexOnLRU", error: error)
            }
        }
        return path
    }

    @discardableResult
    package func recordCompletedFile(
        trackId: String,
        fileURL: URL,
        sizeBytes: UInt64,
        limitBytes: UInt64
    ) throws -> UInt64 {
        let resolvedSize: UInt64
        if sizeBytes > 0 {
            resolvedSize = sizeBytes
        } else if let attrs = try? fm.attributesOfItem(atPath: fileURL.path),
                  let diskNum = attrs[.size] as? NSNumber {
            resolvedSize = diskNum.uint64Value
        } else {
            resolvedSize = 0
        }

        if let previous = entries[trackId] {
            totalBytes = totalBytes >= previous.sizeBytes ? (totalBytes - previous.sizeBytes) : 0
        }
        if let removedSession = sessionLedger.removeValue(forKey: trackId) {
            if removedSession.countsTowardQuota {
                sessionQuotaBytes = sessionQuotaBytes >= removedSession.allocatedBytes
                    ? (sessionQuotaBytes - removedSession.allocatedBytes)
                    : 0
            }
            let sessionDir = sessionsRootDirectory.appendingPathComponent(removedSession.dirName, isDirectory: true)
            try? fm.removeItem(at: sessionDir)
        }
        entries[trackId] = CacheEntry(
            fileName: fileURL.lastPathComponent,
            sizeBytes: resolvedSize,
            lastAccessedMs: Self.nowMs()
        )
        totalBytes += resolvedSize
        let evictOutcome = evictIfNeededInternal(limitBytes: limitBytes, extraProtected: [trackId])
        try flushIndexNow()
        return evictOutcome.usageBytes
    }

    package func sessionDirectoryURL(for trackId: String) -> URL {
        let dirName = Self.sessionDirName(for: trackId)
        return sessionsRootDirectory.appendingPathComponent(dirName, isDirectory: true)
    }

    @discardableResult
    package func markSessionActive(
        trackId: String,
        countsTowardQuota: Bool,
        transitionSeq: UInt64? = nil
    ) -> URL {
        let dirName = Self.sessionDirName(for: trackId)
        let now = Self.nowMs()
        if var existing = sessionLedger[trackId] {
            if let transitionSeq, transitionSeq < existing.transitionSeq {
                return sessionsRootDirectory.appendingPathComponent(existing.dirName, isDirectory: true)
            }
            if existing.countsTowardQuota && !countsTowardQuota {
                sessionQuotaBytes = sessionQuotaBytes >= existing.allocatedBytes ? (sessionQuotaBytes - existing.allocatedBytes) : 0
            } else if !existing.countsTowardQuota && countsTowardQuota {
                sessionQuotaBytes += existing.allocatedBytes
            }
            existing.isActive = true
            existing.countsTowardQuota = countsTowardQuota
            existing.lastAccessedMs = now
            if let transitionSeq {
                existing.transitionSeq = transitionSeq
            }
            sessionLedger[trackId] = existing
        } else {
            sessionLedger[trackId] = SessionLedgerEntry(
                dirName: dirName,
                allocatedBytes: 0,
                lastAccessedMs: now,
                isActive: true,
                countsTowardQuota: countsTowardQuota,
                transitionSeq: transitionSeq ?? 0
            )
        }
        return sessionsRootDirectory.appendingPathComponent(dirName, isDirectory: true)
    }

    package func markSessionInactive(
        trackId: String,
        allocatedBytes: UInt64? = nil,
        transitionSeq: UInt64? = nil
    ) {
        guard var existing = sessionLedger[trackId] else {
            if allocatedBytes == 0 {
                let dirName = Self.sessionDirName(for: trackId)
                try? fm.removeItem(at: sessionsRootDirectory.appendingPathComponent(dirName, isDirectory: true))
            }
            return
        }
        if let transitionSeq, transitionSeq < existing.transitionSeq {
            return
        }
        if !existing.countsTowardQuota {
            sessionLedger.removeValue(forKey: trackId)
            try? fm.removeItem(at: sessionsRootDirectory.appendingPathComponent(existing.dirName, isDirectory: true))
            return
        }
        if let allocatedBytes {
            if existing.countsTowardQuota {
                sessionQuotaBytes = (sessionQuotaBytes >= existing.allocatedBytes ? (sessionQuotaBytes - existing.allocatedBytes) : 0) + allocatedBytes
            }
            existing.allocatedBytes = allocatedBytes
        }
        existing.isActive = false
        existing.lastAccessedMs = Self.nowMs()
        if let transitionSeq {
            existing.transitionSeq = transitionSeq
        }
        sessionLedger[trackId] = existing
    }

    package func isSessionActive(trackId: String) -> Bool {
        sessionLedger[trackId]?.isActive == true
    }

    package func removeSession(trackId: String) {
        let dirName: String
        if let removed = sessionLedger.removeValue(forKey: trackId) {
            if removed.countsTowardQuota {
                sessionQuotaBytes = sessionQuotaBytes >= removed.allocatedBytes ? (sessionQuotaBytes - removed.allocatedBytes) : 0
            }
            dirName = removed.dirName
        } else {
            dirName = Self.sessionDirName(for: trackId)
        }
        try? fm.removeItem(at: sessionsRootDirectory.appendingPathComponent(dirName, isDirectory: true))
    }

    @discardableResult
    package func reserveSessionBytes(
        trackId: String,
        allocatedBytes: UInt64,
        limitBytes: UInt64,
        countsTowardQuota: Bool
    ) -> UInt64 {
        let dirName = Self.sessionDirName(for: trackId)
        let now = Self.nowMs()
        if var existing = sessionLedger[trackId] {
            if existing.countsTowardQuota {
                sessionQuotaBytes = sessionQuotaBytes >= existing.allocatedBytes ? (sessionQuotaBytes - existing.allocatedBytes) : 0
            }
            existing.allocatedBytes = allocatedBytes
            existing.countsTowardQuota = countsTowardQuota
            existing.lastAccessedMs = now
            sessionLedger[trackId] = existing
            if countsTowardQuota {
                sessionQuotaBytes += allocatedBytes
            }
        } else {
            sessionLedger[trackId] = SessionLedgerEntry(
                dirName: dirName,
                allocatedBytes: allocatedBytes,
                lastAccessedMs: now,
                isActive: true,
                countsTowardQuota: countsTowardQuota
            )
            if countsTowardQuota {
                sessionQuotaBytes += allocatedBytes
            }
        }
        let outcome = evictIfNeededInternal(limitBytes: limitBytes, extraProtected: [trackId])
        if outcome.didEvictCompletedEntries {
            flushIndexBestEffort(context: "CacheStore.reserveSessionQuota")
        }
        return outcome.usageBytes
    }

    private func flushIndexBestEffort(context: String) {
        do {
            try flushIndexNow()
        } catch {
            CoreDiagLog.ioWarning(context, error: error)
        }
    }

    package func syncSessionQuotaReset(
        trackId: String,
        countsTowardQuota: Bool,
        limitBytes: UInt64,
        transitionSeq: UInt64
    ) {
        guard var existing = sessionLedger[trackId], transitionSeq >= existing.transitionSeq else {
            return
        }
        if existing.countsTowardQuota {
            sessionQuotaBytes = sessionQuotaBytes >= existing.allocatedBytes ? (sessionQuotaBytes - existing.allocatedBytes) : 0
        }
        existing.allocatedBytes = 0
        existing.countsTowardQuota = countsTowardQuota
        existing.lastAccessedMs = Self.nowMs()
        existing.transitionSeq = transitionSeq
        if !existing.isActive && !countsTowardQuota {
            sessionLedger.removeValue(forKey: trackId)
            try? fm.removeItem(at: sessionsRootDirectory.appendingPathComponent(existing.dirName, isDirectory: true))
            return
        }
        sessionLedger[trackId] = existing
        let outcome = evictIfNeededInternal(limitBytes: limitBytes, extraProtected: [trackId])
        if outcome.didEvictCompletedEntries {
            flushIndexBestEffort(context: "CacheStore.syncSessionQuotaReset")
        }
    }

    package func promoteSessionPayloadToCache(
        trackId: String,
        payloadURL: URL,
        destinationURL: URL,
        sizeBytes: UInt64,
        limitBytes: UInt64,
        shouldCommit: @Sendable () -> Bool
    ) throws -> UInt64 {
        // Checked and committed without suspension: a session that replaces a revoked one can only register before
        // or after this call, so its directory is never the one removed below.
        guard shouldCommit() else { throw CancellationError() }
        if fm.fileExists(atPath: destinationURL.path) {
            _ = try fm.replaceItemAt(destinationURL, withItemAt: payloadURL)
        } else {
            try fm.moveItem(at: payloadURL, to: destinationURL)
        }
        return try recordCompletedFile(
            trackId: trackId,
            fileURL: destinationURL,
            sizeBytes: sizeBytes,
            limitBytes: limitBytes
        )
    }

    package func usageBytes() -> UInt64 {
        totalBytes + sessionQuotaBytes
    }

    package func completedUsageBytes() -> UInt64 {
        totalBytes
    }

    package func hasIncompleteSession(trackId: String) -> Bool {
        sessionLedger[trackId] != nil
    }

    @discardableResult
    package func pruneToLimit(limitBytes: UInt64, extraProtected: Set<String> = []) throws -> UInt64 {
        let outcome = evictIfNeededInternal(limitBytes: limitBytes, extraProtected: extraProtected)
        try flushIndexNow()
        return outcome.usageBytes
    }

    package func clearAll() throws {
        for (_, entry) in entries {
            let target = cacheDirectory.appendingPathComponent(entry.fileName)
            try? fm.removeItem(at: target)
        }
        entries = [:]
        totalBytes = 0

        var retainedSessions: [String: SessionLedgerEntry] = [:]
        var retainedSessionQuota: UInt64 = 0
        for (trackId, sess) in sessionLedger {
            if sess.isActive {
                retainedSessions[trackId] = sess
                if sess.countsTowardQuota {
                    retainedSessionQuota += sess.allocatedBytes
                }
                continue
            }
            try? fm.removeItem(at: sessionsRootDirectory.appendingPathComponent(sess.dirName, isDirectory: true))
        }
        sessionLedger = retainedSessions
        sessionQuotaBytes = retainedSessionQuota
        if sessionLedger.isEmpty {
            try? fm.removeItem(at: sessionsRootDirectory)
        }

        Self.cleanupOrphanedTemporaryFiles(
            in: cacheDirectory,
            indexFileName: indexURL.lastPathComponent,
            validNames: Set(entries.values.map(\.fileName))
        )
        try flushIndexNow()
    }

    private func evictIfNeededInternal(
        limitBytes: UInt64,
        extraProtected: Set<String>
    ) -> (usageBytes: UInt64, didEvictCompletedEntries: Bool) {
        // Always purge any idle oversized block-pool sessions (countsTowardQuota == false) so temporary video blocks never linger on disk.
        let idleOversized = sessionLedger.filter { !$0.value.isActive && !$0.value.countsTowardQuota }
        for (sid, sess) in idleOversized {
            try? fm.removeItem(at: sessionsRootDirectory.appendingPathComponent(sess.dirName, isDirectory: true))
            sessionLedger.removeValue(forKey: sid)
        }

        guard (totalBytes + sessionQuotaBytes) > limitBytes else {
            return (totalBytes + sessionQuotaBytes, false)
        }
        let protectedAll = protectedTrackIDs.union(extraProtected)

        // Step 1: Evict inactive incomplete sessions FIRST so unfinished fragments never crowd out completed music cache.
        let inactiveSessionCandidates = sessionLedger
            .filter { !$0.value.isActive && !protectedAll.contains($0.key) && $0.value.countsTowardQuota }
            .sorted { $0.value.lastAccessedMs < $1.value.lastAccessedMs }
        for (sid, sess) in inactiveSessionCandidates {
            if (totalBytes + sessionQuotaBytes) <= limitBytes { break }
            try? fm.removeItem(at: sessionsRootDirectory.appendingPathComponent(sess.dirName, isDirectory: true))
            sessionLedger.removeValue(forKey: sid)
            sessionQuotaBytes = sessionQuotaBytes >= sess.allocatedBytes ? (sessionQuotaBytes - sess.allocatedBytes) : 0
        }

        // Step 2: Evict oldest unprotected completed LRU cache entries if still above limitBytes.
        var evictedCompleted = false
        if (totalBytes + sessionQuotaBytes) > limitBytes {
            let candidates = entries.sorted { $0.value.lastAccessedMs < $1.value.lastAccessedMs }
            for (trackId, entry) in candidates {
                if (totalBytes + sessionQuotaBytes) <= limitBytes { break }
                if protectedAll.contains(trackId) { continue }
                let target = cacheDirectory.appendingPathComponent(entry.fileName)
                try? fm.removeItem(at: target)
                entries.removeValue(forKey: trackId)
                totalBytes = totalBytes >= entry.sizeBytes ? (totalBytes - entry.sizeBytes) : 0
                evictedCompleted = true
            }
        }
        return (totalBytes + sessionQuotaBytes, evictedCompleted)
    }

    package static func sessionDirName(for trackId: String) -> String {
        let safePrefix = String(Cloud189Protocol.sanitizeFileName(trackId).prefix(40))
        let digestSuffix = String(Cloud189Protocol.accountBucketHash(for: trackId).prefix(12))
        return "\(safePrefix)-\(digestSuffix)"
    }

    private struct PersistedSessionHeader: Codable {
        var trackId: String
        var lastAccessedMs: Int64?
        var countsTowardQuota: Bool?
        var isOversizedBlockPool: Bool?
        var intervals: DisjointByteIntervals?
    }

    private static func scanPersistedSessions(
        sessionsRoot: URL,
        completedTrackIDs: Set<String>
    ) -> (ledger: [String: SessionLedgerEntry], quotaBytes: UInt64) {
        let fm = FileManager.default
        guard let dirs = try? fm.contentsOfDirectory(
            at: sessionsRoot,
            includingPropertiesForKeys: [.isDirectoryKey, .contentModificationDateKey]
        ) else {
            return ([:], 0)
        }
        var ledger: [String: SessionLedgerEntry] = [:]
        var quotaSum: UInt64 = 0
        let fallbackNow = nowMs()

        for dirURL in dirs {
            var isDir: ObjCBool = false
            guard fm.fileExists(atPath: dirURL.path, isDirectory: &isDir), isDir.boolValue else {
                try? fm.removeItem(at: dirURL)
                continue
            }
            let metaURL = dirURL.appendingPathComponent("session.json")
            guard let rawMeta = try? Data(contentsOf: metaURL),
                  let header = try? JSONDecoder().decode(PersistedSessionHeader.self, from: rawMeta),
                  !header.trackId.isEmpty,
                  !completedTrackIDs.contains(header.trackId) else {
                try? fm.removeItem(at: dirURL)
                continue
            }
            let counts = header.countsTowardQuota ?? true
            if header.isOversizedBlockPool == true || !counts {
                try? fm.removeItem(at: dirURL)
                continue
            }
            if let files = try? fm.contentsOfDirectory(at: dirURL, includingPropertiesForKeys: nil) {
                for f in files where f.lastPathComponent.hasSuffix(".tmp") {
                    try? fm.removeItem(at: f)
                }
            }
            let payloadURL = dirURL.appendingPathComponent("payload.part")
            let payloadBytes: UInt64 = (try? fm.attributesOfItem(atPath: payloadURL.path))
                .flatMap { $0[.size] as? NSNumber }?
                .uint64Value ?? 0
            guard payloadBytes > 0 else {
                try? fm.removeItem(at: dirURL)
                continue
            }
            let coveredBytes: UInt64
            if var savedIntervals = header.intervals {
                savedIntervals.clamp(to: payloadBytes)
                coveredBytes = savedIntervals.totalCoveredBytes
            } else {
                coveredBytes = payloadBytes
            }
            guard coveredBytes > 0 else {
                try? fm.removeItem(at: dirURL)
                continue
            }
            let accessed = header.lastAccessedMs ?? fallbackNow
            ledger[header.trackId] = SessionLedgerEntry(
                dirName: dirURL.lastPathComponent,
                allocatedBytes: coveredBytes,
                lastAccessedMs: accessed,
                isActive: false,
                countsTowardQuota: true
            )
            quotaSum += coveredBytes
        }
        return (ledger, quotaSum)
    }

    private static func rebuildIndexFromDisk(
        in cacheDirectory: URL,
        indexFileName: String
    ) -> (entries: [String: CacheEntry], totalBytes: UInt64) {
        let fm = FileManager.default
        guard let children = try? fm.contentsOfDirectory(
            at: cacheDirectory,
            includingPropertiesForKeys: [.isRegularFileKey, .isDirectoryKey, .fileSizeKey, .contentModificationDateKey]
        ) else {
            return ([:], 0)
        }

        var rebuilt: [String: CacheEntry] = [:]
        var sum: UInt64 = 0
        let fallbackNow = nowMs()

        for url in children.sorted(by: { $0.lastPathComponent < $1.lastPathComponent }) {
            let name = url.lastPathComponent
            if name == indexFileName || name.hasPrefix(".") { continue }
            if name.hasSuffix(".part") || name.hasSuffix(".parts") || name.hasSuffix(".tmp") {
                continue
            }
            var isDir: ObjCBool = false
            guard fm.fileExists(atPath: url.path, isDirectory: &isDir), !isDir.boolValue else {
                continue
            }
            guard let attrs = try? fm.attributesOfItem(atPath: url.path),
                  let sizeNum = attrs[.size] as? NSNumber,
                  sizeNum.uint64Value > 0,
                  let trackId = parseTrackId(fromCachedFileName: name) else {
                continue
            }
            let size = sizeNum.uint64Value
            let modMs = (attrs[.modificationDate] as? Date).map { Int64($0.timeIntervalSince1970 * 1000) } ?? fallbackNow
            if let existing = rebuilt[trackId] {
                if modMs >= existing.lastAccessedMs {
                    sum = (sum >= existing.sizeBytes ? (sum - existing.sizeBytes) : 0) + size
                    rebuilt[trackId] = CacheEntry(fileName: name, sizeBytes: size, lastAccessedMs: modMs)
                }
            } else {
                rebuilt[trackId] = CacheEntry(fileName: name, sizeBytes: size, lastAccessedMs: modMs)
                sum += size
            }
        }
        return (rebuilt, sum)
    }

    private static func parseTrackId(fromCachedFileName fileName: String) -> String? {
        guard let firstDash = fileName.firstIndex(of: "-"),
              firstDash > fileName.startIndex,
              fileName.index(after: firstDash) < fileName.endIndex else {
            return nil
        }
        let firstPrefix = fileName[..<firstDash]
        guard let lastDash = fileName.lastIndex(of: "-"),
              fileName.index(after: lastDash) < fileName.endIndex else {
            return nil
        }
        if firstDash == lastDash || firstPrefix.allSatisfy(\.isNumber) {
            return String(firstPrefix)
        }
        let lastPrefix = fileName[..<lastDash]
        if !lastPrefix.contains(" ") && !lastPrefix.contains(".") {
            return String(lastPrefix)
        }
        return String(firstPrefix)
    }

    private static func cleanupOrphanedTemporaryFiles(
        in cacheDirectory: URL,
        indexFileName: String,
        validNames: Set<String>
    ) {
        guard let children = try? FileManager.default.contentsOfDirectory(at: cacheDirectory, includingPropertiesForKeys: nil) else {
            return
        }
        for url in children {
            let name = url.lastPathComponent
            if name == indexFileName || validNames.contains(name) { continue }
            if name.hasSuffix(".part") || name.hasSuffix(".parts") || name.hasSuffix(".tmp") {
                try? FileManager.default.removeItem(at: url)
            }
        }
    }

    private static func writeIndex(_ entries: [String: CacheEntry], to indexURL: URL) throws {
        let data = try JSONEncoder().encode(entries)
        try data.write(to: indexURL, options: .atomic)
    }

    private func flushIndexNow(at instant: ContinuousClock.Instant = .now) throws {
        try Self.writeIndex(entries, to: indexURL)
        dirtyAccessCount = 0
        lastIndexFlushTime = instant
    }

    private static func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }
}
