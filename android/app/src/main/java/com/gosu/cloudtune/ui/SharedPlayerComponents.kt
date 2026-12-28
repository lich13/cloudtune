package com.gosu.cloudtune.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gosu.cloudtune.core.BreadcrumbItem
import com.gosu.cloudtune.core.Cloud189Protocol
import com.gosu.cloudtune.core.CloudTuneFormatters
import com.gosu.cloudtune.core.LoopMode
import com.gosu.cloudtune.core.PlaybackRecoveryState
import com.gosu.cloudtune.core.TrackSummary
import kotlinx.coroutines.delay

internal val ShapeRounded6 = RoundedCornerShape(6.dp)
internal val ShapeRounded8 = RoundedCornerShape(8.dp)
internal val ShapeRounded9 = RoundedCornerShape(9.dp)
internal val ShapeRounded10 = RoundedCornerShape(10.dp)
internal val ShapeRounded12 = RoundedCornerShape(12.dp)
internal val ShapeRounded14 = RoundedCornerShape(14.dp)
internal val ShapeRounded15 = RoundedCornerShape(15.dp)
internal val ShapeRounded16 = RoundedCornerShape(16.dp)
internal val ShapeRounded18 = RoundedCornerShape(18.dp)

private val BrandPineBackdropBrush = Brush.linearGradient(
    colors = listOf(
        Color(0xFF1F5848),
        Color(0xFF143C31),
        Color(0xFF0A201A)
    )
)

private val MineralDarkToneBrushes = listOf(
    Brush.linearGradient(listOf(Color(0xFF223730), Color(0xFF172526))),
    Brush.linearGradient(listOf(Color(0xFF232F3A), Color(0xFF171E28))),
    Brush.linearGradient(listOf(Color(0xFF2C302D), Color(0xFF1C2020))),
    Brush.linearGradient(listOf(Color(0xFF243433), Color(0xFF182224)))
)

private val MineralLightToneBrushes = listOf(
    Brush.linearGradient(listOf(Color(0xFFDCEBE6), Color(0xFFCCE0DA))),
    Brush.linearGradient(listOf(Color(0xFFDDE5EE), Color(0xFFCFD9E6))),
    Brush.linearGradient(listOf(Color(0xFFE4E7E3), Color(0xFFD6DBD5))),
    Brush.linearGradient(listOf(Color(0xFFD9E7E5), Color(0xFFCADCD9)))
)

@Composable
internal fun rememberSafDirectoryLauncher(
    runtime: CloudTuneAppRuntime,
    context: Context,
    onTreeSaved: (String) -> Unit
): () -> Unit {
    val latestOnTreeSaved by rememberUpdatedState(onTreeSaved)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runtime.onSafTreeSelected(context, uri) { savedTreeUri ->
                latestOnTreeSaved(savedTreeUri)
            }
        }
    }
    return remember(launcher) { { launcher.launch(null) } }
}

/** Progress (0..1) of the system back gesture; [onBack] runs once the gesture is committed. */
@Composable
internal fun rememberPredictiveBackProgress(enabled: Boolean, onBack: () -> Unit): FloatState {
    val backProgress = remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler(enabled = enabled) { events ->
        try {
            events.collect { backProgress.floatValue = it.progress }
            onBack()
        } finally {
            backProgress.floatValue = 0f
        }
    }
    return backProgress
}

internal fun Modifier.predictiveBackPreview(progress: FloatState): Modifier = graphicsLayer {
    translationX = progress.floatValue * 28.dp.toPx()
    alpha = 1f - progress.floatValue * 0.08f
}

@Composable
internal fun PineActionButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val colors = LocalCloudTuneColors.current
    Box(
        modifier = modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(ShapeRounded12)
            .background(if (enabled) colors.accent else colors.accent.copy(alpha = 0.45f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = colors.accentForeground,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun NeutralOutlineButton(
    text: String,
    modifier: Modifier = Modifier,
    isActive: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val colors = LocalCloudTuneColors.current
    val bg = if (isActive) colors.rowActiveSurface else colors.surfaceSecondary
    val border = if (isActive) colors.rowActiveBorder else colors.separator
    val fg = when {
        !enabled -> colors.inkTertiary.copy(alpha = 0.5f)
        isActive -> colors.accent
        else -> colors.inkPrimary
    }
    Box(
        modifier = modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(ShapeRounded12)
            .background(bg)
            .border(1.dp, border, ShapeRounded12)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun UncommittedDraftBadge(label: String = "未保存草稿") {
    val colors = LocalCloudTuneColors.current
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(colors.accentSoft)
            .border(0.5.dp, colors.rowActiveBorder, CircleShape)
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(
            text = label,
            color = colors.accent,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
fun CloudTuneBrandMark(
    size: Dp,
    cornerRadius: Dp = size * 0.26f
) {
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    Box(
        modifier = Modifier
            .size(size)
            .shadow(elevation = 6.dp, shape = shape, clip = false)
            .clip(shape)
            .background(BrandPineBackdropBrush)
            .border(0.75.dp, Color(0xFF6BC4A6).copy(alpha = 0.38f), shape),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val minDim = this.size.minDimension
            val center = Offset(this.size.width * 0.5f, this.size.height * 0.5f)
            val discRadius = minDim * 0.43f
            val grooveOuter = minDim * 0.36f
            val grooveInner = minDim * 0.28f

            drawCircle(
                color = Color(0xFF071712).copy(alpha = 0.52f),
                radius = discRadius,
                center = center
            )
            drawCircle(
                color = Color(0xFF6BC4A6).copy(alpha = 0.30f),
                radius = discRadius,
                center = center,
                style = Stroke(width = 1.dp.toPx())
            )
            drawCircle(
                color = Color(0xFF58A88F).copy(alpha = 0.20f),
                radius = grooveOuter,
                center = center,
                style = Stroke(width = 0.75.dp.toPx())
            )
            drawCircle(
                color = Color(0xFF58A88F).copy(alpha = 0.16f),
                radius = grooveInner,
                center = center,
                style = Stroke(width = 0.75.dp.toPx())
            )
            val arcRectTopLeft = Offset(center.x - grooveOuter, center.y - grooveOuter)
            val arcSize = Size(grooveOuter * 2f, grooveOuter * 2f)
            drawArc(
                color = Color(0xFFE8C27A).copy(alpha = 0.34f),
                startAngle = 200f,
                sweepAngle = 52f,
                useCenter = false,
                topLeft = arcRectTopLeft,
                size = arcSize,
                style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round)
            )
            drawArc(
                color = Color(0xFF6BC4A6).copy(alpha = 0.36f),
                startAngle = 20f,
                sweepAngle = 48f,
                useCenter = false,
                topLeft = arcRectTopLeft,
                size = arcSize,
                style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round)
            )
        }
        Icon(
            imageVector = AppIcons.BrandCloudNote,
            contentDescription = "CloudTune",
            tint = Color(0xFFFAF7F0),
            modifier = Modifier.size(size * 0.54f)
        )
    }
}

@Composable
internal fun AudioQualityCapsule(
    qualityBadge: String?,
    track: TrackSummary?,
    compact: Boolean = false
) {
    val label = if (compact) {
        track?.takeIf { it.isLosslessAudio }?.fileExtensionUpper
            ?: qualityBadge?.substringAfterLast('·')?.trim()?.takeIf { it.isNotEmpty() }
    } else {
        qualityBadge?.trim()?.takeIf { it.isNotEmpty() }
            ?: track?.qualityBadge?.trim()?.takeIf { it.isNotEmpty() }
            ?: track?.takeIf { it.isLosslessAudio }?.fileExtensionUpper
    } ?: return
    val colors = LocalCloudTuneColors.current
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(colors.accentSoft)
            .border(0.5.dp, colors.rowActiveBorder, CircleShape)
            .padding(
                horizontal = if (compact) 7.dp else 9.dp,
                vertical = if (compact) 2.dp else 3.dp
            )
    ) {
        // System body font with tabular numerals only (`tnum`) rather than all-monospace
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.tabularNums(),
            color = colors.accent,
            fontSize = if (compact) 10.sp else 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun MineralArtworkCover(
    bitmap: Bitmap?,
    seedText: String,
    size: Dp = 44.dp,
    cornerRadius: Dp = 12.dp,
    isVideo: Boolean = false,
    fillAspectSquare: Boolean = false,
    isActiveBorder: Boolean = false,
    imageBitmapOverride: ImageBitmap? = null,
    animateTransition: Boolean = false,
    overlay: (@Composable BoxScope.() -> Unit)? = null
) {
    val colors = LocalCloudTuneColors.current
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    val borderColor = if (isActiveBorder) colors.rowActiveBorder else colors.separator
    val boxSizingModifier = if (fillAspectSquare) {
        Modifier.fillMaxWidth().aspectRatio(1f)
    } else {
        Modifier.size(size)
    }
    val bucket = (seedText.hashCode() and 0x7FFFFFFF) % 4
    val toneBrush = if (colors.isDark) MineralDarkToneBrushes[bucket] else MineralLightToneBrushes[bucket]
    val resolvedImageBitmap = imageBitmapOverride ?: remember(bitmap) { bitmap?.asImageBitmap() }

    Box(
        modifier = boxSizingModifier
            .clip(shape)
            .border(0.5.dp, borderColor, shape),
        contentAlignment = Alignment.Center
    ) {
        if (animateTransition) {
            Crossfade(
                targetState = resolvedImageBitmap to seedText,
                animationSpec = tween(durationMillis = 280),
                label = "artworkCoverCrossfade"
            ) { (img, _) ->
                MineralArtworkSurface(
                    imageBitmap = img,
                    toneBrush = toneBrush,
                    accent = colors.accent,
                    isDark = colors.isDark,
                    isVideo = isVideo,
                    fillAspectSquare = fillAspectSquare,
                    size = size
                )
            }
        } else {
            MineralArtworkSurface(
                imageBitmap = resolvedImageBitmap,
                toneBrush = toneBrush,
                accent = colors.accent,
                isDark = colors.isDark,
                isVideo = isVideo,
                fillAspectSquare = fillAspectSquare,
                size = size
            )
        }
        overlay?.invoke(this)
    }
}

@Composable
private fun MineralArtworkSurface(
    imageBitmap: ImageBitmap?,
    toneBrush: Brush,
    accent: Color,
    isDark: Boolean,
    isVideo: Boolean,
    fillAspectSquare: Boolean,
    size: Dp
) {
    if (imageBitmap != null) {
        Image(
            bitmap = imageBitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(toneBrush),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val rOuter = this.size.minDimension * 0.33f
                val rInner = this.size.minDimension * 0.19f
                drawCircle(
                    color = accent.copy(alpha = if (isDark) 0.34f else 0.24f),
                    radius = rOuter,
                    style = Stroke(width = 2.dp.toPx())
                )
                drawCircle(
                    color = accent.copy(alpha = if (isDark) 0.22f else 0.16f),
                    radius = rInner,
                    style = Stroke(width = 1.dp.toPx())
                )
            }
            Icon(
                imageVector = if (isVideo) AppIcons.Video else AppIcons.Music,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(if (fillAspectSquare) 38.dp else (size * 0.36f))
            )
        }
    }
}

@Composable
internal fun CachedTrackArtworkCover(
    trackId: String,
    coverFileId: String?,
    explicitBitmap: Bitmap?,
    seedText: String,
    runtime: CloudTuneAppRuntime?,
    size: Dp = 44.dp,
    cornerRadius: Dp = 12.dp,
    isVideo: Boolean = false,
    fillAspectSquare: Boolean = false,
    isActiveBorder: Boolean = false,
    overlay: (@Composable BoxScope.() -> Unit)? = null
) {
    // Seeded from memory so a row scrolled back into view never draws the placeholder first, and kept
    // while the live artwork is shown so the row doesn't flash when playback moves on.
    var cachedThumb by remember(trackId, coverFileId) {
        mutableStateOf(if (isVideo) null else runtime?.peekCachedArtworkThumbnail(trackId, coverFileId))
    }
    LaunchedEffect(trackId, coverFileId, explicitBitmap == null, runtime) {
        if (cachedThumb == null && explicitBitmap == null && !isVideo && runtime != null && runtime.enableLiveLoops) {
            cachedThumb = runtime.loadCachedArtworkThumbnail(trackId, coverFileId)
        }
    }
    MineralArtworkCover(
        bitmap = explicitBitmap,
        imageBitmapOverride = if (explicitBitmap == null) cachedThumb else null,
        seedText = seedText,
        size = size,
        cornerRadius = cornerRadius,
        isVideo = isVideo,
        fillAspectSquare = fillAspectSquare,
        isActiveBorder = isActiveBorder,
        overlay = overlay
    )
}

@Composable
internal fun PlaybackTransportControlsBar(
    runtime: CloudTuneAppRuntime,
    primaryButtonSize: Dp,
    primaryIconSize: Dp,
    skipIconSize: Dp,
    touchMinSize: Dp = 48.dp,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.SpaceEvenly
) {
    val colors = LocalCloudTuneColors.current
    val canPlayPause = runtime.canTogglePlayback
    val showBuffering = runtime.isBuffering ||
        runtime.loadingTrackId != null ||
        runtime.recoveryState == PlaybackRecoveryState.BUFFERING_RETRY ||
        runtime.recoveryState == PlaybackRecoveryState.RECOVERING_POSITION
    val loopContentDesc = when (runtime.loopMode) {
        LoopMode.OFF -> "不循环"
        LoopMode.ALL -> "列表循环"
        LoopMode.ONE -> "单曲循环"
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            onClick = { runtime.toggleShuffle() },
            modifier = Modifier.sizeIn(minWidth = touchMinSize, minHeight = touchMinSize)
        ) {
            Icon(
                AppIcons.Shuffle,
                contentDescription = "随机播放",
                tint = if (runtime.shuffle) colors.accent else colors.inkTertiary
            )
        }
        IconButton(
            onClick = { runtime.playAdjacent(-1) },
            enabled = runtime.canSkipPrevious,
            modifier = Modifier.sizeIn(minWidth = touchMinSize, minHeight = touchMinSize)
        ) {
            Icon(
                AppIcons.SkipPrevious,
                contentDescription = "上一首",
                tint = if (runtime.canSkipPrevious) colors.inkPrimary else colors.inkTertiary.copy(alpha = 0.4f),
                modifier = Modifier.size(skipIconSize)
            )
        }
        Box(
            modifier = Modifier
                .size(primaryButtonSize)
                .clip(CircleShape)
                .background(if (canPlayPause) colors.accent else colors.accent.copy(alpha = 0.4f))
                .clickable(enabled = canPlayPause) { runtime.togglePlayback() },
            contentAlignment = Alignment.Center
        ) {
            if (showBuffering) {
                CircularProgressIndicator(
                    modifier = Modifier.size(primaryButtonSize - 8.dp),
                    color = colors.accentForeground.copy(alpha = 0.72f),
                    strokeWidth = 2.dp
                )
            }
            Icon(
                if (runtime.isPlaying) AppIcons.Pause else AppIcons.Play,
                contentDescription = if (runtime.isPlaying) "暂停" else "播放",
                tint = colors.accentForeground,
                modifier = Modifier.size(primaryIconSize)
            )
        }
        IconButton(
            onClick = { runtime.playAdjacent(1) },
            enabled = runtime.canSkipNext,
            modifier = Modifier.sizeIn(minWidth = touchMinSize, minHeight = touchMinSize)
        ) {
            Icon(
                AppIcons.SkipNext,
                contentDescription = "下一首",
                tint = if (runtime.canSkipNext) colors.inkPrimary else colors.inkTertiary.copy(alpha = 0.4f),
                modifier = Modifier.size(skipIconSize)
            )
        }
        IconButton(
            onClick = { runtime.cycleLoopMode() },
            modifier = Modifier.sizeIn(minWidth = touchMinSize, minHeight = touchMinSize)
        ) {
            Icon(
                imageVector = if (runtime.loopMode == LoopMode.ONE) AppIcons.RepeatOne else AppIcons.Repeat,
                contentDescription = loopContentDesc,
                tint = if (runtime.loopMode != LoopMode.OFF) colors.accent else colors.inkTertiary
            )
        }
    }
}

@Composable
internal fun InteractivePlayerSlider(
    itemKey: Any?,
    currentTimeProvider: () -> Double,
    durationProvider: () -> Double,
    onSeekCommitted: (Double) -> Unit
) {
    val colors = LocalCloudTuneColors.current
    val currentTime = currentTimeProvider()
    val duration = durationProvider()
    val safeDuration = duration.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    var scrubbingValue by remember(itemKey) { mutableStateOf<Float?>(null) }
    var showRemainingTime by remember { mutableStateOf(true) }
    val shownSeconds = scrubbingValue?.toDouble() ?: currentTime.coerceIn(0.0, maxOf(0.0, safeDuration))
    val rightClockText = if (showRemainingTime && safeDuration > 0.0) {
        val remaining = (safeDuration - shownSeconds).coerceAtLeast(0.0)
        "-${CloudTuneFormatters.formatClock(remaining)}"
    } else {
        CloudTuneFormatters.formatClock(safeDuration)
    }
    val clockStyle = MaterialTheme.typography.labelSmall.tabularNums()

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        // Keyed: when the item changes mid-drag the gesture is dropped instead of seeking the next item.
        key(itemKey) {
            Slider(
                value = if (safeDuration > 0.0) shownSeconds.toFloat().coerceIn(0f, safeDuration.toFloat()) else 0f,
                onValueChange = { next ->
                    if (safeDuration > 0.0) {
                        scrubbingValue = next
                    }
                },
                onValueChangeFinished = {
                    val target = scrubbingValue?.toDouble()
                    scrubbingValue = null
                    if (target != null && safeDuration > 0.0) {
                        onSeekCommitted(target)
                    }
                },
                valueRange = 0f..(if (safeDuration > 0.0) safeDuration.toFloat() else 1f),
                enabled = safeDuration > 0.0,
                colors = SliderDefaults.colors(
                    thumbColor = colors.accent,
                    activeTrackColor = colors.accent,
                    inactiveTrackColor = colors.inkPrimary.copy(alpha = 0.16f),
                    disabledThumbColor = colors.inkTertiary.copy(alpha = 0.72f),
                    disabledActiveTrackColor = colors.accent.copy(alpha = 0.45f),
                    disabledInactiveTrackColor = colors.inkPrimary.copy(alpha = 0.16f)
                )
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                CloudTuneFormatters.formatClock(shownSeconds),
                style = clockStyle,
                color = colors.inkTertiary,
                fontSize = 11.5.sp,
                maxLines = 1,
                softWrap = false
            )
            Box(
                modifier = Modifier
                    .sizeIn(minWidth = 48.dp, minHeight = 36.dp)
                    .clip(ShapeRounded6)
                    .clickable(
                        enabled = safeDuration > 0.0,
                        onClickLabel = if (showRemainingTime) "切换显示总时长" else "切换显示剩余时间"
                    ) {
                        showRemainingTime = !showRemainingTime
                    }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Text(
                    rightClockText,
                    style = clockStyle,
                    color = colors.inkTertiary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

internal data class StatusNotice(val message: String, val isError: Boolean, val canDismiss: Boolean)

internal val CloudTuneAppRuntime.statusNotice: StatusNotice?
    get() {
        settingsValidationError?.takeIf { it.isNotBlank() }?.let { return StatusNotice(it, isError = true, canDismiss = false) }
        busyLabel?.takeIf { it.isNotBlank() }?.let { return StatusNotice(it, isError = false, canDismiss = false) }
        return statusMessage?.takeIf { it.isNotBlank() }?.let {
            StatusNotice(it, isError = statusKind == StatusKind.ERROR, canDismiss = true)
        }
    }

/** True while playback recovery is running or has given up, i.e. while its notice still applies. */
internal val CloudTuneAppRuntime.isRecoveringPlayback: Boolean
    get() = recoveryState != PlaybackRecoveryState.IDLE && recoveryState != PlaybackRecoveryState.PLAYING

/**
 * Notice slot outside the scrolling page: an item inserted at the top of a keyed `LazyColumn` lands
 * above the viewport and is never seen. Plain info notices clear themselves; errors and ongoing
 * playback recovery stay until resolved or dismissed.
 */
@Composable
internal fun StatusNoticeSlot(runtime: CloudTuneAppRuntime, contentPadding: PaddingValues) {
    val message = runtime.statusMessage
    val isTransient = !message.isNullOrBlank() &&
        runtime.statusKind == StatusKind.INFO &&
        runtime.busyLabel == null &&
        !runtime.isRecoveringPlayback
    LaunchedEffect(message, isTransient) {
        if (isTransient) {
            delay(4_000L)
            runtime.setStatus(null)
        }
    }
    AnimatedContent(
        targetState = runtime.statusNotice,
        transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
        modifier = Modifier.fillMaxWidth(),
        label = "statusNotice"
    ) { notice ->
        if (notice != null) {
            Box(Modifier.padding(contentPadding)) { StatusNoticeBanner(notice, onDismiss = { runtime.setStatus(null) }) }
        }
    }
}

@Composable
internal fun StatusNoticeBanner(notice: StatusNotice, onDismiss: () -> Unit) {
    val colors = LocalCloudTuneColors.current
    val (message, isError, canDismiss) = notice

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShapeRounded10,
        color = if (isError) colors.destructive.copy(alpha = if (colors.isDark) 0.18f else 0.10f) else colors.noticeBackground,
        border = BorderStroke(1.dp, if (isError) colors.destructive.copy(alpha = 0.35f) else colors.rowActiveBorder.copy(alpha = 0.4f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = if (canDismiss) 4.dp else 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = message,
                color = colors.inkPrimary,
                fontSize = 12.5.sp,
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 3.dp)
            )
            if (canDismiss) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.Close,
                        contentDescription = "关闭提示",
                        tint = colors.inkSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BreadcrumbAndFolderActionsBar(
    breadcrumbs: List<BreadcrumbItem>,
    onNavigateCrumb: (Int, BreadcrumbItem) -> Unit,
    actions: (@Composable FlowRowScope.() -> Unit)? = null
) {
    val colors = LocalCloudTuneColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShapeRounded14,
        color = colors.surface,
        border = BorderStroke(0.5.dp, colors.separator)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LazyRow(
                state = rememberLazyListState(initialFirstVisibleItemIndex = breadcrumbs.lastIndex.coerceAtLeast(0)),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                itemsIndexed(
                    items = breadcrumbs,
                    key = { idx, crumb -> "crumb-$idx-${crumb.id ?: "root"}" },
                    contentType = { _, _ -> "breadcrumb_chip" }
                ) { idx, crumb ->
                    val isCurrent = idx == breadcrumbs.lastIndex
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .minimumInteractiveComponentSize()
                            .clip(CircleShape)
                            .clickable(onClickLabel = if (isCurrent) "刷新" else null) { onNavigateCrumb(idx, crumb) }
                            .padding(vertical = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = 36.dp)
                                .clip(CircleShape)
                                .background(if (isCurrent) colors.accentSoft else colors.surfaceSecondary)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = crumb.name,
                                color = if (isCurrent) colors.accent else colors.inkPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            if (actions != null) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = actions
                )
            }
        }
    }
}

@Composable
internal fun FolderListRow(name: String, onClick: () -> Unit) {
    val colors = LocalCloudTuneColors.current
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .sizeIn(minHeight = 52.dp)
            .clickable(onClick = onClick),
        shape = ShapeRounded12,
        color = colors.surface,
        border = BorderStroke(0.5.dp, colors.separator)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(AppIcons.Folder, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
            Text(
                text = name,
                color = colors.inkPrimary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = AppIcons.ChevronRight,
                contentDescription = "打开目录",
                tint = colors.inkTertiary,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
internal fun TrackListRow(
    track: TrackSummary,
    isActive: Boolean,
    trailingLabel: String? = null,
    trailingIcon: ImageVector? = null,
    trailingIconContentDescription: String? = null,
    cachedThumbnailRuntime: CloudTuneAppRuntime? = null,
    activeArtworkBitmap: Bitmap? = null,
    onPlay: () -> Unit,
    onPlayNext: (() -> Unit)? = null,
    playNextActionTitle: String? = null,
    onDownload: (() -> Unit)? = null
) {
    val colors = LocalCloudTuneColors.current
    val isVideo = Cloud189Protocol.isVideoFile(track.name)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .sizeIn(minHeight = 56.dp)
            .clickable(onClick = onPlay),
        shape = ShapeRounded12,
        color = if (isActive) colors.rowActiveSurface else colors.surface,
        border = BorderStroke(if (isActive) 1.dp else 0.5.dp, if (isActive) colors.rowActiveBorder else colors.separator)
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            CachedTrackArtworkCover(
                trackId = track.id,
                coverFileId = track.coverFileId,
                explicitBitmap = if (isActive) activeArtworkBitmap else null,
                seedText = track.name,
                runtime = cachedThumbnailRuntime,
                size = 38.dp,
                cornerRadius = 8.dp,
                isVideo = isVideo
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = track.title?.takeIf { it.isNotBlank() } ?: track.name,
                        color = if (isActive) colors.accent else colors.inkPrimary,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    AudioQualityCapsule(track.qualityBadge, track, compact = true)
                }
                val rowSubtitle = remember(track.displayArtist, track.folderPath, track.sizeBytes) {
                    listOfNotNull(
                        track.displayArtist,
                        track.folderPath.takeIf { it.isNotBlank() },
                        CloudTuneFormatters.formatBytes(track.sizeBytes)
                    ).joinToString(" · ")
                }
                Text(
                    text = rowSubtitle,
                    style = MaterialTheme.typography.bodySmall.tabularNums(),
                    color = colors.inkTertiary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (trailingIcon != null) {
                Icon(
                    imageVector = trailingIcon,
                    contentDescription = trailingIconContentDescription,
                    tint = if (isActive) colors.accent else colors.inkSecondary,
                    modifier = Modifier.size(16.dp)
                )
            } else if (!trailingLabel.isNullOrBlank()) {
                Text(
                    text = trailingLabel,
                    color = if (isActive) colors.accent else colors.inkSecondary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }

            if (onPlayNext != null && !playNextActionTitle.isNullOrBlank()) {
                TextButton(
                    onClick = onPlayNext,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Text(playNextActionTitle, color = colors.inkSecondary, fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                }
            }

            if (onDownload != null) {
                IconButton(
                    onClick = onDownload,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Icon(AppIcons.Transfers, contentDescription = "下载导出", tint = colors.inkSecondary, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}
