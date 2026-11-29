#if os(macOS)
import AppKit
import AVKit
import CloudTuneCore
import SwiftUI

package enum MacFullScreenLayoutMode: String, CaseIterable, Sendable {
    case splitLyrics
    case centeredArtwork

    package var title: String {
        switch self {
        case .splitLyrics: return "分栏歌词"
        case .centeredArtwork: return "巨幅封面"
        }
    }

    package var systemImage: String {
        switch self {
        case .splitLyrics: return "quote.bubble"
        case .centeredArtwork: return "square.inset.filled"
        }
    }
}

package struct MacFullScreenPlayerView: View {
    @Bindable package var viewModel: CloudTuneViewModel

    @State private var layoutMode: MacFullScreenLayoutMode
    @State private var isShowingQueuePanel: Bool
    @State private var areChromeControlsVisible: Bool = true
    @State private var autoHideTask: Task<Void, Never>?

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    package init(
        viewModel: CloudTuneViewModel,
        initialLayoutMode: MacFullScreenLayoutMode = .splitLyrics,
        initialShowQueue: Bool = false
    ) {
        self.viewModel = viewModel
        _layoutMode = State(initialValue: initialLayoutMode)
        _isShowingQueuePanel = State(initialValue: initialShowQueue)
    }

    private var theaterPalette: CloudTunePalette {
        CloudTunePalette(isDark: true)
    }

    package var body: some View {
        let palette = theaterPalette
        let track = viewModel.currentTrack
        let title = cloudTuneResolvedDisplayTitle(for: viewModel)
        let artist = viewModel.nowPlayingMetadata?.artist?.trimmedNilIfEmpty ?? track?.displayArtist
        let album = viewModel.nowPlayingMetadata?.album?.trimmedNilIfEmpty ?? track?.displayAlbum

        GeometryReader { geo in
            let stageWidth = max(640, geo.size.width)
            let stageHeight = max(520, geo.size.height)

            ZStack {
                FluidArtworkBackdropView(
                    artworkData: viewModel.nowPlayingMetadata?.artworkData,
                    artworkPalette: viewModel.artworkPalette,
                    palette: palette,
                    forceDarkTheater: true
                )
                .ignoresSafeArea()

                VStack(spacing: 0) {
                    theaterTopBar(track: track, palette: palette)
                        .padding(.horizontal, 36)
                        .padding(.top, 26)
                        .padding(.bottom, 12)
                        .opacity(areChromeControlsVisible ? 1.0 : 0.0)
                        .allowsHitTesting(areChromeControlsVisible)

                    Group {
                        switch layoutMode {
                        case .splitLyrics:
                            splitTheaterStage(
                                title: title,
                                artist: artist,
                                album: album,
                                stageWidth: stageWidth,
                                stageHeight: stageHeight,
                                palette: palette
                            )
                        case .centeredArtwork:
                            centeredArtworkStage(
                                title: title,
                                artist: artist,
                                album: album,
                                stageWidth: stageWidth,
                                stageHeight: stageHeight,
                                palette: palette
                            )
                        }
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
            .frame(width: geo.size.width, height: geo.size.height)
            .contentShape(Rectangle())
            .onContinuousHover { phase in
                switch phase {
                case .active:
                    wakeChromeAndScheduleAutoHide()
                case .ended:
                    scheduleAutoHideIfNeeded()
                }
            }
        }
        .environment(\.colorScheme, .dark)
        .onAppear {
            areChromeControlsVisible = true
            scheduleAutoHideIfNeeded()
        }
        .onChange(of: viewModel.isPlaying) { _, playing in
            if playing {
                scheduleAutoHideIfNeeded()
            } else {
                autoHideTask?.cancel()
                autoHideTask = nil
                withAnimation(reduceMotion ? nil : .easeOut(duration: 0.20)) {
                    areChromeControlsVisible = true
                }
            }
        }
        .onDisappear {
            autoHideTask?.cancel()
            autoHideTask = nil
        }
        .onExitCommand {
            viewModel.isShowingFullScreenPlayer = false
        }
    }

    private func wakeChromeAndScheduleAutoHide() {
        if !areChromeControlsVisible {
            withAnimation(reduceMotion ? nil : .easeOut(duration: 0.20)) {
                areChromeControlsVisible = true
            }
        }
        scheduleAutoHideIfNeeded()
    }

    private func scheduleAutoHideIfNeeded() {
        autoHideTask?.cancel()
        guard viewModel.isPlaying else {
            autoHideTask = nil
            return
        }
        autoHideTask = Task { @MainActor in
            do {
                try await Task.sleep(for: .milliseconds(3500))
            } catch {
                return
            }
            guard !Task.isCancelled, viewModel.isPlaying else { return }
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.35)) {
                areChromeControlsVisible = false
            }
        }
    }

    @ViewBuilder
    private func theaterTopBar(track: TrackSummary?, palette: CloudTunePalette) -> some View {
        HStack(spacing: 12) {
            HStack(spacing: 10) {
                CloudTuneBrandMarkView(size: 28, cornerRadius: 7)
                QualitySpecBadge(
                    qualityBadge: viewModel.nowPlayingMetadata?.qualityBadge,
                    track: track,
                    palette: palette
                )
            }

            HStack(spacing: 6) {
                ForEach(MacFullScreenLayoutMode.allCases, id: \.rawValue) { mode in
                    let isSelected = (layoutMode == mode) && !(mode == .splitLyrics && isShowingQueuePanel)
                    theaterPillButton(
                        title: mode.title,
                        systemImage: mode.systemImage,
                        isActive: isSelected,
                        palette: palette
                    ) {
                        withAnimation(reduceMotion ? nil : .spring(response: 0.34, dampingFraction: 0.84)) {
                            layoutMode = mode
                            if mode == .splitLyrics {
                                isShowingQueuePanel = false
                            }
                        }
                    }
                }

                theaterPillButton(
                    title: "待播队列",
                    systemImage: "list.bullet",
                    isActive: isShowingQueuePanel,
                    palette: palette
                ) {
                    withAnimation(reduceMotion ? nil : .spring(response: 0.34, dampingFraction: 0.84)) {
                        if !isShowingQueuePanel {
                            layoutMode = .splitLyrics
                            isShowingQueuePanel = true
                        } else {
                            isShowingQueuePanel = false
                        }
                    }
                }
            }
            .padding(4)
            .background(
                Capsule()
                    .fill(Color.white.opacity(0.08))
            )
            .overlay(
                Capsule()
                    .strokeBorder(Color.white.opacity(0.12), lineWidth: 0.75)
            )

            Spacer(minLength: 16)

            HStack(spacing: 10) {
                ZStack {
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .fill(Color.white.opacity(0.08))
                        .frame(width: 34, height: 32)
                        .overlay(
                            RoundedRectangle(cornerRadius: 16, style: .continuous)
                                .strokeBorder(Color.white.opacity(0.12), lineWidth: 0.75)
                        )
                    AirPlayRoutePicker()
                        .frame(width: 26, height: 26)
                }

                Button {
                    viewModel.isShowingFullScreenPlayer = false
                } label: {
                    HStack(spacing: 6) {
                        Image(systemName: "arrow.down.right.and.arrow.up.left")
                            .font(.system(size: 12, weight: .semibold))
                        Text("退出全屏")
                            .font(.system(size: 12.5, weight: .semibold))
                    }
                    .foregroundStyle(palette.inkPrimary)
                    .padding(.horizontal, 13)
                    .padding(.vertical, 7)
                    .background(
                        Capsule()
                            .fill(Color.white.opacity(0.10))
                    )
                    .overlay(
                        Capsule()
                            .strokeBorder(Color.white.opacity(0.16), lineWidth: 0.75)
                    )
                    .contentShape(Rectangle())
                }
                .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: Color.white.opacity(0.12), cornerRadius: 16))
                .keyboardShortcut(.escape, modifiers: [])
                .help("退出沉浸式全屏播放器 (Esc / ⇧⌘F)")
            }
        }
    }

    @ViewBuilder
    private func splitTheaterStage(
        title: String,
        artist: String?,
        album: String?,
        stageWidth: CGFloat,
        stageHeight: CGFloat,
        palette: CloudTunePalette
    ) -> some View {
        let artworkSide = min(380, max(236, stageHeight - 310))
        let leftColWidth = min(430, max(320, stageWidth * 0.36))

        HStack(alignment: .center, spacing: min(64, max(32, stageWidth * 0.045))) {
            VStack(spacing: 20) {
                ElevatedArtworkView(
                    artworkData: viewModel.nowPlayingMetadata?.artworkData,
                    seedText: title,
                    size: artworkSide,
                    cornerRadius: 24,
                    isPlaying: viewModel.isPlaying,
                    artworkPalette: viewModel.artworkPalette,
                    palette: palette
                )

                VStack(spacing: 6) {
                    Text(title)
                        .font(.system(size: 22, weight: .bold))
                        .foregroundStyle(palette.inkPrimary)
                        .lineLimit(2)
                        .multilineTextAlignment(.center)

                    let metaLine = [artist, album].compactMap { $0?.trimmedNilIfEmpty }.joined(separator: " — ")
                    Text(metaLine.isEmpty ? "CloudTune 无损串流剧场" : metaLine)
                        .font(.system(size: 14.5, weight: .medium))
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

                theaterTransportAndVolumeControls(palette: palette)
                    .opacity(areChromeControlsVisible ? 1.0 : 0.22)
            }
            .frame(width: leftColWidth)

            Group {
                if isShowingQueuePanel {
                    theaterQueueStage(palette: palette)
                } else {
                    SyncedLyricsView(
                        timeline: viewModel.timeline,
                        document: viewModel.lyricsDocument,
                        isLoading: viewModel.isLoadingLyrics,
                        palette: palette,
                        isImmersiveLightOnDark: true,
                        fontScale: 1.28
                    ) { target in
                        await viewModel.seekPlayback(to: target)
                    }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: min(720, stageHeight - 96))
        }
        .padding(.horizontal, min(64, max(32, stageWidth * 0.048)))
        .padding(.bottom, 30)
    }

    @ViewBuilder
    private func centeredArtworkStage(
        title: String,
        artist: String?,
        album: String?,
        stageWidth: CGFloat,
        stageHeight: CGFloat,
        palette: CloudTunePalette
    ) -> some View {
        let artworkSide = min(440, max(250, stageHeight - 310))
        let deckWidth = min(560, stageWidth - 80)

        VStack(spacing: 24) {
            Spacer(minLength: 8)

            ElevatedArtworkView(
                artworkData: viewModel.nowPlayingMetadata?.artworkData,
                seedText: title,
                size: artworkSide,
                cornerRadius: 26,
                isPlaying: viewModel.isPlaying,
                artworkPalette: viewModel.artworkPalette,
                palette: palette
            )

            VStack(spacing: 14) {
                VStack(spacing: 5) {
                    Text(title)
                        .font(.system(size: 24, weight: .bold))
                        .foregroundStyle(palette.inkPrimary)
                        .lineLimit(2)
                        .multilineTextAlignment(.center)

                    let metaLine = [artist, album].compactMap { $0?.trimmedNilIfEmpty }.joined(separator: " — ")
                    Text(metaLine.isEmpty ? "CloudTune 无损串流剧场" : metaLine)
                        .font(.system(size: 15, weight: .medium))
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

                theaterTransportAndVolumeControls(palette: palette)
                    .opacity(areChromeControlsVisible ? 1.0 : 0.22)
            }
            .frame(width: deckWidth)

            Spacer(minLength: 14)
        }
        .padding(.horizontal, 40)
        .padding(.bottom, 24)
    }

    @ViewBuilder
    private func theaterTransportAndVolumeControls(palette: CloudTunePalette) -> some View {
        VStack(spacing: 14) {
            HStack(spacing: 22) {
                theaterIconButton(
                    systemImage: "shuffle",
                    help: "随机播放 (⌥⌘S)",
                    isActive: viewModel.shuffle,
                    size: 34,
                    fontSize: 15,
                    palette: palette
                ) {
                    viewModel.toggleShuffle()
                }

                theaterIconButton(
                    systemImage: "backward.fill",
                    help: "上一首",
                    isDisabled: !viewModel.canSkipPrevious,
                    size: 38,
                    fontSize: 18,
                    palette: palette
                ) {
                    Task { await viewModel.playAdjacent(direction: -1) }
                }

                Button {
                    Task { await viewModel.togglePlayback() }
                } label: {
                    Image(systemName: viewModel.isPlaying ? "pause.fill" : "play.fill")
                        .font(.system(size: 20, weight: .bold))
                        .foregroundStyle(Color(red: 0x0B / 255.0, green: 0x22 / 255.0, blue: 0x1C / 255.0))
                        .frame(width: 52, height: 52)
                        .background(
                            Circle()
                                .fill(Color(red: 0xFA / 255.0, green: 0xF7 / 255.0, blue: 0xF0 / 255.0))
                        )
                        .shadow(color: Color.black.opacity(0.32), radius: 12, x: 0, y: 5)
                        .contentShape(Rectangle())
                }
                .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: Color.white.opacity(0.14), cornerRadius: 26))
                .accessibilityLabel(viewModel.isPlaying ? "暂停" : "播放")

                theaterIconButton(
                    systemImage: "forward.fill",
                    help: "下一首",
                    isDisabled: !viewModel.canSkipNext,
                    size: 38,
                    fontSize: 18,
                    palette: palette
                ) {
                    Task { await viewModel.playAdjacent(direction: 1) }
                }

                theaterIconButton(
                    systemImage: viewModel.loopMode == .one ? "repeat.1" : "repeat",
                    help: "循环模式 (⌥⌘R)",
                    isActive: viewModel.loopMode != .off,
                    size: 34,
                    fontSize: 15,
                    palette: palette
                ) {
                    viewModel.cycleLoopMode()
                }
            }

            HStack(spacing: 10) {
                theaterIconButton(
                    systemImage: viewModel.isMuted ? "speaker.slash.fill" : "speaker.wave.1.fill",
                    help: viewModel.isMuted ? "取消静音" : "静音",
                    isActive: viewModel.isMuted,
                    size: 28,
                    fontSize: 13,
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
                .frame(maxWidth: 260)

                Image(systemName: "speaker.wave.3.fill")
                    .font(.system(size: 12.5, weight: .medium))
                    .foregroundStyle(palette.inkTertiary)
            }
        }
    }

    @ViewBuilder
    private func theaterQueueStage(palette: CloudTunePalette) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text("接下来播放 (\(viewModel.upcomingTracks.count))")
                    .font(.system(size: 16, weight: .bold).monospacedDigit())
                    .foregroundStyle(palette.inkPrimary)
                Spacer()
                if !viewModel.upNextQueue.isEmpty {
                    Button {
                        viewModel.clearUpNextQueue()
                    } label: {
                        Text("清空插播")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(palette.accent)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 5)
                            .background(Capsule().fill(Color.white.opacity(0.08)))
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: Color.white.opacity(0.10), cornerRadius: 12))
                }
            }

            ScrollView(.vertical, showsIndicators: false) {
                LazyVStack(alignment: .leading, spacing: 8) {
                    ForEach(viewModel.upcomingTracks) { item in
                        let isManual = viewModel.isManualUpNext(trackId: item.id)
                        HStack(spacing: 10) {
                            Button {
                                Task { await viewModel.playFromUpcomingQueue(item) }
                            } label: {
                                HStack(spacing: 12) {
                                    ArtworkView(
                                        artworkData: nil,
                                        seedText: item.displayTitle,
                                        size: 40,
                                        cornerRadius: 8,
                                        palette: palette
                                    )
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(item.displayTitle)
                                            .font(.system(size: 14, weight: .semibold))
                                            .foregroundStyle(palette.inkPrimary)
                                            .lineLimit(1)
                                        Text(isManual ? "手动插播 · \(item.displayAlbum)" : item.displayAlbum)
                                            .font(.system(size: 12))
                                            .foregroundStyle(isManual ? palette.accent : palette.inkSecondary)
                                            .lineLimit(1)
                                    }
                                    Spacer(minLength: 6)
                                    QualitySpecBadge(qualityBadge: item.qualityBadge, track: item, palette: palette)
                                }
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: Color.white.opacity(0.08), cornerRadius: 10))

                            if isManual {
                                theaterIconButton(
                                    systemImage: "xmark",
                                    help: "移除插播",
                                    size: 28,
                                    fontSize: 11.5,
                                    palette: palette
                                ) {
                                    viewModel.removeFromQueue(trackId: item.id)
                                }
                            }
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(
                            RoundedRectangle(cornerRadius: 12, style: .continuous)
                                .fill(Color.white.opacity(0.06))
                        )
                    }

                    if !viewModel.recentlyPlayedTracks.isEmpty {
                        Text("最近播放")
                            .font(.system(size: 13.5, weight: .bold))
                            .foregroundStyle(palette.inkSecondary)
                            .padding(.top, 12)

                        ForEach(viewModel.recentlyPlayedTracks) { item in
                            Button {
                                Task { await viewModel.playTrack(item) }
                            } label: {
                                HStack(spacing: 12) {
                                    ArtworkView(
                                        artworkData: nil,
                                        seedText: item.displayTitle,
                                        size: 34,
                                        cornerRadius: 7,
                                        palette: palette
                                    )
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(item.displayTitle)
                                            .font(.system(size: 13, weight: .medium))
                                            .foregroundStyle(palette.inkPrimary.opacity(0.88))
                                            .lineLimit(1)
                                        Text(item.displayAlbum)
                                            .font(.system(size: 11.5))
                                            .foregroundStyle(palette.inkTertiary)
                                            .lineLimit(1)
                                    }
                                    Spacer()
                                }
                                .padding(.horizontal, 12)
                                .padding(.vertical, 7)
                                .background(
                                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                                        .fill(Color.white.opacity(0.04))
                                )
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: Color.white.opacity(0.08), cornerRadius: 10))
                        }
                    }
                }
                .padding(.vertical, 4)
            }
        }
        .padding(20)
        .background(
            RoundedRectangle(cornerRadius: 20, style: .continuous)
                .fill(Color.black.opacity(0.24))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 20, style: .continuous)
                .strokeBorder(Color.white.opacity(0.10), lineWidth: 1)
        )
    }

    @ViewBuilder
    private func theaterPillButton(
        title: String,
        systemImage: String,
        isActive: Bool,
        palette: CloudTunePalette,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack(spacing: 5) {
                Image(systemName: systemImage)
                    .font(.system(size: 11.5, weight: .semibold))
                Text(title)
                    .font(.system(size: 12.5, weight: .semibold))
            }
            .foregroundStyle(isActive ? palette.primaryForeground : palette.inkSecondary)
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
            .background(
                Capsule()
                    .fill(isActive ? AnyShapeStyle(palette.primaryGradient) : AnyShapeStyle(Color.clear))
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: Color.white.opacity(0.10), cornerRadius: 14))
    }

    @ViewBuilder
    private func theaterIconButton(
        systemImage: String,
        help: String,
        isActive: Bool = false,
        isDisabled: Bool = false,
        size: CGFloat,
        fontSize: CGFloat,
        palette: CloudTunePalette,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            Image(systemName: systemImage)
                .font(.system(size: fontSize, weight: isActive ? .bold : .semibold))
                .foregroundStyle(isActive ? palette.accent : palette.inkPrimary.opacity(0.86))
                .frame(width: size, height: size)
                .background(
                    RoundedRectangle(cornerRadius: size * 0.28, style: .continuous)
                        .fill(isActive ? palette.accentSoft : Color.clear)
                )
                .contentShape(Rectangle())
        }
        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: Color.white.opacity(0.10), cornerRadius: size * 0.28))
        .disabled(isDisabled)
        .opacity(isDisabled ? 0.35 : 1.0)
        .help(help)
        .accessibilityLabel(help)
    }
}
#endif
