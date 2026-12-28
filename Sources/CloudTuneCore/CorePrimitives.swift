import Darwin
import Foundation
import os

package enum CloudHTTPHeaders {
    package static let sensitiveAuthHeaders: [String] = [
        "SessionKey",
        "Signature",
        "Authorization",
        "Cookie",
        "Reqid",
        "lt"
    ]
}

package enum CoreDiagLog {
    private static let logger = Logger(subsystem: "com.gosu.cloudtune", category: "core")

    package static func ioWarning(_ context: String, error: Error) {
        let ns = error as NSError
        logger.warning("\(context, privacy: .public) failed (domain=\(ns.domain, privacy: .public), code=\(ns.code))")
    }

    package static func ioErrno(_ context: String, code: Int32) {
        logger.warning("\(context, privacy: .public) failed (errno=\(code))")
    }
}

package enum POSIXFileIO {
    @discardableResult
    package static func pwriteAll(
        fd: Int32,
        data: Data,
        offset: UInt64,
        errorPrefix: String = "定位写入文件失败"
    ) throws -> Int {
        guard !data.isEmpty else { return 0 }
        return try data.withUnsafeBytes { rawBuf in
            guard let base = rawBuf.baseAddress else { return 0 }
            var remaining = rawBuf.count
            var localOff = 0
            while remaining > 0 {
                let n = Darwin.pwrite(fd, base.advanced(by: localOff), remaining, off_t(offset + UInt64(localOff)))
                if n < 0 {
                    if errno == EINTR { continue }
                    let err = errno
                    throw CloudTuneError.storageError("\(errorPrefix) (errno=\(err))")
                }
                if n == 0 {
                    throw CloudTuneError.storageError("\(errorPrefix) (返回 0 字节)")
                }
                localOff += n
                remaining -= n
            }
            return localOff
        }
    }

    package static func preadBytes(
        fd: Int32,
        offset: UInt64,
        length: Int,
        errorPrefix: String = "读取缓存文件失败"
    ) throws -> Data {
        guard length > 0 else { return Data() }
        var buf = Data(count: length)
        let n = try buf.withUnsafeMutableBytes { rawBuf -> Int in
            guard let base = rawBuf.baseAddress else { return 0 }
            while true {
                let r = Darwin.pread(fd, base, length, off_t(offset))
                if r < 0 {
                    if errno == EINTR { continue }
                    let err = errno
                    throw CloudTuneError.storageError("\(errorPrefix) (errno=\(err))")
                }
                return r
            }
        }
        if n < length {
            buf.removeSubrange(n..<length)
        }
        return buf
    }
}

package struct EMARateMeter: Sendable {
    package static let defaultTauSeconds: Double = 2.0

    package private(set) var emaBytesPerSecond: Double = 0
    package private(set) var bytesPerSecond: UInt64 = 0
    package private(set) var lastSampleInstant: ContinuousClock.Instant

    package init(now: ContinuousClock.Instant = .now) {
        self.lastSampleInstant = now
    }

    package static func durationSeconds(_ duration: Duration) -> Double {
        Double(duration.components.seconds) + Double(duration.components.attoseconds) / 1e18
    }

    package static func updateEMA(
        previousEMA: Double,
        windowBytes: UInt64,
        elapsedSeconds: Double,
        tauSeconds: Double = defaultTauSeconds
    ) -> Double {
        guard elapsedSeconds > 0 else { return previousEMA }
        let instRate = Double(windowBytes) / elapsedSeconds
        guard previousEMA > 0 else { return instRate }
        let alpha = 1.0 - Foundation.exp(-elapsedSeconds / tauSeconds)
        return previousEMA + alpha * (instRate - previousEMA)
    }

    @discardableResult
    package mutating func recordWindow(
        bytes: UInt64,
        now: ContinuousClock.Instant = .now,
        minWindow: Duration = .milliseconds(200),
        tauSeconds: Double = defaultTauSeconds
    ) -> Bool {
        let elapsed = lastSampleInstant.duration(to: now)
        let secs = Self.durationSeconds(elapsed)
        if elapsed >= minWindow {
            emaBytesPerSecond = Self.updateEMA(
                previousEMA: emaBytesPerSecond,
                windowBytes: bytes,
                elapsedSeconds: secs,
                tauSeconds: tauSeconds
            )
            bytesPerSecond = UInt64(max(0, emaBytesPerSecond.rounded()))
            lastSampleInstant = now
            return true
        } else if bytesPerSecond == 0 && secs >= 0.01 && bytes > 0 {
            let initial = Double(bytes) / secs
            emaBytesPerSecond = initial
            bytesPerSecond = UInt64(initial.rounded())
        }
        return false
    }
}

/// Shared single-flight request coalescer with ref-counted waiter cancellation:
/// cancelling one waiter never aborts the upstream task while other waiters remain;
/// cancelling the last remaining waiter cancels upstream immediately.
package final class SingleFlightCoalescer<Key: Hashable & Sendable, Value: Sendable>: @unchecked Sendable {
    private final class Flight {
        let id = UUID()
        var waiters: [UUID: CheckedContinuation<Value, Error>] = [:]
        var task: Task<Void, Never>?
    }

    private final class WaiterState: @unchecked Sendable {
        var cancelled = false
        var registered = false
    }

    private enum RegistrationOutcome {
        case cancelledBeforeRegister
        case joinedExisting
        case spawned(Flight)
    }

    private let lock = NSLock()
    private var flights: [Key: Flight] = [:]
#if DEBUG
    private var _beforeRegisterHookForTest: (@Sendable () -> Void)?
    package var beforeRegisterHookForTest: (@Sendable () -> Void)? {
        get { lock.withLock { _beforeRegisterHookForTest } }
        set { lock.withLock { _beforeRegisterHookForTest = newValue } }
    }
#endif

    package init() {}

    package func run(
        key: Key,
        operation: @escaping @Sendable () async throws -> Value
    ) async throws -> Value {
        try Task.checkCancellation()
        let waiterID = UUID()
        let waiterState = WaiterState()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Value, Error>) in
#if DEBUG
                let hook = lock.withLock { _beforeRegisterHookForTest }
                hook?()
#endif
                let outcome: RegistrationOutcome = lock.withLock {
                    if waiterState.cancelled || Task.isCancelled {
                        waiterState.cancelled = true
                        return .cancelledBeforeRegister
                    }
                    waiterState.registered = true
                    if let existing = flights[key] {
                        existing.waiters[waiterID] = continuation
                        return .joinedExisting
                    }
                    let created = Flight()
                    created.waiters[waiterID] = continuation
                    flights[key] = created
                    return .spawned(created)
                }
                switch outcome {
                case .cancelledBeforeRegister:
                    continuation.resume(throwing: CancellationError())
                case .joinedExisting:
                    break
                case .spawned(let flight):
                    let flightID = flight.id
                    let task = Task<Void, Never> { [weak self] in
                        let result: Result<Value, Error>
                        do {
                            result = .success(try await operation())
                        } catch {
                            result = .failure(error)
                        }
                        self?.completeFlight(key: key, flightID: flightID, result: result)
                    }
                    let cancelNow = lock.withLock { () -> Bool in
                        guard flights[key]?.id == flightID else { return true }
                        flight.task = task
                        return false
                    }
                    if cancelNow {
                        task.cancel()
                    }
                }
            }
        } onCancel: {
            self.cancelWaiter(key: key, waiterID: waiterID, state: waiterState)
        }
    }

    package func isInFlight(key: Key) -> Bool {
        lock.withLock { flights[key] != nil }
    }

    package func cancelAll() {
        let drained: [Flight] = lock.withLock {
            let all = Array(flights.values)
            flights.removeAll()
            return all
        }
        for flight in drained {
            flight.task?.cancel()
            for cont in flight.waiters.values {
                cont.resume(throwing: CancellationError())
            }
        }
    }

    private func completeFlight(key: Key, flightID: UUID, result: Result<Value, Error>) {
        let waiters: [CheckedContinuation<Value, Error>] = lock.withLock {
            guard let active = flights[key], active.id == flightID else { return [] }
            flights.removeValue(forKey: key)
            let list = Array(active.waiters.values)
            active.waiters.removeAll()
            return list
        }
        for cont in waiters {
            cont.resume(with: result)
        }
    }

    private func cancelWaiter(key: Key, waiterID: UUID, state: WaiterState) {
        let (removed, taskToCancel): (CheckedContinuation<Value, Error>?, Task<Void, Never>?) = lock.withLock {
            state.cancelled = true
            guard state.registered,
                  let active = flights[key],
                  let cont = active.waiters.removeValue(forKey: waiterID) else {
                return (nil, nil)
            }
            if active.waiters.isEmpty {
                flights.removeValue(forKey: key)
                return (cont, active.task)
            }
            return (cont, nil)
        }
        taskToCancel?.cancel()
        removed?.resume(throwing: CancellationError())
    }
}
