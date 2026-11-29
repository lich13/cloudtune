#if os(macOS)
import AppKit
import AVKit
import CloudTuneCore
import SwiftUI

package enum MacMiniPlayerStyle: String, CaseIterable, Sendable {
    case artworkSquare
    case compactStrip
}

@MainActor
package func cloudTuneResolvedDisplayTitle(for viewModel: CloudTuneViewModel) -> String {
    if let rawMetaTitle = viewModel.nowPlayingMetadata?.title.trimmedNilIfEmpty {
        if rawMetaTitle == viewModel.currentTrack?.name,
           let explicitTrackTitle = viewModel.currentTrack?.title?.trimmedNilIfEmpty {
            return explicitTrackTitle
        }
        let cleaned = AudioMetadataReader.cleanedTrackTitle(fromFileName: rawMetaTitle)
        if !cleaned.isEmpty {
            return cleaned
        }
        return rawMetaTitle
    }
    if let track = viewModel.currentTrack {
        return track.displayTitle
    }
    return "尚未选择曲目"
}

@MainActor
package func cloudTuneResolvedSubtitle(for viewModel: CloudTuneViewModel) -> String {
    let track = viewModel.currentTrack
    let artist = viewModel.nowPlayingMetadata?.artist?.trimmedNilIfEmpty ?? track?.displayArtist
    let album = viewModel.nowPlayingMetadata?.album?.trimmedNilIfEmpty ?? track?.displayAlbum
    return [artist, album]
        .compactMap { $0?.trimmedNilIfEmpty }
        .joined(separator: " · ")
}

private struct MiniTimelineClockLabel: View {
    let timeline: PlaybackTimeline
    let palette: CloudTunePalette

    var body: some View {
        Text("\(CloudTuneFormatters.formatClock(timeline.currentTime)) / \(CloudTuneFormatters.formatClock(timeline.duration))")
            .font(.system(size: 11, weight: .medium).monospacedDigit())
            .foregroundStyle(palette.inkTertiary)
            .lineLimit(1)
    }
}

private struct MiniTimelineScrubberStrip: View {
    let timeline: PlaybackTimeline
    let palette: CloudTunePalette
    let onSeek: @MainActor (Double) async -> Void

    @State private var previewSeconds: Double?

    var body: some View {
        InteractiveScrubSlider(
            value: previewSeconds ?? timeline.currentTime,
            total: timeline.duration,
            palette: palette,
            touchHeight: 20,
            onPreviewChange: { previewSeconds = $0 },
            onSeek: { target in
                previewSeconds = target
                Task { @MainActor in
                    await onSeek(target)
                    previewSeconds = nil
                }
            }
        )
    }
}

package struct MacMiniPlayerView: View {
    package static let artworkSquareSize = CGSize(width: 300, height: 300)
    package static let compactCollapsedSize = CGSize(width: 380, height: 96)
    package static let compactExpandedSize = CGSize(width: 380, height: 440)

    @Bindable package var viewModel: CloudTuneViewModel
    package let onExpandMainWindow: () -> Void
    package let onPreferredSizeChange: ((CGSize) -> Void)?
    private let alwaysShowOverlayControls: Bool

    @Environment(\.colorScheme) private var colorScheme
    @State private var style: MacMiniPlayerStyle
    @State private var isDrawerExpanded: Bool
    @State private var drawerTab: InspectorTab
    @State private var isHoveringSquare: Bool = false

    package init(
        viewModel: CloudTuneViewModel,
        initialStyle: MacMiniPlayerStyle = .artworkSquare,
        initialDrawerExpanded: Bool = false,
        initialDrawerTab: InspectorTab = .lyrics,
        alwaysShowOverlayControls: Bool = false,
        onExpandMainWindow: @escaping () -> Void = {},
        onPreferredSizeChange: ((CGSize) -> Void)? = nil
    ) {
        self.viewModel = viewModel
        self.alwaysShowOverlayControls = alwaysShowOverlayControls
        self.onExpandMainWindow = onExpandMainWindow
        self.onPreferredSizeChange = onPreferredSizeChange
        _style = State(initialValue: initialStyle)
        _isDrawerExpanded = State(initialValue: initialDrawerExpanded)
        _drawerTab = State(initialValue: initialDrawerTab)
    }

    private var isDark: Bool {
        switch viewModel.appearancePreference {
        case .light: return false
        case .dark: return true
        case .system: return colorScheme == .dark
        }
    }

    package var preferredSize: CGSize {
        switch style {
        case .artworkSquare:
            return Self.artworkSquareSize
        case .compactStrip:
            return isDrawerExpanded ? Self.compactExpandedSize : Self.compactCollapsedSize
        }
    }

    package var body: some View {
        let palette = CloudTunePalette(isDark: isDark)
        Group {
            switch style {
            case .artworkSquare:
                artworkSquareStage(palette: palette)
            case .compactStrip:
                compactStripStage(palette: palette)
            }
        }
        .preferredColorScheme(viewModel.appearancePreference.preferredColorScheme)
        .onAppear {
            onPreferredSizeChange?(preferredSize)
        }
        .onChange(of: style) { _, _ in
            onPreferredSizeChange?(preferredSize)
        }
        .onChange(of: isDrawerExpanded) { _, _ in
            onPreferredSizeChange?(preferredSize)
        }
    }

    @ViewBuilder
    private func artworkSquareStage(palette: CloudTunePalette) -> some View {
        let track = viewModel.currentTrack
        let title = cloudTuneResolvedDisplayTitle(for: viewModel)
        let subtitle = cloudTuneResolvedSubtitle(for: viewModel)
        let showControls = alwaysShowOverlayControls || isHoveringSquare || !viewModel.isPlaying
        let outerShape = RoundedRectangle(cornerRadius: 16, style: .continuous)

        ZStack {
            ArtworkView(
                artworkData: viewModel.nowPlayingMetadata?.artworkData,
                seedText: title,
                size: 300,
                cornerRadius: 16,
                palette: palette
            )

            VStack(spacing: 0) {
                HStack(spacing: 6) {
                    squareFloatingIconButton(
                        systemImage: viewModel.isMiniPlayerPinnedOnTop ? "pin.fill" : "pin",
                        accessibilityTitle: viewModel.isMiniPlayerPinnedOnTop ? "取消置顶" : "置顶迷你播放器",
                        isActive: viewModel.isMiniPlayerPinnedOnTop,
                        palette: palette
                    ) {
                        viewModel.isMiniPlayerPinnedOnTop.toggle()
                    }

                    squareFloatingIconButton(
                        systemImage: "rectangle.compress.vertical",
                        accessibilityTitle: "切换到紧凑控制条",
                        palette: palette
                    ) {
                        withAnimation(.spring(response: 0.28, dampingFraction: 0.84)) {
                            style = .compactStrip
                        }
                    }

                    Spacer(minLength: 4)

                    QualitySpecBadge(
                        qualityBadge: viewModel.nowPlayingMetadata?.qualityBadge,
                        track: track,
                        palette: palette
                    )

                    squareFloatingIconButton(
                        systemImage: "pip.exit",
                        accessibilityTitle: "展开回主窗口",
                        palette: palette,
                        action: onExpandMainWindow
                    )
                }
                .padding(10)

                Spacer(minLength: 8)

                VStack(spacing: 6) {
                    VStack(spacing: 2) {
                        Text(title)
                            .font(.system(size: 13.5, weight: .bold))
                            .foregroundStyle(palette.inkPrimary)
                            .lineLimit(1)
                            .truncationMode(.tail)
                        Text(subtitle.isEmpty ? "CloudTune 迷你播放器" : subtitle)
                            .font(.system(size: 11.5, weight: .medium))
                            .foregroundStyle(palette.inkSecondary)
                            .lineLimit(1)
                            .truncationMode(.tail)
                    }

                    NowPlayingScrubberView(
                        timeline: viewModel.timeline,
                        palette: palette,
                        layout: .macHorizontal
                    ) { target in
                        await viewModel.seekPlayback(to: target)
                    }

                    HStack(spacing: 14) {
                        miniIconButton(
                            systemImage: "shuffle",
                            accessibilityTitle: "随机播放",
                            isActive: viewModel.shuffle,
                            size: 26,
                            palette: palette
                        ) {
                            viewModel.toggleShuffle()
                        }

                        miniIconButton(
                            systemImage: "backward.fill",
                            accessibilityTitle: "上一首",
                            isDisabled: !viewModel.canSkipPrevious,
                            size: 28,
                            palette: palette
                        ) {
                            Task { await viewModel.playAdjacent(direction: -1) }
                        }

                        Button {
                            Task { await viewModel.togglePlayback() }
                        } label: {
                            Image(systemName: viewModel.isPlaying ? "pause.fill" : "play.fill")
                                .font(.system(size: 13.5, weight: .bold))
                                .foregroundStyle(palette.primaryForeground)
                                .frame(width: 34, height: 34)
                                .background(Circle().fill(palette.accent))
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: Color.white.opacity(0.10), cornerRadius: 17))
                        .accessibilityLabel(viewModel.isPlaying ? "暂停" : "播放")

                        miniIconButton(
                            systemImage: "forward.fill",
                            accessibilityTitle: "下一首",
                            isDisabled: !viewModel.canSkipNext,
                            size: 28,
                            palette: palette
                        ) {
                            Task { await viewModel.playAdjacent(direction: 1) }
                        }

                        miniIconButton(
                            systemImage: viewModel.isMuted ? "speaker.slash.fill" : "speaker.wave.2.fill",
                            accessibilityTitle: viewModel.isMuted ? "取消静音" : "静音",
                            isActive: viewModel.isMuted,
                            size: 26,
                            palette: palette
                        ) {
                            viewModel.toggleMute()
                        }
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
                .background(
                    RoundedRectangle(cornerRadius: 13, style: .continuous)
                        .fill(.ultraThinMaterial)
                )
                .background(
                    RoundedRectangle(cornerRadius: 13, style: .continuous)
                        .fill(palette.surfacePrimary.opacity(palette.isDark ? 0.84 : 0.88))
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 13, style: .continuous)
                        .strokeBorder(palette.cardBorder, lineWidth: 1)
                )
                .padding(10)
            }
            .opacity(showControls ? 1.0 : 0.0)
            .allowsHitTesting(showControls)
            .animation(.easeInOut(duration: 0.18), value: showControls)
        }
        .frame(width: 300, height: 300)
        .clipShape(outerShape)
        .overlay(outerShape.strokeBorder(palette.cardBorder, lineWidth: 1))
        .onHover { hovering in
            isHoveringSquare = hovering
        }
    }

    @ViewBuilder
    private func compactStripStage(palette: CloudTunePalette) -> some View {
        let track = viewModel.currentTrack
        let title = cloudTuneResolvedDisplayTitle(for: viewModel)
        let subtitle = cloudTuneResolvedSubtitle(for: viewModel)
        let outerShape = RoundedRectangle(cornerRadius: 16, style: .continuous)

        VStack(spacing: 0) {
            VStack(spacing: 3) {
                HStack(spacing: 10) {
                    ArtworkView(
                        artworkData: viewModel.nowPlayingMetadata?.artworkData,
                        seedText: title,
                        size: 56,
                        cornerRadius: 10,
                        palette: palette
                    )

                    VStack(alignment: .leading, spacing: 5) {
                        HStack(spacing: 4) {
                            Text(title)
                                .font(.system(size: 13, weight: .bold))
                                .foregroundStyle(palette.inkPrimary)
                                .lineLimit(1)
                                .truncationMode(.tail)
                                .frame(maxWidth: .infinity, alignment: .leading)

                            miniIconButton(
                                systemImage: viewModel.isMiniPlayerPinnedOnTop ? "pin.fill" : "pin",
                                accessibilityTitle: viewModel.isMiniPlayerPinnedOnTop ? "取消置顶" : "置顶窗口",
                                isActive: viewModel.isMiniPlayerPinnedOnTop,
                                size: 24,
                                palette: palette
                            ) {
                                viewModel.isMiniPlayerPinnedOnTop.toggle()
                            }

                            miniIconButton(
                                systemImage: "square.inset.filled",
                                accessibilityTitle: "切换到纯封面方形模式",
                                size: 24,
                                palette: palette
                            ) {
                                withAnimation(.spring(response: 0.28, dampingFraction: 0.84)) {
                                    style = .artworkSquare
                                }
                            }

                            miniIconButton(
                                systemImage: "pip.exit",
                                accessibilityTitle: "返回主窗口",
                                size: 24,
                                palette: palette,
                                action: onExpandMainWindow
                            )
                        }

                        HStack(spacing: 5) {
                            if viewModel.nowPlayingMetadata?.qualityBadge?.trimmedNilIfEmpty != nil || track?.isLosslessAudio == true {
                                QualitySpecBadge(
                                    qualityBadge: viewModel.nowPlayingMetadata?.qualityBadge,
                                    track: track,
                                    palette: palette
                                )
                                .fixedSize(horizontal: true, vertical: false)
                            } else {
                                Text(subtitle.isEmpty ? "CloudTune" : subtitle)
                                    .font(.system(size: 11.5))
                                    .foregroundStyle(palette.inkSecondary)
                                    .lineLimit(1)
                            }

                            Spacer(minLength: 4)

                            HStack(spacing: 4) {
                                miniIconButton(
                                    systemImage: "backward.fill",
                                    accessibilityTitle: "上一首",
                                    isDisabled: !viewModel.canSkipPrevious,
                                    size: 24,
                                    palette: palette
                                ) {
                                    Task { await viewModel.playAdjacent(direction: -1) }
                                }

                                Button {
                                    Task { await viewModel.togglePlayback() }
                                } label: {
                                    Image(systemName: viewModel.isPlaying ? "pause.fill" : "play.fill")
                                        .font(.system(size: 12, weight: .bold))
                                        .foregroundStyle(palette.primaryForeground)
                                        .frame(width: 28, height: 28)
                                        .background(Circle().fill(palette.accent))
                                        .contentShape(Rectangle())
                                }
                                .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: Color.white.opacity(0.10), cornerRadius: 14))
                                .accessibilityLabel(viewModel.isPlaying ? "暂停" : "播放")

                                miniIconButton(
                                    systemImage: "forward.fill",
                                    accessibilityTitle: "下一首",
                                    isDisabled: !viewModel.canSkipNext,
                                    size: 24,
                                    palette: palette
                                ) {
                                    Task { await viewModel.playAdjacent(direction: 1) }
                                }

                                miniIconButton(
                                    systemImage: viewModel.isMuted ? "speaker.slash.fill" : "speaker.wave.2.fill",
                                    accessibilityTitle: viewModel.isMuted ? "取消静音" : "静音",
                                    isActive: viewModel.isMuted,
                                    size: 24,
                                    palette: palette
                                ) {
                                    viewModel.toggleMute()
                                }

                                miniIconButton(
                                    systemImage: "quote.bubble",
                                    accessibilityTitle: isDrawerExpanded ? "收起抽屉" : "展开歌词与待播抽屉",
                                    isActive: isDrawerExpanded,
                                    size: 24,
                                    palette: palette
                                ) {
                                    withAnimation(.spring(response: 0.28, dampingFraction: 0.84)) {
                                        isDrawerExpanded.toggle()
                                    }
                                }
                            }
                            .fixedSize(horizontal: true, vertical: false)
                        }
                    }
                    .frame(minWidth: 0, maxWidth: .infinity)
                }

                MiniTimelineScrubberStrip(
                    timeline: viewModel.timeline,
                    palette: palette
                ) { target in
                    await viewModel.seekPlayback(to: target)
                }
            }
            .padding(.horizontal, 12)
            .padding(.top, 9)
            .padding(.bottom, 5)
            .frame(height: 96)

            if isDrawerExpanded {
                Divider().overlay(palette.separator)

                HStack(spacing: 6) {
                    ForEach([InspectorTab.lyrics, .queue]) { tab in
                        let selected = drawerTab == tab
                        Button {
                            drawerTab = tab
                        } label: {
                            HStack(spacing: 4) {
                                Image(systemName: tab == .lyrics ? "quote.bubble" : "list.bullet")
                                    .font(.system(size: 11, weight: .semibold))
                                Text(tab == .lyrics ? "同步歌词" : "待播 (\(viewModel.upcomingTracks.count))")
                                    .font(.system(size: 11.5, weight: .semibold).monospacedDigit())
                            }
                            .foregroundStyle(selected ? palette.accent : palette.inkSecondary)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 4)
                            .background(
                                Capsule()
                                    .fill(selected ? palette.accentSoft : palette.surfaceSecondary)
                            )
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 12))
                    }

                    Spacer(minLength: 4)

                    MiniTimelineClockLabel(timeline: viewModel.timeline, palette: palette)
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(palette.surfacePrimary)

                Divider().overlay(palette.separator)

                Group {
                    switch drawerTab {
                    case .lyrics:
                        SyncedLyricsView(
                            timeline: viewModel.timeline,
                            document: viewModel.lyricsDocument,
                            isLoading: viewModel.isLoadingLyrics,
                            palette: palette,
                            isImmersiveLightOnDark: false,
                            fontScale: 0.80
                        ) { target in
                            await viewModel.seekPlayback(to: target)
                        }
                    case .queue:
                        compactQueueDrawerList(palette: palette)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(palette.canvasBackground)
            }
        }
        .frame(width: 380, height: isDrawerExpanded ? 440 : 96)
        .background(palette.surfacePrimary)
        .clipShape(outerShape)
        .overlay(outerShape.strokeBorder(palette.cardBorder, lineWidth: 1))
    }

    @ViewBuilder
    private func compactQueueDrawerList(palette: CloudTunePalette) -> some View {
        let upcoming = viewModel.upcomingTracks
        if upcoming.isEmpty {
            VStack(spacing: 8) {
                Image(systemName: "music.note.list")
                    .font(.system(size: 22, weight: .light))
                    .foregroundStyle(palette.inkTertiary)
                Text("待播队列为空")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(palette.inkSecondary)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
            ScrollView {
                LazyVStack(spacing: 5) {
                    ForEach(upcoming) { item in
                        let isManual = viewModel.isManualUpNext(trackId: item.id)
                        HStack(spacing: 8) {
                            Button {
                                Task { await viewModel.playFromUpcomingQueue(item) }
                            } label: {
                                HStack(spacing: 8) {
                                    ArtworkView(
                                        artworkData: nil,
                                        seedText: item.displayTitle,
                                        size: 28,
                                        cornerRadius: 6,
                                        palette: palette
                                    )
                                    VStack(alignment: .leading, spacing: 1.5) {
                                        Text(item.displayTitle)
                                            .font(.system(size: 12.5, weight: .medium))
                                            .foregroundStyle(palette.inkPrimary)
                                            .lineLimit(1)
                                        Text(isManual ? "插播 · \(item.displayAlbum)" : item.displayAlbum)
                                            .font(.system(size: 11))
                                            .foregroundStyle(isManual ? palette.accent : palette.inkTertiary)
                                            .lineLimit(1)
                                    }
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                }
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 7))

                            if isManual {
                                miniIconButton(
                                    systemImage: "xmark",
                                    accessibilityTitle: "移除待播",
                                    size: 22,
                                    palette: palette
                                ) {
                                    viewModel.removeFromQueue(trackId: item.id)
                                }
                            }
                        }
                        .padding(.horizontal, 8)
                        .padding(.vertical, 5)
                        .background(
                            RoundedRectangle(cornerRadius: 8, style: .continuous)
                                .fill(palette.surfacePrimary)
                        )
                    }
                }
                .padding(10)
            }
        }
    }

    @ViewBuilder
    private func squareFloatingIconButton(
        systemImage: String,
        accessibilityTitle: String,
        isActive: Bool = false,
        palette: CloudTunePalette,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            Image(systemName: systemImage)
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(isActive ? palette.accent : palette.inkPrimary)
                .frame(width: 28, height: 28)
                .background(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .fill(palette.surfacePrimary.opacity(palette.isDark ? 0.80 : 0.86))
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .strokeBorder(isActive ? palette.accent.opacity(0.45) : palette.cardBorder, lineWidth: 0.75)
                )
                .contentShape(Rectangle())
        }
        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 8))
        .help(accessibilityTitle)
        .accessibilityLabel(accessibilityTitle)
    }

    @ViewBuilder
    private func miniIconButton(
        systemImage: String,
        accessibilityTitle: String,
        isActive: Bool = false,
        isDisabled: Bool = false,
        size: CGFloat = 26,
        palette: CloudTunePalette,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            Image(systemName: systemImage)
                .font(.system(size: 12, weight: isActive ? .bold : .medium))
                .foregroundStyle(isActive ? palette.accent : palette.inkSecondary)
                .frame(width: size, height: size)
                .background(
                    RoundedRectangle(cornerRadius: 6, style: .continuous)
                        .fill(isActive ? palette.accentSoft : Color.clear)
                )
                .contentShape(Rectangle())
        }
        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 6))
        .disabled(isDisabled)
        .opacity(isDisabled ? 0.40 : 1.0)
        .help(accessibilityTitle)
        .accessibilityLabel(accessibilityTitle)
    }
}

package struct MacMenuBarPopoverView: View {
    @Bindable package var viewModel: CloudTuneViewModel
    package let onToggleMiniPlayer: () -> Void
    package let onOpenFullScreenPlayer: () -> Void
    package let onShowMainWindow: () -> Void
    package let onShowPreferences: () -> Void
    package let onQuitApp: () -> Void

    @Environment(\.colorScheme) private var colorScheme

    package init(
        viewModel: CloudTuneViewModel,
        onToggleMiniPlayer: @escaping () -> Void = {},
        onOpenFullScreenPlayer: @escaping () -> Void = {},
        onShowMainWindow: @escaping () -> Void = {},
        onShowPreferences: @escaping () -> Void = {},
        onQuitApp: @escaping () -> Void = {}
    ) {
        self.viewModel = viewModel
        self.onToggleMiniPlayer = onToggleMiniPlayer
        self.onOpenFullScreenPlayer = onOpenFullScreenPlayer
        self.onShowMainWindow = onShowMainWindow
        self.onShowPreferences = onShowPreferences
        self.onQuitApp = onQuitApp
    }

    private var isDark: Bool {
        switch viewModel.appearancePreference {
        case .light: return false
        case .dark: return true
        case .system: return colorScheme == .dark
        }
    }

    package var body: some View {
        let palette = CloudTunePalette(isDark: isDark)
        let track = viewModel.currentTrack
        let title = cloudTuneResolvedDisplayTitle(for: viewModel)
        let subtitle = cloudTuneResolvedSubtitle(for: viewModel)

        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 10) {
                ArtworkView(
                    artworkData: viewModel.nowPlayingMetadata?.artworkData,
                    seedText: title,
                    size: 48,
                    cornerRadius: 10,
                    palette: palette
                )

                VStack(alignment: .leading, spacing: 3) {
                    Text(title)
                        .font(.system(size: 13, weight: .bold))
                        .foregroundStyle(palette.inkPrimary)
                        .lineLimit(1)
                        .truncationMode(.tail)

                    Text(subtitle.isEmpty ? (viewModel.isAuthenticated ? "就绪 · 点击播放开始收听" : "尚未登录天翼云盘") : subtitle)
                        .font(.system(size: 11.5))
                        .foregroundStyle(palette.inkSecondary)
                        .lineLimit(1)
                        .truncationMode(.tail)

                    QualitySpecBadge(
                        qualityBadge: viewModel.nowPlayingMetadata?.qualityBadge,
                        track: track,
                        palette: palette
                    )
                }
                .frame(minWidth: 0, maxWidth: .infinity, alignment: .leading)
            }

            NowPlayingScrubberView(
                timeline: viewModel.timeline,
                palette: palette,
                layout: .macHorizontal
            ) { target in
                await viewModel.seekPlayback(to: target)
            }

            HStack(spacing: 14) {
                popoverControlButton(
                    systemImage: "shuffle",
                    help: "随机播放 (⌥⌘S)",
                    isActive: viewModel.shuffle,
                    isDisabled: !viewModel.isAuthenticated,
                    palette: palette
                ) {
                    viewModel.toggleShuffle()
                }

                popoverControlButton(
                    systemImage: "backward.fill",
                    help: "上一首",
                    isDisabled: !viewModel.isAuthenticated || !viewModel.canSkipPrevious,
                    palette: palette
                ) {
                    Task { await viewModel.playAdjacent(direction: -1) }
                }

                Button {
                    Task { await viewModel.togglePlayback() }
                } label: {
                    Image(systemName: viewModel.isPlaying ? "pause.fill" : "play.fill")
                        .font(.system(size: 13.5, weight: .bold))
                        .foregroundStyle(palette.primaryForeground)
                        .frame(width: 34, height: 34)
                        .background(Circle().fill(palette.accent))
                        .contentShape(Rectangle())
                }
                .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: Color.white.opacity(0.10), cornerRadius: 17))
                .disabled(!viewModel.isAuthenticated)
                .opacity(viewModel.isAuthenticated ? 1.0 : 0.45)
                .help(viewModel.isPlaying ? "暂停" : "播放")

                popoverControlButton(
                    systemImage: "forward.fill",
                    help: "下一首",
                    isDisabled: !viewModel.isAuthenticated || !viewModel.canSkipNext,
                    palette: palette
                ) {
                    Task { await viewModel.playAdjacent(direction: 1) }
                }

                popoverControlButton(
                    systemImage: viewModel.loopMode == .one ? "repeat.1" : "repeat",
                    help: "循环模式 (⌥⌘R)",
                    isActive: viewModel.loopMode != .off,
                    isDisabled: !viewModel.isAuthenticated,
                    palette: palette
                ) {
                    viewModel.cycleLoopMode()
                }
            }
            .frame(maxWidth: .infinity)

            HStack(spacing: 8) {
                popoverControlButton(
                    systemImage: viewModel.isMuted ? "speaker.slash.fill" : "speaker.wave.2.fill",
                    help: viewModel.isMuted ? "取消静音" : "静音",
                    isActive: viewModel.isMuted,
                    palette: palette
                ) {
                    viewModel.toggleMute()
                }

                Slider(
                    value: Binding(
                        get: { viewModel.volume },
                        set: { viewModel.setVolume($0) }
                    ),
                    in: 0.0...1.0
                )
                .tint(palette.accent)

                AirPlayRoutePicker()
                    .frame(width: 24, height: 24)
            }

            Divider().overlay(palette.separator)

            HStack(spacing: 4) {
                popoverFooterItem(
                    title: "迷你窗",
                    systemImage: "pip.enter",
                    help: "迷你播放器 (⇧⌘M)",
                    isActive: viewModel.isShowingMiniPlayer,
                    palette: palette,
                    action: onToggleMiniPlayer
                )
                popoverFooterItem(
                    title: "全屏",
                    systemImage: "arrow.up.left.and.arrow.down.right",
                    help: "沉浸式全屏播放 (⇧⌘F)",
                    isActive: viewModel.isShowingFullScreenPlayer,
                    palette: palette,
                    action: onOpenFullScreenPlayer
                )
                popoverFooterItem(
                    title: "主窗口",
                    systemImage: "macwindow",
                    help: "打开主窗口 (⌘0)",
                    palette: palette,
                    action: onShowMainWindow
                )
                popoverFooterItem(
                    title: "设置",
                    systemImage: "gearshape",
                    help: "偏好设置 (⌘,)",
                    palette: palette,
                    action: onShowPreferences
                )
                popoverFooterItem(
                    title: "退出",
                    systemImage: "power",
                    help: "退出 CloudTune (⌘Q)",
                    palette: palette,
                    action: onQuitApp
                )
            }
        }
        .padding(12)
        .frame(width: 316)
        .background(palette.surfacePrimary)
        .preferredColorScheme(viewModel.appearancePreference.preferredColorScheme)
    }

    @ViewBuilder
    private func popoverControlButton(
        systemImage: String,
        help: String,
        isActive: Bool = false,
        isDisabled: Bool = false,
        palette: CloudTunePalette,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            Image(systemName: systemImage)
                .font(.system(size: 12.5, weight: isActive ? .bold : .medium))
                .foregroundStyle(isActive ? palette.accent : palette.inkSecondary)
                .frame(width: 26, height: 26)
                .background(
                    RoundedRectangle(cornerRadius: 6, style: .continuous)
                        .fill(isActive ? palette.accentSoft : Color.clear)
                )
                .contentShape(Rectangle())
        }
        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 6))
        .disabled(isDisabled)
        .opacity(isDisabled ? 0.40 : 1.0)
        .help(help)
        .accessibilityLabel(help)
    }

    @ViewBuilder
    private func popoverFooterItem(
        title: String,
        systemImage: String,
        help: String,
        isActive: Bool = false,
        palette: CloudTunePalette,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            VStack(spacing: 2) {
                Image(systemName: systemImage)
                    .font(.system(size: 11.5, weight: .semibold))
                Text(title)
                    .font(.system(size: 10.5, weight: .medium))
                    .lineLimit(1)
            }
            .foregroundStyle(isActive ? palette.accent : palette.inkSecondary)
            .frame(maxWidth: .infinity)
            .padding(.vertical, 4)
            .background(
                RoundedRectangle(cornerRadius: 7, style: .continuous)
                    .fill(isActive ? palette.accentSoft : Color.clear)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 7))
        .help(help)
        .accessibilityLabel(help)
    }
}

package enum MacMenuBarIconFactory {
    package static func makeStatusBarTemplateImage(isPlaying: Bool) -> NSImage {
        let img = NSImage(size: NSSize(width: 18, height: 18), flipped: false) { rect in
            let unit = min(rect.width, rect.height) / 18.0
            let emblemCenter: CGPoint
            let emblemScale: CGFloat
            if isPlaying {
                emblemCenter = CGPoint(x: rect.minX + 7.45 * unit, y: rect.minY + 8.05 * unit)
                emblemScale = (12.5 * unit) / 439.0
            } else {
                emblemCenter = CGPoint(x: rect.minX + 9.0 * unit, y: rect.minY + 9.0 * unit)
                emblemScale = (14.4 * unit) / 439.0
            }

            let emblemPath = buildCloudDoubleNoteBezierPath(center: emblemCenter, scale: emblemScale)
            NSColor.black.setFill()
            emblemPath.fill()

            if isPlaying {
                let waveCenter = NSPoint(x: rect.minX + 12.55 * unit, y: rect.minY + 13.15 * unit)
                let wavePath = NSBezierPath()
                wavePath.lineCapStyle = .round
                wavePath.lineWidth = 1.12 * unit
                wavePath.appendArc(
                    withCenter: waveCenter,
                    radius: 2.40 * unit,
                    startAngle: -8,
                    endAngle: 64,
                    clockwise: false
                )
                let outerWave = NSBezierPath()
                outerWave.lineCapStyle = .round
                outerWave.lineWidth = 1.12 * unit
                outerWave.appendArc(
                    withCenter: waveCenter,
                    radius: 4.05 * unit,
                    startAngle: -6,
                    endAngle: 62,
                    clockwise: false
                )
                NSColor.black.setStroke()
                wavePath.stroke()
                outerWave.stroke()
            }
            return true
        }
        img.isTemplate = true
        return img
    }

    private static func buildCloudDoubleNoteBezierPath(center: CGPoint, scale: CGFloat) -> NSBezierPath {
        let bezier = NSBezierPath()
        func mapPt(_ x: Double, _ y: Double) -> NSPoint {
            NSPoint(
                x: center.x + CGFloat(x - 504.0) * scale,
                y: center.y + CGFloat(505.5 - y) * scale
            )
        }
        func moveTo(_ x: Double, _ y: Double) {
            bezier.move(to: mapPt(x, y))
        }
        func lineTo(_ x: Double, _ y: Double) {
            bezier.line(to: mapPt(x, y))
        }
        func cubicTo(_ c1x: Double, _ c1y: Double, _ c2x: Double, _ c2y: Double, _ x: Double, _ y: Double) {
            bezier.curve(to: mapPt(x, y), controlPoint1: mapPt(c1x, c1y), controlPoint2: mapPt(c2x, c2y))
        }
        func appendEllipticalArc(
            cx: Double,
            cy: Double,
            rx: Double,
            ry: Double,
            phi: Double = 0.0,
            startAngle: Double,
            sweepAngle: Double
        ) {
            let segments = max(1, Int(ceil(abs(sweepAngle) / (.pi / 2.0))))
            let step = sweepAngle / Double(segments)
            let k = (4.0 / 3.0) * tan(step / 4.0)
            let cp = cos(phi), sp = sin(phi)
            func pt(_ t: Double) -> (Double, Double) {
                let ct = cos(t), st = sin(t)
                return (cx + rx * cp * ct - ry * sp * st, cy + rx * sp * ct + ry * cp * st)
            }
            func deriv(_ t: Double) -> (Double, Double) {
                let ct = cos(t), st = sin(t)
                return (-rx * cp * st - ry * sp * ct, -rx * sp * st + ry * cp * ct)
            }
            for i in 0..<segments {
                let a = startAngle + Double(i) * step
                let b = a + step
                let p0 = pt(a), d0 = deriv(a)
                let p1 = pt(b), d1 = deriv(b)
                cubicTo(p0.0 + k * d0.0, p0.1 + k * d0.1, p1.0 - k * d1.0, p1.1 - k * d1.1, p1.0, p1.1)
            }
        }
        func appendRoundedCorner(
            from prev: (Double, Double),
            corner: (Double, Double),
            toward next: (Double, Double),
            radius: Double
        ) {
            let v1x = prev.0 - corner.0, v1y = prev.1 - corner.1
            let v2x = next.0 - corner.0, v2y = next.1 - corner.1
            let len1 = hypot(v1x, v1y), len2 = hypot(v2x, v2y)
            let u1x = v1x / len1, u1y = v1y / len1
            let u2x = v2x / len2, u2y = v2y / len2
            let dotVal = max(-1.0, min(1.0, u1x * u2x + u1y * u2y))
            let halfAngle = acos(dotVal) * 0.5
            let tanDist = radius / tan(halfAngle)
            let t1x = corner.0 + tanDist * u1x, t1y = corner.1 + tanDist * u1y
            let t2x = corner.0 + tanDist * u2x, t2y = corner.1 + tanDist * u2y
            let bx = u1x + u2x, by = u1y + u2y
            let blen = hypot(bx, by)
            let centerDist = radius / sin(halfAngle)
            let cx = corner.0 + centerDist * (bx / blen)
            let cy = corner.1 + centerDist * (by / blen)
            let a1 = atan2(t1y - cy, t1x - cx)
            let a2 = atan2(t2y - cy, t2x - cx)
            let sweep = atan2(sin(a2 - a1), cos(a2 - a1))
            lineTo(t1x, t1y)
            appendEllipticalArc(cx: cx, cy: cy, rx: radius, ry: radius, startAngle: a1, sweepAngle: sweep)
        }

        let c1 = (x: 350.0, y: 522.0, r: 64.0)
        let c2 = (x: 436.0, y: 476.0, r: 86.0)
        let stem1L = 518.0, stem1R = 564.0
        let stem2L = 676.0, stem2R = 722.0
        let floorY = 586.0
        let floorFilletR = 20.0

        let dx12 = c2.x - c1.x, dy12 = c2.y - c1.y
        let d12 = hypot(dx12, dy12)
        let a12 = (c1.r * c1.r - c2.r * c2.r + d12 * d12) / (2.0 * d12)
        let h12 = sqrt(c1.r * c1.r - a12 * a12)
        let p0x = c1.x + (a12 / d12) * dx12, p0y = c1.y + (a12 / d12) * dy12
        let interX = p0x + h12 * (dy12 / d12)
        let interY = p0y - h12 * (dx12 / d12)

        var c1End = atan2(interY - c1.y, interX - c1.x)
        if c1End < .pi / 2.0 { c1End += 2.0 * .pi }
        let c1Sweep = c1End - (.pi / 2.0)

        let shoulderR = 24.0
        let sfx = stem1L - shoulderR
        let sfDy = sqrt((c2.r + shoulderR) * (c2.r + shoulderR) - (sfx - c2.x) * (sfx - c2.x))
        let sfy = c2.y - sfDy

        var c2Start = atan2(interY - c2.y, interX - c2.x)
        if c2Start < 0 { c2Start += 2.0 * .pi }
        var c2End = atan2(sfy - c2.y, sfx - c2.x)
        if c2End < c2Start { c2End += 2.0 * .pi }
        let c2Sweep = c2End - c2Start
        let sfStart = atan2(c2.y - sfy, c2.x - sfx)

        moveTo(stem1L - floorFilletR, floorY)
        lineTo(c1.x, floorY)
        appendEllipticalArc(cx: c1.x, cy: c1.y, rx: c1.r, ry: c1.r, startAngle: .pi / 2.0, sweepAngle: c1Sweep)
        appendEllipticalArc(cx: c2.x, cy: c2.y, rx: c2.r, ry: c2.r, startAngle: c2Start, sweepAngle: c2Sweep)
        appendEllipticalArc(cx: sfx, cy: sfy, rx: shoulderR, ry: shoulderR, startAngle: sfStart, sweepAngle: -sfStart)

        let beamTopL = (stem1L, 322.0)
        let beamTopR = (stem2R, 286.0)
        let beamSlope = (beamTopR.1 - beamTopL.1) / (beamTopR.0 - beamTopL.0)
        let beamThickness = 58.0
        let beamInnerL = (stem1R, beamTopL.1 + beamSlope * (stem1R - beamTopL.0) + beamThickness)
        let beamInnerR = (stem2L, beamTopL.1 + beamSlope * (stem2L - beamTopL.0) + beamThickness)

        appendRoundedCorner(from: (stem1L, sfy), corner: beamTopL, toward: beamTopR, radius: 22.0)
        appendRoundedCorner(from: beamTopL, corner: beamTopR, toward: (stem2R, 636.0), radius: 22.0)

        let rx = 60.0, ry = 43.0, phi = -20.0 * .pi / 180.0
        let cp = cos(phi), sp = sin(phi)
        let ax = rx * cp, bx = -ry * sp
        let ay = rx * sp, by = ry * cp
        let tRight = atan2(bx, ax)
        let xMaxRel = hypot(ax, bx)
        let yAtRightRel = ay * cos(tRight) + by * sin(tRight)
        let stemW = stem2R - stem2L
        let deltaT = acos((xMaxRel - stemW) / xMaxRel)
        let tInner = tRight + (2.0 * .pi - deltaT)

        let cy2 = 646.0
        let cx2 = stem2R - xMaxRel
        lineTo(stem2R, cy2 + yAtRightRel)
        appendEllipticalArc(cx: cx2, cy: cy2, rx: rx, ry: ry, phi: phi, startAngle: tRight, sweepAngle: tInner - tRight)

        let head2InnerY = cy2 + ay * cos(tInner) + by * sin(tInner)
        appendRoundedCorner(from: (stem2L, head2InnerY), corner: beamInnerR, toward: beamInnerL, radius: 14.0)
        appendRoundedCorner(from: beamInnerR, corner: beamInnerL, toward: (stem1R, 672.0), radius: 14.0)

        let cy1 = 682.0
        let cx1 = stem1R - xMaxRel
        lineTo(stem1R, cy1 + yAtRightRel)
        appendEllipticalArc(cx: cx1, cy: cy1, rx: rx, ry: ry, phi: phi, startAngle: tRight, sweepAngle: tInner - tRight)

        lineTo(stem1L, floorY + floorFilletR)
        appendEllipticalArc(
            cx: stem1L - floorFilletR,
            cy: floorY + floorFilletR,
            rx: floorFilletR,
            ry: floorFilletR,
            startAngle: 0.0,
            sweepAngle: -.pi / 2.0
        )
        bezier.close()
        return bezier
    }
}
#endif
