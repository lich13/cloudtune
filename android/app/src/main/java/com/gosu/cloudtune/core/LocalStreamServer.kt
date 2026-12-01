package com.gosu.cloudtune.core

import com.gosu.cloudtune.media.AudioMetadataHelper
import com.gosu.cloudtune.media.ExtractedAudioMetadata
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
        if (other == null) return true
        if (!etag.isNullOrBlank() && !other.etag.isNullOrBlank()) {
            return etag == other.etag
        }
        if (!lastModified.isNullOrBlank() && !other.lastModified.isNullOrBlank()) {
            return lastModified == other.lastModified
        }
        return true
    }

    companion object {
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

internal object NetworkAbortExecutor {
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "cloudtune-net-abort").apply { isDaemon = true }
    }

    fun execute(action: () -> Unit) {
        runCatching {
            executor.execute {
                runCatching { action() }
            }
        }
    }
}

@OptIn(InternalCoroutinesApi::class)
internal suspend fun <T> runWithImmediateCancelAbort(
    onCancelAbort: () -> Unit,
    block: suspend (AtomicBoolean) -> T
): T {
    val ctx = currentCoroutineContext()
    ctx.ensureActive()
    val finishedNormally = AtomicBoolean(false)
    val aborted = AtomicBoolean(false)
    val handle = ctx[Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
        if (cause != null && !finishedNormally.get() && aborted.compareAndSet(false, true)) {
            NetworkAbortExecutor.execute(onCancelAbort)
        }
    }
    return try {
        val result = block(aborted)
        if (!ctx.isActive || aborted.get()) {
            if (aborted.compareAndSet(false, true)) {
                NetworkAbortExecutor.execute(onCancelAbort)
            }
            ctx.ensureActive()
        }
        finishedNormally.set(true)
        result
    } catch (t: Throwable) {
        val cancelled = t is CancellationException || !ctx.isActive || aborted.get()
        finishedNormally.set(true)
        if (cancelled) {
            if (aborted.compareAndSet(false, true)) {
                NetworkAbortExecutor.execute(onCancelAbort)
            }
            ctx.ensureActive()
        }
        throw t
    } finally {
        handle?.dispose()
    }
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

private val ACTIVE_SSL_SOCKET_TRACKER = ThreadLocal<MutableCollection<Socket>?>()

private val SHARED_SSL_SOCKET_FACTORIES: MutableMap<SSLSocketFactory, SharedAbortableSslSocketFactory> =
    Collections.synchronizedMap(java.util.WeakHashMap())

internal inline fun <T> withActiveSocketTracker(
    trackedSockets: MutableCollection<Socket>,
    block: () -> T
): T {
    val prev = ACTIVE_SSL_SOCKET_TRACKER.get()
    ACTIVE_SSL_SOCKET_TRACKER.set(trackedSockets)
    return try {
        block()
    } finally {
        if (prev != null) {
            ACTIVE_SSL_SOCKET_TRACKER.set(prev)
        } else {
            ACTIVE_SSL_SOCKET_TRACKER.remove()
        }
    }
}

internal class AbortTrackableSslSocket(
    internal val rawSsl: javax.net.ssl.SSLSocket,
    internal val underlyingRawSocket: Socket? = null
) : javax.net.ssl.SSLSocket() {
    @Volatile private var wrappedInput: InputStream? = null
    @Volatile private var wrappedOutput: OutputStream? = null

    private fun registerActive() {
        val tracker = ACTIVE_SSL_SOCKET_TRACKER.get() ?: return
        underlyingRawSocket?.let { tracker.add(it) }
        tracker.add(rawSsl)
    }

    @androidx.annotation.Keep
    fun setUseSessionTickets(useSessionTickets: Boolean) {
        val handledByPlatformApi = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 29 && android.net.ssl.SSLSockets.isSupportedSocket(rawSsl)) {
                android.net.ssl.SSLSockets.setUseSessionTickets(rawSsl, useSessionTickets)
                true
            } else {
                false
            }
        }.getOrDefault(false)
        if (!handledByPlatformApi) {
            runCatching {
                rawSsl.javaClass
                    .getMethod("setUseSessionTickets", Boolean::class.javaPrimitiveType)
                    .invoke(rawSsl, useSessionTickets)
            }
        }
    }

    @androidx.annotation.Keep
    fun setHostname(hostname: String?) {
        if (hostname.isNullOrBlank()) return
        val invokedReflective = runCatching {
            rawSsl.javaClass
                .getMethod("setHostname", String::class.java)
                .invoke(rawSsl, hostname)
            true
        }.getOrDefault(false)
        if (!invokedReflective) {
            runCatching {
                val params = rawSsl.sslParameters
                params.serverNames = listOf(javax.net.ssl.SNIHostName(hostname))
                rawSsl.sslParameters = params
            }
        }
    }

    @androidx.annotation.Keep
    fun setAlpnProtocols(alpnProtocols: ByteArray?) {
        if (alpnProtocols == null || alpnProtocols.isEmpty()) return
        val parsed = ArrayList<String>(2)
        var idx = 0
        while (idx < alpnProtocols.size) {
            val len = alpnProtocols[idx].toInt() and 0xFF
            idx += 1
            if (len > 0 && idx + len <= alpnProtocols.size) {
                parsed.add(String(alpnProtocols, idx, len, Charsets.UTF_8))
            }
            idx += len
        }
        val appliedViaParams = runCatching {
            if (parsed.isNotEmpty()) {
                val params = rawSsl.sslParameters
                params.applicationProtocols = parsed.toTypedArray()
                rawSsl.sslParameters = params
                true
            } else {
                false
            }
        }.getOrDefault(false)
        if (!appliedViaParams) {
            runCatching {
                rawSsl.javaClass
                    .getMethod("setAlpnProtocols", ByteArray::class.java)
                    .invoke(rawSsl, alpnProtocols)
            }
        }
    }

    @androidx.annotation.Keep
    fun getAlpnSelectedProtocol(): ByteArray? {
        val appProto = runCatching { rawSsl.applicationProtocol }.getOrNull()
        if (!appProto.isNullOrEmpty()) {
            return appProto.toByteArray(Charsets.UTF_8)
        }
        return runCatching {
            rawSsl.javaClass
                .getMethod("getAlpnSelectedProtocol")
                .invoke(rawSsl) as? ByteArray
        }.getOrNull()
    }

    override fun getInputStream(): InputStream {
        wrappedInput?.let { return it }
        val baseIn = rawSsl.inputStream
        return object : FilterInputStream(baseIn) {
            override fun read(): Int {
                registerActive()
                return super.read()
            }

            override fun read(b: ByteArray): Int {
                registerActive()
                return `in`.read(b)
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                registerActive()
                return `in`.read(b, off, len)
            }
        }.also { wrappedInput = it }
    }

    override fun getOutputStream(): OutputStream {
        wrappedOutput?.let { return it }
        val baseOut = rawSsl.outputStream
        return object : java.io.FilterOutputStream(baseOut) {
            override fun write(b: Int) {
                registerActive()
                out.write(b)
            }

            override fun write(b: ByteArray) {
                registerActive()
                out.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                registerActive()
                out.write(b, off, len)
            }

            override fun flush() {
                registerActive()
                out.flush()
            }
        }.also { wrappedOutput = it }
    }

    override fun getSupportedCipherSuites(): Array<String> = rawSsl.supportedCipherSuites
    override fun getEnabledCipherSuites(): Array<String> = rawSsl.enabledCipherSuites
    override fun setEnabledCipherSuites(suites: Array<String>) { rawSsl.enabledCipherSuites = suites }
    override fun getSupportedProtocols(): Array<String> = rawSsl.supportedProtocols
    override fun getEnabledProtocols(): Array<String> = rawSsl.enabledProtocols
    override fun setEnabledProtocols(protocols: Array<String>) { rawSsl.enabledProtocols = protocols }
    override fun getSession(): javax.net.ssl.SSLSession = rawSsl.session
    override fun getHandshakeSession(): javax.net.ssl.SSLSession? = rawSsl.handshakeSession
    override fun addHandshakeCompletedListener(listener: javax.net.ssl.HandshakeCompletedListener) =
        rawSsl.addHandshakeCompletedListener(listener)
    override fun removeHandshakeCompletedListener(listener: javax.net.ssl.HandshakeCompletedListener) =
        rawSsl.removeHandshakeCompletedListener(listener)
    override fun startHandshake() {
        registerActive()
        rawSsl.startHandshake()
    }
    override fun setUseClientMode(mode: Boolean) { rawSsl.useClientMode = mode }
    override fun getUseClientMode(): Boolean = rawSsl.useClientMode
    override fun setNeedClientAuth(need: Boolean) { rawSsl.needClientAuth = need }
    override fun getNeedClientAuth(): Boolean = rawSsl.needClientAuth
    override fun setWantClientAuth(want: Boolean) { rawSsl.wantClientAuth = want }
    override fun getWantClientAuth(): Boolean = rawSsl.wantClientAuth
    override fun setEnableSessionCreation(flag: Boolean) { rawSsl.enableSessionCreation = flag }
    override fun getEnableSessionCreation(): Boolean = rawSsl.enableSessionCreation
    override fun getSSLParameters(): javax.net.ssl.SSLParameters = rawSsl.sslParameters
    override fun setSSLParameters(params: javax.net.ssl.SSLParameters) { rawSsl.sslParameters = params }
    override fun getApplicationProtocol(): String? = rawSsl.applicationProtocol
    override fun getHandshakeApplicationProtocol(): String? = rawSsl.handshakeApplicationProtocol

    override fun connect(endpoint: java.net.SocketAddress?) {
        registerActive()
        rawSsl.connect(endpoint)
    }
    override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) {
        registerActive()
        rawSsl.connect(endpoint, timeout)
    }
    override fun bind(bindpoint: java.net.SocketAddress?) = rawSsl.bind(bindpoint)
    override fun getInetAddress(): InetAddress? = rawSsl.inetAddress
    override fun getLocalAddress(): InetAddress = rawSsl.localAddress
    override fun getPort(): Int = rawSsl.port
    override fun getLocalPort(): Int = rawSsl.localPort
    override fun getRemoteSocketAddress(): java.net.SocketAddress? = rawSsl.remoteSocketAddress
    override fun getLocalSocketAddress(): java.net.SocketAddress? = rawSsl.localSocketAddress
    override fun getChannel(): java.nio.channels.SocketChannel? = rawSsl.channel
    override fun setTcpNoDelay(on: Boolean) { rawSsl.tcpNoDelay = on }
    override fun getTcpNoDelay(): Boolean = rawSsl.tcpNoDelay
    override fun setSoLinger(on: Boolean, linger: Int) = rawSsl.setSoLinger(on, linger)
    override fun getSoLinger(): Int = rawSsl.soLinger
    override fun sendUrgentData(data: Int) = rawSsl.sendUrgentData(data)
    override fun setOOBInline(on: Boolean) { rawSsl.oobInline = on }
    override fun getOOBInline(): Boolean = rawSsl.oobInline
    override fun setSoTimeout(timeout: Int) { rawSsl.soTimeout = timeout }
    override fun getSoTimeout(): Int = rawSsl.soTimeout
    override fun setSendBufferSize(size: Int) { rawSsl.sendBufferSize = size }
    override fun getSendBufferSize(): Int = rawSsl.sendBufferSize
    override fun setReceiveBufferSize(size: Int) { rawSsl.receiveBufferSize = size }
    override fun getReceiveBufferSize(): Int = rawSsl.receiveBufferSize
    override fun setKeepAlive(on: Boolean) { rawSsl.keepAlive = on }
    override fun getKeepAlive(): Boolean = rawSsl.keepAlive
    override fun setTrafficClass(tc: Int) { rawSsl.trafficClass = tc }
    override fun getTrafficClass(): Int = rawSsl.trafficClass
    override fun setReuseAddress(on: Boolean) { rawSsl.reuseAddress = on }
    override fun getReuseAddress(): Boolean = rawSsl.reuseAddress
    override fun close() = rawSsl.close()
    override fun shutdownInput() = rawSsl.shutdownInput()
    override fun shutdownOutput() = rawSsl.shutdownOutput()
    override fun isConnected(): Boolean = rawSsl.isConnected
    override fun isBound(): Boolean = rawSsl.isBound
    override fun isClosed(): Boolean = rawSsl.isClosed
    override fun isInputShutdown(): Boolean = rawSsl.isInputShutdown
    override fun isOutputShutdown(): Boolean = rawSsl.isOutputShutdown
    override fun setPerformancePreferences(connectionTime: Int, latency: Int, bandwidth: Int) =
        rawSsl.setPerformancePreferences(connectionTime, latency, bandwidth)
}

internal class SharedAbortableSslSocketFactory(
    internal val delegate: SSLSocketFactory
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    private fun wrapSsl(created: Socket, underlyingRawSocket: Socket?): Socket =
        when (created) {
            is AbortTrackableSslSocket -> created
            is javax.net.ssl.SSLSocket -> AbortTrackableSslSocket(created, underlyingRawSocket)
            else -> created
        }

    override fun createSocket(): Socket {
        val created = delegate.createSocket()
        ACTIVE_SSL_SOCKET_TRACKER.get()?.add(created)
        return wrapSsl(created, underlyingRawSocket = null)
    }

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
        val raw = if (s is AbortTrackableSslSocket) (s.underlyingRawSocket ?: s.rawSsl) else s
        ACTIVE_SSL_SOCKET_TRACKER.get()?.add(raw)
        val ssl = delegate.createSocket(raw, host, port, autoClose)
        ACTIVE_SSL_SOCKET_TRACKER.get()?.add(ssl)
        return wrapSsl(ssl, underlyingRawSocket = raw)
    }

    override fun createSocket(host: String, port: Int): Socket {
        val raw = Socket()
        ACTIVE_SSL_SOCKET_TRACKER.get()?.add(raw)
        raw.connect(InetSocketAddress(host, port), 20_000)
        return createSocket(raw, host, port, true)
    }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
        val raw = Socket()
        ACTIVE_SSL_SOCKET_TRACKER.get()?.add(raw)
        raw.bind(InetSocketAddress(localHost, localPort))
        raw.connect(InetSocketAddress(host, port), 20_000)
        return createSocket(raw, host, port, true)
    }

    override fun createSocket(host: InetAddress, port: Int): Socket {
        val raw = Socket()
        ACTIVE_SSL_SOCKET_TRACKER.get()?.add(raw)
        raw.connect(InetSocketAddress(host, port), 20_000)
        return createSocket(raw, host.hostAddress.orEmpty(), port, true)
    }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket {
        val raw = Socket()
        ACTIVE_SSL_SOCKET_TRACKER.get()?.add(raw)
        raw.bind(InetSocketAddress(localAddress, localPort))
        raw.connect(InetSocketAddress(address, port), 20_000)
        return createSocket(raw, address.hostAddress.orEmpty(), port, true)
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is SharedAbortableSslSocketFactory && delegate == other.delegate)

    override fun hashCode(): Int = delegate.hashCode()
}

internal fun attachAbortableSslSocketTracker(
    conn: HttpURLConnection
) {
    if (conn is HttpsURLConnection) {
        val base = conn.sslSocketFactory ?: HttpsURLConnection.getDefaultSSLSocketFactory()
        if (base !is SharedAbortableSslSocketFactory) {
            val shared = synchronized(SHARED_SSL_SOCKET_FACTORIES) {
                SHARED_SSL_SOCKET_FACTORIES.getOrPut(base) { SharedAbortableSslSocketFactory(base) }
            }
            conn.sslSocketFactory = shared
        }
    }
}

internal fun closeTrackedSocketsRawFirst(trackedSockets: MutableCollection<Socket>) {
    val snap = synchronized(trackedSockets) { trackedSockets.toList() }
    for (s in snap) {
        if (s !is javax.net.ssl.SSLSocket) {
            runCatching { s.close() }
        }
    }
    for (s in snap) {
        if (s is javax.net.ssl.SSLSocket) {
            runCatching { s.close() }
        }
    }
}

class HttpUrlConnectionStreamOpener : UpstreamStreamOpener {
    private data class PooledPlainConn(
        val socket: Socket,
        val bufferedIn: BufferedInputStream,
        val parkedAtMs: Long
    )

    private sealed interface PlainHttpStep {
        data class Redirect(val nextUrl: String) : PlainHttpStep
        data class Opened(val stream: OpenedUpstreamStream) : PlainHttpStep
    }

    private val idlePlainPool = ConcurrentHashMap<String, ArrayDeque<PooledPlainConn>>()

    internal fun idlePlainPoolHostCountForTest(): Int = idlePlainPool.size

    internal fun sweepExpiredPlainConns(now: Long = System.currentTimeMillis()) {
        val expiredSockets = ArrayList<Socket>()
        val iter = idlePlainPool.entries.iterator()
        while (iter.hasNext()) {
            val (key, deque) = iter.next()
            synchronized(deque) {
                val dqIter = deque.iterator()
                while (dqIter.hasNext()) {
                    val entry = dqIter.next()
                    val s = entry.socket
                    val fresh = (now - entry.parkedAtMs) <= IDLE_PLAIN_TTL_MS &&
                        !s.isClosed && s.isConnected && !s.isInputShutdown && !s.isOutputShutdown
                    if (!fresh) {
                        dqIter.remove()
                        expiredSockets.add(s)
                    }
                }
                if (deque.isEmpty()) {
                    idlePlainPool.remove(key, deque)
                }
            }
        }
        while (idlePlainPool.size > MAX_IDLE_PLAIN_HOSTS) {
            val victimKey = idlePlainPool.keys.firstOrNull() ?: break
            val removed = idlePlainPool.remove(victimKey) ?: continue
            synchronized(removed) {
                while (removed.isNotEmpty()) {
                    expiredSockets.add(removed.removeFirst().socket)
                }
            }
        }
        for (s in expiredSockets) {
            runCatching { s.close() }
        }
    }

    override fun close() {
        val socketsToClose = ArrayList<Socket>()
        val keys = idlePlainPool.keys.toList()
        for (k in keys) {
            val deque = idlePlainPool.remove(k) ?: continue
            synchronized(deque) {
                while (deque.isNotEmpty()) {
                    socketsToClose.add(deque.removeFirst().socket)
                }
            }
        }
        for (s in socketsToClose) {
            runCatching { s.close() }
        }
    }

    private fun popReusablePlainConn(poolKey: String): Pair<Socket, BufferedInputStream>? {
        val now = System.currentTimeMillis()
        sweepExpiredPlainConns(now)
        val deque = idlePlainPool[poolKey] ?: return null
        var found: Pair<Socket, BufferedInputStream>? = null
        val stale = ArrayList<Socket>()
        synchronized(deque) {
            while (deque.isNotEmpty()) {
                val entry = deque.removeLast()
                val s = entry.socket
                val fresh = (now - entry.parkedAtMs) <= IDLE_PLAIN_TTL_MS &&
                    !s.isClosed && s.isConnected && !s.isInputShutdown && !s.isOutputShutdown
                if (fresh) {
                    found = s to entry.bufferedIn
                    break
                }
                stale.add(s)
            }
            if (deque.isEmpty()) {
                idlePlainPool.remove(poolKey, deque)
            }
        }
        for (s in stale) {
            runCatching { s.close() }
        }
        return found
    }

    private fun pushReusablePlainConn(poolKey: String, sock: Socket, bufferedIn: BufferedInputStream) {
        if (sock.isClosed || !sock.isConnected || sock.isInputShutdown || sock.isOutputShutdown) {
            runCatching { sock.close() }
            return
        }
        val now = System.currentTimeMillis()
        val deque = idlePlainPool.computeIfAbsent(poolKey) { ArrayDeque() }
        var evicted: Socket? = null
        synchronized(deque) {
            if (deque.size >= MAX_IDLE_PLAIN_CONNS_PER_HOST) {
                evicted = deque.removeFirst().socket
            }
            deque.addLast(PooledPlainConn(sock, bufferedIn, now))
        }
        evicted?.let { runCatching { it.close() } }
        sweepExpiredPlainConns(now)
    }

    private fun readHttpLineAscii(ins: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        var sawByte = false
        while (buf.size() < 16_384) {
            val b = ins.read()
            if (b < 0) return if (sawByte) buf.toString(Charsets.ISO_8859_1.name()) else null
            sawByte = true
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return buf.toString(Charsets.ISO_8859_1.name())
    }

    private fun wrapBoundedOrChunkedSocketBody(
        poolKey: String,
        bufferedIn: BufferedInputStream,
        sock: Socket,
        contentLength: Long?,
        isChunked: Boolean,
        serverAllowsKeepAlive: Boolean,
        abortedFlag: AtomicBoolean,
        abortedByCaller: AtomicBoolean,
        returnedToPool: AtomicBoolean,
        closedOnce: AtomicBoolean,
        trackedSockets: MutableCollection<Socket>
    ): InputStream {
        return object : InputStream() {
            private var remainingInBody: Long = contentLength ?: -1L
            private var chunkRemaining: Long = 0L
            private var chunkedDone = false
            private var reachedBodyEnd = (contentLength != null && contentLength == 0L)

            override fun read(): Int {
                val single = ByteArray(1)
                val n = read(single, 0, 1)
                return if (n == 1) (single[0].toInt() and 0xFF) else -1
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                return try {
                    if (isChunked) {
                        if (chunkedDone) return -1
                        while (chunkRemaining <= 0L) {
                            val sizeLine = readHttpLineAscii(bufferedIn)?.trim() ?: throw IOException("分块流提前结束")
                            val hexPart = sizeLine.substringBefore(';').trim()
                            if (hexPart.isEmpty()) continue
                            val parsedChunk = hexPart.toLongOrNull(16) ?: throw IOException("无效的分块长度: $hexPart")
                            if (parsedChunk == 0L) {
                                while (true) {
                                    val trailer = readHttpLineAscii(bufferedIn) ?: break
                                    if (trailer.isEmpty()) break
                                }
                                chunkedDone = true
                                reachedBodyEnd = true
                                return -1
                            }
                            chunkRemaining = parsedChunk
                        }
                        val toRead = minOf(len.toLong(), chunkRemaining).toInt()
                        val n = bufferedIn.read(b, off, toRead)
                        if (n < 0) throw IOException("分块流数据截断")
                        chunkRemaining -= n.toLong()
                        if (chunkRemaining == 0L) {
                            readHttpLineAscii(bufferedIn)
                        }
                        n
                    } else if (contentLength != null && contentLength >= 0L) {
                        if (remainingInBody <= 0L) {
                            reachedBodyEnd = true
                            return -1
                        }
                        val toRead = minOf(len.toLong(), remainingInBody).toInt()
                        val n = bufferedIn.read(b, off, toRead)
                        if (n > 0) {
                            remainingInBody -= n.toLong()
                            if (remainingInBody <= 0L) {
                                reachedBodyEnd = true
                            }
                        }
                        n
                    } else {
                        bufferedIn.read(b, off, len)
                    }
                } catch (t: Throwable) {
                    runCatching { sock.close() }
                    throw t
                }
            }

            override fun close() {
                if (!closedOnce.compareAndSet(false, true)) return
                if (abortedByCaller.get() || abortedFlag.get()) {
                    runCatching { sock.close() }
                    return
                }
                if (!reachedBodyEnd && contentLength != null && remainingInBody in 1L..SMALL_DRAIN_MAX_BYTES) {
                    val drained = runCatching {
                        sock.soTimeout = 1_500
                        val scratch = ByteArray(4096)
                        var left = remainingInBody
                        while (left > 0L) {
                            val n = bufferedIn.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
                            if (n <= 0) break
                            left -= n.toLong()
                        }
                        sock.soTimeout = 25_000
                        left <= 0L
                    }.getOrDefault(false)
                    if (drained) {
                        remainingInBody = 0L
                        reachedBodyEnd = true
                    }
                }
                if (reachedBodyEnd && serverAllowsKeepAlive && !abortedByCaller.get() && !abortedFlag.get()) {
                    returnedToPool.set(true)
                    trackedSockets.remove(sock)
                    pushReusablePlainConn(poolKey, sock, bufferedIn)
                } else {
                    runCatching { sock.close() }
                }
            }
        }
    }

    private fun openPlainHttpViaSocket(
        currentUrl: String,
        currentUri: java.net.URI,
        rangeHeader: String?,
        abortedFlag: AtomicBoolean,
        trackedSockets: MutableCollection<Socket>
    ): PlainHttpStep {
        val host = currentUri.host ?: throw IOException("无效的 HTTP 主机: $currentUrl")
        val port = if (currentUri.port > 0) currentUri.port else 80
        val poolKey = "${host.lowercase(Locale.US)}:$port"
        val pathPart = currentUri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val reqTarget = if (!currentUri.rawQuery.isNullOrEmpty()) "$pathPart?${currentUri.rawQuery}" else pathPart
        val hostHdr = if (currentUri.port > 0 && currentUri.port != 80) "$host:$port" else host
        val reqBytes = buildString {
            append("GET ").append(reqTarget).append(" HTTP/1.1\r\n")
            append("Host: ").append(hostHdr).append("\r\n")
            append("Accept: */*\r\n")
            append("Accept-Encoding: identity\r\n")
            append("Referer: ").append(Cloud189Constants.REFERER).append("\r\n")
            append("User-Agent: ").append(Cloud189Constants.DESKTOP_BROWSER_USER_AGENT).append("\r\n")
            if (rangeHeader != null) {
                append("Range: ").append(rangeHeader).append("\r\n")
            }
            append("Connection: keep-alive\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)

        var sock: Socket? = null
        var bufferedIn: BufferedInputStream? = null
        var statusLine: String? = null

        val reused = popReusablePlainConn(poolKey)
        if (reused != null) {
            val (s, bIn) = reused
            trackedSockets.add(s)
            if (abortedFlag.get()) {
                runCatching { s.close() }
                throw CancellationException("请求已取消")
            }
            val ok = runCatching {
                s.soTimeout = 25_000
                val out = s.getOutputStream()
                out.write(reqBytes)
                out.flush()
                readHttpLineAscii(bIn)
            }.getOrNull()
            if (ok != null) {
                sock = s
                bufferedIn = bIn
                statusLine = ok
            } else {
                trackedSockets.remove(s)
                runCatching { s.close() }
                if (abortedFlag.get()) throw CancellationException("请求已取消")
            }
        }

        if (sock == null) {
            val freshSock = Socket()
            trackedSockets.add(freshSock)
            if (abortedFlag.get()) {
                runCatching { freshSock.close() }
                throw CancellationException("请求已取消")
            }
            try {
                freshSock.connect(InetSocketAddress(host, port), 20_000)
                freshSock.soTimeout = 25_000
                if (abortedFlag.get()) {
                    runCatching { freshSock.close() }
                    throw CancellationException("请求已取消")
                }
                val out = freshSock.getOutputStream()
                out.write(reqBytes)
                out.flush()
                val freshIn = BufferedInputStream(freshSock.getInputStream(), UPSTREAM_READ_BUFFER_BYTES)
                val line = readHttpLineAscii(freshIn) ?: throw IOException("上游未返回 HTTP 状态行")
                sock = freshSock
                bufferedIn = freshIn
                statusLine = line
            } catch (t: Throwable) {
                trackedSockets.remove(freshSock)
                runCatching { freshSock.close() }
                throw t
            }
        }

        val activeSock = sock
        val activeBufIn = bufferedIn ?: throw IOException("上游输入流未就绪")
        try {
            val line0 = statusLine ?: throw IOException("上游未返回 HTTP 状态行")
            val parts = line0.trim().split(' ', limit = 3)
            val status = parts.getOrNull(1)?.toIntOrNull() ?: throw IOException("无效的 HTTP 状态行: $line0")
            val isHttp10 = parts.firstOrNull()?.uppercase(Locale.US) == "HTTP/1.0"

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readHttpLineAscii(activeBufIn) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.US)
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            val connHdr = headers["connection"]?.lowercase(Locale.US).orEmpty()
            val contentLength = headers["content-length"]?.trim()?.toLongOrNull()
            val isChunked = headers["transfer-encoding"]?.lowercase(Locale.US)?.contains("chunked") == true
            val serverAllowsKeepAlive = if (isHttp10) {
                connHdr.contains("keep-alive") && (contentLength != null || isChunked)
            } else {
                !connHdr.contains("close") && (contentLength != null || isChunked)
            }

            val abortedByCaller = AtomicBoolean(false)
            val returnedToPool = AtomicBoolean(false)
            val closedOnce = AtomicBoolean(false)
            val bodyStream = wrapBoundedOrChunkedSocketBody(
                poolKey = poolKey,
                bufferedIn = activeBufIn,
                sock = activeSock,
                contentLength = contentLength,
                isChunked = isChunked,
                serverAllowsKeepAlive = serverAllowsKeepAlive,
                abortedFlag = abortedFlag,
                abortedByCaller = abortedByCaller,
                returnedToPool = returnedToPool,
                closedOnce = closedOnce,
                trackedSockets = trackedSockets
            )

            if (status in REDIRECT_STATUS_CODES) {
                val location = headers["location"]?.takeIf { it.isNotEmpty() }
                if (location != null) {
                    val resolvedTarget = runCatching { currentUri.resolve(location).toString() }.getOrElse { location }
                    runCatching { bodyStream.close() }
                    trackedSockets.remove(activeSock)
                    return PlainHttpStep.Redirect(Cloud189Protocol.normalizeMediaStreamUrl(resolvedTarget))
                }
            }

            val totalAssetSize = RangeHeaderValidator.extractFullAssetLength(
                statusCode = status,
                requestHadRange = rangeHeader != null || status == 206,
                contentRangeHeader = headers["content-range"],
                contentLengthHeader = headers["content-length"]
            )
            return PlainHttpStep.Opened(
                OpenedUpstreamStream(
                    statusCode = status,
                    headers = headers,
                    bodyStream = bodyStream,
                    onClose = {
                        if (!returnedToPool.get()) {
                            if (closedOnce.compareAndSet(false, true)) {
                                abortedByCaller.set(true)
                            }
                            trackedSockets.remove(activeSock)
                            runCatching { activeSock.close() }
                        }
                    },
                    finalUrl = currentUrl,
                    totalSize = totalAssetSize
                )
            )
        } catch (t: Throwable) {
            trackedSockets.remove(activeSock)
            runCatching { activeSock.close() }
            throw t
        }
    }

    override suspend fun open(url: String, rangeHeader: String?): OpenedUpstreamStream {
        val activeConn = AtomicReference<HttpURLConnection?>(null)
        val trackedSockets: MutableSet<Socket> = Collections.synchronizedSet(LinkedHashSet())
        val createdStream = AtomicReference<OpenedUpstreamStream?>(null)
        val returnedToCaller = AtomicBoolean(false)
        return runWithImmediateCancelAbort(
            onCancelAbort = {
                closeTrackedSocketsRawFirst(trackedSockets)
                activeConn.getAndSet(null)?.let { runCatching { it.disconnect() } }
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
                    val currentUri = runCatching { java.net.URI(currentUrl) }.getOrNull()
                    if (currentUri?.scheme?.lowercase(Locale.US) == "http") {
                        when (val step = openPlainHttpViaSocket(currentUrl, currentUri, rangeHeader, abortedFlag, trackedSockets)) {
                            is PlainHttpStep.Redirect -> {
                                currentUrl = step.nextUrl
                                redirects += 1
                                continue
                            }
                            is PlainHttpStep.Opened -> {
                                val opened = step.stream
                                createdStream.set(opened)
                                if (abortedFlag.get() || !isActive) {
                                    opened.abortImmediately()
                                    ensureActive()
                                }
                                returnedToCaller.set(true)
                                return@withContext opened
                            }
                        }
                    }

                    val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        attachAbortableSslSocketTracker(this)
                        instanceFollowRedirects = false
                        requestMethod = "GET"
                        connectTimeout = 20_000
                        readTimeout = 25_000
                        useCaches = false
                        setRequestProperty("Accept", "*/*")
                        setRequestProperty("Accept-Encoding", "identity")
                        setRequestProperty("Referer", Cloud189Constants.REFERER)
                        setRequestProperty("User-Agent", Cloud189Constants.DESKTOP_BROWSER_USER_AGENT)
                        if (rangeHeader != null) {
                            setRequestProperty("Range", rangeHeader)
                        }
                    }
                    activeConn.set(conn)
                    if (abortedFlag.get() || !isActive) {
                        activeConn.set(null)
                        runCatching { conn.disconnect() }
                        ensureActive()
                    }
                    try {
                        val status = withActiveSocketTracker(trackedSockets) {
                            conn.responseCode
                        }
                        if (abortedFlag.get() || !isActive) {
                            activeConn.set(null)
                            closeTrackedSocketsRawFirst(trackedSockets)
                            runCatching { conn.disconnect() }
                            ensureActive()
                        }
                        if (status in REDIRECT_STATUS_CODES) {
                            val location = conn.getHeaderField("Location")?.trim()?.takeIf { it.isNotEmpty() }
                            if (location != null) {
                                val resolvedTarget = if (currentUri != null) {
                                    runCatching { currentUri.resolve(location).toString() }.getOrElse { location }
                                } else {
                                    URL(URL(currentUrl), location).toString()
                                }
                                runCatching {
                                    withActiveSocketTracker(trackedSockets) {
                                        conn.inputStream?.use { it.readBytes() }
                                    }
                                    trackedSockets.clear()
                                }.onFailure {
                                    closeTrackedSocketsRawFirst(trackedSockets)
                                    runCatching { conn.disconnect() }
                                }
                                activeConn.compareAndSet(conn, null)
                                currentUrl = Cloud189Protocol.normalizeMediaStreamUrl(resolvedTarget)
                                redirects += 1
                                continue
                            }
                        }

                        val headers = mutableMapOf<String, String>()
                        for ((k, v) in conn.headerFields) {
                            if (k != null && !v.isNullOrEmpty()) {
                                headers[k.lowercase(Locale.US)] = v.last()
                            }
                        }
                        val resolvedFinalUrl = Cloud189Protocol.normalizeMediaStreamUrl(
                            conn.url?.toString() ?: currentUrl
                        )
                        val contentLength = headers["content-length"]?.trim()?.toLongOrNull()
                        val totalAssetSize = RangeHeaderValidator.extractFullAssetLength(
                            statusCode = status,
                            requestHadRange = rangeHeader != null || status == 206,
                            contentRangeHeader = headers["content-range"],
                            contentLengthHeader = headers["content-length"]
                        )
                        val rawStream: InputStream? = withActiveSocketTracker(trackedSockets) {
                            if (status in 200..299) {
                                conn.inputStream
                            } else {
                                conn.errorStream
                            }
                        }
                        val reachedEof = AtomicBoolean(rawStream == null || contentLength == 0L)
                        val rawBytesCounter = java.util.concurrent.atomic.AtomicLong(0L)
                        val closedOnce = AtomicBoolean(rawStream == null)
                        val stream: InputStream = if (rawStream != null) {
                            BufferedInputStream(
                                object : FilterInputStream(rawStream) {
                                    override fun read(): Int {
                                        return try {
                                            val b = withActiveSocketTracker(trackedSockets) { super.read() }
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
                                            runCatching { conn.disconnect() }
                                            throw t
                                        }
                                    }

                                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                                        return try {
                                            val n = withActiveSocketTracker(trackedSockets) { super.read(b, off, len) }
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
                                            runCatching { conn.disconnect() }
                                            throw t
                                        }
                                    }

                                    override fun close() {
                                        if (!closedOnce.compareAndSet(false, true)) return
                                        if (!reachedEof.get()) {
                                            val remaining = if (contentLength != null && contentLength >= 0L) {
                                                contentLength - rawBytesCounter.get()
                                            } else {
                                                Long.MAX_VALUE
                                            }
                                            if (remaining in 1L..SMALL_DRAIN_MAX_BYTES) {
                                                val drained = runCatching {
                                                    withActiveSocketTracker(trackedSockets) {
                                                        val scratch = ByteArray(4096)
                                                        var left = remaining
                                                        while (left > 0L) {
                                                            val n = `in`.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
                                                            if (n <= 0) break
                                                            rawBytesCounter.addAndGet(n.toLong())
                                                            left -= n.toLong()
                                                        }
                                                        left <= 0L
                                                    }
                                                }.getOrDefault(false)
                                                if (drained) {
                                                    reachedEof.set(true)
                                                } else {
                                                    runCatching { conn.disconnect() }
                                                }
                                            } else {
                                                runCatching { conn.disconnect() }
                                            }
                                        }
                                        runCatching { super.close() }
                                        if (reachedEof.get()) {
                                            trackedSockets.clear()
                                        }
                                    }
                                },
                                UPSTREAM_READ_BUFFER_BYTES
                            )
                        } else {
                            ByteArrayInputStream(ByteArray(0))
                        }
                        val opened = OpenedUpstreamStream(
                            statusCode = status,
                            headers = headers,
                            bodyStream = stream,
                            onClose = {
                                if (closedOnce.compareAndSet(false, true)) {
                                    // Abrupt abort called before bodyStream.close(): disconnect immediately without draining
                                    if (!reachedEof.get()) {
                                        closeTrackedSocketsRawFirst(trackedSockets)
                                        runCatching { conn.disconnect() }
                                    }
                                    runCatching { rawStream?.close() }
                                } else if (!reachedEof.get()) {
                                    closeTrackedSocketsRawFirst(trackedSockets)
                                    runCatching { conn.disconnect() }
                                }
                                trackedSockets.clear()
                            },
                            finalUrl = resolvedFinalUrl,
                            totalSize = totalAssetSize
                        )
                        createdStream.set(opened)
                        activeConn.compareAndSet(conn, null)
                        if (abortedFlag.get() || !isActive) {
                            createdStream.getAndSet(null)?.abortImmediately()
                            ensureActive()
                        }
                        returnedToCaller.set(true)
                        return@withContext opened
                    } catch (t: Throwable) {
                        activeConn.compareAndSet(conn, null)
                        closeTrackedSocketsRawFirst(trackedSockets)
                        runCatching { conn.disconnect() }
                        if (abortedFlag.get() || !isActive) {
                            ensureActive()
                        }
                        throw t
                    }
                }
                throw CloudTuneException("媒体流重定向次数过多")
            }
        }
    }

    companion object {
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private const val MAX_STREAM_REDIRECTS = 6
        private const val UPSTREAM_READ_BUFFER_BYTES = 131_072
        private const val SMALL_DRAIN_MAX_BYTES = 32_768L
        private const val IDLE_PLAIN_TTL_MS = 15_000L
        private const val MAX_IDLE_PLAIN_CONNS_PER_HOST = 4
        private const val MAX_IDLE_PLAIN_HOSTS = 32
    }
}

/**
 * Localhost (`127.0.0.1:0`) HTTP/1.1 Range streaming proxy with direct local-cache serving,
 * strict write-through, RFC 9110 suffix/non-zero Range validation, and `206` resume verification.
 */
class LocalStreamServer(
    private val limiter: GlobalTransferLimiter,
    private val opener: UpstreamStreamOpener = HttpUrlConnectionStreamOpener(),
    private val onAccountStreamStatusUpdate: ((String, String, TransferStatus?) -> Unit)? = null,
    private val onWriteThroughCompleted: ((String, String, File) -> Unit)? = null,
    private val urlRefresher: (suspend (String) -> String)? = null,
    private val urlRefresherWithFailedUrl: (suspend (String, String?) -> String)? = null,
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
        @Volatile private var attachedSession: MediaCacheSession? = null

        val isRevoked: Boolean get() = revoked.get()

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
            NetworkAbortExecutor.execute {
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

    private val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val sources = LinkedHashMap<String, Pair<StreamSourceRegistration, CacheManager>>()
    private val cacheSessionsByKey = HashMap<String, MediaCacheSession>()
    private val inFlightSessionCreations = HashMap<String, CompletableFuture<Unit>>()
    private val activeDirectStreamCounts = HashMap<String, Int>()
    private val activeSessions = HashMap<UUID, ActiveClientSession>()
    private val activeInProcessLeases = HashMap<UUID, InProcessStreamLease>()
    private val pendingSessionFinalizers = HashMap<String, CompletableFuture<*>>()
    private var isClosed = false
    private val sessionFinalizerExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "cloudtune-session-finalize").apply { isDaemon = true }
    }

    init {
        scope.launch {
            while (isActive && !serverSocket.isClosed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    if (serverSocket.isClosed || !isActive) break
                    continue
                }
                // Launch directly on supervisor `scope` (never as child of accept job) so client errors isolate cleanly
                scope.launch {
                    val clientJob = currentCoroutineContext()[Job]
                    try {
                        handleClient(client, clientJob)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Isolated per-connection failure
                    } finally {
                        runCatching { client.close() }
                    }
                }
            }
        }
    }

    private fun sessionKey(accountHash: String, trackId: String): String = "$accountHash:$trackId"

    private fun buildEffectiveUrlRefresher(): (suspend (String, String?) -> String)? {
        if (urlRefresherWithFailedUrl != null) return urlRefresherWithFailedUrl
        if (urlRefresher != null) return { tid, _ -> urlRefresher.invoke(tid) }
        return null
    }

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
        if (!runClosedInline) {
            val submitted = runCatching {
                if (prev == null) {
                    sessionFinalizerExecutor.execute {
                        try {
                            runCatching { enqueued.session.completeRevokeDiskFinalization(handle) }
                        } finally {
                            enqueued.completionGate.complete(Unit)
                        }
                    }
                } else {
                    prev.whenCompleteAsync({ _, _ ->
                        try {
                            runCatching { enqueued.session.completeRevokeDiskFinalization(handle) }
                        } finally {
                            enqueued.completionGate.complete(Unit)
                        }
                    }, sessionFinalizerExecutor)
                }
                true
            }.getOrDefault(false)
            if (submitted) return
        }
        try {
            prev?.let { runCatching { it.join() } }
            runCatching { enqueued.session.completeRevokeDiskFinalization(handle) }
        } finally {
            enqueued.completionGate.complete(Unit)
        }
    }

    fun obtainOrCreateSession(reg: StreamSourceRegistration, cacheManager: CacheManager): MediaCacheSession =
        requireNotNull(acquireOrCreateSessionCore(reg, cacheManager, attachInitialOffset = null, activeGuard = null))

    private fun obtainOrCreateSessionGuarded(
        reg: StreamSourceRegistration,
        cacheManager: CacheManager,
        activeGuard: (() -> Boolean)?
    ): MediaCacheSession? =
        acquireOrCreateSessionCore(reg, cacheManager, attachInitialOffset = null, activeGuard = activeGuard)

    private fun acquireOrCreateSessionCore(
        reg: StreamSourceRegistration,
        cacheManager: CacheManager,
        attachInitialOffset: Long?,
        activeGuard: (() -> Boolean)?
    ): MediaCacheSession? {
        val key = sessionKey(reg.accountHash, reg.trackId)
        while (true) {
            awaitPendingSessionFinalizer(key)
            var staleToRevoke: EnqueuedSessionRevoke? = null
            var validExisting: MediaCacheSession? = null
            var waitFuture: CompletableFuture<*>? = null
            var myCreateGate: CompletableFuture<Unit>? = null
            val allowedBeforeCreate = synchronized(stateLock) {
                if ((activeGuard != null && !activeGuard.invoke()) || (activeGuard != null && isClosed)) {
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
                existing.updateRegistration(reg)
                if (attachInitialOffset != null) {
                    existing.attachReader(attachInitialOffset)
                }
                val stillValid = synchronized(stateLock) {
                    (activeGuard == null || (!isClosed && activeGuard.invoke())) &&
                        !existing.isSessionRevoked &&
                        cacheSessionsByKey[key] === existing
                }
                if (!stillValid) {
                    if (attachInitialOffset != null) {
                        existing.detachReader()
                    }
                    if (activeGuard != null && synchronized(stateLock) { isClosed || !activeGuard.invoke() }) {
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
                    urlRefresher = buildEffectiveUrlRefresher(),
                    onEdgeUrlResolved = onEdgeUrlResolved,
                    onStatusUpdate = onAccountStreamStatusUpdate,
                    onWriteThroughCompleted = onWriteThroughCompleted,
                    onEarlyMetadata = onEarlyMetadata
                )
                var abortedRevoke: EnqueuedSessionRevoke? = null
                synchronized(stateLock) {
                    inFlightSessionCreations.remove(key, gate)
                    val guardFailed = (activeGuard != null && (isClosed || !activeGuard.invoke())) || (activeGuard == null && isClosed)
                    if (guardFailed) {
                        abortedRevoke = enqueueSessionRevokeLocked(key, created)
                    } else {
                        val prev = cacheSessionsByKey.put(key, created)
                        if (prev != null && prev !== created) {
                            abortedRevoke = enqueueSessionRevokeLocked(key, prev)
                        }
                    }
                }
                val toAbort = abortedRevoke
                if (toAbort != null && synchronized(stateLock) { cacheSessionsByKey[key] !== created }) {
                    dispatchEnqueuedSessionRevoke(toAbort)
                    return null
                }
                toAbort?.let { dispatchEnqueuedSessionRevoke(it) }
                if (attachInitialOffset != null) {
                    created.attachReader(attachInitialOffset)
                }
                val stillValidAfterCreate = synchronized(stateLock) {
                    (activeGuard == null || (!isClosed && activeGuard.invoke())) &&
                        !created.isSessionRevoked &&
                        cacheSessionsByKey[key] === created
                }
                if (!stillValidAfterCreate) {
                    if (attachInitialOffset != null) {
                        created.detachReader()
                    }
                    return null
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

    fun acquireInProcessLease(accountHash: String, token: String): InProcessStreamLease? = synchronized(stateLock) {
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
            activeGuard = { !lease.isRevoked && sources[lease.token]?.first === reg }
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
            val found = sources[token] ?: return@synchronized null
            if (found.first.accountHash != accountHash) return@synchronized null
            found
        } ?: return null
        val mediaSession = obtainOrCreateSession(pair.first, pair.second)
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
        synchronized(stateLock) {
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
                        entry.value.revoked.set(true)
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
        for (cs in clientSessionsToRevoke) {
            cs.revoke()
        }
        for (enqueued in enqueuedRevokes) {
            dispatchEnqueuedSessionRevoke(enqueued)
        }
        existingToUpdate?.updateRegistration(reg)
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
        if (existing.isPrefetchingActive) return null
        cacheSessionsByKey.remove(key)
        return enqueueSessionRevokeLocked(key, existing)
    }

    fun revokeSource(token: String) {
        val sessionsToRevoke: List<ActiveClientSession>
        var orphanedRevoke: EnqueuedSessionRevoke? = null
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
                    entry.value.revoked.set(true)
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
        for (session in sessionsToRevoke) {
            session.revoke()
        }
        orphanedRevoke?.let { dispatchEnqueuedSessionRevoke(it) }
    }

    fun revokeAllSources(accountHash: String) {
        val sessionsToRevoke: List<ActiveClientSession>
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
                    entry.value.revoked.set(true)
                    leaseIter.remove()
                }
            }
            sessionsToRevoke = collected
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
        val mediaSessionsToRevoke: List<MediaCacheSession>
        val pendingFutures: List<CompletableFuture<*>>
        synchronized(stateLock) {
            isClosed = true
            sources.clear()
            sessionsToRevoke = activeSessions.values.toList()
            activeSessions.clear()
            for (lease in activeInProcessLeases.values) {
                lease.revoked.set(true)
            }
            activeInProcessLeases.clear()
            mediaSessionsToRevoke = cacheSessionsByKey.values.toList()
            cacheSessionsByKey.clear()
            pendingFutures = pendingSessionFinalizers.values.toList()
            pendingSessionFinalizers.clear()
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
        runCatching { serverSocket.close() }
        scope.cancel()
    }

    private fun acquireSession(
        token: String,
        socket: Socket,
        job: Job?
    ): Triple<StreamSourceRegistration, CacheManager, ActiveClientSession>? = synchronized(stateLock) {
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
                runCatching {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
                return
            }
            val acquired = acquireSession(segments[1], client, clientJob) ?: run {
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
                    (estimatedTotal >= MediaCacheSession.MULTI_CONNECTION_THRESHOLD_BYTES || mediaSession.usesOversizedBlockPool) &&
                    mediaSession.knownSupportsRange != false
                ) {
                    val reqStart = requestedRange?.start ?: 0L
                    mediaSession.attachReader(reqStart)
                    var headersSent = false
                    try {
                        if (mediaSession.knownTotalSize == null || mediaSession.knownSupportsRange == null) {
                            mediaSession.ensureMetadataProbed(TransferPriority.URGENT_PLAYBACK)
                        }
                        if (session.revoked.get()) return
                        if (reqStart > 0L && mediaSession.knownSupportsRange == false) {
                            runCatching {
                                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            return
                        }
                        val totalLen = mediaSession.knownTotalSize
                        if (totalLen != null && totalLen > 0L) {
                            val mime = Cloud189Protocol.guessMimeType(source.fileName)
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
                            out.flush()
                            return
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        if (!headersSent && !session.revoked.get()) {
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
                    isHead -> "bytes=0-0"
                    requestedRange != null -> requestedRange.headerValue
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
                            opened = openWithRefreshIfNeeded(source, upstreamRange, heldPermit) { nextPermit ->
                                heldPermit = nextPermit
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            if (requestedRange?.isSuffix == true && !isHead && initialOpenRetries < MAX_STREAM_RETRIES) {
                                initialOpenRetries += 1
                                delay(50L * initialOpenRetries)
                                continue
                            }
                            if (!session.revoked.get()) {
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
                        if (currentUpstream.statusCode == 416 && !isHead) {
                            val crHdr = currentUpstream.headers["content-range"]?.let { "Content-Range: $it\r\n" }.orEmpty()
                            runCatching {
                                out.write("HTTP/1.1 416 Range Not Satisfiable\r\n${crHdr}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            return
                        }
                        if (currentUpstream.statusCode != 200 && currentUpstream.statusCode != 206) {
                            runCatching {
                                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            return
                        }

                        val mime = Cloud189Protocol.guessMimeType(source.fileName)
                        val upstreamFullLength = RangeHeaderValidator.extractFullAssetLength(
                            statusCode = currentUpstream.statusCode,
                            requestHadRange = upstreamRange != null,
                            contentRangeHeader = currentUpstream.headers["content-range"],
                            contentLengthHeader = currentUpstream.headers["content-length"]
                        )
                        val headFallbackFullLength = upstreamFullLength ?: source.expectedSize.takeIf { it > 0L }

                        if (isHead) {
                            if (currentUpstream.statusCode == 206 && currentUpstream.headers["content-length"]?.trim() == "1") {
                                runCatching { while (currentUpstream.bodyStream.read() >= 0) { /* drain 1-byte probe */ } }
                            }
                            mediaSession.applyUpstreamMetadata(upstreamFullLength, currentUpstream.supportsRange, currentUpstream.validator)
                            val sb = StringBuilder("HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
                            if (headFallbackFullLength != null) sb.append("Content-Length: $headFallbackFullLength\r\n")
                            sb.append("\r\n")
                            runCatching { out.write(sb.toString().toByteArray()) }
                            return
                        }

                        val clHeader = currentUpstream.headers["content-length"]?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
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
                                            expectedSliceBytes = clampedEnd - parsedCr.start + 1L
                                        } else {
                                            val clampedLen = if (clHeader != null && requestedRange?.end != null) {
                                                minOf(clHeader, requestedRange.end + 1L)
                                            } else {
                                                clHeader
                                            }
                                            expectedSliceBytes = clampedLen
                                            resolvedEnd = clampedLen?.let { if (it > 0L) it - 1L else null }
                                        }
                                    } else {
                                        expectedSliceBytes = clHeader
                                        resolvedEnd = clHeader?.let { if (it > 0L) it - 1L else null }
                                    }
                                }
                            }
                        } catch (_: CloudTuneException) {
                            runCatching {
                                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            return
                        }

                        val initialValidator = currentUpstream.validator
                        var establishedFullLength = upstreamFullLength
                        var directEpoch = mediaSession.applyUpstreamMetadata(
                            upstreamFullLength,
                            currentUpstream.supportsRange,
                            currentUpstream.validator
                        )

                        val formattedContentRange: String? = if (currentUpstream.statusCode == 206) {
                            if (resolvedEnd != null) {
                                val totalText = upstreamFullLength?.toString() ?: "*"
                                "bytes $resolvedStart-$resolvedEnd/$totalText"
                            } else {
                                currentUpstream.headers["content-range"]
                            }
                        } else null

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
                                } catch (_: Exception) {
                                    if (session.revoked.get() || !currentCoroutineContext().isActive) {
                                        completedCleanly = false
                                        break@streamLoop
                                    }
                                    resumeAttempts += 1
                                    if (resumeAttempts > MAX_STREAM_RETRIES) {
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
                                    } catch (_: Throwable) {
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
            val initialRequestedUrl = source.remoteUrl
            val initial = opener.openWithCancelAbort(initialRequestedUrl, rangeHeader)
            val hasRefresher = urlRefresherWithFailedUrl != null || urlRefresher != null
            if (initial.statusCode in listOf(403, 404, 410) && hasRefresher) {
                val failedUrl = initialRequestedUrl
                initial.abortImmediately()
                // Release transfer permit BEFORE awaiting URL refresh to prevent multi-stream deadlock.
                localPermit?.let { limiter.release(it) }
                localPermit = null
                onPermitStateChanged(null)
                val refreshed = if (urlRefresherWithFailedUrl != null) {
                    urlRefresherWithFailedUrl.invoke(source.trackId, failedUrl)
                } else {
                    urlRefresher!!.invoke(source.trackId)
                }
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
        private const val WRITE_THROUGH_BUFFER_BYTES = 131_072
        private const val EARLY_METADATA_INITIAL_THRESHOLD_BYTES = 65_536
        private const val EARLY_METADATA_STEP_BYTES = 131_072
        private const val EARLY_METADATA_MAX_PREFIX_BYTES = 1_572_864
    }
}
