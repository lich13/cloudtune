package com.gosu.cloudtune.ui

import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import com.gosu.cloudtune.core.BreadcrumbItem
import com.gosu.cloudtune.core.BrowserPaneState
import com.gosu.cloudtune.core.BrowserScope
import com.gosu.cloudtune.core.Cloud189Protocol
import com.gosu.cloudtune.core.CloudTuneFormatters
import com.gosu.cloudtune.core.TrackSummary
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private val VideoTopOverlayScrim = Brush.verticalGradient(
    colors = listOf(Color.Black.copy(alpha = 0.78f), Color.Transparent)
)

private val VideoBottomOverlayScrim = Brush.verticalGradient(
    colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f))
)

@Composable
internal fun CloudBrowserContent(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    val pane = runtime.cloudBrowser
    val payload = pane.payload
    var backProgress by remember { mutableFloatStateOf(0f) }
    var pendingFile by remember { mutableStateOf<TrackSummary?>(null) }
    var pendingFolderPane by remember { mutableStateOf<BrowserPaneState?>(null) }

    PredictiveBackHandler(
        enabled = pane.breadcrumbs.size > 1 && runtime.activeVideoUrl == null && !runtime.isShowingNowPlayingSheet
    ) { progress ->
        try {
            progress.collect { event ->
                backProgress = event.progress
            }
            backProgress = 0f
            runtime.navigateBackInBrowser(BrowserScope.CLOUD)
        } catch (_: CancellationException) {
            backProgress = 0f
        }
    }

    val launchSafPicker = rememberSafDirectoryLauncher(runtime, context) { savedTreeUri ->
        val fileTarget = pendingFile
        val folderPaneTarget = pendingFolderPane
        pendingFile = null
        pendingFolderPane = null
        if (fileTarget != null) {
            runtime.enqueueDownload(context, fileTarget, treeUriString = savedTreeUri)
        } else if (folderPaneTarget != null) {
            runtime.enqueueCurrentFolderDownload(context, folderPaneTarget, treeUriString = savedTreeUri)
        }
    }

    val requestFileDownload: (TrackSummary) -> Unit = { target ->
        if (runtime.committedSettings.exportTreeUri.isNullOrBlank()) {
            pendingFolderPane = null
            pendingFile = target
            launchSafPicker()
        } else {
            runtime.enqueueDownload(context, target)
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                translationX = backProgress * 28.dp.toPx()
                alpha = 1f - backProgress * 0.08f
            },
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!(runtime.settingsValidationError ?: runtime.busyLabel ?: runtime.statusMessage).isNullOrBlank()) {
            item(key = "cloud-banner", contentType = "banner") { StatusNoticeBanner(runtime) }
        }

        item(key = "cloud-breadcrumbs", contentType = "breadcrumbs") {
            BreadcrumbAndFolderActionsBar(
                breadcrumbs = pane.breadcrumbs,
                onNavigateCrumb = { idx, crumb ->
                    runtime.browseTo(BrowserScope.CLOUD, crumb.id, pane.breadcrumbs.subList(0, idx + 1))
                },
                onResetRoot = {
                    runtime.browseTo(BrowserScope.CLOUD, null, listOf(BreadcrumbItem.ROOT))
                },
                primaryActionLabel = "设为音乐库",
                onPrimaryAction = { runtime.setCurrentFolderAsMusicLibrary(pane) },
                secondaryActionLabel = "下载此目录",
                onSecondaryAction = {
                    if (runtime.committedSettings.exportTreeUri.isNullOrBlank()) {
                        pendingFile = null
                        pendingFolderPane = pane
                        launchSafPicker()
                    } else {
                        runtime.enqueueCurrentFolderDownload(context, pane)
                    }
                }
            )
        }

        val folders = payload?.folders.orEmpty()
        if (folders.isNotEmpty()) {
            items(
                items = folders,
                key = { "cloud-dir-${it.id}" },
                contentType = { "folder_row" }
            ) { folder ->
                FolderListRow(
                    name = folder.name,
                    onClick = {
                        runtime.browseTo(
                            BrowserScope.CLOUD,
                            folder.id,
                            pane.breadcrumbs + BreadcrumbItem(folder.id, folder.name)
                        )
                    }
                )
            }
        }

        val audioFiles = payload?.audioFiles.orEmpty()
        if (audioFiles.isNotEmpty()) {
            item(key = "cloud-audio-header", contentType = "section_header") {
                Text(
                    "目录音频 (${audioFiles.size})",
                    style = MaterialTheme.typography.labelLarge.tabularNums(),
                    color = colors.inkSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            items(
                items = audioFiles,
                key = { "cloud-aud-${it.id}" },
                contentType = { "track_row" }
            ) { track ->
                val isActiveTrack = track.id == runtime.currentTrackId
                TrackListRow(
                    track = track,
                    isActive = isActiveTrack,
                    trailingIcon = if (isActiveTrack && runtime.isPlaying) AppIcons.Pause else AppIcons.Play,
                    trailingIconContentDescription = "试听",
                    cachedThumbnailRuntime = runtime,
                    activeArtworkBitmap = if (isActiveTrack) runtime.nowPlayingArtwork else null,
                    onPlay = {
                        if (isActiveTrack) {
                            runtime.togglePlayback()
                        } else {
                            runtime.playTrackFromCloudFolder(track, audioFiles)
                        }
                    },
                    onPlayNext = { runtime.playNext(track) },
                    playNextActionTitle = "下一首",
                    onDownload = { requestFileDownload(track) }
                )
            }
        }

        val nonAudio = payload?.let { it.videoFiles + it.otherFiles }.orEmpty()
        if (nonAudio.isNotEmpty()) {
            item(key = "cloud-other-header", contentType = "section_header") {
                Text(
                    "视频与附件 (${nonAudio.size})",
                    style = MaterialTheme.typography.labelLarge.tabularNums(),
                    color = colors.inkSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            items(
                items = nonAudio,
                key = { "cloud-other-${it.id}" },
                contentType = { "track_row" }
            ) { file ->
                val isVideo = Cloud189Protocol.isVideoFile(file.name)
                TrackListRow(
                    track = file,
                    isActive = isVideo && runtime.activeVideoTrack?.id == file.id,
                    trailingIcon = if (isVideo) AppIcons.Play else null,
                    trailingIconContentDescription = if (isVideo) "播放" else null,
                    trailingLabel = if (isVideo) null else "导出",
                    onPlay = {
                        if (isVideo) {
                            runtime.openVideoInApp(file)
                        } else {
                            requestFileDownload(file)
                        }
                    },
                    onDownload = { requestFileDownload(file) }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VideoWorkspaceContent(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    val pane = runtime.videoBrowser
    val folders = pane.payload?.folders.orEmpty()
    val videos = pane.payload?.videoFiles.orEmpty()
    var backProgress by remember { mutableFloatStateOf(0f) }

    PredictiveBackHandler(
        enabled = pane.breadcrumbs.size > 1 && runtime.activeVideoUrl == null && !runtime.isShowingNowPlayingSheet
    ) { progress ->
        try {
            progress.collect { event ->
                backProgress = event.progress
            }
            backProgress = 0f
            runtime.navigateBackInBrowser(BrowserScope.VIDEO)
        } catch (_: CancellationException) {
            backProgress = 0f
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                translationX = backProgress * 28.dp.toPx()
                alpha = 1f - backProgress * 0.08f
            },
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!(runtime.settingsValidationError ?: runtime.busyLabel ?: runtime.statusMessage).isNullOrBlank()) {
            item(key = "video-banner", contentType = "banner") { StatusNoticeBanner(runtime) }
        }

        item(key = "video-breadcrumbs", contentType = "breadcrumbs") {
            BreadcrumbAndFolderActionsBar(
                breadcrumbs = pane.breadcrumbs,
                onNavigateCrumb = { idx, crumb ->
                    runtime.browseTo(BrowserScope.VIDEO, crumb.id, pane.breadcrumbs.subList(0, idx + 1))
                },
                onResetRoot = {
                    runtime.browseTo(BrowserScope.VIDEO, null, listOf(BreadcrumbItem.ROOT))
                }
            )
        }

        items(
            items = folders,
            key = { "vid-dir-${it.id}" },
            contentType = { "folder_row" }
        ) { folder ->
            FolderListRow(
                name = folder.name,
                onClick = {
                    runtime.browseTo(
                        BrowserScope.VIDEO,
                        folder.id,
                        pane.breadcrumbs + BreadcrumbItem(folder.id, folder.name)
                    )
                }
            )
        }

        item(key = "video-header", contentType = "section_header") {
            Text(
                "当前目录视频 (${videos.size})",
                style = MaterialTheme.typography.labelLarge.tabularNums(),
                color = colors.inkSecondary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        if (videos.isEmpty()) {
            item(key = "video-empty", contentType = "empty_state") {
                Text(
                    "当前目录暂无视频文件，可进入子文件夹查找。",
                    color = colors.inkTertiary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }
        } else {
            items(
                items = videos,
                key = { "vid-item-${it.id}" },
                contentType = { "video_card" }
            ) { video ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ShapeRounded14,
                    color = colors.surface,
                    border = BorderStroke(0.5.dp, colors.separator)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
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
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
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
    }
}

@OptIn(ExperimentalLayoutApi::class)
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
        if (!(runtime.settingsValidationError ?: runtime.busyLabel ?: runtime.statusMessage).isNullOrBlank()) {
            item(key = "transfers-banner", contentType = "banner") { StatusNoticeBanner(runtime) }
        }

        item(key = "transfers-summary", contentType = "summary_card") {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = ShapeRounded14,
                color = colors.surface,
                border = BorderStroke(0.5.dp, colors.separator)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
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
                            softWrap = false,
                            modifier = Modifier.widthIn(min = 44.dp)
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
        if (allItems.isEmpty()) {
            item(key = "transfers-empty", contentType = "empty_state") {
                Text(
                    "暂无传输任务。可在「曲库」或「云盘」中将文件加入导出队列。",
                    color = colors.inkTertiary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            }
        } else {
            items(
                items = allItems,
                key = { it.id },
                contentType = { "transfer_card" }
            ) { item ->
                val pct = CloudTuneFormatters.formatPercent(item.transferredBytes, item.totalBytes)
                val pctLabel = pct?.let {
                    if (it >= 99.95) "100%" else String.format(Locale.US, "%.1f%%", it)
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ShapeRounded14,
                    color = colors.surface,
                    border = BorderStroke(0.5.dp, colors.separator)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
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
                            Text(
                                text = "${CloudTuneFormatters.formatBytes(item.bytesPerSecond)}/s",
                                style = MaterialTheme.typography.labelMedium.tabularNums(),
                                color = colors.inkSecondary,
                                fontSize = 12.sp,
                                maxLines = 1,
                                softWrap = false,
                                textAlign = TextAlign.End,
                                modifier = Modifier.widthIn(min = 44.dp)
                            )
                        }

                        if (pct != null) {
                            LinearProgressIndicator(
                                progress = { (pct / 100.0).toFloat() },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(CircleShape),
                                color = colors.accent,
                                trackColor = colors.inkPrimary.copy(alpha = 0.10f)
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
                            val pathSuffix = item.path?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                            val baseMeta = "$kindTag · ${item.localizedStateLabel}$pathSuffix"
                            Text(
                                text = baseMeta,
                                style = MaterialTheme.typography.bodySmall.tabularNums(),
                                color = colors.inkTertiary,
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (pctLabel != null) {
                                Text(
                                    text = pctLabel,
                                    style = MaterialTheme.typography.labelMedium.tabularNums(),
                                    color = colors.inkSecondary,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    textAlign = TextAlign.End,
                                    modifier = Modifier.widthIn(min = 44.dp)
                                )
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
                                    NeutralOutlineButton("重选目录") {
                                        pendingResumeTaskId = item.id
                                        launchSafPicker()
                                    }
                                }
                                if (item.canDelete) {
                                    NeutralOutlineButton("移除") { runtime.deleteTransfer(item.id) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun InAppVideoOverlay(
    runtime: CloudTuneAppRuntime,
    isInPipMode: Boolean,
    onRequestPip: () -> Unit
) {
    var showControls by remember { mutableStateOf(true) }
    var isScrubbingVideo by remember { mutableStateOf(false) }
    var videoPositionSec by remember { mutableDoubleStateOf(0.0) }
    var videoDurationSec by remember { mutableDoubleStateOf(0.0) }
    val surfaceBinding = remember {
        object {
            var attachedPlayer: androidx.media3.exoplayer.ExoPlayer? = null
        }
    }

    BackHandler(enabled = !isInPipMode) {
        runtime.closeVideoPlayer()
    }

    // Read video position once when controls appear, and ONLY poll every 200ms while video is actually playing!
    LaunchedEffect(runtime.videoPlayer, runtime.isVideoPlaying, showControls, isInPipMode) {
        if (isInPipMode || !showControls) return@LaunchedEffect
        fun samplePlayerPosition() {
            val p = runtime.videoPlayer ?: return
            if (!isScrubbingVideo) {
                videoPositionSec = (p.currentPosition.coerceAtLeast(0L)).toDouble() / 1000.0
            }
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
            val theaterColors = LocalCloudTuneColors.current
            Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(enabled = !isInPipMode) { showControls = !showControls },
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
                                keepScreenOn = true
                                surfaceBinding.attachedPlayer = runtime.videoPlayer
                                runtime.videoPlayer?.setVideoSurfaceView(this)
                            }
                        },
                        update = { surfaceView ->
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

                    if (!isInPipMode && showControls) {
                        val topOverlayInsets = WindowInsets.statusBars
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                        Row(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .background(VideoTopOverlayScrim)
                                .windowInsetsPadding(topOverlayInsets)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = runtime.activeVideoTitle ?: "视频播放",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = onRequestPip,
                                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            ) {
                                Icon(AppIcons.Pip, contentDescription = "画中画", tint = Color.White)
                            }
                            NeutralOutlineButton("关闭") { runtime.closeVideoPlayer() }
                        }

                        val bottomOverlayInsets = WindowInsets.navigationBars
                            .union(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .background(VideoBottomOverlayScrim)
                                .windowInsetsPadding(bottomOverlayInsets)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            InteractivePlayerSlider(
                                currentTimeProvider = { videoPositionSec },
                                durationProvider = { videoDurationSec },
                                onScrubStateChanged = { isScrubbingVideo = it },
                                onSeekCommitted = { sec ->
                                    val targetMs = (sec * 1000.0).toLong().coerceAtLeast(0L)
                                    videoPositionSec = sec
                                    runtime.videoPlayer?.seekTo(targetMs)
                                }
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(
                                    onClick = {
                                        val p = runtime.videoPlayer ?: return@TextButton
                                        val target = (p.currentPosition - 10_000L).coerceAtLeast(0L)
                                        p.seekTo(target)
                                        videoPositionSec = target.toDouble() / 1000.0
                                    },
                                    modifier = Modifier.sizeIn(minWidth = 56.dp, minHeight = 44.dp)
                                ) {
                                    Text("-10s", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                                Spacer(Modifier.width(16.dp))
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(CircleShape)
                                        .background(theaterColors.accent)
                                        .clickable { runtime.toggleVideoPlayback() },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = if (runtime.isVideoPlaying) AppIcons.Pause else AppIcons.Play,
                                        contentDescription = if (runtime.isVideoPlaying) "暂停" else "播放",
                                        tint = theaterColors.accentForeground,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                                Spacer(Modifier.width(16.dp))
                                TextButton(
                                    onClick = {
                                        val p = runtime.videoPlayer ?: return@TextButton
                                        val dur = p.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
                                        val target = (p.currentPosition + 10_000L).coerceAtMost(dur)
                                        p.seekTo(target)
                                        videoPositionSec = target.toDouble() / 1000.0
                                    },
                                    modifier = Modifier.sizeIn(minWidth = 56.dp, minHeight = 44.dp)
                                ) {
                                    Text("+10s", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
