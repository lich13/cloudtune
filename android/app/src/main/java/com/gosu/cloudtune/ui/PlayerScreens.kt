package com.gosu.cloudtune.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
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
import com.gosu.cloudtune.core.LoopMode
import com.gosu.cloudtune.core.PlaybackRecoveryState
import com.gosu.cloudtune.media.ArtworkPalette
import com.gosu.cloudtune.media.ArtworkRGBColor
import com.gosu.cloudtune.media.LyricsDocument
import kotlinx.coroutines.delay

private val LyricsVerticalEdgeFadeBrush = Brush.verticalGradient(
    0.0f to Color.Transparent,
    0.07f to Color.Black,
    0.91f to Color.Black,
    1.0f to Color.Transparent
)

/** True whenever playback was requested but sound isn't flowing yet. */
private val CloudTuneAppRuntime.showsBufferingRing: Boolean
    get() = isBuffering ||
        loadingTrackId != null ||
        recoveryState == PlaybackRecoveryState.BUFFERING_RETRY ||
        recoveryState == PlaybackRecoveryState.RECOVERING_POSITION

private val CloudTuneAppRuntime.nowPlayingCredits: String
    get() = listOfNotNull(
        nowPlayingArtist?.takeIf { it.isNotBlank() },
        (nowPlayingAlbum ?: currentTrack?.folderPath)?.takeIf { it.isNotBlank() }
    ).joinToString(" · ")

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

    Surface(
        onClick = { runtime.isShowingNowPlayingSheet = true },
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
            // Drawn over the bottom edge, inset past the rounded corners; reads the clock in the draw phase only.
            .drawWithContent {
                drawContent()
                val duration = runtime.duration
                if (duration > 0.0) {
                    val inset = 14.dp.toPx()
                    val y = size.height - 1.dp.toPx()
                    val fraction = (runtime.currentTime / duration).coerceIn(0.0, 1.0).toFloat()
                    drawLine(
                        color = colors.accent,
                        start = Offset(inset, y),
                        end = Offset(inset + (size.width - inset * 2) * fraction, y),
                        strokeWidth = 2.dp.toPx()
                    )
                }
            },
        shape = ShapeRounded14,
        color = colors.surfaceElevated,
        border = BorderStroke(0.5.dp, colors.separator)
    ) {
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
                animateTransition = true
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
            PlayPauseButton(
                isPlaying = runtime.isPlaying,
                size = 36.dp,
                enabled = runtime.canTogglePlayback,
                isPending = runtime.showsBufferingRing,
                onClick = { runtime.togglePlayback() }
            )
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

/** Artwork-tinted backdrop. The colors are read while drawing, so a track change repaints without recomposing the page. */
@Composable
private fun Modifier.ambientBackground(palette: ArtworkPalette): Modifier {
    val colors = LocalCloudTuneColors.current
    val top = animateColorAsState(
        targetValue = if (colors.isDark) {
            blendColors(Color(0xFF0E1317), palette.primary.toComposeColor(), 0.42f)
        } else {
            blendColors(Color(0xFFFAFCFE), palette.accent.toComposeColor(), 0.14f)
        },
        animationSpec = tween(420),
        label = "ambientTop"
    )
    val middle = animateColorAsState(
        targetValue = if (colors.isDark) {
            blendColors(Color(0xFF13171C), palette.secondary.toComposeColor(), 0.34f)
        } else {
            blendColors(Color(0xFFF8FAFC), palette.primary.toComposeColor(), 0.06f)
        },
        animationSpec = tween(420),
        label = "ambientMiddle"
    )
    return drawBehind { drawRect(Brush.verticalGradient(listOf(top.value, middle.value, colors.surface))) }
}

@Composable
private fun NowPlayingArtwork(runtime: CloudTuneAppRuntime, size: Dp) {
    val isHero = size > 100.dp
    val artworkScale by animateFloatAsState(
        targetValue = if (runtime.isPlaying) 1f else if (isHero) 0.90f else 0.92f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "nowPlayingArtworkScale"
    )
    val cornerRadius = if (isHero) 24.dp else 14.dp
    Box(
        modifier = Modifier
            .size(size)
            .graphicsLayer {
                scaleX = artworkScale
                scaleY = artworkScale
            }
            .shadow(
                elevation = (if (runtime.isPlaying) 16.dp else 6.dp) / (if (isHero) 1 else 2),
                shape = RoundedCornerShape(cornerRadius),
                clip = false
            )
    ) {
        MineralArtworkCover(
            bitmap = runtime.nowPlayingArtwork,
            seedText = runtime.nowPlayingTitle ?: runtime.currentTrack?.name.orEmpty(),
            size = size,
            cornerRadius = cornerRadius,
            animateTransition = true
        )
    }
}

@Composable
private fun NowPlayingHero(runtime: CloudTuneAppRuntime, artworkSize: Dp) {
    val colors = LocalCloudTuneColors.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        NowPlayingArtwork(runtime, artworkSize)
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(5.dp),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = runtime.nowPlayingTitle ?: runtime.currentTrack?.name ?: "未选择曲目",
                color = colors.inkPrimary,
                fontSize = 18.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                textAlign = TextAlign.Center,
                overflow = TextOverflow.Ellipsis
            )
            AudioQualityCapsule(runtime.nowPlayingQualityBadge, runtime.currentTrack)
        }
        Text(
            text = runtime.nowPlayingCredits.ifBlank { "CloudTune" },
            color = colors.inkSecondary,
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun CompactNowPlayingHeader(
    runtime: CloudTuneAppRuntime,
    artworkSize: Dp,
    modifier: Modifier = Modifier,
    titleMaxLines: Int = 1,
    emptyCredits: String = "CloudTune"
) {
    val colors = LocalCloudTuneColors.current
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        NowPlayingArtwork(runtime, artworkSize)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = runtime.nowPlayingTitle ?: runtime.currentTrack?.name ?: "未选择曲目",
                color = colors.inkPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                maxLines = titleMaxLines,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = runtime.nowPlayingCredits.ifBlank { emptyCredits },
                    color = colors.inkSecondary,
                    fontSize = 12.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                AudioQualityCapsule(runtime.nowPlayingQualityBadge, runtime.currentTrack, compact = true)
            }
        }
    }
}

@Composable
private fun NowPlayingSlider(runtime: CloudTuneAppRuntime) {
    InteractivePlayerSlider(
        itemKey = runtime.currentTrackId,
        currentTimeProvider = { runtime.currentTime },
        durationProvider = { runtime.duration },
        onSeekCommitted = { runtime.seekTo(it) }
    )
}

@Composable
private fun PlaybackTransportControlsBar(runtime: CloudTuneAppRuntime, large: Boolean = false) {
    val colors = LocalCloudTuneColors.current
    val touchTarget = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
    val skipIcon = Modifier.size(if (large) 28.dp else 24.dp)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = { runtime.toggleShuffle() }, modifier = touchTarget) {
            Icon(
                AppIcons.Shuffle,
                contentDescription = "随机播放",
                tint = if (runtime.shuffle) colors.accent else colors.inkTertiary
            )
        }
        IconButton(
            onClick = { runtime.playAdjacent(-1) },
            enabled = runtime.canSkipPrevious,
            modifier = touchTarget
        ) {
            Icon(
                AppIcons.SkipPrevious,
                contentDescription = "上一首",
                tint = if (runtime.canSkipPrevious) colors.inkPrimary else colors.inkTertiary.copy(alpha = 0.4f),
                modifier = skipIcon
            )
        }
        PlayPauseButton(
            isPlaying = runtime.isPlaying,
            size = if (large) 58.dp else 48.dp,
            enabled = runtime.canTogglePlayback,
            isPending = runtime.showsBufferingRing,
            onClick = { runtime.togglePlayback() }
        )
        IconButton(
            onClick = { runtime.playAdjacent(1) },
            enabled = runtime.canSkipNext,
            modifier = touchTarget
        ) {
            Icon(
                AppIcons.SkipNext,
                contentDescription = "下一首",
                tint = if (runtime.canSkipNext) colors.inkPrimary else colors.inkTertiary.copy(alpha = 0.4f),
                modifier = skipIcon
            )
        }
        IconButton(onClick = { runtime.cycleLoopMode() }, modifier = touchTarget) {
            Icon(
                imageVector = if (runtime.loopMode == LoopMode.ONE) AppIcons.RepeatOne else AppIcons.Repeat,
                contentDescription = runtime.loopMode.label,
                tint = if (runtime.loopMode != LoopMode.OFF) colors.accent else colors.inkTertiary
            )
        }
    }
}

/** Queue / lyrics switcher with the selected pane filling the space below it. */
@Composable
private fun NowPlayingPane(runtime: CloudTuneAppRuntime, compact: Boolean, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                NowPlayingPaneTab.QUEUE -> UpcomingQueuePaneContent(runtime = runtime, compact = compact)
                NowPlayingPaneTab.LYRICS -> SyncedLyricsSection(
                    lyricsDocument = runtime.lyricsDocument,
                    currentTimeProvider = { runtime.currentTime },
                    isLoadingLyrics = runtime.isLoadingLyrics,
                    onSeekToLine = { runtime.seekTo(it) },
                    compact = compact,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@Composable
private fun NowPlayingPaneSwitcher(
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
            .padding(3.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SegmentTab(AppIcons.QueueList, "待播队列", activeTab == NowPlayingPaneTab.QUEUE, Modifier.weight(1f)) {
            onSelectTab(NowPlayingPaneTab.QUEUE)
        }
        SegmentTab(AppIcons.Lyrics, "同步歌词", activeTab == NowPlayingPaneTab.LYRICS, Modifier.weight(1f)) {
            onSelectTab(NowPlayingPaneTab.LYRICS)
        }
    }
}

@Composable
private fun SyncedLyricsSection(
    lyricsDocument: LyricsDocument,
    currentTimeProvider: () -> Double,
    isLoadingLyrics: Boolean,
    onSeekToLine: (Double) -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier
) {
    val colors = LocalCloudTuneColors.current
    if (lyricsDocument.lines.isNotEmpty()) {
        // Keyed so another track's lyrics never inherit the previous scroll position.
        key(lyricsDocument) {
            LyricsLines(lyricsDocument, currentTimeProvider, onSeekToLine, compact, modifier)
        }
        return
    }
    Column(
        modifier = modifier.padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)
    ) {
        if (!isLoadingLyrics) {
            Icon(
                imageVector = AppIcons.Lyrics,
                contentDescription = null,
                tint = colors.inkTertiary,
                modifier = Modifier.size(28.dp)
            )
        }
        Text(
            text = if (isLoadingLyrics) "正在载入同步歌词..." else "当前曲目暂无内嵌或同目录 .lrc 歌词",
            color = colors.inkSecondary,
            fontSize = 13.sp,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun LyricsLines(
    lyricsDocument: LyricsDocument,
    currentTimeProvider: () -> Double,
    onSeekToLine: (Double) -> Unit,
    compact: Boolean,
    modifier: Modifier
) {
    val colors = LocalCloudTuneColors.current
    val isSynced = lyricsDocument.isSynchronized
    val activeIndex by remember(currentTimeProvider) {
        derivedStateOf { lyricsDocument.activeLineIndex(currentTimeProvider()) }
    }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = activeIndex ?: 0)
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    var isUserScrollingPaused by remember { mutableStateOf(false) }
    var manualBrowseSeq by remember { mutableIntStateOf(0) }

    LaunchedEffect(isDragged) {
        if (isDragged && isSynced) {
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

    LaunchedEffect(activeIndex, isUserScrollingPaused) {
        val target = activeIndex
        if (target != null && !isUserScrollingPaused) listState.animateScrollToItem(target)
    }

    BoxWithConstraints(modifier = modifier) {
        // The top padding is the anchor: a line scrolled to offset 0 rests one third down the viewport,
        // and the matching bottom padding lets even the last line reach it.
        val contentPadding = if (isSynced) {
            PaddingValues(top = maxHeight / 3, bottom = maxHeight * 2 / 3)
        } else {
            PaddingValues(top = 14.dp, bottom = 52.dp)
        }
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .drawWithContent {
                    drawContent()
                    drawRect(brush = LyricsVerticalEdgeFadeBrush, blendMode = BlendMode.DstIn)
                },
            contentPadding = contentPadding,
            verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 4.dp)
        ) {
            itemsIndexed(
                items = lyricsDocument.lines,
                key = { _, line -> "lyric-line-${line.id}" },
                contentType = { _, _ -> "lyric_line" }
            ) { idx, line ->
                val active = activeIndex
                val isCurrent = isSynced && idx == active
                val isPassed = isSynced && active != null && idx < active
                val lineStart = line.startTimeSeconds
                val primaryColor by animateColorAsState(
                    targetValue = when {
                        isCurrent || !isSynced -> colors.inkPrimary
                        isPassed -> colors.inkTertiary
                        else -> colors.inkSecondary
                    },
                    animationSpec = tween(260),
                    label = "lyricPrimary"
                )
                val secondaryColor by animateColorAsState(
                    targetValue = when {
                        isCurrent -> colors.accent
                        isPassed -> colors.inkTertiary.copy(alpha = 0.85f)
                        else -> colors.inkTertiary
                    },
                    animationSpec = tween(260),
                    label = "lyricSecondary"
                )
                // Emphasis is drawn, not laid out: every line keeps its metrics, so nothing reflows when the line changes.
                val scale = animateFloatAsState(if (isCurrent) 1.06f else 1f, tween(260), label = "lyricScale")

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ShapeRounded14)
                        .clickable(enabled = lineStart != null) {
                            if (lineStart != null) {
                                isUserScrollingPaused = false
                                onSeekToLine(lineStart)
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Column(
                        modifier = Modifier
                            // Leaves room for the scaled line to grow to the right without clipping.
                            .fillMaxWidth(0.94f)
                            .graphicsLayer {
                                scaleX = scale.value
                                scaleY = scale.value
                                transformOrigin = TransformOrigin(0f, 0.5f)
                            },
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = line.primaryText,
                            color = primaryColor,
                            fontSize = if (compact) 15.sp else 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            lineHeight = if (compact) 20.sp else 23.sp
                        )
                        if (!line.secondaryText.isNullOrBlank()) {
                            Text(
                                text = line.secondaryText,
                                color = secondaryColor,
                                fontSize = if (compact) 12.sp else 13.sp,
                                fontWeight = FontWeight.Medium,
                                lineHeight = 17.5.sp
                            )
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = isUserScrollingPaused && activeIndex != null,
            enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 2 },
            exit = fadeOut(tween(160)) + slideOutVertically(tween(160)) { it / 2 },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 8.dp, bottom = 2.dp)
        ) {
            Surface(
                onClick = { isUserScrollingPaused = false },
                shape = CircleShape,
                color = colors.accent,
                shadowElevation = 4.dp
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
private fun UpcomingQueuePaneContent(runtime: CloudTuneAppRuntime, compact: Boolean) {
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
                        fontSize = 12.5.sp,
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
            contentPadding = PaddingValues(bottom = if (compact) 0.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)
        ) {
            items(
                items = runtime.upcomingTracks,
                key = { it.id },
                contentType = { "track_row" }
            ) { upcoming ->
                TrackListRow(
                    track = upcoming,
                    isActive = false,
                    runtime = runtime,
                    onPlay = { runtime.playFromUpcomingQueue(upcoming) }
                ) {
                    if (runtime.isManualUpNext(upcoming.id)) {
                        RowLabel("插播")
                        IconButton(onClick = { runtime.removeFromQueue(upcoming.id) }) {
                            Icon(
                                AppIcons.Close,
                                contentDescription = "移出插播",
                                tint = colors.inkSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    } else if (!compact) {
                        TextButton(onClick = { runtime.playNext(upcoming) }) { RowLabel("下一首") }
                    }
                }
            }
        }
    }
}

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
    val isShort = config.screenHeightDp < 620
    val isTwoColumn = config.screenWidthDp >= 840 || (isShort && config.screenWidthDp >= 560)
    val spacing = if (isShort) 8.dp else 12.dp
    val insets = if (applySystemInsets) WindowInsets.systemBars.union(WindowInsets.displayCutout) else WindowInsets(0)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .ambientBackground(runtime.artworkPalette)
            .windowInsetsPadding(insets)
            .padding(horizontal = 20.dp, vertical = spacing),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(spacing)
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

        val notice = runtime.statusNotice
        if (notice != null && (runtime.statusKind == StatusKind.ERROR || runtime.isRecoveringPlayback)) {
            StatusNoticeBanner(notice, onDismiss = { runtime.setStatus(null) })
        }

        if (isTwoColumn) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(if (isShort) 20.dp else 40.dp)
            ) {
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(0.46f)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.Center
                ) {
                    val artworkSize = minOf(maxWidth, maxHeight / 2)
                    Column(verticalArrangement = Arrangement.spacedBy(spacing)) {
                        if (isShort) {
                            CompactNowPlayingHeader(runtime, artworkSize = 76.dp, titleMaxLines = 2)
                        } else {
                            NowPlayingHero(runtime, artworkSize)
                        }
                        NowPlayingSlider(runtime)
                        PlaybackTransportControlsBar(runtime, large = !isShort)
                    }
                }
                NowPlayingPane(
                    runtime = runtime,
                    compact = isShort,
                    modifier = Modifier
                        .weight(0.54f)
                        .fillMaxHeight()
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .widthIn(max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(spacing)
            ) {
                Box(Modifier.animateContentSize()) {
                    // Lyrics need the height more than the artwork does.
                    if (isShort || runtime.nowPlayingPaneTab == NowPlayingPaneTab.LYRICS) {
                        CompactNowPlayingHeader(runtime, artworkSize = 56.dp)
                    } else {
                        NowPlayingHero(runtime, artworkSize = if (config.screenHeightDp < 820) 164.dp else 208.dp)
                    }
                }
                NowPlayingSlider(runtime)
                PlaybackTransportControlsBar(runtime, large = true)
                NowPlayingPane(runtime = runtime, compact = false, modifier = Modifier.weight(1f))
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
    Column(
        modifier = modifier
            .ambientBackground(runtime.artworkPalette)
            .windowInsetsPadding(contentInsets)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CompactNowPlayingHeader(
                runtime = runtime,
                artworkSize = 64.dp,
                emptyCredits = "选择左侧曲目即可播放",
                modifier = Modifier
                    .weight(1f)
                    .clip(ShapeRounded14)
                    .clickable(onClickLabel = "展开正在播放详情") { runtime.isShowingNowPlayingSheet = true }
            )
            IconButton(
                onClick = { openSystemAudioOutputSwitcher(context, runtime) },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Icon(AppIcons.SpeakerWave, contentDescription = "音频输出", tint = colors.inkSecondary)
            }
        }
        NowPlayingSlider(runtime)
        PlaybackTransportControlsBar(runtime)
        NowPlayingPane(runtime = runtime, compact = true, modifier = Modifier.weight(1f))
    }
}
