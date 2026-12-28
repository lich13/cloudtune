import Foundation
import Network

/// Observes system network reachability and active interface transitions (Wi-Fi <-> Cellular <-> Wired).
/// Maintains a monotonic `networkEpoch` so in-flight requests from an older network interface can be
/// immediately cancelled upon switching networks or coming back online.
package final class NetworkPathMonitor: @unchecked Sendable {
    package struct Snapshot: Equatable, Sendable {
        package let isOnline: Bool
        package let networkEpoch: UInt64
        package let interfaceKey: String

        package init(isOnline: Bool, networkEpoch: UInt64, interfaceKey: String) {
            self.isOnline = isOnline
            self.networkEpoch = networkEpoch
            self.interfaceKey = interfaceKey
        }
    }

    private let lock = NSLock()
    private let queue = DispatchQueue(label: "com.gosu.cloudtune.network-monitor", qos: .utility)
    private var monitor: NWPathMonitor?
    private var started = false
    private var hasReceivedInitialPath = false
    private var currentIsOnline: Bool = true
    private var currentEpoch: UInt64 = 1
    private var currentInterfaceKey: String = "initial"
    private var listeners: [UUID: @Sendable (Snapshot, Bool) -> Void] = [:]

    package init() {}

    deinit {
        stop()
    }

    package var isOnline: Bool {
        lock.withLock { currentIsOnline }
    }

    package var networkEpoch: UInt64 {
        lock.withLock { currentEpoch }
    }

    package var snapshot: Snapshot {
        lock.withLock {
            Snapshot(isOnline: currentIsOnline, networkEpoch: currentEpoch, interfaceKey: currentInterfaceKey)
        }
    }

    package func start() {
        let shouldStart: Bool = lock.withLock {
            guard !started else { return false }
            started = true
            return true
        }
        guard shouldStart else { return }
        let nwMonitor = NWPathMonitor()
        nwMonitor.pathUpdateHandler = { [weak self] path in
            let online = (path.status == .satisfied)
            let iface = Self.interfaceKey(for: path)
            self?.applyPathUpdate(isOnline: online, interfaceKey: iface)
        }
        lock.withLock {
            monitor = nwMonitor
        }
        nwMonitor.start(queue: queue)
    }

    package func stop() {
        let toCancel: NWPathMonitor? = lock.withLock {
            started = false
            let m = monitor
            monitor = nil
            return m
        }
        toCancel?.cancel()
    }

    /// Registers a callback invoked on `(snapshot, didEpochAdvance)`. Returns a token to unregister.
    @discardableResult
    package func addListener(_ callback: @escaping @Sendable (Snapshot, Bool) -> Void) -> UUID {
        let id = UUID()
        lock.withLock {
            listeners[id] = callback
        }
        return id
    }

    package func removeListener(_ id: UUID) {
        lock.withLock {
            _ = listeners.removeValue(forKey: id)
        }
    }

    /// Returns at once while online; otherwise suspends until the network is back or the task is cancelled.
    package func waitUntilOnline() async throws {
        let (changes, continuation) = AsyncStream.makeStream(of: Bool.self)
        let listenerID = addListener { snapshot, _ in continuation.yield(snapshot.isOnline) }
        defer { removeListener(listenerID) }
        if isOnline { return }
        for await online in changes where online { break }
        try Task.checkCancellation()
    }

    /// Deterministic test hook for simulating offline/online transitions and Wi-Fi <-> Cellular handoffs.
    package func simulatePathChangeForTest(isOnline: Bool, interfaceKey: String) {
        applyPathUpdate(isOnline: isOnline, interfaceKey: interfaceKey)
    }

    private func applyPathUpdate(isOnline: Bool, interfaceKey: String) {
        let (snap, epochAdvanced, callbacks): (Snapshot, Bool, [@Sendable (Snapshot, Bool) -> Void]) = lock.withLock {
            let prevOnline = currentIsOnline
            let prevIface = currentInterfaceKey
            let first = !hasReceivedInitialPath
            hasReceivedInitialPath = true

            var advanced = false
            if !first {
                let reconnected = !prevOnline && isOnline
                let switchedInterface = isOnline && prevOnline && prevIface != interfaceKey
                if reconnected || switchedInterface {
                    currentEpoch &+= 1
                    advanced = true
                }
            }
            currentIsOnline = isOnline
            currentInterfaceKey = interfaceKey
            let changed = first || prevOnline != isOnline || prevIface != interfaceKey || advanced
            let s = Snapshot(isOnline: currentIsOnline, networkEpoch: currentEpoch, interfaceKey: currentInterfaceKey)
            return (s, advanced, changed ? Array(listeners.values) : [])
        }
        guard !callbacks.isEmpty else { return }
        for cb in callbacks {
            cb(snap, epochAdvanced)
        }
    }

    private static func interfaceKey(for path: NWPath) -> String {
        if path.status != .satisfied {
            return "offline"
        }
        if path.usesInterfaceType(.wiredEthernet) { return "wired" }
        if path.usesInterfaceType(.wifi) { return "wifi" }
        if path.usesInterfaceType(.cellular) { return "cellular" }
        if path.usesInterfaceType(.loopback) { return "loopback" }
        return "other"
    }
}
