package com.gosu.cloudtune.core

import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

class CloudTuneException(
    message: String,
    val isSessionExpired: Boolean = false,
    val httpStatusCode: Int? = null,
    val reasonCode: String? = null,
    cause: Throwable? = null
) : Exception(message, cause)

object Cloud189Constants {
    const val ROOT_FOLDER_ID = "-11"
    const val ROOT_FOLDER_NAME = "我的云盘"
    const val DEFAULT_ACCOUNT_DISPLAY_NAME = "天翼云盘用户"
    const val WEB_URL = "https://cloud.189.cn"
    const val AUTH_URL = "https://open.e.189.cn"
    const val API_URL = "https://api.cloud.189.cn"
    const val APP_ID = "8025431004"
    const val CLIENT_TYPE = "10020"
    const val RETURN_URL = "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html"
    const val PC_CLIENT = "TELEPC"
    const val VERSION = "6.2"
    const val CHANNEL_ID = "web_cloud.189.cn"
    const val USER_AGENT = "CloudTune/1.0.0"
    const val DESKTOP_BROWSER_USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.6 Safari/605.1.15"
    const val REFERER = "https://cloud.189.cn/"
    const val AUTH_ORIGIN = "https://open.e.189.cn"
    const val AUTH_REFERER = "https://open.e.189.cn/"
}

object Cloud189Protocol {
    data class LoginPageParameters(val lt: String, val paramId: String, val reqId: String)

    data class ParsedSessionPayload(
        val activeSession: ActiveCloudSession,
        val persistedCredential: PersistedRefreshCredential?
    )

    data class AccountIdentity(
        val storageKey: String,
        val displayName: String
    )

    private val httpDateFormatter = DateTimeFormatter
        .ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        .withZone(ZoneOffset.UTC)

    private val httpDateParseFormatters: List<DateTimeFormatter> = listOf(
        DateTimeFormatter.RFC_1123_DATE_TIME,
        DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).withZone(ZoneOffset.UTC),
        DateTimeFormatter.ofPattern("EEEE, dd-MMM-yy HH:mm:ss zzz", Locale.US).withZone(ZoneOffset.UTC),
        DateTimeFormatter.ofPattern("EEE MMM ppd HH:mm:ss yyyy", Locale.US).withZone(ZoneOffset.UTC)
    )

    private val trackNumberPrefixRegexes = listOf(
        Regex("""^\d{1,2}\s*[-.]\s*\d{1,3}(?:\s*[.、\-–—_]\s*|\s+)"""),
        Regex("""^\d{1,3}\s*[.、)]\s*"""),
        Regex("""^\d{1,3}\s*[-–—]\s+"""),
        Regex("""^\d{1,3}\s+[-–—]\s*"""),
        Regex("""^\d{1,3}\s*[._\-–—)]+\s*(?=\D)"""),
        Regex("""^0\d{1,2}(?:\s+|[-_]\s*)""")
    )

    private val qrPollDateFormatter = DateTimeFormatter
        .ofPattern("yyyy-MM-ddHH:mm:ss.SSS", Locale.US)

    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()
    private val HEX_LOWER = "0123456789abcdef".toCharArray()

    private fun encodeHex(bytes: ByteArray, table: CharArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = table[v ushr 4]
            out[i * 2 + 1] = table[v and 0x0F]
        }
        return String(out)
    }

    fun webLoginEntryUrl(timestampMillis: Long = System.currentTimeMillis()): String {
        val encodedReturn = URLEncoder.encode(Cloud189Constants.RETURN_URL, Charsets.UTF_8.name())
        return "${Cloud189Constants.WEB_URL}/api/portal/unifyLoginForPC.action" +
            "?appId=${Cloud189Constants.APP_ID}" +
            "&clientType=${Cloud189Constants.CLIENT_TYPE}" +
            "&returnURL=$encodedReturn" +
            "&timeStamp=$timestampMillis"
    }

    fun isInterceptableWebLoginCallback(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "https" && scheme != "http") return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        val path = uri.path.orEmpty()
        val query = uri.rawQuery.orEmpty()

        if (host == "m.cloud.189.cn" && path.contains("/loginErrorPc/") && query.isNotEmpty()) {
            return true
        }
        if (host == "cloud.189.cn") {
            if (path.contains("unifyLoginForPC.action")) return false
            if (path.contains("udb_login.jsp") || path.contains("callbackUnify.action")) {
                return query.isNotEmpty()
            }
            if (query.contains("paras=") || query.contains("ticket=")) {
                return true
            }
        }
        return false
    }

    fun formatHttpDate(instant: Instant = Instant.now()): String = httpDateFormatter.format(instant)

    fun formatQrPollDate(
        instant: Instant = Instant.now(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String = qrPollDateFormatter.format(ZonedDateTime.ofInstant(instant, zoneId))

    fun computeSignature(
        sessionKey: String,
        sessionSecret: String,
        method: String,
        urlString: String,
        dateHeader: String
    ): Pair<String, String> {
        val uri = URI(urlString)
        val requestUri = uri.path?.takeIf { it.isNotEmpty() }
            ?: throw CloudTuneException("无效的请求地址", reasonCode = "INVALID_MEDIA_URL")
        val payload = "SessionKey=$sessionKey&Operate=$method&RequestURI=$requestUri&Date=$dateHeader"
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(sessionSecret.toByteArray(Charsets.UTF_8), "HmacSHA1"))
        val bytes = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
        val hex = encodeHex(bytes, HEX_UPPER)
        return requestUri to hex
    }

    /** Uses word boundaries (`\blt\b`) so HTML attributes like `alt="二维码登录成功"` never match `lt`. */
    fun extractLoginParameters(html: String): LoginPageParameters {
        fun extract(regex: Regex, label: String): String =
            regex.find(html)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }
                ?: throw CloudTuneException("登录页面中缺少 $label")

        val lt = extract(Regex("""\blt\s*=\s*["']([^"']+)["']"""), "lt")
        val paramId = extract(Regex("""\bparamId\s*=\s*["']([^"']+)["']"""), "paramId")
        val reqId = extract(Regex("""\breqId\s*=\s*["']([^"']+)["']"""), "reqId")
        return LoginPageParameters(lt = lt, paramId = paramId, reqId = reqId)
    }

    fun parseQrPollPayload(body: String, statusCode: Int): QrPollResponse {
        val cleaned = normalizeBody(body)
        if (cleaned.isEmpty()) {
            throw CloudTuneException("二维码轮询返回空响应，HTTP $statusCode")
        }
        val json = runCatching { JSONObject(cleaned) }.getOrElse {
            throw CloudTuneException("二维码轮询返回的不是可解析 JSON，HTTP $statusCode")
        }
        if (!json.has("status")) {
            throw CloudTuneException("二维码轮询缺少 status 字段")
        }
        return when (val status = json.getInt("status")) {
            0 -> {
                val redirect = optNonBlank(json, "redirectUrl")
                    ?: optNonBlank(json, "redirectURL")
                    ?: optNonBlank(json, "toUrl")
                    ?: throw CloudTuneException("二维码登录成功，但没有返回跳转链接")
                QrPollResponse(QrLoginState.AUTHENTICATED, "扫码登录成功", redirectUrl = redirect)
            }
            -106 -> QrPollResponse(QrLoginState.WAITING_SCAN, "二维码已生成，等待手机扫码")
            -11002 -> QrPollResponse(QrLoginState.WAITING_CONFIRM, "手机已扫码，等待你在 App 里确认登录")
            -11001 -> QrPollResponse(QrLoginState.EXPIRED, "二维码已过期，请重新生成")
            else -> throw CloudTuneException("二维码登录失败 (status=$status): ${optNonBlank(json, "msg") ?: "未知错误"}")
        }
    }

    fun parseSessionResponse(
        body: String,
        statusCode: Int,
        fallbackAccessToken: String = "",
        fallbackRefreshToken: String = "",
        fallbackAccountName: String? = null,
        fallbackAccountKey: String? = null,
        appId: String = Cloud189Constants.APP_ID
    ): ParsedSessionPayload {
        val cleaned = normalizeBody(body)
        if (cleaned.isEmpty()) {
            throw CloudTuneException("会话接口返回空响应，HTTP $statusCode")
        }
        if (cleaned.startsWith("<")) {
            val loginName = extractXmlTag("loginName", cleaned)
                ?: extractXmlTag("userAccount", cleaned)
                ?: fallbackAccountName
            val userId = extractXmlTag("userId", cleaned)
            val sessionKey = extractXmlTag("sessionKey", cleaned).orEmpty()
            val sessionSecret = extractXmlTag("sessionSecret", cleaned).orEmpty()
            val active = ActiveCloudSession.createOrNull(
                accessToken = fallbackAccessToken,
                sessionKey = sessionKey,
                sessionSecret = sessionSecret,
                loginName = loginName
            ) ?: throw CloudTuneException("189CloudPC XML 会话初始化失败，sessionKey 为空")
            val explicitLogin = active.loginName?.takeIf { it != Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME }
            val validFallbackKey = fallbackAccountKey?.trim()?.takeIf {
                it.isNotEmpty() && it != Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME
            }
            val storageKey = explicitLogin
                ?: validFallbackKey
                ?: deriveFallbackAccountKey(
                    userId = userId,
                    refreshToken = fallbackRefreshToken,
                    accessToken = active.accessToken,
                    sessionKey = active.sessionKey
                )
            val persisted = PersistedRefreshCredential.createOrNull(
                refreshToken = fallbackRefreshToken,
                accountName = active.loginName,
                accountKey = storageKey,
                accessToken = active.accessToken,
                sessionKey = active.sessionKey,
                sessionSecret = active.sessionSecret,
                appId = appId
            )
            return ParsedSessionPayload(active, persisted)
        }

        extractApiErrorMessage(cleaned)?.let { throw CloudTuneException(it) }
        val json = runCatching { JSONObject(cleaned) }.getOrElse {
            throw CloudTuneException("会话接口返回非预期响应，HTTP $statusCode")
        }
        val accessToken = optNonBlank(json, "accessToken") ?: fallbackAccessToken
        val refreshToken = optNonBlank(json, "refreshToken") ?: fallbackRefreshToken
        val loginName = optNonBlank(json, "loginName")
            ?: optNonBlank(json, "userAccount")
            ?: fallbackAccountName
        val userId = optNonBlank(json, "userId")
        val sessionKey = optNonBlank(json, "sessionKey").orEmpty()
        val sessionSecret = optNonBlank(json, "sessionSecret").orEmpty()

        val active = ActiveCloudSession.createOrNull(
            accessToken = accessToken,
            sessionKey = sessionKey,
            sessionSecret = sessionSecret,
            loginName = loginName
        ) ?: throw CloudTuneException("189CloudPC 会话初始化失败，sessionKey 为空")
        val explicitLogin = active.loginName?.takeIf { it != Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME }
        val validFallbackKey = fallbackAccountKey?.trim()?.takeIf {
            it.isNotEmpty() && it != Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME
        }
        val storageKey = explicitLogin
            ?: validFallbackKey
            ?: deriveFallbackAccountKey(
                userId = userId,
                refreshToken = refreshToken,
                accessToken = active.accessToken,
                sessionKey = active.sessionKey
            )
        val persisted = PersistedRefreshCredential.createOrNull(
            refreshToken = refreshToken,
            accountName = active.loginName,
            accountKey = storageKey,
            accessToken = active.accessToken,
            sessionKey = active.sessionKey,
            sessionSecret = active.sessionSecret,
            appId = appId
        )
        return ParsedSessionPayload(active, persisted)
    }

    fun isTrustedTianyiOrigin(uri: URI): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "https") return false
        val host = uri.host?.lowercase(Locale.US)?.trimEnd('.') ?: return false
        val port = uri.port
        if (port != -1 && port != 443) return false
        return host == "cloud.189.cn" ||
            host.endsWith(".cloud.189.cn") ||
            host == "e.189.cn" ||
            host.endsWith(".e.189.cn")
    }

    fun isSameOrigin(a: URI, b: URI): Boolean {
        val schemeA = a.scheme?.lowercase(Locale.US) ?: return false
        val schemeB = b.scheme?.lowercase(Locale.US) ?: return false
        if (schemeA != schemeB) return false
        val hostA = a.host?.lowercase(Locale.US)?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return false
        val hostB = b.host?.lowercase(Locale.US)?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return false
        if (hostA != hostB) return false
        val portA = if (a.port == -1) defaultPort(schemeA) else a.port
        val portB = if (b.port == -1) defaultPort(schemeB) else b.port
        return portA == portB
    }

    private fun defaultPort(scheme: String): Int = when (scheme) {
        "https" -> 443
        "http" -> 80
        else -> -1
    }

    fun deriveFallbackAccountKey(
        refreshToken: String? = null,
        accessToken: String? = null,
        sessionKey: String
    ): String = deriveFallbackAccountKey(
        userId = null,
        refreshToken = refreshToken,
        accessToken = accessToken,
        sessionKey = sessionKey
    )

    fun deriveFallbackAccountKey(
        userId: String?,
        refreshToken: String? = null,
        accessToken: String? = null,
        sessionKey: String
    ): String {
        val seed = listOf(userId, refreshToken, accessToken, sessionKey)
            .mapNotNull { it?.trim() }
            .firstOrNull { it.isNotEmpty() && it != Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME } ?: sessionKey
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("cloudtune-anon-account:$seed".toByteArray(Charsets.UTF_8))
        val hex = encodeHex(digest, HEX_LOWER)
        return "acct:$hex"
    }

    fun resolveAccountIdentity(
        activeSession: ActiveCloudSession,
        persistedCredential: PersistedRefreshCredential? = null,
        priorAccountKey: String? = null
    ): AccountIdentity {
        val explicitLogin = activeSession.loginName?.trim()?.takeIf { it.isNotEmpty() }
            ?: persistedCredential?.accountName?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitLogin != null && explicitLogin != Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME) {
            return AccountIdentity(storageKey = explicitLogin, displayName = explicitLogin)
        }
        val prior = priorAccountKey?.trim()?.takeIf {
            it.isNotEmpty() && it != Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME
        }
        if (prior != null) {
            return AccountIdentity(storageKey = prior, displayName = Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME)
        }
        val savedKey = persistedCredential?.accountKey?.trim()?.takeIf {
            it.isNotEmpty() && it != Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME
        }
        if (savedKey != null) {
            return AccountIdentity(storageKey = savedKey, displayName = Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME)
        }
        val derived = deriveFallbackAccountKey(
            refreshToken = persistedCredential?.refreshToken,
            accessToken = activeSession.accessToken,
            sessionKey = activeSession.sessionKey
        )
        return AccountIdentity(storageKey = derived, displayName = Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME)
    }

    fun extractApiErrorMessage(body: String): String? {
        val json = runCatching { JSONObject(normalizeBody(body)) }.getOrNull() ?: return null
        if (json.has("res_code") && !json.isNull("res_code")) {
            val raw = json.get("res_code").toString().trim()
            if (raw.isNotEmpty() && raw != "0") {
                return optNonBlank(json, "res_message")
                    ?: optNonBlank(json, "msg")
                    ?: optNonBlank(json, "message")
                    ?: "189Cloud error $raw"
            }
        }
        optNonBlank(json, "errorCode")?.let { code ->
            return optNonBlank(json, "errorMsg") ?: optNonBlank(json, "msg") ?: optNonBlank(json, "message") ?: code
        }
        optNonBlank(json, "code")?.let { code ->
            if (code != "SUCCESS") {
                return optNonBlank(json, "msg") ?: optNonBlank(json, "message") ?: code
            }
        }
        optNonBlank(json, "error")?.let { err ->
            return optNonBlank(json, "message") ?: optNonBlank(json, "msg") ?: err
        }
        if (!json.has("accessToken") && !json.has("uuid") && !json.has("status") &&
            json.has("result") && !json.isNull("result")
        ) {
            val raw = json.get("result").toString().trim()
            if (raw.isNotEmpty() && raw != "0" && !raw.equals("SUCCESS", ignoreCase = true)) {
                return optNonBlank(json, "msg")
                    ?: optNonBlank(json, "message")
                    ?: optNonBlank(json, "res_message")
                    ?: "189Cloud error $raw"
            }
        }
        return null
    }

    fun headerValue(headers: Map<String, String>, name: String): String? {
        headers[name]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val lowerName = name.lowercase(Locale.US)
        for ((k, v) in headers) {
            if (k.lowercase(Locale.US) == lowerName) {
                v.trim().takeIf { it.isNotEmpty() }?.let { return it }
            }
        }
        return null
    }

    fun parseRetryAfterSeconds(headerValue: String?, now: java.util.Date): Double? =
        parseRetryAfterSeconds(headerValue, now.toInstant())

    fun parseRetryAfterSeconds(headerValue: String?, now: Instant = Instant.now()): Double? {
        val raw = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        raw.toDoubleOrNull()?.let { numeric ->
            if (!numeric.isFinite() || numeric < 0.0) return null
            return numeric
        }
        for (formatter in httpDateParseFormatters) {
            val parsedInstant = runCatching {
                ZonedDateTime.parse(raw, formatter).toInstant()
            }.getOrNull()
            if (parsedInstant != null) {
                val deltaSeconds = Duration.between(now, parsedInstant).toMillis().toDouble() / 1000.0
                return deltaSeconds.coerceAtLeast(0.0)
            }
        }
        return null
    }

    fun isLoopbackHost(host: String?): Boolean {
        val cleaned = host?.trim()?.trimStart('[')?.trimEnd(']')?.lowercase(Locale.US).orEmpty()
        return cleaned == "127.0.0.1" || cleaned == "localhost" || cleaned == "::1"
    }

    /**
     * Validates an HTTP header name against OkHttp / RFC 7230 constraints (visible ASCII 0x21..0x7E, non-empty, no ':').
     */
    fun isValidOkHttpHeaderName(name: String): Boolean {
        if (name.isEmpty()) return false
        for (i in name.indices) {
            val c = name[i]
            if (c !in '\u0021'..'\u007e' || c == ':') return false
        }
        return true
    }

    /**
     * Validates an HTTP header value against OkHttp / RFC 7230 constraints (only HTAB `\t` and 0x20..0x7E).
     */
    fun isValidOkHttpHeaderValue(value: String): Boolean {
        for (i in value.indices) {
            val c = value[i]
            if (c != '\t' && c !in '\u0020'..'\u007e') return false
        }
        return true
    }

    private const val MIN_VALID_EXPIRATION_EPOCH_SECONDS: Long = 946_684_800L

    fun normalizeMediaStreamUrl(rawUrl: String): String {
        val cleaned = rawUrl.trim().replace("&amp;", "&")
        if (cleaned.isEmpty()) return cleaned
        if (cleaned.startsWith("//")) {
            val rest = cleaned.substring(2)
            val pathIdx = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val authority = if (pathIdx >= 0) rest.substring(0, pathIdx) else rest
            val suffix = if (pathIdx >= 0) rest.substring(pathIdx) else ""
            val hostPort = authority.substringAfterLast('@')
            val hostOnly = if (hostPort.startsWith("[")) {
                hostPort.substringBefore(']', "").trimStart('[')
            } else {
                hostPort.substringBefore(':')
            }
            if (hostOnly.isEmpty()) return cleaned
            if (isLoopbackHost(hostOnly)) {
                return "http://$authority$suffix"
            }
            val normalizedAuthority = if (
                (!hostPort.startsWith("[") && hostPort.endsWith(":80")) ||
                hostPort.endsWith("]:80")
            ) {
                authority.removeSuffix(":80")
            } else {
                authority
            }
            return "https://$normalizedAuthority$suffix"
        }
        val httpUrl = cleaned.toHttpUrlOrNull()
        if (httpUrl != null) {
            if (httpUrl.scheme == "http" && !isLoopbackHost(httpUrl.host)) {
                val builder = httpUrl.newBuilder().scheme("https")
                if (httpUrl.port == 80) {
                    builder.port(443)
                }
                return builder.build().toString()
            }
            return cleaned
        }
        if (cleaned.regionMatches(0, "http://", 0, 7, ignoreCase = true)) {
            val rest = cleaned.substring(7)
            val pathIdx = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val authority = if (pathIdx >= 0) rest.substring(0, pathIdx) else rest
            val suffix = if (pathIdx >= 0) rest.substring(pathIdx) else ""
            val hostPort = authority.substringAfterLast('@')
            val hostOnly = if (hostPort.startsWith("[")) {
                hostPort.substringBefore(']', "").trimStart('[')
            } else {
                hostPort.substringBefore(':')
            }
            if (!isLoopbackHost(hostOnly)) {
                val normalizedAuthority = if (
                    (!hostPort.startsWith("[") && hostPort.endsWith(":80")) ||
                    hostPort.endsWith("]:80")
                ) {
                    authority.removeSuffix(":80")
                } else {
                    authority
                }
                return "https://$normalizedAuthority$suffix"
            }
        }
        return cleaned
    }

    fun parseLinkExpirationEpochMillis(
        rawUrl: String,
        safetyMarginMillis: Long = 60_000L
    ): Long? {
        val rawQuery = runCatching { URI(rawUrl).rawQuery }.getOrNull()
            ?: rawUrl.substringAfter('?', "").substringBefore('#')
        if (rawQuery.isEmpty()) return null

        var ossExpiresSeconds: Long? = null
        var ossDateRaw: String? = null
        for (pair in rawQuery.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = pair.substring(0, eq).trim().lowercase(Locale.US)
            val rawVal = runCatching {
                java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }.getOrElse { pair.substring(eq + 1) }.trim()
            if (rawVal.isEmpty()) continue

            if (key == "expire" || key == "expires" || key == "expired") {
                val value = rawVal.toLongOrNull()
                if (value != null && value >= MIN_VALID_EXPIRATION_EPOCH_SECONDS) {
                    val millis = if (value > 1_000_000_000_000L) value else value * 1000L
                    return millis - safetyMarginMillis
                }
            } else if (key == "x-oss-expires") {
                val value = rawVal.toLongOrNull()
                if (value != null && value > 0L) {
                    ossExpiresSeconds = value
                }
            } else if (key == "x-oss-date") {
                ossDateRaw = rawVal
            }
        }
        val relSec = ossExpiresSeconds
        val dateStr = ossDateRaw
        if (relSec != null && dateStr != null) {
            val baseMillis = parseOssDateEpochMillis(dateStr)
            if (baseMillis != null) {
                return baseMillis + relSec * 1000L - safetyMarginMillis
            }
        }
        return null
    }

    fun isLinkNearExpiry(
        rawUrl: String,
        nowEpochMillis: Long = System.currentTimeMillis(),
        safetyMarginMillis: Long = 60_000L
    ): Boolean {
        val effectiveExpiry = parseLinkExpirationEpochMillis(rawUrl, safetyMarginMillis) ?: return false
        return nowEpochMillis >= effectiveExpiry
    }

    private fun parseOssDateEpochMillis(raw: String): Long? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length == 16 && trimmed[8] == 'T' && trimmed[15] == 'Z') {
            val year = trimmed.substring(0, 4).toIntOrNull()
            val month = trimmed.substring(4, 6).toIntOrNull()
            val day = trimmed.substring(6, 8).toIntOrNull()
            val hour = trimmed.substring(9, 11).toIntOrNull()
            val minute = trimmed.substring(11, 13).toIntOrNull()
            val second = trimmed.substring(13, 15).toIntOrNull()
            if (year != null && month != null && day != null && hour != null && minute != null && second != null) {
                val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"), Locale.US).apply {
                    isLenient = false
                    clear()
                    set(year, month - 1, day, hour, minute, second)
                }
                return runCatching { cal.timeInMillis }.getOrNull()
            }
        }
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        return runCatching { fmt.parse(trimmed)?.time }.getOrNull()
    }

    fun isInvalidSessionKeyResponse(statusCode: Int, body: String): Boolean {
        @Suppress("UNUSED_PARAMETER")
        val unused = statusCode
        val cleaned = normalizeBody(body)
        if (cleaned.isEmpty()) return false
        if (cleaned.startsWith("{")) {
            val json = runCatching { JSONObject(cleaned) }.getOrNull()
            if (json != null) {
                if (json.optJSONObject("fileListAO") != null || json.has("fileDownloadUrl")) {
                    return false
                }
                val errorFields = listOf(
                    optNonBlank(json, "errorCode"),
                    optNonBlank(json, "code"),
                    optNonBlank(json, "res_message"),
                    optNonBlank(json, "errorMsg"),
                    optNonBlank(json, "msg"),
                    optNonBlank(json, "message"),
                    optNonBlank(json, "error")
                )
                return errorFields.any { field ->
                    field != null && (
                        field.contains("InvalidSessionKey", ignoreCase = true) ||
                            field.contains("userSessionBO is null", ignoreCase = true)
                        )
                }
            }
        }
        return cleaned.contains("InvalidSessionKey", ignoreCase = true) ||
            cleaned.contains("userSessionBO is null", ignoreCase = true)
    }

    fun isInvalidOpenTokenError(bodyOrMessage: String): Boolean {
        val lower = bodyOrMessage.lowercase(Locale.ROOT)
        if (lower.contains("userinvalidopentoken") ||
            lower.contains("invalidaccesstoken") ||
            lower.contains("invalidopentoken") ||
            lower.contains("accesstokenexpired") ||
            lower.contains("opentokenexpired")
        ) {
            return true
        }
        if (lower.contains("accesstoken") && (
                lower.contains("invalid") ||
                    lower.contains("expire") ||
                    lower.contains("失效") ||
                    lower.contains("过期") ||
                    lower.contains("无效")
                )
        ) {
            return true
        }
        return false
    }

    fun cleanedDisplayTitle(fileName: String): String {
        val trimmedInput = fileName.trim()
        if (trimmedInput.isEmpty()) return ""
        val slashIdx = maxOf(trimmedInput.lastIndexOf('/'), trimmedInput.lastIndexOf('\\'))
        val lastComp = if (slashIdx >= 0 && slashIdx < trimmedInput.lastIndex) {
            trimmedInput.substring(slashIdx + 1).trim().ifEmpty { trimmedInput }
        } else {
            trimmedInput
        }
        val dotIdx = lastComp.lastIndexOf('.')
        val withoutExt = if (dotIdx > 0 && dotIdx < lastComp.lastIndex) {
            val ext = lastComp.substring(dotIdx + 1)
            val lowerExt = ext.lowercase(Locale.ROOT)
            val isExt = lowerExt == "3gp" || lowerExt == "3g2" ||
                (ext.length in 2..5 && ext[0].isLetter() && ext[0].code < 128 && ext.all { it.isLetterOrDigit() && it.code < 128 })
            if (isExt) lastComp.substring(0, dotIdx).trim().ifEmpty { lastComp } else lastComp
        } else {
            lastComp
        }

        for (pattern in trackNumberPrefixRegexes) {
            val match = pattern.find(withoutExt)
            if (match != null) {
                val candidate = withoutExt.substring(match.range.last + 1).trim()
                if (candidate.isNotEmpty()) {
                    return candidate
                }
            }
        }
        return withoutExt
    }

    private val SIDECAR_IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
    private val FOLDER_COVER_STEM_PRIORITY = listOf("cover", "folder", "front", "album", "artwork")

    private fun splitStemAndExtension(fileName: String): Pair<String, String>? {
        val trimmed = fileName.trim()
        val dot = trimmed.lastIndexOf('.')
        if (dot <= 0 || dot >= trimmed.lastIndex) return null
        val stem = trimmed.substring(0, dot).trim()
        val extLower = trimmed.substring(dot + 1).trim().lowercase(Locale.ROOT)
        if (stem.isEmpty() || extLower.isEmpty() || extLower.contains('/') || extLower.contains('\\')) {
            return null
        }
        return stem to extLower
    }

    fun associateSidecarFiles(
        audioFiles: List<TrackSummary>,
        otherFiles: List<TrackSummary>
    ): List<TrackSummary> {
        if (audioFiles.isEmpty() || otherFiles.isEmpty()) return audioFiles

        val exactLrcByStem = LinkedHashMap<String, String>()
        val lrcIdsByCleanedStem = LinkedHashMap<String, MutableList<String>>()
        val exactImageByStem = LinkedHashMap<String, String>()

        for (file in otherFiles) {
            val (stem, extLower) = splitStemAndExtension(file.name) ?: continue
            val stemLower = stem.lowercase(Locale.ROOT)
            if (extLower == "lrc") {
                exactLrcByStem.putIfAbsent(stemLower, file.id)
                val cleanedLower = cleanedDisplayTitle(file.name).lowercase(Locale.ROOT)
                if (cleanedLower.isNotEmpty()) {
                    lrcIdsByCleanedStem.getOrPut(cleanedLower) { mutableListOf() }.add(file.id)
                }
            } else if (extLower in SIDECAR_IMAGE_EXTENSIONS) {
                exactImageByStem.putIfAbsent(stemLower, file.id)
            }
        }

        val audioCountByCleanedStem = HashMap<String, Int>(audioFiles.size)
        for (audio in audioFiles) {
            val cleanedLower = cleanedDisplayTitle(audio.name).lowercase(Locale.ROOT)
            if (cleanedLower.isNotEmpty()) {
                audioCountByCleanedStem[cleanedLower] = (audioCountByCleanedStem[cleanedLower] ?: 0) + 1
            }
        }

        val folderCoverId = FOLDER_COVER_STEM_PRIORITY.firstNotNullOfOrNull { exactImageByStem[it] }

        return audioFiles.map { audio ->
            val stemLower = splitStemAndExtension(audio.name)?.first?.lowercase(Locale.ROOT)
                ?: audio.name.trim().lowercase(Locale.ROOT)
            val cleanedLower = cleanedDisplayTitle(audio.name).lowercase(Locale.ROOT)

            val matchedLrcId = exactLrcByStem[stemLower]
                ?: if (cleanedLower.isNotEmpty() && audioCountByCleanedStem[cleanedLower] == 1) {
                    lrcIdsByCleanedStem[cleanedLower]?.singleOrNull()
                } else {
                    null
                }

            val matchedCoverId = exactImageByStem[stemLower] ?: folderCoverId

            if (matchedLrcId == null && matchedCoverId == null) {
                audio
            } else {
                audio.copy(
                    lyricsFileId = matchedLrcId ?: audio.lyricsFileId,
                    coverFileId = matchedCoverId ?: audio.coverFileId
                )
            }
        }
    }

    fun accountBucketHash(accountId: String): String {
        val normalized = accountId.trim().lowercase(Locale.ROOT)
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
        return encodeHex(digest, HEX_LOWER)
    }

    fun sanitizeFileName(raw: String): String {
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (ch in "/\\:*?\"<>|" || ch.isISOControl()) append('_') else append(ch)
            }
        }.trim()
        if (cleaned.isEmpty()) return "track.bin"
        if (cleaned.all { it == '.' }) return "_"
        return cleaned
    }

    private enum class MediaKind {
        AUDIO,
        VIDEO
    }

    private data class MediaFormatSpec(
        val ext: String,
        val kind: MediaKind,
        val mimeType: String,
        val isLossless: Boolean = false
    )

    private val MEDIA_FORMATS_BY_EXT: Map<String, MediaFormatSpec> = listOf(
        MediaFormatSpec("mp3", MediaKind.AUDIO, "audio/mpeg"),
        MediaFormatSpec("flac", MediaKind.AUDIO, "audio/flac", isLossless = true),
        MediaFormatSpec("wav", MediaKind.AUDIO, "audio/wav", isLossless = true),
        MediaFormatSpec("m4a", MediaKind.AUDIO, "audio/mp4"),
        MediaFormatSpec("aac", MediaKind.AUDIO, "audio/aac"),
        MediaFormatSpec("ogg", MediaKind.AUDIO, "audio/ogg"),
        MediaFormatSpec("opus", MediaKind.AUDIO, "audio/opus"),
        MediaFormatSpec("ape", MediaKind.AUDIO, "audio/x-ape", isLossless = true),
        MediaFormatSpec("wma", MediaKind.AUDIO, "audio/x-ms-wma"),
        MediaFormatSpec("alac", MediaKind.AUDIO, "audio/mp4", isLossless = true),
        MediaFormatSpec("aiff", MediaKind.AUDIO, "audio/aiff", isLossless = true),
        MediaFormatSpec("aif", MediaKind.AUDIO, "audio/aiff", isLossless = true),
        MediaFormatSpec("dsf", MediaKind.AUDIO, "audio/dsf", isLossless = true),
        MediaFormatSpec("dff", MediaKind.AUDIO, "audio/dff", isLossless = true),
        MediaFormatSpec("mp4", MediaKind.VIDEO, "video/mp4"),
        MediaFormatSpec("mkv", MediaKind.VIDEO, "video/x-matroska"),
        MediaFormatSpec("mov", MediaKind.VIDEO, "video/quicktime"),
        MediaFormatSpec("avi", MediaKind.VIDEO, "video/x-msvideo"),
        MediaFormatSpec("webm", MediaKind.VIDEO, "video/webm"),
        MediaFormatSpec("m4v", MediaKind.VIDEO, "video/mp4"),
        MediaFormatSpec("wmv", MediaKind.VIDEO, "video/x-ms-wmv"),
        MediaFormatSpec("flv", MediaKind.VIDEO, "video/x-flv"),
        MediaFormatSpec("mpeg", MediaKind.VIDEO, "video/mpeg"),
        MediaFormatSpec("mpg", MediaKind.VIDEO, "video/mpeg")
    ).associateBy { it.ext }

    private fun normalizedExtension(fileName: String): String {
        val trimmed = fileName.trim()
        val dot = trimmed.lastIndexOf('.')
        if (dot < 0 || dot == trimmed.lastIndex) return ""
        return trimmed.substring(dot + 1).trim().lowercase(Locale.ROOT)
    }

    fun fileExtensionUpper(fileName: String): String =
        normalizedExtension(fileName).uppercase(Locale.ROOT)

    fun isAudioFile(name: String): Boolean =
        MEDIA_FORMATS_BY_EXT[normalizedExtension(name)]?.kind == MediaKind.AUDIO

    fun isVideoFile(name: String): Boolean =
        MEDIA_FORMATS_BY_EXT[normalizedExtension(name)]?.kind == MediaKind.VIDEO

    fun isLosslessAudioFile(name: String): Boolean =
        MEDIA_FORMATS_BY_EXT[normalizedExtension(name)]?.isLossless == true

    fun guessMimeType(fileName: String): String =
        MEDIA_FORMATS_BY_EXT[normalizedExtension(fileName)]?.mimeType ?: "application/octet-stream"

    internal fun optNonBlank(json: JSONObject, key: String): String? {
        if (!json.has(key) || json.isNull(key)) return null
        val text = json.opt(key)?.toString()?.trim().orEmpty()
        return text.takeIf { it.isNotEmpty() }
    }

    private fun normalizeBody(raw: String): String =
        raw.trim().removePrefix("\uFEFF").trim()

    private fun extractXmlTag(tag: String, xml: String): String? {
        val regex = Regex("<$tag>\\s*(?:<!\\[CDATA\\[([\\s\\S]*?)]]>|([^<]*))\\s*</$tag>")
        val match = regex.find(xml) ?: return null
        return (match.groupValues.getOrNull(1)?.takeIf { it.isNotEmpty() }
            ?: match.groupValues.getOrNull(2))?.trim()?.takeIf { it.isNotEmpty() }
    }
}
