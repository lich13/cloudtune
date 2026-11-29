import AVKit
import CloudTuneCore
import CryptoKit
import SwiftUI
#if os(macOS)
import AppKit
#elseif os(iOS)
import UIKit
#endif

private final class DecodedImageCache: @unchecked Sendable {
    static let shared = DecodedImageCache()

    #if os(macOS)
    private let cache: NSCache<NSString, NSImage> = {
        let c = NSCache<NSString, NSImage>()
        c.countLimit = 96
        return c
    }()
    #elseif os(iOS)
    private let cache: NSCache<NSString, UIImage> = {
        let c = NSCache<NSString, UIImage>()
        c.countLimit = 96
        return c
    }()
    #endif

    func image(for data: Data) -> Image? {
        guard !data.isEmpty else { return nil }
        let digest = SHA256.hash(data: data)
        var hex = ""
        hex.reserveCapacity(72)
        for byte in digest {
            let hi = Int(byte >> 4)
            let lo = Int(byte & 0x0F)
            hex.append(Character(UnicodeScalar(hi < 10 ? 48 + hi : 87 + hi)!))
            hex.append(Character(UnicodeScalar(lo < 10 ? 48 + lo : 87 + lo)!))
        }
        let key = "\(data.count):\(hex)" as NSString
        #if os(macOS)
        if let cached = cache.object(forKey: key) {
            return Image(nsImage: cached)
        }
        guard let decoded = NSImage(data: data) else { return nil }
        cache.setObject(decoded, forKey: key, cost: data.count)
        return Image(nsImage: decoded)
        #elseif os(iOS)
        if let cached = cache.object(forKey: key) {
            return Image(uiImage: cached)
        }
        guard let decoded = UIImage(data: data) else { return nil }
        cache.setObject(decoded, forKey: key, cost: data.count)
        return Image(uiImage: decoded)
        #else
        return nil
        #endif
    }
}

private func decodePlatformImage(_ data: Data) -> Image? {
    DecodedImageCache.shared.image(for: data)
}

package struct InteractiveSurfaceButtonStyle: ButtonStyle {
    package var hoverOverlayColor: Color?
    package var cornerRadius: CGFloat
    package var pressScale: CGFloat

    package init(
        hoverOverlayColor: Color? = Color.primary.opacity(0.05),
        cornerRadius: CGFloat = 8,
        pressScale: CGFloat = 0.985
    ) {
        self.hoverOverlayColor = hoverOverlayColor
        self.cornerRadius = cornerRadius
        self.pressScale = pressScale
    }

    package func makeBody(configuration: Configuration) -> some View {
        InteractiveSurfaceButtonBody(
            configuration: configuration,
            hoverOverlayColor: hoverOverlayColor,
            cornerRadius: cornerRadius,
            pressScale: pressScale
        )
    }

    private struct InteractiveSurfaceButtonBody: View {
        let configuration: Configuration
        let hoverOverlayColor: Color?
        let cornerRadius: CGFloat
        let pressScale: CGFloat
        @Environment(\.isEnabled) private var isEnabled
        @State private var isHovered = false

        var body: some View {
            configuration.label
                .contentShape(Rectangle())
                .background {
                    if isHovered, isEnabled, let hoverOverlayColor {
                        RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                            .fill(hoverOverlayColor)
                    }
                }
                .opacity(configuration.isPressed ? 0.78 : 1.0)
                .scaleEffect(configuration.isPressed ? pressScale : 1.0)
                .animation(.easeOut(duration: 0.12), value: configuration.isPressed)
                #if os(macOS)
                .onHover { hovering in
                    isHovered = hovering
                }
                #endif
        }
    }
}

package struct SubtleStatusBanner: View {
    package let message: String
    package let isError: Bool
    package let busyLabel: String?
    package let palette: CloudTunePalette
    package let onDismiss: (() -> Void)?

    package init(
        message: String,
        isError: Bool = false,
        busyLabel: String? = nil,
        palette: CloudTunePalette,
        onDismiss: (() -> Void)? = nil
    ) {
        self.message = message
        self.isError = isError
        self.busyLabel = busyLabel
        self.palette = palette
        self.onDismiss = onDismiss
    }

    package var body: some View {
        let tint = isError ? palette.destructive : palette.accent
        HStack(spacing: 8) {
            if busyLabel != nil {
                ProgressView()
                    .controlSize(.small)
            } else {
                Image(systemName: isError ? "exclamationmark.triangle.fill" : "info.circle.fill")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(tint)
            }
            Text(busyLabel ?? message)
                .font(.system(size: 12.5, weight: .medium))
                .foregroundStyle(palette.inkPrimary)
                .lineLimit(2)
                .frame(maxWidth: .infinity, alignment: .leading)
            if let onDismiss {
                Button(action: onDismiss) {
                    Image(systemName: "xmark")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(palette.inkTertiary)
                        .frame(width: 24, height: 24)
                        .contentShape(Rectangle())
                }
                .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 6))
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .fill(isError ? palette.destructive.opacity(palette.isDark ? 0.16 : 0.09) : palette.noticeBackground)
        )
        .overlay(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .strokeBorder(isError ? palette.destructive.opacity(0.32) : palette.rowActiveBorder.opacity(0.45), lineWidth: 1)
        )
    }
}

package struct CloudTuneBrandMarkView: View {
    package let size: CGFloat
    package let cornerRadius: CGFloat

    package init(size: CGFloat = 40, cornerRadius: CGFloat? = nil) {
        self.size = size
        self.cornerRadius = cornerRadius ?? (size * 0.24)
    }

    private static let unitEmblemPath: Path = buildUnitCloudDoubleNoteEmblem()

    package var body: some View {
        let shape = RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
        Canvas { context, canvasSize in
            let side = min(canvasSize.width, canvasSize.height)
            let center = CGPoint(x: canvasSize.width * 0.5, y: canvasSize.height * 0.5)
            let rect = CGRect(origin: .zero, size: canvasSize)

            // 1. Deep pine-emerald studio multi-stop gradient base (#0D2620 -> #184539 -> #2A6F5B)
            context.fill(
                Path(rect),
                with: .linearGradient(
                    Gradient(stops: [
                        .init(color: Color(red: 0x0D / 255.0, green: 0x26 / 255.0, blue: 0x20 / 255.0), location: 0.0),
                        .init(color: Color(red: 0x18 / 255.0, green: 0x45 / 255.0, blue: 0x39 / 255.0), location: 0.52),
                        .init(color: Color(red: 0x2A / 255.0, green: 0x6F / 255.0, blue: 0x5B / 255.0), location: 1.0)
                    ]),
                    startPoint: CGPoint(x: rect.maxX, y: rect.maxY),
                    endPoint: CGPoint(x: rect.minX, y: rect.minY)
                )
            )

            // Subtle top-left cool-emerald radial highlight
            context.fill(
                Path(rect),
                with: .radialGradient(
                    Gradient(colors: [
                        Color(red: 0x58 / 255.0, green: 0xA8 / 255.0, blue: 0x8F / 255.0).opacity(0.30),
                        Color.clear
                    ]),
                    center: CGPoint(x: side * 0.24, y: side * 0.20),
                    startRadius: 0,
                    endRadius: side * 0.68
                )
            )

            // 2. Two semi-transparent concentric vinyl acoustic fine rings
            let outerRadius = side * 0.395
            let innerRadius = side * 0.315
            let outerRing = Path(ellipseIn: CGRect(
                x: center.x - outerRadius,
                y: center.y - outerRadius,
                width: outerRadius * 2,
                height: outerRadius * 2
            ))
            let innerRing = Path(ellipseIn: CGRect(
                x: center.x - innerRadius,
                y: center.y - innerRadius,
                width: innerRadius * 2,
                height: innerRadius * 2
            ))
            let ringWidth = max(0.85, side * 0.020)
            context.stroke(
                outerRing,
                with: .color(Color(red: 0x9E / 255.0, green: 0xE3 / 255.0, blue: 0xCA / 255.0).opacity(0.24)),
                lineWidth: ringWidth
            )
            context.stroke(
                innerRing,
                with: .color(Color(red: 0x9E / 255.0, green: 0xE3 / 255.0, blue: 0xCA / 255.0).opacity(0.14)),
                lineWidth: max(0.75, ringWidth * 0.82)
            )

            // 3. Centered pearl warm-white (#FAF7F0) Cloud × Beamed Double Eighth-Note vector emblem
            let emblemTransform = CGAffineTransform(
                translationX: center.x - side * 0.5,
                y: center.y - side * 0.5
            ).scaledBy(x: side, y: side)
            let emblem = Self.unitEmblemPath.applying(emblemTransform)

            var shadowed = context
            shadowed.addFilter(
                .shadow(
                    color: Color(red: 0x04 / 255.0, green: 0x13 / 255.0, blue: 0x0F / 255.0).opacity(0.38),
                    radius: max(1.5, side * 0.045),
                    x: 0,
                    y: max(0.8, side * 0.022)
                )
            )
            shadowed.fill(
                emblem,
                with: .linearGradient(
                    Gradient(colors: [
                        Color(red: 0xFA / 255.0, green: 0xF7 / 255.0, blue: 0xF0 / 255.0),
                        Color(red: 0xEB / 255.0, green: 0xF2 / 255.0, blue: 0xEE / 255.0)
                    ]),
                    startPoint: CGPoint(x: center.x - side * 0.22, y: center.y - side * 0.24),
                    endPoint: CGPoint(x: center.x + side * 0.22, y: center.y + side * 0.24)
                )
            )
        }
        .frame(width: size, height: size)
        .clipShape(shape)
        .overlay(
            shape.strokeBorder(
                LinearGradient(
                    colors: [
                        Color(red: 0xA6 / 255.0, green: 0xE8 / 255.0, blue: 0xD0 / 255.0).opacity(0.36),
                        Color.white.opacity(0.08)
                    ],
                    startPoint: .topLeading,
                    endPoint: .bottomTrailing
                ),
                lineWidth: max(0.75, size * 0.022)
            )
        )
        .accessibilityHidden(true)
    }

    private static func buildUnitCloudDoubleNoteEmblem() -> Path {
        let artScale = 1.18
        let transform = CGAffineTransform(scaleX: 1.0 / 1024.0, y: 1.0 / 1024.0)
            .translatedBy(x: 512.0, y: 512.0)
            .scaledBy(x: artScale, y: artScale)
            .translatedBy(x: -504.0, y: -506.0)

        let cgPath = CGMutablePath()
        func mapPt(_ x: Double, _ y: Double) -> CGPoint {
            CGPoint(x: x, y: y).applying(transform)
        }
        func moveTo(_ x: Double, _ y: Double) {
            cgPath.move(to: mapPt(x, y))
        }
        func lineTo(_ x: Double, _ y: Double) {
            cgPath.addLine(to: mapPt(x, y))
        }
        func cubicTo(_ c1x: Double, _ c1y: Double, _ c2x: Double, _ c2y: Double, _ x: Double, _ y: Double) {
            cgPath.addCurve(to: mapPt(x, y), control1: mapPt(c1x, c1y), control2: mapPt(c2x, c2y))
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
        cgPath.closeSubpath()
        return Path(cgPath)
    }
}

package struct ArtworkView: View {
    package let artworkData: Data?
    package let seedText: String
    package let size: CGFloat
    package let cornerRadius: CGFloat
    package let palette: CloudTunePalette

    package init(
        artworkData: Data?,
        seedText: String,
        size: CGFloat,
        cornerRadius: CGFloat = 10,
        palette: CloudTunePalette
    ) {
        self.artworkData = artworkData
        self.seedText = seedText
        self.size = size
        self.cornerRadius = cornerRadius
        self.palette = palette
    }

    private var mineralTones: (Color, Color) {
        var hash: UInt64 = 1469598103934665603
        for byte in seedText.utf8 {
            hash ^= UInt64(byte)
            hash &*= 1099511628211
        }
        let bucket = Int(hash % 4)
        if palette.isDark {
            switch bucket {
            case 0: return (Color(red: 0.16, green: 0.27, blue: 0.24), Color(red: 0.12, green: 0.18, blue: 0.19))
            case 1: return (Color(red: 0.18, green: 0.23, blue: 0.28), Color(red: 0.12, green: 0.15, blue: 0.20))
            case 2: return (Color(red: 0.22, green: 0.24, blue: 0.22), Color(red: 0.14, green: 0.16, blue: 0.16))
            default: return (Color(red: 0.19, green: 0.26, blue: 0.25), Color(red: 0.13, green: 0.17, blue: 0.18))
            }
        } else {
            switch bucket {
            case 0: return (Color(red: 0.86, green: 0.92, blue: 0.90), Color(red: 0.80, green: 0.88, blue: 0.86))
            case 1: return (Color(red: 0.87, green: 0.90, blue: 0.94), Color(red: 0.82, green: 0.86, blue: 0.91))
            case 2: return (Color(red: 0.90, green: 0.91, blue: 0.89), Color(red: 0.84, green: 0.86, blue: 0.84))
            default: return (Color(red: 0.85, green: 0.91, blue: 0.90), Color(red: 0.79, green: 0.86, blue: 0.85))
            }
        }
    }

    package var body: some View {
        let shape = RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
        if let artworkData, let decoded = decodePlatformImage(artworkData) {
            decoded
                .resizable()
                .scaledToFill()
                .frame(width: size, height: size)
                .clipShape(shape)
                .overlay(shape.strokeBorder(palette.separator, lineWidth: 0.5))
        } else {
            let tones = mineralTones
            ZStack {
                LinearGradient(colors: [tones.0, tones.1], startPoint: .topLeading, endPoint: .bottomTrailing)
                Circle()
                    .strokeBorder(palette.accent.opacity(palette.isDark ? 0.28 : 0.22), lineWidth: max(1, size * 0.03))
                    .frame(width: size * 0.64, height: size * 0.64)
                Circle()
                    .strokeBorder(palette.accent.opacity(palette.isDark ? 0.18 : 0.14), lineWidth: 1)
                    .frame(width: size * 0.40, height: size * 0.40)
                Image(systemName: "waveform")
                    .font(.system(size: max(12, size * 0.28), weight: .semibold))
                    .foregroundStyle(palette.accent)
            }
            .frame(width: size, height: size)
            .clipShape(shape)
            .overlay(shape.strokeBorder(palette.separator, lineWidth: 0.5))
        }
    }
}

package struct ElevatedArtworkView: View {
    package let artworkData: Data?
    package let seedText: String
    package let size: CGFloat
    package let cornerRadius: CGFloat
    package let isPlaying: Bool
    package let artworkPalette: ArtworkPalette
    package let palette: CloudTunePalette

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    package init(
        artworkData: Data?,
        seedText: String,
        size: CGFloat,
        cornerRadius: CGFloat = 16,
        isPlaying: Bool,
        artworkPalette: ArtworkPalette = .emeraldStudioDefault,
        palette: CloudTunePalette
    ) {
        self.artworkData = artworkData
        self.seedText = seedText
        self.size = size
        self.cornerRadius = cornerRadius
        self.isPlaying = isPlaying
        self.artworkPalette = artworkPalette
        self.palette = palette
    }

    package var body: some View {
        let effectiveScale: CGFloat = (reduceMotion || isPlaying) ? 1.0 : 0.88
        let glowColor = Color(
            red: artworkPalette.primary.r,
            green: artworkPalette.primary.g,
            blue: artworkPalette.primary.b
        )
        ArtworkView(
            artworkData: artworkData,
            seedText: seedText,
            size: size,
            cornerRadius: cornerRadius,
            palette: palette
        )
        .shadow(
            color: glowColor.opacity(isPlaying ? (palette.isDark ? 0.56 : 0.34) : (palette.isDark ? 0.28 : 0.16)),
            radius: isPlaying ? max(10, size * 0.12) : max(6, size * 0.055),
            x: 0,
            y: isPlaying ? max(6, size * 0.055) : max(3, size * 0.025)
        )
        .shadow(
            color: Color.black.opacity(palette.isDark ? 0.34 : 0.12),
            radius: isPlaying ? 10 : 5,
            x: 0,
            y: isPlaying ? 5 : 2
        )
        .scaleEffect(effectiveScale)
        .frame(width: size, height: size)
        .animation(reduceMotion ? nil : .spring(response: 0.42, dampingFraction: 0.78), value: isPlaying)
    }
}

package struct FluidArtworkBackdropView: View {
    package let artworkData: Data?
    package let artworkPalette: ArtworkPalette
    package let palette: CloudTunePalette
    package let forceDarkTheater: Bool

    package init(
        artworkData: Data? = nil,
        artworkPalette: ArtworkPalette = .emeraldStudioDefault,
        palette: CloudTunePalette,
        forceDarkTheater: Bool = false
    ) {
        self.artworkData = artworkData
        self.artworkPalette = artworkPalette
        self.palette = palette
        self.forceDarkTheater = forceDarkTheater
    }

    package var body: some View {
        let useDarkStage = palette.isDark || forceDarkTheater
        let primaryColor = Color(
            red: artworkPalette.primary.r,
            green: artworkPalette.primary.g,
            blue: artworkPalette.primary.b
        )
        let secondaryColor = Color(
            red: artworkPalette.secondary.r,
            green: artworkPalette.secondary.g,
            blue: artworkPalette.secondary.b
        )
        let accentColor = Color(
            red: artworkPalette.accent.r,
            green: artworkPalette.accent.g,
            blue: artworkPalette.accent.b
        )

        GeometryReader { geo in
            let w = max(1, geo.size.width)
            let h = max(1, geo.size.height)
            let maxSpan = max(w, h)

            ZStack {
                if useDarkStage {
                    Color(red: 0x09 / 255.0, green: 0x0E / 255.0, blue: 0x0D / 255.0)

                    LinearGradient(
                        colors: [
                            primaryColor.opacity(0.66),
                            secondaryColor.opacity(0.72),
                            Color(red: 0x08 / 255.0, green: 0x0C / 255.0, blue: 0x0B / 255.0)
                        ],
                        startPoint: .topLeading,
                        endPoint: .bottomTrailing
                    )

                    if let artworkData, let decoded = decodePlatformImage(artworkData) {
                        decoded
                            .resizable()
                            .scaledToFill()
                            .frame(width: w * 1.18, height: h * 1.18)
                            .blur(radius: 64)
                            .opacity(0.24)
                    }

                    RadialGradient(
                        colors: [primaryColor.opacity(0.42), Color.clear],
                        center: .topLeading,
                        startRadius: 0,
                        endRadius: maxSpan * 0.78
                    )
                    RadialGradient(
                        colors: [accentColor.opacity(0.16), Color.clear],
                        center: .bottomTrailing,
                        startRadius: 0,
                        endRadius: maxSpan * 0.72
                    )

                    // Contrast vignette scrim guaranteeing average luminance < 0.25 even on pure white artwork
                    LinearGradient(
                        stops: [
                            .init(color: Color.black.opacity(0.42), location: 0.0),
                            .init(color: Color.black.opacity(0.50), location: 0.55),
                            .init(color: Color.black.opacity(0.68), location: 1.0)
                        ],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                } else {
                    Color(red: 0xF6 / 255.0, green: 0xF8 / 255.0, blue: 0xFA / 255.0)

                    if let artworkData, let decoded = decodePlatformImage(artworkData) {
                        decoded
                            .resizable()
                            .scaledToFill()
                            .frame(width: w * 1.18, height: h * 1.18)
                            .blur(radius: 68)
                            .opacity(0.13)
                    }

                    RadialGradient(
                        colors: [primaryColor.opacity(0.15), Color.clear],
                        center: .topLeading,
                        startRadius: 0,
                        endRadius: maxSpan * 0.80
                    )
                    RadialGradient(
                        colors: [accentColor.opacity(0.14), Color.clear],
                        center: .bottomTrailing,
                        startRadius: 0,
                        endRadius: maxSpan * 0.74
                    )

                    // Airy frosted veil guaranteeing crisp dark ink legibility & mean luminance > 0.62
                    LinearGradient(
                        colors: [
                            Color.white.opacity(0.54),
                            Color(red: 0xF7 / 255.0, green: 0xF8 / 255.0, blue: 0xFA / 255.0).opacity(0.76)
                        ],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                }
            }
            .frame(width: w, height: h)
            .clipped()
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

package struct LosslessBadge: View {
    package let track: TrackSummary
    package let palette: CloudTunePalette

    package init(track: TrackSummary, palette: CloudTunePalette) {
        self.track = track
        self.palette = palette
    }

    package var body: some View {
        if track.isLosslessAudio {
            let label = track.fileExtensionUpper
            Text(label)
                .font(.system(size: 10, weight: .semibold, design: .monospaced))
                .foregroundStyle(palette.accent)
                .padding(.horizontal, 6)
                .padding(.vertical, 2)
                .background(
                    Capsule()
                        .fill(palette.accentSoft)
                )
        }
    }
}

package struct QualitySpecBadge: View {
    package let qualityBadge: String?
    package let track: TrackSummary?
    package let palette: CloudTunePalette

    package init(
        qualityBadge: String? = nil,
        track: TrackSummary? = nil,
        palette: CloudTunePalette
    ) {
        self.qualityBadge = qualityBadge
        self.track = track
        self.palette = palette
    }

    private var resolvedLabel: String? {
        if let badge = qualityBadge?.trimmedNilIfEmpty {
            return badge
        }
        if let track, track.isLosslessAudio {
            let ext = track.fileExtensionUpper
            if !ext.isEmpty {
                return ext
            }
        }
        return nil
    }

    package var body: some View {
        if let label = resolvedLabel {
            Text(label)
                .font(.system(size: 10.5, weight: .semibold).monospacedDigit())
                .foregroundStyle(palette.accent)
                .lineLimit(1)
                .padding(.horizontal, 7)
                .padding(.vertical, 2.5)
                .background(
                    Capsule()
                        .fill(palette.accentSoft)
                )
                .overlay(
                    Capsule()
                        .strokeBorder(palette.accent.opacity(palette.isDark ? 0.28 : 0.20), lineWidth: 0.75)
                )
        }
    }
}

package struct InteractiveScrubSlider: View {
    package let value: Double
    package let total: Double
    package let palette: CloudTunePalette
    package let touchHeight: CGFloat
    package let onPreviewChange: ((Double?) -> Void)?
    package let onSeek: (Double) -> Void

    @State private var dragFraction: Double?
    @State private var isHovered: Bool = false
    @GestureState private var isGestureActive: Bool = false

    #if os(iOS)
    package static let defaultTouchHeight: CGFloat = 32
    #else
    package static let defaultTouchHeight: CGFloat = 20
    #endif

    package init(
        value: Double,
        total: Double,
        palette: CloudTunePalette,
        touchHeight: CGFloat = Self.defaultTouchHeight,
        onPreviewChange: ((Double?) -> Void)? = nil,
        onSeek: @escaping (Double) -> Void
    ) {
        self.value = value
        self.total = total
        self.palette = palette
        self.touchHeight = max(20, touchHeight)
        self.onPreviewChange = onPreviewChange
        self.onSeek = onSeek
    }

    private var committedFraction: Double {
        guard total > 0, value.isFinite, total.isFinite else { return 0 }
        return min(1.0, max(0.0, value / total))
    }

    private var activeFraction: Double {
        dragFraction ?? committedFraction
    }

    package var body: some View {
        GeometryReader { geo in
            let width = max(1, geo.size.width)
            let isDragging = dragFraction != nil
            let isExpanded = isDragging || isHovered
            let barHeight: CGFloat = isExpanded ? 6.5 : 4.0
            let thumbSize: CGFloat = isDragging ? 13.0 : (isHovered ? 11.5 : 9.0)
            #if os(macOS)
            let thumbOpacity: Double = isExpanded ? 1.0 : 0.0
            #else
            let thumbOpacity: Double = 1.0
            #endif
            let fillWidth = width * CGFloat(activeFraction)

            ZStack(alignment: .leading) {
                Capsule()
                    .fill(palette.inkPrimary.opacity(palette.isDark ? 0.14 : 0.10))
                    .frame(height: barHeight)
                Capsule()
                    .fill(palette.accent)
                    .frame(width: max(barHeight, fillWidth), height: barHeight)
                if total > 0 {
                    Circle()
                        .fill(palette.accent)
                        .frame(width: thumbSize, height: thumbSize)
                        .overlay(Circle().strokeBorder(palette.surfacePrimary, lineWidth: 1.5))
                        .opacity(thumbOpacity)
                        .offset(x: min(max(0, fillWidth - thumbSize / 2), max(0, width - thumbSize)))
                }
            }
            .animation(.easeOut(duration: 0.14), value: isExpanded)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .updating($isGestureActive) { _, state, _ in
                        state = true
                    }
                    .onChanged { gesture in
                        guard total > 0 else { return }
                        let pct = min(1.0, max(0.0, Double(gesture.location.x / width)))
                        dragFraction = pct
                        onPreviewChange?(pct * total)
                    }
                    .onEnded { gesture in
                        guard total > 0 else {
                            dragFraction = nil
                            onPreviewChange?(nil)
                            return
                        }
                        let pct = min(1.0, max(0.0, Double(gesture.location.x / width)))
                        let targetSeconds = pct * total
                        onSeek(targetSeconds)
                        dragFraction = nil
                    }
            )
            .onChange(of: isGestureActive) { _, active in
                if !active, dragFraction != nil {
                    dragFraction = nil
                    onPreviewChange?(nil)
                }
            }
        }
        .frame(height: touchHeight)
        .contentShape(Rectangle())
        #if os(macOS)
        .onHover { hovering in
            isHovered = hovering
        }
        #endif
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("播放进度")
        .accessibilityValue("\(CloudTuneFormatters.formatClock(activeFraction * max(0, total))) / \(CloudTuneFormatters.formatClock(total))")
        .accessibilityAdjustableAction { direction in
            guard total > 0 else { return }
            let step = max(5.0, total * 0.05)
            switch direction {
            case .increment:
                onSeek(min(total, value + step))
            case .decrement:
                onSeek(max(0, value - step))
            @unknown default:
                break
            }
        }
    }
}

package enum ScrubberLayoutStyle: Sendable {
    case macHorizontal
    case iosStacked(fontSize: CGFloat)
}

/// Isolated leaf scrubber view observing ONLY `PlaybackTimeline` (`currentTime` & `duration`),
/// holding `scrubPreviewSeconds` across in-flight `seekPlayback` calls to prevent release bounce-back flicker.
package struct NowPlayingScrubberView: View {
    package let timeline: PlaybackTimeline
    package let palette: CloudTunePalette
    package let layout: ScrubberLayoutStyle
    package let onSeek: @MainActor (Double) async -> Void

    @State private var scrubPreviewSeconds: Double?
    @State private var inFlightSeekToken: UInt64 = 0
    @State private var isSeekInFlight: Bool = false
    @State private var showRemainingTime: Bool = true

    package init(
        timeline: PlaybackTimeline,
        palette: CloudTunePalette,
        layout: ScrubberLayoutStyle,
        onSeek: @escaping @MainActor (Double) async -> Void
    ) {
        self.timeline = timeline
        self.palette = palette
        self.layout = layout
        self.onSeek = onSeek
    }

    private var displayedSeconds: Double {
        scrubPreviewSeconds ?? timeline.currentTime
    }

    private var trailingDurationLabel: String {
        if showRemainingTime && timeline.duration > 0 {
            let remaining = max(0, timeline.duration - displayedSeconds)
            return "-\(CloudTuneFormatters.formatClock(remaining))"
        }
        return CloudTuneFormatters.formatClock(timeline.duration)
    }

    private func handlePreviewChange(_ preview: Double?) {
        if let preview {
            scrubPreviewSeconds = preview
        } else if !isSeekInFlight {
            scrubPreviewSeconds = nil
        }
    }

    private func commitSeek(_ targetSeconds: Double) {
        scrubPreviewSeconds = targetSeconds
        isSeekInFlight = true
        inFlightSeekToken &+= 1
        let token = inFlightSeekToken
        Task { @MainActor in
            await onSeek(targetSeconds)
            if inFlightSeekToken == token {
                isSeekInFlight = false
                scrubPreviewSeconds = nil
            }
        }
    }

    package var body: some View {
        switch layout {
        case .macHorizontal:
            HStack(spacing: 8) {
                Text(CloudTuneFormatters.formatClock(displayedSeconds))
                    .font(.system(size: 11, weight: .medium).monospacedDigit())
                    .foregroundStyle(palette.inkTertiary)
                    .lineLimit(1)
                    .frame(width: 40, alignment: .trailing)

                InteractiveScrubSlider(
                    value: displayedSeconds,
                    total: timeline.duration,
                    palette: palette,
                    touchHeight: 20,
                    onPreviewChange: handlePreviewChange,
                    onSeek: commitSeek
                )

                Button {
                    showRemainingTime.toggle()
                } label: {
                    Text(trailingDurationLabel)
                        .font(.system(size: 11, weight: .medium).monospacedDigit())
                        .foregroundStyle(palette.inkTertiary)
                        .lineLimit(1)
                        .frame(width: 46, alignment: .leading)
                        .contentShape(Rectangle())
                }
                .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 4))
            }

        case let .iosStacked(fontSize):
            VStack(spacing: 2) {
                InteractiveScrubSlider(
                    value: displayedSeconds,
                    total: timeline.duration,
                    palette: palette,
                    touchHeight: 32,
                    onPreviewChange: handlePreviewChange,
                    onSeek: commitSeek
                )
                HStack {
                    Text(CloudTuneFormatters.formatClock(displayedSeconds))
                        .lineLimit(1)
                    Spacer()
                    Button {
                        showRemainingTime.toggle()
                    } label: {
                        Text(trailingDurationLabel)
                            .lineLimit(1)
                            .padding(.vertical, 2)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 4))
                }
                .font(.system(size: fontSize).monospacedDigit())
                .foregroundStyle(palette.inkTertiary)
            }
        }
    }
}

/// Isolated leaf lyrics view observing ONLY `PlaybackTimeline` (`currentTime`) so 0.15s ticks
/// only update active line highlighting and scroll position without invalidating parent surfaces.
package struct SyncedLyricsView: View {
    package let timeline: PlaybackTimeline
    package let document: LyricsDocument
    package let isLoading: Bool
    package let palette: CloudTunePalette
    package let isImmersiveLightOnDark: Bool
    package let fontScale: CGFloat
    package let onSeek: @MainActor (Double) async -> Void

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    package init(
        timeline: PlaybackTimeline,
        document: LyricsDocument,
        isLoading: Bool = false,
        palette: CloudTunePalette,
        isImmersiveLightOnDark: Bool = false,
        fontScale: CGFloat = 1.0,
        onSeek: @escaping @MainActor (Double) async -> Void
    ) {
        self.timeline = timeline
        self.document = document
        self.isLoading = isLoading
        self.palette = palette
        self.isImmersiveLightOnDark = isImmersiveLightOnDark
        self.fontScale = max(0.75, min(1.8, fontScale))
        self.onSeek = onSeek
    }

    private var activeLineInk: Color {
        isImmersiveLightOnDark
            ? Color(red: 0xFA / 255.0, green: 0xF7 / 255.0, blue: 0xF0 / 255.0)
            : palette.inkPrimary
    }

    private var mutedInk: Color {
        isImmersiveLightOnDark
            ? Color.white.opacity(0.62)
            : palette.inkTertiary
    }

    private var rowHoverColor: Color {
        isImmersiveLightOnDark
            ? Color.white.opacity(0.08)
            : palette.rowHoverSurface
    }

    package var body: some View {
        if isLoading && document.lines.isEmpty {
            VStack(spacing: 10) {
                ProgressView()
                    .controlSize(.small)
                Text("正在加载歌词…")
                    .font(.system(size: 13.5 * fontScale, weight: .medium))
                    .foregroundStyle(mutedInk)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .padding(24)
        } else if document.lines.isEmpty {
            VStack(spacing: 8) {
                Image(systemName: "quote.bubble")
                    .font(.system(size: 24 * fontScale, weight: .light))
                    .foregroundStyle(mutedInk)
                Text("暂无歌词")
                    .font(.system(size: 14 * fontScale, weight: .semibold))
                    .foregroundStyle(activeLineInk.opacity(0.78))
                Text("支持内嵌歌词标签与同目录 .lrc 字幕")
                    .font(.system(size: 12 * fontScale))
                    .foregroundStyle(mutedInk)
                    .multilineTextAlignment(.center)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .padding(24)
        } else {
            let activeIdx = document.activeLineIndex(at: timeline.currentTime)
            ScrollViewReader { proxy in
                ScrollView(.vertical, showsIndicators: false) {
                    LazyVStack(alignment: .leading, spacing: 6 * fontScale) {
                        ForEach(Array(document.lines.enumerated()), id: \.element.id) { idx, line in
                            lyricsRow(line: line, index: idx, activeIndex: activeIdx)
                                .id(idx)
                        }
                    }
                    .padding(.vertical, 28)
                    .padding(.horizontal, 12)
                }
                .onAppear {
                    if document.isSynchronized, let activeIdx {
                        proxy.scrollTo(activeIdx, anchor: .center)
                    }
                }
                .onChange(of: activeIdx) { _, nextIdx in
                    guard document.isSynchronized, let nextIdx else { return }
                    if reduceMotion {
                        proxy.scrollTo(nextIdx, anchor: .center)
                    } else {
                        withAnimation(.easeInOut(duration: 0.32)) {
                            proxy.scrollTo(nextIdx, anchor: .center)
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func lyricsRow(line: LyricsLine, index: Int, activeIndex: Int?) -> some View {
        let isSynced = document.isSynchronized
        let isActive = isSynced && (activeIndex == index)
        let lineOpacity: Double = {
            guard isSynced else { return 0.88 }
            if isActive { return 1.0 }
            guard let activeIndex else { return index == 0 ? 0.68 : 0.44 }
            let dist = abs(index - activeIndex)
            switch dist {
            case 1: return 0.58
            case 2: return 0.40
            default: return 0.26
            }
        }()
        let primarySize: CGFloat = (isActive ? 19.5 : 15.5) * fontScale
        let secondarySize: CGFloat = (isActive ? 13.5 : 12.0) * fontScale

        let content = VStack(alignment: .leading, spacing: 4) {
            Text(line.primaryText)
                .font(.system(size: primarySize, weight: isActive ? .bold : .semibold))
                .foregroundStyle(activeLineInk)
                .fixedSize(horizontal: false, vertical: true)
            if let secondary = line.secondaryText?.trimmedNilIfEmpty {
                Text(secondary)
                    .font(.system(size: secondarySize, weight: isActive ? .medium : .regular))
                    .foregroundStyle(activeLineInk.opacity(isActive ? 0.84 : 0.72))
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .opacity(lineOpacity)
        .padding(.horizontal, 10)
        .padding(.vertical, isActive ? 9 : 7)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background {
            if isActive {
                RoundedRectangle(cornerRadius: 11, style: .continuous)
                    .fill(isImmersiveLightOnDark ? Color.white.opacity(0.09) : palette.accentSoft)
            }
        }
        .contentShape(Rectangle())
        .animation(reduceMotion ? nil : .easeOut(duration: 0.22), value: isActive)

        if let ts = line.startTimeSeconds {
            Button {
                Task { @MainActor in
                    await onSeek(ts)
                }
            } label: {
                content
            }
            .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: rowHoverColor, cornerRadius: 11, pressScale: 0.992))
        } else {
            content
        }
    }
}

package struct PrimaryActionButton: View {
    package let title: String
    package let systemImage: String?
    package let palette: CloudTunePalette
    package let minWidth: CGFloat?
    package let isDisabled: Bool
    package let action: () -> Void

    package init(
        _ title: String,
        systemImage: String? = nil,
        palette: CloudTunePalette,
        minWidth: CGFloat? = nil,
        isDisabled: Bool = false,
        action: @escaping () -> Void
    ) {
        self.title = title
        self.systemImage = systemImage
        self.palette = palette
        self.minWidth = minWidth
        self.isDisabled = isDisabled
        self.action = action
    }

    package var body: some View {
        Button(action: action) {
            HStack(spacing: 6) {
                if let systemImage {
                    Image(systemName: systemImage)
                        .font(.system(size: 13, weight: .semibold))
                }
                Text(title)
                    .font(.system(size: 14, weight: .bold))
                    .lineLimit(1)
            }
            .foregroundStyle(palette.primaryForeground)
            .frame(minWidth: minWidth)
            .padding(.horizontal, 14)
            .padding(.vertical, 9)
            .background(
                RoundedRectangle(cornerRadius: 13, style: .continuous)
                    .fill(palette.primaryGradient)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: Color.white.opacity(0.08), cornerRadius: 13))
        .disabled(isDisabled)
        .opacity(isDisabled ? 0.55 : 1.0)
    }
}

package struct SecondaryActionButton: View {
    package let title: String
    package let systemImage: String?
    package let palette: CloudTunePalette
    package let isDisabled: Bool
    package let action: () -> Void

    package init(
        _ title: String,
        systemImage: String? = nil,
        palette: CloudTunePalette,
        isDisabled: Bool = false,
        action: @escaping () -> Void
    ) {
        self.title = title
        self.systemImage = systemImage
        self.palette = palette
        self.isDisabled = isDisabled
        self.action = action
    }

    package var body: some View {
        Button(action: action) {
            HStack(spacing: 5) {
                if let systemImage {
                    Image(systemName: systemImage)
                        .font(.system(size: 12, weight: .semibold))
                }
                Text(title)
                    .font(.system(size: 13, weight: .bold))
                    .lineLimit(1)
            }
            .foregroundStyle(palette.inkPrimary)
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .fill(palette.rowSurface)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .strokeBorder(palette.accentBorder, lineWidth: 1)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 12))
        .disabled(isDisabled)
        .opacity(isDisabled ? 0.5 : 1.0)
    }
}

package struct ToggleChipButton: View {
    package let title: String
    package let systemImage: String?
    package let isActive: Bool
    package let palette: CloudTunePalette
    package let action: () -> Void

    package init(
        _ title: String,
        systemImage: String? = nil,
        isActive: Bool,
        palette: CloudTunePalette,
        action: @escaping () -> Void
    ) {
        self.title = title
        self.systemImage = systemImage
        self.isActive = isActive
        self.palette = palette
        self.action = action
    }

    package var body: some View {
        Button(action: action) {
            HStack(spacing: 5) {
                if let systemImage {
                    Image(systemName: systemImage)
                        .font(.system(size: 12, weight: .semibold))
                }
                Text(title)
                    .font(.system(size: 13, weight: .bold))
                    .lineLimit(1)
            }
            .foregroundStyle(isActive ? palette.primaryForeground : palette.inkPrimary)
            .padding(.horizontal, 13)
            .padding(.vertical, 7)
            .background(
                Capsule()
                    .fill(isActive ? AnyShapeStyle(palette.primaryGradient) : AnyShapeStyle(palette.rowSurface))
            )
            .overlay(
                Capsule()
                    .strokeBorder(isActive ? Color.clear : palette.accentBorder, lineWidth: 1)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 16))
    }
}

package struct TrackRowButton<TrailingAccessory: View>: View {
    package let track: TrackSummary
    package let isActive: Bool
    package let actionLabel: String
    package let palette: CloudTunePalette
    package let action: () -> Void
    private let hasTrailingAccessory: Bool
    private let trailingAccessory: TrailingAccessory

    package init(
        track: TrackSummary,
        isActive: Bool = false,
        actionLabel: String,
        palette: CloudTunePalette,
        action: @escaping () -> Void
    ) where TrailingAccessory == EmptyView {
        self.track = track
        self.isActive = isActive
        self.actionLabel = actionLabel
        self.palette = palette
        self.action = action
        self.hasTrailingAccessory = false
        self.trailingAccessory = EmptyView()
    }

    package init(
        track: TrackSummary,
        isActive: Bool = false,
        actionLabel: String,
        palette: CloudTunePalette,
        action: @escaping () -> Void,
        @ViewBuilder trailingAccessory: () -> TrailingAccessory
    ) {
        self.track = track
        self.isActive = isActive
        self.actionLabel = actionLabel
        self.palette = palette
        self.action = action
        self.hasTrailingAccessory = true
        self.trailingAccessory = trailingAccessory()
    }

    package var body: some View {
        HStack(spacing: 0) {
            Button(action: action) {
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text(track.name)
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(palette.inkPrimary)
                            .lineLimit(1)
                            .truncationMode(.middle)
                        Text(track.folderPath)
                            .font(.system(size: 12))
                            .foregroundStyle(palette.inkTertiary)
                            .lineLimit(1)
                            .truncationMode(.middle)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)

                    VStack(alignment: .trailing, spacing: 2) {
                        Text(CloudTuneFormatters.formatBytes(track.sizeBytes))
                            .font(.system(size: 12, weight: .medium).monospacedDigit())
                            .foregroundStyle(palette.inkTertiary)
                        Text(actionLabel)
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(isActive ? palette.accent : palette.inkSecondary)
                    }
                }
                .padding(.leading, 13)
                .padding(.trailing, hasTrailingAccessory ? 8 : 13)
                .padding(.vertical, 10)
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 13, pressScale: 0.992))

            if hasTrailingAccessory {
                trailingAccessory
                    .padding(.trailing, 10)
            }
        }
        .background(
            RoundedRectangle(cornerRadius: 13, style: .continuous)
                .fill(isActive ? palette.rowActiveSurface : palette.rowSurface)
        )
        .overlay(
            RoundedRectangle(cornerRadius: 13, style: .continuous)
                .strokeBorder(isActive ? palette.rowActiveBorder : palette.cardBorder, lineWidth: 1)
        )
    }
}

package struct FolderRowButton: View {
    package let folder: RemoteFolder
    package let palette: CloudTunePalette
    package let action: () -> Void

    package init(folder: RemoteFolder, palette: CloudTunePalette, action: @escaping () -> Void) {
        self.folder = folder
        self.palette = palette
        self.action = action
    }

    package var body: some View {
        Button(action: action) {
            HStack(spacing: 8) {
                Image(systemName: "folder.fill")
                    .font(.system(size: 13))
                    .foregroundStyle(palette.accent)
                Text(folder.name)
                    .font(.system(size: 13.5, weight: .semibold))
                    .foregroundStyle(palette.inkPrimary)
                    .lineLimit(1)
                    .truncationMode(.middle)
                Spacer(minLength: 6)
                Text("打开")
                    .font(.system(size: 12))
                    .foregroundStyle(palette.inkTertiary)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 9)
            .background(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .fill(palette.rowSurface)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .strokeBorder(palette.cardBorder, lineWidth: 1)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(InteractiveSurfaceButtonStyle(hoverOverlayColor: palette.rowHoverSurface, cornerRadius: 12, pressScale: 0.99))
    }
}

package struct TransferRowCardView: View {
    package let item: TransferStatus
    package let palette: CloudTunePalette
    package let onPause: () -> Void
    package let onResume: () -> Void
    package let onPickDirectoryAndResume: (() -> Void)?
    package let onDelete: () -> Void

    package init(
        item: TransferStatus,
        palette: CloudTunePalette,
        onPause: @escaping () -> Void,
        onResume: @escaping () -> Void,
        onPickDirectoryAndResume: (() -> Void)? = nil,
        onDelete: @escaping () -> Void
    ) {
        self.item = item
        self.palette = palette
        self.onPause = onPause
        self.onResume = onResume
        self.onPickDirectoryAndResume = onPickDirectoryAndResume
        self.onDelete = onDelete
    }

    package var body: some View {
        let pct = CloudTuneFormatters.formatPercent(transferred: item.transferredBytes, total: item.totalBytes)
        let stateSummary: String = {
            if let path = item.path, !path.isEmpty {
                return "\(item.localizedStateLabel) · \(path)"
            }
            return item.localizedStateLabel
        }()
        ViewThatFits(in: .horizontal) {
            HStack(alignment: .center, spacing: 12) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(item.label)
                        .font(.system(size: 13.5, weight: .bold))
                        .foregroundStyle(palette.inkPrimary)
                        .lineLimit(1)
                        .truncationMode(.middle)
                    Text(stateSummary)
                        .font(.system(size: 12))
                        .foregroundStyle(palette.inkTertiary)
                        .lineLimit(1)
                        .truncationMode(.middle)
                    if let pct {
                        progressBar(pct: pct)
                    }
                }
                .frame(minWidth: 200, maxWidth: .infinity, alignment: .leading)

                HStack(spacing: 6) {
                    Text("\(CloudTuneFormatters.formatBytes(item.bytesPerSecond))/s")
                        .font(.system(size: 12, weight: .medium).monospacedDigit())
                        .foregroundStyle(palette.inkTertiary)
                        .lineLimit(1)
                    if let pct {
                        Text(String(format: "%.1f%%", pct))
                            .font(.system(size: 12, weight: .semibold).monospacedDigit())
                            .foregroundStyle(palette.inkSecondary)
                            .lineLimit(1)
                    }
                    actionButtons
                }
                .fixedSize(horizontal: true, vertical: false)
            }

            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 8) {
                    Text(item.label)
                        .font(.system(size: 13.5, weight: .bold))
                        .foregroundStyle(palette.inkPrimary)
                        .lineLimit(1)
                        .truncationMode(.middle)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    Text("\(CloudTuneFormatters.formatBytes(item.bytesPerSecond))/s")
                        .font(.system(size: 12, weight: .medium).monospacedDigit())
                        .foregroundStyle(palette.inkTertiary)
                        .lineLimit(1)
                        .fixedSize(horizontal: true, vertical: false)
                }
                if let pct {
                    progressBar(pct: pct)
                }
                HStack(spacing: 8) {
                    Text(pct != nil ? "\(stateSummary) · \(String(format: "%.1f%%", pct!))" : stateSummary)
                        .font(.system(size: 12, weight: .medium).monospacedDigit())
                        .foregroundStyle(palette.inkSecondary)
                        .lineLimit(1)
                        .truncationMode(.middle)
                    Spacer(minLength: 4)
                    HStack(spacing: 6) {
                        actionButtons
                    }
                    .fixedSize(horizontal: true, vertical: false)
                }
            }
        }
        .padding(.horizontal, 13)
        .padding(.vertical, 10)
        .background(
            RoundedRectangle(cornerRadius: 13, style: .continuous)
                .fill(palette.rowSurface)
        )
        .overlay(
            RoundedRectangle(cornerRadius: 13, style: .continuous)
                .strokeBorder(palette.cardBorder, lineWidth: 1)
        )
    }

    @ViewBuilder
    private func progressBar(pct: Double) -> some View {
        GeometryReader { geo in
            ZStack(alignment: .leading) {
                Capsule().fill(palette.inkPrimary.opacity(0.09))
                Capsule()
                    .fill(palette.accent)
                    .frame(width: max(4, geo.size.width * CGFloat(pct / 100.0)))
            }
        }
        .frame(height: 6)
    }

    @ViewBuilder
    private var actionButtons: some View {
        if item.canPause {
            SecondaryActionButton("暂停", palette: palette, action: onPause)
        }
        if item.canResume {
            SecondaryActionButton("继续", palette: palette, action: onResume)
        }
        if item.kind == "download", item.state.hasPrefix("failed"), let onPickDirectoryAndResume {
            SecondaryActionButton("重选目录", palette: palette, action: onPickDirectoryAndResume)
        }
        if item.canDelete {
            SecondaryActionButton("删除", palette: palette, action: onDelete)
        }
    }
}

package struct QrCodeArtworkView: View {
    package let pngData: Data?
    package let hint: String?
    package let host: String?
    package let palette: CloudTunePalette

    package init(pngData: Data?, hint: String?, host: String?, palette: CloudTunePalette) {
        self.pngData = pngData
        self.hint = hint
        self.host = host
        self.palette = palette
    }

    package var body: some View {
        if let pngData, let image = decodePlatformImage(pngData) {
            VStack(spacing: 10) {
                image
                    .interpolation(.none)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 220, height: 220)
                    .padding(12)
                    .background(
                        RoundedRectangle(cornerRadius: 16, style: .continuous)
                            .fill(palette.qrSubstrate)
                    )
                Text("打开天翼云盘 App 扫码")
                    .font(.system(size: 14, weight: .bold))
                    .foregroundStyle(palette.inkPrimary)
                if let hint {
                    Text(hint)
                        .font(.system(size: 12.5))
                        .foregroundStyle(palette.inkTertiary)
                        .multilineTextAlignment(.center)
                }
                if let host {
                    Text(host)
                        .font(.system(size: 11.5, design: .monospaced))
                        .foregroundStyle(palette.inkTertiary)
                }
            }
            .padding(18)
            .frame(maxWidth: 320)
            .background(
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .fill(palette.surfaceElevated)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .strokeBorder(palette.cardBorder, lineWidth: 1)
            )
        } else {
            VStack(spacing: 12) {
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .fill(palette.qrSubstrate)
                    .frame(width: 220, height: 220)
                    .overlay(
                        Image(systemName: "qrcode.viewfinder")
                            .font(.system(size: 56, weight: .light))
                            .foregroundStyle(palette.qrForeground.opacity(0.65))
                    )
                Text("二维码会显示在这里")
                    .font(.system(size: 13))
                    .foregroundStyle(palette.inkTertiary)
            }
            .padding(18)
            .frame(maxWidth: 320)
            .background(
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .fill(palette.surfaceElevated)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .strokeBorder(palette.cardBorder, style: StrokeStyle(lineWidth: 1, dash: [6, 4]))
            )
        }
    }
}

#if os(macOS)
package struct AirPlayRoutePicker: NSViewRepresentable {
    package init() {}

    package func makeNSView(context: Context) -> AVRoutePickerView {
        let picker = AVRoutePickerView(frame: NSRect(x: 0, y: 0, width: 28, height: 28))
        picker.isRoutePickerButtonBordered = false
        return picker
    }

    package func updateNSView(_ nsView: AVRoutePickerView, context: Context) {}

    package func sizeThatFits(_ proposal: ProposedViewSize, nsView: AVRoutePickerView, context: Context) -> CGSize? {
        CGSize(width: 28, height: 28)
    }
}

package enum MacMenuEntry {
    case item(
        title: String,
        systemImage: String? = nil,
        isChecked: Bool = false,
        isEnabled: Bool = true,
        action: @MainActor () -> Void
    )
    case separator
}

/// Native AppKit `NSView` + `NSMenu.popUp` trigger with full rectangular hit area (never uses SwiftUI `Menu`).
package struct MacPopUpMenuButton: NSViewRepresentable {
    package let systemImage: String
    package let accessibilityTitle: String
    package let entries: () -> [MacMenuEntry]

    package init(
        systemImage: String,
        accessibilityTitle: String,
        entries: @escaping () -> [MacMenuEntry]
    ) {
        self.systemImage = systemImage
        self.accessibilityTitle = accessibilityTitle
        self.entries = entries
    }

    package func makeCoordinator() -> Coordinator {
        Coordinator(entries: entries)
    }

    package func makeNSView(context: Context) -> PopUpTriggerNSView {
        let view = PopUpTriggerNSView()
        view.configure(systemImage: systemImage, accessibilityTitle: accessibilityTitle)
        view.onTrigger = { [weak coordinator = context.coordinator] anchor in
            coordinator?.presentMenu(from: anchor)
        }
        return view
    }

    package func updateNSView(_ nsView: PopUpTriggerNSView, context: Context) {
        context.coordinator.entries = entries
        nsView.configure(systemImage: systemImage, accessibilityTitle: accessibilityTitle)
    }

    package func sizeThatFits(_ proposal: ProposedViewSize, nsView: PopUpTriggerNSView, context: Context) -> CGSize? {
        let intrinsic = nsView.intrinsicContentSize
        return CGSize(width: intrinsic.width, height: intrinsic.height)
    }

    @MainActor
    package final class Coordinator: NSObject {
        var entries: () -> [MacMenuEntry]
        private var handlers: [Int: @MainActor () -> Void] = [:]

        init(entries: @escaping () -> [MacMenuEntry]) {
            self.entries = entries
        }

        func presentMenu(from view: PopUpTriggerNSView) {
            handlers.removeAll()
            let menu = NSMenu()
            menu.autoenablesItems = false
            menu.appearance = view.effectiveAppearance
            var nextTag = 1
            for entry in entries() {
                switch entry {
                case .separator:
                    menu.addItem(.separator())
                case let .item(title, systemImage, isChecked, isEnabled, action):
                    let item = NSMenuItem(title: title, action: #selector(handleMenuItem(_:)), keyEquivalent: "")
                    item.target = self
                    item.tag = nextTag
                    item.isEnabled = isEnabled
                    item.state = isChecked ? .on : .off
                    if let systemImage, let img = NSImage(systemSymbolName: systemImage, accessibilityDescription: nil) {
                        item.image = img
                    }
                    handlers[nextTag] = action
                    nextTag += 1
                    menu.addItem(item)
                }
            }
            // `PopUpTriggerNSView.isFlipped == true`: y = bounds.height + 4 anchors 4pt BELOW the button's bottom edge.
            let anchorPoint = view.menuPopUpAnchorPoint
            _ = menu.popUp(positioning: nil, at: anchorPoint, in: view)
            view.resetInteractionState()
        }

        @objc private func handleMenuItem(_ sender: NSMenuItem) {
            handlers[sender.tag]?()
        }
    }

    package final class PopUpTriggerNSView: NSView {
        package var onTrigger: ((PopUpTriggerNSView) -> Void)?
        private var symbolName: String = "ellipsis.circle"
        package private(set) var isHovered = false {
            didSet {
                if oldValue != isHovered {
                    needsDisplay = true
                }
            }
        }
        private var isPressed = false {
            didSet {
                if oldValue != isPressed {
                    needsDisplay = true
                }
            }
        }
        private var trackingRef: NSTrackingArea?

        override package var isFlipped: Bool {
            true
        }

        package var menuPopUpAnchorPoint: NSPoint {
            NSPoint(x: 0, y: bounds.height + 4)
        }

        override package var intrinsicContentSize: NSSize {
            NSSize(width: 28, height: 28)
        }

        package func configure(systemImage: String, accessibilityTitle: String) {
            self.symbolName = systemImage
            setAccessibilityElement(true)
            setAccessibilityLabel(accessibilityTitle)
            setAccessibilityRole(.popUpButton)
            needsDisplay = true
        }

        package func resetInteractionState() {
            isPressed = false
            isHovered = false
        }

        override package func updateTrackingAreas() {
            super.updateTrackingAreas()
            if let trackingRef {
                removeTrackingArea(trackingRef)
            }
            let area = NSTrackingArea(
                rect: bounds,
                options: [.mouseEnteredAndExited, .activeAlways, .inVisibleRect],
                owner: self,
                userInfo: nil
            )
            addTrackingArea(area)
            trackingRef = area
        }

        override package func mouseEntered(with event: NSEvent) {
            isHovered = true
        }

        override package func mouseExited(with event: NSEvent) {
            resetInteractionState()
        }

        override package func mouseDown(with event: NSEvent) {
            isPressed = true
            onTrigger?(self)
            resetInteractionState()
        }

        override package func accessibilityPerformPress() -> Bool {
            onTrigger?(self)
            resetInteractionState()
            return true
        }

        override package func draw(_ dirtyRect: NSRect) {
            super.draw(dirtyRect)
            if isPressed || isHovered {
                let radius = min(bounds.width, bounds.height) * 0.25
                let path = NSBezierPath(roundedRect: bounds, xRadius: radius, yRadius: radius)
                NSColor.labelColor.withAlphaComponent(isPressed ? 0.14 : 0.08).setFill()
                path.fill()
            }
            let cfg = NSImage.SymbolConfiguration(pointSize: 13.5, weight: .medium)
                .applying(NSImage.SymbolConfiguration(paletteColors: [NSColor.secondaryLabelColor]))
            guard let symbol = NSImage(systemSymbolName: symbolName, accessibilityDescription: nil)?
                .withSymbolConfiguration(cfg) else {
                return
            }
            symbol.isTemplate = false
            let sSize = symbol.size
            let iconRect = NSRect(
                x: (bounds.width - sSize.width) / 2.0,
                y: (bounds.height - sSize.height) / 2.0,
                width: sSize.width,
                height: sSize.height
            )
            symbol.draw(in: iconRect, from: .zero, operation: .sourceOver, fraction: 1.0, respectFlipped: true, hints: nil)
        }
    }
}
#elseif os(iOS)
package struct AirPlayRoutePicker: UIViewRepresentable {
    package let tint: UIColor

    package init(tint: UIColor = .label) {
        self.tint = tint
    }

    package func makeUIView(context: Context) -> AVRoutePickerView {
        let picker = AVRoutePickerView(frame: CGRect(x: 0, y: 0, width: 34, height: 34))
        picker.prioritizesVideoDevices = false
        picker.tintColor = tint
        picker.activeTintColor = tint
        return picker
    }

    package func updateUIView(_ uiView: AVRoutePickerView, context: Context) {
        uiView.tintColor = tint
        uiView.activeTintColor = tint
    }
}
#endif
