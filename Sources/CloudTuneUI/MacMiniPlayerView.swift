#if os(macOS)
import AppKit
import AVKit
import CloudTuneCore
import SwiftUI

package enum MacMiniPlayerStyle: String, CaseIterable, Sendable {
    case artworkSquare
    case compactStrip
}

private struct MiniTimelineClockLabel: View {
    let timeline: PlaybackTimeline
    let palette: CloudTunePalette

    var body: some View {
        Text("\(CloudTuneFormatters.formatClock(Double(timeline.displaySecond))) / \(CloudTuneFormatters.formatClock(timeline.duration))")
            .font(.system(size: 11, weight: .medium).monospacedDigit())
            .foregroundStyle(palette.inkTertiary)
            .lineLimit(1)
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
        let title = viewModel.nowPlayingTitle ?? "尚未选择曲目"
        let subtitle = viewModel.nowPlayingSubtitle
        let controls = PlayerControlStyle.desktop(palette)
        let showControls = alwaysShowOverlayControls || isHoveringSquare || !viewModel.isPlaying
        let outerShape = RoundedRectangle(cornerRadius: 16, style: .continuous)

        ZStack {
            ArtworkView(
                artworkData: viewModel.nowPlayingMetadata?.artworkData,
                artworkDigest: viewModel.nowPlayingMetadata?.artworkDigest,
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
                        Text(subtitle.isEmpty ? "CloudTune" : subtitle)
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
                        ShuffleButton(viewModel: viewModel, size: 26, iconSize: 12, style: controls)
                        TransportControls(
                            viewModel: viewModel,
                            metrics: .init(skipIcon: 12, playIcon: 13.5),
                            showsModes: false,
                            style: controls
                        )
                        MuteButton(viewModel: viewModel, size: 26, iconSize: 12, style: controls)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
                .background(
                    RoundedRectangle(cornerRadius: 13, style: .continuous)
                        .fill(palette.surfacePrimary.opacity(0.94))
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
        let title = viewModel.nowPlayingTitle ?? "尚未选择曲目"
        let subtitle = viewModel.nowPlayingSubtitle
        let controls = PlayerControlStyle.desktop(palette)
        let outerShape = RoundedRectangle(cornerRadius: 16, style: .continuous)

        VStack(spacing: 0) {
            VStack(spacing: 3) {
                HStack(spacing: 10) {
                    ArtworkView(
                        artworkData: viewModel.nowPlayingMetadata?.artworkData,
                        artworkDigest: viewModel.nowPlayingMetadata?.artworkDigest,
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

                            PlayerIconButton(
                                systemImage: viewModel.isMiniPlayerPinnedOnTop ? "pin.fill" : "pin",
                                label: viewModel.isMiniPlayerPinnedOnTop ? "取消置顶" : "置顶窗口",
                                isOn: viewModel.isMiniPlayerPinnedOnTop,
                                size: 24,
                                iconSize: 12,
                                style: controls
                            ) {
                                viewModel.isMiniPlayerPinnedOnTop.toggle()
                            }

                            PlayerIconButton(
                                systemImage: "square.inset.filled",
                                label: "切换到纯封面方形模式",
                                size: 24,
                                iconSize: 12,
                                style: controls
                            ) {
                                withAnimation(.spring(response: 0.28, dampingFraction: 0.84)) {
                                    style = .artworkSquare
                                }
                            }

                            PlayerIconButton(
                                systemImage: "pip.exit",
                                label: "返回主窗口",
                                size: 24,
                                iconSize: 12,
                                style: controls,
                                action: onExpandMainWindow
                            )
                        }

                        HStack(spacing: 5) {
                            Text(subtitle.isEmpty ? "CloudTune" : subtitle)
                                .font(.system(size: 11.5))
                                .foregroundStyle(palette.inkSecondary)
                                .lineLimit(1)
                                .truncationMode(.tail)

                            if viewModel.nowPlayingMetadata?.qualityBadge?.trimmedNilIfEmpty != nil || track?.isLosslessAudio == true {
                                QualitySpecBadge(
                                    qualityBadge: viewModel.nowPlayingMetadata?.qualityBadge,
                                    track: track,
                                    compact: true,
                                    palette: palette
                                )
                                .fixedSize(horizontal: true, vertical: false)
                            }

                            Spacer(minLength: 4)

                            HStack(spacing: 4) {
                                TransportControls(
                                    viewModel: viewModel,
                                    metrics: .init(skip: 24, skipIcon: 12, play: 28, playIcon: 12, spacing: 4),
                                    showsModes: false,
                                    style: controls
                                )
                                MuteButton(viewModel: viewModel, size: 24, iconSize: 12, style: controls)
                                PlayerIconButton(
                                    systemImage: "quote.bubble",
                                    label: isDrawerExpanded ? "收起抽屉" : "展开歌词与待播抽屉",
                                    isOn: isDrawerExpanded,
                                    size: 24,
                                    iconSize: 12,
                                    style: controls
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

                NowPlayingScrubberView(
                    timeline: viewModel.timeline,
                    palette: palette,
                    layout: .compactStrip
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
                                Text(tab == .lyrics ? "同步歌词" : "待播 (\(viewModel.upcomingCount))")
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
                        UpcomingQueueListView(
                            viewModel: viewModel,
                            palette: palette,
                            style: .macCompactDrawer
                        )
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

}

package struct MacMenuBarPopoverView: View {
    @Bindable package var viewModel: CloudTuneViewModel
    package let usesOpaqueBackground: Bool
    package let onToggleMiniPlayer: () -> Void
    package let onOpenFullScreenPlayer: () -> Void
    package let onShowMainWindow: () -> Void
    package let onShowPreferences: () -> Void
    package let onQuitApp: () -> Void

    @Environment(\.colorScheme) private var colorScheme

    package init(
        viewModel: CloudTuneViewModel,
        usesOpaqueBackground: Bool = false,
        onToggleMiniPlayer: @escaping () -> Void = {},
        onOpenFullScreenPlayer: @escaping () -> Void = {},
        onShowMainWindow: @escaping () -> Void = {},
        onShowPreferences: @escaping () -> Void = {},
        onQuitApp: @escaping () -> Void = {}
    ) {
        self.viewModel = viewModel
        self.usesOpaqueBackground = usesOpaqueBackground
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
        let title = viewModel.nowPlayingTitle ?? "尚未选择曲目"
        let subtitle = viewModel.nowPlayingSubtitle
        let controls = PlayerControlStyle.desktop(palette)

        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 10) {
                ArtworkView(
                    artworkData: viewModel.nowPlayingMetadata?.artworkData,
                    artworkDigest: viewModel.nowPlayingMetadata?.artworkDigest,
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

                    Text(subtitle.isEmpty ? (viewModel.isAuthenticated ? "点击播放开始收听" : "尚未登录天翼云盘") : subtitle)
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

            TransportControls(
                viewModel: viewModel,
                metrics: .init(skip: 26, skipIcon: 12.5, playIcon: 13.5, mode: 26, modeIcon: 12.5),
                style: controls
            )
            .disabled(!viewModel.isAuthenticated)
            .frame(maxWidth: .infinity)

            HStack(spacing: 8) {
                MuteButton(viewModel: viewModel, size: 26, iconSize: 12.5, style: controls)
                VolumeSlider(viewModel: viewModel, palette: palette)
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
                    title: "大屏",
                    systemImage: "arrow.up.left.and.arrow.down.right",
                    help: "大屏播放 (⇧⌘F)",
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
        .frame(width: MacWindowChrome.menuBarPopoverWidth)
        .background {
            if usesOpaqueBackground {
                palette.surfacePrimary
            }
        }
        .preferredColorScheme(viewModel.appearancePreference.preferredColorScheme)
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
        CloudTuneEmblemGeometry.emitEmblem(
            moveTo: { x, y in bezier.move(to: mapPt(x, y)) },
            lineTo: { x, y in bezier.line(to: mapPt(x, y)) },
            cubicTo: { c1x, c1y, c2x, c2y, x, y in
                bezier.curve(to: mapPt(x, y), controlPoint1: mapPt(c1x, c1y), controlPoint2: mapPt(c2x, c2y))
            },
            close: { bezier.close() }
        )
        return bezier
    }
}
#endif
