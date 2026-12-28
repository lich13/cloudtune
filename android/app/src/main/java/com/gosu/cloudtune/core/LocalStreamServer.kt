package com.gosu.cloudtune.core

import com.gosu.cloudtune.media.ExtractedAudioMetadata
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

data class StreamSourceRegistration(
    val token: String = UUID.randomUUID().toString(),
    val accountHash: String,
    val trackId: String,
    @Volatile var remoteUrl: String,
    val cacheDestination: File,
    val expectedSize: Long,
    val fileName: String,
    val cacheLimitBytes: Long,
    val cacheThreads: Int = AccountSettings.DEFAULT_CACHE_THREADS
)

data class AssetVersionValidator(
    val etag: String? = null,
    val lastModified: String? = null
) {
    fun matches(other: AssetVersionValidator?): Boolean {
        // RFC 9110 §8.8.3.2 & §15.3.7.3: Byte-range splicing requires strong validator comparison.
        // Never strip W/ prefixes to equate weak ETags with strong or weak ETags, and never
        // blind-splice when one response provides a validator and another omits it or mismatches.
        val e1 = etag?.trim()?.takeIf { it.isNotEmpty() }
        val e2 = other?.etag?.trim()?.takeIf { it.isNotEmpty() }
        if (e1 != null || e2 != null) {
            if (e1 == null || e2 == null) return false
            if (isWeakEtag(e1) || isWeakEtag(e2)) return false
            return e1 == e2
        }
        val m1 = lastModified?.trim()?.takeIf { it.isNotEmpty() }
        val m2 = other?.lastModified?.trim()?.takeIf { it.isNotEmpty() }
        if (m1 != null) {
            return m2 != null && m1 == m2
        }
        if (m2 != null) {
            return false
        }
        return true
    }

    companion object {
        fun isWeakEtag(raw: String?): Boolean {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            return trimmed.startsWith("W/", ignoreCase = true)
        }

        fun fromHeaders(headers: Map<String, String>): AssetVersionValidator? {
            val etag = Cloud189Protocol.headerValue(headers, "etag")
            val lastMod = Cloud189Protocol.headerValue(headers, "last-modified")
            if (etag == null && lastMod == null) return null
            return AssetVersionValidator(etag = etag, lastModified = lastMod)
        }
    }
}

data class OpenedUpstreamStream(
    val statusCode: Int,
    val headers: Map<String, String>,
    val bodyStream: InputStream,
    val onClose: () -> Unit = {},
    val finalUrl: String? = null,
    val totalSize: Long? = null,
    val supportsRange: Boolean = statusCode == 206 ||
        Cloud189Protocol.headerValue(headers, "accept-ranges")?.lowercase(Locale.US) == "bytes",
    val validator: AssetVersionValidator? = AssetVersionValidator.fromHeaders(headers)
) {
    private val onCloseInvoked = AtomicBoolean(false)

    internal fun invokeOnCloseOnce() {
        if (onCloseInvoked.compareAndSet(false, true)) {
            runCatching { onClose() }
        }
    }
}

fun interface UpstreamStreamOpener {
    suspend fun open(url: String, rangeHeader: String?): OpenedUpstreamStream
}

internal fun OpenedUpstreamStream.closeGracefully() {
    runCatching { bodyStream.close() }
    invokeOnCloseOnce()
}

internal fun OpenedUpstreamStream.abortImmediately() {
    invokeOnCloseOnce()
    runCatching { bodyStream.close() }
}

internal suspend inline fun <T> OpenedUpstreamStream.useWithCancelAbort(
    noinline isExternallyRevoked: (() -> Boolean)? = null,
    crossinline block: suspend (AtomicBoolean) -> T
): T {
    val stream = this
    var enteredInner = false
    return try {
        if (!currentCoroutineContext().isActive || (isExternallyRevoked?.invoke() == true)) {
            stream.abortImmediately()
            currentCoroutineContext().ensureActive()
        }
        runWithImmediateCancelAbort(
            onCancelAbort = { stream.abortImmediately() }
        ) { abortedFlag ->
            enteredInner = true
            try {
                block(abortedFlag)
            } finally {
                val shouldAbort = abortedFlag.get() ||
                    !currentCoroutineContext().isActive ||
                    (isExternallyRevoked?.invoke() == true)
                if (shouldAbort) {
                    stream.abortImmediately()
                } else {
                    stream.closeGracefully()
                }
            }
        }
    } catch (t: Throwable) {
        if (!enteredInner) {
            stream.abortImmediately()
        }
        throw t
    }
}

internal suspend fun UpstreamStreamOpener.openWithCancelAbort(
    url: String,
    rangeHeader: String?
): OpenedUpstreamStream {
    val openedRef = AtomicReference<OpenedUpstreamStream?>(null)
    return runWithImmediateCancelAbort(
        onCancelAbort = { openedRef.getAndSet(null)?.abortImmediately() }
    ) { abortedFlag ->
        val opened = open(url, rangeHeader)
        openedRef.set(opened)
        if (abortedFlag.get() || !currentCoroutineContext().isActive) {
            openedRef.getAndSet(null)?.abortImmediately()
            currentCoroutineContext().ensureActive()
        }
        opened
    }
}

class OkHttpUpstreamStreamOpener(
    private val client: OkHttpClient = CloudTuneHttp.mediaClient
) : UpstreamStreamOpener {
    override suspend fun open(url: String, rangeHeader: String?): OpenedUpstreamStream {
        val activeCall = AtomicReference<Call?>(null)
        val createdStream = AtomicReference<OpenedUpstreamStream?>(null)
        return runWithImmediateCancelAbort(
            onCancelAbort = {
                activeCall.getAndSet(null)?.let { call ->
                    CloudTuneHttp.unregisterActiveCall(call)
                    runCatching { call.cancel() }
                }
                createdStream.getAndSet(null)?.abortImmediately()
            }
        ) { abortedFlag ->
            withContext(Dispatchers.IO) {
                var currentUrl = Cloud189Protocol.normalizeMediaStreamUrl(url)
                var redirects = 0

                while (redirects < MAX_STREAM_REDIRECTS) {
                    ensureActive()
                    val attemptStartNs = System.nanoTime()
                    var call: Call? = null
                    var handoffToStream = false
                    var openedResponse: okhttp3.Response? = null
                    try {
                        val httpUrl = currentUrl.toHttpUrlOrNull()
                            ?: throw CloudTuneException("上游媒体地址无效", reasonCode = "INVALID_MEDIA_URL")
                        val currentUri = runCatching { httpUrl.toUri() }.getOrNull()
                        val reqBuilder = Request.Builder()
                            .url(httpUrl)
                            .get()
                            .header("Accept", "*/*")
                            .header("Accept-Encoding", "identity")
                            .header("Referer", Cloud189Constants.REFERER)
                            .header("User-Agent", Cloud189Constants.DESKTOP_BROWSER_USER_AGENT)
                        if (rangeHeader != null) {
                            if (!Cloud189Protocol.isValidOkHttpHeaderValue(rangeHeader)) {
                                throw CloudTuneException("Range 请求头无效", reasonCode = "INVALID_HEADER")
                            }
                            reqBuilder.header("Range", rangeHeader)
                        }

                        val createdCall = client.newCall(reqBuilder.build())
                        call = createdCall
                        val callEpoch = CloudTuneHttp.currentNetworkEpoch
                        CloudTuneHttp.registerActiveCall(createdCall, callEpoch)
                        activeCall.set(createdCall)
                        if (abortedFlag.get() || !isActive) {
                            activeCall.compareAndSet(createdCall, null)
                            CloudTuneHttp.unregisterActiveCall(createdCall)
                            runCatching { createdCall.cancel() }
                            ensureActive()
                        }

                        val response = createdCall.execute()
                        openedResponse = response
                        if (abortedFlag.get() || !isActive) {
                            runCatching { response.close() }
                            runCatching { createdCall.cancel() }
                            ensureActive()
                        }

                        val status = response.code
                        if (status in REDIRECT_STATUS_CODES) {
                            val location = response.header("Location")?.trim()?.takeIf { it.isNotEmpty() }
                            if (location != null) {
                                val resolvedTarget = response.request.url.resolve(location)?.toString()
                                    ?: runCatching {
                                        if (currentUri != null) currentUri.resolve(location).toString()
                                        else URL(URL(currentUrl), location).toString()
                                    }.getOrNull()
                                if (resolvedTarget.isNullOrBlank() ||
                                    (!resolvedTarget.startsWith("http://", ignoreCase = true) &&
                                        !resolvedTarget.startsWith("https://", ignoreCase = true))
                                ) {
                                    runCatching { response.close() }
                                    throw CloudTuneException(
                                        "媒体流重定向地址无效",
                                        httpStatusCode = status,
                                        reasonCode = "INVALID_REDIRECT"
                                    )
                                }
                                runCatching { response.close() }
                                activeCall.compareAndSet(createdCall, null)
                                CloudTuneHttp.unregisterActiveCall(createdCall)
                                currentUrl = Cloud189Protocol.normalizeMediaStreamUrl(resolvedTarget)
                                redirects += 1
                                continue
                            }
                        }

                        if (status !in 200..299) {
                            val durMs = ((System.nanoTime() - attemptStartNs) / 1_000_000L).coerceAtLeast(0L)
                            CloudTuneDiagLog.record(
                                level = CloudTuneDiagLog.Level.WARN,
                                stage = "upstream",
                                urlForHost = currentUrl,
                                redirectCount = redirects,
                                httpStatus = status,
                                reasonCode = "HTTP_$status",
                                durMs = durMs
                            )
                        }

                        val headers = LinkedHashMap<String, String>(response.headers.size)
                        for (i in 0 until response.headers.size) {
                            headers[response.headers.name(i).lowercase(Locale.US)] = response.headers.value(i)
                        }
                        val resolvedFinalUrl = Cloud189Protocol.normalizeMediaStreamUrl(
                            response.request.url.toString()
                        )
                        val contentLength = headers["content-length"]?.trim()?.toLongOrNull()
                        val totalAssetSize = RangeHeaderValidator.extractFullAssetLength(
                            statusCode = status,
                            requestHadRange = rangeHeader != null || status == 206,
                            contentRangeHeader = headers["content-range"],
                            contentLengthHeader = headers["content-length"]
                        )
                        val body = UpstreamBody(createdCall, response, contentLength)
                        val opened = OpenedUpstreamStream(
                            statusCode = status,
                            headers = headers,
                            bodyStream = body,
                            onClose = body::abort,
                            finalUrl = resolvedFinalUrl,
                            totalSize = totalAssetSize
                        )
                        createdStream.set(opened)
                        handoffToStream = true
                        activeCall.compareAndSet(createdCall, null)
                        if (abortedFlag.get() || !isActive) {
                            createdStream.getAndSet(null)?.abortImmediately()
                            ensureActive()
                        }
                        return@withContext opened
                    } catch (t: Throwable) {
                        if (!handoffToStream) {
                            call?.let { c ->
                                activeCall.compareAndSet(c, null)
                                CloudTuneHttp.unregisterActiveCall(c)
                                runCatching { c.cancel() }
                            }
                            runCatching { openedResponse?.close() }
                        }
                        if (abortedFlag.get() || !isActive) {
                            ensureActive()
                        }
                        if (t !is CancellationException) {
                            val durMs = ((System.nanoTime() - attemptStartNs) / 1_000_000L).coerceAtLeast(0L)
                            CloudTuneDiagLog.record(
                                level = CloudTuneDiagLog.Level.WARN,
                                stage = "upstream",
                                urlForHost = currentUrl,
                                redirectCount = redirects,
                                httpStatus = CloudTuneDiagLog.extractHttpStatus(t),
                                reasonCode = CloudTuneDiagLog.classifyThrowableReason(t),
                                exc = CloudTuneDiagLog.describeExceptionChain(t),
                                durMs = durMs
                            )
                        }
                        throw t
                    }
                }
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.WARN,
                    stage = "upstream",
                    urlForHost = currentUrl,
                    redirectCount = redirects,
                    reasonCode = "TOO_MANY_REDIRECTS"
                )
                throw CloudTuneException("媒体流重定向次数过多", reasonCode = "TOO_MANY_REDIRECTS")
            }
        }
    }

    companion object {
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private const val MAX_STREAM_REDIRECTS = 6
    }
}

/** A response body that leaves its connection reusable once read (or nearly read) to the end and cancels the call otherwise. */
private class UpstreamBody(
    private val call: Call,
    private val response: okhttp3.Response,
    private val contentLength: Long?
) : FilterInputStream(response.body!!.byteStream()) {
    private var received = 0L
    @Volatile
    private var reachedEof = contentLength == 0L
    private val released = AtomicBoolean(false)

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = try {
            super.read(b, off, len)
        } catch (t: Throwable) {
            call.cancel()
            throw t
        }
        if (n > 0) received += n
        if (n < 0 || (contentLength != null && received >= contentLength)) reachedEof = true
        return n
    }

    override fun close() {
        if (released.get()) return
        if (!reachedEof && contentLength != null && contentLength - received <= SMALL_DRAIN_MAX_BYTES) {
            runCatching {
                val scratch = ByteArray(4096)
                while (!reachedEof) read(scratch)
            }
        }
        abort()
    }

    /** Cancelling the call also unblocks another thread that is reading or draining this body. */
    fun abort() {
        if (!reachedEof) call.cancel()
        if (released.compareAndSet(false, true)) {
            runCatching { response.close() }
            CloudTuneHttp.unregisterActiveCall(call)
        }
    }

    private companion object {
        private const val SMALL_DRAIN_MAX_BYTES = 32_768L
    }
}

/**
 * Hands out shared [MediaCacheSession]s: to the in-process player through `cloudtune://` leases, and to external
 * players through a loopback HTTP/1.1 server that starts with the first [registerSource].
 */
class LocalStreamServer(
    private val limiter: GlobalTransferLimiter,
    private val opener: UpstreamStreamOpener = OkHttpUpstreamStreamOpener(),
    private val onAccountStreamStatusUpdate: ((String, String, TransferStatus?) -> Unit)? = null,
    private val onWriteThroughCompleted: ((String, String, File) -> Unit)? = null,
    private val urlRefresher: (suspend (String, String?) -> String)? = null,
    private val onEdgeUrlResolved: ((String, String) -> Unit)? = null,
    private val maxRegisteredSources: Int = MAX_REGISTERED_SOURCES,
    private val onEarlyMetadata: ((String, String, ExtractedAudioMetadata) -> Unit)? = null
) : AutoCloseable {
    class InProcessStreamLease internal constructor(
        internal val id: UUID = UUID.randomUUID(),
        val accountHash: String,
        val token: String,
        val registration: StreamSourceRegistration,
        val cacheManager: CacheManager,
        private val server: LocalStreamServer
    ) : AutoCloseable {
        internal val revoked = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)
        private val revokeLock = Any()
        private val revokeCallbacks = ArrayList<() -> Unit>()
        @Volatile private var attachedSession: MediaCacheSession? = null

        val isRevoked: Boolean get() = revoked.get()
        val isClosedOrRevoked: Boolean get() = revoked.get() || closed.get()

        internal fun registerRevokeHook(callback: () -> Unit): () -> Unit {
            val alreadyRevoked = synchronized(revokeLock) {
                if (revoked.get() || closed.get()) {
                    true
                } else {
                    revokeCallbacks.add(callback)
                    false
                }
            }
            if (alreadyRevoked) {
                runCatching { callback() }
                return {}
            }
            return {
                synchronized(revokeLock) {
                    revokeCallbacks.remove(callback)
                }
            }
        }

        internal fun markRevokedAndNotify() {
            val callbacks: List<() -> Unit>
            synchronized(revokeLock) {
                if (!revoked.compareAndSet(false, true)) return
                callbacks = revokeCallbacks.toList()
                revokeCallbacks.clear()
            }
            for (cb in callbacks) {
                runCatching { cb() }
            }
        }

        fun bindAndAttachSession(initialOffset: Long): MediaCacheSession {
            if (revoked.get() || closed.get()) {
                throw IOException("媒体流令牌已失效或已关闭")
            }
            val session = server.obtainAndAttachSessionForLease(this, initialOffset)
                ?: throw IOException("媒体流令牌已失效或已切换账号")
            attachedSession = session
            if (revoked.get() || closed.get()) {
                attachedSession = null
                server.detachReader(session)
                throw IOException("媒体流令牌已失效")
            }
            return session
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val callbacks = synchronized(revokeLock) {
                val list = revokeCallbacks.toList()
                revokeCallbacks.clear()
                list
            }
            for (cb in callbacks) {
                runCatching { cb() }
            }
            val sess = attachedSession
            attachedSession = null
            try {
                sess?.let(server::detachReader)
            } finally {
                server.releaseInProcessLease(id)
            }
        }
    }

    private class ActiveClientSession(
        val id: UUID = UUID.randomUUID(),
        val accountHash: String,
        val token: String,
        val socket: Socket,
        val job: Job?
    ) {
        val revoked = AtomicBoolean(false)

        fun revoke() {
            revoked.set(true)
            dispatchNetworkAbort { socket.close() }
            job?.cancel()
        }
    }

    private data class EnqueuedSessionRevoke(
        val key: String,
        val session: MediaCacheSession,
        val prevFinalizer: CompletableFuture<*>?,
        val completionGate: CompletableFuture<Unit>
    )

    @Volatile private var lazyServerSocket: ServerSocket? = null
    @Volatile internal var onLoopbackServerBoundForTest: ((Thread) -> Unit)? = null
    val port: Int
        get() = ensureLoopbackServerStarted()
    internal val isLoopbackServerRunning: Boolean
        get() = lazyServerSocket?.let { !it.isClosed } == true
    private val scopeExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, err ->
        if (err !is CancellationException) {
            runCatching { android.util.Log.w("CloudTuneCore", "LocalStreamServer uncaught: ${err.javaClass.simpleName}") }
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeExceptionHandler)
    private val stateLock = Any()
    private val sources = LinkedHashMap<String, Pair<StreamSourceRegistration, CacheManager>>()
    private val cacheSessionsByKey = HashMap<String, MediaCacheSession>()
    private val inFlightSessionCreations = HashMap<String, CompletableFuture<Unit>>()
    private val activeSessions = HashMap<UUID, ActiveClientSession>()
    private val activeInProcessLeases = HashMap<UUID, InProcessStreamLease>()
    private val pendingSessionFinalizers = HashMap<String, CompletableFuture<*>>()
    private var isClosed = false
    val isServerClosed: Boolean get() = synchronized(stateLock) { isClosed }
    private val sessionFinalizerExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "cloudtune-session-finalize").apply { isDaemon = true }
    }

    private fun ensureLoopbackServerStarted(): Int {
        lazyServerSocket?.let { existing ->
            if (!existing.isClosed) return existing.localPort
        }
        val socketToServe: ServerSocket = synchronized(stateLock) {
            lazyServerSocket?.let { existing ->
                if (!existing.isClosed) return@ensureLoopbackServerStarted existing.localPort
            }
            if (isClosed) {
                throw CloudTuneException("本地流服务已关闭，无法启动代理", reasonCode = "SERVER_CLOSED")
            }
            val created = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
            lazyServerSocket = created
            created
        }
        onLoopbackServerBoundForTest?.invoke(Thread.currentThread())
        scope.launch {
            while (isActive && !socketToServe.isClosed) {
                val client = try {
                    socketToServe.accept()
                } catch (_: Throwable) {
                    if (socketToServe.isClosed || !isActive) break
                    continue
                }
                // Launch directly on supervisor `scope` (never as child of accept job) so client errors isolate cleanly
                scope.launch {
                    val clientJob = currentCoroutineContext()[Job]
                    try {
                        handleClient(client, clientJob)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        CloudTuneDiagLog.record(
                            level = CloudTuneDiagLog.Level.WARN,
                            stage = "proxy",
                            op = "slice_read",
                            hostCategoryOverride = "loopback",
                            httpStatus = CloudTuneDiagLog.extractHttpStatus(t),
                            reasonCode = CloudTuneDiagLog.classifyThrowableReason(t),
                            exc = CloudTuneDiagLog.describeExceptionChain(t)
                        )
                    } finally {
                        runCatching { client.close() }
                    }
                }
            }
        }
        return socketToServe.localPort
    }

    private fun sessionKey(accountHash: String, trackId: String): String = "$accountHash:$trackId"

    private fun awaitPendingSessionFinalizer(key: String) {
        val pending = synchronized(stateLock) { pendingSessionFinalizers[key] }
        if (pending != null) {
            runCatching { pending.join() }
        }
    }

    private fun enqueueSessionRevokeLocked(key: String, session: MediaCacheSession): EnqueuedSessionRevoke {
        val prev = pendingSessionFinalizers[key]
        val gate = CompletableFuture<Unit>()
        pendingSessionFinalizers[key] = gate
        gate.whenComplete { _, _ ->
            synchronized(stateLock) {
                if (pendingSessionFinalizers[key] === gate) {
                    pendingSessionFinalizers.remove(key)
                }
            }
        }
        return EnqueuedSessionRevoke(
            key = key,
            session = session,
            prevFinalizer = prev,
            completionGate = gate
        )
    }

    private fun dispatchEnqueuedSessionRevoke(enqueued: EnqueuedSessionRevoke) {
        val handle = enqueued.session.markRevokedAndAbortInFlight()
        if (handle == null) {
            val prev = enqueued.prevFinalizer
            if (prev == null) {
                enqueued.completionGate.complete(Unit)
            } else {
                prev.whenComplete { _, _ -> enqueued.completionGate.complete(Unit) }
            }
            return
        }
        val runClosedInline = synchronized(stateLock) { isClosed }
        val prev = enqueued.prevFinalizer
        fun runInlineNow() {
            try {
                runCatching { enqueued.session.completeRevokeDiskFinalization(handle) }
            } finally {
                enqueued.completionGate.complete(Unit)
            }
        }
        fun submitOrRunInline() {
            val closedNow = synchronized(stateLock) { isClosed }
            if (!closedNow) {
                val submitted = runCatching {
                    sessionFinalizerExecutor.execute { runInlineNow() }
                    true
                }.getOrDefault(false)
                if (submitted) return
            }
            runInlineNow()
        }
        if (!runClosedInline) {
            if (prev == null) {
                submitOrRunInline()
                return
            }
            val chained = runCatching {
                prev.whenComplete { _, _ -> submitOrRunInline() }
                true
            }.getOrDefault(false)
            if (chained) return
        }
        prev?.let { runCatching { it.join() } }
        runInlineNow()
    }

    fun obtainOrCreateSession(reg: StreamSourceRegistration, cacheManager: CacheManager): MediaCacheSession =
        acquireOrCreateSessionCore(
            reg = reg,
            cacheManager = cacheManager,
            attachInitialOffset = null,
            activeGuard = null,
            preserveExistingUrl = false
        ) ?: throw CloudTuneException("本地流服务已关闭，无法获取媒体会话", reasonCode = "SERVER_CLOSED")

    private fun obtainOrCreateSessionGuarded(
        reg: StreamSourceRegistration,
        cacheManager: CacheManager,
        activeGuard: (() -> Boolean)?
    ): MediaCacheSession? =
        acquireOrCreateSessionCore(
            reg = reg,
            cacheManager = cacheManager,
            attachInitialOffset = null,
            activeGuard = activeGuard,
            preserveExistingUrl = true
        )

    private fun acquireOrCreateSessionCore(
        reg: StreamSourceRegistration,
        cacheManager: CacheManager,
        attachInitialOffset: Long?,
        activeGuard: (() -> Boolean)?,
        preserveExistingUrl: Boolean = false
    ): MediaCacheSession? {
        val key = sessionKey(reg.accountHash, reg.trackId)
        while (true) {
            awaitPendingSessionFinalizer(key)
            var staleToRevoke: EnqueuedSessionRevoke? = null
            var validExisting: MediaCacheSession? = null
            var waitFuture: CompletableFuture<*>? = null
            var myCreateGate: CompletableFuture<Unit>? = null
            val allowedBeforeCreate = synchronized(stateLock) {
                if (isClosed || (activeGuard != null && !activeGuard.invoke())) {
                    false
                } else {
                    val existing = cacheSessionsByKey[key]
                    if (existing != null) {
                        if (!existing.isSessionRevoked && existing.hasValidBackingOnDisk && existing.isCompatibleWithExpectedSize(reg.expectedSize)) {
                            validExisting = existing
                        } else {
                            cacheSessionsByKey.remove(key)
                            staleToRevoke = enqueueSessionRevokeLocked(key, existing)
                        }
                    } else {
                        val pendingCreate = inFlightSessionCreations[key]
                        if (pendingCreate != null) {
                            waitFuture = pendingCreate
                        } else {
                            val pendingFinalize = pendingSessionFinalizers[key]
                            if (pendingFinalize != null) {
                                waitFuture = pendingFinalize
                            } else {
                                val gate = CompletableFuture<Unit>()
                                inFlightSessionCreations[key] = gate
                                myCreateGate = gate
                            }
                        }
                    }
                    true
                }
            }
            staleToRevoke?.let {
                dispatchEnqueuedSessionRevoke(it)
                if (!allowedBeforeCreate) return null
                continue
            }
            if (!allowedBeforeCreate) return null
            validExisting?.let { existing ->
                existing.updateRegistration(reg, preserveRefreshedUrl = preserveExistingUrl)
                if (attachInitialOffset != null) {
                    existing.attachReader(attachInitialOffset)
                }
                val stillValid = synchronized(stateLock) {
                    !isClosed &&
                        (activeGuard == null || activeGuard.invoke()) &&
                        !existing.isSessionRevoked &&
                        cacheSessionsByKey[key] === existing
                }
                if (!stillValid) {
                    if (attachInitialOffset != null) {
                        detachReader(existing)
                    }
                    if (synchronized(stateLock) { isClosed || (activeGuard != null && !activeGuard.invoke()) }) {
                        return null
                    }
                    continue
                }
                return existing
            }
            waitFuture?.let {
                runCatching { it.join() }
                continue
            }
            val gate = myCreateGate ?: continue
            try {
                val created = MediaCacheSession(
                    registration = reg,
                    cacheManager = cacheManager,
                    limiter = limiter,
                    opener = opener,
                    urlRefresher = urlRefresher,
                    onEdgeUrlResolved = onEdgeUrlResolved,
                    onStatusUpdate = onAccountStreamStatusUpdate,
                    onWriteThroughCompleted = onWriteThroughCompleted,
                    onEarlyMetadata = onEarlyMetadata
                )
                var abortedRevoke: EnqueuedSessionRevoke? = null
                var abortedBecauseGuardFailed = false
                synchronized(stateLock) {
                    inFlightSessionCreations.remove(key, gate)
                    val guardFailed = isClosed || (activeGuard != null && !activeGuard.invoke())
                    if (guardFailed) {
                        abortedBecauseGuardFailed = true
                        abortedRevoke = enqueueSessionRevokeLocked(key, created)
                    } else {
                        val prev = cacheSessionsByKey.put(key, created)
                        if (prev != null && prev !== created) {
                            abortedRevoke = enqueueSessionRevokeLocked(key, prev)
                        }
                    }
                }
                val toAbort = abortedRevoke
                if (abortedBecauseGuardFailed) {
                    toAbort?.let { dispatchEnqueuedSessionRevoke(it) }
                    return null
                }
                toAbort?.let { dispatchEnqueuedSessionRevoke(it) }
                if (attachInitialOffset != null) {
                    created.attachReader(attachInitialOffset)
                }
                onPostCreateBeforeValidateForTest?.invoke(created)
                val stillValidAfterCreate = synchronized(stateLock) {
                    !isClosed &&
                        (activeGuard == null || activeGuard.invoke()) &&
                        !created.isSessionRevoked &&
                        cacheSessionsByKey[key] === created
                }
                if (!stillValidAfterCreate) {
                    if (attachInitialOffset != null) {
                        detachReader(created)
                    }
                    if (synchronized(stateLock) { isClosed || (activeGuard != null && !activeGuard.invoke()) }) {
                        return null
                    }
                    continue
                }
                return created
            } finally {
                synchronized(stateLock) {
                    inFlightSessionCreations.remove(key, gate)
                }
                gate.complete(Unit)
            }
        }
    }

    fun promoteSessionIfPresent(accountHash: String, trackId: String) {
        val sess = synchronized(stateLock) { cacheSessionsByKey[sessionKey(accountHash, trackId)] }
        sess?.promoteToActivePlayback()
    }

    internal fun hasActiveOrWarmSession(accountHash: String, trackId: String): Boolean {
        val sess = synchronized(stateLock) { cacheSessionsByKey[sessionKey(accountHash, trackId)] }
        return sess != null && !sess.isSessionRevoked
    }

    fun lastFailedUpstreamUrlForTrack(accountHash: String, trackId: String): String? {
        val sess = synchronized(stateLock) { cacheSessionsByKey[sessionKey(accountHash, trackId)] }
        return sess?.takeIf { !it.isSessionRevoked }?.lastFailedUpstreamUrl
    }

    /**
     * Releases and closes a shared session (e.g. after `DOWNLOAD_FIRST` completes or fails without
     * falling back to streaming) when no proxy source, active lease, active reader, or prefetch references it.
     */
    fun releaseSharedSessionIfUnreferenced(
        accountHash: String,
        trackId: String,
        expectedSession: MediaCacheSession? = null
    ): Boolean {
        val enqueued: EnqueuedSessionRevoke? = synchronized(stateLock) {
            val stillUsedBySource = sources.values.any {
                it.first.accountHash == accountHash && it.first.trackId == trackId
            }
            if (stillUsedBySource) return@synchronized null
            val stillUsedByLease = activeInProcessLeases.values.any {
                it.accountHash == accountHash && it.registration.trackId == trackId
            }
            if (stillUsedByLease) return@synchronized null
            val key = sessionKey(accountHash, trackId)
            val existing = cacheSessionsByKey[key] ?: return@synchronized null
            if (expectedSession != null && existing !== expectedSession) return@synchronized null
            if (existing.hasActiveActivity) {
                releaseAfterPromotion(existing)
                return@synchronized null
            }
            cacheSessionsByKey.remove(key)
            enqueueSessionRevokeLocked(key, existing)
        }
        if (enqueued != null) {
            dispatchEnqueuedSessionRevoke(enqueued)
            return true
        }
        return false
    }

    /** A session still moving a finished download into the cache is released once the move settles. */
    private fun releaseAfterPromotion(session: MediaCacheSession): Boolean {
        val promotion = session.promotionInFlight ?: return false
        scope.launch {
            promotion.join()
            releaseSharedSessionIfUnreferenced(session.accountHash, session.trackId, session)
        }
        return true
    }

    /** The source may be gone and the promotion that kept the session over by now, so the last reader releases it. */
    private fun detachReader(session: MediaCacheSession) {
        session.detachReader()
        releaseSharedSessionIfUnreferenced(session.accountHash, session.trackId, session)
    }

    @Volatile
    internal var onPostCreateBeforeValidateForTest: ((MediaCacheSession) -> Unit)? = null

    internal fun awaitPendingSessionFinalizerForTest(accountHash: String, trackId: String) {
        awaitPendingSessionFinalizer(sessionKey(accountHash, trackId))
    }

    fun acquireInProcessLease(accountHash: String, token: String): InProcessStreamLease? = synchronized(stateLock) {
        if (isClosed) return@synchronized null
        val found = sources[token] ?: return@synchronized null
        if (found.first.accountHash != accountHash) return@synchronized null
        val lease = InProcessStreamLease(
            accountHash = accountHash,
            token = token,
            registration = found.first,
            cacheManager = found.second,
            server = this
        )
        activeInProcessLeases[lease.id] = lease
        lease
    }

    internal fun obtainAndAttachSessionForLease(
        lease: InProcessStreamLease,
        initialOffset: Long
    ): MediaCacheSession? {
        if (lease.isRevoked) return null
        val reg = lease.registration
        return acquireOrCreateSessionCore(
            reg = reg,
            cacheManager = lease.cacheManager,
            attachInitialOffset = initialOffset,
            activeGuard = { !lease.isRevoked && sources[lease.token]?.first === reg },
            preserveExistingUrl = true
        )
    }

    internal fun releaseInProcessLease(id: UUID) {
        val orphaned: List<EnqueuedSessionRevoke> = synchronized(stateLock) {
            activeInProcessLeases.remove(id)
            evictInactiveSourcesLocked()
        }
        for (enqueued in orphaned) {
            dispatchEnqueuedSessionRevoke(enqueued)
        }
    }

    fun registerInProcessSource(reg: StreamSourceRegistration, cacheManager: CacheManager): String {
        registerSourceInternal(reg, cacheManager)
        val encoded = URLEncoder.encode(Cloud189Protocol.sanitizeFileName(reg.fileName), "UTF-8")
            .replace("+", "%20")
        return "cloudtune://stream/${reg.accountHash}/${reg.token}/$encoded"
    }

    fun registerSource(reg: StreamSourceRegistration, cacheManager: CacheManager): String {
        registerSourceInternal(reg, cacheManager)
        val encoded = URLEncoder.encode(Cloud189Protocol.sanitizeFileName(reg.fileName), "UTF-8")
            .replace("+", "%20")
        return "http://127.0.0.1:$port/stream/${reg.token}/$encoded"
    }

    private fun registerSourceInternal(reg: StreamSourceRegistration, cacheManager: CacheManager) {
        var existingToUpdate: MediaCacheSession? = null
        val enqueuedRevokes = ArrayList<EnqueuedSessionRevoke>(2)
        val clientSessionsToRevoke = ArrayList<ActiveClientSession>()
        val leasesToRevoke = ArrayList<InProcessStreamLease>()
        synchronized(stateLock) {
            if (isClosed) {
                throw CloudTuneException("本地流服务已关闭，无法创建音源", reasonCode = "SERVER_CLOSED")
            }
            val prevPair = sources.remove(reg.token)
            if (prevPair != null) {
                val sessIter = activeSessions.entries.iterator()
                while (sessIter.hasNext()) {
                    val entry = sessIter.next()
                    if (entry.value.token == reg.token) {
                        clientSessionsToRevoke.add(entry.value)
                        sessIter.remove()
                    }
                }
                val leaseIter = activeInProcessLeases.entries.iterator()
                while (leaseIter.hasNext()) {
                    val entry = leaseIter.next()
                    if (entry.value.token == reg.token) {
                        leasesToRevoke.add(entry.value)
                        leaseIter.remove()
                    }
                }
            }
            sources[reg.token] = reg to cacheManager
            if (prevPair != null && (prevPair.first.accountHash != reg.accountHash || prevPair.first.trackId != reg.trackId)) {
                collectAndEnqueueOrphanedSessionLocked(prevPair.first.accountHash, prevPair.first.trackId)?.let {
                    enqueuedRevokes.add(it)
                }
            }
            val key = sessionKey(reg.accountHash, reg.trackId)
            cacheSessionsByKey[key]?.let { existing ->
                if (!existing.isSessionRevoked && existing.hasValidBackingOnDisk && existing.isCompatibleWithExpectedSize(reg.expectedSize)) {
                    existingToUpdate = existing
                } else {
                    cacheSessionsByKey.remove(key)
                    enqueuedRevokes.add(enqueueSessionRevokeLocked(key, existing))
                }
            }
            enqueuedRevokes.addAll(evictInactiveSourcesLocked(preservingToken = reg.token))
        }
        for (lease in leasesToRevoke) {
            lease.markRevokedAndNotify()
        }
        for (cs in clientSessionsToRevoke) {
            cs.revoke()
        }
        for (enqueued in enqueuedRevokes) {
            dispatchEnqueuedSessionRevoke(enqueued)
        }
        existingToUpdate?.updateRegistration(reg, preserveRefreshedUrl = false)
    }

    private fun evictInactiveSourcesLocked(preservingToken: String? = null): List<EnqueuedSessionRevoke> {
        val cap = maxRegisteredSources.coerceAtLeast(1)
        if (sources.size <= cap) return emptyList()
        val activeTokens = HashSet<String>(activeSessions.size + activeInProcessLeases.size + 1)
        for (sess in activeSessions.values) {
            activeTokens.add(sess.token)
        }
        for (lease in activeInProcessLeases.values) {
            activeTokens.add(lease.token)
        }
        preservingToken?.let { activeTokens.add(it) }
        val orphanedSessions = ArrayList<EnqueuedSessionRevoke>()
        val iter = sources.entries.iterator()
        while (sources.size > cap && iter.hasNext()) {
            val entry = iter.next()
            if (entry.key in activeTokens) continue
            val candidateReg = entry.value.first
            val key = sessionKey(candidateReg.accountHash, candidateReg.trackId)
            val boundSession = cacheSessionsByKey[key]
            if (boundSession != null && boundSession.hasActiveActivity) continue
            iter.remove()
            collectAndEnqueueOrphanedSessionLocked(candidateReg.accountHash, candidateReg.trackId)?.let {
                orphanedSessions.add(it)
            }
        }
        return orphanedSessions
    }

    private fun collectAndEnqueueOrphanedSessionLocked(accountHash: String, trackId: String): EnqueuedSessionRevoke? {
        val stillUsed = sources.values.any { it.first.accountHash == accountHash && it.first.trackId == trackId }
        if (stillUsed) return null
        val key = sessionKey(accountHash, trackId)
        val existing = cacheSessionsByKey[key] ?: return null
        if (existing.isPrefetchingActive || releaseAfterPromotion(existing)) return null
        cacheSessionsByKey.remove(key)
        return enqueueSessionRevokeLocked(key, existing)
    }

    fun revokeSource(token: String) {
        val sessionsToRevoke: List<ActiveClientSession>
        var orphanedRevoke: EnqueuedSessionRevoke? = null
        val leasesToRevoke = ArrayList<InProcessStreamLease>()
        synchronized(stateLock) {
            val removed = sources.remove(token)
            val collected = ArrayList<ActiveClientSession>()
            val sessIter = activeSessions.entries.iterator()
            while (sessIter.hasNext()) {
                val entry = sessIter.next()
                if (entry.value.token == token) {
                    collected.add(entry.value)
                    sessIter.remove()
                }
            }
            val leaseIter = activeInProcessLeases.entries.iterator()
            while (leaseIter.hasNext()) {
                val entry = leaseIter.next()
                if (entry.value.token == token) {
                    leasesToRevoke.add(entry.value)
                    leaseIter.remove()
                }
            }
            sessionsToRevoke = collected
            if (removed != null) {
                orphanedRevoke = collectAndEnqueueOrphanedSessionLocked(
                    removed.first.accountHash,
                    removed.first.trackId
                )
            }
        }
        for (lease in leasesToRevoke) {
            lease.markRevokedAndNotify()
        }
        for (session in sessionsToRevoke) {
            session.revoke()
        }
        orphanedRevoke?.let { dispatchEnqueuedSessionRevoke(it) }
    }

    fun revokeAllSources(accountHash: String) {
        val sessionsToRevoke: List<ActiveClientSession>
        val leasesToRevoke = ArrayList<InProcessStreamLease>()
        val mediaSessionsToRevoke = ArrayList<EnqueuedSessionRevoke>()
        synchronized(stateLock) {
            val sourceIter = sources.entries.iterator()
            while (sourceIter.hasNext()) {
                if (sourceIter.next().value.first.accountHash == accountHash) {
                    sourceIter.remove()
                }
            }
            val prefix = "$accountHash:"
            val mediaIter = cacheSessionsByKey.entries.iterator()
            while (mediaIter.hasNext()) {
                val entry = mediaIter.next()
                if (entry.key.startsWith(prefix)) {
                    val k = entry.key
                    val ms = entry.value
                    mediaIter.remove()
                    mediaSessionsToRevoke.add(enqueueSessionRevokeLocked(k, ms))
                }
            }
            val collected = ArrayList<ActiveClientSession>()
            val sessIter = activeSessions.entries.iterator()
            while (sessIter.hasNext()) {
                val entry = sessIter.next()
                if (entry.value.accountHash == accountHash) {
                    collected.add(entry.value)
                    sessIter.remove()
                }
            }
            val leaseIter = activeInProcessLeases.entries.iterator()
            while (leaseIter.hasNext()) {
                val entry = leaseIter.next()
                if (entry.value.accountHash == accountHash) {
                    leasesToRevoke.add(entry.value)
                    leaseIter.remove()
                }
            }
            sessionsToRevoke = collected
        }
        for (lease in leasesToRevoke) {
            lease.markRevokedAndNotify()
        }
        for (session in sessionsToRevoke) {
            session.revoke()
        }
        for (enqueued in mediaSessionsToRevoke) {
            dispatchEnqueuedSessionRevoke(enqueued)
        }
    }

    override fun close() {
        val sessionsToRevoke: List<ActiveClientSession>
        val leasesToRevoke: List<InProcessStreamLease>
        val mediaSessionsToRevoke: List<MediaCacheSession>
        val pendingFutures: List<CompletableFuture<*>>
        synchronized(stateLock) {
            isClosed = true
            sources.clear()
            sessionsToRevoke = activeSessions.values.toList()
            activeSessions.clear()
            leasesToRevoke = activeInProcessLeases.values.toList()
            activeInProcessLeases.clear()
            mediaSessionsToRevoke = cacheSessionsByKey.values.toList()
            cacheSessionsByKey.clear()
            pendingFutures = pendingSessionFinalizers.values.toList()
            pendingSessionFinalizers.clear()
        }
        for (lease in leasesToRevoke) {
            lease.markRevokedAndNotify()
        }
        for (session in sessionsToRevoke) {
            session.revoke()
        }
        for (fut in pendingFutures) {
            runCatching { fut.join() }
        }
        for (ms in mediaSessionsToRevoke) {
            ms.revokeAndCancelAll()
        }
        sessionFinalizerExecutor.shutdown()
        val sockToClose = synchronized(stateLock) {
            val s = lazyServerSocket
            lazyServerSocket = null
            s
        }
        runCatching { sockToClose?.close() }
        scope.cancel()
    }

    private fun acquireSession(
        token: String,
        socket: Socket,
        job: Job?
    ): Triple<StreamSourceRegistration, CacheManager, ActiveClientSession>? = synchronized(stateLock) {
        if (isClosed) return null
        val pair = sources[token] ?: return null
        val session = ActiveClientSession(
            accountHash = pair.first.accountHash,
            token = token,
            socket = socket,
            job = job
        )
        activeSessions[session.id] = session
        Triple(pair.first, pair.second, session)
    }

    private fun releaseSession(id: UUID) {
        val orphaned: List<EnqueuedSessionRevoke> = synchronized(stateLock) {
            activeSessions.remove(id)
            evictInactiveSourcesLocked()
        }
        for (enqueued in orphaned) {
            dispatchEnqueuedSessionRevoke(enqueued)
        }
    }

    internal fun registeredSourceCount(): Int = synchronized(stateLock) {
        sources.size
    }

    private fun openCachedFile(source: StreamSourceRegistration, cacheManager: CacheManager): RandomAccessFile? =
        cacheManager.existingCachedFile(source.trackId, expectedSizeBytes = source.expectedSize.takeIf { it > 0L })
            ?.takeIf { it.length() > 0L }
            ?.let { file -> runCatching { RandomAccessFile(file, "r") }.getOrNull() }

    /** Answers without a body and leaves a trace in the diagnostics log. */
    private fun refuse(
        out: OutputStream,
        status: String,
        reasonCode: String,
        fileName: String? = null,
        total: Long? = null,
        cause: Throwable? = null
    ) {
        CloudTuneDiagLog.record(
            level = CloudTuneDiagLog.Level.WARN,
            stage = "proxy",
            op = "ds_open",
            hostCategoryOverride = "loopback",
            httpStatus = cause?.let(CloudTuneDiagLog::extractHttpStatus) ?: status.substringBefore(' ').toInt(),
            reasonCode = reasonCode,
            exc = cause?.let(CloudTuneDiagLog::describeExceptionChain),
            fileExt = fileName?.let(CloudTuneDiagLog::safeFileExt)
        )
        val contentRange = if (total != null) "Content-Range: bytes */$total\r\n" else ""
        runCatching {
            out.write("HTTP/1.1 $status\r\n${contentRange}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        }
    }

    /**
     * Answers [req] from [read], which returns the bytes at an offset. An asset of unknown length ([total] null) is
     * always sent whole as a `200`, since no range can be resolved against it.
     */
    private suspend fun respond(
        out: OutputStream,
        session: ActiveClientSession,
        fileName: String,
        req: ParsedHttpRequest,
        total: Long?,
        read: suspend (offset: Long, buf: ByteArray, maxLength: Int) -> Int
    ) {
        val span = when {
            total == null -> null
            req.rangeHeader == null -> 0L to total - 1L
            else -> req.range?.resolve(total) ?: return refuse(out, "416 Range Not Satisfiable", "OUT_OF_RANGE", fileName, total)
        }
        val head = buildString {
            val isPartial = span != null && req.rangeHeader != null
            append(if (isPartial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${Cloud189Protocol.guessMimeType(fileName)}\r\nConnection: close\r\n")
            if (span != null) {
                append("Accept-Ranges: bytes\r\nContent-Length: ${span.second - span.first + 1L}\r\n")
                if (isPartial) append("Content-Range: bytes ${span.first}-${span.second}/$total\r\n")
            }
            append("\r\n")
        }
        if (session.revoked.get()) return
        out.write(head.toByteArray())
        if (req.isHead) return

        val endExclusive = span?.let { it.second + 1L } ?: Long.MAX_VALUE
        var cursor = span?.first ?: 0L
        val buf = ByteArray(COPY_BUFFER_BYTES)
        while (cursor < endExclusive && !session.revoked.get()) {
            val n = read(cursor, buf, minOf(buf.size.toLong(), endExclusive - cursor).toInt())
            if (n <= 0 || session.revoked.get()) break
            out.write(buf, 0, n)
            cursor += n
        }
    }

    private suspend fun handleClient(socket: Socket, clientJob: Job?) {
        socket.use { client ->
            runCatching {
                client.tcpNoDelay = true
                client.soTimeout = HEADER_READ_TIMEOUT_MS
            }
            val req = runCatching { readHttpRequest(client.getInputStream()) }.getOrNull() ?: return
            runCatching {
                client.soTimeout = 0
            }

            val segments = req.path.trim('/').split('/')
            val out = client.getOutputStream()
            if (segments.size < 2 || segments[0] != "stream") return refuse(out, "404 Not Found", "HTTP_404")
            val (source, cacheManager, session) = acquireSession(segments[1], client, clientJob)
                ?: return refuse(out, "404 Not Found", "LEASE_INVALID")
            try {
                if (session.revoked.get()) return
                val fileName = source.fileName
                openCachedFile(source, cacheManager)?.use { file ->
                    return respond(out, session, fileName, req, file.length()) { offset, buf, maxLength ->
                        file.seek(offset)
                        file.read(buf, 0, maxLength)
                    }
                }
                if (req.rangeHeader != null && req.range == null) {
                    return refuse(out, "416 Range Not Satisfiable", "OUT_OF_RANGE", fileName, source.expectedSize.takeIf { it > 0L })
                }

                // While the source stalls there is nothing to write, so only a read tells that the player hung up.
                scope.launch {
                    runCatching { while (client.getInputStream().read() >= 0) Unit }
                    clientJob?.cancel()
                }
                val mediaSession = obtainOrCreateSessionGuarded(source, cacheManager) {
                    !isClosed && !session.revoked.get() && sources[session.token]?.first === source
                } ?: return
                if (!req.isHead) mediaSession.attachReader(req.range?.start ?: 0L)
                try {
                    try {
                        if (!mediaSession.hasCachedSpan(0L, mediaSession.knownTotalSize ?: Long.MAX_VALUE)) {
                            mediaSession.ensureMetadataProbed()
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        return refuse(out, "502 Bad Gateway", CloudTuneDiagLog.classifyThrowableReason(t), fileName, cause = t)
                    }
                    val total = mediaSession.knownTotalSize
                    var servedEpoch: Long? = null
                    respond(out, session, fileName, req, total) { offset, buf, maxLength ->
                        // A new version of the file must neither continue a response that began with the old one nor be
                        // cut to the old length, which may only turn out to be outdated once the first bytes arrive.
                        mediaSession.readThroughSession(offset, buf, 0, maxLength, expectedDeliveredEpoch = servedEpoch) {
                            if (servedEpoch == null && total != null && mediaSession.knownTotalSize != total) {
                                throw IOException("媒体资源长度已变更，需重新打开流")
                            }
                            servedEpoch = it
                        }
                    }
                } finally {
                    if (!req.isHead) detachReader(mediaSession)
                }
            } catch (_: IOException) {
                // The player hung up, or the source gave up after its own retries: closing the connection tells the player.
            } finally {
                releaseSession(session.id)
            }
        }
    }

    private class ParsedHttpRequest(method: String, val path: String, headers: Map<String, String>) {
        val isHead = method.equals("HEAD", ignoreCase = true)
        val rangeHeader = headers["range"]?.trim()?.takeIf { it.isNotEmpty() }
        val range = rangeHeader?.let(RangeHeaderValidator::parseRequestRange)
    }

    private fun readHttpRequest(input: InputStream): ParsedHttpRequest? {
        var buf = ByteArray(1024)
        var size = 0
        var terminatorIdx = -1
        while (size < MAX_HTTP_HEADER_BYTES) {
            if (size == buf.size) {
                val nextCap = minOf(MAX_HTTP_HEADER_BYTES, buf.size * 2)
                buf = buf.copyOf(nextCap)
            }
            val prevSize = size
            val n = input.read(buf, size, buf.size - size)
            if (n < 0) break
            if (n == 0) continue
            size += n
            val found = indexOfHeaderTerminator(buf, size, prevSize - 3)
            if (found >= 0) {
                terminatorIdx = found
                break
            }
        }
        if (size == 0 || terminatorIdx < 0) return null
        val rawText = String(buf, 0, terminatorIdx, Charsets.UTF_8)
        val lines = rawText.split("\r\n")
        val firstParts = lines.firstOrNull()?.split(' ') ?: return null
        if (firstParts.size < 2) return null
        val headers = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.US)] = line.substring(colon + 1).trim()
            }
        }
        val cleanPath = firstParts[1].substringBefore('?')
        return ParsedHttpRequest(firstParts[0], cleanPath, headers)
    }

    private fun indexOfHeaderTerminator(buf: ByteArray, length: Int, startSearchAt: Int): Int {
        val from = startSearchAt.coerceAtLeast(0)
        val limit = length - 4
        for (i in from..limit) {
            if (buf[i] == '\r'.code.toByte() &&
                buf[i + 1] == '\n'.code.toByte() &&
                buf[i + 2] == '\r'.code.toByte() &&
                buf[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    companion object {
        const val MAX_REGISTERED_SOURCES = 128
        private const val HEADER_READ_TIMEOUT_MS = 15_000
        private const val MAX_HTTP_HEADER_BYTES = 16_384
        private const val COPY_BUFFER_BYTES = 65_536
    }
}
