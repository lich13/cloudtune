package com.gosu.cloudtune.ui

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.gosu.cloudtune.core.CacheManager
import com.gosu.cloudtune.core.Cloud189Client
import com.gosu.cloudtune.core.Cloud189Protocol
import com.gosu.cloudtune.core.CloudHttpResponse
import com.gosu.cloudtune.core.CloudTuneException
import com.gosu.cloudtune.core.FolderSelection
import com.gosu.cloudtune.core.LoopMode
import com.gosu.cloudtune.core.PlaybackMode
import com.gosu.cloudtune.core.PlaybackRecoveryState
import com.gosu.cloudtune.core.ScriptedHttpTransport
import com.gosu.cloudtune.core.TrackSummary
import com.gosu.cloudtune.core.advancePlayer
import com.gosu.cloudtune.core.awaitUntil
import com.gosu.cloudtune.data.AccountStore
import com.gosu.cloudtune.media.ExtractedAudioMetadata
import com.gosu.cloudtune.media.PlaybackService
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Runtime behaviour against a scripted player that reports events the way MediaController does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackRuntimeBehaviorTest {

    private class ScriptedController(base: Player) : ForwardingPlayer(base) {
        val listeners = CopyOnWriteArrayList<Player.Listener>()
        var item: MediaItem? = null
        var state = Player.STATE_IDLE
        var wantsPlay = false
        var positionMs = 0L
        var durationMs = 240_000L
        var error: PlaybackException? = null
        var lastStartPositionMs = -1L
        var playCalls = 0
        val startedTitles = CopyOnWriteArrayList<String>()

        private fun mutate(change: () -> Unit) {
            val (oldState, oldPlaying, oldWants) = Triple(state, isPlaying, wantsPlay)
            change()
            if (state != oldState) listeners.forEach { it.onPlaybackStateChanged(state) }
            if (wantsPlay != oldWants) {
                listeners.forEach { it.onPlayWhenReadyChanged(wantsPlay, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) }
            }
            if (isPlaying != oldPlaying) listeners.forEach { it.onIsPlayingChanged(isPlaying) }
        }

        fun moveTo(newState: Int) = mutate { state = newState }

        fun fail(err: PlaybackException) {
            mutate {
                error = err
                state = Player.STATE_IDLE
            }
            listeners.forEach { it.onPlayerError(err) }
        }

        override fun setMediaItem(mediaItem: MediaItem) = setMediaItem(mediaItem, 0L)
        override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
            item = mediaItem
            startedTitles += mediaItem.mediaMetadata.title.toString()
            positionMs = startPositionMs
            lastStartPositionMs = startPositionMs
            error = null
            if (state != Player.STATE_IDLE) moveTo(Player.STATE_BUFFERING)
        }

        override fun prepare() = moveTo(Player.STATE_BUFFERING)
        override fun play() {
            playCalls += 1
            mutate { wantsPlay = true }
        }

        override fun pause() = mutate { wantsPlay = false }
        override fun stop() = moveTo(Player.STATE_IDLE)
        override fun clearMediaItems() {
            item = null
        }

        override fun seekTo(positionMs: Long) {
            this.positionMs = positionMs
        }

        override fun getCurrentMediaItem(): MediaItem? = item
        override fun getCurrentMediaItemIndex(): Int = if (item != null) 0 else -1
        override fun getMediaItemCount(): Int = if (item != null) 1 else 0
        override fun getPlayerError(): PlaybackException? = error
        override fun getPlayWhenReady(): Boolean = wantsPlay
        override fun isPlaying(): Boolean = wantsPlay && state == Player.STATE_READY
        override fun getPlaybackState(): Int = state
        override fun getCurrentPosition(): Long = positionMs
        override fun getDuration(): Long = durationMs
        override fun replaceMediaItem(index: Int, mediaItem: MediaItem) {
            item = mediaItem
        }

        override fun addListener(listener: Player.Listener) {
            listeners += listener
        }

        override fun removeListener(listener: Player.Listener) {
            listeners -= listener
        }
    }

    /** Serves every path with [body]; requests are held until [release] so a transfer can be caught mid-flight. */
    private class HeldUpstream(private val body: ByteArray) : AutoCloseable {
        private val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val release = CountDownLatch(1)
        val requests = CopyOnWriteArrayList<String>()
        val baseUrl = "http://127.0.0.1:${socket.localPort}"

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { client.use { serve(it) } } }
                }
            }
        }

        private fun serve(client: Socket) {
            val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
            val lines = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
            val range = lines.firstOrNull { it.startsWith("Range:", ignoreCase = true) }?.substringAfter('=')?.trim() ?: "0-"
            requests += "${lines.first().split(' ')[1]} $range"
            release.await()
            val start = range.substringBefore('-').toInt()
            val end = range.substringAfter('-').toIntOrNull()?.coerceAtMost(body.size - 1) ?: (body.size - 1)
            client.getOutputStream().apply {
                write(
                    ("HTTP/1.1 206 Partial Content\r\nAccept-Ranges: bytes\r\nETag: \"held\"\r\n" +
                        "Content-Range: bytes $start-$end/${body.size}\r\n" +
                        "Content-Length: ${end - start + 1}\r\nConnection: close\r\n\r\n").toByteArray()
                )
                write(body, start, end - start + 1)
                flush()
            }
        }

        override fun close() {
            release.countDown()
            socket.close()
        }
    }

    private lateinit var root: File
    private lateinit var client: Cloud189Client
    private lateinit var exo: ExoPlayer
    private lateinit var controller: ScriptedController
    private lateinit var rt: CloudTuneAppRuntime
    private val holdUrl = CompletableDeferred<Unit>()
    private var upstream: HeldUpstream? = null
    private var qrPollReply: suspend () -> CloudHttpResponse = { json("""{"status":-11002}""") }

    private val trackA = TrackSummary("trk-a", "Alpha.flac", "Music", 4_000_000L)
    private val trackB = TrackSummary("trk-b", "Beta.flac", "Music", 4_000_000L)

    private fun json(body: String) = CloudHttpResponse(200, emptyMap(), body.toByteArray())

    /** Link requests: `trk-held` waits for [holdUrl], `trk-denied` is refused for good. */
    @Before
    fun setUp() = runBlocking {
        root = Files.createTempDirectory("cloudtune-playback-behavior").toFile()
        val transport = ScriptedHttpTransport { url, _, _, _, _ ->
            when {
                url.contains("getSessionForPC.action") ->
                    json("""{"res_code":0,"loginName":"beh@example.invalid","sessionKey":"sk","sessionSecret":"ss"}""")
                url.contains("getFileDownloadUrl.action") -> {
                    if (url.contains("trk-held")) holdUrl.await()
                    if (url.contains("trk-denied")) throw CloudTuneException("no access", httpStatusCode = 403)
                    val id = Regex("fileId=([^&]+)").find(url)?.groupValues?.get(1)
                    json("""{"res_code":0,"fileDownloadUrl":"${upstream?.baseUrl ?: "http://127.0.0.1:9"}/$id"}""")
                }
                url.contains("listFiles.action") -> {
                    if (url.contains("folderId=dir-held")) holdUrl.await()
                    val id = Regex("folderId=([^&]+)").find(url)?.groupValues?.get(1)
                    json("""{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":[{"id":"in-$id","name":"One.flac","size":4096}]}}""")
                }
                url.contains("unifyLoginForPC") -> CloudHttpResponse(200, emptyMap(), LOGIN_PAGE.toByteArray())
                url.contains("getUUID.do") -> json("""{"uuid":"https://open.example.invalid/qr","encryuuid":"enc"}""")
                url.contains("qrcodeLoginState.do") -> qrPollReply()
                else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
            }
        }
        client = Cloud189Client(transport)
        client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=beh")
        rt = newRuntime(appContext = null)
        exo = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        controller = ScriptedController(exo)
        rt.attachAudioPlayer(controller)
    }

    private suspend fun newRuntime(appContext: Context?, dispatcher: CoroutineDispatcher = Dispatchers.Unconfined) = CloudTuneAppRuntime(
        appContext = appContext,
        cloudClient = client,
        accountStore = AccountStore(root),
        credentialStore = null,
        enableLiveLoops = true,
        dispatcher = dispatcher,
        ioDispatcher = Dispatchers.Unconfined
    ).apply {
        networkMonitor.simulateNetworkTransitionForTest(online = true, transportKey = "wifi", networkHandle = 1L)
        retryBaseDelayMs = 20L
        shuffle = false
        activateAccount("beh@example.invalid", "Behaviour")
    }

    /** Starts over as the app does: with an Android context, and with no controller until a test attaches it. */
    private suspend fun restartWithAndroidContext(dispatcher: CoroutineDispatcher = Dispatchers.Unconfined) {
        closeRuntime()
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).declareComponentUnbindable(ComponentName(app, PlaybackService::class.java))
        rt = newRuntime(app, dispatcher)
    }

    private fun closeRuntime() {
        rt.streamServer?.close()
        rt.networkMonitor.stop()
        rt.scope.cancel()
        // FileProvider remembers the cache folder statically, but every test gets a new one.
        FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.let { (it.get(null) as MutableMap<*, *>).clear() }
    }

    @After
    fun tearDown() {
        closeRuntime()
        upstream?.close()
        exo.release()
        root.deleteRecursively()
    }

    private suspend fun startPlaying(track: TrackSummary, positionMs: Long = 0L) {
        rt.playTrack(track, modeOverride = PlaybackMode.STREAM_CACHE)
        rt.lastPlaybackJob?.join()
        controller.moveTo(Player.STATE_READY)
        controller.positionMs = positionMs
        assertTrue(rt.isPlaying)
    }

    private fun taggedMp3(title: String, coverJpeg: ByteArray): ByteArray {
        fun frame(id: String, payload: ByteArray) =
            id.toByteArray() + ByteBuffer.allocate(6).putInt(payload.size).putShort(0).array() + payload
        val frames = frame("TIT2", byteArrayOf(3) + title.toByteArray()) +
            frame("APIC", byteArrayOf(0) + "image/jpeg".toByteArray() + byteArrayOf(0, 3, 0) + coverJpeg)
        val size = frames.size
        val syncsafe = byteArrayOf((size shr 21 and 127).toByte(), (size shr 14 and 127).toByte(), (size shr 7 and 127).toByte(), (size and 127).toByte())
        return "ID3".toByteArray() + byteArrayOf(3, 0, 0) + syncsafe + frames + ByteArray(512)
    }

    private fun networkDrop() = PlaybackException("socket closed", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)

    @Test
    fun externalPauseWhileBufferingStaysPausedAndExternalPlayRestoresRecovery() = runBlocking {
        startPlaying(trackA, positionMs = 5_000L)

        // Headphones unplugged during a rebuffer: isPlaying is already false, only playWhenReady changes.
        controller.moveTo(Player.STATE_BUFFERING)
        assertTrue(rt.isBuffering)
        controller.pause()
        assertFalse(rt.isBuffering)
        controller.fail(networkDrop())
        delay(80L)
        assertEquals(PlaybackRecoveryState.IDLE, rt.recoveryState)
        assertFalse(controller.wantsPlay)

        // Resumed from the notification: later errors must recover on their own again.
        controller.play()
        controller.prepare()
        controller.moveTo(Player.STATE_READY)
        assertTrue(rt.isPlaying)
        rt.retryBaseDelayMs = 60_000L
        controller.fail(networkDrop())
        assertEquals(PlaybackRecoveryState.BUFFERING_RETRY, rt.recoveryState)
    }

    @Test
    fun externalPauseDuringSwitchKeepsNewTrackPaused() = runBlocking {
        startPlaying(trackA)
        rt.playTrack(trackB.copy(id = "trk-held"), modeOverride = PlaybackMode.STREAM_CACHE)
        assertEquals("trk-held", rt.loadingTrackId)
        controller.pause()
        holdUrl.complete(Unit)
        rt.lastPlaybackJob?.join()
        controller.moveTo(Player.STATE_READY)
        assertFalse(controller.wantsPlay)
        assertFalse(rt.isPlaying)
        assertFalse(rt.isBuffering)
        rt.togglePlayback()
        assertTrue(rt.isPlaying)
    }

    @Test
    fun pauseWhileLoadingHoldsUntilTheControllerConnects() = runBlocking {
        restartWithAndroidContext()
        val held = trackB.copy(id = "trk-held")
        rt.playTrack(held, modeOverride = PlaybackMode.STREAM_CACHE)
        rt.togglePlayback()
        holdUrl.complete(Unit)
        assertNull(rt.loadingTrackId)
        assertFalse(rt.isPlaying)

        rt.attachAudioPlayer(controller)
        assertEquals(0, controller.playCalls)
        assertNull(controller.item)
    }

    @Test
    fun playPressedBeforeTheControllerConnectsStartsOnceItDoes() = runBlocking {
        restartWithAndroidContext()
        val held = trackB.copy(id = "trk-held")
        rt.playTrack(held, modeOverride = PlaybackMode.STREAM_CACHE)
        rt.togglePlayback()
        rt.togglePlayback()
        holdUrl.complete(Unit)
        rt.lastPlaybackJob?.join()

        rt.attachAudioPlayer(controller)
        assertEquals(held.id, controller.item?.mediaId)
        assertTrue(controller.wantsPlay)
    }

    @Test
    fun lastTapBeforeTheControllerConnectsDecidesWhetherAPreparedTrackPlays() = runBlocking {
        for (taps in 0..3) {
            restartWithAndroidContext()
            controller = ScriptedController(exo)
            rt.playTrack(trackA, modeOverride = PlaybackMode.STREAM_CACHE)
            rt.lastPlaybackJob?.join()
            repeat(taps) { rt.togglePlayback() }

            rt.attachAudioPlayer(controller)
            controller.moveTo(Player.STATE_READY)
            assertEquals(trackA.id, controller.item?.mediaId)
            assertEquals("after $taps taps", taps % 2 == 0, controller.wantsPlay)
            assertEquals("after $taps taps", taps % 2 == 0, rt.isPlaying)
        }
    }

    @Test
    fun videoPausedBeforeItsFirstFrameIsNotShownAsPlaying() = runBlocking {
        // The player insists on the main thread.
        restartWithAndroidContext(Dispatchers.Main.immediate)
        upstream = HeldUpstream(ByteArray(2_000_000))
        rt.openVideoInApp(TrackSummary("vid", "Clip.mp4", "Videos", 2_000_000L))
        withTimeout(10_000L) {
            while (rt.videoPlayer == null) {
                advancePlayer()
                yield()
            }
        }
        assertTrue(rt.isVideoActive)
        assertFalse(rt.isVideoPlaying)

        rt.toggleVideoPlayback()
        assertFalse(rt.isVideoActive)
        rt.closeVideoPlayer()
    }

    private val coverJpeg by lazy { jpeg(32) }

    private fun jpeg(size: Int): ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 80, it)
    }.toByteArray()

    /** Puts [entries] (cache id to file body) on disk and reloads the account so the runtime sees them. */
    private suspend fun seedCache(vararg entries: Pair<String, ByteArray>): CacheManager {
        val cache = CacheManager(AccountStore(root).paths("beh@example.invalid").cacheDir)
        entries.forEach { (id, body) ->
            val file = cache.cacheFile(id, "body.bin").apply { writeBytes(body) }
            cache.recordCompletedFile(id, file, body.size.toLong(), limitBytes = Long.MAX_VALUE)
        }
        rt.activateAccount("beh@example.invalid", "Behaviour")
        return cache
    }

    @Test
    fun tracksSharingAFolderCoverShareOneThumbnail() = runBlocking {
        seedCache("cov-folder" to coverJpeg, "trk-own" to taggedMp3("Own Cover", coverJpeg))
        val first = rt.loadCachedArtworkThumbnail("trk-1", "folder")
        assertNotNull(first)
        assertSame(first, rt.peekCachedArtworkThumbnail("trk-2", "folder"))
        assertNull(rt.peekCachedArtworkThumbnail("trk-2", "folder", maxDimensionPx = 512))
        assertNotNull(rt.loadCachedArtworkThumbnail("trk-own", null))
        assertNull(rt.loadCachedArtworkThumbnail("trk-uncached", null))
    }

    @Test
    fun cachedTrackStartsBeforeItsTagsAreRead() = runBlocking {
        val body = taggedMp3("Tagged Title", coverJpeg)
        val track = TrackSummary("trk-cached", "Raw Name.mp3", "Music", body.size.toLong())
        seedCache(track.id to body)

        rt.playTrack(track)
        rt.lastPlaybackJob?.join()
        assertEquals(listOf("Raw Name.mp3"), controller.startedTitles)
        assertEquals("Tagged Title", rt.nowPlayingTitle)
        assertNotNull(rt.nowPlayingArtwork)
        assertEquals("Tagged Title", controller.item?.mediaMetadata?.title?.toString())
        assertNotNull(controller.item?.mediaMetadata?.artworkData)
    }

    @Test
    fun coverReadyBeforeTheTrackStartsReachesTheNotification() = runBlocking {
        restartWithAndroidContext()
        rt.attachAudioPlayer(controller)
        seedCache("cov-folder" to coverJpeg)
        startPlaying(trackA.copy(coverFileId = "folder"))
        assertNotNull(controller.item?.mediaMetadata?.artworkUri)

        // A retry builds a new item, but the cover is not loaded again.
        controller.fail(networkDrop())
        awaitUntil { controller.startedTitles.size == 2 }
        assertNotNull(controller.item?.mediaMetadata?.artworkUri)
    }

    @Test
    fun embeddedCoverReplacesTheSidecarCoverInTheNotification() = runBlocking {
        restartWithAndroidContext()
        rt.attachAudioPlayer(controller)
        upstream = HeldUpstream(coverJpeg).apply { release.countDown() }
        rt.playTrack(trackA.copy(coverFileId = "trk-held-cover"), modeOverride = PlaybackMode.STREAM_CACHE)
        rt.lastPlaybackJob?.join()
        fun shownCover() = controller.item?.mediaMetadata?.artworkUri
        fun bytesOf(uri: Uri) = RuntimeEnvironment.getApplication().contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        holdUrl.complete(Unit)
        awaitUntil { shownCover() != null }
        val sidecar = shownCover()!!
        assertArrayEquals(coverJpeg, bytesOf(sidecar))

        val embedded = jpeg(48)
        rt.handleEarlyMetadata(
            accountHash,
            trackA.id,
            rt.currentPlaybackGenerationForTest,
            ExtractedAudioMetadata("Alpha", artist = null, album = "CloudTune", artworkBytes = embedded)
        )
        assertNotEquals("The media session caches the bitmap by Uri", sidecar, shownCover())
        assertArrayEquals(embedded, bytesOf(shownCover()!!))
    }

    private fun saveResumptionPoint(track: TrackSummary) {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("behavior-resume", Context.MODE_PRIVATE)
        prefs.edit()
            .putString(CloudTuneAppRuntime.KEY_RESUME_ACCOUNT_HASH, accountHash)
            .putString(CloudTuneAppRuntime.KEY_RESUME_TRACK_ID, track.id)
            .putLong(CloudTuneAppRuntime.KEY_RESUME_POSITION_MS, 12_000L)
            .commit()
        rt.uiPrefs = prefs
    }

    @Test
    fun signingInAgainLoadsTheLibraryScannedSinceAResumption() = runBlocking {
        val track = TrackSummary("trk-saved", "Saved.mp3", "Music", 1_024L)
        seedCache(track.id to ByteArray(1_024) { 1 })
        saveResumptionPoint(track)
        rt.preparePlaybackResumption(isForPlayback = false).get(5, TimeUnit.SECONDS)

        rt.committedSettings = rt.committedSettings.copy(musicFolder = FolderSelection("dir-small", "Small"))
        rt.scanMusicLibrary()
        awaitUntil { rt.statusMessage == "已载入 1 首音乐" }
        rt.logout()
        rt.activateAccount("beh@example.invalid", "Behaviour")
        assertEquals(listOf("in-dir-small"), rt.tracks.map { it.id })
    }

    @Test
    fun resumptionServesTheSavedAccountOnly() = runBlocking {
        val track = TrackSummary("trk-saved", "Saved.mp3", "Music", 1_024L)
        seedCache(track.id to ByteArray(1_024) { 1 })
        saveResumptionPoint(track)

        val resumed = rt.preparePlaybackResumption(isForPlayback = true).get(5, TimeUnit.SECONDS)
        assertEquals(track.id, resumed.mediaItems.single().mediaId)
        assertEquals(12_000L, resumed.startPositionMs)
        assertEquals(track.id, rt.currentTrackId)

        rt.activateAccount("other@example.invalid", "Other")
        saveResumptionPoint(track)
        assertThrows(ExecutionException::class.java) {
            rt.preparePlaybackResumption(isForPlayback = true).get(5, TimeUnit.SECONDS)
        }
        assertNull(rt.currentTrackId)
    }

    @Test
    fun switchingTracksNeverAdoptsThePreviousTrackPosition() = runBlocking {
        rt.onUiAttached()
        try {
            startPlaying(trackA, positionMs = 120_000L)
            awaitUntil { rt.currentTime == 120.0 }
            rt.playTrack(trackB.copy(id = "trk-held"), modeOverride = PlaybackMode.STREAM_CACHE)
            delay(400L)
            assertEquals(0.0, rt.currentTime, 0.0)
            assertEquals(0.0, rt.duration, 0.0)
            rt.setUiForegroundVisible(false)
            rt.setUiForegroundVisible(true)
            assertEquals(0.0, rt.currentTime, 0.0)

            rt.togglePlayback()
            assertFalse(controller.wantsPlay)
            holdUrl.complete(Unit)
            rt.togglePlayback()
            rt.lastPlaybackJob?.join()
            assertEquals(0L, controller.lastStartPositionMs)
        } finally {
            rt.onUiDetached()
        }
    }

    @Test
    fun failedSwitchSilencesThePreviousTrack() = runBlocking {
        startPlaying(trackA)
        rt.playTrack(trackB.copy(id = "trk-denied"), modeOverride = PlaybackMode.STREAM_CACHE)
        awaitUntil { rt.recoveryState == PlaybackRecoveryState.FAILED_PERMANENT }
        assertEquals(trackA.id, controller.item?.mediaId)
        assertFalse(controller.isPlaying)
    }

    @Test
    fun longStablePlaybackRestoresTheNetworkLossBudget() = runBlocking {
        rt.stablePlaybackConfirmWindowMs = 10L
        rt.networkBudgetRestoreMs = 40L
        startPlaying(trackA)
        repeat(4) { cycle ->
            rt.networkMonitor.simulateNetworkTransitionForTest(online = false, transportKey = "offline", networkHandle = null)
            controller.fail(networkDrop())
            assertEquals("cycle $cycle", PlaybackRecoveryState.WAITING_FOR_NETWORK, rt.recoveryState)
            rt.networkMonitor.simulateNetworkTransitionForTest(online = true, transportKey = "wifi", networkHandle = 10L + cycle)
            awaitUntil { rt.loadingTrackId == null && controller.state == Player.STATE_BUFFERING }
            rt.lastPlaybackJob?.join()
            controller.moveTo(Player.STATE_READY)
            controller.positionMs += 30_000L
            delay(300L)
        }
    }

    @Test
    fun firstTapPlaysAgainAfterQueueEndAndAfterPermanentFailure() = runBlocking {
        rt.tracks = listOf(trackA)
        rt.loopMode = LoopMode.OFF
        startPlaying(trackA, positionMs = 239_000L)
        controller.moveTo(Player.STATE_ENDED)
        assertFalse(rt.isPlaying)
        val playsBefore = controller.playCalls
        rt.togglePlayback()
        assertEquals(playsBefore + 1, controller.playCalls)

        rt.playTrack(trackA, modeOverride = PlaybackMode.STREAM_CACHE)
        awaitUntil { rt.loadingTrackId == null }
        controller.moveTo(Player.STATE_READY)
        controller.positionMs = 30_000L
        controller.fail(PlaybackException("gone", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertEquals(PlaybackRecoveryState.FAILED_PERMANENT, rt.recoveryState)
        rt.togglePlayback()
        awaitUntil { rt.loadingTrackId == null && controller.state == Player.STATE_BUFFERING }
        rt.lastPlaybackJob?.join()
        assertTrue(controller.wantsPlay)
        assertEquals(null, controller.error)
    }

    private val accountHash = Cloud189Protocol.accountBucketHash("beh@example.invalid")

    /** Plays A close to its end so that the next track is prefetched, and waits until that transfer is in flight. */
    private suspend fun startPrefetching(next: TrackSummary): HeldUpstream {
        val held = HeldUpstream(ByteArray(next.sizeBytes.toInt()) { it.toByte() }).also { upstream = it }
        rt.committedSettings = rt.committedSettings.copy(playbackMode = PlaybackMode.STREAM_CACHE)
        rt.tracks = listOf(trackA, next)
        controller.durationMs = 20_000L
        startPlaying(trackA)
        awaitUntil { held.requests.any { it.startsWith("/${next.id} ") } }
        return held
    }

    @Test
    fun skippingThePrefetchedTrackClosesItsSession() = runBlocking {
        val held = startPrefetching(trackB.copy(sizeBytes = 1_500_000L))
        assertTrue(rt.streamServer!!.hasActiveOrWarmSession(accountHash, trackB.id))
        rt.playTrack(TrackSummary("trk-c", "Gamma.flac", "Music", 4_000_000L), modeOverride = PlaybackMode.STREAM_CACHE)
        held.release.countDown()
        awaitUntil { !rt.streamServer!!.hasActiveOrWarmSession(accountHash, trackB.id) }
    }

    @Test
    fun playingThePrefetchedTrackKeepsItsTransfer() = runBlocking {
        val next = trackB.copy(sizeBytes = 1_500_000L)
        val held = startPrefetching(next)
        val before = held.requests.toList()
        rt.playTrack(next, modeOverride = PlaybackMode.STREAM_CACHE)
        awaitUntil { controller.item?.mediaId == next.id }
        held.release.countDown()
        awaitUntil { root.walkTopDown().any { it.isFile && it.name == "${next.id}-Beta.flac" && it.length() == next.sizeBytes } }
        assertEquals("The slice in flight must not be requested again", 1, held.requests.count { it == before.first() })
    }

    @Test
    fun queueingATrackRetargetsThePrefetch() = runBlocking {
        val held = startPrefetching(trackB.copy(sizeBytes = 1_500_000L))
        rt.appendToQueue(TrackSummary("trk-c", "Gamma.flac", "Music", 1_500_000L))
        awaitUntil { held.requests.any { it.startsWith("/trk-c ") } }
    }

    @Test
    fun newerLibraryScanWinsOverASlowerOlderOne() = runBlocking {
        rt.committedSettings = rt.committedSettings.copy(musicFolder = FolderSelection("dir-held", "Big"))
        rt.scanMusicLibrary()
        rt.committedSettings = rt.committedSettings.copy(musicFolder = FolderSelection("dir-small", "Small"))
        rt.scanMusicLibrary()
        awaitUntil { rt.tracks.isNotEmpty() && rt.busyLabel == null }
        holdUrl.complete(Unit)
        delay(60L)
        assertEquals(listOf("in-dir-small"), rt.tracks.map { it.id })
        assertEquals("已载入 1 首音乐", rt.statusMessage)
    }

    @Test
    fun qrPollingSurvivesANetworkHiccup() = runBlocking {
        rt.logout()
        rt.cookieCleanupDeferred?.await()
        val polls = AtomicInteger(0)
        val expire = CompletableDeferred<Unit>()
        qrPollReply = {
            if (polls.incrementAndGet() == 1) throw IOException("timeout")
            expire.await()
            json("""{"status":-11001}""")
        }
        rt.beginQrLogin()
        awaitUntil { polls.get() > 0 && rt.statusKind == StatusKind.ERROR }
        assertTrue(rt.qrBitmap != null)
        expire.complete(Unit)
        awaitUntil { rt.qrBitmap == null }
        assertEquals(2, polls.get())
    }

    private companion object {
        const val LOGIN_PAGE = """<script>var lt = "lt-1"; var paramId = "p-1"; var reqId = "r-1";</script><input name='captchaToken' value='cap'>"""
    }
}
