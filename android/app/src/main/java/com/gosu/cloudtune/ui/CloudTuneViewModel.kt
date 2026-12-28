package com.gosu.cloudtune.ui

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import android.webkit.CookieManager
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.annotation.OptIn
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.gosu.cloudtune.BuildConfig
import com.gosu.cloudtune.core.AccountSettings
import com.gosu.cloudtune.core.AppUpdateChecker
import com.gosu.cloudtune.core.AppearanceMode
import com.gosu.cloudtune.core.AtomicFileIO
import com.gosu.cloudtune.core.BreadcrumbItem
import com.gosu.cloudtune.core.BrowserPaneState
import com.gosu.cloudtune.core.BrowserScope
import com.gosu.cloudtune.core.CacheManager
import com.gosu.cloudtune.core.Cloud189Client
import com.gosu.cloudtune.core.Cloud189Constants
import com.gosu.cloudtune.core.Cloud189Protocol
import com.gosu.cloudtune.core.CloudTuneDiagLog
import com.gosu.cloudtune.core.CloudTuneException
import com.gosu.cloudtune.core.CloudTuneHttp
import com.gosu.cloudtune.core.CloudTuneNetworkMonitor
import com.gosu.cloudtune.core.ExportDownloadItem
import com.gosu.cloudtune.core.FolderBrowsePayload
import com.gosu.cloudtune.core.FolderSelection
import com.gosu.cloudtune.core.GlobalTransferLimiter
import com.gosu.cloudtune.core.OkHttpUpstreamStreamOpener
import com.gosu.cloudtune.core.LocalStreamServer
import com.gosu.cloudtune.core.LoopMode
import com.gosu.cloudtune.core.MediaCacheSession
import com.gosu.cloudtune.core.ModuleTab
import com.gosu.cloudtune.core.PlaybackDecisionPolicy
import com.gosu.cloudtune.core.PlaybackFailureAction
import com.gosu.cloudtune.core.PlaybackMode
import com.gosu.cloudtune.core.PlaybackQueueResolver
import com.gosu.cloudtune.core.PlaybackRecoveryState
import com.gosu.cloudtune.core.QrLoginState
import com.gosu.cloudtune.core.RecoveryRetryPolicy
import com.gosu.cloudtune.core.UpdateCheckState
import com.gosu.cloudtune.media.CloudTuneLoadErrorHandlingPolicy
import com.gosu.cloudtune.core.StagedFileExporter
import com.gosu.cloudtune.core.StreamSourceRegistration
import com.gosu.cloudtune.core.TrackSummary
import com.gosu.cloudtune.core.TransferEngine
import com.gosu.cloudtune.core.TransferPriority
import com.gosu.cloudtune.core.TransferSnapshotPayload
import com.gosu.cloudtune.core.TransferStatus
import com.gosu.cloudtune.core.openWithCancelAbort
import com.gosu.cloudtune.core.useWithCancelAbort
import com.gosu.cloudtune.data.AccountStore
import com.gosu.cloudtune.data.CredentialStore
import com.gosu.cloudtune.data.EncryptedCredentialStore
import com.gosu.cloudtune.data.SafExporter
import com.gosu.cloudtune.media.AlacDecoderException
import com.gosu.cloudtune.media.ArtworkPalette
import com.gosu.cloudtune.media.ArtworkPaletteExtractor
import com.gosu.cloudtune.media.AudioMetadataHelper
import com.gosu.cloudtune.media.CloudTuneMediaDataSourceFactory
import com.gosu.cloudtune.media.CloudTuneRenderersFactory
import com.gosu.cloudtune.media.ExtractedAudioMetadata
import com.gosu.cloudtune.media.LyricsDocument
import com.gosu.cloudtune.media.LyricsParser
import com.gosu.cloudtune.media.PlaybackService
import com.gosu.cloudtune.media.PlaybackSessionBridge
import com.gosu.cloudtune.media.QrCodeHelper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.net.UnknownServiceException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class StatusKind {
    INFO,
    ERROR
}

enum class LibraryViewMode {
    LIST,
    ALBUMS
}

enum class LibrarySortOption(val title: String) {
    DEFAULT("默认顺序"),
    TITLE_ASC("按曲名 A–Z"),
    ARTIST_ASC("按歌手 A–Z"),
    ALBUM_ASC("按专辑 A–Z"),
    SIZE_DESC("按大小降序"),
    MODIFIED_DESC("按时间最新")
}

enum class NowPlayingPaneTab {
    QUEUE,
    LYRICS
}

data class AlbumGroup(
    val id: String,
    val title: String,
    val subtitle: String,
    val tracks: List<TrackSummary>,
    val trackIds: Set<String> = tracks.mapTo(HashSet(tracks.size)) { it.id }
) {
    val leadTrack: TrackSummary get() = tracks.first()
    fun containsTrack(trackId: String): Boolean = trackIds.contains(trackId)
}

data class PendingExternalVideoAction(
    val video: TrackSummary,
    val streamUrl: String?
)

internal enum class DraftSyncScope {
    NONE,
    CACHE_LIMIT_ONLY,
    THREADS_ONLY,
    ALL
}

private object DefaultCredentialStoreSentinel : CredentialStore {
    override fun loadCredential(): com.gosu.cloudtune.core.PersistedRefreshCredential? = null
    override fun saveCredential(credential: com.gosu.cloudtune.core.PersistedRefreshCredential) = Unit
    override fun clearCredential() = Unit
}

/**
 * Application/service-scoped runtime keeping `LocalStreamServer`, `MediaController`,
 * unified queue state, lifecycle-safe video `ExoPlayer`, and lockscreen callbacks alive.
 */
@Stable
class CloudTuneAppRuntime(
    appContext: Context? = null,
    val cloudClient: Cloud189Client = Cloud189Client(),
    val accountStore: AccountStore = AccountStore(
        appContext?.applicationContext?.filesDir ?: File(System.getProperty("java.io.tmpdir"), "cloudtune-android")
    ),
    credentialStore: CredentialStore? = DefaultCredentialStoreSentinel,
    val limiter: GlobalTransferLimiter = GlobalTransferLimiter(),
    val enableLiveLoops: Boolean = true,
    dispatcher: CoroutineDispatcher = if (appContext != null) Dispatchers.Main.immediate else Dispatchers.Unconfined,
    private val ioDispatcher: CoroutineDispatcher = if (appContext != null) Dispatchers.IO else Dispatchers.Unconfined
) {
    private val appCtx: Context? = appContext?.applicationContext
    private var credentialStoreInitError: String? = null
    val credentialStore: CredentialStore? = if (credentialStore !== DefaultCredentialStoreSentinel) {
        credentialStore
    } else {
        appCtx?.let { ctx ->
            runCatching { EncryptedCredentialStore(ctx) }
                .onFailure { err ->
                    credentialStoreInitError = "初始化安全凭据存储失败：${err.message ?: err.javaClass.simpleName}"
                }
                .getOrNull()
        }
    }
    internal var uiPrefs: SharedPreferences? = appCtx?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val runtimeExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, err ->
        if (err !is CancellationException) {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.ERROR,
                stage = "general",
                op = "uncaught_runtime",
                reasonCode = CloudTuneDiagLog.classifyThrowableReason(err)
                    .takeIf { it != "UNKNOWN_ERROR" } ?: "UNCAUGHT_RUNTIME",
                exc = CloudTuneDiagLog.describeExceptionChain(err)
            )
            runCatching { Log.w("CloudTuneUI", "Runtime scope uncaught: ${err.javaClass.simpleName}") }
        }
    }
    val scope = CoroutineScope(SupervisorJob() + dispatcher + runtimeExceptionHandler)
    internal val networkMonitor = CloudTuneNetworkMonitor(appCtx)
    var recoveryState by mutableStateOf(PlaybackRecoveryState.IDLE)
        internal set
    var isBuffering by mutableStateOf(false)
        internal set
    internal var allowIndefiniteOnlineBackoff: Boolean = (enableLiveLoops && appCtx != null)

    val themeMode: AppearanceMode
        get() = committedSettings.appearanceMode
    val dynamicColorEnabled: Boolean
        get() = committedSettings.dynamicColorEnabled
    var activeModule by mutableStateOf(ModuleTab.MUSIC)
    var isBootstrapping by mutableStateOf(false)
        internal set
    var busyLabel by mutableStateOf<String?>(null)
        internal set
    var statusMessage by mutableStateOf<String?>(null)
        internal set
    var statusKind by mutableStateOf(StatusKind.INFO)
        internal set

    internal fun setStatus(message: String?, kind: StatusKind = StatusKind.INFO) {
        statusMessage = message
        statusKind = if (message.isNullOrBlank()) StatusKind.INFO else kind
    }

    var isAuthenticated by mutableStateOf(false)
        internal set
    var accountName by mutableStateOf<String?>(null)
        internal set
    var accountStorageKey by mutableStateOf<String?>(null)
        internal set

    // Strictly separated committed vs draft settings
    var committedSettings by mutableStateOf(AccountSettings())
        internal set
    var cacheLimitDraft by mutableStateOf("1024")
    var downloadThreadsDraft by mutableStateOf(AccountSettings.DEFAULT_DOWNLOAD_THREADS.toString())
    var cacheThreadsDraft by mutableStateOf(AccountSettings.DEFAULT_CACHE_THREADS.toString())
    var settingsValidationError by mutableStateOf<String?>(null)
        internal set

    var cacheUsageBytes by mutableLongStateOf(0L)
        internal set

    // Login state
    var qrContent by mutableStateOf<String?>(null)
        internal set
    var qrBitmap by mutableStateOf<Bitmap?>(null)
        internal set
    var qrHint by mutableStateOf<String?>(null)
        internal set
    var isShowingWebLoginDialog by mutableStateOf(false)
    var canRetryStoredSessionRestore by mutableStateOf(false)
        internal set

    // Decoupled Cloud & Video folder browsers + Music library
    var cloudBrowser by mutableStateOf(BrowserPaneState())
        internal set
    var videoBrowser by mutableStateOf(BrowserPaneState())
        internal set
    var tracks by mutableStateOf<List<TrackSummary>>(emptyList())
        internal set
    var searchQuery by mutableStateOf("")
    var libraryViewMode by mutableStateOf(LibraryViewMode.LIST)

    // Playback & unified queue state
    var activeTrack by mutableStateOf<TrackSummary?>(null)
        internal set
    var currentTrackId by mutableStateOf<String?>(null)
        internal set
    var nowPlayingTitle by mutableStateOf<String?>(null)
        internal set
    var nowPlayingArtist by mutableStateOf<String?>(null)
        internal set
    var nowPlayingAlbum by mutableStateOf<String?>(null)
        internal set
    var nowPlayingArtwork by mutableStateOf<Bitmap?>(null)
        internal set
    var nowPlayingQualityBadge by mutableStateOf<String?>(null)
        internal set
    var nowPlayingPaneTab by mutableStateOf(NowPlayingPaneTab.QUEUE)
    var lyricsDocument by mutableStateOf(LyricsDocument.empty)
        internal set
    var isLoadingLyrics by mutableStateOf(false)
        internal set
    var artworkPalette by mutableStateOf(ArtworkPalette.emeraldStudioDefault)
        internal set
    var isPlaying by mutableStateOf(false)
        internal set
    var loadingTrackId by mutableStateOf<String?>(null)
        internal set
    var shuffle by mutableStateOf(true)
        internal set
    var loopMode by mutableStateOf(LoopMode.ALL)
        internal set
    var librarySortOption by mutableStateOf(LibrarySortOption.DEFAULT)
    private val _currentTimeState = mutableDoubleStateOf(0.0)
    var isPastRestartThreshold by mutableStateOf(false)
        private set
    var currentTime: Double
        get() = _currentTimeState.doubleValue
        internal set(value) {
            _currentTimeState.doubleValue = value
            val crossed = value >= PlaybackQueueResolver.RESTART_THRESHOLD_SECONDS
            if (isPastRestartThreshold != crossed) {
                isPastRestartThreshold = crossed
            }
        }
    var duration by mutableDoubleStateOf(0.0)
        internal set
    var upNextQueue by mutableStateOf<List<TrackSummary>>(emptyList())
        internal set
    var shuffleOrderIds by mutableStateOf<List<String>>(emptyList())
        internal set
    var isShowingNowPlayingSheet by mutableStateOf(false)
    var isUserScrubbing by mutableStateOf(false)

    // Lifecycle-safe Video player state
    var activeVideoTrack by mutableStateOf<TrackSummary?>(null)
        internal set
    var activeVideoTitle by mutableStateOf<String?>(null)
        internal set
    var activeVideoUrl by mutableStateOf<String?>(null)
        internal set
    var isVideoPlaying by mutableStateOf(false)
        internal set
    var videoPlayWhenReady by mutableStateOf(false)
        internal set
    var isVideoBuffering by mutableStateOf(false)
        internal set
    var videoError by mutableStateOf<String?>(null)
        internal set
    var videoWidth by mutableStateOf(0)
        internal set
    var videoHeight by mutableStateOf(0)
        internal set
    var videoPlayer by mutableStateOf<ExoPlayer?>(null)
        private set
    var pendingExternalVideoAction by mutableStateOf<PendingExternalVideoAction?>(null)

    // Transfers
    var transferSnapshot by mutableStateOf(TransferSnapshotPayload())
        internal set

    // Diagnostics, Version & Manual Update Check (Part B)
    val appVersionName: String = BuildConfig.VERSION_NAME
    val appVersionCode: Int = BuildConfig.VERSION_CODE
    var diagLogs by mutableStateOf<List<CloudTuneDiagLog.Entry>>(CloudTuneDiagLog.snapshot())
        internal set
    var updateCheckState by mutableStateOf<UpdateCheckState>(UpdateCheckState.Idle)
        internal set
    internal var updateCheckerClient: OkHttpClient = CloudTuneHttp.updateCheckClient
    internal var updateCheckApiUrl: String = AppUpdateChecker.LATEST_RELEASE_API_URL
    private var updateCheckJob: Job? = null

    fun refreshDiagLogs() {
        diagLogs = CloudTuneDiagLog.snapshot()
    }

    fun clearDiagLogs() {
        CloudTuneDiagLog.clear()
        diagLogs = emptyList()
    }

    fun formatDiagLogsForExport(): String {
        val snapshot = CloudTuneDiagLog.snapshot()
        diagLogs = snapshot
        val abi = runCatching { Build.SUPPORTED_ABIS.firstOrNull() }.getOrNull().orEmpty().ifBlank { "unknown" }
        val srv = streamServer
        val serverState = when {
            srv == null -> CloudTuneDiagLog.ServerState.DOWN
            srv.isServerClosed -> CloudTuneDiagLog.ServerState.CLOSED
            else -> CloudTuneDiagLog.ServerState.UP
        }
        val runtimeSnapshot = CloudTuneDiagLog.RuntimeSnapshot(
            isDebugBuild = BuildConfig.DEBUG,
            playbackMode = committedSettings.playbackMode,
            transport = networkMonitor.snapshot.transportKey,
            networkEpoch = networkMonitor.networkEpoch,
            controllerConnected = mediaController != null,
            rawPlayerBound = boundRawServicePlayer != null,
            serverState = serverState,
            recoveryState = recoveryState
        )
        return CloudTuneDiagLog.formatExportText(
            versionName = appVersionName,
            versionCode = appVersionCode,
            androidApi = Build.VERSION.SDK_INT,
            abi = abi,
            snapshotEntries = snapshot,
            runtimeSnapshot = runtimeSnapshot
        )
    }

    fun checkForUpdates() {
        if (updateCheckState is UpdateCheckState.Checking && updateCheckJob?.isActive == true) {
            return
        }
        updateCheckJob?.cancel()
        updateCheckState = UpdateCheckState.Checking
        updateCheckJob = scope.launch {
            val result = AppUpdateChecker.checkLatestRelease(
                currentVersion = appVersionName,
                client = updateCheckerClient,
                apiUrl = updateCheckApiUrl
            )
            updateCheckState = result
        }
    }

    internal var retryBaseDelayMs: Long = 1500L

    val transferEngine = TransferEngine(
        limiter = limiter,
        urlRefresher = { trackId, failedUrl ->
            cloudClient.refreshDownloadUrl(trackId, failedUrl)
        },
        edgeUrlRecorder = { trackId, finalUrl ->
            cloudClient.recordResolvedEdgeUrl(trackId, finalUrl)
        },
        cachedFileResolver = { accountKey, trackId, expectedSizeBytes ->
            if (isAuthenticated && activeAccountKey == accountKey) {
                cacheManager?.existingCachedFile(trackId, expectedSizeBytes = expectedSizeBytes)
            } else {
                null
            }
        }
    ) { trackId ->
        cloudClient.resolveDownloadUrl(trackId)
    }

    private var streamServerInitError: String? = null
    internal val streamServer: LocalStreamServer? = if (enableLiveLoops) {
        runCatching {
            LocalStreamServer(
                limiter = limiter,
                onAccountStreamStatusUpdate = { id, accountHash, status ->
                    transferEngine.updateExternalTransferStatus(id, status, accountHash)
                },
                onWriteThroughCompleted = { accountHash, trackId, localFile ->
                    scope.launch {
                        handleWriteThroughCompleted(accountHash, trackId, localFile)
                    }
                },
                urlRefresher = { trackId, failedUrl ->
                    cloudClient.refreshDownloadUrl(trackId, failedUrl)
                },
                onEdgeUrlResolved = { trackId, finalUrl ->
                    cloudClient.recordResolvedEdgeUrl(trackId, finalUrl)
                },
                onEarlyMetadata = { accountHash, trackId, extracted ->
                    val capturedGen = playbackGeneration
                    scope.launch {
                        handleEarlyMetadata(accountHash, trackId, capturedGen, extracted)
                    }
                }
            )
        }.onFailure { err ->
            streamServerInitError = "本地流媒体代理启动失败：${err.message ?: err.javaClass.simpleName}"
        }.getOrNull()
    } else null

    init {
        (streamServerInitError ?: credentialStoreInitError)?.let { errMsg ->
            setStatus(errMsg, StatusKind.ERROR)
        }
    }

    private val sidecarOpener = OkHttpUpstreamStreamOpener()
    private val hasAndroidContext: Boolean = appCtx != null
    private val settingsMutexes = ConcurrentHashMap<String, Mutex>()
    private val librarySaveMutexes = ConcurrentHashMap<String, Mutex>()
    private val credentialSaveMutex = Mutex()
    @Volatile private var libraryMutationSeq: Long = 0L
    private val bootstrapLock = Any()
    private var bootstrapDeferred: Deferred<Unit>? = null
    internal var cookieCleanupDeferred: Deferred<Unit>? = null
    private var cacheManager: CacheManager? = null
    private var mediaController: Player? = null
    private var attachedPlayerListener: Player.Listener? = null
    private var controllerConnectGeneration: Int = 0
    private var pendingControllerFuture: ListenableFuture<MediaController>? = null
    private var controllerReconnectJob: Job? = null
    private var pendingMediaItem: MediaItem? = null
    private var pendingMediaItemPositionMs: Long = 0L
    private var pendingMediaItemPlayWhenReady: Boolean = false
    private var pendingMediaItemMode: String? = null
    private var pendingPlaybackTrackId: String? = null
    private var userPausedOrInterrupted: Boolean = false
    private var lastObservedNetworkOnline: Boolean = networkMonitor.isOnline
    private val networkSignalLock = Any()
    private var networkWakeSignal: CompletableDeferred<Unit> = CompletableDeferred()
    private var lastPersistedResumeMs: Long = 0L
    private var lastPersistedResumeTrackId: String? = null
    private var lastPersistedResumePositionMs: Long = -1L
    private var resumedAccountBucketHash: String? = null
    internal var resumePersistIntervalMs: Long = 10_000L
    internal var resumeClockMs: () -> Long = { System.nanoTime() / 1_000_000L }
    internal var stablePlaybackConfirmWindowMs: Long = 2_000L
    internal var lastPreparedPlaybackUrl: String? = null
    private var qrPollJob: Job? = null
    private var uiProgressClockJob: Job? = null
    private var resumePersistTickerJob: Job? = null
    private var stablePlaybackConfirmJob: Job? = null
    private var playbackStartedGen: Int = -1
    private var playbackStartedPosMs: Long = -1L
    private var hasConfirmedStablePlaybackInGen: Boolean = false
    private var failedControllerDispatchGeneration: Int = -1
    private var activePlaybackJob: Job? = null
    @Volatile internal var lastPlaybackJob: Job? = null
        private set
    private var retryRecoveryJob: Job? = null
    private var activeInAppVideoJob: Job? = null
    @Volatile internal var lastInAppVideoJob: Job? = null
        private set
    private var scheduledPrefetchJob: Job? = null
    private var activePrefetchJob: Job? = null
    private var sidecarJob: Job? = null
    private var debouncedLibrarySaveJob: Job? = null
    internal var activeAudioSourceToken: String? = null
        private set
    internal var pendingAudioSourceToken: String? = null
        private set
    private var activeVideoSourceToken: String? = null
    private var activeExternalVideoSourceToken: String? = null
    internal var lastExternalVideoJob: Job? = null
    private var prefetchedTrackId: String? = null
    private var prefetchingTrackId: String? = null
    private var hasSidecarLyricsForCurrentTrack: Boolean = false
    private var hasEmbeddedArtworkForCurrentTrack: Boolean = false
    internal data class PlaybackEventOrigin(
        val mediaId: String?,
        val generation: Int
    )

    private val diagRefreshPending = AtomicBoolean(false)

    private data class ExtractedPlaybackErrorInfo(
        val diagnosticDetail: String,
        val isAuthExpired: Boolean,
        val httpStatusCode: Int?,
        val isPermanentIoError: Boolean,
        val reasonCode: String,
        val rendererName: String? = null,
        val sampleMimeType: String? = null,
        val codecName: String? = null
    )

    private data class RecordedRawPlayerError(
        val ref: java.lang.ref.WeakReference<PlaybackException>,
        val errorCode: Int,
        val timestampMs: Long,
        val message: String?,
        val origin: PlaybackEventOrigin?,
        val info: ExtractedPlaybackErrorInfo
    )

    private val rawErrorOriginLock = Any()
    private val recentRawPlayerErrors = ArrayDeque<RecordedRawPlayerError>(8)

    @Volatile private var authEpoch: Int = 0
    @Volatile private var playbackGeneration: Int = 0
    internal val currentPlaybackGenerationForTest: Int get() = playbackGeneration
    private var userPlaySessionId: Long = 0L
    private var epochRecoveryResetsForSession: Int = 0
    @Volatile private var boundRawServicePlayer: Player? = null
    @Volatile private var rawServicePlayerListener: Player.Listener? = null
    @Volatile private var lastRawErrorOrigin: PlaybackEventOrigin? = null
    @Volatile private var lastRawEndedOrigin: PlaybackEventOrigin? = null
    @Volatile private var inAppVideoGeneration: Int = 0
    @Volatile private var inAppVideoBusyLabel: String? = null
    @Volatile private var externalVideoGeneration: Int = 0
    @Volatile private var externalVideoBusyLabel: String? = null
    @Volatile private var cloudBrowserGeneration: Int = 0
    @Volatile private var videoBrowserGeneration: Int = 0
    @Volatile private var cloudBrowserIdleGeneration: Int = 0
    @Volatile private var videoBrowserIdleGeneration: Int = 0
    @Volatile private var browserBusyToken: Int = 0
    @Volatile private var operationBusyToken: Int = 0
    private var recoveryAttempts = 0
    internal val currentRecoveryAttemptsForTest: Int get() = recoveryAttempts
    private var currentPlaybackIsLoopback = false
    private var attachedUiCount = 0
    private var isUiForegroundVisible = true

    internal fun bindSkipBridge() {
        if (!enableLiveLoops) return
        PlaybackSessionBridge.onSkipNext = { playAdjacent(1) }
        PlaybackSessionBridge.onSkipPrevious = { playAdjacent(-1) }
        syncQueueAvailabilityToBridge()
    }

    internal fun onUiAttached() {
        attachedUiCount += 1
        if (enableLiveLoops) {
            bindSkipBridge()
            if (mediaController == null && appCtx != null) {
                connectMediaController(appCtx)
            }
            updateUiProgressClock()
            if (isAuthenticated) {
                transferSnapshot = transferEngine.snapshot()
            }
        }
    }

    internal fun onUiDetached() {
        // Keep LocalStreamServer, MediaController, and PlaybackSessionBridge alive so background
        // PlaybackService loopback streaming and lockscreen Next/Previous survive Activity finish!
        attachedUiCount = (attachedUiCount - 1).coerceAtLeast(0)
        if (attachedUiCount > 0) return
        qrPollJob?.cancel()
        qrPollJob = null
        updateUiProgressClock()
        updateResumePersistenceTicker()
    }

    fun setUiForegroundVisible(visible: Boolean) {
        if (isUiForegroundVisible == visible) return
        isUiForegroundVisible = visible
        if (!visible) {
            videoPlayer?.pause()
        }
        updateUiProgressClock()
        if (visible && isAuthenticated) {
            transferSnapshot = transferEngine.snapshot()
            mediaController?.takeIf { isCurrentPlaybackMediaItem(it.currentMediaItem) }?.let { mc ->
                if (mc.duration > 0L) duration = mc.duration / 1000.0
                updateCurrentTimeAndSyncThreshold(mc.currentPosition.coerceAtLeast(0L) / 1000.0)
                isPlaying = mc.isPlaying
            }
        }
    }

    val activeAccountKey: String?
        get() {
            val key = accountStorageKey?.trim()
            if (!key.isNullOrEmpty()) return key
            val display = accountName?.trim()
            if (!display.isNullOrEmpty() && display != Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME) {
                return display
            }
            return null
        }

    internal val tracksById: Map<String, TrackSummary> by derivedStateOf {
        if (tracks.isEmpty()) {
            emptyMap()
        } else {
            val map = LinkedHashMap<String, TrackSummary>(tracks.size)
            for (track in tracks) {
                map.putIfAbsent(track.id, track)
            }
            map
        }
    }

    val orderedBaseTracks: List<TrackSummary> by derivedStateOf {
        PlaybackQueueResolver.orderedBaseTracks(
            libraryTracks = tracks,
            shuffle = shuffle,
            shuffleOrderIds = shuffleOrderIds,
            tracksById = tracksById
        )
    }

    internal val trackIndexById: Map<String, Int> by derivedStateOf {
        val ordered = orderedBaseTracks
        if (ordered.isEmpty()) {
            emptyMap()
        } else {
            val indexMap = HashMap<String, Int>(ordered.size * 2)
            for (idx in ordered.indices) {
                indexMap.putIfAbsent(ordered[idx].id, idx)
            }
            indexMap
        }
    }

    /** O(1) index map into unshuffled [tracks] (distinct from shuffled [trackIndexById]). */
    private val rawTrackIndexById: Map<String, Int> by derivedStateOf {
        val list = tracks
        if (list.isEmpty()) {
            emptyMap()
        } else {
            val indexMap = HashMap<String, Int>(list.size * 2)
            for (idx in list.indices) {
                indexMap.putIfAbsent(list[idx].id, idx)
            }
            indexMap
        }
    }

    // Bounded ~20 MiB LRU cache of decoded local cover thumbnails for cached library tracks & albums.
    private val cachedThumbnailLruLock = Any()
    private val cachedThumbnailLru = object : LruCache<String, ImageBitmap>(20 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap): Int {
            val bytes = value.width.toLong() * value.height.toLong() * 4L
            return ((bytes + 1023L) / 1024L).coerceAtLeast(1L).toInt()
        }
    }
    private val cachedThumbnailMissKeys = HashSet<String>()

    /**
     * Loads a cover thumbnail strictly from locally cached disk files (cached track audio or sidecar cover).
     * Never performs network requests; uncached tracks stay on the mineral placeholder.
     */
    suspend fun loadCachedArtworkThumbnail(trackId: String, coverFileId: String?): ImageBitmap? {
        val cm = cacheManager ?: return null
        if (!isAuthenticated) return null
        val key = "$trackId|${coverFileId.orEmpty()}"
        synchronized(cachedThumbnailLruLock) {
            cachedThumbnailLru.get(key)?.let { return it }
            if (cachedThumbnailMissKeys.contains(key)) return null
        }
        val expectedEpoch = authEpoch
        val (hadLocalFile, decoded) = withContext<Pair<Boolean, ImageBitmap?>>(ioDispatcher) {
            val sidecarFile = coverFileId?.trim()?.takeIf { it.isNotEmpty() }?.let { cid ->
                val safeId = Cloud189Protocol.sanitizeFileName(cid)
                cm.existingCachedFile("cov-$safeId")
                    ?: File(cm.cacheDir, "cov-$safeId.img").takeIf { it.isFile && it.length() in 1L..MAX_COVER_SIDECAR_BYTES.toLong() }
            }
            val audioFile = if (sidecarFile == null) cm.existingCachedFile(trackId) else null
            if (sidecarFile == null && audioFile == null) {
                return@withContext (false to null)
            }
            val bmp: Bitmap? = if (sidecarFile != null && sidecarFile.isFile) {
                val raw = runCatching { sidecarFile.readBytes() }.getOrNull()
                AudioMetadataHelper.decodeSampledBitmap(raw, maxDimensionPx = 256)
            } else if (audioFile != null && audioFile.isFile) {
                val meta = runCatching {
                    AudioMetadataHelper.extract(
                        localFile = audioFile,
                        fallbackTitle = "",
                        fallbackArtist = null,
                        fallbackAlbum = ""
                    )
                }.getOrNull()
                AudioMetadataHelper.decodeSampledBitmap(
                    meta?.hiResArtworkBytes ?: meta?.artworkBytes,
                    maxDimensionPx = 256
                )
            } else {
                null
            }
            true to bmp?.asImageBitmap()
        }
        if (!isAuthenticated || authEpoch != expectedEpoch) return null
        if (!hadLocalFile) {
            // Never poison miss cache for tracks that simply haven't been cached to disk yet.
            return null
        }
        synchronized(cachedThumbnailLruLock) {
            if (decoded != null) {
                cachedThumbnailLru.put(key, decoded)
            } else {
                if (cachedThumbnailMissKeys.size > 512) {
                    cachedThumbnailMissKeys.clear()
                }
                cachedThumbnailMissKeys.add(key)
            }
        }
        return decoded
    }

    /** Synchronous LRU-only lookup so rows scrolled back into view don't flash the placeholder. */
    fun peekCachedArtworkThumbnail(trackId: String, coverFileId: String?): ImageBitmap? =
        synchronized(cachedThumbnailLruLock) { cachedThumbnailLru.get("$trackId|${coverFileId.orEmpty()}") }

    private fun clearCachedArtworkThumbnails() {
        synchronized(cachedThumbnailLruLock) {
            cachedThumbnailLru.evictAll()
            cachedThumbnailMissKeys.clear()
        }
    }

    private fun invalidateCachedArtworkMiss(trackId: String) {
        synchronized(cachedThumbnailLruLock) {
            val prefix = "$trackId|"
            cachedThumbnailMissKeys.removeAll { it.startsWith(prefix) }
        }
    }

    private val upNextTrackIds: Set<String> by derivedStateOf {
        if (upNextQueue.isEmpty()) emptySet() else upNextQueue.mapTo(HashSet(upNextQueue.size)) { it.id }
    }

    fun isManualUpNext(trackId: String): Boolean = upNextTrackIds.contains(trackId)

    val visibleTracks: List<TrackSummary> by derivedStateOf {
        val q = searchQuery.trim()
        val filtered = if (q.isEmpty()) {
            tracks
        } else {
            tracks.filter {
                it.name.contains(q, ignoreCase = true) ||
                    it.folderPath.contains(q, ignoreCase = true) ||
                    (it.title?.contains(q, ignoreCase = true) == true) ||
                    (it.artist?.contains(q, ignoreCase = true) == true) ||
                    (it.album?.contains(q, ignoreCase = true) == true)
            }
        }
        when (librarySortOption) {
            LibrarySortOption.DEFAULT -> filtered
            LibrarySortOption.TITLE_ASC -> filtered.sortedWith(
                compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayTitle }
            )
            LibrarySortOption.ARTIST_ASC -> filtered.sortedWith(
                compareBy<TrackSummary, String>(String.CASE_INSENSITIVE_ORDER) { it.displayArtist ?: "\uFFFF" }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.displayTitle }
            )
            LibrarySortOption.ALBUM_ASC -> filtered.sortedWith(
                compareBy<TrackSummary, String>(String.CASE_INSENSITIVE_ORDER) { it.displayAlbum }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.displayTitle }
            )
            LibrarySortOption.SIZE_DESC -> filtered.sortedByDescending { it.sizeBytes }
            LibrarySortOption.MODIFIED_DESC -> filtered.sortedByDescending { it.modifiedAt ?: "" }
        }
    }

    val visibleAlbumGroups: List<AlbumGroup> by derivedStateOf {
        val source = visibleTracks
        if (source.isEmpty()) {
            emptyList()
        } else {
            val grouped = LinkedHashMap<String, MutableList<TrackSummary>>()
            for (track in source) {
                val albumTitle = track.displayAlbum
                val key = albumTitle.lowercase(Locale.ROOT).ifEmpty { "cloudtune" }
                grouped.getOrPut(key) { ArrayList() }.add(track)
            }
            grouped.entries.map { (key, albumTracks) ->
                val title = albumTracks.first().displayAlbum
                val artist = albumTracks.firstNotNullOfOrNull { it.displayArtist }
                val subtitle = if (artist != null) {
                    "$artist · ${albumTracks.size} 首"
                } else {
                    "${albumTracks.size} 首曲目"
                }
                AlbumGroup(
                    id = "album:$key",
                    title = title,
                    subtitle = subtitle,
                    tracks = albumTracks
                )
            }
        }
    }

    val currentTrack: TrackSummary? by derivedStateOf {
        val held = activeTrack
        if (held != null && (held.id == currentTrackId || currentTrackId == null)) {
            held
        } else {
            val id = currentTrackId
            if (id == null) {
                null
            } else {
                tracksById[id]
                    ?: cloudBrowser.payload?.audioFiles?.firstOrNull { it.id == id }
                    ?: held
            }
        }
    }

    val upcomingTracks: List<TrackSummary> by derivedStateOf {
        val unboundedLimit = maxOf(64, upNextQueue.size + tracks.size)
        PlaybackQueueResolver.upcomingPreview(
            currentTrack = currentTrack,
            libraryTracks = tracks,
            upNextQueue = upNextQueue,
            shuffle = shuffle,
            shuffleOrderIds = shuffleOrderIds,
            loopMode = loopMode,
            limit = unboundedLimit,
            precomputedOrdered = orderedBaseTracks,
            orderedIndexById = trackIndexById
        )
    }

    val canSkipNext: Boolean by derivedStateOf {
        PlaybackQueueResolver.canSkipNext(
            currentTrack = currentTrack,
            libraryTracks = tracks,
            upNextQueue = upNextQueue,
            shuffle = shuffle,
            shuffleOrderIds = shuffleOrderIds,
            loopMode = loopMode,
            precomputedOrdered = orderedBaseTracks,
            orderedIndexById = trackIndexById
        )
    }

    val canSkipPrevious: Boolean by derivedStateOf {
        val effectiveTime = if (isPastRestartThreshold) PlaybackQueueResolver.RESTART_THRESHOLD_SECONDS else 0.0
        PlaybackQueueResolver.canSkipPrevious(
            currentTrack = currentTrack,
            libraryTracks = tracks,
            shuffle = shuffle,
            shuffleOrderIds = shuffleOrderIds,
            loopMode = loopMode,
            precomputedOrdered = orderedBaseTracks,
            orderedIndexById = trackIndexById,
            currentTimeSeconds = effectiveTime
        )
    }

    val canTogglePlayback: Boolean by derivedStateOf {
        !(currentTrack == null && upNextQueue.isEmpty() && tracks.isEmpty())
    }

    val downloadTransfers: List<TransferStatus> by derivedStateOf {
        transferSnapshot.items.filter { it.kind == "download" }
    }

    val hasUncommittedCacheDraft: Boolean by derivedStateOf {
        cacheLimitDraft.trim() != committedSettings.cacheLimitMb.toString()
    }

    val hasUncommittedThreadDrafts: Boolean by derivedStateOf {
        downloadThreadsDraft.trim() != committedSettings.downloadThreads.toString() ||
            cacheThreadsDraft.trim() != committedSettings.cacheThreads.toString()
    }

    init {
        uiPrefs?.let { prefs ->
            committedSettings = committedSettings.copy(
                appearanceMode = AppearanceMode.fromWire(prefs.getString(KEY_APPEARANCE_MODE, null)),
                dynamicColorEnabled = prefs.getBoolean(KEY_DYNAMIC_COLOR, false)
            )
        }
        syncDraftsFromCommitted()
        cloudClient.onCredentialRefreshed = { refreshedCred, clientEpoch ->
            val capturedEpoch = authEpoch
            val keyToKeep = activeAccountKey ?: refreshedCred.accountKey
            val toPersist = if (!keyToKeep.isNullOrBlank()) {
                refreshedCred.withAccountKey(keyToKeep)
            } else {
                refreshedCred
            }
            runCatching {
                credentialSaveMutex.withLock {
                    withContext(ioDispatcher) {
                        if (
                            authEpoch == capturedEpoch &&
                            cloudClient.sessionEpoch == clientEpoch &&
                            cloudClient.persistedCredential != null
                        ) {
                            credentialStore?.saveCredential(toPersist)
                        }
                    }
                }
            }
        }
        transferEngine.setOnActivityChange { snapshot, hasActive ->
            scope.launch {
                handleTransferActivityChange(snapshot, hasActive)
            }
        }
        val selfRef = java.lang.ref.WeakReference(this)
        val diagListenerIdRef = java.util.concurrent.atomic.AtomicReference<UUID?>(null)
        val diagRefreshErrorHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, _ ->
            selfRef.get()?.diagRefreshPending?.set(false)
            diagListenerIdRef.getAndSet(null)?.let { CloudTuneDiagLog.removeListener(it) }
        }
        val listenerId = CloudTuneDiagLog.addListener {
            val rt = selfRef.get()
            if (rt == null || !rt.scope.isActive) {
                diagListenerIdRef.getAndSet(null)?.let { CloudTuneDiagLog.removeListener(it) }
            } else if (rt.diagRefreshPending.compareAndSet(false, true)) {
                val launchRes = runCatching {
                    rt.scope.launch(diagRefreshErrorHandler) {
                        rt.diagRefreshPending.set(false)
                        rt.diagLogs = CloudTuneDiagLog.snapshot()
                    }
                }
                if (launchRes.isFailure) {
                    rt.diagRefreshPending.set(false)
                    diagListenerIdRef.getAndSet(null)?.let { CloudTuneDiagLog.removeListener(it) }
                }
            }
        }
        diagListenerIdRef.set(listenerId)
        scope.coroutineContext[Job]?.invokeOnCompletion {
            diagListenerIdRef.getAndSet(null)?.let { CloudTuneDiagLog.removeListener(it) }
            CloudTuneDiagLog.removeListener(listenerId)
        }
        networkMonitor.addListener { snap, epochAdvanced ->
            val transitionedOnline = !lastObservedNetworkOnline && snap.isOnline
            lastObservedNetworkOnline = snap.isOnline
            if (epochAdvanced) {
                cloudClient.invalidateAllEdgeUrls()
            }
            if (epochAdvanced || transitionedOnline) {
                wakeNetworkRecoveryWaiters()
            }
        }
        if (enableLiveLoops) {
            networkMonitor.start()
            bindSkipBridge()
            if (appCtx != null) {
                connectMediaController(appCtx)
            }
        }
    }

    private fun wakeNetworkRecoveryWaiters() {
        val toComplete = synchronized(networkSignalLock) {
            val prev = networkWakeSignal
            networkWakeSignal = CompletableDeferred()
            prev
        }
        toComplete.complete(Unit)
    }

    private suspend fun awaitNetworkOnlineOrEpochAdvance() {
        while (!networkMonitor.isOnline && !userPausedOrInterrupted && isAuthenticated) {
            val signal = synchronized(networkSignalLock) {
                if (networkMonitor.isOnline || userPausedOrInterrupted || !isAuthenticated) null else networkWakeSignal
            } ?: break
            signal.await()
        }
    }

    fun hasActiveOrRecoveringPlayback(): Boolean {
        if (!isAuthenticated || currentTrackId == null) return false
        if (isPlaying || isBuffering || loadingTrackId != null) return true
        return recoveryState in setOf(
            PlaybackRecoveryState.PLAYING,
            PlaybackRecoveryState.BUFFERING_RETRY,
            PlaybackRecoveryState.WAITING_FOR_NETWORK,
            PlaybackRecoveryState.ONLINE_BACKOFF_RETRY,
            PlaybackRecoveryState.RECOVERING_POSITION
        )
    }

    private fun isPlayerReadyForResumptionSnapshot(player: Player): Boolean {
        val state = runCatching { player.playbackState }.getOrDefault(Player.STATE_IDLE)
        if (state != Player.STATE_READY && state != Player.STATE_BUFFERING) return false
        val itemCount = runCatching { player.mediaItemCount }.getOrDefault(0)
        if (itemCount <= 0) return false
        val item = runCatching { player.currentMediaItem }.getOrNull()
        if (item != null && !isCurrentPlaybackMediaItem(item)) return false
        return true
    }

    internal fun persistActiveResumptionFromPlayer(player: Player?, force: Boolean = false): Boolean {
        val target = player ?: return false
        val track = currentTrack ?: return false
        if (!isPlayerReadyForResumptionSnapshot(target)) return false
        val posMs = runCatching { target.currentPosition }.getOrNull()?.takeIf { it >= 0L } ?: return false
        persistResumptionPoint(track, posMs, force = force)
        return true
    }

    internal fun persistActiveResumptionPosition(positionMs: Long? = null, force: Boolean = false) {
        val track = currentTrack ?: return
        val posMs = (positionMs
            ?: boundRawServicePlayer?.takeIf { isPlayerReadyForResumptionSnapshot(it) }
                ?.let { runCatching { it.currentPosition }.getOrNull() }?.takeIf { it >= 0L }
            ?: mediaController?.takeIf { isPlayerReadyForResumptionSnapshot(it) }
                ?.let { runCatching { it.currentPosition }.getOrNull() }?.takeIf { it >= 0L }
            ?: (currentTime * 1000.0).toLong()).coerceAtLeast(0L)
        persistResumptionPoint(track, posMs, force = force)
    }

    private fun persistResumptionPoint(track: TrackSummary, positionMs: Long, force: Boolean = false) {
        val prefs = uiPrefs ?: return
        val bucketHash = activeAccountKey?.let { Cloud189Protocol.accountBucketHash(it) }
            ?: resumedAccountBucketHash
            ?: return
        val clampedPosMs = positionMs.coerceAtLeast(0L)
        val nowMs = resumeClockMs()
        val trackChanged = (lastPersistedResumeTrackId != track.id)
        val intervalMs = resumePersistIntervalMs.coerceAtLeast(0L)
        val elapsedMs = nowMs - lastPersistedResumeMs
        if (!force && !trackChanged && lastPersistedResumeTrackId != null && elapsedMs in 0L until intervalMs) {
            return
        }
        val hasLegacyKeys = prefs.contains(KEY_LEGACY_RESUME_ACCOUNT) || prefs.contains(KEY_LEGACY_RESUME_TRACK_NAME)
        if (!trackChanged &&
            lastPersistedResumeTrackId != null &&
            lastPersistedResumePositionMs == clampedPosMs &&
            !hasLegacyKeys
        ) {
            lastPersistedResumeMs = nowMs
            return
        }
        lastPersistedResumeMs = nowMs
        lastPersistedResumeTrackId = track.id
        lastPersistedResumePositionMs = clampedPosMs
        prefs.edit()
            .putString(KEY_RESUME_ACCOUNT_HASH, bucketHash)
            .putString(KEY_RESUME_TRACK_ID, track.id)
            .putLong(KEY_RESUME_POSITION_MS, clampedPosMs)
            .remove(KEY_LEGACY_RESUME_ACCOUNT)
            .remove(KEY_LEGACY_RESUME_TRACK_NAME)
            .apply()
    }

    @OptIn(UnstableApi::class)
    fun preparePlaybackResumptionSnapshot(isForPlayback: Boolean = true): MediaSession.MediaItemsWithStartPosition? {
        val prefs = uiPrefs ?: return null
        val savedHash = prefs.getString(KEY_RESUME_ACCOUNT_HASH, null)?.takeIf { it.isNotBlank() } ?: return null
        val savedTrackId = prefs.getString(KEY_RESUME_TRACK_ID, null)?.takeIf { it.isNotBlank() } ?: return null
        val savedPosMs = prefs.getLong(KEY_RESUME_POSITION_MS, 0L).coerceAtLeast(0L)
        val activeMatchesSaved = activeAccountKey?.let { Cloud189Protocol.accountBucketHash(it) == savedHash } == true
        val cm = if (activeMatchesSaved && cacheManager != null) {
            cacheManager!!
        } else {
            val paths = accountStore.pathsForBucketHash(savedHash) ?: return null
            CacheManager(paths.cacheDir)
        }
        val cachedFile = cm.existingCachedFile(savedTrackId) ?: return null
        val fileUri = Uri.fromFile(cachedFile)?.toString() ?: cachedFile.toURI().toString()
        val inMemoryTrack = if (activeMatchesSaved) tracksById[savedTrackId] else null
        val persistedLibraryTrack = inMemoryTrack ?: runCatching {
            accountStore.loadLibraryForBucketHash(savedHash).firstOrNull { it.id == savedTrackId }
        }.getOrNull()
        val track = persistedLibraryTrack ?: run {
            val extracted = runCatching {
                AudioMetadataHelper.extract(
                    localFile = cachedFile,
                    fallbackTitle = cachedFile.name,
                    fallbackArtist = null,
                    fallbackAlbum = "CloudTune"
                )
            }.getOrNull()
            TrackSummary(
                id = savedTrackId,
                name = extracted?.title?.takeIf { it.isNotBlank() } ?: Cloud189Protocol.cleanedDisplayTitle(cachedFile.name),
                folderPath = "",
                sizeBytes = cachedFile.length(),
                title = extracted?.title?.takeIf { it.isNotBlank() },
                artist = extracted?.artist,
                album = extracted?.album?.takeIf { it.isNotBlank() },
                durationSeconds = extracted?.durationSeconds,
                qualityBadge = extracted?.qualityBadge
            )
        }
        val resolvedTitle = track.title?.takeIf { it.isNotBlank() } ?: track.name
        val resolvedArtist = track.displayArtist
        val resolvedAlbum = track.album?.takeIf { it.isNotBlank() } ?: "CloudTune"
        if (isForPlayback && currentTrackId == null) {
            playbackGeneration += 1
            resumedAccountBucketHash = savedHash
            activeTrack = track
            currentTrackId = track.id
            nowPlayingTitle = resolvedTitle
            nowPlayingArtist = resolvedArtist
            nowPlayingAlbum = resolvedAlbum
            updateCurrentTimeAndSyncThreshold(savedPosMs / 1000.0)
            recoveryState = PlaybackRecoveryState.RECOVERING_POSITION
            userPausedOrInterrupted = false
        }
        val meta = buildMediaMetadata(
            track = track,
            title = resolvedTitle,
            artist = resolvedArtist,
            album = resolvedAlbum,
            artworkBytes = null,
            generation = playbackGeneration
        )
        val item = MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(fileUri)
            .setMediaMetadata(meta)
            .build()
        return MediaSession.MediaItemsWithStartPosition(listOf(item), 0, savedPosMs)
    }

    private fun updateCurrentTimeAndSyncThreshold(nextSeconds: Double) {
        val wasPastThreshold = currentTime >= PlaybackQueueResolver.RESTART_THRESHOLD_SECONDS
        val isPastThreshold = nextSeconds >= PlaybackQueueResolver.RESTART_THRESHOLD_SECONDS
        currentTime = nextSeconds
        if (wasPastThreshold != isPastThreshold) {
            syncQueueAvailabilityToBridge()
        }
    }

    private fun syncQueueAvailabilityToBridge() {
        if (!enableLiveLoops) return
        PlaybackSessionBridge.updateAvailability(canNext = canSkipNext, canPrev = canSkipPrevious)
    }

    private fun settingsMutexFor(accountId: String): Mutex =
        settingsMutexes.computeIfAbsent(accountId) { Mutex() }

    private fun mirrorThemePrefs(mode: AppearanceMode, dynamicColor: Boolean) {
        uiPrefs?.edit()
            ?.putString(KEY_APPEARANCE_MODE, mode.wireValue)
            ?.putBoolean(KEY_DYNAMIC_COLOR, dynamicColor)
            ?.apply()
    }

    fun syncDraftsFromCommitted() {
        applyDraftSync(DraftSyncScope.ALL)
    }

    private fun applyDraftSync(scopeTarget: DraftSyncScope) {
        when (scopeTarget) {
            DraftSyncScope.NONE -> return
            DraftSyncScope.CACHE_LIMIT_ONLY -> {
                cacheLimitDraft = committedSettings.cacheLimitMb.toString()
            }
            DraftSyncScope.THREADS_ONLY -> {
                downloadThreadsDraft = committedSettings.downloadThreads.toString()
                cacheThreadsDraft = committedSettings.cacheThreads.toString()
            }
            DraftSyncScope.ALL -> {
                cacheLimitDraft = committedSettings.cacheLimitMb.toString()
                downloadThreadsDraft = committedSettings.downloadThreads.toString()
                cacheThreadsDraft = committedSettings.cacheThreads.toString()
            }
        }
        val prevErr = settingsValidationError
        if (prevErr != null && statusMessage == prevErr) {
            setStatus(null, StatusKind.INFO)
        }
        settingsValidationError = null
    }

    fun noteDraftEdited() {
        val prevErr = settingsValidationError
        if (prevErr != null && statusMessage == prevErr) {
            setStatus(null, StatusKind.INFO)
        }
        settingsValidationError = null
    }

    internal suspend fun mutateAccountSettings(
        expectedAccount: String? = null,
        successMessage: String? = null,
        draftSync: DraftSyncScope = DraftSyncScope.NONE,
        transform: (AccountSettings) -> AccountSettings
    ): Boolean {
        val acct = expectedAccount ?: activeAccountKey
        if (acct == null) {
            if (expectedAccount != null) return false
            val updated = transform(committedSettings)
            committedSettings = updated
            applyDraftSync(draftSync)
            if (successMessage != null) setStatus(successMessage, StatusKind.INFO)
            return true
        }
        val mutex = settingsMutexFor(acct)
        return mutex.withLock {
            if (!isAuthenticated || activeAccountKey != acct) {
                return@withLock false
            }
            val ioResult = runCatching {
                withContext(ioDispatcher) {
                    val base = accountStore.loadSettingsOrNull(acct) ?: committedSettings
                    val updated = transform(base)
                    accountStore.saveSettings(acct, updated)
                    updated
                }
            }
            val saved = ioResult.getOrElse { err ->
                if (isAuthenticated && activeAccountKey == acct) {
                    setStatus("保存设置失败：${err.message ?: "磁盘写入异常"}", StatusKind.ERROR)
                }
                return@withLock false
            }
            if (!isAuthenticated || activeAccountKey != acct) {
                return@withLock false
            }
            committedSettings = saved
            applyDraftSync(draftSync)
            if (successMessage != null) setStatus(successMessage, StatusKind.INFO)
            true
        }
    }

    suspend fun commitCacheLimitDraftAsync(): Boolean {
        val parsed = cacheLimitDraft.trim().toLongOrNull()
        if (parsed == null || parsed < AccountSettings.MIN_CACHE_LIMIT_MB) {
            val msg = "缓存上限至少设为 256 MB。"
            settingsValidationError = msg
            setStatus(msg, StatusKind.ERROR)
            return false
        }
        val expectedAccount = activeAccountKey
        val cm = cacheManager
        val ok = mutateAccountSettings(
            expectedAccount = expectedAccount,
            successMessage = "缓存限制已更新",
            draftSync = DraftSyncScope.CACHE_LIMIT_ONLY
        ) { prev -> prev.copy(cacheLimitMb = parsed) }
        if (ok && cm != null) {
            runCatching {
                withContext(ioDispatcher) { cm.pruneToLimit(parsed * 1024L * 1024L) }
            }.onSuccess { prunedUsage ->
                if (isAuthenticated && activeAccountKey == expectedAccount && cm === cacheManager) {
                    cacheUsageBytes = prunedUsage
                    clearCachedArtworkThumbnails()
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (isAuthenticated && activeAccountKey == expectedAccount && cm === cacheManager) {
                    setStatus("清理超限缓存失败：${err.message ?: "磁盘访问异常"}", StatusKind.ERROR)
                }
            }
        }
        return ok
    }

    fun commitCacheLimitDraft() {
        scope.launch {
            commitCacheLimitDraftAsync()
        }
    }

    suspend fun commitTransferThreadsDraftAsync(): Boolean {
        val dl = downloadThreadsDraft.trim().toIntOrNull()
        if (dl == null || dl !in 1..AccountSettings.MAX_DOWNLOAD_THREADS) {
            val msg = "下载线程范围是 1-${AccountSettings.MAX_DOWNLOAD_THREADS}"
            settingsValidationError = msg
            setStatus(msg, StatusKind.ERROR)
            return false
        }
        val ct = cacheThreadsDraft.trim().toIntOrNull()
        if (ct == null || ct !in 1..AccountSettings.MAX_CACHE_THREADS) {
            val msg = "缓存线程范围是 1-${AccountSettings.MAX_CACHE_THREADS}"
            settingsValidationError = msg
            setStatus(msg, StatusKind.ERROR)
            return false
        }
        return mutateAccountSettings(
            expectedAccount = activeAccountKey,
            successMessage = "传输参数已更新",
            draftSync = DraftSyncScope.THREADS_ONLY
        ) { prev -> prev.copy(downloadThreads = dl, cacheThreads = ct) }
    }

    fun commitTransferThreadsDraft() {
        scope.launch {
            commitTransferThreadsDraftAsync()
        }
    }

    fun tryLeaveSettingsModule(targetModule: ModuleTab): Boolean {
        if (activeModule != ModuleTab.SETTINGS || targetModule == ModuleTab.SETTINGS) {
            activeModule = targetModule
            return true
        }
        val cacheDirty = hasUncommittedCacheDraft
        val threadsDirty = hasUncommittedThreadDrafts
        if (!cacheDirty && !threadsDirty) {
            settingsValidationError = null
            activeModule = targetModule
            return true
        }
        if (cacheDirty) {
            val parsed = cacheLimitDraft.trim().toLongOrNull()
            if (parsed == null || parsed < AccountSettings.MIN_CACHE_LIMIT_MB) {
                val msg = "缓存上限至少设为 256 MB。"
                settingsValidationError = msg
                setStatus(msg, StatusKind.ERROR)
                return false
            }
        }
        if (threadsDirty) {
            val dl = downloadThreadsDraft.trim().toIntOrNull()
            if (dl == null || dl !in 1..AccountSettings.MAX_DOWNLOAD_THREADS) {
                val msg = "下载线程范围是 1-${AccountSettings.MAX_DOWNLOAD_THREADS}"
                settingsValidationError = msg
                setStatus(msg, StatusKind.ERROR)
                return false
            }
            val ct = cacheThreadsDraft.trim().toIntOrNull()
            if (ct == null || ct !in 1..AccountSettings.MAX_CACHE_THREADS) {
                val msg = "缓存线程范围是 1-${AccountSettings.MAX_CACHE_THREADS}"
                settingsValidationError = msg
                setStatus(msg, StatusKind.ERROR)
                return false
            }
        }
        settingsValidationError = null
        scope.launch {
            var ok = true
            if (cacheDirty) {
                ok = commitCacheLimitDraftAsync()
            }
            if (ok && threadsDirty) {
                ok = commitTransferThreadsDraftAsync()
            }
            if (ok && activeModule == ModuleTab.SETTINGS) {
                activeModule = targetModule
            }
        }
        return true
    }

    fun updatePlaybackMode(mode: PlaybackMode) {
        val msg = if (mode == PlaybackMode.DOWNLOAD_FIRST) "已切到优先缓存播放" else "已切到边播边缓存"
        scope.launch {
            mutateAccountSettings(successMessage = msg) { prev -> prev.copy(playbackMode = mode) }
            scheduleUpcomingPrefetch()
        }
    }

    fun updateAppearanceMode(mode: AppearanceMode) {
        committedSettings = committedSettings.copy(appearanceMode = mode)
        mirrorThemePrefs(mode, dynamicColorEnabled)
        scope.launch {
            mutateAccountSettings { prev -> prev.copy(appearanceMode = mode) }
        }
    }

    fun updateDynamicColorEnabled(enabled: Boolean) {
        committedSettings = committedSettings.copy(dynamicColorEnabled = enabled)
        mirrorThemePrefs(themeMode, enabled)
        scope.launch {
            mutateAccountSettings { prev -> prev.copy(dynamicColorEnabled = enabled) }
        }
    }

    fun retrySessionRestore(): Deferred<Unit> = bootstrap()

    /**
     * Single-flight cold-start bootstrap shared between `MainActivity` and `PlaybackService`
     * so concurrent launches never trigger duplicate refresh-token exchanges.
     */
    fun bootstrap(): Deferred<Unit> = synchronized(bootstrapLock) {
        if (isAuthenticated) return CompletableDeferred(Unit)
        val existing = bootstrapDeferred
        if (existing != null && existing.isActive) return existing
        val expectedAuthEpoch = authEpoch
        val pendingCleanup = cookieCleanupDeferred
        operationBusyToken += 1
        val myBusyToken = operationBusyToken
        val assignedBusy = "恢复天翼登录会话..."
        var selfDeferred: Deferred<Unit>? = null
        val created = scope.async {
            var hadStoredCredential = false
            var credentialReadFailed = false
            try {
                if (pendingCleanup != null) {
                    try {
                        pendingCleanup.await()
                    } catch (ce: CancellationException) {
                        if (!isActive) throw ce
                    } catch (_: Throwable) {
                    }
                }
                if (!isActive || authEpoch != expectedAuthEpoch || isAuthenticated) return@async
                val stored = try {
                    withContext(ioDispatcher) {
                        if (authEpoch == expectedAuthEpoch) credentialStore?.loadCredential() else null
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    credentialReadFailed = true
                    throw e
                } ?: run {
                    if (authEpoch == expectedAuthEpoch) {
                        canRetryStoredSessionRestore = false
                    }
                    return@async
                }
                if (!isActive || authEpoch != expectedAuthEpoch || isAuthenticated) return@async
                hadStoredCredential = true
                isBootstrapping = true
                busyLabel = assignedBusy
                val res = cloudClient.restoreSessionProgressive(
                    credential = stored,
                    onIntermediateCredentialPersisted = { interCred ->
                        val keyToKeep = interCred.accountKey ?: stored.accountKey
                        val toSave = if (!keyToKeep.isNullOrBlank()) {
                            interCred.withAccountKey(keyToKeep)
                        } else {
                            interCred
                        }
                        runCatching {
                            credentialSaveMutex.withLock {
                                withContext(ioDispatcher) {
                                    if (authEpoch == expectedAuthEpoch) {
                                        credentialStore?.saveCredential(toSave)
                                    }
                                }
                            }
                        }
                    }
                )
                val restored = res.payload
                val clientEpoch = res.epoch
                if (authEpoch != expectedAuthEpoch) {
                    cloudClient.clearSessionImmediate(clientEpoch)
                    return@async
                }
                val identity = Cloud189Protocol.resolveAccountIdentity(
                    activeSession = restored.activeSession,
                    persistedCredential = restored.persistedCredential ?: stored,
                    priorAccountKey = stored.accountKey
                )
                if (authEpoch != expectedAuthEpoch) {
                    cloudClient.clearSessionImmediate(clientEpoch)
                    return@async
                }
                restored.persistedCredential?.let { cred ->
                    runCatching {
                        credentialSaveMutex.withLock {
                            withContext(ioDispatcher) {
                                if (authEpoch == expectedAuthEpoch) {
                                    credentialStore?.saveCredential(cred.withAccountKey(identity.storageKey))
                                }
                            }
                        }
                    }.onFailure { err ->
                        if (authEpoch == expectedAuthEpoch) {
                            setStatus("登录凭据持久化警告：${err.message}", StatusKind.ERROR)
                        }
                    }
                }
                if (authEpoch != expectedAuthEpoch) {
                    cloudClient.clearSessionImmediate(clientEpoch)
                    return@async
                }
                canRetryStoredSessionRestore = false
                activateAccount(
                    storageKey = identity.storageKey,
                    displayName = identity.displayName,
                    expectedAuthEpoch = expectedAuthEpoch
                )
                if (authEpoch != expectedAuthEpoch || !isAuthenticated) {
                    if (authEpoch != expectedAuthEpoch) {
                        cloudClient.clearSessionImmediate(clientEpoch)
                    }
                    return@async
                }
                val initialRoot = res.initialRootBrowse
                if (initialRoot != null) {
                    val rootPane = BrowserPaneState(breadcrumbs = listOf(BreadcrumbItem.ROOT), payload = initialRoot)
                    cloudBrowser = rootPane
                    if (videoBrowser.payload == null && videoBrowserGeneration == videoBrowserIdleGeneration) {
                        videoBrowser = rootPane
                    }
                } else {
                    browseToSuspend(BrowserScope.CLOUD, null, listOf(BreadcrumbItem.ROOT), showBusy = false)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (authEpoch == expectedAuthEpoch) {
                    isAuthenticated = false
                    val sessionExpired = (e as? CloudTuneException)?.isSessionExpired == true
                    canRetryStoredSessionRestore = (hadStoredCredential || credentialReadFailed) && !sessionExpired
                    setStatus(e.message, StatusKind.ERROR)
                }
            } finally {
                if (operationBusyToken == myBusyToken && busyLabel == assignedBusy) {
                    busyLabel = null
                }
                if (authEpoch == expectedAuthEpoch) {
                    isBootstrapping = false
                }
                synchronized(bootstrapLock) {
                    if (selfDeferred != null && bootstrapDeferred === selfDeferred) {
                        bootstrapDeferred = null
                    }
                }
            }
        }
        if (!created.isCompleted) {
            selfDeferred = created
            bootstrapDeferred = created
        }
        created
    }

    fun beginQrLogin() {
        qrPollJob?.cancel()
        val startEpoch: Int
        val myBusyToken: Int
        synchronized(bootstrapLock) {
            startEpoch = authEpoch
            operationBusyToken += 1
            myBusyToken = operationBusyToken
        }
        scope.launch {
            val assignedBusy = "生成二维码..."
            busyLabel = assignedBusy
            try {
                val start = cloudClient.startQrLogin()
                if (authEpoch != startEpoch || isAuthenticated) return@launch
                qrContent = start.qrContent
                qrHint = start.message
                setStatus(start.message, StatusKind.INFO)
                val bmp = withContext(ioDispatcher) {
                    QrCodeHelper.generateQrBitmap(start.qrContent, 480)
                }
                if (authEpoch != startEpoch || isAuthenticated) return@launch
                qrBitmap = bmp
                startQrPolling(startEpoch)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (authEpoch == startEpoch) {
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.ERROR,
                        stage = "auth",
                        httpStatus = CloudTuneDiagLog.extractHttpStatus(e),
                        reasonCode = CloudTuneDiagLog.classifyThrowableReason(e).takeIf { it != "UNKNOWN_ERROR" }
                            ?: "QR_START_FAILED",
                        networkEpoch = networkMonitor.networkEpoch,
                        transport = networkMonitor.snapshot.transportKey
                    )
                    setStatus(e.message, StatusKind.ERROR)
                }
            } finally {
                if (operationBusyToken == myBusyToken && busyLabel == assignedBusy) {
                    busyLabel = null
                }
            }
        }
    }

    private fun startQrPolling(startEpoch: Int = authEpoch) {
        qrPollJob?.cancel()
        qrPollJob = scope.launch {
            while (isActive && authEpoch == startEpoch) {
                delay(2500L)
                if (!isActive || authEpoch != startEpoch) return@launch
                try {
                    val (poll, clientEpoch) = cloudClient.pollQrLoginWithEpoch()
                    if (!isActive || authEpoch != startEpoch) {
                        if (clientEpoch != null) {
                            cloudClient.clearSessionImmediate(clientEpoch)
                        }
                        return@launch
                    }
                    qrHint = poll.message
                    setStatus(
                        poll.message,
                        if (poll.state == QrLoginState.EXPIRED) StatusKind.ERROR else StatusKind.INFO
                    )
                    when (poll.state) {
                        QrLoginState.AUTHENTICATED -> {
                            val qrAuthEpoch: Int
                            val pendingCleanup: Deferred<Unit>?
                            synchronized(bootstrapLock) {
                                if (authEpoch != startEpoch) {
                                    if (clientEpoch != null) {
                                        cloudClient.clearSessionImmediate(clientEpoch)
                                    }
                                    return@launch
                                }
                                authEpoch += 1
                                qrAuthEpoch = authEpoch
                                pendingCleanup = cookieCleanupDeferred
                                isBootstrapping = false
                                bootstrapDeferred?.cancel()
                                bootstrapDeferred = null
                            }
                            if (pendingCleanup != null) {
                                try {
                                    pendingCleanup.await()
                                } catch (ce: CancellationException) {
                                    if (!isActive) throw ce
                                } catch (_: Throwable) {
                                }
                            }
                            if (!isActive || authEpoch != qrAuthEpoch) {
                                if (clientEpoch != null) {
                                    cloudClient.clearSessionImmediate(clientEpoch)
                                }
                                return@launch
                            }
                            val active = cloudClient.activeSession
                            val persisted = cloudClient.persistedCredential
                            val identity = if (active != null) {
                                Cloud189Protocol.resolveAccountIdentity(active, persisted)
                            } else {
                                val fallbackDisplay = poll.accountName ?: Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME
                                val fallbackKey = if (fallbackDisplay != Cloud189Constants.DEFAULT_ACCOUNT_DISPLAY_NAME) {
                                    fallbackDisplay
                                } else {
                                    Cloud189Protocol.deriveFallbackAccountKey(
                                        refreshToken = persisted?.refreshToken,
                                        accessToken = null,
                                        sessionKey = UUID.randomUUID().toString()
                                    )
                                }
                                Cloud189Protocol.AccountIdentity(fallbackKey, fallbackDisplay)
                            }
                            persisted?.let { cred ->
                                runCatching {
                                    credentialSaveMutex.withLock {
                                        withContext(ioDispatcher) {
                                            if (authEpoch == qrAuthEpoch) {
                                                credentialStore?.saveCredential(cred.withAccountKey(identity.storageKey))
                                            }
                                        }
                                    }
                                }.onFailure { err ->
                                    if (authEpoch == qrAuthEpoch) {
                                        CloudTuneDiagLog.record(
                                            level = CloudTuneDiagLog.Level.WARN,
                                            stage = "auth",
                                            reasonCode = "CREDENTIAL_SAVE_FAILED",
                                            networkEpoch = networkMonitor.networkEpoch,
                                            transport = networkMonitor.snapshot.transportKey
                                        )
                                        setStatus("登录凭据保存异常：${err.message}", StatusKind.ERROR)
                                    }
                                }
                            }
                            if (authEpoch != qrAuthEpoch) {
                                if (clientEpoch != null) {
                                    cloudClient.clearSessionImmediate(clientEpoch)
                                }
                                return@launch
                            }
                            qrContent = null
                            qrBitmap = null
                            activateAccount(
                                storageKey = identity.storageKey,
                                displayName = identity.displayName,
                                expectedAuthEpoch = qrAuthEpoch
                            )
                            if (authEpoch != qrAuthEpoch || !isAuthenticated) {
                                if (authEpoch != qrAuthEpoch && clientEpoch != null) {
                                    cloudClient.clearSessionImmediate(clientEpoch)
                                }
                                return@launch
                            }
                            browseToSuspend(BrowserScope.CLOUD, null, listOf(BreadcrumbItem.ROOT), showBusy = false)
                            return@launch
                        }
                        QrLoginState.EXPIRED -> {
                            CloudTuneDiagLog.record(
                                level = CloudTuneDiagLog.Level.WARN,
                                stage = "auth",
                                reasonCode = "QR_EXPIRED",
                                networkEpoch = networkMonitor.networkEpoch,
                                transport = networkMonitor.snapshot.transportKey
                            )
                            qrContent = null
                            qrBitmap = null
                            return@launch
                        }
                        else -> Unit
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    if (authEpoch == startEpoch) {
                        CloudTuneDiagLog.record(
                            level = CloudTuneDiagLog.Level.ERROR,
                            stage = "auth",
                            httpStatus = CloudTuneDiagLog.extractHttpStatus(e),
                            reasonCode = CloudTuneDiagLog.classifyThrowableReason(e).takeIf { it != "UNKNOWN_ERROR" }
                                ?: "QR_POLL_FAILED",
                            networkEpoch = networkMonitor.networkEpoch,
                            transport = networkMonitor.snapshot.transportKey
                        )
                        setStatus(e.message, StatusKind.ERROR)
                    }
                    return@launch
                }
            }
        }
    }

    fun completeEmbeddedWebLogin(
        callbackUrl: String,
        cookiesByOrigin: Map<String, String?>,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val loginEpoch: Int
        val pendingCleanup: Deferred<Unit>?
        val myBusyToken: Int
        synchronized(bootstrapLock) {
            authEpoch += 1
            loginEpoch = authEpoch
            pendingCleanup = cookieCleanupDeferred
            isBootstrapping = false
            bootstrapDeferred?.cancel()
            bootstrapDeferred = null
            operationBusyToken += 1
            myBusyToken = operationBusyToken
        }
        scope.launch {
            val assignedBusy = "正在验证天翼登录会话..."
            busyLabel = assignedBusy
            var didAuthenticateThisRun = false
            try {
                if (pendingCleanup != null) {
                    try {
                        pendingCleanup.await()
                    } catch (ce: CancellationException) {
                        if (!isActive) throw ce
                    } catch (_: Throwable) {
                    }
                }
                if (!isActive || authEpoch != loginEpoch) return@launch
                for ((origin, header) in cookiesByOrigin) {
                    cloudClient.importWebCookies(origin, header)
                }
                val (parsed, clientEpoch) = cloudClient.exchangeRedirectForSessionWithEpoch(callbackUrl)
                if (authEpoch != loginEpoch) {
                    cloudClient.clearSessionImmediate(clientEpoch)
                    return@launch
                }
                val identity = Cloud189Protocol.resolveAccountIdentity(
                    activeSession = parsed.activeSession,
                    persistedCredential = parsed.persistedCredential
                )
                var credentialWarning: String? = null
                parsed.persistedCredential?.let { cred ->
                    runCatching {
                        credentialSaveMutex.withLock {
                            withContext(ioDispatcher) {
                                if (authEpoch == loginEpoch) {
                                    credentialStore?.saveCredential(cred.withAccountKey(identity.storageKey))
                                }
                            }
                        }
                    }.onFailure { err ->
                        val warning = "登录凭据保存异常：${err.message ?: "未知错误"}"
                        credentialWarning = warning
                        if (authEpoch == loginEpoch) {
                            setStatus(warning, StatusKind.ERROR)
                        }
                    }
                }
                if (authEpoch != loginEpoch) {
                    cloudClient.clearSessionImmediate(clientEpoch)
                    return@launch
                }
                isShowingWebLoginDialog = false
                qrPollJob?.cancel()
                qrContent = null
                qrBitmap = null
                activateAccount(
                    storageKey = identity.storageKey,
                    displayName = identity.displayName,
                    expectedAuthEpoch = loginEpoch
                )
                if (authEpoch != loginEpoch || !isAuthenticated) {
                    if (authEpoch != loginEpoch) {
                        cloudClient.clearSessionImmediate(clientEpoch)
                    }
                    return@launch
                }
                browseToSuspend(BrowserScope.CLOUD, null, listOf(BreadcrumbItem.ROOT), showBusy = false)
                if (authEpoch == loginEpoch && isAuthenticated && activeAccountKey == identity.storageKey) {
                    didAuthenticateThisRun = true
                    if (credentialWarning != null) {
                        setStatus("天翼官方网页一键登录成功（$credentialWarning）", StatusKind.ERROR)
                    } else {
                        setStatus("天翼官方网页一键登录成功", StatusKind.INFO)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (authEpoch == loginEpoch) {
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.ERROR,
                        stage = "auth",
                        httpStatus = CloudTuneDiagLog.extractHttpStatus(e),
                        reasonCode = CloudTuneDiagLog.classifyThrowableReason(e).takeIf { it != "UNKNOWN_ERROR" }
                            ?: "WEB_LOGIN_FAILED",
                        networkEpoch = networkMonitor.networkEpoch,
                        transport = networkMonitor.snapshot.transportKey
                    )
                    isShowingWebLoginDialog = false
                    setStatus(
                        "网页回调兑换失败（${e.message}），已自动切换二维码登录，可保存二维码到相册识别。",
                        StatusKind.ERROR
                    )
                    beginQrLogin()
                }
            } finally {
                if (operationBusyToken == myBusyToken && busyLabel == assignedBusy) {
                    busyLabel = null
                }
                onComplete?.invoke(didAuthenticateThisRun || isAuthenticated)
            }
        }
    }

    internal suspend fun activateAccount(
        storageKey: String,
        displayName: String,
        expectedAuthEpoch: Int = authEpoch
    ) {
        val fallbackAppearance = committedSettings.appearanceMode
        val fallbackDynamicColor = committedSettings.dynamicColorEnabled
        val loaded = withContext(ioDispatcher) {
            val paths = accountStore.paths(storageKey)
            val cm = CacheManager(paths.cacheDir)
            val usage = cm.usageBytes()
            val savedSettings = accountStore.loadSettingsOrNull(storageKey)
                ?: AccountSettings(
                    appearanceMode = fallbackAppearance,
                    dynamicColorEnabled = fallbackDynamicColor
                )
            val savedTracks = accountStore.loadLibrary(storageKey)
            transferEngine.restorePersistedDownloads(storageKey, paths.stagingDir, paths.transfersFile)
            val snap = transferEngine.snapshot()
            LoadedAccountState(cm, usage, savedSettings, savedTracks, snap)
        }
        if (authEpoch != expectedAuthEpoch) return
        val incomingBucketHash = Cloud189Protocol.accountBucketHash(storageKey)
        val priorResumedHash = resumedAccountBucketHash
        val preserveColdResumedPlayback = !isAuthenticated &&
            priorResumedHash != null &&
            priorResumedHash == incomingBucketHash &&
            currentTrackId != null
        val hadMismatchedColdResume = priorResumedHash != null && priorResumedHash != incomingBucketHash
        isAuthenticated = true
        canRetryStoredSessionRestore = false
        resumedAccountBucketHash = null
        accountStorageKey = storageKey
        accountName = displayName
        if (!preserveColdResumedPlayback) {
            playbackGeneration += 1
            if (hadMismatchedColdResume) {
                resumePersistTickerJob?.cancel()
                resumePersistTickerJob = null
                activeTrack = null
                currentTrackId = null
                nowPlayingTitle = null
                nowPlayingArtist = null
                nowPlayingAlbum = null
                nowPlayingArtwork = null
                nowPlayingQualityBadge = null
                artworkPalette = ArtworkPalette.emeraldStudioDefault
                isPlaying = false
                isBuffering = false
                recoveryState = PlaybackRecoveryState.IDLE
                currentTime = 0.0
                duration = 0.0
                lastPersistedResumeMs = 0L
                lastPersistedResumeTrackId = null
                lastPersistedResumePositionMs = -1L
                uiPrefs?.edit()
                    ?.remove(KEY_RESUME_ACCOUNT_HASH)
                    ?.remove(KEY_RESUME_TRACK_ID)
                    ?.remove(KEY_RESUME_POSITION_MS)
                    ?.remove(KEY_LEGACY_RESUME_ACCOUNT)
                    ?.remove(KEY_LEGACY_RESUME_TRACK_NAME)
                    ?.apply()
                stopAndClearAttachedPlayers()
            }
        }
        inAppVideoGeneration += 1
        activeInAppVideoJob?.cancel()
        activeInAppVideoJob = null
        lastInAppVideoJob = null
        clearInAppVideoBusyLabelIfOwned()
        externalVideoGeneration += 1
        lastExternalVideoJob?.cancel()
        lastExternalVideoJob = null
        clearExternalVideoBusyLabelIfOwned()
        cloudBrowserGeneration += 1
        videoBrowserGeneration += 1
        cloudBrowserIdleGeneration = cloudBrowserGeneration
        videoBrowserIdleGeneration = videoBrowserGeneration
        cacheManager = loaded.cacheManager
        cacheUsageBytes = loaded.usageBytes
        committedSettings = loaded.settings
        mirrorThemePrefs(themeMode, dynamicColorEnabled)
        syncDraftsFromCommitted()
        tracks = loaded.tracks
        if (preserveColdResumedPlayback) {
            loaded.tracks.firstOrNull { it.id == currentTrackId }?.let { refreshed ->
                activeTrack = refreshed
            }
        }
        libraryMutationSeq += 1L
        shuffleOrderIds = PlaybackQueueResolver.buildShuffleOrder(loaded.tracks, currentTrackId)
        transferSnapshot = loaded.snapshot
        syncQueueAvailabilityToBridge()
        if (preserveColdResumedPlayback || hadMismatchedColdResume) {
            updateUiProgressClock()
            updateResumePersistenceTicker()
        }
        handleTransferActivityChange(loaded.snapshot, loaded.snapshot.hasActiveItems)
    }

    private fun stopAndClearPlayerSafely(player: Player?) {
        val target = player ?: return
        val looper = runCatching { target.applicationLooper }.getOrNull()
        val stopAction = {
            runCatching { target.stop() }
            runCatching { target.clearMediaItems() }
        }
        if (looper != null && Looper.myLooper() != looper) {
            runCatching { Handler(looper).post { stopAction() } }
        } else {
            stopAction()
        }
    }

    private fun stopAndClearAttachedPlayers() {
        val controller = mediaController
        val rawPlayer = boundRawServicePlayer
        stopAndClearPlayerSafely(controller)
        if (rawPlayer != null && rawPlayer !== controller) {
            stopAndClearPlayerSafely(rawPlayer)
        }
    }

    private data class LoadedAccountState(
        val cacheManager: CacheManager,
        val usageBytes: Long,
        val settings: AccountSettings,
        val tracks: List<TrackSummary>,
        val snapshot: TransferSnapshotPayload
    )

    fun logout() {
        val previousAccountKey = activeAccountKey
        var immediateClearError: String? = null
        val cleanupEpoch: Int
        synchronized(bootstrapLock) {
            authEpoch += 1
            cleanupEpoch = authEpoch
            isAuthenticated = false
            isBootstrapping = false
            bootstrapDeferred?.cancel()
            bootstrapDeferred = null
            val previousCleanup = cookieCleanupDeferred
            cookieCleanupDeferred = scope.async {
                if (previousCleanup != null) {
                    try {
                        previousCleanup.await()
                    } catch (ce: CancellationException) {
                        if (!isActive) throw ce
                    } catch (_: Throwable) {
                    }
                }
                if (authEpoch != cleanupEpoch || isAuthenticated) return@async
                runCatching {
                    credentialSaveMutex.withLock {
                        withContext(ioDispatcher) {
                            if (authEpoch == cleanupEpoch && !isAuthenticated) {
                                credentialStore?.clearCredential()
                            }
                        }
                    }
                }.onFailure { err ->
                    val msg = "清理本地登录凭据失败：${err.message ?: "存储异常"}"
                    immediateClearError = msg
                    if (authEpoch == cleanupEpoch && !isAuthenticated) {
                        setStatus(msg, StatusKind.ERROR)
                    }
                }
                if (hasAndroidContext && authEpoch == cleanupEpoch && !isAuthenticated) {
                    clearWebViewCookiesAndFlush()
                }
            }
        }
        qrPollJob?.cancel()
        qrPollJob = null
        uiProgressClockJob?.cancel()
        uiProgressClockJob = null
        resumePersistTickerJob?.cancel()
        resumePersistTickerJob = null
        stablePlaybackConfirmJob?.cancel()
        stablePlaybackConfirmJob = null
        playbackStartedGen = -1
        playbackStartedPosMs = -1L
        hasConfirmedStablePlaybackInGen = false
        activePlaybackJob?.cancel()
        activePlaybackJob = null
        lastPlaybackJob = null
        retryRecoveryJob?.cancel()
        retryRecoveryJob = null
        activeInAppVideoJob?.cancel()
        activeInAppVideoJob = null
        lastInAppVideoJob = null
        scheduledPrefetchJob?.cancel()
        scheduledPrefetchJob = null
        activePrefetchJob?.cancel()
        activePrefetchJob = null
        sidecarJob?.cancel()
        sidecarJob = null
        lastExternalVideoJob?.cancel()
        lastExternalVideoJob = null
        playbackGeneration += 1
        failedControllerDispatchGeneration = -1
        userPlaySessionId += 1L
        epochRecoveryResetsForSession = 0
        inAppVideoGeneration += 1
        clearInAppVideoBusyLabelIfOwned()
        externalVideoGeneration += 1
        clearExternalVideoBusyLabelIfOwned()
        cloudBrowserGeneration += 1
        videoBrowserGeneration += 1
        cloudBrowserIdleGeneration = cloudBrowserGeneration
        videoBrowserIdleGeneration = videoBrowserGeneration
        recoveryAttempts = 0
        recoveryState = PlaybackRecoveryState.IDLE
        isBuffering = false
        userPausedOrInterrupted = false
        pendingPlaybackTrackId = null
        clearPendingMediaItem(revokePendingToken = true)
        resumedAccountBucketHash = null
        lastPersistedResumeMs = 0L
        lastPersistedResumeTrackId = null
        lastPersistedResumePositionMs = -1L
        uiPrefs?.edit()
            ?.remove(KEY_RESUME_ACCOUNT_HASH)
            ?.remove(KEY_RESUME_TRACK_ID)
            ?.remove(KEY_RESUME_POSITION_MS)
            ?.remove(KEY_LEGACY_RESUME_ACCOUNT)
            ?.remove(KEY_LEGACY_RESUME_TRACK_NAME)
            ?.apply()
        prefetchedTrackId = null
        prefetchingTrackId = null
        hasSidecarLyricsForCurrentTrack = false
        hasEmbeddedArtworkForCurrentTrack = false
        activeAudioSourceToken?.let { token ->
            activeAudioSourceToken = null
            streamServer?.revokeSource(token)
        }
        activeExternalVideoSourceToken?.let { token ->
            activeExternalVideoSourceToken = null
            streamServer?.revokeSource(token)
        }
        closeVideoPlayer()
        activeTrack = null
        currentTrackId = null
        stopAndClearAttachedPlayers()
        previousAccountKey?.let { key ->
            streamServer?.revokeAllSources(Cloud189Protocol.accountBucketHash(key))
            transferEngine.cancelAll(key)
        }
        cloudClient.clearSessionImmediate()

        busyLabel = null
        canRetryStoredSessionRestore = false
        accountName = null
        accountStorageKey = null
        cacheManager = null
        cacheUsageBytes = 0L
        clearCachedArtworkThumbnails()
        cloudBrowser = BrowserPaneState()
        videoBrowser = BrowserPaneState()
        tracks = emptyList()
        debouncedLibrarySaveJob?.cancel()
        debouncedLibrarySaveJob = null
        libraryMutationSeq += 1L
        libraryViewMode = LibraryViewMode.LIST
        librarySortOption = LibrarySortOption.DEFAULT
        upNextQueue = emptyList()
        shuffleOrderIds = emptyList()
        activeTrack = null
        currentTrackId = null
        nowPlayingTitle = null
        nowPlayingArtist = null
        nowPlayingAlbum = null
        nowPlayingArtwork = null
        nowPlayingQualityBadge = null
        nowPlayingPaneTab = NowPlayingPaneTab.QUEUE
        lyricsDocument = LyricsDocument.empty
        isLoadingLyrics = false
        artworkPalette = ArtworkPalette.emeraldStudioDefault
        isPlaying = false
        loadingTrackId = null
        currentTime = 0.0
        duration = 0.0
        isShowingNowPlayingSheet = false
        isShowingWebLoginDialog = false
        activeModule = ModuleTab.MUSIC
        pendingExternalVideoAction = null
        transferSnapshot = TransferSnapshotPayload()
        committedSettings = AccountSettings(
            appearanceMode = themeMode,
            dynamicColorEnabled = dynamicColorEnabled
        )
        syncDraftsFromCommitted()
        syncQueueAvailabilityToBridge()
        if (immediateClearError == null) {
            setStatus("已退出登录并清理当前会话", StatusKind.INFO)
        } else if (authEpoch == cleanupEpoch && !isAuthenticated) {
            setStatus(immediateClearError, StatusKind.ERROR)
        }
    }

    private suspend fun clearWebViewCookiesAndFlush() {
        val cookieMgr = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        withTimeoutOrNull(1500L) {
            suspendCancellableCoroutine<Unit> { cont ->
                runCatching {
                    cookieMgr.removeAllCookies {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }.onFailure {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }
        withContext(Dispatchers.IO) {
            runCatching { cookieMgr.flush() }
        }
    }

    fun browseTo(folderId: String?, nextCrumbs: List<BreadcrumbItem>, showBusy: Boolean = true) {
        browseTo(BrowserScope.CLOUD, folderId, nextCrumbs, showBusy)
    }

    fun browseTo(
        scopeTarget: BrowserScope,
        folderId: String?,
        nextCrumbs: List<BreadcrumbItem>,
        showBusy: Boolean = true
    ) {
        if (!isAuthenticated) return
        scope.launch {
            browseToSuspend(scopeTarget, folderId, nextCrumbs, showBusy)
        }
    }

    fun navigateBackInBrowser(scopeTarget: BrowserScope) {
        val crumbs = if (scopeTarget == BrowserScope.CLOUD) cloudBrowser.breadcrumbs else videoBrowser.breadcrumbs
        if (crumbs.size <= 1) return
        val nextCrumbs = crumbs.dropLast(1)
        browseTo(scopeTarget, nextCrumbs.lastOrNull()?.id, nextCrumbs)
    }

    private fun nextBrowserGeneration(scopeTarget: BrowserScope): Int {
        return when (scopeTarget) {
            BrowserScope.CLOUD -> {
                cloudBrowserGeneration += 1
                cloudBrowserGeneration
            }
            BrowserScope.VIDEO -> {
                videoBrowserGeneration += 1
                videoBrowserGeneration
            }
        }
    }

    private fun currentBrowserGeneration(scopeTarget: BrowserScope): Int {
        return when (scopeTarget) {
            BrowserScope.CLOUD -> cloudBrowserGeneration
            BrowserScope.VIDEO -> videoBrowserGeneration
        }
    }

    internal suspend fun browseToSuspend(
        scopeTarget: BrowserScope,
        folderId: String?,
        nextCrumbs: List<BreadcrumbItem>,
        showBusy: Boolean
    ) {
        if (!isAuthenticated) return
        val expectedAccount = activeAccountKey
        val gen = nextBrowserGeneration(scopeTarget)
        val assignedBusy: String?
        val myBusyToken: Int
        if (showBusy) {
            val label = "读取云盘目录..."
            busyLabel = label
            browserBusyToken += 1
            assignedBusy = label
            myBusyToken = browserBusyToken
        } else {
            assignedBusy = null
            myBusyToken = 0
        }
        val isRoot = folderId == null || folderId == Cloud189Constants.ROOT_FOLDER_ID
        val nonRootCrumbs = nextCrumbs.filter { it.id != null && it.id != Cloud189Constants.ROOT_FOLDER_ID }
        val resolvedName = if (isRoot) {
            Cloud189Constants.ROOT_FOLDER_NAME
        } else {
            nonRootCrumbs.lastOrNull()?.name ?: nextCrumbs.lastOrNull()?.name
        }
        val resolvedPath = if (isRoot) {
            Cloud189Constants.ROOT_FOLDER_NAME
        } else {
            nonRootCrumbs.map { it.name }.filter { it.isNotEmpty() }.joinToString("/").takeIf { it.isNotEmpty() }
        }
        try {
            val listing = cloudClient.listRemoteFolder(
                folderId = folderId,
                folderName = resolvedName,
                folderPath = resolvedPath
            )
            if (gen != currentBrowserGeneration(scopeTarget) || !isAuthenticated || activeAccountKey != expectedAccount) {
                return
            }
            val nextPane = BrowserPaneState(breadcrumbs = nextCrumbs, payload = listing)
            when (scopeTarget) {
                BrowserScope.CLOUD -> {
                    cloudBrowser = nextPane
                    if (isRoot && videoBrowser.payload == null && videoBrowserGeneration == videoBrowserIdleGeneration) {
                        videoBrowser = nextPane
                    }
                }
                BrowserScope.VIDEO -> {
                    videoBrowser = nextPane
                    if (isRoot && cloudBrowser.payload == null && cloudBrowserGeneration == cloudBrowserIdleGeneration) {
                        cloudBrowser = nextPane
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (gen == currentBrowserGeneration(scopeTarget) && isAuthenticated && activeAccountKey == expectedAccount) {
                setStatus(e.message, StatusKind.ERROR)
            }
        } finally {
            if (assignedBusy != null && browserBusyToken == myBusyToken && busyLabel == assignedBusy) {
                busyLabel = null
            }
        }
    }

    fun setCurrentFolderAsMusicLibrary(pane: BrowserPaneState = cloudBrowser) {
        val b = pane.payload ?: return
        val crumb = pane.breadcrumbs.lastOrNull() ?: return
        val displayName = if (crumb.id == b.currentFolderId || (b.isRoot && crumb.id == null)) {
            crumb.name
        } else {
            b.currentFolderName
        }
        scope.launch {
            val ok = mutateAccountSettings(
                successMessage = "音乐目录已设置为 $displayName"
            ) { prev ->
                prev.copy(musicFolder = FolderSelection(b.currentFolderId, displayName))
            }
            if (ok) {
                scanMusicLibrary()
            }
        }
    }

    private fun libraryMutexFor(accountKey: String): Mutex =
        librarySaveMutexes.computeIfAbsent(accountKey) { Mutex() }

    fun scanMusicLibrary() {
        if (!isAuthenticated) {
            setStatus("请先在云盘目录中设为音乐库", StatusKind.INFO)
            return
        }
        val folder = committedSettings.musicFolder ?: run {
            setStatus("请先在云盘目录中设为音乐库", StatusKind.INFO)
            return
        }
        val acct = activeAccountKey ?: return
        val expectedEpoch: Int
        val myBusyToken: Int
        synchronized(bootstrapLock) {
            expectedEpoch = authEpoch
            operationBusyToken += 1
            myBusyToken = operationBusyToken
        }
        scope.launch {
            val assignedBusy = "扫描 ${folder.name} 中的音乐..."
            busyLabel = assignedBusy
            try {
                val scanned = cloudClient.scanMusicLibrary(folder.id, folder.name)
                if (!isAuthenticated || authEpoch != expectedEpoch || activeAccountKey != acct) return@launch
                val mergedTracks = TrackSummary.mergeCachedMetadata(scanned, tracks)
                tracks = mergedTracks
                libraryMutationSeq += 1L
                val mutationSeq = libraryMutationSeq
                if (shuffle) {
                    shuffleOrderIds = PlaybackQueueResolver.buildShuffleOrder(mergedTracks, currentTrackId)
                }
                syncQueueAvailabilityToBridge()
                val libMutex = libraryMutexFor(acct)
                val persistedOk = runCatching {
                    libMutex.withLock {
                        val snapshotToSave = if (libraryMutationSeq == mutationSeq) mergedTracks else tracks
                        withContext(ioDispatcher) {
                            if (isAuthenticated && authEpoch == expectedEpoch && activeAccountKey == acct) {
                                accountStore.saveLibrary(acct, snapshotToSave)
                            }
                        }
                    }
                }.isSuccess
                if (isAuthenticated && authEpoch == expectedEpoch && activeAccountKey == acct) {
                    if (persistedOk) {
                        setStatus("已载入 ${mergedTracks.size} 首音乐", StatusKind.INFO)
                    } else {
                        setStatus("已载入 ${mergedTracks.size} 首音乐（本地索引保存失败）", StatusKind.ERROR)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (isAuthenticated && authEpoch == expectedEpoch && activeAccountKey == acct) {
                    setStatus(e.message, StatusKind.ERROR)
                }
            } finally {
                if (operationBusyToken == myBusyToken && busyLabel == assignedBusy) {
                    busyLabel = null
                }
            }
        }
    }

    fun playNext(track: TrackSummary) {
        upNextQueue = PlaybackQueueResolver.insertPlayNext(upNextQueue, track)
        activePrefetchJob?.cancel()
        activePrefetchJob = null
        prefetchingTrackId = null
        prefetchedTrackId = null
        syncQueueAvailabilityToBridge()
        setStatus("已设为下一首播放：《${track.name}》", StatusKind.INFO)
        scheduleUpcomingPrefetch()
    }

    fun appendToQueue(track: TrackSummary) {
        upNextQueue = PlaybackQueueResolver.appendToQueue(upNextQueue, track)
        syncQueueAvailabilityToBridge()
        setStatus("已加入待播队列：《${track.name}》", StatusKind.INFO)
    }

    fun appendAllToQueue(items: List<TrackSummary>) {
        val before = upNextQueue.size
        upNextQueue = items.fold(upNextQueue) { queue, track -> PlaybackQueueResolver.appendToQueue(queue, track) }
        syncQueueAvailabilityToBridge()
        setStatus("已加入 ${upNextQueue.size - before} 首到待播队列", StatusKind.INFO)
    }

    /** Row tap: the active track toggles, any other track starts through [play]. */
    fun playOrToggle(track: TrackSummary, play: (TrackSummary) -> Unit = { playTrack(it) }) {
        if (track.id == currentTrackId) togglePlayback() else play(track)
    }

    fun removeFromQueue(trackId: String) {
        upNextQueue = PlaybackQueueResolver.removeFromQueue(upNextQueue, trackId)
        syncQueueAvailabilityToBridge()
    }

    fun clearUpNextQueue() {
        upNextQueue = emptyList()
        syncQueueAvailabilityToBridge()
    }

    fun playFromUpcomingQueue(track: TrackSummary) {
        if (upNextQueue.any { it.id == track.id }) {
            upNextQueue = PlaybackQueueResolver.removeFromQueue(upNextQueue, track.id)
            prefetchedTrackId = null
            syncQueueAvailabilityToBridge()
        }
        playTrack(track)
    }

    fun toggleShuffle() {
        shuffle = !shuffle
        if (shuffle) {
            shuffleOrderIds = PlaybackQueueResolver.buildShuffleOrder(tracks, currentTrackId)
        }
        activePrefetchJob?.cancel()
        activePrefetchJob = null
        prefetchingTrackId = null
        prefetchedTrackId = null
        syncQueueAvailabilityToBridge()
        scheduleUpcomingPrefetch()
    }

    fun cycleLoopMode() {
        loopMode = when (loopMode) {
            LoopMode.OFF -> LoopMode.ALL
            LoopMode.ALL -> LoopMode.ONE
            LoopMode.ONE -> LoopMode.OFF
        }
        if (loopMode == LoopMode.ONE) {
            activePrefetchJob?.cancel()
            activePrefetchJob = null
            prefetchingTrackId = null
        }
        syncQueueAvailabilityToBridge()
        scheduleUpcomingPrefetch()
    }

    fun playAlbum(album: AlbumGroup) {
        val first = album.tracks.firstOrNull() ?: return
        upNextQueue = album.tracks.drop(1).filter { it.id != first.id }
        prefetchedTrackId = null
        syncQueueAvailabilityToBridge()
        playTrack(first)
    }

    fun playTrackFromCloudFolder(track: TrackSummary, folderAudioFiles: List<TrackSummary>) {
        val idx = folderAudioFiles.indexOfFirst { it.id == track.id }
        val trailing = if (idx >= 0 && idx + 1 < folderAudioFiles.size) {
            folderAudioFiles.subList(idx + 1, folderAudioFiles.size).filter { it.id != track.id }
        } else {
            emptyList()
        }
        upNextQueue = trailing
        prefetchedTrackId = null
        syncQueueAvailabilityToBridge()
        playTrack(track)
    }

    fun playTrack(
        track: TrackSummary,
        modeOverride: PlaybackMode? = null,
        forceStreamProxy: Boolean = false,
        isRecoveryRetry: Boolean = false,
        resumePositionMs: Long = 0L
    ) {
        playTrackInternal(
            track = track,
            modeOverride = modeOverride,
            forceStreamProxy = forceStreamProxy,
            isRecoveryRetry = isRecoveryRetry,
            resumePositionMs = resumePositionMs,
            inheritedSharedSession = null
        )
    }

    private fun playTrackInternal(
        track: TrackSummary,
        modeOverride: PlaybackMode? = null,
        forceStreamProxy: Boolean = false,
        isRecoveryRetry: Boolean = false,
        resumePositionMs: Long = 0L,
        inheritedSharedSession: MediaCacheSession? = null
    ) {
        val acctKey = activeAccountKey ?: return
        val cm = cacheManager ?: return
        val priorPlaybackJob = activePlaybackJob
        activePlaybackJob = null
        priorPlaybackJob?.cancel()
        val priorRetryJob = retryRecoveryJob
        retryRecoveryJob = null
        priorRetryJob?.cancel()
        val priorInAppVideoJob = activeInAppVideoJob
        activeInAppVideoJob = null
        priorInAppVideoJob?.cancel()
        sidecarJob?.cancel()
        sidecarJob = null
        scheduledPrefetchJob?.cancel()
        scheduledPrefetchJob = null
        stablePlaybackConfirmJob?.cancel()
        stablePlaybackConfirmJob = null
        playbackStartedGen = -1
        playbackStartedPosMs = -1L
        hasConfirmedStablePlaybackInGen = false
        playbackGeneration += 1
        val gen = playbackGeneration
        userPausedOrInterrupted = false
        pendingPlaybackTrackId = track.id
        activeTrack = track
        currentTrackId = track.id
        prefetchedTrackId = null
        clearPendingMediaItem(revokePendingToken = true)
        closeVideoPlayer()
        // Dual-state handoff: do NOT revoke old activeAudioSourceToken or call mc.stop()/clearMediaItems()
        // before the new track is resolved & ready — prevents PlaybackService foreground drop & premature lease revocation!
        val matchingControllerPosMs = mediaController
            ?.takeIf { mc ->
                runCatching {
                    mc.mediaItemCount > 0 && mc.currentMediaItem?.mediaId == track.id
                }.getOrDefault(false)
            }
            ?.let { runCatching { it.currentPosition.coerceAtLeast(0L) }.getOrNull() }
            ?: 0L
        val effectiveResumeMs = if (resumePositionMs > 0L) {
            resumePositionMs
        } else if (isRecoveryRetry) {
            maxOf((currentTime * 1000.0).toLong(), matchingControllerPosMs)
        } else {
            0L
        }
        val fallbackAlbum = track.album?.takeIf { it.isNotBlank() }
            ?: track.folderPath.ifBlank { committedSettings.musicFolder?.name ?: "CloudTune" }
        if (!isRecoveryRetry) {
            userPlaySessionId += 1L
            epochRecoveryResetsForSession = 0
            recoveryAttempts = 0
            recoveryState = PlaybackRecoveryState.IDLE
            hasSidecarLyricsForCurrentTrack = false
            hasEmbeddedArtworkForCurrentTrack = false
            nowPlayingTitle = track.title?.takeIf { it.isNotBlank() } ?: track.name
            nowPlayingArtist = track.displayArtist
            nowPlayingAlbum = fallbackAlbum
            nowPlayingArtwork = null
            artworkPalette = ArtworkPalette.emeraldStudioDefault
            nowPlayingQualityBadge = track.qualityBadge
            lyricsDocument = LyricsDocument.empty
            isLoadingLyrics = track.lyricsFileId != null
            duration = track.durationSeconds?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            updateCurrentTimeAndSyncThreshold(effectiveResumeMs / 1000.0)
        } else {
            recoveryState = PlaybackRecoveryState.RECOVERING_POSITION
            if (!hasSidecarLyricsForCurrentTrack && track.lyricsFileId != null) {
                isLoadingLyrics = true
            }
        }
        updateUiProgressClock()
        val candidateCacheDest = cm.cacheFile(track.id, track.name)
        val expectedTrackSize = track.sizeBytes.takeIf { it > 0L }
        val effectiveMode = modeOverride ?: committedSettings.playbackMode
        val hasTransferEnginePrefetch = !forceStreamProxy &&
            effectiveMode == PlaybackMode.DOWNLOAD_FIRST &&
            transferEngine.hasInFlightCacheDownload(candidateCacheDest, expectedSizeBytes = expectedTrackSize)
        if (!hasTransferEnginePrefetch) {
            activePrefetchJob?.cancel()
            activePrefetchJob = null
            prefetchingTrackId = null
        }
        if (shuffle && track.id !in shuffleOrderIds && tracksById.containsKey(track.id)) {
            shuffleOrderIds = PlaybackQueueResolver.buildShuffleOrder(tracks, track.id)
        }
        syncQueueAvailabilityToBridge()
        val accountHash = Cloud189Protocol.accountBucketHash(acctKey)
        sidecarJob = launchSidecarFetchIfNeeded(track = track, expectedAccount = acctKey, cm = cm, expectedGen = gen)

        loadingTrackId = track.id
        var selfPlaybackJob: Job? = null
        val didRegisterProxySource = AtomicBoolean(false)
        val keepSharedForStreamFallback = AtomicBoolean(false)
        val launchedJob = scope.launch {
            var acquiredSharedSession: Pair<LocalStreamServer, com.gosu.cloudtune.core.MediaCacheSession>? = null
            val prepStartNs = System.nanoTime()
            var prepOp = "cache_lookup"
            var prepMode = when {
                forceStreamProxy -> "stream_fallback"
                effectiveMode == PlaybackMode.DOWNLOAD_FIRST -> if (isRecoveryRetry && modeOverride == PlaybackMode.DOWNLOAD_FIRST) "download_fallback" else "download_first"
                else -> "stream"
            }
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.INFO,
                stage = "prep",
                op = "prep_start",
                mode = prepMode,
                gen = gen,
                attempt = recoveryAttempts + 1,
                networkEpoch = networkMonitor.networkEpoch,
                transport = networkMonitor.snapshot.transportKey,
                fileExt = CloudTuneDiagLog.safeFileExt(track.name)
            )
            try {
                val protectedIds = buildSet {
                    add(track.id)
                    track.lyricsFileId?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        add("lrc-${Cloud189Protocol.sanitizeFileName(it)}")
                    }
                    track.coverFileId?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        add("cov-${Cloud189Protocol.sanitizeFileName(it)}")
                    }
                }
                val (cached, inFlightNow) = withContext(ioDispatcher) {
                    cm.setProtectedTrackIds(protectedIds)
                    val existing = cm.existingCachedFile(
                        track.id,
                        expectedSizeBytes = expectedTrackSize
                    )
                    val destFile = cm.cacheFile(track.id, track.name)
                    val inFlight = if (existing == null && !forceStreamProxy && effectiveMode == PlaybackMode.DOWNLOAD_FIRST) {
                        transferEngine.hasInFlightCacheDownload(destFile, expectedSizeBytes = expectedTrackSize)
                    } else {
                        false
                    }
                    if (inFlight) {
                        transferEngine.promoteInFlightCacheDownload(destFile)
                    }
                    existing to inFlight
                }
                if (cached != null) {
                    prepMode = "cached"
                    prepOp = "metadata_extract"
                    val prepared = withContext(ioDispatcher) {
                        val u = cm.usageBytes()
                        val m = AudioMetadataHelper.extract(
                            localFile = cached,
                            fallbackTitle = track.name,
                            fallbackArtist = null,
                            fallbackAlbum = fallbackAlbum
                        )
                        val bmp = decodeUiArtworkBitmap(m.hiResArtworkBytes ?: m.artworkBytes)
                        val pal = bmp?.let { ArtworkPaletteExtractor.extractFromBitmap(it) }
                        val lrc = m.embeddedLyrics?.takeIf { it.isNotBlank() }?.let { LyricsParser.parse(it) }
                        PreparedPlaybackAssets(u, m, bmp, pal, lrc)
                    }
                    if (!isActive || gen != playbackGeneration || !isAuthenticated || activeAccountKey != acctKey || cacheManager !== cm) return@launch
                    cacheUsageBytes = prepared.usageBytes
                    val fileUri = Uri.fromFile(cached)?.toString() ?: cached.toURI().toString()
                    if (selfPlaybackJob != null && activePlaybackJob === selfPlaybackJob) activePlaybackJob = null
                    loadingTrackId = null
                    pendingPlaybackTrackId = null
                    prepOp = "controller_start"
                    startControllerPlayback(
                        track = track,
                        uriString = fileUri,
                        isLoopback = false,
                        metadata = prepared.metadata,
                        generation = gen,
                        resumePositionMs = effectiveResumeMs,
                        precomputedArtwork = prepared.artworkBitmap,
                        precomputedPalette = prepared.palette,
                        precomputedEmbeddedLyrics = prepared.embeddedLyrics,
                        prepStartNs = prepStartNs,
                        prepMode = prepMode
                    )
                    return@launch
                }
                val downloadFirst = (!forceStreamProxy && inFlightNow) ||
                    PlaybackDecisionPolicy.shouldDownloadBeforePlayback(
                        mode = effectiveMode,
                        sizeBytes = track.sizeBytes,
                        forceStreamProxy = forceStreamProxy
                    )
                if (downloadFirst) {
                    prepMode = if (isRecoveryRetry && modeOverride == PlaybackMode.DOWNLOAD_FIRST) "download_fallback" else "download_first"
                    val server = streamServer
                    val file: File = if (server != null && !inFlightNow) {
                        // Share MediaCacheSession between DOWNLOAD_FIRST and STREAM_CACHE so partial progress
                        // survives restarts and hot-fallback to streaming reuses 100% of downloaded bytes!
                        prepOp = if (isRecoveryRetry) "url_refresh" else "url_resolve"
                        val remoteUrl = if (isRecoveryRetry) {
                            val failedUrl = server.lastFailedUpstreamUrlForTrack(accountHash, track.id)
                            cloudClient.refreshDownloadUrl(track.id, failedUrl = failedUrl)
                        } else {
                            cloudClient.resolveDownloadUrl(track.id)
                        }
                        if (!isActive || gen != playbackGeneration || !isAuthenticated || activeAccountKey != acctKey || cacheManager !== cm) return@launch
                        val dest = withContext(ioDispatcher) { cm.cacheFile(track.id, track.name) }
                        val reg = StreamSourceRegistration(
                            accountHash = accountHash,
                            trackId = track.id,
                            remoteUrl = remoteUrl,
                            cacheDestination = dest,
                            expectedSize = track.sizeBytes,
                            fileName = track.name,
                            cacheLimitBytes = committedSettings.cacheLimitBytes,
                            cacheThreads = committedSettings.downloadThreads
                        )
                        prepOp = "session_acquire"
                        val sharedSession = withContext(ioDispatcher) { server.obtainOrCreateSession(reg, cm) }
                        acquiredSharedSession = server to sharedSession
                        prepOp = "cache_download"
                        val promoted = withContext(ioDispatcher) {
                            sharedSession.ensureFullyCached(
                                priority = TransferPriority.ACTIVE_STREAM_WINDOW,
                                parallelThreads = committedSettings.downloadThreads
                            )
                        }
                        server.releaseSharedSessionIfUnreferenced(accountHash, track.id, sharedSession)
                        acquiredSharedSession = null
                        promoted
                    } else {
                        prepOp = "cache_download"
                        transferEngine.downloadTrackToCache(
                            track = track,
                            cacheManager = cm,
                            parallelThreads = committedSettings.downloadThreads,
                            cacheLimitBytes = committedSettings.cacheLimitBytes,
                            kind = "playback",
                            accountHash = accountHash
                        )
                    }
                    if (!isActive || gen != playbackGeneration || !isAuthenticated || activeAccountKey != acctKey || cacheManager !== cm) return@launch
                    prepOp = "metadata_extract"
                    val prepared = withContext(ioDispatcher) {
                        val u = cm.usageBytes()
                        val m = AudioMetadataHelper.extract(
                            localFile = file,
                            fallbackTitle = track.name,
                            fallbackArtist = null,
                            fallbackAlbum = fallbackAlbum
                        )
                        val bmp = decodeUiArtworkBitmap(m.hiResArtworkBytes ?: m.artworkBytes)
                        val pal = bmp?.let { ArtworkPaletteExtractor.extractFromBitmap(it) }
                        val lrc = m.embeddedLyrics?.takeIf { it.isNotBlank() }?.let { LyricsParser.parse(it) }
                        PreparedPlaybackAssets(u, m, bmp, pal, lrc)
                    }
                    if (!isActive || gen != playbackGeneration || !isAuthenticated || activeAccountKey != acctKey || cacheManager !== cm) return@launch
                    cacheUsageBytes = prepared.usageBytes
                    invalidateCachedArtworkMiss(track.id)
                    val fileUri = Uri.fromFile(file)?.toString() ?: file.toURI().toString()
                    if (selfPlaybackJob != null && activePlaybackJob === selfPlaybackJob) activePlaybackJob = null
                    loadingTrackId = null
                    pendingPlaybackTrackId = null
                    prepOp = "controller_start"
                    startControllerPlayback(
                        track = track,
                        uriString = fileUri,
                        isLoopback = false,
                        metadata = prepared.metadata,
                        generation = gen,
                        resumePositionMs = effectiveResumeMs,
                        precomputedArtwork = prepared.artworkBitmap,
                        precomputedPalette = prepared.palette,
                        precomputedEmbeddedLyrics = prepared.embeddedLyrics,
                        prepStartNs = prepStartNs,
                        prepMode = prepMode
                    )
                } else {
                    prepMode = if (forceStreamProxy) "stream_fallback" else "stream"
                    streamServer?.promoteSessionIfPresent(accountHash, track.id)
                    prepOp = if (isRecoveryRetry) "url_refresh" else "url_resolve"
                    val remoteUrl = if (isRecoveryRetry) {
                        val failedUrl = streamServer?.lastFailedUpstreamUrlForTrack(accountHash, track.id)
                        cloudClient.refreshDownloadUrl(track.id, failedUrl = failedUrl)
                    } else {
                        cloudClient.resolveDownloadUrl(track.id)
                    }
                    if (!isActive || gen != playbackGeneration || !isAuthenticated || activeAccountKey != acctKey || cacheManager !== cm) return@launch
                    val dest = withContext(ioDispatcher) { cm.cacheFile(track.id, track.name) }
                    if (!isActive || gen != playbackGeneration || !isAuthenticated || activeAccountKey != acctKey || cacheManager !== cm) return@launch
                    val server = streamServer
                    val reg = StreamSourceRegistration(
                        accountHash = accountHash,
                        trackId = track.id,
                        remoteUrl = remoteUrl,
                        cacheDestination = dest,
                        expectedSize = track.sizeBytes,
                        fileName = track.name,
                        cacheLimitBytes = committedSettings.cacheLimitBytes,
                        cacheThreads = committedSettings.cacheThreads
                    )
                    prepOp = "proxy_register"
                    val playUrl = server?.registerInProcessSource(reg, cacheManager = cm) ?: remoteUrl
                    val registeredToken = if (server != null) reg.token else null
                    if (!isActive || gen != playbackGeneration || !isAuthenticated || activeAccountKey != acctKey || cacheManager !== cm) {
                        registeredToken?.let { server?.revokeSource(it) }
                        return@launch
                    }
                    if (registeredToken != null) {
                        didRegisterProxySource.set(true)
                    }
                    if (selfPlaybackJob != null && activePlaybackJob === selfPlaybackJob) activePlaybackJob = null
                    loadingTrackId = null
                    pendingPlaybackTrackId = null
                    prepOp = "controller_start"
                    startControllerPlayback(
                        track = track,
                        uriString = playUrl,
                        isLoopback = true,
                        metadata = null,
                        sourceToken = registeredToken,
                        generation = gen,
                        resumePositionMs = effectiveResumeMs,
                        prepStartNs = prepStartNs,
                        prepMode = prepMode
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (selfPlaybackJob != null && activePlaybackJob === selfPlaybackJob) {
                    activePlaybackJob = null
                }
                if (gen == playbackGeneration) {
                    loadingTrackId = null
                    pendingPlaybackTrackId = null
                }
                val prepDurMs = ((System.nanoTime() - prepStartNs) / 1_000_000L).coerceAtLeast(0L)
                val prepHttpStatus = CloudTuneDiagLog.extractHttpStatus(e)
                val prepReason = CloudTuneDiagLog.classifyThrowableReason(e)
                val prepExc = CloudTuneDiagLog.describeExceptionChain(e)
                val prepAuthErr = CloudTuneDiagLog.isAuthExpiredCause(e)
                val prepPermanentIo = isPermanentThrowableCause(e, prepHttpStatus)
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.ERROR,
                    stage = "prep",
                    op = prepOp,
                    mode = prepMode,
                    gen = gen,
                    httpStatus = prepHttpStatus,
                    reasonCode = prepReason,
                    exc = prepExc,
                    durMs = prepDurMs,
                    attempt = recoveryAttempts + 1,
                    networkEpoch = networkMonitor.networkEpoch,
                    transport = networkMonitor.snapshot.transportKey,
                    fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                )
                if (gen == playbackGeneration && isAuthenticated) {
                    val action = handlePlaybackErrorWithAction(
                        track = track,
                        message = e.message.orEmpty(),
                        wasLoopback = effectiveMode != PlaybackMode.DOWNLOAD_FIRST || forceStreamProxy,
                        explicitIsDecode = false,
                        diagnosticDetail = prepHttpStatus?.let { "HTTP $it" } ?: prepReason,
                        isAuthError = prepAuthErr,
                        httpStatusCode = prepHttpStatus,
                        isPermanentIoError = prepPermanentIo,
                        reasonCode = prepReason,
                        resumePositionMs = effectiveResumeMs,
                        inheritedSharedSession = acquiredSharedSession?.second
                    )
                    keepSharedForStreamFallback.set(action == PlaybackFailureAction.FallbackToStreamProxyOnce)
                }
            } finally {
                val acquired = acquiredSharedSession
                if (acquired != null && !keepSharedForStreamFallback.get()) {
                    acquired.first.releaseSharedSessionIfUnreferenced(accountHash, track.id, acquired.second)
                    acquiredSharedSession = null
                } else if (forceStreamProxy && !didRegisterProxySource.get() && !keepSharedForStreamFallback.get()) {
                    streamServer?.releaseSharedSessionIfUnreferenced(accountHash, track.id, inheritedSharedSession)
                }
                if (selfPlaybackJob != null && activePlaybackJob === selfPlaybackJob) {
                    activePlaybackJob = null
                }
                if (gen == playbackGeneration) {
                    loadingTrackId = null
                    pendingPlaybackTrackId = null
                }
            }
        }
        if (forceStreamProxy) {
            // Runs even if launchedJob is cancelled before entering its try/finally block (CoroutineStart.DEFAULT),
            // closing any shared MediaCacheSession preserved by DOWNLOAD_FIRST -> FallbackToStreamProxyOnce.
            launchedJob.invokeOnCompletion {
                if (!didRegisterProxySource.get() && !keepSharedForStreamFallback.get()) {
                    streamServer?.releaseSharedSessionIfUnreferenced(accountHash, track.id, inheritedSharedSession)
                }
            }
        }
        if (gen == playbackGeneration) {
            lastPlaybackJob = launchedJob
        }
        if (!launchedJob.isCompleted) {
            selfPlaybackJob = launchedJob
            activePlaybackJob = launchedJob
        }
    }

    private fun decodeUiArtworkBitmap(bytes: ByteArray?): Bitmap? =
        AudioMetadataHelper.decodeSampledBitmap(bytes, maxDimensionPx = MAX_UI_ARTWORK_DIMENSION_PX)

    private fun isCurrentPlaybackMediaItem(
        item: MediaItem?,
        expectedGen: Int = playbackGeneration,
        expectedTrackId: String? = currentTrackId
    ): Boolean {
        if (item == null || expectedTrackId == null) return false
        if (expectedGen == failedControllerDispatchGeneration) return false
        if (item.mediaId != expectedTrackId) return false
        val itemGen = item.mediaMetadata.extras?.getInt(EXTRA_PLAYBACK_GENERATION, -1) ?: -1
        return itemGen == expectedGen
    }

    private fun buildMediaMetadata(
        track: TrackSummary,
        title: String,
        artist: String?,
        album: String,
        artworkBytes: ByteArray?,
        generation: Int = playbackGeneration
    ): MediaMetadata {
        val extras = Bundle().apply {
            putInt(EXTRA_PLAYBACK_GENERATION, generation)
        }
        val builder = MediaMetadata.Builder()
            .setTitle(title)
            .setAlbumTitle(album.ifBlank { track.folderPath })
            .setExtras(extras)
        if (!artist.isNullOrBlank()) {
            builder.setArtist(artist)
        }
        if (artworkBytes != null && artworkBytes.isNotEmpty()) {
            // Avoid large 131-262 KiB Binder IPC artwork transactions: prefer FileProvider URI or bounded <= 48 KiB inline bytes.
            val artUri = writeNotificationArtworkUri(artworkBytes, track.id, generation)
            if (artUri != null) {
                builder.setArtworkUri(artUri)
            } else if (artworkBytes.size <= MAX_BINDER_INLINE_ARTWORK_BYTES) {
                builder.setArtworkData(artworkBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            }
        }
        return builder.build()
    }

    private fun writeNotificationArtworkUri(artworkBytes: ByteArray, trackId: String, generation: Int): Uri? {
        val ctx = appCtx ?: return null
        return runCatching {
            val dir = File(ctx.cacheDir, "media_art").apply { mkdirs() }
            val safeId = Cloud189Protocol.sanitizeFileName("${trackId}_$generation")
            val target = File(dir, "$safeId.jpg")
            dir.listFiles()?.forEach { f ->
                if (f.name != target.name) runCatching { f.delete() }
            }
            AtomicFileIO.writeBytes(target, artworkBytes, syncToDisk = false)
            FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", target)
        }.getOrNull()
    }

    internal fun updateCurrentMediaItemMetadataSafely(
        expectedGen: Int,
        expectedTrackId: String,
        mutateMetadata: (MediaMetadata.Builder) -> Unit
    ) {
        val targetRawPlayer = boundRawServicePlayer
        if (targetRawPlayer != null) {
            val applyOnRawPlayer = Runnable {
                if (boundRawServicePlayer !== targetRawPlayer) return@Runnable
                if (playbackGeneration != expectedGen || currentTrackId != expectedTrackId) return@Runnable
                val curItem = runCatching { targetRawPlayer.currentMediaItem }.getOrNull() ?: return@Runnable
                if (!isCurrentPlaybackMediaItem(curItem, expectedGen = expectedGen, expectedTrackId = expectedTrackId)) {
                    return@Runnable
                }
                if (curItem.localConfiguration == null) return@Runnable
                val idx = runCatching { targetRawPlayer.currentMediaItemIndex }.getOrDefault(-1)
                val count = runCatching { targetRawPlayer.mediaItemCount }.getOrDefault(0)
                if (idx < 0 || idx >= count) return@Runnable
                val metaBuilder = curItem.mediaMetadata.buildUpon()
                mutateMetadata(metaBuilder)
                val updatedItem = curItem.buildUpon()
                    .setMediaMetadata(metaBuilder.build())
                    .build()
                runCatching { targetRawPlayer.replaceMediaItem(idx, updatedItem) }
            }
            val looper = runCatching { targetRawPlayer.applicationLooper }.getOrNull()
            if (looper == null || Looper.myLooper() === looper) {
                applyOnRawPlayer.run()
            } else {
                Handler(looper).post(applyOnRawPlayer)
            }
            return
        }
        val mc = mediaController ?: return
        val curItem = runCatching { mc.currentMediaItem }.getOrNull() ?: return
        if (curItem.localConfiguration == null) return
        if (!isCurrentPlaybackMediaItem(curItem, expectedGen = expectedGen, expectedTrackId = expectedTrackId)) {
            return
        }
        val idx = runCatching { mc.currentMediaItemIndex }.getOrDefault(-1)
        val count = runCatching { mc.mediaItemCount }.getOrDefault(0)
        if (idx < 0 || idx >= count) return
        val metaBuilder = curItem.mediaMetadata.buildUpon()
        mutateMetadata(metaBuilder)
        val updatedItem = curItem.buildUpon()
            .setMediaMetadata(metaBuilder.build())
            .build()
        runCatching { mc.replaceMediaItem(idx, updatedItem) }
    }

    private data class PreparedPlaybackAssets(
        val usageBytes: Long,
        val metadata: ExtractedAudioMetadata,
        val artworkBitmap: Bitmap?,
        val palette: ArtworkPalette?,
        val embeddedLyrics: LyricsDocument?
    )

    private fun dispatchControllerMediaItem(
        controller: Player,
        item: MediaItem,
        resumePositionMs: Long,
        shouldPlay: Boolean,
        expectedGeneration: Int = playbackGeneration
    ): Boolean {
        if (expectedGeneration != playbackGeneration || mediaController !== controller) {
            return false
        }
        val clampedResumeMs = resumePositionMs.coerceAtLeast(0L)
        if (clampedResumeMs > 0L) {
            controller.setMediaItem(item, clampedResumeMs)
        } else {
            controller.setMediaItem(item)
        }
        controller.prepare()
        if (shouldPlay && !userPausedOrInterrupted) {
            controller.play()
        }
        return true
    }

    private fun clearPendingMediaItem(revokePendingToken: Boolean = true, preserveToken: String? = null) {
        pendingMediaItem = null
        pendingMediaItemPositionMs = 0L
        pendingMediaItemPlayWhenReady = false
        pendingMediaItemMode = null
        val stalePendingToken = pendingAudioSourceToken
        pendingAudioSourceToken = null
        if (
            revokePendingToken &&
            stalePendingToken != null &&
            stalePendingToken != activeAudioSourceToken &&
            stalePendingToken != preserveToken
        ) {
            streamServer?.revokeSource(stalePendingToken)
        }
    }

    private fun startControllerPlayback(
        track: TrackSummary,
        uriString: String,
        isLoopback: Boolean,
        metadata: ExtractedAudioMetadata?,
        sourceToken: String? = null,
        generation: Int = playbackGeneration,
        resumePositionMs: Long = 0L,
        precomputedArtwork: Bitmap? = null,
        precomputedPalette: ArtworkPalette? = null,
        precomputedEmbeddedLyrics: LyricsDocument? = null,
        prepStartNs: Long? = null,
        prepMode: String? = null
    ) {
        val priorAudioToken = activeAudioSourceToken
        currentPlaybackIsLoopback = isLoopback
        activeTrack = track
        currentTrackId = track.id
        lastPreparedPlaybackUrl = uriString
        val resolvedTitle = metadata?.title ?: track.title?.takeIf { it.isNotBlank() } ?: track.name
        val resolvedArtist = metadata?.artist ?: track.displayArtist
        val resolvedAlbum = metadata?.album
            ?: track.album?.takeIf { it.isNotBlank() }
            ?: track.folderPath.ifBlank { committedSettings.musicFolder?.name ?: "CloudTune" }
        nowPlayingTitle = resolvedTitle
        nowPlayingArtist = resolvedArtist
        nowPlayingAlbum = resolvedAlbum
        nowPlayingQualityBadge = metadata?.qualityBadge ?: track.qualityBadge
        val decodedBmp = precomputedArtwork ?: if (metadata != null && precomputedPalette == null) {
            decodeUiArtworkBitmap(metadata.hiResArtworkBytes ?: metadata.artworkBytes)
        } else null
        if (decodedBmp != null) {
            hasEmbeddedArtworkForCurrentTrack = true
            nowPlayingArtwork = decodedBmp
            artworkPalette = precomputedPalette ?: ArtworkPaletteExtractor.extractFromBitmap(decodedBmp)
        } else if (nowPlayingArtwork == null) {
            artworkPalette = ArtworkPalette.emeraldStudioDefault
        }
        if (metadata?.durationSeconds != null && metadata.durationSeconds > 0.0) {
            duration = metadata.durationSeconds
        }
        if (!hasSidecarLyricsForCurrentTrack) {
            val parsedLyrics = precomputedEmbeddedLyrics
                ?: metadata?.embeddedLyrics?.takeIf { it.isNotBlank() }?.let { LyricsParser.parse(it) }
            if (parsedLyrics != null && parsedLyrics.lines.isNotEmpty()) {
                lyricsDocument = parsedLyrics
            }
        }
        if (metadata != null) {
            activeAccountKey?.let { acct ->
                applyExtractedMetadataToTrackCache(acct, track.id, metadata)
            }
        }
        val clampedResumeMs = resumePositionMs.coerceAtLeast(0L)
        updateCurrentTimeAndSyncThreshold(clampedResumeMs / 1000.0)

        val controller = mediaController
        val durMs = prepStartNs?.let { ((System.nanoTime() - it) / 1_000_000L).coerceAtLeast(0L) }
        if (controller != null || hasAndroidContext) {
            try {
                val mediaMeta = buildMediaMetadata(
                    track = track,
                    title = resolvedTitle,
                    artist = resolvedArtist,
                    album = resolvedAlbum,
                    artworkBytes = metadata?.artworkBytes,
                    generation = generation
                )
                val item = MediaItem.Builder()
                    .setMediaId(track.id)
                    .setUri(uriString)
                    .setMediaMetadata(mediaMeta)
                    .build()
                if (controller != null) {
                    clearPendingMediaItem(revokePendingToken = true, preserveToken = sourceToken)
                    val dispatched = dispatchControllerMediaItem(
                        controller = controller,
                        item = item,
                        resumePositionMs = clampedResumeMs,
                        shouldPlay = true,
                        expectedGeneration = generation
                    )
                    val stillCurrent = dispatched &&
                        generation == playbackGeneration &&
                        mediaController === controller &&
                        isAuthenticated
                    if (!stillCurrent) {
                        if (
                            sourceToken != null &&
                            sourceToken != activeAudioSourceToken &&
                            sourceToken != pendingAudioSourceToken
                        ) {
                            streamServer?.revokeSource(sourceToken)
                        }
                        return
                    }
                    if (failedControllerDispatchGeneration == generation) {
                        failedControllerDispatchGeneration = -1
                    }
                    // Commit token & revoke old audio source ONLY AFTER controller transition succeeded
                    val currentActiveBeforeCommit = activeAudioSourceToken
                    activeAudioSourceToken = sourceToken
                    if (
                        currentActiveBeforeCommit != null &&
                        currentActiveBeforeCommit != sourceToken &&
                        currentActiveBeforeCommit != pendingAudioSourceToken
                    ) {
                        streamServer?.revokeSource(currentActiveBeforeCommit)
                    }
                    val actuallyPlaying = runCatching { controller.isPlaying }.getOrDefault(false)
                    isPlaying = actuallyPlaying
                    isBuffering = !actuallyPlaying && !userPausedOrInterrupted
                    recoveryState = when {
                        actuallyPlaying -> PlaybackRecoveryState.PLAYING
                        userPausedOrInterrupted -> PlaybackRecoveryState.IDLE
                        else -> PlaybackRecoveryState.RECOVERING_POSITION
                    }
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.INFO,
                        stage = "prep",
                        op = "prep_handoff",
                        mode = prepMode,
                        gen = generation,
                        durMs = durMs,
                        networkEpoch = networkMonitor.networkEpoch,
                        transport = networkMonitor.snapshot.transportKey,
                        fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                    )
                } else {
                    val priorPendingToken = pendingAudioSourceToken
                    pendingMediaItem = item
                    pendingMediaItemPositionMs = clampedResumeMs
                    pendingMediaItemPlayWhenReady = true
                    pendingMediaItemMode = prepMode
                    pendingAudioSourceToken = sourceToken
                    if (
                        priorPendingToken != null &&
                        priorPendingToken != sourceToken &&
                        priorPendingToken != activeAudioSourceToken
                    ) {
                        streamServer?.revokeSource(priorPendingToken)
                    }
                    isPlaying = false
                    isBuffering = true
                    recoveryState = PlaybackRecoveryState.RECOVERING_POSITION
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.INFO,
                        stage = "prep",
                        op = "prep_queued",
                        mode = prepMode,
                        gen = generation,
                        durMs = durMs,
                        networkEpoch = networkMonitor.networkEpoch,
                        transport = networkMonitor.snapshot.transportKey,
                        fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                    )
                }
            } catch (e: Exception) {
                if (generation == playbackGeneration) {
                    if (controller != null) {
                        failedControllerDispatchGeneration = generation
                    }
                    activeAudioSourceToken = priorAudioToken
                }
                if (
                    sourceToken != null &&
                    sourceToken != activeAudioSourceToken &&
                    sourceToken != pendingAudioSourceToken
                ) {
                    streamServer?.revokeSource(sourceToken)
                }
                throw e
            }
        } else {
            // Preserve headless test behavior when no Android context or MediaController is attached.
            clearPendingMediaItem(revokePendingToken = true, preserveToken = sourceToken)
            activeAudioSourceToken = sourceToken
            if (priorAudioToken != null && priorAudioToken != sourceToken) {
                streamServer?.revokeSource(priorAudioToken)
            }
            isPlaying = true
            isBuffering = false
            recoveryState = PlaybackRecoveryState.PLAYING
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.INFO,
                stage = "prep",
                op = "prep_handoff",
                mode = prepMode,
                gen = generation,
                durMs = durMs,
                networkEpoch = networkMonitor.networkEpoch,
                transport = networkMonitor.snapshot.transportKey,
                fileExt = CloudTuneDiagLog.safeFileExt(track.name)
            )
        }

        fun runPostStartBookkeeping(step: () -> Unit) {
            try {
                step()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.WARN,
                    stage = "prep",
                    op = "post_start",
                    mode = prepMode,
                    gen = generation,
                    reasonCode = CloudTuneDiagLog.classifyThrowableReason(t),
                    exc = CloudTuneDiagLog.describeExceptionChain(t),
                    fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                )
            }
        }

        runPostStartBookkeeping { persistResumptionPoint(track, clampedResumeMs, force = true) }
        runPostStartBookkeeping { updateUiProgressClock() }
        runPostStartBookkeeping { updateResumePersistenceTicker() }
        runPostStartBookkeeping { syncQueueAvailabilityToBridge() }
        runPostStartBookkeeping { scheduleUpcomingPrefetch() }
        runPostStartBookkeeping {
            setStatus(
                if (isLoopback) "边播边缓存《${track.name}》" else "正在播放《${track.name}》",
                StatusKind.INFO
            )
        }
    }

    internal suspend fun handleEarlyMetadata(
        accountHash: String,
        trackId: String,
        expectedGen: Int,
        extracted: ExtractedAudioMetadata
    ) {
        val expectedAccount = activeAccountKey ?: return
        if (
            !isAuthenticated ||
            Cloud189Protocol.accountBucketHash(expectedAccount) != accountHash ||
            playbackGeneration != expectedGen ||
            currentTrackId != trackId
        ) {
            return
        }
        val uiArtBytes = extracted.hiResArtworkBytes ?: extracted.artworkBytes
        val (bmp, palette, parsedEmbeddedLyrics) = withContext(ioDispatcher) {
            val decodedBmp = decodeUiArtworkBitmap(uiArtBytes)
            val pal = if (decodedBmp != null) ArtworkPaletteExtractor.extractFromBitmap(decodedBmp) else null
            val embDoc = extracted.embeddedLyrics?.takeIf { it.isNotBlank() }?.let { LyricsParser.parse(it) }
            Triple(decodedBmp, pal, embDoc)
        }
        if (
            !isAuthenticated ||
            activeAccountKey != expectedAccount ||
            Cloud189Protocol.accountBucketHash(expectedAccount) != accountHash ||
            playbackGeneration != expectedGen ||
            currentTrackId != trackId
        ) {
            return
        }
        val track = currentTrack ?: return
        if (extracted.title.isNotBlank()) {
            nowPlayingTitle = extracted.title
        }
        if (!extracted.artist.isNullOrBlank()) {
            nowPlayingArtist = extracted.artist
        }
        if (extracted.album.isNotBlank() && extracted.album != "CloudTune") {
            nowPlayingAlbum = extracted.album
        } else if (nowPlayingAlbum.isNullOrBlank()) {
            nowPlayingAlbum = extracted.album
        }
        if (!extracted.qualityBadge.isNullOrBlank()) {
            nowPlayingQualityBadge = extracted.qualityBadge
        }
        if (extracted.durationSeconds != null && extracted.durationSeconds > 0.0 && duration <= 0.0) {
            duration = extracted.durationSeconds
        }
        if (bmp != null) {
            hasEmbeddedArtworkForCurrentTrack = true
            nowPlayingArtwork = bmp
            artworkPalette = palette ?: ArtworkPalette.emeraldStudioDefault
        }
        if (parsedEmbeddedLyrics != null && parsedEmbeddedLyrics.lines.isNotEmpty() && !hasSidecarLyricsForCurrentTrack) {
            lyricsDocument = parsedEmbeddedLyrics
        }
        applyExtractedMetadataToTrackCache(expectedAccount, trackId, extracted)

        updateCurrentMediaItemMetadataSafely(expectedGen = expectedGen, expectedTrackId = trackId) { metaBuilder ->
            metaBuilder
                .setTitle(nowPlayingTitle ?: extracted.title)
                .setAlbumTitle((nowPlayingAlbum ?: extracted.album).ifBlank { track.folderPath })
            val effectiveArtist = nowPlayingArtist ?: extracted.artist
            if (!effectiveArtist.isNullOrBlank()) {
                metaBuilder.setArtist(effectiveArtist)
            }
            val artBytes = extracted.artworkBytes
            if (artBytes != null && artBytes.isNotEmpty()) {
                val artUri = writeNotificationArtworkUri(artBytes, trackId, expectedGen)
                if (artUri != null) {
                    metaBuilder.setArtworkUri(artUri)
                } else if (artBytes.size <= MAX_BINDER_INLINE_ARTWORK_BYTES) {
                    metaBuilder.setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                }
            }
        }
    }

    internal suspend fun handleWriteThroughCompleted(
        accountHash: String,
        trackId: String,
        localFile: File
    ) {
        val expectedAccount = activeAccountKey ?: return
        if (!isAuthenticated || Cloud189Protocol.accountBucketHash(expectedAccount) != accountHash) return
        val capturedManager = cacheManager
        val gen = playbackGeneration
        val capturedTrack = if (currentTrackId == trackId) currentTrack else null
        val fallbackAlbum = capturedTrack?.let {
            it.album?.takeIf { a -> a.isNotBlank() }
                ?: it.folderPath.ifBlank { committedSettings.musicFolder?.name ?: "CloudTune" }
        }

        if (capturedManager != null) {
            val latestUsage = withContext(ioDispatcher) { capturedManager.usageBytes() }
            if (!isAuthenticated || activeAccountKey != expectedAccount || cacheManager !== capturedManager) return
            cacheUsageBytes = latestUsage
        }

        if (
            !isAuthenticated ||
            activeAccountKey != expectedAccount ||
            cacheManager !== capturedManager ||
            gen != playbackGeneration ||
            currentTrackId != trackId
        ) {
            return
        }
        val track = capturedTrack ?: currentTrack ?: return
        val resolvedAlbum = fallbackAlbum ?: track.folderPath.ifBlank { committedSettings.musicFolder?.name ?: "CloudTune" }
        val fileExists = withContext(ioDispatcher) { localFile.isFile && localFile.length() > 0L }
        val (enriched, bmp, palette) = withContext(ioDispatcher) {
            val m = AudioMetadataHelper.extract(
                localFile = localFile,
                fallbackTitle = track.title?.takeIf { it.isNotBlank() } ?: track.name,
                fallbackArtist = track.displayArtist,
                fallbackAlbum = resolvedAlbum
            )
            val uiArt = decodeUiArtworkBitmap(m.hiResArtworkBytes ?: m.artworkBytes)
            val pal = if (uiArt != null) ArtworkPaletteExtractor.extractFromBitmap(uiArt) else null
            Triple(m, uiArt, pal)
        }
        val parsedEmbeddedLyrics = enriched.embeddedLyrics?.takeIf { it.isNotBlank() }?.let { raw ->
            withContext(ioDispatcher) { LyricsParser.parse(raw) }
        }
        if (
            !isAuthenticated ||
            activeAccountKey != expectedAccount ||
            cacheManager !== capturedManager ||
            gen != playbackGeneration ||
            currentTrackId != trackId
        ) {
            return
        }
        nowPlayingTitle = enriched.title
        nowPlayingArtist = enriched.artist
        nowPlayingAlbum = enriched.album
        if (!enriched.qualityBadge.isNullOrBlank()) {
            nowPlayingQualityBadge = enriched.qualityBadge
        }
        if (enriched.durationSeconds != null && enriched.durationSeconds > 0.0 && duration <= 0.0) {
            duration = enriched.durationSeconds
        }
        if (bmp != null) {
            hasEmbeddedArtworkForCurrentTrack = true
            nowPlayingArtwork = bmp
            artworkPalette = palette ?: ArtworkPalette.emeraldStudioDefault
        }
        if (parsedEmbeddedLyrics != null && parsedEmbeddedLyrics.lines.isNotEmpty() && !hasSidecarLyricsForCurrentTrack) {
            lyricsDocument = parsedEmbeddedLyrics
        }
        if (fileExists) {
            invalidateCachedArtworkMiss(trackId)
            applyExtractedMetadataToTrackCache(expectedAccount, trackId, enriched)
        }
        updateCurrentMediaItemMetadataSafely(expectedGen = gen, expectedTrackId = trackId) { metaBuilder ->
            metaBuilder
                .setTitle(enriched.title)
                .setAlbumTitle(enriched.album.ifBlank { track.folderPath })
            if (!enriched.artist.isNullOrBlank()) {
                metaBuilder.setArtist(enriched.artist)
            }
            val artBytes = enriched.artworkBytes
            if (artBytes != null && artBytes.isNotEmpty()) {
                val artUri = writeNotificationArtworkUri(artBytes, trackId, gen)
                if (artUri != null) {
                    metaBuilder.setArtworkUri(artUri)
                } else if (artBytes.size <= MAX_BINDER_INLINE_ARTWORK_BYTES) {
                    metaBuilder.setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                }
            }
        }
    }

    private fun applyExtractedMetadataToTrackCache(
        expectedAccount: String,
        trackId: String,
        extracted: ExtractedAudioMetadata
    ) {
        if (!isAuthenticated || activeAccountKey != expectedAccount) return
        fun mergeTrack(old: TrackSummary): TrackSummary {
            val nextTitle = extracted.title.trim().takeIf { it.isNotEmpty() && it != old.name } ?: old.title
            val nextArtist = extracted.artist?.trim()?.takeIf { it.isNotEmpty() } ?: old.artist
            val nextAlbum = extracted.album.trim().takeIf { it.isNotEmpty() && it != "CloudTune" } ?: old.album
            val nextDuration = extracted.durationSeconds?.takeIf { it.isFinite() && it > 0.0 } ?: old.durationSeconds
            val nextQuality = extracted.qualityBadge?.trim()?.takeIf { it.isNotEmpty() } ?: old.qualityBadge
            return old.copy(
                title = nextTitle,
                artist = nextArtist,
                album = nextAlbum,
                durationSeconds = nextDuration,
                qualityBadge = nextQuality
            )
        }

        activeTrack?.let { held ->
            if (held.id == trackId) {
                val updatedHeld = mergeTrack(held)
                if (updatedHeld != held) {
                    activeTrack = updatedHeld
                }
            }
        }

        val existingInLib = tracksById[trackId] ?: return
        val updatedInLib = mergeTrack(existingInLib)
        if (updatedInLib == existingInLib) return
        val idx = rawTrackIndexById[trackId]
        val updatedList = if (idx != null && idx in tracks.indices && tracks[idx].id == trackId) {
            ArrayList<TrackSummary>(tracks).apply { set(idx, updatedInLib) }
        } else {
            tracks.map { if (it.id == trackId) updatedInLib else it }
        }
        tracks = updatedList
        libraryMutationSeq += 1L
        val mutationSeq = libraryMutationSeq
        val capturedEpoch = authEpoch
        val libMutex = libraryMutexFor(expectedAccount)
        debouncedLibrarySaveJob?.cancel()
        debouncedLibrarySaveJob = scope.launch {
            if (enableLiveLoops) {
                delay(6_000L)
            }
            runCatching {
                libMutex.withLock {
                    if (
                        isAuthenticated &&
                        authEpoch == capturedEpoch &&
                        activeAccountKey == expectedAccount &&
                        libraryMutationSeq == mutationSeq
                    ) {
                        val snapshotToPersist = tracks
                        withContext(ioDispatcher) {
                            if (
                                isAuthenticated &&
                                authEpoch == capturedEpoch &&
                                activeAccountKey == expectedAccount &&
                                libraryMutationSeq == mutationSeq
                            ) {
                                accountStore.saveLibrary(expectedAccount, snapshotToPersist)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun launchSidecarFetchIfNeeded(
        track: TrackSummary,
        expectedAccount: String,
        cm: CacheManager,
        expectedGen: Int
    ): Job? {
        val lyricsId = track.lyricsFileId?.trim()?.takeIf { it.isNotEmpty() }
        val coverId = track.coverFileId?.trim()?.takeIf { it.isNotEmpty() }
        if (lyricsId == null && coverId == null) return null
        val capturedEpoch = authEpoch
        return scope.launch {
            try {
                if (lyricsId != null && !hasSidecarLyricsForCurrentTrack) {
                    val safeId = Cloud189Protocol.sanitizeFileName(lyricsId)
                    val lrcBytes = runCatching {
                        fetchSidecarBytesCached(
                            fileId = lyricsId,
                            cacheKey = "lrc-$safeId",
                            fileName = "lrc-$safeId.lrc",
                            maxBytes = MAX_LYRICS_SIDECAR_BYTES,
                            expectedAccount = expectedAccount,
                            expectedEpoch = capturedEpoch,
                            expectedGen = expectedGen,
                            cm = cm
                        )
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        if (
                            isActive &&
                            isAuthenticated &&
                            authEpoch == capturedEpoch &&
                            activeAccountKey == expectedAccount &&
                            playbackGeneration == expectedGen &&
                            currentTrackId == track.id &&
                            statusKind != StatusKind.ERROR
                        ) {
                            setStatus("加载外挂歌词失败：${err.message ?: err.javaClass.simpleName}", StatusKind.ERROR)
                        }
                    }.getOrNull()
                    if (lrcBytes != null && lrcBytes.isNotEmpty()) {
                        val parsedDoc = withContext(ioDispatcher) { LyricsParser.parse(lrcBytes) }
                        if (
                            isActive &&
                            isAuthenticated &&
                            authEpoch == capturedEpoch &&
                            activeAccountKey == expectedAccount &&
                            playbackGeneration == expectedGen &&
                            currentTrackId == track.id &&
                            parsedDoc.lines.isNotEmpty()
                        ) {
                            hasSidecarLyricsForCurrentTrack = true
                            lyricsDocument = parsedDoc
                        }
                    }
                    if (playbackGeneration == expectedGen && currentTrackId == track.id) {
                        isLoadingLyrics = false
                    }
                }

                if (
                    coverId != null &&
                    !hasEmbeddedArtworkForCurrentTrack &&
                    nowPlayingArtwork == null &&
                    playbackGeneration == expectedGen &&
                    currentTrackId == track.id
                ) {
                    val safeCovId = Cloud189Protocol.sanitizeFileName(coverId)
                    val covBytes = runCatching {
                        fetchSidecarBytesCached(
                            fileId = coverId,
                            cacheKey = "cov-$safeCovId",
                            fileName = "cov-$safeCovId.img",
                            maxBytes = MAX_COVER_SIDECAR_BYTES,
                            expectedAccount = expectedAccount,
                            expectedEpoch = capturedEpoch,
                            expectedGen = expectedGen,
                            cm = cm
                        )
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        if (
                            isActive &&
                            isAuthenticated &&
                            authEpoch == capturedEpoch &&
                            activeAccountKey == expectedAccount &&
                            playbackGeneration == expectedGen &&
                            currentTrackId == track.id &&
                            statusKind != StatusKind.ERROR
                        ) {
                            setStatus("加载外挂封面失败：${err.message ?: err.javaClass.simpleName}", StatusKind.ERROR)
                        }
                    }.getOrNull()
                    if (covBytes != null && covBytes.isNotEmpty()) {
                        invalidateCachedArtworkMiss(track.id)
                        val (bmp, palette, compactThumb) = withContext(ioDispatcher) {
                            val decoded = decodeUiArtworkBitmap(covBytes)
                            val pal = if (decoded != null) ArtworkPaletteExtractor.extractFromBitmap(decoded) else null
                            val thumb = AudioMetadataHelper.compactArtworkBytes(covBytes)
                            Triple(decoded, pal, thumb)
                        }
                        if (
                            isActive &&
                            isAuthenticated &&
                            authEpoch == capturedEpoch &&
                            activeAccountKey == expectedAccount &&
                            playbackGeneration == expectedGen &&
                            currentTrackId == track.id &&
                            !hasEmbeddedArtworkForCurrentTrack &&
                            nowPlayingArtwork == null &&
                            bmp != null
                        ) {
                            nowPlayingArtwork = bmp
                            artworkPalette = palette ?: ArtworkPalette.emeraldStudioDefault
                            if (compactThumb != null && compactThumb.isNotEmpty()) {
                                updateCurrentMediaItemMetadataSafely(expectedGen = expectedGen, expectedTrackId = track.id) { metaBuilder ->
                                    val artUri = writeNotificationArtworkUri(compactThumb, track.id, expectedGen)
                                    if (artUri != null) {
                                        metaBuilder.setArtworkUri(artUri)
                                    } else if (compactThumb.size <= MAX_BINDER_INLINE_ARTWORK_BYTES) {
                                        metaBuilder.setArtworkData(compactThumb, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                if (playbackGeneration == expectedGen && currentTrackId == track.id) {
                    isLoadingLyrics = false
                }
            }
        }
    }

    private suspend fun fetchSidecarBytesCached(
        fileId: String,
        cacheKey: String,
        fileName: String,
        maxBytes: Int,
        expectedAccount: String,
        expectedEpoch: Int,
        expectedGen: Int,
        cm: CacheManager
    ): ByteArray? {
        val targetFile = File(cm.cacheDir, fileName)
        val cachedBytes = withContext(ioDispatcher) {
            val hit = cm.existingCachedFile(cacheKey)
                ?: targetFile.takeIf { it.isFile && it.length() in 1L..maxBytes.toLong() }
            if (hit != null && hit.isFile && hit.length() in 1L..maxBytes.toLong()) {
                runCatching { hit.readBytes() }.getOrNull()
            } else {
                null
            }
        }
        if (cachedBytes != null && cachedBytes.isNotEmpty()) return cachedBytes
        if (
            !isAuthenticated ||
            authEpoch != expectedEpoch ||
            activeAccountKey != expectedAccount ||
            playbackGeneration != expectedGen ||
            cacheManager !== cm
        ) {
            return null
        }
        val remoteUrl = cloudClient.resolveDownloadUrl(fileId)
        if (
            !isAuthenticated ||
            authEpoch != expectedEpoch ||
            activeAccountKey != expectedAccount ||
            playbackGeneration != expectedGen ||
            cacheManager !== cm
        ) {
            return null
        }
        val (downloaded, updatedUsage) = withContext(ioDispatcher) {
            val bytes = limiter.withPermit(priority = TransferPriority.NEXT_TRACK_PREFETCH) {
                val opened = sidecarOpener.openWithCancelAbort(remoteUrl, null)
                opened.useWithCancelAbort { abortedFlag ->
                    if (opened.statusCode !in 200..299) {
                        return@useWithCancelAbort null
                    }
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16_384)
                    var total = 0
                    while (!abortedFlag.get() && isActive) {
                        val n = opened.bodyStream.read(buf)
                        if (abortedFlag.get() || !isActive) return@useWithCancelAbort null
                        if (n < 0) break
                        if (n == 0) continue
                        if (total + n > maxBytes) {
                            return@useWithCancelAbort null
                        }
                        out.write(buf, 0, n)
                        total += n
                    }
                    out.toByteArray().takeIf { it.isNotEmpty() }
                }
            } ?: return@withContext (null to null)

            if (!isAuthenticated || authEpoch != expectedEpoch || activeAccountKey != expectedAccount || cacheManager !== cm) {
                return@withContext (bytes to null)
            }
            val usage = runCatching {
                AtomicFileIO.writeBytes(targetFile, bytes)
                cm.recordCompletedFile(
                    trackId = cacheKey,
                    file = targetFile,
                    sizeBytes = bytes.size.toLong(),
                    limitBytes = committedSettings.cacheLimitBytes
                )
            }.getOrNull()
            bytes to usage
        }
        if (updatedUsage != null && isAuthenticated && authEpoch == expectedEpoch && activeAccountKey == expectedAccount && cacheManager === cm) {
            cacheUsageBytes = updatedUsage
        }
        return downloaded
    }

    fun handlePlaybackError(
        track: TrackSummary,
        message: String,
        wasLoopback: Boolean,
        explicitIsDecode: Boolean? = null,
        errorCode: Int? = null,
        currentTracks: Tracks? = null,
        diagnosticDetail: String? = null,
        isAuthError: Boolean = false,
        httpStatusCode: Int? = null,
        isPermanentIoError: Boolean = false,
        reasonCode: String? = null,
        resumePositionMs: Long? = null
    ) {
        handlePlaybackErrorWithAction(
            track = track,
            message = message,
            wasLoopback = wasLoopback,
            explicitIsDecode = explicitIsDecode,
            errorCode = errorCode,
            currentTracks = currentTracks,
            diagnosticDetail = diagnosticDetail,
            isAuthError = isAuthError,
            httpStatusCode = httpStatusCode,
            isPermanentIoError = isPermanentIoError,
            reasonCode = reasonCode,
            resumePositionMs = resumePositionMs
        )
    }

    private fun buildDiagnosticBannerSuffix(
        httpStatusCode: Int?,
        reasonCode: String?,
        diagnosticDetail: String?
    ): String {
        val codeTag = when {
            httpStatusCode != null -> "HTTP $httpStatusCode"
            !reasonCode.isNullOrBlank() && reasonCode != "UNKNOWN_ERROR" -> reasonCode
            !diagnosticDetail.isNullOrBlank() && diagnosticDetail != "UNKNOWN_ERROR" -> diagnosticDetail
            else -> null
        }
        return codeTag?.let { " [$it]" }.orEmpty()
    }

    private fun handlePlaybackErrorWithAction(
        track: TrackSummary,
        message: String,
        wasLoopback: Boolean,
        explicitIsDecode: Boolean? = null,
        errorCode: Int? = null,
        currentTracks: Tracks? = null,
        diagnosticDetail: String? = null,
        isAuthError: Boolean = false,
        httpStatusCode: Int? = null,
        isPermanentIoError: Boolean = false,
        reasonCode: String? = null,
        resumePositionMs: Long? = null,
        inheritedSharedSession: MediaCacheSession? = null
    ): PlaybackFailureAction? {
        val failedGeneration = playbackGeneration
        val failedSessionId = userPlaySessionId
        retryRecoveryJob?.cancel()
        retryRecoveryJob = null
        stablePlaybackConfirmJob?.cancel()
        stablePlaybackConfirmJob = null
        isBuffering = false
        val matchingControllerPosMs = mediaController
            ?.takeIf { mc ->
                runCatching {
                    mc.mediaItemCount > 0 && mc.currentMediaItem?.mediaId == track.id
                }.getOrDefault(false)
            }
            ?.let { runCatching { it.currentPosition.coerceAtLeast(0L) }.getOrNull() }
            ?: 0L
        val savedResumeMs = (resumePositionMs ?: maxOf(
            (currentTime * 1000.0).toLong(),
            matchingControllerPosMs
        )).coerceAtLeast(0L)

        if (userPausedOrInterrupted) {
            isPlaying = false
            recoveryState = PlaybackRecoveryState.IDLE
            updateUiProgressClock()
            return null
        }
        // During a switch the previous track keeps sounding until the new one is ready; once the new one fails,
        // nothing on screen could stop it any more.
        mediaController?.takeIf { it.mediaItemCount > 0 && it.currentMediaItem?.mediaId != track.id }?.let { mc ->
            mc.pause()
            userPausedOrInterrupted = false
        }
        val isLocalServerClosed = reasonCode == "SERVER_CLOSED"
        val lower = message.lowercase()
        val authExpired = !isLocalServerClosed && (
            isAuthError ||
                reasonCode == "SESSION_EXPIRED" ||
                lower.contains("invalidsessionkey") ||
                lower.contains("会话已失效") ||
                lower.contains("请重新登录")
            )
        if (authExpired) {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "playback",
                op = "retry_stop",
                gen = failedGeneration,
                httpStatus = httpStatusCode,
                reasonCode = "SESSION_EXPIRED",
                networkEpoch = networkMonitor.networkEpoch,
                transport = networkMonitor.snapshot.transportKey,
                fileExt = CloudTuneDiagLog.safeFileExt(track.name)
            )
            isPlaying = false
            recoveryState = PlaybackRecoveryState.FAILED_PERMANENT
            updateUiProgressClock()
            setStatus("天翼云盘登录会话已失效，请重新登录", StatusKind.ERROR)
            return null
        }

        val permanentExoCode = errorCode != null && errorCode in PERMANENT_EXO_IO_ERROR_CODES
        val permanentHttpStatus = httpStatusCode != null && httpStatusCode in PERMANENT_FAIL_FAST_HTTP_STATUS_CODES
        if (isPermanentIoError || permanentExoCode || permanentHttpStatus) {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "playback",
                op = "retry_stop",
                gen = failedGeneration,
                httpStatus = httpStatusCode,
                reasonCode = reasonCode,
                networkEpoch = networkMonitor.networkEpoch,
                transport = networkMonitor.snapshot.transportKey,
                fileExt = CloudTuneDiagLog.safeFileExt(track.name)
            )
            isPlaying = false
            recoveryState = PlaybackRecoveryState.FAILED_PERMANENT
            updateUiProgressClock()
            val suffix = buildDiagnosticBannerSuffix(httpStatusCode, reasonCode, diagnosticDetail)
            setStatus("播放失败，已停止自动重试《${track.name}》$suffix", StatusKind.ERROR)
            return null
        }

        val lowerName = track.name.lowercase()
        val isTimeout = lower.contains("timeout") || lower.contains("timed out")
        val isDownloadPhaseTransientFailure = !wasLoopback && (
            isTimeout ||
                lower.contains("reset") ||
                lower.contains("socket") ||
                lower.contains("eof") ||
                lower.contains("network") ||
                lower.contains("enospc") ||
                lower.contains("503") ||
                lower.contains("502") ||
                lower.contains("504") ||
                lower.contains("流式") ||
                lower.contains("连接")
            )
        val isUnsupportedExt = lowerName.endsWith(".ape") || lowerName.endsWith(".wma")
        val isDecodeCode = errorCode != null && errorCode in setOf(
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
        )
        val audioTrackDefinitelySupported = currentTracks != null &&
            currentTracks.containsType(C.TRACK_TYPE_AUDIO) &&
            currentTracks.isTypeSupported(C.TRACK_TYPE_AUDIO)
        val isDefinitiveUnsupported = !audioTrackDefinitelySupported && (
            errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
        )
        val isDecodeOrContainerCorrupt = errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
            errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
        val isDecode = explicitIsDecode ?: (
            isDecodeCode ||
                lower.contains("decode") ||
                lower.contains("unrecognized") ||
                lower.contains("unsupported") ||
                (wasLoopback && !isTimeout && isUnsupportedExt)
            )
        val action = PlaybackDecisionPolicy.classifyPlaybackFailure(
            fileName = track.name,
            wasLoopbackStream = wasLoopback,
            wasDownloadPhaseTimeout = isDownloadPhaseTransientFailure && !isDecode,
            isDecodeOrFormatUnsupported = isDecode,
            priorAttemptCount = recoveryAttempts,
            isDefinitiveCodecUnsupported = isDefinitiveUnsupported,
            isDecodeOrContainerCorrupt = isDecodeOrContainerCorrupt,
            diagnosticDetail = diagnosticDetail
        )
        recoveryAttempts += 1
        val diagSuffix = buildDiagnosticBannerSuffix(httpStatusCode, reasonCode, diagnosticDetail)
        when (action) {
            PlaybackFailureAction.FallbackToStreamProxyOnce -> {
                if (!isAuthenticated || playbackGeneration != failedGeneration || userPausedOrInterrupted || activeAccountKey == null || cacheManager == null) return null
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.INFO,
                    stage = "playback",
                    op = "fallback_stream",
                    mode = "stream_fallback",
                    gen = failedGeneration,
                    httpStatus = httpStatusCode,
                    reasonCode = reasonCode,
                    attempt = recoveryAttempts,
                    networkEpoch = networkMonitor.networkEpoch,
                    transport = networkMonitor.snapshot.transportKey,
                    fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                )
                recoveryState = PlaybackRecoveryState.RECOVERING_POSITION
                playTrackInternal(
                    track = track,
                    modeOverride = PlaybackMode.STREAM_CACHE,
                    forceStreamProxy = true,
                    isRecoveryRetry = true,
                    resumePositionMs = savedResumeMs,
                    inheritedSharedSession = inheritedSharedSession
                )
            }
            PlaybackFailureAction.FallbackToFullDownloadOnce -> {
                if (!isAuthenticated || playbackGeneration != failedGeneration || userPausedOrInterrupted) return null
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.INFO,
                    stage = "playback",
                    op = "fallback_download",
                    mode = "download_fallback",
                    gen = failedGeneration,
                    httpStatus = httpStatusCode,
                    reasonCode = reasonCode,
                    attempt = recoveryAttempts,
                    networkEpoch = networkMonitor.networkEpoch,
                    transport = networkMonitor.snapshot.transportKey,
                    fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                )
                recoveryState = PlaybackRecoveryState.RECOVERING_POSITION
                playTrack(
                    track = track,
                    modeOverride = PlaybackMode.DOWNLOAD_FIRST,
                    forceStreamProxy = false,
                    isRecoveryRetry = true,
                    resumePositionMs = savedResumeMs
                )
            }
            is PlaybackFailureAction.StopImmediatelyUnsupportedCodec -> {
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.WARN,
                    stage = "playback",
                    op = "retry_stop",
                    gen = failedGeneration,
                    httpStatus = httpStatusCode,
                    reasonCode = reasonCode ?: "UNSUPPORTED_CODEC",
                    attempt = recoveryAttempts,
                    networkEpoch = networkMonitor.networkEpoch,
                    transport = networkMonitor.snapshot.transportKey,
                    fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                )
                isPlaying = false
                recoveryState = PlaybackRecoveryState.FAILED_PERMANENT
                updateUiProgressClock()
                setStatus(action.userMessage, StatusKind.ERROR)
            }
            PlaybackFailureAction.StopAfterMaxRetries -> {
                isPlaying = false
                updateUiProgressClock()
                if (!isAuthenticated || playbackGeneration != failedGeneration || userPausedOrInterrupted) return null
                val onlineAttempt = maxOf(1, recoveryAttempts - PlaybackDecisionPolicy.MAX_RECOVERY_ATTEMPTS)
                if (!networkMonitor.isOnline && epochRecoveryResetsForSession < MAX_EPOCH_RECOVERY_RESETS_PER_SESSION) {
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.INFO,
                        stage = "playback",
                        op = "wait_network",
                        gen = failedGeneration,
                        reasonCode = "OFFLINE",
                        attempt = recoveryAttempts,
                        networkEpoch = networkMonitor.networkEpoch,
                        transport = networkMonitor.snapshot.transportKey,
                        fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                    )
                    launchWaitForNetworkRecovery(track, failedGeneration, failedSessionId, savedResumeMs)
                } else if (networkMonitor.isOnline && allowIndefiniteOnlineBackoff && onlineAttempt <= RecoveryRetryPolicy.MAX_ONLINE_BACKOFF_ATTEMPTS) {
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.INFO,
                        stage = "playback",
                        op = "retry_sched",
                        gen = failedGeneration,
                        httpStatus = httpStatusCode,
                        reasonCode = reasonCode,
                        attempt = recoveryAttempts,
                        networkEpoch = networkMonitor.networkEpoch,
                        transport = networkMonitor.snapshot.transportKey,
                        fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                    )
                    launchOnlineBackoffRecovery(track, failedGeneration, failedSessionId, savedResumeMs, onlineAttempt = onlineAttempt)
                } else {
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.WARN,
                        stage = "playback",
                        op = "retry_stop",
                        gen = failedGeneration,
                        httpStatus = httpStatusCode,
                        reasonCode = reasonCode ?: "MAX_RETRIES",
                        attempt = recoveryAttempts,
                        networkEpoch = networkMonitor.networkEpoch,
                        transport = networkMonitor.snapshot.transportKey,
                        fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                    )
                    recoveryState = PlaybackRecoveryState.FAILED_PERMANENT
                    setStatus("播放异常，已停止自动重试《${track.name}》$diagSuffix", StatusKind.ERROR)
                }
            }
            is PlaybackFailureAction.RetryTransientAfterDelay -> {
                isPlaying = false
                updateUiProgressClock()
                if (!isAuthenticated || playbackGeneration != failedGeneration || userPausedOrInterrupted) return null
                if (!networkMonitor.isOnline) {
                    if (epochRecoveryResetsForSession < MAX_EPOCH_RECOVERY_RESETS_PER_SESSION) {
                        CloudTuneDiagLog.record(
                            level = CloudTuneDiagLog.Level.INFO,
                            stage = "playback",
                            op = "wait_network",
                            gen = failedGeneration,
                            reasonCode = "OFFLINE",
                            attempt = recoveryAttempts,
                            networkEpoch = networkMonitor.networkEpoch,
                            transport = networkMonitor.snapshot.transportKey,
                            fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                        )
                        launchWaitForNetworkRecovery(track, failedGeneration, failedSessionId, savedResumeMs)
                    } else {
                        CloudTuneDiagLog.record(
                            level = CloudTuneDiagLog.Level.WARN,
                            stage = "playback",
                            op = "retry_stop",
                            gen = failedGeneration,
                            reasonCode = "OFFLINE",
                            attempt = recoveryAttempts,
                            networkEpoch = networkMonitor.networkEpoch,
                            transport = networkMonitor.snapshot.transportKey,
                            fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                        )
                        recoveryState = PlaybackRecoveryState.FAILED_PERMANENT
                        setStatus("网络多次中断，已停止自动重试《${track.name}》$diagSuffix", StatusKind.ERROR)
                    }
                    return action
                }
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.INFO,
                    stage = "playback",
                    op = "retry_sched",
                    gen = failedGeneration,
                    httpStatus = httpStatusCode,
                    reasonCode = reasonCode,
                    attempt = action.attempt,
                    networkEpoch = networkMonitor.networkEpoch,
                    transport = networkMonitor.snapshot.transportKey,
                    fileExt = CloudTuneDiagLog.safeFileExt(track.name)
                )
                recoveryState = PlaybackRecoveryState.BUFFERING_RETRY
                setStatus(
                    "播放波动，正在重试《${track.name}》(${action.attempt}/${PlaybackDecisionPolicy.MAX_RECOVERY_ATTEMPTS})$diagSuffix",
                    StatusKind.INFO
                )
                val delayMs = maxOf(0L, retryBaseDelayMs) * action.attempt
                launchDelayedRecoveryJob(
                    track = track,
                    failedGeneration = failedGeneration,
                    failedSessionId = failedSessionId,
                    savedResumeMs = savedResumeMs,
                    delayMs = delayMs
                )
            }
        }
        return action
    }

    private fun launchWaitForNetworkRecovery(
        track: TrackSummary,
        failedGeneration: Int,
        failedSessionId: Long,
        savedResumeMs: Long
    ) {
        recoveryState = PlaybackRecoveryState.WAITING_FOR_NETWORK
        setStatus("网络已断开，恢复网络后自动续播《${track.name}》", StatusKind.INFO)
        var selfJob: Job? = null
        val job = scope.launch {
            try {
                awaitNetworkOnlineOrEpochAdvance()
                if (!isActive || !isAuthenticated || playbackGeneration != failedGeneration || userPausedOrInterrupted) {
                    return@launch
                }
                if (selfJob != null && retryRecoveryJob === selfJob) {
                    retryRecoveryJob = null
                }
                if (failedSessionId == userPlaySessionId && epochRecoveryResetsForSession < MAX_EPOCH_RECOVERY_RESETS_PER_SESSION) {
                    epochRecoveryResetsForSession += 1
                    recoveryAttempts = 0
                }
                recoveryState = PlaybackRecoveryState.RECOVERING_POSITION
                playTrack(
                    track = track,
                    isRecoveryRetry = true,
                    resumePositionMs = savedResumeMs
                )
            } finally {
                if (selfJob != null && retryRecoveryJob === selfJob) {
                    retryRecoveryJob = null
                }
            }
        }
        if (!job.isCompleted) {
            selfJob = job
            retryRecoveryJob = job
        }
    }

    private fun launchOnlineBackoffRecovery(
        track: TrackSummary,
        failedGeneration: Int,
        failedSessionId: Long,
        savedResumeMs: Long,
        onlineAttempt: Int
    ) {
        recoveryState = PlaybackRecoveryState.ONLINE_BACKOFF_RETRY
        val backoffMs = RecoveryRetryPolicy.onlineBackoffDelayMillis(
            attempt = onlineAttempt,
            baseMs = maxOf(200L, minOf(retryBaseDelayMs * 2L, 2_000L))
        )
        setStatus("云端服务波动，将在 ${maxOf(1L, backoffMs / 1000L)}s 后自动原位续播《${track.name}》", StatusKind.INFO)
        launchDelayedRecoveryJob(
            track = track,
            failedGeneration = failedGeneration,
            failedSessionId = failedSessionId,
            savedResumeMs = savedResumeMs,
            delayMs = backoffMs
        )
    }

    private fun launchDelayedRecoveryJob(
        track: TrackSummary,
        failedGeneration: Int,
        failedSessionId: Long,
        savedResumeMs: Long,
        delayMs: Long
    ) {
        var selfRetryJob: Job? = null
        val retryJob = scope.launch {
            try {
                val epochBeforeWait = networkMonitor.networkEpoch
                if (delayMs > 0L) {
                    // Interruptible immediately if network switches or reconnects!
                    val signal = synchronized(networkSignalLock) { networkWakeSignal }
                    withTimeoutOrNull(delayMs) {
                        signal.await()
                    }
                }
                if (!isActive || !isAuthenticated || playbackGeneration != failedGeneration || userPausedOrInterrupted) {
                    return@launch
                }
                if (!networkMonitor.isOnline) {
                    if (selfRetryJob != null && retryRecoveryJob === selfRetryJob) {
                        retryRecoveryJob = null
                    }
                    if (failedSessionId == userPlaySessionId && epochRecoveryResetsForSession < MAX_EPOCH_RECOVERY_RESETS_PER_SESSION) {
                        launchWaitForNetworkRecovery(track, failedGeneration, failedSessionId, savedResumeMs)
                    } else {
                        recoveryState = PlaybackRecoveryState.FAILED_PERMANENT
                        setStatus("网络多次中断，已停止自动重试《${track.name}》", StatusKind.ERROR)
                    }
                    return@launch
                }
                if (networkMonitor.networkEpoch > epochBeforeWait &&
                    failedSessionId == userPlaySessionId &&
                    epochRecoveryResetsForSession < MAX_EPOCH_RECOVERY_RESETS_PER_SESSION
                ) {
                    // Bounded recovery budget reset on genuine network handoff within the same play session.
                    epochRecoveryResetsForSession += 1
                    recoveryAttempts = 0
                }
                if (selfRetryJob != null && retryRecoveryJob === selfRetryJob) {
                    retryRecoveryJob = null
                }
                recoveryState = PlaybackRecoveryState.RECOVERING_POSITION
                playTrack(
                    track = track,
                    isRecoveryRetry = true,
                    resumePositionMs = savedResumeMs
                )
            } finally {
                if (selfRetryJob != null && retryRecoveryJob === selfRetryJob) {
                    retryRecoveryJob = null
                }
            }
        }
        if (!retryJob.isCompleted) {
            selfRetryJob = retryJob
            retryRecoveryJob = retryJob
        }
    }

    /** Marks playback as paused on purpose and drops every pending job that would start it again. */
    private fun cancelPlaybackWorkForUserPause() {
        userPausedOrInterrupted = true
        pendingMediaItemPlayWhenReady = false
        retryRecoveryJob?.cancel()
        retryRecoveryJob = null
        stablePlaybackConfirmJob?.cancel()
        stablePlaybackConfirmJob = null
        activePlaybackJob?.cancel()
        activePlaybackJob = null
        lastPlaybackJob = null
        loadingTrackId = null
    }

    fun togglePlayback() {
        val curr = currentTrack ?: run {
            if (upNextQueue.isNotEmpty()) {
                val firstUpNext = upNextQueue.first()
                upNextQueue = upNextQueue.drop(1)
                prefetchedTrackId = null
                syncQueueAvailabilityToBridge()
                playTrack(firstUpNext)
                return
            }
            val candidate = if (shuffle) tracks.randomOrNull() else visibleTracks.firstOrNull()
            (candidate ?: tracks.firstOrNull())?.let { playTrack(it) }
            return
        }
        val isRecoveringNow = recoveryState in setOf(
            PlaybackRecoveryState.BUFFERING_RETRY,
            PlaybackRecoveryState.WAITING_FOR_NETWORK,
            PlaybackRecoveryState.ONLINE_BACKOFF_RETRY,
            PlaybackRecoveryState.RECOVERING_POSITION
        )
        val controller = mediaController
        if (controller == null) {
            val shouldPause = isPlaying || isBuffering || isRecoveringNow
            if (shouldPause) {
                cancelPlaybackWorkForUserPause()
                isBuffering = false
                recoveryState = PlaybackRecoveryState.IDLE
                isPlaying = false
                persistActiveResumptionPosition(force = true)
            } else {
                userPausedOrInterrupted = false
                if (activeVideoUrl != null || videoPlayer != null || activeInAppVideoJob != null) {
                    closeVideoPlayer()
                }
                isPlaying = true
                recoveryState = PlaybackRecoveryState.PLAYING
            }
            updateUiProgressClock()
            updateResumePersistenceTicker()
            scheduleUpcomingPrefetch()
            return
        }
        val controllerMatchesCurrent = controller.mediaItemCount > 0 &&
            isCurrentPlaybackMediaItem(runCatching { controller.currentMediaItem }.getOrNull())
        // Only treat the controller as active when it holds the current track/generation; otherwise a failed
        // switch leaves the prior track on it while the UI shows the newly selected one. playWhenReady stays
        // true in STATE_ENDED and after an error (STATE_IDLE), so it only counts while the player can advance.
        val playerCanAdvance = controller.playbackState == Player.STATE_READY ||
            controller.playbackState == Player.STATE_BUFFERING
        val shouldPause = (controllerMatchesCurrent && controller.playWhenReady && playerCanAdvance) ||
            isPlaying ||
            isBuffering ||
            isRecoveringNow ||
            loadingTrackId != null
        if (shouldPause) {
            cancelPlaybackWorkForUserPause()
            val posBeforePause = controller
                .takeIf { isPlayerReadyForResumptionSnapshot(it) }
                ?.let { runCatching { it.currentPosition }.getOrNull() }
            controller.pause()
            isPlaying = false
            isBuffering = false
            recoveryState = PlaybackRecoveryState.IDLE
            persistActiveResumptionPosition(positionMs = posBeforePause, force = true)
            updateResumePersistenceTicker()
        } else {
            userPausedOrInterrupted = false
            if (activeVideoUrl != null || videoPlayer != null || activeInAppVideoJob != null) {
                closeVideoPlayer()
            }
            if (!controllerMatchesCurrent || recoveryState == PlaybackRecoveryState.FAILED_PERMANENT) {
                // A fresh start also resolves a new link and restores the retry budget.
                playTrack(curr, resumePositionMs = (currentTime * 1000.0).toLong().coerceAtLeast(0L))
                return
            }
            controller.play()
            isPlaying = true
            recoveryState = PlaybackRecoveryState.PLAYING
        }
        updateUiProgressClock()
        updateResumePersistenceTicker()
        scheduleUpcomingPrefetch()
    }

    fun playAdjacent(direction: Int, autoAdvanceAtEnd: Boolean = false) {
        if (direction < 0 && currentTrack != null) {
            val mc = mediaController
            val effectiveSeconds = if (
                mc != null &&
                mc.mediaItemCount > 0 &&
                isCurrentPlaybackMediaItem(runCatching { mc.currentMediaItem }.getOrNull())
            ) {
                mc.currentPosition.coerceAtLeast(0L) / 1000.0
            } else {
                currentTime
            }
            if (effectiveSeconds >= PlaybackQueueResolver.RESTART_THRESHOLD_SECONDS) {
                seekTo(0.0)
                return
            }
        }
        val step = if (direction >= 0) {
            PlaybackQueueResolver.resolveNext(
                currentTrack = currentTrack,
                libraryTracks = tracks,
                upNextQueue = upNextQueue,
                shuffle = shuffle,
                shuffleOrderIds = shuffleOrderIds,
                loopMode = loopMode,
                autoAdvanceAtEnd = autoAdvanceAtEnd,
                precomputedOrdered = orderedBaseTracks,
                orderedIndexById = trackIndexById
            )
        } else {
            PlaybackQueueResolver.resolvePrevious(
                currentTrack = currentTrack,
                libraryTracks = tracks,
                upNextQueue = upNextQueue,
                shuffle = shuffle,
                shuffleOrderIds = shuffleOrderIds,
                loopMode = loopMode,
                precomputedOrdered = orderedBaseTracks,
                orderedIndexById = trackIndexById
            )
        }
        upNextQueue = step.remainingUpNext
        syncQueueAvailabilityToBridge()
        if (step.track != null) {
            playTrack(step.track)
        } else if (autoAdvanceAtEnd) {
            isPlaying = false
            updateUiProgressClock()
        }
    }

    fun seekTo(seconds: Double) {
        val clamped = if (duration > 0.0) seconds.coerceIn(0.0, duration) else seconds.coerceAtLeast(0.0)
        val clampedMs = (clamped * 1000.0).toLong()
        updateCurrentTimeAndSyncThreshold(clamped)
        mediaController?.seekTo(clampedMs)
        persistActiveResumptionPosition(positionMs = clampedMs, force = true)
        scheduleUpcomingPrefetch()
    }

    // MARK: - Lifecycle-Safe In-App Video ExoPlayer & Safe External Handoff

    fun openVideoInApp(video: TrackSummary) {
        if (!isAuthenticated) return
        val hadIncompleteAudioPrep = activePlaybackJob != null || retryRecoveryJob != null || loadingTrackId != null
        cancelPlaybackWorkForUserPause()
        activeInAppVideoJob?.cancel()
        activeInAppVideoJob = null
        lastInAppVideoJob = null
        if (hadIncompleteAudioPrep) {
            playbackGeneration += 1
            clearPendingMediaItem(revokePendingToken = true)
        }
        inAppVideoGeneration += 1
        clearInAppVideoBusyLabelIfOwned()
        externalVideoGeneration += 1
        clearExternalVideoBusyLabelIfOwned()
        sidecarJob?.cancel()
        sidecarJob = null
        lastExternalVideoJob?.cancel()
        lastExternalVideoJob = null
        pendingExternalVideoAction = null
        val vidGen = inAppVideoGeneration
        val expectedAccount = activeAccountKey
        recoveryAttempts = 0
        scheduledPrefetchJob?.cancel()
        scheduledPrefetchJob = null
        activePrefetchJob?.cancel()
        activePrefetchJob = null
        prefetchingTrackId = null
        mediaController?.pause()
        isPlaying = false
        activeVideoSourceToken?.let { token ->
            activeVideoSourceToken = null
            streamServer?.revokeSource(token)
        }
        videoPlayer?.let { vp ->
            runCatching {
                vp.stop()
                vp.clearMediaItems()
            }
        }
        isVideoPlaying = false
        updateUiProgressClock()

        var selfVideoJob: Job? = null
        val videoJob = scope.launch {
            if (!isActive || vidGen != inAppVideoGeneration || !isAuthenticated || activeAccountKey != expectedAccount) {
                return@launch
            }
            val assignedBusy = "准备视频播放 ${video.name}..."
            inAppVideoBusyLabel = assignedBusy
            busyLabel = assignedBusy
            try {
                val cm = cacheManager
                val cached = withContext(ioDispatcher) {
                    cm?.existingCachedFile(video.id, expectedSizeBytes = video.sizeBytes.takeIf { it > 0L })
                }
                if (!isActive || vidGen != inAppVideoGeneration || !isAuthenticated || activeAccountKey != expectedAccount) return@launch
                var registeredToken: String? = null
                val resolvedPlayUrl = if (cached != null && cm === cacheManager) {
                    Uri.fromFile(cached)?.toString() ?: cached.toURI().toString()
                } else {
                    val remoteUrl = cloudClient.resolveDownloadUrl(video.id)
                    if (!isActive || vidGen != inAppVideoGeneration || !isAuthenticated || activeAccountKey != expectedAccount) return@launch
                    val acct = activeAccountKey
                    val currentCm = cacheManager
                    val server = streamServer
                    if (server != null && currentCm != null && acct != null && acct == expectedAccount) {
                        val dest = withContext(ioDispatcher) { currentCm.cacheFile(video.id, video.name) }
                        if (!isActive || vidGen != inAppVideoGeneration || !isAuthenticated || activeAccountKey != expectedAccount || cacheManager !== currentCm) return@launch
                        val reg = StreamSourceRegistration(
                            accountHash = Cloud189Protocol.accountBucketHash(acct),
                            trackId = video.id,
                            remoteUrl = remoteUrl,
                            cacheDestination = dest,
                            expectedSize = video.sizeBytes,
                            fileName = video.name,
                            cacheLimitBytes = committedSettings.cacheLimitBytes,
                            cacheThreads = committedSettings.cacheThreads
                        )
                        registeredToken = reg.token
                        server.registerInProcessSource(reg, cacheManager = currentCm)
                    } else {
                        remoteUrl
                    }
                }
                if (!isActive || vidGen != inAppVideoGeneration || !isAuthenticated || activeAccountKey != expectedAccount) {
                    registeredToken?.let { streamServer?.revokeSource(it) }
                    return@launch
                }
                val priorVideoToken = activeVideoSourceToken
                activeVideoSourceToken = registeredToken
                if (priorVideoToken != null && priorVideoToken != registeredToken) {
                    streamServer?.revokeSource(priorVideoToken)
                }
                activeVideoTrack = video
                activeVideoTitle = video.name
                activeVideoUrl = resolvedPlayUrl
                prepareRuntimeVideoPlayer(resolvedPlayUrl)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (vidGen == inAppVideoGeneration && isAuthenticated && activeAccountKey == expectedAccount) {
                    val detail = e.message?.takeIf { it.isNotBlank() } ?: CloudTuneDiagLog.classifyThrowableReason(e)
                    setStatus(detail, StatusKind.ERROR)
                }
            } finally {
                if (selfVideoJob != null && activeInAppVideoJob === selfVideoJob) {
                    activeInAppVideoJob = null
                }
                if (vidGen == inAppVideoGeneration) {
                    if (inAppVideoBusyLabel == assignedBusy) {
                        inAppVideoBusyLabel = null
                    }
                    if (busyLabel == assignedBusy) {
                        busyLabel = null
                    }
                }
            }
        }
        if (vidGen == inAppVideoGeneration) {
            lastInAppVideoJob = videoJob
        }
        if (!videoJob.isCompleted) {
            selfVideoJob = videoJob
            activeInAppVideoJob = videoJob
        }
    }

    internal fun acquireInProcessStreamLease(
        accountHash: String,
        token: String
    ): LocalStreamServer.InProcessStreamLease? {
        val acct = activeAccountKey ?: return null
        if (!isAuthenticated || Cloud189Protocol.accountBucketHash(acct) != accountHash) return null
        return streamServer?.acquireInProcessLease(accountHash, token)
    }

    internal fun resolveInProcessStream(
        accountHash: String,
        token: String
    ): Triple<StreamSourceRegistration, CacheManager, MediaCacheSession>? {
        val acct = activeAccountKey ?: return null
        if (!isAuthenticated || Cloud189Protocol.accountBucketHash(acct) != accountHash) return null
        return streamServer?.resolveInProcessSource(accountHash, token)
    }

    @OptIn(UnstableApi::class)
    fun createMediaSourceFactory(context: Context): DefaultMediaSourceFactory =
        DefaultMediaSourceFactory(CloudTuneMediaDataSourceFactory(context.applicationContext, this))
            .setLoadErrorHandlingPolicy(CloudTuneLoadErrorHandlingPolicy())

    fun resolvedPipAspectRatio(): android.util.Rational {
        val rawW = videoWidth.takeIf { it > 0 } ?: videoPlayer?.videoSize?.width?.takeIf { it > 0 } ?: 16
        val rawH = videoHeight.takeIf { it > 0 } ?: videoPlayer?.videoSize?.height?.takeIf { it > 0 } ?: 9
        val ratio = rawW.toDouble() / rawH.toDouble()
        return when {
            !ratio.isFinite() || ratio <= 0.0 -> android.util.Rational(16, 9)
            ratio < 100.0 / 239.0 -> android.util.Rational(100, 239)
            ratio > 239.0 / 100.0 -> android.util.Rational(239, 100)
            else -> android.util.Rational(rawW, rawH)
        }
    }

    fun toggleVideoPlayback() {
        val p = videoPlayer ?: return
        val active = p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING
        if (p.playWhenReady && active) {
            p.pause()
        } else {
            videoError = null
            // A failed player sits in STATE_IDLE and ignores play() until it is prepared again; prepare() keeps the position.
            if (p.playbackState == Player.STATE_IDLE) p.prepare()
            if (p.playbackState == Player.STATE_ENDED) p.seekTo(0L)
            p.play()
        }
    }

    @OptIn(UnstableApi::class)
    private fun prepareRuntimeVideoPlayer(playUrl: String) {
        videoWidth = 0
        videoHeight = 0
        videoError = null
        isVideoBuffering = false
        if (!enableLiveLoops) {
            isVideoPlaying = true
            videoPlayWhenReady = true
            return
        }
        val ctx = appCtx ?: return
        val player = videoPlayer ?: run {
            val videoAttrs = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build()
            ExoPlayer.Builder(ctx, CloudTuneRenderersFactory(ctx))
                .setMediaSourceFactory(createMediaSourceFactory(ctx))
                .setAudioAttributes(videoAttrs, true)
                .setHandleAudioBecomingNoisy(true)
                .build()
                .also { created ->
                    created.addListener(object : Player.Listener {
                        override fun onIsPlayingChanged(playing: Boolean) {
                            isVideoPlaying = playing
                        }

                        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                            videoPlayWhenReady = playWhenReady
                        }

                        override fun onPlaybackStateChanged(playbackState: Int) {
                            isVideoBuffering = playbackState == Player.STATE_BUFFERING
                        }

                        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                            if (videoSize.width > 0 && videoSize.height > 0) {
                                val pixelRatio = if (videoSize.pixelWidthHeightRatio > 0f && videoSize.pixelWidthHeightRatio.isFinite()) {
                                    videoSize.pixelWidthHeightRatio
                                } else {
                                    1f
                                }
                                videoWidth = (videoSize.width * pixelRatio).toInt().coerceAtLeast(1)
                                videoHeight = videoSize.height
                            }
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            isVideoPlaying = false
                            videoError = "视频播放失败：${error.localizedMessage ?: error.errorCodeName}"
                        }
                    })
                    videoPlayer = created
                }
        }
        player.setMediaItem(MediaItem.fromUri(playUrl))
        player.prepare()
        player.playWhenReady = true
        isVideoPlaying = true
    }

    private fun clearInAppVideoBusyLabelIfOwned() {
        val priorBusy = inAppVideoBusyLabel
        inAppVideoBusyLabel = null
        if (priorBusy != null && busyLabel == priorBusy) {
            busyLabel = null
        }
    }

    private fun clearExternalVideoBusyLabelIfOwned() {
        val priorBusy = externalVideoBusyLabel
        externalVideoBusyLabel = null
        if (priorBusy != null && busyLabel == priorBusy) {
            busyLabel = null
        }
    }

    fun closeVideoPlayer() {
        inAppVideoGeneration += 1
        activeInAppVideoJob?.cancel()
        activeInAppVideoJob = null
        lastInAppVideoJob = null
        clearInAppVideoBusyLabelIfOwned()
        isVideoPlaying = false
        videoPlayWhenReady = false
        isVideoBuffering = false
        videoError = null
        videoWidth = 0
        videoHeight = 0
        activeVideoUrl = null
        activeVideoTitle = null
        activeVideoTrack = null
        activeVideoSourceToken?.let { token ->
            activeVideoSourceToken = null
            streamServer?.revokeSource(token)
        }
        videoPlayer?.let { p ->
            runCatching {
                p.stop()
                p.release()
            }
        }
        videoPlayer = null
    }

    fun saveQrToGallery(context: Context) {
        val bmp = qrBitmap ?: return
        val targetCtx = context.applicationContext
        scope.launch {
            val ok = withContext(ioDispatcher) {
                QrCodeHelper.saveQrBitmapToGallery(targetCtx, bmp)
            }
            if (ok) {
                setStatus("二维码已保存到系统相册", StatusKind.INFO)
            } else {
                setStatus("保存二维码失败", StatusKind.ERROR)
            }
        }
    }

    fun openVideoExternally(context: Context, video: TrackSummary) {
        if (!isAuthenticated) return
        externalVideoGeneration += 1
        clearExternalVideoBusyLabelIfOwned()
        val extGen = externalVideoGeneration
        val expectedAccount = activeAccountKey
        val appContextRef = context.applicationContext ?: context
        lastExternalVideoJob?.cancel()
        lastExternalVideoJob = scope.launch {
            if (!isActive || extGen != externalVideoGeneration || !isAuthenticated || activeAccountKey != expectedAccount) {
                return@launch
            }
            val assignedBusy = "准备外部播放《${video.name}》..."
            externalVideoBusyLabel = assignedBusy
            busyLabel = assignedBusy
            var uncommittedToken: String? = null
            var uncommittedServer: LocalStreamServer? = null
            try {
                val capturedCm = cacheManager
                val cached = withContext(ioDispatcher) {
                    capturedCm?.existingCachedFile(video.id, expectedSizeBytes = video.sizeBytes.takeIf { it > 0L })
                }
                if (extGen != externalVideoGeneration || !isAuthenticated || activeAccountKey != expectedAccount) {
                    return@launch
                }
                if (cached != null && capturedCm === cacheManager) {
                    launchFileProviderVideoIntent(appContextRef, cached, video.name)
                    return@launch
                }
                val remoteUrl = cloudClient.resolveDownloadUrl(video.id)
                if (extGen != externalVideoGeneration || !isAuthenticated || activeAccountKey != expectedAccount) {
                    return@launch
                }
                val cm = cacheManager
                val acct = activeAccountKey
                val server = streamServer
                val loopbackUrl: String? = if (server != null && cm != null && acct != null && acct == expectedAccount) {
                    val dest = withContext(ioDispatcher) { cm.cacheFile(video.id, video.name) }
                    if (!isActive || extGen != externalVideoGeneration || !isAuthenticated || activeAccountKey != expectedAccount || cacheManager !== cm) {
                        return@launch
                    }
                    val reg = StreamSourceRegistration(
                        accountHash = Cloud189Protocol.accountBucketHash(acct),
                        trackId = video.id,
                        remoteUrl = remoteUrl,
                        cacheDestination = dest,
                        expectedSize = video.sizeBytes,
                        fileName = video.name,
                        cacheLimitBytes = committedSettings.cacheLimitBytes,
                        cacheThreads = committedSettings.cacheThreads
                    )
                    uncommittedToken = reg.token
                    uncommittedServer = server
                    withContext(ioDispatcher) {
                        server.registerSource(reg, cacheManager = cm)
                    }
                } else null
                if (!isActive || extGen != externalVideoGeneration || !isAuthenticated || activeAccountKey != expectedAccount || streamServer !== server) {
                    return@launch
                }
                val priorExternalToken = activeExternalVideoSourceToken
                val committedToken = uncommittedToken
                activeExternalVideoSourceToken = committedToken
                uncommittedToken = null
                if (priorExternalToken != null && priorExternalToken != committedToken) {
                    server?.revokeSource(priorExternalToken)
                }
                pendingExternalVideoAction = PendingExternalVideoAction(video, loopbackUrl)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (extGen == externalVideoGeneration && isAuthenticated && activeAccountKey == expectedAccount) {
                    val detail = e.message?.takeIf { it.isNotBlank() } ?: CloudTuneDiagLog.classifyThrowableReason(e)
                    setStatus("准备外部播放失败：$detail", StatusKind.ERROR)
                }
            } finally {
                uncommittedToken?.let { token ->
                    uncommittedToken = null
                    uncommittedServer?.revokeSource(token)
                }
                if (extGen == externalVideoGeneration) {
                    if (externalVideoBusyLabel == assignedBusy) {
                        externalVideoBusyLabel = null
                    }
                    if (busyLabel == assignedBusy) {
                        busyLabel = null
                    }
                }
            }
        }
    }

    fun downloadVideoAndOpenExternally(context: Context, video: TrackSummary) {
        if (!isAuthenticated) return
        val cm = cacheManager ?: return
        val acct = activeAccountKey ?: return
        externalVideoGeneration += 1
        clearExternalVideoBusyLabelIfOwned()
        val extGen = externalVideoGeneration
        pendingExternalVideoAction = null
        val appContextRef = context.applicationContext ?: context
        lastExternalVideoJob?.cancel()
        lastExternalVideoJob = scope.launch {
            if (!isActive || extGen != externalVideoGeneration || !isAuthenticated || activeAccountKey != acct || cacheManager !== cm) {
                return@launch
            }
            val assignedBusy = "正在缓存视频《${video.name}》..."
            externalVideoBusyLabel = assignedBusy
            busyLabel = assignedBusy
            try {
                if (video.sizeBytes > 0L) {
                    val usableBytes = withContext(ioDispatcher) { cm.cacheDir.usableSpace }
                    val safetyReserve = 64L * 1024L * 1024L
                    if (usableBytes > 0L && usableBytes < (video.sizeBytes + safetyReserve)) {
                        setStatus("可用存储空间不足，无法下载完整视频文件。", StatusKind.ERROR)
                        return@launch
                    }
                }
                val accountHash = Cloud189Protocol.accountBucketHash(acct)
                val isOversizedForMusicQuota = committedSettings.cacheLimitBytes > 0L &&
                    video.sizeBytes > (committedSettings.cacheLimitBytes / 2L)
                val localFile = if (isOversizedForMusicQuota) {
                    val extDir = withContext(ioDispatcher) {
                        File(cm.cacheDir, ".external-video").apply {
                            deleteRecursively()
                            mkdirs()
                        }
                    }
                    val standaloneDest = File(extDir, "${video.id}-${Cloud189Protocol.sanitizeFileName(video.name)}")
                    transferEngine.downloadTrackToStandaloneFile(
                        track = video,
                        destinationFile = standaloneDest,
                        parallelThreads = committedSettings.downloadThreads,
                        accountHash = accountHash
                    )
                } else {
                    transferEngine.downloadTrackToCache(
                        track = video,
                        cacheManager = cm,
                        parallelThreads = committedSettings.downloadThreads,
                        cacheLimitBytes = committedSettings.cacheLimitBytes,
                        kind = "playback",
                        accountHash = accountHash
                    )
                }
                if (extGen != externalVideoGeneration || !isAuthenticated || activeAccountKey != acct || cacheManager !== cm) {
                    return@launch
                }
                val usage = withContext(ioDispatcher) { cm.usageBytes() }
                if (extGen != externalVideoGeneration || !isAuthenticated || activeAccountKey != acct || cacheManager !== cm) {
                    return@launch
                }
                cacheUsageBytes = usage
                launchFileProviderVideoIntent(appContextRef, localFile, video.name)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (extGen == externalVideoGeneration && isAuthenticated && activeAccountKey == acct) {
                    val detail = e.message?.takeIf { it.isNotBlank() } ?: CloudTuneDiagLog.classifyThrowableReason(e)
                    setStatus("缓存视频失败：$detail", StatusKind.ERROR)
                }
            } finally {
                if (extGen == externalVideoGeneration) {
                    if (externalVideoBusyLabel == assignedBusy) {
                        externalVideoBusyLabel = null
                    }
                    if (busyLabel == assignedBusy) {
                        busyLabel = null
                    }
                }
            }
        }
    }

    fun launchLoopbackStreamInVideoApp(context: Context, action: PendingExternalVideoAction) {
        pendingExternalVideoAction = null
        val streamUrl = action.streamUrl ?: return
        val uri = Uri.parse(streamUrl)
        if (uri?.host != "127.0.0.1") return
        val mime = Cloud189Protocol.guessMimeType(action.video.name)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(intent, "选择本地视频播放器").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(chooser)
        }.onFailure { err ->
            setStatus("未能唤起外部视频播放器：${err.message}", StatusKind.ERROR)
        }
    }

    private fun launchFileProviderVideoIntent(context: Context, localFile: File, fileName: String) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", localFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, Cloud189Protocol.guessMimeType(fileName))
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(intent, "选择本地视频播放器").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(chooser)
    }

    fun onSafTreeSelected(
        context: Context,
        treeUri: Uri,
        onSaved: ((String) -> Unit)? = null
    ) {
        if (!isAuthenticated) return
        val expectedAccount = activeAccountKey ?: return
        val appContextRef = context.applicationContext ?: context
        val treeUriString = treeUri.toString()
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { appContextRef.contentResolver.takePersistableUriPermission(treeUri, flags) }
        val fallbackName = treeUri.lastPathSegment ?: "已选文件夹"
        scope.launch {
            if (!isAuthenticated || activeAccountKey != expectedAccount) return@launch
            val resolvedName = withContext(ioDispatcher) {
                runCatching { SafExporter.persistTreePermission(appContextRef, treeUri) }.getOrDefault(fallbackName)
            }
            if (!isAuthenticated || activeAccountKey != expectedAccount) return@launch
            val ok = mutateAccountSettings(
                expectedAccount = expectedAccount,
                successMessage = "导出目录已设为 $resolvedName"
            ) { prev ->
                prev.copy(
                    exportTreeUri = treeUriString,
                    exportFolderDisplayName = resolvedName
                )
            }
            if (ok && isAuthenticated && activeAccountKey == expectedAccount) {
                onSaved?.invoke(treeUriString)
            }
        }
    }

    private fun buildSafStagedExporter(
        appContextRef: Context,
        accountKey: String,
        explicitTreeUri: String?,
        fallbackTreeUri: String?
    ): StagedFileExporter = StagedFileExporter { stagedFile, relativeSubpath, _, exportTreeUri ->
        val effectiveTreeUri = explicitTreeUri
            ?: exportTreeUri?.takeIf { it.isNotBlank() }
            ?: accountStore.loadSettingsOrNull(accountKey)?.exportTreeUri
            ?: fallbackTreeUri
        SafExporter.exportToSafTree(
            context = appContextRef,
            treeUriString = effectiveTreeUri,
            stagedFile = stagedFile,
            relativeSubpath = relativeSubpath,
            mimeType = Cloud189Protocol.guessMimeType(relativeSubpath)
        )
    }

    fun enqueueDownload(
        context: Context,
        track: TrackSummary,
        treeUriString: String? = null
    ) {
        val appContextRef = context.applicationContext ?: context
        val acct = activeAccountKey ?: return
        val explicitTreeUri = treeUriString?.takeIf { it.isNotBlank() }
        val fallbackTreeUri = committedSettings.exportTreeUri
        val pinnedTreeUri = explicitTreeUri ?: fallbackTreeUri?.takeIf { it.isNotBlank() }
        enqueueDownloadWithExporter(
            track = track,
            expectedAccount = acct,
            exportTreeUri = pinnedTreeUri,
            exporter = buildSafStagedExporter(appContextRef, acct, explicitTreeUri, fallbackTreeUri)
        )
    }

    internal fun enqueueDownloadWithExporter(
        track: TrackSummary,
        expectedAccount: String? = activeAccountKey,
        exportTreeUri: String? = null,
        exporter: StagedFileExporter
    ) {
        val acct = expectedAccount ?: return
        val expectedEpoch = authEpoch
        val threads = committedSettings.downloadThreads
        val inMemoryTreeUri = committedSettings.exportTreeUri
        scope.launch {
            if (authEpoch != expectedEpoch || !isAuthenticated || activeAccountKey != acct) return@launch
            val (taskId, snap) = withContext(ioDispatcher) {
                val paths = accountStore.paths(acct)
                val resolvedTreeUri = exportTreeUri?.takeIf { it.isNotBlank() }
                    ?: accountStore.loadSettingsOrNull(acct)?.exportTreeUri?.takeIf { it.isNotBlank() }
                    ?: inMemoryTreeUri?.takeIf { it.isNotBlank() }
                val id = transferEngine.enqueueExportDownload(
                    accountId = acct,
                    track = track,
                    relativeSubpath = track.name,
                    parallelThreads = threads,
                    stagingRootDir = paths.stagingDir,
                    manifestsFile = paths.transfersFile,
                    exportTreeUri = resolvedTreeUri,
                    exporter = exporter
                )
                id to transferEngine.snapshot()
            }
            if (authEpoch == expectedEpoch && isAuthenticated && activeAccountKey == acct) {
                transferSnapshot = snap
                setStatus("已添加下载任务 $taskId", StatusKind.INFO)
            }
        }
    }

    fun enqueueCurrentFolderDownload(
        context: Context,
        pane: BrowserPaneState = cloudBrowser,
        treeUriString: String? = null
    ) {
        val appContextRef = context.applicationContext ?: context
        val acct = activeAccountKey ?: return
        val explicitTreeUri = treeUriString?.takeIf { it.isNotBlank() }
        val fallbackTreeUri = committedSettings.exportTreeUri
        val pinnedTreeUri = explicitTreeUri ?: fallbackTreeUri?.takeIf { it.isNotBlank() }
        enqueueCurrentFolderDownloadWithExporter(
            pane = pane,
            expectedAccount = acct,
            exportTreeUri = pinnedTreeUri,
            exporter = buildSafStagedExporter(appContextRef, acct, explicitTreeUri, fallbackTreeUri)
        )
    }

    internal fun enqueueCurrentFolderDownloadWithExporter(
        pane: BrowserPaneState = cloudBrowser,
        expectedAccount: String? = activeAccountKey,
        exportTreeUri: String? = null,
        exporter: StagedFileExporter
    ) {
        val b = pane.payload ?: return
        val acct = expectedAccount ?: return
        val threads = committedSettings.downloadThreads
        val inMemoryTreeUri = committedSettings.exportTreeUri
        val nonRootCrumbs = pane.breadcrumbs.filter { it.id != null && it.id != Cloud189Constants.ROOT_FOLDER_ID }
        val crumbPath = if (!b.isRoot && nonRootCrumbs.lastOrNull()?.id == b.currentFolderId) {
            nonRootCrumbs.map { it.name }.filter { it.isNotEmpty() }.joinToString("/").takeIf { it.isNotEmpty() }
        } else null
        val rootExportFolder = crumbPath ?: b.currentFolderName
        val expectedEpoch: Int
        val myBusyToken: Int
        synchronized(bootstrapLock) {
            expectedEpoch = authEpoch
            operationBusyToken += 1
            myBusyToken = operationBusyToken
        }

        scope.launch {
            val assignedBusy = "扫描文件夹 ${b.currentFolderName}..."
            busyLabel = assignedBusy
            try {
                val allFiles = cloudClient.scanAllFiles(b.currentFolderId, rootExportFolder)
                if (authEpoch != expectedEpoch || !isAuthenticated || activeAccountKey != acct) return@launch
                val batchItems = allFiles.map { item ->
                    val rel = if (item.folderPath.startsWith(rootExportFolder)) {
                        "${item.folderPath}/${item.name}"
                    } else {
                        "$rootExportFolder/${item.name}"
                    }
                    ExportDownloadItem(track = item, relativeSubpath = rel)
                }
                val snap = withContext(ioDispatcher) {
                    if (authEpoch != expectedEpoch || !isAuthenticated || activeAccountKey != acct) {
                        return@withContext transferEngine.snapshot()
                    }
                    val paths = accountStore.paths(acct)
                    val resolvedTreeUri = exportTreeUri?.takeIf { it.isNotBlank() }
                        ?: accountStore.loadSettingsOrNull(acct)?.exportTreeUri?.takeIf { it.isNotBlank() }
                        ?: inMemoryTreeUri?.takeIf { it.isNotBlank() }
                    transferEngine.enqueueExportDownloads(
                        accountId = acct,
                        items = batchItems,
                        parallelThreads = threads,
                        stagingRootDir = paths.stagingDir,
                        manifestsFile = paths.transfersFile,
                        exportTreeUri = resolvedTreeUri,
                        exporter = exporter
                    )
                    transferEngine.snapshot()
                }
                if (authEpoch == expectedEpoch && isAuthenticated && activeAccountKey == acct) {
                    transferSnapshot = snap
                    setStatus("目录下载已入队（共 ${batchItems.size} 个文件）", StatusKind.INFO)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (authEpoch == expectedEpoch && isAuthenticated && activeAccountKey == acct) {
                    setStatus(e.message, StatusKind.ERROR)
                }
            } finally {
                if (operationBusyToken == myBusyToken && busyLabel == assignedBusy) {
                    busyLabel = null
                }
            }
        }
    }

    fun pauseTransfer(id: String) {
        if (!isAuthenticated) return
        val acct = activeAccountKey ?: return
        scope.launch {
            try {
                val snap = withContext(ioDispatcher) {
                    transferEngine.pauseTransfer(id, accountStore.paths(acct).transfersFile)
                    transferEngine.snapshot()
                }
                if (isAuthenticated && activeAccountKey == acct) {
                    transferSnapshot = snap
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (isAuthenticated && activeAccountKey == acct) {
                    setStatus("暂停传输失败：${err.message ?: "磁盘写入异常"}", StatusKind.ERROR)
                }
            }
        }
    }

    fun resumeTransfer(
        context: Context,
        id: String,
        treeUriString: String? = null
    ) {
        if (!isAuthenticated) return
        val appContextRef = context.applicationContext ?: context
        val acct = activeAccountKey ?: return
        val explicitTreeUri = treeUriString?.takeIf { it.isNotBlank() }
        val fallbackTreeUri = committedSettings.exportTreeUri
        val safExporter = buildSafStagedExporter(appContextRef, acct, explicitTreeUri, fallbackTreeUri)
        scope.launch {
            try {
                val snap = withContext(ioDispatcher) {
                    val paths = accountStore.paths(acct)
                    transferEngine.resumeTransfer(
                        id = id,
                        stagingRootDir = paths.stagingDir,
                        manifestsFile = paths.transfersFile,
                        updatedExportTreeUri = explicitTreeUri,
                        exporter = safExporter
                    )
                    transferEngine.snapshot()
                }
                if (isAuthenticated && activeAccountKey == acct) {
                    transferSnapshot = snap
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (isAuthenticated && activeAccountKey == acct) {
                    setStatus("恢复传输失败：${err.message ?: "磁盘写入异常"}", StatusKind.ERROR)
                }
            }
        }
    }

    fun deleteTransfer(id: String) {
        if (!isAuthenticated) return
        val acct = activeAccountKey ?: return
        scope.launch {
            try {
                val snap = withContext(ioDispatcher) {
                    val paths = accountStore.paths(acct)
                    transferEngine.deleteTransfer(id, paths.stagingDir, paths.transfersFile)
                    transferEngine.snapshot()
                }
                if (isAuthenticated && activeAccountKey == acct) {
                    transferSnapshot = snap
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (isAuthenticated && activeAccountKey == acct) {
                    setStatus("删除传输任务失败：${err.message ?: "磁盘写入异常"}", StatusKind.ERROR)
                }
            }
        }
    }

    // MARK: - Event-Driven Transfer Push, Foreground UI Clock & One-Shot Prefetch Scheduler

    private fun handleTransferActivityChange(snapshot: TransferSnapshotPayload, hasActive: Boolean) {
        scope.launch {
            transferSnapshot = snapshot
            if (!hasActive) {
                cacheManager?.let { cm ->
                    val bytes = withContext(ioDispatcher) { cm.usageBytes() }
                    if (cm === cacheManager) {
                        cacheUsageBytes = bytes
                    }
                }
            }
        }
    }

    private fun updateUiProgressClock() {
        val shouldRun = enableLiveLoops &&
            attachedUiCount > 0 &&
            isUiForegroundVisible &&
            isPlaying &&
            mediaController != null
        if (!shouldRun) {
            uiProgressClockJob?.cancel()
            uiProgressClockJob = null
            return
        }
        if (uiProgressClockJob?.isActive == true) return
        uiProgressClockJob = scope.launch {
            while (isActive && attachedUiCount > 0 && isUiForegroundVisible && isPlaying) {
                // The previous track stays on the player until a switch completes; its position belongs to that track.
                mediaController?.takeIf { isCurrentPlaybackMediaItem(it.currentMediaItem) }?.let { mc ->
                    if (mc.duration > 0L) {
                        duration = mc.duration / 1000.0
                    }
                    val posMs = mc.currentPosition.coerceAtLeast(0L)
                    maybeConfirmStablePlayback(posMs, mc.isPlaying)
                    updateCurrentTimeAndSyncThreshold(posMs / 1000.0)
                    persistActiveResumptionFromPlayer(mc, force = false)
                }
                delay(150L)
            }
            uiProgressClockJob = null
        }
    }

    /**
     * Background-safe throttled resumption position ticker: stays active while playback runs
     * in `PlaybackService` even when the Activity is backgrounded or screen-off, and stops
     * immediately when playback pauses, stops, or tears down.
     */
    private fun updateResumePersistenceTicker() {
        val activePlayer = boundRawServicePlayer?.takeIf { runCatching { it.isPlaying }.getOrDefault(false) }
            ?: mediaController?.takeIf { runCatching { it.isPlaying }.getOrDefault(false) }
        val shouldRun = enableLiveLoops && activePlayer != null && currentTrack != null
        if (!shouldRun) {
            resumePersistTickerJob?.cancel()
            resumePersistTickerJob = null
            return
        }
        if (resumePersistTickerJob?.isActive == true) return
        var selfTickerJob: Job? = null
        val launched = scope.launch {
            try {
                while (isActive) {
                    val intervalMs = resumePersistIntervalMs.coerceAtLeast(20L)
                    delay(intervalMs)
                    val player = boundRawServicePlayer?.takeIf { runCatching { it.isPlaying }.getOrDefault(false) }
                        ?: mediaController?.takeIf { runCatching { it.isPlaying }.getOrDefault(false) }
                        ?: break
                    if (!isPlayerReadyForResumptionSnapshot(player)) continue
                    val track = currentTrack ?: break
                    val posMs = runCatching { player.currentPosition }.getOrNull()?.coerceAtLeast(0L) ?: continue
                    persistResumptionPoint(track, posMs)
                }
            } finally {
                if (selfTickerJob != null && resumePersistTickerJob === selfTickerJob) {
                    resumePersistTickerJob = null
                }
            }
        }
        if (!launched.isCompleted) {
            selfTickerJob = launched
            resumePersistTickerJob = launched
        }
    }

    /**
     * Zero-polling lockscreen-safe next-track prefetch scheduler:
     * - `DOWNLOAD_FIRST`: triggers immediately upon playback start.
     * - `STREAM_CACHE`: schedules a single one-shot timer for `remainingMs - 30_000L` based on `Player` state/seek.
     */
    private fun scheduleUpcomingPrefetch() {
        scheduledPrefetchJob?.cancel()
        scheduledPrefetchJob = null
        if (!enableLiveLoops || !isAuthenticated || loopMode == LoopMode.ONE || currentTrack == null) return
        if (activePlaybackJob != null || retryRecoveryJob != null || loadingTrackId != null) return

        val mc = mediaController
        if (mc != null) {
            if (!isCurrentPlaybackMediaItem(mc.currentMediaItem) ||
                mc.playbackState != Player.STATE_READY ||
                !mc.isPlaying
            ) {
                return
            }
        } else if (!isPlaying) {
            return
        }

        if (committedSettings.playbackMode == PlaybackMode.DOWNLOAD_FIRST) {
            triggerUpcomingPrefetchNow()
            return
        }

        val durMs = mc?.duration?.takeIf { it > 0L } ?: (duration * 1000.0).toLong()
        val posMs = mc?.currentPosition?.coerceAtLeast(0L) ?: (currentTime * 1000.0).toLong()
        if (durMs <= 0L) return

        val remainingMs = (durMs - posMs).coerceAtLeast(0L)
        if (remainingMs <= 30_000L) {
            triggerUpcomingPrefetchNow()
        } else {
            val waitMs = remainingMs - 30_000L
            val gen = playbackGeneration
            scheduledPrefetchJob = scope.launch {
                delay(waitMs)
                if (
                    isActive &&
                    isAuthenticated &&
                    gen == playbackGeneration &&
                    activePlaybackJob == null &&
                    retryRecoveryJob == null &&
                    loadingTrackId == null
                ) {
                    val activeMc = mediaController
                    val readyToPrefetch = if (activeMc != null) {
                        isCurrentPlaybackMediaItem(activeMc.currentMediaItem, expectedGen = gen) &&
                            activeMc.playbackState == Player.STATE_READY &&
                            activeMc.isPlaying
                    } else {
                        isPlaying
                    }
                    if (readyToPrefetch) {
                        triggerUpcomingPrefetchNow()
                    }
                }
            }
        }
    }

    private fun triggerUpcomingPrefetchNow() {
        val cm = cacheManager ?: return
        val expectedAcct = activeAccountKey ?: return
        if (!isAuthenticated || loopMode == LoopMode.ONE || currentTrack == null) return
        if (activePlaybackJob != null || retryRecoveryJob != null || loadingTrackId != null) return
        val next = PlaybackQueueResolver.peekPrefetchCandidate(
            currentTrack = currentTrack,
            libraryTracks = tracks,
            upNextQueue = upNextQueue,
            shuffle = shuffle,
            shuffleOrderIds = shuffleOrderIds,
            loopMode = loopMode,
            precomputedOrdered = orderedBaseTracks,
            orderedIndexById = trackIndexById
        ) ?: return
        if (next.id == prefetchedTrackId || next.id == prefetchingTrackId) return
        activePrefetchJob?.cancel()
        activePrefetchJob = null

        val expectedEpoch = authEpoch
        val expectedPlayGen = playbackGeneration
        prefetchingTrackId = next.id
        val activeId = currentTrackId.orEmpty()
        val accountHash = Cloud189Protocol.accountBucketHash(expectedAcct)
        var selfPrefetchJob: Job? = null
        val launchedJob = scope.launch {
            try {
                val alreadyCached = withContext(ioDispatcher) {
                    if (isAuthenticated && authEpoch == expectedEpoch && activeAccountKey == expectedAcct && cacheManager === cm) {
                        cm.setProtectedTrackIds(setOf(activeId, next.id))
                        cm.existingCachedFile(next.id, expectedSizeBytes = next.sizeBytes.takeIf { it > 0L }) != null
                    } else {
                        false
                    }
                }
                if (!isActive || !isAuthenticated || authEpoch != expectedEpoch || playbackGeneration != expectedPlayGen || activeAccountKey != expectedAcct || cacheManager !== cm) {
                    return@launch
                }
                if (alreadyCached) {
                    prefetchedTrackId = next.id
                    return@launch
                }
                var prefetchSucceeded = false
                val server = streamServer
                if (committedSettings.playbackMode == PlaybackMode.STREAM_CACHE &&
                    server != null &&
                    next.sizeBytes >= MediaCacheSession.MULTI_CONNECTION_THRESHOLD_BYTES
                ) {
                    val remoteUrl = cloudClient.resolveDownloadUrl(next.id)
                    if (!isActive || !isAuthenticated || authEpoch != expectedEpoch || playbackGeneration != expectedPlayGen || activeAccountKey != expectedAcct || cacheManager !== cm) {
                        return@launch
                    }
                    val dest = withContext(ioDispatcher) { cm.cacheFile(next.id, next.name) }
                    val reg = StreamSourceRegistration(
                        accountHash = accountHash,
                        trackId = next.id,
                        remoteUrl = remoteUrl,
                        cacheDestination = dest,
                        expectedSize = next.sizeBytes,
                        fileName = next.name,
                        cacheLimitBytes = committedSettings.cacheLimitBytes,
                        cacheThreads = committedSettings.cacheThreads
                    )
                    var prefetchSession: MediaCacheSession? = null
                    try {
                        prefetchSucceeded = withContext(ioDispatcher) {
                            val session = server.obtainOrCreateSession(reg, cm).also { prefetchSession = it }
                            val sessionOk = session.startNextTrackPrefetch()
                            sessionOk || cm.existingCachedFile(next.id, expectedSizeBytes = next.sizeBytes.takeIf { it > 0L }) != null
                        }
                    } finally {
                        prefetchSession?.let { sess ->
                            withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) {
                                sess.deactivateIfIdle()
                            }
                        }
                    }
                } else {
                    transferEngine.downloadTrackToCache(
                        track = next,
                        cacheManager = cm,
                        parallelThreads = committedSettings.cacheThreads,
                        cacheLimitBytes = committedSettings.cacheLimitBytes,
                        kind = "prefetch",
                        accountHash = accountHash
                    )
                    prefetchSucceeded = true
                }
                if (prefetchSucceeded && isActive && isAuthenticated && authEpoch == expectedEpoch && playbackGeneration == expectedPlayGen && activeAccountKey == expectedAcct && cacheManager === cm) {
                    prefetchedTrackId = next.id
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Best-effort background prefetch
            } finally {
                if (prefetchingTrackId == next.id) {
                    prefetchingTrackId = null
                }
                if (selfPrefetchJob != null && activePrefetchJob === selfPrefetchJob) {
                    activePrefetchJob = null
                }
            }
        }
        if (!launchedJob.isCompleted) {
            selfPrefetchJob = launchedJob
            activePrefetchJob = launchedJob
        }
    }

    private fun extractEventOrigin(item: MediaItem?): PlaybackEventOrigin? {
        if (item == null) return null
        val gen = item.mediaMetadata.extras?.getInt(EXTRA_PLAYBACK_GENERATION, -1) ?: -1
        return PlaybackEventOrigin(mediaId = item.mediaId, generation = gen)
    }

    private fun isPermanentThrowableCause(err: Throwable?, httpStatus: Int?): Boolean {
        if (httpStatus != null && httpStatus in PERMANENT_FAIL_FAST_HTTP_STATUS_CODES) return true
        if (RecoveryRetryPolicy.isTerminalNonRetryableError(err)) return true
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is HttpDataSource.CleartextNotPermittedException) {
                return true
            }
            if (cur is DataSourceException && cur.reason == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE) {
                return true
            }
            val next = cur.cause
            if (next === cur) break
            cur = next
            depth += 1
        }
        return false
    }

    private fun maybeConfirmStablePlayback(currentPosMs: Long, isCurrentlyPlaying: Boolean) {
        if (!isCurrentlyPlaying || hasConfirmedStablePlaybackInGen) return
        if (playbackStartedGen != playbackGeneration || playbackStartedPosMs < 0L) return
        if (currentPosMs >= playbackStartedPosMs + 500L) {
            hasConfirmedStablePlaybackInGen = true
            recoveryAttempts = 0
            stablePlaybackConfirmJob?.cancel()
            stablePlaybackConfirmJob = null
        }
    }

    private fun scheduleStablePlaybackConfirmation(controller: Player) {
        val capturedGen = playbackGeneration
        val startPosMs = runCatching { controller.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        if (playbackStartedGen != capturedGen) {
            playbackStartedGen = capturedGen
            playbackStartedPosMs = startPosMs
            hasConfirmedStablePlaybackInGen = false
        }
        if (hasConfirmedStablePlaybackInGen) return
        stablePlaybackConfirmJob?.cancel()
        stablePlaybackConfirmJob = scope.launch {
            val windowMs = stablePlaybackConfirmWindowMs.coerceAtLeast(50L)
            delay(windowMs)
            if (!isActive || playbackGeneration != capturedGen || mediaController !== controller) return@launch
            val playingNow = runCatching { controller.isPlaying }.getOrDefault(false)
            val stateNow = runCatching { controller.playbackState }.getOrDefault(Player.STATE_IDLE)
            val posNow = runCatching { controller.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
            if (playingNow && stateNow == Player.STATE_READY && posNow >= playbackStartedPosMs + 250L) {
                hasConfirmedStablePlaybackInGen = true
                recoveryAttempts = 0
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun extractPlaybackErrorInfo(error: PlaybackException): ExtractedPlaybackErrorInfo {
        val parts = LinkedHashSet<String>(5)
        parts.add(error.errorCodeName)
        val exo = error as? ExoPlaybackException
        val safeRenderer = CloudTuneDiagLog.sanitizeRenderer(exo?.rendererName)
        val safeMime = CloudTuneDiagLog.sanitizeMime(exo?.rendererFormat?.sampleMimeType)
        safeRenderer?.let { parts.add(it) }
        safeMime?.let { parts.add(it) }

        var codecName: String? = null
        var alacReasonCode: String? = null
        var isAuthExpired = false
        var httpStatusCode: Int? = null
        var isPermanentIoError = (error.errorCode in PERMANENT_EXO_IO_ERROR_CODES) ||
            RecoveryRetryPolicy.isTerminalNonRetryableError(error.cause)
        var controlledReason: String? = when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> "CLEARTEXT"
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "FILE_NOT_FOUND"
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> "NO_PERMISSION"
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> "OUT_OF_RANGE"
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK -> "RUNTIME_CHECK"
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "TIMEOUT"
            else -> null
        }

        var cur: Throwable? = error.cause
        var depth = 0
        while (cur != null && depth < 8) {
            when (cur) {
                is MediaCodecRenderer.DecoderInitializationException -> {
                    CloudTuneDiagLog.sanitizeCodec(cur.codecInfo?.name)?.let { codecName = it }
                }
                is AlacDecoderException -> {
                    CloudTuneDiagLog.sanitizeReasonCode(cur.reasonCode)?.let { alacReasonCode = it }
                }
                is CloudTuneException -> {
                    CloudTuneDiagLog.sanitizeReasonCode(cur.reasonCode)?.let { rc ->
                        if (controlledReason == null) controlledReason = rc
                    }
                    if (cur.isSessionExpired) {
                        isAuthExpired = true
                        controlledReason = "SESSION_EXPIRED"
                    }
                    if (cur.httpStatusCode != null && httpStatusCode == null) {
                        httpStatusCode = cur.httpStatusCode
                        if (cur.httpStatusCode in PERMANENT_FAIL_FAST_HTTP_STATUS_CODES) {
                            isPermanentIoError = true
                        }
                    }
                }
                is HttpDataSource.InvalidResponseCodeException -> {
                    if (httpStatusCode == null) {
                        httpStatusCode = cur.responseCode
                        if (cur.responseCode in PERMANENT_FAIL_FAST_HTTP_STATUS_CODES) {
                            isPermanentIoError = true
                        }
                    }
                }
                is HttpDataSource.CleartextNotPermittedException -> {
                    isPermanentIoError = true
                    controlledReason = "CLEARTEXT"
                }
                is android.os.NetworkOnMainThreadException -> {
                    isPermanentIoError = true
                    controlledReason = "NETWORK_ON_MAIN"
                }
                is UnknownServiceException -> {
                    isPermanentIoError = true
                    if (controlledReason == null) controlledReason = "CLEARTEXT_OR_SERVICE"
                }
                is FileNotFoundException -> {
                    isPermanentIoError = true
                    if (controlledReason == null) controlledReason = "FILE_NOT_FOUND"
                }
                is DataSourceException -> {
                    if (cur.reason == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE) {
                        isPermanentIoError = true
                        if (controlledReason == null) controlledReason = "OUT_OF_RANGE"
                    }
                }
            }
            val next = cur.cause
            if (next === cur) break
            cur = next
            depth += 1
        }

        val classifiedCause = error.cause?.let { CloudTuneDiagLog.classifyThrowableReason(it) }
        val resolvedReason = alacReasonCode
            ?: controlledReason
            ?: httpStatusCode?.let { "HTTP_$it" }
            ?: classifiedCause?.takeIf { it != "UNKNOWN_ERROR" }
            ?: error.errorCodeName

        codecName?.let { parts.add(it) }
        if (httpStatusCode != null) {
            parts.add("HTTP $httpStatusCode")
        }
        if (resolvedReason != error.errorCodeName && resolvedReason != httpStatusCode?.let { "HTTP_$it" }) {
            parts.add(resolvedReason)
        }

        return ExtractedPlaybackErrorInfo(
            diagnosticDetail = parts.joinToString(" · "),
            isAuthExpired = isAuthExpired,
            httpStatusCode = httpStatusCode,
            isPermanentIoError = isPermanentIoError,
            reasonCode = resolvedReason,
            rendererName = safeRenderer,
            sampleMimeType = safeMime,
            codecName = codecName
        )
    }

    @OptIn(UnstableApi::class)
    internal fun extractSanitizedPlaybackDiagnostic(error: PlaybackException): String =
        extractPlaybackErrorInfo(error).diagnosticDetail

    private fun recordRawPlayerErrorOrigin(error: PlaybackException, origin: PlaybackEventOrigin?) {
        val info = extractPlaybackErrorInfo(error)
        val genForLog = origin?.generation?.takeIf { it >= 0 } ?: playbackGeneration
        CloudTuneDiagLog.record(
            level = CloudTuneDiagLog.Level.ERROR,
            stage = "playback",
            op = "player_error",
            gen = genForLog,
            urlForHost = lastPreparedPlaybackUrl,
            httpStatus = info.httpStatusCode,
            errorCodeName = error.errorCodeName,
            codeNum = error.errorCode,
            reasonCode = info.reasonCode,
            exc = CloudTuneDiagLog.describeExceptionChain(error),
            renderer = info.rendererName,
            mime = info.sampleMimeType,
            codec = info.codecName,
            attempt = recoveryAttempts + 1,
            networkEpoch = networkMonitor.networkEpoch,
            transport = networkMonitor.snapshot.transportKey,
            fileExt = CloudTuneDiagLog.safeFileExt(currentTrack?.name)
        )
        lastRawErrorOrigin = origin
        synchronized(rawErrorOriginLock) {
            if (recentRawPlayerErrors.size >= 16) {
                recentRawPlayerErrors.removeFirst()
            }
            recentRawPlayerErrors.addLast(
                RecordedRawPlayerError(
                    ref = java.lang.ref.WeakReference(error),
                    errorCode = error.errorCode,
                    timestampMs = error.timestampMs,
                    message = error.message,
                    origin = origin,
                    info = info
                )
            )
        }
    }

    private fun lookupRawPlayerErrorRecord(error: PlaybackException): Pair<PlaybackEventOrigin?, ExtractedPlaybackErrorInfo?> {
        synchronized(rawErrorOriginLock) {
            for (i in recentRawPlayerErrors.indices.reversed()) {
                val entry = recentRawPlayerErrors[i]
                if (entry.ref.get() === error) {
                    return entry.origin to entry.info
                }
            }
            for (i in recentRawPlayerErrors.indices.reversed()) {
                val entry = recentRawPlayerErrors[i]
                if (entry.errorCode == error.errorCode &&
                    entry.timestampMs == error.timestampMs &&
                    entry.message == error.message
                ) {
                    return entry.origin to entry.info
                }
            }
        }
        return lastRawErrorOrigin to null
    }

    @OptIn(UnstableApi::class)
    internal fun bindRawServicePlayer(rawPlayer: Player) {
        unbindRawServicePlayer(boundRawServicePlayer)
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                recordRawPlayerErrorOrigin(error, extractEventOrigin(rawPlayer.currentMediaItem))
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    lastRawEndedOrigin = extractEventOrigin(rawPlayer.currentMediaItem)
                    updateResumePersistenceTicker()
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                val item = rawPlayer.currentMediaItem
                if (item != null && !isCurrentPlaybackMediaItem(item)) return
                val state = runCatching { rawPlayer.playbackState }.getOrDefault(Player.STATE_IDLE)
                if (playing) {
                    persistActiveResumptionFromPlayer(rawPlayer, force = false)
                } else if (state == Player.STATE_READY || state == Player.STATE_BUFFERING) {
                    persistActiveResumptionFromPlayer(rawPlayer, force = true)
                }
                updateResumePersistenceTicker()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                val item = newPosition.mediaItem ?: rawPlayer.currentMediaItem
                if (item != null && !isCurrentPlaybackMediaItem(item)) return
                if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                    reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
                ) {
                    persistActiveResumptionPosition(positionMs = newPosition.positionMs, force = true)
                }
            }
        }
        boundRawServicePlayer = rawPlayer
        rawServicePlayerListener = listener
        rawPlayer.addListener(listener)
        updateResumePersistenceTicker()
    }

    internal fun unbindRawServicePlayer(rawPlayer: Player?) {
        val curPlayer = boundRawServicePlayer
        val curListener = rawServicePlayerListener
        if (curPlayer != null && (rawPlayer == null || curPlayer === rawPlayer)) {
            persistActiveResumptionFromPlayer(curPlayer, force = true)
            if (curListener != null) {
                runCatching { curPlayer.removeListener(curListener) }
            }
            boundRawServicePlayer = null
            rawServicePlayerListener = null
            lastRawErrorOrigin = null
            lastRawEndedOrigin = null
            synchronized(rawErrorOriginLock) {
                recentRawPlayerErrors.clear()
            }
            updateResumePersistenceTicker()
        }
    }

    private fun isTerminalEventOriginCurrent(
        controller: Player,
        rawOrigin: PlaybackEventOrigin?,
        explicitOrigin: PlaybackEventOrigin? = null
    ): Boolean {
        val expectedId = currentTrackId ?: return false
        val expectedGen = playbackGeneration
        if (explicitOrigin != null) {
            return explicitOrigin.mediaId == expectedId && explicitOrigin.generation == expectedGen
        }
        if (boundRawServicePlayer != null) {
            val resolved = rawOrigin ?: return false
            if (resolved.mediaId != expectedId || resolved.generation != expectedGen) {
                return false
            }
        }
        return isCurrentPlaybackMediaItem(controller.currentMediaItem, expectedGen = expectedGen, expectedTrackId = expectedId)
    }

    @OptIn(UnstableApi::class)
    internal fun attachAudioPlayer(controller: Player) {
        val prevController = mediaController
        val prevListener = attachedPlayerListener
        if (prevController != null && prevListener != null) {
            runCatching { prevController.removeListener(prevListener) }
        }
        mediaController = controller
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                if (!isCurrentPlaybackMediaItem(controller.currentMediaItem)) return
                if (playing && (activeVideoUrl != null || videoPlayer != null || activeInAppVideoJob != null)) {
                    closeVideoPlayer()
                }
                isPlaying = playing
                if (playing) {
                    isBuffering = false
                    recoveryState = PlaybackRecoveryState.PLAYING
                    scheduleStablePlaybackConfirmation(controller)
                    persistActiveResumptionFromPlayer(controller, force = false)
                } else {
                    stablePlaybackConfirmJob?.cancel()
                    stablePlaybackConfirmJob = null
                    if (controller.playbackState == Player.STATE_READY || controller.playbackState == Player.STATE_BUFFERING) {
                        persistActiveResumptionFromPlayer(controller, force = true)
                    }
                }
                updateUiProgressClock()
                updateResumePersistenceTicker()
                scheduleUpcomingPrefetch()
            }

            // Pauses from the notification, lock screen, headset, unplugged headphones or lost audio focus.
            // isPlaying is already false while buffering or after an error, so only this callback sees them there;
            // it also applies while the previous track is still on the player during a switch.
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                userPausedOrInterrupted = !playWhenReady
                isBuffering = playWhenReady && controller.playbackState == Player.STATE_BUFFERING &&
                    isCurrentPlaybackMediaItem(controller.currentMediaItem)
                if (!playWhenReady) {
                    retryRecoveryJob?.cancel()
                    retryRecoveryJob = null
                    recoveryState = PlaybackRecoveryState.IDLE
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!isCurrentPlaybackMediaItem(controller.currentMediaItem)) return
                isBuffering = playbackState == Player.STATE_BUFFERING && controller.playWhenReady
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        scheduledPrefetchJob?.cancel()
                        scheduledPrefetchJob = null
                        activePrefetchJob?.cancel()
                        activePrefetchJob = null
                        prefetchingTrackId = null
                    }
                    Player.STATE_READY -> {
                        if (controller.isPlaying) {
                            recoveryState = PlaybackRecoveryState.PLAYING
                            scheduleStablePlaybackConfirmation(controller)
                        }
                        if (controller.duration > 0L) {
                            duration = controller.duration / 1000.0
                        }
                        persistActiveResumptionFromPlayer(controller, force = false)
                        scheduleUpcomingPrefetch()
                    }
                    Player.STATE_ENDED -> {
                        if (controller.playbackState != Player.STATE_ENDED) return
                        if (!isTerminalEventOriginCurrent(controller, lastRawEndedOrigin)) return
                        playAdjacent(1, autoAdvanceAtEnd = true)
                    }
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (!isCurrentPlaybackMediaItem(newPosition.mediaItem ?: controller.currentMediaItem)) return
                updateCurrentTimeAndSyncThreshold(newPosition.positionMs.coerceAtLeast(0L) / 1000.0)
                if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                    reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
                ) {
                    currentTrack?.let { persistResumptionPoint(it, newPosition.positionMs, force = true) }
                }
                scheduleUpcomingPrefetch()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (controller.playerError == null) return
                val explicitErrOrigin = if (error.extras.containsKey(EXTRA_PLAYBACK_GENERATION)) {
                    PlaybackEventOrigin(
                        mediaId = error.extras.getString(EXTRA_ORIGIN_MEDIA_ID) ?: controller.currentMediaItem?.mediaId,
                        generation = error.extras.getInt(EXTRA_PLAYBACK_GENERATION, -1)
                    )
                } else {
                    null
                }
                val (rawOrigin, rawInfo) = lookupRawPlayerErrorRecord(error)
                if (!isTerminalEventOriginCurrent(controller, rawOrigin, explicitErrOrigin)) return
                val resolvedInfo = rawInfo ?: extractPlaybackErrorInfo(error).also { info ->
                    val genForLog = explicitErrOrigin?.generation?.takeIf { it >= 0 }
                        ?: rawOrigin?.generation?.takeIf { it >= 0 }
                        ?: playbackGeneration
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.ERROR,
                        stage = "playback",
                        op = "player_error",
                        gen = genForLog,
                        urlForHost = lastPreparedPlaybackUrl,
                        httpStatus = info.httpStatusCode,
                        errorCodeName = error.errorCodeName,
                        codeNum = error.errorCode,
                        reasonCode = info.reasonCode,
                        exc = CloudTuneDiagLog.describeExceptionChain(error),
                        renderer = info.rendererName,
                        mime = info.sampleMimeType,
                        codec = info.codecName,
                        attempt = recoveryAttempts + 1,
                        networkEpoch = networkMonitor.networkEpoch,
                        transport = networkMonitor.snapshot.transportKey,
                        fileExt = CloudTuneDiagLog.safeFileExt(currentTrack?.name)
                    )
                }
                val isDecodeError = error.errorCode in setOf(
                    PlaybackException.ERROR_CODE_DECODING_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
                )
                val isIoTimeout = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                val errMsg = when {
                    isIoTimeout -> "network connection timeout"
                    !error.message.isNullOrBlank() -> error.message!!
                    else -> "playback error (${error.errorCodeName})"
                }
                val posMs = maxOf(controller.currentPosition.coerceAtLeast(0L), (currentTime * 1000.0).toLong())
                currentTrack?.let {
                    handlePlaybackError(
                        track = it,
                        message = errMsg,
                        wasLoopback = currentPlaybackIsLoopback,
                        explicitIsDecode = isDecodeError,
                        errorCode = error.errorCode,
                        currentTracks = controller.currentTracks,
                        diagnosticDetail = resolvedInfo.diagnosticDetail,
                        isAuthError = resolvedInfo.isAuthExpired,
                        httpStatusCode = resolvedInfo.httpStatusCode,
                        isPermanentIoError = resolvedInfo.isPermanentIoError,
                        reasonCode = resolvedInfo.reasonCode,
                        resumePositionMs = posMs
                    )
                }
            }
        }
        attachedPlayerListener = listener
        controller.addListener(listener)
        bindSkipBridge()
        syncQueueAvailabilityToBridge()
        pendingMediaItem?.let { queued ->
            val queuedPosMs = pendingMediaItemPositionMs
            val shouldPlayQueued = pendingMediaItemPlayWhenReady || isPlaying
            val queuedMode = pendingMediaItemMode
            val queuedToken = pendingAudioSourceToken
            clearPendingMediaItem(revokePendingToken = false)
            if (isCurrentPlaybackMediaItem(queued)) {
                val queuedGen = playbackGeneration
                val queuedTrack = currentTrack
                try {
                    val dispatched = dispatchControllerMediaItem(
                        controller = controller,
                        item = queued,
                        resumePositionMs = queuedPosMs,
                        shouldPlay = shouldPlayQueued,
                        expectedGeneration = queuedGen
                    )
                    val stillCurrent = dispatched &&
                        queuedGen == playbackGeneration &&
                        mediaController === controller &&
                        isAuthenticated
                    if (stillCurrent) {
                        if (failedControllerDispatchGeneration == queuedGen) {
                            failedControllerDispatchGeneration = -1
                        }
                        val priorAudioToken = activeAudioSourceToken
                        activeAudioSourceToken = queuedToken
                        if (
                            priorAudioToken != null &&
                            priorAudioToken != queuedToken &&
                            priorAudioToken != pendingAudioSourceToken
                        ) {
                            streamServer?.revokeSource(priorAudioToken)
                        }
                        val actuallyPlaying = runCatching { controller.isPlaying }.getOrDefault(false)
                        isPlaying = actuallyPlaying
                        isBuffering = !actuallyPlaying && shouldPlayQueued && !userPausedOrInterrupted
                        if (actuallyPlaying) {
                            recoveryState = PlaybackRecoveryState.PLAYING
                        } else if (shouldPlayQueued && !userPausedOrInterrupted) {
                            recoveryState = PlaybackRecoveryState.RECOVERING_POSITION
                        }
                        CloudTuneDiagLog.record(
                            level = CloudTuneDiagLog.Level.INFO,
                            stage = "prep",
                            op = "prep_handoff",
                            mode = queuedMode,
                            gen = queuedGen,
                            networkEpoch = networkMonitor.networkEpoch,
                            transport = networkMonitor.snapshot.transportKey,
                            fileExt = CloudTuneDiagLog.safeFileExt(queuedTrack?.name)
                        )
                    } else if (
                        queuedToken != null &&
                        queuedToken != activeAudioSourceToken &&
                        queuedToken != pendingAudioSourceToken
                    ) {
                        streamServer?.revokeSource(queuedToken)
                    }
                } catch (ce: CancellationException) {
                    if (
                        queuedToken != null &&
                        queuedToken != activeAudioSourceToken &&
                        queuedToken != pendingAudioSourceToken
                    ) {
                        streamServer?.revokeSource(queuedToken)
                    }
                    throw ce
                } catch (e: Exception) {
                    if (queuedGen == playbackGeneration) {
                        failedControllerDispatchGeneration = queuedGen
                    }
                    if (
                        queuedToken != null &&
                        queuedToken != activeAudioSourceToken &&
                        queuedToken != pendingAudioSourceToken
                    ) {
                        streamServer?.revokeSource(queuedToken)
                    }
                    val prepHttpStatus = CloudTuneDiagLog.extractHttpStatus(e)
                    val prepReason = CloudTuneDiagLog.classifyThrowableReason(e)
                    val prepExc = CloudTuneDiagLog.describeExceptionChain(e)
                    val prepAuthErr = CloudTuneDiagLog.isAuthExpiredCause(e)
                    val prepPermanentIo = isPermanentThrowableCause(e, prepHttpStatus)
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.ERROR,
                        stage = "prep",
                        op = "controller_start",
                        mode = queuedMode,
                        gen = queuedGen,
                        httpStatus = prepHttpStatus,
                        reasonCode = prepReason,
                        exc = prepExc,
                        attempt = recoveryAttempts + 1,
                        networkEpoch = networkMonitor.networkEpoch,
                        transport = networkMonitor.snapshot.transportKey,
                        fileExt = CloudTuneDiagLog.safeFileExt(queuedTrack?.name)
                    )
                    if (queuedTrack != null && queuedGen == playbackGeneration && isAuthenticated) {
                        handlePlaybackErrorWithAction(
                            track = queuedTrack,
                            message = e.message.orEmpty(),
                            wasLoopback = currentPlaybackIsLoopback,
                            explicitIsDecode = false,
                            diagnosticDetail = prepHttpStatus?.let { "HTTP $it" } ?: prepReason,
                            isAuthError = prepAuthErr,
                            httpStatusCode = prepHttpStatus,
                            isPermanentIoError = prepPermanentIo,
                            reasonCode = prepReason,
                            resumePositionMs = queuedPosMs
                        )
                    } else if (queuedGen == playbackGeneration) {
                        isPlaying = false
                        isBuffering = false
                        recoveryState = PlaybackRecoveryState.IDLE
                    }
                }
            } else if (queuedToken != null && queuedToken != activeAudioSourceToken) {
                streamServer?.revokeSource(queuedToken)
            }
        }
        updateUiProgressClock()
        updateResumePersistenceTicker()
    }

    internal fun detachAudioPlayerForTest() {
        val prevController = mediaController
        val prevListener = attachedPlayerListener
        if (prevController != null && prevListener != null) {
            runCatching { prevController.removeListener(prevListener) }
        }
        attachedPlayerListener = null
        mediaController = null
    }

    /**
     * Single-flight generation-guarded MediaController attachment & reconnect helper.
     * Drops late stale futures, detaches old Player.Listener, and auto-reconnects on disconnect.
     */
    internal fun applyConnectedMediaController(expectedGeneration: Int, controller: Player): Boolean {
        if (expectedGeneration != controllerConnectGeneration) {
            if (controller is MediaController) {
                runCatching { controller.release() }
            }
            return false
        }
        CloudTuneDiagLog.record(
            level = CloudTuneDiagLog.Level.INFO,
            stage = "playback",
            op = "ctrl_connect"
        )
        attachAudioPlayer(controller)
        return true
    }

    private fun connectMediaController(context: Context) {
        val appContext = context.applicationContext
        // Coalesce concurrent connect requests if an active buildAsync() is already in flight
        val activeFuture = pendingControllerFuture
        if (activeFuture != null && !activeFuture.isDone) {
            return
        }
        controllerReconnectJob?.cancel()
        controllerReconnectJob = null
        controllerConnectGeneration += 1
        val connectGen = controllerConnectGeneration
        val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
        val future = MediaController.Builder(appContext, token)
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    if (mediaController === controller) {
                        val listener = attachedPlayerListener
                        if (listener != null) {
                            runCatching { controller.removeListener(listener) }
                        }
                        attachedPlayerListener = null
                        mediaController = null
                    }
                    if (!scope.isActive) return
                    CloudTuneDiagLog.record(
                        level = CloudTuneDiagLog.Level.WARN,
                        stage = "playback",
                        op = "ctrl_disconnect",
                        reasonCode = "CONTROLLER_DISCONNECTED"
                    )
                    if (enableLiveLoops && attachedUiCount > 0) {
                        scheduleMediaControllerReconnect(appContext)
                    }
                }
            })
            .buildAsync()
        pendingControllerFuture = future
        future.addListener({
            if (pendingControllerFuture === future) {
                pendingControllerFuture = null
            }
            val result = runCatching { future.get() }
            val controller = result.getOrNull()
            if (!scope.isActive || connectGen != controllerConnectGeneration) {
                if (controller != null) {
                    runCatching { controller.release() }
                }
                return@addListener
            }
            if (controller != null) {
                applyConnectedMediaController(connectGen, controller)
            } else {
                result.exceptionOrNull()?.let { err ->
                    if (err !is CancellationException) {
                        CloudTuneDiagLog.record(
                            level = CloudTuneDiagLog.Level.WARN,
                            stage = "playback",
                            op = "ctrl_connect",
                            reasonCode = CloudTuneDiagLog.classifyThrowableReason(err)
                                .takeIf { it != "UNKNOWN_ERROR" } ?: "CONTROLLER_CONNECT_FAILED",
                            exc = CloudTuneDiagLog.describeExceptionChain(err)
                        )
                        runCatching { Log.w("CloudTuneUI", "MediaController connect failed: ${err.javaClass.simpleName}") }
                    }
                }
                if (enableLiveLoops && attachedUiCount > 0 && connectGen == controllerConnectGeneration) {
                    scheduleMediaControllerReconnect(appContext)
                }
            }
        }, appContext.mainExecutor)
    }

    private fun scheduleMediaControllerReconnect(context: Context) {
        if (controllerReconnectJob?.isActive == true) return
        controllerReconnectJob = scope.launch {
            delay(1_000L)
            if (isActive && mediaController == null && attachedUiCount > 0) {
                connectMediaController(context)
            }
        }
    }

    companion object {
        internal const val EXTRA_PLAYBACK_GENERATION = "com.gosu.cloudtune.PLAYBACK_GENERATION"
        internal const val EXTRA_ORIGIN_MEDIA_ID = "com.gosu.cloudtune.ORIGIN_MEDIA_ID"
        private const val PREFS_NAME = "cloudtune_ui_prefs"
        private const val KEY_APPEARANCE_MODE = "appearance_mode"
        private const val KEY_DYNAMIC_COLOR = "dynamic_color_enabled"
        internal const val KEY_RESUME_ACCOUNT_HASH = "resume_account_hash"
        internal const val KEY_RESUME_TRACK_ID = "resume_track_id"
        internal const val KEY_RESUME_POSITION_MS = "resume_position_ms"
        internal const val KEY_LEGACY_RESUME_ACCOUNT = "resume_account_key"
        internal const val KEY_LEGACY_RESUME_TRACK_NAME = "resume_track_name"
        private const val MAX_BINDER_INLINE_ARTWORK_BYTES = 49_152
        private const val MAX_UI_ARTWORK_DIMENSION_PX = 1024
        private const val MAX_LYRICS_SIDECAR_BYTES = 1_048_576
        private const val MAX_COVER_SIDECAR_BYTES = 8_388_608
        private const val MAX_EPOCH_RECOVERY_RESETS_PER_SESSION = 2
        private val PERMANENT_EXO_IO_ERROR_CODES: Set<Int> = setOf(
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK
        )
        private val PERMANENT_FAIL_FAST_HTTP_STATUS_CODES: Set<Int> =
            RecoveryRetryPolicy.NON_RETRYABLE_TERMINAL_HTTP_STATUS_CODES

        private val instanceLock = Any()
        @Volatile private var sharedInstance: CloudTuneAppRuntime? = null

        internal fun setSharedInstanceForTest(instance: CloudTuneAppRuntime?) {
            synchronized(instanceLock) {
                sharedInstance = instance
            }
        }

        fun getOrCreate(context: Context): CloudTuneAppRuntime {
            sharedInstance?.let { return it }
            return synchronized(instanceLock) {
                sharedInstance ?: CloudTuneAppRuntime(appContext = context.applicationContext).also {
                    sharedInstance = it
                }
            }
        }
    }
}

class CloudTuneViewModel(
    val runtime: CloudTuneAppRuntime
) : ViewModel() {

    constructor(
        appContext: Context? = null,
        cloudClient: Cloud189Client = Cloud189Client(),
        accountStore: AccountStore = AccountStore(
            appContext?.applicationContext?.filesDir ?: File(System.getProperty("java.io.tmpdir"), "cloudtune-android")
        ),
        credentialStore: CredentialStore? = DefaultCredentialStoreSentinel,
        limiter: GlobalTransferLimiter = GlobalTransferLimiter(),
        enableLiveLoops: Boolean = true
    ) : this(
        CloudTuneAppRuntime(
            appContext = appContext,
            cloudClient = cloudClient,
            accountStore = accountStore,
            credentialStore = credentialStore,
            limiter = limiter,
            enableLiveLoops = enableLiveLoops
        )
    )

    init {
        runtime.onUiAttached()
    }

    fun bootstrap(): Deferred<Unit> = runtime.bootstrap()

    public override fun onCleared() {
        runtime.onUiDetached()
        super.onCleared()
    }
}
