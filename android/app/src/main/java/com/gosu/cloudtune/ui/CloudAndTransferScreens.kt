package com.gosu.cloudtune.ui

import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.util.UnstableApi
import com.gosu.cloudtune.core.BreadcrumbItem
import com.gosu.cloudtune.core.BrowserPaneState
import com.gosu.cloudtune.core.BrowserScope
import com.gosu.cloudtune.core.Cloud189Protocol
import com.gosu.cloudtune.core.CloudTuneFormatters
import com.gosu.cloudtune.core.FolderBrowsePayload
import com.gosu.cloudtune.core.TrackSummary
import com.gosu.cloudtune.core.TransferStatus
import java.util.Locale
import kotlinx.coroutines.delay

private val VideoTopOverlayScrim = Brush.verticalGradient(
    colors = listOf(Color.Black.copy(alpha = 0.78f), Color.Transparent)
)

private val VideoBottomOverlayScrim = Brush.verticalGradient(
    colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f))
)

/**
 * Shared body of the two browser tabs: breadcrumbs, sub-folders, load state and the back gesture to the
 * parent folder. Every folder keeps its own scroll position, so entering one starts at the top and going
 * back returns to where the parent was left.
 */
@Composable
private fun BrowserPage(
    runtime: CloudTuneAppRuntime,
    scope: BrowserScope,
    pane: BrowserPaneState,
    folderActions: (@Composable FlowRowScope.() -> Unit)? = null,
    files: LazyListScope.(FolderBrowsePayload) -> Unit
) {
    val backProgress = rememberPredictiveBackProgress(
        enabled = pane.breadcrumbs.size > 1 && runtime.activeVideoUrl == null && !runtime.isShowingNowPlayingSheet
    ) {
        runtime.navigateBackInBrowser(scope)
    }
    rememberSaveableStateHolder().SaveableStateProvider(pane.breadcrumbs.lastOrNull()?.id ?: "root") {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .predictiveBackPreview(backProgress),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(key = "breadcrumbs", contentType = "breadcrumbs") {
                BreadcrumbAndFolderActionsBar(
                    breadcrumbs = pane.breadcrumbs,
                    onNavigateCrumb = { idx, crumb ->
                        runtime.browseTo(scope, crumb.id, pane.breadcrumbs.subList(0, idx + 1))
                    },
                    actions = folderActions
                )
            }

            val payload = pane.payload
            if (payload == null) {
                item(key = "load-state", contentType = "empty_state") {
                    BrowserLoadState(isLoading = runtime.busyLabel != null) {
                        runtime.browseTo(scope, pane.breadcrumbs.lastOrNull()?.id, pane.breadcrumbs)
                    }
                }
                return@LazyColumn
            }

            items(
                items = payload.folders,
                key = { "dir-${it.id}" },
                contentType = { "folder_row" }
            ) { folder ->
                FolderListRow(
                    name = folder.name,
                    onClick = {
                        runtime.browseTo(scope, folder.id, pane.breadcrumbs + BreadcrumbItem(folder.id, folder.name))
                    }
                )
            }
            files(payload)
        }
    }
}

@Composable
private fun BrowserLoadState(isLoading: Boolean, onRetry: () -> Unit) {
    val colors = LocalCloudTuneColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (isLoading) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), color = colors.accent, strokeWidth = 2.dp)
        } else {
            Text("目录尚未载入", color = colors.inkSecondary, fontSize = 13.5.sp)
            NeutralOutlineButton("重新载入", onClick = onRetry)
        }
    }
}

private fun LazyListScope.sectionHeader(title: String) {
    item(key = "header-$title", contentType = "section_header") {
        Text(
            title,
            style = MaterialTheme.typography.labelLarge.tabularNums(),
            color = LocalCloudTuneColors.current.inkSecondary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
}

private fun LazyListScope.emptyHint(text: String) {
    item(key = "empty-hint", contentType = "empty_state") {
        Text(
            text,
            color = LocalCloudTuneColors.current.inkTertiary,
            fontSize = 13.sp,
            modifier = Modifier.padding(vertical = 12.dp)
        )
    }
}

@Composable
private fun RowPlayIcon(isPlaying: Boolean, description: String) {
    Icon(
        imageVector = if (isPlaying) AppIcons.Pause else AppIcons.Play,
        contentDescription = description,
        tint = if (isPlaying) LocalCloudTuneColors.current.accent else LocalCloudTuneColors.current.inkSecondary,
        modifier = Modifier.size(16.dp)
    )
}

@Composable
internal fun CloudBrowserContent(runtime: CloudTuneAppRuntime) {
    val context = LocalContext.current
    val pane = runtime.cloudBrowser
    val runExport = rememberExportRunner(runtime)
    val download: (TrackSummary) -> Unit = { file ->
        runExport { treeUri -> runtime.enqueueDownload(context, file, treeUriString = treeUri) }
    }

    BrowserPage(
        runtime = runtime,
        scope = BrowserScope.CLOUD,
        pane = pane,
        folderActions = {
            NeutralOutlineButton("下载此目录") {
                runExport { treeUri -> runtime.enqueueCurrentFolderDownload(context, pane, treeUriString = treeUri) }
            }
            PineActionButton("设为音乐库") { runtime.setCurrentFolderAsMusicLibrary(pane) }
        }
    ) { payload ->
        val audioFiles = payload.audioFiles
        if (audioFiles.isNotEmpty()) {
            sectionHeader("目录音频 (${audioFiles.size})")
            items(
                items = audioFiles,
                key = { "aud-${it.id}" },
                contentType = { "track_row" }
            ) { track ->
                val isActiveTrack = track.id == runtime.currentTrackId
                val isPlayingRow = isActiveTrack && runtime.isPlaying
                TrackListRow(
                    track = track,
                    isActive = isActiveTrack,
                    runtime = runtime,
                    onPlay = {
                        runtime.playOrToggle(track) { runtime.playTrackFromCloudFolder(it, audioFiles) }
                    }
                ) {
                    RowPlayIcon(isPlaying = isPlayingRow, description = if (isPlayingRow) "暂停" else "试听")
                    TrackMoreMenu(runtime, track, onDownload = { download(track) })
                }
            }
        }

        val nonAudio = payload.videoFiles + payload.otherFiles
        if (nonAudio.isNotEmpty()) {
            sectionHeader("视频与附件 (${nonAudio.size})")
            items(
                items = nonAudio,
                key = { "other-${it.id}" },
                contentType = { "track_row" }
            ) { file ->
                val isVideo = Cloud189Protocol.isVideoFile(file.name)
                TrackListRow(
                    track = file,
                    isActive = isVideo && runtime.activeVideoTrack?.id == file.id,
                    runtime = runtime,
                    onPlay = { if (isVideo) runtime.openVideoInApp(file) else download(file) }
                ) {
                    if (isVideo) {
                        RowPlayIcon(isPlaying = false, description = "播放")
                        TrackMoreMenu(runtime, file, onDownload = { download(file) })
                    } else {
                        Box(Modifier.padding(horizontal = 10.dp)) { RowLabel("导出") }
                    }
                }
            }
        }

        if (payload.folders.isEmpty() && audioFiles.isEmpty() && nonAudio.isEmpty()) emptyHint("此文件夹为空")
    }
}

@Composable
internal fun VideoWorkspaceContent(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current

    BrowserPage(runtime = runtime, scope = BrowserScope.VIDEO, pane = runtime.videoBrowser) { payload ->
        val videos = payload.videoFiles
        sectionHeader("当前目录视频 (${videos.size})")
        if (videos.isEmpty()) {
            emptyHint(if (payload.folders.isEmpty()) "此文件夹没有视频文件" else "当前目录暂无视频文件，可进入子文件夹查找。")
        }
        items(
            items = videos,
            key = { "vid-${it.id}" },
            contentType = { "video_card" }
        ) { video ->
            CardSurface {
                Text(
                    text = video.name,
                    color = colors.inkPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${video.folderPath} · ${CloudTuneFormatters.formatBytes(video.sizeBytes)}",
                    style = MaterialTheme.typography.bodySmall.tabularNums(),
                    color = colors.inkTertiary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PineActionButton(
                        text = "应用内播放",
                        modifier = Modifier.weight(1f),
                        onClick = { runtime.openVideoInApp(video) }
                    )
                    NeutralOutlineButton(
                        text = "外部播放器",
                        modifier = Modifier.weight(1f),
                        onClick = { runtime.openVideoExternally(context, video) }
                    )
                }
            }
        }
    }
}

@Composable
internal fun TransfersWorkspaceContent(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    var pendingResumeTaskId by remember { mutableStateOf<String?>(null) }

    val launchSafPicker = rememberSafDirectoryLauncher(runtime, context) { savedTreeUri ->
        val resumeId = pendingResumeTaskId
        pendingResumeTaskId = null
        if (resumeId != null) {
            runtime.resumeTransfer(context, resumeId, treeUriString = savedTreeUri)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "transfers-summary", contentType = "summary_card") {
            CardSurface {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "总速率 ${CloudTuneFormatters.formatBytes(runtime.transferSnapshot.totalSpeedBytesPerSecond)}/s",
                            style = MaterialTheme.typography.titleSmall.tabularNums(),
                            color = colors.inkPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            "导出目录：${runtime.committedSettings.exportFolderDisplayName ?: "尚未授权"}",
                            color = colors.inkSecondary,
                            fontSize = 12.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    NeutralOutlineButton(
                        text = "选择导出目录",
                        onClick = {
                            pendingResumeTaskId = null
                            launchSafPicker()
                        }
                    )
                }
            }
        }

        val allItems = runtime.transferSnapshot.items
        if (allItems.isEmpty()) emptyHint("暂无传输任务。可在「曲库」或「云盘」中将文件加入导出队列。")
        items(
            items = allItems,
            key = { it.id },
            contentType = { "transfer_card" }
        ) { item ->
            TransferCard(
                runtime = runtime,
                item = item,
                onPickAnotherFolder = {
                    pendingResumeTaskId = item.id
                    launchSafPicker()
                }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TransferCard(runtime: CloudTuneAppRuntime, item: TransferStatus, onPickAnotherFolder: () -> Unit) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    CardSurface(spacing = 8.dp) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = item.label,
                color = colors.inkPrimary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (item.state == "running" || item.state == "streaming") {
                TransferFigure("${CloudTuneFormatters.formatBytes(item.bytesPerSecond)}/s")
            }
        }

        val percent = CloudTuneFormatters.formatPercent(item.transferredBytes, item.totalBytes)
        if (percent != null) {
            LinearProgressIndicator(
                progress = { (percent / 100.0).toFloat() },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp),
                color = colors.accent,
                trackColor = colors.inkPrimary.copy(alpha = 0.10f),
                gapSize = 0.dp,
                drawStopIndicator = {}
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val kindTag = when (item.kind) {
                "stream" -> "流式缓存"
                "prefetch" -> "预取"
                "playback" -> "播放缓存"
                else -> "导出下载"
            }
            Text(
                text = listOfNotNull(kindTag, item.localizedStateLabel, item.path?.takeIf { it.isNotBlank() }).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall.tabularNums(),
                color = colors.inkTertiary,
                fontSize = 12.sp,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (percent != null) {
                TransferFigure(if (percent >= 99.95) "100%" else String.format(Locale.US, "%.1f%%", percent))
            }
        }

        if (item.canPause || item.canResume || item.canDelete) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (item.canPause) {
                    NeutralOutlineButton("暂停") { runtime.pauseTransfer(item.id) }
                }
                if (item.canResume) {
                    NeutralOutlineButton("继续") { runtime.resumeTransfer(context, item.id) }
                }
                if (item.kind == "download" && item.state.startsWith("failed")) {
                    NeutralOutlineButton("重选目录", onClick = onPickAnotherFolder)
                }
                if (item.canDelete) {
                    NeutralOutlineButton("移除") { runtime.deleteTransfer(item.id) }
                }
            }
        }
    }
}

@Composable
private fun TransferFigure(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium.tabularNums(),
        color = LocalCloudTuneColors.current.inkSecondary,
        fontSize = 12.sp,
        maxLines = 1,
        softWrap = false
    )
}

@OptIn(ExperimentalLayoutApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun InAppVideoOverlay(
    runtime: CloudTuneAppRuntime,
    isInPipMode: Boolean,
    onRequestPip: () -> Unit
) {
    var showControls by remember { mutableStateOf(true) }
    var isTouchingControls by remember { mutableStateOf(false) }
    var videoPositionSec by remember { mutableDoubleStateOf(0.0) }
    var videoDurationSec by remember { mutableDoubleStateOf(0.0) }
    // While buffering the player is not "playing" yet, but the button must already offer pause.
    val isPlaybackActive = runtime.isVideoPlaying || (runtime.videoPlayWhenReady && runtime.isVideoBuffering)
    val surfaceBinding = remember {
        object {
            var attachedPlayer: androidx.media3.exoplayer.ExoPlayer? = null
        }
    }

    BackHandler(enabled = !isInPipMode) {
        runtime.closeVideoPlayer()
    }

    fun seekTo(positionMs: Long) {
        val player = runtime.videoPlayer ?: return
        val end = player.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = positionMs.coerceIn(0L, end)
        player.seekTo(target)
        videoPositionSec = target / 1000.0
    }
    fun seekBy(deltaMs: Long) {
        runtime.videoPlayer?.let { seekTo(it.currentPosition + deltaMs) }
    }

    val accessibilityManager = LocalAccessibilityManager.current
    LaunchedEffect(showControls, runtime.isVideoPlaying, isTouchingControls) {
        if (showControls && runtime.isVideoPlaying && !isTouchingControls) {
            delay(accessibilityManager?.calculateRecommendedTimeoutMillis(3_000L, containsControls = true) ?: 3_000L)
            showControls = false
        }
    }
    ImmersiveSystemBars(hidden = !isInPipMode && !showControls)

    // Read video position once when controls appear, and ONLY poll every 200ms while video is actually playing!
    LaunchedEffect(runtime.videoPlayer, runtime.isVideoPlaying, showControls, isInPipMode) {
        if (isInPipMode || !showControls) return@LaunchedEffect
        fun samplePlayerPosition() {
            val p = runtime.videoPlayer ?: return
            videoPositionSec = (p.currentPosition.coerceAtLeast(0L)).toDouble() / 1000.0
            val durMs = p.duration
            if (durMs > 0L) {
                videoDurationSec = durMs.toDouble() / 1000.0
            }
        }
        samplePlayerPosition()
        while (runtime.isVideoPlaying) {
            delay(200L)
            samplePlayerPosition()
        }
    }

    val aspectRatio = remember(runtime.videoWidth, runtime.videoHeight) {
        val w = runtime.videoWidth
        val h = runtime.videoHeight
        if (w > 0 && h > 0) (w.toFloat() / h.toFloat()).coerceIn(0.25f, 4.0f) else (16f / 9f)
    }

    MaterialTheme(
        colorScheme = DarkNeutralPineScheme,
        typography = MaterialTheme.typography
    ) {
        CompositionLocalProvider(LocalCloudTuneColors provides DarkCloudTuneColors) {
            Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = null,
                            indication = null,
                            enabled = !isInPipMode,
                            onClickLabel = if (showControls) "隐藏控制栏" else "显示控制栏"
                        ) { showControls = !showControls },
                    contentAlignment = Alignment.Center
                ) {
                    val containerRatio = if (maxWidth > 0.dp && maxHeight > 0.dp) {
                        maxWidth.value / maxHeight.value
                    } else {
                        aspectRatio
                    }
                    val videoModifier = if (containerRatio > aspectRatio) {
                        Modifier
                            .fillMaxHeight()
                            .aspectRatio(aspectRatio, matchHeightConstraintsFirst = true)
                    } else {
                        Modifier
                            .fillMaxWidth()
                            .aspectRatio(aspectRatio, matchHeightConstraintsFirst = false)
                    }
                    AndroidView(
                        modifier = videoModifier,
                        factory = { ctx ->
                            SurfaceView(ctx).apply {
                                surfaceBinding.attachedPlayer = runtime.videoPlayer
                                runtime.videoPlayer?.setVideoSurfaceView(this)
                            }
                        },
                        update = { surfaceView ->
                            surfaceView.keepScreenOn = isPlaybackActive
                            val nextPlayer = runtime.videoPlayer
                            if (surfaceBinding.attachedPlayer !== nextPlayer) {
                                surfaceBinding.attachedPlayer?.clearVideoSurfaceView(surfaceView)
                                surfaceBinding.attachedPlayer = nextPlayer
                                nextPlayer?.setVideoSurfaceView(surfaceView)
                            }
                        },
                        onRelease = { surfaceView ->
                            surfaceBinding.attachedPlayer?.clearVideoSurfaceView(surfaceView)
                            surfaceBinding.attachedPlayer = null
                        }
                    )

                    val videoError = runtime.videoError
                    if (!isInPipMode && videoError != null) {
                        Column(
                            modifier = Modifier.padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(videoError, color = Color.White, fontSize = 14.sp, textAlign = TextAlign.Center)
                            PineActionButton("重试") { runtime.toggleVideoPlayback() }
                        }
                    } else if (runtime.isVideoBuffering) {
                        CircularProgressIndicator(modifier = Modifier.size(40.dp), color = Color.White, strokeWidth = 3.dp)
                    }

                    if (!isInPipMode) {
                        AnimatedVisibility(visible = showControls, enter = fadeIn(), exit = fadeOut()) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .pointerInput(Unit) {
                                        awaitPointerEventScope {
                                            while (true) {
                                                isTouchingControls = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }
                                            }
                                        }
                                    }
                            ) {
                                VideoTopBar(
                                    title = runtime.activeVideoTitle ?: "视频播放",
                                    onRequestPip = onRequestPip,
                                    onClose = { runtime.closeVideoPlayer() }
                                )
                                Column(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .background(VideoBottomOverlayScrim)
                                        .windowInsetsPadding(
                                            WindowInsets.navigationBarsIgnoringVisibility.union(
                                                WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
                                            )
                                        )
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    InteractivePlayerSlider(
                                        itemKey = runtime.activeVideoUrl,
                                        currentTimeProvider = { videoPositionSec },
                                        durationProvider = { videoDurationSec },
                                        onSeekCommitted = { seekTo((it * 1000.0).toLong()) }
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        VideoSkipButton("-10s", "后退 10 秒") { seekBy(-10_000L) }
                                        PlayPauseButton(
                                            isPlaying = isPlaybackActive,
                                            size = 52.dp,
                                            onClick = { runtime.toggleVideoPlayback() }
                                        )
                                        VideoSkipButton("+10s", "前进 10 秒") { seekBy(10_000L) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VideoTopBar(title: String, onRequestPip: () -> Unit, onClose: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(VideoTopOverlayScrim)
            .windowInsetsPadding(
                WindowInsets.statusBarsIgnoringVisibility
                    .union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
            )
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
            Icon(AppIcons.ArrowBack, contentDescription = "关闭视频", tint = Color.White)
        }
        Text(
            text = title,
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onRequestPip, modifier = Modifier.size(48.dp)) {
            Icon(AppIcons.Pip, contentDescription = "画中画", tint = Color.White)
        }
    }
}

@Composable
private fun VideoSkipButton(text: String, description: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.sizeIn(minWidth = 56.dp, minHeight = 48.dp)) {
        Text(
            text,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { contentDescription = description }
        )
    }
}

/** Hides the system bars while [hidden]; a swipe from the edge still peeks at them. */
@Composable
private fun ImmersiveSystemBars(hidden: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, hidden) {
        val controller = view.context.findActivity()?.window
            ?.takeIf { hidden }
            ?.let { WindowCompat.getInsetsController(it, view) }
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { controller?.show(WindowInsetsCompat.Type.systemBars()) }
    }
}
