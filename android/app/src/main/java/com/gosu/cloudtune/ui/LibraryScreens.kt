package com.gosu.cloudtune.ui

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gosu.cloudtune.core.LoopMode
import com.gosu.cloudtune.core.ModuleTab
import com.gosu.cloudtune.core.TrackSummary

@Composable
internal fun LibraryViewModeCapsule(
    mode: LibraryViewMode,
    onModeSelected: (LibraryViewMode) -> Unit
) {
    val colors = LocalCloudTuneColors.current
    Row(
        modifier = Modifier
            .height(56.dp)
            .clip(ShapeRounded12)
            .background(colors.surfaceSecondary)
            .border(0.5.dp, colors.separator, ShapeRounded12)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val options = remember {
            listOf(
                Triple(LibraryViewMode.LIST, "列表", AppIcons.TrackList),
                Triple(LibraryViewMode.ALBUMS, "专辑", AppIcons.AlbumGrid)
            )
        }
        for ((targetMode, label, icon) in options) {
            val active = mode == targetMode
            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    .clip(ShapeRounded9)
                    .background(if (active) colors.surfaceElevated else Color.Transparent)
                    .then(if (active) Modifier.border(0.5.dp, colors.rowActiveBorder, ShapeRounded9) else Modifier)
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
internal fun AlbumGridCard(
    album: AlbumGroup,
    isActive: Boolean,
    isPlaying: Boolean,
    activeArtwork: Bitmap?,
    cachedThumbnailRuntime: CloudTuneAppRuntime,
    modifier: Modifier = Modifier,
    onPlayNow: () -> Unit,
    onOpenDetail: () -> Unit
) {
    val colors = LocalCloudTuneColors.current
    Surface(
        modifier = modifier
            .clip(ShapeRounded15)
            .clickable(onClickLabel = "查看专辑 ${album.title}", onClick = onOpenDetail),
        shape = ShapeRounded15,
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
            CachedTrackArtworkCover(
                trackId = album.leadTrack.id,
                coverFileId = album.leadTrack.coverFileId,
                explicitBitmap = activeArtwork,
                seedText = album.title,
                runtime = cachedThumbnailRuntime,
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
                            .clickable(
                                onClickLabel = if (isActive && isPlaying) "暂停专辑 ${album.title}" else "播放专辑 ${album.title}",
                                onClick = onPlayNow
                            ),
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
                                imageVector = if (isActive && isPlaying) AppIcons.Pause else AppIcons.Play,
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
internal fun AlbumDetailBottomSheet(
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
                CachedTrackArtworkCover(
                    trackId = album.leadTrack.id,
                    coverFileId = album.leadTrack.coverFileId,
                    explicitBitmap = if (isActiveAlbum) runtime.nowPlayingArtwork else null,
                    seedText = album.title,
                    runtime = runtime,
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
                    val isActiveTrack = track.id == runtime.currentTrackId
                    TrackListRow(
                        track = track,
                        isActive = isActiveTrack,
                        cachedThumbnailRuntime = runtime,
                        activeArtworkBitmap = if (isActiveTrack) runtime.nowPlayingArtwork else null,
                        onPlay = {
                            runtime.playOrToggle(track) { runtime.playTrackFromCloudFolder(it, album.tracks) }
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
internal fun MusicLibraryContent(runtime: CloudTuneAppRuntime) {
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

    val launchSafPicker = rememberSafDirectoryLauncher(runtime, context) { savedTreeUri ->
        val queued = pendingTrack
        pendingTrack = null
        if (queued != null) {
            runtime.enqueueDownload(context, queued, treeUriString = savedTreeUri)
        }
    }

    val visibleAlbums = runtime.visibleAlbumGroups
    val albumRows = remember(visibleAlbums, gridColumns) {
        visibleAlbums.chunked(gridColumns)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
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
                    shape = ShapeRounded12,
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
            if (runtime.tracks.isNotEmpty()) {
                item(key = "music-no-match", contentType = "empty_state") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            "没有匹配“${runtime.searchQuery.trim()}”的曲目",
                            color = colors.inkSecondary,
                            fontSize = 13.5.sp,
                            textAlign = TextAlign.Center
                        )
                        NeutralOutlineButton("清除搜索") { runtime.searchQuery = "" }
                    }
                }
                return@LazyColumn
            }
            item(key = "music-empty", contentType = "empty_state") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ShapeRounded14,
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
                            isPlaying = activeAlbum && runtime.isPlaying,
                            activeArtwork = if (activeAlbum) runtime.nowPlayingArtwork else null,
                            cachedThumbnailRuntime = runtime,
                            modifier = Modifier.weight(1f),
                            onPlayNow = {
                                if (activeAlbum) {
                                    runtime.togglePlayback()
                                } else {
                                    runtime.playAlbum(album)
                                }
                            },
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
                val isActiveTrack = track.id == runtime.currentTrackId
                TrackListRow(
                    track = track,
                    isActive = isActiveTrack,
                    trailingLabel = if (runtime.loadingTrackId == track.id) "加载中" else null,
                    cachedThumbnailRuntime = runtime,
                    activeArtworkBitmap = if (isActiveTrack) runtime.nowPlayingArtwork else null,
                    onPlay = { runtime.playOrToggle(track) },
                    onPlayNext = { runtime.playNext(track) },
                    playNextActionTitle = "下一首",
                    onDownload = {
                        if (runtime.committedSettings.exportTreeUri.isNullOrBlank()) {
                            pendingTrack = track
                            launchSafPicker()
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
                    launchSafPicker()
                } else {
                    runtime.enqueueDownload(context, track)
                }
            }
        )
    }
}
