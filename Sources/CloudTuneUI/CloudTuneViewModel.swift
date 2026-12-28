import AVFoundation
import CloudTuneCore
import CryptoKit
import Foundation
import Observation

private final class CachedArtworkPayload: NSObject, @unchecked Sendable {
    let data: Data
    let digest: SHA256Digest

    init(data: Data, digest: SHA256Digest) {
        self.data = data
        self.digest = digest
    }
}

package enum BrowserScope: Sendable {
    case cloud
    case video
}

package enum LibraryViewMode: String, CaseIterable, Identifiable, Sendable {
    case list
    case albums

    package var id: String { rawValue }
    package var title: String { self == .list ? "列表" : "专辑" }
}

package enum InspectorTab: String, CaseIterable, Identifiable, Sendable {
    case queue
    case lyrics

    package var id: String { rawValue }
    package var title: String { self == .lyrics ? "歌词" : "待播" }
}

package struct AlbumGroup: Identifiable, Equatable, Sendable {
    package let id: String
    package let title: String
    package let subtitle: String
    package let tracks: [TrackSummary]
    package let trackIds: Set<String>
    package var leadTrack: TrackSummary { tracks[0] }

    package init(id: String, title: String, subtitle: String, tracks: [TrackSummary]) {
        self.id = id
        self.title = title
        self.subtitle = subtitle
        self.tracks = tracks
        self.trackIds = Set(tracks.map(\.id))
    }

    package func containsTrack(id: String) -> Bool {
        trackIds.contains(id)
    }
}

@MainActor
@Observable
package final class TransferProgressState {
    package var snapshot: TransferSnapshotPayload = TransferSnapshotPayload()

    package init() {}
}

package struct BrowserPaneState: Equatable, Sendable {
    package var breadcrumbs: [BreadcrumbItem]
    package var payload: FolderBrowsePayload?

    package init(breadcrumbs: [BreadcrumbItem] = [.root], payload: FolderBrowsePayload? = nil) {
        self.breadcrumbs = breadcrumbs
        self.payload = payload
    }
}

package struct PendingExternalVideoChoice: Equatable, Identifiable, Sendable {
    package var id: String { video.id }
    package let video: TrackSummary
    package let streamURL: URL?

    package init(video: TrackSummary, streamURL: URL?) {
        self.video = video
        self.streamURL = streamURL
    }
}

@MainActor
@Observable
package final class PlaybackTimeline {
    package var currentTime: Double = 0 {
        didSet {
            let crossed = currentTime >= PlaybackQueueResolver.restartThresholdSeconds
            if isPastRestartThreshold != crossed {
                isPastRestartThreshold = crossed
                onRestartThresholdCrossed?()
            }
            if hasBoundLyricsDocument {
                let nextIdx = boundLyrics.activeLineIndex(at: currentTime)
                if nextIdx != activeLyricLineIndex {
                    activeLyricLineIndex = nextIdx
                }
            }
        }
    }
    package var duration: Double = 0
    package private(set) var isPastRestartThreshold: Bool = false
    package private(set) var activeLyricLineIndex: Int?
    @ObservationIgnored private var boundLyrics: LyricsDocument = .empty
    @ObservationIgnored private var hasBoundLyricsDocument: Bool = false
    @ObservationIgnored fileprivate var onRestartThresholdCrossed: (@MainActor () -> Void)?

    package init(currentTime: Double = 0, duration: Double = 0) {
        self.currentTime = currentTime
        self.duration = duration
        self.isPastRestartThreshold = currentTime >= PlaybackQueueResolver.restartThresholdSeconds
    }

    package func updateLyricsDocument(_ document: LyricsDocument) {
        boundLyrics = document
        hasBoundLyricsDocument = true
        let nextIdx = document.activeLineIndex(at: currentTime)
        if nextIdx != activeLyricLineIndex {
            activeLyricLineIndex = nextIdx
        }
    }

    package func hasBoundLyrics(matching document: LyricsDocument) -> Bool {
        hasBoundLyricsDocument && boundLyrics == document
    }

    package func reset() {
        currentTime = 0
        duration = 0
    }
}

private final class WriteThroughEventRelay: @unchecked Sendable {
    private let lock = NSLock()
    private var handler: (@Sendable (String, String, URL) async -> Void)?

    func bind(_ next: @escaping @Sendable (String, String, URL) async -> Void) {
        lock.withLock { handler = next }
    }

    func forward(accountHash: String, trackId: String, localURL: URL) async {
        let target = lock.withLock { handler }
        await target?(accountHash, trackId, localURL)
    }
}

private final class EarlyMetadataEventRelay: @unchecked Sendable {
    private let lock = NSLock()
    private var handler: (@Sendable (String, String, ParsedAudioMetadata) async -> Void)?

    func bind(_ next: @escaping @Sendable (String, String, ParsedAudioMetadata) async -> Void) {
        lock.withLock { handler = next }
    }

    func forward(accountHash: String, trackId: String, parsed: ParsedAudioMetadata) async {
        let target = lock.withLock { handler }
        await target?(accountHash, trackId, parsed)
    }
}

private final class WeakViewModelCacheLookupBox: @unchecked Sendable {
    private let lock = NSLock()
    private weak var owner: CloudTuneViewModel?

    func bind(_ vm: CloudTuneViewModel) {
        lock.withLock { owner = vm }
    }

    func lookupCachedFile(accountKey: String, trackId: String) async -> URL? {
        let vm = lock.withLock { owner }
        guard let vm else { return nil }
        return await vm.existingCachedFileForExport(accountKey: accountKey, trackId: trackId)
    }
}

private enum DraftSyncScope {
    case none
    case cacheLimitOnly
    case threadsOnly
    case all
}

@MainActor
@Observable
public final class CloudTuneViewModel {
    package typealias LibraryViewMode = CloudTuneUI.LibraryViewMode
    package typealias InspectorTab = CloudTuneUI.InspectorTab
    package typealias AlbumGroup = CloudTuneUI.AlbumGroup

    private static let appearanceDefaultsKey = "com.gosu.cloudtune.appearanceMode"
    private static let volumeDefaultsKey = "com.gosu.cloudtune.playerVolume"
    private static let maxLyricsSidecarBytes = 512 * 1024
    private static let maxCoverSidecarBytes = 8 * 1024 * 1024

    package var appearancePreference: AppearanceMode = .system {
        didSet {
            if persistPreferencesToDefaults {
                userDefaults.set(appearancePreference.rawValue, forKey: Self.appearanceDefaultsKey)
            }
        }
    }
    package var activeModule: ModuleTab = .music {
        didSet {
            if activeModule != .settings {
                lastNonSettingsModule = activeModule
            }
        }
    }
    package private(set) var lastNonSettingsModule: ModuleTab = .music
    package private(set) var isRegularSplitLayoutActive: Bool = false

    package var isBootstrapping: Bool = false
    package var busyLabel: String?
    package var statusMessage: String? {
        didSet {
            if statusMessage == nil {
                statusKind = .info
            }
        }
    }
    package var statusKind: StatusKind = .info
    package var credentialIssue: CredentialIssue?
    package private(set) var canRetryStoredSessionRestore: Bool = false

    /// Info messages dismiss themselves once signed in; the login page keeps them because they carry the QR state.
    package func setStatus(_ message: String?, kind: StatusKind = .info) {
        statusClearTask?.cancel()
        statusClearTask = nil
        statusMessage = message
        statusKind = message == nil ? .info : kind
        guard message != nil, kind == .info, isAuthenticated else { return }
        statusClearTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(4))
            guard !Task.isCancelled else { return }
            self?.statusMessage = nil
        }
    }

    package var isAuthenticated: Bool = false
    package var accountName: String?
    package private(set) var accountStorageKey: String?

    // Strictly separated committed vs draft settings
    package private(set) var committedSettings: AccountSettings = AccountSettings()
    package var cacheLimitDraft: String = "1024"
    package var downloadThreadsDraft: String = String(AccountSettings.defaultDownloadThreads)
    package var cacheThreadsDraft: String = String(AccountSettings.defaultCacheThreads)
    package var settingsValidationError: String?

    package var cacheUsageBytes: UInt64 = 0

    // Login state
    package var qrContent: String?
    package var qrPNGData: Data?
    package var qrHint: String?
    package var isShowingWebLoginSheet: Bool = false

    // Decoupled Cloud & Video browsers + library
    package var cloudBrowser = BrowserPaneState()
    package var videoBrowser = BrowserPaneState()
    package var libraryViewMode: LibraryViewMode = .list
    package var inspectorTab: InspectorTab = .queue
    package var tracks: [TrackSummary] = [] {
        didSet {
            if isInPlaceMetadataBackfill {
                return
            }
            rebuildTrackLookups()
            let idsChanged = tracks.count != oldValue.count
                || zip(tracks, oldValue).contains(where: { $0.id != $1.id })
            if shuffle {
                if idsChanged || shuffleOrderIds.count != tracks.count {
                    shuffleOrderIds = PlaybackQueueResolver.buildShuffleOrder(
                        tracks: tracks,
                        anchorTrackId: currentTrackId
                    )
                } else {
                    rebuildOrderedQueueCache()
                }
            } else {
                rebuildOrderedQueueCache()
            }
            recomputeVisibleTracks(force: true)
            syncRemoteCommandAvailability()
        }
    }
    package var searchQuery: String = "" {
        didSet {
            recomputeVisibleTracks(force: false)
        }
    }
    package private(set) var visibleTracks: [TrackSummary] = []
    @ObservationIgnored package private(set) var visibleTracksGeneration: UInt64 = 0
    @ObservationIgnored package private(set) var tracksById: [String: TrackSummary] = [:]
    @ObservationIgnored package private(set) var trackIndexById: [String: Int] = [:]
    /// Track ids in the order the library table currently shows them; nil means scan order.
    private var libraryOrderIds: [String]?
    @ObservationIgnored private var orderedLibraryTracksCache: [TrackSummary] = []
    @ObservationIgnored private var orderedIndexByIdCache: [String: Int] = [:]
    @ObservationIgnored private var upNextTrackIdSet: Set<String> = []
    @ObservationIgnored private var lastNormalizedSearchQuery: String = ""
    @ObservationIgnored private var isInPlaceMetadataBackfill: Bool = false
    @ObservationIgnored private var cachedAlbumGroups: [AlbumGroup] = []
    @ObservationIgnored private var cachedAlbumGroupsGen: UInt64 = .max

    package var visibleAlbumGroups: [AlbumGroup] {
        _ = visibleTracks.count
        guard !visibleTracks.isEmpty else { return [] }
        if cachedAlbumGroupsGen == visibleTracksGeneration {
            return cachedAlbumGroups
        }
        var orderedAlbumKeys: [String] = []
        var grouped: [String: [TrackSummary]] = [:]
        for track in visibleTracks {
            let key = track.displayAlbum
            if grouped[key] == nil {
                orderedAlbumKeys.append(key)
                grouped[key] = [track]
            } else {
                grouped[key]?.append(track)
            }
        }
        let built: [AlbumGroup] = orderedAlbumKeys.compactMap { key in
            guard let items = grouped[key], !items.isEmpty else { return nil }
            let artistLabel = items.lazy.compactMap(\.displayArtist).first
            let subtitle = artistLabel ?? "\(items.count) 首曲目"
            return AlbumGroup(id: key, title: key, subtitle: subtitle, tracks: items)
        }
        cachedAlbumGroups = built
        cachedAlbumGroupsGen = visibleTracksGeneration
        return built
    }

    // Isolated high-frequency playback clock
    package let timeline = PlaybackTimeline()
    package var currentTime: Double {
        get { timeline.currentTime }
        set { timeline.currentTime = newValue }
    }
    package var duration: Double {
        get { timeline.duration }
        set { timeline.duration = newValue }
    }

    // Playback, lyrics, palette & unified queue state
    package var activeTrack: TrackSummary? {
        didSet { syncRemoteCommandAvailability() }
    }
    package var currentTrackId: String? {
        didSet { syncRemoteCommandAvailability() }
    }
    package var nowPlayingMetadata: NowPlayingMetadata?
    package var lyricsDocument: LyricsDocument = .empty {
        didSet {
            timeline.updateLyricsDocument(lyricsDocument)
        }
    }
    package var isLoadingLyrics: Bool = false
    package var artworkPalette: ArtworkPalette = .emeraldStudioDefault
    package private(set) var recentlyPlayedTracks: [TrackSummary] = []
    package var isPlaying: Bool = false
    package var loadingTrackId: String?
    package var shuffle: Bool = true {
        didSet {
            if shuffle {
                shuffleOrderIds = PlaybackQueueResolver.buildShuffleOrder(
                    tracks: tracks,
                    anchorTrackId: currentTrackId
                )
            } else {
                rebuildOrderedQueueCache()
            }
            syncRemoteCommandAvailability()
        }
    }
    package var loopMode: LoopMode = .all {
        didSet { syncRemoteCommandAvailability() }
    }
    private var savedUnmutedVolume: Double = 0.85
    package var volume: Double = 0.85 {
        didSet {
            let clamped = min(1.0, max(0.0, volume.isFinite ? volume : 0.85))
            if volume != clamped {
                volume = clamped
                return
            }
            if clamped > 0.005 {
                savedUnmutedVolume = clamped
            }
            _player?.volume = Float(clamped)
            if persistPreferencesToDefaults {
                userDefaults.set(clamped, forKey: Self.volumeDefaultsKey)
            }
        }
    }
    package var isMuted: Bool {
        volume <= 0.005
    }
    package var upNextQueue: [TrackSummary] = [] {
        didSet {
            upNextTrackIdSet = Set(upNextQueue.map(\.id))
            syncRemoteCommandAvailability()
        }
    }
    package private(set) var shuffleOrderIds: [String] = [] {
        didSet {
            rebuildOrderedQueueCache()
        }
    }

    // Presentation state (shared across live app & offscreen snapshot scenes)
    package var isShowingNowPlaying: Bool = false
    package var isShowingSettingsSheet: Bool = false
    package var isShowingAlbumStage: Bool = false
    package var isShowingMiniPlayer: Bool = false
    package var isMiniPlayerPinnedOnTop: Bool = true
    package var isShowingFullScreenPlayer: Bool = false

    // Video sheet / external handoff state
    package var activeVideoURL: URL? {
        didSet {
            if activeVideoURL == nil {
                inAppVideoGeneration += 1
                activeInAppVideoTask?.cancel()
                activeInAppVideoTask = nil
                activeInAppVideoTaskId = nil
                activeVideoTrack = nil
                if let token = activeVideoSourceToken {
                    activeVideoSourceToken = nil
                    let server = streamServer
                    Task { await server?.revokeSource(token: token) }
                }
            }
        }
    }
    package var activeVideoTrack: TrackSummary?
    package var shareFileURL: URL?
    package var pendingExternalVideoChoice: PendingExternalVideoChoice?

    // Transfers (isolated @Observable state so workspace root views never subscribe to 5Hz speed ticks)
    package let transferProgress = TransferProgressState()
    package var transferSnapshot: TransferSnapshotPayload {
        get { transferProgress.snapshot }
        set { transferProgress.snapshot = newValue }
    }

    // Runtime collaborators
    package let cloudClient: Cloud189Client
    package let accountStore: AccountScopedStore
    package let semaphore: GlobalTransferSemaphore
    package let streamServer: StreamProxyServer?
    package let transferEngine: TransferEngine
    package private(set) var hasActivePlayerObservers: Bool = false

    private let keychainBackend: KeychainBackend
    private let upstreamFetcher: UpstreamStreamFetcher
    private let userDefaults: UserDefaults
    private let persistPreferencesToDefaults: Bool
    private let enableLiveObservers: Bool
    package var allowsLiveNetworkRequests: Bool { enableLiveObservers }
    private var credentialMachine = CredentialStateMachine()
    private var cacheStore: CacheStore?
    private let nowPlayingCoordinator = NowPlayingCoordinator()

    @ObservationIgnored private var _player: AVPlayer?
    package var player: AVPlayer {
        if let existing = _player {
            return existing
        }
        let created = AVPlayer()
        created.volume = Float(volume)
        _player = created
        return created
    }
    @ObservationIgnored private weak var currentPlayerItem: AVPlayerItem?
    @ObservationIgnored private var timeObserverToken: Any?
    @ObservationIgnored private var endObserver: NSObjectProtocol?
    @ObservationIgnored private var failObserver: NSObjectProtocol?
    @ObservationIgnored private var itemStatusObservation: NSKeyValueObservation?
    @ObservationIgnored private var timeControlObservation: NSKeyValueObservation?
    @ObservationIgnored private var activeSeekToken: UInt64 = 0
    @ObservationIgnored private var isSeekingPlayback: Bool = false
    private var activeBootstrapTask: Task<Void, Never>?
    private var activeBootstrapGen: Int = -1
    private var bootstrapTaskToken: UInt64 = 0
    private var bootstrappingAccountKeyHint: String?
    private var hasRegisteredCredentialCallback: Bool = false
    private var qrPollTask: Task<Void, Never>?
    private var activePlaybackTask: Task<Void, Never>?
    private var activePlaybackTaskId: UUID?
    private var activeInAppVideoTask: Task<Void, Never>?
    private var activeInAppVideoTaskId: UUID?
    private var retrySleepTask: Task<Void, Never>?
    private var prefetchTask: Task<Void, Never>?
    private var sidecarLoadTask: Task<Void, Never>?
    private var statusClearTask: Task<Void, Never>?
    private var libraryPersistTask: Task<Void, Never>?
    private var libraryScanTask: Task<[TrackSummary], Error>?
    private var externalVideoTask: Task<URL, Error>?
    private var hasLoadedExternalLyricsForCurrentTrack: Bool = false
    private var activeAudioSourceToken: String?
    private var activeVideoSourceToken: String?
    private var activeExternalVideoSourceToken: String?
    private var prefetchedTrackId: String?
    private var prefetchingTrackId: String?
    private var authGeneration: Int = 0
    private var playbackGeneration: Int = 0
    private var inAppVideoGeneration: Int = 0
    private var sidecarGeneration: Int = 0
    private var externalVideoGeneration: Int = 0
    private var cloudBrowserGeneration: Int = 0
    private var videoBrowserGeneration: Int = 0
    private var cloudBrowserIdleGeneration: Int = 0
    private var videoBrowserIdleGeneration: Int = 0
    private var browserBusyToken: Int = 0
    private var operationBusyToken: Int = 0
    private var lastAppliedSettingsSeq: UInt64 = 0
    private var recoveryAttempts: Int = 0
    private var currentPlaybackIsLoopback: Bool = false
    private var wasPlayingBeforeInterruption: Bool = false
    private var userPausedOrInterrupted: Bool = false
    package var recoveryState: PlaybackRecoveryState = .idle
    package var allowIndefiniteOnlineBackoff: Bool = false
    package let networkMonitor = NetworkPathMonitor()
    private var networkMonitorListenerID: UUID?
    private var networkWakeWaiters: [UUID: CheckedContinuation<Void, Never>] = [:]
    package var retryBaseDelayMs: Int = 1500
    @ObservationIgnored private var lastPrefetchEvaluatedTrackId: String?
    @ObservationIgnored private var lastPrefetchThresholdCrossed: Bool = false
    @ObservationIgnored private let cachedTrackArtworkLRU: NSCache<NSString, CachedArtworkPayload> = {
        let c = NSCache<NSString, CachedArtworkPayload>()
        c.countLimit = 48
        c.totalCostLimit = 16 * 1024 * 1024
        return c
    }()
    @ObservationIgnored private var cachedArtworkNegativeKeys: Set<String> = []

    /// Loads a cover thumbnail ONLY from already-cached local disk files (track audio or cached sidecar cover).
    /// Zero network requests are ever made; uncached tracks stay on the mineral placeholder.
    package func loadCachedArtworkThumbnail(trackId: String, coverFileId: String?) async -> (Data, SHA256Digest)? {
        guard isAuthenticated, let store = cacheStore else { return nil }
        let cacheKey = "\(trackId)|\(coverFileId ?? "")"
        let nsKey = cacheKey as NSString
        if let hit = cachedTrackArtworkLRU.object(forKey: nsKey) {
            return (hit.data, hit.digest)
        }
        if cachedArtworkNegativeKeys.contains(cacheKey) {
            return nil
        }
        let expectedAuthGen = authGeneration
        let sidecarURL: URL? = if let cid = coverFileId?.trimmedNilIfEmpty {
            await store.peekCachedFile(trackId: "cov-\(cid)")
        } else {
            nil
        }
        let audioURL: URL? = sidecarURL == nil ? await store.peekCachedFile(trackId: trackId) : nil
        guard sidecarURL != nil || audioURL != nil else {
            return nil
        }
        let extracted: (Data, SHA256Digest)? = await Task.detached(priority: .utility) {
            if let sidecarURL,
               let raw = try? Data(contentsOf: sidecarURL),
               !raw.isEmpty {
                let compact = AudioMetadataReader.compactArtworkData(raw, maxPixelSize: 256)
                guard !compact.isEmpty else { return nil }
                return (compact, SHA256.hash(data: compact))
            }
            if let audioURL {
                let rich = await AudioMetadataReader.readRichMetadata(
                    from: audioURL,
                    fallbackTitle: "",
                    fallbackAlbum: "",
                    maxArtworkPixelSize: 256
                )
                if let art = rich.parsed.artworkData, !art.isEmpty {
                    return (art, SHA256.hash(data: art))
                }
            }
            return nil
        }.value
        guard authGeneration == expectedAuthGen, isAuthenticated else { return nil }
        if let extracted {
            let payload = CachedArtworkPayload(data: extracted.0, digest: extracted.1)
            cachedTrackArtworkLRU.setObject(payload, forKey: nsKey, cost: extracted.0.count)
            return extracted
        } else {
            if cachedArtworkNegativeKeys.count > 512 {
                cachedArtworkNegativeKeys.removeAll(keepingCapacity: true)
            }
            cachedArtworkNegativeKeys.insert(cacheKey)
            return nil
        }
    }

    public convenience init() {
        self.init(enableLiveObservers: true)
    }

    package init(
        cloudClient: Cloud189Client = Cloud189Client(),
        accountStore: AccountScopedStore? = nil,
        keychainBackend: KeychainBackend? = nil,
        semaphore: GlobalTransferSemaphore = GlobalTransferSemaphore(),
        upstreamFetcher: UpstreamStreamFetcher = URLSessionUpstreamStreamFetcher(),
        upstreamSessionPool: UpstreamSessionPool? = nil,
        userDefaults: UserDefaults = .standard,
        enableLiveObservers: Bool
    ) {
        self.cloudClient = cloudClient
        let resolvedStore = AccountScopedStore.resolveOrFallback(accountStore)
        self.accountStore = resolvedStore.store
        #if os(macOS)
        self.keychainBackend = keychainBackend ?? MacFileCredentialBackend()
        #else
        self.keychainBackend = keychainBackend ?? SystemKeychainBackend()
        #endif
        self.semaphore = semaphore
        self.upstreamFetcher = upstreamFetcher
        self.userDefaults = userDefaults
        self.enableLiveObservers = enableLiveObservers
        self.persistPreferencesToDefaults = enableLiveObservers
        self.allowIndefiniteOnlineBackoff = enableLiveObservers

        if enableLiveObservers {
            if let savedModeRaw = userDefaults.string(forKey: Self.appearanceDefaultsKey),
               let savedMode = AppearanceMode(rawValue: savedModeRaw) {
                self.appearancePreference = savedMode
            }
            if userDefaults.object(forKey: Self.volumeDefaultsKey) != nil {
                let savedVol = userDefaults.double(forKey: Self.volumeDefaultsKey)
                self.volume = min(1.0, max(0.0, savedVol))
            }
        }

        let cacheLookupBox = WeakViewModelCacheLookupBox()
        let engine = TransferEngine(
            semaphore: semaphore,
            fetcher: upstreamFetcher,
            urlRefresher: { [cloudClient] trackId, failedURL in
                try await cloudClient.refreshDownloadURL(fileId: trackId, failedURL: failedURL)
            },
            edgeURLRecorder: { [cloudClient] trackId, finalURL in
                await cloudClient.recordResolvedEdgeURL(fileId: trackId, finalURL: finalURL)
            },
            cachedFileResolver: { [cacheLookupBox] accountKey, trackId in
                await cacheLookupBox.lookupCachedFile(accountKey: accountKey, trackId: trackId)
            }
        ) { [cloudClient] trackId in
            try await cloudClient.resolveDownloadURL(fileId: trackId)
        }
        self.transferEngine = engine

        let writeThroughRelay = WriteThroughEventRelay()
        let earlyMetadataRelay = EarlyMetadataEventRelay()
        var startupWarning = resolvedStore.warning
        if enableLiveObservers {
            do {
                self.streamServer = try StreamProxyServer(
                    semaphore: semaphore,
                    fetcher: upstreamFetcher,
                    onAccountStreamStatusUpdate: { id, accountHash, status in
                        await engine.updateExternalTransferStatus(id: id, accountHash: accountHash, status: status)
                    },
                    onWriteThroughCompleted: { accountHash, trackId, localURL in
                        await writeThroughRelay.forward(accountHash: accountHash, trackId: trackId, localURL: localURL)
                    },
                    urlRefresher: { [cloudClient] trackId, failedURL in
                        try await cloudClient.refreshDownloadURL(fileId: trackId, failedURL: failedURL)
                    },
                    onEdgeURLResolved: { [cloudClient] trackId, finalURL in
                        await cloudClient.recordResolvedEdgeURL(fileId: trackId, finalURL: finalURL)
                    },
                    onEarlyMetadata: { accountHash, trackId, parsed in
                        await earlyMetadataRelay.forward(accountHash: accountHash, trackId: trackId, parsed: parsed)
                    }
                )
            } catch {
                self.streamServer = nil
                startupWarning = "本地流代理启动失败：\(error.localizedDescription)"
            }
        } else {
            self.streamServer = nil
        }

        cacheLookupBox.bind(self)
        if let startupWarning {
            self.setStatus(startupWarning, kind: .error)
        }
        syncDraftsFromCommitted()
        timeline.updateLyricsDocument(lyricsDocument)

        timeline.onRestartThresholdCrossed = { [weak self] in
            self?.syncRemoteCommandAvailability()
        }
        writeThroughRelay.bind { [weak self] accountHash, trackId, localURL in
            await self?.handleWriteThroughCompleted(accountHash: accountHash, trackId: trackId, localFileURL: localURL)
        }
        earlyMetadataRelay.bind { [weak self] accountHash, trackId, parsed in
            await self?.handleEarlyStreamMetadata(accountHash: accountHash, trackId: trackId, parsed: parsed)
        }
        Task { [weak self] in
            await self?.ensureCredentialRefreshCallbackRegistered()
            await engine.setOnActivityChange { [weak self] snapshot, hasActive in
                Task { @MainActor [weak self] in
                    await self?.handleTransferActivityChange(snapshot: snapshot, hasActive: hasActive)
                }
            }
        }
        let effectiveUpstreamPool: UpstreamSessionPool? = upstreamSessionPool ?? (enableLiveObservers ? .shared : nil)
        self.networkMonitorListenerID = networkMonitor.addListener { [weak self, cloudClient, streamServer = self.streamServer, effectiveUpstreamPool] snap, epochAdvanced in
            if epochAdvanced {
                if let effectiveUpstreamPool {
                    _ = effectiveUpstreamPool.onNetworkEpochAdvanced(snap.networkEpoch)
                }
                _ = streamServer?.ensureListeningSocketHealthy()
                Task { await cloudClient.invalidateAllEdgeURLs() }
            }
            if snap.isOnline || epochAdvanced {
                Task { @MainActor [weak self] in
                    self?.wakeNetworkRecoveryWaiters()
                    await self?.retrySessionRestoreAfterReconnect()
                }
            }
        }
        if enableLiveObservers {
            networkMonitor.start()
            setupPlayerAndRemoteCommands()
        }
    }

    /// Launching offline leaves the stored session unrestored; pick it up once the network is back unless the user
    /// is already signing in another way.
    private func retrySessionRestoreAfterReconnect() async {
        guard canRetryStoredSessionRestore, credentialIssue == nil, networkMonitor.isOnline,
              !isAuthenticated, !isBootstrapping, qrContent == nil, !isShowingWebLoginSheet else { return }
        await bootstrap()
    }

    private func wakeNetworkRecoveryWaiters() {
        let waiters = Array(networkWakeWaiters.values)
        networkWakeWaiters.removeAll()
        for cont in waiters {
            cont.resume()
        }
    }

    private func awaitNetworkOnlineOrEpochAdvance() async {
        while !networkMonitor.isOnline && !Task.isCancelled && !userPausedOrInterrupted && isAuthenticated {
            let waiterID = UUID()
            await withTaskCancellationHandler {
                await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                    if networkMonitor.isOnline || Task.isCancelled || userPausedOrInterrupted || !isAuthenticated {
                        cont.resume()
                        return
                    }
                    networkWakeWaiters[waiterID] = cont
                }
            } onCancel: {
                Task { @MainActor [weak self] in
                    if let removed = self?.networkWakeWaiters.removeValue(forKey: waiterID) {
                        removed.resume()
                    }
                }
            }
        }
    }

    private func sleepInterruptibleByNetworkWake(milliseconds: Int) async {
        guard milliseconds > 0, !Task.isCancelled else { return }
        let waiterID = UUID()
        let timerTask = Task<Void, Never> { @MainActor [weak self] in
            do {
                try await Task.sleep(for: .milliseconds(milliseconds))
            } catch {
                return
            }
            if let cont = self?.networkWakeWaiters.removeValue(forKey: waiterID) {
                cont.resume()
            }
        }
        retrySleepTask?.cancel()
        retrySleepTask = timerTask
        defer {
            timerTask.cancel()
            if retrySleepTask == timerTask {
                retrySleepTask = nil
            }
        }
        await withTaskCancellationHandler {
            await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                if Task.isCancelled || userPausedOrInterrupted || !isAuthenticated {
                    cont.resume()
                    return
                }
                networkWakeWaiters[waiterID] = cont
            }
        } onCancel: {
            timerTask.cancel()
            Task { @MainActor [weak self] in
                if let removed = self?.networkWakeWaiters.removeValue(forKey: waiterID) {
                    removed.resume()
                }
            }
        }
    }

    private func ensureCredentialRefreshCallbackRegistered() async {
        guard !hasRegisteredCredentialCallback else { return }
        hasRegisteredCredentialCallback = true
        await cloudClient.setOnCredentialRefreshed { [weak self, weak cloudClient] refreshedCred, refreshedEpoch in
            guard let cloudClient, await cloudClient.currentSessionEpoch == refreshedEpoch else { return }
            await MainActor.run {
                guard let self else { return }
                if self.isAuthenticated, let activeKey = self.activeAccountKey {
                    let updated = refreshedCred.withAccountKey(activeKey)
                    if self.credentialMachine.cachedCredential != updated {
                        _ = self.saveCredentialReportingIssue(updated)
                    }
                } else if self.activeBootstrapTask != nil, self.activeBootstrapGen == self.authGeneration {
                    let updated = if let hint = self.bootstrappingAccountKeyHint {
                        refreshedCred.withAccountKey(hint)
                    } else {
                        refreshedCred
                    }
                    if self.credentialMachine.cachedCredential != updated {
                        _ = self.saveCredentialReportingIssue(updated)
                    }
                }
            }
        }
    }

    #if DEBUG
    public static func fixture(scene: SnapshotScene, fixture: RepresentativeFixture) -> CloudTuneViewModel {
        let isolatedRoot = FileManager.default.temporaryDirectory
            .appendingPathComponent("cloudtune-fixture-\(UUID().uuidString)", isDirectory: true)
        let isolatedStore: AccountScopedStore?
        do {
            isolatedStore = try AccountScopedStore(rootDirectory: isolatedRoot)
        } catch {
            isolatedStore = nil
        }
        let vm = CloudTuneViewModel(
            accountStore: isolatedStore,
            keychainBackend: InMemoryKeychainBackend(),
            enableLiveObservers: false
        )
        let resolvedAppearance = fixture.settings.appearanceMode ?? .system
        let committed = AccountSettings(
            musicFolder: fixture.currentFolder,
            cacheLimitMb: fixture.settings.cacheLimitMb,
            downloadThreads: fixture.settings.downloadThreads,
            cacheThreads: fixture.settings.cacheThreads,
            playbackMode: fixture.settings.playbackMode,
            exportFolderDisplayName: "Downloads",
            appearanceMode: resolvedAppearance,
            dynamicColorEnabled: fixture.settings.dynamicColorEnabled ?? false
        )
        vm.committedSettings = committed
        vm.appearancePreference = resolvedAppearance
        vm.syncDraftsFromCommitted()

        switch scene {
        case .authIdle:
            vm.isAuthenticated = false
            vm.accountName = nil
            vm.accountStorageKey = nil
            vm.cacheUsageBytes = 0
        case .authQr:
            vm.isAuthenticated = false
            vm.accountName = nil
            vm.accountStorageKey = nil
            vm.cacheUsageBytes = 0
            vm.qrContent = fixture.qrLogin.qrContent
            vm.qrHint = fixture.qrLogin.message
            vm.setStatus(fixture.qrLogin.message, kind: .info)
            vm.qrPNGData = QRCodeGenerator.generatePNGData(content: fixture.qrLogin.qrContent, dimension: 480)
        case .music, .video, .download, .errorBanner, .cloud, .settings, .nowPlaying:
            vm.isAuthenticated = true
            vm.accountName = fixture.accountName
            vm.accountStorageKey = fixture.accountName
            vm.cacheUsageBytes = fixture.settings.cacheUsageBytes
            let pane = BrowserPaneState(breadcrumbs: fixture.breadcrumbs, payload: fixture.browser)
            vm.cloudBrowser = pane
            vm.videoBrowser = pane
            var seededTracks = fixture.libraryTracks
            let fixtureArtist = fixture.nowPlaying.artist.trimmedNilIfEmpty
            let fixtureAlbum = fixture.nowPlaying.album.trimmedNilIfEmpty
            if let idx = seededTracks.firstIndex(where: { $0.id == fixture.nowPlaying.trackId }) {
                if let fixtureArtist { seededTracks[idx].artist = fixtureArtist }
                if let fixtureAlbum { seededTracks[idx].album = fixtureAlbum }
            }
            vm.tracks = seededTracks
            var active = seededTracks.first { $0.id == fixture.nowPlaying.trackId }
                ?? fixture.browser.audioFiles.first { $0.id == fixture.nowPlaying.trackId }
            if active?.id == fixture.nowPlaying.trackId {
                if let fixtureArtist { active?.artist = fixtureArtist }
                if let fixtureAlbum { active?.album = fixtureAlbum }
            }
            vm.activeTrack = active
            vm.currentTrackId = fixture.nowPlaying.trackId
            vm.shuffle = fixture.nowPlaying.shuffle
            vm.shuffleOrderIds = seededTracks.map(\.id)
            vm.loopMode = fixture.nowPlaying.loopMode
            vm.upNextQueue = Array(seededTracks.filter { $0.id != fixture.nowPlaying.trackId }.prefix(2))
            vm.recentlyPlayedTracks = Array(seededTracks.suffix(2))
            vm.nowPlayingMetadata = NowPlayingMetadata(
                title: fixture.nowPlaying.title,
                artist: fixture.nowPlaying.artist,
                album: fixture.nowPlaying.album,
                artworkData: nil,
                qualityBadge: fixture.nowPlaying.qualityBadge
            )
            vm.lyricsDocument = fixture.nowPlaying.lyricsLrc.map(LyricsParser.parse) ?? .empty
            vm.isPlaying = (scene == .errorBanner) ? false : fixture.nowPlaying.isPlaying
            vm.currentTime = fixture.nowPlaying.currentTimeSeconds
            vm.duration = fixture.nowPlaying.durationSeconds
            vm.transferSnapshot = fixture.transferSnapshot
            if scene == .errorBanner {
                vm.setStatus(fixture.errorBanner.statusMessage, kind: .error)
            } else {
                vm.statusMessage = fixture.nowPlaying.statusMessage
            }

            switch scene {
            case .video:
                vm.activeModule = .video
            case .download:
                vm.activeModule = .transfers
            case .cloud:
                vm.activeModule = .cloud
            case .settings:
                vm.activeModule = .settings
                vm.isShowingSettingsSheet = true
            case .nowPlaying:
                vm.activeModule = .music
                vm.isShowingNowPlaying = true
            default:
                vm.activeModule = .music
            }
        }
        return vm
    }
    #endif

    private func rebuildTrackLookups() {
        var byId: [String: TrackSummary] = [:]
        var indexById: [String: Int] = [:]
        byId.reserveCapacity(tracks.count)
        indexById.reserveCapacity(tracks.count)
        for (idx, track) in tracks.enumerated() where byId[track.id] == nil {
            byId[track.id] = track
            indexById[track.id] = idx
        }
        tracksById = byId
        trackIndexById = indexById
    }

    /// Keeps next/previous consistent with the sort order the user picked in the library table.
    package func setLibraryOrder(ids: [String]?) {
        guard libraryOrderIds != ids else { return }
        libraryOrderIds = ids
        guard !shuffle else { return }
        rebuildOrderedQueueCache()
        syncRemoteCommandAvailability()
    }

    private func rebuildOrderedQueueCache() {
        if let orderIds = shuffle ? shuffleOrderIds : libraryOrderIds, tracks.count > 1 {
            let ordered = PlaybackQueueResolver.orderedBaseTracks(
                libraryTracks: tracks,
                shuffle: true,
                shuffleOrderIds: orderIds,
                tracksById: tracksById
            )
            var idxMap: [String: Int] = [:]
            idxMap.reserveCapacity(ordered.count)
            for (idx, item) in ordered.enumerated() where idxMap[item.id] == nil {
                idxMap[item.id] = idx
            }
            orderedLibraryTracksCache = ordered
            orderedIndexByIdCache = idxMap
        } else {
            orderedLibraryTracksCache = tracks
            orderedIndexByIdCache = trackIndexById
        }
    }

    private func recomputeVisibleTracks(force: Bool) {
        let trimmed = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        let normalizedKey = trimmed.lowercased()
        if !force && normalizedKey == lastNormalizedSearchQuery {
            return
        }
        lastNormalizedSearchQuery = normalizedKey
        if trimmed.isEmpty {
            visibleTracks = tracks
        } else {
            visibleTracks = tracks.filter {
                $0.name.localizedStandardContains(trimmed)
                    || $0.folderPath.localizedStandardContains(trimmed)
                    || ($0.title?.localizedStandardContains(trimmed) == true)
                    || ($0.artist?.localizedStandardContains(trimmed) == true)
                    || ($0.album?.localizedStandardContains(trimmed) == true)
            }
        }
        visibleTracksGeneration &+= 1
    }

    package func isManualUpNext(trackId: String) -> Bool {
        _ = upNextQueue.count
        return upNextTrackIdSet.contains(trackId)
    }

    #if DEBUG
    package nonisolated func invokeRemoteCommandForTesting(_ command: TestableRemoteCommand) -> Bool {
        nowPlayingCoordinator.invokeRemoteCommandForTesting(command)
    }
    #endif

    package var currentTrack: TrackSummary? {
        if let activeTrack, activeTrack.id == currentTrackId || currentTrackId == nil {
            return activeTrack
        }
        guard let currentTrackId else { return nil }
        _ = tracks.count
        return tracksById[currentTrackId]
            ?? cloudBrowser.payload?.audioFiles.first { $0.id == currentTrackId }
            ?? activeTrack
    }

    /// Title for every now-playing surface. Tag titles are shown verbatim; only file names get cleaned.
    package var nowPlayingTitle: String? {
        nowPlayingMetadata?.title.trimmedNilIfEmpty ?? currentTrack?.displayTitle
    }

    package var nowPlayingSubtitle: String {
        let artist = nowPlayingMetadata?.artist?.trimmedNilIfEmpty ?? currentTrack?.displayArtist
        let album = nowPlayingMetadata?.album?.trimmedNilIfEmpty ?? currentTrack?.displayAlbum
        return [artist, album].compactMap { $0?.trimmedNilIfEmpty }.joined(separator: " · ")
    }

    /// Same count as `upcomingTracks.count`, without materializing the list.
    package var upcomingCount: Int {
        _ = tracks.count
        _ = shuffleOrderIds.count
        _ = libraryOrderIds
        let anchorId = upNextQueue.last?.id ?? currentTrack?.id
        let start = anchorId.flatMap { orderedIndexByIdCache[$0] }.map { $0 + 1 } ?? 0
        let firstEligible = loopMode == .all ? 0 : start
        var excluded = Set(upNextQueue.map(\.id))
        if let currentId = currentTrack?.id { excluded.insert(currentId) }
        let overlap = excluded.count { (orderedIndexByIdCache[$0] ?? -1) >= firstEligible }
        return upNextQueue.count + max(0, orderedIndexByIdCache.count - firstEligible - overlap)
    }

    package var upcomingTracks: [TrackSummary] {
        _ = tracks.count
        _ = shuffleOrderIds.count
        _ = libraryOrderIds
        let unboundedLimit = max(64, upNextQueue.count + tracks.count)
        return PlaybackQueueResolver.upcomingPreview(
            currentTrack: currentTrack,
            libraryTracks: tracks,
            upNextQueue: upNextQueue,
            shuffle: shuffle,
            shuffleOrderIds: shuffleOrderIds,
            loopMode: loopMode,
            limit: unboundedLimit,
            orderedTracks: orderedLibraryTracksCache,
            orderedIndexById: orderedIndexByIdCache
        )
    }

    package var canSkipNext: Bool {
        _ = tracks.count
        _ = shuffleOrderIds.count
        return PlaybackQueueResolver.canSkipNext(
            currentTrack: currentTrack,
            libraryTracks: tracks,
            upNextQueue: upNextQueue,
            shuffle: shuffle,
            shuffleOrderIds: shuffleOrderIds,
            loopMode: loopMode,
            orderedTracks: orderedLibraryTracksCache,
            orderedIndexById: orderedIndexByIdCache
        )
    }

    package var canSkipPrevious: Bool {
        _ = tracks.count
        _ = shuffleOrderIds.count
        let effectiveTime = timeline.isPastRestartThreshold ? PlaybackQueueResolver.restartThresholdSeconds : 0
        return PlaybackQueueResolver.canSkipPrevious(
            currentTrack: currentTrack,
            libraryTracks: tracks,
            shuffle: shuffle,
            shuffleOrderIds: shuffleOrderIds,
            loopMode: loopMode,
            orderedTracks: orderedLibraryTracksCache,
            orderedIndexById: orderedIndexByIdCache,
            currentTimeSeconds: effectiveTime
        )
    }

    package var downloadTransfers: [TransferStatus] {
        transferSnapshot.items.filter { $0.kind == "download" }
    }

    package var activeStreamAndCacheTransfers: [TransferStatus] {
        transferSnapshot.items.filter { $0.kind != "download" }
    }

    package var downloadableBrowserFiles: [TrackSummary] {
        guard let payload = cloudBrowser.payload else { return [] }
        return payload.audioFiles + payload.videoFiles + payload.otherFiles
    }

    package var qrHost: String? {
        guard let qrContent, let url = URL(string: qrContent) else { return nil }
        return url.host
    }

    // MARK: - Settings Draft Safety & Checked Persistence

    package func syncDraftsFromCommitted() {
        applyDraftSync(.all)
    }

    private func applyDraftSync(_ scope: DraftSyncScope) {
        switch scope {
        case .none:
            return
        case .cacheLimitOnly:
            cacheLimitDraft = String(committedSettings.cacheLimitMb)
        case .threadsOnly:
            downloadThreadsDraft = String(committedSettings.downloadThreads)
            cacheThreadsDraft = String(committedSettings.cacheThreads)
        case .all:
            cacheLimitDraft = String(committedSettings.cacheLimitMb)
            downloadThreadsDraft = String(committedSettings.downloadThreads)
            cacheThreadsDraft = String(committedSettings.cacheThreads)
        }
        if let previousError = settingsValidationError, statusMessage == previousError {
            statusMessage = nil
        }
        settingsValidationError = nil
    }

    package var hasUnsavedSettingsDrafts: Bool {
        cacheLimitDraft.trimmingCharacters(in: .whitespacesAndNewlines) != String(committedSettings.cacheLimitMb)
            || downloadThreadsDraft.trimmingCharacters(in: .whitespacesAndNewlines) != String(committedSettings.downloadThreads)
            || cacheThreadsDraft.trimmingCharacters(in: .whitespacesAndNewlines) != String(committedSettings.cacheThreads)
    }

    package func noteDraftEdited() {
        if let previousError = settingsValidationError, statusMessage == previousError {
            statusMessage = nil
        }
        settingsValidationError = nil
    }

    package var isIOSSettingsPresented: Bool {
        isShowingSettingsSheet || activeModule == .settings
    }

    package var effectiveRegularDetailModule: ModuleTab {
        activeModule == .settings ? lastNonSettingsModule : activeModule
    }

    package func openIOSSettings(usesRegularSplitLayout: Bool) {
        isRegularSplitLayoutActive = usesRegularSplitLayout
        isShowingSettingsSheet = true
        if usesRegularSplitLayout {
            if activeModule == .settings {
                activeModule = lastNonSettingsModule
            }
        } else {
            if activeModule != .settings {
                activeModule = .settings
            }
        }
    }

    @discardableResult
    package func closeIOSSettings(force: Bool = false) -> Bool {
        if !force {
            guard canCloseSettingsSurface() else { return false }
        } else {
            isShowingSettingsSheet = false
            settingsValidationError = nil
        }
        if activeModule == .settings {
            activeModule = lastNonSettingsModule
        }
        return true
    }

    @discardableResult
    package func handleRegularSettingsSheetDismissal(usesRegularSplitLayout: Bool) -> Bool {
        guard usesRegularSplitLayout && isRegularSplitLayoutActive else {
            return false
        }
        return closeIOSSettings()
    }

    package func synchronizeIOSSettingsPresentation(usesRegularSplitLayout: Bool) {
        isRegularSplitLayoutActive = usesRegularSplitLayout
        guard isIOSSettingsPresented else { return }
        if usesRegularSplitLayout {
            if !isShowingSettingsSheet {
                isShowingSettingsSheet = true
            }
            if activeModule == .settings {
                activeModule = lastNonSettingsModule
            }
        } else {
            if !isShowingSettingsSheet {
                isShowingSettingsSheet = true
            }
            if activeModule != .settings {
                activeModule = .settings
            }
        }
    }

    @discardableResult
    package func canCloseSettingsSurface() -> Bool {
        guard !hasUnsavedSettingsDrafts else {
            if settingsValidationError == nil {
                let msg = "尚有未应用的设置草稿，请先点击「应用」或「还原修改」后再关闭。"
                settingsValidationError = msg
                setStatus(msg, kind: .error)
            }
            return false
        }
        isShowingSettingsSheet = false
        if activeModule == .settings {
            activeModule = lastNonSettingsModule
        }
        return true
    }

    private func parseValidatedCacheLimitDraft() -> UInt64? {
        guard let parsed = UInt64(cacheLimitDraft.trimmingCharacters(in: .whitespacesAndNewlines)),
              parsed >= AccountSettings.minCacheLimitMB else {
            let msg = "缓存上限至少设为 256 MB。"
            settingsValidationError = msg
            setStatus(msg, kind: .error)
            return nil
        }
        return parsed
    }

    private func parseValidatedTransferThreadsDraft() -> (downloadThreads: Int, cacheThreads: Int)? {
        guard let dl = Int(downloadThreadsDraft.trimmingCharacters(in: .whitespacesAndNewlines)),
              (1...AccountSettings.maxDownloadThreads).contains(dl) else {
            let msg = "下载线程范围是 1-\(AccountSettings.maxDownloadThreads)"
            settingsValidationError = msg
            setStatus(msg, kind: .error)
            return nil
        }
        guard let ct = Int(cacheThreadsDraft.trimmingCharacters(in: .whitespacesAndNewlines)),
              (1...AccountSettings.maxCacheThreads).contains(ct) else {
            let msg = "缓存线程范围是 1-\(AccountSettings.maxCacheThreads)"
            settingsValidationError = msg
            setStatus(msg, kind: .error)
            return nil
        }
        return (dl, ct)
    }

    @discardableResult
    package func commitPendingSettingsDraftsIfNeeded() async -> Bool {
        let cacheDirty = cacheLimitDraft.trimmingCharacters(in: .whitespacesAndNewlines) != String(committedSettings.cacheLimitMb)
        let threadsDirty = downloadThreadsDraft.trimmingCharacters(in: .whitespacesAndNewlines) != String(committedSettings.downloadThreads)
            || cacheThreadsDraft.trimmingCharacters(in: .whitespacesAndNewlines) != String(committedSettings.cacheThreads)
        guard cacheDirty || threadsDirty else {
            return true
        }

        let parsedCacheLimit: UInt64?
        if cacheDirty {
            guard let validLimit = parseValidatedCacheLimitDraft() else { return false }
            parsedCacheLimit = validLimit
        } else {
            parsedCacheLimit = nil
        }

        let parsedThreads: (downloadThreads: Int, cacheThreads: Int)?
        if threadsDirty {
            guard let validThreads = parseValidatedTransferThreadsDraft() else { return false }
            parsedThreads = validThreads
        } else {
            parsedThreads = nil
        }

        let successMessage: String = switch (cacheDirty, threadsDirty) {
        case (true, true): "设置已更新"
        case (true, false): "缓存限制已更新"
        case (false, true): "传输参数已更新"
        case (false, false): "设置已更新"
        }
        let syncScope: DraftSyncScope = switch (cacheDirty, threadsDirty) {
        case (true, true): .all
        case (true, false): .cacheLimitOnly
        case (false, true): .threadsOnly
        case (false, false): .none
        }

        guard await mutateCommittedSettings(
            successMessage: successMessage,
            draftSync: syncScope,
            { settings in
                if let parsedCacheLimit {
                    settings.cacheLimitMb = parsedCacheLimit
                }
                if let parsedThreads {
                    settings.downloadThreads = parsedThreads.downloadThreads
                    settings.cacheThreads = parsedThreads.cacheThreads
                }
            }
        ) else {
            return false
        }

        if parsedCacheLimit != nil, let capturedStore = cacheStore {
            let expectedAccount = activeAccountKey
            do {
                let pruned = try await capturedStore.pruneToLimit(limitBytes: committedSettings.cacheLimitBytes)
                if isAuthenticated, activeAccountKey == expectedAccount, cacheStore === capturedStore {
                    cacheUsageBytes = pruned
                    cachedTrackArtworkLRU.removeAllObjects()
                    cachedArtworkNegativeKeys.removeAll()
                }
            } catch {
                if isAuthenticated, activeAccountKey == expectedAccount {
                    setStatus("缓存清理遇到异常：\(error.localizedDescription)", kind: .error)
                }
            }
        }
        return true
    }

    @discardableResult
    package func commitCacheLimitDraft() async -> Bool {
        guard let parsed = parseValidatedCacheLimitDraft() else {
            return false
        }
        guard await mutateCommittedSettings(
            successMessage: "缓存限制已更新",
            draftSync: .cacheLimitOnly,
            { $0.cacheLimitMb = parsed }
        ) else {
            return false
        }
        if let capturedStore = cacheStore {
            let expectedAccount = activeAccountKey
            do {
                let pruned = try await capturedStore.pruneToLimit(limitBytes: committedSettings.cacheLimitBytes)
                if isAuthenticated, activeAccountKey == expectedAccount, cacheStore === capturedStore {
                    cacheUsageBytes = pruned
                    cachedTrackArtworkLRU.removeAllObjects()
                    cachedArtworkNegativeKeys.removeAll()
                }
            } catch {
                if isAuthenticated, activeAccountKey == expectedAccount {
                    setStatus("缓存清理遇到异常：\(error.localizedDescription)", kind: .error)
                }
            }
        }
        return true
    }

    @discardableResult
    package func commitTransferThreadsDraft() async -> Bool {
        guard let parsed = parseValidatedTransferThreadsDraft() else {
            return false
        }
        return await mutateCommittedSettings(
            successMessage: "传输参数已更新",
            draftSync: .threadsOnly,
            { settings in
                settings.downloadThreads = parsed.downloadThreads
                settings.cacheThreads = parsed.cacheThreads
            }
        )
    }

    package func updatePlaybackMode(_ mode: PlaybackMode) async {
        let msg = mode == .downloadFirst ? "已切到优先缓存播放" : "已切到边播边缓存"
        _ = await mutateCommittedSettings(successMessage: msg, draftSync: .none) {
            $0.playbackMode = mode
        }
    }

    package func setAppearanceMode(_ mode: AppearanceMode) async {
        appearancePreference = mode
        _ = await mutateCommittedSettings(
            successMessage: nil,
            failurePrefix: "保存外观设置失败",
            draftSync: .none
        ) {
            $0.appearanceMode = mode
        }
    }

    @discardableResult
    private func mutateCommittedSettings(
        expectedAccount: String? = nil,
        successMessage: String?,
        failurePrefix: String = "保存设置失败",
        draftSync: DraftSyncScope,
        _ transform: @escaping @Sendable (inout AccountSettings) -> Void
    ) async -> Bool {
        let targetAccount = expectedAccount ?? activeAccountKey
        guard let accountId = targetAccount else {
            guard expectedAccount == nil else { return false }
            var next = committedSettings
            transform(&next)
            committedSettings = next
            applyDraftSync(draftSync)
            if let successMessage {
                setStatus(successMessage, kind: .info)
            }
            return true
        }

        let baseSnapshot = committedSettings
        do {
            let mutated = try await accountStore.mutateSettings(
                for: accountId,
                base: baseSnapshot,
                transform
            )
            guard isAuthenticated, activeAccountKey == accountId else {
                return false
            }
            if mutated.sequence >= lastAppliedSettingsSeq {
                lastAppliedSettingsSeq = mutated.sequence
                committedSettings = mutated.settings
            }
            applyDraftSync(draftSync)
            if let successMessage {
                setStatus(successMessage, kind: .info)
            }
            return true
        } catch {
            if isAuthenticated, activeAccountKey == accountId {
                setStatus("\(failurePrefix)：\(error.localizedDescription)", kind: .error)
            }
            return false
        }
    }

    private var activeAccountKey: String? {
        accountStorageKey?.trimmedNilIfEmpty ?? accountName?.nilIfNotDefaultDisplayName
    }

    @discardableResult
    private func saveCredentialReportingIssue(_ credential: PersistedRefreshCredential) -> String? {
        do {
            try credentialMachine.save(credential, backend: keychainBackend)
            return nil
        } catch {
            let warning = "登录凭据保存失败：\(error.localizedDescription)"
            setStatus(warning, kind: .error)
            return warning
        }
    }

    // MARK: - Bootstrap & Auth

    package func retrySessionRestore() async {
        await bootstrap(userInitiatedKeychainRetry: true)
    }

    public func bootstrap(userInitiatedKeychainRetry: Bool = false) async {
        guard !isAuthenticated else { return }
        await ensureCredentialRefreshCallbackRegistered()
        guard !isAuthenticated else { return }

        if let existing = activeBootstrapTask, activeBootstrapGen == authGeneration {
            await existing.value
            if !userInitiatedKeychainRetry || isAuthenticated {
                return
            }
        }
        guard !isAuthenticated else { return }

        let expectedAuthGen = authGeneration
        bootstrapTaskToken &+= 1
        let myToken = bootstrapTaskToken
        activeBootstrapGen = expectedAuthGen

        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            await self.performBootstrap(
                expectedAuthGen: expectedAuthGen,
                token: myToken,
                userInitiatedKeychainRetry: userInitiatedKeychainRetry
            )
        }
        activeBootstrapTask = task
        await task.value
    }

    private func performBootstrap(
        expectedAuthGen: Int,
        token: UInt64,
        userInitiatedKeychainRetry: Bool
    ) async {
        guard authGeneration == expectedAuthGen, !isAuthenticated else { return }
        isBootstrapping = true
        let assignedBusy = "同步本地配置..."
        busyLabel = assignedBusy
        operationBusyToken += 1
        let myBusyToken = operationBusyToken
        defer {
            if operationBusyToken == myBusyToken, busyLabel == assignedBusy {
                busyLabel = nil
            }
            if authGeneration == expectedAuthGen {
                isBootstrapping = false
            }
            if bootstrapTaskToken == token {
                activeBootstrapTask = nil
                activeBootstrapGen = -1
                bootstrappingAccountKeyHint = nil
            }
        }

        let (storedCred, issue) = credentialMachine.load(
            isInteractiveGUI: true,
            userInitiatedRetry: userInitiatedKeychainRetry,
            backend: keychainBackend
        )
        credentialIssue = issue
        if let issue {
            canRetryStoredSessionRestore = true
            setStatus(issue.userMessage, kind: .error)
            return
        }
        guard let storedCred else {
            canRetryStoredSessionRestore = false
            isAuthenticated = false
            return
        }
        bootstrappingAccountKeyHint = storedCred.accountKey ?? storedCred.accountName

        do {
            let res = try await cloudClient.restoreSessionProgressive(
                storedCred,
                onIntermediateCredentialPersisted: { [weak self] interCred in
                    await MainActor.run {
                        guard let self, self.authGeneration == expectedAuthGen, !self.isAuthenticated else { return }
                        _ = self.saveCredentialReportingIssue(interCred)
                    }
                }
            )
            guard authGeneration == expectedAuthGen, !isAuthenticated else {
                await cloudClient.clearSession(ifEpoch: res.epoch)
                return
            }
            canRetryStoredSessionRestore = false
            isBootstrapping = false
            let identity = Cloud189Protocol.resolveAccountIdentity(
                activeSession: res.payload.activeSession,
                persistedCredential: res.payload.persistedCredential ?? storedCred,
                priorAccountKey: storedCred.accountKey
            )
            if let refreshedCred = res.payload.persistedCredential,
               res.tierUsed != 1 || refreshedCred.accountKey != identity.storageKey {
                saveCredentialReportingIssue(refreshedCred.withAccountKey(identity.storageKey))
            }
            await activateAuthenticatedAccount(
                storageKey: identity.storageKey,
                displayName: identity.displayName
            )
            guard isAuthenticated, activeAccountKey == identity.storageKey else { return }
            if let rootListing = res.initialRootBrowse {
                let rootPane = BrowserPaneState(breadcrumbs: [.root], payload: rootListing)
                if cloudBrowserGeneration == cloudBrowserIdleGeneration {
                    cloudBrowser = rootPane
                }
                if videoBrowser.payload == nil && videoBrowserGeneration == videoBrowserIdleGeneration {
                    videoBrowser = rootPane
                }
            } else {
                await browseTo(scope: .cloud, folderId: nil, nextBreadcrumbs: [.root], showBusy: false)
            }
        } catch is CancellationError {
            return
        } catch {
            guard authGeneration == expectedAuthGen else { return }
            isAuthenticated = false
            if let ctErr = error as? CloudTuneError, ctErr == .sessionExpired {
                canRetryStoredSessionRestore = false
            } else {
                canRetryStoredSessionRestore = true
            }
            setStatus(error.localizedDescription, kind: .error)
        }
    }

    package func beginQrLogin() async {
        qrPollTask?.cancel()
        let expectedAuthGen = authGeneration
        let assignedBusy = "生成二维码..."
        busyLabel = assignedBusy
        operationBusyToken += 1
        let myBusyToken = operationBusyToken
        defer {
            if operationBusyToken == myBusyToken, busyLabel == assignedBusy {
                busyLabel = nil
            }
        }
        do {
            let start = try await cloudClient.startQrLogin()
            guard authGeneration == expectedAuthGen, !isAuthenticated else { return }
            qrContent = start.qrContent
            qrHint = start.message
            setStatus(start.message, kind: .info)
            qrPNGData = QRCodeGenerator.generatePNGData(content: start.qrContent, dimension: 512)
            startQrPolling()
        } catch is CancellationError {
            return
        } catch {
            guard authGeneration == expectedAuthGen else { return }
            setStatus(error.localizedDescription, kind: .error)
        }
    }

    private func startQrPolling() {
        qrPollTask?.cancel()
        let expectedAuthGen = authGeneration
        qrPollTask = Task { [weak self] in
            var consecutiveFailures = 0
            while !Task.isCancelled {
                do {
                    try await Task.sleep(for: .milliseconds(2500))
                } catch {
                    break
                }
                guard !Task.isCancelled, let self, self.authGeneration == expectedAuthGen else { break }
                do {
                    let poll = try await self.cloudClient.pollQrLogin()
                    guard !Task.isCancelled, self.authGeneration == expectedAuthGen else { return }
                    consecutiveFailures = 0
                    self.qrHint = poll.message
                    self.setStatus(poll.message, kind: .info)
                    switch poll.state {
                    case .authenticated:
                        let clientEpoch = poll.sessionEpoch
                        guard !Task.isCancelled, self.authGeneration == expectedAuthGen else {
                            if let clientEpoch {
                                await self.cloudClient.clearSession(ifEpoch: clientEpoch)
                            }
                            return
                        }
                        guard let snapshot = await self.cloudClient.sessionSnapshot(forEpoch: clientEpoch) else {
                            return
                        }
                        let activeSession = snapshot.active
                        let persisted = snapshot.persisted
                        guard !Task.isCancelled, self.authGeneration == expectedAuthGen else {
                            if let clientEpoch {
                                await self.cloudClient.clearSession(ifEpoch: clientEpoch)
                            }
                            return
                        }
                        let identity: (storageKey: String, displayName: String)
                        if let activeSession {
                            identity = Cloud189Protocol.resolveAccountIdentity(
                                activeSession: activeSession,
                                persistedCredential: persisted
                            )
                        } else {
                            let fallbackName = poll.accountName ?? Cloud189Constants.defaultAccountDisplayName
                            let fallbackKey = (fallbackName != Cloud189Constants.defaultAccountDisplayName)
                                ? fallbackName
                                : Cloud189Protocol.deriveFallbackAccountKey(
                                    refreshToken: persisted?.refreshToken,
                                    accessToken: nil,
                                    sessionKey: UUID().uuidString
                                )
                            identity = (fallbackKey, fallbackName)
                        }
                        if let persisted {
                            self.saveCredentialReportingIssue(persisted.withAccountKey(identity.storageKey))
                        }
                        self.qrContent = nil
                        self.qrPNGData = nil
                        await self.activateAuthenticatedAccount(
                            storageKey: identity.storageKey,
                            displayName: identity.displayName
                        )
                        guard self.isAuthenticated, self.activeAccountKey == identity.storageKey else { return }
                        await self.browseTo(scope: .cloud, folderId: nil, nextBreadcrumbs: [.root], showBusy: false)
                        return
                    case .expired:
                        self.qrContent = nil
                        self.qrPNGData = nil
                        return
                    case .waitingScan, .waitingConfirm:
                        continue
                    }
                } catch is CancellationError {
                    return
                } catch {
                    guard self.authGeneration == expectedAuthGen else { return }
                    // Switching to the Tianyi app to confirm suspends us, so the first poll afterwards often finds
                    // a dead connection; only a persistent outage or a protocol error ends the QR session.
                    consecutiveFailures += 1
                    let isTransient = switch error {
                    case is URLError: true
                    case let CloudTuneError.httpStatus(code, _): code >= 500
                    default: false
                    }
                    if isTransient, consecutiveFailures < 5 { continue }
                    self.setStatus(error.localizedDescription, kind: .error)
                    self.qrContent = nil
                    self.qrPNGData = nil
                    return
                }
            }
        }
    }

    package func completeEmbeddedWebLogin(callbackURL: URL, cookies: [HTTPCookie]) async {
        authGeneration += 1
        let loginAuthGen = authGeneration
        activeBootstrapTask?.cancel()
        activeBootstrapTask = nil
        activeBootstrapGen = -1
        bootstrappingAccountKeyHint = nil
        isBootstrapping = false
        let assignedBusy = "正在验证天翼登录会话..."
        busyLabel = assignedBusy
        operationBusyToken += 1
        let myBusyToken = operationBusyToken
        defer {
            if operationBusyToken == myBusyToken, busyLabel == assignedBusy {
                busyLabel = nil
            }
        }
        qrPollTask?.cancel()
        qrPollTask = nil
        do {
            await ensureCredentialRefreshCallbackRegistered()
            guard authGeneration == loginAuthGen else { return }
            await cloudClient.invalidateInFlightAuth()
            guard authGeneration == loginAuthGen else { return }
            await cloudClient.importWebCookies(cookies)
            guard authGeneration == loginAuthGen else { return }
            let (parsed, clientEpoch) = try await cloudClient.exchangeRedirectForSessionWithEpoch(redirectURL: callbackURL.absoluteString)
            guard authGeneration == loginAuthGen else {
                await cloudClient.clearSession(ifEpoch: clientEpoch)
                return
            }
            let identity = Cloud189Protocol.resolveAccountIdentity(
                activeSession: parsed.activeSession,
                persistedCredential: parsed.persistedCredential
            )
            var credentialWarning: String?
            if let persisted = parsed.persistedCredential {
                credentialWarning = saveCredentialReportingIssue(persisted.withAccountKey(identity.storageKey))
            }
            canRetryStoredSessionRestore = false
            isShowingWebLoginSheet = false
            qrPollTask?.cancel()
            qrContent = nil
            qrPNGData = nil
            await activateAuthenticatedAccount(
                storageKey: identity.storageKey,
                displayName: identity.displayName
            )
            guard isAuthenticated, activeAccountKey == identity.storageKey else { return }
            await browseTo(scope: .cloud, folderId: nil, nextBreadcrumbs: [.root], showBusy: false)
            guard isAuthenticated, activeAccountKey == identity.storageKey else { return }
            if let credentialWarning {
                setStatus("天翼官方网页登录成功（\(credentialWarning)）", kind: .error)
            } else {
                setStatus("天翼官方网页登录成功", kind: .info)
            }
        } catch is CancellationError {
            return
        } catch {
            guard authGeneration == loginAuthGen else { return }
            isShowingWebLoginSheet = false
            setStatus(
                "网页登录回调兑换失败（\(error.localizedDescription)），已切换至二维码扫码登录，可保存二维码到相册后用天翼云盘 App 识别。",
                kind: .error
            )
            await beginQrLogin()
        }
    }

    package func activateAuthenticatedAccount(storageKey: String, displayName: String) async {
        await ensureCredentialRefreshCallbackRegistered()
        if enableLiveObservers {
            setupPlayerAndRemoteCommands()
        }
        self.authGeneration += 1
        let expectedAuthGen = self.authGeneration
        self.isAuthenticated = true
        self.accountStorageKey = storageKey
        self.accountName = displayName
        self.credentialIssue = nil
        self.canRetryStoredSessionRestore = false
        self.lastAppliedSettingsSeq = 0
        self.cacheStore = nil
        self.libraryScanTask?.cancel()
        self.externalVideoTask?.cancel()
        self.activePlaybackTask?.cancel()
        self.activePlaybackTask = nil
        self.activePlaybackTaskId = nil
        self.activeInAppVideoTask?.cancel()
        self.activeInAppVideoTask = nil
        self.activeInAppVideoTaskId = nil
        self.retrySleepTask?.cancel()
        self.retrySleepTask = nil
        self.sidecarLoadTask?.cancel()
        self.sidecarLoadTask = nil
        self.libraryPersistTask?.cancel()
        self.libraryPersistTask = nil
        self.playbackGeneration += 1
        self.inAppVideoGeneration += 1
        self.sidecarGeneration += 1
        self.externalVideoGeneration += 1
        self.cloudBrowserGeneration += 1
        self.videoBrowserGeneration += 1
        self.cloudBrowserIdleGeneration = self.cloudBrowserGeneration
        self.videoBrowserIdleGeneration = self.videoBrowserGeneration

        do {
            let paths = try await accountStore.paths(for: storageKey)
            guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == storageKey else { return }
            // Opening the store reads the index and stats every cached file, so keep it off the main thread.
            let store = try await Task.detached(priority: .userInitiated) {
                // Oversized copies made for an external player live outside the quota, so drop them on every launch.
                try? FileManager.default.removeItem(at: Self.externalVideoDirectory(in: paths.cacheDir))
                return try CacheStore(cacheDirectory: paths.cacheDir, indexURL: paths.cacheIndexURL)
            }.value
            guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == storageKey else { return }
            self.cacheStore = store
            let bytes = await store.usageBytes()
            guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == storageKey, cacheStore === store else { return }
            self.cacheUsageBytes = bytes
        } catch {
            guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == storageKey else { return }
            self.cacheStore = nil
            self.cacheUsageBytes = 0
            self.setStatus("初始化本地缓存目录失败：\(error.localizedDescription)", kind: .error)
        }

        do {
            if let savedSettings = try await accountStore.loadSettingsIfPresent(for: storageKey) {
                guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == storageKey else { return }
                if lastAppliedSettingsSeq == 0 {
                    self.committedSettings = savedSettings
                    self.appearancePreference = savedSettings.appearanceMode
                    syncDraftsFromCommitted()
                }
            } else {
                guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == storageKey else { return }
                if lastAppliedSettingsSeq == 0 {
                    self.committedSettings = AccountSettings(appearanceMode: appearancePreference)
                    syncDraftsFromCommitted()
                }
            }
        } catch {
            guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == storageKey else { return }
            self.setStatus("读取账户设置失败：\(error.localizedDescription)", kind: .error)
        }

        do {
            let savedTracks = try await accountStore.loadLibrary(for: storageKey)
            guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == storageKey else { return }
            self.tracks = savedTracks
        } catch {
            guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == storageKey else { return }
            self.tracks = []
            self.setStatus("读取本地曲库索引失败：\(error.localizedDescription)", kind: .error)
        }

        await transferEngine.restorePersistedDownloads(for: storageKey, accountStore: accountStore)
        guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == storageKey else { return }
        let snap = await transferEngine.snapshot()
        guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == storageKey else { return }
        await handleTransferActivityChange(snapshot: snap, hasActive: snap.hasActiveItems)
    }

    package func logout() async {
        authGeneration += 1
        activeBootstrapTask?.cancel()
        activeBootstrapTask = nil
        activeBootstrapGen = -1
        bootstrappingAccountKeyHint = nil
        isBootstrapping = false
        qrPollTask?.cancel()
        qrPollTask = nil
        activePlaybackTask?.cancel()
        activePlaybackTask = nil
        activePlaybackTaskId = nil
        activeInAppVideoTask?.cancel()
        activeInAppVideoTask = nil
        activeInAppVideoTaskId = nil
        retrySleepTask?.cancel()
        retrySleepTask = nil
        sidecarLoadTask?.cancel()
        sidecarLoadTask = nil
        libraryPersistTask?.cancel()
        libraryPersistTask = nil
        libraryScanTask?.cancel()
        externalVideoTask?.cancel()
        hasLoadedExternalLyricsForCurrentTrack = false
        playbackGeneration += 1
        inAppVideoGeneration += 1
        sidecarGeneration += 1
        externalVideoGeneration += 1
        cloudBrowserGeneration += 1
        videoBrowserGeneration += 1
        cloudBrowserIdleGeneration = cloudBrowserGeneration
        videoBrowserIdleGeneration = videoBrowserGeneration
        lastAppliedSettingsSeq = 0
        recoveryAttempts = 0
        cancelPrefetchTask()
        activeAudioSourceToken = nil
        activeVideoSourceToken = nil
        activeExternalVideoSourceToken = nil
        prefetchedTrackId = nil
        wasPlayingBeforeInterruption = false
        currentPlayerItem = nil
        teardownPlayerAndRemoteCommands()
        _player?.pause()
        _player?.replaceCurrentItem(with: nil)
        nowPlayingCoordinator.updateNowPlaying(metadata: nil, isPlaying: false, elapsedSeconds: 0, durationSeconds: 0)

        let previousAccountId = activeAccountKey
        isAuthenticated = false
        busyLabel = nil
        accountName = nil
        accountStorageKey = nil

        if let accountId = previousAccountId {
            let hash = Cloud189Protocol.accountBucketHash(for: accountId)
            await streamServer?.revokeAllSources(forAccountHash: hash)
            await transferEngine.cancelAll(forAccountId: accountId)
        }
        await cloudClient.clearSession()

        cacheStore = nil
        cacheUsageBytes = 0
        cachedTrackArtworkLRU.removeAllObjects()
        cachedArtworkNegativeKeys.removeAll()
        lastPrefetchEvaluatedTrackId = nil
        lastPrefetchThresholdCrossed = false
        cloudBrowser = BrowserPaneState()
        videoBrowser = BrowserPaneState()
        tracks = []
        upNextQueue = []
        shuffleOrderIds = []
        recentlyPlayedTracks = []
        activeTrack = nil
        currentTrackId = nil
        nowPlayingMetadata = nil
        lyricsDocument = .empty
        isLoadingLyrics = false
        artworkPalette = .emeraldStudioDefault
        isPlaying = false
        loadingTrackId = nil
        activeSeekToken &+= 1
        isSeekingPlayback = false
        timeline.reset()
        activeVideoURL = nil
        activeVideoTrack = nil
        shareFileURL = nil
        pendingExternalVideoChoice = nil
        isShowingNowPlaying = false
        isShowingSettingsSheet = false
        isShowingWebLoginSheet = false
        isShowingAlbumStage = false
        isShowingMiniPlayer = false
        isShowingFullScreenPlayer = false
        canRetryStoredSessionRestore = false
        activeModule = .music
        lastNonSettingsModule = .music
        transferSnapshot = TransferSnapshotPayload()
        committedSettings = AccountSettings(appearanceMode: appearancePreference)
        syncDraftsFromCommitted()

        do {
            try credentialMachine.clearVerified(backend: keychainBackend)
        } catch {
            setStatus("清理本地登录凭据失败：\(error.localizedDescription)", kind: .error)
            return
        }
        setStatus("已退出登录并清理当前会话", kind: .info)
    }

    package func shutdownForTermination() {
        activeBootstrapTask?.cancel()
        activeBootstrapTask = nil
        qrPollTask?.cancel()
        qrPollTask = nil
        activePlaybackTask?.cancel()
        activePlaybackTask = nil
        activePlaybackTaskId = nil
        activeInAppVideoTask?.cancel()
        activeInAppVideoTask = nil
        activeInAppVideoTaskId = nil
        retrySleepTask?.cancel()
        retrySleepTask = nil
        sidecarLoadTask?.cancel()
        sidecarLoadTask = nil
        libraryPersistTask?.cancel()
        libraryPersistTask = nil
        externalVideoTask?.cancel()
        cancelPrefetchTask()
        currentPlayerItem = nil
        teardownPlayerAndRemoteCommands()
        _player?.pause()
        _player?.replaceCurrentItem(with: nil)
        nowPlayingCoordinator.updateNowPlaying(metadata: nil, isPlaying: false, elapsedSeconds: 0, durationSeconds: 0)
        streamServer?.shutdownImmediate()
        transferEngine.cancelAllImmediate()
    }

    private func cancelPrefetchTask() {
        prefetchTask?.cancel()
        prefetchTask = nil
        prefetchingTrackId = nil
    }

    // MARK: - Decoupled Cloud & Video Folder Browsers + Library

    private func nextBrowserGeneration(for scope: BrowserScope) -> Int {
        switch scope {
        case .cloud:
            cloudBrowserGeneration += 1
            return cloudBrowserGeneration
        case .video:
            videoBrowserGeneration += 1
            return videoBrowserGeneration
        }
    }

    private func currentBrowserGeneration(for scope: BrowserScope) -> Int {
        switch scope {
        case .cloud: cloudBrowserGeneration
        case .video: videoBrowserGeneration
        }
    }

    package func browseTo(
        scope: BrowserScope = .cloud,
        folderId: String?,
        nextBreadcrumbs: [BreadcrumbItem],
        showBusy: Bool = true
    ) async {
        guard isAuthenticated else { return }
        let expectedAccount = activeAccountKey
        let gen = nextBrowserGeneration(for: scope)
        let assignedBusy: String?
        let myBusyToken: Int
        if showBusy {
            let label = "读取云盘目录..."
            busyLabel = label
            browserBusyToken += 1
            assignedBusy = label
            myBusyToken = browserBusyToken
        } else {
            assignedBusy = nil
            myBusyToken = 0
        }
        defer {
            if let assignedBusy, browserBusyToken == myBusyToken, busyLabel == assignedBusy {
                busyLabel = nil
            }
        }
        let isRoot = (folderId == nil || folderId == Cloud189Constants.rootFolderId)
        let nonRootCrumbs = nextBreadcrumbs.filter { $0.id != nil && $0.id != Cloud189Constants.rootFolderId }
        let resolvedName = isRoot
            ? Cloud189Constants.rootFolderName
            : (nonRootCrumbs.last?.name ?? nextBreadcrumbs.last?.name)
        let resolvedPath = isRoot
            ? Cloud189Constants.rootFolderName
            : nonRootCrumbs.map(\.name).filter { !$0.isEmpty }.joined(separator: "/")
        do {
            let listing = try await cloudClient.listRemoteFolder(
                folderId: folderId,
                folderName: resolvedName,
                folderPath: resolvedPath.isEmpty ? nil : resolvedPath
            )
            guard gen == currentBrowserGeneration(for: scope),
                  isAuthenticated,
                  activeAccountKey == expectedAccount else {
                return
            }
            let updatedPane = BrowserPaneState(breadcrumbs: nextBreadcrumbs, payload: listing)
            switch scope {
            case .cloud:
                cloudBrowser = updatedPane
                if isRoot && videoBrowser.payload == nil && videoBrowserGeneration == videoBrowserIdleGeneration {
                    videoBrowser = updatedPane
                }
            case .video:
                videoBrowser = updatedPane
                if isRoot && cloudBrowser.payload == nil && cloudBrowserGeneration == cloudBrowserIdleGeneration {
                    cloudBrowser = updatedPane
                }
            }
        } catch is CancellationError {
            return
        } catch {
            guard gen == currentBrowserGeneration(for: scope),
                  isAuthenticated,
                  activeAccountKey == expectedAccount else {
                return
            }
            setStatus(error.localizedDescription, kind: .error)
        }
    }

    package func navigateBackInBrowser(scope: BrowserScope) async {
        let crumbs = (scope == .cloud) ? cloudBrowser.breadcrumbs : videoBrowser.breadcrumbs
        guard crumbs.count > 1 else { return }
        let nextCrumbs = Array(crumbs.dropLast())
        let targetId = nextCrumbs.last?.id
        await browseTo(scope: scope, folderId: targetId, nextBreadcrumbs: nextCrumbs)
    }

    package func setFolderAsMusicLibrary(from pane: BrowserPaneState) async {
        guard let payload = pane.payload, let lastCrumb = pane.breadcrumbs.last, let accountId = activeAccountKey else { return }
        let displayName = (lastCrumb.id == payload.currentFolderId || (payload.isRoot && lastCrumb.id == nil))
            ? lastCrumb.name
            : payload.currentFolderName
        let assignedBusy = "保存 \(displayName) 为音乐目录..."
        busyLabel = assignedBusy
        defer {
            if busyLabel == assignedBusy {
                busyLabel = nil
            }
        }
        let selection = FolderSelection(id: payload.currentFolderId, name: displayName)
        guard await mutateCommittedSettings(
            expectedAccount: accountId,
            successMessage: "音乐目录已设置为 \(displayName)",
            failurePrefix: "保存音乐目录失败",
            draftSync: .none,
            { $0.musicFolder = selection }
        ) else {
            return
        }
        await scanMusicLibrary(showBusy: false)
    }

    package func scanMusicLibrary(showBusy: Bool = true) async {
        guard isAuthenticated, let folder = committedSettings.musicFolder, let accountId = activeAccountKey else {
            setStatus("请先在云盘目录中设为音乐库。", kind: .info)
            return
        }
        let expectedAuthGen = authGeneration
        let assignedBusy: String?
        let myBusyToken: Int
        if showBusy {
            let label = "扫描 \(folder.name) 中的音乐..."
            busyLabel = label
            operationBusyToken += 1
            assignedBusy = label
            myBusyToken = operationBusyToken
        } else {
            assignedBusy = nil
            myBusyToken = 0
        }
        defer {
            if let assignedBusy, operationBusyToken == myBusyToken, busyLabel == assignedBusy {
                busyLabel = nil
            }
        }
        libraryScanTask?.cancel()
        let scanTask = Task { [cloudClient] in
            try await cloudClient.scanMusicLibrary(folderId: folder.id, folderName: folder.name)
        }
        libraryScanTask = scanTask
        defer {
            if libraryScanTask == scanTask {
                libraryScanTask = nil
            }
        }
        do {
            let scanned = try await scanTask.value
            // A slower scan of a previously chosen folder must not replace the current library.
            guard libraryScanTask == scanTask,
                  committedSettings.musicFolder?.id == folder.id,
                  authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == accountId else { return }
            libraryPersistTask?.cancel()
            libraryPersistTask = nil
            let merged = TrackSummary.mergingCachedMetadata(fresh: scanned, cached: tracks)
            tracks = merged
            do {
                try await accountStore.saveLibrary(merged, for: accountId)
                guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == accountId else { return }
                setStatus("已载入 \(merged.count) 首音乐", kind: .info)
            } catch {
                guard authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == accountId else { return }
                setStatus("已载入 \(merged.count) 首音乐（索引落盘失败：\(error.localizedDescription)）", kind: .error)
            }
        } catch {
            guard libraryScanTask == scanTask, !scanTask.isCancelled,
                  authGeneration == expectedAuthGen, isAuthenticated, activeAccountKey == accountId else { return }
            setStatus(error.localizedDescription, kind: .error)
        }
    }

    // MARK: - Playback, Queue & Write-Through Backfill

    package func playNext(_ track: TrackSummary) {
        cancelPrefetchTask()
        prefetchedTrackId = nil
        upNextQueue = PlaybackQueueResolver.insertPlayNext(upNext: upNextQueue, track: track)
        setStatus("已设为下一首播放：《\(track.name)》", kind: .info)
        triggerPrefetchIfNeeded()
    }

    package func appendToQueue(_ track: TrackSummary) {
        upNextQueue = PlaybackQueueResolver.appendToQueue(upNext: upNextQueue, track: track)
        setStatus("已加入待播队列：《\(track.name)》", kind: .info)
    }

    package func removeFromQueue(trackId: String) {
        upNextQueue = PlaybackQueueResolver.removeFromQueue(upNext: upNextQueue, trackId: trackId)
    }

    package func clearUpNextQueue() {
        upNextQueue = []
    }

    package func playFromUpcomingQueue(_ track: TrackSummary) async {
        if upNextQueue.contains(where: { $0.id == track.id }) {
            upNextQueue = PlaybackQueueResolver.removeFromQueue(upNext: upNextQueue, trackId: track.id)
            prefetchedTrackId = nil
        }
        await playTrack(track)
    }

    package func toggleShuffle() {
        cancelPrefetchTask()
        prefetchedTrackId = nil
        shuffle.toggle()
        triggerPrefetchIfNeeded()
    }

    package func cycleLoopMode() {
        loopMode = switch loopMode {
        case .off: .all
        case .all: .one
        case .one: .off
        }
        if loopMode == .one {
            cancelPrefetchTask()
        } else {
            triggerPrefetchIfNeeded()
        }
    }

    package func setVolume(_ nextVolume: Double) {
        volume = nextVolume
    }

    package func toggleMute() {
        if isMuted {
            volume = max(0.15, savedUnmutedVolume)
        } else {
            savedUnmutedVolume = volume
            volume = 0
        }
    }

    package func playTrackFromCloudFolder(_ track: TrackSummary, folderAudioFiles: [TrackSummary]) async {
        if let idx = folderAudioFiles.firstIndex(where: { $0.id == track.id }) {
            cancelPrefetchTask()
            prefetchedTrackId = nil
            var seen: Set<String> = [track.id]
            var trailing: [TrackSummary] = []
            trailing.reserveCapacity(max(0, folderAudioFiles.count - idx - 1))
            for candidate in folderAudioFiles[(idx + 1)...] {
                if seen.insert(candidate.id).inserted {
                    trailing.append(candidate)
                }
            }
            upNextQueue = trailing
        }
        await playTrack(track)
    }

    package func playTrack(
        _ track: TrackSummary,
        modeOverride: PlaybackMode? = nil,
        forceStreamProxy: Bool = false,
        resumeTime: Double = 0,
        isRecoveryRetry: Bool = false
    ) async {
        await runPlaybackPreparation(
            track,
            modeOverride: modeOverride,
            forceStreamProxy: forceStreamProxy,
            resumeTime: resumeTime,
            isRecoveryRetry: isRecoveryRetry,
            withinManagedTaskId: nil
        )
    }

    private func runPlaybackPreparation(
        _ track: TrackSummary,
        modeOverride: PlaybackMode?,
        forceStreamProxy: Bool,
        resumeTime: Double,
        isRecoveryRetry: Bool,
        withinManagedTaskId: UUID?
    ) async {
        guard isAuthenticated, let accountId = activeAccountKey, let capturedStore = cacheStore else { return }
        if withinManagedTaskId == nil {
            activePlaybackTask?.cancel()
            activePlaybackTask = nil
            activePlaybackTaskId = nil
            activeInAppVideoTask?.cancel()
            activeInAppVideoTask = nil
            activeInAppVideoTaskId = nil
            inAppVideoGeneration += 1
            if activeVideoURL != nil {
                activeVideoURL = nil
            } else {
                activeVideoTrack = nil
            }
        }
        retrySleepTask?.cancel()
        retrySleepTask = nil
        let wasPrefetchingTarget = (prefetchingTrackId == track.id)
        if !wasPrefetchingTarget {
            cancelPrefetchTask()
        }
        playbackGeneration += 1
        let gen = playbackGeneration
        itemStatusObservation?.invalidate()
        itemStatusObservation = nil
        currentPlayerItem = nil
        if _player != nil {
            _player?.pause()
            _player?.replaceCurrentItem(with: nil)
        }
        isPlaying = false
        let revokedAudioToken = activeAudioSourceToken
        activeAudioSourceToken = nil
        let revokePriorOp: Task<Void, Never>? = if let revokedAudioToken, let server = streamServer {
            Task { await server.revokeSource(token: revokedAudioToken) }
        } else {
            nil
        }
        activeTrack = track
        currentTrackId = track.id
        loadingTrackId = track.id
        prefetchedTrackId = nil
        activeSeekToken &+= 1
        isSeekingPlayback = false
        if shuffle && orderedIndexByIdCache[track.id] == nil && tracksById[track.id] != nil {
            shuffleOrderIds = PlaybackQueueResolver.buildShuffleOrder(tracks: tracks, anchorTrackId: track.id)
        }
        if !isRecoveryRetry {
            recoveryAttempts = 0
            userPausedOrInterrupted = false
            recoveryState = .idle
            sidecarLoadTask?.cancel()
            sidecarLoadTask = nil
            sidecarGeneration += 1
            let sidecarGen = sidecarGeneration
            hasLoadedExternalLyricsForCurrentTrack = false
            timeline.currentTime = resumeTime
            timeline.duration = track.durationSeconds ?? 0
            recentlyPlayedTracks = [track] + recentlyPlayedTracks.filter { $0.id != track.id }
            if recentlyPlayedTracks.count > 20 {
                recentlyPlayedTracks.removeLast(recentlyPlayedTracks.count - 20)
            }
            lyricsDocument = .empty
            isLoadingLyrics = (track.lyricsFileId?.trimmedNilIfEmpty != nil)
            nowPlayingMetadata = NowPlayingMetadata(
                title: track.displayTitle,
                artist: track.displayArtist,
                album: track.displayAlbum,
                qualityBadge: track.qualityBadge,
                durationSeconds: track.durationSeconds
            )
            artworkPalette = .emeraldStudioDefault
            startSidecarLoadIfNeeded(
                for: track,
                sidecarGen: sidecarGen,
                expectedAuthGen: authGeneration,
                expectedAccount: accountId,
                capturedStore: capturedStore
            )
        } else if sidecarLoadTask == nil,
                  (!hasLoadedExternalLyricsForCurrentTrack && track.lyricsFileId?.trimmedNilIfEmpty != nil)
                    || (nowPlayingMetadata?.artworkData == nil && track.coverFileId?.trimmedNilIfEmpty != nil) {
            isLoadingLyrics = (!hasLoadedExternalLyricsForCurrentTrack && track.lyricsFileId?.trimmedNilIfEmpty != nil)
            startSidecarLoadIfNeeded(
                for: track,
                sidecarGen: sidecarGeneration,
                expectedAuthGen: authGeneration,
                expectedAccount: accountId,
                capturedStore: capturedStore
            )
        }

        if let existingTaskId = withinManagedTaskId {
            await executePlaybackBody(
                track: track,
                modeOverride: modeOverride,
                forceStreamProxy: forceStreamProxy,
                resumeTime: resumeTime,
                wasPrefetchingTarget: wasPrefetchingTarget,
                gen: gen,
                accountId: accountId,
                capturedStore: capturedStore,
                revokePriorOp: revokePriorOp,
                managedTaskId: existingTaskId
            )
            return
        }

        let taskId = UUID()
        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.activePlaybackTaskId == taskId {
                    self.activePlaybackTask = nil
                    self.activePlaybackTaskId = nil
                }
            }
            await self.executePlaybackBody(
                track: track,
                modeOverride: modeOverride,
                forceStreamProxy: forceStreamProxy,
                resumeTime: resumeTime,
                wasPrefetchingTarget: wasPrefetchingTarget,
                gen: gen,
                accountId: accountId,
                capturedStore: capturedStore,
                revokePriorOp: revokePriorOp,
                managedTaskId: taskId
            )
        }
        activePlaybackTask = task
        activePlaybackTaskId = taskId
        await withTaskCancellationHandler {
            await task.value
        } onCancel: {
            task.cancel()
        }
    }

    private func executePlaybackBody(
        track: TrackSummary,
        modeOverride: PlaybackMode?,
        forceStreamProxy: Bool,
        resumeTime: Double,
        wasPrefetchingTarget: Bool,
        gen: Int,
        accountId: String,
        capturedStore: CacheStore,
        revokePriorOp: Task<Void, Never>?,
        managedTaskId: UUID
    ) async {
        defer {
            if gen == playbackGeneration { loadingTrackId = nil }
        }

        await revokePriorOp?.value
        if Task.isCancelled { return }

        let effectiveMode = modeOverride ?? committedSettings.playbackMode
        let accountHash = Cloud189Protocol.accountBucketHash(for: accountId)
        var protectedIds: Set<String> = [track.id]
        if let lrcId = track.lyricsFileId?.trimmedNilIfEmpty {
            protectedIds.insert("lrc-\(lrcId)")
        }
        if let covId = track.coverFileId?.trimmedNilIfEmpty {
            protectedIds.insert("cov-\(covId)")
        }

        var acquiredSharedSession: (server: StreamProxyServer, session: MediaCacheSession)?

        do {
            await capturedStore.setProtectedTrackIDs(protectedIds)
            if let cachedURL = await capturedStore.existingCachedFile(trackId: track.id) {
                if wasPrefetchingTarget || prefetchingTrackId == track.id {
                    cancelPrefetchTask()
                }
                let usage = await capturedStore.usageBytes()
                guard !Task.isCancelled,
                      gen == playbackGeneration,
                      isAuthenticated,
                      activeAccountKey == accountId,
                      cacheStore === capturedStore else {
                    return
                }
                cacheUsageBytes = usage
                try await startAVPlayer(
                    track: track,
                    url: cachedURL,
                    localFileURL: cachedURL,
                    isLoopback: false,
                    resumeTime: resumeTime,
                    generation: gen,
                    expectedAccount: accountId
                )
                return
            }

            let destURL = await capturedStore.cacheFileURL(trackId: track.id, originalFileName: track.name)
            let hasInFlightDownload = (forceStreamProxy || (effectiveMode == .streamCache && streamServer != nil))
                ? false
                : await transferEngine.hasInFlightCacheDownload(for: destURL)
            if !hasInFlightDownload && (wasPrefetchingTarget || prefetchingTrackId == track.id) {
                cancelPrefetchTask()
            }
            guard !Task.isCancelled,
                  gen == playbackGeneration,
                  isAuthenticated,
                  activeAccountKey == accountId,
                  cacheStore === capturedStore else {
                return
            }
            if hasInFlightDownload {
                await transferEngine.promoteInFlightCacheDownload(for: destURL)
            }

            let downloadFirst = (!forceStreamProxy && hasInFlightDownload)
                || PlaybackDecisionPolicy.shouldDownloadBeforePlayback(
                    mode: effectiveMode,
                    sizeBytes: track.sizeBytes,
                    forceStreamProxy: forceStreamProxy
                )

            if downloadFirst {
                let downloadedURL: URL
                if let streamServer, !hasInFlightDownload {
                    // Share MediaCacheSession between DOWNLOAD_FIRST and STREAM_CACHE so partial progress
                    // survives restarts and hot-fallback to streaming reuses 100% of downloaded bytes!
                    let remoteURL = try await cloudClient.resolveDownloadURL(fileId: track.id)
                    guard !Task.isCancelled,
                          gen == playbackGeneration,
                          isAuthenticated,
                          activeAccountKey == accountId,
                          cacheStore === capturedStore else {
                        return
                    }
                    let reg = StreamSourceRegistration(
                        accountHash: accountHash,
                        trackId: track.id,
                        remoteURL: remoteURL,
                        cacheDestinationURL: destURL,
                        expectedSize: track.sizeBytes,
                        fileName: track.name,
                        cacheLimitBytes: committedSettings.cacheLimitBytes,
                        cacheThreads: committedSettings.downloadThreads
                    )
                    let sharedSession = try await streamServer.acquireOrCreateSharedSession(
                        registration: reg,
                        cacheStore: capturedStore
                    )
                    acquiredSharedSession = (streamServer, sharedSession)
                    downloadedURL = try await sharedSession.ensureFullyCached(
                        priority: .activeStreamWindow,
                        parallelThreads: committedSettings.downloadThreads
                    )
                    _ = await streamServer.releaseSharedSessionIfUnreferenced(
                        accountHash: accountHash,
                        trackId: track.id,
                        session: sharedSession
                    )
                    acquiredSharedSession = nil
                } else {
                    downloadedURL = try await transferEngine.downloadTrackToCache(
                        track: track,
                        cacheStore: capturedStore,
                        parallelThreads: committedSettings.downloadThreads,
                        cacheLimitBytes: committedSettings.cacheLimitBytes,
                        kind: "playback",
                        accountHash: accountHash
                    )
                }
                guard !Task.isCancelled,
                      gen == playbackGeneration,
                      isAuthenticated,
                      activeAccountKey == accountId,
                      cacheStore === capturedStore else {
                    return
                }
                let latestUsage = await capturedStore.usageBytes()
                guard !Task.isCancelled,
                      gen == playbackGeneration,
                      isAuthenticated,
                      activeAccountKey == accountId,
                      cacheStore === capturedStore else {
                    return
                }
                cacheUsageBytes = latestUsage
                try await startAVPlayer(
                    track: track,
                    url: downloadedURL,
                    localFileURL: downloadedURL,
                    isLoopback: false,
                    resumeTime: resumeTime,
                    generation: gen,
                    expectedAccount: accountId
                )
            } else {
                if let streamServer {
                    await streamServer.promoteSessionIfPresent(accountHash: accountHash, trackId: track.id)
                }
                let remoteURL = try await cloudClient.resolveDownloadURL(fileId: track.id)
                guard !Task.isCancelled,
                      gen == playbackGeneration,
                      isAuthenticated,
                      activeAccountKey == accountId,
                      cacheStore === capturedStore else {
                    return
                }
                let playbackURL: URL
                let registeredToken: String?
                if let streamServer {
                    let reg = StreamSourceRegistration(
                        accountHash: accountHash,
                        trackId: track.id,
                        remoteURL: remoteURL,
                        cacheDestinationURL: destURL,
                        expectedSize: track.sizeBytes,
                        fileName: track.name,
                        cacheLimitBytes: committedSettings.cacheLimitBytes,
                        cacheThreads: committedSettings.cacheThreads
                    )
                    playbackURL = await streamServer.registerSource(reg, cacheStore: capturedStore)
                    guard !Task.isCancelled,
                          gen == playbackGeneration,
                          isAuthenticated,
                          activeAccountKey == accountId,
                          cacheStore === capturedStore else {
                        await streamServer.revokeSource(token: reg.token)
                        return
                    }
                    registeredToken = reg.token
                } else {
                    playbackURL = remoteURL
                    registeredToken = nil
                }
                try await startAVPlayer(
                    track: track,
                    url: playbackURL,
                    localFileURL: destURL,
                    isLoopback: true,
                    resumeTime: resumeTime,
                    generation: gen,
                    expectedAccount: accountId,
                    registeredSourceToken: registeredToken
                )
            }
        } catch is CancellationError {
            if let acquired = acquiredSharedSession {
                _ = await acquired.server.releaseSharedSessionIfUnreferenced(
                    accountHash: accountHash,
                    trackId: track.id,
                    session: acquired.session
                )
            }
            return
        } catch {
            guard !Task.isCancelled,
                  gen == playbackGeneration,
                  isAuthenticated,
                  activeAccountKey == accountId else {
                if let acquired = acquiredSharedSession {
                    _ = await acquired.server.releaseSharedSessionIfUnreferenced(
                        accountHash: accountHash,
                        trackId: track.id,
                        session: acquired.session
                    )
                }
                return
            }
            await handlePlaybackPreparationFailureInternal(
                track: track,
                error: error,
                wasLoopback: effectiveMode != .downloadFirst || forceStreamProxy,
                resumeTime: resumeTime,
                withinManagedTaskId: managedTaskId
            )
            if let acquired = acquiredSharedSession {
                _ = await acquired.server.releaseSharedSessionIfUnreferenced(
                    accountHash: accountHash,
                    trackId: track.id,
                    session: acquired.session
                )
            }
        }
    }

    private func startAVPlayer(
        track: TrackSummary,
        url: URL,
        localFileURL: URL,
        isLoopback: Bool,
        resumeTime: Double,
        generation: Int,
        expectedAccount: String,
        registeredSourceToken: String? = nil
    ) async throws {
        guard generation == playbackGeneration,
              isAuthenticated,
              activeAccountKey == expectedAccount else {
            if let token = registeredSourceToken {
                await streamServer?.revokeSource(token: token)
            }
            return
        }
        let audioSessionWarning = nowPlayingCoordinator.configureAudioSessionIfNeeded()
        currentPlaybackIsLoopback = isLoopback
        let item = AVPlayerItem(url: url)
        item.preferredForwardBufferDuration = isLoopback ? 12.0 : 0
        itemStatusObservation?.invalidate()
        itemStatusObservation = item.observe(\.status, options: [.initial, .new]) { [weak self] observedItem, _ in
            let currentStatus = observedItem.status
            let itemError = observedItem.error
            Task { @MainActor [weak self] in
                guard let self,
                      generation == self.playbackGeneration,
                      self.isAuthenticated,
                      self.activeAccountKey == expectedAccount,
                      observedItem === self.currentPlayerItem else { return }
                switch currentStatus {
                case .readyToPlay:
                    self.recoveryAttempts = 0
                    let dur = observedItem.duration.seconds
                    if dur.isFinite && dur > 0 {
                        self.duration = dur
                        let rawElapsed = self._player?.currentTime().seconds ?? self.currentTime
                        let liveElapsed = (rawElapsed.isFinite && rawElapsed >= 0) ? rawElapsed : self.currentTime
                        let rate: Double? = (self._player?.timeControlStatus == .waitingToPlayAtSpecifiedRate) ? 0.0 : nil
                        self.nowPlayingCoordinator.updateNowPlaying(
                            metadata: self.nowPlayingMetadata,
                            isPlaying: self.isPlaying,
                            elapsedSeconds: liveElapsed,
                            durationSeconds: dur,
                            playbackRate: rate,
                            forceUpdate: true
                        )
                    }
                    self.triggerPrefetchIfNeeded()
                case .failed:
                    await self.handlePlayerItemFailure(
                        observedItem,
                        error: itemError ?? CloudTuneError.unsupportedLocalMediaFormat("系统解码器无法播放该音频格式")
                    )
                case .unknown:
                    break
                @unknown default:
                    break
                }
            }
        }
        let priorAudioToken = activeAudioSourceToken
        activeAudioSourceToken = registeredSourceToken
        if let priorAudioToken, priorAudioToken != registeredSourceToken {
            await streamServer?.revokeSource(token: priorAudioToken)
        }
        currentPlayerItem = item
        player.volume = Float(volume)
        player.replaceCurrentItem(with: item)
        // The timeline, not the time captured when loading began, is the resume point: the user may have scrubbed since.
        if timeline.currentTime > 0 {
            await seekPlayback(to: timeline.currentTime)
        }
        guard generation == playbackGeneration,
              isAuthenticated,
              activeAccountKey == expectedAccount else {
            itemStatusObservation?.invalidate()
            itemStatusObservation = nil
            if _player?.currentItem === item {
                _player?.pause()
                _player?.replaceCurrentItem(with: nil)
            }
            if currentPlayerItem === item {
                currentPlayerItem = nil
            }
            if let token = registeredSourceToken {
                await streamServer?.revokeSource(token: token)
            }
            return
        }
        // A pause, unplugged headphones or a phone call that arrived while loading must keep the track silent.
        if !userPausedOrInterrupted {
            player.play()
            isPlaying = true
        }
        setStatus(audioSessionWarning, kind: .error)

        let fallbackAlbum = track.folderPath.isEmpty
            ? (committedSettings.musicFolder?.name ?? "天翼云盘")
            : track.displayAlbum
        let rich = await AudioMetadataReader.readRichMetadata(
            from: localFileURL,
            fallbackTitle: track.displayTitle,
            fallbackAlbum: fallbackAlbum,
            maxArtworkPixelSize: 1600
        )
        guard generation == playbackGeneration,
              isAuthenticated,
              activeAccountKey == expectedAccount else {
            return
        }
        backfillTrackMetadata(trackId: track.id, parsed: rich.parsed, expectedAccount: expectedAccount)
        let mergedMeta = await applyRichMetadataToCurrentTrack(rich: rich, track: track, expectedGeneration: generation)
        guard generation == playbackGeneration,
              isAuthenticated,
              activeAccountKey == expectedAccount else {
            return
        }
        syncRemoteCommandAvailability()
        let rawPlayerSeconds = _player?.currentTime().seconds ?? currentTime
        let liveElapsed = (rawPlayerSeconds.isFinite && rawPlayerSeconds >= 0) ? rawPlayerSeconds : currentTime
        let rate: Double? = (hasActivePlayerObservers && _player?.timeControlStatus == .waitingToPlayAtSpecifiedRate) ? 0.0 : nil
        nowPlayingCoordinator.updateNowPlaying(
            metadata: mergedMeta,
            isPlaying: isPlaying,
            elapsedSeconds: liveElapsed,
            durationSeconds: duration,
            playbackRate: rate,
            forceUpdate: true
        )
    }

    package func handleWriteThroughCompleted(accountHash: String, trackId: String, localFileURL: URL) async {
        guard isAuthenticated,
              let expectedAccount = activeAccountKey,
              Cloud189Protocol.accountBucketHash(for: expectedAccount) == accountHash else {
            return
        }
        let capturedStore = cacheStore
        let gen = playbackGeneration
        let capturedTrack = (currentTrackId == trackId) ? currentTrack : tracksById[trackId]
        let fallbackAlbum = capturedTrack.map {
            $0.folderPath.isEmpty ? (committedSettings.musicFolder?.name ?? "天翼云盘") : $0.displayAlbum
        }

        if let capturedStore {
            let latestUsage = await capturedStore.usageBytes()
            guard isAuthenticated,
                  activeAccountKey == expectedAccount,
                  cacheStore === capturedStore else {
                return
            }
            cacheUsageBytes = latestUsage
        }

        let resolvedFallbackTitle = capturedTrack?.displayTitle ?? ""
        let resolvedFallbackAlbum = fallbackAlbum ?? (committedSettings.musicFolder?.name ?? "天翼云盘")
        let rich = await AudioMetadataReader.readRichMetadata(
            from: localFileURL,
            fallbackTitle: resolvedFallbackTitle,
            fallbackAlbum: resolvedFallbackAlbum,
            maxArtworkPixelSize: 1600
        )
        guard isAuthenticated,
              activeAccountKey == expectedAccount,
              cacheStore === capturedStore else {
            return
        }
        backfillTrackMetadata(trackId: trackId, parsed: rich.parsed, expectedAccount: expectedAccount)

        guard gen == playbackGeneration,
              currentTrackId == trackId,
              let track = currentTrack ?? capturedTrack else {
            return
        }
        cachedArtworkNegativeKeys = cachedArtworkNegativeKeys.filter { !$0.hasPrefix("\(trackId)|") }
        let enriched = await applyRichMetadataToCurrentTrack(rich: rich, track: track, expectedGeneration: gen)
        guard gen == playbackGeneration,
              currentTrackId == trackId,
              isAuthenticated,
              activeAccountKey == expectedAccount else {
            return
        }
        nowPlayingCoordinator.updateNowPlaying(
            metadata: enriched,
            isPlaying: isPlaying,
            elapsedSeconds: currentTime,
            durationSeconds: duration,
            forceUpdate: true
        )
    }

    package func handleEarlyStreamMetadata(
        accountHash: String,
        trackId: String,
        parsed: ParsedAudioMetadata
    ) async {
        guard isAuthenticated,
              let expectedAccount = activeAccountKey,
              Cloud189Protocol.accountBucketHash(for: expectedAccount) == accountHash else {
            return
        }
        let expectedGen = playbackGeneration
        backfillTrackMetadata(trackId: trackId, parsed: parsed, expectedAccount: expectedAccount)

        guard currentTrackId == trackId else { return }
        let artToExtract = (parsed.artworkData?.isEmpty == false) ? parsed.artworkData : nil
        let embLyricsToParse = (!hasLoadedExternalLyricsForCurrentTrack) ? parsed.embeddedLyrics?.trimmedNilIfEmpty : nil

        let derived: (palette: ArtworkPalette?, lyrics: LyricsDocument?)
        if artToExtract != nil || embLyricsToParse != nil {
            derived = await Task.detached(priority: .utility) {
                let pal = artToExtract.map { ArtworkPaletteExtractor.extract(from: $0) }
                let doc = embLyricsToParse.map { LyricsParser.parse($0) }
                return (pal, doc)
            }.value
        } else {
            derived = (nil, nil)
        }

        // Guard against track/generation switch during off-MainActor extraction!
        guard playbackGeneration == expectedGen,
              isAuthenticated,
              activeAccountKey == expectedAccount,
              currentTrackId == trackId else {
            return
        }
        let track = currentTrack
        let fallbackTitle = nowPlayingMetadata?.title.trimmedNilIfEmpty ?? track?.displayTitle ?? ""
        let fallbackAlbum = nowPlayingMetadata?.album?.trimmedNilIfEmpty ?? track?.displayAlbum
        var merged = nowPlayingMetadata ?? NowPlayingMetadata(
            title: fallbackTitle,
            artist: track?.displayArtist,
            album: fallbackAlbum,
            qualityBadge: track?.qualityBadge
        )
        if let t = parsed.title?.trimmedNilIfEmpty {
            merged.title = t
        }
        if let a = parsed.artist?.trimmedNilIfEmpty {
            merged.artist = a
        }
        if let al = parsed.album?.trimmedNilIfEmpty {
            merged.album = al
        }
        if let art = artToExtract {
            merged.artworkData = art
            if let pal = derived.palette {
                artworkPalette = pal
            }
        }
        if let qb = parsed.qualityBadge?.trimmedNilIfEmpty {
            merged.qualityBadge = qb
        }
        if let emb = parsed.embeddedLyrics?.trimmedNilIfEmpty {
            merged.embeddedLyrics = emb
            if !hasLoadedExternalLyricsForCurrentTrack, let doc = derived.lyrics, !doc.lines.isEmpty {
                lyricsDocument = doc
            }
        }
        if let d = parsed.durationSeconds, d.isFinite, d > 0 {
            merged.durationSeconds = d
            if duration <= 0 {
                duration = d
            }
        }
        if nowPlayingMetadata != merged {
            nowPlayingMetadata = merged
        }
        let rate: Double? = (hasActivePlayerObservers && _player?.timeControlStatus == .waitingToPlayAtSpecifiedRate) ? 0.0 : nil
        nowPlayingCoordinator.updateNowPlaying(
            metadata: merged,
            isPlaying: isPlaying,
            elapsedSeconds: currentTime,
            durationSeconds: duration,
            playbackRate: rate,
            forceUpdate: true
        )
    }

    private func applyRichMetadataToCurrentTrack(
        rich: (nowPlaying: NowPlayingMetadata, parsed: ParsedAudioMetadata),
        track: TrackSummary,
        expectedGeneration: Int
    ) async -> NowPlayingMetadata {
        let prior = nowPlayingMetadata
        let resolvedTitle = rich.parsed.title?.trimmedNilIfEmpty
            ?? prior?.title.trimmedNilIfEmpty
            ?? rich.nowPlaying.title
        let resolvedArtist = rich.parsed.artist?.trimmedNilIfEmpty
            ?? prior?.artist?.trimmedNilIfEmpty
            ?? track.displayArtist
        let resolvedAlbum = rich.parsed.album?.trimmedNilIfEmpty
            ?? prior?.album?.trimmedNilIfEmpty
            ?? rich.nowPlaying.album
        let resolvedArtwork = rich.parsed.artworkData ?? prior?.artworkData
        let resolvedQuality = rich.parsed.qualityBadge?.trimmedNilIfEmpty
            ?? prior?.qualityBadge?.trimmedNilIfEmpty
            ?? track.qualityBadge
        let resolvedEmbeddedLyrics = rich.parsed.embeddedLyrics?.trimmedNilIfEmpty
            ?? prior?.embeddedLyrics?.trimmedNilIfEmpty
        let resolvedDuration = rich.parsed.durationSeconds ?? prior?.durationSeconds ?? track.durationSeconds

        let merged = NowPlayingMetadata(
            title: resolvedTitle,
            artist: resolvedArtist,
            album: resolvedAlbum,
            artworkData: resolvedArtwork,
            qualityBadge: resolvedQuality,
            embeddedLyrics: resolvedEmbeddedLyrics,
            durationSeconds: resolvedDuration
        )

        let artForPalette: Data?
        if let art = rich.parsed.artworkData, !art.isEmpty {
            artForPalette = art
        } else if let existingArt = resolvedArtwork, !existingArt.isEmpty, artworkPalette == .emeraldStudioDefault {
            artForPalette = existingArt
        } else {
            artForPalette = nil
        }
        let embForLyrics = (!hasLoadedExternalLyricsForCurrentTrack) ? resolvedEmbeddedLyrics : nil
        let derived: (palette: ArtworkPalette?, lyrics: LyricsDocument?)
        if artForPalette != nil || embForLyrics != nil {
            derived = await Task.detached(priority: .utility) {
                let pal = artForPalette.map { ArtworkPaletteExtractor.extract(from: $0) }
                let doc = embForLyrics.map { LyricsParser.parse($0) }
                return (pal, doc)
            }.value
        } else {
            derived = (nil, nil)
        }

        guard expectedGeneration == playbackGeneration else { return merged }
        nowPlayingMetadata = merged
        if let pal = derived.palette {
            artworkPalette = pal
        }
        if !hasLoadedExternalLyricsForCurrentTrack, let doc = derived.lyrics, !doc.lines.isEmpty {
            lyricsDocument = doc
        }
        if let d = rich.parsed.durationSeconds, d.isFinite, d > 0, duration <= 0 {
            duration = d
        }
        return merged
    }

    private func backfillTrackMetadata(
        trackId: String,
        parsed: ParsedAudioMetadata,
        expectedAccount: String
    ) {
        let parsedTitle = parsed.title?.trimmedNilIfEmpty
        let parsedArtist = parsed.artist?.trimmedNilIfEmpty
        let parsedAlbum = parsed.album?.trimmedNilIfEmpty
        let parsedDuration = (parsed.durationSeconds?.isFinite == true && (parsed.durationSeconds ?? 0) > 0)
            ? parsed.durationSeconds
            : nil
        let parsedQuality = parsed.qualityBadge?.trimmedNilIfEmpty

        guard parsedTitle != nil
            || parsedArtist != nil
            || parsedAlbum != nil
            || parsedDuration != nil
            || parsedQuality != nil else {
            return
        }

        if activeTrack?.id == trackId, var active = activeTrack {
            if let parsedTitle { active.title = parsedTitle }
            if let parsedArtist { active.artist = parsedArtist }
            if let parsedAlbum { active.album = parsedAlbum }
            if let parsedDuration { active.durationSeconds = parsedDuration }
            if let parsedQuality { active.qualityBadge = parsedQuality }
            if active != activeTrack {
                activeTrack = active
            }
        }

        if let idx = trackIndexById[trackId], idx < tracks.count, tracks[idx].id == trackId {
            var item = tracks[idx]
            if let parsedTitle { item.title = parsedTitle }
            if let parsedArtist { item.artist = parsedArtist }
            if let parsedAlbum { item.album = parsedAlbum }
            if let parsedDuration { item.durationSeconds = parsedDuration }
            if let parsedQuality { item.qualityBadge = parsedQuality }
            if item != tracks[idx] {
                isInPlaceMetadataBackfill = true
                tracks[idx] = item
                isInPlaceMetadataBackfill = false
                tracksById[trackId] = item
                if let ordIdx = orderedIndexByIdCache[trackId],
                   ordIdx < orderedLibraryTracksCache.count,
                   orderedLibraryTracksCache[ordIdx].id == trackId {
                    orderedLibraryTracksCache[ordIdx] = item
                }
                if lastNormalizedSearchQuery.isEmpty,
                   idx < visibleTracks.count,
                   visibleTracks[idx].id == trackId {
                    visibleTracks[idx] = item
                    visibleTracksGeneration &+= 1
                } else {
                    recomputeVisibleTracks(force: true)
                }
                scheduleThrottledLibrarySave(expectedAccount: expectedAccount, expectedAuthGen: authGeneration)
            }
        }
    }

    private func scheduleThrottledLibrarySave(expectedAccount: String, expectedAuthGen: Int) {
        libraryPersistTask?.cancel()
        libraryPersistTask = Task { @MainActor [weak self] in
            do {
                try await Task.sleep(for: .milliseconds(500))
            } catch {
                return
            }
            guard !Task.isCancelled,
                  let self,
                  self.authGeneration == expectedAuthGen,
                  self.isAuthenticated,
                  self.activeAccountKey == expectedAccount else {
                return
            }
            do {
                try await self.accountStore.saveLibrary(self.tracks, for: expectedAccount)
            } catch {
                if self.isAuthenticated, self.activeAccountKey == expectedAccount {
                    self.setStatus("保存曲库元数据失败：\(error.localizedDescription)", kind: .error)
                }
            }
        }
    }

    private func startSidecarLoadIfNeeded(
        for track: TrackSummary,
        sidecarGen: Int,
        expectedAuthGen: Int,
        expectedAccount: String,
        capturedStore: CacheStore
    ) {
        let lyricsFileId = track.lyricsFileId?.trimmedNilIfEmpty
        let coverFileId = track.coverFileId?.trimmedNilIfEmpty
        guard lyricsFileId != nil || coverFileId != nil else {
            isLoadingLyrics = false
            return
        }
        let cacheLimitBytes = committedSettings.cacheLimitBytes

        sidecarLoadTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.sidecarGeneration == sidecarGen {
                    self.sidecarLoadTask = nil
                }
            }
            async let lrcDone: Void = { @MainActor in
                guard let lyricsFileId, !self.hasLoadedExternalLyricsForCurrentTrack else { return }
                await self.loadSidecarLyrics(
                    lyricsFileId: lyricsFileId,
                    trackId: track.id,
                    sidecarGen: sidecarGen,
                    expectedAuthGen: expectedAuthGen,
                    expectedAccount: expectedAccount,
                    capturedStore: capturedStore,
                    cacheLimitBytes: cacheLimitBytes
                )
            }()
            async let covDone: Void = { @MainActor in
                guard let coverFileId else { return }
                await self.loadSidecarCover(
                    coverFileId: coverFileId,
                    trackId: track.id,
                    sidecarGen: sidecarGen,
                    expectedAuthGen: expectedAuthGen,
                    expectedAccount: expectedAccount,
                    capturedStore: capturedStore,
                    cacheLimitBytes: cacheLimitBytes
                )
            }()
            _ = await (lrcDone, covDone)
        }
    }

    private func loadSidecarLyrics(
        lyricsFileId: String,
        trackId: String,
        sidecarGen: Int,
        expectedAuthGen: Int,
        expectedAccount: String,
        capturedStore: CacheStore,
        cacheLimitBytes: UInt64
    ) async {
        defer {
            if self.sidecarGeneration == sidecarGen,
               self.authGeneration == expectedAuthGen,
               self.currentTrackId == trackId {
                self.isLoadingLyrics = false
            }
        }
        let cacheKey = "lrc-\(lyricsFileId)"
        let lrcData: Data
        if let cachedURL = await capturedStore.existingCachedFile(trackId: cacheKey),
           let diskData = await Task.detached(priority: .utility, operation: { try? Data(contentsOf: cachedURL) }).value,
           !diskData.isEmpty {
            lrcData = diskData
        } else {
            guard !Task.isCancelled,
                  self.sidecarGeneration == sidecarGen,
                  self.authGeneration == expectedAuthGen,
                  self.isAuthenticated,
                  self.activeAccountKey == expectedAccount,
                  self.cacheStore === capturedStore else {
                return
            }
            do {
                let remoteURL = try await self.cloudClient.resolveDownloadURL(fileId: lyricsFileId)
                guard !Task.isCancelled,
                      self.sidecarGeneration == sidecarGen,
                      self.authGeneration == expectedAuthGen,
                      self.isAuthenticated,
                      self.activeAccountKey == expectedAccount,
                      self.cacheStore === capturedStore else {
                    return
                }
                let downloaded = try await self.fetchBoundedSidecarData(
                    url: remoteURL,
                    maxBytes: Self.maxLyricsSidecarBytes
                )
                guard !downloaded.isEmpty else { return }
                let destURL = await capturedStore.cacheFileURL(trackId: cacheKey, originalFileName: "lyrics.lrc")
                let didWrite = await Task.detached(priority: .utility) {
                    (try? downloaded.write(to: destURL, options: .atomic)) != nil
                }.value
                if didWrite {
                    if let usage = try? await capturedStore.recordCompletedFile(
                        trackId: cacheKey,
                        fileURL: destURL,
                        sizeBytes: UInt64(downloaded.count),
                        limitBytes: cacheLimitBytes
                    ),
                    self.isAuthenticated,
                    self.activeAccountKey == expectedAccount,
                    self.cacheStore === capturedStore {
                        self.cacheUsageBytes = usage
                    }
                }
                lrcData = downloaded
            } catch {
                if !(error is CancellationError),
                   !Task.isCancelled,
                   self.sidecarGeneration == sidecarGen,
                   self.authGeneration == expectedAuthGen,
                   self.isAuthenticated,
                   self.activeAccountKey == expectedAccount,
                   self.currentTrackId == trackId,
                   self.statusKind != .error {
                    self.setStatus("外挂歌词加载失败：\(error.localizedDescription)", kind: .error)
                }
                return
            }
        }

        let parsedDoc = await Task.detached(priority: .utility) {
            LyricsParser.parse(data: lrcData)
        }.value
        guard !Task.isCancelled,
              self.sidecarGeneration == sidecarGen,
              self.authGeneration == expectedAuthGen,
              self.isAuthenticated,
              self.activeAccountKey == expectedAccount,
              self.currentTrackId == trackId else {
            return
        }
        if !parsedDoc.lines.isEmpty {
            self.hasLoadedExternalLyricsForCurrentTrack = true
            self.lyricsDocument = parsedDoc
        }
    }

    private func loadSidecarCover(
        coverFileId: String,
        trackId: String,
        sidecarGen: Int,
        expectedAuthGen: Int,
        expectedAccount: String,
        capturedStore: CacheStore,
        cacheLimitBytes: UInt64
    ) async {
        let cacheKey = "cov-\(coverFileId)"
        let coverData: Data
        if let cachedURL = await capturedStore.existingCachedFile(trackId: cacheKey),
           let diskData = await Task.detached(priority: .utility, operation: { try? Data(contentsOf: cachedURL) }).value,
           !diskData.isEmpty {
            coverData = diskData
        } else {
            guard !Task.isCancelled,
                  self.sidecarGeneration == sidecarGen,
                  self.authGeneration == expectedAuthGen,
                  self.isAuthenticated,
                  self.activeAccountKey == expectedAccount,
                  self.cacheStore === capturedStore else {
                return
            }
            do {
                let remoteURL = try await self.cloudClient.resolveDownloadURL(fileId: coverFileId)
                guard !Task.isCancelled,
                      self.sidecarGeneration == sidecarGen,
                      self.authGeneration == expectedAuthGen,
                      self.isAuthenticated,
                      self.activeAccountKey == expectedAccount,
                      self.cacheStore === capturedStore else {
                    return
                }
                let rawImage = try await self.fetchBoundedSidecarData(
                    url: remoteURL,
                    maxBytes: Self.maxCoverSidecarBytes
                )
                guard !rawImage.isEmpty else { return }
                let destURL = await capturedStore.cacheFileURL(trackId: cacheKey, originalFileName: "cover.img")
                let (compacted, didWrite) = await Task.detached(priority: .utility) {
                    let c = AudioMetadataReader.compactArtworkData(rawImage, maxPixelSize: 1600)
                    let ok = (try? c.write(to: destURL, options: .atomic)) != nil
                    return (c, ok)
                }.value
                if didWrite {
                    if let usage = try? await capturedStore.recordCompletedFile(
                        trackId: cacheKey,
                        fileURL: destURL,
                        sizeBytes: UInt64(compacted.count),
                        limitBytes: cacheLimitBytes
                    ),
                    self.isAuthenticated,
                    self.activeAccountKey == expectedAccount,
                    self.cacheStore === capturedStore {
                        self.cacheUsageBytes = usage
                        self.cachedArtworkNegativeKeys = self.cachedArtworkNegativeKeys.filter {
                            !$0.hasPrefix("\(trackId)|") && !$0.hasSuffix("|\(coverFileId)")
                        }
                    }
                }
                coverData = compacted
            } catch {
                if !(error is CancellationError),
                   !Task.isCancelled,
                   self.sidecarGeneration == sidecarGen,
                   self.authGeneration == expectedAuthGen,
                   self.isAuthenticated,
                   self.activeAccountKey == expectedAccount,
                   self.currentTrackId == trackId,
                   self.statusKind != .error {
                    self.setStatus("外挂封面加载失败：\(error.localizedDescription)", kind: .error)
                }
                return
            }
        }

        let extractedPalette = await Task.detached(priority: .utility) {
            ArtworkPaletteExtractor.extract(from: coverData)
        }.value
        guard !Task.isCancelled,
              self.sidecarGeneration == sidecarGen,
              self.authGeneration == expectedAuthGen,
              self.isAuthenticated,
              self.activeAccountKey == expectedAccount,
              self.currentTrackId == trackId else {
            return
        }
        if self.nowPlayingMetadata?.artworkData == nil {
            var updated = self.nowPlayingMetadata ?? NowPlayingMetadata(
                title: self.currentTrack?.displayTitle ?? "",
                artist: self.currentTrack?.displayArtist,
                album: self.currentTrack?.displayAlbum,
                qualityBadge: self.currentTrack?.qualityBadge
            )
            updated.artworkData = coverData
            self.nowPlayingMetadata = updated
            self.artworkPalette = extractedPalette
            let rate: Double? = (self.hasActivePlayerObservers && self._player?.timeControlStatus == .waitingToPlayAtSpecifiedRate) ? 0.0 : nil
            self.nowPlayingCoordinator.updateNowPlaying(
                metadata: updated,
                isPlaying: self.isPlaying,
                elapsedSeconds: self.currentTime,
                durationSeconds: self.duration,
                playbackRate: rate,
                forceUpdate: true
            )
        }
    }

    private nonisolated func fetchBoundedSidecarData(url: URL, maxBytes: Int) async throws -> Data {
        try await semaphore.withPermit(priority: .nextTrackPrefetch) { [upstreamFetcher] in
            let response = try await upstreamFetcher.openUpstream(url: url, rangeHeader: nil)
            guard (200..<300).contains(response.statusCode) else {
                throw CloudTuneError.httpStatus(response.statusCode, "读取旁路媒体资源失败")
            }
            if let lenHeader = response.headers.first(where: { $0.key.lowercased() == "content-length" })?.value,
               let declaredLen = Int(lenHeader.trimmingCharacters(in: .whitespacesAndNewlines)),
               declaredLen > maxBytes {
                throw CloudTuneError.invalidRequest("旁路媒体文件超过大小上限")
            }
            var collected = Data()
            for try await chunk in response.chunks {
                try Task.checkCancellation()
                if collected.count + chunk.count > maxBytes {
                    throw CloudTuneError.invalidRequest("旁路媒体文件超过大小上限")
                }
                collected.append(chunk)
            }
            return collected
        }
    }

    package func handlePlaybackPreparationFailure(
        track: TrackSummary,
        error: Error,
        wasLoopback: Bool,
        resumeTime: Double
    ) async {
        timeline.currentTime = resumeTime
        await handlePlaybackPreparationFailureInternal(
            track: track,
            error: error,
            wasLoopback: wasLoopback,
            resumeTime: resumeTime,
            withinManagedTaskId: nil
        )
    }

    private func handlePlaybackPreparationFailureInternal(
        track: TrackSummary,
        error: Error,
        wasLoopback: Bool,
        resumeTime: Double,
        withinManagedTaskId: UUID?
    ) async {
        if error is CancellationError {
            return
        }
        let failedGeneration = playbackGeneration
        let nsError = error as NSError
        let lower = error.localizedDescription.lowercased()
        let lowerName = track.name.lowercased()
        if case .sessionExpired = error as? CloudTuneError {
            isPlaying = false
            recoveryState = .failedPermanent
            setStatus("天翼云盘登录会话已失效，请重新登录", kind: .error)
            return
        }
        if case .unauthenticated = error as? CloudTuneError {
            isPlaying = false
            recoveryState = .failedPermanent
            setStatus("请先登录天翼云盘", kind: .error)
            return
        }
        let isURLTransient = nsError.domain == NSURLErrorDomain && [
            NSURLErrorTimedOut,
            NSURLErrorNetworkConnectionLost,
            NSURLErrorCannotConnectToHost,
            NSURLErrorNotConnectedToInternet,
            NSURLErrorCannotFindHost,
            NSURLErrorDNSLookupFailed
        ].contains(nsError.code)
        let isTransientDownloadErr = !wasLoopback && (
            isURLTransient
                || lower.contains("timed out")
                || lower.contains("timeout")
                || lower.contains("网络连接")
                || lower.contains("enospc")
                || lower.contains("socket")
                || lower.contains("reset")
                || lower.contains("eof")
                || lower.contains("503")
                || lower.contains("502")
                || lower.contains("504")
        )
        let isTimeout = isURLTransient || lower.contains("timed out") || lower.contains("timeout") || lower.contains("网络连接")

        let isDefinitiveCodecUnsupported = (nsError.domain == AVFoundationErrorDomain && [
            AVError.decoderNotFound.rawValue,
            AVError.fileFormatNotRecognized.rawValue
        ].contains(nsError.code)) || {
            if case .unsupportedLocalMediaFormat = error as? CloudTuneError { return true }
            return false
        }()
        let isDecodeOrContainerCorrupt = (nsError.domain == AVFoundationErrorDomain && [
            AVError.failedToParse.rawValue,
            AVError.contentIsUnavailable.rawValue
        ].contains(nsError.code)) || [-12847, -12848, -11828, -11829].contains(nsError.code)
        let isAVDecodeError = isDefinitiveCodecUnsupported || isDecodeOrContainerCorrupt
            || (nsError.domain == AVFoundationErrorDomain && nsError.code == AVError.decoderTemporarilyUnavailable.rawValue)
        let isUnsupportedExt = lowerName.hasSuffix(".ape") || lowerName.hasSuffix(".wma")
        let isNetworkError = (nsError.domain == NSURLErrorDomain)
        let isCloudProtocolOrHttpError: Bool = switch error as? CloudTuneError {
        case .httpStatus, .protocolError, .sessionExpired, .unauthenticated, .invalidRequest, .storageError, .exportPermissionRevoked:
            true
        case .unsupportedLocalMediaFormat, .none:
            false
        }
        let isDecode: Bool
        if case .unsupportedLocalMediaFormat = error as? CloudTuneError {
            isDecode = true
        } else if isNetworkError || isCloudProtocolOrHttpError {
            isDecode = false
        } else {
            isDecode = isAVDecodeError
                || (!isTimeout && isUnsupportedExt)
                || lower.contains("decode")
                || lower.contains("format")
                || lower.contains("不支持")
                || lower.contains("cannot open")
        }
        let action = PlaybackDecisionPolicy.classifyPlaybackFailure(
            fileName: track.name,
            wasLoopbackStream: wasLoopback,
            wasDownloadPhaseTimeout: isTransientDownloadErr && !isDecode,
            isDecodeOrFormatUnsupported: isDecode,
            priorAttemptCount: recoveryAttempts,
            isDefinitiveCodecUnsupported: isDefinitiveCodecUnsupported && !wasLoopback,
            isDecodeOrContainerCorrupt: isDecodeOrContainerCorrupt
        )
        recoveryAttempts += 1
        switch action {
        case .fallbackToStreamProxyOnce:
            guard isAuthenticated, playbackGeneration == failedGeneration, !userPausedOrInterrupted else { return }
            recoveryState = .recoveringPosition
            setStatus("《\(track.name)》优先缓存波动，改用流式代理复用已下数据直接起播", kind: .info)
            await runPlaybackPreparation(
                track,
                modeOverride: .streamCache,
                forceStreamProxy: true,
                resumeTime: resumeTime,
                isRecoveryRetry: true,
                withinManagedTaskId: withinManagedTaskId
            )
        case .fallbackToFullDownloadOnce:
            guard isAuthenticated, playbackGeneration == failedGeneration, !userPausedOrInterrupted else { return }
            recoveryState = .recoveringPosition
            setStatus("流式容器受限，回退整曲下载《\(track.name)》", kind: .info)
            await runPlaybackPreparation(
                track,
                modeOverride: .downloadFirst,
                forceStreamProxy: false,
                resumeTime: resumeTime,
                isRecoveryRetry: true,
                withinManagedTaskId: withinManagedTaskId
            )
        case let .stopImmediatelyUnsupportedCodec(msg):
            isPlaying = false
            recoveryState = .failedPermanent
            setStatus(msg, kind: .error)
        case .stopAfterMaxRetries:
            isPlaying = false
            guard isAuthenticated, playbackGeneration == failedGeneration, !userPausedOrInterrupted else { return }
            let onlineAttempt = max(1, recoveryAttempts - PlaybackDecisionPolicy.maxRecoveryAttempts)
            if !networkMonitor.isOnline {
                await scheduleWaitForNetworkRecovery(
                    track: track,
                    resumeTime: resumeTime,
                    failedGeneration: failedGeneration,
                    withinManagedTaskId: withinManagedTaskId
                )
            } else if allowIndefiniteOnlineBackoff && onlineAttempt <= RecoveryRetryPolicy.maxOnlineBackoffAttempts {
                recoveryState = .onlineBackoffRetry
                let delayMs = RecoveryRetryPolicy.onlineBackoffDelayMilliseconds(
                    attempt: onlineAttempt,
                    baseMs: max(200, min(retryBaseDelayMs * 2, 2_000))
                )
                setStatus("云端服务波动，稍后自动原位续播《\(track.name)》", kind: .info)
                await scheduleManagedDelayedRetry(
                    track: track,
                    resumeTime: resumeTime,
                    delayMs: delayMs,
                    failedGeneration: failedGeneration,
                    withinManagedTaskId: withinManagedTaskId
                )
            } else {
                recoveryState = .failedPermanent
                setStatus("播放异常，已停止自动重试《\(track.name)》", kind: .error)
            }
        case let .retryTransientAfterDelay(attempt):
            isPlaying = false
            guard isAuthenticated, playbackGeneration == failedGeneration, !userPausedOrInterrupted else { return }
            if !networkMonitor.isOnline {
                await scheduleWaitForNetworkRecovery(
                    track: track,
                    resumeTime: resumeTime,
                    failedGeneration: failedGeneration,
                    withinManagedTaskId: withinManagedTaskId
                )
                return
            }
            recoveryState = .bufferingRetry
            setStatus("播放波动，正在重试《\(track.name)》(\(attempt)/\(PlaybackDecisionPolicy.maxRecoveryAttempts))", kind: .info)
            let delayMs = max(0, retryBaseDelayMs) * attempt
            await scheduleManagedDelayedRetry(
                track: track,
                resumeTime: resumeTime,
                delayMs: delayMs,
                failedGeneration: failedGeneration,
                withinManagedTaskId: withinManagedTaskId
            )
        }
    }

    private func scheduleWaitForNetworkRecovery(
        track: TrackSummary,
        resumeTime: Double,
        failedGeneration: Int,
        withinManagedTaskId: UUID?
    ) async {
        if let existingTaskId = withinManagedTaskId {
            await performWaitForNetworkRecovery(
                track: track,
                resumeTime: resumeTime,
                failedGeneration: failedGeneration,
                managedTaskId: existingTaskId
            )
        } else {
            activePlaybackTask?.cancel()
            activePlaybackTask = nil
            activePlaybackTaskId = nil
            let recoveryTaskId = UUID()
            let recoveryTask = Task { @MainActor [weak self] in
                guard let self else { return }
                defer {
                    if self.activePlaybackTaskId == recoveryTaskId {
                        self.activePlaybackTask = nil
                        self.activePlaybackTaskId = nil
                    }
                }
                await self.performWaitForNetworkRecovery(
                    track: track,
                    resumeTime: resumeTime,
                    failedGeneration: failedGeneration,
                    managedTaskId: recoveryTaskId
                )
            }
            activePlaybackTask = recoveryTask
            activePlaybackTaskId = recoveryTaskId
            await withTaskCancellationHandler {
                await recoveryTask.value
            } onCancel: {
                recoveryTask.cancel()
            }
        }
    }

    private func performWaitForNetworkRecovery(
        track: TrackSummary,
        resumeTime: Double,
        failedGeneration: Int,
        managedTaskId: UUID
    ) async {
        recoveryState = .waitingForNetwork
        setStatus("网络已断开，恢复网络后自动续播《\(track.name)》", kind: .info)
        await awaitNetworkOnlineOrEpochAdvance()
        guard !Task.isCancelled,
              isAuthenticated,
              playbackGeneration == failedGeneration,
              !userPausedOrInterrupted,
              networkMonitor.isOnline else {
            return
        }
        recoveryAttempts = 0
        recoveryState = .recoveringPosition
        await runPlaybackPreparation(
            track,
            modeOverride: nil,
            forceStreamProxy: false,
            resumeTime: resumeTime,
            isRecoveryRetry: true,
            withinManagedTaskId: managedTaskId
        )
    }

    private func scheduleManagedDelayedRetry(
        track: TrackSummary,
        resumeTime: Double,
        delayMs: Int,
        failedGeneration: Int,
        withinManagedTaskId: UUID?
    ) async {
        if let existingTaskId = withinManagedTaskId {
            await performDelayedRetry(
                track: track,
                resumeTime: resumeTime,
                delayMs: delayMs,
                failedGeneration: failedGeneration,
                managedTaskId: existingTaskId
            )
        } else {
            activePlaybackTask?.cancel()
            activePlaybackTask = nil
            activePlaybackTaskId = nil
            let recoveryTaskId = UUID()
            let recoveryTask = Task { @MainActor [weak self] in
                guard let self else { return }
                defer {
                    if self.activePlaybackTaskId == recoveryTaskId {
                        self.activePlaybackTask = nil
                        self.activePlaybackTaskId = nil
                    }
                }
                await self.performDelayedRetry(
                    track: track,
                    resumeTime: resumeTime,
                    delayMs: delayMs,
                    failedGeneration: failedGeneration,
                    managedTaskId: recoveryTaskId
                )
            }
            activePlaybackTask = recoveryTask
            activePlaybackTaskId = recoveryTaskId
            await withTaskCancellationHandler {
                await recoveryTask.value
            } onCancel: {
                recoveryTask.cancel()
            }
        }
    }

    private func performDelayedRetry(
        track: TrackSummary,
        resumeTime: Double,
        delayMs: Int,
        failedGeneration: Int,
        managedTaskId: UUID
    ) async {
        let epochBeforeWait = networkMonitor.networkEpoch
        if delayMs > 0 {
            await sleepInterruptibleByNetworkWake(milliseconds: delayMs)
        }
        guard !Task.isCancelled,
              isAuthenticated,
              playbackGeneration == failedGeneration,
              !userPausedOrInterrupted else {
            return
        }
        if !networkMonitor.isOnline {
            await performWaitForNetworkRecovery(
                track: track,
                resumeTime: resumeTime,
                failedGeneration: failedGeneration,
                managedTaskId: managedTaskId
            )
            return
        }
        if networkMonitor.networkEpoch > epochBeforeWait {
            // Fresh network interface or reconnect resets recovery attempt budget.
            recoveryAttempts = 0
        }
        recoveryState = .recoveringPosition
        await runPlaybackPreparation(
            track,
            modeOverride: nil,
            forceStreamProxy: false,
            resumeTime: resumeTime,
            isRecoveryRetry: true,
            withinManagedTaskId: managedTaskId
        )
    }

    package func togglePlayback() async {
        guard let currentTrack else {
            if let firstUpNext = upNextQueue.first {
                upNextQueue = Array(upNextQueue.dropFirst())
                prefetchedTrackId = nil
                await playTrack(firstUpNext)
                return
            }
            let candidate = shuffle ? tracks.randomElement() : visibleTracks.first
            if let picked = candidate ?? tracks.first {
                await playTrack(picked)
            }
            return
        }
        let isRecovering = recoveryState == .bufferingRetry
            || recoveryState == .waitingForNetwork
            || recoveryState == .onlineBackoffRetry
            || recoveryState == .recoveringPosition
        if isPlaying || isRecovering {
            userPausedOrInterrupted = true
            retrySleepTask?.cancel()
            retrySleepTask = nil
            wakeNetworkRecoveryWaiters()
            player.pause()
            isPlaying = false
            recoveryState = .idle
        } else {
            userPausedOrInterrupted = false
            guard let currentPlayerItem, currentPlayerItem.status != .failed else {
                await playTrack(currentTrack, resumeTime: currentTime)
                return
            }
            player.play()
            isPlaying = true
            recoveryState = .playing
        }
        nowPlayingCoordinator.updateNowPlaying(
            metadata: nowPlayingMetadata,
            isPlaying: isPlaying,
            elapsedSeconds: currentTime,
            durationSeconds: duration,
            forceUpdate: true
        )
    }

    package func playIfPaused() async {
        guard !isPlaying else { return }
        await togglePlayback()
    }

    package func pauseIfPlaying() {
        userPausedOrInterrupted = true
        retrySleepTask?.cancel()
        retrySleepTask = nil
        wakeNetworkRecoveryWaiters()
        recoveryState = .idle
        guard isPlaying else { return }
        _player?.pause()
        isPlaying = false
        nowPlayingCoordinator.updateNowPlaying(
            metadata: nowPlayingMetadata,
            isPlaying: false,
            elapsedSeconds: currentTime,
            durationSeconds: duration,
            forceUpdate: true
        )
    }

    /// Handles `AVAudioSession.interruptionNotification` began (e.g. phone call / alarm):
    /// remembers whether playback/recovery was active, halts playback & cancels any pending auto-retry.
    package func handleAudioInterruptionBegan() {
        let wasRecovering = recoveryState == .bufferingRetry
            || recoveryState == .waitingForNetwork
            || recoveryState == .onlineBackoffRetry
            || recoveryState == .recoveringPosition
        wasPlayingBeforeInterruption = isPlaying || wasRecovering
        pauseIfPlaying()
    }

    /// Handles `AVAudioSession.interruptionNotification` ended:
    /// strictly obeys `shouldResume` — NEVER auto-resumes when `shouldResume == false`!
    package func handleAudioInterruptionEnded(shouldResume: Bool) async {
        let shouldRestart = wasPlayingBeforeInterruption && shouldResume
        wasPlayingBeforeInterruption = false
        guard shouldRestart else {
            userPausedOrInterrupted = true
            return
        }
        userPausedOrInterrupted = false
        await playIfPaused()
    }

    /// Handles headphone unplug (`AVAudioSession.RouteChangeReason.oldDeviceUnavailable`):
    /// strictly halts playback and cancels pending recovery — NEVER auto-resumes!
    package func handleOldAudioDeviceUnavailable() {
        wasPlayingBeforeInterruption = false
        pauseIfPlaying()
    }

    package func playAdjacent(direction: Int, autoAdvanceAtEnd: Bool = false) async {
        if direction < 0
            && !autoAdvanceAtEnd
            && currentTrack != nil
            && timeline.currentTime >= PlaybackQueueResolver.restartThresholdSeconds {
            await seekPlayback(to: 0)
            return
        }
        let step: QueueStepResult
        if direction >= 0 {
            step = PlaybackQueueResolver.resolveNext(
                currentTrack: currentTrack,
                libraryTracks: tracks,
                upNextQueue: upNextQueue,
                shuffle: shuffle,
                shuffleOrderIds: shuffleOrderIds,
                loopMode: loopMode,
                autoAdvanceAtEnd: autoAdvanceAtEnd,
                orderedTracks: orderedLibraryTracksCache,
                orderedIndexById: orderedIndexByIdCache
            )
        } else {
            step = PlaybackQueueResolver.resolvePrevious(
                currentTrack: currentTrack,
                libraryTracks: tracks,
                upNextQueue: upNextQueue,
                shuffle: shuffle,
                shuffleOrderIds: shuffleOrderIds,
                loopMode: loopMode,
                orderedTracks: orderedLibraryTracksCache,
                orderedIndexById: orderedIndexByIdCache
            )
        }
        upNextQueue = step.remainingUpNext
        if let target = step.track {
            await playTrack(target)
        } else if autoAdvanceAtEnd {
            // Rewind so the next Play starts over; a player parked at the end ignores play().
            isPlaying = false
            userPausedOrInterrupted = true
            await seekPlayback(to: 0)
        }
    }

    package func seekPlayback(to seconds: Double) async {
        let expectedGen = playbackGeneration
        let expectedAccount = activeAccountKey
        let clamped = max(0, min(seconds, duration > 0 ? duration : seconds))
        activeSeekToken &+= 1
        let mySeekToken = activeSeekToken
        isSeekingPlayback = true
        defer {
            if activeSeekToken == mySeekToken {
                isSeekingPlayback = false
            }
        }
        timeline.currentTime = clamped
        if _player?.currentItem != nil {
            await player.seek(to: CMTime(seconds: clamped, preferredTimescale: 600))
        }
        guard expectedGen == playbackGeneration,
              isAuthenticated,
              activeAccountKey == expectedAccount else {
            return
        }
        nowPlayingCoordinator.updateNowPlaying(
            metadata: nowPlayingMetadata,
            isPlaying: isPlaying,
            elapsedSeconds: clamped,
            durationSeconds: duration,
            playbackRate: (hasActivePlayerObservers && _player?.timeControlStatus == .waitingToPlayAtSpecifiedRate) ? 0.0 : nil,
            forceUpdate: true
        )
    }

    // MARK: - Video (Loopback Proxy + Safe External Handoff) & Transfers

    package func openVideoInApp(_ video: TrackSummary) async {
        guard isAuthenticated, let expectedAccount = activeAccountKey else { return }
        let hadIncompleteAudioPrep = (activePlaybackTask != nil || retrySleepTask != nil || loadingTrackId != nil)
        activePlaybackTask?.cancel()
        activePlaybackTask = nil
        activePlaybackTaskId = nil
        retrySleepTask?.cancel()
        retrySleepTask = nil
        activeInAppVideoTask?.cancel()
        activeInAppVideoTask = nil
        activeInAppVideoTaskId = nil
        sidecarLoadTask?.cancel()
        sidecarLoadTask = nil
        isLoadingLyrics = false
        cancelPrefetchTask()
        prefetchedTrackId = nil
        if hadIncompleteAudioPrep {
            playbackGeneration += 1
            loadingTrackId = nil
        }
        inAppVideoGeneration += 1
        externalVideoGeneration += 1
        externalVideoTask?.cancel()
        pendingExternalVideoChoice = nil
        let vidGen = inAppVideoGeneration
        recoveryAttempts = 0
        pauseIfPlaying()
        let revokedPriorVideoToken = activeVideoSourceToken
        activeVideoSourceToken = nil
        let revokePriorVideoOp: Task<Void, Never>? = if let revokedPriorVideoToken, let server = streamServer {
            Task { await server.revokeSource(token: revokedPriorVideoToken) }
        } else {
            nil
        }

        let taskId = UUID()
        let videoTask = Task { @MainActor [weak self] in
            guard let self else { return }
            let assignedBusy = "准备视频流 \(video.name)..."
            self.busyLabel = assignedBusy
            defer {
                if self.activeInAppVideoTaskId == taskId {
                    self.activeInAppVideoTask = nil
                    self.activeInAppVideoTaskId = nil
                }
                if self.busyLabel == assignedBusy {
                    self.busyLabel = nil
                }
            }
            await revokePriorVideoOp?.value
            if Task.isCancelled { return }
            do {
                if let capturedStore = self.cacheStore, let cached = await capturedStore.existingCachedFile(trackId: video.id) {
                    guard !Task.isCancelled,
                          vidGen == self.inAppVideoGeneration,
                          self.isAuthenticated,
                          self.activeAccountKey == expectedAccount,
                          self.cacheStore === capturedStore else {
                        return
                    }
                    if let priorVideoToken = self.activeVideoSourceToken {
                        self.activeVideoSourceToken = nil
                        await self.streamServer?.revokeSource(token: priorVideoToken)
                    }
                    self.activeVideoTrack = video
                    self.activeVideoURL = cached
                    return
                }
                let remoteURL = try await self.cloudClient.resolveDownloadURL(fileId: video.id)
                guard !Task.isCancelled,
                      vidGen == self.inAppVideoGeneration,
                      self.isAuthenticated,
                      self.activeAccountKey == expectedAccount else {
                    return
                }
                let playbackURL: URL
                let registeredToken: String?
                if let streamServer = self.streamServer, let capturedStore = self.cacheStore, let accountId = self.activeAccountKey, accountId == expectedAccount {
                    let accountHash = Cloud189Protocol.accountBucketHash(for: accountId)
                    let destURL = await capturedStore.cacheFileURL(trackId: video.id, originalFileName: video.name)
                    guard !Task.isCancelled,
                          vidGen == self.inAppVideoGeneration,
                          self.isAuthenticated,
                          self.activeAccountKey == accountId,
                          self.cacheStore === capturedStore else {
                        return
                    }
                    let reg = StreamSourceRegistration(
                        accountHash: accountHash,
                        trackId: video.id,
                        remoteURL: remoteURL,
                        cacheDestinationURL: destURL,
                        expectedSize: video.sizeBytes,
                        fileName: video.name,
                        cacheLimitBytes: self.committedSettings.cacheLimitBytes,
                        cacheThreads: self.committedSettings.cacheThreads
                    )
                    playbackURL = await streamServer.registerSource(reg, cacheStore: capturedStore)
                    registeredToken = reg.token
                } else {
                    playbackURL = remoteURL
                    registeredToken = nil
                }
                guard !Task.isCancelled,
                      vidGen == self.inAppVideoGeneration,
                      self.isAuthenticated,
                      self.activeAccountKey == expectedAccount else {
                    if let token = registeredToken {
                        await self.streamServer?.revokeSource(token: token)
                    }
                    return
                }
                let priorVideoToken = self.activeVideoSourceToken
                self.activeVideoSourceToken = registeredToken
                if let priorVideoToken, priorVideoToken != registeredToken {
                    await self.streamServer?.revokeSource(token: priorVideoToken)
                }
                self.activeVideoTrack = video
                self.activeVideoURL = playbackURL
            } catch is CancellationError {
                return
            } catch {
                guard !Task.isCancelled,
                      vidGen == self.inAppVideoGeneration,
                      self.isAuthenticated,
                      self.activeAccountKey == expectedAccount else {
                    return
                }
                self.setStatus(error.localizedDescription, kind: .error)
            }
        }
        activeInAppVideoTask = videoTask
        activeInAppVideoTaskId = taskId
        await withTaskCancellationHandler {
            await videoTask.value
        } onCancel: {
            videoTask.cancel()
        }
    }

    /// Returns a local cached `file://` URL immediately if available; otherwise prepares a loopback stream URL
    /// (when `prepareLoopbackStream` is `true`) and sets `pendingExternalVideoChoice` so callers NEVER hand raw `https://` URLs to a web browser.
    package func requestExternalVideoPlayback(
        _ video: TrackSummary,
        prepareLoopbackStream: Bool = true
    ) async -> URL? {
        guard isAuthenticated, let expectedAccount = activeAccountKey else { return nil }
        externalVideoGeneration += 1
        externalVideoTask?.cancel()
        let extGen = externalVideoGeneration
        let assignedBusy = "检查本地视频缓存 \(video.name)..."
        busyLabel = assignedBusy
        defer {
            if busyLabel == assignedBusy {
                busyLabel = nil
            }
        }
        if let capturedStore = cacheStore, let cached = await capturedStore.existingCachedFile(trackId: video.id) {
            guard extGen == externalVideoGeneration,
                  isAuthenticated,
                  activeAccountKey == expectedAccount,
                  cacheStore === capturedStore else {
                return nil
            }
            shareFileURL = cached
            return cached
        }
        guard extGen == externalVideoGeneration,
              isAuthenticated,
              activeAccountKey == expectedAccount else {
            return nil
        }
        guard prepareLoopbackStream else {
            pendingExternalVideoChoice = PendingExternalVideoChoice(video: video, streamURL: nil)
            return nil
        }
        do {
            let remoteURL = try await cloudClient.resolveDownloadURL(fileId: video.id)
            guard extGen == externalVideoGeneration,
                  isAuthenticated,
                  activeAccountKey == expectedAccount else {
                return nil
            }
            let loopbackStreamURL: URL?
            let registeredToken: String?
            if let streamServer, let capturedStore = cacheStore, let accountId = activeAccountKey, accountId == expectedAccount {
                let accountHash = Cloud189Protocol.accountBucketHash(for: accountId)
                let destURL = await capturedStore.cacheFileURL(trackId: video.id, originalFileName: video.name)
                guard extGen == externalVideoGeneration,
                      isAuthenticated,
                      activeAccountKey == expectedAccount,
                      cacheStore === capturedStore else {
                    return nil
                }
                let reg = StreamSourceRegistration(
                    accountHash: accountHash,
                    trackId: video.id,
                    remoteURL: remoteURL,
                    cacheDestinationURL: destURL,
                    expectedSize: video.sizeBytes,
                    fileName: video.name,
                    cacheLimitBytes: committedSettings.cacheLimitBytes,
                    cacheThreads: committedSettings.cacheThreads
                )
                loopbackStreamURL = await streamServer.registerSource(reg, cacheStore: capturedStore)
                registeredToken = reg.token
            } else {
                loopbackStreamURL = nil
                registeredToken = nil
            }
            guard extGen == externalVideoGeneration,
                  isAuthenticated,
                  activeAccountKey == expectedAccount else {
                if let token = registeredToken {
                    await streamServer?.revokeSource(token: token)
                }
                return nil
            }
            let priorExternalToken = activeExternalVideoSourceToken
            activeExternalVideoSourceToken = registeredToken
            if let priorExternalToken, priorExternalToken != registeredToken {
                await streamServer?.revokeSource(token: priorExternalToken)
            }
            pendingExternalVideoChoice = PendingExternalVideoChoice(video: video, streamURL: loopbackStreamURL)
            return nil
        } catch is CancellationError {
            return nil
        } catch {
            guard extGen == externalVideoGeneration,
                  isAuthenticated,
                  activeAccountKey == expectedAccount else {
                return nil
            }
            setStatus("获取视频源失败：\(error.localizedDescription)", kind: .error)
            return nil
        }
    }

    private nonisolated static func externalVideoDirectory(in cacheDirectory: URL) -> URL {
        cacheDirectory.appendingPathComponent(".external-video", isDirectory: true)
    }

    package func downloadVideoAndPrepareLocalFile(_ video: TrackSummary) async -> URL? {
        guard isAuthenticated, let accountId = activeAccountKey, let capturedStore = cacheStore else {
            setStatus("请先登录后再缓存视频。", kind: .error)
            return nil
        }
        externalVideoGeneration += 1
        externalVideoTask?.cancel()
        let extGen = externalVideoGeneration
        pendingExternalVideoChoice = nil
        let assignedBusy = "正在下载视频至本地缓存：《\(video.name)》..."
        busyLabel = assignedBusy
        defer {
            if busyLabel == assignedBusy {
                busyLabel = nil
            }
        }
        let cacheDir = capturedStore.cacheDirectory
        let settings = committedSettings
        let standaloneURL: URL? = settings.cacheLimitBytes > 0 && video.sizeBytes > settings.cacheLimitBytes / 2
            ? Self.externalVideoDirectory(in: cacheDir)
                .appendingPathComponent("\(video.id)-\(Cloud189Protocol.sanitizeFileName(video.name))", isDirectory: false)
            : nil
        if let standaloneURL,
           let existingSize = try? standaloneURL.resourceValues(forKeys: [.fileSizeKey]).fileSize,
           UInt64(existingSize) == video.sizeBytes {
            shareFileURL = standaloneURL
            return standaloneURL
        }
        if video.sizeBytes > 0,
           let resourceValues = try? cacheDir.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey, .volumeAvailableCapacityKey]) {
            let freeBytes: UInt64?
            if let imp = resourceValues.volumeAvailableCapacityForImportantUsage, imp > 0 {
                freeBytes = UInt64(imp)
            } else if let std = resourceValues.volumeAvailableCapacity, std > 0 {
                freeBytes = UInt64(std)
            } else {
                freeBytes = nil
            }
            let safetyReserve: UInt64 = 64 * 1024 * 1024
            if let freeBytes, freeBytes < (video.sizeBytes + safetyReserve) {
                setStatus("可用磁盘空间不足，无法下载完整视频文件。", kind: .error)
                return nil
            }
        }
        let accountHash = Cloud189Protocol.accountBucketHash(for: accountId)
        let downloadTask = Task.detached { [transferEngine] in
            guard let standaloneURL else {
                return try await transferEngine.downloadTrackToCache(
                    track: video,
                    cacheStore: capturedStore,
                    parallelThreads: settings.downloadThreads,
                    cacheLimitBytes: settings.cacheLimitBytes,
                    kind: "playback",
                    accountHash: accountHash
                )
            }
            // Only one oversized copy is kept at a time.
            try? FileManager.default.removeItem(at: standaloneURL.deletingLastPathComponent())
            return try await transferEngine.downloadTrackToStandaloneFile(
                track: video,
                destinationURL: standaloneURL,
                parallelThreads: settings.downloadThreads,
                accountHash: accountHash
            )
        }
        externalVideoTask = downloadTask
        do {
            let localURL = try await withTaskCancellationHandler {
                try await downloadTask.value
            } onCancel: {
                downloadTask.cancel()
            }
            guard extGen == externalVideoGeneration,
                  isAuthenticated,
                  activeAccountKey == accountId,
                  cacheStore === capturedStore else {
                return nil
            }
            let latestUsage = await capturedStore.usageBytes()
            guard extGen == externalVideoGeneration,
                  isAuthenticated,
                  activeAccountKey == accountId,
                  cacheStore === capturedStore else {
                return nil
            }
            cacheUsageBytes = latestUsage
            shareFileURL = localURL
            setStatus("视频缓存完成，正在调用本地播放器打开", kind: .info)
            return localURL
        } catch is CancellationError {
            return nil
        } catch {
            guard extGen == externalVideoGeneration,
                  isAuthenticated,
                  activeAccountKey == accountId else {
                return nil
            }
            setStatus("缓存视频失败：\(error.localizedDescription)", kind: .error)
            return nil
        }
    }

    package func enqueueTrackDownload(_ track: TrackSummary, explicitDirectoryURL: URL? = nil) async {
        guard let accountId = activeAccountKey else { return }
        do {
            try await transferEngine.enqueueExportDownload(
                accountId: accountId,
                track: track,
                relativeExportSubpath: track.name,
                parallelThreads: committedSettings.downloadThreads,
                explicitDirectoryURL: explicitDirectoryURL,
                accountStore: accountStore
            )
            transferSnapshot = await transferEngine.snapshot()
            setStatus("已开始导出《\(track.name)》", kind: .info)
        } catch is CancellationError {
            return
        } catch {
            setStatus(error.localizedDescription, kind: .error)
        }
    }

    package func enqueueFolderDownload(from pane: BrowserPaneState, explicitDirectoryURL: URL? = nil) async {
        guard isAuthenticated, let payload = pane.payload, let accountId = activeAccountKey else { return }
        let expectedAuthGen = authGeneration
        let nonRootCrumbs = pane.breadcrumbs.filter { $0.id != nil && $0.id != Cloud189Constants.rootFolderId }
        let crumbPath: String? = (!payload.isRoot && nonRootCrumbs.last?.id == payload.currentFolderId)
            ? nonRootCrumbs.map(\.name).filter { !$0.isEmpty }.joined(separator: "/")
            : nil
        let rootExportFolder = (crumbPath?.isEmpty == false ? crumbPath! : payload.currentFolderName)
        let assignedBusy = "扫描文件夹 \(payload.currentFolderName)..."
        busyLabel = assignedBusy
        operationBusyToken += 1
        let myBusyToken = operationBusyToken
        defer {
            if operationBusyToken == myBusyToken, busyLabel == assignedBusy {
                busyLabel = nil
            }
        }
        do {
            let allFiles = try await cloudClient.scanAllFiles(
                folderId: payload.currentFolderId,
                folderName: rootExportFolder
            )
            guard authGeneration == expectedAuthGen,
                  isAuthenticated,
                  activeAccountKey == accountId else {
                return
            }
            let batchItems: [(track: TrackSummary, relativeExportSubpath: String)] = allFiles.map { item in
                let rel = item.folderPath.hasPrefix(rootExportFolder)
                    ? "\(item.folderPath)/\(item.name)"
                    : "\(rootExportFolder)/\(item.name)"
                return (track: item, relativeExportSubpath: rel)
            }
            if !batchItems.isEmpty {
                _ = try await transferEngine.enqueueExportDownloads(
                    accountId: accountId,
                    items: batchItems,
                    parallelThreads: committedSettings.downloadThreads,
                    explicitDirectoryURL: explicitDirectoryURL,
                    accountStore: accountStore
                )
            }
            let latestSnap = await transferEngine.snapshot()
            guard authGeneration == expectedAuthGen,
                  isAuthenticated,
                  activeAccountKey == accountId else {
                return
            }
            transferSnapshot = latestSnap
            setStatus("目录下载已入队（共 \(allFiles.count) 个文件）", kind: .info)
        } catch is CancellationError {
            return
        } catch {
            guard authGeneration == expectedAuthGen,
                  isAuthenticated,
                  activeAccountKey == accountId else {
                return
            }
            setStatus(error.localizedDescription, kind: .error)
        }
    }

    package func pauseTransfer(_ id: String) async {
        await transferEngine.pauseTransfer(id: id, accountStore: accountStore)
        transferSnapshot = await transferEngine.snapshot()
    }

    package func resumeTransfer(_ id: String, explicitDirectoryURL: URL? = nil) async {
        await transferEngine.resumeTransfer(id: id, explicitDirectoryURL: explicitDirectoryURL, accountStore: accountStore)
        transferSnapshot = await transferEngine.snapshot()
    }

    package func deleteTransfer(_ id: String) async {
        await transferEngine.deleteTransfer(id: id, accountStore: accountStore)
        transferSnapshot = await transferEngine.snapshot()
    }

    @discardableResult
    package func saveExportDirectoryBookmark(_ url: URL) async -> Bool {
        guard isAuthenticated, let accountId = activeAccountKey else { return false }
        let baseSnapshot = committedSettings
        do {
            let result = try await accountStore.saveExportDirectoryBookmarkAndSettings(
                url,
                baseSettings: baseSnapshot,
                for: accountId
            )
            guard isAuthenticated, activeAccountKey == accountId else { return false }
            if result.sequence >= lastAppliedSettingsSeq {
                lastAppliedSettingsSeq = result.sequence
                committedSettings = result.settings
            }
            setStatus("下载导出目录已设为 \(result.displayName)", kind: .info)
            return true
        } catch {
            guard isAuthenticated, activeAccountKey == accountId else { return false }
            setStatus(error.localizedDescription, kind: .error)
            return false
        }
    }

    // MARK: - Event-Driven Transfer Push & Idempotent Player / RemoteCommand Observers

    fileprivate func existingCachedFileForExport(accountKey: String, trackId: String) async -> URL? {
        guard isAuthenticated, activeAccountKey == accountKey, let store = cacheStore else {
            return nil
        }
        return await store.existingCachedFile(trackId: trackId)
    }

    private func handleTransferActivityChange(snapshot: TransferSnapshotPayload, hasActive: Bool) async {
        transferSnapshot = snapshot
        if !hasActive {
            if let store = cacheStore {
                let expectedAccount = activeAccountKey
                let bytes = await store.usageBytes()
                if isAuthenticated, activeAccountKey == expectedAccount, cacheStore === store {
                    cacheUsageBytes = bytes
                }
            }
        }
    }

    private func syncRemoteCommandAvailability() {
        guard hasActivePlayerObservers else { return }
        nowPlayingCoordinator.updateCommandAvailability(
            canSkipNext: canSkipNext,
            canSkipPrevious: canSkipPrevious,
            hasActiveTrack: currentTrack != nil
        )
    }

    private func setupPlayerAndRemoteCommands() {
        guard enableLiveObservers, !hasActivePlayerObservers else { return }
        hasActivePlayerObservers = true

        timeObserverToken = player.addPeriodicTimeObserver(
            forInterval: CMTime(seconds: 0.15, preferredTimescale: 600),
            queue: .main
        ) { [weak self] cmTime in
            MainActor.assumeIsolated {
                // Without this item check a tick from the outgoing track would overwrite the pending resume point.
                guard let self, let item = self.currentPlayerItem, item === self._player?.currentItem else { return }
                let secs = cmTime.seconds
                if !self.isSeekingPlayback,
                   secs.isFinite,
                   secs >= 0,
                   abs(secs - self.timeline.currentTime) >= 0.04 {
                    self.timeline.currentTime = secs
                }
                let itemDur = item.duration.seconds
                if itemDur.isFinite,
                   itemDur > 0,
                   abs(itemDur - self.timeline.duration) >= 0.05 {
                    self.timeline.duration = itemDur
                }
                // Avoid 6.7 Hz idle prefetch evaluation: only trigger on track change or when crossing <= 30s remaining.
                // While preparation is still running the trigger would be rejected, so do not mark it evaluated yet.
                guard self.activePlaybackTask == nil else { return }
                let remaining = self.timeline.duration - self.timeline.currentTime
                let crossed = (self.committedSettings.playbackMode == .downloadFirst)
                    || (remaining.isFinite && remaining > 0 && remaining <= 30)
                if self.currentTrackId != self.lastPrefetchEvaluatedTrackId || (crossed && !self.lastPrefetchThresholdCrossed) {
                    self.lastPrefetchEvaluatedTrackId = self.currentTrackId
                    self.lastPrefetchThresholdCrossed = crossed
                    if crossed {
                        self.triggerPrefetchIfNeeded()
                    }
                } else if !crossed {
                    self.lastPrefetchThresholdCrossed = false
                }
            }
        }

        timeControlObservation = player.observe(\.timeControlStatus, options: [.new]) { [weak self] observedPlayer, _ in
            let status = observedPlayer.timeControlStatus
            let rawSeconds = observedPlayer.currentTime().seconds
            if Thread.isMainThread {
                MainActor.assumeIsolated {
                    self?.handleTimeControlStatusChange(status: status, rawSeconds: rawSeconds)
                }
            } else {
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    let latestRaw = self._player?.currentTime().seconds ?? rawSeconds
                    self.handleTimeControlStatusChange(status: status, rawSeconds: latestRaw)
                }
            }
        }

        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: nil,
            queue: .main
        ) { [weak self] note in
            let itemObj = note.object as? AVPlayerItem
            Task { @MainActor [weak self] in
                guard let self, itemObj === self._player?.currentItem else { return }
                await self.playAdjacent(direction: 1, autoAdvanceAtEnd: true)
            }
        }

        failObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemFailedToPlayToEndTime,
            object: nil,
            queue: .main
        ) { [weak self] note in
            guard let item = note.object as? AVPlayerItem else { return }
            // The item's own `error` is often still nil here; the real cause travels in the notification.
            let error = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error
                ?? item.error
                ?? URLError(.networkConnectionLost)
            Task { @MainActor [weak self] in
                await self?.handlePlayerItemFailure(item, error: error)
            }
        }

        nowPlayingCoordinator.registerRemoteCommands(RemoteCommandCallbacks(
            onPlay: { [weak self] in Task { @MainActor in await self?.playIfPaused() } },
            onPause: { [weak self] in Task { @MainActor in self?.pauseIfPlaying() } },
            onTogglePlayPause: { [weak self] in Task { @MainActor in await self?.togglePlayback() } },
            onNextTrack: { [weak self] in Task { @MainActor in await self?.playAdjacent(direction: 1) } },
            onPreviousTrack: { [weak self] in Task { @MainActor in await self?.playAdjacent(direction: -1) } },
            onSeekDelta: { [weak self] delta in
                Task { @MainActor in
                    guard let self else { return }
                    await self.seekPlayback(to: self.currentTime + delta)
                }
            },
            onSeekToPosition: { [weak self] pos in
                Task { @MainActor in await self?.seekPlayback(to: pos) }
            },
            onInterruptionBegan: { [weak self] in
                Task { @MainActor in
                    self?.handleAudioInterruptionBegan()
                }
            },
            onInterruptionEnded: { [weak self] shouldResume in
                Task { @MainActor in
                    await self?.handleAudioInterruptionEnded(shouldResume: shouldResume)
                }
            },
            onOldAudioDeviceUnavailable: { [weak self] in
                Task { @MainActor in
                    self?.handleOldAudioDeviceUnavailable()
                }
            }
        ))
        syncRemoteCommandAvailability()
    }

    /// One failure can arrive through both the status observation and the notification; dropping `currentPlayerItem`
    /// makes the second report a no-op so the retry budget is only charged once.
    private func handlePlayerItemFailure(_ item: AVPlayerItem, error: Error) async {
        guard item === currentPlayerItem, let track = currentTrack else { return }
        currentPlayerItem = nil
        itemStatusObservation?.invalidate()
        itemStatusObservation = nil
        await handlePlaybackPreparationFailure(
            track: track,
            error: error,
            wasLoopback: currentPlaybackIsLoopback,
            resumeTime: currentTime
        )
    }

    private func handleTimeControlStatusChange(
        status: AVPlayer.TimeControlStatus,
        rawSeconds: Double
    ) {
        guard currentTrack != nil,
              let activeItem = _player?.currentItem,
              activeItem === currentPlayerItem else {
            return
        }
        let finiteSeconds = (rawSeconds.isFinite && rawSeconds >= 0) ? rawSeconds : nil
        switch status {
        case .waitingToPlayAtSpecifiedRate:
            cancelPrefetchTask()
            let liveElapsed = finiteSeconds ?? currentTime
            if let finiteSeconds {
                currentTime = finiteSeconds
            }
            nowPlayingCoordinator.updateNowPlaying(
                metadata: nowPlayingMetadata,
                isPlaying: isPlaying,
                elapsedSeconds: liveElapsed,
                durationSeconds: duration,
                playbackRate: 0.0,
                forceUpdate: true
            )
        case .playing:
            isPlaying = true
            if let finiteSeconds {
                currentTime = finiteSeconds
            }
            nowPlayingCoordinator.updateNowPlaying(
                metadata: nowPlayingMetadata,
                isPlaying: true,
                elapsedSeconds: currentTime,
                durationSeconds: duration,
                playbackRate: 1.0,
                forceUpdate: true
            )
            triggerPrefetchIfNeeded()
        case .paused:
            isPlaying = false
            if let finiteSeconds {
                currentTime = finiteSeconds
            }
            nowPlayingCoordinator.updateNowPlaying(
                metadata: nowPlayingMetadata,
                isPlaying: false,
                elapsedSeconds: currentTime,
                durationSeconds: duration,
                playbackRate: 0.0,
                forceUpdate: true
            )
        @unknown default:
            break
        }
    }

    package func teardownPlayerAndRemoteCommands() {
        itemStatusObservation?.invalidate()
        itemStatusObservation = nil
        timeControlObservation?.invalidate()
        timeControlObservation = nil
        currentPlayerItem = nil
        if let token = timeObserverToken {
            _player?.removeTimeObserver(token)
            timeObserverToken = nil
        }
        if let endObserver {
            NotificationCenter.default.removeObserver(endObserver)
            self.endObserver = nil
        }
        if let failObserver {
            NotificationCenter.default.removeObserver(failObserver)
            self.failObserver = nil
        }
        nowPlayingCoordinator.unregisterRemoteCommands()
        hasActivePlayerObservers = false
    }

    package func triggerPrefetchIfNeeded() {
        guard isAuthenticated,
              loopMode != .one,
              activePlaybackTask == nil,
              retrySleepTask == nil,
              loadingTrackId == nil,
              let capturedStore = cacheStore,
              let expectedAccount = activeAccountKey,
              currentTrack != nil else {
            return
        }
        if hasActivePlayerObservers {
            guard currentPlayerItem?.status == .readyToPlay, _player?.timeControlStatus == .playing else { return }
        }
        let remaining = duration - currentTime
        let shouldPrefetch = (committedSettings.playbackMode == .downloadFirst)
            || (remaining.isFinite && remaining > 0 && remaining <= 30)
        guard shouldPrefetch else { return }

        guard let next = PlaybackQueueResolver.peekPrefetchCandidate(
            currentTrack: currentTrack,
            libraryTracks: tracks,
            upNextQueue: upNextQueue,
            shuffle: shuffle,
            shuffleOrderIds: shuffleOrderIds,
            loopMode: loopMode,
            orderedTracks: orderedLibraryTracksCache,
            orderedIndexById: orderedIndexByIdCache
        ),
        next.id != prefetchedTrackId,
        next.id != prefetchingTrackId else {
            return
        }

        prefetchTask?.cancel()
        prefetchingTrackId = next.id
        let expectedAuthGen = authGeneration
        let expectedPlayGen = playbackGeneration
        let activeId = currentTrackId ?? ""
        let accountHash = Cloud189Protocol.accountBucketHash(for: expectedAccount)
        let cacheThreads = committedSettings.cacheThreads
        let cacheLimitBytes = committedSettings.cacheLimitBytes

        let spawned = Task { @MainActor [weak self] in
            guard let self else { return }
            await self.performPrefetchUpcomingTrack(
                next: next,
                activeId: activeId,
                expectedAuthGen: expectedAuthGen,
                expectedPlayGen: expectedPlayGen,
                expectedAccount: expectedAccount,
                accountHash: accountHash,
                capturedStore: capturedStore,
                cacheThreads: cacheThreads,
                cacheLimitBytes: cacheLimitBytes
            )
        }
        prefetchTask = spawned
    }

    private func performPrefetchUpcomingTrack(
        next: TrackSummary,
        activeId: String,
        expectedAuthGen: Int,
        expectedPlayGen: Int,
        expectedAccount: String,
        accountHash: String,
        capturedStore: CacheStore,
        cacheThreads: Int,
        cacheLimitBytes: UInt64
    ) async {
        defer {
            if self.prefetchingTrackId == next.id {
                self.prefetchingTrackId = nil
            }
        }
        var protectedIds: Set<String> = [activeId, next.id]
        if let cur = self.currentTrack {
            if let lrcId = cur.lyricsFileId?.trimmedNilIfEmpty {
                protectedIds.insert("lrc-\(lrcId)")
            }
            if let covId = cur.coverFileId?.trimmedNilIfEmpty {
                protectedIds.insert("cov-\(covId)")
            }
        }
        await capturedStore.setProtectedTrackIDs(protectedIds)
        if await capturedStore.peekCachedFile(trackId: next.id) != nil {
            guard !Task.isCancelled,
                  self.authGeneration == expectedAuthGen,
                  self.playbackGeneration == expectedPlayGen,
                  self.isAuthenticated,
                  self.activeAccountKey == expectedAccount,
                  self.cacheStore === capturedStore else {
                return
            }
            self.prefetchedTrackId = next.id
            return
        }
        guard !Task.isCancelled,
              self.authGeneration == expectedAuthGen,
              self.playbackGeneration == expectedPlayGen,
              self.isAuthenticated,
              self.activeAccountKey == expectedAccount,
              self.cacheStore === capturedStore else {
            return
        }
        do {
            var prefetchSucceeded = false
            if self.committedSettings.playbackMode == .streamCache,
               let streamServer = self.streamServer,
               next.sizeBytes >= MediaCacheSession.multiConnectionThresholdBytes {
                let remoteURL = try await self.cloudClient.resolveDownloadURL(fileId: next.id)
                guard !Task.isCancelled,
                      self.authGeneration == expectedAuthGen,
                      self.playbackGeneration == expectedPlayGen,
                      self.isAuthenticated,
                      self.activeAccountKey == expectedAccount,
                      self.cacheStore === capturedStore else {
                    return
                }
                let destURL = await capturedStore.cacheFileURL(trackId: next.id, originalFileName: next.name)
                let reg = StreamSourceRegistration(
                    accountHash: accountHash,
                    trackId: next.id,
                    remoteURL: remoteURL,
                    cacheDestinationURL: destURL,
                    expectedSize: next.sizeBytes,
                    fileName: next.name,
                    cacheLimitBytes: cacheLimitBytes,
                    cacheThreads: cacheThreads
                )
                let session = try await streamServer.obtainOrCreateSession(for: reg, cacheStore: capturedStore)
                prefetchSucceeded = await session.runNextTrackPrefetch()
                // A track that ends up fully cached plays from disk and never registers a source, so nothing
                // else would ever close this session and its file handle.
                await streamServer.releaseSharedSessionIfUnreferenced(
                    accountHash: accountHash,
                    trackId: next.id,
                    session: session
                )
                if !prefetchSucceeded {
                    prefetchSucceeded = await capturedStore.peekCachedFile(trackId: next.id) != nil
                }
            } else {
                _ = try await self.transferEngine.downloadTrackToCache(
                    track: next,
                    cacheStore: capturedStore,
                    parallelThreads: cacheThreads,
                    cacheLimitBytes: cacheLimitBytes,
                    kind: "prefetch",
                    accountHash: accountHash
                )
                prefetchSucceeded = true
            }
            guard prefetchSucceeded,
                  !Task.isCancelled,
                  self.authGeneration == expectedAuthGen,
                  self.playbackGeneration == expectedPlayGen,
                  self.isAuthenticated,
                  self.activeAccountKey == expectedAccount,
                  self.cacheStore === capturedStore else {
                return
            }
            self.prefetchedTrackId = next.id
        } catch {
            // Best-effort prefetch; errors do not interrupt active playback
        }
    }
}
