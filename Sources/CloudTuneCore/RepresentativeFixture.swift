import Foundation

#if DEBUG
public struct RepresentativeFixture: Codable, Equatable, Sendable {
    package struct QrLoginFixture: Codable, Equatable, Sendable {
        package var qrContent: String
        package var message: String
        package var host: String
    }

    package struct SettingsFixture: Codable, Equatable, Sendable {
        package var cacheLimitMb: UInt64
        package var downloadThreads: Int
        package var cacheThreads: Int
        package var playbackMode: PlaybackMode
        package var cacheUsageBytes: UInt64
        package var appearanceMode: AppearanceMode?
        package var dynamicColorEnabled: Bool?
    }

    package struct NowPlayingFixture: Codable, Equatable, Sendable {
        package var trackId: String
        package var title: String
        package var artist: String
        package var album: String
        package var isPlaying: Bool
        package var currentTimeSeconds: Double
        package var durationSeconds: Double
        package var shuffle: Bool
        package var loopMode: LoopMode
        package var statusMessage: String
        package var qualityBadge: String?
        package var lyricsLrc: String?

        package init(
            trackId: String,
            title: String,
            artist: String,
            album: String,
            isPlaying: Bool,
            currentTimeSeconds: Double,
            durationSeconds: Double,
            shuffle: Bool,
            loopMode: LoopMode,
            statusMessage: String,
            qualityBadge: String? = nil,
            lyricsLrc: String? = nil
        ) {
            self.trackId = trackId
            self.title = title
            self.artist = artist
            self.album = album
            self.isPlaying = isPlaying
            self.currentTimeSeconds = currentTimeSeconds
            self.durationSeconds = durationSeconds
            self.shuffle = shuffle
            self.loopMode = loopMode
            self.statusMessage = statusMessage
            self.qualityBadge = qualityBadge
            self.lyricsLrc = lyricsLrc
        }

        package init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            self.trackId = try c.decode(String.self, forKey: .trackId)
            self.title = try c.decode(String.self, forKey: .title)
            self.artist = try c.decode(String.self, forKey: .artist)
            self.album = try c.decode(String.self, forKey: .album)
            self.isPlaying = try c.decode(Bool.self, forKey: .isPlaying)
            self.currentTimeSeconds = try c.decode(Double.self, forKey: .currentTimeSeconds)
            self.durationSeconds = try c.decode(Double.self, forKey: .durationSeconds)
            self.shuffle = try c.decode(Bool.self, forKey: .shuffle)
            self.loopMode = try c.decode(LoopMode.self, forKey: .loopMode)
            self.statusMessage = try c.decode(String.self, forKey: .statusMessage)
            self.qualityBadge = (try c.decodeIfPresent(String.self, forKey: .qualityBadge))?.trimmedNilIfEmpty
            self.lyricsLrc = (try c.decodeIfPresent(String.self, forKey: .lyricsLrc))?.trimmedNilIfEmpty
        }
    }

    package struct ErrorBannerFixture: Codable, Equatable, Sendable {
        package var statusMessage: String
    }

    package var accountName: String
    package var currentFolder: FolderSelection
    package var settings: SettingsFixture
    package var qrLogin: QrLoginFixture
    package var breadcrumbs: [BreadcrumbItem]
    package var browser: FolderBrowsePayload
    package var libraryTracks: [TrackSummary]
    package var nowPlaying: NowPlayingFixture
    package var transferSnapshot: TransferSnapshotPayload
    package var errorBanner: ErrorBannerFixture

    public static func load(from url: URL) throws -> RepresentativeFixture {
        let data = try Data(contentsOf: url)
        return try JSONDecoder().decode(RepresentativeFixture.self, from: data)
    }
}
#endif
