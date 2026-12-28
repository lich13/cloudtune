import Darwin
import Foundation

package struct MediaCacheSessionMetadata: Codable, Sendable {
    package var schemaVersion: Int
    package var trackId: String
    package var fileName: String
    package var totalSize: UInt64?
    package var supportsRange: Bool?
    package var validator: AssetVersionValidator?
    package var lastAccessedMs: Int64
    package var countsTowardQuota: Bool
    package var isOversizedBlockPool: Bool
    package var intervals: DisjointByteIntervals

    package init(
        schemaVersion: Int = 1,
        trackId: String,
        fileName: String,
        totalSize: UInt64?,
        supportsRange: Bool?,
        validator: AssetVersionValidator?,
        lastAccessedMs: Int64,
        countsTowardQuota: Bool,
        isOversizedBlockPool: Bool,
        intervals: DisjointByteIntervals
    ) {
        self.schemaVersion = schemaVersion
        self.trackId = trackId
        self.fileName = fileName
        self.totalSize = totalSize
        self.supportsRange = supportsRange
        self.validator = validator
        self.lastAccessedMs = lastAccessedMs
        self.countsTowardQuota = countsTowardQuota
        self.isOversizedBlockPool = isOversizedBlockPool
        self.intervals = intervals
    }
}

package final class MediaCacheSession: @unchecked Sendable {
    package static let multiConnectionThresholdBytes: UInt64 = 1_048_576
    package static let urgentSliceBytes: UInt64 = 524_288
    package static let windowSliceBytes: UInt64 = 1_048_576
    package static let audioWindowBytes: UInt64 = 16 * 1024 * 1024
    package static let videoWindowBytes: UInt64 = 32 * 1024 * 1024
    package static let tailExtendThresholdBytes: UInt64 = 8 * 1024 * 1024
    package static let seekTailWarmupBytes: UInt64 = 262_144
    package static let oversizedBlockBytes: UInt64 = 4 * 1024 * 1024
    package static let oversizedMaxResidentBlocks: Int = 8
    package static var oversizedVideoWindowBlocks: UInt64 {
        UInt64(max(2, oversizedMaxResidentBlocks - 3))
    }
    private static let earlyMetadataInitialBytes: UInt64 = 65_536
    private static let earlyMetadataStepBytes: UInt64 = 131_072
    private static let earlyMetadataMaxBytes: UInt64 = 1_572_864
    private static let sidecarPersistMinBytes: UInt64 = 1_572_864
    private static let sidecarPersistMinInterval: Duration = .milliseconds(2500)
    package static let defaultOversizedIdleGraceDuration: Duration = .seconds(5)

    package let accountHash: String
    package let trackId: String
    package let fileName: String
    package let cacheDestinationURL: URL
    package let cacheLimitBytes: UInt64
    private let cacheStore: CacheStore
    private let semaphore: GlobalTransferSemaphore
    private let fetcher: UpstreamStreamFetcher
    private let urlRefresher: (@Sendable (String, URL?) async throws -> URL)?
    private let onEdgeURLResolved: (@Sendable (String, URL) async -> Void)?
    private let onStatusUpdate: (@Sendable (String, String, TransferStatus?) async -> Void)?
    private let onWriteThroughCompleted: (@Sendable (String, String, URL) async -> Void)?
    private let onEarlyMetadata: (@Sendable (String, String, ParsedAudioMetadata) async -> Void)?

    private struct ReaderWaiter {
        let id: UUID
        let offset: UInt64
        let continuation: CheckedContinuation<Void, Error>
    }

    private struct StaleStorageEpochError: Error {}

    private struct ScopedWorkerError {
        let error: Error
        let range: ByteInterval?
        let epoch: UInt64
    }

    private struct WindowPlan: Equatable {
        let cursorGrid: UInt64
        let endExclusive: UInt64
        let fillsSeekHoles: Bool
    }

    private static let memoryChunkBytes: UInt64 = 65_536
    private static let maxMemoryChunks: Int = 64 // 4 MiB bounded in-memory passthrough on ENOSPC

    private static let transitionSeqLock = NSLock()
    nonisolated(unsafe) private static var transitionSeqCounter: UInt64 = 0

    private static func nextTransitionSeq() -> UInt64 {
        transitionSeqLock.withLock {
            transitionSeqCounter &+= 1
            return transitionSeqCounter
        }
    }

    private let lock = NSLock()
    private let sidecarLock = NSLock()
    private let blockPoolFileLock = NSLock()
    private var storageRWLock = pthread_rwlock_t()
    private let sessionDirURL: URL
    private let payloadURL: URL
    private let metadataURL: URL

    private var remoteURL: URL
    private var registeredExpectedSize: UInt64
    private var cacheThreads: Int
    private var payloadFD: Int32 = -1
    private var promotedFD: Int32 = -1
    private var promotedURL: URL?
    private var isPromoted = false
    private var isPromoting = false
    private var isRevoked = false
    private var eofReachedForUnknownTotal = false

    private var storageEpoch: UInt64 = 0
    private var activityTransitionSeq: UInt64 = 0
    private var intervals = DisjointByteIntervals()
    private var residentBlockAccessSeq: [UInt64: UInt64] = [:]
    private var oversizedBlockFDs: [UInt64: Int32] = [:]
    private var blockAccessClock: UInt64 = 0
    private var totalSize: UInt64?
    private var supportsRange: Bool?
    private var validator: AssetVersionValidator?
    private var isOversizedBlockPool = false
    private var countsTowardQuota = true
    private let oversizedIdleGraceDuration: Duration
    private var oversizedIdlePurgeTask: Task<Void, Never>?

    private var mutationSeq: UInt64 = 0
    private var persistedSeq: UInt64 = 0
    private var dirtySidecarBytes: UInt64 = 0
    private var lastSidecarPersistInstant: ContinuousClock.Instant = .now
    private var lastReservedQuotaBytes: UInt64 = 0

    private var activeReaderCount: Int = 0
    private var isPrefetching: Bool = false
    private var playheadOffset: UInt64 = 0
    private var lastWindowPlan: WindowPlan?
    private var waiters: [UUID: ReaderWaiter] = [:]
    private var idleWaiters: [UUID: CheckedContinuation<Void, Never>] = [:]
    private var scopedWorkerError: ScopedWorkerError?
    private var memoryPassthroughMode = false
    private var memoryIntervals = DisjointByteIntervals()
    private var memoryChunks: [UInt64: Data] = [:]
    private var memoryChunkAccessSeq: [UInt64: UInt64] = [:]
    private var memoryChunkClock: UInt64 = 0
    package var simulateDiskFullOnWriteForTest = false

    private var inFlightSlices: [ByteInterval: Task<Void, Never>] = [:]
    private var inFlightSliceTokens: [ByteInterval: UInt64] = [:]
    private var pendingWindowSlices: [ByteInterval] = []
    private var activeWindowWorkers: [Int: Task<Void, Never>] = [:]
    private var nextWindowWorkerID: Int = 0
    private var nextWorkerToken: UInt64 = 0
    private var revokeLedgerTask: Task<Void, Never>?
    private final class InFlightRefreshEntry: @unchecked Sendable {
        let id = UUID()
        let failedURL: URL
        var waiters: [UUID: CheckedContinuation<URL, Error>] = [:]
        var task: Task<Void, Never>?

        init(failedURL: URL) {
            self.failedURL = failedURL
        }
    }

    private var sequentialFallbackTask: Task<Void, Never>?
    private var sequentialFallbackToken: UInt64 = 0
    private var sequentialCursor: UInt64 = 0
    private var sequentialPacer: CheckedContinuation<Void, Never>?
    private var tailWarmupScheduled = false
    private var inFlightRefreshEntries: [UUID: InFlightRefreshEntry] = [:]

    private var windowBytesTransferred: UInt64 = 0
    private var lastSpeedSampleInstant: ContinuousClock.Instant = .now
    private var emaSpeedBps: Double = 0
    private var didPublishRunningStatus = false
    private var statusSeq: UInt64 = 0

    private var nextEarlyMetadataThreshold: UInt64 = MediaCacheSession.earlyMetadataInitialBytes
    private var didAttemptInitialHeaderPass = false
    private var earlyMetadataComplete = false
    private var lastEmittedMetadata: ParsedAudioMetadata?
    private var earlyMetadataTask: Task<Void, Never>?
    private var pendingEarlyMetadataEval = false

    package init(
        registration: StreamSourceRegistration,
        cacheStore: CacheStore,
        semaphore: GlobalTransferSemaphore,
        fetcher: UpstreamStreamFetcher,
        urlRefresher: (@Sendable (String, URL?) async throws -> URL)?,
        onEdgeURLResolved: (@Sendable (String, URL) async -> Void)?,
        onStatusUpdate: (@Sendable (String, String, TransferStatus?) async -> Void)?,
        onWriteThroughCompleted: (@Sendable (String, String, URL) async -> Void)?,
        onEarlyMetadata: (@Sendable (String, String, ParsedAudioMetadata) async -> Void)?,
        oversizedIdleGraceDuration: Duration = MediaCacheSession.defaultOversizedIdleGraceDuration
    ) async throws {
        self.oversizedIdleGraceDuration = oversizedIdleGraceDuration
        self.accountHash = registration.accountHash
        self.trackId = registration.trackId
        self.fileName = registration.fileName
        self.remoteURL = registration.remoteURL
        self.registeredExpectedSize = registration.expectedSize
        self.cacheDestinationURL = registration.cacheDestinationURL
        self.cacheLimitBytes = registration.cacheLimitBytes
        self.cacheThreads = max(1, min(registration.cacheThreads, AccountSettings.maxCacheThreads))
        self.cacheStore = cacheStore
        self.semaphore = semaphore
        self.fetcher = fetcher
        self.urlRefresher = urlRefresher
        self.onEdgeURLResolved = onEdgeURLResolved
        self.onStatusUpdate = onStatusUpdate
        self.onWriteThroughCompleted = onWriteThroughCompleted
        self.onEarlyMetadata = onEarlyMetadata

        let initialOversized = Self.shouldUseOversizedBlockPool(
            fileName: registration.fileName,
            totalSize: registration.expectedSize > 0 ? registration.expectedSize : nil,
            cacheLimitBytes: registration.cacheLimitBytes
        )
        self.isOversizedBlockPool = initialOversized
        self.countsTowardQuota = !initialOversized

        let initialSeq = Self.nextTransitionSeq()
        self.activityTransitionSeq = initialSeq
        let dirURL = await cacheStore.markSessionActive(
            trackId: registration.trackId,
            countsTowardQuota: !initialOversized,
            transitionSeq: initialSeq
        )
        self.sessionDirURL = dirURL
        self.payloadURL = dirURL.appendingPathComponent("payload.part", isDirectory: false)
        self.metadataURL = dirURL.appendingPathComponent("session.json", isDirectory: false)
        try FileManager.default.createDirectory(at: dirURL, withIntermediateDirectories: true)

        var hadConflictingSavedSize = false
        if let raw = try? Data(contentsOf: metadataURL),
           let saved = try? JSONDecoder().decode(MediaCacheSessionMetadata.self, from: raw),
           saved.trackId == registration.trackId {
            let savedTotalConflict = (saved.totalSize != nil && saved.totalSize! > 0 && registration.expectedSize > 0 && saved.totalSize! != registration.expectedSize)
            let savedBoundsConflict = (registration.expectedSize > 0 && saved.intervals.upperBoundExclusive > registration.expectedSize)
            if savedTotalConflict || savedBoundsConflict {
                hadConflictingSavedSize = true
            } else {
                if let savedTotal = saved.totalSize, savedTotal > 0 {
                    self.totalSize = savedTotal
                }
                self.supportsRange = saved.supportsRange
                self.validator = saved.validator
                self.isOversizedBlockPool = Self.shouldUseOversizedBlockPool(
                    fileName: registration.fileName,
                    totalSize: self.totalSize ?? (registration.expectedSize > 0 ? registration.expectedSize : nil),
                    cacheLimitBytes: registration.cacheLimitBytes
                )
                self.countsTowardQuota = !self.isOversizedBlockPool
                self.intervals = saved.intervals
            }
        }

        if hadConflictingSavedSize {
            try? FileManager.default.removeItem(at: metadataURL)
            Self.removeOversizedBlockFiles(in: dirURL)
            try? FileManager.default.removeItem(at: payloadURL)
        }
        if self.countsTowardQuota != (!initialOversized) || (hadConflictingSavedSize && self.countsTowardQuota) {
            let syncSeq = Self.nextTransitionSeq()
            self.activityTransitionSeq = syncSeq
            await cacheStore.syncSessionQuotaReset(
                trackId: registration.trackId,
                countsTowardQuota: self.countsTowardQuota,
                limitBytes: registration.cacheLimitBytes,
                transitionSeq: syncSeq
            )
        }

        if self.isOversizedBlockPool {
            rebuildOversizedBlockInventory()
        } else {
            let fd = Darwin.open(payloadURL.path, O_CREAT | O_RDWR, S_IRUSR | S_IWUSR)
            guard fd >= 0 else {
                throw CloudTuneError.storageError("无法创建流式区间缓存会话文件")
            }
            self.payloadFD = fd
            var st = stat()
            let diskSize: UInt64 = (Darwin.fstat(fd, &st) == 0 && st.st_size > 0) ? UInt64(st.st_size) : 0
            if diskSize == 0 {
                self.intervals = DisjointByteIntervals()
            } else {
                self.intervals.clamp(to: diskSize)
            }
            self.lastReservedQuotaBytes = self.intervals.totalCoveredBytes
        }

        if !Cloud189Protocol.isAudioFile(registration.fileName) || onEarlyMetadata == nil {
            self.earlyMetadataComplete = true
        }
        pthread_rwlock_init(&self.storageRWLock, nil)
    }

    deinit {
        closeFDs()
        pthread_rwlock_destroy(&storageRWLock)
    }

    private func withStorageReadLock<T>(_ body: () throws -> T) rethrows -> T {
        pthread_rwlock_rdlock(&storageRWLock)
        defer { pthread_rwlock_unlock(&storageRWLock) }
        return try body()
    }

    private func withStorageWriteLock<T>(_ body: () throws -> T) rethrows -> T {
        pthread_rwlock_wrlock(&storageRWLock)
        defer { pthread_rwlock_unlock(&storageRWLock) }
        return try body()
    }

    package var isSessionRevoked: Bool {
        lock.withLock { isRevoked }
    }

    package var currentStorageEpoch: UInt64 {
        lock.withLock { storageEpoch }
    }

    package var usesOversizedBlockPool: Bool {
        lock.withLock { isOversizedBlockPool }
    }

    package var isMemoryPassthroughActive: Bool {
        lock.withLock { memoryPassthroughMode }
    }

    package var memoryPassthroughCoveredBytes: UInt64 {
        lock.withLock { memoryIntervals.totalCoveredBytes }
    }

    package var hasActiveActivity: Bool {
        lock.withLock { !isRevoked && (activeReaderCount > 0 || isPrefetching) }
    }

    package var isPrefetchingActive: Bool {
        lock.withLock { !isRevoked && isPrefetching }
    }

    package var hasOpenFileHandles: Bool {
        let hasMainFD = lock.withLock { payloadFD >= 0 || promotedFD >= 0 }
        if hasMainFD { return true }
        return blockPoolFileLock.withLock { !oversizedBlockFDs.isEmpty }
    }

    package func isCompatible(withExpectedSize expectedSize: UInt64) -> Bool {
        lock.withLock {
            if isRevoked { return false }
            if (isPromoted || isPromoting), expectedSize > 0, let known = totalSize, known > 0, known != expectedSize {
                return false
            }
            return true
        }
    }

    private static func removeOversizedBlockFiles(in dirURL: URL) {
        guard let children = try? FileManager.default.contentsOfDirectory(at: dirURL, includingPropertiesForKeys: nil) else {
            return
        }
        for url in children {
            let name = url.lastPathComponent
            if (name.hasPrefix("block-") && name.hasSuffix(".bin")) || name.hasSuffix(".tmp") {
                try? FileManager.default.removeItem(at: url)
            }
        }
    }

    package var hasValidBackingOnDisk: Bool {
        let (revoked, promoted, promoting, promotedPath, oversized) = lock.withLock {
            (isRevoked, isPromoted, isPromoting, promotedURL, isOversizedBlockPool)
        }
        if revoked { return false }
        let fm = FileManager.default
        if promoted {
            let url = promotedPath ?? cacheDestinationURL
            return fm.fileExists(atPath: url.path)
        }
        if promoting {
            return true
        }
        if oversized {
            return fm.fileExists(atPath: sessionDirURL.path)
        }
        return fm.fileExists(atPath: payloadURL.path)
    }

    private static func shouldUseOversizedBlockPool(
        fileName: String,
        totalSize: UInt64?,
        cacheLimitBytes: UInt64
    ) -> Bool {
        guard Cloud189Protocol.isVideoFile(fileName),
              cacheLimitBytes > 0,
              let totalSize,
              totalSize > (cacheLimitBytes / 2) else {
            return false
        }
        return true
    }

    private static func isSeekTableTailContainer(_ fileName: String) -> Bool {
        let ext = (fileName as NSString).pathExtension.lowercased()
        return ["mp4", "m4a", "m4v", "mov", "alac", "mkv", "webm"].contains(ext)
    }

    private func closeAllOversizedBlockFDsLocked() {
        for (_, fd) in oversizedBlockFDs {
            if fd >= 0 { _ = Darwin.close(fd) }
        }
        oversizedBlockFDs.removeAll()
    }

    private func closeOversizedBlockFDLocked(index: UInt64) {
        if let fd = oversizedBlockFDs.removeValue(forKey: index), fd >= 0 {
            _ = Darwin.close(fd)
        }
    }

    private func drainIdleWaitersLocked() -> [CheckedContinuation<Void, Never>] {
        let isIdle = isRevoked || isPromoted || (activeWindowWorkers.isEmpty && inFlightSlices.isEmpty && sequentialFallbackTask == nil)
        guard isIdle, !idleWaiters.isEmpty else { return [] }
        let list = Array(idleWaiters.values)
        idleWaiters.removeAll()
        return list
    }

    private func closeFDs() {
        withStorageWriteLock {
            blockPoolFileLock.withLock {
                closeAllOversizedBlockFDsLocked()
            }
            let (pfd, cfd) = lock.withLock { () -> (Int32, Int32) in
                let a = payloadFD
                let b = promotedFD
                payloadFD = -1
                promotedFD = -1
                return (a, b)
            }
            if pfd >= 0 { _ = Darwin.close(pfd) }
            if cfd >= 0 { _ = Darwin.close(cfd) }
        }
    }

    package func updateRegistration(_ registration: StreamSourceRegistration) {
        let clampedThreads = max(1, min(registration.cacheThreads, AccountSettings.maxCacheThreads))
        let fastHandled: Bool = lock.withLock {
            if isRevoked || isPromoted || isPromoting {
                self.remoteURL = registration.remoteURL
                self.cacheThreads = clampedThreads
                self.registeredExpectedSize = registration.expectedSize
                return true
            }
            let incomingExp = registration.expectedSize
            let wantOversized = Self.shouldUseOversizedBlockPool(
                fileName: fileName,
                totalSize: incomingExp > 0 ? incomingExp : nil,
                cacheLimitBytes: cacheLimitBytes
            )
            let sizeConflict = incomingExp > 0 && (
                (totalSize != nil && totalSize! > 0 && totalSize! != incomingExp) ||
                (registeredExpectedSize > 0 && registeredExpectedSize != incomingExp) ||
                (intervals.upperBoundExclusive > incomingExp) ||
                (totalSize == nil && wantOversized != isOversizedBlockPool)
            )
            if !sizeConflict {
                self.remoteURL = registration.remoteURL
                self.cacheThreads = clampedThreads
                self.registeredExpectedSize = incomingExp
                return true
            }
            return false
        }
        if fastHandled { return }

        var tasksToCancel: [Task<Void, Never>] = []
        var waitersToWake: [ReaderWaiter] = []
        var newCountsTowardQuota = true
        var resetTransitionSeq: UInt64 = 0
        var didReset = false

        withStorageWriteLock {
            var closeOldPayloadFD: Int32 = -1
            var reopenPayload = false
            var shouldTruncateExisting = false
            lock.withLock {
                self.remoteURL = registration.remoteURL
                self.cacheThreads = clampedThreads
                let incomingExp = registration.expectedSize
                let wantOversized = Self.shouldUseOversizedBlockPool(
                    fileName: fileName,
                    totalSize: incomingExp > 0 ? incomingExp : nil,
                    cacheLimitBytes: cacheLimitBytes
                )
                let sizeConflict = !isRevoked && !isPromoted && !isPromoting && incomingExp > 0 && (
                    (totalSize != nil && totalSize! > 0 && totalSize! != incomingExp) ||
                    (registeredExpectedSize > 0 && registeredExpectedSize != incomingExp) ||
                    (intervals.upperBoundExclusive > incomingExp) ||
                    (totalSize == nil && wantOversized != isOversizedBlockPool)
                )
                self.registeredExpectedSize = incomingExp
                guard sizeConflict else { return }

                didReset = true
                storageEpoch &+= 1
                resetTransitionSeq = Self.nextTransitionSeq()
                activityTransitionSeq = resetTransitionSeq
                totalSize = nil
                supportsRange = nil
                validator = nil
                intervals = DisjointByteIntervals()
                residentBlockAccessSeq.removeAll()
                eofReachedForUnknownTotal = false
                tailWarmupScheduled = false
                lastWindowPlan = nil
                lastReservedQuotaBytes = 0
                dirtySidecarBytes = 0
                mutationSeq &+= 1
                didAttemptInitialHeaderPass = false
                nextEarlyMetadataThreshold = Self.earlyMetadataInitialBytes
                lastEmittedMetadata = nil
                earlyMetadataComplete = !Cloud189Protocol.isAudioFile(fileName) || onEarlyMetadata == nil

                pendingWindowSlices.removeAll()
                tasksToCancel.append(contentsOf: inFlightSlices.values)
                inFlightSlices.removeAll()
                inFlightSliceTokens.removeAll()
                tasksToCancel.append(contentsOf: activeWindowWorkers.values)
                activeWindowWorkers.removeAll()
                if let seqTask = sequentialFallbackTask {
                    tasksToCancel.append(seqTask)
                    sequentialFallbackTask = nil
                    sequentialFallbackToken = 0
                }
                waitersToWake = Array(waiters.values)
                waiters.removeAll()

                if wantOversized && !isOversizedBlockPool {
                    isOversizedBlockPool = true
                    countsTowardQuota = false
                    closeOldPayloadFD = payloadFD
                    payloadFD = -1
                } else if !wantOversized && isOversizedBlockPool {
                    isOversizedBlockPool = false
                    countsTowardQuota = true
                    reopenPayload = true
                } else if !isOversizedBlockPool {
                    shouldTruncateExisting = true
                }
                newCountsTowardQuota = countsTowardQuota
            }
            guard didReset else { return }
            if closeOldPayloadFD >= 0 {
                _ = Darwin.close(closeOldPayloadFD)
                try? FileManager.default.removeItem(at: payloadURL)
            }
            blockPoolFileLock.withLock {
                closeAllOversizedBlockFDsLocked()
            }
            Self.removeOversizedBlockFiles(in: sessionDirURL)
            try? FileManager.default.removeItem(at: metadataURL)
            if reopenPayload {
                try? FileManager.default.createDirectory(at: sessionDirURL, withIntermediateDirectories: true)
                let newFD = Darwin.open(payloadURL.path, O_CREAT | O_RDWR | O_TRUNC, S_IRUSR | S_IWUSR)
                if newFD >= 0 {
                    let closeDup = lock.withLock { () -> Bool in
                        if !isRevoked && payloadFD < 0 && !isOversizedBlockPool {
                            payloadFD = newFD
                            return false
                        }
                        return true
                    }
                    if closeDup { _ = Darwin.close(newFD) }
                }
            } else if shouldTruncateExisting {
                let fd = lock.withLock { payloadFD }
                if fd >= 0 {
                    _ = Darwin.ftruncate(fd, 0)
                }
            }
        }

        for t in tasksToCancel {
            t.cancel()
        }
        for w in waitersToWake {
            w.continuation.resume(returning: ())
        }
        if didReset {
            let store = cacheStore
            let tid = trackId
            let limit = cacheLimitBytes
            let counts = newCountsTowardQuota
            let seq = resetTransitionSeq
            Task {
                await store.syncSessionQuotaReset(
                    trackId: tid,
                    countsTowardQuota: counts,
                    limitBytes: limit,
                    transitionSeq: seq
                )
            }
        }
    }

    package func promoteToActivePlayback() {
        guard let seq = lock.withLock({ isRevoked ? nil : Self.nextTransitionSeq() }) else { return }
        promoteToActivePlayback(transitionSeq: seq)
    }

    private func promoteToActivePlayback(transitionSeq: UInt64) {
        let key = "session:\(accountHash):\(trackId)"
        let tailKey = "\(key):tail"
        let sem = semaphore
        Task {
            await sem.promoteOwner(key, to: .activeStreamWindow, transitionSeq: transitionSeq)
            await sem.promoteOwner(tailKey, to: .urgentPlayback, transitionSeq: transitionSeq)
        }
    }

    private func purgeOversizedPoolIfIdleOrRevoked() -> [Task<Void, Never>] {
        var cancelled: [Task<Void, Never>] = []
        var idleToWake: [CheckedContinuation<Void, Never>] = []
        withStorageWriteLock {
            let shouldPurge: Bool = lock.withLock {
                guard isOversizedBlockPool, (isRevoked || (activeReaderCount == 0 && !isPrefetching)) else {
                    return false
                }
                storageEpoch &+= 1
                intervals = DisjointByteIntervals()
                residentBlockAccessSeq.removeAll()
                pendingWindowSlices.removeAll()
                lastWindowPlan = nil
                cancelled.append(contentsOf: inFlightSlices.values)
                inFlightSlices.removeAll()
                inFlightSliceTokens.removeAll()
                cancelled.append(contentsOf: activeWindowWorkers.values)
                activeWindowWorkers.removeAll()
                if let seq = sequentialFallbackTask {
                    cancelled.append(seq)
                    sequentialFallbackTask = nil
                    sequentialFallbackToken = 0
                }
                if let grace = oversizedIdlePurgeTask {
                    cancelled.append(grace)
                    oversizedIdlePurgeTask = nil
                }
                mutationSeq &+= 1
                idleToWake = drainIdleWaitersLocked()
                return true
            }
            if shouldPurge {
                blockPoolFileLock.withLock {
                    closeAllOversizedBlockFDsLocked()
                }
                Self.removeOversizedBlockFiles(in: sessionDirURL)
                try? FileManager.default.removeItem(at: metadataURL)
            }
        }
        for c in idleToWake { c.resume() }
        return cancelled
    }

    @discardableResult
    package func revokeAndCancelAll() -> Task<Void, Never> {
        var waitersToFail: [ReaderWaiter] = []
        var idleToWake: [CheckedContinuation<Void, Never>] = []
        var refreshWaitersToFail: [CheckedContinuation<URL, Error>] = []
        var tasksToCancel: [Task<Void, Never>] = []
        var earlyTask: Task<Void, Never>?
        var clearStatusSeq: UInt64?
        var wasOversized = false
        var revokeSeq: UInt64 = 0

        let existingRevokeTask: Task<Void, Never>? = lock.withLock {
            if isRevoked {
                return revokeLedgerTask ?? Task {}
            }
            isRevoked = true
            isPrefetching = false
            activeReaderCount = 0
            revokeSeq = Self.nextTransitionSeq()
            activityTransitionSeq = revokeSeq
            wasOversized = isOversizedBlockPool
            waitersToFail = Array(waiters.values)
            waiters.removeAll()
            idleToWake = Array(idleWaiters.values)
            idleWaiters.removeAll()
            tasksToCancel.append(contentsOf: inFlightSlices.values)
            inFlightSlices.removeAll()
            inFlightSliceTokens.removeAll()
            tasksToCancel.append(contentsOf: activeWindowWorkers.values)
            activeWindowWorkers.removeAll()
            pendingWindowSlices.removeAll()
            lastWindowPlan = nil
            if let seq = sequentialFallbackTask {
                tasksToCancel.append(seq)
                sequentialFallbackTask = nil
                sequentialFallbackToken = 0
            }
            if let grace = oversizedIdlePurgeTask {
                tasksToCancel.append(grace)
                oversizedIdlePurgeTask = nil
            }
            for refresh in inFlightRefreshEntries.values {
                refreshWaitersToFail.append(contentsOf: refresh.waiters.values)
                refresh.waiters.removeAll()
                if let t = refresh.task {
                    tasksToCancel.append(t)
                }
            }
            inFlightRefreshEntries.removeAll()
            earlyTask = earlyMetadataTask
            earlyMetadataTask = nil
            if didPublishRunningStatus {
                didPublishRunningStatus = false
                statusSeq &+= 1
                clearStatusSeq = statusSeq
            }
            return nil
        }
        if let existingRevokeTask {
            return existingRevokeTask
        }

        for w in waitersToFail {
            w.continuation.resume(throwing: CancellationError())
        }
        for c in idleToWake {
            c.resume()
        }
        for rw in refreshWaitersToFail {
            rw.resume(throwing: CancellationError())
        }
        for t in tasksToCancel {
            t.cancel()
        }
        earlyTask?.cancel()
        let hasPayloadOnDisk = !wasOversized && FileManager.default.fileExists(atPath: payloadURL.path)
        if wasOversized {
            for t in purgeOversizedPoolIfIdleOrRevoked() {
                t.cancel()
            }
        } else if hasPayloadOnDisk {
            persistMetadataIfNeeded(force: true, allowWhenRevoked: true)
        }
        closeFDs()

        let allocated: UInt64 = lock.withLock {
            (isPromoted || !hasPayloadOnDisk) ? UInt64(0) : intervals.totalCoveredBytes
        }
        let seq = revokeSeq
        let store = cacheStore
        let tid = trackId
        let acct = accountHash
        let sem = semaphore
        let ownerKey = "session:\(acct):\(tid)"
        let tailKey = "\(ownerKey):tail"
        let statusCB = onStatusUpdate
        let ledgerTask = Task {
            if allocated > 0 {
                await store.markSessionInactive(trackId: tid, allocatedBytes: allocated, transitionSeq: seq)
            } else {
                await store.markSessionInactive(trackId: tid, transitionSeq: seq)
            }
            await sem.clearPromotedOwner(ownerKey, transitionSeq: seq)
            await sem.clearPromotedOwner(tailKey, transitionSeq: seq)
            if clearStatusSeq != nil, let statusCB {
                await statusCB("stream:\(tid)", acct, nil)
            }
        }
        lock.withLock {
            revokeLedgerTask = ledgerTask
        }
        return ledgerTask
    }

    package func attachReader(initialOffset: UInt64) {
        var promoteSeq: UInt64?
        var cancelledGraceTask: Task<Void, Never>?
        let reactivate: (seq: UInt64, counts: Bool, oversized: Bool)? = lock.withLock {
            let wasIdle = (activeReaderCount == 0 && !isPrefetching && !isRevoked && !isPromoted)
            let shouldPromoteOwner = !isRevoked && activeReaderCount == 0
            activeReaderCount += 1
            playheadOffset = initialOffset
            scopedWorkerError = nil
            if let grace = oversizedIdlePurgeTask {
                cancelledGraceTask = grace
                oversizedIdlePurgeTask = nil
            }
            if wasIdle {
                let seq = Self.nextTransitionSeq()
                activityTransitionSeq = seq
                if shouldPromoteOwner {
                    promoteSeq = seq
                }
                return (seq, countsTowardQuota, isOversizedBlockPool)
            } else if shouldPromoteOwner {
                promoteSeq = Self.nextTransitionSeq()
            }
            return nil
        }
        cancelledGraceTask?.cancel()
        if let promoteSeq {
            promoteToActivePlayback(transitionSeq: promoteSeq)
        }
        if let reactivate {
            if reactivate.oversized {
                try? FileManager.default.createDirectory(at: sessionDirURL, withIntermediateDirectories: true)
            }
            let store = cacheStore
            let tid = trackId
            Task { [weak self] in
                guard let self,
                      self.lock.withLock({ !self.isRevoked && self.activityTransitionSeq == reactivate.seq }) else {
                    return
                }
                _ = await store.markSessionActive(
                    trackId: tid,
                    countsTowardQuota: reactivate.counts,
                    transitionSeq: reactivate.seq
                )
            }
        }
    }

    package func detachReader() {
        var idleWindowTasks: [Task<Void, Never>] = []
        var seqTaskToCancel: Task<Void, Never>?
        var clearStatusSeq: UInt64?
        var idleInfo: (allocated: UInt64?, seq: UInt64, oversized: Bool, grace: Duration)?
        var wasRevoked = false
        var idleToWake: [CheckedContinuation<Void, Never>] = []

        lock.withLock {
            activeReaderCount = max(0, activeReaderCount - 1)
            if isRevoked {
                wasRevoked = true
                return
            }
            if activeReaderCount == 0 && !isPrefetching {
                pendingWindowSlices.removeAll()
                lastWindowPlan = nil
                idleWindowTasks = Array(activeWindowWorkers.values)
                activeWindowWorkers.removeAll()
                if supportsRange == false || isOversizedBlockPool {
                    idleWindowTasks.append(contentsOf: inFlightSlices.values)
                    inFlightSlices.removeAll()
                    inFlightSliceTokens.removeAll()
                }
                if let seq = sequentialFallbackTask {
                    seqTaskToCancel = seq
                    sequentialFallbackTask = nil
                    sequentialFallbackToken = 0
                }
                if inFlightSlices.isEmpty && didPublishRunningStatus {
                    didPublishRunningStatus = false
                    statusSeq &+= 1
                    clearStatusSeq = statusSeq
                }
                idleToWake = drainIdleWaitersLocked()
                let seq = Self.nextTransitionSeq()
                activityTransitionSeq = seq
                let alloc: UInt64? = !isPromoted ? intervals.totalCoveredBytes : nil
                let grace = oversizedIdleGraceDuration
                idleInfo = (alloc, seq, isOversizedBlockPool, grace)
                if isOversizedBlockPool && grace > .zero {
                    oversizedIdlePurgeTask?.cancel()
                    let graceSeq = seq
                    oversizedIdlePurgeTask = Task<Void, Never> { [weak self] in
                        try? await Task.sleep(for: grace)
                        guard !Task.isCancelled, let self else { return }
                        let shouldFinish: (Bool, UInt64) = self.lock.withLock {
                            guard !self.isRevoked, self.activeReaderCount == 0, !self.isPrefetching,
                                  self.activityTransitionSeq == graceSeq else {
                                return (false, 0)
                            }
                            self.oversizedIdlePurgeTask = nil
                            let purgeSeq = Self.nextTransitionSeq()
                            self.activityTransitionSeq = purgeSeq
                            return (true, purgeSeq)
                        }
                        guard shouldFinish.0 else { return }
                        for t in self.purgeOversizedPoolIfIdleOrRevoked() {
                            t.cancel()
                        }
                        await self.cacheStore.markSessionInactive(
                            trackId: self.trackId,
                            allocatedBytes: 0,
                            transitionSeq: shouldFinish.1
                        )
                    }
                }
            }
        }
        for c in idleToWake { c.resume() }
        guard !wasRevoked else { return }
        for t in idleWindowTasks {
            t.cancel()
        }
        seqTaskToCancel?.cancel()
        if let idleInfo {
            let sem = semaphore
            let ownerKey = "session:\(accountHash):\(trackId)"
            let tailKey = "\(ownerKey):tail"
            let clearSeq = idleInfo.seq
            Task {
                await sem.clearPromotedOwner(ownerKey, transitionSeq: clearSeq)
                await sem.clearPromotedOwner(tailKey, transitionSeq: clearSeq)
            }
            if idleInfo.oversized {
                if idleInfo.grace <= .zero {
                    for t in purgeOversizedPoolIfIdleOrRevoked() {
                        t.cancel()
                    }
                    let store = cacheStore
                    let tid = trackId
                    Task { await store.markSessionInactive(trackId: tid, allocatedBytes: 0, transitionSeq: clearSeq) }
                }
                // During brief grace window, session stays active in ledger so blocks stay synced & protected
                // until either attachReader() reuses them or grace timer / revokeAndCancelAll() purges them.
            } else {
                persistMetadataIfNeeded(force: true)
                if let allocated = idleInfo.allocated {
                    let store = cacheStore
                    let tid = trackId
                    Task { await store.markSessionInactive(trackId: tid, allocatedBytes: allocated, transitionSeq: clearSeq) }
                }
            }
        } else {
            persistMetadataIfNeeded(force: true)
        }
        if let expectedStatusSeq = clearStatusSeq, let onStatusUpdate {
            let tid = trackId
            let acct = accountHash
            Task { [weak self] in
                guard let self, self.lock.withLock({ self.statusSeq == expectedStatusSeq }) else { return }
                await onStatusUpdate("stream:\(tid)", acct, nil)
            }
        }
    }

    package func deactivateIfIdle() async {
        var tasksToCancel: [Task<Void, Never>] = []
        var clearStatusSeq: UInt64?
        var idleInfo: (allocated: UInt64, seq: UInt64, oversized: Bool)?

        lock.withLock {
            guard !isRevoked, !isPromoted, activeReaderCount == 0, !isPrefetching else { return }
            pendingWindowSlices.removeAll()
            lastWindowPlan = nil
            tasksToCancel.append(contentsOf: activeWindowWorkers.values)
            activeWindowWorkers.removeAll()
            tasksToCancel.append(contentsOf: inFlightSlices.values)
            inFlightSlices.removeAll()
            inFlightSliceTokens.removeAll()
            if let seqTask = sequentialFallbackTask {
                tasksToCancel.append(seqTask)
                sequentialFallbackTask = nil
                sequentialFallbackToken = 0
            }
            if let grace = oversizedIdlePurgeTask {
                tasksToCancel.append(grace)
                oversizedIdlePurgeTask = nil
            }
            if didPublishRunningStatus {
                didPublishRunningStatus = false
                statusSeq &+= 1
                clearStatusSeq = statusSeq
            }
            let seq = Self.nextTransitionSeq()
            activityTransitionSeq = seq
            idleInfo = (intervals.totalCoveredBytes, seq, isOversizedBlockPool)
        }
        for t in tasksToCancel {
            t.cancel()
        }
        guard let idleInfo else { return }
        let ownerKey = "session:\(accountHash):\(trackId)"
        await semaphore.clearPromotedOwner(ownerKey, transitionSeq: idleInfo.seq)
        await semaphore.clearPromotedOwner("\(ownerKey):tail", transitionSeq: idleInfo.seq)
        if idleInfo.oversized {
            for t in purgeOversizedPoolIfIdleOrRevoked() {
                t.cancel()
            }
        } else {
            persistMetadataIfNeeded(force: true)
        }
        await cacheStore.markSessionInactive(
            trackId: trackId,
            allocatedBytes: idleInfo.allocated,
            transitionSeq: idleInfo.seq
        )
        if let expectedStatusSeq = clearStatusSeq, let onStatusUpdate {
            guard lock.withLock({ statusSeq == expectedStatusSeq }) else { return }
            await onStatusUpdate("stream:\(trackId)", accountHash, nil)
        }
    }

    package func runNextTrackPrefetch() async -> Bool {
        if Task.isCancelled {
            await deactivateIfIdle()
            return false
        }
        let startAction: (alreadyDone: Bool, alreadySatisfied: Bool, activate: (seq: UInt64, counts: Bool, oversized: Bool)?) = lock.withLock {
            if isRevoked { return (true, false, nil) }
            if isPromoted { return (true, true, nil) }
            if let total = totalSize, total > 0, intervals.isComplete(totalSize: total) {
                return (true, true, nil)
            }
            let wasIdle = (activeReaderCount == 0 && !isPrefetching)
            isPrefetching = true
            if wasIdle {
                let seq = Self.nextTransitionSeq()
                activityTransitionSeq = seq
                return (false, false, (seq, countsTowardQuota, isOversizedBlockPool))
            }
            return (false, false, nil)
        }
        if startAction.alreadyDone {
            await deactivateIfIdle()
            return startAction.alreadySatisfied
        }
        if let act = startAction.activate {
            if act.oversized {
                try? FileManager.default.createDirectory(at: sessionDirURL, withIntermediateDirectories: true)
            }
            _ = await cacheStore.markSessionActive(
                trackId: trackId,
                countsTowardQuota: act.counts,
                transitionSeq: act.seq
            )
        }
        var probeSucceeded = false
        do {
            try await ensureMetadataProbed(priority: .nextTrackPrefetch)
            probeSucceeded = true
            scheduleSlidingWindowIfNeeded(around: 0)
            await waitUntilWorkersIdleOrCancelled()
        } catch {
            // Best-effort prefetch
        }

        var tasksToCancel: [Task<Void, Never>] = []
        var clearStatusSeq: UInt64?
        var idleInfo: (allocated: UInt64, seq: UInt64, oversized: Bool)?
        var wasRevoked = false
        lock.withLock {
            isPrefetching = false
            wasRevoked = isRevoked
            if activeReaderCount == 0 && !isRevoked {
                pendingWindowSlices.removeAll()
                lastWindowPlan = nil
                tasksToCancel.append(contentsOf: activeWindowWorkers.values)
                activeWindowWorkers.removeAll()
                tasksToCancel.append(contentsOf: inFlightSlices.values)
                inFlightSlices.removeAll()
                inFlightSliceTokens.removeAll()
                if let seqTask = sequentialFallbackTask {
                    tasksToCancel.append(seqTask)
                    sequentialFallbackTask = nil
                    sequentialFallbackToken = 0
                }
                if didPublishRunningStatus {
                    didPublishRunningStatus = false
                    statusSeq &+= 1
                    clearStatusSeq = statusSeq
                }
                if !isPromoted {
                    let seq = Self.nextTransitionSeq()
                    activityTransitionSeq = seq
                    idleInfo = (intervals.totalCoveredBytes, seq, isOversizedBlockPool)
                }
            }
        }
        for t in tasksToCancel {
            t.cancel()
        }
        if !wasRevoked {
            if let idleInfo {
                let sem = semaphore
                let ownerKey = "session:\(accountHash):\(trackId)"
                let tailKey = "\(ownerKey):tail"
                let clearSeq = idleInfo.seq
                Task {
                    await sem.clearPromotedOwner(ownerKey, transitionSeq: clearSeq)
                    await sem.clearPromotedOwner(tailKey, transitionSeq: clearSeq)
                }
                if idleInfo.oversized {
                    for t in purgeOversizedPoolIfIdleOrRevoked() {
                        t.cancel()
                    }
                } else {
                    persistMetadataIfNeeded(force: true)
                }
                await cacheStore.markSessionInactive(
                    trackId: trackId,
                    allocatedBytes: idleInfo.allocated,
                    transitionSeq: idleInfo.seq
                )
            } else {
                persistMetadataIfNeeded(force: true)
            }
        }
        if let expectedStatusSeq = clearStatusSeq, let onStatusUpdate {
            if lock.withLock({ statusSeq == expectedStatusSeq }) {
                await onStatusUpdate("stream:\(trackId)", accountHash, nil)
            }
        }
        return lock.withLock {
            !isRevoked && (
                isPromoted ||
                    (probeSucceeded && (intervals.totalCoveredBytes > 1 || (totalSize == 1 && intervals.totalCoveredBytes == 1)))
            )
        }
    }

    private func waitUntilWorkersIdleOrCancelled() async {
        while !Task.isCancelled {
            let waiterID = UUID()
            await withTaskCancellationHandler {
                await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                    let alreadyIdle = lock.withLock { () -> Bool in
                        if Task.isCancelled || isRevoked || isPromoted ||
                            (activeWindowWorkers.isEmpty && inFlightSlices.isEmpty && sequentialFallbackTask == nil) {
                            return true
                        }
                        idleWaiters[waiterID] = cont
                        return false
                    }
                    if alreadyIdle {
                        cont.resume()
                    }
                }
            } onCancel: { [weak self] in
                guard let self else { return }
                let removed = self.lock.withLock { self.idleWaiters.removeValue(forKey: waiterID) }
                removed?.resume()
            }
            let isStillBusy = lock.withLock {
                !Task.isCancelled && !isRevoked && !isPromoted &&
                    (!activeWindowWorkers.isEmpty || !inFlightSlices.isEmpty || sequentialFallbackTask != nil)
            }
            if !isStillBusy { break }
        }
    }

    private func rebuildOversizedBlockInventory() {
        var rebuilt = DisjointByteIntervals()
        residentBlockAccessSeq.removeAll()
        let prefix = "block-"
        let suffix = ".bin"
        if let children = try? FileManager.default.contentsOfDirectory(at: sessionDirURL, includingPropertiesForKeys: [.fileSizeKey]) {
            for url in children.sorted(by: { $0.lastPathComponent < $1.lastPathComponent }) {
                let name = url.lastPathComponent
                guard name.hasPrefix(prefix), name.hasSuffix(suffix) else { continue }
                let numPart = name.dropFirst(prefix.count).dropLast(suffix.count)
                guard let blockIdx = UInt64(numPart),
                      let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
                      let sz = (attrs[.size] as? NSNumber)?.uint64Value,
                      sz > 0 else {
                    try? FileManager.default.removeItem(at: url)
                    continue
                }
                let blockStart = blockIdx * Self.oversizedBlockBytes
                let clampedLen = min(sz, Self.oversizedBlockBytes)
                blockAccessClock &+= 1
                residentBlockAccessSeq[blockIdx] = blockAccessClock
                for span in intervals.intervals {
                    let s = max(span.start, blockStart)
                    let e = min(span.endExclusive, blockStart + clampedLen)
                    if e > s {
                        rebuilt.insert(start: s, endExclusive: e)
                    }
                }
            }
        }
        intervals = rebuilt
    }

    private func blockFileURL(index: UInt64) -> URL {
        sessionDirURL.appendingPathComponent(String(format: "block-%06llu.bin", index), isDirectory: false)
    }

    private static func isDiskFullError(_ error: Error) -> Bool {
        let ns = error as NSError
        if ns.domain == NSPOSIXErrorDomain && (ns.code == Int(ENOSPC) || ns.code == Int(EDQUOT)) {
            return true
        }
        if ns.domain == NSCocoaErrorDomain && ns.code == NSFileWriteOutOfSpaceError {
            return true
        }
        if case let .storageError(msg) = error as? CloudTuneError {
            let lower = msg.lowercased()
            if lower.contains("errno=\(ENOSPC)") || lower.contains("errno=\(EDQUOT)")
                || lower.contains("enospc") || lower.contains("no space left") {
                return true
            }
        }
        return false
    }

    private func availableBytesLocked(from offset: UInt64) -> UInt64 {
        if isPromoted, let t = totalSize, offset < t {
            return t - offset
        }
        let diskAvail = intervals.contiguousAvailable(from: offset)
        if !memoryPassthroughMode {
            return diskAvail
        }
        let memAvail = memoryIntervals.contiguousAvailable(from: offset)
        return max(diskAvail, memAvail)
    }

    private func matchingScopedErrorLocked(forOffset offset: UInt64) -> Error? {
        guard let err = scopedWorkerError, err.epoch == storageEpoch else { return nil }
        if sequentialFallbackTask != nil { return nil }
        if inFlightSlices.keys.contains(where: { $0.start <= offset && $0.endExclusive > offset }) {
            return nil
        }
        if let range = err.range {
            guard offset >= range.start && offset < range.endExclusive else {
                return nil
            }
            return err.error
        }
        if !inFlightSlices.isEmpty || !activeWindowWorkers.isEmpty {
            return nil
        }
        return err.error
    }

    private static func removeSpanInterval(_ intervals: inout DisjointByteIntervals, start vStart: UInt64, endExclusive vEnd: UInt64) {
        var kept = DisjointByteIntervals()
        for span in intervals.intervals {
            if span.endExclusive <= vStart || span.start >= vEnd {
                kept.insert(start: span.start, endExclusive: span.endExclusive)
            } else {
                if span.start < vStart {
                    kept.insert(start: span.start, endExclusive: vStart)
                }
                if span.endExclusive > vEnd {
                    kept.insert(start: vEnd, endExclusive: span.endExclusive)
                }
            }
        }
        intervals = kept
    }

    private func writeBytesToMemoryPassthroughLocked(_ data: Data, at offset: UInt64) {
        memoryPassthroughMode = true
        var rem = data[...]
        var cursor = offset
        while !rem.isEmpty {
            let chunkIdx = cursor / Self.memoryChunkBytes
            let offInChunk = Int(cursor % Self.memoryChunkBytes)
            let take = min(rem.count, Int(Self.memoryChunkBytes) - offInChunk)
            var block = memoryChunks[chunkIdx] ?? Data(repeating: 0, count: Int(Self.memoryChunkBytes))
            if block.count < offInChunk + take {
                block.append(Data(repeating: 0, count: (offInChunk + take) - block.count))
            }
            block.replaceSubrange(offInChunk..<(offInChunk + take), with: rem.prefix(take))
            memoryChunks[chunkIdx] = block
            memoryChunkClock &+= 1
            memoryChunkAccessSeq[chunkIdx] = memoryChunkClock
            memoryIntervals.insert(start: cursor, length: UInt64(take))

            if memoryChunks.count > Self.maxMemoryChunks {
                let currentChunk = playheadOffset / Self.memoryChunkBytes
                let candidates = memoryChunkAccessSeq
                    .filter { $0.key != chunkIdx && $0.key != currentChunk && $0.key != (currentChunk + 1) }
                    .sorted { a, b in
                        let aBehind = a.key < currentChunk
                        let bBehind = b.key < currentChunk
                        if aBehind != bBehind { return aBehind }
                        return a.value < b.value
                    }
                for (victim, _) in candidates {
                    if memoryChunks.count <= Self.maxMemoryChunks { break }
                    memoryChunks.removeValue(forKey: victim)
                    memoryChunkAccessSeq.removeValue(forKey: victim)
                    let vStart = victim * Self.memoryChunkBytes
                    Self.removeSpanInterval(&memoryIntervals, start: vStart, endExclusive: vStart + Self.memoryChunkBytes)
                }
            }
            cursor += UInt64(take)
            rem = rem.dropFirst(take)
        }
    }

    private func readBytesFromMemoryPassthroughLocked(at offset: UInt64, maxLength: Int) -> Data? {
        let avail = memoryIntervals.contiguousAvailable(from: offset)
        guard avail > 0 else { return nil }
        let want = min(maxLength, Int(min(avail, UInt64(Int.max))))
        var out = Data()
        out.reserveCapacity(want)
        var cursor = offset
        var remaining = want
        while remaining > 0 {
            let chunkIdx = cursor / Self.memoryChunkBytes
            let offInChunk = Int(cursor % Self.memoryChunkBytes)
            let take = min(remaining, Int(Self.memoryChunkBytes) - offInChunk)
            guard let block = memoryChunks[chunkIdx], block.count >= offInChunk + take else {
                break
            }
            memoryChunkClock &+= 1
            memoryChunkAccessSeq[chunkIdx] = memoryChunkClock
            out.append(block.subdata(in: offInChunk..<(offInChunk + take)))
            cursor += UInt64(take)
            remaining -= take
        }
        return out.isEmpty ? nil : out
    }

    private func writeBytesToStorage(_ data: Data, at offset: UInt64, expectedEpoch: UInt64? = nil) throws {
        guard !data.isEmpty else { return }

        var waitersToWake: [ReaderWaiter] = []
        var shouldFlushMeta = false
        var reserveRequest: (UInt64, Bool)?
        var shouldPromote = false
        var promoteSize: UInt64 = 0
        var promoteEpoch: UInt64 = 0
        var triggerEarlyMeta = false

        try withStorageReadLock {
            let precheck: (aborted: Bool, useBlockPool: Bool, fd: Int32, alreadyMemOnly: Bool, forceFull: Bool) = try lock.withLock {
                if isRevoked || isPromoted || isPromoting || (isOversizedBlockPool && activeReaderCount == 0 && !isPrefetching) {
                    return (true, false, -1, false, false)
                }
                if let expectedEpoch, storageEpoch != expectedEpoch {
                    throw StaleStorageEpochError()
                }
                return (false, isOversizedBlockPool, payloadFD, memoryPassthroughMode, simulateDiskFullOnWriteForTest)
            }
            if precheck.aborted { return }

            if precheck.alreadyMemOnly || precheck.forceFull {
                try lock.withLock {
                    if isRevoked || isPromoted || isPromoting { return }
                    if let expectedEpoch, storageEpoch != expectedEpoch {
                        throw StaleStorageEpochError()
                    }
                    writeBytesToMemoryPassthroughLocked(data, at: offset)
                    for (id, waiter) in waiters {
                        if availableBytesLocked(from: waiter.offset) > 0 {
                            waiters.removeValue(forKey: id)
                            waitersToWake.append(waiter)
                        }
                    }
                }
                return
            }

            if precheck.useBlockPool {
                do {
                    try writeBytesToOversizedPoolLockedStorage(
                        data,
                        at: offset,
                        expectedEpoch: expectedEpoch,
                        waitersToWake: &waitersToWake
                    )
                } catch where Self.isDiskFullError(error) {
                    CoreDiagLog.ioWarning("MediaCacheSession.oversizedENOSPCFallback", error: error)
                    try lock.withLock {
                        if isRevoked || isPromoted || isPromoting { return }
                        if let expectedEpoch, storageEpoch != expectedEpoch {
                            throw StaleStorageEpochError()
                        }
                        writeBytesToMemoryPassthroughLocked(data, at: offset)
                        for (id, waiter) in waiters {
                            if availableBytesLocked(from: waiter.offset) > 0 {
                                waiters.removeValue(forKey: id)
                                waitersToWake.append(waiter)
                            }
                        }
                    }
                }
            } else {
                let fd = precheck.fd
                guard fd >= 0 else {
                    throw CloudTuneError.storageError("流缓存文件已关闭")
                }
                do {
                    _ = try POSIXFileIO.pwriteAll(fd: fd, data: data, offset: offset, errorPrefix: "写入流缓存失败")
                } catch where Self.isDiskFullError(error) {
                    CoreDiagLog.ioWarning("MediaCacheSession.diskFullFallbackToMemory", error: error)
                    try lock.withLock {
                        if isRevoked || isPromoted || isPromoting { return }
                        if let expectedEpoch, storageEpoch != expectedEpoch {
                            throw StaleStorageEpochError()
                        }
                        writeBytesToMemoryPassthroughLocked(data, at: offset)
                        for (id, waiter) in waiters {
                            if availableBytesLocked(from: waiter.offset) > 0 {
                                waiters.removeValue(forKey: id)
                                waitersToWake.append(waiter)
                            }
                        }
                    }
                    return
                }

                let now = ContinuousClock.now
                try lock.withLock {
                    if isRevoked || isPromoted || isPromoting || (isOversizedBlockPool && activeReaderCount == 0 && !isPrefetching) { return }
                    if let expectedEpoch, storageEpoch != expectedEpoch {
                        throw StaleStorageEpochError()
                    }
                    let wasEmpty = intervals.isEmpty
                    intervals.insert(start: offset, length: UInt64(data.count))
                    mutationSeq &+= 1
                    dirtySidecarBytes += UInt64(data.count)
                    if wasEmpty || (dirtySidecarBytes >= Self.sidecarPersistMinBytes && lastSidecarPersistInstant.duration(to: now) >= Self.sidecarPersistMinInterval) {
                        dirtySidecarBytes = 0
                        lastSidecarPersistInstant = now
                        shouldFlushMeta = true
                    }
                    let covered = intervals.totalCoveredBytes
                    if countsTowardQuota && (covered >= lastReservedQuotaBytes + 524_288 || (totalSize != nil && covered == totalSize)) {
                        lastReservedQuotaBytes = covered
                        reserveRequest = (covered, countsTowardQuota)
                    }
                    if !isOversizedBlockPool, !memoryPassthroughMode, !isPromoted, !isPromoting, let total = totalSize, total > 0, intervals.isComplete(totalSize: total) {
                        shouldPromote = true
                        promoteSize = total
                        promoteEpoch = storageEpoch
                    }
                    if !earlyMetadataComplete {
                        let prefixAvail = intervals.contiguousAvailable(from: 0)
                        let targetCap = min(totalSize ?? Self.earlyMetadataMaxBytes, Self.earlyMetadataMaxBytes)
                        if prefixAvail >= nextEarlyMetadataThreshold || (prefixAvail >= targetCap && prefixAvail > 0) {
                            triggerEarlyMeta = true
                        }
                    }
                    for (id, waiter) in waiters {
                        if availableBytesLocked(from: waiter.offset) > 0 {
                            waiters.removeValue(forKey: id)
                            waitersToWake.append(waiter)
                        }
                    }
                }
            }
        }

        for w in waitersToWake {
            w.continuation.resume(returning: ())
        }
        if shouldFlushMeta {
            persistMetadataIfNeeded(force: false)
        }
        if let (covered, counts) = reserveRequest {
            let store = cacheStore
            let tid = trackId
            let limit = cacheLimitBytes
            Task { _ = await store.reserveSessionBytes(trackId: tid, allocatedBytes: covered, limitBytes: limit, countsTowardQuota: counts) }
        }
        if triggerEarlyMeta {
            scheduleEarlyMetadataEvaluation()
        }
        if shouldPromote {
            let epochForPromote = promoteEpoch
            Task { await self.promoteCompletedPayloadIfReady(expectedSize: promoteSize, expectedEpoch: epochForPromote) }
        }
    }

    private static func removeBlockInterval(_ intervals: inout DisjointByteIntervals, blockIndex: UInt64) {
        let vStart = blockIndex * oversizedBlockBytes
        let vEnd = vStart + oversizedBlockBytes
        var kept = DisjointByteIntervals()
        for span in intervals.intervals {
            if span.endExclusive <= vStart || span.start >= vEnd {
                kept.insert(start: span.start, endExclusive: span.endExclusive)
            } else {
                if span.start < vStart {
                    kept.insert(start: span.start, endExclusive: vStart)
                }
                if span.endExclusive > vEnd {
                    kept.insert(start: vEnd, endExclusive: span.endExclusive)
                }
            }
        }
        intervals = kept
    }

    private func openOrGetOversizedBlockFDLocked(index: UInt64, createIfMissing: Bool) -> Int32 {
        if let existing = oversizedBlockFDs[index], existing >= 0 {
            return existing
        }
        let url = blockFileURL(index: index)
        let flags: Int32 = createIfMissing ? (O_CREAT | O_RDWR) : O_RDWR
        let fd = createIfMissing
            ? Darwin.open(url.path, flags, S_IRUSR | S_IWUSR)
            : Darwin.open(url.path, flags)
        if fd >= 0 {
            if oversizedBlockFDs.count >= Self.oversizedMaxResidentBlocks {
                // Evict least-recently-used open FD outside active block
                let victimKey: UInt64? = lock.withLock {
                    oversizedBlockFDs.keys
                        .filter { $0 != index }
                        .min { (residentBlockAccessSeq[$0] ?? 0) < (residentBlockAccessSeq[$1] ?? 0) }
                }
                if let victimKey {
                    closeOversizedBlockFDLocked(index: victimKey)
                }
            }
            oversizedBlockFDs[index] = fd
        }
        return fd
    }

    private func writeBytesToOversizedPoolLockedStorage(
        _ data: Data,
        at offset: UInt64,
        expectedEpoch: UInt64?,
        waitersToWake: inout [ReaderWaiter]
    ) throws {
        try blockPoolFileLock.withLock {
            if !FileManager.default.fileExists(atPath: sessionDirURL.path) {
                try FileManager.default.createDirectory(at: sessionDirURL, withIntermediateDirectories: true)
            }
            var remaining = data[...]
            var cursor = offset
            while !remaining.isEmpty {
                let blockIdx = cursor / Self.oversizedBlockBytes
                let offsetInBlock = cursor % Self.oversizedBlockBytes
                let take = min(remaining.count, Int(Self.oversizedBlockBytes - offsetInBlock))
                let slice = Data(remaining.prefix(take))
                let url = blockFileURL(index: blockIdx)
                let fd = openOrGetOversizedBlockFDLocked(index: blockIdx, createIfMissing: true)
                guard fd >= 0 else {
                    throw CloudTuneError.storageError("无法创建大视频滑动分块文件")
                }
                do {
                    _ = try POSIXFileIO.pwriteAll(fd: fd, data: slice, offset: offsetInBlock, errorPrefix: "写入大视频分块失败")
                } catch {
                    closeOversizedBlockFDLocked(index: blockIdx)
                    throw error
                }
                var evictedBlocks: [UInt64] = []
                var abortedInactive = false
                var cleanupUntrackedWrite = false
                try lock.withLock {
                    if let expectedEpoch, storageEpoch != expectedEpoch {
                        throw StaleStorageEpochError()
                    }
                    if isRevoked || isPromoted || isPromoting || (isOversizedBlockPool && activeReaderCount == 0 && !isPrefetching) {
                        abortedInactive = true
                        cleanupUntrackedWrite = (residentBlockAccessSeq[blockIdx] == nil)
                        return
                    }
                    blockAccessClock &+= 1
                    residentBlockAccessSeq[blockIdx] = blockAccessClock
                    intervals.insert(start: cursor, length: UInt64(take))
                    mutationSeq &+= 1
                    if residentBlockAccessSeq.count > Self.oversizedMaxResidentBlocks {
                        let tailBlock = totalSize.map { $0 > 0 ? (($0 - 1) / Self.oversizedBlockBytes) : 0 } ?? 0
                        let currentBlock = playheadOffset / Self.oversizedBlockBytes
                        let windowUpperExclusive = currentBlock + Self.oversizedVideoWindowBlocks
                        let candidates = residentBlockAccessSeq
                            .filter { idx, _ in idx != 0 && idx != tailBlock && idx != blockIdx && idx != currentBlock && idx != (currentBlock + 1) }
                            .sorted { a, b in
                                let aBehind = a.key < currentBlock
                                let bBehind = b.key < currentBlock
                                if aBehind != bBehind { return aBehind }
                                let aOutsideWindow = a.key >= windowUpperExclusive
                                let bOutsideWindow = b.key >= windowUpperExclusive
                                if aOutsideWindow != bOutsideWindow { return aOutsideWindow }
                                return a.value < b.value
                            }
                        for (victimIdx, _) in candidates {
                            if residentBlockAccessSeq.count <= Self.oversizedMaxResidentBlocks { break }
                            residentBlockAccessSeq.removeValue(forKey: victimIdx)
                            evictedBlocks.append(victimIdx)
                        }
                    }
                    for victim in evictedBlocks {
                        Self.removeBlockInterval(&intervals, blockIndex: victim)
                    }
                }
                if abortedInactive {
                    if cleanupUntrackedWrite {
                        closeOversizedBlockFDLocked(index: blockIdx)
                        try? FileManager.default.removeItem(at: url)
                    }
                    return
                }
                for victim in evictedBlocks {
                    closeOversizedBlockFDLocked(index: victim)
                    try? FileManager.default.removeItem(at: blockFileURL(index: victim))
                }
                cursor += UInt64(take)
                remaining = remaining.dropFirst(take)
            }
            lock.withLock {
                guard !isRevoked else { return }
                for (id, waiter) in waiters {
                    if intervals.contiguousAvailable(from: waiter.offset) > 0 {
                        waiters.removeValue(forKey: id)
                        waitersToWake.append(waiter)
                    }
                }
            }
        }
    }

    private func readBytesFromStorage(
        at offset: UInt64,
        maxLength: Int,
        expectedEpoch: UInt64? = nil
    ) throws -> Data? {
        guard maxLength > 0 else { return Data() }
        enum MemReadOutcome {
            case retry
            case chunk(Data)
            case useDisk
        }
        let memOutcome: MemReadOutcome = lock.withLock {
            if let expectedEpoch, storageEpoch != expectedEpoch {
                return .retry
            }
            guard memoryPassthroughMode else { return .useDisk }
            if let chunk = readBytesFromMemoryPassthroughLocked(at: offset, maxLength: maxLength) {
                return .chunk(chunk)
            }
            return .useDisk
        }
        switch memOutcome {
        case .retry:
            return nil
        case .chunk(let data):
            return data
        case .useDisk:
            break
        }
        return try withStorageReadLock {
            let (useBlockPool, epochMismatch) = lock.withLock {
                (isOversizedBlockPool, expectedEpoch != nil && storageEpoch != expectedEpoch)
            }
            if epochMismatch {
                return nil
            }
            if useBlockPool {
                return try blockPoolFileLock.withLock {
                    let blockIdx = offset / Self.oversizedBlockBytes
                    let offsetInBlock = offset % Self.oversizedBlockBytes
                    let maxInBlock = min(maxLength, Int(Self.oversizedBlockBytes - offsetInBlock))
                    let allowedToRead: Int = lock.withLock {
                        if let expectedEpoch, storageEpoch != expectedEpoch { return 0 }
                        let avail = intervals.contiguousAvailable(from: offset)
                        guard avail > 0, residentBlockAccessSeq[blockIdx] != nil else { return 0 }
                        blockAccessClock &+= 1
                        residentBlockAccessSeq[blockIdx] = blockAccessClock
                        return min(maxInBlock, Int(min(avail, UInt64(Int.max))))
                    }
                    guard allowedToRead > 0 else {
                        return nil
                    }
                    let fd = openOrGetOversizedBlockFDLocked(index: blockIdx, createIfMissing: false)
                    guard fd >= 0 else {
                        if errno == ENOENT {
                            lock.withLock {
                                residentBlockAccessSeq.removeValue(forKey: blockIdx)
                                Self.removeBlockInterval(&intervals, blockIndex: blockIdx)
                            }
                            return nil
                        }
                        throw CloudTuneError.storageError("大视频分块读取失败")
                    }
                    return try POSIXFileIO.preadBytes(fd: fd, offset: offsetInBlock, length: allowedToRead, errorPrefix: "读取大视频分块失败")
                }
            }

            let (retryNeeded, pfd, cfd, promotedPath) = lock.withLock { () -> (Bool, Int32, Int32, URL?) in
                if (expectedEpoch != nil && storageEpoch != expectedEpoch) ||
                   (!isPromoted && availableBytesLocked(from: offset) == 0) {
                    return (true, -1, -1, nil)
                }
                return (false, payloadFD, promotedFD, promotedURL)
            }
            if retryNeeded {
                return nil
            }
            var activeFD = cfd >= 0 ? cfd : pfd
            if activeFD < 0, let promotedPath {
                let reopened = Darwin.open(promotedPath.path, O_RDONLY)
                if reopened >= 0 {
                    lock.withLock {
                        if promotedFD < 0 && !isRevoked {
                            promotedFD = reopened
                            activeFD = reopened
                        } else {
                            activeFD = promotedFD
                        }
                    }
                    if activeFD != reopened {
                        _ = Darwin.close(reopened)
                    }
                }
            }
            guard activeFD >= 0 else {
                throw CloudTuneError.storageError("缓存会话文件句柄不可用")
            }
            return try POSIXFileIO.preadBytes(fd: activeFD, offset: offset, length: maxLength, errorPrefix: "读取缓存会话失败")
        }
    }

    private func persistMetadataIfNeeded(force: Bool, allowWhenRevoked: Bool = false) {
        sidecarLock.withLock {
            let snapshot: (UInt64, MediaCacheSessionMetadata)? = lock.withLock {
                if (isRevoked && !allowWhenRevoked) || isPromoted || isPromoting || isOversizedBlockPool { return nil }
                if !force && mutationSeq <= persistedSeq { return nil }
                if intervals.isEmpty && totalSize == nil { return nil }
                dirtySidecarBytes = 0
                lastSidecarPersistInstant = .now
                let meta = MediaCacheSessionMetadata(
                    trackId: trackId,
                    fileName: fileName,
                    totalSize: totalSize,
                    supportsRange: supportsRange,
                    validator: validator,
                    lastAccessedMs: Int64(Date().timeIntervalSince1970 * 1000),
                    countsTowardQuota: countsTowardQuota,
                    isOversizedBlockPool: false,
                    intervals: intervals
                )
                return (mutationSeq, meta)
            }
            guard let (seq, meta) = snapshot else { return }
            guard FileManager.default.fileExists(atPath: payloadURL.path) else {
                return
            }
            do {
                let encoded = try JSONEncoder().encode(meta)
                try encoded.write(to: metadataURL, options: .atomic)
                lock.withLock {
                    if seq > persistedSeq {
                        persistedSeq = seq
                    }
                }
            } catch {
                CoreDiagLog.ioWarning("MediaCacheSession.persistMetadata", error: error)
            }
        }
    }

    private func promoteCompletedPayloadIfReady(expectedSize: UInt64, expectedEpoch: UInt64) async {
        let stagedPromoteURL = sessionDirURL.appendingPathComponent(
            ".promote-\(expectedEpoch)-\(UUID().uuidString.lowercased()).tmp",
            isDirectory: false
        )
        let stagedReady: Bool = withStorageWriteLock {
            let fd: Int32 = lock.withLock {
                guard !isRevoked, !isPromoted, !isPromoting, !isOversizedBlockPool,
                      storageEpoch == expectedEpoch,
                      expectedSize > 0,
                      intervals.isComplete(totalSize: expectedSize),
                      payloadFD >= 0 else {
                    return -1
                }
                isPromoting = true
                return payloadFD
            }
            guard fd >= 0 else { return false }
            _ = Darwin.ftruncate(fd, off_t(expectedSize))
            _ = Darwin.fsync(fd)
            do {
                try FileManager.default.moveItem(at: payloadURL, to: stagedPromoteURL)
                return true
            } catch {
                lock.withLock { isPromoting = false }
                return false
            }
        }
        guard stagedReady else { return }

        do {
            _ = try await cacheStore.promoteSessionPayloadToCache(
                trackId: trackId,
                stagedPayloadURL: stagedPromoteURL,
                destinationURL: cacheDestinationURL,
                sizeBytes: expectedSize,
                limitBytes: cacheLimitBytes,
                shouldCommit: { [weak self] in
                    guard let self else { return false }
                    return self.lock.withLock {
                        !self.isRevoked && self.storageEpoch == expectedEpoch
                    }
                }
            )
            let readFD = Darwin.open(cacheDestinationURL.path, O_RDONLY)
            var waitersToWake: [ReaderWaiter] = []
            var idleToWake: [CheckedContinuation<Void, Never>] = []
            withStorageWriteLock {
                let (oldFD, closeExtra) = lock.withLock { () -> (Int32, Bool) in
                    isPromoting = false
                    isPromoted = true
                    if totalSize == nil {
                        totalSize = expectedSize
                    }
                    promotedURL = cacheDestinationURL
                    waitersToWake = Array(waiters.values)
                    waiters.removeAll()
                    idleToWake = drainIdleWaitersLocked()
                    var extra = false
                    if readFD >= 0 && !isRevoked {
                        promotedFD = readFD
                    } else if readFD >= 0 {
                        extra = true
                    }
                    let prev = payloadFD
                    payloadFD = -1
                    return (prev, extra)
                }
                if closeExtra {
                    _ = Darwin.close(readFD)
                }
                if oldFD >= 0 {
                    _ = Darwin.close(oldFD)
                }
            }
            for w in waitersToWake {
                w.continuation.resume(returning: ())
            }
            for c in idleToWake {
                c.resume()
            }
            if let onWriteThroughCompleted, !lock.withLock({ isRevoked }) {
                await onWriteThroughCompleted(accountHash, trackId, cacheDestinationURL)
            }
        } catch {
            CoreDiagLog.ioWarning("MediaCacheSession.promoteCompletedPayload", error: error)
            withStorageWriteLock {
                let shouldRestore: Bool = lock.withLock {
                    isPromoting = false
                    return !isRevoked && !isPromoted && storageEpoch == expectedEpoch
                }
                let fm = FileManager.default
                if shouldRestore,
                   fm.fileExists(atPath: stagedPromoteURL.path),
                   !fm.fileExists(atPath: payloadURL.path) {
                    try? fm.moveItem(at: stagedPromoteURL, to: payloadURL)
                } else {
                    try? fm.removeItem(at: stagedPromoteURL)
                }
            }
        }
    }

    private func scheduleEarlyMetadataEvaluation() {
        lock.withLock {
            guard !earlyMetadataComplete, !isRevoked else { return }
            pendingEarlyMetadataEval = true
            guard earlyMetadataTask == nil else { return }
            earlyMetadataTask = Task<Void, Never>.detached(priority: .utility) { [weak self] in
                await self?.runEarlyMetadataLoop()
            }
        }
    }

    private func runEarlyMetadataLoop() async {
        while true {
            let prefixToRead: Int? = lock.withLock {
                guard !isRevoked, !earlyMetadataComplete, pendingEarlyMetadataEval else {
                    earlyMetadataTask = nil
                    return nil
                }
                let avail = intervals.contiguousAvailable(from: 0)
                let cap = min(totalSize ?? Self.earlyMetadataMaxBytes, Self.earlyMetadataMaxBytes)
                let clamped = min(avail, Self.earlyMetadataMaxBytes)
                guard clamped >= nextEarlyMetadataThreshold || (clamped >= cap && clamped > 0) else {
                    pendingEarlyMetadataEval = false
                    earlyMetadataTask = nil
                    return nil
                }
                // Stage 1: parse only the initial 64 KiB header first for instant codec/title badge before decoding cover art
                if !didAttemptInitialHeaderPass && clamped > Self.earlyMetadataInitialBytes {
                    didAttemptInitialHeaderPass = true
                    pendingEarlyMetadataEval = true
                    return Int(Self.earlyMetadataInitialBytes)
                }
                didAttemptInitialHeaderPass = true
                pendingEarlyMetadataEval = false
                return Int(clamped)
            }
            guard let prefixToRead, prefixToRead > 0 else { return }
            guard let prefixData = try? readBytesFromStorage(at: 0, maxLength: prefixToRead),
                  !prefixData.isEmpty else {
                lock.withLock { earlyMetadataTask = nil }
                return
            }
            let parsed = AudioMetadataReader.parsePrefixData(prefixData, fileName: fileName)
            let hasArtwork = parsed.artworkData != nil
            let hasUseful = hasArtwork
                || parsed.qualityBadge != nil
                || parsed.title != nil
                || parsed.artist != nil
                || parsed.album != nil
                || parsed.embeddedLyrics != nil
            let richlyComplete = hasArtwork && parsed.title != nil && parsed.qualityBadge != nil

            let toEmit: ParsedAudioMetadata? = lock.withLock {
                guard !isRevoked else { return nil }
                let cap = min(totalSize ?? Self.earlyMetadataMaxBytes, Self.earlyMetadataMaxBytes)
                let hitCap = UInt64(prefixData.count) >= cap
                var emit: ParsedAudioMetadata?
                if let prev = lastEmittedMetadata {
                    let hasNew = (hasArtwork && prev.artworkData == nil)
                        || (parsed.title != nil && parsed.title != prev.title)
                        || (parsed.artist != nil && parsed.artist != prev.artist)
                        || (parsed.album != nil && parsed.album != prev.album)
                        || (parsed.embeddedLyrics != nil && parsed.embeddedLyrics != prev.embeddedLyrics)
                        || (parsed.qualityBadge != nil && parsed.qualityBadge != prev.qualityBadge)
                        || (parsed.durationSeconds != nil && prev.durationSeconds == nil)
                    if hasNew {
                        lastEmittedMetadata = parsed
                        emit = parsed
                    }
                } else if hasUseful {
                    lastEmittedMetadata = parsed
                    emit = parsed
                }
                if richlyComplete || hitCap {
                    earlyMetadataComplete = true
                } else if let estimatedEnd = AudioMetadataReader.estimateMetadataPrefixEnd(
                    from: prefixData,
                    maxCap: Int(Self.earlyMetadataMaxBytes)
                ) {
                    if estimatedEnd == 0 || UInt64(prefixData.count) >= UInt64(estimatedEnd) {
                        earlyMetadataComplete = true
                    } else {
                        nextEarlyMetadataThreshold = min(Self.earlyMetadataMaxBytes, max(UInt64(estimatedEnd), UInt64(prefixData.count) + Self.earlyMetadataStepBytes))
                    }
                } else {
                    nextEarlyMetadataThreshold = min(Self.earlyMetadataMaxBytes, UInt64(prefixData.count) + Self.earlyMetadataStepBytes)
                }
                return emit
            }
            if let toEmit, let onEarlyMetadata, !lock.withLock({ isRevoked }) {
                await onEarlyMetadata(accountHash, trackId, toEmit)
            }
        }
    }

    package func flushPendingEarlyMetadata(forceFinal: Bool) async {
        guard Cloud189Protocol.isAudioFile(fileName), onEarlyMetadata != nil else { return }
        if forceFinal {
            let shouldForce = lock.withLock { () -> Bool in
                guard !earlyMetadataComplete, !isRevoked, intervals.contiguousAvailable(from: 0) > 0 else { return false }
                nextEarlyMetadataThreshold = 1
                return true
            }
            if shouldForce {
                scheduleEarlyMetadataEvaluation()
            }
        }
        let runningTask = lock.withLock { earlyMetadataTask }
        if let runningTask {
            await runningTask.value
        }
    }

    package var knownTotalSize: UInt64? {
        lock.withLock { totalSize }
    }

    package var knownSupportsRange: Bool? {
        lock.withLock { supportsRange }
    }

    package var currentCoveredIntervals: DisjointByteIntervals {
        lock.withLock { intervals }
    }

    package var residentOversizedBlockCount: Int {
        lock.withLock { residentBlockAccessSeq.count }
    }

    package var parkedWaiterCount: Int {
        lock.withLock { waiters.count }
    }

    package var hasInFlightTransferWork: Bool {
        lock.withLock {
            !inFlightSlices.isEmpty || !activeWindowWorkers.isEmpty || sequentialFallbackTask != nil
        }
    }

    package func hasCachedSpan(start: UInt64, endExclusive: UInt64) -> Bool {
        lock.withLock {
            if isPromoted { return true }
            return intervals.contains(start: start, endExclusive: endExclusive)
        }
    }

    package func readCachedImmediate(at offset: UInt64, maxLength: Int) throws -> Data? {
        let (avail, epoch): (UInt64, UInt64) = lock.withLock {
            (availableBytesLocked(from: offset), storageEpoch)
        }
        guard avail > 0 else { return nil }
        let take = Int(min(UInt64(maxLength), avail))
        return try readBytesFromStorage(at: offset, maxLength: take, expectedEpoch: epoch)
    }

    @discardableResult
    package func applyUpstreamMetadata(
        totalSize newTotal: UInt64?,
        supportsRange newSupportsRange: Bool,
        validator incomingValidator: AssetVersionValidator?
    ) throws -> UInt64 {
        let incomingHasWeakEtag = AssetVersionValidator.isWeakEtag(incomingValidator?.etag)
        var fastWaitersToWake: [ReaderWaiter] = []
        let fastEpoch: UInt64? = lock.withLock {
            var needsReset = false
            // RFC 9110 §15.3.7.3: if a previous strong validator exists and incoming omits it or mismatches,
            // NEVER blind-splice — reset storage conservatively!
            if let existingVal = self.validator, !existingVal.matches(incomingValidator) {
                needsReset = true
            }
            if let existingTotal = self.totalSize, existingTotal > 0,
               let nt = newTotal, nt > 0,
               existingTotal != nt {
                needsReset = true
            }
            let resolvedTotal = (newTotal != nil && newTotal! > 0) ? newTotal : self.totalSize
            let wantOversized = Self.shouldUseOversizedBlockPool(
                fileName: fileName,
                totalSize: resolvedTotal,
                cacheLimitBytes: cacheLimitBytes
            )
            if !isPromoted && !isPromoting && (needsReset || (wantOversized && !isOversizedBlockPool)) {
                return nil
            }
            if !isPromoted && !isPromoting {
                if let nt = newTotal, nt > 0 {
                    self.totalSize = nt
                    for (id, waiter) in waiters where waiter.offset >= nt {
                        waiters.removeValue(forKey: id)
                        fastWaitersToWake.append(waiter)
                    }
                }
                if incomingHasWeakEtag {
                    // RFC 9110 §15.3.7.3: Weak ETags cannot be combined across partial 206 byte ranges.
                    // Disable multi-range splicing so subsequent reads stream continuously via sequential fallback
                    // instead of livelocking on repeated cross-slice epoch resets.
                    self.supportsRange = false
                    self.pendingWindowSlices.removeAll()
                } else if newSupportsRange {
                    self.supportsRange = true
                } else if self.supportsRange == nil {
                    self.supportsRange = false
                }
                if let inc = incomingValidator {
                    self.validator = inc
                }
            }
            return storageEpoch
        }
        if let fastEpoch {
            for w in fastWaitersToWake {
                w.continuation.resume(returning: ())
            }
            return fastEpoch
        }

        var didSyncQuota = false
        var syncedCountsTowardQuota = true
        var syncTransitionSeq: UInt64 = 0
        var waitersToWake: [ReaderWaiter] = []
        let updatedEpoch: UInt64 = withStorageWriteLock {
            var oldFDToClose: Int32 = -1
            var shouldTruncate = false
            var shouldDeleteBlocksAndMeta = false
            let epochOut: UInt64 = lock.withLock {
                guard !isPromoted && !isPromoting else {
                    return storageEpoch
                }
                var resetStorage = false
                if let existingVal = self.validator, !existingVal.matches(incomingValidator) {
                    resetStorage = true
                }
                if let existingTotal = self.totalSize, existingTotal > 0,
                   let nt = newTotal, nt > 0,
                   existingTotal != nt {
                    resetStorage = true
                }
                if let nt = newTotal, nt > 0 {
                    self.totalSize = nt
                }
                if incomingHasWeakEtag {
                    self.supportsRange = false
                    self.pendingWindowSlices.removeAll()
                } else if newSupportsRange {
                    self.supportsRange = true
                } else if self.supportsRange == nil {
                    self.supportsRange = false
                }
                if resetStorage {
                    self.validator = incomingValidator
                } else if let inc = incomingValidator {
                    self.validator = inc
                }
                let wantOversized = Self.shouldUseOversizedBlockPool(
                    fileName: fileName,
                    totalSize: self.totalSize,
                    cacheLimitBytes: cacheLimitBytes
                )
                var switchToOversized = false
                if wantOversized && !isOversizedBlockPool {
                    isOversizedBlockPool = true
                    countsTowardQuota = false
                    switchToOversized = true
                    oldFDToClose = payloadFD
                    payloadFD = -1
                }
                if resetStorage || switchToOversized {
                    storageEpoch &+= 1
                    intervals = DisjointByteIntervals()
                    memoryIntervals = DisjointByteIntervals()
                    memoryChunks.removeAll()
                    memoryChunkAccessSeq.removeAll()
                    scopedWorkerError = nil
                    residentBlockAccessSeq.removeAll()
                    eofReachedForUnknownTotal = false
                    tailWarmupScheduled = false
                    lastWindowPlan = nil
                    lastReservedQuotaBytes = 0
                    dirtySidecarBytes = 0
                    mutationSeq &+= 1
                    waitersToWake = Array(waiters.values)
                    waiters.removeAll()
                    if resetStorage {
                        didAttemptInitialHeaderPass = false
                        nextEarlyMetadataThreshold = Self.earlyMetadataInitialBytes
                        lastEmittedMetadata = nil
                        earlyMetadataComplete = !Cloud189Protocol.isAudioFile(fileName) || onEarlyMetadata == nil
                    }
                    shouldDeleteBlocksAndMeta = true
                    if !isOversizedBlockPool {
                        shouldTruncate = true
                    }
                    if switchToOversized || countsTowardQuota {
                        didSyncQuota = true
                        syncedCountsTowardQuota = countsTowardQuota
                        syncTransitionSeq = Self.nextTransitionSeq()
                        activityTransitionSeq = syncTransitionSeq
                    }
                } else if let nt = self.totalSize, nt > 0 {
                    for (id, waiter) in waiters where waiter.offset >= nt {
                        waiters.removeValue(forKey: id)
                        waitersToWake.append(waiter)
                    }
                }
                return storageEpoch
            }
            if oldFDToClose >= 0 {
                _ = Darwin.close(oldFDToClose)
                try? FileManager.default.removeItem(at: payloadURL)
            }
            if shouldDeleteBlocksAndMeta {
                blockPoolFileLock.withLock {
                    closeAllOversizedBlockFDsLocked()
                }
                Self.removeOversizedBlockFiles(in: sessionDirURL)
                try? FileManager.default.removeItem(at: metadataURL)
            }
            if shouldTruncate {
                let fd = lock.withLock { payloadFD }
                if fd >= 0 {
                    _ = Darwin.ftruncate(fd, 0)
                }
            }
            return epochOut
        }

        for w in waitersToWake {
            w.continuation.resume(returning: ())
        }
        if didSyncQuota {
            let store = cacheStore
            let tid = trackId
            let counts = syncedCountsTowardQuota
            let limit = cacheLimitBytes
            let seq = syncTransitionSeq
            Task {
                await store.syncSessionQuotaReset(
                    trackId: tid,
                    countsTowardQuota: counts,
                    limitBytes: limit,
                    transitionSeq: seq
                )
            }
        }
        return updatedEpoch
    }

    package func recordDirectStreamChunk(_ data: Data, at offset: UInt64, expectedEpoch: UInt64? = nil) throws {
        try writeBytesToStorage(data, at: offset, expectedEpoch: expectedEpoch)
        recordTransferredWindowBytes(UInt64(data.count), currentOffset: offset + UInt64(data.count))
    }

    private func recordTransferredWindowBytes(_ count: UInt64, currentOffset: UInt64) {
        guard count > 0, let onStatusUpdate else { return }
        let payloadAndSeq: (TransferStatus, UInt64)? = lock.withLock {
            guard !isRevoked else { return nil }
            windowBytesTransferred += count
            let now = ContinuousClock.now
            let elapsed = lastSpeedSampleInstant.duration(to: now)
            let secs = EMARateMeter.durationSeconds(elapsed)
            guard !didPublishRunningStatus || elapsed >= .milliseconds(200) else {
                return nil
            }
            let effectiveSecs = secs > 0.02 ? secs : 0.2
            emaSpeedBps = EMARateMeter.updateEMA(
                previousEMA: emaSpeedBps,
                windowBytes: windowBytesTransferred,
                elapsedSeconds: effectiveSecs,
                tauSeconds: EMARateMeter.defaultTauSeconds
            )
            didPublishRunningStatus = true
            statusSeq &+= 1
            let seq = statusSeq
            windowBytesTransferred = 0
            lastSpeedSampleInstant = now
            let covered = isOversizedBlockPool ? min(currentOffset, totalSize ?? currentOffset) : intervals.totalCoveredBytes
            let payload = TransferStatus(
                id: "stream:\(trackId)",
                label: fileName,
                kind: "stream",
                state: "running",
                bytesPerSecond: UInt64(max(0, emaSpeedBps.rounded())),
                transferredBytes: totalSize.map { min(covered, $0) } ?? covered,
                totalBytes: totalSize
            )
            return (payload, seq)
        }
        if let (payloadToPublish, expectedSeq) = payloadAndSeq {
            let acct = accountHash
            let tid = trackId
            Task { [weak self] in
                guard let self, self.lock.withLock({ !self.isRevoked && self.statusSeq == expectedSeq }) else { return }
                await onStatusUpdate("stream:\(tid)", acct, payloadToPublish)
            }
        }
    }

    package func ensureMetadataProbed(priority: TransferPriority = .urgentPlayback) async throws {
        let alreadyKnown = lock.withLock {
            totalSize != nil && supportsRange != nil
        }
        if alreadyKnown { return }

        let ownerKey = "session:\(accountHash):\(trackId)"
        let deadline = ContinuousClock.now + .seconds(RecoveryRetryPolicy.defaultStreamSliceDeadlineSeconds)
        var attempt = 0
        while true {
            try Task.checkCancellation()
            var heldPermit: TransferPriority?
            func releaseHeldPermit() async {
                if let p = heldPermit {
                    heldPermit = nil
                    await semaphore.release(priority: p)
                }
            }
            do {
                let opened = try await openUpstreamWithRefresh(
                    rangeHeader: "bytes=0-0",
                    priority: priority,
                    ownerKey: ownerKey,
                    heldPermit: &heldPermit
                )
                if opened.statusCode == 206 {
                    let cr = RangeHeaderValidator.parseContentRange(opened.headers["content-range"])
                    guard let cr, cr.start == 0 else {
                        await releaseHeldPermit()
                        throw CloudTuneError.protocolError("上游 206 Content-Range 头无效")
                    }
                    let probeEpoch = try applyUpstreamMetadata(
                        totalSize: cr.totalLength ?? opened.totalSize,
                        supportsRange: true,
                        validator: opened.validator
                    )
                    var probeByte = Data()
                    for try await ch in opened.chunks {
                        if probeByte.isEmpty, let first = ch.first {
                            probeByte.append(first)
                        }
                        if !probeByte.isEmpty { break }
                    }
                    await releaseHeldPermit()
                    if !probeByte.isEmpty {
                        try? writeBytesToStorage(probeByte, at: 0, expectedEpoch: probeEpoch)
                    }
                    return
                } else if opened.statusCode == 200 {
                    _ = try applyUpstreamMetadata(
                        totalSize: opened.totalSize,
                        supportsRange: opened.supportsRange,
                        validator: opened.validator
                    )
                    await releaseHeldPermit()
                    return
                } else {
                    let retryAfter = opened.statusCode == 429
                        ? RecoveryRetryPolicy.parseRetryAfterSeconds(from: opened.headers)
                        : nil
                    await releaseHeldPermit()
                    let statusErr = CloudTuneError.httpStatus(opened.statusCode, "探测媒体流失败")
                    if RecoveryRetryPolicy.retryableTransientStatusCodes.contains(opened.statusCode) {
                        attempt += 1
                        let remMs = Int(EMARateMeter.durationSeconds(ContinuousClock.now.duration(to: deadline)) * 1000.0)
                        if attempt <= 4,
                           let waitMs = RecoveryRetryPolicy.backoffDelayMilliseconds(
                               attempt: attempt,
                               baseMs: 80,
                               maxMs: 2_000,
                               retryAfterSeconds: retryAfter,
                               remainingDeadlineMs: remMs
                           ) {
                            try await Task.sleep(for: .milliseconds(waitMs))
                            continue
                        }
                    }
                    throw statusErr
                }
            } catch is CancellationError {
                await releaseHeldPermit()
                throw CancellationError()
            } catch {
                await releaseHeldPermit()
                attempt += 1
                let remMs = Int(EMARateMeter.durationSeconds(ContinuousClock.now.duration(to: deadline)) * 1000.0)
                if attempt <= 4,
                   let waitMs = RecoveryRetryPolicy.backoffDelayMilliseconds(
                       attempt: attempt,
                       baseMs: 80,
                       maxMs: 2_000,
                       remainingDeadlineMs: remMs
                   ) {
                    if attempt == 1, urlRefresher != nil {
                        let staleURL = lock.withLock { remoteURL }
                        _ = try? await refreshRemoteURLSingleFlight(failedURL: staleURL)
                    }
                    try await Task.sleep(for: .milliseconds(waitMs))
                    continue
                }
                throw error
            }
        }
    }

    /// Drives the shared `MediaCacheSession` to full completion & cache promotion (used by `DOWNLOAD_FIRST`
    /// so incomplete progress survives restart and hot-fallback to `STREAM_CACHE` reuses 100% of downloaded bytes).
    package func ensureFullyCached(
        priority: TransferPriority = .activeStreamWindow,
        parallelThreads: Int
    ) async throws -> URL {
        if let already = lock.withLock({ isPromoted ? (promotedURL ?? cacheDestinationURL) : nil }) {
            return already
        }
        lock.withLock {
            cacheThreads = max(cacheThreads, min(max(1, parallelThreads), AccountSettings.maxDownloadThreads))
        }
        attachReader(initialOffset: 0)
        var wasCancelled = false
        defer {
            detachReader()
            if wasCancelled {
                Task { await self.deactivateIfIdle() }
            }
        }

        do {
            try await ensureMetadataProbed(priority: priority)
            let (probedTotal, oversized) = lock.withLock { (totalSize, isOversizedBlockPool) }
            if oversized {
                throw CloudTuneError.storageError("超大媒体采用滑动块池，不执行整曲落盘晋升")
            }

            var cursor: UInt64 = 0
            if let total = probedTotal, total > 0 {
                while cursor < total {
                    try Task.checkCancellation()
                    if lock.withLock({ memoryPassthroughMode }) {
                        throw CloudTuneError.storageError("磁盘空间不足，无法完成完整缓存下载 (ENOSPC)")
                    }
                    let chunk = try await readThroughSession(at: cursor, maxLength: 262_144, windowCapEnd: total)
                    if lock.withLock({ memoryPassthroughMode }) {
                        throw CloudTuneError.storageError("磁盘空间不足，无法完成完整缓存下载 (ENOSPC)")
                    }
                    if chunk.isEmpty { break }
                    cursor += UInt64(chunk.count)
                }
            } else {
                // Unknown total length: pull sequentially until EOF triggers promotion
                while true {
                    try Task.checkCancellation()
                    if lock.withLock({ memoryPassthroughMode }) {
                        throw CloudTuneError.storageError("磁盘空间不足，无法完成完整缓存下载 (ENOSPC)")
                    }
                    let chunk = try await readThroughSession(at: cursor, maxLength: 131_072, windowCapEnd: nil)
                    if lock.withLock({ memoryPassthroughMode }) {
                        throw CloudTuneError.storageError("磁盘空间不足，无法完成完整缓存下载 (ENOSPC)")
                    }
                    if chunk.isEmpty { break }
                    cursor += UInt64(chunk.count)
                }
            }
            if lock.withLock({ memoryPassthroughMode }) {
                throw CloudTuneError.storageError("磁盘空间不足，无法完成完整缓存下载 (ENOSPC)")
            }
            let waitDeadline = ContinuousClock.now + .seconds(10)
            while ContinuousClock.now < waitDeadline {
                if let promoted = lock.withLock({ isPromoted ? (promotedURL ?? cacheDestinationURL) : nil }) {
                    return promoted
                }
                if lock.withLock({ isRevoked }) {
                    throw CancellationError()
                }
                let (complete, targetSize, epoch): (Bool, UInt64, UInt64) = lock.withLock {
                    let target = totalSize ?? cursor
                    return (target > 0 && intervals.isComplete(totalSize: target), target, storageEpoch)
                }
                if complete {
                    await promoteCompletedPayloadIfReady(expectedSize: targetSize, expectedEpoch: epoch)
                    if let promoted = lock.withLock({ isPromoted ? (promotedURL ?? cacheDestinationURL) : nil }) {
                        return promoted
                    }
                }
                try await Task.sleep(for: .milliseconds(25))
            }
            throw CloudTuneError.storageError("等待共享缓存晋升超时")
        } catch is CancellationError {
            wasCancelled = true
            throw CancellationError()
        }
    }

    package func readThroughSession(
        at offset: UInt64,
        maxLength: Int,
        windowCapEnd: UInt64? = nil
    ) async throws -> Data {
        guard maxLength > 0 else { return Data() }
        while true {
            try Task.checkCancellation()
            let checkState = lock.withLock { () -> (revoked: Bool, total: UInt64?, avail: UInt64, epoch: UInt64, err: Error?, eofUnknown: Bool) in
                playheadOffset = offset
                let avail = availableBytesLocked(from: offset)
                let matchingErr = avail == 0 ? matchingScopedErrorLocked(forOffset: offset) : nil
                return (isRevoked, totalSize, avail, storageEpoch, matchingErr, eofReachedForUnknownTotal)
            }
            if checkState.revoked {
                throw CancellationError()
            }
            if let total = checkState.total, total > 0, offset >= total {
                return Data()
            }
            if checkState.avail > 0 {
                let capRemaining = windowCapEnd.map { $0 > offset ? ($0 - offset) : 0 } ?? UInt64.max
                let toRead = Int(min(UInt64(maxLength), min(checkState.avail, capRemaining)))
                guard toRead > 0 else { return Data() }
                guard let chunk = try readBytesFromStorage(at: offset, maxLength: toRead, expectedEpoch: checkState.epoch), !chunk.isEmpty else {
                    continue
                }
                let pacedStream = lock.withLock {
                    playheadOffset = offset + UInt64(chunk.count) - 1
                    scheduleSlidingWindowLocked(around: playheadOffset)
                    return takeReadySequentialPacerLocked()
                }
                pacedStream?.resume()
                return chunk
            }
            if checkState.eofUnknown {
                return Data()
            }
            if let err = checkState.err {
                lock.withLock {
                    if let cur = scopedWorkerError, cur.epoch == storageEpoch,
                       cur.range == nil || (offset >= cur.range!.start && offset < cur.range!.endExclusive) {
                        scopedWorkerError = nil
                    }
                }
                throw err
            }

            let waiterID = UUID()
            try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
                    var immediateResume: Result<Void, Error>?
                    var supersededTasks: [Task<Void, Never>] = []
                    var pacedStream: CheckedContinuation<Void, Never>?
                    lock.withLock {
                        if isRevoked || Task.isCancelled {
                            immediateResume = .failure(CancellationError())
                            return
                        }
                        if availableBytesLocked(from: offset) > 0 || eofReachedForUnknownTotal {
                            immediateResume = .success(())
                            return
                        }
                        if let total = totalSize, total > 0, offset >= total {
                            immediateResume = .success(())
                            return
                        }
                        if let err = matchingScopedErrorLocked(forOffset: offset) {
                            scopedWorkerError = nil
                            immediateResume = .failure(err)
                            return
                        }
                        // One critical section for "start the transfer" and "park": otherwise the transfer could finish
                        // in between and nobody would be left to wake this reader.
                        if supportsRange == false {
                            supersededTasks = startSequentialFallbackLocked(from: offset)
                        } else {
                            scheduleUrgentSliceLocked(at: offset)
                            scheduleSlidingWindowLocked(around: offset)
                        }
                        waiters[waiterID] = ReaderWaiter(id: waiterID, offset: offset, continuation: cont)
                        pacedStream = takeReadySequentialPacerLocked()
                    }
                    for task in supersededTasks {
                        task.cancel()
                    }
                    pacedStream?.resume()
                    if let immediateResume {
                        cont.resume(with: immediateResume)
                    }
                }
            } onCancel: {
                let removed = self.lock.withLock { self.waiters.removeValue(forKey: waiterID) }
                removed?.continuation.resume(throwing: CancellationError())
            }
        }
    }

    private func scheduleUrgentSliceLocked(at offset: UInt64) {
        let ownerKey = "session:\(accountHash):\(trackId)"
        let rawEnd = min(totalSize ?? UInt64.max, offset + Self.urgentSliceBytes)
        let coveredRef = memoryPassthroughMode ? memoryIntervals : intervals
        guard let firstMissing = coveredRef.missingRanges(in: offset, endExclusive: rawEnd).first else { return }
        let alreadyCoveredByInFlight = inFlightSlices.keys.contains {
            $0.start <= firstMissing.start && $0.endExclusive > firstMissing.start
        }
        if alreadyCoveredByInFlight {
            let sem = semaphore
            Task { await sem.promoteSingleWaiter(forOwner: ownerKey, to: .urgentPlayback) }
            return
        }
        let urgentSpan = DisjointByteIntervals(intervals: [firstMissing])
        pendingWindowSlices = pendingWindowSlices.flatMap {
            urgentSpan.missingRanges(in: $0.start, endExclusive: $0.endExclusive)
        }
        nextWorkerToken &+= 1
        let token = nextWorkerToken
        inFlightSliceTokens[firstMissing] = token
        inFlightSlices[firstMissing] = Task<Void, Never> { [weak self] in
            await self?.runRangeSlice(firstMissing, priority: .urgentPlayback, ownerKey: ownerKey, sliceToken: token)
        }
    }

    private func scheduleSlidingWindowIfNeeded(around cursor: UInt64) {
        lock.withLock { scheduleSlidingWindowLocked(around: cursor) }
    }

    private func scheduleSlidingWindowLocked(around cursor: UInt64) {
        guard !isRevoked, !isPromoted, supportsRange == true, let total = totalSize else { return }
        guard activeReaderCount > 0 || isPrefetching else { return }

        if !tailWarmupScheduled && !memoryPassthroughMode && Self.isSeekTableTailContainer(fileName) && total >= 2 * Self.windowSliceBytes {
            tailWarmupScheduled = true
            let tailStart = total > Self.seekTailWarmupBytes ? (total - Self.seekTailWarmupBytes) : 0
            if let lastSpan = intervals.missingRanges(in: tailStart, endExclusive: total).last,
               !inFlightSlices.keys.contains(where: { $0.start <= lastSpan.start && $0.endExclusive >= lastSpan.endExclusive }) {
                nextWorkerToken &+= 1
                let token = nextWorkerToken
                let tailKey = "session:\(accountHash):\(trackId):tail"
                let tailPriority: TransferPriority = activeReaderCount > 0 ? .urgentPlayback : .nextTrackPrefetch
                inFlightSliceTokens[lastSpan] = token
                inFlightSlices[lastSpan] = Task<Void, Never> { [weak self] in
                    await self?.runRangeSlice(lastSpan, priority: tailPriority, ownerKey: tailKey, sliceToken: token)
                }
            }
        }

        // A single seek hole would keep the finished track from ever becoming a complete cache entry, so once the
        // rest is on disk go back for what was skipped. Video is not backfilled: that is a lot of unwatched data.
        let fillsSeekHoles = !isOversizedBlockPool && !memoryPassthroughMode
            && Cloud189Protocol.isAudioFile(fileName)
            && intervals.contains(start: cursor, endExclusive: total)
        let span: ByteInterval
        if fillsSeekHoles {
            span = ByteInterval(start: 0, endExclusive: total)
        } else if total >= Self.multiConnectionThresholdBytes {
            span = ByteInterval(start: cursor, endExclusive: windowEndLocked(for: cursor))
        } else {
            return
        }

        // Re-slice only when the window itself moves. A failed window slice is therefore not retried until
        // the reader advances to the next grid cell or an urgent slice proves the upstream is back.
        let plan = WindowPlan(
            cursorGrid: cursor / Self.windowSliceBytes,
            endExclusive: span.endExclusive,
            fillsSeekHoles: fillsSeekHoles
        )
        if plan != lastWindowPlan {
            lastWindowPlan = plan
            var effectiveCovered = memoryPassthroughMode ? memoryIntervals : intervals
            for inFlight in inFlightSlices.keys {
                effectiveCovered.insert(start: inFlight.start, endExclusive: inFlight.endExclusive)
            }
            pendingWindowSlices = Self.gridSlices(
                of: effectiveCovered.missingRanges(in: span.start, endExclusive: span.endExclusive)
            )
        }
        startWindowWorkersLocked()
    }

    /// End of the span worth buffering ahead of `cursor` in the current storage mode.
    private func windowEndLocked(for cursor: UInt64) -> UInt64 {
        let total = totalSize ?? UInt64.max
        if isOversizedBlockPool && !memoryPassthroughMode {
            let cursorBlock = cursor / Self.oversizedBlockBytes
            return min(total, (cursorBlock + Self.oversizedVideoWindowBlocks) * Self.oversizedBlockBytes)
        }
        let windowBytes: UInt64
        if memoryPassthroughMode {
            windowBytes = 2 * Self.windowSliceBytes
        } else {
            windowBytes = Cloud189Protocol.isVideoFile(fileName) ? Self.videoWindowBytes : Self.audioWindowBytes
        }
        // An unaligned end would open a new sliver-sized gap (= one upstream request) on every 64 KiB read.
        let alignedEnd = (cursor + windowBytes) / Self.windowSliceBytes * Self.windowSliceBytes
        let tailSlack = memoryPassthroughMode ? 0 : Self.tailExtendThresholdBytes
        return total <= alignedEnd + tailSlack ? total : alignedEnd
    }

    private static func gridSlices(of spans: [ByteInterval]) -> [ByteInterval] {
        var slices: [ByteInterval] = []
        for span in spans {
            var pos = span.start
            while pos < span.endExclusive {
                let gridEnd = ((pos / windowSliceBytes) + 1) * windowSliceBytes
                let end = min(span.endExclusive, gridEnd)
                slices.append(ByteInterval(start: pos, endExclusive: end))
                pos = end
            }
        }
        return slices
    }

    private func startWindowWorkersLocked() {
        let nonWindowInFlight = max(0, inFlightSlices.count - activeWindowWorkers.count)
        let maxWorkers = max(0, min(cacheThreads, AccountSettings.maxCacheThreads) - nonWindowInFlight)
        let wanted = min(maxWorkers, activeWindowWorkers.count + pendingWindowSlices.count)
        while activeWindowWorkers.count < wanted {
            nextWindowWorkerID &+= 1
            let wid = nextWindowWorkerID
            activeWindowWorkers[wid] = Task<Void, Never> { [weak self] in
                await self?.runWindowWorkerLoop(workerID: wid)
            }
        }
    }

    private func runWindowWorkerLoop(workerID: Int) async {
        let ownerKey = "session:\(accountHash):\(trackId)"
        defer {
            var clearStatusSeq: UInt64?
            var idleToWake: [CheckedContinuation<Void, Never>] = []
            lock.withLock {
                activeWindowWorkers.removeValue(forKey: workerID)
                idleToWake = drainIdleWaitersLocked()
                if activeReaderCount == 0 && !isPrefetching && activeWindowWorkers.isEmpty && inFlightSlices.isEmpty && sequentialFallbackTask == nil && didPublishRunningStatus {
                    didPublishRunningStatus = false
                    statusSeq &+= 1
                    clearStatusSeq = statusSeq
                }
            }
            for c in idleToWake { c.resume() }
            if let expectedSeq = clearStatusSeq, let onStatusUpdate {
                let tid = trackId
                let acct = accountHash
                Task { [weak self] in
                    guard let self, self.lock.withLock({ self.statusSeq == expectedSeq }) else { return }
                    await onStatusUpdate("stream:\(tid)", acct, nil)
                }
            }
        }

        while !Task.isCancelled {
            let claimed: (ByteInterval, TransferPriority, UInt64)? = lock.withLock {
                guard !isRevoked, !isPromoted, supportsRange == true else { return nil }
                guard activeReaderCount > 0 || isPrefetching else {
                    pendingWindowSlices.removeAll()
                    return nil
                }
                guard let selfTask = activeWindowWorkers[workerID] else { return nil }
                while !pendingWindowSlices.isEmpty {
                    let next = pendingWindowSlices.removeFirst()
                    let coveredRef = memoryPassthroughMode ? memoryIntervals : intervals
                    if coveredRef.contains(start: next.start, endExclusive: next.endExclusive) {
                        continue
                    }
                    let prio: TransferPriority = activeReaderCount > 0 ? .activeStreamWindow : .nextTrackPrefetch
                    nextWorkerToken &+= 1
                    let token = nextWorkerToken
                    inFlightSliceTokens[next] = token
                    inFlightSlices[next] = selfTask
                    return (next, prio, token)
                }
                return nil
            }
            guard let (slice, prio, token) = claimed else { break }
            await runRangeSlice(slice, priority: prio, ownerKey: ownerKey, sliceToken: token)
            await Task.yield()
        }
    }

    private func runRangeSlice(
        _ slice: ByteInterval,
        priority: TransferPriority,
        ownerKey: String,
        sliceToken: UInt64
    ) async {
        defer {
            var waitersToFail: [(ReaderWaiter, Error)] = []
            var idleToWake: [CheckedContinuation<Void, Never>] = []
            var retryWaiters: [ReaderWaiter] = []
            var clearStatusSeq: UInt64?
            lock.withLock {
                guard inFlightSliceTokens[slice] == sliceToken else { return }
                inFlightSliceTokens.removeValue(forKey: slice)
                inFlightSlices.removeValue(forKey: slice)
                if priority == .urgentPlayback, availableBytesLocked(from: slice.start) >= slice.length {
                    lastWindowPlan = nil
                }
                // Must precede drainIdleWaitersLocked: the slot this slice held may be the only one the window had.
                scheduleSlidingWindowLocked(around: playheadOffset)
                idleToWake = drainIdleWaitersLocked()
                if !isRevoked && !isPromoted && !waiters.isEmpty {
                    // Only fail parked waiters whose offset falls inside the failed slice & epoch (never poison unrelated readers!)
                    for (id, waiter) in waiters {
                        if let err = matchingScopedErrorLocked(forOffset: waiter.offset) {
                            waiters.removeValue(forKey: id)
                            waitersToFail.append((waiter, err))
                        } else if waiter.offset >= slice.start && waiter.offset < slice.endExclusive,
                                  availableBytesLocked(from: waiter.offset) == 0,
                                  !inFlightSlices.keys.contains(where: { $0.start <= waiter.offset && $0.endExclusive > waiter.offset }) {
                            waiters.removeValue(forKey: id)
                            retryWaiters.append(waiter)
                        }
                    }
                }
                if inFlightSlices.isEmpty && activeWindowWorkers.isEmpty && sequentialFallbackTask == nil {
                    if activeReaderCount == 0 && !isPrefetching && didPublishRunningStatus {
                        didPublishRunningStatus = false
                        statusSeq &+= 1
                        clearStatusSeq = statusSeq
                    }
                }
            }
            for (w, err) in waitersToFail {
                w.continuation.resume(throwing: err)
            }
            for w in retryWaiters {
                w.continuation.resume(returning: ())
            }
            for c in idleToWake {
                c.resume()
            }
            if let expectedSeq = clearStatusSeq, let onStatusUpdate {
                let tid = trackId
                let acct = accountHash
                Task { [weak self] in
                    guard let self, self.lock.withLock({ self.statusSeq == expectedSeq }) else { return }
                    await onStatusUpdate("stream:\(tid)", acct, nil)
                }
            }
        }

        var cursor = slice.start
        let targetEndExclusive = slice.endExclusive
        var attempt = 0
        var epochResetCount = 0
        var sliceDeadline = ContinuousClock.now + .seconds(RecoveryRetryPolicy.defaultStreamSliceDeadlineSeconds)

        while cursor < targetEndExclusive && !Task.isCancelled {
            let skipAvail = lock.withLock { () -> UInt64? in
                if isRevoked || isPromoted || supportsRange == false { return nil }
                return availableBytesLocked(from: cursor)
            }
            guard let avail = skipAvail else { return }
            if avail > 0 {
                cursor = min(targetEndExclusive, cursor + avail)
                if cursor >= targetEndExclusive { return }
            }

            let knownTotal = lock.withLock { totalSize }
            let rangeSpec: String
            if let knownTotal, knownTotal > 0 {
                let clampedEndExclusive = min(targetEndExclusive, knownTotal)
                if cursor >= clampedEndExclusive { return }
                let endInclusive = clampedEndExclusive - 1
                rangeSpec = ParsedByteRange(start: cursor, end: endInclusive).headerValue
            } else {
                rangeSpec = ParsedByteRange(start: cursor, end: targetEndExclusive - 1).headerValue
            }

            do {
                var heldPermit: TransferPriority?
                func releaseHeldPermit() async {
                    if let p = heldPermit {
                        heldPermit = nil
                        await semaphore.release(priority: p)
                    }
                }
                do {
                    let opened = try await openUpstreamWithRefresh(
                        rangeHeader: rangeSpec,
                        priority: priority,
                        ownerKey: ownerKey,
                        heldPermit: &heldPermit
                    )
                    if opened.statusCode == 200 && cursor == 0 {
                        let permit = heldPermit
                        heldPermit = nil
                        await continueAsSequentialStream(slice, sliceToken: sliceToken, opened: opened, permit: permit)
                        return
                    }

                    if opened.statusCode == 429 {
                        let retryAfter = RecoveryRetryPolicy.parseRetryAfterSeconds(from: opened.headers)
                        await releaseHeldPermit()
                        attempt += 1
                        let remMs = Int(EMARateMeter.durationSeconds(ContinuousClock.now.duration(to: sliceDeadline)) * 1000.0)
                        if attempt <= 4,
                           let waitMs = RecoveryRetryPolicy.backoffDelayMilliseconds(
                               attempt: attempt,
                               baseMs: 120,
                               maxMs: 4_000,
                               retryAfterSeconds: retryAfter,
                               remainingDeadlineMs: remMs
                           ) {
                            try await Task.sleep(for: .milliseconds(waitMs))
                            continue
                        }
                        throw CloudTuneError.httpStatus(429, "上游限流 (429)")
                    }

                    try RangeHeaderValidator.validateResumeResponse(
                        expectedStartOffset: cursor,
                        statusCode: opened.statusCode,
                        contentRangeHeader: opened.headers["content-range"]
                    )
                    let parsedCR = RangeHeaderValidator.parseContentRange(opened.headers["content-range"])
                    let streamEpoch = try applyUpstreamMetadata(
                        totalSize: parsedCR?.totalLength ?? opened.totalSize,
                        supportsRange: true,
                        validator: opened.validator
                    )

                    let clampedStopExclusive: UInt64
                    if let cr = parsedCR {
                        clampedStopExclusive = min(targetEndExclusive, cr.end + 1)
                    } else {
                        clampedStopExclusive = targetEndExclusive
                    }

                    var bytesReadThisOpen: UInt64 = 0
                    for try await chunk in opened.chunks {
                        try Task.checkCancellation()
                        if lock.withLock({ isRevoked }) { break }
                        guard !chunk.isEmpty else { continue }
                        if cursor >= clampedStopExclusive { break }
                        let maxTake = Int(min(UInt64(chunk.count), clampedStopExclusive - cursor))
                        let sliceData = maxTake < chunk.count ? chunk.prefix(maxTake) : chunk
                        try recordDirectStreamChunk(sliceData, at: cursor, expectedEpoch: streamEpoch)
                        let written = UInt64(sliceData.count)
                        cursor += written
                        bytesReadThisOpen += written
                        attempt = 0
                        sliceDeadline = .now + .seconds(RecoveryRetryPolicy.defaultStreamSliceDeadlineSeconds)
                        lock.withLock {
                            // Clear scoped error only if our successful slice overlaps it!
                            if let cur = scopedWorkerError, cur.epoch == streamEpoch,
                               let r = cur.range, r.start < cursor && r.endExclusive > slice.start {
                                scopedWorkerError = nil
                            }
                        }
                        if cursor >= clampedStopExclusive { break }
                    }
                    await releaseHeldPermit()
                    if cursor >= targetEndExclusive { return }
                    if bytesReadThisOpen == 0 {
                        throw CloudTuneError.protocolError("流式分片提前结束")
                    }
                } catch {
                    await releaseHeldPermit()
                    throw error
                }
            } catch is CancellationError {
                return
            } catch is StaleStorageEpochError {
                epochResetCount += 1
                if epochResetCount > 4 {
                    lock.withLock {
                        scopedWorkerError = ScopedWorkerError(
                            error: CloudTuneError.protocolError("上游媒体版本频繁变更"),
                            range: slice,
                            epoch: storageEpoch
                        )
                    }
                    return
                }
                cursor = slice.start
                continue
            } catch {
                attempt += 1
                let remMs = Int(EMARateMeter.durationSeconds(ContinuousClock.now.duration(to: sliceDeadline)) * 1000.0)
                let shouldGiveUp: Bool = lock.withLock {
                    let readerIsWaiting = waiters.values.contains { $0.offset >= slice.start && $0.offset < slice.endExclusive }
                    // A reader stalled by a network handover still has buffered audio to play, so outlast the outage for it.
                    let outlastsOutage = readerIsWaiting && RecoveryRetryPolicy.isConnectivityError(error)
                    guard remMs <= 0 || (attempt > 4 && !outlastsOutage) else { return false }
                    if readerIsWaiting {
                        scopedWorkerError = ScopedWorkerError(error: error, range: slice, epoch: storageEpoch)
                    }
                    if priority != .urgentPlayback {
                        pendingWindowSlices.removeAll()
                    }
                    return true
                }
                if shouldGiveUp { return }
                if attempt == 2, urlRefresher != nil {
                    let staleURL = lock.withLock { remoteURL }
                    _ = try? await refreshRemoteURLSingleFlight(failedURL: staleURL)
                }
                let waitMs = RecoveryRetryPolicy.backoffDelayMilliseconds(
                    attempt: attempt,
                    baseMs: 60,
                    maxMs: 2_000,
                    remainingDeadlineMs: remMs
                ) ?? 60
                try? await Task.sleep(for: .milliseconds(waitMs))
            }
        }
    }

    /// Starts the from-zero stream unless a running one will still reach `offset`. Returns the tasks the caller must cancel after unlocking.
    private func startSequentialFallbackLocked(from offset: UInt64) -> [Task<Void, Never>] {
        if sequentialFallbackTask != nil {
            // Evicting storage can drop bytes the stream already passed, and only a fresh stream brings them back.
            // Readers still waiting further ahead go first; once the stream ends its defer wakes everyone else.
            let isPastOffset = sequentialCursor > offset
            if !isPastOffset || waiters.values.contains(where: { $0.offset >= sequentialCursor }) { return [] }
        }
        var superseded = Array(inFlightSlices.values) + Array(activeWindowWorkers.values)
        if let sequentialFallbackTask {
            superseded.append(sequentialFallbackTask)
        }
        pendingWindowSlices.removeAll()
        inFlightSlices.removeAll()
        inFlightSliceTokens.removeAll()
        activeWindowWorkers.removeAll()
        let token = beginSequentialStreamLocked()
        sequentialFallbackTask = Task<Void, Never> { [weak self] in
            await self?.runSequentialFallback(fallbackToken: token)
        }
        return superseded
    }

    private func beginSequentialStreamLocked() -> UInt64 {
        nextWorkerToken &+= 1
        sequentialFallbackToken = nextWorkerToken
        sequentialCursor = 0
        return nextWorkerToken
    }

    /// The upstream ignored a ranged request and is sending the whole asset, so keep that response as the sequential stream.
    private func continueAsSequentialStream(
        _ slice: ByteInterval,
        sliceToken: UInt64,
        opened: OpenedUpstreamStream,
        permit: TransferPriority?
    ) async {
        let token: UInt64? = lock.withLock {
            guard inFlightSliceTokens[slice] == sliceToken, let task = inFlightSlices[slice], sequentialFallbackTask == nil else {
                return nil
            }
            inFlightSliceTokens.removeValue(forKey: slice)
            inFlightSlices.removeValue(forKey: slice)
            let token = beginSequentialStreamLocked()
            sequentialFallbackTask = task
            return token
        }
        guard let token else {
            if let permit { await semaphore.release(priority: permit) }
            return
        }
        await runSequentialFallback(fallbackToken: token, adopting: (opened, permit))
    }

    private func runSequentialFallback(
        fallbackToken: UInt64,
        adopting adopted: (stream: OpenedUpstreamStream, permit: TransferPriority?)? = nil
    ) async {
        defer {
            var parkedReaders: [ReaderWaiter] = []
            var failError: Error?
            var idleToWake: [CheckedContinuation<Void, Never>] = []
            lock.withLock {
                guard sequentialFallbackToken == fallbackToken else { return }
                sequentialFallbackToken = 0
                sequentialFallbackTask = nil
                idleToWake = drainIdleWaitersLocked()
                if let err = scopedWorkerError, err.epoch == storageEpoch, err.range == nil {
                    failError = err.error
                }
                // Nothing else is feeding these readers anymore, so none may stay parked even when the stream ended cleanly.
                parkedReaders = Array(waiters.values)
                waiters.removeAll()
            }
            for c in idleToWake { c.resume() }
            for w in parkedReaders {
                if let failError {
                    w.continuation.resume(throwing: failError)
                } else {
                    w.continuation.resume(returning: ())
                }
            }
        }

        let ownerKey = "session:\(accountHash):\(trackId)"
        var deadline = ContinuousClock.now + .seconds(RecoveryRetryPolicy.defaultStreamSliceDeadlineSeconds)
        var attempt = 0
        var furthestByte: UInt64 = 0
        var adopted = adopted
        while !Task.isCancelled {
            var heldPermit = adopted?.permit
            func releaseHeldPermit() async {
                if let p = heldPermit {
                    heldPermit = nil
                    await semaphore.release(priority: p)
                }
            }
            do {
                let ignoredRange = adopted != nil
                let opened: OpenedUpstreamStream
                if let stream = adopted?.stream {
                    adopted = nil
                    opened = stream
                } else {
                    opened = try await openUpstreamWithRefresh(
                        rangeHeader: nil,
                        priority: .urgentPlayback,
                        ownerKey: ownerKey,
                        heldPermit: &heldPermit
                    )
                }
                guard (200..<300).contains(opened.statusCode) else {
                    let retryAfter = opened.statusCode == 429
                        ? RecoveryRetryPolicy.parseRetryAfterSeconds(from: opened.headers)
                        : nil
                    await releaseHeldPermit()
                    let statusErr = CloudTuneError.httpStatus(opened.statusCode, "顺序回退媒体流响应失败")
                    if RecoveryRetryPolicy.retryableTransientStatusCodes.contains(opened.statusCode) {
                        attempt += 1
                        let remMs = Int(EMARateMeter.durationSeconds(ContinuousClock.now.duration(to: deadline)) * 1000.0)
                        if attempt <= 3,
                           let waitMs = RecoveryRetryPolicy.backoffDelayMilliseconds(
                               attempt: attempt,
                               baseMs: 100,
                               maxMs: 2_500,
                               retryAfterSeconds: retryAfter,
                               remainingDeadlineMs: remMs
                           ) {
                            try await Task.sleep(for: .milliseconds(waitMs))
                            continue
                        }
                    }
                    throw statusErr
                }
                let streamEpoch = try applyUpstreamMetadata(
                    totalSize: opened.totalSize,
                    supportsRange: ignoredRange ? false : opened.supportsRange,
                    validator: opened.validator
                )
                let expectedFullLen = Self.declaredContentLength(of: opened) ?? opened.totalSize ?? knownTotalSize
                var seqCursor: UInt64 = 0
                for try await chunk in opened.chunks {
                    try Task.checkCancellation()
                    guard !chunk.isEmpty else { continue }
                    try recordDirectStreamChunk(chunk, at: seqCursor, expectedEpoch: streamEpoch)
                    seqCursor += UInt64(chunk.count)
                    if seqCursor > furthestByte {
                        furthestByte = seqCursor
                        attempt = 0
                        deadline = .now + .seconds(RecoveryRetryPolicy.defaultStreamSliceDeadlineSeconds)
                    }
                    let mayAdvance: Bool = lock.withLock {
                        guard sequentialFallbackToken == fallbackToken else { return true }
                        sequentialCursor = seqCursor
                        return sequentialStreamMayAdvanceLocked()
                    }
                    if !mayAdvance {
                        await releaseHeldPermit()
                        await waitUntilSequentialStreamMayAdvance()
                    }
                }
                await releaseHeldPermit()
                try Task.checkCancellation()
                if let expectedFullLen, seqCursor < expectedFullLen {
                    throw CloudTuneError.protocolError("无 Range 顺序回退流提前断开 (\(seqCursor)/\(expectedFullLen))")
                }
                await finalizeUnknownLengthStreamAtEOF(finalBytes: seqCursor, expectedEpoch: streamEpoch)
                return
            } catch is CancellationError {
                await releaseHeldPermit()
                return
            } catch is StaleStorageEpochError {
                await releaseHeldPermit()
                return
            } catch {
                await releaseHeldPermit()
                attempt += 1
                let remMs = Int(EMARateMeter.durationSeconds(ContinuousClock.now.duration(to: deadline)) * 1000.0)
                if attempt > 3 || remMs <= 0 {
                    lock.withLock {
                        scopedWorkerError = ScopedWorkerError(error: error, range: nil, epoch: storageEpoch)
                    }
                    return
                }
                if attempt == 1, urlRefresher != nil {
                    let staleURL = lock.withLock { remoteURL }
                    _ = try? await refreshRemoteURLSingleFlight(failedURL: staleURL)
                }
                let waitMs = RecoveryRetryPolicy.backoffDelayMilliseconds(
                    attempt: attempt,
                    baseMs: 100,
                    maxMs: 2_500,
                    remainingDeadlineMs: remMs
                ) ?? 100
                try? await Task.sleep(for: .milliseconds(waitMs))
            }
        }
    }

    private static func declaredContentLength(of opened: OpenedUpstreamStream) -> UInt64? {
        opened.headers["content-length"].flatMap { UInt64($0.trimmingCharacters(in: .whitespacesAndNewlines)) }
    }

    /// The block pool and memory passthrough evict what no reader has reached yet, so the stream must not outrun the reader there.
    private func sequentialStreamMayAdvanceLocked() -> Bool {
        guard isOversizedBlockPool || memoryPassthroughMode else { return true }
        return sequentialCursor < windowEndLocked(for: playheadOffset)
            || waiters.values.contains { $0.offset >= sequentialCursor }
    }

    private func takeReadySequentialPacerLocked() -> CheckedContinuation<Void, Never>? {
        guard sequentialPacer != nil, sequentialStreamMayAdvanceLocked() else { return nil }
        defer { sequentialPacer = nil }
        return sequentialPacer
    }

    private func waitUntilSequentialStreamMayAdvance() async {
        await withTaskCancellationHandler {
            await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                let resumeNow: Bool = lock.withLock {
                    if Task.isCancelled || isRevoked || sequentialStreamMayAdvanceLocked() { return true }
                    sequentialPacer = cont
                    return false
                }
                if resumeNow { cont.resume() }
            }
        } onCancel: {
            let pacer = lock.withLock { () -> CheckedContinuation<Void, Never>? in
                defer { sequentialPacer = nil }
                return sequentialPacer
            }
            pacer?.resume()
        }
    }

    package func finalizeDirectStreamAtEOF(finalBytes: UInt64, expectedEpoch: UInt64?) async {
        await finalizeUnknownLengthStreamAtEOF(finalBytes: finalBytes, expectedEpoch: expectedEpoch)
    }

    private func finalizeUnknownLengthStreamAtEOF(finalBytes: UInt64, expectedEpoch: UInt64? = nil) async {
        var eofWaiters: [ReaderWaiter] = []
        var promoteTarget: (size: UInt64, epoch: UInt64)?
        lock.withLock {
            guard !isRevoked else { return }
            if let expectedEpoch, storageEpoch != expectedEpoch { return }
            if totalSize == nil {
                if finalBytes > 0 {
                    totalSize = finalBytes
                    if !isOversizedBlockPool && !memoryPassthroughMode && intervals.isComplete(totalSize: finalBytes) {
                        promoteTarget = (finalBytes, storageEpoch)
                    }
                } else {
                    eofReachedForUnknownTotal = true
                }
            } else if let known = totalSize, known > 0, finalBytes >= known,
                      !isOversizedBlockPool && !memoryPassthroughMode && intervals.isComplete(totalSize: known) {
                promoteTarget = (known, storageEpoch)
            }
            for (id, waiter) in waiters where waiter.offset >= finalBytes || availableBytesLocked(from: waiter.offset) > 0 {
                waiters.removeValue(forKey: id)
                eofWaiters.append(waiter)
            }
        }
        for w in eofWaiters {
            w.continuation.resume(returning: ())
        }
        if let promoteTarget, promoteTarget.size > 0 {
            await promoteCompletedPayloadIfReady(expectedSize: promoteTarget.size, expectedEpoch: promoteTarget.epoch)
        }
    }

    package func openUpstreamWithRefresh(
        rangeHeader: String?,
        priority: TransferPriority,
        ownerKey: String,
        heldPermit: inout TransferPriority?
    ) async throws -> OpenedUpstreamStream {
        var currentURL = lock.withLock { remoteURL }
        // Proactively refresh near-expired signed CDN URLs BEFORE issuing a doomed slice request!
        if urlRefresher != nil, Cloud189Protocol.isLinkNearExpiry(currentURL) {
            if let p = heldPermit {
                heldPermit = nil
                await semaphore.release(priority: p)
            }
            currentURL = try await refreshRemoteURLSingleFlight(failedURL: currentURL)
        }
        if heldPermit == nil {
            heldPermit = try await semaphore.acquire(priority: priority, ownerKey: ownerKey)
        }
        let isUrgent = priority == .urgentPlayback
        let initial = try await fetcher.openUpstream(url: currentURL, rangeHeader: rangeHeader, isUrgent: isUrgent)

        if RecoveryRetryPolicy.shouldTriggerURLRefresh(statusCode: initial.statusCode), urlRefresher != nil {
            // Release transfer permit BEFORE awaiting single-flight URL refresh to prevent multi-slice deadlock!
            if let p = heldPermit {
                heldPermit = nil
                await semaphore.release(priority: p)
            }
            let refreshed = try await refreshRemoteURLSingleFlight(failedURL: currentURL)
            currentURL = refreshed
            heldPermit = try await semaphore.acquire(priority: priority, ownerKey: ownerKey)
            let reopened = try await fetcher.openUpstream(url: refreshed, rangeHeader: rangeHeader, isUrgent: isUrgent)
            if (200..<300).contains(reopened.statusCode), reopened.finalURL != currentURL {
                let updatedEdge: Bool = lock.withLock {
                    if !isRevoked, remoteURL == currentURL {
                        remoteURL = reopened.finalURL
                        return true
                    }
                    return false
                }
                if updatedEdge {
                    await onEdgeURLResolved?(trackId, reopened.finalURL)
                }
            }
            return reopened
        }

        if (200..<300).contains(initial.statusCode), initial.finalURL != currentURL {
            let updatedEdge: Bool = lock.withLock {
                if !isRevoked, remoteURL == currentURL {
                    remoteURL = initial.finalURL
                    return true
                }
                return false
            }
            if updatedEdge {
                await onEdgeURLResolved?(trackId, initial.finalURL)
            }
        }
        return initial
    }

    private func refreshRemoteURLSingleFlight(failedURL: URL) async throws -> URL {
        guard let refresher = urlRefresher else { return failedURL }
        try Task.checkCancellation()
        let waiterID = UUID()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (cont: CheckedContinuation<URL, Error>) in
                var spawnedEntry: InFlightRefreshEntry?
                lock.withLock {
                    if Task.isCancelled || isRevoked {
                        cont.resume(throwing: CancellationError())
                        return
                    }
                    if remoteURL != failedURL {
                        cont.resume(returning: remoteURL)
                        return
                    }
                    if let active = inFlightRefreshEntries.values.first(where: { $0.failedURL == failedURL }) {
                        active.waiters[waiterID] = cont
                        return
                    }
                    let created = InFlightRefreshEntry(failedURL: failedURL)
                    created.waiters[waiterID] = cont
                    inFlightRefreshEntries[created.id] = created
                    spawnedEntry = created
                }
                guard let entry = spawnedEntry else { return }
                let tid = trackId
                let entryID = entry.id
                let task = Task<Void, Never> { [weak self] in
                    let result: Result<URL, Error>
                    do {
                        let fresh = try await refresher(tid, failedURL)
                        result = .success(fresh)
                    } catch {
                        result = .failure(error)
                    }
                    self?.completeRemoteURLRefresh(entryID: entryID, result: result)
                }
                var cancelImmediately = false
                lock.withLock {
                    if inFlightRefreshEntries[entryID] != nil && !entry.waiters.isEmpty && !isRevoked {
                        entry.task = task
                    } else {
                        inFlightRefreshEntries.removeValue(forKey: entryID)
                        cancelImmediately = true
                    }
                }
                if cancelImmediately {
                    task.cancel()
                }
            }
        } onCancel: { [weak self] in
            self?.cancelRemoteURLRefreshWaiter(waiterID: waiterID)
        }
    }

    private func completeRemoteURLRefresh(entryID: UUID, result: Result<URL, Error>) {
        var waitersToResume: [CheckedContinuation<URL, Error>] = []
        lock.withLock {
            guard let active = inFlightRefreshEntries.removeValue(forKey: entryID) else { return }
            if case let .success(fresh) = result, !isRevoked, remoteURL == active.failedURL {
                remoteURL = fresh
            }
            waitersToResume = Array(active.waiters.values)
            active.waiters.removeAll()
        }
        for cont in waitersToResume {
            cont.resume(with: result)
        }
    }

    private func cancelRemoteURLRefreshWaiter(waiterID: UUID) {
        var removedCont: CheckedContinuation<URL, Error>?
        var taskToCancel: Task<Void, Never>?
        lock.withLock {
            for (entryID, entry) in inFlightRefreshEntries {
                if let cont = entry.waiters.removeValue(forKey: waiterID) {
                    removedCont = cont
                    if entry.waiters.isEmpty {
                        inFlightRefreshEntries.removeValue(forKey: entryID)
                        taskToCancel = entry.task
                    }
                    break
                }
            }
        }
        removedCont?.resume(throwing: CancellationError())
        taskToCancel?.cancel()
    }
}
