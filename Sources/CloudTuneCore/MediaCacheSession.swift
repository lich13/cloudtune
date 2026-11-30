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

package enum MediaCacheReadHeadOutcome: Sendable {
    case ready(totalSize: UInt64?, supportsRange: Bool, statusCode: Int, contentRange: String?)
    case rangeNotSatisfiable(totalSize: UInt64?)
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
    private static let earlyMetadataInitialBytes: UInt64 = 65_536
    private static let earlyMetadataStepBytes: UInt64 = 131_072
    private static let earlyMetadataMaxBytes: UInt64 = 1_572_864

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

    private let lock = NSLock()
    private let sidecarLock = NSLock()
    private var storageRWLock = pthread_rwlock_t()
    private let sessionDirURL: URL
    private let payloadURL: URL
    private let metadataURL: URL

    private var remoteURL: URL
    private var cacheThreads: Int
    private var payloadFD: Int32 = -1
    private var promotedFD: Int32 = -1
    private var promotedURL: URL?
    private var isPromoted = false
    private var isPromoting = false
    private var isRevoked = false
    private var eofReachedForUnknownTotal = false

    private var intervals = DisjointByteIntervals()
    private var residentBlockAccessSeq: [UInt64: UInt64] = [:]
    private var blockAccessClock: UInt64 = 0
    private var totalSize: UInt64?
    private var supportsRange: Bool?
    private var validator: AssetVersionValidator?
    private var isOversizedBlockPool = false
    private var countsTowardQuota = true

    private var mutationSeq: UInt64 = 0
    private var persistedSeq: UInt64 = 0
    private var dirtySidecarBytes: UInt64 = 0
    private var lastReservedQuotaBytes: UInt64 = 0

    private var activeReaderCount: Int = 0
    private var isPrefetching: Bool = false
    private var playheadOffset: UInt64 = 0
    private var waiters: [UUID: ReaderWaiter] = [:]
    private var lastWorkerError: Error?

    private var inFlightSlices: [ByteInterval: Task<Void, Never>] = [:]
    private var pendingWindowSlices: [ByteInterval] = []
    private var activeWindowWorkers: [Int: Task<Void, Never>] = [:]
    private var nextWindowWorkerID: Int = 0
    private var sequentialFallbackTask: Task<Void, Never>?
    private var tailWarmupScheduled = false
    private var inFlightRefreshTask: (failedURL: URL, task: Task<URL, Error>)?

    private var windowBytesTransferred: UInt64 = 0
    private var lastSpeedSampleInstant: ContinuousClock.Instant = .now
    private var emaSpeedBps: Double = 0
    private var didPublishRunningStatus = false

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
        onEarlyMetadata: (@Sendable (String, String, ParsedAudioMetadata) async -> Void)?
    ) async throws {
        self.accountHash = registration.accountHash
        self.trackId = registration.trackId
        self.fileName = registration.fileName
        self.remoteURL = registration.remoteURL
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
        if registration.expectedSize > 0 {
            self.totalSize = registration.expectedSize
        }

        let dirURL = await cacheStore.markSessionActive(
            trackId: registration.trackId,
            countsTowardQuota: !initialOversized
        )
        self.sessionDirURL = dirURL
        self.payloadURL = dirURL.appendingPathComponent("payload.part", isDirectory: false)
        self.metadataURL = dirURL.appendingPathComponent("session.json", isDirectory: false)
        try FileManager.default.createDirectory(at: dirURL, withIntermediateDirectories: true)

        if let raw = try? Data(contentsOf: metadataURL),
           let saved = try? JSONDecoder().decode(MediaCacheSessionMetadata.self, from: raw),
           saved.trackId == registration.trackId {
            if let savedTotal = saved.totalSize, savedTotal > 0 {
                self.totalSize = savedTotal
            }
            self.supportsRange = saved.supportsRange
            self.validator = saved.validator
            self.isOversizedBlockPool = Self.shouldUseOversizedBlockPool(
                fileName: registration.fileName,
                totalSize: self.totalSize,
                cacheLimitBytes: registration.cacheLimitBytes
            )
            self.countsTowardQuota = !self.isOversizedBlockPool
            self.intervals = saved.intervals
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

    package var hasValidBackingOnDisk: Bool {
        let (revoked, promoted, promotedPath, oversized) = lock.withLock {
            (isRevoked, isPromoted, promotedURL, isOversizedBlockPool)
        }
        if revoked { return false }
        let fm = FileManager.default
        if promoted {
            let url = promotedPath ?? cacheDestinationURL
            return fm.fileExists(atPath: url.path)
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

    private func closeFDs() {
        withStorageWriteLock {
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
        lock.withLock {
            self.remoteURL = registration.remoteURL
            self.cacheThreads = max(1, min(registration.cacheThreads, AccountSettings.maxCacheThreads))
        }
    }

    package func promoteToActivePlayback() {
        let key = "session:\(accountHash):\(trackId)"
        Task { await semaphore.promoteOwner(key, to: .activeStreamWindow) }
    }

    package func revokeAndCancelAll() {
        var waitersToFail: [ReaderWaiter] = []
        var tasksToCancel: [Task<Void, Never>] = []
        var earlyTask: Task<Void, Never>?
        var shouldClearStatus = false

        lock.withLock {
            guard !isRevoked else { return }
            isRevoked = true
            isPrefetching = false
            activeReaderCount = 0
            waitersToFail = Array(waiters.values)
            waiters.removeAll()
            tasksToCancel.append(contentsOf: inFlightSlices.values)
            inFlightSlices.removeAll()
            tasksToCancel.append(contentsOf: activeWindowWorkers.values)
            activeWindowWorkers.removeAll()
            pendingWindowSlices.removeAll()
            if let seq = sequentialFallbackTask {
                tasksToCancel.append(seq)
                sequentialFallbackTask = nil
            }
            earlyTask = earlyMetadataTask
            earlyMetadataTask = nil
            shouldClearStatus = didPublishRunningStatus
            didPublishRunningStatus = false
        }

        for w in waitersToFail {
            w.continuation.resume(throwing: CancellationError())
        }
        for t in tasksToCancel {
            t.cancel()
        }
        earlyTask?.cancel()
        persistMetadataIfNeeded(force: true)
        closeFDs()

        let allocated = lock.withLock { isPromoted ? UInt64(0) : intervals.totalCoveredBytes }
        let store = cacheStore
        let tid = trackId
        let acct = accountHash
        let statusCB = onStatusUpdate
        Task {
            if allocated > 0 {
                await store.markSessionInactive(trackId: tid, allocatedBytes: allocated)
            } else {
                await store.markSessionInactive(trackId: tid)
            }
            if shouldClearStatus, let statusCB {
                await statusCB("stream:\(tid)", acct, nil)
            }
        }
    }

    package func attachReader(initialOffset: UInt64) {
        lock.withLock {
            activeReaderCount += 1
            playheadOffset = initialOffset
            lastWorkerError = nil
        }
    }

    package func detachReader() {
        var idleWindowTasks: [Task<Void, Never>] = []
        var shouldClearStatus = false
        var allocated: UInt64?

        lock.withLock {
            activeReaderCount = max(0, activeReaderCount - 1)
            if activeReaderCount == 0 && !isPrefetching {
                pendingWindowSlices.removeAll()
                idleWindowTasks = Array(activeWindowWorkers.values)
                activeWindowWorkers.removeAll()
                if inFlightSlices.isEmpty && sequentialFallbackTask == nil && didPublishRunningStatus {
                    didPublishRunningStatus = false
                    shouldClearStatus = true
                }
                if !isPromoted {
                    allocated = intervals.totalCoveredBytes
                }
            }
        }
        for t in idleWindowTasks {
            t.cancel()
        }
        persistMetadataIfNeeded(force: true)
        if let allocated {
            let store = cacheStore
            let tid = trackId
            Task { await store.markSessionInactive(trackId: tid, allocatedBytes: allocated) }
        }
        if shouldClearStatus, let onStatusUpdate {
            let tid = trackId
            let acct = accountHash
            Task { await onStatusUpdate("stream:\(tid)", acct, nil) }
        }
    }

    package func startNextTrackPrefetch() async {
        let alreadyDone = lock.withLock { () -> Bool in
            if isRevoked || isPromoted { return true }
            if let total = totalSize, total > 0, intervals.isComplete(totalSize: total) {
                return true
            }
            isPrefetching = true
            return false
        }
        if alreadyDone { return }
        defer {
            let stopStatus = lock.withLock { () -> Bool in
                isPrefetching = false
                if activeReaderCount == 0 {
                    pendingWindowSlices.removeAll()
                }
                if activeReaderCount == 0 && inFlightSlices.isEmpty && activeWindowWorkers.isEmpty && sequentialFallbackTask == nil && didPublishRunningStatus {
                    didPublishRunningStatus = false
                    return true
                }
                return false
            }
            persistMetadataIfNeeded(force: true)
            if stopStatus, let onStatusUpdate {
                let tid = trackId
                let acct = accountHash
                Task { await onStatusUpdate("stream:\(tid)", acct, nil) }
            }
        }
        do {
            try await ensureMetadataProbed(priority: .nextTrackPrefetch)
            scheduleSlidingWindowIfNeeded(around: 0, priorityOverride: .nextTrackPrefetch)
            while !Task.isCancelled {
                let busy = lock.withLock {
                    !isRevoked && !isPromoted && (!activeWindowWorkers.isEmpty || !inFlightSlices.isEmpty || sequentialFallbackTask != nil)
                }
                if !busy { break }
                try await Task.sleep(for: .milliseconds(40))
            }
        } catch {
            // Best-effort prefetch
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

    private func writeBytesToStorage(_ data: Data, at offset: UInt64) throws {
        guard !data.isEmpty else { return }
        let useBlockPool = lock.withLock { isOversizedBlockPool }
        if useBlockPool {
            try writeBytesToOversizedPool(data, at: offset)
        } else {
            try withStorageReadLock {
                let fd = lock.withLock { payloadFD }
                guard fd >= 0 else {
                    throw CloudTuneError.storageError("流缓存文件已关闭")
                }
                try data.withUnsafeBytes { rawBuf in
                    guard let base = rawBuf.baseAddress else { return }
                    var rem = rawBuf.count
                    var localOff = 0
                    while rem > 0 {
                        let n = Darwin.pwrite(fd, base.advanced(by: localOff), rem, off_t(offset + UInt64(localOff)))
                        if n < 0 {
                            if errno == EINTR { continue }
                            throw CloudTuneError.storageError("写入流缓存失败 (errno=\(errno))")
                        }
                        if n == 0 {
                            throw CloudTuneError.storageError("写入流缓存返回 0 字节")
                        }
                        localOff += n
                        rem -= n
                    }
                }
            }
        }

        var waitersToWake: [ReaderWaiter] = []
        var shouldFlushMeta = false
        var reserveRequest: (UInt64, Bool)?
        var shouldPromote = false
        var promoteSize: UInt64 = 0
        var triggerEarlyMeta = false

        lock.withLock {
            let wasEmpty = intervals.isEmpty
            intervals.insert(start: offset, length: UInt64(data.count))
            mutationSeq &+= 1
            dirtySidecarBytes += UInt64(data.count)
            if wasEmpty || dirtySidecarBytes >= 65_536 {
                dirtySidecarBytes = 0
                shouldFlushMeta = true
            }
            let covered = intervals.totalCoveredBytes
            if countsTowardQuota && (covered >= lastReservedQuotaBytes + 524_288 || (totalSize != nil && covered == totalSize)) {
                lastReservedQuotaBytes = covered
                reserveRequest = (covered, countsTowardQuota)
            }
            if !isOversizedBlockPool, !isPromoted, !isPromoting, let total = totalSize, total > 0, intervals.isComplete(totalSize: total) {
                shouldPromote = true
                promoteSize = total
            }
            if !earlyMetadataComplete {
                let prefixAvail = intervals.contiguousAvailable(from: 0)
                let targetCap = min(totalSize ?? Self.earlyMetadataMaxBytes, Self.earlyMetadataMaxBytes)
                if prefixAvail >= nextEarlyMetadataThreshold || (prefixAvail >= targetCap && prefixAvail > 0) {
                    triggerEarlyMeta = true
                }
            }
            for (id, waiter) in waiters {
                if intervals.contiguousAvailable(from: waiter.offset) > 0 {
                    waiters.removeValue(forKey: id)
                    waitersToWake.append(waiter)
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
            Task { await self.promoteCompletedPayloadIfReady(expectedSize: promoteSize) }
        }
    }

    private func writeBytesToOversizedPool(_ data: Data, at offset: UInt64) throws {
        var remaining = data[...]
        var cursor = offset
        while !remaining.isEmpty {
            let blockIdx = cursor / Self.oversizedBlockBytes
            let offsetInBlock = cursor % Self.oversizedBlockBytes
            let take = min(remaining.count, Int(Self.oversizedBlockBytes - offsetInBlock))
            let slice = remaining.prefix(take)
            let url = blockFileURL(index: blockIdx)
            let fd = Darwin.open(url.path, O_CREAT | O_RDWR, S_IRUSR | S_IWUSR)
            guard fd >= 0 else {
                throw CloudTuneError.storageError("无法创建大视频滑动分块文件")
            }
            defer { _ = Darwin.close(fd) }
            try slice.withUnsafeBytes { rawBuf in
                guard let base = rawBuf.baseAddress else { return }
                var rem = rawBuf.count
                var localOff = 0
                while rem > 0 {
                    let n = Darwin.pwrite(fd, base.advanced(by: localOff), rem, off_t(offsetInBlock + UInt64(localOff)))
                    if n < 0 {
                        if errno == EINTR { continue }
                        throw CloudTuneError.storageError("写入大视频分块失败")
                    }
                    localOff += n
                    rem -= n
                }
            }
            var evictedBlocks: [UInt64] = []
            lock.withLock {
                blockAccessClock &+= 1
                residentBlockAccessSeq[blockIdx] = blockAccessClock
                if residentBlockAccessSeq.count > Self.oversizedMaxResidentBlocks {
                    let tailBlock = totalSize.map { $0 > 0 ? (($0 - 1) / Self.oversizedBlockBytes) : 0 } ?? 0
                    let currentBlock = playheadOffset / Self.oversizedBlockBytes
                    let candidates = residentBlockAccessSeq
                        .filter { idx, _ in idx != 0 && idx != tailBlock && idx != blockIdx && idx != currentBlock && idx != (currentBlock + 1) }
                        .sorted { a, b in
                            let aBehind = a.key < currentBlock
                            let bBehind = b.key < currentBlock
                            if aBehind != bBehind { return aBehind }
                            return a.value < b.value
                        }
                    for (victimIdx, _) in candidates {
                        if residentBlockAccessSeq.count <= Self.oversizedMaxResidentBlocks { break }
                        residentBlockAccessSeq.removeValue(forKey: victimIdx)
                        evictedBlocks.append(victimIdx)
                    }
                }
                for victim in evictedBlocks {
                    let vStart = victim * Self.oversizedBlockBytes
                    let vEnd = vStart + Self.oversizedBlockBytes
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
            }
            for victim in evictedBlocks {
                try? FileManager.default.removeItem(at: blockFileURL(index: victim))
            }
            cursor += UInt64(take)
            remaining = remaining.dropFirst(take)
        }
    }

    private func readBytesFromStorage(at offset: UInt64, maxLength: Int) throws -> Data {
        guard maxLength > 0 else { return Data() }
        let useBlockPool = lock.withLock { isOversizedBlockPool }
        if useBlockPool {
            let blockIdx = offset / Self.oversizedBlockBytes
            let offsetInBlock = offset % Self.oversizedBlockBytes
            let toRead = min(maxLength, Int(Self.oversizedBlockBytes - offsetInBlock))
            let url = blockFileURL(index: blockIdx)
            let fd = Darwin.open(url.path, O_RDONLY)
            guard fd >= 0 else {
                throw CloudTuneError.storageError("大视频分块读取失败")
            }
            defer { _ = Darwin.close(fd) }
            lock.withLock {
                blockAccessClock &+= 1
                residentBlockAccessSeq[blockIdx] = blockAccessClock
            }
            return try Self.preadBytes(fd: fd, offset: offsetInBlock, length: toRead)
        }

        return try withStorageReadLock {
            let (pfd, cfd, promotedPath) = lock.withLock {
                (payloadFD, promotedFD, promotedURL)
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
            return try Self.preadBytes(fd: activeFD, offset: offset, length: maxLength)
        }
    }

    private static func preadBytes(fd: Int32, offset: UInt64, length: Int) throws -> Data {
        var buf = Data(count: length)
        let n = try buf.withUnsafeMutableBytes { rawBuf -> Int in
            guard let base = rawBuf.baseAddress else { return 0 }
            while true {
                let r = Darwin.pread(fd, base, length, off_t(offset))
                if r < 0 {
                    if errno == EINTR { continue }
                    throw CloudTuneError.storageError("读取缓存会话失败 (errno=\(errno))")
                }
                return r
            }
        }
        if n < length {
            buf.removeSubrange(n..<length)
        }
        return buf
    }

    private func persistMetadataIfNeeded(force: Bool) {
        sidecarLock.withLock {
            let snapshot: (UInt64, MediaCacheSessionMetadata)? = lock.withLock {
                if isPromoted { return nil }
                if !force && mutationSeq <= persistedSeq { return nil }
                if intervals.isEmpty && totalSize == nil { return nil }
                dirtySidecarBytes = 0
                let meta = MediaCacheSessionMetadata(
                    trackId: trackId,
                    fileName: fileName,
                    totalSize: totalSize,
                    supportsRange: supportsRange,
                    validator: validator,
                    lastAccessedMs: Int64(Date().timeIntervalSince1970 * 1000),
                    countsTowardQuota: countsTowardQuota,
                    isOversizedBlockPool: isOversizedBlockPool,
                    intervals: intervals
                )
                return (mutationSeq, meta)
            }
            guard let (seq, meta) = snapshot else { return }
            if let encoded = try? JSONEncoder().encode(meta),
               (try? encoded.write(to: metadataURL, options: .atomic)) != nil {
                lock.withLock {
                    if seq > persistedSeq {
                        persistedSeq = seq
                    }
                }
            }
        }
    }

    private func promoteCompletedPayloadIfReady(expectedSize: UInt64) async {
        let shouldBegin: Bool = lock.withLock {
            guard !isRevoked, !isPromoted, !isPromoting, !isOversizedBlockPool,
                  expectedSize > 0,
                  intervals.isComplete(totalSize: expectedSize),
                  payloadFD >= 0 else {
                return false
            }
            isPromoting = true
            return true
        }
        guard shouldBegin else { return }

        let syncedOK: Bool = withStorageReadLock {
            let fd = lock.withLock { payloadFD }
            guard fd >= 0 else { return false }
            _ = Darwin.ftruncate(fd, off_t(expectedSize))
            _ = Darwin.fsync(fd)
            return true
        }
        guard syncedOK else {
            lock.withLock { isPromoting = false }
            return
        }

        do {
            _ = try await cacheStore.promoteSessionPayloadToCache(
                trackId: trackId,
                stagedPayloadURL: payloadURL,
                destinationURL: cacheDestinationURL,
                sizeBytes: expectedSize,
                limitBytes: cacheLimitBytes
            )
            let readFD = Darwin.open(cacheDestinationURL.path, O_RDONLY)
            withStorageWriteLock {
                let (oldFD, closeExtra) = lock.withLock { () -> (Int32, Bool) in
                    isPromoting = false
                    isPromoted = true
                    promotedURL = cacheDestinationURL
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
            if let onWriteThroughCompleted, !lock.withLock({ isRevoked }) {
                await onWriteThroughCompleted(accountHash, trackId, cacheDestinationURL)
            }
        } catch {
            lock.withLock {
                isPromoting = false
            }
        }
    }

    private func scheduleEarlyMetadataEvaluation() {
        let shouldStart = lock.withLock { () -> Bool in
            guard !earlyMetadataComplete, !isRevoked else { return false }
            pendingEarlyMetadataEval = true
            if earlyMetadataTask != nil {
                return false
            }
            return true
        }
        guard shouldStart else { return }
        let task = Task<Void, Never>.detached(priority: .utility) { [weak self] in
            await self?.runEarlyMetadataLoop()
        }
        lock.withLock {
            earlyMetadataTask = task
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

    package func hasCachedSpan(start: UInt64, endExclusive: UInt64) -> Bool {
        lock.withLock {
            if isPromoted { return true }
            return intervals.contains(start: start, endExclusive: endExclusive)
        }
    }

    package func readCachedImmediate(at offset: UInt64, maxLength: Int) throws -> Data? {
        let avail: UInt64 = lock.withLock {
            if isPromoted, let total = totalSize, offset < total {
                return total - offset
            }
            return intervals.contiguousAvailable(from: offset)
        }
        guard avail > 0 else { return nil }
        let take = Int(min(UInt64(maxLength), avail))
        return try readBytesFromStorage(at: offset, maxLength: take)
    }

    package func applyUpstreamMetadata(
        totalSize newTotal: UInt64?,
        supportsRange newSupportsRange: Bool,
        validator incomingValidator: AssetVersionValidator?
    ) throws {
        var resetStorage = false
        var switchToOversized = false
        lock.withLock {
            if let existingVal = self.validator, let inc = incomingValidator, !existingVal.matches(inc) {
                resetStorage = true
            }
            if let existingTotal = self.totalSize, existingTotal > 0,
               let nt = newTotal, nt > 0,
               existingTotal != nt,
               !intervals.isEmpty {
                resetStorage = true
            }
            if let nt = newTotal, nt > 0 {
                self.totalSize = nt
            }
            if newSupportsRange {
                self.supportsRange = true
            } else if self.supportsRange == nil {
                self.supportsRange = false
            }
            if let inc = incomingValidator {
                self.validator = inc
            }
            let wantOversized = Self.shouldUseOversizedBlockPool(
                fileName: fileName,
                totalSize: self.totalSize,
                cacheLimitBytes: cacheLimitBytes
            )
            if wantOversized && !isOversizedBlockPool {
                isOversizedBlockPool = true
                countsTowardQuota = false
                switchToOversized = true
            }
            if resetStorage {
                intervals = DisjointByteIntervals()
                residentBlockAccessSeq.removeAll()
                eofReachedForUnknownTotal = false
                mutationSeq &+= 1
            }
        }
        if switchToOversized {
            withStorageWriteLock {
                let oldFD = lock.withLock { () -> Int32 in
                    let cur = payloadFD
                    payloadFD = -1
                    return cur
                }
                if oldFD >= 0 { _ = Darwin.close(oldFD) }
            }
            try? FileManager.default.removeItem(at: payloadURL)
            let store = cacheStore
            let tid = trackId
            Task { _ = await store.markSessionActive(trackId: tid, countsTowardQuota: false) }
        } else if resetStorage {
            withStorageWriteLock {
                let fd = lock.withLock { payloadFD }
                if fd >= 0 {
                    _ = Darwin.ftruncate(fd, 0)
                }
            }
        }
    }

    package func recordDirectStreamChunk(_ data: Data, at offset: UInt64) throws {
        try writeBytesToStorage(data, at: offset)
        recordTransferredWindowBytes(UInt64(data.count), currentOffset: offset + UInt64(data.count))
    }

    private func recordTransferredWindowBytes(_ count: UInt64, currentOffset: UInt64) {
        guard count > 0, let onStatusUpdate else { return }
        let payloadToPublish: TransferStatus? = lock.withLock {
            guard !isRevoked else { return nil }
            windowBytesTransferred += count
            let now = ContinuousClock.now
            let elapsed = lastSpeedSampleInstant.duration(to: now)
            let secs = Double(elapsed.components.seconds) + Double(elapsed.components.attoseconds) / 1e18
            guard !didPublishRunningStatus || elapsed >= .milliseconds(200) else {
                return nil
            }
            let instSpeed = secs > 0.02 ? (Double(windowBytesTransferred) / secs) : Double(windowBytesTransferred * 5)
            if emaSpeedBps <= 0 {
                emaSpeedBps = instSpeed
            } else {
                let alpha = 1.0 - Foundation.exp(-max(0.02, secs) / 2.0)
                emaSpeedBps = alpha * instSpeed + (1.0 - alpha) * emaSpeedBps
            }
            didPublishRunningStatus = true
            windowBytesTransferred = 0
            lastSpeedSampleInstant = now
            let covered = isOversizedBlockPool ? min(currentOffset, totalSize ?? currentOffset) : intervals.totalCoveredBytes
            return TransferStatus(
                id: "stream:\(trackId)",
                label: fileName,
                kind: "stream",
                state: "running",
                bytesPerSecond: UInt64(max(0, emaSpeedBps.rounded())),
                transferredBytes: totalSize.map { min(covered, $0) } ?? covered,
                totalBytes: totalSize
            )
        }
        if let payloadToPublish {
            let acct = accountHash
            let tid = trackId
            Task { await onStatusUpdate("stream:\(tid)", acct, payloadToPublish) }
        }
    }

    package func ensureMetadataProbed(priority: TransferPriority = .urgentPlayback) async throws {
        let alreadyKnown = lock.withLock {
            totalSize != nil && supportsRange != nil
        }
        if alreadyKnown { return }

        let ownerKey = "session:\(accountHash):\(trackId)"
        var heldPermit: TransferPriority?
        defer {
            if let p = heldPermit {
                Task { await semaphore.release(priority: p) }
            }
        }
        let opened = try await openUpstreamWithRefresh(
            rangeHeader: "bytes=0-0",
            priority: priority,
            ownerKey: ownerKey,
            heldPermit: &heldPermit
        )
        if opened.statusCode == 206 {
            let cr = RangeHeaderValidator.parseContentRange(opened.headers["content-range"])
            guard let cr, cr.start == 0 else {
                throw CloudTuneError.protocolError("上游 206 Content-Range 头无效")
            }
            try applyUpstreamMetadata(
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
            if !probeByte.isEmpty {
                try? writeBytesToStorage(probeByte, at: 0)
            }
        } else if opened.statusCode == 200 {
            try applyUpstreamMetadata(
                totalSize: opened.totalSize,
                supportsRange: opened.supportsRange,
                validator: opened.validator
            )
        } else {
            throw CloudTuneError.httpStatus(opened.statusCode, "探测媒体流失败")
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
            let checkState = lock.withLock { () -> (revoked: Bool, total: UInt64?, avail: UInt64, err: Error?, supports: Bool?, eofUnknown: Bool) in
                playheadOffset = offset
                let avail: UInt64
                if isPromoted, let t = totalSize, offset < t {
                    avail = t - offset
                } else {
                    avail = intervals.contiguousAvailable(from: offset)
                }
                return (isRevoked, totalSize, avail, lastWorkerError, supportsRange, eofReachedForUnknownTotal)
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
                let chunk = try readBytesFromStorage(at: offset, maxLength: toRead)
                if checkState.supports == true {
                    scheduleSlidingWindowIfNeeded(around: offset + UInt64(chunk.count))
                }
                return chunk
            }
            if checkState.eofUnknown {
                return Data()
            }
            if let err = checkState.err {
                let noActiveWorkers = lock.withLock {
                    inFlightSlices.isEmpty && activeWindowWorkers.isEmpty && sequentialFallbackTask == nil
                }
                if noActiveWorkers {
                    lock.withLock { lastWorkerError = nil }
                    throw err
                }
            }

            if checkState.supports == false {
                ensureSequentialFallbackRunning(from: offset)
            } else {
                scheduleUrgentSliceIfNeeded(at: offset)
                scheduleSlidingWindowIfNeeded(around: offset)
            }

            let waiterID = UUID()
            try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
                    var immediateResume: Result<Void, Error>?
                    lock.withLock {
                        if isRevoked {
                            immediateResume = .failure(CancellationError())
                            return
                        }
                        if isPromoted || intervals.contiguousAvailable(from: offset) > 0 || eofReachedForUnknownTotal {
                            immediateResume = .success(())
                            return
                        }
                        if let total = totalSize, total > 0, offset >= total {
                            immediateResume = .success(())
                            return
                        }
                        if let err = lastWorkerError,
                           inFlightSlices.isEmpty && activeWindowWorkers.isEmpty && sequentialFallbackTask == nil {
                            lastWorkerError = nil
                            immediateResume = .failure(err)
                            return
                        }
                        waiters[waiterID] = ReaderWaiter(id: waiterID, offset: offset, continuation: cont)
                    }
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

    private func scheduleUrgentSliceIfNeeded(at offset: UInt64) {
        var sliceToSpawn: ByteInterval?
        lock.withLock {
            guard !isRevoked, !isPromoted, supportsRange != false else { return }
            if intervals.contiguousAvailable(from: offset) > 0 { return }
            let total = totalSize ?? UInt64.max
            guard offset < total else { return }
            let rawEnd = min(total, offset + Self.urgentSliceBytes)
            let missing = intervals.missingRanges(in: offset, endExclusive: rawEnd)
            guard let firstMissing = missing.first else { return }
            let alreadyCoveredByInFlight = inFlightSlices.keys.contains {
                $0.start <= firstMissing.start && $0.endExclusive > firstMissing.start
            }
            if alreadyCoveredByInFlight { return }
            pendingWindowSlices.removeAll {
                $0.start >= firstMissing.start && $0.endExclusive <= firstMissing.endExclusive
            }
            sliceToSpawn = firstMissing
            let dummy = Task<Void, Never> {}
            inFlightSlices[firstMissing] = dummy
        }
        guard let slice = sliceToSpawn else { return }
        let ownerKey = "session:\(accountHash):\(trackId)"
        let task = Task<Void, Never> { [weak self] in
            await self?.runRangeSlice(slice, priority: .urgentPlayback, ownerKey: ownerKey)
        }
        lock.withLock {
            if isRevoked {
                inFlightSlices.removeValue(forKey: slice)
                task.cancel()
            } else {
                inFlightSlices[slice] = task
            }
        }
    }

    private func scheduleSlidingWindowIfNeeded(
        around cursor: UInt64,
        priorityOverride: TransferPriority? = nil
    ) {
        var workersToStart: [(Int, TransferPriority)] = []
        var tailUrgentSlice: ByteInterval?

        lock.withLock {
            guard !isRevoked, !isPromoted, supportsRange == true else { return }
            guard let total = totalSize, total >= Self.multiConnectionThresholdBytes else { return }
            guard activeReaderCount > 0 || isPrefetching else { return }

            if !tailWarmupScheduled && Self.isSeekTableTailContainer(fileName) && total >= 2 * Self.windowSliceBytes {
                tailWarmupScheduled = true
                let tailStart = total > Self.seekTailWarmupBytes ? (total - Self.seekTailWarmupBytes) : 0
                if !intervals.contains(start: tailStart, endExclusive: total) {
                    let missingTail = intervals.missingRanges(in: tailStart, endExclusive: total)
                    if let lastSpan = missingTail.last {
                        let covered = inFlightSlices.keys.contains {
                            $0.start <= lastSpan.start && $0.endExclusive >= lastSpan.endExclusive
                        }
                        if !covered {
                            tailUrgentSlice = lastSpan
                            inFlightSlices[lastSpan] = Task<Void, Never> {}
                        }
                    }
                }
            }

            let baseWindow = Cloud189Protocol.isVideoFile(fileName) ? Self.videoWindowBytes : Self.audioWindowBytes
            var windowEnd = min(total, cursor + baseWindow)
            if !isOversizedBlockPool && total > windowEnd && (total - windowEnd) <= Self.tailExtendThresholdBytes {
                windowEnd = total
            }
            guard windowEnd > cursor else { return }

            var effectiveCovered = intervals
            for inflightSpan in inFlightSlices.keys {
                effectiveCovered.insert(start: inflightSpan.start, endExclusive: inflightSpan.endExclusive)
            }
            let missing = effectiveCovered.missingRanges(in: cursor, endExclusive: windowEnd)
            var desiredSlices: [ByteInterval] = []
            for span in missing {
                var pos = span.start
                while pos < span.endExclusive {
                    let gridEnd = ((pos / Self.windowSliceBytes) + 1) * Self.windowSliceBytes
                    let nextEnd = min(span.endExclusive, max(pos + 1, gridEnd))
                    desiredSlices.append(ByteInterval(start: pos, endExclusive: nextEnd))
                    pos = nextEnd
                }
            }
            pendingWindowSlices = desiredSlices

            let nonWindowInFlight = max(0, inFlightSlices.count - activeWindowWorkers.count)
            let maxWorkers = max(0, min(cacheThreads, AccountSettings.maxCacheThreads) - nonWindowInFlight)
            let effectivePriority: TransferPriority = priorityOverride
                ?? (activeReaderCount > 0 ? .activeStreamWindow : .nextTrackPrefetch)
            while activeWindowWorkers.count < maxWorkers && !pendingWindowSlices.isEmpty {
                nextWindowWorkerID &+= 1
                let wid = nextWindowWorkerID
                activeWindowWorkers[wid] = Task<Void, Never> {}
                workersToStart.append((wid, effectivePriority))
            }
        }

        let ownerKey = "session:\(accountHash):\(trackId)"
        if let tailSlice = tailUrgentSlice {
            let tailTask = Task<Void, Never> { [weak self] in
                await self?.runRangeSlice(tailSlice, priority: .urgentPlayback, ownerKey: ownerKey)
            }
            lock.withLock {
                if isRevoked {
                    inFlightSlices.removeValue(forKey: tailSlice)
                    tailTask.cancel()
                } else {
                    inFlightSlices[tailSlice] = tailTask
                }
            }
        }

        for (wid, prio) in workersToStart {
            let workerTask = Task<Void, Never> { [weak self] in
                await self?.runWindowWorkerLoop(workerID: wid, defaultPriority: prio, ownerKey: ownerKey)
            }
            lock.withLock {
                if isRevoked {
                    activeWindowWorkers.removeValue(forKey: wid)
                    workerTask.cancel()
                } else {
                    activeWindowWorkers[wid] = workerTask
                }
            }
        }
    }

    private func runWindowWorkerLoop(
        workerID: Int,
        defaultPriority: TransferPriority,
        ownerKey: String
    ) async {
        defer {
            var shouldClearStatus = false
            lock.withLock {
                activeWindowWorkers.removeValue(forKey: workerID)
                if activeReaderCount == 0 && !isPrefetching && activeWindowWorkers.isEmpty && inFlightSlices.isEmpty && sequentialFallbackTask == nil && didPublishRunningStatus {
                    didPublishRunningStatus = false
                    shouldClearStatus = true
                }
            }
            if shouldClearStatus, let onStatusUpdate {
                let tid = trackId
                let acct = accountHash
                Task { await onStatusUpdate("stream:\(tid)", acct, nil) }
            }
        }

        while !Task.isCancelled {
            let claimed: (ByteInterval, TransferPriority)? = lock.withLock {
                guard !isRevoked, !isPromoted, supportsRange == true else { return nil }
                guard activeReaderCount > 0 || isPrefetching else {
                    pendingWindowSlices.removeAll()
                    return nil
                }
                while !pendingWindowSlices.isEmpty {
                    let next = pendingWindowSlices.removeFirst()
                    if intervals.contains(start: next.start, endExclusive: next.endExclusive) {
                        continue
                    }
                    let prio: TransferPriority = activeReaderCount > 0 ? .activeStreamWindow : defaultPriority
                    inFlightSlices[next] = activeWindowWorkers[workerID]
                    return (next, prio)
                }
                return nil
            }
            guard let (slice, prio) = claimed else { break }
            await runRangeSlice(slice, priority: prio, ownerKey: ownerKey, removeFromInFlightOnExit: true)
            lock.withLock {
                if activeReaderCount > 0 {
                    // Refresh window if playhead moved forward while this slice ran
                }
            }
            if lock.withLock({ activeReaderCount > 0 }) {
                scheduleSlidingWindowIfNeeded(around: lock.withLock { playheadOffset })
            }
        }
    }

    private func runRangeSlice(
        _ slice: ByteInterval,
        priority: TransferPriority,
        ownerKey: String,
        removeFromInFlightOnExit: Bool = true
    ) async {
        defer {
            if removeFromInFlightOnExit {
                var waitersToWake: [ReaderWaiter] = []
                var clearStatus = false
                var refreshWindowHead: UInt64?
                lock.withLock {
                    inFlightSlices.removeValue(forKey: slice)
                    if priority == .urgentPlayback, !isRevoked, !isPromoted, supportsRange == true, (activeReaderCount > 0 || isPrefetching) {
                        refreshWindowHead = playheadOffset
                    }
                    if inFlightSlices.isEmpty && activeWindowWorkers.isEmpty && sequentialFallbackTask == nil {
                        if lastWorkerError != nil {
                            waitersToWake = Array(waiters.values)
                            waiters.removeAll()
                        }
                        if activeReaderCount == 0 && !isPrefetching && didPublishRunningStatus {
                            didPublishRunningStatus = false
                            clearStatus = true
                        }
                    }
                }
                if let head = refreshWindowHead {
                    scheduleSlidingWindowIfNeeded(around: head)
                }
                if !waitersToWake.isEmpty, let err = lock.withLock({ lastWorkerError }) {
                    for w in waitersToWake {
                        w.continuation.resume(throwing: err)
                    }
                }
                if clearStatus, let onStatusUpdate {
                    let tid = trackId
                    let acct = accountHash
                    Task { await onStatusUpdate("stream:\(tid)", acct, nil) }
                }
            }
        }

        var cursor = slice.start
        let targetEndExclusive = slice.endExclusive
        var attempt = 0

        while cursor < targetEndExclusive && !Task.isCancelled {
            let skipAvail = lock.withLock { () -> UInt64? in
                if isRevoked || isPromoted { return nil }
                return intervals.contiguousAvailable(from: cursor)
            }
            guard let avail = skipAvail else { return }
            if avail > 0 {
                cursor = min(targetEndExclusive, cursor + avail)
                if cursor >= targetEndExclusive { return }
            }

            let knownTotal = lock.withLock { totalSize }
            let rangeSpec: String
            if let knownTotal, knownTotal > 0 {
                let endInclusive = min(targetEndExclusive, knownTotal) - 1
                if cursor > endInclusive { return }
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
                        try applyUpstreamMetadata(
                            totalSize: opened.totalSize,
                            supportsRange: false,
                            validator: opened.validator
                        )
                        var seqOffset: UInt64 = 0
                        var stoppedEarly = false
                        for try await chunk in opened.chunks {
                            try Task.checkCancellation()
                            if lock.withLock({ isRevoked }) {
                                stoppedEarly = true
                                break
                            }
                            guard !chunk.isEmpty else { continue }
                            try recordDirectStreamChunk(chunk, at: seqOffset)
                            seqOffset += UInt64(chunk.count)
                        }
                        await releaseHeldPermit()
                        if !stoppedEarly && !Task.isCancelled {
                            await finalizeUnknownLengthStreamAtEOF(finalBytes: seqOffset)
                        }
                        return
                    }

                    try RangeHeaderValidator.validateResumeResponse(
                        expectedStartOffset: cursor,
                        statusCode: opened.statusCode,
                        contentRangeHeader: opened.headers["content-range"]
                    )
                    let parsedCR = RangeHeaderValidator.parseContentRange(opened.headers["content-range"])
                    try applyUpstreamMetadata(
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
                        try recordDirectStreamChunk(sliceData, at: cursor)
                        let written = UInt64(sliceData.count)
                        cursor += written
                        bytesReadThisOpen += written
                        attempt = 0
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
            } catch {
                attempt += 1
                if attempt > 4 {
                    lock.withLock { lastWorkerError = error }
                    return
                }
                try? await Task.sleep(for: .milliseconds(50 * attempt))
            }
        }
    }

    private func ensureSequentialFallbackRunning(from targetOffset: UInt64) {
        let shouldStart = lock.withLock { () -> Bool in
            guard !isRevoked, !isPromoted, sequentialFallbackTask == nil else { return false }
            let dummy = Task<Void, Never> {}
            sequentialFallbackTask = dummy
            return true
        }
        guard shouldStart else { return }
        let ownerKey = "session:\(accountHash):\(trackId)"
        let task = Task<Void, Never> { [weak self] in
            await self?.runSequentialFallback(targetOffset: targetOffset, ownerKey: ownerKey)
        }
        lock.withLock {
            if isRevoked {
                sequentialFallbackTask = nil
                task.cancel()
            } else {
                sequentialFallbackTask = task
            }
        }
    }

    private func runSequentialFallback(targetOffset: UInt64, ownerKey: String) async {
        defer {
            var waitersToFail: [ReaderWaiter] = []
            lock.withLock {
                sequentialFallbackTask = nil
                if lastWorkerError != nil {
                    waitersToFail = Array(waiters.values)
                    waiters.removeAll()
                }
            }
            if !waitersToFail.isEmpty, let err = lock.withLock({ lastWorkerError }) {
                for w in waitersToFail {
                    w.continuation.resume(throwing: err)
                }
            }
        }

        var heldPermit: TransferPriority?
        defer {
            if let p = heldPermit {
                Task { await semaphore.release(priority: p) }
            }
        }
        do {
            let opened = try await openUpstreamWithRefresh(
                rangeHeader: nil,
                priority: .urgentPlayback,
                ownerKey: ownerKey,
                heldPermit: &heldPermit
            )
            guard (200..<300).contains(opened.statusCode) else {
                throw CloudTuneError.httpStatus(opened.statusCode, "顺序回退媒体流响应失败")
            }
            try applyUpstreamMetadata(
                totalSize: opened.totalSize,
                supportsRange: opened.supportsRange,
                validator: opened.validator
            )
            var seqCursor: UInt64 = 0
            var stoppedEarly = false
            for try await chunk in opened.chunks {
                try Task.checkCancellation()
                if lock.withLock({ isRevoked }) {
                    stoppedEarly = true
                    break
                }
                guard !chunk.isEmpty else { continue }
                try recordDirectStreamChunk(chunk, at: seqCursor)
                seqCursor += UInt64(chunk.count)
            }
            if !stoppedEarly && !Task.isCancelled {
                await finalizeUnknownLengthStreamAtEOF(finalBytes: seqCursor)
            }
        } catch is CancellationError {
            return
        } catch {
            lock.withLock { lastWorkerError = error }
        }
    }

    private func finalizeUnknownLengthStreamAtEOF(finalBytes: UInt64) async {
        var eofWaiters: [ReaderWaiter] = []
        var promoteTarget: UInt64?
        lock.withLock {
            guard !isRevoked else { return }
            if totalSize == nil {
                if finalBytes > 0 {
                    totalSize = finalBytes
                    promoteTarget = finalBytes
                } else {
                    eofReachedForUnknownTotal = true
                }
            } else if let known = totalSize, known > 0, finalBytes >= known {
                promoteTarget = known
            }
            for (id, waiter) in waiters where waiter.offset >= finalBytes {
                waiters.removeValue(forKey: id)
                eofWaiters.append(waiter)
            }
        }
        for w in eofWaiters {
            w.continuation.resume(returning: ())
        }
        if let promoteTarget, promoteTarget > 0 {
            await promoteCompletedPayloadIfReady(expectedSize: promoteTarget)
        }
    }

    package func openUpstreamWithRefresh(
        rangeHeader: String?,
        priority: TransferPriority,
        ownerKey: String,
        heldPermit: inout TransferPriority?
    ) async throws -> OpenedUpstreamStream {
        var currentURL = lock.withLock { remoteURL }
        if heldPermit == nil {
            heldPermit = try await semaphore.acquire(priority: priority, ownerKey: ownerKey)
        }
        let initial = try await fetcher.openUpstream(url: currentURL, rangeHeader: rangeHeader)

        if [403, 404, 410].contains(initial.statusCode), urlRefresher != nil {
            // Release transfer permit BEFORE awaiting single-flight URL refresh to prevent multi-slice deadlock!
            if let p = heldPermit {
                heldPermit = nil
                await semaphore.release(priority: p)
            }
            let refreshed = try await refreshRemoteURLSingleFlight(failedURL: currentURL)
            currentURL = refreshed
            heldPermit = try await semaphore.acquire(priority: priority, ownerKey: ownerKey)
            let reopened = try await fetcher.openUpstream(url: refreshed, rangeHeader: rangeHeader)
            if (200..<300).contains(reopened.statusCode), reopened.finalURL != currentURL {
                lock.withLock { remoteURL = reopened.finalURL }
                await onEdgeURLResolved?(trackId, reopened.finalURL)
            }
            return reopened
        }

        if (200..<300).contains(initial.statusCode), initial.finalURL != currentURL {
            lock.withLock { remoteURL = initial.finalURL }
            await onEdgeURLResolved?(trackId, initial.finalURL)
        }
        return initial
    }

    private func refreshRemoteURLSingleFlight(failedURL: URL) async throws -> URL {
        guard let refresher = urlRefresher else { return failedURL }
        let joinOrSpawn: (existing: Task<URL, Error>?, quickCached: URL?) = lock.withLock {
            if remoteURL != failedURL {
                return (nil, remoteURL)
            }
            if let active = inFlightRefreshTask, active.failedURL == failedURL {
                return (active.task, nil)
            }
            return (nil, nil)
        }
        if let quick = joinOrSpawn.quickCached {
            return quick
        }
        if let existing = joinOrSpawn.existing {
            return try await existing.value
        }

        let tid = trackId
        let refreshTask = Task<URL, Error> {
            try await refresher(tid, failedURL)
        }
        let actualTask: Task<URL, Error> = lock.withLock {
            if let raced = inFlightRefreshTask, raced.failedURL == failedURL {
                refreshTask.cancel()
                return raced.task
            }
            inFlightRefreshTask = (failedURL, refreshTask)
            return refreshTask
        }
        do {
            let fresh = try await actualTask.value
            lock.withLock {
                if inFlightRefreshTask?.failedURL == failedURL {
                    inFlightRefreshTask = nil
                }
                remoteURL = fresh
            }
            return fresh
        } catch {
            lock.withLock {
                if inFlightRefreshTask?.failedURL == failedURL {
                    inFlightRefreshTask = nil
                }
            }
            throw error
        }
    }
}
