package com.gosu.cloudtune.core

import android.util.Log
import androidx.media3.common.ParserException
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.HttpDataSource
import com.gosu.cloudtune.media.AlacDecoderException
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.security.cert.CertificateException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Thread-safe in-memory ring-buffer structured diagnostic log (max 200 entries, zero disk state,
 * zero background jobs). Mirrors each sanitized line to [Log].
 *
 * Privacy-by-construction:
 * - Every field is either numeric or strictly validated against controlled token/host regexes.
 * - Raw URIs, query strings, signatures, tokens, account hashes, filenames, and unsanitized
 *   exception messages are NEVER accepted or written to the buffer or logcat.
 */
object CloudTuneDiagLog {
    const val MAX_ENTRIES: Int = 200
    private const val LOG_TAG = "CloudTuneDiag"

    private val SAFE_HOST_REGEX = Regex("^[A-Za-z0-9.-]{1,120}$")
    private val SAFE_EXT_REGEX = Regex("^\\.[a-z0-9]{1,10}$")
    private val SAFE_VERSION_REGEX = Regex("^[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}(?:-[0-9A-Za-z.-]{1,32})?$")
    private val ALLOWED_STAGES: Set<String> = setOf(
        "network",
        "upstream",
        "cache",
        "proxy",
        "prep",
        "playback",
        "auth",
        "update",
        "general"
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
    private val ALLOWED_REASON_CODES: Set<String> = setOf(
        "OFFLINE",
        "RECONNECTED",
        "HANDOFF",
        "SESSION_EXPIRED",
        "CLOUD_ERR",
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
    private val ALAC_REASON_REGEX = Regex("^ALAC_[A-Z_]{1,40}$")
    private val TIME_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneOffset.UTC)

    enum class Level {
        INFO,
        WARN,
        ERROR
    }

    data class Entry(
        val id: Long,
        val timestampMs: Long,
        val level: Level,
        val stage: String,
        val hostCategory: String? = null,
        val redirectCount: Int? = null,
        val httpStatus: Int? = null,
        val errorCodeName: String? = null,
        val reasonCode: String? = null,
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
        return if (candidate in ALLOWED_REASON_CODES ||
            HTTP_REASON_REGEX.matches(candidate) ||
            DATASOURCE_REASON_REGEX.matches(candidate) ||
            ERROR_CODE_NAME_REGEX.matches(candidate) ||
            ALAC_REASON_REGEX.matches(candidate)
        ) {
            candidate
        } else {
            null
        }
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
        while (cur != null && depth < 8) {
            when (cur) {
                is CloudTuneException -> cur.httpStatusCode?.let { return it }
                is HttpDataSource.InvalidResponseCodeException -> return cur.responseCode
            }
            cur = cur.cause
            depth += 1
        }
        return null
    }

    fun isAuthExpiredCause(err: Throwable?): Boolean {
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is CloudTuneException && cur.isSessionExpired) {
                return true
            }
            cur = cur.cause
            depth += 1
        }
        return false
    }

    /**
     * Walks the throwable cause chain (depth <= 8) and returns a controlled, R8-safe reason code.
     * Never depends on obfuscated app class simpleNames and never includes raw exception messages.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun classifyThrowableReason(err: Throwable?): String {
        if (err == null) return "UNKNOWN_ERROR"
        var cur: Throwable? = err
        var depth = 0
        var fallbackIo = false
        while (cur != null && depth < 8) {
            when (cur) {
                is CloudTuneException -> {
                    if (cur.isSessionExpired) return "SESSION_EXPIRED"
                    val code = cur.httpStatusCode
                    if (code != null) return "HTTP_$code"
                    return "CLOUD_ERR"
                }
                is HttpDataSource.CleartextNotPermittedException -> return "CLEARTEXT"
                is HttpDataSource.InvalidResponseCodeException -> return "HTTP_${cur.responseCode}"
                is UnknownServiceException -> return "CLEARTEXT_OR_SERVICE"
                is SSLException, is CertificateException -> return "TLS_ERROR"
                is UnknownHostException -> return "DNS_ERROR"
                is SocketTimeoutException -> return "TIMEOUT"
                is ConnectException -> return "CONNECT_REFUSED"
                is EOFException -> return "PREMATURE_EOF"
                is SocketException -> return "SOCKET_ERROR"
                is InterruptedIOException -> return "IO_INTERRUPTED"
                is FileNotFoundException -> return "FILE_NOT_FOUND"
                is CancellationException -> return "CANCELLED"
                is ParserException -> return "PARSER_ERROR"
                is AlacDecoderException -> return sanitizeReasonCode(cur.reasonCode) ?: "ALAC_DECODER_ERROR"
                is DataSourceException -> return "DATASOURCE_${cur.reason}"
                is IOException -> fallbackIo = true
            }
            cur = cur.cause
            depth += 1
        }
        return if (fallbackIo) "IO_ERROR" else "UNKNOWN_ERROR"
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
        timestampMs: Long = System.currentTimeMillis()
    ): Entry {
        val safeStage = sanitizeStage(stage)
        val safeHost = hostCategoryOverride?.let { sanitizeHostOverride(it) }
            ?: if (hostCategoryOverride == null) categorizeHost(urlForHost) else null
        val safeErrorCode = sanitizeErrorCodeName(errorCodeName)
        val safeReason = sanitizeReasonCode(reasonCode)
        val safeTransport = sanitizeTransport(transport)
        val safeExt = fileExt?.let { raw ->
            val candidate = if (raw.startsWith(".")) raw.lowercase(Locale.ROOT) else safeFileExt("f.$raw")
            candidate?.takeIf { SAFE_EXT_REGEX.matches(it) }
        }
        val safeRedirects = redirectCount?.takeIf { it >= 0 }
        val safeHttp = httpStatus?.takeIf { it in 100..599 }
        val safeAttempt = attempt?.takeIf { it >= 0 }
        val safeEpoch = networkEpoch?.takeIf { it >= 0L }

        val timeText = TIME_FORMATTER.format(Instant.ofEpochMilli(timestampMs))
        val line = buildString(96) {
            append('[').append(timeText).append("] [").append(level.name).append("] stage=").append(safeStage)
            if (safeHost != null) append(" host=").append(safeHost)
            if (safeHttp != null) append(" http=").append(safeHttp)
            if (safeRedirects != null) append(" redirects=").append(safeRedirects)
            if (safeErrorCode != null) append(" code=").append(safeErrorCode)
            if (safeReason != null) append(" reason=").append(safeReason)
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
                hostCategory = safeHost,
                redirectCount = safeRedirects,
                httpStatus = safeHttp,
                errorCodeName = safeErrorCode,
                reasonCode = safeReason,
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
        snapshotEntries: List<Entry> = snapshot()
    ): String {
        val rawVersion = versionName.trim().removePrefix("v")
        val safeVersion = if (SAFE_VERSION_REGEX.matches(rawVersion)) rawVersion else "0.0.0"
        val rawAbi = abi.trim().lowercase(Locale.ROOT)
        val safeAbi = if (rawAbi in ALLOWED_ABIS) rawAbi else "unknown"
        return buildString {
            appendLine("CloudTune Diagnostics")
            appendLine("Version: v$safeVersion ($versionCode)")
            appendLine("Android API: $androidApi | ABI: $safeAbi")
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
