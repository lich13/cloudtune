import Foundation

package enum TransferPriority: Int, Comparable, Sendable {
    case urgentPlayback = 0
    case activeStreamWindow = 1
    case userExportDownload = 2
    case nextTrackPrefetch = 3

    package static func < (lhs: TransferPriority, rhs: TransferPriority) -> Bool {
        lhs.rawValue < rhs.rawValue
    }
}

/// Priority remote transfer scheduler (`4` dedicated `P0 UrgentPlayback` slots + `32` shared fair slots = `36` default)
/// governing loopback/cache media sessions, active stream windows, user export downloads, and next-track prefetches.
package actor GlobalTransferSemaphore {
    package static let defaultUrgentPermits = 4
    package static let defaultSharedPermits = 32

    private struct Waiter {
        let id: UUID
        var priority: TransferPriority
        let ownerKey: String?
        let continuation: CheckedContinuation<TransferPriority, Error>
    }

    package let urgentPermits: Int
    package let sharedPermits: Int
    package let maxPermits: Int
    package private(set) var activePermits: Int = 0
    package private(set) var activeUrgentPermits: Int = 0
    package private(set) var activeNonUrgentPermits: Int = 0
    package private(set) var peakObservedPermits: Int = 0
    package var queuedWaiterCount: Int { waiters.count }
    private var waiters: [Waiter] = []
    private var promotedOwners: [String: TransferPriority] = [:]
    private var ownerPromotionSeq: [String: UInt64] = [:]
    private var ownerPromotionOrder: [String] = []
    private var lastDispatchedOwnerByPriority: [TransferPriority: String] = [:]

    package init() {
        self.urgentPermits = Self.defaultUrgentPermits
        self.sharedPermits = Self.defaultSharedPermits
        self.maxPermits = Self.defaultUrgentPermits + Self.defaultSharedPermits
    }

    package init(urgentPermits: Int, sharedPermits: Int) {
        let u = max(0, urgentPermits)
        let s = max(1, sharedPermits)
        self.urgentPermits = u
        self.sharedPermits = s
        self.maxPermits = u + s
    }

    package init(maxPermits: Int) {
        let clamped = max(1, maxPermits)
        self.urgentPermits = 0
        self.sharedPermits = clamped
        self.maxPermits = clamped
    }

    private func canGrantImmediately(for priority: TransferPriority) -> Bool {
        guard activePermits < maxPermits else { return false }
        if priority == .urgentPlayback {
            return true
        }
        return activeNonUrgentPermits < sharedPermits
    }

    private func recordGrant(for priority: TransferPriority) {
        activePermits += 1
        if priority == .urgentPlayback {
            activeUrgentPermits += 1
        } else {
            activeNonUrgentPermits += 1
        }
        peakObservedPermits = max(peakObservedPermits, activePermits)
    }

    @discardableResult
    package func acquire(
        priority: TransferPriority = .activeStreamWindow,
        ownerKey: String? = nil
    ) async throws -> TransferPriority {
        try Task.checkCancellation()
        let effectivePriority: TransferPriority
        if let ownerKey, let promoted = promotedOwners[ownerKey], promoted < priority {
            effectivePriority = promoted
        } else {
            effectivePriority = priority
        }

        if canGrantImmediately(for: effectivePriority) {
            recordGrant(for: effectivePriority)
            return effectivePriority
        }

        let waiterID = UUID()
        let grantedPriority = try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (cont: CheckedContinuation<TransferPriority, Error>) in
                if Task.isCancelled {
                    cont.resume(throwing: CancellationError())
                    return
                }
                waiters.append(
                    Waiter(
                        id: waiterID,
                        priority: effectivePriority,
                        ownerKey: ownerKey,
                        continuation: cont
                    )
                )
            }
        } onCancel: {
            Task {
                await self.cancelWaiter(id: waiterID)
            }
        }
        if Task.isCancelled {
            release(priority: grantedPriority)
            throw CancellationError()
        }
        return grantedPriority
    }

    private func recordOwnerSeq(_ ownerKey: String, transitionSeq: UInt64?) -> Bool {
        guard let transitionSeq else { return true }
        if let prevSeq = ownerPromotionSeq[ownerKey], transitionSeq < prevSeq {
            return false
        }
        if ownerPromotionSeq[ownerKey] == nil {
            ownerPromotionOrder.append(ownerKey)
            if ownerPromotionOrder.count > 512 {
                var idx = 0
                while ownerPromotionOrder.count > 512 && idx < ownerPromotionOrder.count {
                    let candidate = ownerPromotionOrder[idx]
                    if promotedOwners[candidate] == nil {
                        ownerPromotionSeq.removeValue(forKey: candidate)
                        ownerPromotionOrder.remove(at: idx)
                    } else {
                        idx += 1
                    }
                }
            }
        }
        ownerPromotionSeq[ownerKey] = transitionSeq
        return true
    }

    package func promoteOwner(_ ownerKey: String, to newPriority: TransferPriority, transitionSeq: UInt64? = nil) {
        guard recordOwnerSeq(ownerKey, transitionSeq: transitionSeq) else { return }
        if let existing = promotedOwners[ownerKey], existing <= newPriority {
            // Already at equal or higher priority
        } else {
            promotedOwners[ownerKey] = newPriority
        }
        for idx in waiters.indices where waiters[idx].ownerKey == ownerKey && newPriority < waiters[idx].priority {
            waiters[idx].priority = newPriority
        }
        dispatchEligibleWaiters()
    }

    package func promoteSingleWaiter(forOwner ownerKey: String, to newPriority: TransferPriority) {
        let alreadyAtTarget = waiters.contains { $0.ownerKey == ownerKey && $0.priority <= newPriority }
        if !alreadyAtTarget,
           let idx = waiters.firstIndex(where: { $0.ownerKey == ownerKey && newPriority < $0.priority }) {
            waiters[idx].priority = newPriority
        }
        dispatchEligibleWaiters()
    }

    package func clearPromotedOwner(_ ownerKey: String, transitionSeq: UInt64? = nil) {
        guard recordOwnerSeq(ownerKey, transitionSeq: transitionSeq) else { return }
        promotedOwners.removeValue(forKey: ownerKey)
    }

    package func hasHigherPriorityWaiters(than priority: TransferPriority) -> Bool {
        waiters.contains { $0.priority < priority }
    }

    package func availableSharedPermits() -> Int {
        max(0, min(maxPermits - activePermits, sharedPermits - activeNonUrgentPermits))
    }

    package func withPermit<T: Sendable>(
        priority: TransferPriority = .activeStreamWindow,
        ownerKey: String? = nil,
        operation: @Sendable () async throws -> T
    ) async throws -> T {
        let granted = try await acquire(priority: priority, ownerKey: ownerKey)
        do {
            let value = try await operation()
            release(priority: granted)
            return value
        } catch {
            release(priority: granted)
            throw error
        }
    }

    private func cancelWaiter(id: UUID) {
        guard let idx = waiters.firstIndex(where: { $0.id == id }) else { return }
        let removed = waiters.remove(at: idx)
        removed.continuation.resume(throwing: CancellationError())
    }

    package func release(priority: TransferPriority = .activeStreamWindow) {
        guard activePermits > 0 else { return }
        activePermits -= 1
        if priority == .urgentPlayback {
            if activeUrgentPermits > 0 {
                activeUrgentPermits -= 1
            } else if activeNonUrgentPermits > 0 {
                activeNonUrgentPermits -= 1
            }
        } else {
            if activeNonUrgentPermits > 0 {
                activeNonUrgentPermits -= 1
            } else if activeUrgentPermits > 0 {
                activeUrgentPermits -= 1
            }
        }
        dispatchEligibleWaiters()
    }

    private func dispatchEligibleWaiters() {
        while !waiters.isEmpty && activePermits < maxPermits {
            guard let nextIdx = selectNextEligibleWaiterIndex() else {
                break
            }
            let next = waiters.remove(at: nextIdx)
            if let owner = next.ownerKey {
                lastDispatchedOwnerByPriority[next.priority] = owner
            }
            recordGrant(for: next.priority)
            next.continuation.resume(returning: next.priority)
        }
    }

    private func selectNextEligibleWaiterIndex() -> Int? {
        for tier in [
            TransferPriority.urgentPlayback,
            .activeStreamWindow,
            .userExportDownload,
            .nextTrackPrefetch
        ] {
            guard canGrantImmediately(for: tier) else { continue }
            var firstMatching: Int?
            let lastOwner = lastDispatchedOwnerByPriority[tier]
            for idx in waiters.indices where waiters[idx].priority == tier {
                if firstMatching == nil {
                    firstMatching = idx
                }
                if let lastOwner, let candidateOwner = waiters[idx].ownerKey, candidateOwner != lastOwner {
                    return idx
                }
            }
            if let firstMatching {
                return firstMatching
            }
        }
        return nil
    }
}

package struct ByteInterval: Codable, Equatable, Hashable, Sendable {
    package var start: UInt64
    package var endExclusive: UInt64

    package init(start: UInt64, endExclusive: UInt64) {
        self.start = start
        self.endExclusive = max(start, endExclusive)
    }

    package var length: UInt64 {
        endExclusive >= start ? (endExclusive - start) : 0
    }
}

package struct DisjointByteIntervals: Codable, Equatable, Sendable {
    package private(set) var intervals: [ByteInterval] = []
    private var cachedTotalCoveredBytes: UInt64 = 0

    private enum CodingKeys: String, CodingKey {
        case intervals
    }

    package static func == (lhs: DisjointByteIntervals, rhs: DisjointByteIntervals) -> Bool {
        lhs.intervals == rhs.intervals
    }

    package init(intervals: [ByteInterval] = []) {
        for span in intervals where span.endExclusive > span.start {
            insert(start: span.start, endExclusive: span.endExclusive)
        }
    }

    package init(from decoder: Decoder) throws {
        if let keyed = try? decoder.container(keyedBy: CodingKeys.self),
           let spans = try? keyed.decode([ByteInterval].self, forKey: .intervals) {
            self.init(intervals: spans)
            return
        }
        let single = try decoder.singleValueContainer()
        let spans = try single.decode([ByteInterval].self)
        self.init(intervals: spans)
    }

    package func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(intervals, forKey: .intervals)
    }

    package var isEmpty: Bool {
        intervals.isEmpty
    }

    package var upperBoundExclusive: UInt64 {
        intervals.last?.endExclusive ?? 0
    }

    package var totalCoveredBytes: UInt64 {
        cachedTotalCoveredBytes
    }

    package mutating func insert(start: UInt64, length: UInt64) {
        guard length > 0 else { return }
        let (end, overflow) = start.addingReportingOverflow(length)
        insert(start: start, endExclusive: overflow ? UInt64.max : end)
    }

    package mutating func insert(start: UInt64, endExclusive: UInt64) {
        guard endExclusive > start else { return }
        let count = intervals.count
        if count == 0 {
            intervals.append(ByteInterval(start: start, endExclusive: endExclusive))
            cachedTotalCoveredBytes = endExclusive - start
            return
        }

        // O(1) fast path for sequential appends / tail extensions (most common streaming/download case)
        let lastIdx = count - 1
        let last = intervals[lastIdx]
        if start > last.endExclusive {
            intervals.append(ByteInterval(start: start, endExclusive: endExclusive))
            cachedTotalCoveredBytes &+= (endExclusive - start)
            return
        }
        if start >= last.start {
            if endExclusive <= last.endExclusive {
                return
            }
            let added = endExclusive - last.endExclusive
            intervals[lastIdx].endExclusive = endExclusive
            cachedTotalCoveredBytes &+= added
            return
        }

        // Binary search for first index where intervals[idx].endExclusive >= start
        var lo = 0
        var hi = count
        while lo < hi {
            let mid = (lo + hi) >> 1
            if intervals[mid].endExclusive < start {
                lo = mid + 1
            } else {
                hi = mid
            }
        }

        // Fast-path: strictly before intervals[lo] with no overlap/touch
        if lo < count && endExclusive < intervals[lo].start {
            intervals.insert(ByteInterval(start: start, endExclusive: endExclusive), at: lo)
            cachedTotalCoveredBytes &+= (endExclusive - start)
            return
        }

        var newStart = start
        var newEnd = endExclusive
        var mergeEnd = lo
        var removedBytes: UInt64 = 0
        while mergeEnd < count && intervals[mergeEnd].start <= newEnd {
            let cur = intervals[mergeEnd]
            if cur.start < newStart { newStart = cur.start }
            if cur.endExclusive > newEnd { newEnd = cur.endExclusive }
            removedBytes &+= cur.length
            mergeEnd += 1
        }

        let merged = ByteInterval(start: newStart, endExclusive: newEnd)
        if mergeEnd == lo + 1 {
            intervals[lo] = merged
        } else {
            intervals.replaceSubrange(lo..<mergeEnd, with: CollectionOfOne(merged))
        }
        cachedTotalCoveredBytes = cachedTotalCoveredBytes &- removedBytes &+ merged.length
    }

    package mutating func clamp(to totalSize: UInt64) {
        guard totalSize > 0 else {
            intervals.removeAll()
            cachedTotalCoveredBytes = 0
            return
        }
        guard let last = intervals.last, last.endExclusive > totalSize else { return }
        // Binary search for first interval with start >= totalSize
        var lo = 0
        var hi = intervals.count
        while lo < hi {
            let mid = (lo + hi) >> 1
            if intervals[mid].start < totalSize {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        if lo < intervals.count {
            for idx in lo..<intervals.count {
                cachedTotalCoveredBytes &-= intervals[idx].length
            }
            intervals.removeSubrange(lo..<intervals.count)
        }
        if let tailIdx = intervals.indices.last, intervals[tailIdx].endExclusive > totalSize {
            let trim = intervals[tailIdx].endExclusive - totalSize
            intervals[tailIdx].endExclusive = totalSize
            cachedTotalCoveredBytes &-= trim
        }
    }

    package func contiguousAvailable(from offset: UInt64) -> UInt64 {
        var low = 0
        var high = intervals.count - 1
        while low <= high {
            let mid = (low + high) >> 1
            let cur = intervals[mid]
            if offset < cur.start {
                if mid == 0 { break }
                high = mid - 1
            } else if offset >= cur.endExclusive {
                low = mid + 1
            } else {
                return cur.endExclusive - offset
            }
        }
        return 0
    }

    package func contains(start: UInt64, endExclusive: UInt64) -> Bool {
        guard endExclusive > start else { return true }
        return contiguousAvailable(from: start) >= (endExclusive - start)
    }

    package func isComplete(totalSize: UInt64) -> Bool {
        totalSize > 0 && intervals.count == 1 && intervals[0].start == 0 && intervals[0].endExclusive >= totalSize
    }

    package func missingRanges(in start: UInt64, endExclusive: UInt64) -> [ByteInterval] {
        guard endExclusive > start else { return [] }
        var cursor = start
        var missing: [ByteInterval] = []
        // Binary search for first interval with endExclusive > start
        var lo = 0
        var hi = intervals.count
        while lo < hi {
            let mid = (lo + hi) >> 1
            if intervals[mid].endExclusive <= start {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        var idx = lo
        while idx < intervals.count {
            let span = intervals[idx]
            if span.start >= endExclusive { break }
            if span.start > cursor {
                missing.append(ByteInterval(start: cursor, endExclusive: min(span.start, endExclusive)))
            }
            if span.endExclusive > cursor {
                cursor = span.endExclusive
            }
            if cursor >= endExclusive { break }
            idx += 1
        }
        if cursor < endExclusive {
            missing.append(ByteInterval(start: cursor, endExclusive: endExclusive))
        }
        return missing
    }
}

package struct ParsedByteRange: Equatable, Sendable {
    package let start: UInt64
    package let end: UInt64?
    package let suffixLength: UInt64?

    package init(start: UInt64, end: UInt64?, suffixLength: UInt64? = nil) {
        self.start = start
        self.end = end
        self.suffixLength = suffixLength
    }

    package static func suffix(_ length: UInt64) -> ParsedByteRange {
        ParsedByteRange(start: 0, end: nil, suffixLength: length)
    }

    package var isSuffix: Bool {
        suffixLength != nil
    }

    package var headerValue: String {
        if let suffixLength {
            return "bytes=-\(suffixLength)"
        }
        if let end {
            return "bytes=\(start)-\(end)"
        }
        return "bytes=\(start)-"
    }

    /// Resolves this range against a known `totalLength > 0` into inclusive `(start, end)`.
    /// Returns `nil` when unsatisfiable (`416 Range Not Satisfiable`).
    package func resolve(totalLength: UInt64) -> (start: UInt64, end: UInt64)? {
        guard totalLength > 0 else { return nil }
        if let suffixLength {
            guard suffixLength > 0 else { return nil }
            let resolvedStart = totalLength > suffixLength ? (totalLength - suffixLength) : 0
            return (resolvedStart, totalLength - 1)
        }
        guard start < totalLength else { return nil }
        let resolvedEnd = min(end ?? (totalLength - 1), totalLength - 1)
        guard resolvedEnd >= start else { return nil }
        return (start, resolvedEnd)
    }
}

package struct ParsedContentRange: Equatable, Sendable {
    package let start: UInt64
    package let end: UInt64
    package let totalLength: UInt64?
}

package enum RangeHeaderValidator {
    /// Parse single-range `bytes=start-[end]` or RFC 9110 suffix range `bytes=-N` (`N > 0`).
    /// Returns `nil` when absent or invalid (including `bytes=-0`).
    package static func parseRequestRange(_ rawHeader: String?) -> ParsedByteRange? {
        guard let raw = rawHeader?.trimmingCharacters(in: .whitespacesAndNewlines),
              raw.lowercased().hasPrefix("bytes="),
              !raw.contains(",") else {
            return nil
        }
        let spec = raw.dropFirst("bytes=".count)
        let parts = spec.split(separator: "-", maxSplits: 1, omittingEmptySubsequences: false)
        guard parts.count == 2 else {
            return nil
        }
        if parts[0].isEmpty {
            guard let suffixLen = UInt64(parts[1]), suffixLen > 0 else {
                return nil
            }
            return ParsedByteRange.suffix(suffixLen)
        }
        guard let start = UInt64(parts[0]),
              parts[1].isEmpty || UInt64(parts[1]) != nil else {
            return nil
        }
        let end = parts[1].isEmpty ? nil : UInt64(parts[1])
        if let end, end < start { return nil }
        return ParsedByteRange(start: start, end: end)
    }

    package static func parseContentRange(_ rawHeader: String?) -> ParsedContentRange? {
        guard let raw = rawHeader?.trimmingCharacters(in: .whitespacesAndNewlines) else {
            return nil
        }
        let lower = raw.lowercased()
        guard lower.hasPrefix("bytes ") else { return nil }
        let rest = raw.dropFirst("bytes ".count).trimmingCharacters(in: .whitespaces)
        let slashParts = rest.split(separator: "/", maxSplits: 1)
        guard slashParts.count == 2 else { return nil }
        let span = slashParts[0].split(separator: "-", maxSplits: 1)
        guard span.count == 2,
              let start = UInt64(span[0]),
              let end = UInt64(span[1]),
              end >= start else {
            return nil
        }
        let total: UInt64?
        if slashParts[1] == "*" {
            total = nil
        } else {
            guard let parsedTotal = UInt64(slashParts[1]), parsedTotal > end else {
                return nil
            }
            total = parsedTotal
        }
        return ParsedContentRange(start: start, end: end, totalLength: total)
    }

    /// Extracts authoritative full asset byte length ONLY from `Content-Range` `/total` on `206`
    /// or `Content-Length` on un-ranged `200 OK`.
    package static func extractFullAssetLength(
        statusCode: Int,
        requestHadRange: Bool,
        contentRangeHeader: String?,
        contentLengthHeader: String?
    ) -> UInt64? {
        if statusCode == 206 {
            return parseContentRange(contentRangeHeader)?.totalLength
        }
        if statusCode == 200 && !requestHadRange {
            if let raw = contentLengthHeader?.trimmingCharacters(in: .whitespacesAndNewlines),
               let val = UInt64(raw), val > 0 {
                return val
            }
        }
        return nil
    }

    /// Validates an upstream non-zero or resume response at `expectedStartOffset`.
    /// When `expectedStartOffset > 0`, upstream MUST return `206 Partial Content` with matching `Content-Range` start!
    package static func validateResumeResponse(
        expectedStartOffset: UInt64,
        statusCode: Int,
        contentRangeHeader: String?
    ) throws {
        if expectedStartOffset == 0 {
            guard statusCode == 200 || statusCode == 206 else {
                throw CloudTuneError.httpStatus(statusCode, "上游流响应状态异常")
            }
            if statusCode == 206,
               let rawCR = contentRangeHeader?.trimmingCharacters(in: .whitespacesAndNewlines),
               !rawCR.isEmpty {
                guard let cr = parseContentRange(rawCR), cr.start == 0 else {
                    throw CloudTuneError.protocolError("上游 206 Content-Range 起点与偏移 0 不匹配")
                }
            }
            return
        }
        guard statusCode == 206 else {
            throw CloudTuneError.protocolError("断点续传要求 HTTP 206，但上游返回 \(statusCode)，已中止以防缓存错位拼接")
        }
        guard let cr = parseContentRange(contentRangeHeader), cr.start == expectedStartOffset else {
            throw CloudTuneError.protocolError("上游 Content-Range 起点与续传偏移 \(expectedStartOffset) 不匹配")
        }
    }

    /// Validates an upstream response to a suffix range request `bytes=-N` (`N > 0`).
    /// Upstream MUST return `206` with `Content-Range: bytes S-E/T` where `E + 1 == T` and `S == (T > N ? T - N : 0)`.
    @discardableResult
    package static func validateSuffixResponse(
        suffixLength: UInt64,
        statusCode: Int,
        contentRangeHeader: String?
    ) throws -> ParsedContentRange {
        guard suffixLength > 0 else {
            throw CloudTuneError.invalidRequest("无效的后缀 Range 请求长度")
        }
        guard statusCode == 206 else {
            throw CloudTuneError.protocolError("后缀 Range 请求要求 HTTP 206，但上游返回 \(statusCode)")
        }
        guard let cr = parseContentRange(contentRangeHeader),
              let total = cr.totalLength,
              total > 0 else {
            throw CloudTuneError.protocolError("上游后缀 Range 响应缺少有效总长度")
        }
        let expectedStart = total > suffixLength ? (total - suffixLength) : 0
        guard cr.end == total - 1, cr.start == expectedStart else {
            throw CloudTuneError.protocolError(
                "上游后缀 Content-Range (\(cr.start)-\(cr.end)/\(total)) 与 bytes=-\(suffixLength) 不匹配"
            )
        }
        return cr
    }

    package static func splitByteRanges(totalSize: UInt64, partCount: Int) -> [(start: UInt64, end: UInt64)] {
        guard totalSize > 0 else { return [] }
        let parts = max(1, partCount)
        let partSize = (totalSize + UInt64(parts) - 1) / UInt64(parts)
        var result: [(UInt64, UInt64)] = []
        var start: UInt64 = 0
        while start < totalSize {
            let end = min(start + partSize - 1, totalSize - 1)
            result.append((start, end))
            start = end + 1
        }
        return result
    }
}

package enum PlaybackRecoveryState: String, Equatable, Sendable {
    case idle
    case playing
    case bufferingRetry
    case waitingForNetwork
    case onlineBackoffRetry
    case recoveringPosition
    case failedPermanent
}

package enum RecoveryRetryPolicy {
    package static let defaultStreamSliceDeadlineSeconds: Double = 18.0
    package static let defaultApiDeadlineSeconds: Double = 12.0
    package static let maxOnlineBackoffAttempts: Int = 12
    package static let urlRefreshTriggerStatusCodes: Set<Int> = [401, 403, 404, 410, 502, 503, 504]
    package static let retryableTransientStatusCodes: Set<Int> = [408, 429, 500, 502, 503, 504]

    package static func isConnectivityError(_ error: Error) -> Bool {
        guard let code = (error as? URLError)?.code else { return false }
        return [
            .notConnectedToInternet, .networkConnectionLost, .timedOut, .cannotConnectToHost,
            .cannotFindHost, .dnsLookupFailed, .dataNotAllowed, .internationalRoamingOff
        ].contains(code)
    }

    package static func shouldTriggerURLRefresh(statusCode: Int) -> Bool {
        urlRefreshTriggerStatusCodes.contains(statusCode)
    }

    package static func parseRetryAfterSeconds(from headers: [String: String], maxCapSeconds: Double = 10.0) -> Double? {
        guard let raw = Cloud189Protocol.headerValue(in: headers, name: "retry-after") else {
            return nil
        }
        if let secs = Double(raw), secs.isFinite, secs >= 0 {
            return min(secs, maxCapSeconds)
        }
        return nil
    }

    package static func backoffDelayMilliseconds(
        attempt: Int,
        baseMs: Int = 250,
        maxMs: Int = 4_000,
        retryAfterSeconds: Double? = nil,
        remainingDeadlineMs: Int
    ) -> Int? {
        guard remainingDeadlineMs > 0 else { return nil }
        let clampedAttempt = max(1, min(attempt, 8))
        let expMs = min(maxMs, baseMs * (1 << (clampedAttempt - 1)))
        let jitterSpan = max(1, expMs / 4)
        let jittered = expMs - jitterSpan / 2 + Int.random(in: 0...jitterSpan)
        let requestedMs = retryAfterSeconds.map { Int(($0 * 1000.0).rounded()) } ?? jittered
        let finalMs = max(50, min(requestedMs, remainingDeadlineMs))
        return finalMs
    }

    package static func onlineBackoffDelayMilliseconds(attempt: Int, baseMs: Int = 2_000, maxMs: Int = 30_000) -> Int {
        let clamped = max(1, min(attempt, 6))
        return min(maxMs, baseMs * (1 << (clamped - 1)))
    }
}

package enum PlaybackFailureAction: Equatable, Sendable {
    case fallbackToStreamProxyOnce
    case fallbackToFullDownloadOnce
    case stopImmediatelyUnsupportedCodec(String)
    case retryTransientAfterDelay(attempt: Int)
    case stopAfterMaxRetries
}

package enum PlaybackDecisionPolicy {
    package static let maxRecoveryAttempts: Int = 6

    /// Determines whether a track should be downloaded in full before playback starts.
    /// In `.streamCache`, tracks of ALL sizes stream immediately through `MediaCacheSession`.
    package static func shouldDownloadBeforePlayback(
        mode: PlaybackMode,
        sizeBytes: UInt64,
        forceStreamProxy: Bool
    ) -> Bool {
        if forceStreamProxy {
            return false
        }
        return mode == .downloadFirst
    }

    private static func buildUnsupportedCodecStop(
        fileName: String,
        wasLoopbackStream: Bool,
        isDecodeOrContainerCorrupt: Bool,
        diagnosticDetail: String?
    ) -> PlaybackFailureAction {
        let ext = (fileName as NSString).pathExtension.lowercased()
        let suffix = ext.isEmpty ? "当前格式" : ".\(ext)"
        let diag = diagnosticDetail?.trimmingCharacters(in: .whitespacesAndNewlines)
        let diagPart = (diag?.isEmpty == false) ? " [\(diag!)]" : ""
        if isDecodeOrContainerCorrupt {
            let prefix = wasLoopbackStream ? "音频流解码或封装异常" : "本地完整文件解码或封装异常"
            return .stopImmediatelyUnsupportedCodec(
                "\(prefix)（\(suffix)），已停止自动重试，请确认文件完整或使用外部播放器打开。\(diagPart)"
            )
        }
        let prefix = wasLoopbackStream ? "音频编码不受系统解码器支持" : "本地完整文件编码不受系统解码器支持"
        return .stopImmediatelyUnsupportedCodec(
            "\(prefix)（\(suffix)），已停止自动重试，请使用外部播放器打开。\(diagPart)"
        )
    }

    package static func classifyPlaybackFailure(
        fileName: String,
        wasLoopbackStream: Bool,
        wasDownloadPhaseTimeout: Bool,
        isDecodeOrFormatUnsupported: Bool,
        priorAttemptCount: Int,
        isDefinitiveCodecUnsupported: Bool = false,
        isDecodeOrContainerCorrupt: Bool = false,
        diagnosticDetail: String? = nil
    ) -> PlaybackFailureAction {
        if wasDownloadPhaseTimeout && !wasLoopbackStream && priorAttemptCount == 0 {
            return .fallbackToStreamProxyOnce
        }
        if isDefinitiveCodecUnsupported {
            return buildUnsupportedCodecStop(
                fileName: fileName,
                wasLoopbackStream: wasLoopbackStream,
                isDecodeOrContainerCorrupt: false,
                diagnosticDetail: diagnosticDetail
            )
        }
        if isDecodeOrFormatUnsupported {
            if wasLoopbackStream && priorAttemptCount == 0 {
                return .fallbackToFullDownloadOnce
            }
            return buildUnsupportedCodecStop(
                fileName: fileName,
                wasLoopbackStream: wasLoopbackStream,
                isDecodeOrContainerCorrupt: isDecodeOrContainerCorrupt,
                diagnosticDetail: diagnosticDetail
            )
        }
        if priorAttemptCount >= maxRecoveryAttempts {
            return .stopAfterMaxRetries
        }
        return .retryTransientAfterDelay(attempt: priorAttemptCount + 1)
    }
}
