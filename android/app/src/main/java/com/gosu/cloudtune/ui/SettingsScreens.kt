package com.gosu.cloudtune.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gosu.cloudtune.core.AppearanceMode
import com.gosu.cloudtune.core.CloudTuneFormatters
import com.gosu.cloudtune.core.PlaybackMode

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
    }
}
