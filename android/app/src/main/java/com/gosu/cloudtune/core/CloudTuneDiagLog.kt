package com.gosu.cloudtune.core

import android.media.MediaCodec
import android.media.MediaDrmException
import android.os.NetworkOnMainThreadException
import android.os.RemoteException
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.decoder.DecoderException
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.drm.DrmSession
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.upstream.Loader
import com.gosu.cloudtune.media.AlacDecoderException
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.security.GeneralSecurityException
import java.security.cert.CertificateException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONException

/**
 * Thread-safe in-memory ring-buffer structured diagnostic log (max 400 entries, zero disk state,
 * zero background jobs). Mirrors each sanitized line to [Log].
 *
 * Privacy-by-construction:
 * - Every field is numeric, checked against a closed allowlist, or limited to a format that rejects free text.
 * - Raw URIs, query strings, signatures, tokens, cookies, account hashes, filenames, obfuscated
 *   app class names, and unsanitized exception messages are NEVER accepted or written to the buffer or logcat.
 */
object CloudTuneDiagLog {
    const val MAX_ENTRIES: Int = 400
    private const val LOG_TAG = "CloudTuneDiag"

    private val SAFE_HOST_REGEX = Regex("^[A-Za-z0-9.-]{1,120}$")
    private val SAFE_EXT_REGEX = Regex("^\\.[a-z0-9]{1,10}$")
    private val SAFE_VERSION_REGEX = Regex("^[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}(?:-[0-9A-Za-z.-]{1,32})?$")
    // stage / op / mode / reason are literals from this code base; the formats only need to reject free text.
    private val WORD_TOKEN_REGEX = Regex("^[a-z]{2,24}(?:_[a-z]{2,24}){0,3}$")
    private val REASON_REGEX = Regex("^[A-Z]{2,24}(?:_-?[A-Z0-9]{1,24}){0,8}$")
    private val EXC_CHAIN_REGEX = run {
        val hop = "[A-Za-z][A-Za-z0-9.]{0,60}(?:Exception|Error)(?:\\((?:E[A-Z0-9]{1,16}|-?[0-9]{1,6})\\))?"
        Regex("^$hop(?:>$hop){0,2}$")
    }
    private val ALLOWED_RENDERERS: Set<String> = setOf(
        "CloudTuneAlacAudioRenderer",
        "MediaCodecAudioRenderer",
        "MediaCodecVideoRenderer",
        "MetadataRenderer",
        "TextRenderer"
    )
    private val ALLOWED_MIMES: Set<String> = setOf(
        "audio/mp4a-latm",
        "audio/alac",
        "audio/flac",
        "audio/mpeg",
        "audio/mpeg-l1",
        "audio/mpeg-l2",
        "audio/raw",
        "audio/opus",
        "audio/vorbis",
        "audio/wav",
        "audio/mp4",
        "audio/aac",
        "audio/ac3",
        "audio/eac3",
        "audio/eac3-joc",
        "audio/ac4",
        "audio/ogg",
        "audio/webm",
        "audio/aiff",
        "audio/x-ape",
        "audio/x-ms-wma",
        "audio/x-wav",
        "audio/vnd.dts",
        "audio/vnd.dts.hd",
        "audio/true-hd",
        "audio/dsf",
        "audio/dff",
        "audio/3gpp",
        "audio/amr-wb",
        "audio/amr-nb",
        "audio/g711-alaw",
        "audio/g711-mlaw",
        "audio/midi",
        "video/avc",
        "video/hevc",
        "video/mp4",
        "video/mp4v-es",
        "video/av01",
        "video/x-vnd.on2.vp8",
        "video/x-vnd.on2.vp9",
        "video/dolby-vision",
        "video/x-matroska",
        "video/webm",
        "video/quicktime",
        "video/mpeg"
    )
    private val ALLOWED_CODEC_PREFIXES: List<String> = listOf(
        "c2.android.",
        "c2.google.",
        "c2.qti.",
        "c2.exynos.",
        "c2.mtk.",
        "OMX.google.",
        "OMX.qcom.",
        "cloudtune."
    )
    private val ALLOWED_CODEC_SEGMENTS: Set<String> = setOf(
        "audio", "video", "decoder", "encoder", "sw", "hw", "secure", "low_latency", "multichannel",
        "aac", "mp3", "flac", "alac", "opus", "vorbis", "raw", "pcm", "wav", "ac3", "eac3", "ac4",
        "dts", "ape", "wma", "amrnb", "amrwb", "g711", "alaw", "mlaw", "xaac", "mpeg", "mpeg2",
        "mpeg4", "mp4", "avc", "h264", "hevc", "h265", "h263", "vp8", "vp9", "av1", "av01", "dolby", "dv"
    )
    private val ALLOWED_HOST_OVERRIDES: Set<String> = setOf(
        "local-stream",
        "loopback",
        "local-file",
        "redacted-host"
    )
    private val ALLOWED_TRANSPORTS: Set<String> = setOf(
        "wired",
        "wifi",
        "cellular",
        "vpn",
        "other",
        "initial",
        "offline"
    )
    private val ALLOWED_ABIS: Set<String> = setOf(
        "arm64-v8a",
        "armeabi-v7a",
        "x86_64",
        "x86",
        "unknown"
    )
    private val PLATFORM_PACKAGES = listOf("java.", "javax.", "android.", "org.json.")
    private val GENERIC_THROWABLES: Set<Class<*>> = setOf(
        Throwable::class.java,
        Exception::class.java,
        RuntimeException::class.java,
        Error::class.java
    )
    private val ERROR_CODE_NAME_REGEX = Regex("^ERROR_CODE_[A-Z0-9_]{1,64}$")
    private val TIME_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    enum class Level {
        INFO,
        WARN,
        ERROR
    }

    enum class ServerState(val token: String) {
        UP("up"),
        CLOSED("closed"),
        DOWN("down")
    }

    data class RuntimeSnapshot(
        val isDebugBuild: Boolean,
        val playbackMode: PlaybackMode,
        val transport: String,
        val networkEpoch: Long,
        val controllerConnected: Boolean,
        val rawPlayerBound: Boolean,
        val serverState: ServerState,
        val recoveryState: PlaybackRecoveryState
    ) {
        fun formatLine(): String {
            val buildTok = if (isDebugBuild) "debug" else "release"
            val modeTok = when (playbackMode) {
                PlaybackMode.STREAM_CACHE -> "stream"
                PlaybackMode.DOWNLOAD_FIRST -> "download_first"
            }
            val netTok = sanitizeTransport(transport) ?: "other"
            val ep = networkEpoch.coerceAtLeast(0L)
            val ctrlTok = if (controllerConnected) "connected" else "disconnected"
            val rawTok = if (rawPlayerBound) "bound" else "unbound"
            return "Runtime: build=$buildTok mode=$modeTok net=$netTok(ep=$ep) ctrl=$ctrlTok raw=$rawTok srv=${serverState.token} rec=${recoveryState.name}"
        }
    }

    data class Entry(
        val id: Long,
        val timestampMs: Long,
        val level: Level,
        val stage: String,
        val op: String? = null,
        val mode: String? = null,
        val hostCategory: String? = null,
        val redirectCount: Int? = null,
        val httpStatus: Int? = null,
        val errorCodeName: String? = null,
        val codeNum: Int? = null,
        val reasonCode: String? = null,
        val exc: String? = null,
        val renderer: String? = null,
        val mime: String? = null,
        val codec: String? = null,
        val durMs: Long? = null,
        val gen: Int? = null,
        val attempt: Int? = null,
        val networkEpoch: Long? = null,
        val transport: String? = null,
        val fileExt: String? = null,
        val formattedLine: String
    )

    private val lock = Any()
    private val entries = ArrayDeque<Entry>(MAX_ENTRIES)
    private var nextEntryId: Long = 1L
    private val listeners = CopyOnWriteArrayList<Pair<UUID, () -> Unit>>()

    fun sanitizeStage(raw: String?): String = raw?.takeIf(WORD_TOKEN_REGEX::matches) ?: "general"

    fun sanitizeOp(raw: String?): String? = raw?.takeIf(WORD_TOKEN_REGEX::matches)

    fun sanitizeMode(raw: String?): String? = raw?.takeIf(WORD_TOKEN_REGEX::matches)

    fun sanitizeRenderer(raw: String?): String? {
        val candidate = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (candidate in ALLOWED_RENDERERS) candidate else null
    }

    fun sanitizeMime(raw: String?): String? {
        val candidate = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
        return if (candidate in ALLOWED_MIMES) candidate else null
    }

    fun sanitizeCodec(raw: String?): String? {
        val candidate = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val prefix = ALLOWED_CODEC_PREFIXES.firstOrNull { candidate.startsWith(it) } ?: return null
        val suffix = candidate.substring(prefix.length)
        if (suffix.isEmpty()) return null
        val segments = suffix.split('.')
        if (segments.isEmpty() || segments.size > 4) return null
        for (seg in segments) {
            if (seg.lowercase(Locale.ROOT) !in ALLOWED_CODEC_SEGMENTS) return null
        }
        return candidate
    }

    fun sanitizeExc(raw: String?): String? = raw?.takeIf(EXC_CHAIN_REGEX::matches)

    fun sanitizeHostOverride(raw: String?): String? {
        val candidate = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
        return if (candidate in ALLOWED_HOST_OVERRIDES) candidate else null
    }

    fun sanitizeErrorCodeName(raw: String?): String? {
        val candidate = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (ERROR_CODE_NAME_REGEX.matches(candidate)) candidate else null
    }

    fun sanitizeReasonCode(raw: String?): String? = raw?.takeIf(REASON_REGEX::matches)

    fun sanitizeTransport(raw: String?): String? {
        val candidate = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
        return if (candidate in ALLOWED_TRANSPORTS) candidate else null
    }

    fun safeFileExt(fileName: String?): String? {
        val trimmed = fileName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val base = trimmed.substringAfterLast('/').substringAfterLast('\\')
        val dot = base.lastIndexOf('.')
        if (dot <= 0 || dot >= base.lastIndex) return null
        val ext = base.substring(dot).lowercase(Locale.ROOT)
        return if (SAFE_EXT_REGEX.matches(ext)) ext else null
    }

    /**
     * Converts any URL/URI into a privacy-safe host category:
     * - `cloudtune://...` -> `"local-stream"` (never leaks accountHash, token, or filename)
     * - loopback hosts (`127.0.0.1`, `localhost`, `::1`) -> `"loopback"`
     * - http/https URLs -> host name ONLY (no userinfo, port, path, query, or fragment)
     */
    fun categorizeHost(rawUrlOrUri: String?): String? {
        val trimmed = rawUrlOrUri?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.startsWith("cloudtune://", ignoreCase = true)) {
            return "local-stream"
        }
        val httpUrl = trimmed.toHttpUrlOrNull()
        val host = if (httpUrl != null) {
            httpUrl.host
        } else {
            val uri = runCatching { URI(trimmed) }.getOrNull()
            if (uri?.scheme.equals("file", ignoreCase = true)) {
                return "local-file"
            }
            uri?.host
        } ?: return null

        val lowerHost = host.trim().trimStart('[').trimEnd(']').lowercase(Locale.US)
        if (lowerHost.isEmpty()) return null
        if (Cloud189Protocol.isLoopbackHost(lowerHost)) {
            return "loopback"
        }
        return if (SAFE_HOST_REGEX.matches(lowerHost)) lowerHost else "redacted-host"
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun extractHttpStatus(err: Throwable?): Int? = err?.causeChain()?.firstNotNullOfOrNull { t ->
        when (t) {
            is CloudTuneException -> t.httpStatusCode
            is HttpDataSource.InvalidResponseCodeException -> t.responseCode.takeIf { it in 100..599 }
            else -> null
        }
    }

    fun isAuthExpiredCause(err: Throwable?): Boolean =
        err?.causeChain().orEmpty().any { it is CloudTuneException && it.isSessionExpired }

    private fun isLoggableErrno(errno: Int): Boolean = errno in -999_999..999_999

    private fun classifyErrnoReason(errno: Int): String = when (val symbol = OsConstants.errnoName(errno)) {
        "ENOSPC" -> symbol
        null -> if (isLoggableErrno(errno)) "ERRNO_$errno" else "ERRNO_OTHER"
        else -> "ERRNO_$symbol"
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun describeSingleThrowable(t: Throwable): String = when (t) {
        is CloudTuneException -> "CloudTuneException"
        is AlacDecoderException -> "AlacDecoderException"
        is ExoPlaybackException -> "ExoPlaybackException"
        is PlaybackException -> "PlaybackException"
        is MediaCodecRenderer.DecoderInitializationException -> "DecoderInitializationException"
        is MediaCodecDecoderException -> "MediaCodecDecoderException"
        is DecoderException -> "DecoderException"
        is AudioSink.InitializationException -> "AudioSinkInitException"
        is AudioSink.WriteException -> "AudioSinkWriteException"
        is AudioSink.ConfigurationException -> "AudioSinkConfigException"
        is AudioProcessor.UnhandledAudioFormatException -> "UnhandledAudioFormatException"
        is HttpDataSource.CleartextNotPermittedException -> "CleartextNotPermittedException"
        is HttpDataSource.InvalidResponseCodeException -> "InvalidResponseCodeException"
        is HttpDataSource.InvalidContentTypeException -> "InvalidContentTypeException"
        is HttpDataSource.HttpDataSourceException -> "HttpDataSourceException"
        is DataSourceException -> "DataSourceException"
        is Loader.UnexpectedLoaderException -> "UnexpectedLoaderException"
        is ParserException -> "ParserException"
        is DrmSession.DrmSessionException -> "DrmSessionException"
        is TimeoutCancellationException -> "TimeoutCancellationException"
        is ErrnoException -> {
            val detail = OsConstants.errnoName(t.errno) ?: t.errno.takeIf(::isLoggableErrno)
            if (detail != null) "ErrnoException($detail)" else "ErrnoException"
        }
        else -> platformExceptionName(t)
    }

    /**
     * R8 renames app and library classes but never platform ones, so anything not listed above is named after
     * its nearest platform ancestor. A bare RuntimeException / Error ancestor says nothing, hence `Other*`.
     */
    private fun platformExceptionName(t: Throwable): String {
        val named = generateSequence<Class<*>>(t.javaClass) { it.superclass }
            .first { cls -> PLATFORM_PACKAGES.any(cls.name::startsWith) }
        return when {
            named === t.javaClass || named !in GENERIC_THROWABLES ->
                named.name.substringAfterLast('.').replace('$', '.')
            t is Error -> "OtherError"
            else -> "OtherException"
        }
    }

    /**
     * Produces a privacy-safe, R8-safe up-to-3-hop exception chain (joined with `>`).
     * Collapses consecutive identical tokens (e.g. coroutine stack-trace recovery clones)
     * so all 3 hops carry distinct diagnostic signal, and never reads `Throwable.message`.
     */
    fun describeExceptionChain(err: Throwable?): String? {
        if (err == null) return null
        val hops = ArrayList<String>(3)
        for (t in err.causeChain()) {
            val token = describeSingleThrowable(t)
            if (hops.lastOrNull() != token) hops.add(token)
            if (hops.size == 3) break
        }
        return hops.joinToString(">")
    }

    /**
     * Walks the cause chain and returns a controlled, R8-safe reason code. Penetrates generic wrappers
     * (`PlaybackException`, `DataSourceException`, `Loader.UnexpectedLoaderException`) to find specific inner
     * causes, falling back to the wrapper code only when no more specific cause exists.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun classifyThrowableReason(err: Throwable?): String {
        val chain = err?.causeChain().orEmpty()
        for (t in chain) {
            when (t) {
                is CloudTuneException -> return sanitizeReasonCode(t.reasonCode)
                    ?: if (t.isSessionExpired) "SESSION_EXPIRED"
                    else t.httpStatusCode?.takeIf { it in 100..599 }?.let { "HTTP_$it" } ?: "CLOUD_ERR"
                is HttpDataSource.CleartextNotPermittedException -> return "CLEARTEXT"
                is HttpDataSource.InvalidResponseCodeException ->
                    if (t.responseCode in 100..599) return "HTTP_${t.responseCode}"
                is AlacDecoderException -> return sanitizeReasonCode(t.reasonCode) ?: "ALAC_DECODE_ERROR"
                is MediaCodecRenderer.DecoderInitializationException -> return "DECODER_INIT"
                is MediaCodecDecoderException, is MediaCodec.CodecException, is DecoderException -> return "DECODER_ERROR"
                is AudioSink.InitializationException,
                is AudioSink.WriteException,
                is AudioSink.ConfigurationException -> return "AUDIO_SINK_ERROR"
                is AudioProcessor.UnhandledAudioFormatException -> return "UNHANDLED_AUDIO_FORMAT"
                is DrmSession.DrmSessionException, is MediaDrmException -> return "DRM_ERROR"
                is UnknownServiceException -> return "CLEARTEXT_OR_SERVICE"
                is SSLException, is CertificateException -> return "TLS_ERROR"
                is UnknownHostException -> return "DNS_ERROR"
                is SocketTimeoutException -> return "TIMEOUT"
                is ConnectException -> return "CONNECT_REFUSED"
                is EOFException -> return "PREMATURE_EOF"
                is SocketException -> return "SOCKET_ERROR"
                is InterruptedIOException -> return "IO_INTERRUPTED"
                is FileNotFoundException -> return "FILE_NOT_FOUND"
                is ErrnoException -> return classifyErrnoReason(t.errno)
                is CancellationException -> return "CANCELLED"
                is ParserException -> return "PARSER_ERROR"
                is URISyntaxException, is MalformedURLException -> return "URI_SYNTAX"
                is JSONException -> return "JSON_PARSE"
                is GeneralSecurityException -> return "CRYPTO_ERROR"
                is RemoteException -> return "BINDER_IPC"
                is NetworkOnMainThreadException -> return "NETWORK_ON_MAIN"
                is IllegalArgumentException -> return "ILLEGAL_ARG"
                is IllegalStateException -> return "ILLEGAL_STATE"
                is SecurityException -> return "SECURITY_ERROR"
                is UnsupportedOperationException -> return "UNSUPPORTED_OP"
                is NullPointerException -> return "NULL_POINTER"
                is IndexOutOfBoundsException -> return "INDEX_BOUNDS"
            }
        }
        val sourceCodes = chain.filterIsInstance<DataSourceException>().map { it.reason }
        val playerErrors = chain.filterIsInstance<PlaybackException>()
        return sourceCodes.firstNotNullOfOrNull(::specificIoReason)
            ?: playerErrors.firstNotNullOfOrNull { specificIoReason(it.errorCode) }
            ?: sourceCodes.firstOrNull()?.let { "DATASOURCE_$it" }
            ?: playerErrors.firstNotNullOfOrNull { sanitizeErrorCodeName(it.errorCodeName) }
            ?: if (chain.any { it is IOException }) "IO_ERROR" else "UNKNOWN_ERROR"
    }

    private fun specificIoReason(code: Int): String? = when (code) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "TIMEOUT"
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "FILE_NOT_FOUND"
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> "NO_PERMISSION"
        PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> "CLEARTEXT"
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> "OUT_OF_RANGE"
        PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK -> "RUNTIME_CHECK"
        else -> null
    }

    /** [err] fills in `httpStatus`, `reasonCode` and `exc` where the caller does not pass them explicitly. */
    fun record(
        level: Level,
        stage: String,
        urlForHost: String? = null,
        hostCategoryOverride: String? = null,
        redirectCount: Int? = null,
        httpStatus: Int? = null,
        errorCodeName: String? = null,
        reasonCode: String? = null,
        attempt: Int? = null,
        networkEpoch: Long? = null,
        transport: String? = null,
        fileExt: String? = null,
        op: String? = null,
        mode: String? = null,
        exc: String? = null,
        renderer: String? = null,
        mime: String? = null,
        codec: String? = null,
        durMs: Long? = null,
        gen: Int? = null,
        codeNum: Int? = null,
        timestampMs: Long = System.currentTimeMillis(),
        err: Throwable? = null
    ): Entry {
        val safeStage = sanitizeStage(stage)
        val safeOp = sanitizeOp(op)
        val safeMode = sanitizeMode(mode)
        val safeHost = hostCategoryOverride?.let { sanitizeHostOverride(it) }
            ?: if (hostCategoryOverride == null) categorizeHost(urlForHost) else null
        val safeErrorCode = sanitizeErrorCodeName(errorCodeName)
        val safeReason = sanitizeReasonCode(reasonCode ?: err?.let(::classifyThrowableReason))
        val safeExc = sanitizeExc(exc ?: describeExceptionChain(err))
        val safeRenderer = sanitizeRenderer(renderer)
        val safeMime = sanitizeMime(mime)
        val safeCodec = sanitizeCodec(codec)
        val safeTransport = sanitizeTransport(transport)
        val safeExt = fileExt?.let { raw ->
            val candidate = if (raw.startsWith(".")) raw.lowercase(Locale.ROOT) else safeFileExt("f.$raw")
            candidate?.takeIf { SAFE_EXT_REGEX.matches(it) }
        }
        val safeRedirects = redirectCount?.takeIf { it >= 0 }
        val safeHttp = (httpStatus ?: extractHttpStatus(err))?.takeIf { it in 100..599 }
        val safeAttempt = attempt?.takeIf { it >= 0 }
        val safeEpoch = networkEpoch?.takeIf { it >= 0L }
        val safeDurMs = durMs?.takeIf { it >= 0L }
        val safeGen = gen?.takeIf { it >= 0 }

        val timeText = TIME_FORMATTER.format(Instant.ofEpochMilli(timestampMs))
        val line = buildString(144) {
            append('[').append(timeText).append("] [").append(level.name).append("] stage=").append(safeStage)
            if (safeOp != null) append(" op=").append(safeOp)
            if (safeMode != null) append(" mode=").append(safeMode)
            if (safeGen != null) append(" gen=").append(safeGen)
            if (safeHost != null) append(" host=").append(safeHost)
            if (safeHttp != null) append(" http=").append(safeHttp)
            if (safeRedirects != null) append(" redirects=").append(safeRedirects)
            if (safeErrorCode != null) append(" code=").append(safeErrorCode)
            if (codeNum != null) append(" codeNum=").append(codeNum)
            if (safeReason != null) append(" reason=").append(safeReason)
            if (safeExc != null) append(" exc=").append(safeExc)
            if (safeRenderer != null) append(" renderer=").append(safeRenderer)
            if (safeMime != null) append(" mime=").append(safeMime)
            if (safeCodec != null) append(" codec=").append(safeCodec)
            if (safeDurMs != null) append(" durMs=").append(safeDurMs)
            if (safeAttempt != null) append(" attempt=").append(safeAttempt)
            if (safeEpoch != null) append(" epoch=").append(safeEpoch)
            if (safeTransport != null) append(" net=").append(safeTransport)
            if (safeExt != null) append(" ext=").append(safeExt)
        }

        val entry = synchronized(lock) {
            val created = Entry(
                id = nextEntryId++,
                timestampMs = timestampMs,
                level = level,
                stage = safeStage,
                op = safeOp,
                mode = safeMode,
                hostCategory = safeHost,
                redirectCount = safeRedirects,
                httpStatus = safeHttp,
                errorCodeName = safeErrorCode,
                codeNum = codeNum,
                reasonCode = safeReason,
                exc = safeExc,
                renderer = safeRenderer,
                mime = safeMime,
                codec = safeCodec,
                durMs = safeDurMs,
                gen = safeGen,
                attempt = safeAttempt,
                networkEpoch = safeEpoch,
                transport = safeTransport,
                fileExt = safeExt,
                formattedLine = line
            )
            while (entries.size >= MAX_ENTRIES) {
                entries.removeFirst()
            }
            entries.addLast(created)
            created
        }

        runCatching {
            when (level) {
                Level.INFO -> Log.i(LOG_TAG, entry.formattedLine)
                Level.WARN -> Log.w(LOG_TAG, entry.formattedLine)
                Level.ERROR -> Log.e(LOG_TAG, entry.formattedLine)
            }
        }
        notifyListeners()
        return entry
    }

    fun snapshot(): List<Entry> = synchronized(lock) {
        entries.toList()
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
        notifyListeners()
    }

    fun addListener(listener: () -> Unit): UUID {
        val id = UUID.randomUUID()
        listeners.add(id to listener)
        return id
    }

    fun removeListener(id: UUID) {
        listeners.removeAll { it.first == id }
    }

    fun formatExportText(
        versionName: String,
        versionCode: Int,
        androidApi: Int,
        abi: String,
        snapshotEntries: List<Entry> = snapshot(),
        runtimeSnapshot: RuntimeSnapshot? = null
    ): String {
        val rawVersion = versionName.trim().removePrefix("v")
        val safeVersion = if (SAFE_VERSION_REGEX.matches(rawVersion)) rawVersion else "0.0.0"
        val rawAbi = abi.trim().lowercase(Locale.ROOT)
        val safeAbi = if (rawAbi in ALLOWED_ABIS) rawAbi else "unknown"
        return buildString {
            appendLine("CloudTune Diagnostics")
            appendLine("Version: v$safeVersion ($versionCode)")
            appendLine("Android API: $androidApi | ABI: $safeAbi")
            if (runtimeSnapshot != null) {
                appendLine(runtimeSnapshot.formatLine())
            }
            appendLine("Entries: ${snapshotEntries.size}")
            appendLine("---")
            if (snapshotEntries.isEmpty()) {
                append("(暂无诊断日志)")
            } else {
                snapshotEntries.forEachIndexed { idx, entry ->
                    if (idx > 0) append('\n')
                    append(entry.formattedLine)
                }
            }
        }
    }

    private fun notifyListeners() {
        for ((_, listener) in listeners) {
            runCatching { listener() }
        }
    }
}

/** The throwable and its causes, outermost first; bounded and safe against cause cycles. */
internal fun Throwable.causeChain(): List<Throwable> {
    val chain = ArrayList<Throwable>(4)
    var cur: Throwable? = this
    while (cur != null && chain.size < 8 && chain.none { it === cur }) {
        chain.add(cur)
        cur = cur.cause
    }
    return chain
}
