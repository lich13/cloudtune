package com.gosu.cloudtune.core

import com.gosu.cloudtune.data.AccountPaths
import com.gosu.cloudtune.data.AccountStore
import com.gosu.cloudtune.data.CredentialStore
import com.gosu.cloudtune.media.PlaybackSessionBridge
import com.gosu.cloudtune.ui.CloudTuneAppRuntime
import com.gosu.cloudtune.ui.CloudTuneViewModel
import com.gosu.cloudtune.ui.StatusKind
import com.gosu.cloudtune.ui.fixture
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test


class TransferAndRuntimeLifecycleTest {
    @Test
    fun verifyGlobalConcurrencyCapAccountIsolationAndDraftSafety(): Unit = runBlocking {
        // 1) GlobalTransferLimiter <= 8 peak concurrency
        val limiter = GlobalTransferLimiter(maxPermits = 8)
        val jobs = (0 until 24).map {
            async {
                limiter.withPermit {
                    delay(15L)
                }
            }
        }
        jobs.awaitAll()
        assertTrue(limiter.peakObservedPermits in 1..8)
        assertEquals(0, limiter.activePermits)

        // 2) streamCache never pre-downloads full track; downloadFirst timeout bypass + immediate stop on unsupported local codec
        val largeBytes = 48L * 1024L * 1024L
        assertFalse(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(PlaybackMode.STREAM_CACHE, largeBytes, forceStreamProxy = false))
        assertTrue(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(PlaybackMode.DOWNLOAD_FIRST, largeBytes, forceStreamProxy = false))
        assertFalse(PlaybackDecisionPolicy.shouldDownloadBeforePlayback(PlaybackMode.DOWNLOAD_FIRST, largeBytes, forceStreamProxy = true))

        val unsupported = PlaybackDecisionPolicy.classifyPlaybackFailure(
            fileName = "archive.ape",
            wasLoopbackStream = false,
            wasDownloadPhaseTimeout = false,
            isDecodeOrFormatUnsupported = true,
            priorAttemptCount = 0
        )
        assertTrue(unsupported is PlaybackFailureAction.StopImmediatelyUnsupportedCodec)

        // 3) Account A/B isolation
        val root = Files.createTempDirectory("cloudtune-acct-store").toFile()
        try {
            val store = AccountStore(root)
            val tA = listOf(TrackSummary("a1", "Alice.flac", "A", 100L))
            val tB = listOf(TrackSummary("b1", "Bob.flac", "B", 200L))
            store.saveLibrary("alice@example.invalid", tA)
            store.saveLibrary("bob@example.invalid", tB)
            assertEquals(tA, store.loadLibrary("alice@example.invalid"))
            assertEquals(tB, store.loadLibrary("bob@example.invalid"))
        } finally {
            root.deleteRecursively()
        }

        // 4) Draft settings isolation across module switches & converged theme state
        val fixture = RepresentativeFixture.fromJsonString(locateContractsFile("representative-state.json").readText(Charsets.UTF_8))
        val runtime = CloudTuneAppRuntime.fixture(SnapshotScene.MUSIC, fixture)
        assertEquals(2048L, runtime.committedSettings.cacheLimitMb)
        runtime.cacheLimitDraft = "64"
        runtime.activeModule = ModuleTab.VIDEO
        runtime.activeModule = ModuleTab.SETTINGS
        assertEquals("64", runtime.cacheLimitDraft)
        assertEquals(2048L, runtime.committedSettings.cacheLimitMb)
        assertFalse(runtime.commitCacheLimitDraftAsync())
        assertNotNull(runtime.settingsValidationError)
        assertEquals(runtime.settingsValidationError, runtime.statusMessage)
        assertEquals(2048L, runtime.committedSettings.cacheLimitMb)

        runtime.cacheLimitDraft = "4096"
        runtime.downloadThreadsDraft = "12"
        runtime.cacheThreadsDraft = "6"
        runtime.noteDraftEdited()
        assertNull(runtime.settingsValidationError)
        assertNull(runtime.statusMessage)
        assertTrue(runtime.commitCacheLimitDraftAsync())
        assertEquals(4096L, runtime.committedSettings.cacheLimitMb)
        assertEquals("12", runtime.downloadThreadsDraft)
        assertEquals("6", runtime.cacheThreadsDraft)
        assertTrue(runtime.commitTransferThreadsDraftAsync())
        assertEquals(12, runtime.committedSettings.downloadThreads)
        assertEquals(6, runtime.committedSettings.cacheThreads)

        runtime.updateAppearanceMode(AppearanceMode.DARK)
        runtime.updateDynamicColorEnabled(true)
        assertEquals(AppearanceMode.DARK, runtime.themeMode)
        assertEquals(AppearanceMode.DARK, runtime.committedSettings.appearanceMode)
        assertTrue(runtime.dynamicColorEnabled)
        assertTrue(runtime.committedSettings.dynamicColorEnabled)
        runtime.logout()
        assertEquals(AppearanceMode.DARK, runtime.themeMode)
        assertTrue(runtime.dynamicColorEnabled)

        // 5) PlaybackQueueResolver.upcomingPreview anchors library continuation on upNextQueue.last ?? currentTrack
        val qa = TrackSummary("qa", "01.flac", "A", 100L)
        val qb = TrackSummary("qb", "02.flac", "A", 100L)
        val qc = TrackSummary("qc", "03.flac", "A", 100L)
        val libABC = listOf(qa, qb, qc)
        val previewOff = PlaybackQueueResolver.upcomingPreview(
            currentTrack = qa,
            libraryTracks = libABC,
            upNextQueue = listOf(qc),
            shuffle = false,
            shuffleOrderIds = emptyList(),
            loopMode = LoopMode.OFF
        )
        assertEquals(listOf("qc"), previewOff.map { it.id })

        val previewAll = PlaybackQueueResolver.upcomingPreview(
            currentTrack = qa,
            libraryTracks = libABC,
            upNextQueue = listOf(qc),
            shuffle = false,
            shuffleOrderIds = emptyList(),
            loopMode = LoopMode.ALL
        )
        assertEquals(listOf("qc", "qb"), previewAll.map { it.id })
    }

    @Test
    fun verifyCrossRestartResumeAndMultiOriginWebCookieSync(): Unit = runBlocking {
        // 1) Multi-origin WebView cookies must reach api.cloud.189.cn during actual exchangeRedirectForSession
        var capturedApiCookieHeader: String? = null
        val innerTransport = OkHttpCloudTransport()
        val client = Cloud189Client(
            transport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    val outgoingCookies = innerTransport.cookieHeaderFor(URI(url))
                    if (url.startsWith(Cloud189Constants.API_URL)) {
                        capturedApiCookieHeader = outgoingCookies
                    }
                    val body = """{"res_code":0,"loginName":"alice@example.invalid","sessionKey":"sk_web","sessionSecret":"ss_web","refreshToken":"rt_web"}"""
                    return CloudHttpResponse(200, emptyMap(), body.toByteArray(Charsets.UTF_8))
                }

                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {
                    innerTransport.importCookieHeader(domainUrl, cookieHeader)
                }

                override fun clearCookies() {
                    innerTransport.clearCookies()
                }
            }
        )
        client.importWebCookies("https://open.e.189.cn", "SONORK=sonork_01")
        client.importWebCookies("https://cloud.189.cn", "SESSIONID=sess_cloud_01")
        val exchanged = client.exchangeRedirectForSessionWithEpoch(
            "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=CB_01"
        ).first
        assertEquals("sk_web", exchanged.activeSession.sessionKey)
        assertEquals("alice@example.invalid", client.accountName)
        assertNotNull(capturedApiCookieHeader)
        assertTrue(capturedApiCookieHeader!!.contains("SESSIONID=sess_cloud_01"))
        assertEquals("sonork_01", innerTransport.cookieHeaderFor(URI("https://open.e.189.cn/api/logbox")).substringAfter("SONORK=").substringBefore(";"))

        // 2) Cross-restart partial multi-part download restoration & resume
        val tempRoot = Files.createTempDirectory("cloudtune-resume-test").toFile()
        try {
            val store = AccountStore(tempRoot)
            val accountId = "alice@example.invalid"
            val paths = store.paths(accountId)
            val totalBytes = 600_000
            val fullData = ByteArray(totalBytes) { ((it * 13) and 0xFF).toByte() }
            val taskId = "download:android-resume-01"
            val safeKey = Cloud189Protocol.sanitizeFileName(taskId)
            val stagedPart = File(paths.stagingDir, "$safeKey.part")
            stagedPart.writeBytes(fullData.copyOfRange(0, 420_000))
            File(paths.stagingDir, "$safeKey.part.intervals.json").writeText(
                """[{"start":0,"endExclusive":420000}]""",
                Charsets.UTF_8
            )

            paths.transfersFile.writeText(
                """[{"schemaVersion":2,"taskId":"$taskId","accountId":"$accountId","trackId":"t1","fileName":"Concert.flac","relativeSubpath":"Concert.flac","totalSize":$totalBytes,"partCount":2,"state":"running","completedIntervals":[{"start":0,"endExclusive":420000}]}]""",
                Charsets.UTF_8
            )

            val observedRanges = Collections.synchronizedList(mutableListOf<String>())
            val limiter = GlobalTransferLimiter(8)
            val engine = TransferEngine(
                limiter = limiter,
                opener = { _, rangeHeader ->
                    if (rangeHeader != null) observedRanges += rangeHeader
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/$totalBytes", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(fullData.copyOfRange(0, 1))
                        )
                    } else {
                        val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)!!
                        val start = parsed.start.toInt()
                        val end = (parsed.end ?: (totalBytes - 1).toLong()).toInt()
                        val slice = fullData.copyOfRange(start, end + 1)
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes $start-$end/$totalBytes", "content-length" to slice.size.toString()),
                            bodyStream = ByteArrayInputStream(slice)
                        )
                    }
                },
                urlResolver = { "https://media.example.invalid/concert.flac" }
            )

            engine.restorePersistedDownloads(accountId, paths.stagingDir, paths.transfersFile)
            val restored = engine.snapshot().items.first { it.id == taskId }
            assertEquals("paused", restored.state)
            assertTrue(restored.canResume)
            assertEquals(420_000L, restored.transferredBytes)

            val exportedOut = File(tempRoot, "exported-Concert.flac")
            engine.resumeTransfer(taskId, paths.stagingDir, paths.transfersFile) { staged, _, _, _ ->
                staged.copyTo(exportedOut, overwrite = true)
                exportedOut.absolutePath
            }

            awaitUntil {
                engine.snapshot().items.firstOrNull { it.id == taskId }?.state == "completed"
            }
            val finished = engine.snapshot().items.first { it.id == taskId }
            assertEquals("completed", finished.state)
            assertArrayEquals(fullData, exportedOut.readBytes())
            assertTrue(observedRanges.contains("bytes=420000-599999"))
            assertFalse(observedRanges.contains("bytes=0-299999"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }


    @Test
    fun verifyCompletedDownloadIsolationZeroPiiCoalescingAndActiveStreamTeardown(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-isolation-coalesce").toFile()
        try {
            val store = AccountStore(tempRoot)
            val payload = ByteArray(32_768) { (it and 0xFF).toByte() }
            val probeCalls = AtomicInteger(0)
            val limiter = GlobalTransferLimiter(8)
            val engine = TransferEngine(
                limiter = limiter,
                opener = { _, rangeHeader ->
                    if (rangeHeader == "bytes=0-0") {
                        probeCalls.incrementAndGet()
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/${payload.size}", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(payload.copyOfRange(0, 1))
                        )
                    } else {
                        delay(50L)
                        OpenedUpstreamStream(
                            statusCode = 200,
                            headers = mapOf("content-length" to payload.size.toString()),
                            bodyStream = ByteArrayInputStream(payload)
                        )
                    }
                },
                urlResolver = { "https://media.example.invalid/shared.flac" }
            )

            // 1) Zero PII in transfers.json and completed download purged on cancelAll
            val aliceId = "alice_private_13800138000@example.invalid"
            val alicePaths = store.paths(aliceId)
            val track = TrackSummary("t-shared", "Shared.flac", "Music", payload.size.toLong())
            val outFile = File(tempRoot, "out-Shared.flac")
            val dlId = engine.enqueueExportDownload(
                accountId = aliceId,
                track = track,
                relativeSubpath = "Shared.flac",
                parallelThreads = 2,
                stagingRootDir = alicePaths.stagingDir,
                manifestsFile = alicePaths.transfersFile
            ) { staged, _, _, _ ->
                staged.copyTo(outFile, overwrite = true)
                outFile.absolutePath
            }
            if (alicePaths.transfersFile.isFile) {
                val raw = alicePaths.transfersFile.readText(Charsets.UTF_8)
                assertFalse(raw.contains("alice_private"))
                assertFalse(raw.contains("13800138000"))
            }
            awaitUntil {
                engine.snapshot().items.firstOrNull { it.id == dlId }?.state == "completed"
            }
            assertEquals("completed", engine.snapshot().items.first { it.id == dlId }.state)
            engine.cancelAll(aliceId)
            assertTrue("Completed downloads for Alice must be cleared on logout", engine.snapshot().items.isEmpty())

            // 2) Concurrent prefetch + playback downloadTrackToCache coalesces onto single upstream download
            probeCalls.set(0)
            val cm = CacheManager(alicePaths.cacheDir)
            val d1 = async {
                engine.downloadTrackToCache(track, cm, 4, 256L * 1024L * 1024L, "prefetch", alicePaths.bucketHash)
            }
            delay(15L)
            val d2 = async {
                engine.downloadTrackToCache(track, cm, 8, 256L * 1024L * 1024L, "playback", alicePaths.bucketHash)
            }
            val f1 = d1.await()
            val f2 = d2.await()
            assertEquals(f1.canonicalPath, f2.canonicalPath)
            assertArrayEquals(payload, f1.readBytes())
            assertEquals(1, probeCalls.get())

            // Cancelling prefetch right before starting playback MUST NOT delete active .parts shards
            val cancelRaceTrack = TrackSummary("t-cancel-race", "CancelRace.flac", "Music", payload.size.toLong())
            val isolatedScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
            val cancelledPrefetch = isolatedScope.async {
                engine.downloadTrackToCache(cancelRaceTrack, cm, 2, 256L * 1024L * 1024L, "prefetch", alicePaths.bucketHash)
            }
            delay(15L)
            cancelledPrefetch.cancel()
            val freshPlaybackFile = engine.downloadTrackToCache(
                cancelRaceTrack,
                cm,
                4,
                256L * 1024L * 1024L,
                "playback",
                alicePaths.bucketHash
            )
            runCatching { cancelledPrefetch.await() }
            assertArrayEquals(payload, freshPlaybackFile.readBytes())

            // 3) LocalStreamServer accept-loop isolation on opener error + immediate active stream teardown on revokeAllSources
            val failNextOpen = AtomicBoolean(true)
            val firstChunkRead = AtomicBoolean(false)
            LocalStreamServer(
                limiter = limiter,
                opener = { _, _ ->
                    if (failNextOpen.compareAndSet(true, false)) {
                        throw CloudTuneException("upstream file is gone", httpStatusCode = 404)
                    }
                    OpenedUpstreamStream(
                        statusCode = 200,
                        headers = mapOf("content-length" to payload.size.toString()),
                        bodyStream = object : InputStream() {
                            private var idx = 0
                            override fun read(): Int {
                                if (idx < 4096) {
                                    val b = payload[idx++].toInt() and 0xFF
                                    if (idx == 4096) firstChunkRead.set(true)
                                    return b
                                }
                                Thread.sleep(15_000L)
                                return if (idx < payload.size) (payload[idx++].toInt() and 0xFF) else -1
                            }
                        }
                    )
                }
            ).use { server ->
                val liveDest = cm.cacheFile("live-2", "live2.flac")
                val liveUrl = server.registerSource(
                    StreamSourceRegistration(
                        accountHash = "acctLive",
                        trackId = "live-2",
                        remoteUrl = "https://media.example.invalid/live2.flac",
                        cacheDestination = liveDest,
                        expectedSize = payload.size.toLong(),
                        fileName = "live2.flac",
                        cacheLimitBytes = 256L * 1024L * 1024L
                    ),
                    cacheManager = cm
                )
                // First request fails for good -> 502 without killing accept loop
                val errConn = URL(liveUrl).openConnection() as HttpURLConnection
                assertEquals(502, errConn.responseCode)

                // Second request streams 4096 bytes then blocks; revokeAllSources tears it down immediately without caching
                val readerJob = async(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        (URL(liveUrl).openConnection() as HttpURLConnection).inputStream.use { it.readBytes().size }
                    }.getOrDefault(0)
                }
                awaitUntil { firstChunkRead.get() }
                val t0 = System.nanoTime()
                server.revokeAllSources("acctLive")
                val received = readerJob.await()
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                assertTrue("Active stream should tear down promptly (< 3000ms, elapsed=${elapsedMs}ms)", elapsedMs < 3000L)
                assertTrue(received < payload.size)
                delay(50L)
                assertNull(cm.existingCachedFile("live-2"))
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyAnonymousAccountKeySubfolderExportRetryCapAndServiceSurvival(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-vm-android").toFile()
        try {
            val sessionIdx = AtomicInteger(1)
            val failDownloadUrl = AtomicBoolean(false)
            val downloadUrlCalls = AtomicInteger(0)

            val mockTransport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    return when {
                        url.contains("getSessionForPC.action") -> {
                            val idx = sessionIdx.get()
                            val b = """{"res_code":0,"accessToken":"at_$idx","refreshToken":"rt_$idx","sessionKey":"sk_$idx","sessionSecret":"ss_$idx"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("listFiles.action") -> {
                            val b = when {
                                url.contains("folderId=cd1") ->
                                    """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"t-cd1","name":"01. Song.flac","size":1024}]}}"""
                                url.contains("folderId=cd2") ->
                                    """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"t-cd2","name":"01. Song.flac","size":1024}]}}"""
                                else ->
                                    """{"res_code":0,"fileListAO":{"count":2,"folderList":[{"id":"cd1","name":"CD 1"},{"id":"cd2","name":"CD 2"}],"fileList":[]}}"""
                            }
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getFileDownloadUrl.action") -> {
                            if (url.contains("fileId=t-fail")) {
                                downloadUrlCalls.incrementAndGet()
                                if (failDownloadUrl.get()) {
                                    throw CloudTuneException("transient network glitch")
                                }
                            }
                            val b = """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/song.mp3"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    }
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }

            val store = AccountStore(tempRoot)
            val runtime = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = Cloud189Client(mockTransport),
                accountStore = store,
                limiter = GlobalTransferLimiter(8),
                enableLiveLoops = true
            )
            runtime.retryBaseDelayMs = 5L
            val primaryVm = CloudTuneViewModel(runtime = runtime)

            // 1) Two accounts omitting loginName get display "天翼云盘用户" with distinct storage keys
            sessionIdx.set(1)
            runtime.completeEmbeddedWebLogin("https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=1", emptyMap())
            awaitUntil { runtime.isAuthenticated && runtime.cloudBrowser.payload != null }
            assertEquals("天翼云盘用户", runtime.accountName)
            val key1 = runtime.accountStorageKey
            assertNotNull("key1 should be assigned", key1)
            assertFalse("key1 should not be default display name", key1 == "天翼云盘用户")
            store.saveLibrary(key1!!, listOf(TrackSummary("u1", "User1.flac", "CD 1", 100L)))

            runtime.logout()
            sessionIdx.set(2)
            runtime.completeEmbeddedWebLogin("https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=2", emptyMap())
            awaitUntil { runtime.isAuthenticated && runtime.cloudBrowser.payload != null }
            val key2 = runtime.accountStorageKey
            assertNotNull("key2 should be assigned", key2)
            assertFalse("key1 and key2 must differ: $key1 vs $key2", key1 == key2)
            assertTrue("Account 2 library must be empty, got ${runtime.tracks}", runtime.tracks.isEmpty())

            // 2) Real subfolder names & distinct relative export subpaths
            runtime.browseTo(BrowserScope.CLOUD, "cd1", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("cd1", "CD 1")))
            awaitUntil { runtime.cloudBrowser.payload?.currentFolderId == "cd1" }
            assertEquals("CD 1", runtime.cloudBrowser.payload?.currentFolderName)
            assertEquals("CD 1", runtime.cloudBrowser.payload?.audioFiles?.firstOrNull()?.folderPath)

            runtime.enqueueCurrentFolderDownloadWithExporter { _, subpath, _, _ -> subpath }
            awaitUntil { runtime.transferSnapshot.items.any { it.path == "CD 1/01. Song.flac" } }
            runtime.browseTo(BrowserScope.CLOUD, "cd2", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("cd2", "CD 2")))
            awaitUntil { runtime.cloudBrowser.payload?.currentFolderId == "cd2" }
            assertEquals("CD 2", runtime.cloudBrowser.payload?.currentFolderName)
            runtime.enqueueCurrentFolderDownloadWithExporter { _, subpath, _, _ -> subpath }
            awaitUntil { runtime.transferSnapshot.items.any { it.path == "CD 2/01. Song.flac" } }
            val queuedPaths = runtime.transferSnapshot.items.mapNotNull { it.path }.toSet()
            assertTrue("Expected CD 1 subpath in $queuedPaths", queuedPaths.contains("CD 1/01. Song.flac"))
            assertTrue("Expected CD 2 subpath in $queuedPaths", queuedPaths.contains("CD 2/01. Song.flac"))

            // 3) Retry cap enforcement (1 initial + 6 retries = 7 total, never infinite)
            runtime.updatePlaybackMode(PlaybackMode.STREAM_CACHE)
            failDownloadUrl.set(true)
            downloadUrlCalls.set(0)
            val transientTrack = TrackSummary("t-fail", "Transient.mp3", "CD 2", 1024L)
            runtime.playTrack(transientTrack)
            awaitUntil { runtime.statusMessage?.contains("已停止自动重试") == true }
            assertEquals(1 + PlaybackDecisionPolicy.MAX_RECOVERY_ATTEMPTS, downloadUrlCalls.get())
            assertTrue("Expected retry stop status, got: ${runtime.statusMessage}", runtime.statusMessage?.contains("已停止自动重试") == true)

            // ExoPlayer network "Source error" MUST NOT be misclassified as unsupported local codec
            runtime.handlePlaybackError(TrackSummary("t-src", "Network.flac", "CD 1", 1024L), "Source error", wasLoopback = false)
            assertFalse("Source error must not claim codec unsupported: ${runtime.statusMessage}", runtime.statusMessage?.contains("不受系统解码器支持") == true)
            runtime.openVideoInApp(TrackSummary("v-1", "Clip.mp4", "CD 1", 2048L))
            runtime.lastInAppVideoJob?.join()

            // 4) Multi-ViewModel attach/detach ref-counting + ViewModel.onCleared() survival
            val secondaryVm = CloudTuneViewModel(runtime = runtime)
            secondaryVm.onCleared()
            failDownloadUrl.set(false)
            val q1 = TrackSummary("q1", "Queue1.mp3", "CD 1", 1024L)
            val q2 = TrackSummary("q2", "Queue2.mp3", "CD 1", 1024L)
            runtime.tracks = listOf(q1, q2)
            runtime.shuffle = false
            runtime.playTrack(q1)
            runtime.lastPlaybackJob?.join()
            awaitUntil { runtime.currentTrackId == "q1" }

            primaryVm.onCleared()
            assertNotNull("SkipNext callback must survive ViewModel.onCleared()", PlaybackSessionBridge.onSkipNext)
            assertNotNull("LocalStreamServer must remain open after ViewModel.onCleared()", runtime.streamServer)
            // Verify LocalStreamServer port is still actively accepting TCP connections after onCleared()
            val probeAfterClear = URL("http://127.0.0.1:${runtime.streamServer!!.port}/not-a-token").openConnection() as HttpURLConnection
            assertEquals(404, probeAfterClear.responseCode)

            PlaybackSessionBridge.onSkipNext?.invoke()
            runtime.lastPlaybackJob?.join()
            awaitUntil { runtime.currentTrackId == "q2" && runtime.lastPreparedPlaybackUrl?.startsWith("cloudtune://stream/") == true }
            assertEquals("q2", runtime.currentTrackId)
            assertTrue(
                "Expected in-process cloudtune stream URI, got ${runtime.lastPreparedPlaybackUrl}",
                runtime.lastPreparedPlaybackUrl?.startsWith("cloudtune://stream/") == true
            )

            runtime.logout()
            runtime.streamServer.close()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyBootstrapSingleFlightDecoupledBrowsersActiveTrackAndCheckedSettings(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-s1b-contract").toFile()
        try {
            val refreshCalls = AtomicInteger(0)
            val transport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    return when {
                        url.contains("refreshToken.do") -> {
                            refreshCalls.incrementAndGet()
                            delay(40L)
                            val b = """{"res_code":0,"accessToken":"at_boot","refreshToken":"rt_boot_2"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getSessionForPC.action") -> {
                            val b = """{"res_code":0,"loginName":"audiophile@example.invalid","sessionKey":"sk_boot","sessionSecret":"ss_boot","refreshToken":"rt_boot_2"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("listFiles.action") -> {
                            val b = when {
                                url.contains("folderId=jazz") ->
                                    """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"cloud-jazz","name":"Solo.flac","size":2048}]}}"""
                                url.contains("folderId=video") ->
                                    """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"vid-live","name":"Live.mp4","size":4096}]}}"""
                                else ->
                                    """{"res_code":0,"fileListAO":{"count":2,"folderList":[{"id":"jazz","name":"Jazz"},{"id":"video","name":"Video"}],"fileList":[]}}"""
                            }
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getFileDownloadUrl.action") -> {
                            val b = """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/solo.flac"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    }
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }

            var savedCred = PersistedRefreshCredential.createOrNull("rt_boot_1", "audiophile@example.invalid")
            val memCredStore = object : CredentialStore {
                override fun loadCredential(): PersistedRefreshCredential? = savedCred
                override fun saveCredential(credential: PersistedRefreshCredential) { savedCred = credential }
                override fun clearCredential() { savedCred = null }
            }

            val store = AccountStore(tempRoot)
            val runtime = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = Cloud189Client(transport),
                accountStore = store,
                credentialStore = memCredStore,
                limiter = GlobalTransferLimiter(8),
                enableLiveLoops = true
            )

            // 1) Concurrent cold-start bootstrap() from MainActivity + PlaybackService exchanges token ONCE
            listOf(
                runtime.bootstrap(),
                runtime.bootstrap(),
                runtime.bootstrap(),
                runtime.bootstrap()
            ).awaitAll()
            assertEquals("Concurrent bootstrap must refresh token only once", 1, refreshCalls.get())
            assertTrue(runtime.isAuthenticated)

            // 2) Cloud & Video browsers stay decoupled; playing ad-hoc cloud track survives folder changes and NEVER uses accountName as artist
            runtime.browseTo(BrowserScope.CLOUD, "jazz", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("jazz", "Jazz")))
            runtime.browseTo(BrowserScope.VIDEO, "video", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("video", "Video")))
            awaitUntil {
                runtime.cloudBrowser.payload?.currentFolderId == "jazz" && runtime.videoBrowser.payload?.currentFolderId == "video"
            }
            val jazzTrack = runtime.cloudBrowser.payload!!.audioFiles.first()
            runtime.updatePlaybackMode(PlaybackMode.STREAM_CACHE)
            runtime.playTrack(jazzTrack)
            runtime.lastPlaybackJob?.join()
            awaitUntil { runtime.currentTrackId == "cloud-jazz" }
            assertEquals("cloud-jazz", runtime.currentTrack?.id)
            assertNull("Account email must never be used as artist fallback", runtime.nowPlayingArtist)

            runtime.browseTo(BrowserScope.CLOUD, null, listOf(BreadcrumbItem.ROOT))
            awaitUntil { runtime.cloudBrowser.payload?.isRoot == true }
            assertEquals("Active track must survive cloud folder navigation", "cloud-jazz", runtime.currentTrack?.id)
            assertEquals("Video browser must stay on video folder", "video", runtime.videoBrowser.payload?.currentFolderId)

            // 3) Queue availability syncs with LoopMode.OFF vs Play Next queue
            val s1 = TrackSummary("s1", "01.flac", "Album", 100L)
            val s2 = TrackSummary("s2", "02.flac", "Album", 100L)
            runtime.tracks = listOf(s1, s2)
            runtime.shuffle = false
            runtime.loopMode = LoopMode.OFF
            runtime.playTrack(s2)
            runtime.lastPlaybackJob?.join()
            awaitUntil { runtime.currentTrackId == "s2" }
            assertFalse("End of queue with LoopMode.OFF must disable skip next", PlaybackSessionBridge.canSkipNext)
            assertTrue("Second item must allow skip previous", PlaybackSessionBridge.canSkipPrevious)
            runtime.playNext(s1)
            assertTrue("Enqueuing Play Next must enable skip next immediately", PlaybackSessionBridge.canSkipNext)

            // 4) Settings write failure keeps draft & committedSettings intact and reports error instead of claiming success
            val acctPaths = store.paths(runtime.accountStorageKey!!)
            acctPaths.settingsFile.delete()
            acctPaths.settingsFile.mkdirs()
            val prevLimit = runtime.committedSettings.cacheLimitMb
            runtime.cacheLimitDraft = "4096"
            runtime.commitCacheLimitDraft()
            assertTrue(runtime.statusMessage?.contains("保存设置失败") == true)
            runtime.statusMessage = null
            assertFalse("Async write failure must return false", runtime.commitCacheLimitDraftAsync())
            assertEquals(prevLimit, runtime.committedSettings.cacheLimitMb)
            assertEquals("4096", runtime.cacheLimitDraft)
            assertTrue(runtime.statusMessage?.contains("保存设置失败") == true)
            runtime.downloadThreadsDraft = "10"
            runtime.cacheThreadsDraft = "5"
            assertFalse("Async thread write failure must return false", runtime.commitTransferThreadsDraftAsync())
            assertEquals("59:59", CloudTuneFormatters.formatClock(3599.9))
            assertEquals("2:05:30", CloudTuneFormatters.formatClock(7530.0))

            // 5) No-proxy external video never leaks raw https:// URL, and logout resets UI dialog/module state
            val noProxyRuntime = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = Cloud189Client(transport),
                accountStore = store,
                credentialStore = memCredStore,
                limiter = GlobalTransferLimiter(8),
                enableLiveLoops = false,
                ioDispatcher = Dispatchers.IO
            )
            noProxyRuntime.bootstrap().await()
            noProxyRuntime.cacheLimitDraft = "8192"
            assertFalse("Dispatchers.IO write failure must return false", noProxyRuntime.commitCacheLimitDraftAsync())

            runtime.activeModule = ModuleTab.SETTINGS
            runtime.isShowingWebLoginDialog = true
            runtime.logout()
            assertEquals(ModuleTab.MUSIC, runtime.activeModule)
            assertFalse(runtime.isShowingWebLoginDialog)
            runtime.streamServer?.close()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyLogoutBootstrapRaceBrowserGenerationLoginWarningWriteThroughAndQueueConsumption(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-r14-android").toFile()
        try {
            var slowFolderEntered = CompletableDeferred<Unit>()
            var slowFolderRelease = CompletableDeferred<Unit>()
            val transport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    return when {
                        url.contains("refreshToken.do") -> {
                            val b = """{"res_code":0,"accessToken":"at_r14","refreshToken":"rt_r14_next"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getSessionForPC.action") -> {
                            val b = """{"res_code":0,"loginName":"r14@example.invalid","sessionKey":"sk_r14","sessionSecret":"ss_r14","refreshToken":"rt_r14_next"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("listFiles.action") -> {
                            when {
                                url.contains("folderId=slow-a") -> {
                                    slowFolderEntered.complete(Unit)
                                    slowFolderRelease.await()
                                    val b = """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"slow-1","name":"Slow.flac","size":1024}]}}"""
                                    CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                                }
                                url.contains("folderId=fast-b") -> {
                                    val b = """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"fast-1","name":"Fast.flac","size":1024}]}}"""
                                    CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                                }
                                else -> {
                                    val b = """{"res_code":0,"fileListAO":{"count":0,"folderList":[],"fileList":[]}}"""
                                    CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                                }
                            }
                        }
                        url.contains("getFileDownloadUrl.action") -> {
                            val b = """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/track.flac"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    }
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }

            val savedCred = java.util.concurrent.atomic.AtomicReference(
                PersistedRefreshCredential.createOrNull("rt_r14_init", "r14@example.invalid")
            )
            val failSave = AtomicBoolean(false)
            val delayClearMs = AtomicInteger(0)
            val gatedCredStore = object : CredentialStore {
                override fun loadCredential(): PersistedRefreshCredential? = savedCred.get()
                override fun saveCredential(credential: PersistedRefreshCredential) {
                    if (failSave.get()) {
                        throw CloudTuneException("Keystore 写入受阻")
                    }
                    savedCred.set(credential)
                }
                override fun clearCredential() {
                    val waitMs = delayClearMs.get()
                    if (waitMs > 0) {
                        Thread.sleep(waitMs.toLong())
                    }
                    savedCred.set(null)
                }
            }

            val store = AccountStore(tempRoot)
            val ioRuntime = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = Cloud189Client(transport),
                accountStore = store,
                credentialStore = gatedCredStore,
                limiter = GlobalTransferLimiter(8),
                enableLiveLoops = false,
                ioDispatcher = Dispatchers.IO
            )

            // Issue 2a: logout() followed immediately by bootstrap() awaits cookieCleanupDeferred and NEVER restores logged-out session
            ioRuntime.bootstrap().await()
            assertTrue(ioRuntime.isAuthenticated)
            delayClearMs.set(80)
            ioRuntime.logout()
            val racingBoot = ioRuntime.bootstrap()
            racingBoot.await()
            ioRuntime.cookieCleanupDeferred?.await()
            assertFalse("Immediate bootstrap() after logout() must not resurrect session", ioRuntime.isAuthenticated)
            assertNull(savedCred.get())

            // Issue 2b: logout() with slow cookieCleanupDeferred followed immediately by completeEmbeddedWebLogin()
            // MUST NOT let stale cookieCleanupDeferred wipe the newly saved login credential or let bootstrap() race
            savedCred.set(PersistedRefreshCredential.createOrNull("rt_r14_seed2", "r14@example.invalid"))
            delayClearMs.set(0)
            ioRuntime.bootstrap().await()
            assertTrue(ioRuntime.isAuthenticated)
            delayClearMs.set(80)
            ioRuntime.logout()
            val supersededBoot = ioRuntime.bootstrap()
            ioRuntime.completeEmbeddedWebLogin(
                "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=relogin",
                emptyMap()
            )
            awaitUntil { ioRuntime.isAuthenticated }
            runCatching { supersededBoot.await() }
            ioRuntime.cookieCleanupDeferred?.await()
            assertTrue("Rapid re-login after logout must stay authenticated", ioRuntime.isAuthenticated)
            assertNotNull("Prior logout cleanup must NOT delete newly saved login credential", savedCred.get())
            delayClearMs.set(0)

            // Issue 8: Credential save warning preserved in completeEmbeddedWebLogin statusMessage
            val rt = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = Cloud189Client(transport),
                accountStore = store,
                credentialStore = gatedCredStore,
                limiter = GlobalTransferLimiter(8),
                enableLiveLoops = false
            )
            failSave.set(true)
            rt.completeEmbeddedWebLogin(
                "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=warn",
                emptyMap()
            )
            awaitUntil { rt.isAuthenticated && rt.statusMessage?.contains("天翼官方网页一键登录成功") == true }
            assertTrue("Expected credential warning in statusMessage, got: ${rt.statusMessage}", rt.statusMessage?.contains("登录凭据保存异常") == true)
            failSave.set(false)

            // Issue 3: Out-of-order browseTo keeps newer folder, and post-logout completion does not mutate state
            rt.browseTo(BrowserScope.CLOUD, "slow-a", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("slow-a", "SlowA")))
            withTimeout(5000L) { slowFolderEntered.await() }
            rt.browseTo(BrowserScope.CLOUD, "fast-b", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("fast-b", "FastB")))
            awaitUntil { rt.cloudBrowser.payload?.currentFolderId == "fast-b" }
            slowFolderRelease.complete(Unit)
            delay(30L)
            assertEquals("Older folder response must not overwrite newer folder", "fast-b", rt.cloudBrowser.payload?.currentFolderId)
            assertNull(rt.busyLabel)

            slowFolderEntered = CompletableDeferred()
            slowFolderRelease = CompletableDeferred()
            rt.browseTo(BrowserScope.VIDEO, "slow-a", listOf(BreadcrumbItem.ROOT, BreadcrumbItem("slow-a", "SlowA")))
            withTimeout(5000L) { slowFolderEntered.await() }
            rt.logout()
            slowFolderRelease.complete(Unit)
            rt.cookieCleanupDeferred?.await()
            delay(30L)
            assertNull(rt.videoBrowser.payload)
            assertNull(rt.busyLabel)

            // Re-login for write-through and queue consumption checks
            rt.completeEmbeddedWebLogin(
                "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=ok",
                emptyMap()
            )
            awaitUntil { rt.isAuthenticated && rt.statusMessage?.contains("天翼官方网页一键登录成功") == true }
            val acctKey = rt.accountStorageKey!!

            // Issue 5: handleWriteThroughCompleted refreshes cacheUsageBytes & metadata for active track, and rejects stale track/generation
            val songA = TrackSummary("wt-a", "SongA.flac", "AlbumA", 128L)
            val songB = TrackSummary("wt-b", "CurrentSongB.flac", "AlbumB", 1024L)
            rt.updatePlaybackMode(PlaybackMode.STREAM_CACHE)
            rt.playTrack(songA)
            rt.lastPlaybackJob?.join()
            awaitUntil { rt.currentTrackId == "wt-a" }
            rt.cacheUsageBytes = 999_999L
            val missingOrRawFile = File(tempRoot, "wt-a.flac")
            rt.handleWriteThroughCompleted(
                accountHash = Cloud189Protocol.accountBucketHash(acctKey),
                trackId = "wt-a",
                localFile = missingOrRawFile
            )
            assertEquals(0L, rt.cacheUsageBytes)
            assertEquals("SongA.flac", rt.nowPlayingTitle)

            rt.playTrack(songB)
            rt.lastPlaybackJob?.join()
            awaitUntil { rt.currentTrackId == "wt-b" }
            rt.handleWriteThroughCompleted(
                accountHash = Cloud189Protocol.accountBucketHash(acctKey),
                trackId = "wt-a",
                localFile = missingOrRawFile
            )
            assertEquals("CurrentSongB.flac", rt.nowPlayingTitle)

            // Issue 12 & 13: togglePlayback() consumes upNextQueue first when currentTrack == null; playFromUpcomingQueue removes manual item
            rt.activeTrack = null
            rt.currentTrackId = null
            val lib1 = TrackSummary("lib-1", "Lib1.flac", "Music", 512L)
            val lib2 = TrackSummary("lib-2", "Lib2.flac", "Music", 512L)
            val queuedCloud = TrackSummary("q-cloud", "QueuedCloud.flac", "Cloud", 512L)
            val manual2 = TrackSummary("manual-2", "Manual2.flac", "Cloud", 512L)
            rt.tracks = listOf(lib1, lib2)
            rt.shuffle = false
            rt.loopMode = LoopMode.OFF
            rt.playNext(manual2)
            rt.playNext(queuedCloud)
            assertEquals(listOf("q-cloud", "manual-2"), rt.upNextQueue.map { it.id })

            rt.togglePlayback()
            rt.lastPlaybackJob?.join()
            awaitUntil { rt.currentTrackId == "q-cloud" }
            assertEquals("q-cloud", rt.currentTrack?.id)
            assertEquals(listOf("manual-2"), rt.upNextQueue.map { it.id })

            rt.playFromUpcomingQueue(manual2)
            rt.lastPlaybackJob?.join()
            awaitUntil { rt.currentTrackId == "manual-2" }
            assertEquals("manual-2", rt.currentTrack?.id)
            assertTrue(rt.upNextQueue.isEmpty())

            rt.playAdjacent(1)
            awaitUntil { rt.currentTrackId == "lib-1" }
            assertEquals("lib-1", rt.currentTrack?.id)
        } finally {
            tempRoot.deleteRecursively()
        }
    }


    @Test
    fun verifyPrematureZeroByteEofRetryCapCorruptIndexRebuildAndResilientLibrary(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-slice2-engines").toFile()
        try {
            // 1) Premature 0-byte EOF retry cap in TransferEngine (1 initial + 4 retries = 5 part opens, never infinite)
            val partOpens = AtomicInteger(0)
            val limiter = GlobalTransferLimiter(4)
            val eofEngine = TransferEngine(
                limiter = limiter,
                opener = { _, rangeHeader ->
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/4096", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(byteArrayOf(0x11))
                        )
                    } else {
                        partOpens.incrementAndGet()
                        // Immediate EOF (-1) with 0 bytes read while current <= endInclusive!
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-4095/4096", "content-length" to "4096"),
                            bodyStream = ByteArrayInputStream(ByteArray(0))
                        )
                    }
                },
                urlResolver = { "https://media.example.invalid/eof.flac" }
            ).also { it.retryDelayBaseMs = 2L }

            val eofCache = CacheManager(File(tempRoot, "eof-cache"))
            var failedCleanly = false
            withTimeout(5_000L) {
                try {
                    eofEngine.downloadTrackToCache(
                        track = TrackSummary("trk-eof", "Eof.flac", "Music", 4096L),
                        cacheManager = eofCache,
                        parallelThreads = 1,
                        cacheLimitBytes = 64L * 1024L * 1024L
                    )
                } catch (_: IOException) {
                    failedCleanly = true
                }
            }
            assertTrue("Premature 0-byte EOF must fail cleanly after retry cap", failedCleanly)
            assertEquals(1 + TransferEngine.MAX_PART_RETRIES, partOpens.get())
            assertNull(eofCache.existingCachedFile("trk-eof"))

            // 2) Corrupt index.json rebuild preserving valid cached tracks + throttled index.json flushes
            val rebuildDir = File(tempRoot, "rebuild-cache")
            val fakeClock = AtomicLong(1_700_000_000_000L)
            val cmSeed = CacheManager(rebuildDir, clockMs = { fakeClock.get() })
            val bytesA = ByteArray(2048) { 0x3A }
            val bytesB = ByteArray(3072) { 0x5B }
            val fileA = cmSeed.cacheFile("track-1", "Aria - Take 1.flac").apply { writeBytes(bytesA) }
            val fileB = cmSeed.cacheFile("31384910", "Waltz.wav").apply { writeBytes(bytesB) }
            cmSeed.recordCompletedFile("track-1", fileA, bytesA.size.toLong(), 64L * 1024L * 1024L)
            cmSeed.recordCompletedFile("31384910", fileB, bytesB.size.toLong(), 64L * 1024L * 1024L)

            val strayPart = File(rebuildDir, "orphan.flac.part").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val strayTmp = File(rebuildDir, ".index.json.stale.tmp").apply { writeText("stale") }
            val externalVideoDir = File(rebuildDir, CacheManager.EXTERNAL_VIDEO_DIR_NAME).apply { mkdirs() }
            val abandonedVideo = File(externalVideoDir, "old.mkv").apply { writeBytes(bytesA); setLastModified(1_700_000_000_000L) }
            val playingVideo = File(externalVideoDir, "playing.mkv").apply { writeBytes(bytesB) }
            cmSeed.indexFile.writeText("{corrupt-json-payload", Charsets.UTF_8)

            val cmRebuilt = CacheManager(rebuildDir, clockMs = { fakeClock.get() })
            assertFalse(strayPart.exists())
            assertFalse(strayTmp.exists())
            awaitUntil { !abandonedVideo.exists() }
            assertTrue("A video this process handed out may still be playing", playingVideo.isFile)
            assertEquals((bytesA.size + bytesB.size).toLong(), cmRebuilt.usageBytes())
            val repairedJson = JSONObject(cmRebuilt.indexFile.readText(Charsets.UTF_8))
            assertEquals(2, repairedJson.length())
            assertArrayEquals(bytesA, cmRebuilt.existingCachedFile("track-1")!!.readBytes())
            assertArrayEquals(bytesB, cmRebuilt.existingCachedFile("31384910")!!.readBytes())

            // Throttled flush check: < 16 hits within < 5_000ms does NOT rewrite index.json; >= 5_000ms flushes
            val baselineIndexText = cmRebuilt.indexFile.readText(Charsets.UTF_8)
            fakeClock.addAndGet(200L)
            repeat(5) {
                assertNotNull(cmRebuilt.existingCachedFile("31384910"))
            }
            assertEquals("Under-threshold hits must throttle index.json disk writes", baselineIndexText, cmRebuilt.indexFile.readText(Charsets.UTF_8))
            fakeClock.addAndGet(CacheManager.DIRTY_FLUSH_INTERVAL_MS + 10L)
            assertNotNull(cmRebuilt.existingCachedFile("31384910"))
            val flushedJson = JSONObject(cmRebuilt.indexFile.readText(Charsets.UTF_8))
            fileB.appendBytes(byteArrayOf(1))
            assertNull("A read-only lookup must not hand out a file whose length no longer matches the index", cmRebuilt.peekCachedFile("31384910"))
            fileB.writeBytes(bytesB)
            assertEquals(fileB, cmRebuilt.peekCachedFile("31384910"))
            assertEquals(fakeClock.get(), flushedJson.getJSONObject("31384910").getLong("lastAccessedMs"))

            // 3) Resilient per-item AccountStore.loadLibrary decoding + .migrated-v2 marker
            val storeRoot = File(tempRoot, "acct-store")
            val store = AccountStore(storeRoot)
            assertTrue(File(storeRoot, AccountStore.MIGRATED_V2_MARKER).isFile)
            val acct = "resilient@example.invalid"
            val acctPaths = store.paths(acct)
            acctPaths.libraryFile.writeText(
                """[
                    {"id":"ok-1","name":"First.flac","folderPath":"Disc 1","sizeBytes":1024,"modifiedAt":"2026-11-01"},
                    null,
                    "not-an-object",
                    {"name":"MissingId.flac","sizeBytes":512},
                    {"id":"","name":"BlankId.flac","sizeBytes":512},
                    {"id":"ok-2","name":"Second.wav","folderPath":"Disc 2","sizeBytes":2048,"modifiedAt":null}
                ]""",
                Charsets.UTF_8
            )
            val loadedTracks = store.loadLibrary(acct)
            assertEquals(listOf("ok-1", "ok-2"), loadedTracks.map { it.id })
            assertEquals("2026-11-01", loadedTracks[0].modifiedAt)
            assertNull(loadedTracks[1].modifiedAt)

            // 4) Orphaned staging/ cleanup AFTER loading manifests + batch enqueueExportDownloads without .merged
            val refTaskId = "download:keep-01"
            val refSafe = Cloud189Protocol.sanitizeFileName(refTaskId)
            val refPartFile = File(acctPaths.stagingDir, "$refSafe.part").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val refSidecarFile = File(acctPaths.stagingDir, "$refSafe.part.intervals.json").apply {
                writeText("""[{"start":0,"endExclusive":4}]""", Charsets.UTF_8)
            }
            val orphanPartsDir = File(acctPaths.stagingDir, "download_orphan-99.parts").apply { mkdirs() }
            File(orphanPartsDir, "0000.part").writeBytes(byteArrayOf(9, 9))
            val staleMerged = File(acctPaths.stagingDir, "download_old.merged").apply { writeBytes(byteArrayOf(7)) }
            acctPaths.transfersFile.writeText(
                """[{"schemaVersion":2,"taskId":"$refTaskId","trackId":"t-keep","fileName":"Keep.flac","relativeSubpath":"Keep.flac","totalSize":16,"partCount":1,"state":"paused","completedIntervals":[{"start":0,"endExclusive":4}]}]""",
                Charsets.UTF_8
            )

            val batchPayload = ByteArray(1024) { (it and 0x7F).toByte() }
            val batchEngine = TransferEngine(
                limiter = GlobalTransferLimiter(8),
                opener = { _, rangeHeader ->
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/${batchPayload.size}", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(batchPayload.copyOfRange(0, 1))
                        )
                    } else {
                        OpenedUpstreamStream(
                            statusCode = 200,
                            headers = mapOf("content-length" to batchPayload.size.toString()),
                            bodyStream = ByteArrayInputStream(batchPayload)
                        )
                    }
                },
                urlResolver = { "https://media.example.invalid/$it.flac" }
            )
            batchEngine.restorePersistedDownloads(acct, acctPaths.stagingDir, acctPaths.transfersFile)
            assertTrue("Referenced .part file must survive staging cleanup", refPartFile.isFile)
            assertTrue("Referenced .part.intervals.json sidecar must survive staging cleanup", refSidecarFile.isFile)
            assertFalse("Unreferenced .parts directory must be cleaned up", orphanPartsDir.exists())
            assertFalse("Stale .merged file must be cleaned up", staleMerged.exists())

            val exportedFiles = ConcurrentHashMap<String, ByteArray>()
            val batchIds = batchEngine.enqueueExportDownloads(
                accountId = acct,
                items = (1..3).map { idx ->
                    ExportDownloadItem(
                        track = TrackSummary("b-$idx", "Batch$idx.flac", "Batch", batchPayload.size.toLong()),
                        relativeSubpath = "Batch/Batch$idx.flac"
                    )
                },
                parallelThreads = 2,
                stagingRootDir = acctPaths.stagingDir,
                manifestsFile = acctPaths.transfersFile,
                exporter = StagedFileExporter { stagedFile, relativeSubpath, _, _ ->
                    exportedFiles[relativeSubpath] = stagedFile.readBytes()
                    relativeSubpath
                }
            )
            assertEquals(3, batchIds.size)
            awaitUntil {
                batchIds.all { id -> batchEngine.snapshot().items.firstOrNull { it.id == id }?.state == "completed" }
            }
            assertEquals(3, exportedFiles.size)
            exportedFiles.values.forEach { assertArrayEquals(batchPayload, it) }
            assertTrue(acctPaths.stagingDir.list().orEmpty().none { it.endsWith(".merged") })

            // 5) Explicit StatusKind (never guessing from "失败" in song titles)
            val fixture = RepresentativeFixture.fromJsonString(locateContractsFile("representative-state.json").readText(Charsets.UTF_8))
            val errFixtureRt = CloudTuneAppRuntime.fixture(SnapshotScene.ERROR_BANNER, fixture)
            assertEquals(StatusKind.ERROR, errFixtureRt.statusKind)
            val musicFixtureRt = CloudTuneAppRuntime.fixture(SnapshotScene.MUSIC, fixture)
            assertEquals(StatusKind.INFO, musicFixtureRt.statusKind)
            musicFixtureRt.playNext(TrackSummary("song-fail-word", "失败者的飞翔.flac", "Music", 1024L))
            assertEquals(StatusKind.INFO, musicFixtureRt.statusKind)
            musicFixtureRt.cacheLimitDraft = "10"
            assertFalse(musicFixtureRt.commitCacheLimitDraftAsync())
            assertEquals(StatusKind.ERROR, musicFixtureRt.statusKind)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyRapidPlayTrackSwitchLogoutRaceAndDerivedStateIsolation(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-slice3-race").toFile()
        try {
            val gateByTrackId = ConcurrentHashMap<String, Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>>()
            val transport = object : CloudHttpTransport {
                override suspend fun send(
                    url: String,
                    method: String,
                    headers: Map<String, String>,
                    formBody: List<Pair<String, String>>?
                ): CloudHttpResponse {
                    return when {
                        url.contains("refreshToken.do") -> {
                            val b = """{"res_code":0,"accessToken":"at_s3","refreshToken":"rt_s3"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getSessionForPC.action") -> {
                            val b = """{"res_code":0,"loginName":"race@example.invalid","sessionKey":"sk_s3","sessionSecret":"ss_s3","refreshToken":"rt_s3"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("listFiles.action") -> {
                            val b = """{"res_code":0,"fileListAO":{"count":0,"folderList":[],"fileList":[]}}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        url.contains("getFileDownloadUrl.action") -> {
                            val fileId = url.substringAfter("fileId=").substringBefore("&")
                            gateByTrackId[fileId]?.let { (entered, release) ->
                                entered.complete(Unit)
                                release.await()
                            }
                            val b = """{"res_code":0,"fileDownloadUrl":"https://media.example.invalid/$fileId.flac"}"""
                            CloudHttpResponse(200, emptyMap(), b.toByteArray(Charsets.UTF_8))
                        }
                        else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    }
                }
                override fun importCookieHeader(domainUrl: String, cookieHeader: String?) {}
                override fun clearCookies() {}
            }

            var savedCred = PersistedRefreshCredential.createOrNull("rt_s3_init", "race@example.invalid")
            val memCredStore = object : CredentialStore {
                override fun loadCredential(): PersistedRefreshCredential? = savedCred
                override fun saveCredential(credential: PersistedRefreshCredential) { savedCred = credential }
                override fun clearCredential() { savedCred = null }
            }
            val runtime = CloudTuneAppRuntime(
                appContext = null,
                cloudClient = Cloud189Client(transport),
                accountStore = AccountStore(tempRoot),
                credentialStore = memCredStore,
                limiter = GlobalTransferLimiter(8),
                enableLiveLoops = true,
                ioDispatcher = Dispatchers.IO
            )
            try {
                runtime.bootstrap().await()
                assertTrue(runtime.isAuthenticated)
                runtime.updatePlaybackMode(PlaybackMode.STREAM_CACHE)

                val tracks = (1..4).map { idx ->
                    TrackSummary("rapid-$idx", "0$idx. Rapid.flac", "Album", 2048L)
                }
                runtime.tracks = tracks
                runtime.shuffle = true
                runtime.shuffleOrderIds = listOf("rapid-3", "rapid-1", "rapid-4", "rapid-2")

                // 1) derivedStateOf memoization: 5 Hz currentTime ticks never rebuild visibleTracks/orderedBaseTracks/upcomingTracks
                val visibleBefore = runtime.visibleTracks
                val orderedBefore = runtime.orderedBaseTracks
                val upcomingBefore = runtime.upcomingTracks
                for (tick in 1..20) {
                    runtime.currentTime = tick * 0.2
                }
                assertSame(visibleBefore, runtime.visibleTracks)
                assertSame(orderedBefore, runtime.orderedBaseTracks)
                assertSame(upcomingBefore, runtime.upcomingTracks)
                assertFalse(runtime.hasUncommittedCacheDraft)
                assertFalse(runtime.hasUncommittedThreadDrafts)
                runtime.cacheLimitDraft = "2048"
                assertTrue(runtime.hasUncommittedCacheDraft)
                runtime.downloadThreadsDraft = "12"
                assertTrue(runtime.hasUncommittedThreadDrafts)
                runtime.syncDraftsFromCommitted()
                assertFalse(runtime.hasUncommittedCacheDraft)
                assertFalse(runtime.hasUncommittedThreadDrafts)

                // 2) Rapid playTrack(t1..t4) switching while earlier URL resolutions finish out-of-order
                val g1 = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
                val g2 = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
                val g3 = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
                gateByTrackId["rapid-1"] = g1
                gateByTrackId["rapid-2"] = g2
                gateByTrackId["rapid-3"] = g3

                runtime.playTrack(tracks[0])
                withTimeout(10_000L) { g1.first.await() }
                runtime.playTrack(tracks[1])
                withTimeout(10_000L) { g2.first.await() }
                runtime.playTrack(tracks[2])
                withTimeout(10_000L) { g3.first.await() }
                runtime.playTrack(tracks[3])

                awaitUntil { runtime.nowPlayingTitle == "04. Rapid.flac" && runtime.loadingTrackId == null }
                // Now release stale tracks 1..3 in reverse order; none may overwrite track 4 or leak stream sources
                g3.second.complete(Unit)
                g2.second.complete(Unit)
                g1.second.complete(Unit)
                delay(40L)
                assertEquals("rapid-4", runtime.currentTrackId)
                assertEquals("04. Rapid.flac", runtime.nowPlayingTitle)
                assertEquals(1, runtime.streamServer!!.registeredSourceCount())

                // 3) Rapid playTrack switch immediately racing against logout()
                val gLogout = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
                gateByTrackId["rapid-logout"] = gLogout
                val raceTrack = TrackSummary("rapid-logout", "LogoutRace.flac", "Album", 2048L)
                runtime.playTrack(tracks[0])
                runtime.playTrack(raceTrack)
                withTimeout(10_000L) { gLogout.first.await() }
                runtime.logout()
                gLogout.second.complete(Unit)
                runtime.cookieCleanupDeferred?.await()
                delay(40L)

                assertFalse(runtime.isAuthenticated)
                assertNull(runtime.currentTrack)
                assertNull(runtime.currentTrackId)
                assertNull(runtime.activeTrack)
                assertNull(runtime.nowPlayingTitle)
                assertNull(runtime.loadingTrackId)
                assertFalse(runtime.isPlaying)
                assertFalse(runtime.canTogglePlayback)
                assertEquals(0, runtime.streamServer.registeredSourceCount())
                assertEquals("已退出登录并清理当前会话", runtime.statusMessage)
            } finally {
                runtime.streamServer?.close()
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyCrossRestartFourPartMidwayPauseAndByteExactResume(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-4part-resume").toFile()
        try {
            val store = AccountStore(tempRoot)
            val accountId = "multipart@example.invalid"
            val paths = store.paths(accountId)
            val totalBytes = 800_000
            val fullData = ByteArray(totalBytes) { idx ->
                ((idx * 73 + (idx ushr 8) * 19 + 11) and 0xFF).toByte()
            }
            val midwayReachedCount = AtomicInteger(0)
            val closedPartsCount = AtomicInteger(0)
            val releaseBlockedParts = CompletableDeferred<Unit>()

            val engine1 = TransferEngine(
                limiter = GlobalTransferLimiter(8),
                opener = { _, rangeHeader ->
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/$totalBytes", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(fullData.copyOfRange(0, 1))
                        )
                    } else {
                        val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)!!
                        val start = parsed.start.toInt()
                        val end = (parsed.end ?: (totalBytes - 1).toLong()).toInt()
                        val slice = fullData.copyOfRange(start, end + 1)
                        if (start == 0) {
                            // Part 0 completes fully before pause
                            OpenedUpstreamStream(
                                statusCode = 206,
                                headers = mapOf(
                                    "content-range" to "bytes $start-$end/$totalBytes",
                                    "content-length" to slice.size.toString()
                                ),
                                bodyStream = ByteArrayInputStream(slice)
                            )
                        } else {
                            // Parts 1, 2, 3 each flush 75_000 bytes to disk then stall mid-way until paused
                            OpenedUpstreamStream(
                                statusCode = 206,
                                headers = mapOf(
                                    "content-range" to "bytes $start-$end/$totalBytes",
                                    "content-length" to slice.size.toString()
                                ),
                                bodyStream = object : InputStream() {
                                    private var pos = 0
                                    private var counted = false
                                    override fun read(): Int {
                                        val single = ByteArray(1)
                                        val n = read(single, 0, 1)
                                        return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
                                    }
                                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                                        if (pos >= 75_000) {
                                            if (!counted) {
                                                counted = true
                                                midwayReachedCount.incrementAndGet()
                                            }
                                            runBlocking {
                                                withTimeout(15_000L) { releaseBlockedParts.await() }
                                            }
                                            throw IOException("paused mid-part")
                                        }
                                        val allowed = minOf(len, 75_000 - pos, slice.size - pos)
                                        if (allowed <= 0) return -1
                                        System.arraycopy(slice, pos, b, off, allowed)
                                        pos += allowed
                                        return allowed
                                    }
                                },
                                onClose = { closedPartsCount.incrementAndGet() }
                            )
                        }
                    }
                },
                urlResolver = { "https://media.example.invalid/4part.flac" }
            )

            val track = TrackSummary("trk-4p", "Symphony_4Part.flac", "Classical", totalBytes.toLong())
            val taskId = engine1.enqueueExportDownload(
                accountId = accountId,
                track = track,
                relativeSubpath = "Classical/Symphony_4Part.flac",
                parallelThreads = 4,
                stagingRootDir = paths.stagingDir,
                manifestsFile = paths.transfersFile
            ) { staged, _, _, _ -> staged.absolutePath }

            awaitUntil {
                midwayReachedCount.get() == 3 &&
                    (engine1.snapshot().items.firstOrNull { it.id == taskId }?.transferredBytes ?: 0L) >= 425_000L
            }
            engine1.pauseTransfer(taskId, paths.transfersFile)
            releaseBlockedParts.complete(Unit)
            awaitUntil { closedPartsCount.get() == 3 }
            assertEquals("paused", engine1.snapshot().items.first { it.id == taskId }.state)

            // Simulate process restart with a brand-new TransferEngine
            val resumedRanges = Collections.synchronizedList(mutableListOf<String>())
            val engine2 = TransferEngine(
                limiter = GlobalTransferLimiter(8),
                opener = { _, rangeHeader ->
                    if (rangeHeader != null) resumedRanges += rangeHeader
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/$totalBytes", "content-length" to "1"),
                            bodyStream = ByteArrayInputStream(fullData.copyOfRange(0, 1))
                        )
                    } else {
                        val parsed = RangeHeaderValidator.parseRequestRange(rangeHeader)!!
                        val start = parsed.start.toInt()
                        val end = (parsed.end ?: (totalBytes - 1).toLong()).toInt()
                        val slice = fullData.copyOfRange(start, end + 1)
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf(
                                "content-range" to "bytes $start-$end/$totalBytes",
                                "content-length" to slice.size.toString()
                            ),
                            bodyStream = ByteArrayInputStream(slice)
                        )
                    }
                },
                urlResolver = { "https://media.example.invalid/4part-resumed.flac" }
            )

            engine2.restorePersistedDownloads(accountId, paths.stagingDir, paths.transfersFile)
            val restored = engine2.snapshot().items.first { it.id == taskId }
            assertEquals("paused", restored.state)
            assertTrue(restored.canResume)
            assertEquals(425_000L, restored.transferredBytes)

            val exportedFile = File(tempRoot, "Symphony_4Part_Exported.flac")
            engine2.resumeTransfer(taskId, paths.stagingDir, paths.transfersFile) { staged, _, _, _ ->
                staged.copyTo(exportedFile, overwrite = true)
                exportedFile.absolutePath
            }

            awaitUntil {
                engine2.snapshot().items.firstOrNull { it.id == taskId }?.state == "completed"
            }
            assertArrayEquals("4-part cross-restart resume must produce byte-exact output", fullData, exportedFile.readBytes())
            assertFalse("Completed part 0 must not be re-downloaded", resumedRanges.contains("bytes=0-199999"))
            assertTrue(resumedRanges.contains("bytes=275000-399999"))
            assertTrue(resumedRanges.contains("bytes=475000-599999"))
            assertTrue(resumedRanges.contains("bytes=675000-799999"))
            val safeKey = Cloud189Protocol.sanitizeFileName(taskId)
            assertFalse("Staging .parts must be removed after export", File(paths.stagingDir, "$safeKey.parts").exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyAnonymousAccountSwitchBlocksCrossAccountRetryAndExportPermitNeverLeaks(): Unit = runBlocking {
        // 1) Switching between two anonymous (loginName == null) accounts must NOT retry stale Account 1 request under Account 2
        val firstListEntered = CompletableDeferred<Unit>()
        val allowFirstListReturn = CompletableDeferred<Unit>()
        val usedSessionKeys = java.util.Collections.synchronizedList(mutableListOf<String>())

        val client = Cloud189Client(transport = object : CloudHttpTransport {
            override suspend fun send(
                url: String,
                method: String,
                headers: Map<String, String>,
                formBody: List<Pair<String, String>>?
            ): CloudHttpResponse {
                return when {
                    url.contains("anon1") -> CloudHttpResponse(
                        statusCode = 200,
                        headers = emptyMap(),
                        body = """{"res_code":0,"accessToken":"at_anon1","refreshToken":"rt_anon1","sessionKey":"sk_anon1","sessionSecret":"ss_anon1"}""".toByteArray()
                    )
                    url.contains("anon2") -> CloudHttpResponse(
                        statusCode = 200,
                        headers = emptyMap(),
                        body = """{"res_code":0,"accessToken":"at_anon2","refreshToken":"rt_anon2","sessionKey":"sk_anon2","sessionSecret":"ss_anon2"}""".toByteArray()
                    )
                    url.contains("listFiles.action") -> {
                        val sk = headers["SessionKey"].orEmpty()
                        usedSessionKeys.add(sk)
                        if (sk == "sk_anon1") {
                            firstListEntered.complete(Unit)
                            allowFirstListReturn.await()
                            CloudHttpResponse(200, emptyMap(), """{"res_code":-1,"errorCode":"InvalidSessionKey"}""".toByteArray())
                        } else {
                            CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileListAO":{"folderList":[],"fileList":[]}}""".toByteArray())
                        }
                    }
                    else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
                }
            }

            override fun importCookieHeader(domainUrl: String, cookieHeader: String?) = Unit
            override fun clearCookies() = Unit
        })

        val (s1, _) = client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=anon1")
        assertNull(s1.activeSession.loginName)

        val staleRequest = async(Dispatchers.IO) {
            runCatching { client.listRemoteFolder(folderId = null) }
        }
        firstListEntered.await()

        // Switch to a DIFFERENT anonymous account (also loginName == null) while staleRequest is in flight
        client.clearSessionImmediate()
        val (s2, _) = client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html?paras=anon2")
        assertNull(s2.activeSession.loginName)

        allowFirstListReturn.complete(Unit)
        val staleOutcome = staleRequest.await()
        assertTrue("Stale anonymous request must fail rather than retrying under Account 2", staleOutcome.isFailure)
        assertEquals("Account 2 credentials must never be used by Account 1 retry", listOf("sk_anon1"), usedSessionKeys.toList())

        // 2) Rapid enqueue + pause burst across 12 export tasks must never leak exportTaskSemaphore permits, and updatedExportTreeUri updates manifest
        val tempRoot = Files.createTempDirectory("cloudtune-permit-test").toFile()
        try {
            val payload = ByteArray(1024) { 0x33 }
            val engine = TransferEngine(
                limiter = GlobalTransferLimiter(8),
                opener = { _, rangeHeader ->
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(206, mapOf("content-range" to "bytes 0-0/1024", "content-length" to "1"), ByteArrayInputStream(payload, 0, 1))
                    } else {
                        OpenedUpstreamStream(200, mapOf("content-length" to "1024"), ByteArrayInputStream(payload))
                    }
                },
                urlResolver = { "https://media.example.invalid/permit.flac" }
            )
            val store = AccountStore(tempRoot)
            val acct = "permit@example.invalid"
            val paths = store.paths(acct)
            val batch = (1..12).map { idx ->
                ExportDownloadItem(TrackSummary("p-$idx", "Permit$idx.flac", "M", 1024L), "Permit$idx.flac")
            }
            val ids = engine.enqueueExportDownloads(
                accountId = acct,
                items = batch,
                parallelThreads = 1,
                stagingRootDir = paths.stagingDir,
                manifestsFile = paths.transfersFile,
                exportTreeUri = "content://old.invalid/tree/1"
            ) { staged, _, _, _ ->
                Thread.sleep(25)
                staged.absolutePath
            }
            // Immediately pause the first 8 tasks to exercise cancellation race around LAZY start()
            ids.take(8).forEach { id -> engine.pauseTransfer(id, paths.transfersFile) }

            // Resume all paused tasks with a newly selected SAF tree URI — all 12 must reach completed (proving 0 leaked permits!)
            val observedTreeUris = java.util.Collections.synchronizedSet(mutableSetOf<String>())
            ids.take(8).forEach { id ->
                if (engine.snapshot().items.firstOrNull { it.id == id }?.state != "completed") {
                    engine.resumeTransfer(
                        id = id,
                        stagingRootDir = paths.stagingDir,
                        manifestsFile = paths.transfersFile,
                        updatedExportTreeUri = "content://new.invalid/tree/2"
                    ) { staged, _, _, treeUri ->
                        if (treeUri != null) observedTreeUris.add(treeUri)
                        staged.absolutePath
                    }
                }
            }
            awaitUntil {
                engine.snapshot().items.count { it.state == "completed" } == 12
            }
            assertTrue(observedTreeUris.contains("content://new.invalid/tree/2"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifySnapshotAndCancelAllTolerateTheOnlyStatusDisappearing() {
        val engine = TransferEngine(limiter = GlobalTransferLimiter(2), urlResolver = { "" })
        val status = TransferStatus(id = "stream:solo", label = "solo", kind = "stream", state = "streaming")
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val toggler = kotlin.concurrent.thread {
            while (!stop.get()) {
                engine.updateExternalTransferStatus(status.id, status)
                engine.updateExternalTransferStatus(status.id, null)
            }
        }
        try {
            repeat(200_000) {
                assertTrue(engine.snapshot().items.size <= 1)
                engine.cancelAll("alice@example.invalid")
            }
        } finally {
            stop.set(true)
            toggler.join()
        }
    }

    @Test
    fun verifyExternalSpeedDropToZeroIsPushedInsideThrottleWindow() {
        val engine = TransferEngine(limiter = GlobalTransferLimiter(1), nanoClock = { 1L }, urlResolver = { "" })
        val pushedSpeeds = mutableListOf<Long>()
        engine.setOnActivityChange { snapshot, _ -> pushedSpeeds += snapshot.totalSpeedBytesPerSecond }
        val streaming = TransferStatus("stream:t1", "a.flac", "stream", "streaming", bytesPerSecond = 900L, transferredBytes = 10L)
        engine.updateExternalTransferStatus("stream:t1", streaming)
        engine.updateExternalTransferStatus("stream:t1", streaming.copy(bytesPerSecond = 800L))
        engine.updateExternalTransferStatus("stream:t1", streaming.copy(bytesPerSecond = 0L))
        assertEquals("Only the final zero may bypass the 200 ms throttle", listOf(900L, 0L), pushedSpeeds)
    }

    /** One remote file whose content and version tests can swap; [requests] lists the ranges asked for. */
    private class ReplaceableRemote(@Volatile var body: ByteArray, @Volatile var etag: String? = null) {
        val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
        /** Lets a test cut a response short or swap the file once it was opened. */
        @Volatile var wrapBody: (InputStream) -> InputStream = { it }

        fun engine() = TransferEngine(
            limiter = GlobalTransferLimiter(8),
            opener = { _, rangeHeader ->
                val sent = body
                val range = RangeHeaderValidator.parseRequestRange(rangeHeader)!!
                val start = range.start.toInt()
                val end = minOf(range.end ?: Long.MAX_VALUE, sent.size - 1L).toInt()
                val isProbe = rangeHeader == "bytes=0-0"
                val headers = mapOf(
                    "content-range" to "bytes $start-$end/${sent.size}",
                    "content-length" to (end - start + 1).toString()
                ) + etag?.let { mapOf("etag" to it) }.orEmpty()
                val stream = ByteArrayInputStream(sent, start, end - start + 1)
                if (!isProbe) requests += rangeHeader!!
                OpenedUpstreamStream(206, headers, if (isProbe) stream else wrapBody(stream))
            },
            urlResolver = { "https://media.example.invalid/replaced.flac" }
        ).apply { retryDelayBaseMs = 1L }
    }

    private fun TransferEngine.enqueueReplaceable(
        paths: AccountPaths,
        listedSize: Int,
        parallelThreads: Int = 1,
        exporter: StagedFileExporter
    ): String =
        enqueueExportDownload(
            accountId = "replaced@example.invalid",
            track = TrackSummary("replaced", "Replaced.flac", "Q", listedSize.toLong()),
            relativeSubpath = "Q/Replaced.flac",
            parallelThreads = parallelThreads,
            stagingRootDir = paths.stagingDir,
            manifestsFile = paths.transfersFile,
            exporter = exporter
        )

    private suspend fun TransferEngine.resumeAndRead(id: String, paths: AccountPaths): ByteArray {
        val exported = AtomicReference<ByteArray>()
        resumeTransfer(id, paths.stagingDir, paths.transfersFile) { staged, _, _, _ ->
            exported.set(staged.readBytes())
            "ok"
        }
        awaitUntil { snapshot().items.first { it.id == id }.state == "completed" }
        return exported.get()
    }

    @Test
    fun verifyExportKilledMidwayResumesOnlyTheSameRemoteFile(): Unit = runBlocking {
        val oldBytes = ByteArray(300_000) { 1 }
        val sameLength = ByteArray(300_000) { 2 }

        /** Kills the app after 100 000 bytes, swaps the remote file and returns the export and the ranges it asked for. */
        suspend fun exportAcrossKill(
            newBytes: ByteArray,
            etags: Pair<String?, String?>,
            listedSize: Int = oldBytes.size,
            savedByOldApp: Boolean = false
        ): Pair<ByteArray, List<String>> {
            val tempRoot = Files.createTempDirectory("cloudtune-export-killed").toFile()
            val release = CompletableDeferred<Unit>()
            try {
                val paths = AccountStore(File(tempRoot, "live")).paths("replaced@example.invalid")
                val stalled = CompletableDeferred<Unit>()
                val remote = ReplaceableRemote(oldBytes, etags.first)
                remote.wrapBody = { body ->
                    object : java.io.FilterInputStream(body) {
                        private var sent = 0
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (sent == 100_000) {
                                stalled.complete(Unit)
                                runBlocking { withTimeout(15_000L) { release.await() } }
                                throw IOException("killed")
                            }
                            return super.read(b, off, minOf(len, 100_000 - sent)).also { sent += it }
                        }
                    }
                }
                val killed = remote.engine()
                val id = killed.enqueueReplaceable(paths, listedSize) { _, _, _, _ -> "never" }
                withTimeout(10_000L) { stalled.await() }
                File(tempRoot, "live").copyRecursively(File(tempRoot, "afterKill"))
                killed.cancelAll("replaced@example.invalid")
                release.complete(Unit)

                val afterKill = AccountStore(File(tempRoot, "afterKill")).paths("replaced@example.invalid")
                if (savedByOldApp) {
                    val saved = org.json.JSONArray(afterKill.transfersFile.readText())
                    assertEquals("\"v1\"", saved.getJSONObject(0).remove("etag"))
                    afterKill.transfersFile.writeText(saved.toString())
                }
                val next = ReplaceableRemote(newBytes, etags.second)
                val engine = next.engine()
                engine.restorePersistedDownloads("replaced@example.invalid", afterKill.stagingDir, afterKill.transfersFile)
                assertEquals(100_000L, engine.snapshot().items.single().transferredBytes)
                return engine.resumeAndRead(id, afterKill) to next.requests.toList()
            } finally {
                release.complete(Unit)
                tempRoot.deleteRecursively()
            }
        }

        val resumed = listOf("bytes=100000-299999")
        val same = exportAcrossKill(oldBytes, "\"v1\"" to "\"v1\"")
        assertArrayEquals(oldBytes, same.first)
        assertEquals(resumed, same.second)

        val weak = exportAcrossKill(oldBytes, "W/\"v1\"" to "W/\"v1\"")
        assertArrayEquals(oldBytes, weak.first)
        assertEquals("An unchanged weak ETag keeps the progress", resumed, weak.second)

        val unversioned = exportAcrossKill(oldBytes, null to null)
        assertArrayEquals(oldBytes, unversioned.first)
        assertEquals("Without versions the length decides", resumed, unversioned.second)

        val savedByOldApp = exportAcrossKill(oldBytes, "\"v1\"" to "\"v1\"", savedByOldApp = true)
        assertArrayEquals(oldBytes, savedByOldApp.first)
        assertEquals("A list saved before versions were recorded keeps its progress", resumed, savedByOldApp.second)

        assertArrayEquals(sameLength, exportAcrossKill(sameLength, "\"v1\"" to "\"v2\"").first)
        assertArrayEquals(sameLength, exportAcrossKill(sameLength, "W/\"v1\"" to "W/\"v2\"").first)
        val shorter = ByteArray(260_000) { 2 }
        assertArrayEquals(shorter, exportAcrossKill(shorter, null to null).first)
        val longer = ByteArray(340_000) { 2 }
        assertArrayEquals("A length learnt from the first probe survives the kill", longer, exportAcrossKill(longer, null to null, listedSize = 0).first)
    }

    @Test
    fun verifyWeakEtagExportStillUsesParallelConnections(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-export-weak").toFile()
        try {
            val paths = AccountStore(tempRoot).paths("replaced@example.invalid")
            val remote = ReplaceableRemote(ByteArray(800_000) { (it % 251).toByte() }, etag = "W/\"v1\"")
            val open = java.util.concurrent.CountDownLatch(4)
            val sawAllOpen = AtomicBoolean(true)
            remote.wrapBody = { body ->
                open.countDown()
                if (!open.await(5L, java.util.concurrent.TimeUnit.SECONDS)) sawAllOpen.set(false)
                body
            }
            val engine = remote.engine()
            val exported = AtomicReference<ByteArray>()
            val id = engine.enqueueReplaceable(paths, remote.body.size, parallelThreads = 4) { staged, _, _, _ ->
                exported.set(staged.readBytes())
                "ok"
            }
            awaitUntil(timeoutMs = 15_000L) { engine.snapshot().items.first { it.id == id }.state == "completed" }
            assertArrayEquals(remote.body, exported.get())
            assertTrue("Four ranges must be open at the same time", sawAllOpen.get())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyExportStopsWhenTheRemoteFileChangesBetweenSlices(): Unit = runBlocking {
        for ((newBytes, etags) in listOf(
            ByteArray(3_000_000) { 2 } to listOf("\"v1\"", "\"v2\""),
            ByteArray(3_200_000) { 2 } to listOf(null, null)
        )) {
            val tempRoot = Files.createTempDirectory("cloudtune-export-swapped").toFile()
            try {
                val paths = AccountStore(tempRoot).paths("replaced@example.invalid")
                val remote = ReplaceableRemote(ByteArray(3_000_000) { 1 }, etags[0])
                remote.wrapBody = { body ->
                    remote.body = newBytes
                    remote.etag = etags[1]
                    body
                }
                val engine = remote.engine()
                val exports = AtomicInteger(0)
                val id = engine.enqueueReplaceable(paths, 3_000_000) { _, _, _, _ -> exports.incrementAndGet().toString() }
                awaitUntil { !engine.snapshot().items.first { it.id == id }.isActive }
                assertEquals("failed: 云端文件在下载途中已更新，请重新下载", engine.snapshot().items.first { it.id == id }.state)
                assertEquals(0, exports.get())
                assertArrayEquals(newBytes, engine.resumeAndRead(id, paths))
            } finally {
                tempRoot.deleteRecursively()
            }
        }
    }

    @Test
    fun verifyQueuedExportSurvivesAPauseOrDeleteThatCannotBeSaved(): Unit = runBlocking {
        val actions = listOf<TransferEngine.(String, AccountPaths, File) -> Unit>(
            { id, _, manifestsFile -> pauseTransfer(id, manifestsFile) },
            { id, paths, manifestsFile -> deleteTransfer(id, paths.stagingDir, manifestsFile) }
        )
        for (action in actions) {
            val tempRoot = Files.createTempDirectory("cloudtune-export-unsaved").toFile()
            try {
                val online = AtomicBoolean(true)
                val backOnline = CompletableDeferred<Unit>()
                val releaseSlots = CompletableDeferred<Unit>()
                val resolving = AtomicInteger(0)
                val engine = TransferEngine(
                    limiter = GlobalTransferLimiter(8),
                    opener = { _, _ -> OpenedUpstreamStream(200, mapOf("content-length" to "4"), ByteArrayInputStream(ByteArray(4))) },
                    isOnline = { online.get() },
                    awaitOnline = { backOnline.await() },
                    urlResolver = {
                        if (!releaseSlots.isCompleted) {
                            resolving.incrementAndGet()
                            releaseSlots.await()
                            throw IOException("connection lost")
                        }
                        "https://media.example.invalid/$it.flac"
                    }
                )
                val paths = AccountStore(tempRoot).paths("unsaved@example.invalid")
                val ids = engine.enqueueExportDownloads(
                    accountId = "unsaved@example.invalid",
                    items = (0..TransferEngine.MAX_CONCURRENT_EXPORT_JOBS).map {
                        ExportDownloadItem(TrackSummary("t$it", "t$it.flac", "Q", 4L), "Q/t$it.flac")
                    },
                    parallelThreads = 1,
                    stagingRootDir = paths.stagingDir,
                    manifestsFile = paths.transfersFile
                ) { _, _, _, _ -> "ok" }
                fun stateOf(id: String) = engine.snapshot().items.firstOrNull { it.id == id }?.state
                awaitUntil { resolving.get() == TransferEngine.MAX_CONCURRENT_EXPORT_JOBS && stateOf(ids.last()) == "queued" }

                // The write fails only after the slots ahead were given up and the queued task had its turn.
                val fullDisk = object : File(paths.transfersFile.path) {
                    override fun isDirectory(): Boolean {
                        online.set(false)
                        releaseSlots.complete(Unit)
                        val deadline = System.nanoTime() + 2_000_000_000L
                        while (stateOf(ids.last()) != "waiting_network" && System.nanoTime() < deadline) Thread.sleep(5L)
                        return true
                    }
                }
                assertThrows(IOException::class.java) { engine.action(ids.last(), paths, fullDisk) }
                // Back online too early, the runs ahead would report their lost connection as a real failure.
                awaitUntil { ids.all { stateOf(it) == "waiting_network" } }
                online.set(true)
                backOnline.complete(Unit)
                awaitUntil { ids.all { stateOf(it) == "completed" } }
            } finally {
                tempRoot.deleteRecursively()
            }
        }
    }

    @Test
    fun verifyResumingAnExportThatFinishesMeanwhileKeepsItCompleted(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-export-resume").toFile()
        val releaseExport = java.util.concurrent.CountDownLatch(1)
        try {
            val exporting = CompletableDeferred<Unit>()
            val engine = TransferEngine(
                limiter = GlobalTransferLimiter(8),
                opener = { _, _ -> OpenedUpstreamStream(200, mapOf("content-length" to "4"), ByteArrayInputStream(ByteArray(4))) },
                urlResolver = { "https://media.example.invalid/$it.flac" }
            )
            val paths = AccountStore(tempRoot).paths("resume@example.invalid")
            val exporter = StagedFileExporter { _, _, _, _ ->
                exporting.complete(Unit)
                releaseExport.await(10L, java.util.concurrent.TimeUnit.SECONDS)
                "ok"
            }
            val id = engine.enqueueExportDownloads(
                accountId = "resume@example.invalid",
                items = listOf(ExportDownloadItem(TrackSummary("t", "t.flac", "Q", 4L), "Q/t.flac")),
                parallelThreads = 1,
                stagingRootDir = paths.stagingDir,
                manifestsFile = paths.transfersFile,
                exporter = exporter
            ).single()
            fun state() = engine.snapshot().items.firstOrNull { it.id == id }?.state
            awaitUntil { exporting.isCompleted }
            engine.pauseTransfer(id, paths.transfersFile)

            // The paused run finishes while resuming is still writing the manifest.
            val slowDisk = object : File(paths.transfersFile.path) {
                override fun isDirectory(): Boolean {
                    releaseExport.countDown()
                    val deadline = System.nanoTime() + 2_000_000_000L
                    while (state() != "completed" && System.nanoTime() < deadline) Thread.sleep(5L)
                    return false
                }
            }
            engine.resumeTransfer(id, paths.stagingDir, slowDisk, exporter = exporter)
            assertEquals("completed", state())
            // Nothing is left to come back after a restart.
            awaitUntil { paths.transfersFile.readText() == "[]" }
        } finally {
            releaseExport.countDown()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun verifyExportQueueWaitsOfflineKeepsOrderAndSurvivesManifestWriteFailure(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("cloudtune-export-queue").toFile()
        try {
            val payload = ByteArray(300_000) { (it and 0x7F).toByte() }
            val online = java.util.concurrent.atomic.AtomicBoolean(false)
            val dropMidTransfer = java.util.concurrent.atomic.AtomicBoolean(false)
            val opens = AtomicInteger(0)
            var backOnline = CompletableDeferred<Unit>()
            val engine = TransferEngine(
                limiter = GlobalTransferLimiter(8),
                opener = { _, rangeHeader ->
                    opens.incrementAndGet()
                    if (rangeHeader == "bytes=0-0") {
                        OpenedUpstreamStream(206, mapOf("content-range" to "bytes 0-0/300000", "content-length" to "1"), ByteArrayInputStream(payload, 0, 1))
                    } else if (dropMidTransfer.get()) {
                        online.set(false)
                        throw IOException("connection lost")
                    } else {
                        OpenedUpstreamStream(200, mapOf("content-length" to "300000"), ByteArrayInputStream(payload))
                    }
                },
                isOnline = { online.get() },
                awaitOnline = { backOnline.await() },
                urlResolver = { "https://media.example.invalid/$it.flac" }
            )
            engine.retryDelayBaseMs = 1L
            val paths = AccountStore(tempRoot).paths("queue@example.invalid")
            val exported = Collections.synchronizedList(mutableListOf<String>())
            val exporter = StagedFileExporter { staged, relativeSubpath, _, _ ->
                assertArrayEquals(payload, staged.readBytes())
                exported += relativeSubpath
                "content://exported.invalid/document/1"
            }
            fun enqueue(names: List<String>, manifestsFile: File = paths.transfersFile, target: StagedFileExporter = exporter) =
                engine.enqueueExportDownloads(
                    accountId = "queue@example.invalid",
                    items = names.map { ExportDownloadItem(TrackSummary(it, "$it.flac", "Q", payload.size.toLong()), "Q/$it.flac") },
                    parallelThreads = 1,
                    stagingRootDir = paths.stagingDir,
                    manifestsFile = manifestsFile,
                    exporter = target
                )
            fun statesOf(ids: List<String>) = engine.snapshot().items.filter { it.id in ids }.map { it.state }

            // 1) Offline: every queued task parks without touching the network, then resumes on its own
            val offlineIds = enqueue((1..5).map { "off-$it" })
            awaitUntil { statesOf(offlineIds) == List(5) { "waiting_network" } }
            assertEquals("Items keep enqueue order", offlineIds, engine.snapshot().items.map { it.id })
            val afterRestart = TransferEngine(limiter = GlobalTransferLimiter(1), urlResolver = { "" })
            afterRestart.restorePersistedDownloads("queue@example.invalid", paths.stagingDir, paths.transfersFile)
            assertEquals("Order survives a restart", offlineIds, afterRestart.snapshot().items.map { it.id })
            assertEquals(0, opens.get())
            assertEquals("等待网络", engine.snapshot().items.first().localizedStateLabel)
            assertTrue("Waiting tasks are unfinished", engine.snapshot().hasActiveItems)
            online.set(true)
            backOnline.complete(Unit)
            awaitUntil { statesOf(offlineIds) == List(5) { "completed" } }

            // 2) Losing the network mid-transfer also waits instead of failing
            backOnline = CompletableDeferred()
            dropMidTransfer.set(true)
            val droppedId = enqueue(listOf("drop"))
            awaitUntil { statesOf(droppedId) == listOf("waiting_network") }
            dropMidTransfer.set(false)
            online.set(true)
            backOnline.complete(Unit)
            awaitUntil { statesOf(droppedId) == listOf("completed") }
            assertEquals("Q/drop.flac", engine.snapshot().items.first { it.id == droppedId.first() }.path)

            // 3) A manifest that cannot be written rejects the enqueue instead of leaving ghost tasks
            val countBefore = engine.snapshot().items.size
            org.junit.Assert.assertThrows(IOException::class.java) { enqueue(listOf("ghost"), manifestsFile = paths.stagingDir) }
            assertEquals(countBefore, engine.snapshot().items.size)

            // 4) Outcomes are reported even when the final manifest write fails
            fun breakManifest() {
                paths.transfersFile.delete()
                paths.transfersFile.mkdirs()
            }
            val doneId = enqueue(listOf("done"), target = { _, _, _, _ -> breakManifest(); "ok" })
            awaitUntil { statesOf(doneId) == listOf("completed") }
            paths.transfersFile.delete()
            val failedId = enqueue(listOf("fail"), target = { _, _, _, _ -> breakManifest(); throw CloudTuneException("导出目录授权已失效") })
            awaitUntil { statesOf(failedId) == listOf("failed: 导出目录授权已失效") }
            assertTrue(engine.snapshot().items.first { it.id == failedId.first() }.canResume)

            // 5) Retrying a failed export reuses the finished download, which works without a network
            paths.transfersFile.delete()
            val opensBeforeRetry = opens.get()
            online.set(false)
            engine.resumeTransfer(failedId.first(), paths.stagingDir, paths.transfersFile, exporter = exporter)
            awaitUntil { statesOf(failedId) == listOf("completed") }
            assertEquals(0, opens.get() - opensBeforeRetry)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
