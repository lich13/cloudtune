package com.gosu.cloudtune.core

import android.media.MediaCodec
import android.media.MediaDrmException
import android.os.DeadObjectException
import android.os.NetworkOnMainThreadException
import android.os.RemoteException
import android.os.TransactionTooLargeException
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
 * - Every field is either numeric or strictly validated against closed allowlists / controlled tokens.
 * - Raw URIs, query strings, signatures, tokens, cookies, account hashes, filenames, obfuscated
 *   app class names, and unsanitized exception messages are NEVER accepted or written to the buffer or logcat.
 */
object CloudTuneDiagLog {
    const val MAX_ENTRIES: Int = 400
    private const val LOG_TAG = "CloudTuneDiag"

    private val SAFE_HOST_REGEX = Regex("^[A-Za-z0-9.-]{1,120}$")
    private val SAFE_EXT_REGEX = Regex("^\\.[a-z0-9]{1,10}$")
    private val SAFE_VERSION_REGEX = Regex("^[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}(?:-[0-9A-Za-z.-]{1,32})?$")
    private val ALLOWED_STAGES: Set<String> = setOf(
        "network",
        "api",
        "upstream",
        "cache",
        "proxy",
        "prep",
        "playback",
        "auth",
        "update",
        "general"
    )
    private val ALLOWED_OPS: Set<String> = setOf(
        "prep_start",
        "prep_queued",
        "prep_handoff",
        "cache_lookup",
        "url_resolve",
        "url_refresh",
        "api_sign",
        "http_send",
        "cookie_sanitize",
        "session_acquire",
        "cache_download",
        "metadata_extract",
        "proxy_register",
        "controller_start",
        "post_start",
        "ds_open",
        "probe",
        "slice_read",
        "version_reset",
        "retry_sched",
        "retry_stop",
        "fallback_stream",
        "fallback_download",
        "wait_network",
        "player_error",
        "ctrl_connect",
        "ctrl_disconnect",
        "uncaught_runtime",
        "index_rebuild",
        "cache_evict",
        "promote_fail"
    )
    private val ALLOWED_MODES: Set<String> = setOf(
        "cached",
        "stream",
        "download_first",
        "stream_fallback",
        "download_fallback"
    )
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
    private val ALLOWED_ERRNO_NAMES: Set<String> = setOf(
        "ENOSPC",
        "EDQUOT",
        "EACCES",
        "EPERM",
        "ENOENT",
        "EROFS",
        "ECONNRESET",
        "ECONNREFUSED",
        "ECONNABORTED",
        "ETIMEDOUT",
        "EPIPE",
        "EHOSTUNREACH",
        "ENETUNREACH",
        "EMFILE",
        "ENFILE",
        "ENOMEM",
        "EIO",
        "EINVAL"
    )
    private val STDLIB_EXCEPTION_MAP: Map<String, String> = mapOf(
        "java.lang.IllegalArgumentException" to "IllegalArgumentException",
        "java.lang.IllegalStateException" to "IllegalStateException",
        "java.lang.SecurityException" to "SecurityException",
        "java.lang.UnsupportedOperationException" to "UnsupportedOperationException",
        "java.lang.NullPointerException" to "NullPointerException",
        "java.lang.IndexOutOfBoundsException" to "IndexOutOfBoundsException",
        "java.lang.ArrayIndexOutOfBoundsException" to "ArrayIndexOutOfBoundsException",
        "java.lang.StringIndexOutOfBoundsException" to "StringIndexOutOfBoundsException",
        "java.lang.ClassCastException" to "ClassCastException",
        "java.lang.NumberFormatException" to "NumberFormatException",
        "java.lang.ArithmeticException" to "ArithmeticException",
        "java.lang.RuntimeException" to "RuntimeException",
        "java.lang.Exception" to "Exception",
        "java.lang.OutOfMemoryError" to "OutOfMemoryError",
        "java.lang.StackOverflowError" to "StackOverflowError",
        "java.lang.LinkageError" to "LinkageError",
        "java.lang.NoClassDefFoundError" to "NoClassDefFoundError",
        "java.lang.NoSuchMethodError" to "NoSuchMethodError",
        "java.lang.UnsatisfiedLinkError" to "UnsatisfiedLinkError",
        "java.lang.AssertionError" to "AssertionError",
        "java.net.URISyntaxException" to "URISyntaxException",
        "java.net.MalformedURLException" to "MalformedURLException",
        "java.net.UnknownHostException" to "UnknownHostException",
        "java.net.SocketTimeoutException" to "SocketTimeoutException",
        "java.net.ConnectException" to "ConnectException",
        "java.net.SocketException" to "SocketException",
        "java.net.BindException" to "BindException",
        "java.net.NoRouteToHostException" to "NoRouteToHostException",
        "java.net.ProtocolException" to "ProtocolException",
        "java.net.UnknownServiceException" to "UnknownServiceException",
        "javax.net.ssl.SSLHandshakeException" to "SSLHandshakeException",
        "javax.net.ssl.SSLPeerUnverifiedException" to "SSLPeerUnverifiedException",
        "javax.net.ssl.SSLProtocolException" to "SSLProtocolException",
        "javax.net.ssl.SSLException" to "SSLException",
        "java.security.cert.CertPathValidatorException" to "CertPathValidatorException",
        "java.security.cert.CertificateExpiredException" to "CertificateExpiredException",
        "java.security.cert.CertificateException" to "CertificateException",
        "java.security.InvalidKeyException" to "InvalidKeyException",
        "java.security.NoSuchAlgorithmException" to "NoSuchAlgorithmException",
        "java.security.GeneralSecurityException" to "GeneralSecurityException",
        "javax.crypto.AEADBadTagException" to "AEADBadTagException",
        "javax.crypto.BadPaddingException" to "BadPaddingException",
        "javax.crypto.IllegalBlockSizeException" to "IllegalBlockSizeException",
        "java.io.EOFException" to "EOFException",
        "java.io.FileNotFoundException" to "FileNotFoundException",
        "java.io.InterruptedIOException" to "InterruptedIOException",
        "java.io.SyncFailedException" to "SyncFailedException",
        "java.io.UnsupportedEncodingException" to "UnsupportedEncodingException",
        "java.io.IOException" to "IOException",
        "java.nio.channels.ClosedChannelException" to "ClosedChannelException",
        "java.nio.channels.ClosedByInterruptException" to "ClosedByInterruptException",
        "java.util.concurrent.TimeoutException" to "TimeoutException",
        "java.util.concurrent.ExecutionException" to "ExecutionException",
        "java.util.concurrent.RejectedExecutionException" to "RejectedExecutionException",
        "java.util.ConcurrentModificationException" to "ConcurrentModificationException",
        "java.util.NoSuchElementException" to "NoSuchElementException",
        "android.content.ActivityNotFoundException" to "ActivityNotFoundException",
        "android.database.SQLException" to "SQLException",
        "android.app.ForegroundServiceStartNotAllowedException" to "ForegroundServiceStartNotAllowedException",
        "android.app.BackgroundServiceStartNotAllowedException" to "BackgroundServiceStartNotAllowedException",
        "android.media.MediaCodec\$CryptoException" to "MediaCodecCryptoException",
        "android.os.NetworkOnMainThreadException" to "NetworkOnMainThreadException"
    )
    private val ALLOWED_EXC_TOKENS: Set<String> = buildSet {
        addAll(STDLIB_EXCEPTION_MAP.values)
        add("CloudTuneException")
        add("AlacDecoderException")
        add("ExoPlaybackException")
        add("PlaybackException")
        add("DecoderInitializationException")
        add("MediaCodecDecoderException")
        add("DecoderException")
        add("AudioSinkInitException")
        add("AudioSinkWriteException")
        add("AudioSinkConfigException")
        add("UnhandledAudioFormatException")
        add("CleartextNotPermittedException")
        add("InvalidResponseCodeException")
        add("InvalidContentTypeException")
        add("HttpDataSourceException")
        add("DataSourceException")
        add("UnexpectedLoaderException")
        add("ParserException")
        add("DrmSessionException")
        add("TimeoutCancellationException")
        add("CancellationException")
        add("ErrnoException")
        add("JSONException")
        add("DeadObjectException")
        add("TransactionTooLargeException")
        add("RemoteException")
        add("MediaCodecException")
        add("MediaDrmException")
        add("OtherException")
        add("OtherError")
    }
    private val ERRNO_INT_REGEX = Regex("^-?[0-9]{1,6}$")
    private val ALLOWED_REASON_CODES: Set<String> = setOf(
        "OFFLINE",
        "RECONNECTED",
        "HANDOFF",
        "SESSION_EXPIRED",
        "CLOUD_ERR",
        "NO_SESSION",
        "EMPTY_DOWNLOAD_URL",
        "INVALID_MEDIA_URL",
        "INVALID_HEADER",
        "SESSION_CHANGED",
        "SERVER_CLOSED",
        "INVALID_API_JSON",
        "REDIRECT_BLOCKED",
        "BAD_CONTENT_RANGE",
        "SIZE_MISMATCH",
        "CLEARTEXT",
        "CLEARTEXT_OR_SERVICE",
        "TLS_ERROR",
        "DNS_ERROR",
        "TIMEOUT",
        "CONNECT_REFUSED",
        "PREMATURE_EOF",
        "SOCKET_ERROR",
        "IO_INTERRUPTED",
        "FILE_NOT_FOUND",
        "NO_PERMISSION",
        "OUT_OF_RANGE",
        "RUNTIME_CHECK",
        "CANCELLED",
        "PARSER_ERROR",
        "IO_ERROR",
        "UNKNOWN_ERROR",
        "ILLEGAL_ARG",
        "ILLEGAL_STATE",
        "SECURITY_ERROR",
        "UNSUPPORTED_OP",
        "NULL_POINTER",
        "INDEX_BOUNDS",
        "URI_SYNTAX",
        "JSON_PARSE",
        "CRYPTO_ERROR",
        "BINDER_IPC",
        "NETWORK_ON_MAIN",
        "ENOSPC",
        "ERRNO_OTHER",
        "DECODER_INIT",
        "DECODER_ERROR",
        "AUDIO_SINK_ERROR",
        "UNHANDLED_AUDIO_FORMAT",
        "DRM_ERROR",
        "STALE_EPOCH",
        "VERSION_RESET",
        "PROMOTE_TIMEOUT",
        "PROMOTE_FAILED",
        "INDEX_CORRUPT",
        "CACHE_CORRUPT",
        "LEASE_INVALID",
        "PROTOCOL_INVALID",
        "CONTROLLER_DISCONNECTED",
        "CONTROLLER_CONNECT_FAILED",
        "UNCAUGHT_RUNTIME",
        "MAX_RETRIES",
        "UNSUPPORTED_CODEC",
        "INVALID_REDIRECT",
        "TOO_MANY_REDIRECTS",
        "INVALID_RELEASE_JSON",
        "UPDATE_AVAILABLE",
        "UP_TO_DATE",
        "QR_START_FAILED",
        "QR_POLL_FAILED",
        "QR_EXPIRED",
        "WEB_LOGIN_FAILED",
        "CREDENTIAL_SAVE_FAILED",
        "ALAC_DECODE_ERROR",
        "ALAC_DECODER_ERROR",
        "ALAC_BITSTREAM_TRUNCATED",
        "ALAC_UNEXPECTED_ERROR",
        "ALAC_CHANNEL_MISMATCH",
        "ALAC_SAMPLE_COUNT_MISMATCH",
        "ALAC_UNSUPPORTED_TAG",
        "ALAC_MISSING_END_TAG",
        "ALAC_DRM_UNSUPPORTED",
        "ALAC_BAD_CONFIG"
    )
    private val ERROR_CODE_NAME_REGEX = Regex("^ERROR_CODE_[A-Z0-9_]{1,64}$")
    private val HTTP_REASON_REGEX = Regex("^(?:UPSTREAM_)?HTTP_[1-5][0-9]{2}$")
    private val DATASOURCE_REASON_REGEX = Regex("^DATASOURCE_-?[0-9]{1,6}$")
    private val ALAC_REASON_REGEX = Regex("^ALAC_[A-Z0-9_]{1,40}$")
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

    fun sanitizeStage(raw: String?): String {
        val candidate = raw?.trim()?.lowercase(Locale.ROOT) ?: return "general"
        return if (candidate in ALLOWED_STAGES) candidate else "general"
    }

    fun sanitizeOp(raw: String?): String? {
        val candidate = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
        return if (candidate in ALLOWED_OPS) candidate else null
    }

    fun sanitizeMode(raw: String?): String? {
        val candidate = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
        return if (candidate in ALLOWED_MODES) candidate else null
    }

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

    fun sanitizeExc(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parts = trimmed.split('>')
        if (parts.isEmpty() || parts.size > 3) return null
        val cleaned = ArrayList<String>(parts.size)
        for (part in parts) {
            val tok = part.trim()
            if (tok in ALLOWED_EXC_TOKENS) {
                cleaned.add(tok)
            } else if (tok.startsWith("ErrnoException(") && tok.endsWith(")")) {
                val inner = tok.substring("ErrnoException(".length, tok.length - 1)
                if (inner in ALLOWED_ERRNO_NAMES || ERRNO_INT_REGEX.matches(inner)) {
                    cleaned.add(tok)
                } else {
                    return null
                }
            } else {
                return null
            }
        }
        return cleaned.joinToString(">")
    }

    fun sanitizeHostOverride(raw: String?): String? {
        val candidate = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
        return if (candidate in ALLOWED_HOST_OVERRIDES) candidate else null
    }

    fun sanitizeErrorCodeName(raw: String?): String? {
        val candidate = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (ERROR_CODE_NAME_REGEX.matches(candidate)) candidate else null
    }

    fun sanitizeReasonCode(raw: String?): String? {
        val candidate = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (candidate in ALLOWED_REASON_CODES ||
            HTTP_REASON_REGEX.matches(candidate) ||
            DATASOURCE_REASON_REGEX.matches(candidate) ||
            ERROR_CODE_NAME_REGEX.matches(candidate) ||
            ALAC_REASON_REGEX.matches(candidate)
        ) {
            return candidate
        }
        if (candidate.startsWith("ERRNO_")) {
            val suffix = candidate.substring("ERRNO_".length)
            if (suffix in ALLOWED_ERRNO_NAMES || ERRNO_INT_REGEX.matches(suffix)) {
                return candidate
            }
        }
        return null
    }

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
    fun extractHttpStatus(err: Throwable?): Int? {
        var cur: Throwable? = err
        var depth = 0
        val visited = ArrayList<Throwable>(8)
        while (cur != null && depth < 8) {
            if (visited.any { it === cur }) break
            visited.add(cur)
            when (cur) {
                is CloudTuneException -> cur.httpStatusCode?.let { return it }
                is HttpDataSource.InvalidResponseCodeException -> if (cur.responseCode in 100..599) return cur.responseCode
            }
            val next = cur.cause
            if (next === cur) break
            cur = next
            depth += 1
        }
        return null
    }

    fun isAuthExpiredCause(err: Throwable?): Boolean {
        var cur: Throwable? = err
        var depth = 0
        val visited = ArrayList<Throwable>(8)
        while (cur != null && depth < 8) {
            if (visited.any { it === cur }) break
            visited.add(cur)
            if (cur is CloudTuneException && cur.isSessionExpired) {
                return true
            }
            val next = cur.cause
            if (next === cur) break
            cur = next
            depth += 1
        }
        return false
    }

    private fun resolveErrnoSymbol(errno: Int): String? {
        if (errno <= 0) return null
        val useOs = OsConstants.ENOSPC != 0
        if (useOs) {
            return when (errno) {
                OsConstants.ENOSPC -> "ENOSPC"
                OsConstants.EDQUOT -> "EDQUOT"
                OsConstants.EACCES -> "EACCES"
                OsConstants.EPERM -> "EPERM"
                OsConstants.ENOENT -> "ENOENT"
                OsConstants.EROFS -> "EROFS"
                OsConstants.ECONNRESET -> "ECONNRESET"
                OsConstants.ECONNREFUSED -> "ECONNREFUSED"
                OsConstants.ECONNABORTED -> "ECONNABORTED"
                OsConstants.ETIMEDOUT -> "ETIMEDOUT"
                OsConstants.EPIPE -> "EPIPE"
                OsConstants.EHOSTUNREACH -> "EHOSTUNREACH"
                OsConstants.ENETUNREACH -> "ENETUNREACH"
                OsConstants.EMFILE -> "EMFILE"
                OsConstants.ENFILE -> "ENFILE"
                OsConstants.ENOMEM -> "ENOMEM"
                OsConstants.EIO -> "EIO"
                OsConstants.EINVAL -> "EINVAL"
                else -> null
            }
        }
        return when (errno) {
            28 -> "ENOSPC"
            122 -> "EDQUOT"
            13 -> "EACCES"
            1 -> "EPERM"
            2 -> "ENOENT"
            30 -> "EROFS"
            104 -> "ECONNRESET"
            111 -> "ECONNREFUSED"
            103 -> "ECONNABORTED"
            110 -> "ETIMEDOUT"
            32 -> "EPIPE"
            113 -> "EHOSTUNREACH"
            101 -> "ENETUNREACH"
            24 -> "EMFILE"
            23 -> "ENFILE"
            12 -> "ENOMEM"
            5 -> "EIO"
            22 -> "EINVAL"
            else -> null
        }
    }

    private fun classifyErrnoReason(errno: Int): String {
        val sym = resolveErrnoSymbol(errno)
        if (sym == "ENOSPC") return "ENOSPC"
        if (sym != null) return "ERRNO_$sym"
        return if (errno in -999_999..999_999) "ERRNO_$errno" else "ERRNO_OTHER"
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun describeSingleThrowable(t: Throwable): String {
        return when (t) {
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
            is CancellationException -> "CancellationException"
            is ErrnoException -> {
                val sym = resolveErrnoSymbol(t.errno)
                when {
                    sym != null -> "ErrnoException($sym)"
                    t.errno in -999_999..999_999 -> "ErrnoException(${t.errno})"
                    else -> "ErrnoException"
                }
            }
            is JSONException -> "JSONException"
            is DeadObjectException -> "DeadObjectException"
            is TransactionTooLargeException -> "TransactionTooLargeException"
            is RemoteException -> "RemoteException"
            is NetworkOnMainThreadException -> "NetworkOnMainThreadException"
            is MediaCodec.CodecException -> "MediaCodecException"
            is MediaDrmException -> "MediaDrmException"
            else -> {
                STDLIB_EXCEPTION_MAP[t.javaClass.name]?.let { return it }
                when (t) {
                    is SSLException -> "SSLException"
                    is CertificateException -> "CertificateException"
                    is GeneralSecurityException -> "GeneralSecurityException"
                    is SocketException -> "SocketException"
                    is InterruptedIOException -> "InterruptedIOException"
                    is IOException -> "IOException"
                    is IllegalArgumentException -> "IllegalArgumentException"
                    is IllegalStateException -> "IllegalStateException"
                    is SecurityException -> "SecurityException"
                    is UnsupportedOperationException -> "UnsupportedOperationException"
                    is NullPointerException -> "NullPointerException"
                    is IndexOutOfBoundsException -> "IndexOutOfBoundsException"
                    is Error -> "OtherError"
                    else -> "OtherException"
                }
            }
        }
    }

    /**
     * Produces a privacy-safe, R8-safe up-to-3-hop exception chain (joined with `>`).
     * Collapses consecutive identical tokens (e.g. coroutine stack-trace recovery clones)
     * so all 3 hops carry distinct diagnostic signal, never relies on obfuscated class
     * simpleNames, and never reads `Throwable.message`.
     */
    fun describeExceptionChain(err: Throwable?): String? {
        if (err == null) return null
        val hops = ArrayList<String>(3)
        val visited = ArrayList<Throwable>(8)
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && hops.size < 3 && depth < 8) {
            if (visited.any { it === cur }) break
            visited.add(cur)
            val tok = describeSingleThrowable(cur)
            if (hops.lastOrNull() != tok) {
                hops.add(tok)
            }
            val next = cur.cause
            if (next === cur) break
            cur = next
            depth += 1
        }
        return if (hops.isEmpty()) null else hops.joinToString(">")
    }

    /**
     * Walks the throwable cause chain (depth <= 8) and returns a controlled, R8-safe reason code.
     * Penetrates generic wrapper exceptions (`PlaybackException`, `HttpDataSourceException`,
     * `DataSourceException`, `Loader.UnexpectedLoaderException`) to find specific inner causes,
     * falling back to the wrapper code only when no more specific cause exists.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun classifyThrowableReason(err: Throwable?): String {
        if (err == null) return "UNKNOWN_ERROR"
        var cur: Throwable? = err
        var depth = 0
        val visited = ArrayList<Throwable>(8)
        var fallbackSpecificDataSourceReason: String? = null
        var fallbackSpecificPlaybackReason: String? = null
        var fallbackDataSourceReason: String? = null
        var fallbackPlaybackReason: String? = null
        var fallbackIo = false
        while (cur != null && depth < 8) {
            if (visited.any { it === cur }) break
            visited.add(cur)
            when (cur) {
                is CloudTuneException -> {
                    cur.reasonCode?.let(::sanitizeReasonCode)?.let { return it }
                    if (cur.isSessionExpired) return "SESSION_EXPIRED"
                    val code = cur.httpStatusCode
                    if (code != null && code in 100..599) return "HTTP_$code"
                    return "CLOUD_ERR"
                }
                is HttpDataSource.CleartextNotPermittedException -> return "CLEARTEXT"
                is HttpDataSource.InvalidResponseCodeException -> {
                    if (cur.responseCode in 100..599) return "HTTP_${cur.responseCode}"
                    if (fallbackDataSourceReason == null) fallbackDataSourceReason = "DATASOURCE_${cur.reason}"
                    fallbackIo = true
                }
                is AlacDecoderException -> return sanitizeReasonCode(cur.reasonCode) ?: "ALAC_DECODE_ERROR"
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
                is ErrnoException -> return classifyErrnoReason(cur.errno)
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
                is PlaybackException -> {
                    val specific = when (cur.errorCode) {
                        PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> "CLEARTEXT"
                        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "FILE_NOT_FOUND"
                        PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> "NO_PERMISSION"
                        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> "OUT_OF_RANGE"
                        PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK -> "RUNTIME_CHECK"
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "TIMEOUT"
                        else -> null
                    }
                    if (specific != null && fallbackSpecificPlaybackReason == null) {
                        fallbackSpecificPlaybackReason = specific
                    } else if (fallbackPlaybackReason == null) {
                        fallbackPlaybackReason = sanitizeErrorCodeName(cur.errorCodeName)
                    }
                }
                is HttpDataSource.HttpDataSourceException -> {
                    val specific = mapSpecificDataSourceReason(cur.reason)
                    if (specific != null && fallbackSpecificDataSourceReason == null) {
                        fallbackSpecificDataSourceReason = specific
                    } else if (fallbackDataSourceReason == null) {
                        fallbackDataSourceReason = "DATASOURCE_${cur.reason}"
                    }
                    fallbackIo = true
                }
                is DataSourceException -> {
                    val specific = mapSpecificDataSourceReason(cur.reason)
                    if (specific != null && fallbackSpecificDataSourceReason == null) {
                        fallbackSpecificDataSourceReason = specific
                    } else if (fallbackDataSourceReason == null) {
                        fallbackDataSourceReason = "DATASOURCE_${cur.reason}"
                    }
                    fallbackIo = true
                }
                is Loader.UnexpectedLoaderException -> fallbackIo = true
                is IOException -> fallbackIo = true
            }
            val next = cur.cause
            if (next === cur) break
            cur = next
            depth += 1
        }
        return fallbackSpecificDataSourceReason
            ?: fallbackSpecificPlaybackReason
            ?: fallbackDataSourceReason
            ?: fallbackPlaybackReason
            ?: if (fallbackIo) "IO_ERROR" else "UNKNOWN_ERROR"
    }

    private fun mapSpecificDataSourceReason(reason: Int): String? = when (reason) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "TIMEOUT"
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "FILE_NOT_FOUND"
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> "NO_PERMISSION"
        PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> "CLEARTEXT"
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> "OUT_OF_RANGE"
        else -> null
    }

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
        timestampMs: Long = System.currentTimeMillis()
    ): Entry {
        val safeStage = sanitizeStage(stage)
        val safeOp = sanitizeOp(op)
        val safeMode = sanitizeMode(mode)
        val safeHost = hostCategoryOverride?.let { sanitizeHostOverride(it) }
            ?: if (hostCategoryOverride == null) categorizeHost(urlForHost) else null
        val safeErrorCode = sanitizeErrorCodeName(errorCodeName)
        val safeReason = sanitizeReasonCode(reasonCode)
        val safeExc = sanitizeExc(exc)
        val safeRenderer = sanitizeRenderer(renderer)
        val safeMime = sanitizeMime(mime)
        val safeCodec = sanitizeCodec(codec)
        val safeTransport = sanitizeTransport(transport)
        val safeExt = fileExt?.let { raw ->
            val candidate = if (raw.startsWith(".")) raw.lowercase(Locale.ROOT) else safeFileExt("f.$raw")
            candidate?.takeIf { SAFE_EXT_REGEX.matches(it) }
        }
        val safeRedirects = redirectCount?.takeIf { it >= 0 }
        val safeHttp = httpStatus?.takeIf { it in 100..599 }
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
