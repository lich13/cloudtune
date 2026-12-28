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

    /// `Content-Length`. A 200 always carries the whole asset, so there it is the total even if a range was asked for.
    package var declaredBodyLength: UInt64? {
        Cloud189Protocol.headerValue(in: headers, name: "content-length")
            .flatMap { UInt64($0.trimmingCharacters(in: .whitespacesAndNewlines)) }
    }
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

    package func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let ctx = lock.withLock { contextsByTaskID.removeValue(forKey: task.taskIdentifier) }
        ctx?.handleCompletion(error: error)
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
    private var sourcesByToken: [String: StreamSourceRegistration] = [:]
    private var cacheStoresByAccount: [String: CacheStore] = [:]
    private var sessionsByKey: [String: MediaCacheSession] = [:]
    private var sessionCreations: [String: Task<MediaCacheSession, Error>] = [:]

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

    private static func isReusable(_ session: MediaCacheSession, for registration: StreamSourceRegistration) -> Bool {
        !session.isSessionRevoked
            && session.hasValidBackingOnDisk
            && session.isCompatible(withExpectedSize: registration.expectedSize)
    }

    package func obtainOrCreateSession(
        for registration: StreamSourceRegistration,
        cacheStore: CacheStore
    ) async throws -> MediaCacheSession {
        cacheStoresByAccount[registration.accountHash] = cacheStore
        return try await obtainSession(for: registration, cacheStore: cacheStore) { server in
            server.cacheStoresByAccount[registration.accountHash] != nil
        }
    }

    /// `isStillWanted` is asked again after every suspension: the account may have logged out or the client may be gone by then.
    private func obtainSession(
        for registration: StreamSourceRegistration,
        cacheStore: CacheStore,
        isStillWanted: @escaping @Sendable (isolated StreamProxyServer) -> Bool
    ) async throws -> MediaCacheSession {
        let key = Self.sessionKey(accountHash: registration.accountHash, trackId: registration.trackId)
        while true {
            try Task.checkCancellation()
            guard isStillWanted(self) else { throw CancellationError() }
            if let existing = sessionsByKey[key] {
                if Self.isReusable(existing, for: registration) {
                    existing.updateRegistration(registration)
                    return existing
                }
                sessionsByKey.removeValue(forKey: key)
                existing.revokeAndCancelAll()
            }
            // Runs to its end even if the caller that started it gives up. Creating a second session over the same
            // directory meanwhile would let the first one's clean-up delete the files of the second.
            let creation = sessionCreations[key] ?? Task {
                defer { sessionCreations[key] = nil }
                return try await createSession(
                    forKey: key, registration: registration, cacheStore: cacheStore, isStillWanted: isStillWanted
                )
            }
            sessionCreations[key] = creation
            do {
                let created = try await creation.value
                if Self.isReusable(created, for: registration) {
                    created.updateRegistration(registration)
                    return created
                }
            } catch is CancellationError {
                // Whoever started this creation is gone; the checks above decide whether this caller is as well.
            }
        }
    }

    private func createSession(
        forKey key: String,
        registration: StreamSourceRegistration,
        cacheStore: CacheStore,
        isStillWanted: @Sendable (isolated StreamProxyServer) -> Bool
    ) async throws -> MediaCacheSession {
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
        guard isStillWanted(self) else {
            created.revokeAndCancelAll()
            throw CancellationError()
        }
        sessionsByKey[key] = created
        return created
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
            for conn in connectionRegistry.removeAll(matchingToken: registration.token) {
                conn.revokeAndShutdownSocket()
            }
        }
        sourcesByToken[registration.token] = registration
        cacheStoresByAccount[registration.accountHash] = cacheStore
        if let previousReg,
           previousReg.accountHash != registration.accountHash || previousReg.trackId != registration.trackId {
            revokeOrphanedSessionIfNoOtherTokens(accountHash: previousReg.accountHash, trackId: previousReg.trackId)
        }
        let key = Self.sessionKey(accountHash: registration.accountHash, trackId: registration.trackId)
        if let existing = sessionsByKey[key] {
            if Self.isReusable(existing, for: registration) {
                existing.updateRegistration(registration)
            } else {
                sessionsByKey.removeValue(forKey: key)
                existing.revokeAndCancelAll()
            }
        }

        let encodedName = Cloud189Protocol.sanitizeFileName(registration.fileName)
            .addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? "track.bin"
        return URL(string: "http://127.0.0.1:\(activePort)/stream/\(registration.token)/\(encodedName)")!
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
        for conn in connectionRegistry.removeAll(matchingToken: token) {
            conn.revokeAndShutdownSocket()
        }
        if let removedReg {
            revokeOrphanedSessionIfNoOtherTokens(accountHash: removedReg.accountHash, trackId: removedReg.trackId)
        }
    }

    package func revokeAllSources(forAccountHash accountHash: String) {
        sourcesByToken = sourcesByToken.filter { $0.value.accountHash != accountHash }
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
        closeListenerAndConnections()
        clearSourcesAndSessions()
    }

    /// Callable while the process exits: sockets close before this returns, the rest follows on the actor.
    package nonisolated func shutdownImmediate() {
        closeListenerAndConnections()
        Task { await self.clearSourcesAndSessions() }
    }

    private nonisolated func closeListenerAndConnections() {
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

    private func clearSourcesAndSessions() {
        sourcesByToken.removeAll()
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

    private nonisolated func runClientKeepAliveLoop(_ clientFD: Int32) async {
        var carryover = Data()
        while !Task.isCancelled {
            guard let req = await readHTTPRequestAsync(clientFD, carryover: &carryover) else {
                Darwin.close(clientFD)
                return
            }

            let parts = req.path.split(separator: "/")
            guard parts.count >= 2, parts[0] == "stream" else {
                _ = await writeSocketAsync(clientFD, Self.responseHead("404 Not Found"))
                Darwin.close(clientFD)
                return
            }
            let token = String(parts[1])
            guard let (foundSource, cacheStore, conn) = await acquireConnection(token: token, clientFD: clientFD) else {
                _ = await writeSocketAsync(clientFD, Self.responseHead("404 Not Found"))
                Darwin.close(clientFD)
                return
            }

            let worker = Task<Bool, Never> { [weak self] in
                guard let self else { return false }
                return await self.serveSingleClientRequest(
                    clientFD: clientFD,
                    conn: conn,
                    source: foundSource,
                    cacheStore: cacheStore,
                    req: req
                )
            }
            conn.attachCancelHandler { worker.cancel() }
            let disconnectWatch = watchForDisconnect(clientFD) { worker.cancel() }
            let canKeepAlive = await worker.value
            disconnectWatch?.cancel()
            unregisterConnection(id: conn.id)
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

    /// Without a `contentLength` the body ends when the connection closes, and seeking is not offered.
    private static func responseHead(
        _ status: String,
        mime: String? = nil,
        contentLength: UInt64? = 0,
        contentRange: String? = nil,
        keepAlive: Bool = false
    ) -> Data {
        var head = "HTTP/1.1 \(status)\r\n"
        if let mime {
            head += "Content-Type: \(mime)\r\n"
        }
        if let contentRange {
            head += "Content-Range: \(contentRange)\r\n"
        }
        if let contentLength {
            head += "Accept-Ranges: bytes\r\nContent-Length: \(contentLength)\r\n"
        }
        // Without this AVPlayer copies the whole asset into a temporary file of its own at full speed: every byte is
        // written twice, and a film ends up on disk in full however small the window kept here is.
        head += "Cache-Control: no-store\r\n"
        head += keepAlive ? "Connection: keep-alive\r\nKeep-Alive: timeout=15\r\n\r\n" : "Connection: close\r\n\r\n"
        return Data(head.utf8)
    }

    /// The headers answering `range` on an asset of known length, and the inclusive span they promise (none: 416).
    private static func mediaResponse(
        for range: ParsedByteRange?,
        total: UInt64,
        fileName: String,
        keepAlive: Bool
    ) -> (head: Data, span: (start: UInt64, end: UInt64)?) {
        let mime = Cloud189Protocol.guessMimeType(for: fileName)
        guard let range else {
            return (responseHead("200 OK", mime: mime, contentLength: total, keepAlive: keepAlive), (0, total - 1))
        }
        guard let span = range.resolve(totalLength: total) else {
            return (responseHead("416 Range Not Satisfiable", contentRange: "bytes */\(total)", keepAlive: keepAlive), nil)
        }
        let head = responseHead(
            "206 Partial Content",
            mime: mime,
            contentLength: span.end - span.start + 1,
            contentRange: "bytes \(span.start)-\(span.end)/\(total)",
            keepAlive: keepAlive
        )
        return (head, span)
    }

    /// Returns nil when the track is not completely cached, otherwise whether the connection can be kept alive.
    private nonisolated func serveFromLocalCache(
        clientFD: Int32,
        conn: ActiveStreamConnection,
        source: StreamSourceRegistration,
        cacheStore: CacheStore,
        range: ParsedByteRange?,
        isHead: Bool,
        keepAlive: Bool
    ) async -> Bool? {
        guard let cachedURL = await cacheStore.existingCachedFile(trackId: source.trackId),
              let fh = try? FileHandle(forReadingFrom: cachedURL) else {
            return nil
        }
        defer { try? fh.close() }
        guard let fileSize = try? fh.seekToEnd(), fileSize > 0 else {
            return nil
        }
        let (head, span) = Self.mediaResponse(for: range, total: fileSize, fileName: source.fileName, keepAlive: keepAlive)
        guard !conn.isRevoked, !Task.isCancelled, await writeSocketAsync(clientFD, head) else { return false }
        guard let span, !isHead else { return keepAlive }

        var remaining = span.end - span.start + 1
        do {
            try fh.seek(toOffset: span.start)
            while remaining > 0 {
                if conn.isRevoked || Task.isCancelled { return false }
                let toRead = Int(min(UInt64(Self.localCacheSliceBytes), remaining))
                guard let data = try fh.read(upToCount: toRead), !data.isEmpty,
                      await writeSocketAsync(clientFD, data) else {
                    return false
                }
                remaining -= UInt64(data.count)
            }
        } catch {
            return false
        }
        return keepAlive && !conn.isRevoked
    }

    private nonisolated func serveHead(
        clientFD: Int32,
        source: StreamSourceRegistration,
        session: MediaCacheSession,
        range: ParsedByteRange?,
        keepAlive: Bool
    ) async throws -> Bool {
        try await session.ensureMetadataProbed(priority: .urgentPlayback)
        let head: Data
        if let total = session.knownTotalSize, total > 0 {
            head = Self.mediaResponse(for: range, total: total, fileName: source.fileName, keepAlive: keepAlive).head
        } else {
            head = Self.responseHead(
                "200 OK",
                mime: Cloud189Protocol.guessMimeType(for: source.fileName),
                contentLength: source.expectedSize > 0 ? source.expectedSize : nil,
                keepAlive: keepAlive
            )
        }
        return await writeSocketAsync(clientFD, head) && keepAlive
    }

    /// Streams the requested span out of the shared session, whatever mix of stored bytes and upstream transfers that takes.
    /// Throws only while nothing has been sent, so the caller can still answer 502.
    private nonisolated func serveThroughSession(
        clientFD: Int32,
        conn: ActiveStreamConnection,
        source: StreamSourceRegistration,
        session: MediaCacheSession,
        range: ParsedByteRange?,
        keepAlive: Bool
    ) async throws -> Bool {
        session.attachReader(initialOffset: range?.start ?? 0)
        defer { session.detachReader() }
        if let range, range.isSuffix || range.start > 0 {
            // From offset 0 the first slice reports the length itself, which saves a round trip before playback starts.
            try await session.ensureMetadataProbed(priority: .urgentPlayback)
        }

        let head: Data
        let start: UInt64
        let endExclusive: UInt64?
        let epoch: UInt64
        var chunk: Data
        while true {
            let openingEpoch = session.currentStorageEpoch
            var opening: (start: UInt64, end: UInt64)?
            if let total = session.knownTotalSize, total > 0 {
                let response = Self.mediaResponse(for: range, total: total, fileName: source.fileName, keepAlive: keepAlive)
                guard let span = response.span else {
                    return await writeSocketAsync(clientFD, response.head) && keepAlive
                }
                opening = span
            } else if let range, range.isSuffix || range.start > 0 {
                throw CloudTuneError.protocolError("上游未提供总长度，无法按 Range 续传")
            }
            let openingStart = opening?.start ?? 0
            let openingEnd = (opening?.end ?? range?.end).map { min($0, .max - 1) + 1 }
            let first = try await session.readThroughSession(
                at: openingStart,
                maxLength: Int(min(UInt64(Self.localCacheSliceBytes), (openingEnd ?? .max) - openingStart)),
                windowCapEnd: openingEnd
            )
            let total = session.knownTotalSize
            // Everything the headers promise must describe the version these first bytes belong to.
            guard session.currentStorageEpoch == openingEpoch else { continue }
            if let total, total > 0 {
                let response = Self.mediaResponse(for: range, total: total, fileName: source.fileName, keepAlive: keepAlive)
                head = response.head
                endExclusive = response.span.map { $0.end + 1 }
            } else {
                head = Self.responseHead("200 OK", mime: Cloud189Protocol.guessMimeType(for: source.fileName), contentLength: nil)
                endExclusive = nil
            }
            start = openingStart
            epoch = openingEpoch
            chunk = first
            break
        }
        guard !conn.isRevoked, !Task.isCancelled, await writeSocketAsync(clientFD, head) else { return false }

        let servesWholeAsset = start == 0 && (endExclusive == nil || endExclusive == session.knownTotalSize)
        var cursor = start
        while !chunk.isEmpty {
            let next = cursor + UInt64(chunk.count)
            if servesWholeAsset && next == endExclusive {
                await session.flushPendingEarlyMetadata(forceFinal: true)
            }
            guard await writeSocketAsync(clientFD, chunk), !conn.isRevoked, !Task.isCancelled else { return false }
            cursor = next
            if cursor == endExclusive { return keepAlive }
            guard let following = try? await session.readThroughSession(
                at: cursor,
                maxLength: Int(min(UInt64(Self.localCacheSliceBytes), (endExclusive ?? .max) - cursor)),
                windowCapEnd: endExclusive
            ), session.currentStorageEpoch == epoch else {
                // Either the transfer failed or the upstream asset was replaced; bytes of two versions must never share a response.
                return false
            }
            chunk = following
        }
        if servesWholeAsset && endExclusive == nil {
            await session.flushPendingEarlyMetadata(forceFinal: true)
        }
        return false
    }

    private nonisolated func serveSingleClientRequest(
        clientFD: Int32,
        conn: ActiveStreamConnection,
        source: StreamSourceRegistration,
        cacheStore: CacheStore,
        req: (method: String, path: String, headers: [String: String])
    ) async -> Bool {
        let isHead = req.method.uppercased() == "HEAD"
        let keepAlive = req.headers["connection"]?.lowercased().contains("close") != true
        var range: ParsedByteRange?
        if let rawRange = req.headers["range"], !rawRange.isEmpty {
            range = RangeHeaderValidator.parseRequestRange(rawRange)
            guard range != nil else {
                return await writeSocketAsync(clientFD, Self.responseHead("416 Range Not Satisfiable", keepAlive: keepAlive)) && keepAlive
            }
        }

        // A completely cached track needs neither a session nor any transfer permit.
        if let servedFromCache = await serveFromLocalCache(
            clientFD: clientFD,
            conn: conn,
            source: source,
            cacheStore: cacheStore,
            range: range,
            isHead: isHead,
            keepAlive: keepAlive
        ) {
            return servedFromCache
        }

        do {
            let session = try await obtainSession(for: source, cacheStore: cacheStore) { server in
                server.isClientRegistrationActive(conn: conn, registration: source)
            }
            if isHead {
                return try await serveHead(clientFD: clientFD, source: source, session: session, range: range, keepAlive: keepAlive)
            }
            return try await serveThroughSession(
                clientFD: clientFD, conn: conn, source: source, session: session, range: range, keepAlive: keepAlive
            )
        } catch {
            guard !(error is CancellationError), !conn.isRevoked else { return false }
            CoreDiagLog.ioWarning("StreamProxyServer.badGateway", error: error)
            _ = await writeSocketAsync(clientFD, Self.responseHead("502 Bad Gateway"))
            return false
        }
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
