package com.gosu.cloudtune.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.gosu.cloudtune.core.AppUpdateChecker
import com.gosu.cloudtune.core.AppearanceMode
import com.gosu.cloudtune.core.CloudTuneDiagLog
import com.gosu.cloudtune.core.CloudTuneFormatters
import com.gosu.cloudtune.core.PlaybackMode
import com.gosu.cloudtune.core.UpdateCheckState

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsWorkspaceContent(runtime: CloudTuneAppRuntime) {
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
                shape = ShapeRounded14,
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
                shape = ShapeRounded14,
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
                shape = ShapeRounded14,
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

        item(key = "settings-about-diagnostics", contentType = "settings_card") {
            AboutAndDiagnosticsCard(runtime)
        }
    }
}

internal fun openSafeGithubReleaseUrl(
    context: Context,
    runtime: CloudTuneAppRuntime,
    rawUrl: String
) {
    val safeUrl = AppUpdateChecker.validateSafeGithubReleaseUrl(rawUrl)
    val intent = Intent(Intent.ACTION_VIEW, safeUrl.toUri()).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching {
        context.startActivity(intent)
    }.onFailure {
        runtime.setStatus("未能打开外部浏览器，请手动访问 GitHub Releases", StatusKind.ERROR)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UpdateCheckStatusPanel(
    runtime: CloudTuneAppRuntime,
    context: Context,
    modifier: Modifier = Modifier
) {
    val colors = LocalCloudTuneColors.current
    when (val state = runtime.updateCheckState) {
        UpdateCheckState.Idle -> Unit
        UpdateCheckState.Checking -> {
            Row(
                modifier = modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = colors.accent,
                    strokeWidth = 2.dp
                )
                Text(
                    "正在检查 GitHub Releases 最新版本…",
                    color = colors.inkSecondary,
                    fontSize = 12.5.sp
                )
            }
        }
        is UpdateCheckState.UpToDate -> {
            Surface(
                modifier = modifier.fillMaxWidth(),
                shape = ShapeRounded10,
                color = colors.surfaceSecondary,
                border = BorderStroke(0.5.dp, colors.separator)
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "已是最新版本 (v${state.latestVersion})",
                        style = MaterialTheme.typography.bodyMedium.tabularNums(),
                        color = colors.inkPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    NeutralOutlineButton(
                        text = "打开 Releases 页面",
                        onClick = { openSafeGithubReleaseUrl(context, runtime, state.releasePageUrl) }
                    )
                }
            }
        }
        is UpdateCheckState.UpdateAvailable -> {
            Surface(
                modifier = modifier.fillMaxWidth(),
                shape = ShapeRounded10,
                color = colors.noticeBackground,
                border = BorderStroke(1.dp, colors.rowActiveBorder)
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "发现新版本 v${state.latestVersion}",
                        style = MaterialTheme.typography.bodyMedium.tabularNums(),
                        color = colors.inkPrimary,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    val assetSummary = listOfNotNull(
                        state.apkAssetName?.takeIf { it.isNotBlank() },
                        state.apkSizeBytes?.takeIf { it > 0L }?.let { CloudTuneFormatters.formatBytes(it) }
                    ).joinToString(" · ")
                    if (assetSummary.isNotBlank()) {
                        Text(
                            assetSummary,
                            style = MaterialTheme.typography.bodySmall.tabularNums(),
                            color = colors.inkSecondary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        PineActionButton(
                            text = "前往下载",
                            onClick = { openSafeGithubReleaseUrl(context, runtime, state.downloadUrl) }
                        )
                        NeutralOutlineButton(
                            text = "打开 Releases 页面",
                            onClick = { openSafeGithubReleaseUrl(context, runtime, state.releasePageUrl) }
                        )
                    }
                }
            }
        }
        is UpdateCheckState.Failed -> {
            Surface(
                modifier = modifier.fillMaxWidth(),
                shape = ShapeRounded10,
                color = colors.destructive.copy(alpha = if (colors.isDark) 0.16f else 0.08f),
                border = BorderStroke(1.dp, colors.destructive.copy(alpha = 0.35f))
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        state.userMessage,
                        color = colors.inkPrimary,
                        fontSize = 12.5.sp
                    )
                    NeutralOutlineButton(
                        text = "打开 Releases 页面",
                        onClick = { openSafeGithubReleaseUrl(context, runtime, state.releasePageUrl) }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AboutAndDiagnosticsCard(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    var showDiagDialog by remember { mutableStateOf(false) }
    val isChecking = runtime.updateCheckState is UpdateCheckState.Checking
    val logCount = runtime.diagLogs.size

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShapeRounded14,
        color = colors.surface,
        border = BorderStroke(0.5.dp, colors.separator)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("关于与诊断", color = colors.inkPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Text(
                "版本：v${runtime.appVersionName} (${runtime.appVersionCode})",
                style = MaterialTheme.typography.bodyMedium.tabularNums(),
                color = colors.inkSecondary,
                fontSize = 13.sp
            )
            Text(
                "诊断日志 ($logCount)",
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
                    text = if (isChecking) "检查中…" else "检查更新",
                    enabled = !isChecking,
                    modifier = Modifier.weight(1f),
                    onClick = { runtime.checkForUpdates() }
                )
                NeutralOutlineButton(
                    text = "查看日志",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        runtime.refreshDiagLogs()
                        showDiagDialog = true
                    }
                )
            }
            UpdateCheckStatusPanel(runtime = runtime, context = context)
        }
    }

    if (showDiagDialog) {
        DiagnosticLogDialog(
            runtime = runtime,
            onDismiss = { showDiagDialog = false }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LoginAboutFooter(runtime: CloudTuneAppRuntime) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    var showDiagDialog by remember { mutableStateOf(false) }
    val isChecking = runtime.updateCheckState is UpdateCheckState.Checking
    val logCount = runtime.diagLogs.size

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "v${runtime.appVersionName}",
                style = MaterialTheme.typography.bodySmall.tabularNums(),
                color = colors.inkTertiary,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            Text("·", color = colors.inkTertiary, fontSize = 12.sp)
            TextButton(
                onClick = {
                    runtime.refreshDiagLogs()
                    showDiagDialog = true
                },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                modifier = Modifier.sizeIn(minHeight = 48.dp)
            ) {
                Text(
                    text = if (logCount > 0) "诊断日志 ($logCount)" else "诊断日志",
                    style = MaterialTheme.typography.bodySmall.tabularNums(),
                    color = colors.inkSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    softWrap = false
                )
            }
            Text("·", color = colors.inkTertiary, fontSize = 12.sp)
            TextButton(
                onClick = { runtime.checkForUpdates() },
                enabled = !isChecking,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                modifier = Modifier.sizeIn(minHeight = 48.dp)
            ) {
                Text(
                    text = if (isChecking) "检查中…" else "检查更新",
                    color = if (isChecking) colors.inkTertiary else colors.inkSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        if (runtime.updateCheckState !is UpdateCheckState.Idle) {
            UpdateCheckStatusPanel(runtime = runtime, context = context)
        }
    }

    if (showDiagDialog) {
        DiagnosticLogDialog(
            runtime = runtime,
            onDismiss = { showDiagDialog = false }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DiagnosticLogDialog(
    runtime: CloudTuneAppRuntime,
    onDismiss: () -> Unit
) {
    val colors = LocalCloudTuneColors.current
    val context = LocalContext.current
    val entries = runtime.diagLogs
    var copiedNotice by remember { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        val listState = rememberLazyListState()
        val latestEntryId = entries.lastOrNull()?.id
        LaunchedEffect(latestEntryId, entries.size) {
            if (entries.isNotEmpty()) {
                listState.scrollToItem(entries.lastIndex)
            }
            copiedNotice = false
        }
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .widthIn(max = 620.dp)
                .heightIn(max = 620.dp),
            shape = ShapeRounded16,
            color = colors.surfaceElevated,
            border = BorderStroke(0.5.dp, colors.separator)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "诊断日志 (${entries.size})",
                            style = MaterialTheme.typography.titleSmall.tabularNums(),
                            color = colors.inkPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "v${runtime.appVersionName} (${runtime.appVersionCode}) · 已脱敏，不含凭据与路径",
                            style = MaterialTheme.typography.bodySmall.tabularNums(),
                            color = colors.inkTertiary,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Close,
                            contentDescription = "关闭诊断日志",
                            tint = colors.inkSecondary
                        )
                    }
                }

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = 180.dp, max = 380.dp),
                    shape = ShapeRounded10,
                    color = colors.surfaceSecondary,
                    border = BorderStroke(0.5.dp, colors.separator)
                ) {
                    if (entries.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "暂无诊断日志",
                                color = colors.inkTertiary,
                                fontSize = 13.sp
                            )
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            items(
                                items = entries,
                                key = { it.id }
                            ) { entry ->
                                val lineColor = when (entry.level) {
                                    CloudTuneDiagLog.Level.ERROR -> colors.destructive
                                    CloudTuneDiagLog.Level.WARN -> colors.inkPrimary
                                    CloudTuneDiagLog.Level.INFO -> colors.inkSecondary
                                }
                                Text(
                                    text = entry.formattedLine,
                                    color = lineColor,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp
                                )
                            }
                        }
                    }
                }

                if (copiedNotice) {
                    Text(
                        "已复制脱敏诊断日志到剪贴板",
                        color = colors.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    PineActionButton(
                        text = "复制日志",
                        onClick = {
                            val exportText = runtime.formatDiagLogsForExport()
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            runCatching {
                                cm?.setPrimaryClip(ClipData.newPlainText("CloudTune 诊断日志", exportText))
                            }
                            copiedNotice = true
                        }
                    )
                    NeutralOutlineButton(
                        text = "分享",
                        onClick = {
                            val exportText = runtime.formatDiagLogsForExport()
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "CloudTune v${runtime.appVersionName} 诊断日志")
                                putExtra(Intent.EXTRA_TEXT, exportText)
                            }
                            val chooser = Intent.createChooser(sendIntent, "分享诊断日志").apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            runCatching {
                                context.startActivity(chooser)
                            }.onFailure {
                                runtime.setStatus("未找到可用的分享应用", StatusKind.ERROR)
                            }
                        }
                    )
                    NeutralOutlineButton(
                        text = "清空",
                        enabled = entries.isNotEmpty(),
                        onClick = {
                            runtime.clearDiagLogs()
                            copiedNotice = false
                        }
                    )
                }
            }
        }
    }
}
