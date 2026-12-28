package com.gosu.cloudtune.ui

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.gosu.cloudtune.core.Cloud189Client
import com.gosu.cloudtune.core.CloudHttpResponse
import com.gosu.cloudtune.core.CloudTuneException
import com.gosu.cloudtune.core.LoopMode
import com.gosu.cloudtune.core.PlaybackMode
import com.gosu.cloudtune.core.PlaybackRecoveryState
import com.gosu.cloudtune.core.ScriptedHttpTransport
import com.gosu.cloudtune.core.TrackSummary
import com.gosu.cloudtune.core.awaitUntil
import com.gosu.cloudtune.data.AccountStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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

    private lateinit var root: File
    private lateinit var exo: ExoPlayer
    private lateinit var controller: ScriptedController
    private lateinit var rt: CloudTuneAppRuntime
    private val holdUrl = CompletableDeferred<Unit>()

    private val trackA = TrackSummary("trk-a", "Alpha.flac", "Music", 4_000_000L)
    private val trackB = TrackSummary("trk-b", "Beta.flac", "Music", 4_000_000L)

    /** Link requests: `trk-held` waits for [holdUrl], `trk-denied` is refused for good. */
    @Before
    fun setUp() = runBlocking {
        root = Files.createTempDirectory("cloudtune-playback-behavior").toFile()
        val transport = ScriptedHttpTransport { url, _, _, _, _ ->
            when {
                url.contains("getSessionForPC.action") -> CloudHttpResponse(
                    200,
                    emptyMap(),
                    """{"res_code":0,"loginName":"beh@example.invalid","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray()
                )
                url.contains("getFileDownloadUrl.action") -> {
                    if (url.contains("trk-held")) holdUrl.await()
                    if (url.contains("trk-denied")) throw CloudTuneException("no access", httpStatusCode = 403)
                    CloudHttpResponse(
                        200,
                        emptyMap(),
                        """{"res_code":0,"fileDownloadUrl":"http://127.0.0.1:9/song.flac"}""".toByteArray()
                    )
                }
                else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
            }
        }
        val client = Cloud189Client(transport)
        client.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=beh")
        rt = CloudTuneAppRuntime(
            appContext = null,
            cloudClient = client,
            accountStore = AccountStore(root),
            credentialStore = null,
            enableLiveLoops = true,
            dispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined
        )
        rt.networkMonitor.simulateNetworkTransitionForTest(online = true, transportKey = "wifi", networkHandle = 1L)
        rt.retryBaseDelayMs = 20L
        rt.shuffle = false
        rt.activateAccount("beh@example.invalid", "Behaviour")
        exo = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        controller = ScriptedController(exo)
        rt.attachAudioPlayer(controller)
    }

    @After
    fun tearDown() {
        rt.streamServer?.close()
        rt.networkMonitor.stop()
        rt.scope.cancel()
        exo.release()
        root.deleteRecursively()
    }

    private suspend fun startPlaying(track: TrackSummary, positionMs: Long = 0L) {
        rt.playTrack(track, modeOverride = PlaybackMode.STREAM_CACHE)
        awaitUntil { rt.loadingTrackId == null && controller.item?.mediaId == track.id }
        controller.moveTo(Player.STATE_READY)
        controller.positionMs = positionMs
        assertTrue(rt.isPlaying)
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
        awaitUntil { controller.item?.mediaId == "trk-held" }
        controller.moveTo(Player.STATE_READY)
        assertFalse(controller.wantsPlay)
        assertFalse(rt.isPlaying)
        assertFalse(rt.isBuffering)
        rt.togglePlayback()
        assertTrue(rt.isPlaying)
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
            awaitUntil { controller.item?.mediaId == "trk-held" }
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
        assertTrue(controller.wantsPlay)
        assertEquals(null, controller.error)
    }
}
