import Darwin
import Foundation

package struct StagedDownloadManifest: Codable, Equatable, Sendable {
    package static let currentSchemaVersion = 2

    package var schemaVersion: Int
    package var taskId: String
    package var accountHash: String
    package var trackId: String
    package var fileName: String
    package var relativeExportSubpath: String
    package var totalSize: UInt64
    package var partCount: Int
    package var state: String
    package var exportBookmarkData: Data? = nil
    package var completedIntervals: DisjointByteIntervals

    private enum CodingKeys: String, CodingKey {
        case schemaVersion
        case taskId
        case accountId
        case accountHash
        case trackId
        case fileName
        case relativeExportSubpath
        case totalSize
        case partCount
        case state
        case exportBookmarkData
        case completedIntervals
    }

    package init(
        schemaVersion: Int = StagedDownloadManifest.currentSchemaVersion,
        taskId: String,
        accountHash: String,
        trackId: String,
        fileName: String,
        relativeExportSubpath: String,
        totalSize: UInt64,
        partCount: Int,
        state: String,
        exportBookmarkData: Data? = nil,
        completedIntervals: DisjointByteIntervals = DisjointByteIntervals()
    ) {
        self.schemaVersion = schemaVersion
        self.taskId = taskId
        self.accountHash = accountHash
        self.trackId = trackId
        self.fileName = fileName
        self.relativeExportSubpath = relativeExportSubpath
        self.totalSize = totalSize
        self.partCount = partCount
        self.state = state
        self.exportBookmarkData = exportBookmarkData
        self.completedIntervals = completedIntervals
    }

    package init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.schemaVersion = try c.decodeIfPresent(Int.self, forKey: .schemaVersion) ?? 1
        self.taskId = try c.decode(String.self, forKey: .taskId)
        if let hash = try c.decodeIfPresent(String.self, forKey: .accountHash), !hash.isEmpty {
            self.accountHash = hash
        } else if let legacyAccountId = try c.decodeIfPresent(String.self, forKey: .accountId), !legacyAccountId.isEmpty {
            self.accountHash = Cloud189Protocol.accountBucketHash(for: legacyAccountId)
        } else {
            self.accountHash = ""
        }
        self.trackId = try c.decode(String.self, forKey: .trackId)
        self.fileName = try c.decode(String.self, forKey: .fileName)
        self.relativeExportSubpath = try c.decodeIfPresent(String.self, forKey: .relativeExportSubpath) ?? self.fileName
        self.totalSize = try c.decodeIfPresent(UInt64.self, forKey: .totalSize) ?? 0
        self.partCount = max(1, try c.decodeIfPresent(Int.self, forKey: .partCount) ?? 1)
        self.state = try c.decodeIfPresent(String.self, forKey: .state) ?? "paused"
        self.exportBookmarkData = try c.decodeIfPresent(Data.self, forKey: .exportBookmarkData)
        self.completedIntervals = (try? c.decodeIfPresent(DisjointByteIntervals.self, forKey: .completedIntervals)) ?? DisjointByteIntervals()
    }

    package func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(schemaVersion, forKey: .schemaVersion)
        try c.encode(taskId, forKey: .taskId)
        if !accountHash.isEmpty {
            try c.encode(accountHash, forKey: .accountHash)
        }
        try c.encode(trackId, forKey: .trackId)
        try c.encode(fileName, forKey: .fileName)
        try c.encode(relativeExportSubpath, forKey: .relativeExportSubpath)
        try c.encode(totalSize, forKey: .totalSize)
        try c.encode(partCount, forKey: .partCount)
        try c.encode(state, forKey: .state)
        try c.encodeIfPresent(exportBookmarkData, forKey: .exportBookmarkData)
        if !completedIntervals.isEmpty {
            try c.encode(completedIntervals, forKey: .completedIntervals)
        }
    }
}

private final class PositionedStagingFile: @unchecked Sendable {
    private let lock = NSLock()
    private let sidecarLock = NSLock()
    private var fd: Int32
    let fileURL: URL
    private let intervalsSidecarURL: URL?
    private var completedIntervals: DisjointByteIntervals
    private var dirtyBytesSincePersist: UInt64 = 0
    private var mutationSeq: UInt64 = 0
    private var persistedSeq: UInt64 = 0

    init(
        fileURL: URL,
        intervalsSidecarURL: URL?,
        initialIntervals: DisjointByteIntervals = DisjointByteIntervals()
    ) throws {
        let fm = FileManager.default
        try fm.createDirectory(at: fileURL.deletingLastPathComponent(), withIntermediateDirectories: true)
        let openedFD = Darwin.open(fileURL.path, O_CREAT | O_RDWR, S_IRUSR | S_IWUSR)
        guard openedFD >= 0 else {
            throw CloudTuneError.storageError("无法创建或打开暂存文件：\(fileURL.lastPathComponent)")
        }
        self.fd = openedFD
        self.fileURL = fileURL
        self.intervalsSidecarURL = intervalsSidecarURL

        var resolvedIntervals = initialIntervals
        if let sidecar = intervalsSidecarURL,
           let raw = try? Data(contentsOf: sidecar),
           let decoded = try? JSONDecoder().decode(DisjointByteIntervals.self, from: raw) {
            for span in decoded.intervals {
                resolvedIntervals.insert(start: span.start, endExclusive: span.endExclusive)
            }
        }
        var st = stat()
        let diskBytes: UInt64 = (Darwin.fstat(openedFD, &st) == 0 && st.st_size > 0) ? UInt64(st.st_size) : 0
        if diskBytes == 0 {
            resolvedIntervals = DisjointByteIntervals()
        } else {
            resolvedIntervals.clamp(to: diskBytes)
        }
        self.completedIntervals = resolvedIntervals
    }

    deinit {
        closeAndFlushSidecar(syncData: false)
    }

    var currentIntervals: DisjointByteIntervals {
        lock.withLock { completedIntervals }
    }

    func writePositioned(_ data: Data, at offset: UInt64) throws {
        guard !data.isEmpty else { return }
        let writtenCount: Int = try data.withUnsafeBytes { rawBuf in
            guard let base = rawBuf.baseAddress else { return 0 }
            var remaining = rawBuf.count
            var localOff = 0
            while remaining > 0 {
                let n = Darwin.pwrite(fd, base.advanced(by: localOff), remaining, off_t(offset + UInt64(localOff)))
                if n < 0 {
                    if errno == EINTR { continue }
                    throw CloudTuneError.storageError("定位写入暂存文件失败 (errno=\(errno))")
                }
                if n == 0 {
                    throw CloudTuneError.storageError("定位写入暂存文件返回 0 字节")
                }
                localOff += n
                remaining -= n
            }
            return localOff
        }
        var shouldPersist = false
        lock.withLock {
            let wasEmpty = completedIntervals.isEmpty
            completedIntervals.insert(start: offset, length: UInt64(writtenCount))
            mutationSeq &+= 1
            dirtyBytesSincePersist += UInt64(writtenCount)
            if intervalsSidecarURL != nil && (wasEmpty || dirtyBytesSincePersist >= 32_768) {
                dirtyBytesSincePersist = 0
                shouldPersist = true
            }
        }
        if shouldPersist {
            persistLatestSidecar()
        }
    }

    private func persistLatestSidecar() {
        guard let sidecar = intervalsSidecarURL else { return }
        sidecarLock.withLock {
            let candidate = lock.withLock { () -> (UInt64, DisjointByteIntervals)? in
                guard mutationSeq > persistedSeq else { return nil }
                dirtyBytesSincePersist = 0
                return (mutationSeq, completedIntervals)
            }
            guard let (seq, snapshot) = candidate else { return }
            if let encoded = try? JSONEncoder().encode(snapshot),
               (try? encoded.write(to: sidecar, options: .atomic)) != nil {
                lock.withLock {
                    if seq > persistedSeq {
                        persistedSeq = seq
                    }
                }
            }
        }
    }

    func flushSidecarNow() {
        persistLatestSidecar()
    }

    func syncAndClose(expectedTotalBytes: UInt64?) throws {
        let currentFD = lock.withLock { () -> Int32 in
            let current = fd
            fd = -1
            dirtyBytesSincePersist = 0
            return current
        }
        guard currentFD >= 0 else { return }
        if let expectedTotalBytes, expectedTotalBytes > 0 {
            _ = Darwin.ftruncate(currentFD, off_t(expectedTotalBytes))
        }
        _ = Darwin.fsync(currentFD)
        _ = Darwin.close(currentFD)
    }

    func closeAndFlushSidecar(syncData: Bool) {
        let currentFD = lock.withLock { () -> Int32 in
            let current = fd
            fd = -1
            return current
        }
        persistLatestSidecar()
        if currentFD >= 0 {
            if syncData { _ = Darwin.fsync(currentFD) }
            _ = Darwin.close(currentFD)
        }
    }
}

private final class DynamicLeaseCoordinator: @unchecked Sendable {
    enum LeaseClaimOutcome {
        case claimed(ByteInterval)
        case waitForCooldown(Duration)
        case exhausted
    }

    private static let minSplitRemainingBytes: UInt64 = 1_048_576
    private static let splitCooldownDuration: Duration = .milliseconds(250)
    private static let maxSplitsPerTask: Int = 32

    private struct ActiveWorkerLease {
        var cursor: UInt64
        var endExclusive: UInt64
        var lastSplitInstant: ContinuousClock.Instant
    }

    private let lock = NSLock()
    private var pendingLeases: [ByteInterval]
    private var activeWorkers: [Int: ActiveWorkerLease] = [:]
    private var splitCount: Int = 0

    init(missingRanges: [ByteInterval], leaseSize: UInt64) {
        let step = max(65_536, leaseSize)
        var sliced: [ByteInterval] = []
        for range in missingRanges where range.endExclusive > range.start {
            var cursor = range.start
            while cursor < range.endExclusive {
                let gridNext = ((cursor / step) + 1) * step
                let nextEnd = min(range.endExclusive, max(cursor + 1, gridNext))
                sliced.append(ByteInterval(start: cursor, endExclusive: nextEnd))
                cursor = nextEnd
            }
        }
        self.pendingLeases = sliced
    }

    func hasPendingLeases() -> Bool {
        lock.withLock { !pendingLeases.isEmpty }
    }

    func claimNextLease(workerID: Int, allowStealing: Bool) -> LeaseClaimOutcome {
        lock.withLock {
            activeWorkers.removeValue(forKey: workerID)
            if !pendingLeases.isEmpty {
                let next = pendingLeases.removeFirst()
                activeWorkers[workerID] = ActiveWorkerLease(
                    cursor: next.start,
                    endExclusive: next.endExclusive,
                    lastSplitInstant: .now
                )
                return .claimed(next)
            }

            guard allowStealing, splitCount < Self.maxSplitsPerTask else {
                return .exhausted
            }
            let now = ContinuousClock.now
            var candidateWorker: Int?
            var largestRemaining: UInt64 = 0
            var shortestCooldownRemaining: Duration?
            for (otherID, state) in activeWorkers where state.endExclusive > state.cursor {
                let rem = state.endExclusive - state.cursor
                guard rem >= Self.minSplitRemainingBytes else { continue }
                let elapsed = state.lastSplitInstant.duration(to: now)
                if elapsed < Self.splitCooldownDuration {
                    let waitRem = Self.splitCooldownDuration - elapsed
                    if let curMin = shortestCooldownRemaining {
                        if waitRem < curMin { shortestCooldownRemaining = waitRem }
                    } else {
                        shortestCooldownRemaining = waitRem
                    }
                    continue
                }
                if rem > largestRemaining {
                    largestRemaining = rem
                    candidateWorker = otherID
                }
            }
            guard let targetID = candidateWorker, var victim = activeWorkers[targetID] else {
                if let waitDur = shortestCooldownRemaining {
                    return .waitForCooldown(max(.milliseconds(10), waitDur))
                }
                return .exhausted
            }
            let remaining = victim.endExclusive - victim.cursor
            let midpoint = victim.cursor + (remaining / 2)
            guard midpoint > victim.cursor, midpoint < victim.endExclusive else {
                return .exhausted
            }
            let stolen = ByteInterval(start: midpoint, endExclusive: victim.endExclusive)
            victim.endExclusive = midpoint
            victim.lastSplitInstant = now
            activeWorkers[targetID] = victim
            splitCount += 1

            activeWorkers[workerID] = ActiveWorkerLease(
                cursor: stolen.start,
                endExclusive: stolen.endExclusive,
                lastSplitInstant: now
            )
            return .claimed(stolen)
        }
    }

    func advanceAndReadLimit(workerID: Int, newCursor: UInt64) -> UInt64 {
        lock.withLock {
            guard var state = activeWorkers[workerID] else {
                return newCursor
            }
            state.cursor = min(newCursor, state.endExclusive)
            activeWorkers[workerID] = state
            return state.endExclusive
        }
    }

    func currentEndExclusive(workerID: Int, fallback: UInt64) -> UInt64 {
        lock.withLock {
            activeWorkers[workerID]?.endExclusive ?? fallback
        }
    }

    func requeueUnfinished(workerID: Int, from offset: UInt64, fallbackEnd: UInt64) {
        lock.withLock {
            let end = activeWorkers[workerID]?.endExclusive ?? fallbackEnd
            activeWorkers.removeValue(forKey: workerID)
            if end > offset {
                pendingLeases.insert(ByteInterval(start: offset, endExclusive: end), at: 0)
            }
        }
    }

    func finishLease(workerID: Int) {
        _ = lock.withLock {
            activeWorkers.removeValue(forKey: workerID)
        }
    }
}

private final class ActiveTaskCancellationBag: @unchecked Sendable {
    private let lock = NSLock()
    private var cancellers: [UUID: @Sendable () -> Void] = [:]

    func register(_ cancel: @escaping @Sendable () -> Void) -> UUID {
        let id = UUID()
        lock.withLock {
            cancellers[id] = cancel
        }
        return id
    }

    func unregister(_ id: UUID) {
        _ = lock.withLock {
            cancellers.removeValue(forKey: id)
        }
    }

    func cancelAll() {
        let active = lock.withLock { () -> [@Sendable () -> Void] in
            let all = Array(cancellers.values)
            cancellers.removeAll()
            return all
        }
        for cancel in active {
            cancel()
        }
    }
}

package actor TransferEngine {
    private struct InFlightCacheDownload {
        let workerID: UUID
        let cacheKey: String
        let statusId: String
        let accountHash: String?
        var waiterIDs: Set<UUID>
        let task: Task<URL, Error>
    }

    private static let maxConcurrentExportJobs = 3
    private static let emaTauSeconds: Double = 2.0
    private static let minSampleWindow: Duration = .milliseconds(200)

    private struct PendingExportWork {
        let taskId: String
        let accountHash: String
        let accountKey: String
        let explicitDirectoryURL: URL?
        let accountStore: AccountScopedStore
    }

    private struct TaskSpeedSample {
        var monotonicBytes: UInt64
        var lastSampleBytes: UInt64
        var lastSampleInstant: ContinuousClock.Instant
        var emaBytesPerSecond: Double
        var bytesPerSecond: UInt64
    }

    private let semaphore: GlobalTransferSemaphore
    private let fetcher: UpstreamStreamFetcher
    private let urlResolver: @Sendable (String) async throws -> URL
    private let urlRefresher: (@Sendable (String, URL?) async throws -> URL)?
    private let edgeURLRecorder: (@Sendable (String, URL) async -> Void)?
    private let cachedFileResolver: (@Sendable (String, String) async -> URL?)?
    private let retryBaseDelayMs: Int
    private nonisolated let cancellationBag = ActiveTaskCancellationBag()
    private var statuses: [String: TransferStatus] = [:]
    private var statusAccountHashes: [String: String] = [:]
    private var manifests: [String: StagedDownloadManifest] = [:]
    private var manifestAccountKeys: [String: String] = [:]
    private var cancelEpochs: [String: UInt64] = [:]
    private var pendingExportQueue: [PendingExportWork] = []
    private var runningTasks: [String: Task<Void, Error>] = [:]
    private var runningTaskTokens: [String: UUID] = [:]
    private var activeStagingFiles: [String: PositionedStagingFile] = [:]
    private struct TrackRefreshKey: Hashable {
        let trackId: String
        let failedURL: URL?
    }

    private struct InFlightTrackRefresh {
        let id: UUID
        let failedURL: URL?
        var waiters: [UUID: CheckedContinuation<URL, Error>]
        let task: Task<Void, Never>
    }

    private var inFlightCacheDownloads: [String: InFlightCacheDownload] = [:]
    private var latestTrackURLs: [String: URL] = [:]
    private var inFlightTrackRefreshes: [TrackRefreshKey: InFlightTrackRefresh] = [:]
    private var speedSamples: [String: TaskSpeedSample] = [:]
    private var aggregateMonotonicBytes: UInt64 = 0
    private var aggregateLastSampleBytes: UInt64 = 0
    private var aggregateLastSampleInstant: ContinuousClock.Instant = .now
    private var aggregateEmaBytesPerSecond: Double = 0
    private var aggregateBytesPerSecond: UInt64 = 0
    private var lastThrottledPushInstant: ContinuousClock.Instant = .now
    private var onActivityChange: (@Sendable (TransferSnapshotPayload, Bool) -> Void)?
    private var lastNotifiedHasActive: Bool = false
    private let fm = FileManager.default

    package init(
        semaphore: GlobalTransferSemaphore,
        fetcher: UpstreamStreamFetcher = URLSessionUpstreamStreamFetcher(),
        retryBaseDelayMs: Int = 250,
        onActivityChange: (@Sendable (TransferSnapshotPayload, Bool) -> Void)? = nil,
        urlRefresher: (@Sendable (String, URL?) async throws -> URL)? = nil,
        edgeURLRecorder: (@Sendable (String, URL) async -> Void)? = nil,
        cachedFileResolver: (@Sendable (String, String) async -> URL?)? = nil,
        urlResolver: @escaping @Sendable (String) async throws -> URL
    ) {
        self.semaphore = semaphore
        self.fetcher = fetcher
        self.retryBaseDelayMs = max(1, retryBaseDelayMs)
        self.onActivityChange = onActivityChange
        self.urlRefresher = urlRefresher
        self.edgeURLRecorder = edgeURLRecorder
        self.cachedFileResolver = cachedFileResolver
        self.urlResolver = urlResolver
    }

    package func setOnActivityChange(_ callback: (@Sendable (TransferSnapshotPayload, Bool) -> Void)?) {
        self.onActivityChange = callback
        let snap = snapshot()
        let active = snap.hasActiveItems
        self.lastNotifiedHasActive = active
    }

    package func hasInFlightCacheDownload(for cacheFileURL: URL) -> Bool {
        let cacheKey = cacheFileURL.standardizedFileURL.path
        return inFlightCacheDownloads[cacheKey] != nil
    }

    package var hasRunningExportTasks: Bool {
        !runningTasks.isEmpty
    }

    package nonisolated func cancelAllImmediate() {
        cancellationBag.cancelAll()
    }

    private func notifyActivityChanged(force: Bool = false) {
        guard let onActivityChange else { return }
        let now = ContinuousClock.now
        let snap = snapshot()
        let active = snap.hasActiveItems
        let transitioned = (active != lastNotifiedHasActive)
        lastNotifiedHasActive = active
        if force || transitioned || (active && lastThrottledPushInstant.duration(to: now) >= Self.minSampleWindow) {
            lastThrottledPushInstant = now
            onActivityChange(snap, active)
        }
    }

    package func restorePersistedDownloads(for accountId: String, accountStore: AccountScopedStore) async {
        guard let paths = try? await accountStore.paths(for: accountId) else {
            return
        }
        let targetHash = paths.bucketHash
        let saved: [StagedDownloadManifest]
        if fm.fileExists(atPath: paths.transfersURL.path) {
            guard let data = try? Data(contentsOf: paths.transfersURL),
                  let decoded = try? JSONDecoder().decode([StagedDownloadManifest].self, from: data) else {
                return
            }
            saved = decoded
        } else {
            saved = []
        }

        for var item in saved {
            if !item.accountHash.isEmpty && item.accountHash != targetHash {
                continue
            }
            item.accountHash = targetHash
            item.schemaVersion = StagedDownloadManifest.currentSchemaVersion
            if item.state == "running" {
                item.state = "paused"
            }
            let resolvedIntervals = loadEffectiveIntervalsForManifest(item, stagingDir: paths.stagingDir)
            item.completedIntervals = resolvedIntervals
            manifests[item.taskId] = item
            manifestAccountKeys[item.taskId] = accountId
            statusAccountHashes[item.taskId] = targetHash
            let completed = item.totalSize > 0
                ? min(resolvedIntervals.totalCoveredBytes, item.totalSize)
                : resolvedIntervals.totalCoveredBytes
            statuses[item.taskId] = TransferStatus(
                id: item.taskId,
                label: item.fileName,
                kind: "download",
                state: item.state,
                path: item.relativeExportSubpath,
                canPause: false,
                canResume: item.state == "paused" || item.state.hasPrefix("failed"),
                canDelete: true,
                bytesPerSecond: 0,
                transferredBytes: completed,
                totalBytes: item.totalSize > 0 ? item.totalSize : nil
            )
        }

        // Clean orphaned staging directories/files AFTER manifests are loaded so referenced staging entries survive.
        var referencedStagingNames = Set<String>()
        for manifest in manifests.values where manifest.accountHash == targetHash {
            let safeKey = Cloud189Protocol.sanitizeFileName(manifest.taskId)
            referencedStagingNames.insert("\(safeKey).part")
            referencedStagingNames.insert("\(safeKey).part.intervals.json")
            referencedStagingNames.insert("\(safeKey).parts")
        }
        if let children = try? fm.contentsOfDirectory(at: paths.stagingDir, includingPropertiesForKeys: nil) {
            for child in children where !referencedStagingNames.contains(child.lastPathComponent) {
                try? fm.removeItem(at: child)
            }
        }

        if !saved.isEmpty {
            notifyActivityChanged(force: true)
        }
    }

    private static func durationSeconds(_ duration: Duration) -> Double {
        Double(duration.components.seconds) + Double(duration.components.attoseconds) / 1e18
    }

    private static func updateEmaRate(previousEma: Double, windowBytes: UInt64, elapsedSeconds: Double) -> Double {
        guard elapsedSeconds > 0 else { return previousEma }
        let instRate = Double(windowBytes) / elapsedSeconds
        if previousEma <= 0 {
            return instRate
        }
        let alpha = 1.0 - Foundation.exp(-elapsedSeconds / emaTauSeconds)
        return alpha * instRate + (1.0 - alpha) * previousEma
    }

    private func ensureSpeedTrackingStarted(for taskId: String, initialBytes: UInt64 = 0, initialSpeed: UInt64 = 0) {
        let now = ContinuousClock.now
        if speedSamples.isEmpty {
            aggregateLastSampleBytes = aggregateMonotonicBytes
            aggregateLastSampleInstant = now
            aggregateEmaBytesPerSecond = 0
            aggregateBytesPerSecond = 0
        }
        if speedSamples[taskId] == nil {
            speedSamples[taskId] = TaskSpeedSample(
                monotonicBytes: initialBytes,
                lastSampleBytes: initialBytes,
                lastSampleInstant: now,
                emaBytesPerSecond: Double(initialSpeed),
                bytesPerSecond: initialSpeed
            )
        }
    }

    private func clearSpeedTracking(for taskId: String) {
        speedSamples.removeValue(forKey: taskId)
        if speedSamples.isEmpty {
            aggregateEmaBytesPerSecond = 0
            aggregateBytesPerSecond = 0
            aggregateLastSampleBytes = aggregateMonotonicBytes
            aggregateLastSampleInstant = .now
        }
    }

    package func snapshot() -> TransferSnapshotPayload {
        let now = ContinuousClock.now
        for (id, var sample) in speedSamples {
            guard var status = statuses[id], status.state == "running" || status.state == "streaming" else {
                speedSamples.removeValue(forKey: id)
                continue
            }
            let elapsed = sample.lastSampleInstant.duration(to: now)
            let secs = Self.durationSeconds(elapsed)
            let pendingDelta = sample.monotonicBytes >= sample.lastSampleBytes
                ? (sample.monotonicBytes - sample.lastSampleBytes)
                : 0
            if pendingDelta > 0 && elapsed >= Self.minSampleWindow && secs > 0 {
                sample.emaBytesPerSecond = Self.updateEmaRate(
                    previousEma: sample.emaBytesPerSecond,
                    windowBytes: pendingDelta,
                    elapsedSeconds: secs
                )
                sample.bytesPerSecond = UInt64(max(0, sample.emaBytesPerSecond.rounded()))
                sample.lastSampleBytes = sample.monotonicBytes
                sample.lastSampleInstant = now
                speedSamples[id] = sample
                status.bytesPerSecond = sample.bytesPerSecond
                statuses[id] = status
            } else if pendingDelta == 0 && elapsed >= .milliseconds(1500) && sample.monotonicBytes > 0 {
                let decayed = sample.emaBytesPerSecond * Foundation.exp(-secs / Self.emaTauSeconds)
                sample.emaBytesPerSecond = decayed < 1024.0 ? 0 : decayed
                sample.bytesPerSecond = UInt64(sample.emaBytesPerSecond.rounded())
                sample.lastSampleInstant = now
                speedSamples[id] = sample
                status.bytesPerSecond = sample.bytesPerSecond
                statuses[id] = status
            }
        }

        let items = statuses.values.sorted { $0.id < $1.id }
        let activeItems = items.filter { $0.state == "running" || $0.state == "streaming" }
        guard !activeItems.isEmpty else {
            aggregateEmaBytesPerSecond = 0
            aggregateBytesPerSecond = 0
            aggregateLastSampleBytes = aggregateMonotonicBytes
            aggregateLastSampleInstant = now
            return TransferSnapshotPayload(totalSpeedBytesPerSecond: 0, items: items)
        }

        let aggElapsed = aggregateLastSampleInstant.duration(to: now)
        let aggSecs = Self.durationSeconds(aggElapsed)
        let aggDelta = aggregateMonotonicBytes >= aggregateLastSampleBytes
            ? (aggregateMonotonicBytes - aggregateLastSampleBytes)
            : 0
        if aggDelta > 0 && aggElapsed >= Self.minSampleWindow && aggSecs > 0 {
            aggregateEmaBytesPerSecond = Self.updateEmaRate(
                previousEma: aggregateEmaBytesPerSecond,
                windowBytes: aggDelta,
                elapsedSeconds: aggSecs
            )
            aggregateBytesPerSecond = UInt64(max(0, aggregateEmaBytesPerSecond.rounded()))
            aggregateLastSampleBytes = aggregateMonotonicBytes
            aggregateLastSampleInstant = now
        } else if aggDelta == 0 && aggElapsed >= .milliseconds(1500) {
            let decayed = aggregateEmaBytesPerSecond * Foundation.exp(-aggSecs / Self.emaTauSeconds)
            aggregateEmaBytesPerSecond = decayed < 1024.0 ? 0 : decayed
            aggregateBytesPerSecond = UInt64(aggregateEmaBytesPerSecond.rounded())
            aggregateLastSampleInstant = now
        }

        let summedTaskSpeed = activeItems.reduce(UInt64(0)) { $0 + $1.bytesPerSecond }
        let resolvedTotalSpeed = aggregateBytesPerSecond > 0 ? aggregateBytesPerSecond : summedTaskSpeed
        return TransferSnapshotPayload(totalSpeedBytesPerSecond: resolvedTotalSpeed, items: items)
    }

    package func updateExternalTransferStatus(id: String, accountHash: String? = nil, status: TransferStatus?) {
        let previous = statuses[id]
        if var status {
            if status.state == "running" || status.state == "streaming" {
                let now = ContinuousClock.now
                if var sample = speedSamples[id] {
                    let delta = status.transferredBytes > sample.monotonicBytes
                        ? (status.transferredBytes - sample.monotonicBytes)
                        : 0
                    if delta > 0 {
                        sample.monotonicBytes &+= delta
                        aggregateMonotonicBytes &+= delta
                        let elapsed = sample.lastSampleInstant.duration(to: now)
                        let secs = Self.durationSeconds(elapsed)
                        let windowDelta = sample.monotonicBytes - sample.lastSampleBytes
                        if elapsed >= Self.minSampleWindow && secs > 0 {
                            sample.emaBytesPerSecond = Self.updateEmaRate(
                                previousEma: sample.emaBytesPerSecond,
                                windowBytes: windowDelta,
                                elapsedSeconds: secs
                            )
                            sample.bytesPerSecond = UInt64(max(0, sample.emaBytesPerSecond.rounded()))
                            sample.lastSampleBytes = sample.monotonicBytes
                            sample.lastSampleInstant = now
                        } else if sample.bytesPerSecond == 0 && secs > 0.005 {
                            let initial = Double(windowDelta) / secs
                            sample.emaBytesPerSecond = initial
                            sample.bytesPerSecond = UInt64(initial.rounded())
                        }
                        status.bytesPerSecond = sample.bytesPerSecond
                    } else if status.bytesPerSecond > 0 {
                        sample.bytesPerSecond = status.bytesPerSecond
                    }
                    speedSamples[id] = sample
                } else {
                    ensureSpeedTrackingStarted(
                        for: id,
                        initialBytes: status.transferredBytes,
                        initialSpeed: status.bytesPerSecond
                    )
                }
            } else {
                clearSpeedTracking(for: id)
            }
            statuses[id] = status
            if let accountHash {
                statusAccountHashes[id] = accountHash
            }
            let forceNotify = (previous == nil) || (previous?.state != status.state)
            notifyActivityChanged(force: forceNotify)
        } else {
            clearSpeedTracking(for: id)
            let removed = statuses.removeValue(forKey: id) != nil
            statusAccountHashes.removeValue(forKey: id)
            if removed {
                notifyActivityChanged(force: true)
            }
        }
    }

    package func cancelAll(forAccountId accountId: String) {
        let targetHash = Cloud189Protocol.accountBucketHash(for: accountId)
        cancelEpochs[targetHash, default: 0] &+= 1
        pendingExportQueue.removeAll { $0.accountHash == targetHash }
        for (id, manifest) in manifests where manifest.accountHash == targetHash {
            runningTasks[id]?.cancel()
            runningTasks.removeValue(forKey: id)
            runningTaskTokens.removeValue(forKey: id)
            clearSpeedTracking(for: id)
            statuses.removeValue(forKey: id)
            statusAccountHashes.removeValue(forKey: id)
            manifests.removeValue(forKey: id)
            manifestAccountKeys.removeValue(forKey: id)
        }
        for (cacheKey, inFlight) in inFlightCacheDownloads where inFlight.accountHash == nil || inFlight.accountHash == targetHash {
            inFlight.task.cancel()
            inFlightCacheDownloads.removeValue(forKey: cacheKey)
            clearSpeedTracking(for: inFlight.statusId)
            statuses.removeValue(forKey: inFlight.statusId)
            statusAccountHashes.removeValue(forKey: inFlight.statusId)
        }
        for (id, ownerHash) in statusAccountHashes where ownerHash == targetHash {
            runningTasks[id]?.cancel()
            runningTasks.removeValue(forKey: id)
            runningTaskTokens.removeValue(forKey: id)
            clearSpeedTracking(for: id)
            statuses.removeValue(forKey: id)
            statusAccountHashes.removeValue(forKey: id)
        }
        for key in Array(statuses.keys) where key.hasPrefix("stream:") || key.hasPrefix("prefetch:") || key.hasPrefix("playback:") {
            if statusAccountHashes[key] == nil || statusAccountHashes[key] == targetHash {
                clearSpeedTracking(for: key)
                statuses.removeValue(forKey: key)
                statusAccountHashes.removeValue(forKey: key)
            }
        }
        let refreshEntries = Array(inFlightTrackRefreshes.values)
        inFlightTrackRefreshes.removeAll()
        for entry in refreshEntries {
            entry.task.cancel()
            for cont in entry.waiters.values {
                cont.resume(throwing: CancellationError())
            }
        }
        latestTrackURLs.removeAll()
        notifyActivityChanged(force: true)
    }

    /// Downloads a track directly into private cache (`download_first` or background `prefetch`) using the shared 8-permit limiter.
    /// Concurrent `prefetch` and `playback` calls for the same cache destination coalesce onto a single in-flight download.
    @discardableResult
    package func downloadTrackToCache(
        track: TrackSummary,
        cacheStore: CacheStore,
        parallelThreads: Int,
        cacheLimitBytes: UInt64,
        kind: String = "playback",
        accountHash: String? = nil
    ) async throws -> URL {
        if let existing = await cacheStore.existingCachedFile(trackId: track.id) {
            return existing
        }
        let destination = await cacheStore.cacheFileURL(trackId: track.id, originalFileName: track.name)
        if let existingAfterAwait = await cacheStore.existingCachedFile(trackId: track.id) {
            return existingAfterAwait
        }
        let cacheKey = destination.standardizedFileURL.path
        let waiterID = UUID()

        if var existingInFlight = inFlightCacheDownloads[cacheKey] {
            existingInFlight.waiterIDs.insert(waiterID)
            inFlightCacheDownloads[cacheKey] = existingInFlight
            if kind == "playback" {
                await semaphore.promoteOwner(cacheKey, to: .activeStreamWindow)
                if var currentStatus = statuses[existingInFlight.statusId] {
                    currentStatus.kind = "playback"
                    statuses[existingInFlight.statusId] = currentStatus
                }
            }
            let sharedTask = existingInFlight.task
            return try await withTaskCancellationHandler {
                try await sharedTask.value
            } onCancel: {
                Task {
                    await self.detachCacheDownloadWaiter(cacheKey: cacheKey, waiterID: waiterID)
                }
            }
        }

        let initialPriority: TransferPriority = (kind == "prefetch") ? .nextTrackPrefetch : .activeStreamWindow
        let workerID = UUID()
        let statusId = "\(kind):\(track.id):\(workerID.uuidString.lowercased())"
        statuses[statusId] = TransferStatus(
            id: statusId,
            label: track.name,
            kind: kind,
            state: "running",
            canPause: false,
            canResume: false,
            canDelete: false,
            bytesPerSecond: 0,
            transferredBytes: 0,
            totalBytes: track.sizeBytes > 0 ? track.sizeBytes : nil
        )
        if let accountHash {
            statusAccountHashes[statusId] = accountHash
        }
        ensureSpeedTrackingStarted(for: statusId)
        notifyActivityChanged(force: true)

        let worker = Task<URL, Error> {
            try await self.performCacheDownload(
                workerID: workerID,
                cacheKey: cacheKey,
                statusId: statusId,
                track: track,
                destination: destination,
                cacheStore: cacheStore,
                parallelThreads: parallelThreads,
                cacheLimitBytes: cacheLimitBytes,
                priority: initialPriority
            )
        }
        let bagToken = cancellationBag.register { worker.cancel() }
        Task { [cancellationBag] in
            _ = await worker.result
            cancellationBag.unregister(bagToken)
        }
        inFlightCacheDownloads[cacheKey] = InFlightCacheDownload(
            workerID: workerID,
            cacheKey: cacheKey,
            statusId: statusId,
            accountHash: accountHash,
            waiterIDs: [waiterID],
            task: worker
        )

        return try await withTaskCancellationHandler {
            try await worker.value
        } onCancel: {
            Task {
                await self.detachCacheDownloadWaiter(cacheKey: cacheKey, waiterID: waiterID)
            }
        }
    }

    private func detachCacheDownloadWaiter(cacheKey: String, waiterID: UUID) {
        guard var inFlight = inFlightCacheDownloads[cacheKey] else { return }
        inFlight.waiterIDs.remove(waiterID)
        if inFlight.waiterIDs.isEmpty {
            inFlightCacheDownloads.removeValue(forKey: cacheKey)
            clearSpeedTracking(for: inFlight.statusId)
            statuses.removeValue(forKey: inFlight.statusId)
            statusAccountHashes.removeValue(forKey: inFlight.statusId)
            inFlight.task.cancel()
            Task { await semaphore.clearPromotedOwner(cacheKey) }
            notifyActivityChanged(force: true)
        } else {
            inFlightCacheDownloads[cacheKey] = inFlight
        }
    }

    private func performCacheDownload(
        workerID: UUID,
        cacheKey: String,
        statusId: String,
        track: TrackSummary,
        destination: URL,
        cacheStore: CacheStore,
        parallelThreads: Int,
        cacheLimitBytes: UInt64,
        priority: TransferPriority
    ) async throws -> URL {
        let parentDir = destination.deletingLastPathComponent()
        let stagedFileURL = parentDir.appendingPathComponent(
            ".\(destination.lastPathComponent).\(workerID.uuidString.lowercased()).part",
            isDirectory: false
        )
        defer {
            Task { await semaphore.clearPromotedOwner(cacheKey) }
            if inFlightCacheDownloads[cacheKey]?.workerID == workerID {
                inFlightCacheDownloads.removeValue(forKey: cacheKey)
            }
            clearSpeedTracking(for: statusId)
            statuses.removeValue(forKey: statusId)
            statusAccountHashes.removeValue(forKey: statusId)
            try? fm.removeItem(at: stagedFileURL)
            notifyActivityChanged(force: true)
        }

        let remoteURL = try await urlResolver(track.id)
        let probe = try await probeTarget(
            trackId: track.id,
            url: remoteURL,
            fallbackSize: track.sizeBytes,
            priority: priority,
            ownerKey: cacheKey
        )
        let totalSize = probe.totalSize
        let workerCount = (probe.supportsRange && totalSize >= 524_288)
            ? min(max(1, parallelThreads), AccountSettings.maxCacheThreads)
            : 1
        if totalSize > 0, var s = statuses[statusId] {
            s.totalBytes = totalSize
            statuses[statusId] = s
        }

        try? fm.removeItem(at: stagedFileURL)
        let stagingFile = try PositionedStagingFile(
            fileURL: stagedFileURL,
            intervalsSidecarURL: nil
        )
        do {
            try await downloadWithDynamicLeases(
                taskId: statusId,
                trackId: track.id,
                initialURL: probe.finalURL,
                totalSize: totalSize,
                supportsRange: probe.supportsRange,
                workerCount: workerCount,
                priority: priority,
                ownerKey: cacheKey,
                stagingFile: stagingFile
            )
            try Task.checkCancellation()
            try stagingFile.syncAndClose(expectedTotalBytes: totalSize > 0 ? totalSize : nil)
        } catch {
            stagingFile.closeAndFlushSidecar(syncData: false)
            throw error
        }

        let attrs = try fm.attributesOfItem(atPath: stagedFileURL.path)
        let diskSize = (attrs[.size] as? NSNumber)?.uint64Value ?? 0
        if totalSize > 0 && diskSize != totalSize {
            throw CloudTuneError.storageError("缓存文件长度校验失败：实际 \(diskSize) 字节，预期 \(totalSize) 字节")
        }
        if fm.fileExists(atPath: destination.path) {
            _ = try fm.replaceItemAt(destination, withItemAt: stagedFileURL)
        } else {
            try fm.moveItem(at: stagedFileURL, to: destination)
        }
        let recordedSize = totalSize > 0 ? totalSize : diskSize

        _ = try await cacheStore.recordCompletedFile(
            trackId: track.id,
            fileURL: destination,
            sizeBytes: recordedSize,
            limitBytes: cacheLimitBytes
        )
        return destination
    }

    package func promoteInFlightCacheDownload(for cacheFileURL: URL) async {
        let cacheKey = cacheFileURL.standardizedFileURL.path
        if let inFlight = inFlightCacheDownloads[cacheKey] {
            await semaphore.promoteOwner(cacheKey, to: .activeStreamWindow)
            if var s = statuses[inFlight.statusId], s.kind == "prefetch" {
                s.kind = "playback"
                statuses[inFlight.statusId] = s
                notifyActivityChanged(force: true)
            }
        }
    }

    package func downloadTrackToStandaloneFile(
        track: TrackSummary,
        destinationURL: URL,
        parallelThreads: Int,
        accountHash: String? = nil
    ) async throws -> URL {
        let statusId = "playback:\(track.id)"
        let ownerKey = "standalone:\(destinationURL.standardizedFileURL.path)"
        statuses[statusId] = TransferStatus(
            id: statusId,
            label: track.name,
            kind: "playback",
            state: "running",
            bytesPerSecond: 0,
            transferredBytes: 0,
            totalBytes: track.sizeBytes > 0 ? track.sizeBytes : nil
        )
        if let accountHash, !accountHash.isEmpty {
            statusAccountHashes[statusId] = accountHash
        }
        ensureSpeedTrackingStarted(for: statusId)
        notifyActivityChanged(force: true)

        let parentDir = destinationURL.deletingLastPathComponent()
        try fm.createDirectory(at: parentDir, withIntermediateDirectories: true)
        let stagedFileURL = parentDir.appendingPathComponent(
            ".\(destinationURL.lastPathComponent).\(UUID().uuidString.lowercased()).part",
            isDirectory: false
        )
        defer {
            clearSpeedTracking(for: statusId)
            statuses.removeValue(forKey: statusId)
            statusAccountHashes.removeValue(forKey: statusId)
            try? fm.removeItem(at: stagedFileURL)
            notifyActivityChanged(force: true)
        }

        let remoteURL = try await urlResolver(track.id)
        let probe = try await probeTarget(
            trackId: track.id,
            url: remoteURL,
            fallbackSize: track.sizeBytes,
            priority: .activeStreamWindow,
            ownerKey: ownerKey
        )
        let totalSize = probe.totalSize
        let workerCount = (probe.supportsRange && totalSize >= 524_288)
            ? min(max(1, parallelThreads), AccountSettings.maxDownloadThreads)
            : 1
        if totalSize > 0, var s = statuses[statusId] {
            s.totalBytes = totalSize
            statuses[statusId] = s
        }

        let stagingFile = try PositionedStagingFile(fileURL: stagedFileURL, intervalsSidecarURL: nil)
        do {
            try await downloadWithDynamicLeases(
                taskId: statusId,
                trackId: track.id,
                initialURL: probe.finalURL,
                totalSize: totalSize,
                supportsRange: probe.supportsRange,
                workerCount: workerCount,
                priority: .activeStreamWindow,
                ownerKey: ownerKey,
                stagingFile: stagingFile
            )
            try Task.checkCancellation()
            try stagingFile.syncAndClose(expectedTotalBytes: totalSize > 0 ? totalSize : nil)
        } catch {
            stagingFile.closeAndFlushSidecar(syncData: false)
            throw error
        }

        let attrs = try fm.attributesOfItem(atPath: stagedFileURL.path)
        let diskSize = (attrs[.size] as? NSNumber)?.uint64Value ?? 0
        if totalSize > 0 && diskSize != totalSize {
            throw CloudTuneError.storageError("视频文件长度校验失败：实际 \(diskSize) 字节，预期 \(totalSize) 字节")
        }
        if fm.fileExists(atPath: destinationURL.path) {
            _ = try fm.replaceItemAt(destinationURL, withItemAt: stagedFileURL)
        } else {
            try fm.moveItem(at: stagedFileURL, to: destinationURL)
        }
        return destinationURL
    }

    /// Enqueues a batch of resumable export downloads (capturing bookmark once, writing `transfers.json` once, and emitting snapshot once).
    @discardableResult
    package func enqueueExportDownloads(
        accountId: String,
        items: [(track: TrackSummary, relativeExportSubpath: String)],
        parallelThreads: Int,
        explicitDirectoryURL: URL? = nil,
        accountStore: AccountScopedStore
    ) async throws -> [String] {
        guard !items.isEmpty else { return [] }
        let partCount = min(max(1, parallelThreads), AccountSettings.maxDownloadThreads)
        let accountHash = Cloud189Protocol.accountBucketHash(for: accountId)
        let exportBookmarkData = await accountStore.captureExportBookmarkData(
            explicitDirectoryURL: explicitDirectoryURL,
            for: accountId
        )

        var createdManifests: [StagedDownloadManifest] = []
        createdManifests.reserveCapacity(items.count)
        var taskIds: [String] = []
        taskIds.reserveCapacity(items.count)

        for entry in items {
            let taskId = "download:\(UUID().uuidString.lowercased())"
            let manifest = StagedDownloadManifest(
                taskId: taskId,
                accountHash: accountHash,
                trackId: entry.track.id,
                fileName: entry.track.name,
                relativeExportSubpath: entry.relativeExportSubpath,
                totalSize: entry.track.sizeBytes,
                partCount: partCount,
                state: "running",
                exportBookmarkData: exportBookmarkData
            )
            manifests[taskId] = manifest
            manifestAccountKeys[taskId] = accountId
            statusAccountHashes[taskId] = accountHash
            statuses[taskId] = TransferStatus(
                id: taskId,
                label: entry.track.name,
                kind: "download",
                state: "running",
                path: entry.relativeExportSubpath,
                canPause: true,
                canResume: false,
                canDelete: true,
                bytesPerSecond: 0,
                transferredBytes: 0,
                totalBytes: entry.track.sizeBytes > 0 ? entry.track.sizeBytes : nil
            )
            ensureSpeedTrackingStarted(for: taskId)
            createdManifests.append(manifest)
            taskIds.append(taskId)
        }

        do {
            try await persistManifestsChecked(forAccountKey: accountId, accountHash: accountHash, accountStore: accountStore)
        } catch {
            for taskId in taskIds {
                clearSpeedTracking(for: taskId)
                manifests.removeValue(forKey: taskId)
                manifestAccountKeys.removeValue(forKey: taskId)
                statusAccountHashes.removeValue(forKey: taskId)
                statuses.removeValue(forKey: taskId)
            }
            throw error
        }
        notifyActivityChanged(force: true)
        for manifest in createdManifests {
            pendingExportQueue.append(
                PendingExportWork(
                    taskId: manifest.taskId,
                    accountHash: accountHash,
                    accountKey: accountId,
                    explicitDirectoryURL: explicitDirectoryURL,
                    accountStore: accountStore
                )
            )
        }
        pumpPendingExportsIfNeeded()
        return taskIds
    }

    /// Enqueues a resumable multi-part export download staged in private storage and exported upon verification.
    @discardableResult
    package func enqueueExportDownload(
        accountId: String,
        track: TrackSummary,
        relativeExportSubpath: String,
        parallelThreads: Int,
        explicitDirectoryURL: URL? = nil,
        accountStore: AccountScopedStore
    ) async throws -> String {
        let ids = try await enqueueExportDownloads(
            accountId: accountId,
            items: [(track: track, relativeExportSubpath: relativeExportSubpath)],
            parallelThreads: parallelThreads,
            explicitDirectoryURL: explicitDirectoryURL,
            accountStore: accountStore
        )
        return ids[0]
    }

    package func pauseTransfer(id: String, accountStore: AccountScopedStore) async {
        pendingExportQueue.removeAll { $0.taskId == id }
        let liveStaging = activeStagingFiles.removeValue(forKey: id)
        liveStaging?.flushSidecarNow()
        runningTasks[id]?.cancel()
        runningTasks.removeValue(forKey: id)
        runningTaskTokens.removeValue(forKey: id)
        clearSpeedTracking(for: id)
        if var m = manifests[id] {
            let startEpoch = cancelEpochs[m.accountHash, default: 0]
            m.state = "paused"
            if let liveStaging {
                m.completedIntervals = liveStaging.currentIntervals
            }
            manifests[id] = m
            let accountKey = manifestAccountKeys[id]
            let paths: AccountPaths?
            if let accountKey {
                paths = try? await accountStore.paths(for: accountKey)
            } else {
                paths = nil
            }
            guard cancelEpochs[m.accountHash, default: 0] == startEpoch,
                  var current = manifests[id],
                  current.state == "paused" else {
                pumpPendingExportsIfNeeded()
                return
            }
            if liveStaging == nil, let paths {
                current.completedIntervals = loadEffectiveIntervalsForManifest(current, stagingDir: paths.stagingDir)
            }
            manifests[id] = current
            if let paths {
                try? writePersistedManifests(accountHash: current.accountHash, to: paths.transfersURL)
            }
            let completedBytes = current.totalSize > 0
                ? min(current.completedIntervals.totalCoveredBytes, current.totalSize)
                : current.completedIntervals.totalCoveredBytes
            if var s = statuses[id] {
                s.state = "paused"
                s.canPause = false
                s.canResume = true
                s.bytesPerSecond = 0
                s.transferredBytes = max(s.transferredBytes, completedBytes)
                statuses[id] = s
            }
            notifyActivityChanged(force: true)
        }
        pumpPendingExportsIfNeeded()
    }

    package func resumeTransfer(id: String, explicitDirectoryURL: URL? = nil, accountStore: AccountScopedStore) async {
        guard let initialManifest = manifests[id], let accountKey = manifestAccountKeys[id] else { return }
        let startEpoch = cancelEpochs[initialManifest.accountHash, default: 0]
        var refreshedBookmark: Data?
        if let explicitDirectoryURL {
            refreshedBookmark = await accountStore.captureExportBookmarkData(
                explicitDirectoryURL: explicitDirectoryURL,
                for: accountKey
            )
        }
        let paths = try? await accountStore.paths(for: accountKey)
        guard cancelEpochs[initialManifest.accountHash, default: 0] == startEpoch,
              var m = manifests[id] else {
            return
        }
        if let refreshedBookmark {
            m.exportBookmarkData = refreshedBookmark
        }
        m.state = "running"
        manifests[id] = m
        if let paths {
            try? writePersistedManifests(accountHash: m.accountHash, to: paths.transfersURL)
        }
        statusAccountHashes[id] = m.accountHash
        let initialCompleted = statuses[id]?.transferredBytes ?? m.completedIntervals.totalCoveredBytes
        if var s = statuses[id] {
            s.state = "running"
            s.canPause = true
            s.canResume = false
            statuses[id] = s
        }
        ensureSpeedTrackingStarted(for: id, initialBytes: initialCompleted)
        notifyActivityChanged(force: true)
        pendingExportQueue.removeAll { $0.taskId == id }
        pendingExportQueue.append(
            PendingExportWork(
                taskId: m.taskId,
                accountHash: m.accountHash,
                accountKey: accountKey,
                explicitDirectoryURL: explicitDirectoryURL,
                accountStore: accountStore
            )
        )
        pumpPendingExportsIfNeeded()
    }

    package func deleteTransfer(id: String, accountStore: AccountScopedStore) async {
        pendingExportQueue.removeAll { $0.taskId == id }
        runningTasks[id]?.cancel()
        runningTasks.removeValue(forKey: id)
        runningTaskTokens.removeValue(forKey: id)
        clearSpeedTracking(for: id)
        let manifest = manifests.removeValue(forKey: id)
        let accountKey = manifestAccountKeys.removeValue(forKey: id)
        let startEpoch = manifest.map { cancelEpochs[$0.accountHash, default: 0] }
        if let accountKey, let manifest, let paths = try? await accountStore.paths(for: accountKey) {
            let safeKey = Cloud189Protocol.sanitizeFileName(id)
            try? fm.removeItem(at: paths.stagingDir.appendingPathComponent("\(safeKey).part"))
            try? fm.removeItem(at: paths.stagingDir.appendingPathComponent("\(safeKey).part.intervals.json"))
            try? fm.removeItem(at: paths.stagingDir.appendingPathComponent("\(safeKey).parts"))
            try? fm.removeItem(at: paths.stagingDir.appendingPathComponent("\(safeKey).merged"))
            if cancelEpochs[manifest.accountHash, default: 0] == startEpoch {
                try? writePersistedManifests(accountHash: manifest.accountHash, to: paths.transfersURL)
            }
        }
        statuses.removeValue(forKey: id)
        statusAccountHashes.removeValue(forKey: id)
        notifyActivityChanged(force: true)
        pumpPendingExportsIfNeeded()
    }

    private func pumpPendingExportsIfNeeded() {
        while runningTasks.count < Self.maxConcurrentExportJobs, !pendingExportQueue.isEmpty {
            let work = pendingExportQueue.removeFirst()
            guard let manifest = manifests[work.taskId], manifest.state == "running" else {
                continue
            }
            spawnExportTask(
                manifest: manifest,
                accountKey: work.accountKey,
                explicitDirectoryURL: work.explicitDirectoryURL,
                accountStore: work.accountStore
            )
        }
    }

    private func spawnExportTask(
        manifest: StagedDownloadManifest,
        accountKey: String,
        explicitDirectoryURL: URL?,
        accountStore: AccountScopedStore
    ) {
        let id = manifest.taskId
        runningTasks[id]?.cancel()
        let runToken = UUID()
        runningTaskTokens[id] = runToken
        let task = Task<Void, Error> {
            await self.runExportWorkflow(
                manifest: manifest,
                runToken: runToken,
                accountKey: accountKey,
                explicitDirectoryURL: explicitDirectoryURL,
                accountStore: accountStore
            )
        }
        let bagToken = cancellationBag.register { task.cancel() }
        Task { [cancellationBag] in
            _ = await task.result
            cancellationBag.unregister(bagToken)
        }
        runningTasks[id] = task
    }

    private func isActiveExportRun(id: String, runToken: UUID) -> Bool {
        runningTaskTokens[id] == runToken && manifests[id]?.state == "running"
    }

    private func runExportWorkflow(
        manifest: StagedDownloadManifest,
        runToken: UUID,
        accountKey: String,
        explicitDirectoryURL: URL?,
        accountStore: AccountScopedStore
    ) async {
        let id = manifest.taskId
        var resolvedPaths: AccountPaths?
        defer {
            if runningTaskTokens[id] == runToken {
                runningTasks.removeValue(forKey: id)
                runningTaskTokens.removeValue(forKey: id)
                pumpPendingExportsIfNeeded()
            }
        }
        do {
            guard isActiveExportRun(id: id, runToken: runToken) else { return }
            let paths = try await accountStore.paths(for: accountKey)
            resolvedPaths = paths
            let safeKey = Cloud189Protocol.sanitizeFileName(id)
            let stagedFileURL = paths.stagingDir.appendingPathComponent("\(safeKey).part", isDirectory: false)
            let sidecarURL = paths.stagingDir.appendingPathComponent("\(safeKey).part.intervals.json", isDirectory: false)
            let legacyPartsDir = paths.stagingDir.appendingPathComponent("\(safeKey).parts", isDirectory: true)

            // Fast-path: if the track is already present in local media cache, export directly with 0 network bytes!
            if let cachedURL = await cachedFileResolver?(accountKey, manifest.trackId),
               let cachedAttrs = try? fm.attributesOfItem(atPath: cachedURL.path),
               let cachedNum = cachedAttrs[.size] as? NSNumber,
               cachedNum.uint64Value > 0 {
                let cachedSize = cachedNum.uint64Value
                let exportedURL = try await accountStore.exportStagedParts(
                    partURLs: [cachedURL],
                    expectedTotalBytes: cachedSize,
                    relativeSubpath: manifest.relativeExportSubpath,
                    explicitDirectoryURL: explicitDirectoryURL,
                    manifestBookmarkData: manifest.exportBookmarkData,
                    consumeSingleStagedFile: false,
                    for: accountKey
                )
                guard isActiveExportRun(id: id, runToken: runToken) else {
                    clearSpeedTracking(for: id)
                    return
                }
                try? fm.removeItem(at: stagedFileURL)
                try? fm.removeItem(at: sidecarURL)
                try? fm.removeItem(at: legacyPartsDir)
                clearSpeedTracking(for: id)
                manifests.removeValue(forKey: id)
                manifestAccountKeys.removeValue(forKey: id)
                try? writePersistedManifests(accountHash: manifest.accountHash, to: paths.transfersURL)
                statusAccountHashes[id] = manifest.accountHash
                statuses[id] = TransferStatus(
                    id: id,
                    label: manifest.fileName,
                    kind: "download",
                    state: "completed",
                    path: exportedURL.path,
                    canPause: false,
                    canResume: false,
                    canDelete: true,
                    bytesPerSecond: 0,
                    transferredBytes: cachedSize,
                    totalBytes: cachedSize
                )
                notifyActivityChanged(force: true)
                return
            }

            let remoteURL = try await urlResolver(manifest.trackId)
            let probe = try await probeTarget(
                trackId: manifest.trackId,
                url: remoteURL,
                fallbackSize: manifest.totalSize,
                priority: .userExportDownload,
                ownerKey: id
            )
            let totalSize = max(probe.totalSize, manifest.totalSize)
            let effectiveParts = (probe.supportsRange && totalSize >= 524_288)
                ? min(max(1, manifest.partCount), AccountSettings.maxDownloadThreads)
                : 1

            guard isActiveExportRun(id: id, runToken: runToken) else {
                clearSpeedTracking(for: id)
                return
            }
            var updatedManifest = manifests[id] ?? manifest
            updatedManifest.schemaVersion = StagedDownloadManifest.currentSchemaVersion
            updatedManifest.totalSize = totalSize
            updatedManifest.partCount = effectiveParts
            try migrateLegacyPartsIfNeeded(
                manifest: &updatedManifest,
                legacyPartsDir: legacyPartsDir,
                stagedFileURL: stagedFileURL,
                sidecarURL: sidecarURL
            )
            if !probe.supportsRange, !updatedManifest.completedIntervals.isComplete(totalSize: totalSize) {
                updatedManifest.completedIntervals = DisjointByteIntervals()
                try? fm.removeItem(at: stagedFileURL)
                try? fm.removeItem(at: sidecarURL)
            }
            let stagingFile = try PositionedStagingFile(
                fileURL: stagedFileURL,
                intervalsSidecarURL: sidecarURL,
                initialIntervals: updatedManifest.completedIntervals
            )
            activeStagingFiles[id] = stagingFile
            defer {
                if activeStagingFiles[id] === stagingFile {
                    activeStagingFiles.removeValue(forKey: id)
                }
            }
            updatedManifest.completedIntervals = stagingFile.currentIntervals
            manifests[id] = updatedManifest
            try? writePersistedManifests(accountHash: manifest.accountHash, to: paths.transfersURL)

            let resumedCompleted = totalSize > 0
                ? min(updatedManifest.completedIntervals.totalCoveredBytes, totalSize)
                : updatedManifest.completedIntervals.totalCoveredBytes
            if var s = statuses[id] {
                s.transferredBytes = resumedCompleted
                s.totalBytes = totalSize > 0 ? totalSize : nil
                statuses[id] = s
            }

            do {
                try await downloadWithDynamicLeases(
                    taskId: id,
                    trackId: manifest.trackId,
                    initialURL: probe.finalURL,
                    totalSize: totalSize,
                    supportsRange: probe.supportsRange,
                    workerCount: effectiveParts,
                    priority: .userExportDownload,
                    ownerKey: id,
                    stagingFile: stagingFile
                )
                try Task.checkCancellation()
                try stagingFile.syncAndClose(expectedTotalBytes: totalSize > 0 ? totalSize : nil)
            } catch {
                stagingFile.closeAndFlushSidecar(syncData: false)
                throw error
            }

            guard isActiveExportRun(id: id, runToken: runToken) else {
                clearSpeedTracking(for: id)
                return
            }

            let exportedURL = try await accountStore.exportStagedParts(
                partURLs: [stagedFileURL],
                expectedTotalBytes: totalSize,
                relativeSubpath: updatedManifest.relativeExportSubpath,
                explicitDirectoryURL: explicitDirectoryURL,
                manifestBookmarkData: updatedManifest.exportBookmarkData,
                consumeSingleStagedFile: true,
                for: accountKey
            )
            guard isActiveExportRun(id: id, runToken: runToken) else {
                clearSpeedTracking(for: id)
                return
            }
            try? fm.removeItem(at: stagedFileURL)
            try? fm.removeItem(at: sidecarURL)
            try? fm.removeItem(at: legacyPartsDir)

            clearSpeedTracking(for: id)
            manifests.removeValue(forKey: id)
            manifestAccountKeys.removeValue(forKey: id)
            try? writePersistedManifests(accountHash: manifest.accountHash, to: paths.transfersURL)
            statusAccountHashes[id] = manifest.accountHash
            statuses[id] = TransferStatus(
                id: id,
                label: manifest.fileName,
                kind: "download",
                state: "completed",
                path: exportedURL.path,
                canPause: false,
                canResume: false,
                canDelete: true,
                bytesPerSecond: 0,
                transferredBytes: totalSize,
                totalBytes: totalSize > 0 ? totalSize : nil
            )
            notifyActivityChanged(force: true)
        } catch is CancellationError {
            if runningTaskTokens[id] == runToken {
                clearSpeedTracking(for: id)
            }
            return
        } catch {
            guard isActiveExportRun(id: id, runToken: runToken) else { return }
            clearSpeedTracking(for: id)
            if var m = manifests[id] {
                m.state = "paused"
                if let paths = resolvedPaths {
                    m.completedIntervals = loadEffectiveIntervalsForManifest(m, stagingDir: paths.stagingDir)
                    manifests[id] = m
                    try? writePersistedManifests(accountHash: m.accountHash, to: paths.transfersURL)
                } else {
                    manifests[id] = m
                    await persistManifests(forAccountKey: accountKey, accountHash: m.accountHash, accountStore: accountStore)
                    guard statuses[id] != nil else { return }
                }
            }
            if var s = statuses[id] {
                s.state = "failed: \(error.localizedDescription)"
                s.canPause = false
                s.canResume = true
                s.bytesPerSecond = 0
                statuses[id] = s
                statusAccountHashes[id] = manifest.accountHash
            }
            notifyActivityChanged(force: true)
        }
    }

    private func refreshTrackURL(trackId: String, failedURL: URL?) async throws -> URL {
        try Task.checkCancellation()
        if let cached = latestTrackURLs[trackId], cached != failedURL {
            return cached
        }
        let refreshKey = TrackRefreshKey(trackId: trackId, failedURL: failedURL)
        let waiterID = UUID()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (cont: CheckedContinuation<URL, Error>) in
                attachOrStartTrackRefresh(key: refreshKey, waiterID: waiterID, continuation: cont)
            }
        } onCancel: {
            Task {
                await self.cancelTrackRefreshWaiter(key: refreshKey, waiterID: waiterID)
            }
        }
    }

    private func attachOrStartTrackRefresh(
        key: TrackRefreshKey,
        waiterID: UUID,
        continuation: CheckedContinuation<URL, Error>
    ) {
        if Task.isCancelled {
            continuation.resume(throwing: CancellationError())
            return
        }
        if let cached = latestTrackURLs[key.trackId], cached != key.failedURL {
            continuation.resume(returning: cached)
            return
        }
        if var existing = inFlightTrackRefreshes[key] {
            existing.waiters[waiterID] = continuation
            inFlightTrackRefreshes[key] = existing
            return
        }
        let entryID = UUID()
        let refreshFn = urlRefresher
        let resolveFn = urlResolver
        let trackId = key.trackId
        let failedURL = key.failedURL
        let task = Task<Void, Never> {
            let result: Result<URL, Error>
            do {
                let fresh: URL
                if let refreshFn {
                    fresh = try await refreshFn(trackId, failedURL)
                } else {
                    fresh = try await resolveFn(trackId)
                }
                result = .success(fresh)
            } catch {
                result = .failure(error)
            }
            self.completeTrackRefresh(key: key, entryID: entryID, result: result)
        }
        let bagToken = cancellationBag.register { task.cancel() }
        Task { [cancellationBag] in
            _ = await task.result
            cancellationBag.unregister(bagToken)
        }
        inFlightTrackRefreshes[key] = InFlightTrackRefresh(
            id: entryID,
            failedURL: failedURL,
            waiters: [waiterID: continuation],
            task: task
        )
    }

    private func completeTrackRefresh(
        key: TrackRefreshKey,
        entryID: UUID,
        result: Result<URL, Error>
    ) {
        guard let active = inFlightTrackRefreshes[key], active.id == entryID else { return }
        inFlightTrackRefreshes.removeValue(forKey: key)
        if case let .success(fresh) = result {
            let currentCached = latestTrackURLs[key.trackId]
            if currentCached == nil || currentCached == key.failedURL {
                latestTrackURLs[key.trackId] = fresh
            }
        }
        for cont in active.waiters.values {
            cont.resume(with: result)
        }
    }

    private func cancelTrackRefreshWaiter(key: TrackRefreshKey, waiterID: UUID) {
        guard var active = inFlightTrackRefreshes[key],
              let removed = active.waiters.removeValue(forKey: waiterID) else {
            return
        }
        if active.waiters.isEmpty {
            inFlightTrackRefreshes.removeValue(forKey: key)
            active.task.cancel()
        } else {
            inFlightTrackRefreshes[key] = active
        }
        removed.resume(throwing: CancellationError())
    }

    private func probeTarget(
        trackId: String,
        url: URL,
        fallbackSize: UInt64,
        priority: TransferPriority,
        ownerKey: String?
    ) async throws -> (finalURL: URL, totalSize: UInt64, supportsRange: Bool) {
        var candidateURL = url
        for attempt in 0..<2 {
            let granted = try await semaphore.acquire(priority: priority, ownerKey: ownerKey)
            let opened: OpenedUpstreamStream
            do {
                opened = try await fetcher.openUpstream(url: candidateURL, rangeHeader: "bytes=0-0")
                if opened.statusCode == 206, opened.headers["content-length"]?.trimmingCharacters(in: .whitespacesAndNewlines) == "1" {
                    for try await _ in opened.chunks {}
                }
                await semaphore.release(priority: granted)
            } catch {
                await semaphore.release(priority: granted)
                throw error
            }
            if [403, 404, 410].contains(opened.statusCode), attempt == 0 {
                candidateURL = try await refreshTrackURL(trackId: trackId, failedURL: candidateURL)
                continue
            }
            guard opened.statusCode == 200 || opened.statusCode == 206 else {
                throw CloudTuneError.httpStatus(opened.statusCode, "探测媒体长度失败")
            }
            let total = opened.totalSize ?? fallbackSize
            let resolvedFinal = opened.finalURL
            let cur = latestTrackURLs[trackId]
            if !Task.isCancelled, (cur == nil || cur == candidateURL || cur == resolvedFinal) {
                latestTrackURLs[trackId] = resolvedFinal
                if resolvedFinal != candidateURL {
                    await edgeURLRecorder?(trackId, resolvedFinal)
                }
            }
            return (resolvedFinal, max(total, fallbackSize), opened.supportsRange)
        }
        throw CloudTuneError.protocolError("探测媒体长度失败")
    }

    private func downloadWithDynamicLeases(
        taskId: String,
        trackId: String,
        initialURL: URL,
        totalSize: UInt64,
        supportsRange: Bool,
        workerCount: Int,
        priority: TransferPriority,
        ownerKey: String?,
        stagingFile: PositionedStagingFile
    ) async throws {
        if !supportsRange || totalSize == 0 {
            try await downloadUnboundedStream(
                taskId: taskId,
                trackId: trackId,
                url: initialURL,
                expectedTotal: totalSize > 0 ? totalSize : nil,
                priority: priority,
                ownerKey: ownerKey,
                stagingFile: stagingFile
            )
            return
        }

        let currentDone = stagingFile.currentIntervals
        let missing = currentDone.missingRanges(in: 0, endExclusive: totalSize)
        if missing.isEmpty {
            return
        }

        let clampedWorkers = max(1, workerCount)
        let fairShare = (totalSize + UInt64(clampedWorkers) - 1) / UInt64(clampedWorkers)
        let leaseSize = min(2 * 1024 * 1024, max(65_536, fairShare))
        let coordinator = DynamicLeaseCoordinator(missingRanges: missing, leaseSize: leaseSize)

        try await withThrowingTaskGroup(of: Void.self) { group in
            for workerIdx in 0..<clampedWorkers {
                group.addTask {
                    while true {
                        try Task.checkCancellation()
                        let allowSteal: Bool
                        if coordinator.hasPendingLeases() {
                            allowSteal = false
                        } else {
                            let freePermits = await self.semaphore.availableSharedPermits()
                            let higherWaiting = await self.semaphore.hasHigherPriorityWaiters(than: priority)
                            allowSteal = freePermits > 0 && !higherWaiting
                        }
                        switch coordinator.claimNextLease(workerID: workerIdx, allowStealing: allowSteal) {
                        case .claimed(let lease):
                            try await self.executeDynamicLease(
                                workerID: workerIdx,
                                lease: lease,
                                coordinator: coordinator,
                                taskId: taskId,
                                trackId: trackId,
                                initialURL: initialURL,
                                priority: priority,
                                ownerKey: ownerKey,
                                stagingFile: stagingFile
                            )
                        case .waitForCooldown(let delayDuration):
                            try await Task.sleep(for: delayDuration)
                        case .exhausted:
                            return
                        }
                    }
                }
            }
            try await group.waitForAll()
        }

        let remainingAfterGroup = stagingFile.currentIntervals.missingRanges(in: 0, endExclusive: totalSize)
        if !remainingAfterGroup.isEmpty {
            throw CloudTuneError.storageError("动态分片未完整覆盖目标区间（剩余 \(remainingAfterGroup.count) 段缺口）")
        }
    }

    private func executeDynamicLease(
        workerID: Int,
        lease: ByteInterval,
        coordinator: DynamicLeaseCoordinator,
        taskId: String,
        trackId: String,
        initialURL: URL,
        priority: TransferPriority,
        ownerKey: String?,
        stagingFile: PositionedStagingFile
    ) async throws {
        var cursor = lease.start
        var currentURL = latestTrackURLs[trackId] ?? initialURL
        var attempt = 0
        let maxRetries = 5

        while true {
            try Task.checkCancellation()
            let activeLimit = coordinator.currentEndExclusive(workerID: workerID, fallback: lease.endExclusive)
            if cursor >= activeLimit {
                coordinator.finishLease(workerID: workerID)
                return
            }

            let sliceEndExclusive = min(activeLimit, cursor + 2 * 1024 * 1024)
            let rangeSpec = ParsedByteRange(start: cursor, end: sliceEndExclusive - 1).headerValue
            var bytesThisAttempt: UInt64 = 0

            do {
                var needsURLRefresh = false
                let failedURLSnapshot = currentURL
                let granted = try await semaphore.acquire(priority: priority, ownerKey: ownerKey)
                do {
                    let opened = try await fetcher.openUpstream(url: currentURL, rangeHeader: rangeSpec)
                    if [403, 404, 410].contains(opened.statusCode) {
                        needsURLRefresh = true
                    } else {
                        if opened.finalURL != currentURL {
                            let preRedirectURL = currentURL
                            currentURL = opened.finalURL
                            let cur = latestTrackURLs[trackId]
                            if !Task.isCancelled, (cur == nil || cur == preRedirectURL || cur == opened.finalURL) {
                                latestTrackURLs[trackId] = opened.finalURL
                                await edgeURLRecorder?(trackId, opened.finalURL)
                            }
                        }
                        if cursor > 0 {
                            try RangeHeaderValidator.validateResumeResponse(
                                expectedStartOffset: cursor,
                                statusCode: opened.statusCode,
                                contentRangeHeader: opened.headers["content-range"]
                            )
                        } else if opened.statusCode != 206 && opened.statusCode != 200 {
                            throw CloudTuneError.httpStatus(opened.statusCode, "分片响应异常")
                        }

                        var windowBytes: UInt64 = 0
                        var windowStart = ContinuousClock.now
                        for try await chunk in opened.chunks {
                            try Task.checkCancellation()
                            guard !chunk.isEmpty else { continue }
                            let currentEndLimit = coordinator.currentEndExclusive(workerID: workerID, fallback: sliceEndExclusive)
                            let targetStop = min(sliceEndExclusive, currentEndLimit)
                            if cursor >= targetStop { break }
                            let maxAllowed = Int(targetStop - cursor)
                            let slice = chunk.count > maxAllowed ? chunk.prefix(maxAllowed) : chunk
                            try stagingFile.writePositioned(slice, at: cursor)
                            let sliceLen = UInt64(slice.count)
                            cursor += sliceLen
                            bytesThisAttempt += sliceLen
                            windowBytes += sliceLen
                            let updatedEnd = coordinator.advanceAndReadLimit(workerID: workerID, newCursor: cursor)
                            if windowStart.duration(to: .now) >= Self.minSampleWindow {
                                recordProgressDelta(taskId: taskId, deltaBytes: windowBytes)
                                windowBytes = 0
                                windowStart = .now
                            }
                            if cursor >= min(sliceEndExclusive, updatedEnd) {
                                break
                            }
                            if priority == .userExportDownload,
                               bytesThisAttempt >= 524_288,
                               await semaphore.hasHigherPriorityWaiters(than: priority) {
                                break
                            }
                        }
                        stagingFile.flushSidecarNow()
                        if windowBytes > 0 {
                            recordProgressDelta(taskId: taskId, deltaBytes: windowBytes)
                        }
                    }
                    await semaphore.release(priority: granted)
                } catch {
                    stagingFile.flushSidecarNow()
                    await semaphore.release(priority: granted)
                    throw error
                }

                if needsURLRefresh {
                    currentURL = try await refreshTrackURL(trackId: trackId, failedURL: failedURLSnapshot)
                    attempt += 1
                    if attempt >= maxRetries {
                        coordinator.requeueUnfinished(workerID: workerID, from: cursor, fallbackEnd: lease.endExclusive)
                        throw CloudTuneError.httpStatus(403, "下载地址刷新后仍不可用")
                    }
                    continue
                }

                let latestEnd = coordinator.currentEndExclusive(workerID: workerID, fallback: lease.endExclusive)
                if cursor >= latestEnd {
                    coordinator.finishLease(workerID: workerID)
                    return
                }
                if bytesThisAttempt > 0 {
                    attempt = 0
                    continue
                }
                throw CloudTuneError.protocolError("上游提前关闭连接且未返回任何分片数据")
            } catch is CancellationError {
                coordinator.requeueUnfinished(workerID: workerID, from: cursor, fallbackEnd: lease.endExclusive)
                throw CancellationError()
            } catch {
                if bytesThisAttempt > 0 {
                    attempt = 0
                }
                attempt += 1
                if attempt >= maxRetries {
                    coordinator.requeueUnfinished(workerID: workerID, from: cursor, fallbackEnd: lease.endExclusive)
                    throw error
                }
                try await Task.sleep(for: .milliseconds(retryBaseDelayMs * attempt))
            }
        }
    }

    private func downloadUnboundedStream(
        taskId: String,
        trackId: String,
        url: URL,
        expectedTotal: UInt64?,
        priority: TransferPriority,
        ownerKey: String?,
        stagingFile: PositionedStagingFile
    ) async throws {
        var currentURL = latestTrackURLs[trackId] ?? url
        var attempt = 0
        let maxRetries = 5

        while true {
            try Task.checkCancellation()
            var written: UInt64 = 0
            var bytesThisAttempt: UInt64 = 0
            do {
                var needsURLRefresh = false
                let failedURLSnapshot = currentURL
                let granted = try await semaphore.acquire(priority: priority, ownerKey: ownerKey)
                do {
                    let opened = try await fetcher.openUpstream(url: currentURL, rangeHeader: nil)
                    if [403, 404, 410].contains(opened.statusCode) {
                        needsURLRefresh = true
                    } else {
                        if opened.finalURL != currentURL {
                            let preRedirectURL = currentURL
                            currentURL = opened.finalURL
                            let cur = latestTrackURLs[trackId]
                            if !Task.isCancelled, (cur == nil || cur == preRedirectURL || cur == opened.finalURL) {
                                latestTrackURLs[trackId] = opened.finalURL
                                await edgeURLRecorder?(trackId, opened.finalURL)
                            }
                        }
                        guard opened.statusCode == 200 || opened.statusCode == 206 else {
                            throw CloudTuneError.httpStatus(opened.statusCode, "流式下载响应异常")
                        }
                        var windowBytes: UInt64 = 0
                        var windowStart = ContinuousClock.now
                        for try await chunk in opened.chunks {
                            try Task.checkCancellation()
                            guard !chunk.isEmpty else { continue }
                            let slice: Data
                            if let expectedTotal {
                                if written >= expectedTotal { break }
                                let rem = Int(expectedTotal - written)
                                slice = chunk.count > rem ? chunk.prefix(rem) : chunk
                            } else {
                                slice = chunk
                            }
                            try stagingFile.writePositioned(slice, at: written)
                            let sliceLen = UInt64(slice.count)
                            written += sliceLen
                            bytesThisAttempt += sliceLen
                            windowBytes += sliceLen
                            if windowStart.duration(to: .now) >= Self.minSampleWindow {
                                recordProgressDelta(taskId: taskId, deltaBytes: windowBytes)
                                windowBytes = 0
                                windowStart = .now
                            }
                        }
                        stagingFile.flushSidecarNow()
                        if windowBytes > 0 {
                            recordProgressDelta(taskId: taskId, deltaBytes: windowBytes)
                        }
                    }
                    await semaphore.release(priority: granted)
                } catch {
                    stagingFile.flushSidecarNow()
                    await semaphore.release(priority: granted)
                    throw error
                }
                if needsURLRefresh {
                    currentURL = try await refreshTrackURL(trackId: trackId, failedURL: failedURLSnapshot)
                    attempt += 1
                    if attempt >= maxRetries {
                        throw CloudTuneError.httpStatus(403, "下载地址刷新后仍不可用")
                    }
                    continue
                }
                if let expectedTotal, written < expectedTotal {
                    throw CloudTuneError.protocolError("无 Range 上游提前断开（已写 \(written)/\(expectedTotal) 字节）")
                }
                return
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                attempt += 1
                if attempt >= maxRetries {
                    throw error
                }
                try await Task.sleep(for: .milliseconds(retryBaseDelayMs * attempt))
            }
        }
    }

    private func recordProgressDelta(taskId: String, deltaBytes: UInt64) {
        guard deltaBytes > 0, var status = statuses[taskId] else { return }
        status.transferredBytes += deltaBytes
        if let total = status.totalBytes, status.transferredBytes > total {
            status.transferredBytes = total
        }

        let now = ContinuousClock.now
        ensureSpeedTrackingStarted(for: taskId)
        aggregateMonotonicBytes &+= deltaBytes
        if var sample = speedSamples[taskId] {
            sample.monotonicBytes &+= deltaBytes
            let elapsed = sample.lastSampleInstant.duration(to: now)
            let secs = Self.durationSeconds(elapsed)
            let windowDelta = sample.monotonicBytes - sample.lastSampleBytes
            if elapsed >= Self.minSampleWindow && secs > 0 {
                sample.emaBytesPerSecond = Self.updateEmaRate(
                    previousEma: sample.emaBytesPerSecond,
                    windowBytes: windowDelta,
                    elapsedSeconds: secs
                )
                sample.bytesPerSecond = UInt64(max(0, sample.emaBytesPerSecond.rounded()))
                sample.lastSampleBytes = sample.monotonicBytes
                sample.lastSampleInstant = now
            } else if sample.bytesPerSecond == 0 && secs >= 0.01 {
                let initial = Double(windowDelta) / secs
                sample.emaBytesPerSecond = initial
                sample.bytesPerSecond = UInt64(initial.rounded())
            }
            speedSamples[taskId] = sample
            status.bytesPerSecond = sample.bytesPerSecond
        }
        statuses[taskId] = status
        notifyActivityChanged(force: false)
    }

    private func migrateLegacyPartsIfNeeded(
        manifest: inout StagedDownloadManifest,
        legacyPartsDir: URL,
        stagedFileURL: URL,
        sidecarURL: URL
    ) throws {
        var isDir: ObjCBool = false
        guard fm.fileExists(atPath: legacyPartsDir.path, isDirectory: &isDir), isDir.boolValue else {
            return
        }
        let ranges = (manifest.partCount > 1 && manifest.totalSize > 0)
            ? RangeHeaderValidator.splitByteRanges(totalSize: manifest.totalSize, partCount: manifest.partCount)
            : []
        let writer = try PositionedStagingFile(
            fileURL: stagedFileURL,
            intervalsSidecarURL: sidecarURL,
            initialIntervals: manifest.completedIntervals
        )
        defer { writer.closeAndFlushSidecar(syncData: true) }

        for idx in 0..<max(1, manifest.partCount) {
            let partURL = legacyPartsDir.appendingPathComponent(String(format: "%02d.part", idx))
            guard fm.fileExists(atPath: partURL.path),
                  let inHandle = try? FileHandle(forReadingFrom: partURL) else {
                continue
            }
            defer { try? inHandle.close() }
            let startOffset = ranges.indices.contains(idx) ? ranges[idx].start : 0
            let maxSpanLen = ranges.indices.contains(idx)
                ? (ranges[idx].end - ranges[idx].start + 1)
                : UInt64.max
            var copied: UInt64 = 0
            while copied < maxSpanLen,
                  let chunk = try inHandle.read(upToCount: Int(min(262_144, maxSpanLen - copied))),
                  !chunk.isEmpty {
                try writer.writePositioned(chunk, at: startOffset + copied)
                copied += UInt64(chunk.count)
            }
        }
        manifest.completedIntervals = writer.currentIntervals
        try? fm.removeItem(at: legacyPartsDir)
    }

    private func loadEffectiveIntervalsForManifest(_ manifest: StagedDownloadManifest, stagingDir: URL) -> DisjointByteIntervals {
        let safeKey = Cloud189Protocol.sanitizeFileName(manifest.taskId)
        let stagedFileURL = stagingDir.appendingPathComponent("\(safeKey).part", isDirectory: false)
        let sidecarURL = stagingDir.appendingPathComponent("\(safeKey).part.intervals.json", isDirectory: false)
        var resolved = manifest.completedIntervals

        if let sidecarData = try? Data(contentsOf: sidecarURL),
           let sidecarIntervals = try? JSONDecoder().decode(DisjointByteIntervals.self, from: sidecarData) {
            for span in sidecarIntervals.intervals {
                resolved.insert(start: span.start, endExclusive: span.endExclusive)
            }
        }
        if fm.fileExists(atPath: stagedFileURL.path) {
            let diskSize = ((try? fm.attributesOfItem(atPath: stagedFileURL.path))?[.size] as? NSNumber)?.uint64Value ?? 0
            let clampLimit = manifest.totalSize > 0 ? min(diskSize, manifest.totalSize) : diskSize
            resolved.clamp(to: clampLimit)
        } else if !resolved.isEmpty {
            resolved = DisjointByteIntervals()
        }

        let legacyPartsDir = stagingDir.appendingPathComponent("\(safeKey).parts", isDirectory: true)
        var isDir: ObjCBool = false
        if fm.fileExists(atPath: legacyPartsDir.path, isDirectory: &isDir), isDir.boolValue {
            let ranges = (manifest.partCount > 1 && manifest.totalSize > 0)
                ? RangeHeaderValidator.splitByteRanges(totalSize: manifest.totalSize, partCount: manifest.partCount)
                : []
            for idx in 0..<max(1, manifest.partCount) {
                let p = legacyPartsDir.appendingPathComponent(String(format: "%02d.part", idx))
                if let attrs = try? fm.attributesOfItem(atPath: p.path),
                   let size = attrs[.size] as? NSNumber {
                    let raw = size.uint64Value
                    guard raw > 0 else { continue }
                    if ranges.indices.contains(idx) {
                        let spanLen = ranges[idx].end - ranges[idx].start + 1
                        resolved.insert(start: ranges[idx].start, length: min(raw, spanLen))
                    } else {
                        resolved.insert(start: 0, length: raw)
                    }
                }
            }
        }
        if manifest.totalSize > 0 {
            resolved.clamp(to: manifest.totalSize)
        }
        return resolved
    }

    private func writePersistedManifests(accountHash: String, to transfersURL: URL) throws {
        let items = manifests.values.filter { $0.accountHash == accountHash }.sorted { $0.taskId < $1.taskId }
        let data = try JSONEncoder().encode(items)
        try fm.createDirectory(at: transfersURL.deletingLastPathComponent(), withIntermediateDirectories: true)
        try data.write(to: transfersURL, options: .atomic)
    }

    private func persistManifestsChecked(
        forAccountKey accountKey: String,
        accountHash: String,
        accountStore: AccountScopedStore
    ) async throws {
        let startEpoch = cancelEpochs[accountHash, default: 0]
        let paths = try await accountStore.paths(for: accountKey)
        guard cancelEpochs[accountHash, default: 0] == startEpoch else {
            throw CancellationError()
        }
        try writePersistedManifests(accountHash: accountHash, to: paths.transfersURL)
    }

    private func persistManifests(forAccountKey accountKey: String, accountHash: String, accountStore: AccountScopedStore) async {
        try? await persistManifestsChecked(forAccountKey: accountKey, accountHash: accountHash, accountStore: accountStore)
    }
}
