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
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
)

fun interface UpstreamStreamOpener {
    suspend fun open(url: String, rangeHeader: String?): OpenedUpstreamStream
}

class HttpUrlConnectionStreamOpener : UpstreamStreamOpener {
    override suspend fun open(url: String, rangeHeader: String?): OpenedUpstreamStream =
        withContext(Dispatchers.IO) {
            var currentUrl = Cloud189Protocol.normalizeMediaStreamUrl(url)
            var redirects = 0

            while (redirects < MAX_STREAM_REDIRECTS) {
                val currentUri = runCatching { java.net.URI(currentUrl) }.getOrNull()
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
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
                try {
                    val status = conn.responseCode
                    if (status in REDIRECT_STATUS_CODES) {
                        val location = conn.getHeaderField("Location")?.trim()?.takeIf { it.isNotEmpty() }
                        if (location != null) {
                            val resolvedTarget = if (currentUri != null) {
                                runCatching { currentUri.resolve(location).toString() }.getOrElse { location }
                            } else {
                                URL(URL(currentUrl), location).toString()
                            }
                            runCatching { conn.inputStream?.use { it.readBytes() } }
                                .onFailure { runCatching { conn.disconnect() } }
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
                    val rawStream: InputStream? = if (status in 200..299) {
                        conn.inputStream
                    } else {
                        conn.errorStream
                    }
                    val reachedEof = AtomicBoolean(rawStream == null || contentLength == 0L)
                    val rawBytesCounter = java.util.concurrent.atomic.AtomicLong(0L)
                    val closedOnce = AtomicBoolean(rawStream == null)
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
                                        runCatching { conn.disconnect() }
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
                                                runCatching { conn.disconnect() }
                                            }
                                        } else {
                                            runCatching { conn.disconnect() }
                                        }
                                    }
                                    runCatching { super.close() }
                                }
                            },
                            UPSTREAM_READ_BUFFER_BYTES
                        )
                    } else {
                        ByteArrayInputStream(ByteArray(0))
                    }
                    return@withContext OpenedUpstreamStream(
                        statusCode = status,
                        headers = headers,
                        bodyStream = stream,
                        onClose = {
                            if (closedOnce.compareAndSet(false, true)) {
                                // Abrupt abort called before bodyStream.close(): disconnect immediately without draining
                                if (!reachedEof.get()) {
                                    runCatching { conn.disconnect() }
                                }
                                runCatching { rawStream?.close() }
                            } else if (!reachedEof.get()) {
                                runCatching { conn.disconnect() }
                            }
                        },
                        finalUrl = resolvedFinalUrl,
                        totalSize = totalAssetSize
                    )
                } catch (t: Throwable) {
                    runCatching { conn.disconnect() }
                    throw t
                }
            }
            throw CloudTuneException("媒体流重定向次数过多")
        }

    companion object {
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private const val MAX_STREAM_REDIRECTS = 6
        private const val UPSTREAM_READ_BUFFER_BYTES = 131_072
        private const val SMALL_DRAIN_MAX_BYTES = 32_768L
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
            runCatching { socket.close() }
            val upstream = activeUpstream
            if (upstream != null) {
                runCatching { upstream.onClose() }
                runCatching { upstream.bodyStream.close() }
            }
            job?.cancel()
        }
    }

    private val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val sources = LinkedHashMap<String, Pair<StreamSourceRegistration, CacheManager>>()
    private val cacheSessionsByKey = HashMap<String, MediaCacheSession>()
    private val activeDirectStreamCounts = HashMap<String, Int>()
    private val activeSessions = HashMap<UUID, ActiveClientSession>()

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

    fun obtainOrCreateSession(reg: StreamSourceRegistration, cacheManager: CacheManager): MediaCacheSession {
        val key = sessionKey(reg.accountHash, reg.trackId)
        var staleExisting: MediaCacheSession? = null
        var validExisting: MediaCacheSession? = null
        synchronized(stateLock) {
            cacheSessionsByKey[key]?.let { existing ->
                if (existing.hasValidBackingOnDisk && existing.isCompatibleWithExpectedSize(reg.expectedSize)) {
                    validExisting = existing
                } else {
                    cacheSessionsByKey.remove(key)
                    staleExisting = existing
                }
            }
        }
        staleExisting?.revokeAndCancelAll()
        validExisting?.let {
            it.updateRegistration(reg)
            return it
        }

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
        var racedValid: MediaCacheSession? = null
        var racedStale: MediaCacheSession? = null
        synchronized(stateLock) {
            val raced = cacheSessionsByKey[key]
            if (raced != null && raced.hasValidBackingOnDisk && raced.isCompatibleWithExpectedSize(reg.expectedSize)) {
                racedValid = raced
            } else {
                racedStale = raced
                cacheSessionsByKey[key] = created
            }
        }
        racedStale?.revokeAndCancelAll()
        val racedWinner = racedValid
        if (racedWinner != null) {
            created.revokeAndCancelAll()
            racedWinner.updateRegistration(reg)
            return racedWinner
        }
        return created
    }

    fun promoteSessionIfPresent(accountHash: String, trackId: String) {
        val sess = synchronized(stateLock) { cacheSessionsByKey[sessionKey(accountHash, trackId)] }
        sess?.promoteToActivePlayback()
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
        var staleExisting: MediaCacheSession? = null
        var overwrittenOrphan: MediaCacheSession? = null
        val orphaned: List<MediaCacheSession>
        synchronized(stateLock) {
            val prevPair = sources.remove(reg.token)
            sources[reg.token] = reg to cacheManager
            if (prevPair != null && (prevPair.first.accountHash != reg.accountHash || prevPair.first.trackId != reg.trackId)) {
                overwrittenOrphan = collectOrphanedSessionLocked(prevPair.first.accountHash, prevPair.first.trackId)
            }
            val key = sessionKey(reg.accountHash, reg.trackId)
            cacheSessionsByKey[key]?.let { existing ->
                if (existing.hasValidBackingOnDisk && existing.isCompatibleWithExpectedSize(reg.expectedSize)) {
                    existingToUpdate = existing
                } else {
                    cacheSessionsByKey.remove(key)
                    staleExisting = existing
                }
            }
            orphaned = evictInactiveSourcesLocked(preservingToken = reg.token)
        }
        overwrittenOrphan?.revokeAndCancelAll()
        staleExisting?.revokeAndCancelAll()
        existingToUpdate?.updateRegistration(reg)
        for (ms in orphaned) {
            ms.revokeAndCancelAll()
        }
    }

    private fun evictInactiveSourcesLocked(preservingToken: String? = null): List<MediaCacheSession> {
        val cap = maxRegisteredSources.coerceAtLeast(1)
        if (sources.size <= cap) return emptyList()
        val activeTokens = HashSet<String>(activeSessions.size + 1)
        for (sess in activeSessions.values) {
            activeTokens.add(sess.token)
        }
        preservingToken?.let { activeTokens.add(it) }
        val orphanedSessions = ArrayList<MediaCacheSession>()
        val iter = sources.entries.iterator()
        while (sources.size > cap && iter.hasNext()) {
            val entry = iter.next()
            if (entry.key in activeTokens) continue
            val candidateReg = entry.value.first
            val boundSession = cacheSessionsByKey[sessionKey(candidateReg.accountHash, candidateReg.trackId)]
            if (boundSession != null && boundSession.hasActiveActivity) continue
            iter.remove()
            collectOrphanedSessionLocked(candidateReg.accountHash, candidateReg.trackId)?.let {
                orphanedSessions.add(it)
            }
        }
        return orphanedSessions
    }

    private fun collectOrphanedSessionLocked(accountHash: String, trackId: String): MediaCacheSession? {
        val stillUsed = sources.values.any { it.first.accountHash == accountHash && it.first.trackId == trackId }
        if (stillUsed) return null
        val key = sessionKey(accountHash, trackId)
        val existing = cacheSessionsByKey[key] ?: return null
        if (existing.hasActiveActivity) return null
        return cacheSessionsByKey.remove(key)
    }

    fun revokeSource(token: String) {
        val sessionsToRevoke: List<ActiveClientSession>
        var orphanedMediaSession: MediaCacheSession? = null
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
            sessionsToRevoke = collected
            if (removed != null) {
                orphanedMediaSession = collectOrphanedSessionLocked(removed.first.accountHash, removed.first.trackId)
            }
        }
        for (session in sessionsToRevoke) {
            session.revoke()
        }
        orphanedMediaSession?.revokeAndCancelAll()
    }

    fun revokeAllSources(accountHash: String) {
        val sessionsToRevoke: List<ActiveClientSession>
        val mediaSessionsToRevoke = ArrayList<MediaCacheSession>()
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
                    mediaSessionsToRevoke.add(entry.value)
                    mediaIter.remove()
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
            sessionsToRevoke = collected
        }
        for (session in sessionsToRevoke) {
            session.revoke()
        }
        for (ms in mediaSessionsToRevoke) {
            ms.revokeAndCancelAll()
        }
    }

    override fun close() {
        val sessionsToRevoke: List<ActiveClientSession>
        val mediaSessionsToRevoke: List<MediaCacheSession>
        synchronized(stateLock) {
            sources.clear()
            sessionsToRevoke = activeSessions.values.toList()
            activeSessions.clear()
            mediaSessionsToRevoke = cacheSessionsByKey.values.toList()
            cacheSessionsByKey.clear()
        }
        for (session in sessionsToRevoke) {
            session.revoke()
        }
        for (ms in mediaSessionsToRevoke) {
            ms.revokeAndCancelAll()
        }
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
        val orphaned: List<MediaCacheSession> = synchronized(stateLock) {
            activeSessions.remove(id)
            evictInactiveSourcesLocked()
        }
        for (ms in orphaned) {
            ms.revokeAndCancelAll()
        }
    }

    private fun isSourceStillRegistered(token: String, accountHash: String): Boolean = synchronized(stateLock) {
        sources[token]?.first?.accountHash == accountHash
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
        val cachedFile = cacheManager.existingCachedFile(source.trackId) ?: return false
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

                val mediaSession = obtainOrCreateSession(source, cacheManager)
                if (serveFromSessionCacheIfSatisfied(source, mediaSession, session, isHead, hasRangeHeader, requestedRange, out)) {
                    return
                }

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
                var heldPermit: TransferPriority? = limiter.acquire(TransferPriority.URGENT_PLAYBACK, ownerKey)
                try {
                    if (session.revoked.get()) return
                    var initialOpenRetries = 0
                    var opened: OpenedUpstreamStream? = null
                    while (opened == null) {
                        if (session.revoked.get()) return
                        try {
                            // If suffix Range fails before S is resolved, retry bytes=-N (never bytes=0-)
                            opened = openWithRefreshIfNeeded(source, upstreamRange) { nextPermit ->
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
                                        if (!session.revoked.get() && isSourceStillRegistered(source.token, source.accountHash)) {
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
                                    completedCleanly = !session.revoked.get()
                                    break@streamLoop
                                } catch (ce: CancellationException) {
                                    completedCleanly = false
                                    throw ce
                                } catch (_: Exception) {
                                    if (session.revoked.get()) {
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
                                    runCatching { currentUpstream.bodyStream.close(); currentUpstream.onClose() }
                                    if (heldPermit == null) {
                                        heldPermit = limiter.acquire(TransferPriority.URGENT_PLAYBACK, ownerKey)
                                    }
                                    val nextOpened = try {
                                        openWithRefreshIfNeeded(source, resumeRange) { nextPermit ->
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
                                        runCatching { nextOpened.bodyStream.close(); nextOpened.onClose() }
                                        completedCleanly = false
                                        break@streamLoop
                                    }
                                    val nextEpoch = mediaSession.applyUpstreamMetadata(
                                        nextUpstreamFull,
                                        nextOpened.supportsRange,
                                        nextOpened.validator
                                    )
                                    if (delivered > 0L && nextEpoch != directEpoch) {
                                        runCatching { nextOpened.bodyStream.close(); nextOpened.onClose() }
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
                                }
                            }
                            if (completedCleanly && initialStatusCode == 200 && expectedSliceBytes == null && resolvedStart == 0L && !isTinyProbe) {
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
                        runCatching { currentUpstream.bodyStream.close(); currentUpstream.onClose() }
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
        onPermitStateChanged: (TransferPriority?) -> Unit
    ): OpenedUpstreamStream {
        val ownerKey = "session:${source.accountHash}:${source.trackId}"
        val initial = opener.open(source.remoteUrl, rangeHeader)
        val hasRefresher = urlRefresherWithFailedUrl != null || urlRefresher != null
        if (initial.statusCode in listOf(403, 404, 410) && hasRefresher) {
            val failedUrl = source.remoteUrl
            runCatching { initial.bodyStream.close(); initial.onClose() }
            // Release transfer permit BEFORE awaiting URL refresh to prevent multi-stream deadlock.
            limiter.release(TransferPriority.URGENT_PLAYBACK)
            onPermitStateChanged(null)
            val refreshed = if (urlRefresherWithFailedUrl != null) {
                urlRefresherWithFailedUrl.invoke(source.trackId, failedUrl)
            } else {
                urlRefresher!!.invoke(source.trackId)
            }
            val regranted = limiter.acquire(TransferPriority.URGENT_PLAYBACK, ownerKey)
            onPermitStateChanged(regranted)
            source.remoteUrl = refreshed
            val reopened = opener.open(refreshed, rangeHeader)
            val resolvedFinal = reopened.finalUrl
            if (reopened.statusCode in 200..299 && !resolvedFinal.isNullOrEmpty() && resolvedFinal != source.remoteUrl) {
                source.remoteUrl = resolvedFinal
                onEdgeUrlResolved?.invoke(source.trackId, resolvedFinal)
            }
            return reopened
        }
        val resolvedFinal = initial.finalUrl
        if (initial.statusCode in 200..299 && !resolvedFinal.isNullOrEmpty() && resolvedFinal != source.remoteUrl) {
            source.remoteUrl = resolvedFinal
            onEdgeUrlResolved?.invoke(source.trackId, resolvedFinal)
        }
        return initial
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
