#!/usr/bin/env swift
import CoreGraphics
import Darwin
import Foundation
import ImageIO
import UniformTypeIdentifiers

#if !CLOUDTUNE_ICON_GEN_LINKED
let scriptFileURL = URL(fileURLWithPath: CommandLine.arguments[0]).standardizedFileURL
let repoRootURL = scriptFileURL.deletingLastPathComponent().deletingLastPathComponent()
let emblemSourceURL = repoRootURL.appendingPathComponent("Sources/CloudTuneCore/CloudTuneEmblemGeometry.swift")
let tempBuildDir = FileManager.default.temporaryDirectory
    .appendingPathComponent("cloudtune-gen-icons-\(ProcessInfo.processInfo.globallyUniqueString)", isDirectory: true)
try FileManager.default.createDirectory(at: tempBuildDir, withIntermediateDirectories: true)
defer { try? FileManager.default.removeItem(at: tempBuildDir) }

let tempMainURL = tempBuildDir.appendingPathComponent("main.swift")
try FileManager.default.createSymbolicLink(at: tempMainURL, withDestinationURL: scriptFileURL)
let tempBinURL = tempBuildDir.appendingPathComponent("generate_icons_bin")

let compileProc = Process()
compileProc.executableURL = URL(fileURLWithPath: "/usr/bin/xcrun")
compileProc.arguments = [
    "swiftc", "-O", "-DCLOUDTUNE_ICON_GEN_LINKED",
    tempMainURL.path, emblemSourceURL.path,
    "-o", tempBinURL.path
]
try compileProc.run()
compileProc.waitUntilExit()
guard compileProc.terminationStatus == 0 else { exit(compileProc.terminationStatus) }

let runProc = Process()
runProc.executableURL = tempBinURL
runProc.arguments = ["--repo-root", repoRootURL.path] + Array(CommandLine.arguments.dropFirst())
try runProc.run()
runProc.waitUntilExit()
exit(runProc.terminationStatus)
#else

// MARK: - Deterministic Path Builder (Shared between CoreGraphics & SVG)

struct PathStream {
    let cgPath = CGMutablePath()
    private(set) var svgCommands: [String] = []
    private var transform: CGAffineTransform

    init(transform: CGAffineTransform = .identity) {
        self.transform = transform
    }

    private func map(_ x: Double, _ y: Double) -> CGPoint {
        CGPoint(x: x, y: y).applying(transform)
    }

    private func fmt(_ v: Double) -> String {
        String(format: "%.2f", v)
    }

    mutating func moveTo(_ x: Double, _ y: Double) {
        let p = map(x, y)
        cgPath.move(to: p)
        svgCommands.append("M\(fmt(p.x)) \(fmt(p.y))")
    }

    mutating func lineTo(_ x: Double, _ y: Double) {
        let p = map(x, y)
        cgPath.addLine(to: p)
        svgCommands.append("L\(fmt(p.x)) \(fmt(p.y))")
    }

    mutating func cubicTo(_ c1x: Double, _ c1y: Double, _ c2x: Double, _ c2y: Double, _ x: Double, _ y: Double) {
        let c1 = map(c1x, c1y)
        let c2 = map(c2x, c2y)
        let p = map(x, y)
        cgPath.addCurve(to: p, control1: c1, control2: c2)
        svgCommands.append("C\(fmt(c1.x)) \(fmt(c1.y)) \(fmt(c2.x)) \(fmt(c2.y)) \(fmt(p.x)) \(fmt(p.y))")
    }

    mutating func appendEllipticalArc(
        cx: Double, cy: Double,
        rx: Double, ry: Double,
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
            cubicTo(
                p0.0 + k * d0.0, p0.1 + k * d0.1,
                p1.0 - k * d1.0, p1.1 - k * d1.1,
                p1.0, p1.1
            )
        }
    }

    // Exact G1 rounded corner from incoming segment (prev -> corner) to outgoing (corner -> next)
    mutating func appendRoundedCorner(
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

    mutating func close() {
        cgPath.closeSubpath()
        svgCommands.append("Z")
    }

    var svgPathData: String {
        svgCommands.joined(separator: " ")
    }
}

// Continuous Apple-style squircle in [x, y, width, height]
func buildSquirclePath(rect: CGRect, radius: Double) -> PathStream {
    var s = PathStream()
    let x0 = Double(rect.minX), y0 = Double(rect.minY)
    let x1 = Double(rect.maxX), y1 = Double(rect.maxY)
    let r = min(radius, Double(min(rect.width, rect.height)) * 0.5)
    let reach = min(r * 1.18, Double(min(rect.width, rect.height)) * 0.46)
    let k = reach * 0.635

    s.moveTo(x0 + reach, y0)
    s.lineTo(x1 - reach, y0)
    s.cubicTo(x1 - reach + k, y0, x1, y0 + reach - k, x1, y0 + reach)
    s.lineTo(x1, y1 - reach)
    s.cubicTo(x1, y1 - reach + k, x1 - reach + k, y1, x1 - reach, y1)
    s.lineTo(x0 + reach, y1)
    s.cubicTo(x0 + reach - k, y1, x0, y1 - reach + k, x0, y1 - reach)
    s.lineTo(x0, y0 + reach)
    s.cubicTo(x0, y0 + reach - k, x0 + reach - k, y0, x0 + reach, y0)
    s.close()
    return s
}

// Cloud × Beamed Double Eighth-Note (♫) unified emblem in 1024×1024 space
func buildCloudDoubleNoteEmblem(transform: CGAffineTransform = .identity) -> PathStream {
    var p = PathStream(transform: transform)
    CloudTuneEmblemGeometry.emitEmblem(
        moveTo: { x, y in p.moveTo(x, y) },
        lineTo: { x, y in p.lineTo(x, y) },
        cubicTo: { c1x, c1y, c2x, c2y, x, y in p.cubicTo(c1x, c1y, c2x, c2y, x, y) },
        close: { p.close() }
    )
    return p
}

// MARK: - sRGB Color & Rendering Helpers

let srgbSpace = CGColorSpace(name: CGColorSpace.sRGB)!

func srgb(_ hex: UInt32, alpha: CGFloat = 1.0) -> CGColor {
    let r = CGFloat((hex >> 16) & 0xFF) / 255.0
    let g = CGFloat((hex >> 8) & 0xFF) / 255.0
    let b = CGFloat(hex & 0xFF) / 255.0
    return CGColor(colorSpace: srgbSpace, components: [r, g, b, alpha])!
}

func makeGradient(_ stops: [(UInt32, CGFloat, CGFloat)]) -> CGGradient {
    let colors = stops.map { srgb($0.0, alpha: $0.1) } as CFArray
    var locs = stops.map { $0.2 }
    return CGGradient(colorsSpace: srgbSpace, colors: colors, locations: &locs)!
}

enum IconVariant {
    case macOS    // 824x824 squircle (r=185) centered in 1024x1024 RGBA with soft shadow
    case iOS      // 1024x1024 100% full-bleed opaque RGB
}

func renderIconImage(pixelSize: Int, variant: IconVariant) -> CGImage {
    let alphaInfo: CGImageAlphaInfo = (variant == .iOS) ? .noneSkipLast : .premultipliedLast
    guard let ctx = CGContext(
        data: nil,
        width: pixelSize,
        height: pixelSize,
        bitsPerComponent: 8,
        bytesPerRow: pixelSize * 4,
        space: srgbSpace,
        bitmapInfo: alphaInfo.rawValue
    ) else {
        fatalError("Failed to create CGContext for size \(pixelSize)")
    }

    ctx.interpolationQuality = .high
    ctx.setAllowsAntialiasing(true)
    ctx.setShouldAntialias(true)

    if variant == .macOS {
        ctx.clear(CGRect(x: 0, y: 0, width: pixelSize, height: pixelSize))
    }

    let scale = CGFloat(pixelSize) / 1024.0
    ctx.translateBy(x: 0, y: CGFloat(pixelSize))
    ctx.scaleBy(x: scale, y: -scale)

    let tileRect: CGRect
    let artScale: CGFloat
    switch variant {
    case .macOS:
        tileRect = CGRect(x: 100, y: 100, width: 824, height: 824)
        artScale = 1.0
    case .iOS:
        tileRect = CGRect(x: 0, y: 0, width: 1024, height: 1024)
        artScale = 1.18
    }

    // 1. Tile silhouette & macOS drop shadow
    if variant == .macOS {
        let squircle = buildSquirclePath(rect: tileRect, radius: 185.0)
        ctx.saveGState()
        ctx.setShadow(
            offset: CGSize(width: 0, height: -18.0 * scale),
            blur: 28.0 * scale,
            color: srgb(0x04120E, alpha: 0.42)
        )
        ctx.addPath(squircle.cgPath)
        ctx.setFillColor(srgb(0x0B221C, alpha: 1.0))
        ctx.fillPath()
        ctx.restoreGState()

        ctx.saveGState()
        ctx.addPath(squircle.cgPath)
        ctx.clip()
    } else {
        ctx.saveGState()
        ctx.clip(to: tileRect)
    }

    // 2. Deep Emerald multi-stop base gradient (#0B221C -> #174438 -> #2A6F5B)
    let baseGrad = makeGradient([
        (0x0B221C, 1.0, 0.0),
        (0x174438, 1.0, 0.52),
        (0x2A6F5B, 1.0, 1.0),
    ])
    ctx.drawLinearGradient(
        baseGrad,
        start: CGPoint(x: tileRect.maxX - tileRect.width * 0.08, y: tileRect.maxY - tileRect.height * 0.06),
        end: CGPoint(x: tileRect.minX + tileRect.width * 0.10, y: tileRect.minY + tileRect.height * 0.08),
        options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
    )

    // 3. Top-left #58A88F soft cool-emerald highlight diffusion
    let glowCenter = CGPoint(
        x: tileRect.minX + tileRect.width * 0.24,
        y: tileRect.minY + tileRect.height * 0.20
    )
    let glowGrad = makeGradient([
        (0x58A88F, 0.46, 0.0),
        (0x58A88F, 0.16, 0.48),
        (0x58A88F, 0.0, 1.0),
    ])
    ctx.drawRadialGradient(
        glowGrad,
        startCenter: glowCenter,
        startRadius: 0,
        endCenter: glowCenter,
        endRadius: tileRect.width * 0.66,
        options: [.drawsAfterEndLocation]
    )

    // 4. Center Studio Vinyl Disc & Optical Acoustic Grooves
    let cx: CGFloat = 512.0
    let cy: CGFloat = 512.0
    let discRadius: CGFloat = 328.0 * artScale
    let discRect = CGRect(x: cx - discRadius, y: cy - discRadius, width: discRadius * 2, height: discRadius * 2)

    ctx.saveGState()
    ctx.setShadow(
        offset: CGSize(width: 0, height: -14.0 * scale),
        blur: 24.0 * scale,
        color: srgb(0x030E0B, alpha: 0.50)
    )
    ctx.setFillColor(srgb(0x091D18, alpha: 1.0))
    ctx.fillEllipse(in: discRect)
    ctx.restoreGState()

    ctx.saveGState()
    ctx.addEllipse(in: discRect)
    ctx.clip()
    let vinylGrad = makeGradient([
        (0x13382E, 1.0, 0.0),
        (0x0A201A, 1.0, 0.50),
        (0x061410, 1.0, 1.0),
    ])
    ctx.drawLinearGradient(
        vinylGrad,
        start: CGPoint(x: cx - discRadius * 0.8, y: cy - discRadius * 0.8),
        end: CGPoint(x: cx + discRadius * 0.8, y: cy + discRadius * 0.8),
        options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
    )

    let sheenGrad = makeGradient([
        (0x58A88F, 0.22, 0.0),
        (0x58A88F, 0.0, 1.0),
    ])
    ctx.drawRadialGradient(
        sheenGrad,
        startCenter: CGPoint(x: cx - discRadius * 0.42, y: cy - discRadius * 0.42),
        startRadius: 0,
        endCenter: CGPoint(x: cx - discRadius * 0.42, y: cy - discRadius * 0.42),
        endRadius: discRadius * 0.85,
        options: []
    )
    ctx.restoreGState()

    // Specular outer rim on vinyl disc
    ctx.saveGState()
    ctx.addEllipse(in: discRect)
    ctx.setLineWidth(2.6 * artScale)
    ctx.replacePathWithStrokedPath()
    ctx.clip()
    let discRimGrad = makeGradient([
        (0x9EE3CA, 0.50, 0.0),
        (0x58A88F, 0.26, 0.55),
        (0x174438, 0.16, 1.0),
    ])
    ctx.drawLinearGradient(
        discRimGrad,
        start: CGPoint(x: cx - discRadius, y: cy - discRadius),
        end: CGPoint(x: cx + discRadius, y: cy + discRadius),
        options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
    )
    ctx.restoreGState()

    // Full concentric micro-grooves
    for ratio in [0.90, 0.82, 0.74, 0.66, 0.58] as [CGFloat] {
        let r = discRadius * ratio
        ctx.setStrokeColor(srgb(0x58A88F, alpha: 0.12))
        ctx.setLineWidth(1.6 * artScale)
        ctx.strokeEllipse(in: CGRect(x: cx - r, y: cy - r, width: r * 2, height: r * 2))
    }

    // Highlighted pine-cyan & warm-gold optical groove arcs
    let grooveArcs: [(CGFloat, UInt32, CGFloat, CGFloat, Double, Double)] = [
        (0.88, 0x6BC4A6, 0.44, 3.0, 3.35, 1.20),
        (0.88, 0x6BC4A6, 0.30, 2.6, 0.20, 1.08),
        (0.80, 0xE8C27A, 0.36, 2.6, 3.50, 0.94),
        (0.80, 0xE8C27A, 0.26, 2.2, 0.35, 0.86),
        (0.72, 0x58A88F, 0.38, 2.8, 3.28, 1.10),
        (0.64, 0xF0CE8B, 0.30, 2.4, 0.28, 0.94),
    ]
    ctx.setLineCap(.round)
    for (ratio, hex, alpha, width, a0, sweep) in grooveArcs {
        var arc = PathStream()
        let r = Double(discRadius * ratio)
        arc.moveTo(Double(cx) + r * cos(a0), Double(cy) + r * sin(a0))
        arc.appendEllipticalArc(cx: Double(cx), cy: Double(cy), rx: r, ry: r, startAngle: a0, sweepAngle: sweep)
        ctx.addPath(arc.cgPath)
        ctx.setStrokeColor(srgb(hex, alpha: alpha))
        ctx.setLineWidth(width * artScale)
        ctx.strokePath()
    }

    // 5. Pearl Warm-White Cloud × Beamed Double Eighth-Note Emblem (#FAF7F0 -> #E5EFEA)
    let emblemTransform = CGAffineTransform(translationX: cx, y: cy)
        .scaledBy(x: artScale, y: artScale)
        .translatedBy(x: -cx, y: -cy)
    let emblem = buildCloudDoubleNoteEmblem(transform: emblemTransform)

    ctx.saveGState()
    ctx.setShadow(
        offset: CGSize(width: 0, height: -12.0 * scale),
        blur: 20.0 * scale,
        color: srgb(0x04130F, alpha: 0.50)
    )
    ctx.addPath(emblem.cgPath)
    ctx.setFillColor(srgb(0xFAF7F0, alpha: 1.0))
    ctx.fillPath()
    ctx.restoreGState()

    ctx.saveGState()
    ctx.addPath(emblem.cgPath)
    ctx.clip()
    let emblemGrad = makeGradient([
        (0xFAF7F0, 1.0, 0.0),
        (0xF2F6F2, 1.0, 0.55),
        (0xE5EFEA, 1.0, 1.0),
    ])
    ctx.drawLinearGradient(
        emblemGrad,
        start: CGPoint(x: cx - 180 * artScale, y: cy - 220 * artScale),
        end: CGPoint(x: cx + 190 * artScale, y: cy + 220 * artScale),
        options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
    )
    ctx.addPath(emblem.cgPath)
    ctx.setStrokeColor(srgb(0xFFFFFF, alpha: 0.76))
    ctx.setLineWidth(3.0 * artScale)
    ctx.strokePath()
    ctx.restoreGState()

    // 6. Inner edge refined highlight thin stroke
    let rimInset: CGFloat = (variant == .macOS) ? 2.0 : 12.0
    let insetRect = tileRect.insetBy(dx: rimInset, dy: rimInset)
    let innerRim = (variant == .macOS)
        ? buildSquirclePath(rect: insetRect, radius: 183.0)
        : buildSquirclePath(rect: insetRect, radius: 222.0)
    if variant == .macOS {
        ctx.saveGState()
        ctx.addPath(innerRim.cgPath)
        ctx.setLineWidth(3.0)
        ctx.replacePathWithStrokedPath()
        ctx.clip()
        let rimGrad = makeGradient([
            (0xA6E8D0, 0.48, 0.0),
            (0x58A88F, 0.20, 0.50),
            (0x0B221C, 0.12, 1.0),
        ])
        ctx.drawLinearGradient(
            rimGrad,
            start: CGPoint(x: tileRect.minX, y: tileRect.minY),
            end: CGPoint(x: tileRect.maxX, y: tileRect.maxY),
            options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
        )
        ctx.restoreGState()
    }

    ctx.restoreGState()

    guard let image = ctx.makeImage() else {
        fatalError("Failed to make CGImage for size \(pixelSize)")
    }
    return image
}

// MARK: - Lossless Optimal-Filter Level-9 PNG & ICNS Compression

private enum ZlibBridge {
    private typealias Compress2Fn = @convention(c) (
        UnsafeMutablePointer<UInt8>?,
        UnsafeMutablePointer<UInt>?,
        UnsafePointer<UInt8>?,
        UInt,
        Int32
    ) -> Int32
    private typealias CompressBoundFn = @convention(c) (UInt) -> UInt
    private typealias Crc32Fn = @convention(c) (UInt, UnsafePointer<UInt8>?, UInt32) -> UInt

    private static let handle: UnsafeMutableRawPointer? = dlopen("/usr/lib/libz.1.dylib", RTLD_LAZY)
    private static let compress2Fn: Compress2Fn = {
        let sym = dlsym(handle, "compress2")!
        return unsafeBitCast(sym, to: Compress2Fn.self)
    }()
    private static let compressBoundFn: CompressBoundFn = {
        let sym = dlsym(handle, "compressBound")!
        return unsafeBitCast(sym, to: CompressBoundFn.self)
    }()
    private static let crc32Fn: Crc32Fn = {
        let sym = dlsym(handle, "crc32")!
        return unsafeBitCast(sym, to: Crc32Fn.self)
    }()

    static func crc32(_ data: [UInt8]) -> UInt32 {
        data.withUnsafeBufferPointer { buf in
            let res = crc32Fn(0, buf.baseAddress, UInt32(buf.count))
            return UInt32(truncatingIfNeeded: res)
        }
    }

    static func compressBest(_ src: [UInt8]) throws -> [UInt8] {
        var destLen = compressBoundFn(UInt(src.count))
        var dest = [UInt8](repeating: 0, count: Int(destLen))
        let status = src.withUnsafeBufferPointer { srcBuf in
            dest.withUnsafeMutableBufferPointer { dstBuf in
                compress2Fn(dstBuf.baseAddress, &destLen, srcBuf.baseAddress, UInt(src.count), 9)
            }
        }
        guard status == 0 else {
            throw NSError(domain: "GenerateIcons", code: Int(status), userInfo: [NSLocalizedDescriptionKey: "zlib compress2 failed (\(status))"])
        }
        dest.removeSubrange(Int(destLen)..<dest.count)
        return dest
    }
}

private func paethPredictor(_ a: Int, _ b: Int, _ c: Int) -> Int {
    let p = a + b - c
    let pa = abs(p - a)
    let pb = abs(p - b)
    let pc = abs(p - c)
    if pa <= pb && pa <= pc { return a }
    return pb <= pc ? b : c
}

private func appendPNGChunk(to out: inout [UInt8], type: [UInt8], payload: [UInt8]) {
    var len = UInt32(payload.count).bigEndian
    withUnsafeBytes(of: &len) { out.append(contentsOf: $0) }
    var crcBuf = [UInt8]()
    crcBuf.reserveCapacity(4 + payload.count)
    crcBuf.append(contentsOf: type)
    crcBuf.append(contentsOf: payload)
    out.append(contentsOf: crcBuf)
    var crc = ZlibBridge.crc32(crcBuf).bigEndian
    withUnsafeBytes(of: &crc) { out.append(contentsOf: $0) }
}

private func encodeOptimalLosslessPNG(width: Int, height: Int, bytesPerPixel: Int, straightPixels: [UInt8]) throws -> Data {
    let stride = width * bytesPerPixel
    var filtered = [UInt8]()
    filtered.reserveCapacity(height * (1 + stride))
    var candidates = Array(repeating: [UInt8](repeating: 0, count: stride), count: 5)
    let zeroRow = [UInt8](repeating: 0, count: stride)

    for y in 0..<height {
        let rowStart = y * stride
        let prevStart = (y - 1) * stride
        var bestFilter = 0
        var bestScore = Int.max

        for f in 0..<5 {
            var score = 0
            for i in 0..<stride {
                let x = Int(straightPixels[rowStart + i])
                let a = i >= bytesPerPixel ? Int(straightPixels[rowStart + i - bytesPerPixel]) : 0
                let b = y > 0 ? Int(straightPixels[prevStart + i]) : Int(zeroRow[i])
                let c = (y > 0 && i >= bytesPerPixel) ? Int(straightPixels[prevStart + i - bytesPerPixel]) : 0
                let pred: Int
                switch f {
                case 0: pred = 0
                case 1: pred = a
                case 2: pred = b
                case 3: pred = (a + b) >> 1
                default: pred = paethPredictor(a, b, c)
                }
                let diff = (x - pred) & 0xFF
                candidates[f][i] = UInt8(diff)
                score += diff <= 127 ? diff : (256 - diff)
            }
            if score < bestScore {
                bestScore = score
                bestFilter = f
            }
        }
        filtered.append(UInt8(bestFilter))
        filtered.append(contentsOf: candidates[bestFilter])
    }

    let compressed = try ZlibBridge.compressBest(filtered)
    var png: [UInt8] = [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]
    var ihdr = [UInt8]()
    ihdr.reserveCapacity(13)
    var wBE = UInt32(width).bigEndian
    var hBE = UInt32(height).bigEndian
    withUnsafeBytes(of: &wBE) { ihdr.append(contentsOf: $0) }
    withUnsafeBytes(of: &hBE) { ihdr.append(contentsOf: $0) }
    ihdr.append(8) // bit depth
    ihdr.append(bytesPerPixel == 3 ? 2 : 6) // RGB or RGBA
    ihdr.append(0) // deflate
    ihdr.append(0) // adaptive filter
    ihdr.append(0) // no interlace
    appendPNGChunk(to: &png, type: Array("IHDR".utf8), payload: ihdr)
    appendPNGChunk(to: &png, type: Array("sRGB".utf8), payload: [0])
    appendPNGChunk(to: &png, type: Array("IDAT".utf8), payload: compressed)
    appendPNGChunk(to: &png, type: Array("IEND".utf8), payload: [])
    return Data(png)
}

func encodeOptimalPNGData(from image: CGImage, opaqueRGB: Bool) throws -> Data {
    let width = image.width
    let height = image.height
    var rgba = [UInt8](repeating: 0, count: width * height * 4)
    let alphaInfo: CGImageAlphaInfo = opaqueRGB ? .noneSkipLast : .premultipliedLast
    guard let ctx = CGContext(
        data: &rgba,
        width: width,
        height: height,
        bitsPerComponent: 8,
        bytesPerRow: width * 4,
        space: srgbSpace,
        bitmapInfo: alphaInfo.rawValue
    ) else {
        throw NSError(domain: "GenerateIcons", code: 3, userInfo: [NSLocalizedDescriptionKey: "Failed to read CGImage pixels"])
    }
    ctx.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))

    if opaqueRGB {
        var rgb = [UInt8](repeating: 0, count: width * height * 3)
        for i in 0..<(width * height) {
            rgb[i * 3] = rgba[i * 4]
            rgb[i * 3 + 1] = rgba[i * 4 + 1]
            rgb[i * 3 + 2] = rgba[i * 4 + 2]
        }
        return try encodeOptimalLosslessPNG(width: width, height: height, bytesPerPixel: 3, straightPixels: rgb)
    } else {
        // Un-premultiply straight alpha for lossless RGBA PNG
        for i in stride(from: 0, to: rgba.count, by: 4) {
            let a = Int(rgba[i + 3])
            if a == 0 {
                rgba[i] = 0; rgba[i + 1] = 0; rgba[i + 2] = 0
            } else if a < 255 {
                rgba[i] = UInt8(min(255, (Int(rgba[i]) * 255 + a / 2) / a))
                rgba[i + 1] = UInt8(min(255, (Int(rgba[i + 1]) * 255 + a / 2) / a))
                rgba[i + 2] = UInt8(min(255, (Int(rgba[i + 2]) * 255 + a / 2) / a))
            }
        }
        return try encodeOptimalLosslessPNG(width: width, height: height, bytesPerPixel: 4, straightPixels: rgba)
    }
}

func writePNG(_ image: CGImage, to url: URL, opaqueRGB: Bool = false) throws {
    try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
    let optimized = try encodeOptimalPNGData(from: image, opaqueRGB: opaqueRGB)
    try optimized.write(to: url, options: .atomic)
}

func optimizeICNSInPlace(at icnsURL: URL, optimizedPNGBySize: [Int: Data]) throws {
    let raw = try Data(contentsOf: icnsURL)
    guard raw.count >= 16, raw[0..<4] == Data("icns".utf8) else { return }
    let pngChunkDimensions: [String: Int] = [
        "icp4": 16, "icp5": 32, "icp6": 64, "ic07": 128, "ic08": 256,
        "ic09": 512, "ic10": 1024, "ic11": 32, "ic12": 64, "ic13": 256, "ic14": 512,
    ]
    let pngSig = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A])
    var pos = 8
    var chunks: [(Data, Data)] = []
    while pos + 8 <= raw.count {
        let tagData = raw.subdata(in: pos..<(pos + 4))
        let len = Int(raw.subdata(in: (pos + 4)..<(pos + 8)).withUnsafeBytes { $0.load(as: UInt32.self).bigEndian })
        guard len >= 8, pos + len <= raw.count else { return }
        var payload = raw.subdata(in: (pos + 8)..<(pos + len))
        pos += len
        if let tag = String(data: tagData, encoding: .ascii),
           let dim = pngChunkDimensions[tag],
           payload.starts(with: pngSig),
           let candidate = optimizedPNGBySize[dim],
           candidate.count < payload.count {
            payload = candidate
        }
        chunks.append((tagData, payload))
    }
    // Rebuild TOC chunk if present so offsets/sizes stay valid for macOS IconServices
    var tocBody = Data()
    for (tag, payload) in chunks where tag != Data("TOC ".utf8) && tag != Data("icnV".utf8) {
        tocBody.append(tag)
        var chunkLenBE = UInt32(8 + payload.count).bigEndian
        withUnsafeBytes(of: &chunkLenBE) { tocBody.append(contentsOf: $0) }
    }
    var body = Data()
    for (tag, payload) in chunks {
        let finalPayload = (tag == Data("TOC ".utf8)) ? tocBody : payload
        body.append(tag)
        var chunkLenBE = UInt32(8 + finalPayload.count).bigEndian
        withUnsafeBytes(of: &chunkLenBE) { body.append(contentsOf: $0) }
        body.append(finalPayload)
    }
    var out = Data("icns".utf8)
    var totalLenBE = UInt32(8 + body.count).bigEndian
    withUnsafeBytes(of: &totalLenBE) { out.append(contentsOf: $0) }
    out.append(body)
    try out.write(to: icnsURL, options: .atomic)
}

// MARK: - Filter-Free Pure SVG Generator (1024x1024 viewBox)

func buildPureSVG() -> String {
    let tileRect = CGRect(x: 100, y: 100, width: 824, height: 824)
    let outerSquircle = buildSquirclePath(rect: tileRect, radius: 185.0)
    let innerRim = buildSquirclePath(rect: tileRect.insetBy(dx: 2.0, dy: 2.0), radius: 183.0)
    let emblem = buildCloudDoubleNoteEmblem()
    let discR = 328.0

    let grooveArcDefs: [(Double, String, Double, Double, Double, Double)] = [
        (0.88, "#6BC4A6", 0.44, 3.0, 3.35, 1.20),
        (0.88, "#6BC4A6", 0.30, 2.6, 0.20, 1.08),
        (0.80, "#E8C27A", 0.36, 2.6, 3.50, 0.94),
        (0.80, "#E8C27A", 0.26, 2.2, 0.35, 0.86),
        (0.72, "#58A88F", 0.38, 2.8, 3.28, 1.10),
        (0.64, "#F0CE8B", 0.30, 2.4, 0.28, 0.94),
    ]
    var grooveElements: [String] = []
    for ratio in [0.90, 0.82, 0.74, 0.66, 0.58] {
        let r = String(format: "%.1f", discR * ratio)
        grooveElements.append("    <circle cx=\"512\" cy=\"512\" r=\"\(r)\" stroke=\"#58A88F\" stroke-opacity=\"0.12\" stroke-width=\"1.6\"/>")
    }
    for (ratio, color, opacity, width, a0, sweep) in grooveArcDefs {
        var arc = PathStream()
        let r = discR * ratio
        arc.moveTo(512.0 + r * cos(a0), 512.0 + r * sin(a0))
        arc.appendEllipticalArc(cx: 512.0, cy: 512.0, rx: r, ry: r, startAngle: a0, sweepAngle: sweep)
        grooveElements.append(
            "    <path d=\"\(arc.svgPathData)\" stroke=\"\(color)\" stroke-opacity=\"\(String(format: "%.2f", opacity))\" stroke-width=\"\(String(format: "%.1f", width))\" stroke-linecap=\"round\"/>"
        )
    }

    return """
    <svg width="1024" height="1024" viewBox="0 0 1024 1024" fill="none" xmlns="http://www.w3.org/2000/svg">
      <defs>
        <linearGradient id="emeraldBase" x1="858" y1="875" x2="182" y2="166" gradientUnits="userSpaceOnUse">
          <stop offset="0" stop-color="#0B221C"/>
          <stop offset="0.52" stop-color="#174438"/>
          <stop offset="1" stop-color="#2A6F5B"/>
        </linearGradient>
        <radialGradient id="emeraldGlow" cx="0" cy="0" r="1" gradientUnits="userSpaceOnUse" gradientTransform="translate(298 265) scale(544)">
          <stop offset="0" stop-color="#58A88F" stop-opacity="0.46"/>
          <stop offset="0.48" stop-color="#58A88F" stop-opacity="0.16"/>
          <stop offset="1" stop-color="#58A88F" stop-opacity="0"/>
        </radialGradient>
        <linearGradient id="vinylDisc" x1="250" y1="250" x2="774" y2="774" gradientUnits="userSpaceOnUse">
          <stop offset="0" stop-color="#13382E"/>
          <stop offset="0.5" stop-color="#0A201A"/>
          <stop offset="1" stop-color="#061410"/>
        </linearGradient>
        <radialGradient id="vinylSheen" cx="0" cy="0" r="1" gradientUnits="userSpaceOnUse" gradientTransform="translate(374 374) scale(279)">
          <stop offset="0" stop-color="#58A88F" stop-opacity="0.22"/>
          <stop offset="1" stop-color="#58A88F" stop-opacity="0"/>
        </radialGradient>
        <linearGradient id="discRim" x1="184" y1="184" x2="840" y2="840" gradientUnits="userSpaceOnUse">
          <stop offset="0" stop-color="#9EE3CA" stop-opacity="0.50"/>
          <stop offset="0.55" stop-color="#58A88F" stop-opacity="0.26"/>
          <stop offset="1" stop-color="#174438" stop-opacity="0.16"/>
        </linearGradient>
        <linearGradient id="innerRim" x1="100" y1="100" x2="924" y2="924" gradientUnits="userSpaceOnUse">
          <stop offset="0" stop-color="#A6E8D0" stop-opacity="0.48"/>
          <stop offset="0.5" stop-color="#58A88F" stop-opacity="0.20"/>
          <stop offset="1" stop-color="#0B221C" stop-opacity="0.12"/>
        </linearGradient>
        <linearGradient id="pearlEmblem" x1="332" y1="292" x2="702" y2="732" gradientUnits="userSpaceOnUse">
          <stop offset="0" stop-color="#FAF7F0"/>
          <stop offset="0.55" stop-color="#F2F6F2"/>
          <stop offset="1" stop-color="#E5EFEA"/>
        </linearGradient>
        <clipPath id="tileClip">
          <path d="\(outerSquircle.svgPathData)"/>
        </clipPath>
      </defs>
      <path d="\(outerSquircle.svgPathData)" transform="translate(0 14)" fill="#04120E" fill-opacity="0.24"/>
      <g clip-path="url(#tileClip)">
        <path d="\(outerSquircle.svgPathData)" fill="url(#emeraldBase)"/>
        <path d="\(outerSquircle.svgPathData)" fill="url(#emeraldGlow)"/>
        <circle cx="512" cy="524" r="330" fill="#030E0B" fill-opacity="0.34"/>
        <circle cx="512" cy="512" r="328" fill="url(#vinylDisc)"/>
        <circle cx="512" cy="512" r="328" fill="url(#vinylSheen)"/>
        <circle cx="512" cy="512" r="328" stroke="url(#discRim)" stroke-width="2.6"/>
    \(grooveElements.joined(separator: "\n"))
        <path d="\(emblem.svgPathData)" transform="translate(0 12)" fill="#04130F" fill-opacity="0.34"/>
        <path d="\(emblem.svgPathData)" fill="url(#pearlEmblem)" stroke="#FFFFFF" stroke-opacity="0.55" stroke-width="1.5"/>
        <path d="\(innerRim.svgPathData)" stroke="url(#innerRim)" stroke-width="3"/>
      </g>
    </svg>
    """ + "\n"
}

// MARK: - Main Pipeline

let args = Array(CommandLine.arguments.dropFirst())
if args.contains("--verify-only") {
    let previewSVG = buildPureSVG()
    let previewImg = renderIconImage(pixelSize: 64, variant: .macOS)
    guard previewSVG.contains("<svg"), previewImg.width == 64, previewImg.height == 64 else {
        fatalError("Icon generator self-verification failed")
    }
    exit(0)
}
let rootDir: URL = {
    if let idx = args.firstIndex(of: "--repo-root"), idx + 1 < args.count {
        return URL(fileURLWithPath: args[idx + 1]).standardizedFileURL
    }
    return URL(fileURLWithPath: FileManager.default.currentDirectoryPath).standardizedFileURL
}()

let svgURL = rootDir.appendingPathComponent("Packaging/Assets/app-icon.svg")
let icnsURL = rootDir.appendingPathComponent("Packaging/macos/AppIcon.icns")
let iosPNGURL = rootDir.appendingPathComponent("ios/CloudTuneIOS/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png")

var dumpIconsetDir: URL?
if let idx = args.firstIndex(of: "--dump-iconset"), idx + 1 < args.count {
    dumpIconsetDir = URL(fileURLWithPath: args[idx + 1])
}

try FileManager.default.createDirectory(at: svgURL.deletingLastPathComponent(), withIntermediateDirectories: true)
try buildPureSVG().write(to: svgURL, atomically: true, encoding: .utf8)

let iosImage = renderIconImage(pixelSize: 1024, variant: .iOS)
try writePNG(iosImage, to: iosPNGURL, opaqueRGB: true)

let tempRoot = FileManager.default.temporaryDirectory
    .appendingPathComponent("cloudtune-iconset-\(ProcessInfo.processInfo.globallyUniqueString)")
let iconsetURL = tempRoot.appendingPathComponent("AppIcon.iconset")
try FileManager.default.createDirectory(at: iconsetURL, withIntermediateDirectories: true)
defer {
    try? FileManager.default.removeItem(at: tempRoot)
}

let iconSpecs: [(String, Int)] = [
    ("icon_16x16.png", 16),
    ("icon_16x16@2x.png", 32),
    ("icon_32x32.png", 32),
    ("icon_32x32@2x.png", 64),
    ("icon_128x128.png", 128),
    ("icon_128x128@2x.png", 256),
    ("icon_256x256.png", 256),
    ("icon_256x256@2x.png", 512),
    ("icon_512x512.png", 512),
    ("icon_512x512@2x.png", 1024),
]

var cachedPNGBySize: [Int: Data] = [:]
for (filename, px) in iconSpecs {
    let pngData: Data
    if let existing = cachedPNGBySize[px] {
        pngData = existing
    } else {
        let img = renderIconImage(pixelSize: px, variant: .macOS)
        let encoded = try encodeOptimalPNGData(from: img, opaqueRGB: false)
        cachedPNGBySize[px] = encoded
        pngData = encoded
    }
    try pngData.write(to: iconsetURL.appendingPathComponent(filename), options: .atomic)
    if let dumpDir = dumpIconsetDir {
        try FileManager.default.createDirectory(at: dumpDir, withIntermediateDirectories: true)
        try pngData.write(to: dumpDir.appendingPathComponent(filename), options: .atomic)
    }
}

try FileManager.default.createDirectory(at: icnsURL.deletingLastPathComponent(), withIntermediateDirectories: true)
let proc = Process()
proc.executableURL = URL(fileURLWithPath: "/usr/bin/iconutil")
proc.arguments = ["-c", "icns", iconsetURL.path, "-o", icnsURL.path]
try proc.run()
proc.waitUntilExit()
guard proc.terminationStatus == 0 else {
    fatalError("iconutil failed with exit status \(proc.terminationStatus)")
}
try optimizeICNSInPlace(at: icnsURL, optimizedPNGBySize: cachedPNGBySize)

print("Generated CloudTune Emerald Studio icons:")
print("  SVG : \(svgURL.path)")
print("  macOS: \(icnsURL.path)")
print("  iOS : \(iosPNGURL.path)")
#endif
