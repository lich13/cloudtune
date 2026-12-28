package com.gosu.cloudtune.core

import com.gosu.cloudtune.media.ExtractedAudioMetadata
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
    fun close() {}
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
    val handedOff = AtomicBoolean(false)
    return runWithImmediateCancelAbort(
        onCancelAbort = {
            if (!handedOff.get()) {
                openedRef.getAndSet(null)?.abortImmediately()
            }
        }
    ) { abortedFlag ->
        val opened = open(url, rangeHeader)
        openedRef.set(opened)
        if (abortedFlag.get() || !currentCoroutineContext().isActive) {
            openedRef.getAndSet(null)?.abortImmediately()
            currentCoroutineContext().ensureActive()
        }
        handedOff.set(true)
        opened
    }
}

class OkHttpUpstreamStreamOpener(
    private val client: OkHttpClient = CloudTuneHttp.mediaClient,
    private val evictPoolOnClose: Boolean = false
) : UpstreamStreamOpener {
    override fun close() {
        if (evictPoolOnClose) {
            runCatching { client.connectionPool.evictAll() }
        }
    }

    override suspend fun open(url: String, rangeHeader: String?): OpenedUpstreamStream {
        val activeCall = AtomicReference<Call?>(null)
        val createdStream = AtomicReference<OpenedUpstreamStream?>(null)
        val returnedToCaller = AtomicBoolean(false)
        return runWithImmediateCancelAbort(
            onCancelAbort = {
                activeCall.getAndSet(null)?.let { call ->
                    CloudTuneHttp.unregisterActiveCall(call)
                    runCatching { call.cancel() }
                }
                if (!returnedToCaller.get()) {
                    createdStream.getAndSet(null)?.abortImmediately()
                }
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
                        val rawBody = response.body
                        val rawStream: InputStream? = rawBody?.byteStream()
                        val reachedEof = AtomicBoolean(rawStream == null || contentLength == 0L)
                        val rawBytesCounter = AtomicLong(0L)
                        val closedOnce = AtomicBoolean(rawStream == null)
                        val abortedByCaller = AtomicBoolean(false)

                        val stream: InputStream = if (rawStream != null) {
                            BufferedInputStream(
                                object : FilterInputStream(rawStream) {
                                    override fun read(): Int {
                                        return try {
                                            val b = super.read()
                                            if (b < 0) {
                                                reachedEof.set(true)
                                            } else {
                                                val cur = rawBytesCounter.incrementAndGet()
                                                if (contentLength != null && contentLength >= 0L && cur >= contentLength) {
                                                    reachedEof.set(true)
                                                }
                                            }
                                            b
                                            } catch (t: Throwable) {
                                            runCatching { createdCall.cancel() }
                                            throw t
                                        }
                                    }

                                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                                        return try {
                                            val n = super.read(b, off, len)
                                            if (n < 0) {
                                                reachedEof.set(true)
                                            } else if (n > 0) {
                                                val cur = rawBytesCounter.addAndGet(n.toLong())
                                                if (contentLength != null && contentLength >= 0L && cur >= contentLength) {
                                                    reachedEof.set(true)
                                                }
                                            }
                                            n
                                        } catch (t: Throwable) {
                                            runCatching { createdCall.cancel() }
                                            throw t
                                        }
                                    }

                                    override fun close() {
                                        if (!closedOnce.compareAndSet(false, true)) return
                                        try {
                                            if (!abortedByCaller.get() && !reachedEof.get()) {
                                                val remaining = if (contentLength != null && contentLength >= 0L) {
                                                    contentLength - rawBytesCounter.get()
                                                } else {
                                                    Long.MAX_VALUE
                                                }
                                                if (remaining in 1L..SMALL_DRAIN_MAX_BYTES) {
                                                    val drained = runCatching {
                                                        val scratch = ByteArray(4096)
                                                        var left = remaining
                                                        while (left > 0L) {
                                                            val n = `in`.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
                                                            if (n <= 0) break
                                                            rawBytesCounter.addAndGet(n.toLong())
                                                            left -= n.toLong()
                                                        }
                                                        left <= 0L
                                                    }.getOrDefault(false)
                                                    if (drained) {
                                                        reachedEof.set(true)
                                                    } else {
                                                        runCatching { createdCall.cancel() }
                                                    }
                                                } else {
                                                    runCatching { createdCall.cancel() }
                                                }
                                            }
                                        } finally {
                                            runCatching { super.close() }
                                            runCatching { response.close() }
                                            CloudTuneHttp.unregisterActiveCall(createdCall)
                                        }
                                    }
                                },
                                UPSTREAM_READ_BUFFER_BYTES
                            )
                        } else {
                            runCatching { response.close() }
                            CloudTuneHttp.unregisterActiveCall(createdCall)
                            ByteArrayInputStream(ByteArray(0))
                        }

                        val opened = OpenedUpstreamStream(
                            statusCode = status,
                            headers = headers,
                            bodyStream = stream,
                            onClose = {
                                if (closedOnce.compareAndSet(false, true)) {
                                    abortedByCaller.set(true)
                                    if (!reachedEof.get()) {
                                        runCatching { createdCall.cancel() }
                                    }
                                    runCatching { response.close() }
                                    CloudTuneHttp.unregisterActiveCall(createdCall)
                                } else {
                                    if (!reachedEof.get()) {
                                        runCatching { createdCall.cancel() }
                                    }
                                    runCatching { response.close() }
                                    CloudTuneHttp.unregisterActiveCall(createdCall)
                                }
                            },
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
                        returnedToCaller.set(true)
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
        private const val UPSTREAM_READ_BUFFER_BYTES = 131_072
        private const val SMALL_DRAIN_MAX_BYTES = 32_768L
    }
}

/**
 * Localhost (`127.0.0.1:0`) HTTP/1.1 Range streaming proxy (started lazily on external
 * `registerSource()` only) with direct local-cache serving, in-process `cloudtune://` session
 * leases, RFC 9110 suffix/non-zero Range validation, and `206` resume verification.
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
                session.detachReader()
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
                sess?.detachReader()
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
        @Volatile var activeUpstream: OpenedUpstreamStream? = null

        fun revoke() {
            revoked.set(true)
            val upstream = activeUpstream
            dispatchNetworkAbort {
                runCatching { socket.close() }
                upstream?.abortImmediately()
            }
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
    private val activeDirectStreamCounts = HashMap<String, Int>()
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
                        existing.detachReader()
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
                        created.detachReader()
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

    fun hasActiveOrWarmSession(accountHash: String, trackId: String): Boolean {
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

    fun resolveInProcessSource(
        accountHash: String,
        token: String
    ): Triple<StreamSourceRegistration, CacheManager, MediaCacheSession>? {
        val pair = synchronized(stateLock) {
            if (isClosed) return@synchronized null
            val found = sources[token] ?: return@synchronized null
            if (found.first.accountHash != accountHash) return@synchronized null
            found
        } ?: return null
        val mediaSession = acquireOrCreateSessionCore(
            reg = pair.first,
            cacheManager = pair.second,
            attachInitialOffset = null,
            activeGuard = null,
            preserveExistingUrl = true
        ) ?: return null
        return Triple(pair.first, pair.second, mediaSession)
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
        runCatching { opener.close() }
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

    private fun isSourceStillRegistered(source: StreamSourceRegistration): Boolean = synchronized(stateLock) {
        sources[source.token]?.first === source
    }

    internal fun registeredSourceCount(): Int = synchronized(stateLock) {
        sources.size
    }

    private fun publishStatus(id: String, accountHash: String, status: TransferStatus?) {
        onAccountStreamStatusUpdate?.invoke(id, accountHash, status)
    }

    private fun serveFromLocalCacheIfPresent(
        source: StreamSourceRegistration,
        cacheManager: CacheManager,
        session: ActiveClientSession,
        isHead: Boolean,
        hasRangeHeader: Boolean,
        requestedRange: ParsedByteRange?,
        out: OutputStream
    ): Boolean {
        val cachedFile = cacheManager.existingCachedFile(
            source.trackId,
            expectedSizeBytes = source.expectedSize.takeIf { it > 0L }
        ) ?: return false
        val raf = runCatching { RandomAccessFile(cachedFile, "r") }.getOrNull() ?: return false
        raf.use { fileHandle ->
            val totalLen = runCatching { fileHandle.length() }.getOrDefault(0L)
            if (totalLen <= 0L) return false

            val mime = Cloud189Protocol.guessMimeType(source.fileName)
            val sliceStart: Long
            val sliceEnd: Long
            val isPartial: Boolean

            if (!hasRangeHeader) {
                sliceStart = 0L
                sliceEnd = totalLen - 1L
                isPartial = false
            } else {
                val resolved = requestedRange?.resolve(totalLen)
                if (resolved == null) {
                    val hdr416 = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$totalLen\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    runCatching {
                        out.write(hdr416.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                    return true
                }
                sliceStart = resolved.first
                sliceEnd = resolved.second
                isPartial = true
            }

            val sliceLen = sliceEnd - sliceStart + 1L
            val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
            val headerBuf = StringBuilder("$statusLine\r\nContent-Type: $mime\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
            if (isPartial) {
                headerBuf.append("Content-Range: bytes $sliceStart-$sliceEnd/$totalLen\r\n")
            }
            headerBuf.append("Content-Length: $sliceLen\r\n\r\n")
            if (session.revoked.get()) return true
            val wroteHeaders = runCatching {
                out.write(headerBuf.toString().toByteArray(Charsets.UTF_8))
                out.flush()
            }.isSuccess
            if (!wroteHeaders || isHead || session.revoked.get()) return true

            if (sliceStart > 0L) {
                fileHandle.seek(sliceStart)
            }
            val buf = ByteArray(LOCAL_CACHE_BUFFER_BYTES)
            var remaining = sliceLen
            while (remaining > 0L && !session.revoked.get()) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = fileHandle.read(buf, 0, toRead)
                if (n <= 0) break
                try {
                    out.write(buf, 0, n)
                } catch (_: Exception) {
                    break
                }
                remaining -= n.toLong()
            }
            runCatching { out.flush() }
            return true
        }
    }

    private fun beginDirectStreamStatus(accountHash: String, trackId: String) = synchronized(stateLock) {
        val key = sessionKey(accountHash, trackId)
        activeDirectStreamCounts[key] = (activeDirectStreamCounts[key] ?: 0) + 1
    }

    private fun endDirectStreamStatus(accountHash: String, trackId: String) {
        val shouldClear = synchronized(stateLock) {
            val key = sessionKey(accountHash, trackId)
            val rem = (activeDirectStreamCounts[key] ?: 1) - 1
            if (rem <= 0) {
                activeDirectStreamCounts.remove(key)
                true
            } else {
                activeDirectStreamCounts[key] = rem
                false
            }
        }
        if (shouldClear) {
            publishStatus("stream:$trackId", accountHash, null)
        }
    }

    private fun serveFromSessionCacheIfSatisfied(
        source: StreamSourceRegistration,
        mediaSession: MediaCacheSession,
        session: ActiveClientSession,
        isHead: Boolean,
        hasRangeHeader: Boolean,
        requestedRange: ParsedByteRange?,
        out: OutputStream
    ): Boolean {
        val totalLen = mediaSession.knownTotalSize ?: return false
        if (totalLen <= 0L) return false
        if (mediaSession.knownSupportsRange == null && !mediaSession.hasCachedSpan(0L, totalLen)) return false
        val mime = Cloud189Protocol.guessMimeType(source.fileName)

        if (isHead && !hasRangeHeader) {
            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nAccept-Ranges: bytes\r\nConnection: close\r\nContent-Length: $totalLen\r\n\r\n"
            runCatching {
                out.write(hdr.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            return true
        }

        val sliceStart: Long
        val sliceEnd: Long
        val isPartial: Boolean
        if (!hasRangeHeader) {
            sliceStart = 0L
            sliceEnd = totalLen - 1L
            isPartial = false
        } else {
            val resolved = requestedRange?.resolve(totalLen)
            if (resolved == null) {
                val hdr416 = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$totalLen\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                runCatching {
                    out.write(hdr416.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                return true
            }
            sliceStart = resolved.first
            sliceEnd = resolved.second
            isPartial = true
        }

        if (!isHead && (mediaSession.usesOversizedBlockPool || !mediaSession.hasCachedSpan(sliceStart, sliceEnd + 1L))) {
            return false
        }

        val sliceLen = sliceEnd - sliceStart + 1L
        val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
        val headerBuf = StringBuilder("$statusLine\r\nContent-Type: $mime\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
        if (isPartial) {
            headerBuf.append("Content-Range: bytes $sliceStart-$sliceEnd/$totalLen\r\n")
        }
        headerBuf.append("Content-Length: $sliceLen\r\n\r\n")
        if (session.revoked.get()) return true
        val wrote = runCatching {
            out.write(headerBuf.toString().toByteArray(Charsets.UTF_8))
            out.flush()
        }.isSuccess
        if (!wrote || isHead || session.revoked.get()) return true

        val buf = ByteArray(LOCAL_CACHE_BUFFER_BYTES)
        var cursor = sliceStart
        while (cursor <= sliceEnd && !session.revoked.get()) {
            val maxTake = minOf(buf.size.toLong(), sliceEnd - cursor + 1L).toInt()
            val n = runCatching { mediaSession.readCachedImmediate(cursor, buf, 0, maxTake) }.getOrDefault(0)
            if (n <= 0) break
            try {
                out.write(buf, 0, n)
            } catch (_: Exception) {
                break
            }
            cursor += n.toLong()
        }
        runCatching { out.flush() }
        return true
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
            if (segments.size < 2 || segments[0] != "stream") {
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.WARN,
                    stage = "proxy",
                    op = "ds_open",
                    hostCategoryOverride = "loopback",
                    httpStatus = 404,
                    reasonCode = "HTTP_404"
                )
                runCatching {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
                return
            }
            val acquired = acquireSession(segments[1], client, clientJob) ?: run {
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.WARN,
                    stage = "proxy",
                    op = "ds_open",
                    hostCategoryOverride = "loopback",
                    httpStatus = 404,
                    reasonCode = "LEASE_INVALID"
                )
                runCatching {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
                return
            }
            val (source, cacheManager, session) = acquired
            try {
                if (session.revoked.get()) return
                val isHead = req.method.equals("HEAD", ignoreCase = true)
                val clientRangeRaw = req.headers["range"]?.trim()?.takeIf { it.isNotEmpty() }
                val hasRangeHeader = clientRangeRaw != null
                val requestedRange = if (hasRangeHeader) RangeHeaderValidator.parseRequestRange(clientRangeRaw) else null

                if (serveFromLocalCacheIfPresent(source, cacheManager, session, isHead, hasRangeHeader, requestedRange, out)) {
                    return
                }

                if (hasRangeHeader && requestedRange == null) {
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.WARN,
                        stage = "proxy",
                        op = "ds_open",
                        hostCategoryOverride = "loopback",
                        httpStatus = 416,
                        reasonCode = "OUT_OF_RANGE",
                        fileExt = CloudTuneDiagLog.safeFileExt(source.fileName)
                    )
                    val crLine = if (source.expectedSize > 0L) "Content-Range: bytes */${source.expectedSize}\r\n" else ""
                    runCatching {
                        out.write("HTTP/1.1 416 Range Not Satisfiable\r\n${crLine}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                    return
                }

                val mediaSession = obtainOrCreateSessionGuarded(source, cacheManager) {
                    !isClosed && !session.revoked.get() && sources[session.token]?.first === source
                } ?: return
                if (serveFromSessionCacheIfSatisfied(source, mediaSession, session, isHead, hasRangeHeader, requestedRange, out)) {
                    return
                }
                if (session.revoked.get() || !isSourceStillRegistered(source)) return

                val estimatedTotal = mediaSession.knownTotalSize ?: source.expectedSize
                val isTinyProbe = (hasRangeHeader && requestedRange?.isSuffix != true && (requestedRange?.start ?: 0L) == 0L && (requestedRange?.end ?: Long.MAX_VALUE) <= 1L)

                if (!isHead &&
                    requestedRange?.isSuffix != true &&
                    !isTinyProbe &&
                    (estimatedTotal >= MediaCacheSession.MULTI_CONNECTION_THRESHOLD_BYTES || mediaSession.usesOversizedBlockPool)
                ) {
                    val reqStart = requestedRange?.start ?: 0L
                    mediaSession.attachReader(reqStart)
                    var headersSent = false
                    try {
                        if (mediaSession.knownTotalSize == null || mediaSession.knownSupportsRange == null) {
                            mediaSession.ensureMetadataProbed(TransferPriority.URGENT_PLAYBACK)
                        }
                        if (session.revoked.get()) return
                        val mime = Cloud189Protocol.guessMimeType(source.fileName)
                        val totalLen = mediaSession.knownTotalSize
                        if (totalLen != null && totalLen > 0L) {
                            val sliceStart: Long
                            val sliceEnd: Long
                            val isPartial: Boolean
                            if (requestedRange != null) {
                                val resolved = requestedRange.resolve(totalLen)
                                if (resolved == null) {
                                    val hdr416 = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$totalLen\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    runCatching { out.write(hdr416.toByteArray()) }
                                    return
                                }
                                sliceStart = resolved.first
                                sliceEnd = resolved.second
                                isPartial = true
                            } else {
                                sliceStart = 0L
                                sliceEnd = totalLen - 1L
                                isPartial = false
                            }
                            val sliceLen = sliceEnd - sliceStart + 1L
                            val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                            val hdr = StringBuilder("$statusLine\r\nContent-Type: $mime\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
                            if (isPartial) {
                                hdr.append("Content-Range: bytes $sliceStart-$sliceEnd/$totalLen\r\n")
                            }
                            hdr.append("Content-Length: $sliceLen\r\n\r\n")
                            if (session.revoked.get()) return
                            val wroteHeaders = runCatching {
                                out.write(hdr.toString().toByteArray())
                                out.flush()
                            }.isSuccess
                            if (!wroteHeaders || session.revoked.get()) return
                            headersSent = true

                            val buf = ByteArray(LOCAL_CACHE_BUFFER_BYTES)
                            var cursor = sliceStart
                            while (cursor <= sliceEnd && !session.revoked.get()) {
                                val maxTake = minOf(buf.size.toLong(), sliceEnd - cursor + 1L).toInt()
                                val n = mediaSession.readThroughSession(cursor, buf, 0, maxTake, sliceEnd + 1L)
                                if (n <= 0) break
                                val nextCursor = cursor + n.toLong()
                                if (sliceStart == 0L && nextCursor > sliceEnd) {
                                    mediaSession.flushPendingEarlyMetadata(forceFinal = true)
                                }
                                out.write(buf, 0, n)
                                cursor = nextCursor
                            }
                            if (sliceStart == 0L && !session.revoked.get()) {
                                mediaSession.flushPendingEarlyMetadata(forceFinal = cursor > sliceEnd)
                            }
                            out.flush()
                            return
                        } else {
                            // Unknown total length (200-only without Content-Length): RFC 9110 requires
                            // a 200 OK response to transmit the complete representation from byte 0.
                            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nConnection: close\r\n\r\n"
                            if (session.revoked.get()) return
                            val wroteHeaders = runCatching {
                                out.write(hdr.toByteArray())
                                out.flush()
                            }.isSuccess
                            if (!wroteHeaders || session.revoked.get()) return
                            headersSent = true
                            val buf = ByteArray(LOCAL_CACHE_BUFFER_BYTES)
                            var cursor = 0L
                            while (!session.revoked.get()) {
                                val n = mediaSession.readThroughSession(cursor, buf, 0, buf.size, null)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                cursor += n.toLong()
                            }
                            out.flush()
                            return
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        if (!headersSent && !session.revoked.get()) {
                            CloudTuneDiagLog.record(
                                level = CloudTuneDiagLog.Level.WARN,
                                stage = "proxy",
                                op = "slice_read",
                                hostCategoryOverride = "loopback",
                                httpStatus = CloudTuneDiagLog.extractHttpStatus(t) ?: 502,
                                reasonCode = CloudTuneDiagLog.classifyThrowableReason(t),
                                exc = CloudTuneDiagLog.describeExceptionChain(t),
                                fileExt = CloudTuneDiagLog.safeFileExt(source.fileName)
                            )
                            runCatching {
                                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                        }
                        return
                    } finally {
                        mediaSession.detachReader()
                    }
                }

                val upstreamRange = when {
                    requestedRange != null -> requestedRange.headerValue
                    isHead -> "bytes=0-0"
                    else -> null
                }

                val ownerKey = "session:${source.accountHash}:${source.trackId}"
                var heldPermit: TransferPriority? = null
                try {
                    if (session.revoked.get()) return
                    var initialOpenRetries = 0
                    var opened: OpenedUpstreamStream? = null
                    while (opened == null) {
                        if (session.revoked.get()) return
                        try {
                            // If suffix Range fails before S is resolved, retry bytes=-N (never bytes=0-)
                            val candidate = openWithRefreshIfNeeded(source, upstreamRange, heldPermit) { nextPermit ->
                                heldPermit = nextPermit
                            }
                            if (candidate.statusCode >= 500 && initialOpenRetries < MAX_STREAM_RETRIES && !session.revoked.get()) {
                                candidate.abortImmediately()
                                initialOpenRetries += 1
                                val waitMs = RecoveryRetryPolicy.backoffDelayMillis(
                                    attempt = initialOpenRetries,
                                    baseMs = 100L,
                                    maxMs = 1_500L,
                                    remainingDeadlineMs = 4_000L
                                ) ?: 100L
                                delay(waitMs)
                                continue
                            }
                            opened = candidate
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            val retryable = !RecoveryRetryPolicy.isTerminalNonRetryableError(t)
                            if (requestedRange?.isSuffix == true && !isHead && retryable && initialOpenRetries < MAX_STREAM_RETRIES && !session.revoked.get()) {
                                initialOpenRetries += 1
                                delay(50L * initialOpenRetries)
                                continue
                            }
                            if (!session.revoked.get()) {
                                CloudTuneDiagLog.record(
                                    level = CloudTuneDiagLog.Level.WARN,
                                    stage = "proxy",
                                    op = "ds_open",
                                    hostCategoryOverride = "loopback",
                                    httpStatus = CloudTuneDiagLog.extractHttpStatus(t) ?: 502,
                                    reasonCode = CloudTuneDiagLog.classifyThrowableReason(t),
                                    exc = CloudTuneDiagLog.describeExceptionChain(t),
                                    fileExt = CloudTuneDiagLog.safeFileExt(source.fileName)
                                )
                                runCatching {
                                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                }
                            }
                            return
                        }
                    }

                    var currentUpstream: OpenedUpstreamStream = opened
                    session.activeUpstream = currentUpstream
                    try {
                        if (session.revoked.get()) return
                        if (currentUpstream.statusCode == 416) {
                            val crHdr = currentUpstream.headers["content-range"]?.let { "Content-Range: $it\r\n" }.orEmpty()
                            runCatching {
                                out.write("HTTP/1.1 416 Range Not Satisfiable\r\n${crHdr}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            return
                        }
                        if (currentUpstream.statusCode != 200 && currentUpstream.statusCode != 206) {
                            CloudTuneDiagLog.record(
                                level = CloudTuneDiagLog.Level.WARN,
                                stage = "proxy",
                                op = "ds_open",
                                hostCategoryOverride = "loopback",
                                httpStatus = currentUpstream.statusCode,
                                reasonCode = "UPSTREAM_HTTP_${currentUpstream.statusCode}",
                                fileExt = CloudTuneDiagLog.safeFileExt(source.fileName)
                            )
                            runCatching {
                                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            return
                        }

                        val mime = Cloud189Protocol.guessMimeType(source.fileName)
                        val clHeader = currentUpstream.headers["content-length"]?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
                        val upstreamFullLength = RangeHeaderValidator.extractFullAssetLength(
                            statusCode = currentUpstream.statusCode,
                            requestHadRange = upstreamRange != null,
                            contentRangeHeader = currentUpstream.headers["content-range"],
                            contentLengthHeader = currentUpstream.headers["content-length"]
                        ) ?: if (currentUpstream.statusCode == 200 && clHeader != null && clHeader > 0L) clHeader else null
                        val headFallbackFullLength = upstreamFullLength ?: source.expectedSize.takeIf { it > 0L }

                        var resolvedStart: Long
                        var resolvedEnd: Long?
                        var expectedSliceBytes: Long?
                        val parsedCr = RangeHeaderValidator.parseContentRange(currentUpstream.headers["content-range"])
                        try {
                            when {
                                requestedRange?.isSuffix == true -> {
                                    val cr = RangeHeaderValidator.validateSuffixResponse(
                                        suffixLength = requestedRange.suffixLength!!,
                                        statusCode = currentUpstream.statusCode,
                                        contentRangeHeader = currentUpstream.headers["content-range"]
                                    )
                                    resolvedStart = cr.start
                                    resolvedEnd = cr.end
                                    expectedSliceBytes = cr.end - cr.start + 1L
                                }
                                requestedRange != null && requestedRange.start > 0L -> {
                                    RangeHeaderValidator.validateResumeResponse(
                                        expectedStartOffset = requestedRange.start,
                                        statusCode = currentUpstream.statusCode,
                                        contentRangeHeader = currentUpstream.headers["content-range"]
                                    )
                                    resolvedStart = requestedRange.start
                                    if (parsedCr != null) {
                                        val clampedEnd = if (requestedRange.end != null) minOf(parsedCr.end, requestedRange.end) else parsedCr.end
                                        resolvedEnd = clampedEnd
                                        expectedSliceBytes = clampedEnd - parsedCr.start + 1L
                                    } else {
                                        resolvedEnd = requestedRange.end
                                        expectedSliceBytes = clHeader
                                    }
                                }
                                else -> {
                                    RangeHeaderValidator.validateResumeResponse(
                                        expectedStartOffset = 0L,
                                        statusCode = currentUpstream.statusCode,
                                        contentRangeHeader = currentUpstream.headers["content-range"]
                                    )
                                    resolvedStart = 0L
                                    if (currentUpstream.statusCode == 206) {
                                        if (parsedCr != null) {
                                            val clampedEnd = if (requestedRange?.end != null) minOf(parsedCr.end, requestedRange.end) else parsedCr.end
                                            resolvedEnd = clampedEnd
                                            expectedSliceBytes = if (isHead && requestedRange == null) null else (clampedEnd - parsedCr.start + 1L)
                                        } else {
                                            val clampedLen = if (clHeader != null && requestedRange?.end != null) {
                                                minOf(clHeader, requestedRange.end + 1L)
                                            } else {
                                                clHeader
                                            }
                                            expectedSliceBytes = if (isHead && requestedRange == null) null else clampedLen
                                            resolvedEnd = clampedLen?.let { if (it > 0L) it - 1L else null }
                                        }
                                    } else {
                                        expectedSliceBytes = clHeader
                                        resolvedEnd = clHeader?.let { if (it > 0L) it - 1L else null }
                                    }
                                }
                            }
                        } catch (ce: CloudTuneException) {
                            CloudTuneDiagLog.record(
                                level = CloudTuneDiagLog.Level.WARN,
                                stage = "proxy",
                                op = "ds_open",
                                hostCategoryOverride = "loopback",
                                httpStatus = ce.httpStatusCode ?: 502,
                                reasonCode = CloudTuneDiagLog.classifyThrowableReason(ce),
                                exc = CloudTuneDiagLog.describeExceptionChain(ce),
                                fileExt = CloudTuneDiagLog.safeFileExt(source.fileName)
                            )
                            runCatching {
                                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            return
                        }

                        val initialValidator = currentUpstream.validator
                        var establishedFullLength = upstreamFullLength
                        val is200IgnoringRange = currentUpstream.statusCode == 200 && upstreamRange != null
                        var directEpoch = mediaSession.applyUpstreamMetadata(
                            newTotal = upstreamFullLength,
                            newSupportsRange = if (is200IgnoringRange) false else currentUpstream.supportsRange,
                            incomingValidator = currentUpstream.validator,
                            forceDisableRange = is200IgnoringRange
                        )

                        val formattedContentRange: String? = if (currentUpstream.statusCode == 206) {
                            if (resolvedEnd != null) {
                                val totalText = upstreamFullLength?.toString() ?: "*"
                                "bytes $resolvedStart-$resolvedEnd/$totalText"
                            } else {
                                currentUpstream.headers["content-range"]
                            }
                        } else null

                        if (isHead) {
                            if (currentUpstream.statusCode == 206 && currentUpstream.headers["content-length"]?.trim() == "1") {
                                runCatching { while (currentUpstream.bodyStream.read() >= 0) { /* drain 1-byte probe */ } }
                            }
                            if (requestedRange == null) {
                                val sb = StringBuilder("HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
                                if (headFallbackFullLength != null) sb.append("Content-Length: $headFallbackFullLength\r\n")
                                sb.append("\r\n")
                                runCatching { out.write(sb.toString().toByteArray()) }
                                return
                            }
                            val headStatus = if (currentUpstream.statusCode == 206) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                            val sb = StringBuilder("$headStatus\r\nContent-Type: $mime\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
                            if (expectedSliceBytes != null) sb.append("Content-Length: $expectedSliceBytes\r\n")
                            formattedContentRange?.let { sb.append("Content-Range: $it\r\n") }
                            sb.append("\r\n")
                            runCatching { out.write(sb.toString().toByteArray()) }
                            return
                        }

                        val statusLine = if (currentUpstream.statusCode == 206) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                        val headerBuf = StringBuilder("$statusLine\r\nContent-Type: $mime\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
                        if (expectedSliceBytes != null) {
                            headerBuf.append("Content-Length: $expectedSliceBytes\r\n")
                        }
                        formattedContentRange?.let { headerBuf.append("Content-Range: $it\r\n") }
                        headerBuf.append("\r\n")
                        if (session.revoked.get()) return
                        val wroteHeaders = runCatching {
                            out.write(headerBuf.toString().toByteArray())
                            out.flush()
                        }.isSuccess
                        if (!wroteHeaders || session.revoked.get()) return

                        val trackStatusTracked = !isTinyProbe && onAccountStreamStatusUpdate != null
                        if (trackStatusTracked) {
                            beginDirectStreamStatus(source.accountHash, source.trackId)
                        }

                        val initialStatusCode = currentUpstream.statusCode
                        var delivered = 0L
                        var completedCleanly = false
                        var resumeAttempts = initialOpenRetries
                        val buf = ByteArray(32_768)

                        try {
                            streamLoop@ while (true) {
                                try {
                                    while (true) {
                                        if (session.revoked.get()) {
                                            completedCleanly = false
                                            break@streamLoop
                                        }
                                        val n = currentUpstream.bodyStream.read(buf)
                                        if (session.revoked.get()) {
                                            completedCleanly = false
                                            break@streamLoop
                                        }
                                        if (n < 0) {
                                            if (expectedSliceBytes != null && delivered < expectedSliceBytes) {
                                                throw IOException("Premature upstream EOF at $delivered / $expectedSliceBytes")
                                            }
                                            break
                                        }
                                        if (n == 0) continue
                                        val toDeliver = if (expectedSliceBytes != null) {
                                            minOf(n.toLong(), (expectedSliceBytes - delivered).coerceAtLeast(0L)).toInt()
                                        } else {
                                            n
                                        }
                                        if (toDeliver <= 0) break
                                        val isFinalChunk = expectedSliceBytes != null && (delivered + toDeliver.toLong()) >= expectedSliceBytes
                                        if (!session.revoked.get() && isSourceStillRegistered(source)) {
                                            if (!isTinyProbe) {
                                                runCatching {
                                                    mediaSession.recordDirectStreamChunk(
                                                        buf,
                                                        0,
                                                        toDeliver,
                                                        resolvedStart + delivered,
                                                        directEpoch
                                                    )
                                                }
                                                if (isFinalChunk && resolvedStart == 0L) {
                                                    mediaSession.flushPendingEarlyMetadata(forceFinal = true)
                                                }
                                            }
                                        }
                                        try {
                                            out.write(buf, 0, toDeliver)
                                        } catch (_: Exception) {
                                            completedCleanly = false
                                            break@streamLoop
                                        }
                                        if (session.revoked.get()) {
                                            completedCleanly = false
                                            break@streamLoop
                                        }
                                        delivered += toDeliver.toLong()
                                        resumeAttempts = 0
                                        if (expectedSliceBytes != null && delivered >= expectedSliceBytes) {
                                            break
                                        }
                                    }
                                    out.flush()
                                    completedCleanly = !session.revoked.get() && currentCoroutineContext().isActive
                                    break@streamLoop
                                } catch (ce: CancellationException) {
                                    completedCleanly = false
                                    throw ce
                                } catch (err: Exception) {
                                    if (session.revoked.get() || !currentCoroutineContext().isActive) {
                                        completedCleanly = false
                                        break@streamLoop
                                    }
                                    resumeAttempts += 1
                                    if (resumeAttempts > MAX_STREAM_RETRIES) {
                                        CloudTuneDiagLog.record(
                                            level = CloudTuneDiagLog.Level.WARN,
                                            stage = "proxy",
                                            op = "slice_read",
                                            hostCategoryOverride = "loopback",
                                            httpStatus = CloudTuneDiagLog.extractHttpStatus(err),
                                            reasonCode = CloudTuneDiagLog.classifyThrowableReason(err),
                                            exc = CloudTuneDiagLog.describeExceptionChain(err),
                                            attempt = resumeAttempts,
                                            fileExt = CloudTuneDiagLog.safeFileExt(source.fileName)
                                        )
                                        completedCleanly = false
                                        break@streamLoop
                                    }
                                    val resumeOffset = resolvedStart + delivered
                                    val curResolvedEnd = resolvedEnd
                                    if (curResolvedEnd != null && resumeOffset > curResolvedEnd) {
                                        completedCleanly = !session.revoked.get()
                                        break@streamLoop
                                    }
                                    val resumeRange = ParsedByteRange(resumeOffset, curResolvedEnd ?: requestedRange?.end).headerValue
                                    val expectedResumeStart: Long = resumeOffset
                                    currentUpstream.abortImmediately()
                                    val nextOpened = try {
                                        openWithRefreshIfNeeded(source, resumeRange, heldPermit) { nextPermit ->
                                            heldPermit = nextPermit
                                        }
                                    } catch (ce: CancellationException) {
                                        completedCleanly = false
                                        throw ce
                                    } catch (t: Throwable) {
                                        CloudTuneDiagLog.record(
                                            level = CloudTuneDiagLog.Level.WARN,
                                            stage = "proxy",
                                            op = "slice_read",
                                            hostCategoryOverride = "loopback",
                                            httpStatus = CloudTuneDiagLog.extractHttpStatus(t),
                                            reasonCode = CloudTuneDiagLog.classifyThrowableReason(t),
                                            exc = CloudTuneDiagLog.describeExceptionChain(t),
                                            attempt = resumeAttempts,
                                            fileExt = CloudTuneDiagLog.safeFileExt(source.fileName)
                                        )
                                        null
                                    } ?: run {
                                        completedCleanly = false
                                        break@streamLoop
                                    }
                                    var promotedToCurrent = false
                                    try {
                                        val valid = runCatching {
                                            RangeHeaderValidator.validateResumeResponse(
                                                expectedStartOffset = expectedResumeStart,
                                                statusCode = nextOpened.statusCode,
                                                contentRangeHeader = nextOpened.headers["content-range"]
                                            )
                                        }.isSuccess
                                        val nextUpstreamFull = RangeHeaderValidator.extractFullAssetLength(
                                            statusCode = nextOpened.statusCode,
                                            requestHadRange = true,
                                            contentRangeHeader = nextOpened.headers["content-range"],
                                            contentLengthHeader = nextOpened.headers["content-length"]
                                        )
                                        val validatorMismatch = delivered > 0L && (
                                            (initialValidator != null) != (nextOpened.validator != null) ||
                                                (initialValidator != null && nextOpened.validator != null && !initialValidator.matches(nextOpened.validator))
                                            )
                                        val lengthMismatch = delivered > 0L && (
                                            (establishedFullLength != null && nextUpstreamFull != null && establishedFullLength != nextUpstreamFull) ||
                                                (nextUpstreamFull != null && resumeOffset >= nextUpstreamFull)
                                            )
                                        if (!valid || session.revoked.get() || validatorMismatch || lengthMismatch) {
                                            completedCleanly = false
                                            break@streamLoop
                                        }
                                        val nextEpoch = mediaSession.applyUpstreamMetadata(
                                            nextUpstreamFull,
                                            nextOpened.supportsRange,
                                            nextOpened.validator
                                        )
                                        if (delivered > 0L && nextEpoch != directEpoch) {
                                            completedCleanly = false
                                            break@streamLoop
                                        }
                                        directEpoch = nextEpoch
                                        if (establishedFullLength == null && nextUpstreamFull != null && nextUpstreamFull > 0L) {
                                            establishedFullLength = nextUpstreamFull
                                            if (expectedSliceBytes == null && requestedRange?.end == null && nextUpstreamFull >= resolvedStart) {
                                                expectedSliceBytes = nextUpstreamFull - resolvedStart
                                                resolvedEnd = nextUpstreamFull - 1L
                                            }
                                        }
                                        currentUpstream = nextOpened
                                        session.activeUpstream = nextOpened
                                        promotedToCurrent = true
                                    } finally {
                                        if (!promotedToCurrent) {
                                            nextOpened.abortImmediately()
                                        }
                                    }
                                }
                            }
                            if (completedCleanly && !session.revoked.get() && currentCoroutineContext().isActive && initialStatusCode == 200 && expectedSliceBytes == null && resolvedStart == 0L && !isTinyProbe) {
                                mediaSession.finalizeDirectStreamAtEof(delivered, directEpoch)
                            }
                            if (resolvedStart == 0L && !isTinyProbe && !session.revoked.get()) {
                                mediaSession.flushPendingEarlyMetadata(forceFinal = completedCleanly)
                            }
                        } finally {
                            if (trackStatusTracked) {
                                endDirectStreamStatus(source.accountHash, source.trackId)
                            }
                        }
                    } finally {
                        session.activeUpstream = null
                        if (session.revoked.get() || !currentCoroutineContext().isActive) {
                            currentUpstream.abortImmediately()
                        } else {
                            currentUpstream.closeGracefully()
                        }
                    }
                } finally {
                    heldPermit?.let { limiter.release(it) }
                }
            } finally {
                releaseSession(session.id)
            }
        }
    }

    private suspend fun openWithRefreshIfNeeded(
        source: StreamSourceRegistration,
        rangeHeader: String?,
        existingPermit: TransferPriority?,
        onPermitStateChanged: (TransferPriority?) -> Unit
    ): OpenedUpstreamStream {
        val ownerKey = "session:${source.accountHash}:${source.trackId}"
        var localPermit: TransferPriority? = existingPermit ?: limiter.acquire(TransferPriority.URGENT_PLAYBACK, ownerKey)
        onPermitStateChanged(localPermit)
        try {
            val refresher = urlRefresher
            var initialRequestedUrl = source.remoteUrl
            if (refresher != null && Cloud189Protocol.isLinkNearExpiry(initialRequestedUrl)) {
                localPermit?.let { limiter.release(it) }
                localPermit = null
                onPermitStateChanged(null)
                val proactivelyRefreshed = runCatching { refresher.invoke(source.trackId, initialRequestedUrl) }.getOrNull()
                val regranted = limiter.acquire(TransferPriority.URGENT_PLAYBACK, ownerKey)
                localPermit = regranted
                onPermitStateChanged(regranted)
                if (!proactivelyRefreshed.isNullOrBlank()) {
                    if (isSourceStillRegistered(source) && source.remoteUrl == initialRequestedUrl) {
                        source.remoteUrl = proactivelyRefreshed
                    }
                    initialRequestedUrl = proactivelyRefreshed
                }
            }
            val initial = opener.openWithCancelAbort(initialRequestedUrl, rangeHeader)
            if (RecoveryRetryPolicy.shouldTriggerUrlRefresh(initial.statusCode) && refresher != null) {
                val failedUrl = initialRequestedUrl
                initial.abortImmediately()
                // Release transfer permit BEFORE awaiting URL refresh to prevent multi-stream deadlock.
                localPermit?.let { limiter.release(it) }
                localPermit = null
                onPermitStateChanged(null)
                val refreshed = refresher.invoke(source.trackId, failedUrl)
                val regranted = limiter.acquire(TransferPriority.URGENT_PLAYBACK, ownerKey)
                localPermit = regranted
                onPermitStateChanged(regranted)
                if (isSourceStillRegistered(source) && source.remoteUrl == failedUrl) {
                    source.remoteUrl = refreshed
                }
                val reopened = opener.openWithCancelAbort(refreshed, rangeHeader)
                val resolvedFinal = reopened.finalUrl
                if (reopened.statusCode in 200..299 && !resolvedFinal.isNullOrEmpty() && resolvedFinal != refreshed) {
                    if (isSourceStillRegistered(source) && (source.remoteUrl == refreshed || source.remoteUrl == failedUrl)) {
                        source.remoteUrl = resolvedFinal
                        onEdgeUrlResolved?.invoke(source.trackId, resolvedFinal)
                    }
                }
                return reopened
            }
            val resolvedFinal = initial.finalUrl
            if (initial.statusCode in 200..299 && !resolvedFinal.isNullOrEmpty() && resolvedFinal != initialRequestedUrl) {
                if (isSourceStillRegistered(source) && source.remoteUrl == initialRequestedUrl) {
                    source.remoteUrl = resolvedFinal
                    onEdgeUrlResolved?.invoke(source.trackId, resolvedFinal)
                }
            }
            return initial
        } catch (t: Throwable) {
            localPermit?.let {
                limiter.release(it)
                localPermit = null
                onPermitStateChanged(null)
            }
            throw t
        }
    }

    private data class ParsedHttpRequest(val method: String, val path: String, val headers: Map<String, String>)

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
        const val MAX_STREAM_RETRIES = 4
        private const val HEADER_READ_TIMEOUT_MS = 15_000
        private const val MAX_HTTP_HEADER_BYTES = 16_384
        private const val LOCAL_CACHE_BUFFER_BYTES = 65_536
    }
}
