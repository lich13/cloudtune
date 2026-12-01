package com.gosu.cloudtune.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.MediaRouter2
import android.os.Build
import android.provider.Settings
import android.view.SurfaceView
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.util.UnstableApi
import com.gosu.cloudtune.core.AppearanceMode
import com.gosu.cloudtune.core.BreadcrumbItem
import com.gosu.cloudtune.core.BrowserPaneState
import com.gosu.cloudtune.core.BrowserScope
import com.gosu.cloudtune.core.Cloud189Constants
import com.gosu.cloudtune.core.Cloud189Protocol
import com.gosu.cloudtune.core.CloudTuneFormatters
import com.gosu.cloudtune.core.LoopMode
import com.gosu.cloudtune.core.ModuleTab
import com.gosu.cloudtune.core.PlaybackMode
import com.gosu.cloudtune.core.TrackSummary
import com.gosu.cloudtune.media.ArtworkPalette
import com.gosu.cloudtune.media.ArtworkRGBColor
import com.gosu.cloudtune.media.LyricsDocument
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal var nowPlayingSheetRecomposeCountForTesting: Int = 0

internal fun shouldUseTabletThreePaneLayout(screenWidthDp: Int, screenHeightDp: Int): Boolean =
    screenWidthDp >= 840 && screenHeightDp >= 500

private val PhonePrimaryTabs = listOf(ModuleTab.MUSIC, ModuleTab.VIDEO, ModuleTab.CLOUD, ModuleTab.TRANSFERS)

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private fun showMediaRouter2SystemOutputSwitcher(context: Context): Boolean {
    return runCatching {
        MediaRouter2.getInstance(context).showSystemOutputSwitcher()
    }.getOrDefault(false)
}

private fun openSystemAudioOutputSwitcher(context: Context, runtime: CloudTuneAppRuntime) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        if (showMediaRouter2SystemOutputSwitcher(context)) return
    }
    val candidates = listOf(
        Intent("com.android.settings.panel.action.MEDIA_OUTPUT").apply {
            putExtra("com.android.settings.panel.extra.PACKAGE_NAME", context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        },
        Intent(Settings.Panel.ACTION_VOLUME).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        },
        Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    )
    for (intent in candidates) {
        if (runCatching { context.startActivity(intent) }.isSuccess) {
            return
        }
    }
    runtime.setStatus("无法打开音频输出切换面板，请在系统控制中心切换蓝牙或扬声器。", StatusKind.ERROR)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudTuneRootApp(
    viewModel: CloudTuneViewModel,
    isInPipMode: Boolean = false,
    onRequestVideoPip: () -> Unit = {}
) {
    val runtime = viewModel.runtime
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, runtime) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> runtime.setUiForegroundVisible(true)
                Lifecycle.Event.ON_STOP -> runtime.setUiForegroundVisible(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val systemDark = isSystemInDarkTheme()
    val useDark = when (runtime.themeMode) {
        AppearanceMode.LIGHT -> false
        AppearanceMode.DARK -> true
        AppearanceMode.SYSTEM -> systemDark
    }
    val config = LocalConfiguration.current
    val isTablet = shouldUseTabletThreePaneLayout(config.screenWidthDp, config.screenHeightDp)
    val effectiveSystemBarsDark = resolveEffectiveSystemBarsDark(
        themeMode = runtime.themeMode,
        systemDark = systemDark,
        isInAppVideoVisible = runtime.activeVideoUrl != null,
        isInPipMode = isInPipMode
    )

    CloudTuneTheme(
        darkTheme = useDark,
        dynamicColor = runtime.dynamicColorEnabled,
        systemBarsDark = effectiveSystemBarsDark
    ) {
        val colors = LocalCloudTuneColors.current
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.canvas)
        ) {
            if (isInPipMode && runtime.activeVideoUrl != null) {
                InAppVideoOverlay(
                    runtime = runtime,
                    isInPipMode = true,
                    onRequestPip = onRequestVideoPip
                )
            } else {
                if (!runtime.isAuthenticated) {
                    LoginStageScreen(runtime)
                } else if (isTablet) {
                    TabletWorkspaceScaffold(runtime)
                } else {
                    PhoneWorkspaceScaffold(runtime)
                }

                if (runtime.isShowingNowPlayingSheet && runtime.isAuthenticated) {
                    if (runtime.enableLiveLoops) {
                        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                        ModalBottomSheet(
                            onDismissRequest = { runtime.isShowingNowPlayingSheet = false },
                            sheetState = sheetState,
                            sheetMaxWidth = Dp.Unspecified,
                            shape = RectangleShape,
                            containerColor = Color.Transparent,
                            dragHandle = null,
                            contentWindowInsets = { WindowInsets(0) },
                            properties = ModalBottomSheetProperties(
                                isAppearanceLightStatusBars = !colors.isDark,
                                isAppearanceLightNavigationBars = !colors.isDark
                            )
                        ) {
                            SyncDialogSystemBars(darkBackground = colors.isDark)
                            NowPlayingFullSheetContent(
                                runtime = runtime,
                                applySystemInsets = true,
                                onCollapse = { runtime.isShowingNowPlayingSheet = false }
                            )
                        }
                    } else {
                        Surface(
                            modifier = Modifier.fillMaxSize(),
                            color = colors.surface
                        ) {
                            NowPlayingFullSheetContent(
                                runtime = runtime,
                                applySystemInsets = true,
                                onCollapse = { runtime.isShowingNowPlayingSheet = false }
                            )
                        }
                    }
                }

                if (runtime.isShowingWebLoginDialog) {
                    TianyiOfficialWebLoginDialog(runtime)
                }

                if (runtime.activeVideoUrl != null) {
                    InAppVideoOverlay(
                        runtime = runtime,
                        isInPipMode = false,
                        onRequestPip = onRequestVideoPip
                    )
                }

                runtime.pendingExternalVideoAction?.let { pending ->
                    AlertDialog(
                        onDismissRequest = { runtime.pendingExternalVideoAction = null },
                        title = { Text("外部播放器打开", fontWeight = FontWeight.Bold) },
                        text = {
                            Text("该视频尚未完整缓存至本地。您可以先缓存至本地以获得最佳兼容性，或将本地代理流交给已安装的视频播放器。")
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                runtime.downloadVideoAndOpenExternally(context, pending.video)
                            }) {
                                Text("先缓存再打开")
                            }
                        },
                        dismissButton = {
                            Row {
                                if (pending.streamUrl != null) {
                                    TextButton(onClick = {
                                        runtime.launchLoopbackStreamInVideoApp(context, pending)
                                    }) {
                                        Text("直接串流打开")
                                    }
                                }
                                TextButton(onClick = { runtime.pendingExternalVideoAction = null }) {
                                    Text("取消")
                                }
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun PineActionButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val colors = LocalCloudTuneColors.current
    Box(
        modifier = modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(RoundedCornerShape(12.dp))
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
private fun NeutralOutlineButton(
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
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(12.dp))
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
private fun UncommittedDraftBadge(label: String = "未保存草稿") {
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
    val shape = RoundedCornerShape(cornerRadius)
    val pineBackdrop = Brush.linearGradient(
        colors = listOf(
            Color(0xFF1F5848),
            Color(0xFF143C31),
            Color(0xFF0A201A)
        )
    )
    Box(
        modifier = Modifier
            .size(size)
            .shadow(elevation = 6.dp, shape = shape, clip = false)
            .clip(shape)
            .background(pineBackdrop)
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
private fun AudioQualityCapsule(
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
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.tabularNums(),
            color = colors.accent,
            fontSize = if (compact) 10.sp else 10.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MineralArtworkCover(
    bitmap: android.graphics.Bitmap?,
    seedText: String,
    size: Dp = 44.dp,
    cornerRadius: Dp = 12.dp,
    isVideo: Boolean = false,
    fillAspectSquare: Boolean = false,
    isActiveBorder: Boolean = false,
    overlay: (@Composable androidx.compose.foundation.layout.BoxScope.() -> Unit)? = null
) {
    val colors = LocalCloudTuneColors.current
    val shape = RoundedCornerShape(cornerRadius)
    val borderColor = if (isActiveBorder) colors.rowActiveBorder else colors.separator
    val boxSizingModifier = if (fillAspectSquare) {
        Modifier.fillMaxWidth().aspectRatio(1f)
    } else {
        Modifier.size(size)
    }
    val bucket = (seedText.hashCode() and 0x7FFFFFFF) % 4
    val tonePair = if (colors.isDark) {
        when (bucket) {
            0 -> Color(0xFF223730) to Color(0xFF172526)
            1 -> Color(0xFF232F3A) to Color(0xFF171E28)
            2 -> Color(0xFF2C302D) to Color(0xFF1C2020)
            else -> Color(0xFF243433) to Color(0xFF182224)
        }
    } else {
        when (bucket) {
            0 -> Color(0xFFDCEBE6) to Color(0xFFCCE0DA)
            1 -> Color(0xFFDDE5EE) to Color(0xFFCFD9E6)
            2 -> Color(0xFFE4E7E3) to Color(0xFFD6DBD5)
            else -> Color(0xFFD9E7E5) to Color(0xFFCADCD9)
        }
    }
    Box(
        modifier = boxSizingModifier
            .clip(shape)
            .border(0.5.dp, borderColor, shape),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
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
                    .background(Brush.linearGradient(listOf(tonePair.first, tonePair.second))),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val rOuter = this.size.minDimension * 0.33f
                    val rInner = this.size.minDimension * 0.19f
                    drawCircle(
                        color = colors.accent.copy(alpha = if (colors.isDark) 0.34f else 0.24f),
                        radius = rOuter,
                        style = Stroke(width = 2.dp.toPx())
                    )
                    drawCircle(
                        color = colors.accent.copy(alpha = if (colors.isDark) 0.22f else 0.16f),
                        radius = rInner,
                        style = Stroke(width = 1.dp.toPx())
                    )
                }
                Icon(
                    imageVector = if (isVideo) AppIcons.Video else AppIcons.Music,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(if (fillAspectSquare) 38.dp else (size * 0.36f))
                )
            }
        }
        overlay?.invoke(this)
    }
}

@Composable
private fun InteractivePlayerSlider(
    currentTimeProvider: () -> Double,
    durationProvider: () -> Double,
    onScrubStateChanged: (Boolean) -> Unit,
    onSeekCommitted: (Double) -> Unit
) {
    val colors = LocalCloudTuneColors.current
    val currentTime = currentTimeProvider()
    val duration = durationProvider()
    val safeDuration = duration.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    var scrubbingValue by remember { mutableStateOf<Float?>(null) }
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
        Slider(
            value = if (safeDuration > 0.0) shownSeconds.toFloat().coerceIn(0f, safeDuration.toFloat()) else 0f,
            onValueChange = { next ->
                if (safeDuration > 0.0) {
                    scrubbingValue = next
                    onScrubStateChanged(true)
                }
            },
            onValueChangeFinished = {
                val target = scrubbingValue?.toDouble()
                scrubbingValue = null
                onScrubStateChanged(false)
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
                    .clip(RoundedCornerShape(6.dp))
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

@Composable
private fun StatusNoticeBanner(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val validationErr = runtime.settingsValidationError?.takeIf { it.isNotBlank() }
    val busy = runtime.busyLabel?.takeIf { it.isNotBlank() }
    val status = runtime.statusMessage?.takeIf { it.isNotBlank() }
    val rawMsg = validationErr ?: busy ?: status ?: return
    val isError = validationErr != null || (busy == null && runtime.statusKind == StatusKind.ERROR)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = if (isError) colors.destructive.copy(alpha = if (colors.isDark) 0.18f else 0.10f) else colors.noticeBackground,
        border = BorderStroke(1.dp, if (isError) colors.destructive.copy(alpha = 0.35f) else colors.rowActiveBorder.copy(alpha = 0.4f))
    ) {
        Text(
            text = rawMsg,
            color = colors.inkPrimary,
            fontSize = 12.5.sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
        )
    }
}

@Composable
private fun LoginStageScreen(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    val safeInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(safeInsets)
            .imePadding(),
        contentAlignment = Alignment.Center
    ) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth(),
            contentPadding = PaddingValues(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "login-header", contentType = "header") {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CloudTuneBrandMark(size = 60.dp)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "CloudTune",
                        color = colors.inkPrimary,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "连接天翼云盘，串流与缓存无损音乐与现场视频",
                        color = colors.inkSecondary,
                        fontSize = 13.5.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }

            if (!(runtime.statusMessage ?: runtime.busyLabel).isNullOrBlank()) {
                item(key = "login-banner", contentType = "banner") { StatusNoticeBanner(runtime) }
            }

            if (runtime.canRetryStoredSessionRestore) {
                item(key = "login-retry-restore", contentType = "retry_restore") {
                    NeutralOutlineButton(
                        text = "重试恢复登录",
                        isActive = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { runtime.retrySessionRestore() }
                    )
                }
            }

            item(key = "login-qr-card", contentType = "qr_card") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    color = colors.surface,
                    border = BorderStroke(0.5.dp, colors.separator)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        // Fixed #F6F1E8 substrate + #13271F foreground across light & dark themes
                        Box(
                            modifier = Modifier
                                .size(212.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(colors.qrSubstrate)
                                .border(0.5.dp, colors.separator, RoundedCornerShape(16.dp))
                                .padding(12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            val bmp = runtime.qrBitmap
                            if (bmp != null) {
                                val qrImageBitmap = remember(bmp) { bmp.asImageBitmap() }
                                Image(
                                    bitmap = qrImageBitmap,
                                    contentDescription = "天翼云盘二维码",
                                    filterQuality = FilterQuality.None,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(
                                        AppIcons.QrCode,
                                        contentDescription = null,
                                        tint = colors.qrForeground,
                                        modifier = Modifier.size(48.dp)
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Text("扫码二维码将在此显示", color = colors.qrForeground, fontSize = 12.sp)
                                }
                            }
                        }

                        runtime.qrHint?.takeIf { it.isNotBlank() }?.let { hint ->
                            Text(hint, color = colors.inkSecondary, fontSize = 12.5.sp, textAlign = TextAlign.Center)
                        }

                        PineActionButton(
                            text = "天翼官方网页一键登录",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { runtime.isShowingWebLoginDialog = true }
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            NeutralOutlineButton(
                                text = if (runtime.qrBitmap != null) "刷新二维码" else "生成扫码二维码",
                                modifier = Modifier.weight(1f),
                                onClick = { runtime.beginQrLogin() }
                            )
                            if (runtime.qrBitmap != null) {
                                NeutralOutlineButton(
                                    text = "保存到相册",
                                    modifier = Modifier.weight(1f),
                                    onClick = { runtime.saveQrToGallery(context) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PhoneWorkspaceScaffold(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    var settingsBackProgress by remember { mutableFloatStateOf(0f) }

    PredictiveBackHandler(
        enabled = runtime.activeModule == ModuleTab.SETTINGS &&
            runtime.activeVideoUrl == null &&
            !runtime.isShowingNowPlayingSheet
    ) { progress ->
        try {
            progress.collect { event ->
                settingsBackProgress = event.progress
            }
            settingsBackProgress = 0f
            runtime.tryLeaveSettingsModule(ModuleTab.MUSIC)
        } catch (_: CancellationException) {
            settingsBackProgress = 0f
        }
    }

    Scaffold(
        containerColor = colors.canvas,
        contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface)
                    .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (runtime.activeModule == ModuleTab.SETTINGS) {
                        IconButton(
                            onClick = { runtime.tryLeaveSettingsModule(ModuleTab.MUSIC) },
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        ) {
                            Icon(AppIcons.ArrowBack, contentDescription = "返回", tint = colors.inkPrimary)
                        }
                    } else {
                        Spacer(Modifier.width(8.dp))
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = runtime.activeModule.title,
                            color = colors.inkPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        val sub = when (runtime.activeModule) {
                            ModuleTab.MUSIC -> "${runtime.committedSettings.musicFolder?.name ?: "未设曲库"} · ${runtime.tracks.size} 首"
                            ModuleTab.VIDEO -> runtime.videoBrowser.payload?.currentFolderName ?: "我的云盘"
                            ModuleTab.CLOUD -> runtime.cloudBrowser.payload?.currentFolderName ?: "我的云盘"
                            ModuleTab.TRANSFERS -> "${CloudTuneFormatters.formatBytes(runtime.transferSnapshot.totalSpeedBytesPerSecond)}/s"
                            ModuleTab.SETTINGS -> runtime.accountName ?: "已连接"
                        }
                        Text(
                            text = sub,
                            style = MaterialTheme.typography.bodySmall.tabularNums(),
                            color = colors.inkTertiary,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (runtime.activeModule != ModuleTab.SETTINGS) {
                        IconButton(
                            onClick = { runtime.activeModule = ModuleTab.SETTINGS },
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        ) {
                            Icon(AppIcons.Settings, contentDescription = "设置", tint = colors.inkSecondary)
                        }
                    }
                }
                HorizontalDivider(thickness = 0.5.dp, color = colors.separator)
            }
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface)
                    .windowInsetsPadding(
                        WindowInsets.navigationBars.union(
                            WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
                        )
                    )
            ) {
                MiniPlayerBar(
                    runtime = runtime,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                )
                HorizontalDivider(thickness = 0.5.dp, color = colors.separator)
                NavigationBar(
                    containerColor = colors.surface,
                    tonalElevation = 0.dp,
                    windowInsets = WindowInsets(0, 0, 0, 0)
                ) {
                    PhonePrimaryTabs.forEach { tab ->
                        val icon = when (tab) {
                            ModuleTab.MUSIC -> AppIcons.Music
                            ModuleTab.VIDEO -> AppIcons.Video
                            ModuleTab.CLOUD -> AppIcons.Cloud
                            ModuleTab.TRANSFERS -> AppIcons.Transfers
                            ModuleTab.SETTINGS -> AppIcons.Settings
                        }
                        NavigationBarItem(
                            selected = runtime.activeModule == tab,
                            onClick = { runtime.tryLeaveSettingsModule(tab) },
                            icon = { Icon(icon, contentDescription = tab.title) },
                            label = {
                                Text(
                                    tab.title,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = colors.accent,
                                selectedTextColor = colors.accent,
                                indicatorColor = colors.accentSoft,
                                unselectedIconColor = colors.inkSecondary,
                                unselectedTextColor = colors.inkSecondary
                            )
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .fillMaxSize()
                .imePadding()
                .graphicsLayer {
                    if (runtime.activeModule == ModuleTab.SETTINGS) {
                        translationX = settingsBackProgress * 28.dp.toPx()
                        alpha = 1f - settingsBackProgress * 0.08f
                    }
                }
        ) {
            ActiveModuleContent(runtime)
        }
    }
}

@Composable
private fun TabletWorkspaceScaffold(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val safeInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val railInsets = safeInsets.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)
    val topInsets = safeInsets.only(WindowInsetsSides.Top)
    val centerBottomInsets = safeInsets.only(WindowInsetsSides.Bottom)
    val rightPaneInsets = safeInsets.only(WindowInsetsSides.Vertical + WindowInsetsSides.End)

    Row(modifier = Modifier.fillMaxSize()) {
        NavigationRail(
            containerColor = colors.surface,
            windowInsets = railInsets
        ) {
            Spacer(Modifier.height(12.dp))
            ModuleTab.entries.forEach { tab ->
                val icon = when (tab) {
                    ModuleTab.MUSIC -> AppIcons.Music
                    ModuleTab.VIDEO -> AppIcons.Video
                    ModuleTab.CLOUD -> AppIcons.Cloud
                    ModuleTab.TRANSFERS -> AppIcons.Transfers
                    ModuleTab.SETTINGS -> AppIcons.Settings
                }
                NavigationRailItem(
                    selected = runtime.activeModule == tab,
                    onClick = { runtime.tryLeaveSettingsModule(tab) },
                    icon = { Icon(icon, contentDescription = tab.title) },
                    label = {
                        Text(
                            tab.title,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    },
                    colors = NavigationRailItemDefaults.colors(
                        selectedIconColor = colors.accent,
                        selectedTextColor = colors.accent,
                        indicatorColor = colors.accentSoft,
                        unselectedIconColor = colors.inkSecondary,
                        unselectedTextColor = colors.inkSecondary
                    )
                )
            }
        }

        Box(
            modifier = Modifier
                .width(0.5.dp)
                .fillMaxHeight()
                .background(colors.separator)
        )

        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .imePadding()
        ) {
            Column(
                modifier = Modifier
                    .weight(0.62f)
                    .fillMaxHeight()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.surface)
                        .windowInsetsPadding(topInsets)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = runtime.activeModule.title,
                            color = colors.inkPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "${runtime.accountName ?: ""} · 缓存 ${CloudTuneFormatters.formatBytes(runtime.cacheUsageBytes)}",
                            style = MaterialTheme.typography.bodySmall.tabularNums(),
                            color = colors.inkTertiary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = colors.separator)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .windowInsetsPadding(centerBottomInsets)
                ) {
                    ActiveModuleContent(runtime)
                }
            }

            Box(
                modifier = Modifier
                    .width(0.5.dp)
                    .fillMaxHeight()
                    .background(colors.separator)
            )

            TabletNowPlayingQueuePane(
                runtime = runtime,
                contentInsets = rightPaneInsets,
                modifier = Modifier
                    .weight(0.38f)
                    .fillMaxHeight()
            )
        }
    }
}

@Composable
private fun ActiveModuleContent(runtime: CloudTuneAppRuntime) {
    when (runtime.activeModule) {
        ModuleTab.MUSIC -> MusicLibraryContent(runtime)
        ModuleTab.VIDEO -> VideoWorkspaceContent(runtime)
        ModuleTab.CLOUD -> CloudBrowserContent(runtime)
        ModuleTab.TRANSFERS -> TransfersWorkspaceContent(runtime)
        ModuleTab.SETTINGS -> SettingsWorkspaceContent(runtime)
    }
}

@Composable
private fun MiniPlayerBar(runtime: CloudTuneAppRuntime, modifier: Modifier = Modifier) {
    val colors = LocalCloudTuneColors.current
    val track = runtime.currentTrack
    val title = runtime.nowPlayingTitle ?: track?.name ?: "选择曲目开始播放"
    val subtitle = runtime.nowPlayingArtist?.takeIf { it.isNotBlank() }
        ?: runtime.nowPlayingAlbum?.takeIf { it.isNotBlank() }
        ?: track?.folderPath?.takeIf { it.isNotBlank() }
        ?: if (track != null) "正在播放" else "轻触曲目即可开始播放"
    val canPlayPause = !(runtime.currentTrack == null && runtime.upNextQueue.isEmpty() && runtime.tracks.isEmpty())
    val hasDuration by remember(runtime) { derivedStateOf { runtime.duration > 0.0 } }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clickable { runtime.isShowingNowPlayingSheet = true },
        shape = RoundedCornerShape(14.dp),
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
                    cornerRadius = 10.dp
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

private fun nowPlayingAmbientBrush(palette: ArtworkPalette, colors: CloudTuneColors): Brush {
    val primary = palette.primary.toComposeColor()
    val secondary = palette.secondary.toComposeColor()
    val accent = palette.accent.toComposeColor()
    return if (colors.isDark) {
        Brush.verticalGradient(
            colors = listOf(
                blendColors(Color(0xFF0E1317), primary, 0.42f),
                blendColors(Color(0xFF13171C), secondary, 0.34f),
                colors.surface
            )
        )
    } else {
        Brush.verticalGradient(
            colors = listOf(
                blendColors(Color(0xFFFAFCFE), accent, 0.14f),
                blendColors(Color(0xFFF8FAFC), primary, 0.06f),
                colors.surface
            )
        )
    }
}

@Composable
private fun NowPlayingHeroArtwork(
    bitmap: android.graphics.Bitmap?,
    seedText: String,
    size: Dp,
    cornerRadius: Dp,
    isPlaying: Boolean,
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
    val shape = RoundedCornerShape(cornerRadius)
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
            cornerRadius = cornerRadius
        )
    }
}

@Composable
private fun NowPlayingPaneSwitcher(
    activeTab: NowPlayingPaneTab,
    onSelectTab: (NowPlayingPaneTab) -> Unit
) {
    val colors = LocalCloudTuneColors.current
    val outerShape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(outerShape)
            .background(colors.surfaceSecondary.copy(alpha = if (colors.isDark) 0.85f else 0.92f))
            .border(0.5.dp, colors.separator, outerShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val tabs = listOf(
            Triple(NowPlayingPaneTab.QUEUE, "待播队列", AppIcons.QueueList),
            Triple(NowPlayingPaneTab.LYRICS, "同步歌词", AppIcons.Lyrics)
        )
        for ((tab, label, icon) in tabs) {
            val selected = activeTab == tab
            val segShape = RoundedCornerShape(9.dp)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 36.dp)
                    .clip(segShape)
                    .background(if (selected) colors.surfaceElevated else Color.Transparent)
                    .then(
                        if (selected) Modifier.border(0.5.dp, colors.rowActiveBorder, segShape) else Modifier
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
private fun SyncedLyricsSection(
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

    LaunchedEffect(activeIndex, lyricsDocument) {
        if (activeIndex != null && activeIndex in lyricsDocument.lines.indices) {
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

    LazyColumn(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(top = 6.dp, bottom = 44.dp),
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
            val rowShape = RoundedCornerShape(14.dp)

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
                    .clip(rowShape)
                    .background(
                        if (isCurrent) colors.rowActiveSurface else Color.Transparent
                    )
                    .then(
                        if (isCurrent) Modifier.border(0.5.dp, colors.rowActiveBorder, rowShape) else Modifier
                    )
                    .clickable(enabled = lineStart != null) {
                        if (lineStart != null) {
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
}

@Composable
private fun UpcomingQueuePaneContent(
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
                    onPlay = { runtime.playFromUpcomingQueue(upcoming) },
                    onPlayNext = if (isManual) ({ runtime.removeFromQueue(upcoming.id) }) else if (!compact) ({ runtime.playNext(upcoming) }) else null,
                    playNextActionTitle = if (isManual) (if (compact) "移出" else "移出插播") else if (!compact) "下一首" else null
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NowPlayingFullSheetContent(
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
    val ambientBrush = remember(runtime.artworkPalette, colors) {
        nowPlayingAmbientBrush(runtime.artworkPalette, colors)
    }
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
    val canPlayPause = runtime.canTogglePlayback
    val loopContentDesc = when (runtime.loopMode) {
        LoopMode.OFF -> "不循环"
        LoopMode.ALL -> "列表循环"
        LoopMode.ONE -> "单曲循环"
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

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = { runtime.toggleShuffle() },
                            modifier = Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp)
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
                            modifier = Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp)
                        ) {
                            Icon(
                                AppIcons.SkipPrevious,
                                contentDescription = "上一首",
                                tint = if (runtime.canSkipPrevious) colors.inkPrimary else colors.inkTertiary.copy(alpha = 0.4f),
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(if (canPlayPause) colors.accent else colors.accent.copy(alpha = 0.4f))
                                .clickable(enabled = canPlayPause) { runtime.togglePlayback() },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                if (runtime.isPlaying) AppIcons.Pause else AppIcons.Play,
                                contentDescription = if (runtime.isPlaying) "暂停" else "播放",
                                tint = colors.accentForeground,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        IconButton(
                            onClick = { runtime.playAdjacent(1) },
                            enabled = runtime.canSkipNext,
                            modifier = Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp)
                        ) {
                            Icon(
                                AppIcons.SkipNext,
                                contentDescription = "下一首",
                                tint = if (runtime.canSkipNext) colors.inkPrimary else colors.inkTertiary.copy(alpha = 0.4f),
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        IconButton(
                            onClick = { runtime.cycleLoopMode() },
                            modifier = Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp)
                        ) {
                            Icon(
                                imageVector = if (runtime.loopMode == LoopMode.ONE) AppIcons.RepeatOne else AppIcons.Repeat,
                                contentDescription = loopContentDesc,
                                tint = if (runtime.loopMode != LoopMode.OFF) colors.accent else colors.inkTertiary
                            )
                        }
                    }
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
                    isPlaying = runtime.isPlaying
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

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { runtime.toggleShuffle() },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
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
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Icon(
                        AppIcons.SkipPrevious,
                        contentDescription = "上一首",
                        tint = if (runtime.canSkipPrevious) colors.inkPrimary else colors.inkTertiary.copy(alpha = 0.4f),
                        modifier = Modifier.size(28.dp)
                    )
                }
                Box(
                    modifier = Modifier
                        .size(58.dp)
                        .clip(CircleShape)
                        .background(if (canPlayPause) colors.accent else colors.accent.copy(alpha = 0.4f))
                        .clickable(enabled = canPlayPause) { runtime.togglePlayback() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (runtime.isPlaying) AppIcons.Pause else AppIcons.Play,
                        contentDescription = if (runtime.isPlaying) "暂停" else "播放",
                        tint = colors.accentForeground,
                        modifier = Modifier.size(26.dp)
                    )
                }
                IconButton(
                    onClick = { runtime.playAdjacent(1) },
                    enabled = runtime.canSkipNext,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Icon(
                        AppIcons.SkipNext,
                        contentDescription = "下一首",
                        tint = if (runtime.canSkipNext) colors.inkPrimary else colors.inkTertiary.copy(alpha = 0.4f),
                        modifier = Modifier.size(28.dp)
                    )
                }
                IconButton(
                    onClick = { runtime.cycleLoopMode() },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Icon(
                        imageVector = if (runtime.loopMode == LoopMode.ONE) AppIcons.RepeatOne else AppIcons.Repeat,
                        contentDescription = loopContentDesc,
                        tint = if (runtime.loopMode != LoopMode.OFF) colors.accent else colors.inkTertiary
                    )
                }
            }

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
private fun TabletNowPlayingQueuePane(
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
    val canPlayPause = runtime.canTogglePlayback
    val ambientBrush = remember(runtime.artworkPalette, colors) {
        nowPlayingAmbientBrush(runtime.artworkPalette, colors)
    }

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
                    .clip(RoundedCornerShape(14.dp))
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

        InteractivePlayerSlider(
            currentTimeProvider = { runtime.currentTime },
            durationProvider = { runtime.duration },
            onScrubStateChanged = { runtime.isUserScrubbing = it },
            onSeekCommitted = { runtime.seekTo(it) }
        )

        val loopDesc = when (runtime.loopMode) {
            LoopMode.OFF -> "不循环"
            LoopMode.ALL -> "列表循环"
            LoopMode.ONE -> "单曲循环"
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = { runtime.toggleShuffle() },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Icon(
                    AppIcons.Shuffle,
                    contentDescription = "随机",
                    tint = if (runtime.shuffle) colors.accent else colors.inkTertiary
                )
            }
            IconButton(
                onClick = { runtime.playAdjacent(-1) },
                enabled = runtime.canSkipPrevious,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Icon(
                    AppIcons.SkipPrevious,
                    contentDescription = "上一首",
                    tint = if (runtime.canSkipPrevious) colors.inkPrimary else colors.inkTertiary.copy(alpha = 0.4f)
                )
            }
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(if (canPlayPause) colors.accent else colors.accent.copy(alpha = 0.4f))
                    .clickable(enabled = canPlayPause) { runtime.togglePlayback() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (runtime.isPlaying) AppIcons.Pause else AppIcons.Play,
                    contentDescription = if (runtime.isPlaying) "暂停" else "播放",
                    tint = colors.accentForeground,
                    modifier = Modifier.size(22.dp)
                )
            }
            IconButton(
                onClick = { runtime.playAdjacent(1) },
                enabled = runtime.canSkipNext,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Icon(
                    AppIcons.SkipNext,
                    contentDescription = "下一首",
                    tint = if (runtime.canSkipNext) colors.inkPrimary else colors.inkTertiary.copy(alpha = 0.4f)
                )
            }
            IconButton(
                onClick = { runtime.cycleLoopMode() },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Icon(
                    imageVector = if (runtime.loopMode == LoopMode.ONE) AppIcons.RepeatOne else AppIcons.Repeat,
                    contentDescription = loopDesc,
                    tint = if (runtime.loopMode != LoopMode.OFF) colors.accent else colors.inkTertiary
                )
            }
        }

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

@Composable
private fun LibraryViewModeCapsule(
    mode: LibraryViewMode,
    onModeSelected: (LibraryViewMode) -> Unit
) {
    val colors = LocalCloudTuneColors.current
    val outerShape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .height(56.dp)
            .clip(outerShape)
            .background(colors.surfaceSecondary)
            .border(0.5.dp, colors.separator, outerShape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val options = listOf(
            Triple(LibraryViewMode.LIST, "列表", AppIcons.TrackList),
            Triple(LibraryViewMode.ALBUMS, "专辑", AppIcons.AlbumGrid)
        )
        for ((targetMode, label, icon) in options) {
            val active = mode == targetMode
            val itemShape = RoundedCornerShape(9.dp)
            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    .clip(itemShape)
                    .background(if (active) colors.surfaceElevated else Color.Transparent)
                    .then(if (active) Modifier.border(0.5.dp, colors.rowActiveBorder, itemShape) else Modifier)
                    .clickable { onModeSelected(targetMode) }
                    .padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = if (active) colors.accent else colors.inkSecondary,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = label,
                    color = if (active) colors.accent else colors.inkSecondary,
                    fontSize = 12.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun AlbumGridCard(
    album: AlbumGroup,
    isActive: Boolean,
    artwork: android.graphics.Bitmap?,
    modifier: Modifier = Modifier,
    onPlayNow: () -> Unit,
    onOpenDetail: () -> Unit
) {
    val colors = LocalCloudTuneColors.current
    val cardShape = RoundedCornerShape(15.dp)
    Surface(
        modifier = modifier
            .clip(cardShape)
            .clickable(onClickLabel = "查看专辑 ${album.title}", onClick = onOpenDetail),
        shape = cardShape,
        color = if (isActive) colors.rowActiveSurface else colors.surface,
        border = BorderStroke(
            width = if (isActive) 1.dp else 0.5.dp,
            color = if (isActive) colors.rowActiveBorder else colors.separator
        )
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            MineralArtworkCover(
                bitmap = if (isActive) artwork else null,
                seedText = album.title,
                cornerRadius = 12.dp,
                fillAspectSquare = true,
                isActiveBorder = isActive,
                overlay = {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable(onClickLabel = "播放专辑 ${album.title}", onClick = onPlayNow),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(colors.accent.copy(alpha = 0.92f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = AppIcons.Play,
                                contentDescription = null,
                                tint = colors.accentForeground,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = album.title,
                    color = if (isActive) colors.accent else colors.inkPrimary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = album.subtitle,
                    style = MaterialTheme.typography.bodySmall.tabularNums(),
                    color = colors.inkSecondary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AlbumDetailBottomSheet(
    runtime: CloudTuneAppRuntime,
    album: AlbumGroup,
    onDismiss: () -> Unit,
    onDownloadTrack: (TrackSummary) -> Unit
) {
    val colors = LocalCloudTuneColors.current
    val isActiveAlbum = runtime.currentTrackId?.let { album.containsTrack(it) } == true
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surface,
        properties = ModalBottomSheetProperties(
            isAppearanceLightStatusBars = !colors.isDark,
            isAppearanceLightNavigationBars = !colors.isDark
        )
    ) {
        SyncDialogSystemBars(darkBackground = colors.isDark)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                MineralArtworkCover(
                    bitmap = if (isActiveAlbum) runtime.nowPlayingArtwork else null,
                    seedText = album.title,
                    size = 76.dp,
                    cornerRadius = 14.dp,
                    isActiveBorder = isActiveAlbum
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = album.title,
                        color = colors.inkPrimary,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = album.subtitle,
                        style = MaterialTheme.typography.bodySmall.tabularNums(),
                        color = colors.inkSecondary,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    AudioQualityCapsule(album.leadTrack.qualityBadge, album.leadTrack, compact = true)
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PineActionButton("按序播放全部") {
                    runtime.playAlbum(album)
                }
                NeutralOutlineButton("全部加入待播") {
                    album.tracks.forEach { runtime.appendToQueue(it) }
                }
                NeutralOutlineButton("关闭", onClick = onDismiss)
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(
                    items = album.tracks,
                    key = { "album-detail-${it.id}" },
                    contentType = { "track_row" }
                ) { track ->
                    TrackListRow(
                        track = track,
                        isActive = track.id == runtime.currentTrackId,
                        onPlay = {
                            runtime.playTrackFromCloudFolder(track, album.tracks)
                        },
                        onPlayNext = { runtime.playNext(track) },
                        playNextActionTitle = "下一首",
                        onDownload = { onDownloadTrack(track) }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MusicLibraryContent(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val paneWidthDp = if (shouldUseTabletThreePaneLayout(config.screenWidthDp, config.screenHeightDp)) {
        ((config.screenWidthDp - 80) * 0.62f).toInt() - 28
    } else {
        config.screenWidthDp - 28
    }
    val gridColumns = (paneWidthDp / 172).coerceIn(2, 5)
    var pendingTrack by remember { mutableStateOf<TrackSummary?>(null) }
    var selectedAlbum by remember { mutableStateOf<AlbumGroup?>(null) }
    var isSortMenuExpanded by remember { mutableStateOf(false) }

    val safLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val queued = pendingTrack
        pendingTrack = null
        if (uri != null) {
            runtime.onSafTreeSelected(context, uri) { savedTreeUri ->
                if (queued != null) {
                    runtime.enqueueDownload(context, queued, treeUriString = savedTreeUri)
                }
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!(runtime.settingsValidationError ?: runtime.busyLabel ?: runtime.statusMessage).isNullOrBlank()) {
            item(key = "music-banner", contentType = "banner") { StatusNoticeBanner(runtime) }
        }

        item(key = "music-search", contentType = "search_bar") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = runtime.searchQuery,
                    onValueChange = { runtime.searchQuery = it },
                    leadingIcon = { Icon(AppIcons.Search, contentDescription = null, tint = colors.inkTertiary) },
                    placeholder = { Text("搜索曲目或专辑目录", fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                )
                LibraryViewModeCapsule(
                    mode = runtime.libraryViewMode,
                    onModeSelected = { runtime.libraryViewMode = it }
                )
            }
        }

        item(key = "music-actions", contentType = "action_bar") {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                NeutralOutlineButton(
                    text = "随机播放",
                    isActive = runtime.shuffle,
                    onClick = { runtime.toggleShuffle() }
                )
                val loopTitle = when (runtime.loopMode) {
                    LoopMode.OFF -> "不循环"
                    LoopMode.ALL -> "列表循环"
                    LoopMode.ONE -> "单曲循环"
                }
                NeutralOutlineButton(
                    text = loopTitle,
                    isActive = runtime.loopMode != LoopMode.OFF,
                    onClick = { runtime.cycleLoopMode() }
                )
                NeutralOutlineButton(
                    text = "扫描曲库",
                    onClick = { runtime.scanMusicLibrary() }
                )
                NeutralOutlineButton(
                    text = "选择目录",
                    onClick = { runtime.activeModule = ModuleTab.CLOUD }
                )
                if (runtime.libraryViewMode == LibraryViewMode.LIST) {
                    Box {
                        NeutralOutlineButton(
                            text = if (runtime.librarySortOption == LibrarySortOption.DEFAULT) {
                                "排序"
                            } else {
                                runtime.librarySortOption.title
                            },
                            isActive = runtime.librarySortOption != LibrarySortOption.DEFAULT,
                            onClick = { isSortMenuExpanded = true }
                        )
                        DropdownMenu(
                            expanded = isSortMenuExpanded,
                            onDismissRequest = { isSortMenuExpanded = false }
                        ) {
                            LibrarySortOption.entries.forEach { option ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = option.title,
                                            fontWeight = if (runtime.librarySortOption == option) FontWeight.Bold else FontWeight.Normal,
                                            color = if (runtime.librarySortOption == option) colors.accent else colors.inkPrimary
                                        )
                                    },
                                    onClick = {
                                        runtime.librarySortOption = option
                                        isSortMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        if (runtime.visibleTracks.isEmpty()) {
            item(key = "music-empty", contentType = "empty_state") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = colors.surface,
                    border = BorderStroke(0.5.dp, colors.separator)
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("当前曲库为空", color = colors.inkPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text("前往「云盘」浏览您的音乐目录并点击「设为音乐库」即可自动扫描。", color = colors.inkSecondary, fontSize = 13.sp)
                    }
                }
            }
        } else if (runtime.libraryViewMode == LibraryViewMode.ALBUMS) {
            val albumRows = runtime.visibleAlbumGroups.chunked(gridColumns)
            itemsIndexed(
                items = albumRows,
                key = { rowIdx, row -> "album-row-$rowIdx-${row.first().id}" },
                contentType = { _, _ -> "album_grid_row" }
            ) { _, rowAlbums ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    for (album in rowAlbums) {
                        val activeAlbum = runtime.currentTrackId?.let { album.containsTrack(it) } == true
                        AlbumGridCard(
                            album = album,
                            isActive = activeAlbum,
                            artwork = runtime.nowPlayingArtwork,
                            modifier = Modifier.weight(1f),
                            onPlayNow = { runtime.playAlbum(album) },
                            onOpenDetail = { selectedAlbum = album }
                        )
                    }
                    val missingSlots = gridColumns - rowAlbums.size
                    repeat(missingSlots.coerceAtLeast(0)) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        } else {
            items(
                items = runtime.visibleTracks,
                key = { it.id },
                contentType = { "track_row" }
            ) { track ->
                TrackListRow(
                    track = track,
                    isActive = track.id == runtime.currentTrackId,
                    trailingLabel = if (runtime.loadingTrackId == track.id) "加载中" else null,
                    onPlay = { runtime.playTrack(track) },
                    onPlayNext = { runtime.playNext(track) },
                    playNextActionTitle = "下一首",
                    onDownload = {
                        if (runtime.committedSettings.exportTreeUri.isNullOrBlank()) {
                            pendingTrack = track
                            safLauncher.launch(null)
                        } else {
                            runtime.enqueueDownload(context, track)
                        }
                    }
                )
            }
        }
    }

    selectedAlbum?.let { album ->
        AlbumDetailBottomSheet(
            runtime = runtime,
            album = album,
            onDismiss = { selectedAlbum = null },
            onDownloadTrack = { track ->
                if (runtime.committedSettings.exportTreeUri.isNullOrBlank()) {
                    pendingTrack = track
                    safLauncher.launch(null)
                } else {
                    runtime.enqueueDownload(context, track)
                }
            }
        )
    }
}

@Composable
private fun CloudBrowserContent(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    val isCompactScreen = LocalConfiguration.current.screenWidthDp < 390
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

    val safLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val fileTarget = pendingFile
        val folderPaneTarget = pendingFolderPane
        pendingFile = null
        pendingFolderPane = null
        if (uri != null) {
            runtime.onSafTreeSelected(context, uri) { savedTreeUri ->
                if (fileTarget != null) {
                    runtime.enqueueDownload(context, fileTarget, treeUriString = savedTreeUri)
                } else if (folderPaneTarget != null) {
                    runtime.enqueueCurrentFolderDownload(context, folderPaneTarget, treeUriString = savedTreeUri)
                }
            }
        }
    }

    val requestFileDownload: (TrackSummary) -> Unit = { target ->
        if (runtime.committedSettings.exportTreeUri.isNullOrBlank()) {
            pendingFolderPane = null
            pendingFile = target
            safLauncher.launch(null)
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
                        safLauncher.launch(null)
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
                TrackListRow(
                    track = track,
                    isActive = track.id == runtime.currentTrackId,
                    trailingLabel = if (isCompactScreen) null else "试听",
                    onPlay = { runtime.playTrackFromCloudFolder(track, audioFiles) },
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
                    trailingLabel = if (isVideo) "播放" else "导出",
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
private fun VideoWorkspaceContent(runtime: CloudTuneAppRuntime) {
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
                    shape = RoundedCornerShape(14.dp),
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
private fun TransfersWorkspaceContent(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    var pendingResumeTaskId by remember { mutableStateOf<String?>(null) }

    val safLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val resumeId = pendingResumeTaskId
        pendingResumeTaskId = null
        if (uri != null) {
            runtime.onSafTreeSelected(context, uri) { savedTreeUri ->
                if (resumeId != null) {
                    runtime.resumeTransfer(context, resumeId, treeUriString = savedTreeUri)
                }
            }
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
                shape = RoundedCornerShape(14.dp),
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
                            safLauncher.launch(null)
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
                    shape = RoundedCornerShape(14.dp),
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
                                        safLauncher.launch(null)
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsWorkspaceContent(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val focusManager = LocalFocusManager.current
    val isCompactScreen = LocalConfiguration.current.screenWidthDp < 390
    val numericKeyboardOptions = remember {
        KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done)
    }
    val cacheKeyboardActions = remember(focusManager, runtime) {
        KeyboardActions(onDone = {
            focusManager.clearFocus()
            runtime.commitCacheLimitDraft()
        })
    }
    val threadsKeyboardActions = remember(focusManager, runtime) {
        KeyboardActions(onDone = {
            focusManager.clearFocus()
            runtime.commitTransferThreadsDraft()
        })
    }
    val numericInputStyle = LocalTextStyle.current.tabularNums()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!(runtime.settingsValidationError ?: runtime.busyLabel ?: runtime.statusMessage).isNullOrBlank()) {
            item(key = "settings-banner", contentType = "banner") { StatusNoticeBanner(runtime) }
        }

        item(key = "settings-appearance", contentType = "settings_card") {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = colors.surface,
                border = BorderStroke(0.5.dp, colors.separator)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("外观与主题", color = colors.inkPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AppearanceMode.entries.forEach { mode ->
                            NeutralOutlineButton(
                                text = mode.title,
                                isActive = runtime.themeMode == mode,
                                modifier = Modifier.weight(1f),
                                onClick = { runtime.updateAppearanceMode(mode) }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Material You 壁纸动态取色", color = colors.inkPrimary, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                            Text("开启后跟随 Android 12+ 系统壁纸色盘", color = colors.inkTertiary, fontSize = 12.sp)
                        }
                        Switch(
                            checked = runtime.dynamicColorEnabled,
                            onCheckedChange = { runtime.updateDynamicColorEnabled(it) }
                        )
                    }
                }
            }
        }

        item(key = "settings-playback-cache", contentType = "settings_card") {
            val cacheDraftDirty = runtime.hasUncommittedCacheDraft
            val threadsDraftDirty = runtime.hasUncommittedThreadDrafts
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = colors.surface,
                border = BorderStroke(0.5.dp, if (cacheDraftDirty || threadsDraftDirty) colors.rowActiveBorder else colors.separator)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "播放与缓存配额",
                            color = colors.inkPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold
                        )
                        if (cacheDraftDirty) {
                            UncommittedDraftBadge("缓存上限未保存")
                        }
                        if (threadsDraftDirty) {
                            UncommittedDraftBadge("分片参数未保存")
                        }
                    }
                    Text(
                        "当前缓存占用：${CloudTuneFormatters.formatBytes(runtime.cacheUsageBytes)} / ${runtime.committedSettings.cacheLimitMb} MB",
                        style = MaterialTheme.typography.bodyMedium.tabularNums(),
                        color = colors.inkSecondary,
                        fontSize = 13.sp
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        NeutralOutlineButton(
                            text = "优先缓存",
                            isActive = runtime.committedSettings.playbackMode == PlaybackMode.DOWNLOAD_FIRST,
                            modifier = Modifier.weight(1f),
                            onClick = { runtime.updatePlaybackMode(PlaybackMode.DOWNLOAD_FIRST) }
                        )
                        NeutralOutlineButton(
                            text = "边播边缓存",
                            isActive = runtime.committedSettings.playbackMode == PlaybackMode.STREAM_CACHE,
                            modifier = Modifier.weight(1f),
                            onClick = { runtime.updatePlaybackMode(PlaybackMode.STREAM_CACHE) }
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        OutlinedTextField(
                            value = runtime.cacheLimitDraft,
                            onValueChange = { runtime.cacheLimitDraft = it; runtime.noteDraftEdited() },
                            label = { Text("缓存上限 (MB)", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                            singleLine = true,
                            textStyle = numericInputStyle,
                            keyboardOptions = numericKeyboardOptions,
                            keyboardActions = cacheKeyboardActions,
                            modifier = Modifier.weight(1f)
                        )
                        val applyBtnModifier = Modifier
                            .padding(top = 8.dp)
                            .height(56.dp)
                        if (cacheDraftDirty) {
                            PineActionButton("应用", modifier = applyBtnModifier) {
                                focusManager.clearFocus()
                                runtime.commitCacheLimitDraft()
                            }
                        } else {
                            NeutralOutlineButton("应用", modifier = applyBtnModifier) {
                                focusManager.clearFocus()
                                runtime.commitCacheLimitDraft()
                            }
                        }
                    }
                    if (isCompactScreen) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = runtime.downloadThreadsDraft,
                                    onValueChange = { runtime.downloadThreadsDraft = it; runtime.noteDraftEdited() },
                                    label = { Text("下载分片", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                                    singleLine = true,
                                    textStyle = numericInputStyle,
                                    keyboardOptions = numericKeyboardOptions,
                                    keyboardActions = threadsKeyboardActions,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = runtime.cacheThreadsDraft,
                                    onValueChange = { runtime.cacheThreadsDraft = it; runtime.noteDraftEdited() },
                                    label = { Text("预取分片", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                                    singleLine = true,
                                    textStyle = numericInputStyle,
                                    keyboardOptions = numericKeyboardOptions,
                                    keyboardActions = threadsKeyboardActions,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            if (threadsDraftDirty) {
                                PineActionButton(
                                    text = "应用分片参数",
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    focusManager.clearFocus()
                                    runtime.commitTransferThreadsDraft()
                                }
                            } else {
                                NeutralOutlineButton(
                                    text = "应用分片参数",
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    focusManager.clearFocus()
                                    runtime.commitTransferThreadsDraft()
                                }
                            }
                        }
                    } else {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            OutlinedTextField(
                                value = runtime.downloadThreadsDraft,
                                onValueChange = { runtime.downloadThreadsDraft = it; runtime.noteDraftEdited() },
                                label = { Text("下载分片", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                                singleLine = true,
                                textStyle = numericInputStyle,
                                keyboardOptions = numericKeyboardOptions,
                                keyboardActions = threadsKeyboardActions,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = runtime.cacheThreadsDraft,
                                onValueChange = { runtime.cacheThreadsDraft = it; runtime.noteDraftEdited() },
                                label = { Text("预取分片", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                                singleLine = true,
                                textStyle = numericInputStyle,
                                keyboardOptions = numericKeyboardOptions,
                                keyboardActions = threadsKeyboardActions,
                                modifier = Modifier.weight(1f)
                            )
                            val applyBtnModifier = Modifier
                                .padding(top = 8.dp)
                                .height(56.dp)
                            if (threadsDraftDirty) {
                                PineActionButton("应用", modifier = applyBtnModifier) {
                                    focusManager.clearFocus()
                                    runtime.commitTransferThreadsDraft()
                                }
                            } else {
                                NeutralOutlineButton("应用", modifier = applyBtnModifier) {
                                    focusManager.clearFocus()
                                    runtime.commitTransferThreadsDraft()
                                }
                            }
                        }
                    }
                }
            }
        }

        item(key = "settings-account", contentType = "settings_card") {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = colors.surface,
                border = BorderStroke(0.5.dp, colors.separator)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("账号会话", color = colors.inkPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Text("已登录：${runtime.accountName ?: "未登录"}", color = colors.inkSecondary, fontSize = 13.sp)
                    Text("音乐库目录：${runtime.committedSettings.musicFolder?.name ?: "尚未设置"}", color = colors.inkSecondary, fontSize = 13.sp)
                    NeutralOutlineButton(
                        text = "退出登录",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { runtime.logout() }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BreadcrumbAndFolderActionsBar(
    breadcrumbs: List<BreadcrumbItem>,
    onNavigateCrumb: (Int, BreadcrumbItem) -> Unit,
    onResetRoot: () -> Unit,
    primaryActionLabel: String? = null,
    onPrimaryAction: (() -> Unit)? = null,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null
) {
    val colors = LocalCloudTuneColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = colors.surface,
        border = BorderStroke(0.5.dp, colors.separator)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LazyRow(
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
                            .clickable(enabled = !isCurrent) { onNavigateCrumb(idx, crumb) }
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

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                NeutralOutlineButton("根目录", onClick = onResetRoot)
                if (secondaryActionLabel != null && onSecondaryAction != null) {
                    NeutralOutlineButton(secondaryActionLabel, onClick = onSecondaryAction)
                }
                if (primaryActionLabel != null && onPrimaryAction != null) {
                    PineActionButton(primaryActionLabel, onClick = onPrimaryAction)
                }
            }
        }
    }
}

@Composable
private fun FolderListRow(name: String, onClick: () -> Unit) {
    val colors = LocalCloudTuneColors.current
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .sizeIn(minHeight = 52.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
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
            Text("打开", color = colors.inkTertiary, fontSize = 12.sp, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun TrackListRow(
    track: TrackSummary,
    isActive: Boolean,
    trailingLabel: String? = null,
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
        shape = RoundedCornerShape(12.dp),
        color = if (isActive) colors.rowActiveSurface else colors.surface,
        border = BorderStroke(if (isActive) 1.dp else 0.5.dp, if (isActive) colors.rowActiveBorder else colors.separator)
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            MineralArtworkCover(
                bitmap = null,
                seedText = track.name,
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
                val rowSubtitle = listOfNotNull(
                    track.displayArtist,
                    track.folderPath.takeIf { it.isNotBlank() },
                    CloudTuneFormatters.formatBytes(track.sizeBytes)
                ).joinToString(" · ")
                Text(
                    text = rowSubtitle,
                    style = MaterialTheme.typography.bodySmall.tabularNums(),
                    color = colors.inkTertiary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (!trailingLabel.isNullOrBlank()) {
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

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun TianyiOfficialWebLoginDialog(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    var readyToLoad by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var canGoBackState by remember { mutableStateOf(false) }
    var webLoadError by remember { mutableStateOf<String?>(null) }
    var isSubmittingCallback by remember { mutableStateOf(false) }

    LaunchedEffect(runtime) {
        runtime.cookieCleanupDeferred?.await()
        readyToLoad = true
    }

    Dialog(
        onDismissRequest = { if (!isSubmittingCallback) runtime.isShowingWebLoginDialog = false },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        SyncDialogSystemBars(darkBackground = colors.isDark)

        BackHandler(enabled = canGoBackState && !isSubmittingCallback) {
            val wv = webViewRef
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
                canGoBackState = wv.canGoBack()
            } else {
                canGoBackState = false
            }
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = colors.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))
                    .imePadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (isSubmittingCallback) "正在验证登录凭据…" else "天翼云盘官方登录",
                        color = colors.inkPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (webLoadError != null) {
                        NeutralOutlineButton("重试", enabled = !isSubmittingCallback) {
                            webLoadError = null
                            webViewRef?.loadUrl(
                                Cloud189Protocol.webLoginEntryUrl(),
                                mapOf("Referer" to Cloud189Constants.REFERER)
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                    NeutralOutlineButton("扫码登录", enabled = !isSubmittingCallback) {
                        runtime.isShowingWebLoginDialog = false
                        runtime.beginQrLogin()
                    }
                    Spacer(Modifier.width(8.dp))
                    NeutralOutlineButton("关闭", enabled = !isSubmittingCallback) {
                        runtime.isShowingWebLoginDialog = false
                    }
                }
                HorizontalDivider(thickness = 0.5.dp, color = colors.separator)
                if (readyToLoad) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                val cookieMgr = CookieManager.getInstance()
                                WebView(ctx).apply {
                                    webViewRef = this
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    webViewClient = object : WebViewClient() {
                                        private var intercepted = false

                                        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                            super.doUpdateVisitedHistory(view, url, isReload)
                                            canGoBackState = view?.canGoBack() == true
                                        }

                                        override fun onPageFinished(view: WebView?, url: String?) {
                                            super.onPageFinished(view, url)
                                            canGoBackState = view?.canGoBack() == true
                                        }

                                        override fun onReceivedError(
                                            view: WebView?,
                                            request: WebResourceRequest?,
                                            error: WebResourceError?
                                        ) {
                                            super.onReceivedError(view, request, error)
                                            if (request?.isForMainFrame == true && !intercepted) {
                                                webLoadError = "登录页面加载失败，请检查网络连接后重试。"
                                            }
                                        }

                                        override fun shouldOverrideUrlLoading(
                                            view: WebView?,
                                            request: WebResourceRequest?
                                        ): Boolean {
                                            val url = request?.url?.toString() ?: return false
                                            if (request.isForMainFrame && !intercepted && Cloud189Protocol.isInterceptableWebLoginCallback(url)) {
                                                intercepted = true
                                                isSubmittingCallback = true
                                                webLoadError = null
                                                runCatching { cookieMgr.flush() }
                                                val cookiesByOrigin = mapOf(
                                                    "https://open.e.189.cn" to cookieMgr.getCookie("https://open.e.189.cn"),
                                                    "https://cloud.189.cn" to cookieMgr.getCookie("https://cloud.189.cn"),
                                                    "https://api.cloud.189.cn" to cookieMgr.getCookie("https://api.cloud.189.cn"),
                                                    "https://m.cloud.189.cn" to cookieMgr.getCookie("https://m.cloud.189.cn")
                                                )
                                                runtime.completeEmbeddedWebLogin(url, cookiesByOrigin) { succeeded ->
                                                    if (!succeeded) {
                                                        isSubmittingCallback = false
                                                        intercepted = false
                                                    }
                                                }
                                                return true
                                            }
                                            return false
                                        }
                                    }
                                    loadUrl(
                                        Cloud189Protocol.webLoginEntryUrl(),
                                        mapOf("Referer" to Cloud189Constants.REFERER)
                                    )
                                }
                            },
                            onRelease = { webView ->
                                if (webViewRef === webView) {
                                    webViewRef = null
                                }
                                canGoBackState = false
                                runCatching {
                                    webView.stopLoading()
                                    webView.destroy()
                                }
                            }
                        )

                        webLoadError?.let { errText ->
                            Surface(
                                modifier = Modifier.fillMaxSize(),
                                color = colors.canvas
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        text = "登录页加载失败",
                                        color = colors.inkPrimary,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        text = errText,
                                        color = colors.inkSecondary,
                                        fontSize = 13.sp,
                                        textAlign = TextAlign.Center
                                    )
                                    Spacer(Modifier.height(16.dp))
                                    PineActionButton("重新加载") {
                                        webLoadError = null
                                        webViewRef?.loadUrl(
                                            Cloud189Protocol.webLoginEntryUrl(),
                                            mapOf("Referer" to Cloud189Constants.REFERER)
                                        )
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

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun InAppVideoOverlay(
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

    LaunchedEffect(runtime.videoPlayer, runtime.isVideoPlaying, showControls, isInPipMode) {
        if (isInPipMode || !showControls) return@LaunchedEffect
        while (true) {
            val p = runtime.videoPlayer
            if (p != null) {
                if (!isScrubbingVideo) {
                    videoPositionSec = (p.currentPosition.coerceAtLeast(0L)).toDouble() / 1000.0
                }
                val durMs = p.duration
                if (durMs > 0L) {
                    videoDurationSec = durMs.toDouble() / 1000.0
                }
            }
            delay(200L)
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
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color.Black.copy(alpha = 0.78f), Color.Transparent)
                                )
                            )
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
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f))
                                )
                            )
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
