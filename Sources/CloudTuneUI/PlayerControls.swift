import CloudTuneCore
import SwiftUI

/// Colours and weights of the player controls: window bars, the dark theater, and touch screens.
package struct PlayerControlStyle {
    let palette: CloudTunePalette
    let ink: Color
    let toggleInk: Color
    var weight: Font.Weight = .semibold
    var hover: Color?
    var activeFill: Color = .clear
    var playInk: Color
    var playFill: Color
    var playShadow: Color = .clear

    package static func desktop(_ palette: CloudTunePalette) -> Self {
        Self(
            palette: palette,
            ink: palette.inkSecondary,
            toggleInk: palette.inkSecondary,
            weight: .medium,
            hover: palette.rowHoverSurface,
            activeFill: palette.accentSoft,
            playInk: palette.primaryForeground,
            playFill: palette.accent
        )
    }

    package static func theater(_ palette: CloudTunePalette) -> Self {
        Self(
            palette: palette,
            ink: palette.inkPrimary.opacity(0.86),
            toggleInk: palette.inkPrimary.opacity(0.86),
            hover: Color.white.opacity(0.10),
            activeFill: palette.accentSoft,
            playInk: Color(red: 0x0B / 255.0, green: 0x22 / 255.0, blue: 0x1C / 255.0),
            playFill: Color(red: 0xFA / 255.0, green: 0xF7 / 255.0, blue: 0xF0 / 255.0),
            playShadow: Color.black.opacity(0.32)
        )
    }

    package static func touch(_ palette: CloudTunePalette, playShadow: Color = .clear) -> Self {
        Self(
            palette: palette,
            ink: palette.inkPrimary,
            toggleInk: palette.inkTertiary,
            playInk: palette.primaryForeground,
            playFill: palette.accent,
            playShadow: playShadow
        )
    }
}

#if os(iOS)
private let minimumHitSize: CGFloat = 44
#else
private let minimumHitSize: CGFloat = 0
#endif

/// Dims itself when disabled, so callers only add `.disabled`.
package struct PlayerIconButton: View {
    let systemImage: String
    let label: String
    var shortcut: String?
    /// `nil` for plain actions; toggles pass their state.
    var isOn: Bool?
    var size: CGFloat = 28
    var iconSize: CGFloat = 13
    let style: PlayerControlStyle
    let action: () -> Void

    @Environment(\.isEnabled) private var isEnabled

    package var body: some View {
        let isActive = isOn == true
        let side = max(size, minimumHitSize)
        Button {
            Haptics.selection()
            action()
        } label: {
            Image(systemName: systemImage)
                .font(.system(size: iconSize, weight: isActive ? .bold : style.weight))
                .foregroundStyle(isActive ? style.palette.accent : isOn == nil ? style.ink : style.toggleInk)
                .frame(width: side, height: side)
                .background(
                    RoundedRectangle(cornerRadius: size * 0.25, style: .continuous)
                        .fill(isActive ? style.activeFill : Color.clear)
                )
        }
        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: style.hover, cornerRadius: size * 0.25))
        .opacity(isEnabled ? 1 : 0.4)
        #if os(macOS)
        .help(shortcut.map { "\(label) (\($0))" } ?? label)
        #endif
        .accessibilityLabel(label)
        .accessibilityAddTraits(isActive ? .isSelected : [])
    }
}

package struct PlayPauseButton: View {
    let viewModel: CloudTuneViewModel
    var size: CGFloat = 34
    var iconSize: CGFloat = 14
    let style: PlayerControlStyle

    @Environment(\.isEnabled) private var isEnabled

    package var body: some View {
        let isPending = viewModel.isPlaybackPending
        let label = viewModel.isPlaying || isPending ? "暂停" : "播放"
        let side = max(size, minimumHitSize)
        Button {
            Haptics.selection()
            Task { await viewModel.togglePlayback() }
        } label: {
            ZStack {
                Circle()
                    .fill(style.playFill)
                    .shadow(color: style.playShadow, radius: 10, x: 0, y: 4)
                if isPending {
                    ProgressView()
                        .controlSize(.small)
                        .tint(style.playInk)
                } else {
                    Image(systemName: viewModel.isPlaying ? "pause.fill" : "play.fill")
                        .font(.system(size: iconSize, weight: .bold))
                        .foregroundStyle(style.playInk)
                }
            }
            .frame(width: size, height: size)
            .frame(width: side, height: side)
        }
        .buttonStyle(InteractiveSurfaceButtonStyle(
            hoverOverlayColor: style.hover == nil ? nil : Color.white.opacity(0.10),
            cornerRadius: side * 0.5
        ))
        .opacity(isEnabled ? 1 : 0.4)
        #if os(macOS)
        .help(label)
        #endif
        .accessibilityLabel(label)
    }
}

/// Previous, play and next, with shuffle and repeat around them when there is room.
package struct TransportControls: View {
    package struct Metrics {
        var skip: CGFloat = 28
        var skipIcon: CGFloat = 13
        var play: CGFloat = 34
        var playIcon: CGFloat = 14
        var mode: CGFloat = 28
        var modeIcon: CGFloat = 13
        var spacing: CGFloat = 14
    }

    let viewModel: CloudTuneViewModel
    var metrics = Metrics()
    var showsModes = true
    let style: PlayerControlStyle

    package var body: some View {
        HStack(spacing: metrics.spacing) {
            if showsModes {
                ShuffleButton(viewModel: viewModel, size: metrics.mode, iconSize: metrics.modeIcon, style: style)
            }
            PlayerIconButton(systemImage: "backward.fill", label: "上一首", size: metrics.skip, iconSize: metrics.skipIcon, style: style) {
                Task { await viewModel.playAdjacent(direction: -1) }
            }
            .disabled(!viewModel.canSkipPrevious)
            PlayPauseButton(viewModel: viewModel, size: metrics.play, iconSize: metrics.playIcon, style: style)
            PlayerIconButton(systemImage: "forward.fill", label: "下一首", size: metrics.skip, iconSize: metrics.skipIcon, style: style) {
                Task { await viewModel.playAdjacent(direction: 1) }
            }
            .disabled(!viewModel.canSkipNext)
            if showsModes {
                PlayerIconButton(
                    systemImage: viewModel.loopMode == .one ? "repeat.1" : "repeat",
                    label: "循环模式",
                    shortcut: "⌥⌘R",
                    isOn: viewModel.loopMode != .off,
                    size: metrics.mode,
                    iconSize: metrics.modeIcon,
                    style: style
                ) {
                    viewModel.cycleLoopMode()
                }
            }
        }
    }
}

package struct ShuffleButton: View {
    let viewModel: CloudTuneViewModel
    var size: CGFloat = 28
    var iconSize: CGFloat = 13
    let style: PlayerControlStyle

    package var body: some View {
        PlayerIconButton(
            systemImage: "shuffle",
            label: "随机播放",
            shortcut: "⌥⌘S",
            isOn: viewModel.shuffle,
            size: size,
            iconSize: iconSize,
            style: style
        ) {
            viewModel.toggleShuffle()
        }
    }
}

package struct MuteButton: View {
    let viewModel: CloudTuneViewModel
    var size: CGFloat = 28
    var iconSize: CGFloat = 13
    let style: PlayerControlStyle

    package var body: some View {
        PlayerIconButton(
            systemImage: viewModel.isMuted ? "speaker.slash.fill" : "speaker.wave.2.fill",
            label: viewModel.isMuted ? "取消静音" : "静音",
            isOn: viewModel.isMuted,
            size: size,
            iconSize: iconSize,
            style: style
        ) {
            viewModel.toggleMute()
        }
    }
}

package struct VolumeSlider: View {
    let viewModel: CloudTuneViewModel
    let palette: CloudTunePalette

    package var body: some View {
        Slider(value: Binding(get: { viewModel.volume }, set: { viewModel.setVolume($0) }), in: 0.0...1.0)
            .tint(palette.accent)
            .accessibilityLabel("音量")
    }
}
