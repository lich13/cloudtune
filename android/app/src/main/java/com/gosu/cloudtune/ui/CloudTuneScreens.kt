package com.gosu.cloudtune.ui

import android.content.Context
import android.content.Intent
import android.media.MediaRouter2
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.PredictiveBackHandler
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.gosu.cloudtune.core.AppearanceMode
import com.gosu.cloudtune.core.CloudTuneFormatters
import com.gosu.cloudtune.core.ModuleTab
import kotlinx.coroutines.CancellationException

internal var nowPlayingSheetRecomposeCountForTesting: Int = 0

internal fun shouldUseTabletThreePaneLayout(screenWidthDp: Int, screenHeightDp: Int): Boolean =
    screenWidthDp >= 840 && screenHeightDp >= 500

private val PageNoticePadding = PaddingValues(start = 14.dp, end = 14.dp, top = 10.dp)

private val PhonePrimaryTabs = listOf(ModuleTab.MUSIC, ModuleTab.VIDEO, ModuleTab.CLOUD, ModuleTab.TRANSFERS)

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private fun showMediaRouter2SystemOutputSwitcher(context: Context): Boolean {
    return runCatching {
        MediaRouter2.getInstance(context).showSystemOutputSwitcher()
    }.getOrDefault(false)
}

internal fun openSystemAudioOutputSwitcher(context: Context, runtime: CloudTuneAppRuntime) {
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
private fun PhoneWorkspaceScaffold(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    var settingsBackProgress by remember { mutableFloatStateOf(0f) }
    var settingsReturnTab by rememberSaveable { mutableStateOf(ModuleTab.MUSIC) }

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
            runtime.tryLeaveSettingsModule(settingsReturnTab)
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
                            onClick = { runtime.tryLeaveSettingsModule(settingsReturnTab) },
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
                            onClick = {
                                settingsReturnTab = runtime.activeModule
                                runtime.activeModule = ModuleTab.SETTINGS
                            },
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
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .fillMaxSize()
                .imePadding()
        ) {
            StatusNoticeSlot(runtime, PageNoticePadding)
            Box(
                modifier = Modifier
                    .weight(1f)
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
                StatusNoticeSlot(runtime, PageNoticePadding)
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
