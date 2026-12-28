package com.gosu.cloudtune.core

import java.util.Locale

enum class LoopMode(val wireValue: String) {
    OFF("off"),
    ALL("all"),
    ONE("one");

    companion object {
        fun fromWire(raw: String?): LoopMode {
            val clean = raw?.trim()?.lowercase(Locale.ROOT)
            return entries.firstOrNull { it.wireValue == clean } ?: ALL
        }
    }
}

enum class PlaybackMode(val wireValue: String, val displayTitle: String) {
    DOWNLOAD_FIRST("download_first", "优先缓存"),
    STREAM_CACHE("stream_cache", "边播边缓存");

    companion object {
        fun fromWire(raw: String?): PlaybackMode {
            val clean = raw?.trim()?.lowercase(Locale.ROOT)
            return entries.firstOrNull { it.wireValue == clean } ?: STREAM_CACHE
        }
    }
}

enum class ModuleTab(val wireValue: String, val title: String) {
    MUSIC("music", "曲库"),
    VIDEO("video", "视频"),
    CLOUD("cloud", "云盘"),
    TRANSFERS("transfers", "传输"),
    SETTINGS("settings", "设置");

    companion object {
        fun fromWire(raw: String?): ModuleTab {
            val clean = raw?.trim()?.lowercase(Locale.ROOT)
            if (clean == "download") return TRANSFERS
            return entries.firstOrNull { it.wireValue == clean } ?: MUSIC
        }
    }
}

enum class AppearanceMode(val wireValue: String, val title: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色"),
    DARK("dark", "深色");

    companion object {
        fun fromWire(raw: String?): AppearanceMode {
            val clean = raw?.trim()?.lowercase(Locale.ROOT)
            return entries.firstOrNull { it.wireValue == clean } ?: SYSTEM
        }
    }
}

enum class BrowserScope {
    CLOUD,
    VIDEO
}

/** Active online session holding non-empty signing keys for the current process run. */
data class ActiveCloudSession(
    val accessToken: String,
    val sessionKey: String,
    val sessionSecret: String,
    val loginName: String?
) {
    companion object {
        fun createOrNull(
            accessToken: String = "",
            sessionKey: String,
            sessionSecret: String,
            loginName: String?
        ): ActiveCloudSession? {
            val k = sessionKey.trim()
            val s = sessionSecret.trim()
            if (k.isEmpty() || s.isEmpty()) return null
            return ActiveCloudSession(
                accessToken = accessToken.trim(),
                sessionKey = k,
                sessionSecret = s,
                loginName = loginName?.trim()?.takeIf { it.isNotEmpty() }
            )
        }
    }
}

/** Cold-start persisted credential supporting 3-tier progressive session restoration. */
data class PersistedRefreshCredential(
    val refreshToken: String? = null,
    val accountName: String? = null,
    val accountKey: String? = accountName,
    val accessToken: String? = null,
    val sessionKey: String? = null,
    val sessionSecret: String? = null,
    val appId: String? = null
) {
    fun withAccountKey(key: String): PersistedRefreshCredential =
        copy(accountKey = key.trim().takeIf { it.isNotEmpty() } ?: accountKey)

    companion object {
        fun createOrNull(
            refreshToken: String? = null,
            accountName: String? = null,
            accountKey: String? = null,
            accessToken: String? = null,
            sessionKey: String? = null,
            sessionSecret: String? = null,
            appId: String? = null
        ): PersistedRefreshCredential? {
            val rt = refreshToken?.trim()?.takeIf { it.isNotEmpty() }
            val at = accessToken?.trim()?.takeIf { it.isNotEmpty() }
            val rawSk = sessionKey?.trim()?.takeIf { it.isNotEmpty() }
            val rawSs = sessionSecret?.trim()?.takeIf { it.isNotEmpty() }
            val (sk, ss) = if (rawSk != null && rawSs != null) rawSk to rawSs else null to null
            if (rt == null && at == null && sk == null) return null
            val normAppId = appId?.trim()?.takeIf { it.isNotEmpty() }
            val normName = accountName?.trim()?.takeIf { it.isNotEmpty() }
            val normKey = accountKey?.trim()?.takeIf { it.isNotEmpty() } ?: normName
            return PersistedRefreshCredential(
                refreshToken = rt,
                accountName = normName,
                accountKey = normKey,
                accessToken = at,
                sessionKey = sk,
                sessionSecret = ss,
                appId = normAppId
            )
        }
    }
}

data class FolderSelection(val id: String, val name: String)

data class RemoteFolder(val id: String, val name: String, val parentId: String? = null)

data class BreadcrumbItem(val id: String?, val name: String) {
    companion object {
        val ROOT = BreadcrumbItem(id = null, name = "我的云盘")
    }
}

data class TrackSummary(
    val id: String,
    val name: String,
    val folderPath: String,
    val sizeBytes: Long,
    val modifiedAt: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val durationSeconds: Double? = null,
    val qualityBadge: String? = null,
    val coverFileId: String? = null,
    val lyricsFileId: String? = null
) {
    val fileExtensionUpper: String
        get() = Cloud189Protocol.fileExtensionUpper(name)

    val isLosslessAudio: Boolean
        get() = Cloud189Protocol.isLosslessAudioFile(name)

    val displayTitle: String
        get() = title?.trim()?.takeIf { it.isNotEmpty() }
            ?: Cloud189Protocol.cleanedDisplayTitle(name)

    val displayArtist: String?
        get() = artist?.trim()?.takeIf { it.isNotEmpty() }

    val displayAlbum: String
        get() = album?.trim()?.takeIf { it.isNotEmpty() }
            ?: folderPath.split('/')
                .map { it.trim() }
                .lastOrNull { it.isNotEmpty() }
            ?: "CloudTune"

    companion object {
        fun mergeCachedMetadata(
            fresh: List<TrackSummary>,
            cached: List<TrackSummary>
        ): List<TrackSummary> {
            if (fresh.isEmpty() || cached.isEmpty()) return fresh
            val cachedById = LinkedHashMap<String, TrackSummary>(cached.size)
            for (item in cached) {
                cachedById.putIfAbsent(item.id, item)
            }
            return fresh.map { item ->
                val old = cachedById[item.id]
                if (old == null || old.sizeBytes != item.sizeBytes || old.modifiedAt != item.modifiedAt) {
                    item
                } else {
                    item.copy(
                        title = item.title?.trim()?.takeIf { it.isNotEmpty() }
                            ?: old.title?.trim()?.takeIf { it.isNotEmpty() },
                        artist = item.artist?.trim()?.takeIf { it.isNotEmpty() }
                            ?: old.artist?.trim()?.takeIf { it.isNotEmpty() },
                        album = item.album?.trim()?.takeIf { it.isNotEmpty() }
                            ?: old.album?.trim()?.takeIf { it.isNotEmpty() },
                        durationSeconds = item.durationSeconds ?: old.durationSeconds,
                        qualityBadge = item.qualityBadge?.trim()?.takeIf { it.isNotEmpty() }
                            ?: old.qualityBadge?.trim()?.takeIf { it.isNotEmpty() },
                        coverFileId = item.coverFileId?.trim()?.takeIf { it.isNotEmpty() },
                        lyricsFileId = item.lyricsFileId?.trim()?.takeIf { it.isNotEmpty() }
                    )
                }
            }
        }
    }
}

data class FolderBrowsePayload(
    val currentFolderId: String,
    val currentFolderName: String,
    val parentFolderId: String?,
    val isRoot: Boolean,
    val folders: List<RemoteFolder>,
    val audioFiles: List<TrackSummary>,
    val videoFiles: List<TrackSummary>,
    val otherFiles: List<TrackSummary>
)

data class BrowserPaneState(
    val breadcrumbs: List<BreadcrumbItem> = listOf(BreadcrumbItem.ROOT),
    val payload: FolderBrowsePayload? = null
)

data class AccountSettings(
    val musicFolder: FolderSelection? = null,
    val cacheLimitMb: Long = 1024L,
    val downloadThreads: Int = DEFAULT_DOWNLOAD_THREADS,
    val cacheThreads: Int = DEFAULT_CACHE_THREADS,
    val playbackMode: PlaybackMode = PlaybackMode.STREAM_CACHE,
    val exportTreeUri: String? = null,
    val exportFolderDisplayName: String? = null,
    val appearanceMode: AppearanceMode = AppearanceMode.SYSTEM,
    val dynamicColorEnabled: Boolean = false
) {
    val cacheLimitBytes: Long get() = cacheLimitMb.coerceAtLeast(MIN_CACHE_LIMIT_MB) * 1024L * 1024L

    companion object {
        const val MIN_CACHE_LIMIT_MB = 256L
        const val MAX_DOWNLOAD_THREADS = 32
        const val MAX_CACHE_THREADS = 16
        const val DEFAULT_DOWNLOAD_THREADS = 8
        const val DEFAULT_CACHE_THREADS = 4
    }
}

data class TransferStatus(
    val id: String,
    val label: String,
    val kind: String,
    val state: String,
    val path: String? = null,
    val canPause: Boolean = false,
    val canResume: Boolean = false,
    val canDelete: Boolean = false,
    val bytesPerSecond: Long = 0L,
    val transferredBytes: Long = 0L,
    val totalBytes: Long? = null,
    /** Queue position of an export; 0 for playback and cache activity, which lists first. */
    val order: Long = 0L
) {
    /** Unfinished and not stopped by the user, including tasks that are queued or waiting for the network. */
    val isActive: Boolean
        get() = state == "running" || state == "streaming" || state == "queued" || state == "waiting_network"

    val localizedStateLabel: String
        get() = when {
            state == "queued" -> "等待中"
            state == "waiting_network" -> "等待网络"
            state == "running" -> "传输中"
            state == "streaming" -> "串流中"
            state == "paused" -> "已暂停"
            state == "completed" -> "已完成"
            state == "failed" -> "失败"
            state.startsWith("failed:") -> {
                val reason = state.removePrefix("failed:").trim()
                if (reason.isEmpty()) "失败" else "失败：$reason"
            }
            else -> state
        }
}

data class TransferSnapshotPayload(
    val totalSpeedBytesPerSecond: Long = 0L,
    val items: List<TransferStatus> = emptyList()
) {
    val hasActiveItems: Boolean
        get() = items.any { it.isActive }
}

data class QueueStepResult(
    val track: TrackSummary?,
    val remainingUpNext: List<TrackSummary>
)

object PlaybackQueueResolver {
    const val RESTART_THRESHOLD_SECONDS: Double = 3.5
    fun buildShuffleOrder(tracks: List<TrackSummary>, anchorTrackId: String?): List<String> {
        if (tracks.isEmpty()) return emptyList()
        val ids = tracks.map { it.id }.toMutableList()
        if (anchorTrackId != null && ids.remove(anchorTrackId)) {
            ids.shuffle()
            return listOf(anchorTrackId) + ids
        }
        ids.shuffle()
        return ids
    }

    fun orderedBaseTracks(
        libraryTracks: List<TrackSummary>,
        shuffle: Boolean,
        shuffleOrderIds: List<String>,
        tracksById: Map<String, TrackSummary>? = null
    ): List<TrackSummary> {
        if (!shuffle || libraryTracks.size <= 1) return libraryTracks
        val byId = tracksById ?: LinkedHashMap<String, TrackSummary>(libraryTracks.size).apply {
            for (track in libraryTracks) {
                putIfAbsent(track.id, track)
            }
        }
        val result = ArrayList<TrackSummary>(libraryTracks.size)
        val seen = HashSet<String>(libraryTracks.size)
        for (id in shuffleOrderIds) {
            val found = byId[id]
            if (found != null && seen.add(id)) {
                result.add(found)
            }
        }
        for (track in libraryTracks) {
            if (seen.add(track.id)) {
                result.add(track)
            }
        }
        return result
    }

    fun insertPlayNext(upNext: List<TrackSummary>, track: TrackSummary): List<TrackSummary> =
        listOf(track) + upNext.filterNot { it.id == track.id }

    fun appendToQueue(upNext: List<TrackSummary>, track: TrackSummary): List<TrackSummary> =
        if (upNext.any { it.id == track.id }) upNext else (upNext + track)

    fun removeFromQueue(upNext: List<TrackSummary>, trackId: String): List<TrackSummary> =
        upNext.filterNot { it.id == trackId }

    fun canSkipNext(
        currentTrack: TrackSummary?,
        libraryTracks: List<TrackSummary>,
        upNextQueue: List<TrackSummary>,
        shuffle: Boolean,
        shuffleOrderIds: List<String>,
        loopMode: LoopMode,
        precomputedOrdered: List<TrackSummary>? = null,
        orderedIndexById: Map<String, Int>? = null
    ): Boolean {
        if (upNextQueue.isNotEmpty()) return true
        val ordered = precomputedOrdered ?: orderedBaseTracks(libraryTracks, shuffle, shuffleOrderIds)
        if (ordered.isEmpty()) return currentTrack != null && loopMode == LoopMode.ONE
        val currentId = currentTrack?.id ?: return true
        val idx = orderedIndexById?.let { it[currentId] ?: -1 } ?: ordered.indexOfFirst { it.id == currentId }
        if (idx < 0) return true
        if (idx + 1 < ordered.size) return true
        return loopMode != LoopMode.OFF
    }

    fun canSkipPrevious(
        currentTrack: TrackSummary?,
        libraryTracks: List<TrackSummary>,
        shuffle: Boolean,
        shuffleOrderIds: List<String>,
        loopMode: LoopMode,
        precomputedOrdered: List<TrackSummary>? = null,
        orderedIndexById: Map<String, Int>? = null,
        currentTimeSeconds: Double = 0.0
    ): Boolean {
        if (currentTrack != null && currentTimeSeconds >= RESTART_THRESHOLD_SECONDS) return true
        val ordered = precomputedOrdered ?: orderedBaseTracks(libraryTracks, shuffle, shuffleOrderIds)
        if (ordered.isEmpty()) return currentTrack != null && loopMode == LoopMode.ONE
        val currentId = currentTrack?.id ?: return true
        val idx = orderedIndexById?.let { it[currentId] ?: -1 } ?: ordered.indexOfFirst { it.id == currentId }
        if (idx < 0) return true
        if (idx > 0) return true
        return loopMode != LoopMode.OFF
    }

    fun resolveNext(
        currentTrack: TrackSummary?,
        libraryTracks: List<TrackSummary>,
        upNextQueue: List<TrackSummary>,
        shuffle: Boolean,
        shuffleOrderIds: List<String>,
        loopMode: LoopMode,
        autoAdvanceAtEnd: Boolean = false,
        precomputedOrdered: List<TrackSummary>? = null,
        orderedIndexById: Map<String, Int>? = null
    ): QueueStepResult {
        if (autoAdvanceAtEnd && loopMode == LoopMode.ONE) {
            return QueueStepResult(currentTrack, upNextQueue)
        }
        if (upNextQueue.isNotEmpty()) {
            return QueueStepResult(upNextQueue.first(), upNextQueue.drop(1))
        }
        val ordered = precomputedOrdered ?: orderedBaseTracks(libraryTracks, shuffle, shuffleOrderIds)
        if (ordered.isEmpty()) {
            return QueueStepResult(if (loopMode == LoopMode.ONE) currentTrack else null, upNextQueue)
        }
        val currentId = currentTrack?.id
        val idx = if (currentId != null) {
            orderedIndexById?.let { it[currentId] ?: -1 } ?: ordered.indexOfFirst { it.id == currentId }
        } else -1
        if (idx < 0) {
            return QueueStepResult(ordered.firstOrNull(), upNextQueue)
        }
        if (idx + 1 < ordered.size) {
            return QueueStepResult(ordered[idx + 1], upNextQueue)
        }
        return when (loopMode) {
            LoopMode.ALL -> QueueStepResult(ordered.firstOrNull(), upNextQueue)
            LoopMode.ONE -> QueueStepResult(currentTrack ?: ordered.firstOrNull(), upNextQueue)
            LoopMode.OFF -> QueueStepResult(null, upNextQueue)
        }
    }

    fun resolvePrevious(
        currentTrack: TrackSummary?,
        libraryTracks: List<TrackSummary>,
        upNextQueue: List<TrackSummary>,
        shuffle: Boolean,
        shuffleOrderIds: List<String>,
        loopMode: LoopMode,
        precomputedOrdered: List<TrackSummary>? = null,
        orderedIndexById: Map<String, Int>? = null
    ): QueueStepResult {
        val ordered = precomputedOrdered ?: orderedBaseTracks(libraryTracks, shuffle, shuffleOrderIds)
        if (ordered.isEmpty()) {
            return QueueStepResult(if (loopMode == LoopMode.ONE) currentTrack else null, upNextQueue)
        }
        val currentId = currentTrack?.id
        val idx = if (currentId != null) {
            orderedIndexById?.let { it[currentId] ?: -1 } ?: ordered.indexOfFirst { it.id == currentId }
        } else -1
        if (idx < 0) {
            return QueueStepResult(ordered.lastOrNull() ?: ordered.firstOrNull(), upNextQueue)
        }
        if (idx > 0) {
            return QueueStepResult(ordered[idx - 1], upNextQueue)
        }
        return when (loopMode) {
            LoopMode.ALL -> QueueStepResult(ordered.lastOrNull(), upNextQueue)
            LoopMode.ONE -> QueueStepResult(currentTrack ?: ordered.firstOrNull(), upNextQueue)
            LoopMode.OFF -> QueueStepResult(null, upNextQueue)
        }
    }

    fun peekPrefetchCandidate(
        currentTrack: TrackSummary?,
        libraryTracks: List<TrackSummary>,
        upNextQueue: List<TrackSummary>,
        shuffle: Boolean,
        shuffleOrderIds: List<String>,
        loopMode: LoopMode,
        precomputedOrdered: List<TrackSummary>? = null,
        orderedIndexById: Map<String, Int>? = null
    ): TrackSummary? {
        if (loopMode == LoopMode.ONE) return null
        return resolveNext(
            currentTrack = currentTrack,
            libraryTracks = libraryTracks,
            upNextQueue = upNextQueue,
            shuffle = shuffle,
            shuffleOrderIds = shuffleOrderIds,
            loopMode = loopMode,
            autoAdvanceAtEnd = true,
            precomputedOrdered = precomputedOrdered,
            orderedIndexById = orderedIndexById
        ).track
    }

    fun upcomingPreview(
        currentTrack: TrackSummary?,
        libraryTracks: List<TrackSummary>,
        upNextQueue: List<TrackSummary>,
        shuffle: Boolean,
        shuffleOrderIds: List<String>,
        loopMode: LoopMode,
        limit: Int = 20,
        precomputedOrdered: List<TrackSummary>? = null,
        orderedIndexById: Map<String, Int>? = null
    ): List<TrackSummary> {
        if (limit <= 0) return emptyList()
        val out = ArrayList<TrackSummary>(minOf(limit, upNextQueue.size + libraryTracks.size))
        out.addAll(upNextQueue.take(limit))
        if (out.size >= limit) return out

        val ordered = precomputedOrdered ?: orderedBaseTracks(libraryTracks, shuffle, shuffleOrderIds)
        if (ordered.isEmpty()) return out

        val seen = out.mapTo(HashSet()) { it.id }
        currentTrack?.id?.let { seen.add(it) }

        val anchorId = upNextQueue.lastOrNull()?.id ?: currentTrack?.id
        val startIndex = anchorId?.let { id ->
            val idx = orderedIndexById?.let { it[id] ?: -1 } ?: ordered.indexOfFirst { it.id == id }
            if (idx >= 0) idx + 1 else 0
        } ?: 0

        for (i in startIndex until ordered.size) {
            val item = ordered[i]
            if (seen.add(item.id)) {
                out.add(item)
                if (out.size >= limit) return out
            }
        }
        if (loopMode == LoopMode.ALL && startIndex > 0) {
            for (i in 0 until minOf(startIndex, ordered.size)) {
                val item = ordered[i]
                if (seen.add(item.id)) {
                    out.add(item)
                    if (out.size >= limit) return out
                }
            }
        }
        return out
    }
}

data class QrLoginStart(val qrContent: String, val message: String)

enum class QrLoginState(val wireValue: String) {
    WAITING_SCAN("waiting_scan"),
    WAITING_CONFIRM("waiting_confirm"),
    AUTHENTICATED("authenticated"),
    EXPIRED("expired")
}

data class QrPollResponse(
    val state: QrLoginState,
    val message: String,
    val accountName: String? = null,
    val redirectUrl: String? = null
)

object CloudTuneFormatters {
    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var size = bytes.toDouble()
        var idx = 0
        while (size >= 1024.0 && idx < units.lastIndex) {
            size /= 1024.0
            idx += 1
        }
        return if (idx > 1) {
            String.format(Locale.US, "%.1f %s", size, units[idx])
        } else {
            String.format(Locale.US, "%.0f %s", size, units[idx])
        }
    }

    fun formatClock(seconds: Double): String {
        if (!seconds.isFinite() || seconds < 0.0) return "00:00"
        val total = seconds.toInt()
        val h = total / 3600
        val m = total / 60 % 60
        val s = total % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    fun formatPercent(transferred: Long, total: Long?): Double? {
        if (total == null || total <= 0L) return null
        return ((transferred.toDouble() / total.toDouble()) * 100.0).coerceIn(0.0, 100.0)
    }
}
