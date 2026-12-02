package com.gosu.cloudtune.core

import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpCookie
import java.net.URI
import java.net.URLEncoder
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.roundToLong
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class CloudHttpResponse(
    val statusCode: Int,
    val headers: Map<String, String>,
    val body: ByteArray
) {
    val text: String get() = body.toString(Charsets.UTF_8)
}

interface CloudHttpTransport {
    suspend fun send(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        formBody: List<Pair<String, String>>? = null
    ): CloudHttpResponse

    fun importCookieHeader(domainUrl: String, cookieHeader: String?)
    fun clearCookies()
}

class OkHttpCloudTransport(
    private val client: OkHttpClient = CloudTuneHttp.apiClient,
    private val getClient: OkHttpClient = if (client === CloudTuneHttp.apiClient) CloudTuneHttp.retryableGetClient else client
) : CloudHttpTransport {
    private val cookieLock = Any()
    private var cookieManager = CookieManager(null, CookiePolicy.ACCEPT_ALL)

    private fun isValidCookiePair(name: String, value: String): Boolean {
        return Cloud189Protocol.isValidOkHttpHeaderName(name) &&
            !name.contains('=') &&
            !name.contains(';') &&
            Cloud189Protocol.isValidOkHttpHeaderValue(value) &&
            !value.contains(';')
    }

    internal fun cookieHeaderFor(uri: URI): String {
        var skippedInvalid = false
        val header = synchronized(cookieLock) {
            val cookies = cookieManager.cookieStore.get(uri)
            val validPairs = ArrayList<String>(cookies.size)
            for (cookie in cookies) {
                val name = cookie.name.orEmpty()
                val value = cookie.value.orEmpty()
                if (isValidCookiePair(name, value)) {
                    validPairs.add("$name=$value")
                } else {
                    skippedInvalid = true
                }
            }
            validPairs.joinToString("; ")
        }
        if (skippedInvalid) {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "api",
                op = "cookie_sanitize",
                urlForHost = uri.toString()
            )
        }
        return header
    }

    override suspend fun send(
        url: String,
        method: String,
        headers: Map<String, String>,
        formBody: List<Pair<String, String>>?
    ): CloudHttpResponse {
        val activeCall = AtomicReference<Call?>(null)
        return runWithImmediateCancelAbort(
            onCancelAbort = {
                activeCall.getAndSet(null)?.let { call ->
                    CloudTuneHttp.unregisterActiveCall(call)
                    runCatching { call.cancel() }
                }
            }
        ) { abortedFlag ->
            withContext(Dispatchers.IO) {
                val initialHttpUrl = url.toHttpUrlOrNull()
                    ?: throw CloudTuneException("无效的请求地址", reasonCode = "INVALID_MEDIA_URL")
                val initialUri = runCatching { initialHttpUrl.toUri() }.getOrElse { err ->
                    throw CloudTuneException("无效的请求地址", reasonCode = "INVALID_MEDIA_URL", cause = err)
                }
                var currentHttpUrl: HttpUrl = initialHttpUrl
                var currentUri: URI = initialUri
                var currentMethod = method
                var currentHeaders = headers.toMap()
                var currentBody = formBody
                var redirects = 0

                while (redirects < 6) {
                    ensureActive()
                    val uri = currentUri
                    val allowCookies = Cloud189Protocol.isSameOrigin(initialUri, uri) ||
                        Cloud189Protocol.isTrustedTianyiOrigin(uri)

                    val reqBuilder = Request.Builder()
                        .url(currentHttpUrl)
                        .header("User-Agent", Cloud189Constants.DESKTOP_BROWSER_USER_AGENT)

                    if (allowCookies) {
                        val cookieValue = cookieHeaderFor(uri)
                        if (cookieValue.isNotEmpty()) {
                            reqBuilder.header("Cookie", cookieValue)
                        }
                    }
                    for ((k, v) in currentHeaders) {
                        if (!Cloud189Protocol.isValidOkHttpHeaderName(k) || !Cloud189Protocol.isValidOkHttpHeaderValue(v)) {
                            throw CloudTuneException("请求头格式无效", reasonCode = "INVALID_HEADER")
                        }
                        reqBuilder.header(k, v)
                    }

                    val requestBody = if (currentBody != null && currentMethod.equals("POST", ignoreCase = true)) {
                        val encoded = currentBody.joinToString("&") { (k, v) ->
                            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
                        }.toByteArray(Charsets.UTF_8)
                        encoded.toRequestBody(FORM_URL_ENCODED_MEDIA_TYPE)
                    } else if (currentMethod.equals("POST", ignoreCase = true) ||
                        currentMethod.equals("PUT", ignoreCase = true) ||
                        currentMethod.equals("PATCH", ignoreCase = true)
                    ) {
                        ByteArray(0).toRequestBody(null)
                    } else {
                        null
                    }
                    reqBuilder.method(currentMethod, requestBody)

                    val isIdempotentRead = (currentMethod.equals("GET", ignoreCase = true) ||
                        currentMethod.equals("HEAD", ignoreCase = true)) && currentBody == null
                    val effectiveClient = if (isIdempotentRead) getClient else client
                    val call = effectiveClient.newCall(reqBuilder.build())
                    val callEpoch = CloudTuneHttp.currentNetworkEpoch
                    CloudTuneHttp.registerActiveCall(call, callEpoch)
                    activeCall.set(call)
                    if (abortedFlag.get() || !isActive) {
                        activeCall.compareAndSet(call, null)
                        CloudTuneHttp.unregisterActiveCall(call)
                        runCatching { call.cancel() }
                        ensureActive()
                    }

                    try {
                        call.execute().use { response ->
                            if (abortedFlag.get() || !isActive) {
                                ensureActive()
                            }
                            val status = response.code
                            if (allowCookies) {
                                synchronized(cookieLock) {
                                    runCatching { cookieManager.put(uri, response.headers.toMultimap()) }
                                }
                            }

                            if (status in REDIRECT_STATUS_CODES) {
                                val location = response.header("Location")?.trim()
                                if (!location.isNullOrBlank()) {
                                    val resolvedHttpUrl = response.request.url.resolve(location)
                                        ?: throw CloudTuneException("无效的请求地址", reasonCode = "INVALID_MEDIA_URL")
                                    val nextUri = runCatching { resolvedHttpUrl.toUri() }.getOrElse { err ->
                                        throw CloudTuneException("无效的请求地址", reasonCode = "INVALID_MEDIA_URL", cause = err)
                                    }
                                    val sameOrigin = Cloud189Protocol.isSameOrigin(initialUri, nextUri) &&
                                        Cloud189Protocol.isSameOrigin(uri, nextUri)
                                    if (!sameOrigin) {
                                        if (!Cloud189Protocol.isTrustedTianyiOrigin(nextUri)) {
                                            throw CloudTuneException("拒绝向非受信域名重定向鉴权请求", reasonCode = "REDIRECT_BLOCKED")
                                        }
                                        if ((status == 307 || status == 308) && currentBody != null) {
                                            throw CloudTuneException("拒绝跨源重定向转发鉴权表单请求", reasonCode = "REDIRECT_BLOCKED")
                                        }
                                        currentHeaders = currentHeaders.filterKeys {
                                            it.lowercase(Locale.US) !in SENSITIVE_REDIRECT_HEADERS
                                        }
                                    }
                                    currentHttpUrl = resolvedHttpUrl
                                    currentUri = nextUri
                                    if (status == 301 || status == 302 || status == 303) {
                                        currentMethod = "GET"
                                        currentBody = null
                                    }
                                    redirects += 1
                                    return@use
                                }
                            }

                            val flatHeaders = LinkedHashMap<String, String>(response.headers.size)
                            for (i in 0 until response.headers.size) {
                                flatHeaders[response.headers.name(i).lowercase(Locale.US)] = response.headers.value(i)
                            }

                            val bytes = if (status in 200..299) {
                                val payloadBytes = response.body?.bytes() ?: ByteArray(0)
                                if (abortedFlag.get() || !isActive) {
                                    ensureActive()
                                }
                                val declaredLength = flatHeaders["content-length"]?.trim()?.toLongOrNull()
                                val contentEncoding = flatHeaders["content-encoding"]?.trim()?.lowercase(Locale.US)
                                if (!currentMethod.equals("HEAD", ignoreCase = true) &&
                                    status != 204 &&
                                    status != 205 &&
                                    declaredLength != null &&
                                    declaredLength > 0L &&
                                    (contentEncoding.isNullOrEmpty() || contentEncoding == "identity") &&
                                    payloadBytes.size.toLong() < declaredLength
                                ) {
                                    throw java.io.IOException("HTTP 响应体提前截断 (${payloadBytes.size}/$declaredLength 字节)")
                                }
                                payloadBytes
                            } else {
                                runCatching { response.body?.bytes() ?: ByteArray(0) }.getOrDefault(ByteArray(0))
                            }

                            if (abortedFlag.get() || !isActive) {
                                ensureActive()
                            }
                            return@withContext CloudHttpResponse(status, flatHeaders, bytes)
                        }
                    } catch (t: Throwable) {
                        if (abortedFlag.get() || !isActive) {
                            ensureActive()
                        }
                        throw t
                    } finally {
                        activeCall.compareAndSet(call, null)
                        CloudTuneHttp.unregisterActiveCall(call)
                    }
                }
                throw CloudTuneException("请求重定向次数过多", reasonCode = "TOO_MANY_REDIRECTS")
            }
        }
    }

    override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {
        if (cookieHeader.isNullOrBlank()) return
        val uri = runCatching { URI(domainUrl) }.getOrNull() ?: return
        val host = uri.host?.lowercase(Locale.US)?.trimEnd('.') ?: return
        val isTianyi = host == "cloud.189.cn" ||
            host.endsWith(".cloud.189.cn") ||
            host == "e.189.cn" ||
            host.endsWith(".e.189.cn")
        val isLoopback = host == "127.0.0.1" || host == "localhost"
        if (!isTianyi && !isLoopback) return

        val targetUris = buildList {
            add(uri)
            if (host == "cloud.189.cn" || host.endsWith(".cloud.189.cn")) {
                runCatching { add(URI(Cloud189Constants.API_URL)) }
                runCatching { add(URI(Cloud189Constants.WEB_URL)) }
            }
        }
        var skippedInvalid = false
        synchronized(cookieLock) {
            for (part in cookieHeader.split(";")) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val name = part.substring(0, eq).trim { it == ' ' || it == '\t' }
                val value = part.substring(eq + 1).trim { it == ' ' || it == '\t' }
                if (name.isEmpty()) continue
                if (!isValidCookiePair(name, value)) {
                    skippedInvalid = true
                    continue
                }
                for (target in targetUris) {
                    val targetHost = target.host ?: continue
                    val added = runCatching {
                        val cookie = HttpCookie(name, value).apply {
                            domain = targetHost
                            path = "/"
                        }
                        cookieManager.cookieStore.add(target, cookie)
                        true
                    }.getOrDefault(false)
                    if (!added) {
                        skippedInvalid = true
                    }
                }
            }
        }
        if (skippedInvalid) {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "api",
                op = "cookie_sanitize",
                urlForHost = domainUrl
            )
        }
    }

    override fun clearCookies() {
        synchronized(cookieLock) {
            cookieManager = CookieManager(null, CookiePolicy.ACCEPT_ALL)
        }
    }

    companion object {
        private val FORM_URL_ENCODED_MEDIA_TYPE = "application/x-www-form-urlencoded; charset=UTF-8".toMediaType()
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val SENSITIVE_REDIRECT_HEADERS = setOf(
            "sessionkey",
            "signature",
            "authorization",
            "cookie",
            "reqid",
            "lt"
        )
    }
}

data class ProgressiveRestoreResult(
    val payload: Cloud189Protocol.ParsedSessionPayload,
    val epoch: Int,
    val initialRootBrowse: FolderBrowsePayload?,
    val tierUsed: Int
)

class Cloud189Client(
    private val transport: CloudHttpTransport = OkHttpCloudTransport(),
    private val sleepMillis: suspend (Long) -> Unit = { delay(it) },
    private val nowEpochMillis: () -> Long = { System.currentTimeMillis() },
    @Volatile var onCredentialRefreshed: (suspend (PersistedRefreshCredential, Int) -> Unit)? = null
) {
    @Volatile
    internal var signatureComputer: (String, String, String, String, String) -> Pair<String, String> =
        Cloud189Protocol::computeSignature
    private data class PendingQrLogin(
        val lt: String,
        val paramId: String,
        val reqId: String,
        val uuid: String,
        val encryUuid: String
    )

    private data class InFlightRenewal(
        val authCycle: Long,
        val failedEpoch: Int,
        val deferred: CompletableDeferred<Unit>
    )

    private data class ResolvedLinkKey(
        val authCycleId: Long,
        val fileId: String
    )

    private data class ResolvedLinkEntry(
        val gatewayUrl: String,
        val edgeUrl: String? = null,
        val effectiveExpiresAtMillis: Long
    ) {
        val preferredUrl: String get() = edgeUrl ?: gatewayUrl
        fun matches(url: String): Boolean = gatewayUrl == url || edgeUrl == url
    }

    private class InFlightLinkResolution(
        val key: ResolvedLinkKey,
        val waiterIds: HashSet<UUID> = HashSet(),
        val deferred: CompletableDeferred<String> = CompletableDeferred()
    ) {
        @Volatile var job: Job? = null
    }

    private val mutex = Mutex()
    private val sessionLock = Any()
    private val singleFlightExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, err ->
        if (err !is CancellationException) {
            runCatching { android.util.Log.w("CloudTuneCore", "Cloud189Client uncaught: ${err.javaClass.simpleName}") }
        }
    }
    private val singleFlightScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + singleFlightExceptionHandler)
    @Volatile var sessionEpoch: Int = 0
        private set
    @Volatile private var authCycleId: Long = 0L
    @Volatile var activeSession: ActiveCloudSession? = null
        private set
    @Volatile var persistedCredential: PersistedRefreshCredential? = null
        private set
    private var pendingQr: PendingQrLogin? = null
    private var inFlightRenewal: InFlightRenewal? = null
    private val resolvedLinks = object : LinkedHashMap<ResolvedLinkKey, ResolvedLinkEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ResolvedLinkKey, ResolvedLinkEntry>?): Boolean {
            return size > 512
        }
    }
    private val inFlightLinkResolutions = HashMap<ResolvedLinkKey, InFlightLinkResolution>()
    @Volatile internal var onBeforeSingleFlightAttachJobForTest: (() -> Unit)? = null
    @Volatile internal var onBeforeSingleFlightStartForTest: (() -> Unit)? = null
    @Volatile internal var singleFlightDispatcherForTest: CoroutineDispatcher? = null
    internal fun cancelSingleFlightChildrenForTest() {
        singleFlightScope.coroutineContext.cancelChildren()
    }
    internal fun inFlightLinkResolutionCountForTest(): Int = synchronized(sessionLock) { inFlightLinkResolutions.size }

    val isAuthenticated: Boolean get() = activeSession != null
    val accountName: String? get() = activeSession?.loginName ?: persistedCredential?.accountName

    private fun clearResolvedLinkStateLocked(): List<InFlightLinkResolution> {
        val toCancel = inFlightLinkResolutions.values.toList()
        inFlightLinkResolutions.clear()
        resolvedLinks.clear()
        return toCancel
    }

    private fun cancelResolvedLinkEntries(entries: List<InFlightLinkResolution>) {
        for (entry in entries) {
            entry.deferred.cancel()
            entry.job?.cancel()
        }
    }

    fun clearSessionImmediate(expectedEpoch: Int? = null) {
        val linksToCancel: List<InFlightLinkResolution>
        val renewalToCancel: InFlightRenewal?
        synchronized(sessionLock) {
            if (expectedEpoch != null && expectedEpoch != sessionEpoch) {
                return
            }
            sessionEpoch += 1
            authCycleId += 1L
            linksToCancel = clearResolvedLinkStateLocked()
            renewalToCancel = inFlightRenewal
            inFlightRenewal = null
            activeSession = null
            persistedCredential = null
            pendingQr = null
            transport.clearCookies()
        }
        cancelResolvedLinkEntries(linksToCancel)
        renewalToCancel?.deferred?.cancel()
    }

    fun invalidateInFlightAuth() {
        val linksToCancel: List<InFlightLinkResolution>
        val renewalToCancel: InFlightRenewal?
        synchronized(sessionLock) {
            sessionEpoch += 1
            authCycleId += 1L
            linksToCancel = clearResolvedLinkStateLocked()
            renewalToCancel = inFlightRenewal
            inFlightRenewal = null
            pendingQr = null
        }
        cancelResolvedLinkEntries(linksToCancel)
        renewalToCancel?.deferred?.cancel()
    }

    fun importWebCookies(domainUrl: String, cookieHeader: String?) {
        transport.importCookieHeader(domainUrl, cookieHeader)
    }

    suspend fun restoreSessionProgressive(
        credential: PersistedRefreshCredential,
        onIntermediateCredentialPersisted: (suspend (PersistedRefreshCredential) -> Unit)? = null
    ): ProgressiveRestoreResult = mutex.withLock {
        val startEpoch = synchronized(sessionLock) { sessionEpoch }
        val appId = credential.appId?.trim()?.takeIf { it.isNotEmpty() } ?: Cloud189Constants.APP_ID
        val hasAccessToken = !credential.accessToken?.trim().isNullOrEmpty()
        val hasRefreshToken = !credential.refreshToken?.trim().isNullOrEmpty()

        // Tier 1: Directly probe root folder page 1 with persisted (sessionKey, sessionSecret)
        val candidateSk = credential.sessionKey?.trim()?.takeIf { it.isNotEmpty() }
        val candidateSs = credential.sessionSecret?.trim()?.takeIf { it.isNotEmpty() }
        if (candidateSk != null && candidateSs != null) {
            val probeResp = sendSignedGetRaw(
                sessionKey = candidateSk,
                sessionSecret = candidateSs,
                path = "/listFiles.action",
                query = listFilesQuery(Cloud189Constants.ROOT_FOLDER_ID, 1)
            )
            if (synchronized(sessionLock) { sessionEpoch != startEpoch }) {
                throw CloudTuneException("登录会话已变更，请重试")
            }
            val probeBody = probeResp.text
            if (Cloud189Protocol.isInvalidSessionKeyResponse(probeResp.statusCode, probeBody)) {
                if (!hasAccessToken && !hasRefreshToken) {
                    throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
                }
            } else {
                if (probeResp.statusCode !in 200..299) {
                    throw CloudTuneException(
                        "恢复云盘会话请求失败 (HTTP ${probeResp.statusCode})",
                        httpStatusCode = probeResp.statusCode
                    )
                }
                Cloud189Protocol.extractApiErrorMessage(probeBody)?.let { throw CloudTuneException(it) }
                val probeJson = runCatching { JSONObject(probeBody) }.getOrElse {
                    throw CloudTuneException("云盘目录响应非有效 JSON")
                }
                val firstAo = probeJson.optJSONObject("fileListAO")
                    ?: throw CloudTuneException("云盘目录响应缺少 fileListAO 字段")
                if (!firstAo.has("count") && !firstAo.has("folderList") && !firstAo.has("fileList")) {
                    throw CloudTuneException("云盘目录 fileListAO 结构无效")
                }

                val active = ActiveCloudSession.createOrNull(
                    accessToken = credential.accessToken.orEmpty(),
                    sessionKey = candidateSk,
                    sessionSecret = candidateSs,
                    loginName = credential.accountName
                ) ?: throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)

                val explicitLogin = active.loginName?.takeIf {
                    it != Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME
                }
                val validFallbackKey = credential.accountKey?.trim()?.takeIf {
                    it.isNotEmpty() && it != Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME
                }
                val storageKey = explicitLogin
                    ?: validFallbackKey
                    ?: Cloud189Protocol.deriveFallbackAccountKey(
                        refreshToken = credential.refreshToken,
                        accessToken = active.accessToken,
                        sessionKey = active.sessionKey
                    )
                val normalizedCred = PersistedRefreshCredential.createOrNull(
                    refreshToken = credential.refreshToken,
                    accountName = active.loginName,
                    accountKey = storageKey,
                    accessToken = credential.accessToken,
                    sessionKey = candidateSk,
                    sessionSecret = candidateSs,
                    appId = appId
                )

                val committedAuthCycle = synchronized(sessionLock) {
                    if (sessionEpoch != startEpoch) {
                        throw CloudTuneException("登录会话已变更，请重试")
                    }
                    sessionEpoch += 1
                    authCycleId += 1L
                    activeSession = active
                    persistedCredential = normalizedCred
                    authCycleId
                }

                val folders = mutableListOf<RemoteFolder>()
                val audioFiles = mutableListOf<TrackSummary>()
                val videoFiles = mutableListOf<TrackSummary>()
                val otherFiles = mutableListOf<TrackSummary>()
                val firstPageItems = appendFileListPage(
                    ao = firstAo,
                    resolvedFolderPath = Cloud189Constants.ROOT_FOLDER_NAME,
                    folders = folders,
                    audioFiles = audioFiles,
                    videoFiles = videoFiles,
                    otherFiles = otherFiles
                )
                val rootBrowse: FolderBrowsePayload? = if (firstPageItems >= 1000) {
                    var pageFetchFailed = false
                    var pageNum = 2
                    while (pageNum <= 200) {
                        try {
                            val nextJson = signedGetJson(
                                path = "/listFiles.action",
                                query = listFilesQuery(Cloud189Constants.ROOT_FOLDER_ID, pageNum)
                            )
                            val nextAo = nextJson.optJSONObject("fileListAO")
                                ?: throw CloudTuneException("云盘目录响应缺少 fileListAO 字段")
                            if (!nextAo.has("count") && !nextAo.has("folderList") && !nextAo.has("fileList")) {
                                throw CloudTuneException("云盘目录 fileListAO 结构无效")
                            }
                            val added = appendFileListPage(
                                ao = nextAo,
                                resolvedFolderPath = Cloud189Constants.ROOT_FOLDER_NAME,
                                folders = folders,
                                audioFiles = audioFiles,
                                videoFiles = videoFiles,
                                otherFiles = otherFiles
                            )
                            if (added < 1000) break
                            pageNum += 1
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            val invalidated = synchronized(sessionLock) {
                                authCycleId != committedAuthCycle || activeSession == null
                            }
                            if (invalidated || (e as? CloudTuneException)?.isSessionExpired == true) {
                                throw e
                            }
                            pageFetchFailed = true
                            break
                        }
                    }
                    if (pageFetchFailed) {
                        null
                    } else {
                        finalizeFolderBrowsePayload(
                            targetId = Cloud189Constants.ROOT_FOLDER_ID,
                            resolvedFolderName = Cloud189Constants.ROOT_FOLDER_NAME,
                            isRoot = true,
                            folders = folders,
                            audioFiles = audioFiles,
                            videoFiles = videoFiles,
                            otherFiles = otherFiles
                        )
                    }
                } else {
                    finalizeFolderBrowsePayload(
                        targetId = Cloud189Constants.ROOT_FOLDER_ID,
                        resolvedFolderName = Cloud189Constants.ROOT_FOLDER_NAME,
                        isRoot = true,
                        folders = folders,
                        audioFiles = audioFiles,
                        videoFiles = videoFiles,
                        otherFiles = otherFiles
                    )
                }
                val (currentActive, currentCred, currentEpoch) = synchronized(sessionLock) {
                    if (authCycleId != committedAuthCycle || activeSession == null) {
                        throw CloudTuneException("登录会话已变更，请重试")
                    }
                    Triple(activeSession!!, persistedCredential ?: normalizedCred, sessionEpoch)
                }
                val parsed = Cloud189Protocol.ParsedSessionPayload(currentActive, currentCred)
                return@withLock ProgressiveRestoreResult(
                    payload = parsed,
                    epoch = currentEpoch,
                    initialRootBrowse = rootBrowse,
                    tierUsed = 1
                )
            }
        }

        // Tier 2: Exchange persisted accessToken via getSessionForPC.action (0 requests to open.e.189.cn)
        val candidateAt = credential.accessToken?.trim()?.takeIf { it.isNotEmpty() }
        if (candidateAt != null) {
            val resp = sendGetSessionByAccessTokenRaw(accessToken = candidateAt, appId = appId)
            if (synchronized(sessionLock) { sessionEpoch != startEpoch }) {
                throw CloudTuneException("登录会话已变更，请重试")
            }
            val body = resp.text
            val apiErr = Cloud189Protocol.extractApiErrorMessage(body)
            val isOpenTokenInvalid = Cloud189Protocol.isInvalidOpenTokenError(body) ||
                (apiErr != null && Cloud189Protocol.isInvalidOpenTokenError(apiErr))
            if (isOpenTokenInvalid) {
                if (!hasRefreshToken) {
                    throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
                }
            } else {
                if (resp.statusCode !in 200..299) {
                    apiErr?.let { throw CloudTuneException(it) }
                    throw CloudTuneException("会话刷新失败 (HTTP ${resp.statusCode})", httpStatusCode = resp.statusCode)
                }
                val parsed = Cloud189Protocol.parseSessionResponse(
                    body = body,
                    statusCode = resp.statusCode,
                    fallbackAccessToken = candidateAt,
                    fallbackRefreshToken = credential.refreshToken.orEmpty(),
                    fallbackAccountName = credential.accountName,
                    fallbackAccountKey = credential.accountKey,
                    appId = appId
                )
                val committedEpoch = synchronized(sessionLock) {
                    if (sessionEpoch != startEpoch) {
                        throw CloudTuneException("登录会话已变更，请重试")
                    }
                    sessionEpoch += 1
                    authCycleId += 1L
                    activeSession = parsed.activeSession
                    persistedCredential = parsed.persistedCredential
                    sessionEpoch
                }
                parsed.persistedCredential?.let { updatedCred ->
                    onIntermediateCredentialPersisted?.invoke(updatedCred)
                    onCredentialRefreshed?.invoke(updatedCred, committedEpoch)
                }
                return@withLock ProgressiveRestoreResult(
                    payload = parsed,
                    epoch = committedEpoch,
                    initialRootBrowse = null,
                    tierUsed = 2
                )
            }
        }

        // Tier 3: Refresh OAuth token via open.e.189.cn (429 Retry-After aware + persist-before-exchange)
        val rt = credential.refreshToken?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
        val (accessToken, nextRefresh) = refreshAccessTokenViaGateway(
            refreshToken = rt,
            appId = appId,
            isStillValid = { synchronized(sessionLock) { sessionEpoch == startEpoch } }
        )
        val intermediateCred = PersistedRefreshCredential.createOrNull(
            refreshToken = nextRefresh,
            accountName = credential.accountName,
            accountKey = credential.accountKey,
            accessToken = accessToken,
            sessionKey = null,
            sessionSecret = null,
            appId = appId
        )
        synchronized(sessionLock) {
            if (sessionEpoch != startEpoch) {
                throw CloudTuneException("登录会话已变更，请重试")
            }
            if (intermediateCred != null) {
                persistedCredential = intermediateCred
            }
        }
        if (intermediateCred != null) {
            onIntermediateCredentialPersisted?.invoke(intermediateCred)
            onCredentialRefreshed?.invoke(intermediateCred, startEpoch)
        }
        if (synchronized(sessionLock) { sessionEpoch != startEpoch }) {
            throw CloudTuneException("登录会话已变更，请重试")
        }

        val parsed = exchangeAccessTokenUnlocked(
            accessToken = accessToken,
            fallbackRefreshToken = nextRefresh,
            fallbackAccountName = credential.accountName,
            fallbackAccountKey = credential.accountKey,
            appId = appId
        )
        val committedEpoch = synchronized(sessionLock) {
            if (sessionEpoch != startEpoch) {
                throw CloudTuneException("登录会话已变更，请重试")
            }
            sessionEpoch += 1
            authCycleId += 1L
            activeSession = parsed.activeSession
            persistedCredential = parsed.persistedCredential
            sessionEpoch
        }
        parsed.persistedCredential?.let { finalCred ->
            onCredentialRefreshed?.invoke(finalCred, committedEpoch)
        }
        ProgressiveRestoreResult(
            payload = parsed,
            epoch = committedEpoch,
            initialRootBrowse = null,
            tierUsed = 3
        )
    }

    suspend fun startQrLogin(): QrLoginStart = mutex.withLock {
        val startEpoch = synchronized(sessionLock) { sessionEpoch }
        val initResp = transport.send(
            url = Cloud189Protocol.webLoginEntryUrl(),
            method = "GET",
            headers = mapOf("Referer" to Cloud189Constants.REFERER)
        )
        if (synchronized(sessionLock) { sessionEpoch != startEpoch }) {
            throw CloudTuneException("登录会话已变更")
        }
        if (initResp.statusCode !in 200..299) {
            throw CloudTuneException("获取扫码登录页失败 (HTTP ${initResp.statusCode})", httpStatusCode = initResp.statusCode)
        }
        val params = Cloud189Protocol.extractLoginParameters(initResp.text)

        val uuidResp = transport.send(
            url = "${Cloud189Constants.AUTH_URL}/api/logbox/oauth2/getUUID.do",
            method = "POST",
            headers = mapOf(
                "Accept" to "application/json;charset=UTF-8",
                "Referer" to Cloud189Constants.AUTH_URL
            ),
            formBody = listOf("appId" to Cloud189Constants.APP_ID)
        )
        val nonSuccessUuidStatus = uuidResp.statusCode.takeIf { it !in 200..299 }
        Cloud189Protocol.extractApiErrorMessage(uuidResp.text)?.let {
            throw CloudTuneException(it, httpStatusCode = nonSuccessUuidStatus)
        }
        if (uuidResp.statusCode !in 200..299) {
            throw CloudTuneException("二维码初始化失败 (HTTP ${uuidResp.statusCode})", httpStatusCode = uuidResp.statusCode)
        }
        val json = JSONObject(uuidResp.text)
        val uuid = Cloud189Protocol.optNonBlank(json, "uuid") ?: throw CloudTuneException("缺少二维码 uuid")
        val encryUuid = Cloud189Protocol.optNonBlank(json, "encryuuid") ?: throw CloudTuneException("缺少 encryuuid")

        synchronized(sessionLock) {
            if (sessionEpoch != startEpoch) {
                throw CloudTuneException("登录会话已变更")
            }
            pendingQr = PendingQrLogin(params.lt, params.paramId, params.reqId, uuid, encryUuid)
        }
        QrLoginStart(qrContent = uuid, message = "请使用天翼云盘 App 扫码，并在手机端确认登录")
    }

    suspend fun pollQrLoginWithEpoch(): Pair<QrPollResponse, Int?> = mutex.withLock {
        val (pending, startEpoch) = synchronized(sessionLock) {
            (pendingQr ?: throw CloudTuneException("请先生成二维码，再轮询登录状态")) to sessionEpoch
        }
        val resp = transport.send(
            url = "${Cloud189Constants.AUTH_URL}/api/logbox/oauth2/qrcodeLoginState.do",
            method = "POST",
            headers = mapOf(
                "Accept" to "application/json;charset=UTF-8",
                "Referer" to Cloud189Constants.AUTH_URL,
                "Reqid" to pending.reqId,
                "lt" to pending.lt
            ),
            formBody = listOf(
                "appId" to Cloud189Constants.APP_ID,
                "clientType" to Cloud189Constants.CLIENT_TYPE,
                "returnUrl" to Cloud189Constants.RETURN_URL,
                "paramId" to pending.paramId,
                "uuid" to pending.uuid,
                "encryuuid" to pending.encryUuid,
                "date" to Cloud189Protocol.formatQrPollDate(),
                "timeStamp" to System.currentTimeMillis().toString()
            )
        )
        if (synchronized(sessionLock) { sessionEpoch != startEpoch }) {
            throw CloudTuneException("登录会话已变更")
        }
        if (resp.statusCode !in 200..299) {
            throw CloudTuneException("二维码轮询请求失败 (HTTP ${resp.statusCode})", httpStatusCode = resp.statusCode)
        }
        val parsed = Cloud189Protocol.parseQrPollPayload(resp.text, resp.statusCode)
        when (parsed.state) {
            QrLoginState.AUTHENTICATED -> {
                val redirect = parsed.redirectUrl ?: throw CloudTuneException("缺少扫码跳转链接")
                val (sessionResult, committedEpoch) = exchangeRedirectUnlocked(redirect, startEpoch)
                synchronized(sessionLock) {
                    if (pendingQr === pending) {
                        pendingQr = null
                    }
                }
                parsed.copy(accountName = sessionResult.activeSession.loginName) to committedEpoch
            }
            QrLoginState.EXPIRED -> {
                synchronized(sessionLock) {
                    if (pendingQr === pending) {
                        pendingQr = null
                    }
                }
                parsed to null
            }
            QrLoginState.WAITING_SCAN, QrLoginState.WAITING_CONFIRM -> parsed to null
        }
    }

    suspend fun exchangeRedirectForSessionWithEpoch(
        redirectUrl: String
    ): Pair<Cloud189Protocol.ParsedSessionPayload, Int> = mutex.withLock {
        val startEpoch = synchronized(sessionLock) { sessionEpoch }
        exchangeRedirectUnlocked(redirectUrl, startEpoch)
    }

    suspend fun listRemoteFolder(
        folderId: String?,
        folderName: String? = null,
        folderPath: String? = null
    ): FolderBrowsePayload {
        val isRoot = folderId == null || folderId == Cloud189Constants.ROOT_FOLDER_ID
        val targetId = folderId ?: Cloud189Constants.ROOT_FOLDER_ID
        val resolvedFolderName: String
        val resolvedFolderPath: String
        if (isRoot) {
            resolvedFolderName = Cloud189Constants.ROOT_FOLDER_NAME
            resolvedFolderPath = Cloud189Constants.ROOT_FOLDER_NAME
        } else {
            val trimmedName = folderName?.trim()?.takeIf { it.isNotEmpty() }
            val trimmedPath = folderPath?.trim()?.takeIf { it.isNotEmpty() }
            val leafFromPath = trimmedPath?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }
            resolvedFolderName = trimmedName ?: leafFromPath ?: targetId
            resolvedFolderPath = trimmedPath ?: resolvedFolderName
        }

        val folders = mutableListOf<RemoteFolder>()
        val audioFiles = mutableListOf<TrackSummary>()
        val videoFiles = mutableListOf<TrackSummary>()
        val otherFiles = mutableListOf<TrackSummary>()

        var pageNum = 1
        while (pageNum <= 200) {
            val json = signedGetJson(
                path = "/listFiles.action",
                query = listFilesQuery(targetId, pageNum)
            )
            val ao = json.optJSONObject("fileListAO")
                ?: throw CloudTuneException("云盘目录响应缺少 fileListAO 字段")
            if (!ao.has("count") && !ao.has("folderList") && !ao.has("fileList")) {
                throw CloudTuneException("云盘目录 fileListAO 结构无效")
            }
            val added = appendFileListPage(
                ao = ao,
                resolvedFolderPath = resolvedFolderPath,
                folders = folders,
                audioFiles = audioFiles,
                videoFiles = videoFiles,
                otherFiles = otherFiles
            )
            if (added < 1000) break
            pageNum += 1
        }

        return finalizeFolderBrowsePayload(
            targetId = targetId,
            resolvedFolderName = resolvedFolderName,
            isRoot = isRoot,
            folders = folders,
            audioFiles = audioFiles,
            videoFiles = videoFiles,
            otherFiles = otherFiles
        )
    }

    suspend fun scanMusicLibrary(folderId: String, folderName: String): List<TrackSummary> =
        scanRecursive(folderId, folderName, audioOnly = true)

    suspend fun scanAllFiles(folderId: String, folderName: String): List<TrackSummary> =
        scanRecursive(folderId, folderName, audioOnly = false)

    suspend fun resolveDownloadUrl(fileId: String): String {
        val key: ResolvedLinkKey
        synchronized(sessionLock) {
            if (activeSession == null) {
                throw CloudTuneException("请先登录天翼云盘")
            }
            key = ResolvedLinkKey(authCycleId = authCycleId, fileId = fileId)
            val now = nowEpochMillis()
            val cached = resolvedLinks[key]
            if (cached != null && cached.effectiveExpiresAtMillis > now) {
                return cached.preferredUrl
            }
        }
        return fetchDownloadUrlSingleFlight(key)
    }

    suspend fun refreshDownloadUrl(fileId: String, failedUrl: String? = null): String {
        val key: ResolvedLinkKey
        synchronized(sessionLock) {
            if (activeSession == null) {
                throw CloudTuneException("请先登录天翼云盘")
            }
            key = ResolvedLinkKey(authCycleId = authCycleId, fileId = fileId)
            val now = nowEpochMillis()
            val cached = resolvedLinks[key]
            if (cached != null && cached.effectiveExpiresAtMillis > now) {
                if (!failedUrl.isNullOrEmpty() && !cached.matches(failedUrl)) {
                    return cached.preferredUrl
                }
                resolvedLinks.remove(key)
            }
        }
        return fetchDownloadUrlSingleFlight(key)
    }

    fun invalidateAllEdgeUrls() {
        synchronized(sessionLock) {
            val iter = resolvedLinks.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val v = entry.value
                if (v.edgeUrl != null) {
                    if (v.gatewayUrl == v.edgeUrl) {
                        iter.remove()
                    } else {
                        entry.setValue(v.copy(edgeUrl = null))
                    }
                }
            }
        }
    }

    fun recordResolvedEdgeUrl(fileId: String, finalUrl: String) {
        val normalized = Cloud189Protocol.normalizeMediaStreamUrl(finalUrl)
        if (normalized.isEmpty() || normalized.toHttpUrlOrNull() == null) return
        synchronized(sessionLock) {
            if (activeSession == null) return
            val key = ResolvedLinkKey(authCycleId = authCycleId, fileId = fileId)
            val activeRefresh = inFlightLinkResolutions[key]
            if (activeRefresh != null && activeRefresh.deferred.isActive) return
            val now = nowEpochMillis()
            val expiry = Cloud189Protocol.parseLinkExpirationEpochMillis(normalized) ?: (now + 300_000L)
            if (expiry <= now) return
            val existing = resolvedLinks[key]
            resolvedLinks[key] = if (existing != null) {
                existing.copy(edgeUrl = normalized, effectiveExpiresAtMillis = expiry)
            } else {
                ResolvedLinkEntry(gatewayUrl = normalized, edgeUrl = normalized, effectiveExpiresAtMillis = expiry)
            }
        }
    }

    private fun detachSingleFlightWaiter(
        key: ResolvedLinkKey,
        entry: InFlightLinkResolution,
        waiterId: UUID
    ) {
        var jobToCancel: Job? = null
        var cancelDeferred = false
        synchronized(sessionLock) {
            if (entry.waiterIds.remove(waiterId) && entry.waiterIds.isEmpty()) {
                if (inFlightLinkResolutions[key] === entry) {
                    inFlightLinkResolutions.remove(key)
                }
                jobToCancel = entry.job
                cancelDeferred = true
            }
        }
        if (cancelDeferred) {
            entry.deferred.cancel()
        }
        jobToCancel?.cancel()
    }

    private suspend fun fetchDownloadUrlSingleFlight(key: ResolvedLinkKey): String {
        val callerContext = currentCoroutineContext()
        callerContext.ensureActive()
        val waiterId = UUID.randomUUID()
        val entry: InFlightLinkResolution
        val shouldLaunch: Boolean
        synchronized(sessionLock) {
            if (authCycleId != key.authCycleId || activeSession == null) {
                throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
            }
            val current = inFlightLinkResolutions[key]
            if (current != null && current.deferred.isActive) {
                current.waiterIds.add(waiterId)
                entry = current
                shouldLaunch = false
            } else {
                val created = InFlightLinkResolution(key = key)
                created.waiterIds.add(waiterId)
                inFlightLinkResolutions[key] = created
                entry = created
                shouldLaunch = true
            }
        }

        // Attach a child Job to observe immediate parent cancellation (Cancelling state) before await().
        // Only detach when callerContext itself is no longer active (ignore callerJob.cancelChildren() on active caller).
        val cancelObserver = callerContext[Job]?.let { Job(it) }
        var cancelHandle: kotlinx.coroutines.DisposableHandle? = null
        var createdJob: Job? = null
        var jobStarted = false
        try {
            cancelHandle = cancelObserver?.invokeOnCompletion { cause ->
                if (cause != null && !callerContext.isActive) {
                    detachSingleFlightWaiter(key, entry, waiterId)
                }
            }
            if (shouldLaunch) {
                val launchedJob = singleFlightScope.launch(
                    context = singleFlightDispatcherForTest ?: EmptyCoroutineContext,
                    start = CoroutineStart.LAZY
                ) {
                    val resolveStartNs = System.nanoTime()
                    try {
                        synchronized(sessionLock) {
                            if (inFlightLinkResolutions[key] !== entry ||
                                entry.waiterIds.isEmpty() ||
                                authCycleId != key.authCycleId ||
                                activeSession == null
                            ) {
                                throw CancellationException("登录会话已变更")
                            }
                        }
                        // Callers (CloudTuneViewModel / MediaCacheSession / TransferEngine) manage unified recovery deadlines;
                        // avoid layered retry multiplication on getFileDownloadUrl.action.
                        val json = signedGetJson(
                            path = "/getFileDownloadUrl.action",
                            query = listOf("fileId" to key.fileId, "dt" to "3", "flag" to "1"),
                            maxTransientRetries = 0
                        )
                        val raw = Cloud189Protocol.optNonBlank(json, "fileDownloadUrl")
                            ?: throw CloudTuneException("没有获取到文件下载地址", reasonCode = "EMPTY_DOWNLOAD_URL")
                        val normalized = Cloud189Protocol.normalizeMediaStreamUrl(raw)
                        if (normalized.toHttpUrlOrNull() == null) {
                            throw CloudTuneException("获取到无效的文件下载地址", reasonCode = "INVALID_MEDIA_URL")
                        }
                        synchronized(sessionLock) {
                            val isOwner = (inFlightLinkResolutions[key] === entry)
                            if (isOwner) {
                                inFlightLinkResolutions.remove(key)
                            }
                            if (authCycleId != key.authCycleId || activeSession == null) {
                                throw CloudTuneException("登录会话已变更，请重试", reasonCode = "SESSION_CHANGED")
                            }
                            if (isOwner) {
                                val now = nowEpochMillis()
                                val expiry = Cloud189Protocol.parseLinkExpirationEpochMillis(normalized)
                                if (expiry != null && expiry > now) {
                                    resolvedLinks[key] = ResolvedLinkEntry(
                                        gatewayUrl = normalized,
                                        edgeUrl = null,
                                        effectiveExpiresAtMillis = expiry
                                    )
                                }
                            }
                        }
                        entry.deferred.complete(normalized)
                    } catch (t: Throwable) {
                        synchronized(sessionLock) {
                            if (inFlightLinkResolutions[key] === entry) {
                                inFlightLinkResolutions.remove(key)
                            }
                        }
                        if (t !is CancellationException) {
                            val durMs = ((System.nanoTime() - resolveStartNs) / 1_000_000L).coerceAtLeast(0L)
                            CloudTuneDiagLog.record(
                                level = CloudTuneDiagLog.Level.WARN,
                                stage = "api",
                                op = "url_resolve",
                                urlForHost = Cloud189Constants.API_URL,
                                httpStatus = CloudTuneDiagLog.extractHttpStatus(t),
                                reasonCode = CloudTuneDiagLog.classifyThrowableReason(t),
                                exc = CloudTuneDiagLog.describeExceptionChain(t),
                                durMs = durMs
                            )
                        }
                        entry.deferred.completeExceptionally(t)
                    }
                }
                createdJob = launchedJob
                launchedJob.invokeOnCompletion { cause ->
                    if (cause != null) {
                        synchronized(sessionLock) {
                            if (inFlightLinkResolutions[key] === entry) {
                                inFlightLinkResolutions.remove(key)
                            }
                        }
                        if (!entry.deferred.isCompleted) {
                            entry.deferred.completeExceptionally(cause)
                        }
                    }
                }
                onBeforeSingleFlightAttachJobForTest?.invoke()
                val shouldStart: Boolean
                synchronized(sessionLock) {
                    entry.job = launchedJob
                    if (!callerContext.isActive) {
                        entry.waiterIds.remove(waiterId)
                    }
                    shouldStart = inFlightLinkResolutions[key] === entry &&
                        authCycleId == key.authCycleId &&
                        activeSession != null &&
                        entry.waiterIds.isNotEmpty() &&
                        entry.deferred.isActive
                    if (!shouldStart && inFlightLinkResolutions[key] === entry) {
                        inFlightLinkResolutions.remove(key)
                    }
                }
                if (shouldStart) {
                    onBeforeSingleFlightStartForTest?.invoke()
                    val stillShouldStart: Boolean
                    synchronized(sessionLock) {
                        if (!callerContext.isActive) {
                            entry.waiterIds.remove(waiterId)
                        }
                        stillShouldStart = inFlightLinkResolutions[key] === entry &&
                            authCycleId == key.authCycleId &&
                            activeSession != null &&
                            entry.waiterIds.isNotEmpty() &&
                            entry.deferred.isActive
                        if (!stillShouldStart && inFlightLinkResolutions[key] === entry) {
                            inFlightLinkResolutions.remove(key)
                        }
                    }
                    if (stillShouldStart) {
                        jobStarted = true
                        if (!launchedJob.start()) {
                            synchronized(sessionLock) {
                                if (inFlightLinkResolutions[key] === entry) {
                                    inFlightLinkResolutions.remove(key)
                                }
                            }
                            if (!entry.deferred.isCompleted) {
                                entry.deferred.cancel()
                            }
                        }
                    } else {
                        entry.deferred.cancel()
                        launchedJob.cancel()
                    }
                } else {
                    entry.deferred.cancel()
                    launchedJob.cancel()
                }
            }

            return try {
                val resolved = entry.deferred.await()
                synchronized(sessionLock) {
                    if (authCycleId != key.authCycleId || activeSession == null) {
                        throw CloudTuneException("登录会话已变更，请重试", reasonCode = "SESSION_CHANGED")
                    }
                }
                resolved
            } catch (ce: CancellationException) {
                detachSingleFlightWaiter(key, entry, waiterId)
                callerContext.ensureActive()
                throw CloudTuneException("登录会话已变更，请重试", isSessionExpired = true)
            }
        } finally {
            if (shouldLaunch && !jobStarted) {
                val unstarted = createdJob
                synchronized(sessionLock) {
                    if (inFlightLinkResolutions[key] === entry) {
                        inFlightLinkResolutions.remove(key)
                    }
                }
                if (!entry.deferred.isCompleted) {
                    entry.deferred.cancel()
                }
                if (unstarted != null && !unstarted.isCompleted) {
                    unstarted.cancel()
                }
            }
            cancelHandle?.dispose()
            cancelObserver?.complete()
        }
    }

    private suspend fun scanRecursive(
        folderId: String,
        folderName: String,
        audioOnly: Boolean
    ): List<TrackSummary> = coroutineScope {
        val scanSemaphore = Semaphore(MAX_SCAN_CONCURRENCY)
        val collected = Collections.synchronizedList(mutableListOf<TrackSummary>())

        suspend fun visitFolder(currId: String, currPath: String) {
            val leafName = currPath.substringAfterLast('/')
            val listing = scanSemaphore.withPermit {
                listRemoteFolder(folderId = currId, folderName = leafName, folderPath = currPath)
            }
            val files = if (audioOnly) {
                listing.audioFiles
            } else {
                listing.audioFiles + listing.videoFiles + listing.otherFiles
            }
            if (files.isNotEmpty()) {
                synchronized(collected) {
                    for (item in files) {
                        collected += item.copy(folderPath = currPath)
                    }
                }
            }
            if (listing.folders.isNotEmpty()) {
                coroutineScope {
                    listing.folders.map { sub ->
                        async {
                            visitFolder(sub.id, "$currPath/${sub.name}")
                        }
                    }.awaitAll()
                }
            }
        }

        visitFolder(folderId, folderName)
        collected.sortedWith(
            compareBy<TrackSummary> { "${it.folderPath}/${it.name}".lowercase(Locale.ROOT) }
                .thenBy { "${it.folderPath}/${it.name}" }
                .thenBy { it.id }
        )
    }

    private suspend fun exchangeRedirectUnlocked(
        redirectUrl: String,
        expectedEpoch: Int
    ): Pair<Cloud189Protocol.ParsedSessionPayload, Int> {
        val query = buildQuery(clientSuffix() + ("redirectURL" to redirectUrl))
        val resp = transport.send(
            url = "${Cloud189Constants.API_URL}/getSessionForPC.action?$query",
            method = "POST",
            headers = mapOf(
                "Accept" to "application/json;charset=UTF-8",
                "Referer" to Cloud189Constants.REFERER
            )
        )
        if (synchronized(sessionLock) { sessionEpoch != expectedEpoch }) {
            throw CloudTuneException("登录会话已变更，请重试")
        }
        if (resp.statusCode !in 200..299) {
            Cloud189Protocol.extractApiErrorMessage(resp.text)?.let {
                throw CloudTuneException(it, httpStatusCode = resp.statusCode)
            }
            throw CloudTuneException("会话兑换失败 (HTTP ${resp.statusCode})", httpStatusCode = resp.statusCode)
        }
        val parsed = Cloud189Protocol.parseSessionResponse(
            body = resp.text,
            statusCode = resp.statusCode
        )
        val committedEpoch = synchronized(sessionLock) {
            if (sessionEpoch != expectedEpoch) {
                throw CloudTuneException("登录会话已变更，请重试")
            }
            sessionEpoch += 1
            authCycleId += 1L
            inFlightRenewal?.deferred?.cancel()
            inFlightRenewal = null
            activeSession = parsed.activeSession
            persistedCredential = parsed.persistedCredential
            sessionEpoch
        }
        return parsed to committedEpoch
    }

    private fun listFilesQuery(folderId: String, pageNum: Int): List<Pair<String, String>> = listOf(
        "folderId" to folderId,
        "fileType" to "0",
        "mediaAttr" to "0",
        "iconOption" to "5",
        "pageNum" to pageNum.toString(),
        "pageSize" to "1000",
        "recursive" to "0",
        "orderBy" to "filename",
        "descending" to "false"
    )

    private fun appendFileListPage(
        ao: JSONObject,
        resolvedFolderPath: String,
        folders: MutableList<RemoteFolder>,
        audioFiles: MutableList<TrackSummary>,
        videoFiles: MutableList<TrackSummary>,
        otherFiles: MutableList<TrackSummary>
    ): Int {
        val folderArr = ao.optJSONArray("folderList") ?: JSONArray()
        val fileArr = ao.optJSONArray("fileList") ?: JSONArray()
        if (ao.optInt("count", 0) == 0 && folderArr.length() == 0 && fileArr.length() == 0) return 0
        if (folderArr.length() == 0 && fileArr.length() == 0) return 0

        for (i in 0 until folderArr.length()) {
            val o = folderArr.getJSONObject(i)
            val id = Cloud189Protocol.optNonBlank(o, "id") ?: continue
            val name = Cloud189Protocol.optNonBlank(o, "name") ?: continue
            folders += RemoteFolder(id, name, Cloud189Protocol.optNonBlank(o, "parentId"))
        }
        for (i in 0 until fileArr.length()) {
            val o = fileArr.getJSONObject(i)
            val id = Cloud189Protocol.optNonBlank(o, "id") ?: continue
            val name = Cloud189Protocol.optNonBlank(o, "name") ?: continue
            val track = TrackSummary(
                id = id,
                name = name,
                folderPath = resolvedFolderPath,
                sizeBytes = o.optLong("size", 0L).coerceAtLeast(0L),
                modifiedAt = Cloud189Protocol.optNonBlank(o, "lastOpTime")
            )
            when {
                Cloud189Protocol.isAudioFile(name) -> audioFiles += track
                Cloud189Protocol.isVideoFile(name) -> videoFiles += track
                else -> otherFiles += track
            }
        }
        return folderArr.length() + fileArr.length()
    }

    private fun finalizeFolderBrowsePayload(
        targetId: String,
        resolvedFolderName: String,
        isRoot: Boolean,
        folders: MutableList<RemoteFolder>,
        audioFiles: MutableList<TrackSummary>,
        videoFiles: MutableList<TrackSummary>,
        otherFiles: MutableList<TrackSummary>
    ): FolderBrowsePayload {
        folders.sortBy { it.name.lowercase(Locale.ROOT) }
        audioFiles.sortBy { it.name.lowercase(Locale.ROOT) }
        videoFiles.sortBy { it.name.lowercase(Locale.ROOT) }
        otherFiles.sortBy { it.name.lowercase(Locale.ROOT) }
        val associatedAudio = Cloud189Protocol.associateSidecarFiles(audioFiles, otherFiles)
        return FolderBrowsePayload(
            currentFolderId = targetId,
            currentFolderName = resolvedFolderName,
            parentFolderId = null,
            isRoot = isRoot,
            folders = folders,
            audioFiles = associatedAudio,
            videoFiles = videoFiles,
            otherFiles = otherFiles
        )
    }

    private suspend fun sendGetSessionByAccessTokenRaw(
        accessToken: String,
        appId: String
    ): CloudHttpResponse {
        val query = buildQuery(
            clientSuffix() + listOf(
                "appId" to appId,
                "accessToken" to accessToken
            )
        )
        return transport.send(
            url = "${Cloud189Constants.API_URL}/getSessionForPC.action?$query",
            method = "GET",
            headers = mapOf(
                "Accept" to "application/json;charset=UTF-8",
                "Referer" to Cloud189Constants.REFERER,
                "X-Request-ID" to UUID.randomUUID().toString()
            )
        )
    }

    private suspend fun exchangeAccessTokenUnlocked(
        accessToken: String,
        fallbackRefreshToken: String,
        fallbackAccountName: String?,
        fallbackAccountKey: String? = null,
        appId: String = Cloud189Constants.APP_ID
    ): Cloud189Protocol.ParsedSessionPayload {
        val resp = sendGetSessionByAccessTokenRaw(accessToken = accessToken, appId = appId)
        if (resp.statusCode !in 200..299) {
            Cloud189Protocol.extractApiErrorMessage(resp.text)?.let {
                throw CloudTuneException(it, httpStatusCode = resp.statusCode)
            }
            throw CloudTuneException("会话刷新失败 (HTTP ${resp.statusCode})", httpStatusCode = resp.statusCode)
        }
        return Cloud189Protocol.parseSessionResponse(
            body = resp.text,
            statusCode = resp.statusCode,
            fallbackAccessToken = accessToken,
            fallbackRefreshToken = fallbackRefreshToken,
            fallbackAccountName = fallbackAccountName,
            fallbackAccountKey = fallbackAccountKey,
            appId = appId
        )
    }

    private suspend fun refreshAccessTokenViaGateway(
        refreshToken: String,
        appId: String,
        isStillValid: () -> Boolean
    ): Pair<String, String> {
        var lastResp: CloudHttpResponse? = null
        for (attempt in 0 until 2) {
            val resp = transport.send(
                url = "${Cloud189Constants.AUTH_URL}/api/oauth2/refreshToken.do",
                method = "POST",
                headers = mapOf(
                    "Accept" to "application/json;charset=UTF-8",
                    "Referer" to Cloud189Constants.AUTH_REFERER,
                    "Origin" to Cloud189Constants.AUTH_ORIGIN
                ),
                formBody = listOf(
                    "clientId" to appId,
                    "refreshToken" to refreshToken,
                    "grantType" to "refresh_token",
                    "format" to "json"
                )
            )
            if (!isStillValid()) {
                throw CloudTuneException("登录会话已变更，请重试")
            }
            if (resp.statusCode == 429) {
                val retryHeader = Cloud189Protocol.headerValue(resp.headers, "Retry-After")
                val retryAfter = Cloud189Protocol.parseRetryAfterSeconds(retryHeader)
                if (attempt == 0 && retryAfter != null && retryAfter > 0.0 && retryAfter <= 5.0) {
                    val waitMs = (retryAfter * 1000.0).roundToLong().coerceAtLeast(1L)
                    sleepMillis(waitMs)
                    if (!isStillValid()) {
                        throw CloudTuneException("登录会话已变更，请重试")
                    }
                    continue
                }
                throw CloudTuneException(
                    "请求失败 (HTTP 429): 刷新登录态触发限流，已保留本地凭据；请稍后重试或使用官方网页登录恢复",
                    isSessionExpired = false,
                    httpStatusCode = 429
                )
            }
            lastResp = resp
            break
        }

        val resp = lastResp ?: throw CloudTuneException(
            "请求失败 (HTTP 429): 刷新登录态触发限流，已保留本地凭据；请稍后重试或使用官方网页登录恢复",
            isSessionExpired = false,
            httpStatusCode = 429
        )
        val nonSuccessRefreshStatus = resp.statusCode.takeIf { it !in 200..299 }
        Cloud189Protocol.extractApiErrorMessage(resp.text)?.let {
            throw CloudTuneException(it, httpStatusCode = nonSuccessRefreshStatus)
        }
        if (resp.statusCode !in 200..299) {
            throw CloudTuneException("刷新登录态失败 (HTTP ${resp.statusCode})", httpStatusCode = resp.statusCode)
        }
        val json = runCatching { JSONObject(resp.text) }.getOrElse { err ->
            throw CloudTuneException(
                "刷新登录态失败 (HTTP ${resp.statusCode})",
                httpStatusCode = resp.statusCode.takeIf { it !in 200..299 },
                reasonCode = "INVALID_API_JSON",
                cause = err
            )
        }
        val accessToken = Cloud189Protocol.optNonBlank(json, "accessToken")
            ?: throw CloudTuneException("刷新登录态失败，未拿到 accessToken")
        val nextRefresh = Cloud189Protocol.optNonBlank(json, "refreshToken") ?: refreshToken
        return accessToken to nextRefresh
    }

    private suspend fun sendSignedGetRaw(
        sessionKey: String,
        sessionSecret: String,
        path: String,
        query: List<Pair<String, String>>
    ): CloudHttpResponse {
        val fullQuery = buildQuery(clientSuffix() + query)
        val fullUrl = "${Cloud189Constants.API_URL}$path?$fullQuery"
        val dateHeader = Cloud189Protocol.formatHttpDate()
        val signStartNs = System.nanoTime()
        val (_, signature) = try {
            signatureComputer(
                sessionKey,
                sessionSecret,
                "GET",
                fullUrl,
                dateHeader
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val durMs = ((System.nanoTime() - signStartNs) / 1_000_000L).coerceAtLeast(0L)
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "api",
                op = "api_sign",
                urlForHost = Cloud189Constants.API_URL,
                httpStatus = CloudTuneDiagLog.extractHttpStatus(t),
                reasonCode = CloudTuneDiagLog.classifyThrowableReason(t),
                exc = CloudTuneDiagLog.describeExceptionChain(t),
                durMs = durMs
            )
            throw t
        }
        val sendStartNs = System.nanoTime()
        return try {
            transport.send(
                url = fullUrl,
                method = "GET",
                headers = mapOf(
                    "Accept" to "application/json;charset=UTF-8",
                    "Referer" to Cloud189Constants.REFERER,
                    "Date" to dateHeader,
                    "SessionKey" to sessionKey,
                    "X-Request-ID" to UUID.randomUUID().toString(),
                    "Signature" to signature
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val durMs = ((System.nanoTime() - sendStartNs) / 1_000_000L).coerceAtLeast(0L)
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "api",
                op = "http_send",
                urlForHost = Cloud189Constants.API_URL,
                httpStatus = CloudTuneDiagLog.extractHttpStatus(t),
                reasonCode = CloudTuneDiagLog.classifyThrowableReason(t),
                exc = CloudTuneDiagLog.describeExceptionChain(t),
                durMs = durMs
            )
            throw t
        }
    }

    private suspend fun renewSessionSingleFlight(
        failedEpoch: Int,
        authCycle: Long,
        failedSession: ActiveCloudSession
    ) {
        var existingDeferred: CompletableDeferred<Unit>? = null
        var ownedDeferred: CompletableDeferred<Unit>? = null
        synchronized(sessionLock) {
            if (authCycleId != authCycle || activeSession == null) {
                throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
            }
            if (sessionEpoch != failedEpoch) {
                return
            }
            val current = inFlightRenewal
            if (current != null && current.authCycle == authCycle && current.failedEpoch == failedEpoch) {
                existingDeferred = current.deferred
            } else {
                val created = CompletableDeferred<Unit>()
                inFlightRenewal = InFlightRenewal(authCycle, failedEpoch, created)
                ownedDeferred = created
            }
        }

        if (existingDeferred != null) {
            existingDeferred.await()
            synchronized(sessionLock) {
                if (authCycleId != authCycle || activeSession == null) {
                    throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
                }
            }
            return
        }

        val deferred = ownedDeferred!!
        try {
            performRuntimeSessionRenewal(
                failedEpoch = failedEpoch,
                authCycle = authCycle,
                failedSession = failedSession
            )
            synchronized(sessionLock) {
                if (inFlightRenewal?.deferred === deferred) {
                    inFlightRenewal = null
                }
            }
            deferred.complete(Unit)
        } catch (t: Throwable) {
            synchronized(sessionLock) {
                if (inFlightRenewal?.deferred === deferred) {
                    inFlightRenewal = null
                }
            }
            deferred.completeExceptionally(t)
            throw t
        }
    }

    private suspend fun performRuntimeSessionRenewal(
        failedEpoch: Int,
        authCycle: Long,
        failedSession: ActiveCloudSession
    ) {
        val fallbackCred = synchronized(sessionLock) {
            if (authCycleId != authCycle || activeSession == null) {
                throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
            }
            if (sessionEpoch != failedEpoch) {
                return
            }
            persistedCredential
        }
        val appId = fallbackCred?.appId?.trim()?.takeIf { it.isNotEmpty() } ?: Cloud189Constants.APP_ID
        val candidateAccess = failedSession.accessToken.trim().takeIf { it.isNotEmpty() }
            ?: fallbackCred?.accessToken?.trim()?.takeIf { it.isNotEmpty() }
        val candidateRefresh = fallbackCred?.refreshToken?.trim()?.takeIf { it.isNotEmpty() }
        val accountName = failedSession.loginName ?: fallbackCred?.accountName
        val accountKey = fallbackCred?.accountKey

        if (candidateAccess == null && candidateRefresh == null) {
            throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
        }

        if (candidateAccess != null) {
            val resp = sendGetSessionByAccessTokenRaw(accessToken = candidateAccess, appId = appId)
            if (synchronized(sessionLock) { authCycleId != authCycle || sessionEpoch != failedEpoch }) {
                throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
            }
            val body = resp.text
            val apiErr = Cloud189Protocol.extractApiErrorMessage(body)
            val isOpenTokenInvalid = Cloud189Protocol.isInvalidOpenTokenError(body) ||
                (apiErr != null && Cloud189Protocol.isInvalidOpenTokenError(apiErr))
            if (!isOpenTokenInvalid) {
                if (resp.statusCode !in 200..299) {
                    apiErr?.let { throw CloudTuneException(it) }
                    throw CloudTuneException("会话刷新失败 (HTTP ${resp.statusCode})", httpStatusCode = resp.statusCode)
                }
                val refreshed = Cloud189Protocol.parseSessionResponse(
                    body = body,
                    statusCode = resp.statusCode,
                    fallbackAccessToken = candidateAccess,
                    fallbackRefreshToken = candidateRefresh.orEmpty(),
                    fallbackAccountName = accountName,
                    fallbackAccountKey = accountKey,
                    appId = appId
                )
                val committedEpoch = synchronized(sessionLock) {
                    if (sessionEpoch != failedEpoch || authCycleId != authCycle) {
                        throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
                    }
                    sessionEpoch += 1
                    activeSession = refreshed.activeSession
                    persistedCredential = refreshed.persistedCredential
                    sessionEpoch
                }
                refreshed.persistedCredential?.let { cred ->
                    onCredentialRefreshed?.invoke(cred, committedEpoch)
                }
                return
            }
            if (candidateRefresh == null) {
                throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
            }
        }

        val rt = candidateRefresh
            ?: throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
        val (newAccess, nextRefresh) = refreshAccessTokenViaGateway(
            refreshToken = rt,
            appId = appId,
            isStillValid = { synchronized(sessionLock) { authCycleId == authCycle && sessionEpoch == failedEpoch } }
        )
        val intermediateCred = PersistedRefreshCredential.createOrNull(
            refreshToken = nextRefresh,
            accountName = accountName,
            accountKey = accountKey,
            accessToken = newAccess,
            sessionKey = null,
            sessionSecret = null,
            appId = appId
        )
        synchronized(sessionLock) {
            if (authCycleId != authCycle || sessionEpoch != failedEpoch) {
                throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
            }
            if (intermediateCred != null) {
                persistedCredential = intermediateCred
            }
        }
        if (intermediateCred != null) {
            onCredentialRefreshed?.invoke(intermediateCred, failedEpoch)
        }

        val refreshed = exchangeAccessTokenUnlocked(
            accessToken = newAccess,
            fallbackRefreshToken = nextRefresh,
            fallbackAccountName = accountName,
            fallbackAccountKey = accountKey,
            appId = appId
        )
        val committedEpoch = synchronized(sessionLock) {
            if (sessionEpoch != failedEpoch || authCycleId != authCycle) {
                throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
            }
            sessionEpoch += 1
            activeSession = refreshed.activeSession
            persistedCredential = refreshed.persistedCredential
            sessionEpoch
        }
        refreshed.persistedCredential?.let { cred ->
            onCredentialRefreshed?.invoke(cred, committedEpoch)
        }
    }

    private suspend fun signedGetJson(
        path: String,
        query: List<Pair<String, String>>,
        maxTransientRetries: Int = 2
    ): JSONObject {
        val deadlineMs = System.currentTimeMillis() + RecoveryRetryPolicy.DEFAULT_API_DEADLINE_MS
        var didRenewSession = false
        var transientAttempt = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val (session, requestEpoch, requestAuthCycle) = synchronized(sessionLock) {
                val active = activeSession ?: throw CloudTuneException("请先登录天翼云盘", reasonCode = "NO_SESSION")
                Triple(active, sessionEpoch, authCycleId)
            }
            val resp = try {
                sendSignedGetRaw(
                    sessionKey = session.sessionKey,
                    sessionSecret = session.sessionSecret,
                    path = path,
                    query = query
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                transientAttempt += 1
                val remMs = deadlineMs - System.currentTimeMillis()
                val waitMs = if (transientAttempt <= maxTransientRetries &&
                    err is java.io.IOException &&
                    !RecoveryRetryPolicy.isTerminalNonRetryableError(err)
                ) {
                    RecoveryRetryPolicy.backoffDelayMillis(
                        attempt = transientAttempt,
                        baseMs = 250L,
                        maxMs = 2_000L,
                        remainingDeadlineMs = remMs
                    )
                } else null
                if (waitMs != null) {
                    kotlinx.coroutines.delay(waitMs)
                    continue
                }
                throw err
            }
            if (synchronized(sessionLock) { authCycleId != requestAuthCycle }) {
                throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
            }
            val body = resp.text
            if (Cloud189Protocol.isInvalidSessionKeyResponse(resp.statusCode, body)) {
                if (!didRenewSession) {
                    didRenewSession = true
                    renewSessionSingleFlight(
                        failedEpoch = requestEpoch,
                        authCycle = requestAuthCycle,
                        failedSession = session
                    )
                    continue
                }
                throw CloudTuneException("天翼云盘会话已失效，请重新登录", isSessionExpired = true)
            }
            if (resp.statusCode in RecoveryRetryPolicy.RETRYABLE_TRANSIENT_STATUS_CODES) {
                transientAttempt += 1
                val remMs = deadlineMs - System.currentTimeMillis()
                val retryAfter = if (resp.statusCode == 429) {
                    RecoveryRetryPolicy.parseRetryAfterMillis(resp.headers)
                } else null
                val waitMs = if (transientAttempt <= maxTransientRetries) {
                    RecoveryRetryPolicy.backoffDelayMillis(
                        attempt = transientAttempt,
                        baseMs = 300L,
                        maxMs = 3_000L,
                        retryAfterMs = retryAfter,
                        remainingDeadlineMs = remMs
                    )
                } else null
                if (waitMs != null) {
                    kotlinx.coroutines.delay(waitMs)
                    continue
                }
            }
            val nonSuccessApiStatus = resp.statusCode.takeIf { it !in 200..299 }
            Cloud189Protocol.extractApiErrorMessage(body)?.let {
                throw CloudTuneException(it, httpStatusCode = nonSuccessApiStatus)
            }
            if (resp.statusCode !in 200..299) {
                throw CloudTuneException("读取天翼云盘接口失败 (HTTP ${resp.statusCode})", httpStatusCode = resp.statusCode)
            }
            return runCatching { JSONObject(body) }.getOrElse { err ->
                throw CloudTuneException(
                    "读取天翼云盘接口失败 (HTTP ${resp.statusCode})",
                    httpStatusCode = resp.statusCode.takeIf { it !in 200..299 },
                    reasonCode = "INVALID_API_JSON",
                    cause = err
                )
            }
        }
    }

    private fun clientSuffix(): List<Pair<String, String>> = listOf(
        "clientType" to Cloud189Constants.PC_CLIENT,
        "version" to Cloud189Constants.VERSION,
        "channelId" to Cloud189Constants.CHANNEL_ID,
        "rand" to "${Random.nextInt(0, 100_000)}_${Random.nextLong(0L, 10_000_000_000L)}"
    )

    private fun buildQuery(pairs: List<Pair<String, String>>): String =
        pairs.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }

    companion object {
        private const val MAX_SCAN_CONCURRENCY = 4
    }
}
