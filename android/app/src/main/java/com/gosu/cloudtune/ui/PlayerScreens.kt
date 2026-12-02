package com.gosu.cloudtune.ui

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gosu.cloudtune.core.CloudTuneFormatters
import com.gosu.cloudtune.core.PlaybackRecoveryState
import com.gosu.cloudtune.media.ArtworkPalette
import com.gosu.cloudtune.media.ArtworkRGBColor
import com.gosu.cloudtune.media.LyricsDocument
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val LyricsVerticalEdgeFadeBrush = Brush.verticalGradient(
    0.0f to Color.Transparent,
    0.07f to Color.Black,
    0.91f to Color.Black,
    1.0f to Color.Transparent
)

@Composable
internal fun MiniPlayerBar(runtime: CloudTuneAppRuntime, modifier: Modifier = Modifier) {
    val colors = LocalCloudTuneColors.current
    val density = LocalDensity.current
    val swipeThresholdPx = remember(density) { with(density) { 48.dp.toPx() } }
    val track = runtime.currentTrack
    val title = runtime.nowPlayingTitle ?: track?.name ?: "选择曲目开始播放"
    val subtitle = runtime.nowPlayingArtist?.takeIf { it.isNotBlank() }
        ?: runtime.nowPlayingAlbum?.takeIf { it.isNotBlank() }
        ?: track?.folderPath?.takeIf { it.isNotBlank() }
        ?: if (track != null) "正在播放" else "轻触曲目即可开始播放"
    val canPlayPause = !(runtime.currentTrack == null && runtime.upNextQueue.isEmpty() && runtime.tracks.isEmpty())
    val showBuffering = runtime.isBuffering || runtime.loadingTrackId != null
    val hasDuration by remember(runtime) { derivedStateOf { runtime.duration > 0.0 } }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(runtime, swipeThresholdPx) {
                var cumulativeDrag = 0f
                detectHorizontalDragGestures(
                    onDragStart = { cumulativeDrag = 0f },
                    onHorizontalDrag = { _, dragAmount ->
                        cumulativeDrag += dragAmount
                    },
                    onDragCancel = { cumulativeDrag = 0f },
                    onDragEnd = {
                        val delta = cumulativeDrag
                        cumulativeDrag = 0f
                        if (delta <= -swipeThresholdPx && runtime.canSkipNext) {
                            runtime.playAdjacent(1)
                        } else if (delta >= swipeThresholdPx && runtime.canSkipPrevious) {
                            runtime.playAdjacent(-1)
                        }
                    }
                )
            }
            .clickable { runtime.isShowingNowPlayingSheet = true },
        shape = ShapeRounded14,
        color = colors.surfaceElevated,
        border = BorderStroke(0.5.dp, colors.separator)
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MineralArtworkCover(
                    bitmap = runtime.nowPlayingArtwork,
                    seedText = title,
                    size = 40.dp,
                    cornerRadius = 10.dp,
                    animateTransition = runtime.enableLiveLoops
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = title,
                            color = colors.inkPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        AudioQualityCapsule(runtime.nowPlayingQualityBadge, track, compact = true)
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.tabularNums(),
                        color = colors.inkTertiary,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = { runtime.togglePlayback() },
                    enabled = canPlayPause,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(if (canPlayPause) colors.accent else colors.accent.copy(alpha = 0.4f)),
                        contentAlignment = Alignment.Center
                    ) {
                        if (showBuffering) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(30.dp),
                                color = colors.accentForeground.copy(alpha = 0.72f),
                                strokeWidth = 2.dp
                            )
                        }
                        Icon(
                            if (runtime.isPlaying) AppIcons.Pause else AppIcons.Play,
                            contentDescription = if (runtime.isPlaying) "暂停" else "播放",
                            tint = if (canPlayPause) colors.accentForeground else colors.accentForeground.copy(alpha = 0.7f),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                IconButton(
                    onClick = { runtime.playAdjacent(1) },
                    enabled = runtime.canSkipNext,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Icon(
                        AppIcons.SkipNext,
                        contentDescription = "下一首",
                        tint = if (runtime.canSkipNext) colors.inkPrimary else colors.inkTertiary.copy(alpha = 0.45f),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            if (hasDuration) {
                LinearProgressIndicator(
                    progress = {
                        val dur = runtime.duration
                        if (dur > 0.0) (runtime.currentTime / dur).coerceIn(0.0, 1.0).toFloat() else 0f
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = colors.accent,
                    trackColor = Color.Transparent
                )
            }
        }
    }
}

private fun ArtworkRGBColor.toComposeColor(alpha: Float = 1f): Color = Color(
    red = r.toFloat().coerceIn(0f, 1f),
    green = g.toFloat().coerceIn(0f, 1f),
    blue = b.toFloat().coerceIn(0f, 1f),
    alpha = alpha.coerceIn(0f, 1f)
)

private fun blendColors(base: Color, tint: Color, ratio: Float): Color {
    val t = ratio.coerceIn(0f, 1f)
    val inv = 1f - t
    return Color(
        red = (base.red * inv + tint.red * t).coerceIn(0f, 1f),
        green = (base.green * inv + tint.green * t).coerceIn(0f, 1f),
        blue = (base.blue * inv + tint.blue * t).coerceIn(0f, 1f),
        alpha = 1f
    )
}

@Composable
internal fun rememberAmbientBackgroundBrush(
    palette: ArtworkPalette,
    colors: CloudTuneColors,
    animate: Boolean
): Brush {
    val targetTop = if (colors.isDark) {
        blendColors(Color(0xFF0E1317), palette.primary.toComposeColor(), 0.42f)
    } else {
        blendColors(Color(0xFFFAFCFE), palette.accent.toComposeColor(), 0.14f)
    }
    val targetMid = if (colors.isDark) {
        blendColors(Color(0xFF13171C), palette.secondary.toComposeColor(), 0.34f)
    } else {
        blendColors(Color(0xFFF8FAFC), palette.primary.toComposeColor(), 0.06f)
    }
    val topColor = if (animate) {
        animateColorAsState(targetTop, animationSpec = tween(420), label = "ambientTop").value
    } else {
        targetTop
    }
    val midColor = if (animate) {
        animateColorAsState(targetMid, animationSpec = tween(420), label = "ambientMid").value
    } else {
        targetMid
    }
    return remember(topColor, midColor, colors.surface) {
        Brush.verticalGradient(colors = listOf(topColor, midColor, colors.surface))
    }
}

@Composable
internal fun NowPlayingHeroArtwork(
    bitmap: Bitmap?,
    seedText: String,
    size: Dp,
    cornerRadius: Dp,
    isPlaying: Boolean,
    animateCrossfade: Boolean = false,
    pausedScale: Float = 0.90f,
    playingElevation: Dp = 16.dp,
    pausedElevation: Dp = 6.dp
) {
    val artworkScale by animateFloatAsState(
        targetValue = if (isPlaying) 1f else pausedScale,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "nowPlayingArtworkScale"
    )
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    Box(
        modifier = Modifier
            .size(size)
            .graphicsLayer {
                scaleX = artworkScale
                scaleY = artworkScale
            }
            .shadow(
                elevation = if (isPlaying) playingElevation else pausedElevation,
                shape = shape,
                clip = false
            ),
        contentAlignment = Alignment.Center
    ) {
        MineralArtworkCover(
            bitmap = bitmap,
            seedText = seedText,
            size = size,
            cornerRadius = cornerRadius,
            animateTransition = animateCrossfade
        )
    }
}

@Composable
internal fun NowPlayingPaneSwitcher(
    activeTab: NowPlayingPaneTab,
    onSelectTab: (NowPlayingPaneTab) -> Unit
) {
    val colors = LocalCloudTuneColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ShapeRounded12)
            .background(colors.surfaceSecondary.copy(alpha = if (colors.isDark) 0.85f else 0.92f))
            .border(0.5.dp, colors.separator, ShapeRounded12)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val tabs = remember {
            listOf(
                Triple(NowPlayingPaneTab.QUEUE, "待播队列", AppIcons.QueueList),
                Triple(NowPlayingPaneTab.LYRICS, "同步歌词", AppIcons.Lyrics)
            )
        }
        for ((tab, label, icon) in tabs) {
            val selected = activeTab == tab
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 36.dp)
                    .clip(ShapeRounded9)
                    .background(if (selected) colors.surfaceElevated else Color.Transparent)
                    .then(
                        if (selected) Modifier.border(0.5.dp, colors.rowActiveBorder, ShapeRounded9) else Modifier
                    )
                    .clickable { onSelectTab(tab) }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (selected) colors.accent else colors.inkSecondary,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = label,
                    color = if (selected) colors.accent else colors.inkSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
internal fun SyncedLyricsSection(
    lyricsDocument: LyricsDocument,
    currentTimeProvider: () -> Double,
    isLoadingLyrics: Boolean,
    enableLiveLoops: Boolean,
    onSeekToLine: (Double) -> Unit,
    compact: Boolean = false,
    modifier: Modifier = Modifier
) {
    val colors = LocalCloudTuneColors.current
    if (isLoadingLyrics && lyricsDocument.lines.isEmpty()) {
        Box(
            modifier = modifier.padding(16.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "正在载入同步歌词...",
                color = colors.inkSecondary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium
            )
        }
        return
    }

    if (lyricsDocument.lines.isEmpty()) {
        Box(
            modifier = modifier.padding(20.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = AppIcons.Lyrics,
                    contentDescription = null,
                    tint = colors.inkTertiary,
                    modifier = Modifier.size(28.dp)
                )
                Text(
                    text = "当前曲目暂无内嵌或同目录 .lrc 歌词",
                    color = colors.inkSecondary,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
            }
        }
        return
    }

    val activeIndexState by remember(lyricsDocument, currentTimeProvider) {
        derivedStateOf { lyricsDocument.activeLineIndex(currentTimeProvider()) }
    }
    val activeIndex = activeIndexState
    val initialAnchor = (activeIndex ?: 0).let { (it - 1).coerceAtLeast(0) }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialAnchor)
    val coroutineScope = rememberCoroutineScope()
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    var isUserScrollingPaused by remember(lyricsDocument) { mutableStateOf(false) }
    var manualBrowseSeq by remember(lyricsDocument) { mutableIntStateOf(0) }

    LaunchedEffect(isDragged) {
        if (isDragged && lyricsDocument.isSynchronized) {
            isUserScrollingPaused = true
            manualBrowseSeq += 1
        }
    }

    LaunchedEffect(isDragged, listState.isScrollInProgress, manualBrowseSeq, isUserScrollingPaused) {
        if (!isDragged && !listState.isScrollInProgress && manualBrowseSeq > 0 && isUserScrollingPaused) {
            delay(5_000L)
            isUserScrollingPaused = false
        }
    }

    LaunchedEffect(activeIndex, lyricsDocument, isUserScrollingPaused) {
        if (!isUserScrollingPaused && activeIndex != null && activeIndex in lyricsDocument.lines.indices) {
            val viewportH = listState.layoutInfo.viewportSize.height
            val targetIdx = if (viewportH > 0) activeIndex else (activeIndex - 1).coerceAtLeast(0)
            val scrollOffset = if (viewportH > 0) -(viewportH / 3) else 0
            if (enableLiveLoops) {
                runCatching { listState.animateScrollToItem(targetIdx, scrollOffset) }
            } else {
                runCatching { listState.scrollToItem(targetIdx, scrollOffset) }
            }
        }
    }

    Box(modifier = modifier) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .drawWithContent {
                    drawContent()
                    drawRect(brush = LyricsVerticalEdgeFadeBrush, blendMode = BlendMode.DstIn)
                },
            contentPadding = PaddingValues(top = 14.dp, bottom = 52.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)
        ) {
            itemsIndexed(
                items = lyricsDocument.lines,
                key = { _, line -> "lyric-line-${line.id}" },
                contentType = { _, _ -> "lyric_line" }
            ) { idx, line ->
                val isSynced = lyricsDocument.isSynchronized
                val isCurrent = isSynced && idx == activeIndex
                val isPassed = isSynced && activeIndex != null && idx < activeIndex
                val lineStart = line.startTimeSeconds

                val primaryColor = when {
                    isCurrent -> colors.inkPrimary
                    !isSynced -> colors.inkPrimary.copy(alpha = 0.88f)
                    isPassed -> colors.inkSecondary.copy(alpha = 0.52f)
                    else -> colors.inkSecondary.copy(alpha = 0.78f)
                }
                val secondaryColor = when {
                    isCurrent -> colors.accent
                    isPassed -> colors.inkTertiary.copy(alpha = 0.52f)
                    else -> colors.inkTertiary.copy(alpha = 0.76f)
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ShapeRounded14)
                        .background(
                            if (isCurrent) colors.rowActiveSurface else Color.Transparent
                        )
                        .then(
                            if (isCurrent) Modifier.border(0.5.dp, colors.rowActiveBorder, ShapeRounded14) else Modifier
                        )
                        .clickable(enabled = lineStart != null) {
                            if (lineStart != null) {
                                isUserScrollingPaused = false
                                onSeekToLine(lineStart)
                            }
                        }
                        .padding(
                            horizontal = if (compact) 12.dp else 14.dp,
                            vertical = if (isCurrent) 10.dp else 7.dp
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (isCurrent) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .height(if (!line.secondaryText.isNullOrBlank()) 34.dp else 20.dp)
                                .clip(CircleShape)
                                .background(colors.accent)
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = line.primaryText,
                            color = primaryColor,
                            fontSize = if (isCurrent) {
                                if (compact) 16.sp else 17.5.sp
                            } else {
                                if (compact) 14.sp else 15.sp
                            },
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                            lineHeight = if (isCurrent) 23.sp else 20.sp
                        )
                        if (!line.secondaryText.isNullOrBlank()) {
                            Text(
                                text = line.secondaryText,
                                color = secondaryColor,
                                fontSize = if (isCurrent) 13.sp else 12.sp,
                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                lineHeight = 17.5.sp
                            )
                        }
                    }
                    if (lineStart != null && isCurrent) {
                        Text(
                            text = CloudTuneFormatters.formatClock(lineStart),
                            style = MaterialTheme.typography.labelSmall.tabularNums(),
                            color = colors.accent,
                            fontSize = 11.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = isUserScrollingPaused && lyricsDocument.isSynchronized && activeIndex != null,
            enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 2 },
            exit = fadeOut(tween(160)) + slideOutVertically(tween(160)) { it / 2 },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 8.dp, bottom = 10.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = colors.accent,
                shadowElevation = 4.dp,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClickLabel = "回到当前歌词行") {
                        isUserScrollingPaused = false
                        val target = activeIndex ?: return@clickable
                        if (target in lyricsDocument.lines.indices) {
                            val viewportH = listState.layoutInfo.viewportSize.height
                            val scrollOffset = if (viewportH > 0) -(viewportH / 3) else 0
                            coroutineScope.launch {
                                runCatching { listState.animateScrollToItem(target, scrollOffset) }
                            }
                        }
                    }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.ReturnCurrent,
                        contentDescription = null,
                        tint = colors.accentForeground,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "回到当前行",
                        color = colors.accentForeground,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

@Composable
internal fun UpcomingQueuePaneContent(
    runtime: CloudTuneAppRuntime,
    keyPrefix: String,
    compact: Boolean
) {
    val colors = LocalCloudTuneColors.current
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "待播队列 (${runtime.upcomingTracks.size})",
                style = MaterialTheme.typography.titleSmall.tabularNums(),
                color = colors.inkPrimary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.weight(1f)
            )
            if (runtime.upNextQueue.isNotEmpty()) {
                TextButton(onClick = { runtime.clearUpNextQueue() }) {
                    Text(
                        "清空插播",
                        color = colors.accent,
                        fontSize = if (compact) 12.sp else 12.5.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = if (compact) PaddingValues(0.dp) else PaddingValues(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)
        ) {
            items(
                items = runtime.upcomingTracks,
                key = { "$keyPrefix-${it.id}" },
                contentType = { "track_row" }
            ) { upcoming ->
                val isManual = runtime.isManualUpNext(upcoming.id)
                TrackListRow(
                    track = upcoming,
                    isActive = false,
                    trailingLabel = if (isManual) "插播" else "待播",
                    cachedThumbnailRuntime = runtime,
                    onPlay = { runtime.playFromUpcomingQueue(upcoming) },
                    onPlayNext = if (isManual) ({ runtime.removeFromQueue(upcoming.id) }) else if (!compact) ({ runtime.playNext(upcoming) }) else null,
                    playNextActionTitle = if (isManual) (if (compact) "移出" else "移出插播") else if (!compact) "下一首" else null
                )
            }
        }
    }
}

private fun shouldShowNowPlayingNoticeBanner(runtime: CloudTuneAppRuntime): Boolean {
    val hasMessage = !(runtime.busyLabel ?: runtime.statusMessage).isNullOrBlank()
    if (!hasMessage) return false
    if (runtime.statusKind == StatusKind.ERROR) return true
    return runtime.recoveryState == PlaybackRecoveryState.BUFFERING_RETRY ||
        runtime.recoveryState == PlaybackRecoveryState.WAITING_FOR_NETWORK ||
        runtime.recoveryState == PlaybackRecoveryState.ONLINE_BACKOFF_RETRY ||
        runtime.recoveryState == PlaybackRecoveryState.RECOVERING_POSITION ||
        runtime.recoveryState == PlaybackRecoveryState.FAILED_PERMANENT
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NowPlayingFullSheetContent(
    runtime: CloudTuneAppRuntime,
    applySystemInsets: Boolean = true,
    onCollapse: () -> Unit
) {
    SideEffect {
        nowPlayingSheetRecomposeCountForTesting += 1
    }
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val screenHeightDp = config.screenHeightDp
    val screenWidthDp = config.screenWidthDp
    val isShortLandscape = screenHeightDp < 620
    val isTwoColumnLandscape = isShortLandscape && screenWidthDp >= 560
    val isCompactHeight = screenHeightDp < 820
    val track = runtime.currentTrack
    val title = runtime.nowPlayingTitle ?: track?.name ?: "未选择曲目"
    val artistLine = listOfNotNull(
        runtime.nowPlayingArtist?.takeIf { it.isNotBlank() },
        (runtime.nowPlayingAlbum ?: track?.folderPath)?.takeIf { it.isNotBlank() }
    ).joinToString(" · ").ifBlank { "CloudTune" }
    val safeInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val ambientBrush = rememberAmbientBackgroundBrush(
        palette = runtime.artworkPalette,
        colors = colors,
        animate = runtime.enableLiveLoops
    )
    val rootModifier = if (applySystemInsets) {
        Modifier
            .fillMaxSize()
            .background(ambientBrush)
            .windowInsetsPadding(safeInsets)
    } else {
        Modifier
            .fillMaxSize()
            .background(ambientBrush)
    }

    Column(
        modifier = rootModifier.padding(horizontal = 20.dp, vertical = if (isTwoColumnLandscape) 8.dp else 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (isTwoColumnLandscape) 8.dp else if (isCompactHeight) 10.dp else 13.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onCollapse,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Icon(AppIcons.ChevronDown, contentDescription = "收起", tint = colors.inkPrimary)
            }
            Text(
                "正在播放",
                color = colors.inkSecondary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = { openSystemAudioOutputSwitcher(context, runtime) },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Icon(AppIcons.SpeakerWave, contentDescription = "音频输出设备", tint = colors.inkPrimary)
            }
        }

        if (shouldShowNowPlayingNoticeBanner(runtime)) {
            StatusNoticeBanner(runtime)
        }

        if (isTwoColumnLandscape) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(0.46f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        NowPlayingHeroArtwork(
                            bitmap = runtime.nowPlayingArtwork,
                            seedText = title,
                            size = 76.dp,
                            cornerRadius = 16.dp,
                            isPlaying = runtime.isPlaying,
                            animateCrossfade = runtime.enableLiveLoops,
                            pausedScale = 0.92f,
                            playingElevation = 8.dp,
                            pausedElevation = 3.dp
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = title,
                                color = colors.inkPrimary,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                itemVerticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = artistLine,
                                    color = colors.inkSecondary,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                AudioQualityCapsule(runtime.nowPlayingQualityBadge, track, compact = true)
                            }
                        }
                    }

                    InteractivePlayerSlider(
                        currentTimeProvider = { runtime.currentTime },
                        durationProvider = { runtime.duration },
                        onScrubStateChanged = { runtime.isUserScrubbing = it },
                        onSeekCommitted = { runtime.seekTo(it) }
                    )

                    PlaybackTransportControlsBar(
                        runtime = runtime,
                        primaryButtonSize = 48.dp,
                        primaryIconSize = 22.dp,
                        skipIconSize = 24.dp,
                        touchMinSize = 44.dp
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(0.54f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    NowPlayingPaneSwitcher(
                        activeTab = runtime.nowPlayingPaneTab,
                        onSelectTab = { runtime.nowPlayingPaneTab = it }
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        when (runtime.nowPlayingPaneTab) {
                            NowPlayingPaneTab.QUEUE -> {
                                UpcomingQueuePaneContent(
                                    runtime = runtime,
                                    keyPrefix = "sheet-land-q",
                                    compact = true
                                )
                            }
                            NowPlayingPaneTab.LYRICS -> {
                                SyncedLyricsSection(
                                    lyricsDocument = runtime.lyricsDocument,
                                    currentTimeProvider = { runtime.currentTime },
                                    isLoadingLyrics = runtime.isLoadingLyrics,
                                    enableLiveLoops = runtime.enableLiveLoops,
                                    onSeekToLine = { runtime.seekTo(it) },
                                    compact = true,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }
                }
            }
        } else {
            if (isShortLandscape) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    NowPlayingHeroArtwork(
                        bitmap = runtime.nowPlayingArtwork,
                        seedText = title,
                        size = 56.dp,
                        cornerRadius = 14.dp,
                        isPlaying = runtime.isPlaying,
                        animateCrossfade = runtime.enableLiveLoops,
                        pausedScale = 0.92f,
                        playingElevation = 8.dp,
                        pausedElevation = 3.dp
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = title,
                            color = colors.inkPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = artistLine,
                                color = colors.inkSecondary,
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            AudioQualityCapsule(runtime.nowPlayingQualityBadge, track)
                        }
                    }
                }
            } else {
                val heroSize = if (isCompactHeight) {
                    if (runtime.nowPlayingPaneTab == NowPlayingPaneTab.LYRICS) 136.dp else 164.dp
                } else {
                    if (runtime.nowPlayingPaneTab == NowPlayingPaneTab.LYRICS) 184.dp else 208.dp
                }
                NowPlayingHeroArtwork(
                    bitmap = runtime.nowPlayingArtwork,
                    seedText = title,
                    size = heroSize,
                    cornerRadius = 24.dp,
                    isPlaying = runtime.isPlaying,
                    animateCrossfade = runtime.enableLiveLoops
                )

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = title,
                            color = colors.inkPrimary,
                            fontSize = 18.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            textAlign = TextAlign.Center,
                            overflow = TextOverflow.Ellipsis
                        )
                        AudioQualityCapsule(runtime.nowPlayingQualityBadge, track)
                    }
                    Text(
                        text = artistLine,
                        color = colors.inkSecondary,
                        fontSize = 13.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            InteractivePlayerSlider(
                currentTimeProvider = { runtime.currentTime },
                durationProvider = { runtime.duration },
                onScrubStateChanged = { runtime.isUserScrubbing = it },
                onSeekCommitted = { runtime.seekTo(it) }
            )

            PlaybackTransportControlsBar(
                runtime = runtime,
                primaryButtonSize = 58.dp,
                primaryIconSize = 26.dp,
                skipIconSize = 28.dp,
                touchMinSize = 48.dp
            )

            NowPlayingPaneSwitcher(
                activeTab = runtime.nowPlayingPaneTab,
                onSelectTab = { runtime.nowPlayingPaneTab = it }
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                when (runtime.nowPlayingPaneTab) {
                    NowPlayingPaneTab.QUEUE -> {
                        UpcomingQueuePaneContent(
                            runtime = runtime,
                            keyPrefix = "sheet-q",
                            compact = false
                        )
                    }
                    NowPlayingPaneTab.LYRICS -> {
                        SyncedLyricsSection(
                            lyricsDocument = runtime.lyricsDocument,
                            currentTimeProvider = { runtime.currentTime },
                            isLoadingLyrics = runtime.isLoadingLyrics,
                            enableLiveLoops = runtime.enableLiveLoops,
                            onSeekToLine = { runtime.seekTo(it) },
                            compact = false,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun TabletNowPlayingQueuePane(
    runtime: CloudTuneAppRuntime,
    modifier: Modifier = Modifier,
    contentInsets: WindowInsets = WindowInsets(0)
) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    val track = runtime.currentTrack
    val title = runtime.nowPlayingTitle ?: track?.name ?: "未选择曲目"
    val subtitle = listOfNotNull(
        runtime.nowPlayingArtist?.takeIf { it.isNotBlank() },
        (runtime.nowPlayingAlbum ?: track?.folderPath)?.takeIf { it.isNotBlank() }
    ).joinToString(" · ").ifBlank { "选择左侧曲目即可播放" }
    val ambientBrush = rememberAmbientBackgroundBrush(
        palette = runtime.artworkPalette,
        colors = colors,
        animate = runtime.enableLiveLoops
    )

    Column(
        modifier = modifier
            .background(ambientBrush)
            .windowInsetsPadding(contentInsets)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(ShapeRounded14)
                    .clickable(onClickLabel = "展开正在播放详情") { runtime.isShowingNowPlayingSheet = true },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                NowPlayingHeroArtwork(
                    bitmap = runtime.nowPlayingArtwork,
                    seedText = title,
                    size = 64.dp,
                    cornerRadius = 14.dp,
                    isPlaying = runtime.isPlaying,
                    animateCrossfade = runtime.enableLiveLoops,
                    pausedScale = 0.92f,
                    playingElevation = 8.dp,
                    pausedElevation = 3.dp
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = title,
                        color = colors.inkPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subtitle,
                        color = colors.inkSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    AudioQualityCapsule(runtime.nowPlayingQualityBadge, track)
                }
            }
            IconButton(
                onClick = { openSystemAudioOutputSwitcher(context, runtime) },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Icon(AppIcons.SpeakerWave, contentDescription = "音频输出", tint = colors.inkSecondary)
            }
        }

        if (shouldShowNowPlayingNoticeBanner(runtime)) {
            StatusNoticeBanner(runtime)
        }

        InteractivePlayerSlider(
            currentTimeProvider = { runtime.currentTime },
            durationProvider = { runtime.duration },
            onScrubStateChanged = { runtime.isUserScrubbing = it },
            onSeekCommitted = { runtime.seekTo(it) }
        )

        PlaybackTransportControlsBar(
            runtime = runtime,
            primaryButtonSize = 48.dp,
            primaryIconSize = 22.dp,
            skipIconSize = 24.dp,
            touchMinSize = 48.dp,
            horizontalArrangement = Arrangement.SpaceBetween
        )

        NowPlayingPaneSwitcher(
            activeTab = runtime.nowPlayingPaneTab,
            onSelectTab = { runtime.nowPlayingPaneTab = it }
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            when (runtime.nowPlayingPaneTab) {
                NowPlayingPaneTab.QUEUE -> {
                    UpcomingQueuePaneContent(
                        runtime = runtime,
                        keyPrefix = "tab-q",
                        compact = true
                    )
                }
                NowPlayingPaneTab.LYRICS -> {
                    SyncedLyricsSection(
                        lyricsDocument = runtime.lyricsDocument,
                        currentTimeProvider = { runtime.currentTime },
                        isLoadingLyrics = runtime.isLoadingLyrics,
                        enableLiveLoops = runtime.enableLiveLoops,
                        onSeekToLine = { runtime.seekTo(it) },
                        compact = true,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}
