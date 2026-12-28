import Darwin
import Foundation

package struct StreamSourceRegistration: Sendable {
    package let registrationID: UUID
    package let token: String
    package let accountHash: String
    package let trackId: String
    package var remoteURL: URL
    package let cacheDestinationURL: URL
    package let expectedSize: UInt64
    package let fileName: String
    package let cacheLimitBytes: UInt64
    package let cacheThreads: Int

    package init(
        token: String = UUID().uuidString.lowercased(),
        accountHash: String,
        trackId: String,
        remoteURL: URL,
        cacheDestinationURL: URL,
        expectedSize: UInt64,
        fileName: String,
        cacheLimitBytes: UInt64,
        cacheThreads: Int = AccountSettings.defaultCacheThreads
    ) {
        self.registrationID = UUID()
        self.token = token
        self.accountHash = accountHash
        self.trackId = trackId
        self.remoteURL = remoteURL
        self.cacheDestinationURL = cacheDestinationURL
        self.expectedSize = expectedSize
        self.fileName = fileName
        self.cacheLimitBytes = cacheLimitBytes
        self.cacheThreads = max(1, min(cacheThreads, AccountSettings.maxCacheThreads))
    }
}

package struct AssetVersionValidator: Codable, Equatable, Sendable {
    package let etag: String?
    package let lastModified: String?

    package init(etag: String? = nil, lastModified: String? = nil) {
        let trimmedEtag = etag?.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedLastMod = lastModified?.trimmingCharacters(in: .whitespacesAndNewlines)
        self.etag = (trimmedEtag?.isEmpty == false) ? trimmedEtag : nil
        self.lastModified = (trimmedLastMod?.isEmpty == false) ? trimmedLastMod : nil
    }

    package static func from(headers: [String: String]) -> AssetVersionValidator? {
        let etag = Cloud189Protocol.headerValue(in: headers, name: "etag")
        let lastMod = Cloud189Protocol.headerValue(in: headers, name: "last-modified")
        guard etag != nil || lastMod != nil else { return nil }
        return AssetVersionValidator(etag: etag, lastModified: lastMod)
    }

    package static func isWeakEtag(_ raw: String?) -> Bool {
        guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty else {
            return false
        }
        return trimmed.hasPrefix("W/") || trimmed.hasPrefix("w/")
    }

    package func matches(_ other: AssetVersionValidator?) -> Bool {
        // RFC 9110 §8.8.3.2 & §15.3.7.3: Byte-range splicing requires strong validator comparison.
        // Never strip W/ prefixes to equate weak ETags with strong or weak ETags, and never
        // blind-splice when one response provides a validator and another omits it or mismatches.
        let raw1 = etag?.trimmingCharacters(in: .whitespacesAndNewlines)
        let e1 = (raw1?.isEmpty == false) ? raw1 : nil
        let raw2 = other?.etag?.trimmingCharacters(in: .whitespacesAndNewlines)
        let e2 = (raw2?.isEmpty == false) ? raw2 : nil
        if e1 != nil || e2 != nil {
            guard let e1, let e2 else { return false }
            if Self.isWeakEtag(e1) || Self.isWeakEtag(e2) {
                return false
            }
            return e1 == e2
        }
        let m1 = lastModified?.trimmingCharacters(in: .whitespacesAndNewlines)
        let m2 = other?.lastModified?.trimmingCharacters(in: .whitespacesAndNewlines)
        if let m1, !m1.isEmpty {
            guard let m2, !m2.isEmpty else { return false }
            return m1 == m2
        }
        if let m2, !m2.isEmpty {
            return false
        }
        return true
    }
}

package struct OpenedUpstreamStream: Sendable {
    package let statusCode: Int
    package let headers: [String: String]
    package let finalURL: URL
    package let totalSize: UInt64?
    package let supportsRange: Bool
    package let validator: AssetVersionValidator?
    package let chunks: AsyncThrowingStream<Data, Error>

    package init(
        statusCode: Int,
        headers: [String: String],
        finalURL: URL,
        requestHadRange: Bool = false,
        chunks: AsyncThrowingStream<Data, Error>
    ) {
        self.statusCode = statusCode
        self.headers = headers
        self.finalURL = finalURL
        self.totalSize = RangeHeaderValidator.extractFullAssetLength(
            statusCode: statusCode,
            requestHadRange: requestHadRange || statusCode == 206,
            contentRangeHeader: Cloud189Protocol.headerValue(in: headers, name: "content-range"),
            contentLengthHeader: Cloud189Protocol.headerValue(in: headers, name: "content-length")
        )
        let acceptRanges = Cloud189Protocol.headerValue(in: headers, name: "accept-ranges")?.lowercased()
        self.supportsRange = (statusCode == 206) || (acceptRanges == "bytes")
        self.validator = AssetVersionValidator.from(headers: headers)
        self.chunks = chunks
    }
}

package struct UpstreamConnectionMetricsSnapshot: Equatable, Sendable {
    package let reusedConnectionCount: Int
    package let freshConnectionCount: Int
}

package protocol UpstreamStreamFetcher: Sendable {
    func openUpstream(url: URL, rangeHeader: String?) async throws -> OpenedUpstreamStream
    /// `isUrgent` marks a request a reader is stalled on, so it is not queued behind bulk downloads to the same host.
    func openUpstream(url: URL, rangeHeader: String?, isUrgent: Bool) async throws -> OpenedUpstreamStream
}

extension UpstreamStreamFetcher {
    package func openUpstream(url: URL, rangeHeader: String?, isUrgent: Bool) async throws -> OpenedUpstreamStream {
        try await openUpstream(url: url, rangeHeader: rangeHeader)
    }
}

private final class UpstreamTaskContext: @unchecked Sendable {
    private let lock = NSLock()
    private weak var task: URLSessionDataTask?
    private let originalURL: URL
    let networkEpoch: UInt64
    private let highWaterMarkBytes: Int
    private let lowWaterMarkBytes: Int

    private var hasStarted = false
    private var isSuspended = false
    private var isFinished = false
    private var isCancelled = false
    private var completionError: Error?

    private var chunks: [Data] = []
    private var headIndex: Int = 0
    private var queuedBytes: Int = 0

    private var responseContinuation: CheckedContinuation<(Int, [String: String], URL), Error>?
    private var chunkContinuation: CheckedContinuation<Data?, Error>?

    init(
        task: URLSessionDataTask,
        originalURL: URL,
        networkEpoch: UInt64,
        highWaterMarkBytes: Int,
        lowWaterMarkBytes: Int
    ) {
        self.task = task
        self.originalURL = originalURL
        self.networkEpoch = networkEpoch
        self.highWaterMarkBytes = max(16 * 1024, highWaterMarkBytes)
        self.lowWaterMarkBytes = max(4 * 1024, min(lowWaterMarkBytes, self.highWaterMarkBytes / 2))
    }

    func startOrFailIfCancelled(continuation: CheckedContinuation<(Int, [String: String], URL), Error>) {
        let cancelErr: Error? = lock.withLock {
            if isCancelled {
                return completionError ?? CancellationError()
            }
            responseContinuation = continuation
            hasStarted = true
            return nil
        }
        if let cancelErr {
            continuation.resume(throwing: cancelErr)
        } else {
            task?.resume()
        }
    }

    func handleResponse(_ response: URLResponse, completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard let http = response as? HTTPURLResponse else {
            let pending = lock.withLock { () -> CheckedContinuation<(Int, [String: String], URL), Error>? in
                isFinished = true
                let err = CloudTuneError.protocolError("非 HTTP 媒体流响应")
                completionError = err
                let cont = responseContinuation
                responseContinuation = nil
                return cont
            }
            completionHandler(.cancel)
            pending?.resume(throwing: CloudTuneError.protocolError("非 HTTP 媒体流响应"))
            return
        }

        var headers: [String: String] = [:]
        headers.reserveCapacity(http.allHeaderFields.count)
        for (k, v) in http.allHeaderFields {
            headers[String(describing: k).lowercased()] = String(describing: v)
        }
        let resolvedFinalURL = Cloud189Protocol.normalizeMediaStreamURL(http.url ?? originalURL)

        let (cancelErr, pending) = lock.withLock { () -> (Error?, CheckedContinuation<(Int, [String: String], URL), Error>?) in
            let cont = responseContinuation
            responseContinuation = nil
            if isCancelled {
                return (completionError ?? CancellationError(), cont)
            }
            return (nil, cont)
        }
        if let cancelErr {
            completionHandler(.cancel)
            pending?.resume(throwing: cancelErr)
        } else {
            completionHandler(.allow)
            pending?.resume(returning: (http.statusCode, headers, resolvedFinalURL))
        }
    }

    func handleData(_ data: Data) {
        guard !data.isEmpty else { return }
        var waiterToResume: CheckedContinuation<Data?, Error>?

        lock.withLock {
            guard !isCancelled, !isFinished else { return }
            if let waiter = chunkContinuation {
                chunkContinuation = nil
                waiterToResume = waiter
                return
            }
            chunks.append(data)
            queuedBytes += data.count
            if !isSuspended && queuedBytes >= highWaterMarkBytes {
                isSuspended = true
                task?.suspend()
            }
        }

        if let waiterToResume {
            waiterToResume.resume(returning: data)
        }
    }

    func handleCompletion(error: Error?) {
        var respCont: CheckedContinuation<(Int, [String: String], URL), Error>?
        var chunkCont: CheckedContinuation<Data?, Error>?
        var shouldFailWithoutHeaders = false

        var cancelErrIfAny: Error?
        lock.withLock {
            guard !isFinished else { return }
            isFinished = true
            isSuspended = false
            if completionError == nil {
                completionError = error
            }
            if isCancelled {
                cancelErrIfAny = completionError ?? CancellationError()
            }
            if let rc = responseContinuation {
                responseContinuation = nil
                respCont = rc
                shouldFailWithoutHeaders = true
            } else if let cc = chunkContinuation {
                chunkContinuation = nil
                chunkCont = cc
            }
        }

        if let respCont {
            if let cancelErrIfAny {
                respCont.resume(throwing: cancelErrIfAny)
            } else if shouldFailWithoutHeaders {
                respCont.resume(throwing: error ?? CloudTuneError.protocolError("媒体流无响应头"))
            }
        } else if let chunkCont {
            if let cancelErrIfAny {
                chunkCont.resume(throwing: cancelErrIfAny)
            } else if let error {
                chunkCont.resume(throwing: error)
            } else {
                chunkCont.resume(returning: nil)
            }
        }
    }

    func nextChunk(onCancel: @Sendable @escaping () -> Void) async throws -> Data? {
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Data?, Error>) in
                var immediateResult: Result<Data?, Error>?

                lock.withLock {
                    if isCancelled {
                        immediateResult = .failure(completionError ?? CancellationError())
                        return
                    }
                    if headIndex < chunks.count {
                        let chunk = chunks[headIndex]
                        chunks[headIndex] = Data()
                        headIndex += 1
                        queuedBytes = max(0, queuedBytes - chunk.count)
                        if headIndex == chunks.count {
                            chunks.removeAll(keepingCapacity: true)
                            headIndex = 0
                        } else if headIndex >= 32 {
                            chunks.removeFirst(headIndex)
                            headIndex = 0
                        }
                        if isSuspended && !isFinished && queuedBytes <= lowWaterMarkBytes {
                            isSuspended = false
                            task?.resume()
                        }
                        immediateResult = .success(chunk)
                        return
                    }
                    if isFinished {
                        if let err = completionError {
                            immediateResult = .failure(err)
                        } else {
                            immediateResult = .success(nil)
                        }
                        return
                    }
                    if isSuspended {
                        isSuspended = false
                        task?.resume()
                    }
                    chunkContinuation = cont
                }

                if let immediateResult {
                    cont.resume(with: immediateResult)
                }
            }
        } onCancel: {
            onCancel()
        }
    }

    func cancel(with error: Error = CancellationError()) {
        var respCont: CheckedContinuation<(Int, [String: String], URL), Error>?
        var chunkCont: CheckedContinuation<Data?, Error>?

        lock.withLock {
            guard !isCancelled else { return }
            isCancelled = true
            completionError = error
            chunks.removeAll(keepingCapacity: false)
            headIndex = 0
            queuedBytes = 0
            if !isFinished {
                isFinished = true
                if hasStarted && isSuspended {
                    isSuspended = false
                    task?.resume()
                } else {
                    isSuspended = false
                }
                task?.cancel()
            }
            respCont = responseContinuation
            responseContinuation = nil
            chunkCont = chunkContinuation
            chunkContinuation = nil
        }

        respCont?.resume(throwing: error)
        chunkCont?.resume(throwing: error)
    }
}

private final class UpstreamStreamLifetimeBox: @unchecked Sendable {
    private let taskID: Int
    private let context: UpstreamTaskContext
    private let pool: UpstreamSessionPool

    init(taskID: Int, context: UpstreamTaskContext, pool: UpstreamSessionPool) {
        self.taskID = taskID
        self.context = context
        self.pool = pool
    }

    deinit {
        pool.cancelTask(id: taskID, fallbackContext: context)
    }

    func nextChunk() async throws -> Data? {
        let id = taskID
        let ctx = context
        let owner = pool
        return try await context.nextChunk {
            owner.cancelTask(id: id, fallbackContext: ctx)
        }
    }
}

package final class UpstreamSessionPool: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    package static let shared = UpstreamSessionPool()

    private let lock = NSLock()
    private var contextsByTaskID: [Int: UpstreamTaskContext] = [:]
    private var _session: URLSession?
    private var activeNetworkEpoch: UInt64 = 1
    private var reusedConnections: Int = 0
    private var freshConnections: Int = 0

    package func currentNetworkEpoch() -> UInt64 {
        lock.withLock { activeNetworkEpoch }
    }

    private func ensureSessionLocked() -> URLSession {
        if let existing = _session {
            return existing
        }
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        // Concurrency is GlobalTransferSemaphore's job; a lower cap here would leave permit holders queueing inside URLSession.
        config.httpMaximumConnectionsPerHost = GlobalTransferSemaphore.defaultUrgentPermits + GlobalTransferSemaphore.defaultSharedPermits
        config.timeoutIntervalForRequest = 30
        let delegateQueue = OperationQueue()
        delegateQueue.name = "com.gosu.cloudtune.upstream"
        delegateQueue.qualityOfService = .userInitiated
        delegateQueue.maxConcurrentOperationCount = 1
        let created = URLSession(configuration: config, delegate: self, delegateQueue: delegateQueue)
        _session = created
        return created
    }

    fileprivate func openUpstream(
        url: URL,
        rangeHeader: String?,
        isUrgent: Bool,
        highWaterMarkBytes: Int,
        lowWaterMarkBytes: Int
    ) async throws -> OpenedUpstreamStream {
        let normalizedInitial = Cloud189Protocol.normalizeMediaStreamURL(url)
        var req = URLRequest(url: normalizedInitial)
        req.httpMethod = "GET"
        req.cachePolicy = .reloadIgnoringLocalCacheData
        req.setValue("*/*", forHTTPHeaderField: "Accept")
        req.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        req.setValue(Cloud189Constants.referer, forHTTPHeaderField: "Referer")
        req.setValue(Cloud189Constants.desktopBrowserUserAgent, forHTTPHeaderField: "User-Agent")
        if let rangeHeader {
            req.setValue(rangeHeader, forHTTPHeaderField: "Range")
        }

        let (taskID, context) = lock.withLock { () -> (Int, UpstreamTaskContext) in
            let dataTask = ensureSessionLocked().dataTask(with: req)
            if isUrgent {
                dataTask.priority = URLSessionTask.highPriority
            }
            let id = dataTask.taskIdentifier
            let ctx = UpstreamTaskContext(
                task: dataTask,
                originalURL: normalizedInitial,
                networkEpoch: activeNetworkEpoch,
                highWaterMarkBytes: highWaterMarkBytes,
                lowWaterMarkBytes: lowWaterMarkBytes
            )
            contextsByTaskID[id] = ctx
            return (id, ctx)
        }

        let (statusCode, headers, finalURL): (Int, [String: String], URL)
        do {
            (statusCode, headers, finalURL) = try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation { cont in
                    context.startOrFailIfCancelled(continuation: cont)
                }
            } onCancel: {
                self.cancelTask(id: taskID, fallbackContext: context)
            }
        } catch {
            cancelTask(id: taskID, fallbackContext: context)
            throw error
        }

        let lifetimeBox = UpstreamStreamLifetimeBox(taskID: taskID, context: context, pool: self)
        let stream = AsyncThrowingStream<Data, Error>(unfolding: {
            try await lifetimeBox.nextChunk()
        })
        return OpenedUpstreamStream(
            statusCode: statusCode,
            headers: headers,
            finalURL: finalURL,
            requestHadRange: rangeHeader != nil,
            chunks: stream
        )
    }

    fileprivate func cancelTask(id: Int, fallbackContext: UpstreamTaskContext) {
        let removed = lock.withLock {
            contextsByTaskID.removeValue(forKey: id)
        }
        (removed ?? fallbackContext).cancel()
    }

    @discardableResult
    package func onNetworkEpochAdvanced(_ newEpoch: UInt64) -> Int {
        let (staleContexts, activeSession) = lock.withLock { () -> ([UpstreamTaskContext], URLSession?) in
            activeNetworkEpoch = max(activeNetworkEpoch, newEpoch)
            var stale: [UpstreamTaskContext] = []
            var staleIDs: [Int] = []
            for (id, ctx) in contextsByTaskID where ctx.networkEpoch < activeNetworkEpoch {
                stale.append(ctx)
                staleIDs.append(id)
            }
            for id in staleIDs {
                contextsByTaskID.removeValue(forKey: id)
            }
            return (stale, _session)
        }
        let resetErr = URLError(.networkConnectionLost)
        for ctx in staleContexts {
            ctx.cancel(with: resetErr)
        }
        activeSession?.flush {}
        return staleContexts.count
    }

    package func invalidateAndCancel() {
        let (activeContexts, activeSession) = lock.withLock { () -> ([UpstreamTaskContext], URLSession?) in
            let all = Array(contextsByTaskID.values)
            contextsByTaskID.removeAll()
            let s = _session
            _session = nil
            return (all, s)
        }
        for ctx in activeContexts {
            ctx.cancel()
        }
        activeSession?.invalidateAndCancel()
    }

    package func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard let targetURL = request.url else {
            completionHandler(nil)
            return
        }
        var redirected = request
        let normalizedTarget = Cloud189Protocol.normalizeMediaStreamURL(targetURL)
        redirected.url = normalizedTarget
        if let prevURL = response.url ?? task.originalRequest?.url,
           !Cloud189Protocol.isSameOrigin(prevURL, normalizedTarget) {
            for sensitiveHeader in CloudHTTPHeaders.sensitiveAuthHeaders {
                redirected.setValue(nil, forHTTPHeaderField: sensitiveHeader)
            }
        }
        redirected.setValue("*/*", forHTTPHeaderField: "Accept")
        redirected.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        redirected.setValue(Cloud189Constants.referer, forHTTPHeaderField: "Referer")
        redirected.setValue(Cloud189Constants.desktopBrowserUserAgent, forHTTPHeaderField: "User-Agent")
        if let origRange = task.originalRequest?.value(forHTTPHeaderField: "Range"),
           redirected.value(forHTTPHeaderField: "Range") == nil {
            redirected.setValue(origRange, forHTTPHeaderField: "Range")
        }
        completionHandler(redirected)
    }

    package func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        let ctx = lock.withLock { contextsByTaskID[dataTask.taskIdentifier] }
        guard let ctx else {
            completionHandler(.cancel)
            return
        }
        ctx.handleResponse(response, completionHandler: completionHandler)
    }

    package func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        let ctx = lock.withLock { contextsByTaskID[dataTask.taskIdentifier] }
        ctx?.handleData(data)
    }

    package func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didFinishCollecting metrics: URLSessionTaskMetrics
    ) {
        recordMetrics(metrics)
    }

    package func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let ctx = lock.withLock { contextsByTaskID.removeValue(forKey: task.taskIdentifier) }
        ctx?.handleCompletion(error: error)
    }

    func recordMetrics(_ metrics: URLSessionTaskMetrics) {
        var reusedDelta = 0
        var freshDelta = 0
        for tx in metrics.transactionMetrics where tx.resourceFetchType == .networkLoad {
            if tx.isReusedConnection {
                reusedDelta += 1
            } else {
                freshDelta += 1
            }
        }
        guard reusedDelta > 0 || freshDelta > 0 else { return }
        lock.withLock {
            reusedConnections += reusedDelta
            freshConnections += freshDelta
        }
    }

    func metricsSnapshot() -> UpstreamConnectionMetricsSnapshot {
        lock.withLock {
            UpstreamConnectionMetricsSnapshot(
                reusedConnectionCount: reusedConnections,
                freshConnectionCount: freshConnections
            )
        }
    }
}

package struct URLSessionUpstreamStreamFetcher: UpstreamStreamFetcher {
    package let highWaterMarkBytes: Int
    package let lowWaterMarkBytes: Int
    private let pool: UpstreamSessionPool

    package init(
        highWaterMarkBytes: Int = 512 * 1024,
        lowWaterMarkBytes: Int = 128 * 1024,
        pool: UpstreamSessionPool = .shared
    ) {
        self.highWaterMarkBytes = highWaterMarkBytes
        self.lowWaterMarkBytes = lowWaterMarkBytes
        self.pool = pool
    }

    package static func connectionMetricsSnapshot() -> UpstreamConnectionMetricsSnapshot {
        UpstreamSessionPool.shared.metricsSnapshot()
    }

    @discardableResult
    package static func onNetworkEpochAdvanced(_ newEpoch: UInt64) -> Int {
        UpstreamSessionPool.shared.onNetworkEpochAdvanced(newEpoch)
    }

    package func openUpstream(url: URL, rangeHeader: String?) async throws -> OpenedUpstreamStream {
        try await openUpstream(url: url, rangeHeader: rangeHeader, isUrgent: false)
    }

    package func openUpstream(url: URL, rangeHeader: String?, isUrgent: Bool) async throws -> OpenedUpstreamStream {
        try await pool.openUpstream(
            url: url,
            rangeHeader: rangeHeader,
            isUrgent: isUrgent,
            highWaterMarkBytes: highWaterMarkBytes,
            lowWaterMarkBytes: lowWaterMarkBytes
        )
    }
}

private final class ActiveStreamConnection: @unchecked Sendable {
    let id = UUID()
    let accountHash: String
    let token: String
    private let lock = NSLock()
    private var fd: Int32
    private var revoked = false
    private var cancelHandler: (@Sendable () -> Void)?

    init(fd: Int32, accountHash: String, token: String) {
        self.fd = fd
        self.accountHash = accountHash
        self.token = token
    }

    var isRevoked: Bool {
        lock.withLock { revoked }
    }

    func attachCancelHandler(_ handler: @escaping @Sendable () -> Void) {
        let cancelImmediately = lock.withLock { () -> Bool in
            self.cancelHandler = handler
            return revoked
        }
        if cancelImmediately {
            handler()
        }
    }

    func revokeAndShutdownSocket() {
        let (activeFD, handler) = lock.withLock { () -> (Int32, (@Sendable () -> Void)?) in
            revoked = true
            let h = cancelHandler
            cancelHandler = nil
            return (fd, h)
        }
        if activeFD >= 0 {
            _ = Darwin.shutdown(activeFD, SHUT_RDWR)
        }
        handler?()
    }

    func closeOnce() {
        let fdToClose = lock.withLock { () -> Int32 in
            let current = fd
            fd = -1
            return current
        }
        if fdToClose >= 0 {
            _ = Darwin.shutdown(fdToClose, SHUT_RDWR)
            _ = Darwin.close(fdToClose)
        }
    }
}

private final class ConnectionRegistry: @unchecked Sendable {
    private let lock = NSLock()
    private var entries: [UUID: ActiveStreamConnection] = [:]

    func insert(_ conn: ActiveStreamConnection) {
        lock.withLock {
            entries[conn.id] = conn
        }
    }

    func remove(id: UUID) {
        _ = lock.withLock {
            entries.removeValue(forKey: id)
        }
    }

    func removeAll(matchingToken token: String) -> [ActiveStreamConnection] {
        lock.withLock {
            var matched: [ActiveStreamConnection] = []
            for (id, conn) in entries where conn.token == token {
                entries.removeValue(forKey: id)
                matched.append(conn)
            }
            return matched
        }
    }

    func removeAll(matchingAccountHash accountHash: String) -> [ActiveStreamConnection] {
        lock.withLock {
            var matched: [ActiveStreamConnection] = []
            for (id, conn) in entries where conn.accountHash == accountHash {
                entries.removeValue(forKey: id)
                matched.append(conn)
            }
            return matched
        }
    }

    func activeTokens() -> Set<String> {
        lock.withLock {
            Set(entries.values.map(\.token))
        }
    }

    func drainAll() -> [ActiveStreamConnection] {
        lock.withLock {
            let all = Array(entries.values)
            entries.removeAll()
            return all
        }
    }
}

/// Localhost (`127.0.0.1:0`) HTTP/1.1 Range streaming proxy with strict write-through & `206` resume validation.
package actor StreamProxyServer {
    private static let maxRegisteredSources = 128
    private static let localCacheSliceBytes = 64 * 1024

    package nonisolated var port: UInt16 {
        listenerLock.withLock { currentPort }
    }
    private nonisolated let listenerLock = NSLock()
    private nonisolated(unsafe) var currentPort: UInt16 = 0
    private nonisolated(unsafe) var currentListenFD: Int32 = -1
    private nonisolated(unsafe) var currentAcceptSource: DispatchSourceRead?
    private nonisolated let acceptQueue: DispatchQueue
    private nonisolated let clientIOQueue: DispatchQueue
    private nonisolated let semaphore: GlobalTransferSemaphore
    private nonisolated let fetcher: UpstreamStreamFetcher
    private nonisolated let urlRefresher: (@Sendable (String, URL?) async throws -> URL)?
    private nonisolated let onEdgeURLResolved: (@Sendable (String, URL) async -> Void)?
    private nonisolated let onAccountStreamStatusUpdate: (@Sendable (String, String, TransferStatus?) async -> Void)?
    private nonisolated let onWriteThroughCompleted: (@Sendable (String, String, URL) async -> Void)?
    private nonisolated let onEarlyMetadata: (@Sendable (String, String, ParsedAudioMetadata) async -> Void)?
    private nonisolated let connectionRegistry = ConnectionRegistry()
    private final class InFlightSessionCreation: @unchecked Sendable {
        var waiters: [UUID: CheckedContinuation<Void, Never>] = [:]
    }

    private var sourcesByToken: [String: StreamSourceRegistration] = [:]
    private var tokenInsertionOrder: [String] = []
    private var cacheStoresByAccount: [String: CacheStore] = [:]
    private var sessionsByKey: [String: MediaCacheSession] = [:]
    private var inFlightSessionCreations: [String: InFlightSessionCreation] = [:]
    private var activeDirectStreamCounts: [String: Int] = [:]

    package init(
        semaphore: GlobalTransferSemaphore,
        fetcher: UpstreamStreamFetcher = URLSessionUpstreamStreamFetcher(),
        onAccountStreamStatusUpdate: (@Sendable (String, String, TransferStatus?) async -> Void)? = nil,
        onWriteThroughCompleted: (@Sendable (String, String, URL) async -> Void)? = nil,
        urlRefresher: (@Sendable (String, URL?) async throws -> URL)? = nil,
        onEdgeURLResolved: (@Sendable (String, URL) async -> Void)? = nil,
        onEarlyMetadata: (@Sendable (String, String, ParsedAudioMetadata) async -> Void)? = nil
    ) throws {
        let (fd, boundPort) = try Self.createListeningSocket(preferredPort: 0)
        self.currentPort = boundPort
        self.currentListenFD = fd
        self.semaphore = semaphore
        self.fetcher = fetcher
        self.onAccountStreamStatusUpdate = onAccountStreamStatusUpdate
        self.onWriteThroughCompleted = onWriteThroughCompleted
        self.urlRefresher = urlRefresher
        self.onEdgeURLResolved = onEdgeURLResolved
        self.onEarlyMetadata = onEarlyMetadata

        let acceptQ = DispatchQueue(label: "com.gosu.cloudtune.proxy.accept.\(boundPort)", qos: .userInitiated)
        let ioQ = DispatchQueue(label: "com.gosu.cloudtune.proxy.io.\(boundPort)", qos: .userInitiated, attributes: .concurrent)
        self.acceptQueue = acceptQ
        self.clientIOQueue = ioQ
        self.currentAcceptSource = nil
        installAcceptSource(fd: fd, queue: acceptQ)
    }

    deinit {
        let src = listenerLock.withLock { () -> DispatchSourceRead? in
            let s = currentAcceptSource
            currentAcceptSource = nil
            currentListenFD = -1
            return s
        }
        src?.cancel()
    }

    private static func createListeningSocket(preferredPort: UInt16) throws -> (Int32, UInt16) {
        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else {
            throw CloudTuneError.storageError("无法创建本地流代理套接字")
        }
        var one: Int32 = 1
        _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, socklen_t(MemoryLayout<Int32>.size))
        _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        let listenFlags = Darwin.fcntl(fd, F_GETFL, 0)
        if listenFlags >= 0 {
            _ = Darwin.fcntl(fd, F_SETFL, listenFlags | O_NONBLOCK)
        }

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = preferredPort.bigEndian
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")

        var bindRes = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        if bindRes != 0 && preferredPort != 0 {
            addr.sin_port = 0
            bindRes = withUnsafePointer(to: &addr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
        }
        guard bindRes == 0, Darwin.listen(fd, 64) == 0 else {
            Darwin.close(fd)
            throw CloudTuneError.storageError("无法绑定 127.0.0.1 流代理端口")
        }

        var bound = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        _ = withUnsafeMutablePointer(to: &bound) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.getsockname(fd, $0, &len)
            }
        }
        return (fd, UInt16(bigEndian: bound.sin_port))
    }

    private nonisolated func installAcceptSource(fd: Int32, queue: DispatchQueue) {
        let source = DispatchSource.makeReadSource(fileDescriptor: fd, queue: queue)
        source.setCancelHandler {
            _ = Darwin.shutdown(fd, SHUT_RDWR)
            _ = Darwin.close(fd)
        }
        source.setEventHandler { [weak self] in
            while true {
                var clientAddr = sockaddr_in()
                var addrLen = socklen_t(MemoryLayout<sockaddr_in>.size)
                let clientFD = withUnsafeMutablePointer(to: &clientAddr) { ptr in
                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        Darwin.accept(fd, $0, &addrLen)
                    }
                }
                if clientFD < 0 {
                    if errno == EINTR { continue }
                    break
                }
                let cFlags = Darwin.fcntl(clientFD, F_GETFL, 0)
                if cFlags >= 0 {
                    _ = Darwin.fcntl(clientFD, F_SETFL, cFlags | O_NONBLOCK)
                }
                var noSigPipe: Int32 = 1
                _ = Darwin.setsockopt(clientFD, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
                var noDelay: Int32 = 1
                _ = Darwin.setsockopt(clientFD, IPPROTO_TCP, TCP_NODELAY, &noDelay, socklen_t(MemoryLayout<Int32>.size))

                guard let strongSelf = self else {
                    Darwin.close(clientFD)
                    continue
                }
                Task {
                    await strongSelf.runClientKeepAliveLoop(clientFD)
                }
            }
        }
        let oldSource = listenerLock.withLock { () -> DispatchSourceRead? in
            let prev = currentAcceptSource
            currentAcceptSource = source
            currentListenFD = fd
            return prev
        }
        oldSource?.cancel()
        source.resume()
    }

    /// Probes the loopback listening socket and re-binds cleanly if iOS background suspension invalidated it.
    /// Returns the active listening port (reusing the existing port when possible).
    @discardableResult
    package nonisolated func ensureListeningSocketHealthy() -> UInt16 {
        let (fd, prevPort): (Int32, UInt16) = listenerLock.withLock { (currentListenFD, currentPort) }
        if fd >= 0 {
            var soErr: Int32 = 0
            var soErrLen = socklen_t(MemoryLayout<Int32>.size)
            var bound = sockaddr_in()
            var boundLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let optOk = Darwin.getsockopt(fd, SOL_SOCKET, SO_ERROR, &soErr, &soErrLen) == 0 && soErr == 0
            let nameOk = withUnsafeMutablePointer(to: &bound) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    Darwin.getsockname(fd, $0, &boundLen) == 0
                }
            }
            if optOk && nameOk && UInt16(bigEndian: bound.sin_port) != 0 {
                return prevPort
            }
        }
        do {
            let (newFD, newPort) = try Self.createListeningSocket(preferredPort: prevPort)
            listenerLock.withLock {
                currentPort = newPort
            }
            installAcceptSource(fd: newFD, queue: acceptQueue)
            return newPort
        } catch {
            CoreDiagLog.ioWarning("StreamProxyServer.rebindListeningSocket", error: error)
            return prevPort
        }
    }

    package var registeredSourceCount: Int {
        sourcesByToken.count
    }

    private static func sessionKey(accountHash: String, trackId: String) -> String {
        "\(accountHash):\(trackId)"
    }

    private func awaitInFlightSessionCreation(forKey key: String) async {
        guard let pending = inFlightSessionCreations[key] else { return }
        let waiterID = UUID()
        await withTaskCancellationHandler {
            await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                if Task.isCancelled || inFlightSessionCreations[key] !== pending {
                    cont.resume()
                    return
                }
                pending.waiters[waiterID] = cont
            }
        } onCancel: {
            Task {
                await self.cancelInFlightSessionCreationWaiter(key: key, waiterID: waiterID)
            }
        }
    }

    private func cancelInFlightSessionCreationWaiter(key: String, waiterID: UUID) {
        guard let pending = inFlightSessionCreations[key],
              let removed = pending.waiters.removeValue(forKey: waiterID) else {
            return
        }
        removed.resume()
    }

    private func finishInFlightSessionCreation(key: String, gate: InFlightSessionCreation) {
        if inFlightSessionCreations[key] === gate {
            inFlightSessionCreations.removeValue(forKey: key)
        }
        let waiters = Array(gate.waiters.values)
        gate.waiters.removeAll()
        for cont in waiters {
            cont.resume()
        }
    }

    package func obtainOrCreateSession(
        for registration: StreamSourceRegistration,
        cacheStore: CacheStore
    ) async throws -> MediaCacheSession {
        cacheStoresByAccount[registration.accountHash] = cacheStore
        let key = Self.sessionKey(accountHash: registration.accountHash, trackId: registration.trackId)
        while true {
            try Task.checkCancellation()
            guard cacheStoresByAccount[registration.accountHash] != nil else {
                throw CancellationError()
            }
            if let existing = sessionsByKey[key] {
                if !existing.isSessionRevoked && existing.hasValidBackingOnDisk && existing.isCompatible(withExpectedSize: registration.expectedSize) {
                    existing.updateRegistration(registration)
                    return existing
                }
                sessionsByKey.removeValue(forKey: key)
                existing.revokeAndCancelAll()
            }
            if inFlightSessionCreations[key] != nil {
                await awaitInFlightSessionCreation(forKey: key)
                continue
            }
            let gate = InFlightSessionCreation()
            inFlightSessionCreations[key] = gate
            defer { finishInFlightSessionCreation(key: key, gate: gate) }
            let created = try await MediaCacheSession(
                registration: registration,
                cacheStore: cacheStore,
                semaphore: semaphore,
                fetcher: fetcher,
                urlRefresher: urlRefresher,
                onEdgeURLResolved: onEdgeURLResolved,
                onStatusUpdate: onAccountStreamStatusUpdate,
                onWriteThroughCompleted: onWriteThroughCompleted,
                onEarlyMetadata: onEarlyMetadata
            )
            guard !Task.isCancelled, cacheStoresByAccount[registration.accountHash] != nil else {
                created.revokeAndCancelAll()
                throw CancellationError()
            }
            if let raced = sessionsByKey[key] {
                if !raced.isSessionRevoked && raced.hasValidBackingOnDisk && raced.isCompatible(withExpectedSize: registration.expectedSize) {
                    created.revokeAndCancelAll()
                    raced.updateRegistration(registration)
                    return raced
                }
                raced.revokeAndCancelAll()
            }
            sessionsByKey[key] = created
            return created
        }
    }

    private enum ClientSessionAcquisition {
        case active(MediaCacheSession)
        case revoked
    }

    private func isClientRegistrationActive(
        conn: ActiveStreamConnection,
        registration: StreamSourceRegistration
    ) -> Bool {
        guard !conn.isRevoked,
              let currentReg = sourcesByToken[conn.token],
              currentReg.registrationID == registration.registrationID,
              cacheStoresByAccount[registration.accountHash] != nil else {
            return false
        }
        return true
    }

    private func obtainOrCreateSessionForClient(
        conn: ActiveStreamConnection,
        registration: StreamSourceRegistration,
        cacheStore: CacheStore
    ) async throws -> ClientSessionAcquisition {
        let key = Self.sessionKey(accountHash: registration.accountHash, trackId: registration.trackId)
        while true {
            guard isClientRegistrationActive(conn: conn, registration: registration) else {
                return .revoked
            }
            if let existing = sessionsByKey[key] {
                if !existing.isSessionRevoked && existing.hasValidBackingOnDisk && existing.isCompatible(withExpectedSize: registration.expectedSize) {
                    existing.updateRegistration(registration)
                    return .active(existing)
                }
                sessionsByKey.removeValue(forKey: key)
                existing.revokeAndCancelAll()
            }
            if inFlightSessionCreations[key] != nil {
                await awaitInFlightSessionCreation(forKey: key)
                continue
            }
            let gate = InFlightSessionCreation()
            inFlightSessionCreations[key] = gate
            defer { finishInFlightSessionCreation(key: key, gate: gate) }
            let created = try await MediaCacheSession(
                registration: registration,
                cacheStore: cacheStore,
                semaphore: semaphore,
                fetcher: fetcher,
                urlRefresher: urlRefresher,
                onEdgeURLResolved: onEdgeURLResolved,
                onStatusUpdate: onAccountStreamStatusUpdate,
                onWriteThroughCompleted: onWriteThroughCompleted,
                onEarlyMetadata: onEarlyMetadata
            )
            guard isClientRegistrationActive(conn: conn, registration: registration) else {
                created.revokeAndCancelAll()
                return .revoked
            }
            if let raced = sessionsByKey[key] {
                if !raced.isSessionRevoked && raced.hasValidBackingOnDisk && raced.isCompatible(withExpectedSize: registration.expectedSize) {
                    created.revokeAndCancelAll()
                    raced.updateRegistration(registration)
                    return .active(raced)
                }
                raced.revokeAndCancelAll()
            }
            sessionsByKey[key] = created
            return .active(created)
        }
    }

    package func promoteSessionIfPresent(accountHash: String, trackId: String) {
        let key = Self.sessionKey(accountHash: accountHash, trackId: trackId)
        sessionsByKey[key]?.promoteToActivePlayback()
    }

    package func hasActiveOrWarmSession(accountHash: String, trackId: String) -> Bool {
        let key = Self.sessionKey(accountHash: accountHash, trackId: trackId)
        guard let sess = sessionsByKey[key], !sess.isSessionRevoked else { return false }
        return true
    }

    /// Acquires or creates a shared `MediaCacheSession` for `(accountHash, trackId)` so `DOWNLOAD_FIRST`,
    /// `STREAM_CACHE`, and next-track prefetch share the exact same `.part` + `session.json` intervals!
    package func acquireOrCreateSharedSession(
        registration: StreamSourceRegistration,
        cacheStore: CacheStore
    ) async throws -> MediaCacheSession {
        try await obtainOrCreateSession(for: registration, cacheStore: cacheStore)
    }

    /// Releases and closes a shared session (e.g. after `DOWNLOAD_FIRST` completes or fails without
    /// falling back to loopback streaming) when no proxy source, active reader, or prefetch references it.
    @discardableResult
    package func releaseSharedSessionIfUnreferenced(
        accountHash: String,
        trackId: String,
        session expectedSession: MediaCacheSession? = nil
    ) -> Bool {
        let stillReferencedBySource = sourcesByToken.values.contains {
            $0.accountHash == accountHash && $0.trackId == trackId
        }
        guard !stillReferencedBySource else { return false }
        let key = Self.sessionKey(accountHash: accountHash, trackId: trackId)
        guard let sess = sessionsByKey[key] else { return false }
        if let expectedSession, sess !== expectedSession {
            return false
        }
        if let promotion = sess.pendingPromotion {
            // A finished download is allowed to land in the cache first; closing the session now would throw it away.
            Task {
                await promotion.value
                self.releaseSharedSessionIfUnreferenced(accountHash: accountHash, trackId: trackId, session: sess)
            }
            return false
        }
        if sess.hasActiveActivity {
            return false
        }
        sessionsByKey.removeValue(forKey: key)
        sess.revokeAndCancelAll()
        return true
    }

    package func registerSource(_ registration: StreamSourceRegistration, cacheStore: CacheStore) -> URL {
        let activePort = ensureListeningSocketHealthy()
        let previousReg = sourcesByToken[registration.token]
        if previousReg != nil {
            tokenInsertionOrder.removeAll { $0 == registration.token }
            for conn in connectionRegistry.removeAll(matchingToken: registration.token) {
                conn.revokeAndShutdownSocket()
            }
        }
        sourcesByToken[registration.token] = registration
        tokenInsertionOrder.append(registration.token)
        cacheStoresByAccount[registration.accountHash] = cacheStore
        if let previousReg,
           previousReg.accountHash != registration.accountHash || previousReg.trackId != registration.trackId {
            revokeOrphanedSessionIfNoOtherTokens(accountHash: previousReg.accountHash, trackId: previousReg.trackId)
        }
        let key = Self.sessionKey(accountHash: registration.accountHash, trackId: registration.trackId)
        if let existing = sessionsByKey[key] {
            if !existing.isSessionRevoked && existing.hasValidBackingOnDisk && existing.isCompatible(withExpectedSize: registration.expectedSize) {
                existing.updateRegistration(registration)
            } else {
                sessionsByKey.removeValue(forKey: key)
                existing.revokeAndCancelAll()
            }
        }
        evictInactiveSourcesIfNeeded(preservingToken: registration.token)

        let encodedName = Cloud189Protocol.sanitizeFileName(registration.fileName)
            .addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? "track.bin"
        return URL(string: "http://127.0.0.1:\(activePort)/stream/\(registration.token)/\(encodedName)")!
    }

    private func evictInactiveSourcesIfNeeded(preservingToken: String?) {
        guard sourcesByToken.count > Self.maxRegisteredSources else { return }
        let activeTokens = connectionRegistry.activeTokens()
        var idx = 0
        while sourcesByToken.count > Self.maxRegisteredSources && idx < tokenInsertionOrder.count {
            let candidate = tokenInsertionOrder[idx]
            if candidate == preservingToken || activeTokens.contains(candidate) {
                idx += 1
                continue
            }
            if let reg = sourcesByToken[candidate],
               let sess = sessionsByKey[Self.sessionKey(accountHash: reg.accountHash, trackId: reg.trackId)],
               sess.hasActiveActivity {
                idx += 1
                continue
            }
            tokenInsertionOrder.remove(at: idx)
            if let removed = sourcesByToken.removeValue(forKey: candidate) {
                revokeOrphanedSessionIfNoOtherTokens(accountHash: removed.accountHash, trackId: removed.trackId)
            }
        }
    }

    private func revokeOrphanedSessionIfNoOtherTokens(
        accountHash: String,
        trackId: String,
        session expectedSession: MediaCacheSession? = nil
    ) {
        let stillReferenced = sourcesByToken.values.contains {
            $0.accountHash == accountHash && $0.trackId == trackId
        }
        guard !stillReferenced else { return }
        let key = Self.sessionKey(accountHash: accountHash, trackId: trackId)
        guard let sess = sessionsByKey[key], !sess.isPrefetchingActive,
              expectedSession == nil || expectedSession === sess else { return }
        if let promotion = sess.pendingPromotion {
            Task {
                await promotion.value
                self.revokeOrphanedSessionIfNoOtherTokens(accountHash: accountHash, trackId: trackId, session: sess)
            }
            return
        }
        sessionsByKey.removeValue(forKey: key)
        sess.revokeAndCancelAll()
    }

    package func revokeSource(token: String) {
        let removedReg = sourcesByToken.removeValue(forKey: token)
        tokenInsertionOrder.removeAll { $0 == token }
        for conn in connectionRegistry.removeAll(matchingToken: token) {
            conn.revokeAndShutdownSocket()
        }
        if let removedReg {
            revokeOrphanedSessionIfNoOtherTokens(accountHash: removedReg.accountHash, trackId: removedReg.trackId)
        }
    }

    package func revokeAllSources(forAccountHash accountHash: String) {
        sourcesByToken = sourcesByToken.filter { $0.value.accountHash != accountHash }
        tokenInsertionOrder.removeAll { sourcesByToken[$0] == nil }
        cacheStoresByAccount.removeValue(forKey: accountHash)
        let prefix = "\(accountHash):"
        for (key, sess) in sessionsByKey where key.hasPrefix(prefix) {
            sessionsByKey.removeValue(forKey: key)
            sess.revokeAndCancelAll()
        }
        for conn in connectionRegistry.removeAll(matchingAccountHash: accountHash) {
            conn.revokeAndShutdownSocket()
        }
    }

    package func shutdown() {
        sourcesByToken.removeAll()
        tokenInsertionOrder.removeAll()
        cacheStoresByAccount.removeAll()
        let sessions = Array(sessionsByKey.values)
        sessionsByKey.removeAll()
        for sess in sessions {
            sess.revokeAndCancelAll()
        }
        for conn in connectionRegistry.drainAll() {
            conn.revokeAndShutdownSocket()
        }
        let src = listenerLock.withLock { () -> DispatchSourceRead? in
            let s = currentAcceptSource
            currentAcceptSource = nil
            currentListenFD = -1
            return s
        }
        src?.cancel()
    }

    package nonisolated func shutdownImmediate() {
        for conn in connectionRegistry.drainAll() {
            conn.revokeAndShutdownSocket()
        }
        let src = listenerLock.withLock { () -> DispatchSourceRead? in
            let s = currentAcceptSource
            currentAcceptSource = nil
            currentListenFD = -1
            return s
        }
        src?.cancel()
        Task { await self.clearSourcesOnTermination() }
    }

    private func clearSourcesOnTermination() {
        sourcesByToken.removeAll()
        tokenInsertionOrder.removeAll()
        cacheStoresByAccount.removeAll()
        let sessions = Array(sessionsByKey.values)
        sessionsByKey.removeAll()
        for sess in sessions {
            sess.revokeAndCancelAll()
        }
    }

    private func acquireConnection(
        token: String,
        clientFD: Int32
    ) -> (StreamSourceRegistration, CacheStore, ActiveStreamConnection)? {
        guard let reg = sourcesByToken[token],
              let store = cacheStoresByAccount[reg.accountHash] else {
            return nil
        }
        let conn = ActiveStreamConnection(fd: clientFD, accountHash: reg.accountHash, token: token)
        connectionRegistry.insert(conn)
        return (reg, store, conn)
    }

    private nonisolated func unregisterConnection(id: UUID) {
        connectionRegistry.remove(id: id)
    }

    private func isSourceStillRegistered(token: String, registrationID: UUID, accountHash: String) -> Bool {
        guard let reg = sourcesByToken[token], reg.registrationID == registrationID else { return false }
        return reg.accountHash == accountHash && cacheStoresByAccount[accountHash] != nil
    }

    private func updateSourceURL(token: String, registrationID: UUID, newURL: URL) -> Bool {
        if var reg = sourcesByToken[token], reg.registrationID == registrationID {
            reg.remoteURL = newURL
            sourcesByToken[token] = reg
            return true
        }
        return false
    }

    private nonisolated func awaitSocketReady(
        fd: Int32,
        isWrite: Bool,
        timeoutSeconds: Int? = nil
    ) async -> Bool {
        guard fd >= 0, !Task.isCancelled else { return false }
        final class Gate: @unchecked Sendable {
            let lock = NSLock()
            var resumed = false
            var continuation: CheckedContinuation<Bool, Never>?
            var cancelSources: (() -> Void)?

            func finish(_ ready: Bool) {
                let (cont, cancelFn) = lock.withLock { () -> (CheckedContinuation<Bool, Never>?, (() -> Void)?) in
                    guard !resumed else { return (nil, nil) }
                    resumed = true
                    let c = continuation
                    continuation = nil
                    let fn = cancelSources
                    cancelSources = nil
                    return (c, fn)
                }
                cancelFn?()
                cont?.resume(returning: ready)
            }
        }
        let gate = Gate()
        let queue = clientIOQueue
        return await withTaskCancellationHandler {
            await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
                let earlyCancel = gate.lock.withLock { () -> Bool in
                    if gate.resumed || Task.isCancelled {
                        gate.resumed = true
                        return true
                    }
                    gate.continuation = cont
                    return false
                }
                if earlyCancel {
                    cont.resume(returning: false)
                    return
                }
                let readiness: any DispatchSourceProtocol
                if isWrite {
                    readiness = DispatchSource.makeWriteSource(fileDescriptor: fd, queue: queue)
                } else {
                    readiness = DispatchSource.makeReadSource(fileDescriptor: fd, queue: queue)
                }
                readiness.setEventHandler { gate.finish(true) }
                readiness.resume()
                var timer: DispatchSourceTimer?
                if let timeoutSeconds {
                    let created = DispatchSource.makeTimerSource(queue: queue)
                    created.schedule(deadline: .now() + .seconds(timeoutSeconds))
                    created.setEventHandler { gate.finish(false) }
                    created.resume()
                    timer = created
                }
                let cancelBoth: () -> Void = { [timer] in
                    timer?.cancel()
                    readiness.cancel()
                }
                let needsImmediateCancel = gate.lock.withLock { () -> Bool in
                    if gate.resumed {
                        return true
                    }
                    gate.cancelSources = cancelBoth
                    return false
                }
                if needsImmediateCancel {
                    cancelBoth()
                }
            }
        } onCancel: {
            gate.finish(false)
        }
    }

    private nonisolated func writeSocketAsync(_ fd: Int32, _ data: Data) async -> Bool {
        guard !data.isEmpty else { return true }
        var offset = 0
        let total = data.count
        while offset < total {
            if Task.isCancelled { return false }
            let sendResult: (sent: Int, err: Int32) = data.withUnsafeBytes { rawBuf in
                guard let base = rawBuf.baseAddress else { return (total - offset, 0) }
                let n = Darwin.send(fd, base.advanced(by: offset), total - offset, 0)
                return (n, n < 0 ? errno : 0)
            }
            if sendResult.sent > 0 {
                offset += sendResult.sent
                continue
            }
            if sendResult.sent < 0 && sendResult.err == EINTR {
                continue
            }
            if sendResult.sent < 0 && (sendResult.err == EAGAIN || sendResult.err == EWOULDBLOCK) {
                // No deadline: a paused player stops reading for as long as it likes. Closing the peer, revoking the
                // source or cancelling the worker all end this wait.
                let ready = await awaitSocketReady(fd: fd, isWrite: true)
                if !ready { return false }
                continue
            }
            return false
        }
        return true
    }

    private nonisolated func publishStreamStatus(
        id: String,
        accountHash: String,
        status: TransferStatus?
    ) async {
        if let onAccountStreamStatusUpdate {
            await onAccountStreamStatusUpdate(id, accountHash, status)
        }
    }

    private func beginDirectStreamStatus(accountHash: String, trackId: String) {
        let key = Self.sessionKey(accountHash: accountHash, trackId: trackId)
        activeDirectStreamCounts[key, default: 0] += 1
    }

    private func endDirectStreamStatus(accountHash: String, trackId: String) async {
        let key = Self.sessionKey(accountHash: accountHash, trackId: trackId)
        let remaining = (activeDirectStreamCounts[key] ?? 1) - 1
        if remaining <= 0 {
            activeDirectStreamCounts.removeValue(forKey: key)
            await publishStreamStatus(id: "stream:\(trackId)", accountHash: accountHash, status: nil)
        } else {
            activeDirectStreamCounts[key] = remaining
        }
    }

    private nonisolated func runClientKeepAliveLoop(_ clientFD: Int32) async {
        var carryover = Data()
        while !Task.isCancelled {
            guard let req = await readHTTPRequestAsync(clientFD, carryover: &carryover) else {
                Darwin.close(clientFD)
                return
            }

            let parts = req.path.split(separator: "/")
            guard parts.count >= 2, parts[0] == "stream" else {
                _ = await writeSocketAsync(clientFD, Data("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
                Darwin.close(clientFD)
                return
            }
            let token = String(parts[1])
            guard let (foundSource, cacheStore, conn) = await acquireConnection(token: token, clientFD: clientFD) else {
                _ = await writeSocketAsync(clientFD, Data("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
                Darwin.close(clientFD)
                return
            }

            let worker = Task<Bool, Never> { [weak self] in
                guard let self else { return false }
                return await self.serveSingleClientRequest(
                    clientFD: clientFD,
                    conn: conn,
                    initialSource: foundSource,
                    cacheStore: cacheStore,
                    req: req
                )
            }
            conn.attachCancelHandler { worker.cancel() }
            let disconnectWatch = watchForDisconnect(clientFD) { worker.cancel() }
            let canKeepAlive = await worker.value
            disconnectWatch?.cancel()
            unregisterConnection(id: conn.id)
            await evictInactiveSourcesIfNeeded(preservingToken: nil)
            if !canKeepAlive || conn.isRevoked || Task.isCancelled {
                conn.closeOnce()
                return
            }
        }
        Darwin.close(clientFD)
    }

    /// A worker waiting for upstream bytes never touches its socket, so without this a client that seeked away would keep
    /// steering the session's playhead (and hold an urgent slice) until the next write fails.
    private nonisolated func watchForDisconnect(
        _ fd: Int32,
        onDisconnect: @escaping @Sendable () -> Void
    ) -> DispatchSourceRead? {
        let watchedFD = Darwin.dup(fd)
        guard watchedFD >= 0 else { return nil }
        let source = DispatchSource.makeReadSource(fileDescriptor: watchedFD, queue: clientIOQueue)
        source.setEventHandler {
            var byte: UInt8 = 0
            let received = Darwin.recv(watchedFD, &byte, 1, MSG_PEEK | MSG_DONTWAIT)
            if received < 0 && (errno == EAGAIN || errno == EINTR) { return }
            // Bytes of a pipelined request are not a disconnect, but they would keep this level-triggered source firing.
            source.cancel()
            if received <= 0 { onDisconnect() }
        }
        source.setCancelHandler { _ = Darwin.close(watchedFD) }
        source.resume()
        return source
    }

    private nonisolated func readHTTPRequestAsync(
        _ fd: Int32,
        carryover: inout Data
    ) async -> (method: String, path: String, headers: [String: String])? {
        let terminator = Data("\r\n\r\n".utf8)
        var recvScratch = [UInt8](repeating: 0, count: 4096)
        while carryover.range(of: terminator) == nil && carryover.count < 16_384 {
            if Task.isCancelled {
                carryover.removeAll(keepingCapacity: false)
                return nil
            }
            let n = Darwin.recv(fd, &recvScratch, recvScratch.count, 0)
            if n > 0 {
                carryover.append(recvScratch, count: n)
                continue
            }
            if n < 0 && errno == EINTR {
                continue
            }
            if n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK) {
                let ready = await awaitSocketReady(fd: fd, isWrite: false, timeoutSeconds: 15)
                if !ready {
                    carryover.removeAll(keepingCapacity: false)
                    return nil
                }
                continue
            }
            // EOF (n == 0) or socket error
            break
        }
        guard let parsed = Self.parseHTTPRequestBuffer(&carryover, terminator: terminator) else {
            carryover.removeAll(keepingCapacity: false)
            return nil
        }
        return parsed
    }

    private nonisolated func serveFromLocalCacheIfAvailable(
        clientFD: Int32,
        conn: ActiveStreamConnection,
        source: StreamSourceRegistration,
        cacheStore: CacheStore,
        isHead: Bool,
        clientRangeRaw: String?,
        wantsClose: Bool
    ) async -> (handled: Bool, keepAlive: Bool) {
        guard let cachedURL = await cacheStore.existingCachedFile(trackId: source.trackId),
              let fh = try? FileHandle(forReadingFrom: cachedURL) else {
            return (false, false)
        }
        defer { try? fh.close() }
        guard let fileSize = try? fh.seekToEnd(), fileSize > 0 else {
            return (false, false)
        }

        let mime = Cloud189Protocol.guessMimeType(for: source.fileName)
        let trimmedRange = clientRangeRaw?.trimmingCharacters(in: .whitespacesAndNewlines)
        let connHdr = wantsClose ? "Connection: close" : "Connection: keep-alive\r\nKeep-Alive: timeout=15"

        let sliceStart: UInt64
        let sliceLength: UInt64
        let headerText: String

        if let trimmedRange, !trimmedRange.isEmpty {
            guard let parsed = RangeHeaderValidator.parseRequestRange(trimmedRange),
                  let resolved = parsed.resolve(totalLength: fileSize) else {
                let notSatisfiable = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */\(fileSize)\r\nAccept-Ranges: bytes\r\nContent-Length: 0\r\n\(connHdr)\r\n\r\n"
                let ok = await writeSocketAsync(clientFD, Data(notSatisfiable.utf8))
                return (true, ok && !wantsClose)
            }
            sliceStart = resolved.start
            sliceLength = resolved.end - resolved.start + 1
            headerText = "HTTP/1.1 206 Partial Content\r\nContent-Type: \(mime)\r\nAccept-Ranges: bytes\r\nContent-Range: bytes \(resolved.start)-\(resolved.end)/\(fileSize)\r\nContent-Length: \(sliceLength)\r\n\(connHdr)\r\n\r\n"
        } else {
            sliceStart = 0
            sliceLength = fileSize
            headerText = "HTTP/1.1 200 OK\r\nContent-Type: \(mime)\r\nAccept-Ranges: bytes\r\nContent-Length: \(fileSize)\r\n\(connHdr)\r\n\r\n"
        }

        guard !conn.isRevoked, !Task.isCancelled, await writeSocketAsync(clientFD, Data(headerText.utf8)) else {
            return (true, false)
        }
        if isHead {
            return (true, !wantsClose)
        }
        var remaining = sliceLength
        do {
            try fh.seek(toOffset: sliceStart)
            while remaining > 0 {
                if conn.isRevoked || Task.isCancelled { break }
                let toRead = Int(min(UInt64(Self.localCacheSliceBytes), remaining))
                guard let data = try fh.read(upToCount: toRead), !data.isEmpty else {
                    break
                }
                if !(await writeSocketAsync(clientFD, data)) {
                    break
                }
                remaining -= UInt64(data.count)
            }
        } catch {
            return (true, false)
        }
        return (true, remaining == 0 && !wantsClose && !conn.isRevoked)
    }

    private nonisolated func serveFromSessionCacheIfSatisfied(
        clientFD: Int32,
        conn: ActiveStreamConnection,
        source: StreamSourceRegistration,
        session: MediaCacheSession,
        isHead: Bool,
        hasRangeHeader: Bool,
        requestedRange: ParsedByteRange?,
        wantsClose: Bool
    ) async -> (handled: Bool, keepAlive: Bool) {
        guard let totalSize = session.knownTotalSize,
              totalSize > 0,
              session.knownSupportsRange != nil || session.hasCachedSpan(start: 0, endExclusive: totalSize) else {
            return (false, false)
        }
        let mime = Cloud189Protocol.guessMimeType(for: source.fileName)
        let connHdr = wantsClose ? "Connection: close" : "Connection: keep-alive\r\nKeep-Alive: timeout=15"

        if isHead && !hasRangeHeader {
            let hdr = "HTTP/1.1 200 OK\r\nContent-Type: \(mime)\r\nAccept-Ranges: bytes\r\nContent-Length: \(totalSize)\r\n\(connHdr)\r\n\r\n"
            let ok = await writeSocketAsync(clientFD, Data(hdr.utf8))
            return (true, ok && !wantsClose)
        }

        let sliceStart: UInt64
        let sliceEnd: UInt64
        let isPartial: Bool
        if hasRangeHeader {
            guard let reqRange = requestedRange,
                  let resolved = reqRange.resolve(totalLength: totalSize) else {
                let hdr416 = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */\(totalSize)\r\nAccept-Ranges: bytes\r\nContent-Length: 0\r\n\(connHdr)\r\n\r\n"
                let ok = await writeSocketAsync(clientFD, Data(hdr416.utf8))
                return (true, ok && !wantsClose)
            }
            sliceStart = resolved.start
            sliceEnd = resolved.end
            isPartial = true
        } else {
            sliceStart = 0
            sliceEnd = totalSize - 1
            isPartial = false
        }

        guard isHead || (!session.usesOversizedBlockPool && session.hasCachedSpan(start: sliceStart, endExclusive: sliceEnd + 1)) else {
            return (false, false)
        }

        let sliceLen = sliceEnd - sliceStart + 1
        let headerText: String
        if isPartial {
            headerText = "HTTP/1.1 206 Partial Content\r\nContent-Type: \(mime)\r\nAccept-Ranges: bytes\r\nContent-Range: bytes \(sliceStart)-\(sliceEnd)/\(totalSize)\r\nContent-Length: \(sliceLen)\r\n\(connHdr)\r\n\r\n"
        } else {
            headerText = "HTTP/1.1 200 OK\r\nContent-Type: \(mime)\r\nAccept-Ranges: bytes\r\nContent-Length: \(sliceLen)\r\n\(connHdr)\r\n\r\n"
        }
        guard !conn.isRevoked, !Task.isCancelled, await writeSocketAsync(clientFD, Data(headerText.utf8)) else {
            return (true, false)
        }
        if isHead {
            return (true, !wantsClose)
        }

        var cursor = sliceStart
        while cursor <= sliceEnd && !conn.isRevoked && !Task.isCancelled {
            let maxTake = Int(min(UInt64(Self.localCacheSliceBytes), sliceEnd - cursor + 1))
            guard let chunk = try? session.readCachedImmediate(at: cursor, maxLength: maxTake),
                  !chunk.isEmpty else {
                return (true, false)
            }
            if !(await writeSocketAsync(clientFD, chunk)) {
                return (true, false)
            }
            cursor += UInt64(chunk.count)
        }
        return (true, cursor > sliceEnd && !wantsClose && !conn.isRevoked)
    }

    private nonisolated func respondBadGateway(_ clientFD: Int32, reason: String, error: Error) async {
        CoreDiagLog.ioWarning("StreamProxyServer.badGateway.\(reason)", error: error)
        _ = await writeSocketAsync(clientFD, Data("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
    }

    private nonisolated func serveSingleClientRequest(
        clientFD: Int32,
        conn: ActiveStreamConnection,
        initialSource: StreamSourceRegistration,
        cacheStore: CacheStore,
        req: (method: String, path: String, headers: [String: String])
    ) async -> Bool {
        guard !conn.isRevoked, !Task.isCancelled else { return false }
        var source = initialSource

        let isHead = req.method.uppercased() == "HEAD"
        let wantsClose = req.headers["connection"]?.lowercased().contains("close") == true
        let connHdr = wantsClose ? "Connection: close" : "Connection: keep-alive\r\nKeep-Alive: timeout=15"
        let rawRangeHeader = req.headers["range"]?.trimmingCharacters(in: .whitespacesAndNewlines)
        let clientRangeRaw = (rawRangeHeader?.isEmpty == false) ? rawRangeHeader : nil

        // 1) Serve completed local cache directly with 0 remote permits
        let localCacheResult = await serveFromLocalCacheIfAvailable(
            clientFD: clientFD,
            conn: conn,
            source: source,
            cacheStore: cacheStore,
            isHead: isHead,
            clientRangeRaw: clientRangeRaw,
            wantsClose: wantsClose
        )
        if localCacheResult.handled {
            return localCacheResult.keepAlive
        }
        guard !conn.isRevoked, !Task.isCancelled else { return false }

        let requestedRange: ParsedByteRange?
        if let clientRangeRaw {
            guard let parsed = RangeHeaderValidator.parseRequestRange(clientRangeRaw) else {
                let hdr = "HTTP/1.1 416 Range Not Satisfiable\r\nAccept-Ranges: bytes\r\nContent-Length: 0\r\n\(connHdr)\r\n\r\n"
                let ok = await writeSocketAsync(clientFD, Data(hdr.utf8))
                return ok && !wantsClose
            }
            requestedRange = parsed
        } else {
            requestedRange = nil
        }

        let session: MediaCacheSession
        do {
            switch try await obtainOrCreateSessionForClient(conn: conn, registration: source, cacheStore: cacheStore) {
            case let .active(resolved):
                session = resolved
            case .revoked:
                return false
            }
        } catch {
            await respondBadGateway(clientFD, reason: "createSession", error: error)
            return false
        }

        // 2) Serve already-cached session intervals directly with 0 remote permits
        let sessionHit = await serveFromSessionCacheIfSatisfied(
            clientFD: clientFD,
            conn: conn,
            source: source,
            session: session,
            isHead: isHead,
            hasRangeHeader: clientRangeRaw != nil,
            requestedRange: requestedRange,
            wantsClose: wantsClose
        )
        if sessionHit.handled {
            return sessionHit.keepAlive
        }
        guard !conn.isRevoked, !Task.isCancelled else { return false }

        let estimatedTotal = session.knownTotalSize ?? source.expectedSize
        let isTinyProbe = (requestedRange != nil && !requestedRange!.isSuffix && requestedRange!.start == 0 && (requestedRange!.end ?? UInt64.max) <= 1)

        // 3) Multi-connection MediaCacheSession path for >= 1 MiB assets (P0 urgent + P1 sliding window, 0 permits while paused),
        // including seamless skip-from-0 sequential resume for 200-only upstreams.
        if !isHead,
           requestedRange?.isSuffix != true,
           !isTinyProbe,
           (estimatedTotal >= MediaCacheSession.multiConnectionThresholdBytes || session.usesOversizedBlockPool) {
            let initialOffset = requestedRange?.start ?? 0
            session.attachReader(initialOffset: initialOffset)
            defer { session.detachReader() }

            var headersSent = false
            do {
                if session.knownTotalSize == nil || session.knownSupportsRange == nil {
                    try await session.ensureMetadataProbed(priority: .urgentPlayback)
                }
                guard !conn.isRevoked, !Task.isCancelled else { return false }

                let mime = Cloud189Protocol.guessMimeType(for: source.fileName)
                var streamEpoch = session.currentStorageEpoch
                if let totalLength = session.knownTotalSize, totalLength > 0 {
                    let sliceStart: UInt64
                    let sliceEnd: UInt64
                    let isPartial: Bool
                    if let requestedRange {
                        guard let resolved = requestedRange.resolve(totalLength: totalLength) else {
                            let hdr416 = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */\(totalLength)\r\nAccept-Ranges: bytes\r\nContent-Length: 0\r\n\(connHdr)\r\n\r\n"
                            let ok = await writeSocketAsync(clientFD, Data(hdr416.utf8))
                            return ok && !wantsClose
                        }
                        sliceStart = resolved.start
                        sliceEnd = resolved.end
                        isPartial = true
                    } else {
                        sliceStart = 0
                        sliceEnd = totalLength - 1
                        isPartial = false
                    }

                    let sliceLen = sliceEnd - sliceStart + 1
                    let respHeader: String
                    if isPartial {
                        respHeader = "HTTP/1.1 206 Partial Content\r\nContent-Type: \(mime)\r\nAccept-Ranges: bytes\r\nContent-Range: bytes \(sliceStart)-\(sliceEnd)/\(totalLength)\r\nContent-Length: \(sliceLen)\r\n\(connHdr)\r\n\r\n"
                    } else {
                        respHeader = "HTTP/1.1 200 OK\r\nContent-Type: \(mime)\r\nAccept-Ranges: bytes\r\nContent-Length: \(sliceLen)\r\n\(connHdr)\r\n\r\n"
                    }
                    guard !conn.isRevoked, !Task.isCancelled, await writeSocketAsync(clientFD, Data(respHeader.utf8)) else {
                        return false
                    }
                    headersSent = true

                    var cursor = sliceStart
                    while cursor <= sliceEnd && !conn.isRevoked && !Task.isCancelled {
                        let maxTake = Int(min(UInt64(Self.localCacheSliceBytes), sliceEnd - cursor + 1))
                        let chunk = try await session.readThroughSession(
                            at: cursor,
                            maxLength: maxTake,
                            windowCapEnd: sliceEnd + 1
                        )
                        let epoch = session.currentStorageEpoch
                        if epoch != streamEpoch {
                            // The upstream asset changed. Bytes of two versions must never share one response, so carry on
                            // only while nothing but matching headers has been sent.
                            guard cursor == sliceStart, session.knownTotalSize == totalLength else { return false }
                            streamEpoch = epoch
                            continue
                        }
                        if chunk.isEmpty { break }
                        let nextCursor = cursor + UInt64(chunk.count)
                        if sliceStart == 0 && nextCursor > sliceEnd {
                            await session.flushPendingEarlyMetadata(forceFinal: true)
                        }
                        if !(await writeSocketAsync(clientFD, chunk)) {
                            return false
                        }
                        cursor = nextCursor
                    }
                    if sliceStart == 0 && !conn.isRevoked && !Task.isCancelled {
                        await session.flushPendingEarlyMetadata(forceFinal: cursor > sliceEnd)
                    }
                    return cursor > sliceEnd && !wantsClose && !conn.isRevoked
                } else {
                    // Unknown total length (200-only without Content-Length): stream sequentially through session
                    guard initialOffset == 0 else {
                        throw CloudTuneError.protocolError("上游未提供总长度，无法按 Range 续传")
                    }
                    let respHeader = "HTTP/1.1 200 OK\r\nContent-Type: \(mime)\r\nConnection: close\r\n\r\n"
                    guard !conn.isRevoked, !Task.isCancelled, await writeSocketAsync(clientFD, Data(respHeader.utf8)) else {
                        return false
                    }
                    headersSent = true
                    var cursor: UInt64 = 0
                    while !conn.isRevoked && !Task.isCancelled {
                        let chunk = try await session.readThroughSession(
                            at: cursor,
                            maxLength: Self.localCacheSliceBytes,
                            windowCapEnd: nil
                        )
                        let epoch = session.currentStorageEpoch
                        if epoch != streamEpoch {
                            guard cursor == 0 else { return false }
                            streamEpoch = epoch
                            continue
                        }
                        if chunk.isEmpty { break }
                        if !(await writeSocketAsync(clientFD, chunk)) {
                            return false
                        }
                        cursor += UInt64(chunk.count)
                    }
                    return false
                }
            } catch is CancellationError {
                return false
            } catch {
                if !headersSent && !conn.isRevoked {
                    await respondBadGateway(clientFD, reason: "session", error: error)
                }
                return false
            }
        }

        // 4) Direct P0 path for small (< 1 MiB) assets, suffix ranges, HEAD, and 2-byte probes (still writing into isolated MediaCacheSession)
        let upstreamInitialRange: String?
        if let requestedRange {
            upstreamInitialRange = requestedRange.headerValue
        } else if isHead {
            upstreamInitialRange = "bytes=0-0"
        } else {
            upstreamInitialRange = nil
        }

        var heldPermit: TransferPriority?
        do {
            heldPermit = try await semaphore.acquire(priority: .urgentPlayback, ownerKey: "session:\(source.accountHash):\(source.trackId)")
        } catch {
            return false
        }
        defer {
            if let p = heldPermit {
                Task { await semaphore.release(priority: p) }
            }
        }
        guard !conn.isRevoked, !Task.isCancelled else { return false }

        var directHeadersSent = false
        do {
            let maxRetries = 4
            var resumeAttempt = 0
            var opened: OpenedUpstreamStream
            while true {
                do {
                    let candidate = try await openWithRefreshIfNeeded(
                        source: &source,
                        rangeHeader: upstreamInitialRange,
                        heldPermit: &heldPermit
                    )
                    if candidate.statusCode >= 500 && resumeAttempt < maxRetries && !conn.isRevoked && !Task.isCancelled {
                        resumeAttempt += 1
                        if let waitMs = RecoveryRetryPolicy.backoffDelayMilliseconds(
                            attempt: resumeAttempt,
                            baseMs: 100,
                            maxMs: 1_500,
                            remainingDeadlineMs: 4_000
                        ) {
                            try? await Task.sleep(for: .milliseconds(waitMs))
                        }
                        continue
                    }
                    opened = candidate
                    break
                } catch {
                    if conn.isRevoked || Task.isCancelled { return false }
                    resumeAttempt += 1
                    if resumeAttempt > maxRetries {
                        throw error
                    }
                }
            }
            guard !conn.isRevoked, !Task.isCancelled else { return false }

            if opened.statusCode == 416 {
                var header416 = "HTTP/1.1 416 Range Not Satisfiable\r\nAccept-Ranges: bytes\r\nContent-Length: 0\r\n"
                if let cr = opened.headers["content-range"] {
                    header416 += "Content-Range: \(cr)\r\n"
                }
                header416 += "\(connHdr)\r\n\r\n"
                let ok = await writeSocketAsync(clientFD, Data(header416.utf8))
                return ok && !wantsClose
            }

            let upstreamContentLength = opened.headers["content-length"]
                .flatMap { UInt64($0.trimmingCharacters(in: .whitespacesAndNewlines)) }

            let resolvedStart: UInt64
            var resolvedEnd: UInt64?
            var expectedResponseBytes: UInt64?

            if let suffixLen = requestedRange?.suffixLength {
                let cr = try RangeHeaderValidator.validateSuffixResponse(
                    suffixLength: suffixLen,
                    statusCode: opened.statusCode,
                    contentRangeHeader: opened.headers["content-range"]
                )
                resolvedStart = cr.start
                resolvedEnd = cr.end
                expectedResponseBytes = cr.end - cr.start + 1
            } else if let requestedRange, requestedRange.start > 0 {
                try RangeHeaderValidator.validateResumeResponse(
                    expectedStartOffset: requestedRange.start,
                    statusCode: opened.statusCode,
                    contentRangeHeader: opened.headers["content-range"]
                )
                resolvedStart = requestedRange.start
                if let cr = RangeHeaderValidator.parseContentRange(opened.headers["content-range"]) {
                    let clampedEnd = requestedRange.end.map { min(cr.end, $0) } ?? cr.end
                    resolvedEnd = clampedEnd
                    expectedResponseBytes = clampedEnd - cr.start + 1
                } else {
                    resolvedEnd = requestedRange.end
                    expectedResponseBytes = upstreamContentLength
                }
            } else {
                guard opened.statusCode == 200 || opened.statusCode == 206 else {
                    _ = await writeSocketAsync(clientFD, Data("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
                    return false
                }
                resolvedStart = 0
                if opened.statusCode == 206 {
                    if let cr = RangeHeaderValidator.parseContentRange(opened.headers["content-range"]) {
                        guard cr.start == 0 else {
                            _ = await writeSocketAsync(clientFD, Data("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
                            return false
                        }
                        let clampedEnd = requestedRange?.end.map { min(cr.end, $0) } ?? cr.end
                        resolvedEnd = clampedEnd
                        expectedResponseBytes = isHead && requestedRange == nil ? nil : (clampedEnd - cr.start + 1)
                    } else {
                        let clampedLen: UInt64? = {
                            guard let cl = upstreamContentLength else { return nil }
                            if let reqEnd = requestedRange?.end {
                                return min(cl, reqEnd + 1)
                            }
                            return cl
                        }()
                        expectedResponseBytes = isHead && requestedRange == nil ? nil : clampedLen
                        resolvedEnd = clampedLen.flatMap { $0 > 0 ? ($0 - 1) : nil }
                    }
                } else {
                    expectedResponseBytes = upstreamContentLength
                    resolvedEnd = upstreamContentLength.flatMap { $0 > 0 ? ($0 - 1) : nil }
                }
            }

            let mime = Cloud189Protocol.guessMimeType(for: source.fileName)
            let upstreamFullLength = RangeHeaderValidator.extractFullAssetLength(
                statusCode: opened.statusCode,
                requestHadRange: upstreamInitialRange != nil,
                contentRangeHeader: opened.headers["content-range"],
                contentLengthHeader: opened.headers["content-length"]
            )
            let initialStatusCode = opened.statusCode
            let initialValidator = opened.validator
            var establishedFullLength = upstreamFullLength
            var directEpoch = try? session.applyUpstreamMetadata(
                totalSize: upstreamFullLength,
                supportsRange: opened.supportsRange,
                validator: opened.validator
            )

            let formattedContentRange: String?
            if opened.statusCode == 206 {
                if let end = resolvedEnd {
                    let totalText = upstreamFullLength.map(String.init) ?? "*"
                    formattedContentRange = "bytes \(resolvedStart)-\(end)/\(totalText)"
                } else {
                    formattedContentRange = opened.headers["content-range"]
                }
            } else {
                formattedContentRange = nil
            }

            if isHead {
                if requestedRange == nil {
                    let headLength = upstreamFullLength ?? (source.expectedSize > 0 ? source.expectedSize : nil)
                    var headResp = "HTTP/1.1 200 OK\r\nContent-Type: \(mime)\r\nAccept-Ranges: bytes\r\n\(connHdr)\r\n"
                    if let headLength {
                        headResp += "Content-Length: \(headLength)\r\n"
                    }
                    headResp += "\r\n"
                    let ok = await writeSocketAsync(clientFD, Data(headResp.utf8))
                    return ok && !wantsClose
                }
                let headStatus = opened.statusCode == 206 ? "HTTP/1.1 206 Partial Content" : "HTTP/1.1 200 OK"
                var headResp = "\(headStatus)\r\nContent-Type: \(mime)\r\nAccept-Ranges: bytes\r\n\(connHdr)\r\n"
                if let expectedResponseBytes {
                    headResp += "Content-Length: \(expectedResponseBytes)\r\n"
                }
                if let formattedContentRange {
                    headResp += "Content-Range: \(formattedContentRange)\r\n"
                }
                headResp += "\r\n"
                let ok = await writeSocketAsync(clientFD, Data(headResp.utf8))
                return ok && !wantsClose
            }

            let canKeepAliveAfterBody = !wantsClose && expectedResponseBytes != nil
            let effectiveConnHdr = canKeepAliveAfterBody ? connHdr : "Connection: close"
            let statusLine = opened.statusCode == 206 ? "HTTP/1.1 206 Partial Content" : "HTTP/1.1 200 OK"
            var respHeader = "\(statusLine)\r\nContent-Type: \(mime)\r\nAccept-Ranges: bytes\r\n\(effectiveConnHdr)\r\n"
            if let expectedResponseBytes {
                respHeader += "Content-Length: \(expectedResponseBytes)\r\n"
            }
            if let formattedContentRange {
                respHeader += "Content-Range: \(formattedContentRange)\r\n"
            }
            respHeader += "\r\n"
            guard !conn.isRevoked, !Task.isCancelled, await writeSocketAsync(clientFD, Data(respHeader.utf8)) else { return false }
            directHeadersSent = true

            let trackStatusTracked = !isTinyProbe && onAccountStreamStatusUpdate != nil
            if trackStatusTracked {
                await beginDirectStreamStatus(accountHash: source.accountHash, trackId: source.trackId)
            }
            defer {
                if trackStatusTracked {
                    let acct = source.accountHash
                    let tid = source.trackId
                    Task { await self.endDirectStreamStatus(accountHash: acct, trackId: tid) }
                }
            }

            var delivered: UInt64 = 0
            var streamCompletedCleanly = false
            resumeAttempt = 0

            streamLoop: while true {
                var bytesThisAttempt: UInt64 = 0
                do {
                    for try await chunk in opened.chunks {
                        if conn.isRevoked || Task.isCancelled {
                            streamCompletedCleanly = false
                            break streamLoop
                        }
                        guard !chunk.isEmpty else { continue }
                        let slice: Data
                        if let expectedResponseBytes {
                            if delivered >= expectedResponseBytes { break }
                            let remaining = Int(min(UInt64(Int.max), expectedResponseBytes - delivered))
                            slice = chunk.count > remaining ? chunk.prefix(remaining) : chunk
                        } else {
                            slice = chunk
                        }
                        let chunkLen = UInt64(slice.count)
                        let isFinalChunk = expectedResponseBytes.map { delivered + chunkLen >= $0 } ?? false
                        if !conn.isRevoked {
                            if isTinyProbe {
                                // Tiny 2-byte probe records metadata without triggering early audio parse
                                directEpoch = try? session.applyUpstreamMetadata(
                                    totalSize: upstreamFullLength,
                                    supportsRange: opened.supportsRange,
                                    validator: opened.validator
                                )
                            } else if let directEpoch {
                                do {
                                    try session.recordDirectStreamChunk(slice, at: resolvedStart + delivered, expectedEpoch: directEpoch)
                                } catch {
                                    CoreDiagLog.ioWarning("StreamProxyServer.recordDirectStreamChunk", error: error)
                                }
                                if isFinalChunk && resolvedStart == 0 {
                                    await session.flushPendingEarlyMetadata(forceFinal: true)
                                }
                            }
                        }
                        if !(await writeSocketAsync(clientFD, slice)) || conn.isRevoked || Task.isCancelled {
                            streamCompletedCleanly = false
                            break streamLoop
                        }
                        delivered += chunkLen
                        bytesThisAttempt += chunkLen
                        resumeAttempt = 0
                        if let expectedResponseBytes, delivered >= expectedResponseBytes {
                            break
                        }
                    }

                    if conn.isRevoked || Task.isCancelled {
                        streamCompletedCleanly = false
                        break streamLoop
                    }
                    if let expectedResponseBytes, delivered < expectedResponseBytes {
                        if bytesThisAttempt > 0 {
                            resumeAttempt = 0
                        }
                        throw CloudTuneError.protocolError("上游媒体流提前结束 (已传输 \(delivered)/\(expectedResponseBytes))")
                    }
                    streamCompletedCleanly = true
                    break streamLoop
                } catch {
                    if conn.isRevoked || Task.isCancelled {
                        streamCompletedCleanly = false
                        break streamLoop
                    }
                    resumeAttempt += 1
                    if resumeAttempt > maxRetries {
                        streamCompletedCleanly = false
                        break streamLoop
                    }
                    let resumeStart = resolvedStart + delivered
                    let targetEnd = resolvedEnd ?? requestedRange?.end
                    if let targetEnd, resumeStart > targetEnd {
                        streamCompletedCleanly = !conn.isRevoked && !Task.isCancelled
                        break streamLoop
                    }
                    let resumeRange = ParsedByteRange(start: resumeStart, end: targetEnd).headerValue
                    guard let nextOpened = try? await openWithRefreshIfNeeded(
                        source: &source,
                        rangeHeader: resumeRange,
                        heldPermit: &heldPermit
                    ) else {
                        streamCompletedCleanly = false
                        break streamLoop
                    }
                    do {
                        try RangeHeaderValidator.validateResumeResponse(
                            expectedStartOffset: resumeStart,
                            statusCode: nextOpened.statusCode,
                            contentRangeHeader: nextOpened.headers["content-range"]
                        )
                        let nextUpstreamFull = RangeHeaderValidator.extractFullAssetLength(
                            statusCode: nextOpened.statusCode,
                            requestHadRange: true,
                            contentRangeHeader: nextOpened.headers["content-range"],
                            contentLengthHeader: nextOpened.headers["content-length"]
                        )
                        if delivered > 0 {
                            if (initialValidator != nil) != (nextOpened.validator != nil) {
                                streamCompletedCleanly = false
                                break streamLoop
                            }
                            if let initVal = initialValidator,
                               let nextVal = nextOpened.validator,
                               !initVal.matches(nextVal) {
                                streamCompletedCleanly = false
                                break streamLoop
                            }
                            if let prevFull = establishedFullLength,
                               let nextFull = nextUpstreamFull,
                               prevFull != nextFull {
                                streamCompletedCleanly = false
                                break streamLoop
                            }
                            if let nextFull = nextUpstreamFull, resumeStart >= nextFull {
                                streamCompletedCleanly = false
                                break streamLoop
                            }
                        }
                        let nextEpoch = try? session.applyUpstreamMetadata(
                            totalSize: nextUpstreamFull,
                            supportsRange: nextOpened.supportsRange,
                            validator: nextOpened.validator
                        )
                        if delivered > 0, nextEpoch != directEpoch {
                            streamCompletedCleanly = false
                            break streamLoop
                        }
                        directEpoch = nextEpoch
                        if establishedFullLength == nil, let nextFull = nextUpstreamFull, nextFull > 0 {
                            establishedFullLength = nextFull
                            if expectedResponseBytes == nil && requestedRange?.end == nil && nextFull >= resolvedStart {
                                expectedResponseBytes = nextFull - resolvedStart
                                resolvedEnd = nextFull - 1
                            }
                        }
                        opened = nextOpened
                    } catch {
                        streamCompletedCleanly = false
                        break streamLoop
                    }
                }
            }

            if streamCompletedCleanly && !conn.isRevoked && !Task.isCancelled && initialStatusCode == 200 && expectedResponseBytes == nil && resolvedStart == 0 && !isTinyProbe {
                await session.finalizeDirectStreamAtEOF(finalBytes: delivered, expectedEpoch: directEpoch)
            }
            if resolvedStart == 0 && !isTinyProbe && !conn.isRevoked && !Task.isCancelled {
                await session.flushPendingEarlyMetadata(forceFinal: streamCompletedCleanly)
            }
            return streamCompletedCleanly && canKeepAliveAfterBody && !conn.isRevoked
        } catch {
            if !directHeadersSent && !conn.isRevoked {
                await respondBadGateway(clientFD, reason: "direct", error: error)
            }
            return false
        }
    }

    private nonisolated func openWithRefreshIfNeeded(
        source: inout StreamSourceRegistration,
        rangeHeader: String?,
        heldPermit: inout TransferPriority?
    ) async throws -> OpenedUpstreamStream {
        let ownerKey = "session:\(source.accountHash):\(source.trackId)"
        if let refresher = urlRefresher, Cloud189Protocol.isLinkNearExpiry(source.remoteURL) {
            let expiredURL = source.remoteURL
            if let p = heldPermit {
                heldPermit = nil
                await semaphore.release(priority: p)
            }
            if let newURL = try? await refresher(source.trackId, expiredURL) {
                source.remoteURL = newURL
                _ = await updateSourceURL(token: source.token, registrationID: source.registrationID, newURL: newURL)
            }
        }
        if heldPermit == nil {
            heldPermit = try await semaphore.acquire(priority: .urgentPlayback, ownerKey: ownerKey)
        }
        let initial = try await fetcher.openUpstream(url: source.remoteURL, rangeHeader: rangeHeader)
        if RecoveryRetryPolicy.shouldTriggerURLRefresh(statusCode: initial.statusCode), let refresher = urlRefresher {
            let failedURL = source.remoteURL
            // Always release transfer permit BEFORE awaiting URL refresh to prevent multi-stream deadlock.
            if let p = heldPermit {
                heldPermit = nil
                await semaphore.release(priority: p)
            }
            let newURL = try await refresher(source.trackId, failedURL)
            heldPermit = try await semaphore.acquire(priority: .urgentPlayback, ownerKey: ownerKey)
            source.remoteURL = newURL
            _ = await updateSourceURL(token: source.token, registrationID: source.registrationID, newURL: newURL)
            let reopened = try await fetcher.openUpstream(url: newURL, rangeHeader: rangeHeader)
            if (200..<300).contains(reopened.statusCode), reopened.finalURL != source.remoteURL {
                source.remoteURL = reopened.finalURL
                if await updateSourceURL(token: source.token, registrationID: source.registrationID, newURL: reopened.finalURL) {
                    await onEdgeURLResolved?(source.trackId, reopened.finalURL)
                }
            }
            return reopened
        }
        if (200..<300).contains(initial.statusCode), initial.finalURL != source.remoteURL {
            source.remoteURL = initial.finalURL
            if await updateSourceURL(token: source.token, registrationID: source.registrationID, newURL: initial.finalURL) {
                await onEdgeURLResolved?(source.trackId, initial.finalURL)
            }
        }
        return initial
    }

    private nonisolated static func parseHTTPRequestBuffer(
        _ buffer: inout Data,
        terminator: Data
    ) -> (method: String, path: String, headers: [String: String])? {
        guard let termRange = buffer.range(of: terminator) else {
            return nil
        }
        let headerData = buffer.subdata(in: 0..<termRange.lowerBound)
        if termRange.upperBound < buffer.count {
            buffer = buffer.subdata(in: termRange.upperBound..<buffer.count)
        } else {
            buffer.removeAll(keepingCapacity: true)
        }
        guard let text = String(data: headerData, encoding: .utf8) else { return nil }
        let lines = text.components(separatedBy: "\r\n")
        guard let first = lines.first else { return nil }
        let reqParts = first.split(separator: " ")
        guard reqParts.count >= 2 else { return nil }
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            if line.isEmpty { break }
            if let colon = line.firstIndex(of: ":") {
                let k = line[..<colon].trimmingCharacters(in: .whitespaces).lowercased()
                let v = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
                headers[k] = v
            }
        }
        let rawPath = String(reqParts[1]).split(separator: "?", maxSplits: 1).first.map(String.init) ?? "/"
        return (String(reqParts[0]), rawPath, headers)
    }
}
