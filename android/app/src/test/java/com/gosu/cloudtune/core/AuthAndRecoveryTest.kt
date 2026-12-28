package com.gosu.cloudtune.core

import com.gosu.cloudtune.data.AccountStore
import java.nio.file.Files
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ScriptedHttpTransport(
    private val handler: suspend (
        url: String,
        method: String,
        headers: Map<String, String>,
        formBody: List<Pair<String, String>>?,
        callIndex: Int
    ) -> CloudHttpResponse
) : CloudHttpTransport {
    data class RecordedCall(
        val url: String,
        val method: String,
        val headers: Map<String, String>,
        val formBody: List<Pair<String, String>>?
    )

    private val seq = AtomicInteger(0)
    val calls: MutableList<RecordedCall> = Collections.synchronizedList(mutableListOf())

    override suspend fun send(
        url: String,
        method: String,
        headers: Map<String, String>,
        formBody: List<Pair<String, String>>?
    ): CloudHttpResponse {
        val idx = seq.incrementAndGet()
        calls.add(RecordedCall(url, method, headers, formBody))
        return handler(url, method, headers, formBody, idx)
    }

    override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
    override fun clearCookies() {}

    fun countContaining(needle: String): Int = synchronized(calls) {
        calls.count { it.url.contains(needle) }
    }

    fun callsContaining(needle: String): List<RecordedCall> = synchronized(calls) {
        calls.filter { it.url.contains(needle) }
    }
}

class AuthAndRecoveryTest {
    @Test
    fun verifyXmlPersistenceAndTier1ZeroGatewayRestore() = runBlocking {
        assertNull(PersistedRefreshCredential.createOrNull("", "x"))
        assertNull(PersistedRefreshCredential.createOrNull(refreshToken = null, accountName = "x", sessionKey = "sk_only", sessionSecret = ""))

        val xmlBody = """
            <?xml version="1.0" encoding="UTF-8"?>
            <userSession>
              <loginName>xml_user@example.invalid</loginName>
              <sessionKey>sk_xml_tier1</sessionKey>
              <sessionSecret>ss_xml_tier1</sessionSecret>
            </userSession>
        """.trimIndent()
        val parsedXml = Cloud189Protocol.parseSessionResponse(xmlBody, 200)
        val xmlCred = parsedXml.persistedCredential
        assertNotNull(xmlCred)
        assertNull(xmlCred!!.refreshToken)
        assertNull(xmlCred.accessToken)
        assertEquals("sk_xml_tier1", xmlCred.sessionKey)
        assertEquals("ss_xml_tier1", xmlCred.sessionSecret)
        assertEquals(Cloud189Constants.APP_ID, xmlCred.appId)

        val updatedKeyCred = xmlCred.withAccountKey("acct_custom")
        assertEquals("sk_xml_tier1", updatedKeyCred.sessionKey)
        assertEquals("ss_xml_tier1", updatedKeyCred.sessionSecret)
        assertEquals("acct_custom", updatedKeyCred.accountKey)

        val transport = ScriptedHttpTransport { url, _, _, _, _ ->
            if (url.contains("listFiles.action")) {
                val body = """{"res_code":0,"fileListAO":{"count":2,"folderList":[{"id":"f_music","name":"Music"}],"fileList":[{"id":"a1","name":"01. Aria.flac","size":4096},{"id":"l1","name":"Aria.lrc","size":128},{"id":"c1","name":"cover.jpg","size":512}]}}"""
                CloudHttpResponse(200, emptyMap(), body.toByteArray(Charsets.UTF_8))
            } else {
                throw CloudTuneException("Unexpected URL: $url")
            }
        }
        val client = Cloud189Client(transport)
        val res = client.restoreSessionProgressive(updatedKeyCred)
        assertEquals(1, res.tierUsed)
        assertEquals(0, transport.countContaining("refreshToken.do"))
        assertEquals(0, transport.countContaining("getSessionForPC.action"))
        assertEquals(1, transport.countContaining("listFiles.action"))
        assertNotNull(res.initialRootBrowse)
        val rootBrowse = res.initialRootBrowse!!
        assertEquals("l1", rootBrowse.audioFiles.first().lyricsFileId)
        assertEquals("c1", rootBrowse.audioFiles.first().coverFileId)

        // HTML 200 login redirect page on Tier 1 MUST throw without downgrading to Tier 2/3
        val fullCred = PersistedRefreshCredential.createOrNull(
            refreshToken = "rt_keep",
            accountName = "user@example.invalid",
            accessToken = "at_keep",
            sessionKey = "sk_valid",
            sessionSecret = "ss_valid"
        )!!
        val htmlTransport = ScriptedHttpTransport { _, _, _, _, _ ->
            CloudHttpResponse(200, emptyMap(), "<html>login</html>".toByteArray(Charsets.UTF_8))
        }
        val htmlClient = Cloud189Client(htmlTransport)
        assertThrows(CloudTuneException::class.java) {
            runBlocking { htmlClient.restoreSessionProgressive(fullCred) }
        }
        assertEquals(0, htmlTransport.countContaining("getSessionForPC.action"))
        assertEquals(0, htmlTransport.countContaining("refreshToken.do"))
    }

    @Test
    fun verifyProgressiveTierDegradationAndPersistBeforeExchange() = runBlocking {
        // Case A: Tier 1 returns InvalidSessionKey -> Tier 2 exchanges accessToken (0 calls to open.e.189.cn)
        val cred12 = PersistedRefreshCredential.createOrNull(
            refreshToken = "rt_keep_12",
            accountName = "tier2@example.invalid",
            accountKey = "acct_tier2",
            accessToken = "at_valid_12",
            sessionKey = "sk_expired_12",
            sessionSecret = "ss_expired_12"
        )!!
        val tier2Transport = ScriptedHttpTransport { url, _, _, _, _ ->
            when {
                url.contains("listFiles.action") ->
                    CloudHttpResponse(400, emptyMap(), "InvalidSessionKey".toByteArray(Charsets.UTF_8))
                url.contains("getSessionForPC.action") -> {
                    val body = """{"res_code":0,"loginName":"tier2@example.invalid","sessionKey":"sk_fresh_2","sessionSecret":"ss_fresh_2"}"""
                    CloudHttpResponse(200, emptyMap(), body.toByteArray(Charsets.UTF_8))
                }
                else -> throw CloudTuneException("Unexpected URL: $url")
            }
        }
        val savedTier2 = Collections.synchronizedList(mutableListOf<PersistedRefreshCredential>())
        val tier2Client = Cloud189Client(tier2Transport)
        val res2 = tier2Client.restoreSessionProgressive(cred12) { cred ->
            savedTier2.add(cred)
        }
        assertEquals(2, res2.tierUsed)
        assertNull(res2.initialRootBrowse)
        assertEquals(0, tier2Transport.countContaining("refreshToken.do"))
        assertEquals("sk_fresh_2", res2.payload.activeSession.sessionKey)
        assertEquals("rt_keep_12", savedTier2.last().refreshToken)
        assertEquals("sk_fresh_2", savedTier2.last().sessionKey)

        // Case B: Tier 1 InvalidSessionKey -> Tier 2 UserInvalidOpenToken -> Tier 3 (Step 2 fails first -> persisted before exchange!)
        val cred123 = PersistedRefreshCredential.createOrNull(
            refreshToken = "rt_seed_old",
            accountName = "tier3@example.invalid",
            accountKey = "acct_tier3",
            accessToken = "at_expired_old",
            sessionKey = "sk_expired_old",
            sessionSecret = "ss_expired_old"
        )!!
        var failStep2 = true
        val tier3Transport = ScriptedHttpTransport { url, _, _, _, _ ->
            when {
                url.contains("listFiles.action") ->
                    CloudHttpResponse(200, emptyMap(), "userSessionBO is null".toByteArray(Charsets.UTF_8))
                url.contains("getSessionForPC.action") -> {
                    if (url.contains("accessToken=at_expired_old")) {
                        val err = """{"errorCode":"UserInvalidOpenToken","errorMsg":"open token invalid"}"""
                        CloudHttpResponse(400, emptyMap(), err.toByteArray(Charsets.UTF_8))
                    } else if (failStep2) {
                        throw java.io.IOException("network dropped during step 2")
                    } else {
                        val body = """{"res_code":0,"loginName":"tier3@example.invalid","sessionKey":"sk_rotated_ok","sessionSecret":"ss_rotated_ok"}"""
                        CloudHttpResponse(200, emptyMap(), body.toByteArray(Charsets.UTF_8))
                    }
                }
                url.contains("refreshToken.do") -> {
                    val body = """{"result":0,"accessToken":"at_rotated_new","refreshToken":"rt_rotated_new"}"""
                    CloudHttpResponse(200, emptyMap(), body.toByteArray(Charsets.UTF_8))
                }
                else -> throw CloudTuneException("Unexpected URL: $url")
            }
        }
        val persistedIntermediate = Collections.synchronizedList(mutableListOf<PersistedRefreshCredential>())
        val tier3Client = Cloud189Client(tier3Transport)
        assertThrows(java.io.IOException::class.java) {
            runBlocking {
                tier3Client.restoreSessionProgressive(cred123) { cred ->
                    persistedIntermediate.add(cred)
                }
            }
        }

        val refreshCalls = tier3Transport.callsContaining("refreshToken.do")
        assertEquals(1, refreshCalls.size)
        assertEquals(Cloud189Constants.AUTH_ORIGIN, refreshCalls.first().headers["Origin"])
        assertEquals(Cloud189Constants.AUTH_REFERER, refreshCalls.first().headers["Referer"])

        val savedAfterStep1 = persistedIntermediate.last()
        assertEquals("rt_rotated_new", savedAfterStep1.refreshToken)
        assertEquals("at_rotated_new", savedAfterStep1.accessToken)
        assertEquals("acct_tier3", savedAfterStep1.accountKey)
        assertEquals(savedAfterStep1, tier3Client.persistedCredential)

        // Next boot uses savedAfterStep1 -> recovers via Tier 2 with ZERO extra refreshToken.do calls!
        failStep2 = false
        val recovered = tier3Client.restoreSessionProgressive(savedAfterStep1)
        assertEquals(2, recovered.tierUsed)
        assertEquals(1, tier3Transport.countContaining("refreshToken.do"))
        assertEquals("sk_rotated_ok", recovered.payload.activeSession.sessionKey)
        assertEquals("rt_rotated_new", recovered.payload.persistedCredential?.refreshToken)
    }

    @Test
    fun verifyRateLimitRetryAfterAndSingleFlightRenewal() = runBlocking {
        val refNow = Instant.ofEpochSecond(1_795_764_600L) // Fri, 27 Nov 2026 07:30:00 GMT
        assertEquals(2.5, Cloud189Protocol.parseRetryAfterSeconds("2.5", refNow)!!, 0.001)
        assertEquals(4.0, Cloud189Protocol.parseRetryAfterSeconds("Fri, 27 Nov 2026 07:30:04 GMT", refNow)!!, 0.001)
        assertNull(Cloud189Protocol.parseRetryAfterSeconds("-3", refNow))
        assertEquals("bad refresh token", Cloud189Protocol.extractApiErrorMessage("""{"result":-1,"msg":"bad refresh token"}"""))
        assertNull(Cloud189Protocol.extractApiErrorMessage("""{"status":-106,"result":-1}"""))

        val cred = PersistedRefreshCredential.createOrNull("rt_429", "rate@example.invalid")!!

        // 1) Retry-After: 2 (<= 5s) sleeps once (2000ms) and succeeds
        val sleepsShort = Collections.synchronizedList(mutableListOf<Long>())
        val short429Transport = ScriptedHttpTransport { url, _, _, _, idx ->
            if (url.contains("refreshToken.do")) {
                if (idx == 1) {
                    CloudHttpResponse(429, mapOf("retry-after" to "2"), ByteArray(0))
                } else {
                    CloudHttpResponse(200, emptyMap(), """{"accessToken":"at_ok","refreshToken":"rt_ok"}""".toByteArray())
                }
            } else {
                val b = """{"res_code":0,"loginName":"rate@example.invalid","sessionKey":"sk_ok","sessionSecret":"ss_ok"}"""
                CloudHttpResponse(200, emptyMap(), b.toByteArray())
            }
        }
        val shortClient = Cloud189Client(short429Transport, sleepMillis = { sleepsShort.add(it) })
        val shortRes = shortClient.restoreSessionProgressive(cred)
        assertEquals(3, shortRes.tierUsed)
        assertEquals(listOf(2000L), sleepsShort.toList())
        assertEquals(2, short429Transport.countContaining("refreshToken.do"))

        // 2) Retry-After: 12 (> 5s) aborts immediately with 0 sleeps and isSessionExpired == false
        val sleepsLong = Collections.synchronizedList(mutableListOf<Long>())
        val long429Transport = ScriptedHttpTransport { _, _, _, _, _ ->
            CloudHttpResponse(429, mapOf("Retry-After" to "12"), ByteArray(0))
        }
        val longClient = Cloud189Client(long429Transport, sleepMillis = { sleepsLong.add(it) })
        val rateErr = assertThrows(CloudTuneException::class.java) {
            runBlocking { longClient.restoreSessionProgressive(cred) }
        }
        assertFalse(rateErr.isSessionExpired)
        assertEquals(429, rateErr.httpStatusCode)
        assertTrue(sleepsLong.isEmpty())
        assertEquals(1, long429Transport.countContaining("refreshToken.do"))

        // 3) Concurrent InvalidSessionKey single-flight renewal (Tier 2 accessToken invalid -> escalates to Tier 3 once)
        val arrived = AtomicInteger(0)
        val allArrived = CompletableDeferred<Unit>()
        val refreshedCreds = Collections.synchronizedList(mutableListOf<PersistedRefreshCredential>())

        val sfTransport = ScriptedHttpTransport { url, _, headers, _, _ ->
            when {
                url.contains("getSessionForPC.action") -> {
                    when {
                        url.contains("redirectURL=") -> {
                            val b = """{"res_code":0,"loginName":"sf@example.invalid","accessToken":"at_dead","refreshToken":"rt_live","sessionKey":"sk_stale","sessionSecret":"ss_stale"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray())
                        }
                        url.contains("accessToken=at_dead") -> {
                            val err = """{"errorCode":"UserInvalidOpenToken","errorMsg":"expired"}"""
                            CloudHttpResponse(400, emptyMap(), err.toByteArray())
                        }
                        else -> {
                            val b = """{"res_code":0,"loginName":"sf@example.invalid","accessToken":"at_renewed","refreshToken":"rt_renewed","sessionKey":"sk_renewed","sessionSecret":"ss_renewed"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray())
                        }
                    }
                }
                url.contains("refreshToken.do") -> {
                    val b = """{"accessToken":"at_renewed","refreshToken":"rt_renewed"}"""
                    CloudHttpResponse(200, emptyMap(), b.toByteArray())
                }
                url.contains("getFileDownloadUrl.action") -> {
                    if (headers["SessionKey"] == "sk_stale") {
                        if (arrived.incrementAndGet() >= 5) {
                            allArrived.complete(Unit)
                        }
                        allArrived.await()
                        CloudHttpResponse(400, emptyMap(), "InvalidSessionKey".toByteArray())
                    } else {
                        val b = """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/ok.flac"}"""
                        CloudHttpResponse(200, emptyMap(), b.toByteArray())
                    }
                }
                else -> throw CloudTuneException("Unexpected URL: $url")
            }
        }
        val sfClient = Cloud189Client(
            transport = sfTransport,
            onCredentialRefreshed = { refreshed, _ -> refreshedCreds.add(refreshed) }
        )
        sfClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=sf")

        val urls = (1..5).map { idx ->
            async { sfClient.resolveDownloadUrl("track-$idx") }
        }.awaitAll()
        assertEquals(5, urls.size)
        assertEquals(1, sfTransport.countContaining("refreshToken.do"))
        assertEquals("sk_renewed", refreshedCreds.last().sessionKey)
    }

    @Test
    fun verifyRenewalSurvivesCancelledOwnerAndReloginIsNotReportedAsExpired() = runBlocking {
        fun staleSessionTransport(onRenew: suspend () -> Unit) = ScriptedHttpTransport { url, _, headers, _, _ ->
            val body = when {
                url.contains("redirectURL=") ->
                    """{"res_code":0,"loginName":"own@example.invalid","accessToken":"at","refreshToken":"rt","sessionKey":"sk_stale","sessionSecret":"ss"}"""
                url.contains("accessToken=at") -> {
                    onRenew()
                    """{"res_code":0,"loginName":"own@example.invalid","sessionKey":"sk_renewed","sessionSecret":"ss"}"""
                }
                headers["SessionKey"] == "sk_stale" -> "InvalidSessionKey"
                else -> """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/ok.flac"}"""
            }
            CloudHttpResponse(200, emptyMap(), body.toByteArray())
        }

        // 1) The caller that started the renewal is cancelled (track switch): the other waiter still succeeds, one renewal only.
        val renewalEntered = CompletableDeferred<Unit>()
        val releaseRenewal = CompletableDeferred<Unit>()
        val transport = staleSessionTransport {
            renewalEntered.complete(Unit)
            releaseRenewal.await()
        }
        val client = Cloud189Client(transport)
        client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=own")
        val owner = launch(Dispatchers.Default) { client.listRemoteFolder(null) }
        renewalEntered.await()
        val waiter = async(Dispatchers.Default) { client.resolveDownloadUrl("track-waiter") }
        while (transport.countContaining("getFileDownloadUrl.action") == 0) delay(5L)
        owner.cancelAndJoin()
        releaseRenewal.complete(Unit)
        assertEquals("https://media.example.invalid/ok.flac", withTimeout(5_000L) { waiter.await() })
        assertEquals(1, transport.countContaining("accessToken=at"))

        // 2) Signing in again mid-renewal aborts the stale request; its caller gets a retryable error, not a re-login prompt.
        val staleEntered = CompletableDeferred<Unit>()
        val staleAborted = CompletableDeferred<Unit>()
        val reloginClient = Cloud189Client(
            staleSessionTransport {
                staleEntered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    staleAborted.complete(Unit)
                }
            }
        )
        reloginClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=first")
        val staleCall = async(Dispatchers.Default) {
            runCatching { reloginClient.listRemoteFolder(null) }.exceptionOrNull()
        }
        staleEntered.await()
        reloginClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=second")
        val staleErr = withTimeout(5_000L) {
            staleAborted.await()
            staleCall.await()
        }
        assertTrue("Expected SESSION_CHANGED, got $staleErr", (staleErr as? CloudTuneException)?.reasonCode == "SESSION_CHANGED")
        assertFalse((staleErr as CloudTuneException).isSessionExpired)
    }

    @Test
    fun verifyMultiPageSidecarsMetadataMergeAccountStoreAndSkipPreviousThreshold() = runBlocking {
        val pageTransport = ScriptedHttpTransport { url, _, _, _, _ ->
            when {
                url.contains("getSessionForPC.action") -> {
                    val b = """{"res_code":0,"loginName":"lib@example.invalid","sessionKey":"sk","sessionSecret":"ss"}"""
                    CloudHttpResponse(200, emptyMap(), b.toByteArray())
                }
                url.contains("pageNum=1") -> {
                    val fileArr = JSONArray()
                        .put(JSONObject().put("id", "aud-1").put("name", "01. Nocturne.flac").put("size", 5000))
                        .put(JSONObject().put("id", "aud-2").put("name", "02 - Clair de Lune.flac").put("size", 6000))
                        .put(JSONObject().put("id", "aud-3").put("name", "Solo.flac").put("size", 7000))
                    for (i in 0 until 997) {
                        fileArr.put(JSONObject().put("id", "filler-$i").put("name", "note_%03d.txt".format(i)).put("size", 10))
                    }
                    val root = JSONObject()
                        .put("res_code", 0)
                        .put("fileListAO", JSONObject().put("count", 1005).put("folderList", JSONArray()).put("fileList", fileArr))
                    CloudHttpResponse(200, emptyMap(), root.toString().toByteArray())
                }
                else -> {
                    val fileArr = JSONArray()
                        .put(JSONObject().put("id", "lrc-1").put("name", "Nocturne.lrc").put("size", 200))
                        .put(JSONObject().put("id", "lrc-2").put("name", "02 - Clair de Lune.LRC").put("size", 210))
                        .put(JSONObject().put("id", "img-solo").put("name", "solo.png").put("size", 800))
                        .put(JSONObject().put("id", "img-folder").put("name", "folder.png").put("size", 900))
                        .put(JSONObject().put("id", "img-cover").put("name", "Cover.JPG").put("size", 950))
                        // Shifted across the page boundary by a concurrent cloud change
                        .put(JSONObject().put("id", "aud-3").put("name", "Solo.flac").put("size", 7000))
                    val root = JSONObject()
                        .put("res_code", 0)
                        .put("fileListAO", JSONObject().put("count", 1005).put("folderList", JSONArray()).put("fileList", fileArr))
                    CloudHttpResponse(200, emptyMap(), root.toString().toByteArray())
                }
            }
        }
        val client = Cloud189Client(pageTransport)
        client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=1")
        val browse = client.listRemoteFolder("album-dir", "Chopin", "我的云盘/Classical/Chopin")
        val byId = browse.audioFiles.associateBy { it.id }
        assertEquals("Entries repeated across pages must be listed once", listOf("aud-1", "aud-2", "aud-3"), browse.audioFiles.map { it.id }.sorted())
        assertEquals(3, client.scanMusicLibrary("album-dir", "Chopin").size)

        val t1 = byId.getValue("aud-1")
        assertEquals("lrc-1", t1.lyricsFileId)
        assertEquals("img-cover", t1.coverFileId)
        assertEquals("Nocturne", t1.displayTitle)
        assertEquals("Chopin", t1.displayAlbum)

        val t2 = byId.getValue("aud-2")
        assertEquals("lrc-2", t2.lyricsFileId)
        assertEquals("img-cover", t2.coverFileId)
        assertEquals("Clair de Lune", t2.displayTitle)

        val t3 = byId.getValue("aud-3")
        assertNull(t3.lyricsFileId)
        assertEquals("img-solo", t3.coverFileId)

        val sevenYears = TrackSummary("num-1", "7 Years.flac", "", 100L)
        assertEquals("7 Years", sevenYears.displayTitle)
        assertEquals("CloudTune", sevenYears.displayAlbum)

        // TrackSummary.mergeCachedMetadata + AccountStore.saveLibrary / loadLibrary round-trip
        val cached = listOf(
            TrackSummary(
                id = "aud-1",
                name = "01. Nocturne.flac",
                folderPath = "Classical/Chopin",
                sizeBytes = 5000L,
                modifiedAt = "2026-11-01",
                title = "Nocturne Op.9 No.2",
                artist = "Chopin",
                album = "Nocturnes",
                durationSeconds = 272.5,
                qualityBadge = "FLAC 24bit/96kHz",
                coverFileId = "old-cover",
                lyricsFileId = "old-lrc"
            ),
            TrackSummary(
                id = "aud-2",
                name = "02 - Clair de Lune.flac",
                folderPath = "Classical/Debussy",
                sizeBytes = 6000L,
                modifiedAt = "2026-10-01",
                title = "Stale Title",
                artist = "Debussy"
            )
        )
        val fresh = listOf(
            TrackSummary("aud-1", "01. Nocturne.flac", "Classical/Chopin", 5000L, "2026-11-01", coverFileId = "new-cover"),
            TrackSummary("aud-2", "02 - Clair de Lune.flac", "Classical/Debussy", 6000L, "2026-11-15")
        )
        val merged = TrackSummary.mergeCachedMetadata(fresh, cached)
        assertEquals("Nocturne Op.9 No.2", merged[0].title)
        assertEquals("Chopin", merged[0].artist)
        assertEquals("Nocturnes", merged[0].album)
        assertEquals(272.5, merged[0].durationSeconds!!, 0.001)
        assertEquals("FLAC 24bit/96kHz", merged[0].qualityBadge)
        assertEquals("new-cover", merged[0].coverFileId)
        assertNull(merged[0].lyricsFileId)
        assertNull(merged[1].title)
        assertNull(merged[1].artist)

        val benignListBody = """{"res_code":0,"fileListAO":{"count":1,"fileList":[{"id":1,"name":"InvalidSessionKey.txt","size":12}]}}"""
        assertFalse(Cloud189Protocol.isInvalidSessionKeyResponse(benignListBody))
        val realInvalidSessionBody = """{"errorCode":"InvalidSessionKey","errorMsg":"Invalid Session Key"}"""
        assertTrue(Cloud189Protocol.isInvalidSessionKeyResponse(realInvalidSessionBody))

        val tempRoot = Files.createTempDirectory("cloudtune-lib-v13").toFile()
        try {
            val store = AccountStore(tempRoot)
            store.saveLibrary("alice@example.invalid", merged)
            val loaded = store.loadLibrary("alice@example.invalid")
            assertEquals(merged, loaded)
            store.saveLibrary("alice@example.invalid", merged + merged[0].copy(folderPath = "Duplicate"))
            assertEquals("Duplicate ids already on disk keep only the first entry", merged, store.loadLibrary("alice@example.invalid"))
        } finally {
            tempRoot.deleteRecursively()
        }

        // PlaybackQueueResolver.canSkipPrevious >= 3.5s restart threshold
        assertFalse(
            PlaybackQueueResolver.canSkipPrevious(
                currentTrack = fresh[0],
                libraryTracks = fresh,
                shuffle = false,
                shuffleOrderIds = emptyList(),
                loopMode = LoopMode.OFF,
                currentTimeSeconds = 3.49
            )
        )
        assertTrue(
            PlaybackQueueResolver.canSkipPrevious(
                currentTrack = fresh[0],
                libraryTracks = fresh,
                shuffle = false,
                shuffleOrderIds = emptyList(),
                loopMode = LoopMode.OFF,
                currentTimeSeconds = 3.5
            )
        )
    }

    @Test
    fun verifySingleFlightWaiterRefCountAndImmediateSocketAbortOnCancel() = runBlocking {
        // 1) Cancelling one waiter on Cloud189Client.resolveDownloadUrl MUST NOT cancel a shared waiter (e.g. USER_EXPORT_DOWNLOAD)
        val enteredResolve = CompletableDeferred<Unit>()
        val releaseResolve = CompletableDeferred<Unit>()
        val apiCalls = AtomicInteger(0)
        val sharedTransport = ScriptedHttpTransport { url, _, _, _, _ ->
            when {
                url.contains("getSessionForPC.action") ->
                    CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"sf@example.invalid","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray())
                url.contains("getFileDownloadUrl.action") -> {
                    apiCalls.incrementAndGet()
                    enteredResolve.complete(Unit)
                    releaseResolve.await()
                    val exp = Instant.now().epochSecond + 600
                    CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/shared.m4a?expired=$exp"}""".toByteArray())
                }
                else -> error("Unexpected $url")
            }
        }
        val client = Cloud189Client(sharedTransport)
        client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=sf")

        val playWaiter = async(kotlinx.coroutines.Dispatchers.Default) { client.resolveDownloadUrl("same-track") }
        enteredResolve.await()
        val exportWaiter = async(
            kotlinx.coroutines.Dispatchers.Default,
            start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED
        ) { client.resolveDownloadUrl("same-track") }

        // Cancel playWaiter (track switch) -> playWaiter detaches immediately, exportWaiter stays alive and succeeds!
        playWaiter.cancel()
        val playOutcome = runCatching { playWaiter.await() }
        assertTrue("Cancelled waiter must throw CancellationException", playOutcome.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        releaseResolve.complete(Unit)
        val resolvedForExport = exportWaiter.await()
        assertTrue(resolvedForExport.startsWith("https://media.example.invalid/shared.m4a"))
        assertEquals("Coalesced request must execute once", 1, apiCalls.get())

        // 2) When the ONLY waiter cancels, OkHttpCloudTransport immediately aborts the blocked socket (< 3000ms, never 20s timeout)
        val hangServer = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted = java.util.concurrent.CountDownLatch(1)
        val socketClosedByClientOrServer = java.util.concurrent.CountDownLatch(1)
        val serverWorker = Thread {
            val sock = runCatching { hangServer.accept() }.getOrNull()
            accepted.countDown()
            try {
                val buf = ByteArray(256)
                // Read headers, then never send response headers so client blocks in conn.responseCode
                val ins = sock?.getInputStream()
                if (ins != null) {
                    var total = 0
                    while (total < 16) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        total += n
                    }
                    // Block until client disconnects or test ends
                    while (ins.read(buf) >= 0) {
                        // wait for EOF on client disconnect
                    }
                }
            } catch (_: Throwable) {
            } finally {
                socketClosedByClientOrServer.countDown()
                runCatching { sock?.close() }
            }
        }.apply { isDaemon = true; start() }

        try {
            val realTransport = OkHttpCloudTransport()
            val blockedJob = async(kotlinx.coroutines.Dispatchers.IO) {
                realTransport.send(
                    url = "http://127.0.0.1:${hangServer.localPort}/hang-api",
                    method = "GET",
                    headers = emptyMap(),
                    formBody = null
                )
            }
            assertTrue(accepted.await(15L, java.util.concurrent.TimeUnit.SECONDS))
            kotlinx.coroutines.delay(40L)
            val startNs = System.nanoTime()
            blockedJob.cancel()
            val err = runCatching { blockedJob.await() }.exceptionOrNull()
            val cancelMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("Expected CancellationException, got $err", err is kotlinx.coroutines.CancellationException)
            assertTrue("Blocked HttpURLConnection must abort immediately on cancel (< 3000ms), got ${cancelMs}ms", cancelMs < 3000L)
            assertTrue("Peer socket must observe disconnect promptly", socketClosedByClientOrServer.await(15L, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            runCatching { hangServer.close() }
        }
    }
}
