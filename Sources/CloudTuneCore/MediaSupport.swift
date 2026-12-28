import AVFoundation
import CoreFoundation
import CoreGraphics
@preconcurrency import CoreImage
import CryptoKit
import Foundation
import ImageIO
import UniformTypeIdentifiers
#if canImport(MediaPlayer)
import MediaPlayer
#endif
#if os(macOS)
import AppKit
#elseif os(iOS)
import UIKit
#endif

package struct ParsedAudioMetadata: Equatable, Sendable {
    package var title: String?
    package var artist: String?
    package var album: String?
    package var artworkData: Data?
    package var embeddedLyrics: String?
    package var sampleRateHz: Int?
    package var bitDepth: Int?
    package var channels: Int?
    package var durationSeconds: Double?
    package var codecLabel: String?
    package var qualityBadge: String?

    package init(
        title: String? = nil,
        artist: String? = nil,
        album: String? = nil,
        artworkData: Data? = nil,
        embeddedLyrics: String? = nil,
        sampleRateHz: Int? = nil,
        bitDepth: Int? = nil,
        channels: Int? = nil,
        durationSeconds: Double? = nil,
        codecLabel: String? = nil,
        qualityBadge: String? = nil
    ) {
        self.title = title
        self.artist = artist
        self.album = album
        self.artworkData = artworkData
        self.embeddedLyrics = embeddedLyrics
        self.sampleRateHz = sampleRateHz
        self.bitDepth = bitDepth
        self.channels = channels
        self.durationSeconds = durationSeconds
        self.codecLabel = codecLabel
        self.qualityBadge = qualityBadge
    }
}

private extension String.Encoding {
    static let gb18030 = String.Encoding(
        rawValue: CFStringConvertEncodingToNSStringEncoding(CFStringEncoding(CFStringEncodings.GB_18030_2000.rawValue))
    )
}

package enum QRCodeGenerator {
    private static let sRGBColorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()

    /// Fixed warm-parchment `#F6F1E8` substrate and deep-pine `#13271F` modules across light & dark themes.
    package static func generatePNGData(content: String, dimension: Int = 512) -> Data? {
        guard !content.isEmpty,
              let filter = CIFilter(name: "CIQRCodeGenerator") else {
            return nil
        }
        filter.setValue(Data(content.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let rawImage = filter.outputImage,
              let colorFilter = CIFilter(name: "CIFalseColor") else { return nil }
        colorFilter.setValue(rawImage, forKey: kCIInputImageKey)
        // Dark modules: #13271F, Light substrate: #F6F1E8
        colorFilter.setValue(CIColor(red: 0x13 / 255.0, green: 0x27 / 255.0, blue: 0x1F / 255.0, alpha: 1.0), forKey: "inputColor0")
        colorFilter.setValue(CIColor(red: 0xF6 / 255.0, green: 0xF1 / 255.0, blue: 0xE8 / 255.0, alpha: 1.0), forKey: "inputColor1")

        guard let colored = colorFilter.outputImage else { return nil }
        let scale = max(1.0, CGFloat(dimension) / max(1.0, colored.extent.width))
        let scaled = colored.transformed(by: CGAffineTransform(scaleX: scale, y: scale))

        // Only the login screen needs this, so the GPU context is not kept around.
        return CIContext(options: [.useSoftwareRenderer: false])
            .pngRepresentation(of: scaled, format: .RGBA8, colorSpace: sRGBColorSpace)
    }
}

package enum AudioMetadataReader {
    private static let initialPrefixReadBytes = 64 * 1024
    private static let richPrefixReadCapBytes = 16 * 1024 * 1024
    private static let trailingMoovMaxBytes = 16 * 1024 * 1024

    /// Inspects the first bytes (typically 64 KiB) to determine the exact prefix length needed
    /// to cover audio metadata headers (ID3v2 / FLAC metadata blocks / front-moov MP4 / WAV).
    /// Returns `nil` when container header length cannot be determined from the prefix.
    /// Returns `0` when the container clearly places metadata at EOF (e.g. MP4 `mdat` before `moov`),
    /// signalling that reading more prefix bytes will not yield further header metadata.
    package static func estimateMetadataPrefixEnd(from prefix: Data, maxCap: Int = richPrefixReadCapBytes) -> Int? {
        let count = prefix.count
        guard count >= 12 else { return nil }
        return prefix.withUnsafeBytes { rawBuf -> Int? in
            let b = rawBuf.bindMemory(to: UInt8.self)
            // 1. ID3v2 header
            if b[0] == 0x49 && b[1] == 0x44 && b[2] == 0x33 { // "ID3"
                let flags = b[5]
                let syncsafe = (Int(b[6] & 0x7F) << 21)
                    | (Int(b[7] & 0x7F) << 14)
                    | (Int(b[8] & 0x7F) << 7)
                    | Int(b[9] & 0x7F)
                let footer = (flags & 0x10) != 0 ? 10 : 0
                let id3End = 10 + syncsafe + footer
                // Include a small 8 KiB margin after ID3 for MP3 frame / FLAC STREAMINFO
                return min(maxCap, id3End + 8192)
            }
            // 2. FLAC metadata block chain
            if b[0] == 0x66 && b[1] == 0x4C && b[2] == 0x61 && b[3] == 0x43 { // "fLaC"
                var pos = 4
                while pos + 4 <= count {
                    let headerByte = b[pos]
                    let isLast = (headerByte & 0x80) != 0
                    let blockLen = (Int(b[pos + 1]) << 16) | (Int(b[pos + 2]) << 8) | Int(b[pos + 3])
                    let nextPos = pos + 4 + blockLen
                    if isLast {
                        return min(maxCap, nextPos)
                    }
                    if nextPos > count {
                        // Exact end of this metadata block is known even though not yet buffered
                        return min(maxCap, nextPos + 4096)
                    }
                    pos = nextPos
                }
                return nil
            }
            // 3. MP4 / M4A box header walk
            if b[4] == 0x66 && b[5] == 0x74 && b[6] == 0x79 && b[7] == 0x70 { // "ftyp"
                var pos = 0
                while pos + 8 <= count {
                    let sz32 = (UInt64(b[pos]) << 24) | (UInt64(b[pos + 1]) << 16) | (UInt64(b[pos + 2]) << 8) | UInt64(b[pos + 3])
                    let type0 = b[pos + 4], type1 = b[pos + 5], type2 = b[pos + 6], type3 = b[pos + 7]
                    var boxSize = sz32
                    if boxSize == 1 {
                        guard pos + 16 <= count else { return nil }
                        boxSize = 0
                        for i in 0..<8 { boxSize = (boxSize << 8) | UInt64(b[pos + 8 + i]) }
                        if boxSize < 16 { break }
                    } else if boxSize == 0 {
                        boxSize = UInt64(count - pos)
                    } else if boxSize < 8 {
                        break
                    }
                    let isMoov = (type0 == 0x6D && type1 == 0x6F && type2 == 0x6F && type3 == 0x76)
                    let isMdat = (type0 == 0x6D && type1 == 0x64 && type2 == 0x61 && type3 == 0x74)
                    if isMoov {
                        let (endPos, overflow) = UInt64(pos).addingReportingOverflow(boxSize)
                        if overflow {
                            return nil
                        }
                        return Int(min(UInt64(max(0, maxCap)), endPos))
                    }
                    if isMdat {
                        // Trailing moov — no point reading further prefix bytes
                        return 0
                    }
                    if boxSize > UInt64(count - pos) {
                        return nil
                    }
                    pos += Int(boxSize)
                }
                return nil
            }
            // 4. RIFF / WAV
            if b[0] == 0x52 && b[1] == 0x49 && b[2] == 0x46 && b[3] == 0x46 { // "RIFF"
                return min(count, initialPrefixReadBytes)
            }
            return nil
        }
    }

    package static func formatSampleRateKHz(_ hz: Int) -> String {
        guard hz > 0 else { return "" }
        if hz % 1000 == 0 {
            return "\(hz / 1000) kHz"
        }
        let tenths = Int((Double(hz) / 100.0).rounded())
        if tenths % 10 == 0 {
            return "\(tenths / 10) kHz"
        }
        return "\(tenths / 10).\(tenths % 10) kHz"
    }

    package static func formatLosslessQualityBadge(bitDepth: Int?, sampleRateHz: Int?, codec: String) -> String {
        let rateLabel = sampleRateHz.map(formatSampleRateKHz) ?? ""
        if let bitDepth, bitDepth > 0, !rateLabel.isEmpty {
            return "\(bitDepth)-bit / \(rateLabel) · \(codec)"
        }
        if !rateLabel.isEmpty {
            return "\(rateLabel) · \(codec)"
        }
        return codec
    }

    package static func readRichMetadata(
        from fileURL: URL,
        fallbackTitle: String,
        fallbackAlbum: String,
        maxArtworkPixelSize: Int = 1600
    ) async -> (nowPlaying: NowPlayingMetadata, parsed: ParsedAudioMetadata) {
        let defaultTitle = fallbackTitle.isEmpty
            ? Cloud189Protocol.cleanedDisplayTitle(fromFileName: fileURL.lastPathComponent)
            : fallbackTitle
        let defaultAlbum = fallbackAlbum.isEmpty ? "CloudTune" : fallbackAlbum
        var parsed = ParsedAudioMetadata()

        if FileManager.default.fileExists(atPath: fileURL.path) {
            if let fh = try? FileHandle(forReadingFrom: fileURL) {
                defer { try? fh.close() }
                let totalSize = (try? fh.seekToEnd()) ?? 0
                try? fh.seek(toOffset: 0)
                let firstReadLen = Int(min(totalSize, UInt64(initialPrefixReadBytes)))
                if firstReadLen > 0, var prefix = try? fh.read(upToCount: firstReadLen), !prefix.isEmpty {
                    let desiredTotal: Int = {
                        if let estimated = estimateMetadataPrefixEnd(from: prefix, maxCap: richPrefixReadCapBytes) {
                            if estimated == 0 {
                                return prefix.count
                            }
                            return Int(min(totalSize, UInt64(max(prefix.count, estimated))))
                        }
                        // Unknown container header size: expand conservatively up to 256 KiB first
                        return Int(min(totalSize, UInt64(256 * 1024)))
                    }()
                    if desiredTotal > prefix.count,
                       let extra = try? fh.read(upToCount: desiredTotal - prefix.count),
                       !extra.isEmpty {
                        prefix.append(extra)
                    }
                    parsed = parsePrefixData(
                        prefix,
                        fileName: fileURL.lastPathComponent,
                        maxArtworkPixelSize: maxArtworkPixelSize
                    )
                    // If FLAC/ID3 still lacks artwork or title because a larger header extended past initial estimate, expand once up to cap
                    if totalSize > UInt64(prefix.count),
                       prefix.count < richPrefixReadCapBytes,
                       !isMP4Signature(prefix),
                       (parsed.artworkData == nil || parsed.qualityBadge == nil),
                       let refinedEnd = estimateMetadataPrefixEnd(from: prefix, maxCap: richPrefixReadCapBytes),
                       refinedEnd > prefix.count {
                        let extraCap = Int(min(totalSize, UInt64(refinedEnd))) - prefix.count
                        if extraCap > 0, let more = try? fh.read(upToCount: extraCap), !more.isEmpty {
                            prefix.append(more)
                            parsed = parsePrefixData(
                                prefix,
                                fileName: fileURL.lastPathComponent,
                                maxArtworkPixelSize: maxArtworkPixelSize
                            )
                        }
                    }
                    if totalSize > UInt64(prefix.count),
                       isMP4Signature(prefix),
                       (parsed.qualityBadge == nil || parsed.title == nil || parsed.artworkData == nil || parsed.durationSeconds == nil),
                       let trailingMoov = readTrailingMP4MoovIfPresent(handle: fh, fileSize: totalSize) {
                        var moovParsed = ParsedAudioMetadata()
                        trailingMoov.withUnsafeBytes { rawBuf in
                            let bytes = rawBuf.bindMemory(to: UInt8.self)
                            parseMP4MoovPayload(
                                bytes: bytes,
                                payloadStart: 0,
                                payloadEnd: bytes.count,
                                maxArtworkPixelSize: maxArtworkPixelSize,
                                into: &moovParsed
                            )
                        }
                        mergeParsedMetadata(base: &parsed, supplement: moovParsed)
                    }
                }
            }

            let needsAssetMetadata = parsed.title == nil
                || parsed.artist == nil
                || parsed.album == nil
                || parsed.artworkData == nil
                || parsed.durationSeconds == nil

            if needsAssetMetadata {
                let asset = AVURLAsset(url: fileURL)
                if let metadata = try? await asset.load(.commonMetadata) {
                    for item in metadata {
                        guard let key = item.commonKey else { continue }
                        switch key {
                        case .commonKeyTitle where parsed.title == nil:
                            if let val = (try? await item.load(.stringValue))?.trimmedNilIfEmpty {
                                parsed.title = val
                            }
                        case .commonKeyArtist where parsed.artist == nil:
                            if let val = (try? await item.load(.stringValue))?.trimmedNilIfEmpty {
                                parsed.artist = val
                            }
                        case .commonKeyAlbumName where parsed.album == nil:
                            if let val = (try? await item.load(.stringValue))?.trimmedNilIfEmpty {
                                parsed.album = val
                            }
                        case .commonKeyArtwork where parsed.artworkData == nil:
                            if let data = try? await item.load(.dataValue), !data.isEmpty {
                                parsed.artworkData = compactArtworkData(data, maxPixelSize: maxArtworkPixelSize)
                            }
                        default:
                            break
                        }
                    }
                }
                if parsed.embeddedLyrics == nil,
                   let assetLyrics = (try? await asset.load(.lyrics))?.trimmedNilIfEmpty {
                    parsed.embeddedLyrics = assetLyrics
                }
                if parsed.durationSeconds == nil,
                   let cmDuration = try? await asset.load(.duration) {
                    let secs = CMTimeGetSeconds(cmDuration)
                    if secs.isFinite && secs > 0 {
                        parsed.durationSeconds = secs
                    }
                }
            }
        }

        let resolvedTitle = parsed.title?.trimmedNilIfEmpty ?? defaultTitle
        let resolvedArtist = parsed.artist?.trimmedNilIfEmpty
        let resolvedAlbum = parsed.album?.trimmedNilIfEmpty ?? defaultAlbum
        let nowPlaying = NowPlayingMetadata(
            title: resolvedTitle,
            artist: resolvedArtist,
            album: resolvedAlbum,
            artworkData: parsed.artworkData
        )
        return (nowPlaying: nowPlaying, parsed: parsed)
    }

    package static func parsePrefixData(
        _ data: Data,
        fileName: String,
        maxArtworkPixelSize: Int = 1600
    ) -> ParsedAudioMetadata {
        guard data.count >= 4 else { return ParsedAudioMetadata() }
        return data.withUnsafeBytes { rawBuf in
            let bytes = rawBuf.bindMemory(to: UInt8.self)
            var out = ParsedAudioMetadata()
            if matchesASCII(bytes, at: 0, "fLaC") {
                parseFLAC(bytes: bytes, startOffset: 0, maxArtworkPixelSize: maxArtworkPixelSize, into: &out)
            } else if matchesASCII(bytes, at: 0, "ID3") {
                let afterID3 = parseID3v2(bytes: bytes, startOffset: 0, maxArtworkPixelSize: maxArtworkPixelSize, into: &out)
                if let afterID3, afterID3 + 4 <= bytes.count {
                    if matchesASCII(bytes, at: afterID3, "fLaC") {
                        var flacOut = ParsedAudioMetadata()
                        parseFLAC(bytes: bytes, startOffset: afterID3, maxArtworkPixelSize: maxArtworkPixelSize, into: &flacOut)
                        mergeParsedMetadata(base: &flacOut, supplement: out)
                        out = flacOut
                    } else if matchesASCII(bytes, at: afterID3, "RIFF") {
                        var wavOut = ParsedAudioMetadata()
                        parseWAV(bytes: bytes, startOffset: afterID3, maxArtworkPixelSize: maxArtworkPixelSize, into: &wavOut)
                        mergeParsedMetadata(base: &wavOut, supplement: out)
                        out = wavOut
                    } else {
                        parseMP3FrameIfPresent(bytes: bytes, startOffset: afterID3, fileName: fileName, into: &out)
                    }
                } else if fileName.lowercased().hasSuffix(".mp3") {
                    out.codecLabel = out.codecLabel ?? "MP3"
                    out.qualityBadge = out.qualityBadge ?? "MP3"
                }
            } else if matchesASCII(bytes, at: 0, "RIFF") {
                parseWAV(bytes: bytes, startOffset: 0, maxArtworkPixelSize: maxArtworkPixelSize, into: &out)
            } else if isMP4HeaderBytes(bytes) {
                parseMP4Atoms(bytes: bytes, start: 0, end: bytes.count, maxArtworkPixelSize: maxArtworkPixelSize, into: &out)
            } else if fileName.lowercased().hasSuffix(".mp3") {
                parseMP3FrameIfPresent(bytes: bytes, startOffset: 0, fileName: fileName, into: &out)
            }
            return out
        }
    }

    package static func compactArtworkData(_ rawArtwork: Data, maxPixelSize: Int = 1024) -> Data {
        guard !rawArtwork.isEmpty,
              let source = CGImageSourceCreateWithData(
                  rawArtwork as CFData,
                  [kCGImageSourceShouldCache: false] as CFDictionary
              ) else {
            return rawArtwork
        }

        var originalMaxDimension: Int?
        if let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
           let width = (props[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue,
           let height = (props[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue,
           width > 0,
           height > 0 {
            let maxDim = max(width, height)
            originalMaxDimension = maxDim
            if maxDim <= maxPixelSize && rawArtwork.count <= 256 * 1024 {
                return rawArtwork
            }
        }

        let thumbOptions: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixelSize
        ]
        guard let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, thumbOptions as CFDictionary)
                ?? CGImageSourceCreateImageAtIndex(source, 0, nil) else {
            return rawArtwork
        }
        if originalMaxDimension == nil,
           max(cgImage.width, cgImage.height) < maxPixelSize,
           rawArtwork.count <= 256 * 1024 {
            return rawArtwork
        }

        let hasAlpha: Bool = switch cgImage.alphaInfo {
        case .first, .last, .premultipliedFirst, .premultipliedLast, .alphaOnly:
            true
        case .none, .noneSkipFirst, .noneSkipLast:
            false
        @unknown default:
            false
        }

        let output = NSMutableData()
        let typeIdentifier = (hasAlpha ? UTType.png.identifier : UTType.jpeg.identifier) as CFString
        guard let destination = CGImageDestinationCreateWithData(output, typeIdentifier, 1, nil) else {
            return rawArtwork
        }
        let properties: CFDictionary? = hasAlpha
            ? nil
            : ([kCGImageDestinationLossyCompressionQuality: 0.85] as CFDictionary)
        CGImageDestinationAddImage(destination, cgImage, properties)
        guard CGImageDestinationFinalize(destination), output.length > 0 else {
            return rawArtwork
        }
        return output as Data
    }

    private static func mergeParsedMetadata(base: inout ParsedAudioMetadata, supplement: ParsedAudioMetadata) {
        if base.title == nil { base.title = supplement.title }
        if base.artist == nil { base.artist = supplement.artist }
        if base.album == nil { base.album = supplement.album }
        if base.artworkData == nil { base.artworkData = supplement.artworkData }
        if base.embeddedLyrics == nil { base.embeddedLyrics = supplement.embeddedLyrics }
        if base.sampleRateHz == nil { base.sampleRateHz = supplement.sampleRateHz }
        if base.bitDepth == nil { base.bitDepth = supplement.bitDepth }
        if base.channels == nil { base.channels = supplement.channels }
        if base.durationSeconds == nil { base.durationSeconds = supplement.durationSeconds }
        if base.codecLabel == nil { base.codecLabel = supplement.codecLabel }
        if base.qualityBadge == nil { base.qualityBadge = supplement.qualityBadge }
    }

    private static func matchesASCII(_ bytes: UnsafeBufferPointer<UInt8>, at offset: Int, _ ascii: StaticString) -> Bool {
        let len = ascii.utf8CodeUnitCount
        guard offset >= 0, len <= bytes.count - offset else { return false }
        return ascii.withUTF8Buffer { target in
            for i in 0..<len where bytes[offset + i] != target[i] {
                return false
            }
            return true
        }
    }

    private static func sliceData(_ bytes: UnsafeBufferPointer<UInt8>, start: Int, count: Int) -> Data {
        guard count > 0, start >= 0, count <= bytes.count - start, let base = bytes.baseAddress else {
            return Data()
        }
        return Data(bytes: base.advanced(by: start), count: count)
    }

    private static func readU16BE(_ b: UnsafeBufferPointer<UInt8>, at p: Int) -> UInt16 {
        (UInt16(b[p]) << 8) | UInt16(b[p + 1])
    }

    private static func readU16LE(_ b: UnsafeBufferPointer<UInt8>, at p: Int) -> UInt16 {
        UInt16(b[p]) | (UInt16(b[p + 1]) << 8)
    }

    private static func readU24BE(_ b: UnsafeBufferPointer<UInt8>, at p: Int) -> Int {
        (Int(b[p]) << 16) | (Int(b[p + 1]) << 8) | Int(b[p + 2])
    }

    private static func readU32BE(_ b: UnsafeBufferPointer<UInt8>, at p: Int) -> UInt32 {
        (UInt32(b[p]) << 24) | (UInt32(b[p + 1]) << 16) | (UInt32(b[p + 2]) << 8) | UInt32(b[p + 3])
    }

    private static func readU32LE(_ b: UnsafeBufferPointer<UInt8>, at p: Int) -> UInt32 {
        UInt32(b[p]) | (UInt32(b[p + 1]) << 8) | (UInt32(b[p + 2]) << 16) | (UInt32(b[p + 3]) << 24)
    }

    private static func readU64BE(_ b: UnsafeBufferPointer<UInt8>, at p: Int) -> UInt64 {
        (UInt64(readU32BE(b, at: p)) << 32) | UInt64(readU32BE(b, at: p + 4))
    }

    private static func readSynchsafe32(_ b: UnsafeBufferPointer<UInt8>, at p: Int) -> Int {
        ((Int(b[p]) & 0x7F) << 21)
            | ((Int(b[p + 1]) & 0x7F) << 14)
            | ((Int(b[p + 2]) & 0x7F) << 7)
            | (Int(b[p + 3]) & 0x7F)
    }

    private static func parseFLAC(
        bytes: UnsafeBufferPointer<UInt8>,
        startOffset: Int,
        maxArtworkPixelSize: Int,
        into out: inout ParsedAudioMetadata
    ) {
        guard startOffset >= 0, 4 <= bytes.count - startOffset, matchesASCII(bytes, at: startOffset, "fLaC") else { return }
        out.codecLabel = "FLAC"
        var pos = startOffset + 4
        var fallbackAlbumArtist: String?
        var fallbackUnsyncedLyrics: String?
        var bestPicType: UInt32 = UInt32.max

        while 4 <= bytes.count - pos {
            let headerByte = bytes[pos]
            let isLast = (headerByte & 0x80) != 0
            let blockType = headerByte & 0x7F
            if blockType == 127 { break }
            let blockLen = readU24BE(bytes, at: pos + 1)
            let blockStart = pos + 4
            let isTruncated = blockLen > bytes.count - blockStart
            let availableEnd = isTruncated ? bytes.count : (blockStart + blockLen)

            switch blockType {
            case 0: // STREAMINFO (34 bytes)
                if blockLen >= 34 && 34 <= bytes.count - blockStart {
                    let b10 = Int(bytes[blockStart + 10])
                    let b11 = Int(bytes[blockStart + 11])
                    let b12 = Int(bytes[blockStart + 12])
                    let b13 = Int(bytes[blockStart + 13])
                    let sampleRate = (b10 << 12) | (b11 << 4) | (b12 >> 4)
                    let channels = ((b12 >> 1) & 0x07) + 1
                    let bitDepth = (((b12 & 0x01) << 4) | (b13 >> 4)) + 1
                    let totalSamples = (UInt64(b13 & 0x0F) << 32) | UInt64(readU32BE(bytes, at: blockStart + 14))
                    if sampleRate > 0 {
                        out.sampleRateHz = sampleRate
                        out.channels = channels
                        out.bitDepth = bitDepth
                        if totalSamples > 0 {
                            out.durationSeconds = Double(totalSamples) / Double(sampleRate)
                        }
                        out.qualityBadge = formatLosslessQualityBadge(
                            bitDepth: bitDepth,
                            sampleRateHz: sampleRate,
                            codec: "FLAC"
                        )
                    }
                }
            case 4: // VORBIS_COMMENT (LE lengths)
                var p = blockStart
                if 4 <= availableEnd - p {
                    let vendorLen = Int(readU32LE(bytes, at: p))
                    p += 4
                    if vendorLen >= 0, vendorLen <= availableEnd - p {
                        p += vendorLen
                        if 4 <= availableEnd - p {
                            let count = Int(readU32LE(bytes, at: p))
                            p += 4
                            if count > 0 {
                                for _ in 0..<min(count, 4096) {
                                    guard 4 <= availableEnd - p else { break }
                                    let entryLen = Int(readU32LE(bytes, at: p))
                                    p += 4
                                    guard entryLen >= 0, entryLen <= availableEnd - p else { break }
                                    let entryData = sliceData(bytes, start: p, count: entryLen)
                                    p += entryLen
                                    guard let text = String(data: entryData, encoding: .utf8),
                                          let eq = text.firstIndex(of: "=") else { continue }
                                    let key = text[..<eq].trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
                                    let rawVal = String(text[text.index(after: eq)...])
                                    guard let trimmedVal = rawVal.trimmedNilIfEmpty else { continue }
                                    switch key {
                                    case "TITLE":
                                        if out.title == nil { out.title = trimmedVal }
                                    case "ARTIST":
                                        if out.artist == nil { out.artist = trimmedVal }
                                    case "ALBUMARTIST", "ALBUM ARTIST":
                                        if fallbackAlbumArtist == nil { fallbackAlbumArtist = trimmedVal }
                                    case "ALBUM":
                                        if out.album == nil { out.album = trimmedVal }
                                    case "LYRICS", "SYNCEDLYRICS":
                                        if out.embeddedLyrics == nil { out.embeddedLyrics = trimmedVal }
                                    case "UNSYNCEDLYRICS":
                                        if fallbackUnsyncedLyrics == nil { fallbackUnsyncedLyrics = trimmedVal }
                                    default:
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            case 6: // PICTURE (BE fields; require full block in prefix)
                if !isTruncated {
                    let blockEnd = blockStart + blockLen
                    var p = blockStart
                    if 8 <= blockEnd - p {
                        let picType = readU32BE(bytes, at: p)
                        let mimeLen = Int(readU32BE(bytes, at: p + 4))
                        p += 8
                        if mimeLen >= 0, mimeLen <= blockEnd - p {
                            p += mimeLen
                            if 4 <= blockEnd - p {
                                let descLen = Int(readU32BE(bytes, at: p))
                                p += 4
                                if descLen >= 0, descLen <= blockEnd - p {
                                    p += descLen
                                    if 20 <= blockEnd - p {
                                        p += 16 // width, height, depth, colors
                                        let picLen = Int(readU32BE(bytes, at: p))
                                        p += 4
                                        if picLen > 0, picLen <= blockEnd - p {
                                            let shouldReplace = out.artworkData == nil || (picType == 3 && bestPicType != 3)
                                            if shouldReplace {
                                                let rawPic = sliceData(bytes, start: p, count: picLen)
                                                out.artworkData = compactArtworkData(rawPic, maxPixelSize: maxArtworkPixelSize)
                                                bestPicType = picType
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            default:
                break
            }

            if isTruncated || isLast { break }
            pos = blockStart + blockLen
        }

        if out.artist == nil { out.artist = fallbackAlbumArtist }
        if out.embeddedLyrics == nil { out.embeddedLyrics = fallbackUnsyncedLyrics }
        if out.qualityBadge == nil { out.qualityBadge = "FLAC" }
    }

    private static func parseWAV(
        bytes: UnsafeBufferPointer<UInt8>,
        startOffset: Int,
        maxArtworkPixelSize: Int,
        into out: inout ParsedAudioMetadata
    ) {
        guard startOffset >= 0,
              12 <= bytes.count - startOffset,
              matchesASCII(bytes, at: startOffset, "RIFF"),
              matchesASCII(bytes, at: startOffset + 8, "WAVE") else { return }
        out.codecLabel = "WAV"
        var pos = startOffset + 12
        var byteRate: UInt64 = 0

        while 8 <= bytes.count - pos {
            let chunkSizeU32 = readU32LE(bytes, at: pos + 4)
            let chunkSize = Int(chunkSizeU32)
            let dataStart = pos + 8

            if matchesASCII(bytes, at: pos, "fmt ") {
                if chunkSize >= 16, 16 <= bytes.count - dataStart {
                    let audioFormat = readU16LE(bytes, at: dataStart)
                    let channels = Int(readU16LE(bytes, at: dataStart + 2))
                    let sampleRate = Int(readU32LE(bytes, at: dataStart + 4))
                    byteRate = UInt64(readU32LE(bytes, at: dataStart + 8))
                    var bitsPerSample = Int(readU16LE(bytes, at: dataStart + 14))
                    if audioFormat == 0xFFFE, chunkSize >= 26, 20 <= bytes.count - dataStart {
                        let validBits = Int(readU16LE(bytes, at: dataStart + 18))
                        if validBits > 0 { bitsPerSample = validBits }
                    }
                    if channels > 0 { out.channels = channels }
                    if sampleRate > 0 { out.sampleRateHz = sampleRate }
                    if bitsPerSample > 0 { out.bitDepth = bitsPerSample }
                    out.qualityBadge = formatLosslessQualityBadge(
                        bitDepth: out.bitDepth,
                        sampleRateHz: out.sampleRateHz,
                        codec: "WAV"
                    )
                }
            } else if matchesASCII(bytes, at: pos, "data") {
                let dataBytes = UInt64(chunkSizeU32)
                if dataBytes > 0 {
                    if byteRate > 0 {
                        out.durationSeconds = Double(dataBytes) / Double(byteRate)
                    } else if let sr = out.sampleRateHz, let ch = out.channels, let bd = out.bitDepth, sr > 0, ch > 0, bd > 0 {
                        let computedRate = Double(sr) * Double(ch) * Double(bd) / 8.0
                        if computedRate > 0 {
                            out.durationSeconds = Double(dataBytes) / computedRate
                        }
                    }
                }
            } else if matchesASCII(bytes, at: pos, "ID3 ") || matchesASCII(bytes, at: pos, "id3 ") {
                if dataStart < bytes.count {
                    let id3Slice = sliceData(bytes, start: dataStart, count: min(chunkSize, bytes.count - dataStart))
                    id3Slice.withUnsafeBytes { subRaw in
                        let subBytes = subRaw.bindMemory(to: UInt8.self)
                        _ = parseID3v2(bytes: subBytes, startOffset: 0, maxArtworkPixelSize: maxArtworkPixelSize, into: &out)
                    }
                }
            }

            let pad = chunkSize & 1
            guard chunkSize >= 0, chunkSize <= bytes.count - dataStart, pad <= bytes.count - (dataStart + chunkSize) else {
                break
            }
            pos = dataStart + chunkSize + pad
        }
        if out.qualityBadge == nil { out.qualityBadge = "WAV" }
    }

    private static func deunsynchronise(_ data: Data) -> Data {
        guard !data.isEmpty else { return data }
        var out = Data()
        out.reserveCapacity(data.count)
        data.withUnsafeBytes { raw in
            let b = raw.bindMemory(to: UInt8.self)
            var i = 0
            while i < b.count {
                out.append(b[i])
                if b[i] == 0xFF && i + 1 < b.count && b[i + 1] == 0x00 {
                    i += 2
                } else {
                    i += 1
                }
            }
        }
        return out
    }

    private static func findID3NullTerminator(_ b: UnsafeBufferPointer<UInt8>, from start: Int, end: Int, encoding: UInt8) -> (textEnd: Int, afterNull: Int) {
        if encoding == 1 || encoding == 2 {
            var i = start
            while i + 1 < end {
                if b[i] == 0 && b[i + 1] == 0 {
                    return (i, i + 2)
                }
                i += 2
            }
            return (end, end)
        } else {
            var i = start
            while i < end {
                if b[i] == 0 {
                    return (i, i + 1)
                }
                i += 1
            }
            return (end, end)
        }
    }

    /// ID3 encoding 0 means Latin-1, but older Chinese taggers wrote GBK (and some wrote UTF-8) under that marker.
    private static func decodeLegacyText(_ raw: Data) -> String? {
        if raw.contains(where: { $0 >= 0x80 }) {
            if let utf8 = String(data: raw, encoding: .utf8) { return utf8 }
            if looksLikeGBK(raw), let chinese = String(data: raw, encoding: .gb18030) { return chinese }
        }
        return String(data: raw, encoding: .isoLatin1)
    }

    /// Accented Latin-1 letters also form valid GBK pairs ("ÇÃ" in "CANÇÃO"), so a common Chinese character alone
    /// is not enough: something Western text rarely has must back it up.
    private static func looksLikeGBK(_ raw: Data) -> Bool {
        let bytes = [UInt8](raw)
        var hasCommonHanzi = false
        // Four non-ASCII bytes in a row, or a common character built from a byte that is a symbol in Latin-1.
        var hasUnlikelyLatin1 = false
        var previousPairEnd = -1
        var index = 0
        while index + 1 < bytes.count {
            guard bytes[index] >= 0x81, bytes[index + 1] >= 0x40 else {
                index += 1
                continue
            }
            let (lead, trail) = (bytes[index], bytes[index + 1])
            if (0xB0...0xD7).contains(lead), trail >= 0xA1 {
                hasCommonHanzi = true
                if lead < 0xC0 || trail < 0xC0 { hasUnlikelyLatin1 = true }
            }
            if previousPairEnd == index, bytes[index - 1] >= 0x80, trail >= 0x80 { hasUnlikelyLatin1 = true }
            index += 2
            previousPairEnd = index
        }
        guard hasCommonHanzi else { return false }
        // 0x80–0x9F are control codes in Latin-1.
        return hasUnlikelyLatin1
            || bytes.contains { (0x80...0x9F).contains($0) }
            || !bytes.contains { (0x41...0x5A).contains($0) || (0x61...0x7A).contains($0) }
    }

    private static func decodeID3String(_ b: UnsafeBufferPointer<UInt8>, start: Int, end: Int, encoding: UInt8, joinNullSeparated: Bool = true) -> String? {
        guard end > start else { return nil }
        let raw = sliceData(b, start: start, count: end - start)
        let decoded: String?
        switch encoding {
        case 1:
            if raw.count >= 2 {
                let b0 = raw[raw.startIndex]
                let b1 = raw[raw.index(after: raw.startIndex)]
                if b0 == 0xFF && b1 == 0xFE {
                    decoded = String(data: raw.dropFirst(2), encoding: .utf16LittleEndian)
                } else if b0 == 0xFE && b1 == 0xFF {
                    decoded = String(data: raw.dropFirst(2), encoding: .utf16BigEndian)
                } else {
                    decoded = String(data: raw, encoding: .utf16) ?? String(data: raw, encoding: .utf16LittleEndian)
                }
            } else {
                decoded = nil
            }
        case 2:
            decoded = String(data: raw, encoding: .utf16BigEndian)
        case 3:
            decoded = String(data: raw, encoding: .utf8)
        default:
            decoded = decodeLegacyText(raw)
        }
        guard var s = decoded else { return nil }
        while s.last == "\0" { s.removeLast() }
        if joinNullSeparated && s.contains("\0") {
            s = s.split(separator: "\0").map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }.joined(separator: " / ")
        } else {
            s = s.replacingOccurrences(of: "\0", with: "")
        }
        return s.trimmedNilIfEmpty
    }

    @discardableResult
    private static func parseID3v2(
        bytes: UnsafeBufferPointer<UInt8>,
        startOffset: Int,
        maxArtworkPixelSize: Int,
        into out: inout ParsedAudioMetadata
    ) -> Int? {
        guard startOffset >= 0,
              10 <= bytes.count - startOffset,
              matchesASCII(bytes, at: startOffset, "ID3") else { return nil }
        let major = Int(bytes[startOffset + 3])
        guard major == 2 || major == 3 || major == 4 else { return nil }
        let flags = bytes[startOffset + 5]
        let tagSize = readSynchsafe32(bytes, at: startOffset + 6)
        let hasFooter = major == 4 && (flags & 0x10) != 0
        let totalTagEnd = startOffset + 10 + tagSize + (hasFooter ? 10 : 0)

        let bodyAvailable = min(tagSize, bytes.count - (startOffset + 10))
        guard bodyAvailable > 0 else { return totalTagEnd }

        let tagLevelUnsync = (flags & 0x80) != 0
        let rawBody = sliceData(bytes, start: startOffset + 10, count: bodyAvailable)
        let effectiveBody = (tagLevelUnsync && major <= 3) ? deunsynchronise(rawBody) : rawBody

        var fallbackAlbumArtist: String?
        var bestPicType: UInt8 = UInt8.max

        effectiveBody.withUnsafeBytes { bodyRaw in
            let b = bodyRaw.bindMemory(to: UInt8.self)
            var pos = 0
            if (flags & 0x40) != 0, major >= 3, 4 <= b.count {
                if major == 4 {
                    let extSize = readSynchsafe32(b, at: 0)
                    if extSize >= 6 && extSize <= b.count { pos = extSize } else { return }
                } else {
                    let extSize = Int(readU32BE(b, at: 0))
                    if extSize >= 0 && extSize <= b.count - 4 { pos = 4 + extSize } else { return }
                }
            }

            if major == 2 {
                while 6 <= b.count - pos {
                    if b[pos] == 0 { break }
                    guard let frameID = String(data: sliceData(b, start: pos, count: 3), encoding: .ascii),
                          frameID.unicodeScalars.allSatisfy({ $0.isASCII && (CharacterSet.uppercaseLetters.contains($0) || CharacterSet.decimalDigits.contains($0)) }) else {
                        break
                    }
                    let frameSize = readU24BE(b, at: pos + 3)
                    let payloadStart = pos + 6
                    guard frameSize > 0, frameSize <= b.count - payloadStart else { break }
                    let payloadEnd = payloadStart + frameSize
                    parseID3FramePayload(
                        frameID: frameID,
                        isV22: true,
                        b: b,
                        start: payloadStart,
                        end: payloadEnd,
                        maxArtworkPixelSize: maxArtworkPixelSize,
                        fallbackAlbumArtist: &fallbackAlbumArtist,
                        bestPicType: &bestPicType,
                        into: &out
                    )
                    pos = payloadEnd
                }
            } else {
                while 10 <= b.count - pos {
                    if b[pos] == 0 { break }
                    guard let frameID = String(data: sliceData(b, start: pos, count: 4), encoding: .ascii),
                          frameID.unicodeScalars.allSatisfy({ $0.isASCII && (CharacterSet.uppercaseLetters.contains($0) || CharacterSet.decimalDigits.contains($0)) }) else {
                        break
                    }
                    let frameSize: Int
                    if major == 4 && (b[pos + 4] & 0x80) == 0 && (b[pos + 5] & 0x80) == 0 && (b[pos + 6] & 0x80) == 0 && (b[pos + 7] & 0x80) == 0 {
                        frameSize = readSynchsafe32(b, at: pos + 4)
                    } else {
                        frameSize = Int(readU32BE(b, at: pos + 4))
                    }
                    let flag2 = b[pos + 9]
                    let payloadStart = pos + 10
                    guard frameSize > 0, frameSize <= b.count - payloadStart else { break }
                    let payloadEnd = payloadStart + frameSize
                    pos = payloadEnd

                    let isCompressedOrEncrypted: Bool = major == 4
                        ? ((flag2 & 0x0C) != 0)
                        : ((flag2 & 0xC0) != 0)
                    if isCompressedOrEncrypted { continue }

                    var fStart = payloadStart
                    let hasGroupID = major == 4 ? ((flag2 & 0x40) != 0) : ((flag2 & 0x20) != 0)
                    if hasGroupID {
                        guard fStart + 1 <= payloadEnd else { continue }
                        fStart += 1
                    }
                    if major == 4 && (flag2 & 0x01) != 0 {
                        guard fStart + 4 <= payloadEnd else { continue }
                        fStart += 4
                    }
                    let needsUnsync = major == 4 && (tagLevelUnsync || (flag2 & 0x02) != 0)
                    if needsUnsync {
                        let unsynced = deunsynchronise(sliceData(b, start: fStart, count: payloadEnd - fStart))
                        unsynced.withUnsafeBytes { uRaw in
                            let ub = uRaw.bindMemory(to: UInt8.self)
                            parseID3FramePayload(
                                frameID: frameID,
                                isV22: false,
                                b: ub,
                                start: 0,
                                end: ub.count,
                                maxArtworkPixelSize: maxArtworkPixelSize,
                                fallbackAlbumArtist: &fallbackAlbumArtist,
                                bestPicType: &bestPicType,
                                into: &out
                            )
                        }
                    } else {
                        parseID3FramePayload(
                            frameID: frameID,
                            isV22: false,
                            b: b,
                            start: fStart,
                            end: payloadEnd,
                            maxArtworkPixelSize: maxArtworkPixelSize,
                            fallbackAlbumArtist: &fallbackAlbumArtist,
                            bestPicType: &bestPicType,
                            into: &out
                        )
                    }
                }
            }
        }

        if out.artist == nil { out.artist = fallbackAlbumArtist }
        return totalTagEnd
    }

    private static func parseID3FramePayload(
        frameID: String,
        isV22: Bool,
        b: UnsafeBufferPointer<UInt8>,
        start: Int,
        end: Int,
        maxArtworkPixelSize: Int,
        fallbackAlbumArtist: inout String?,
        bestPicType: inout UInt8,
        into out: inout ParsedAudioMetadata
    ) {
        guard end > start else { return }
        switch frameID {
        case "TIT2", "TT2":
            if out.title == nil {
                out.title = decodeID3String(b, start: start + 1, end: end, encoding: b[start])
            }
        case "TPE1", "TP1":
            if out.artist == nil {
                out.artist = decodeID3String(b, start: start + 1, end: end, encoding: b[start])
            }
        case "TPE2", "TP2":
            if fallbackAlbumArtist == nil {
                fallbackAlbumArtist = decodeID3String(b, start: start + 1, end: end, encoding: b[start])
            }
        case "TALB", "TAL":
            if out.album == nil {
                out.album = decodeID3String(b, start: start + 1, end: end, encoding: b[start])
            }
        case "USLT", "ULT":
            guard out.embeddedLyrics == nil, end - start > 4 else { return }
            let enc = b[start]
            let descStart = start + 4 // skip enc(1) + lang(3)
            let (_, lyricsStart) = findID3NullTerminator(b, from: descStart, end: end, encoding: enc)
            if lyricsStart < end {
                out.embeddedLyrics = decodeID3String(b, start: lyricsStart, end: end, encoding: enc, joinNullSeparated: false)
            }
        case "APIC", "PIC":
            let enc = b[start]
            var p = start + 1
            if isV22 {
                guard p + 4 <= end else { return }
                p += 3 // 3-byte image format ("PNG"/"JPG")
            } else {
                let (_, afterMime) = findID3NullTerminator(b, from: p, end: end, encoding: 0)
                p = afterMime
            }
            guard p + 1 <= end else { return }
            let picType = b[p]
            p += 1
            let (_, imgStart) = findID3NullTerminator(b, from: p, end: end, encoding: enc)
            guard imgStart < end else { return }
            let shouldReplace = out.artworkData == nil || (picType == 3 && bestPicType != 3)
            if shouldReplace {
                let rawPic = sliceData(b, start: imgStart, count: end - imgStart)
                out.artworkData = compactArtworkData(rawPic, maxPixelSize: maxArtworkPixelSize)
                bestPicType = picType
            }
        default:
            break
        }
    }

    private static func parseMP3FrameIfPresent(
        bytes: UnsafeBufferPointer<UInt8>,
        startOffset: Int,
        fileName: String,
        into out: inout ParsedAudioMetadata
    ) {
        let scanEnd = min(bytes.count, startOffset + 8192)
        var p = max(0, startOffset)
        while p + 4 <= scanEnd {
            let b0 = bytes[p]
            let b1 = bytes[p + 1]
            if b0 == 0xFF && (b1 & 0xE0) == 0xE0 {
                let versionBits = (b1 >> 3) & 0x03
                let layerBits = (b1 >> 1) & 0x03
                let b2 = bytes[p + 2]
                let bitrateIdx = Int((b2 >> 4) & 0x0F)
                let srIdx = Int((b2 >> 2) & 0x03)
                let chanMode = (bytes[p + 3] >> 6) & 0x03
                if versionBits != 1 && layerBits == 1 && bitrateIdx > 0 && bitrateIdx < 15 && srIdx < 3 {
                    let baseSR = switch srIdx {
                    case 0: 44_100
                    case 1: 48_000
                    default: 32_000
                    }
                    let sr = switch versionBits {
                    case 3: baseSR
                    case 2: baseSR / 2
                    default: baseSR / 4
                    }
                    let kbpsTableMPEG1L3 = [0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320]
                    let kbpsTableMPEG2L3 = [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160]
                    let kbps = (versionBits == 3 ? kbpsTableMPEG1L3 : kbpsTableMPEG2L3)[bitrateIdx]
                    out.sampleRateHz = out.sampleRateHz ?? sr
                    out.channels = out.channels ?? (chanMode == 3 ? 1 : 2)
                    out.codecLabel = "MP3"
                    out.qualityBadge = kbps > 0 ? "\(kbps) kbps · MP3" : "\(formatSampleRateKHz(sr)) · MP3"
                    return
                }
            }
            p += 1
        }
        if fileName.lowercased().hasSuffix(".mp3") {
            out.codecLabel = out.codecLabel ?? "MP3"
            out.qualityBadge = out.qualityBadge ?? "MP3"
        }
    }

    private static func isMP4Signature(_ data: Data) -> Bool {
        guard data.count >= 8 else { return false }
        return data.withUnsafeBytes { raw in
            isMP4HeaderBytes(raw.bindMemory(to: UInt8.self))
        }
    }

    private static func isMP4HeaderBytes(_ b: UnsafeBufferPointer<UInt8>) -> Bool {
        guard b.count >= 8 else { return false }
        return matchesASCII(b, at: 4, "ftyp")
            || matchesASCII(b, at: 4, "moov")
            || matchesASCII(b, at: 4, "free")
            || matchesASCII(b, at: 4, "skip")
            || matchesASCII(b, at: 4, "wide")
    }

    private static func readMP4AtomHeader(_ b: UnsafeBufferPointer<UInt8>, at pos: Int, limit: Int) -> (headerSize: Int, totalSize: UInt64, typeOffset: Int)? {
        guard pos >= 0, 8 <= limit - pos else { return nil }
        let rawSize = UInt64(readU32BE(b, at: pos))
        if rawSize == 1 {
            guard 16 <= limit - pos else { return nil }
            let largeSize = readU64BE(b, at: pos + 8)
            guard largeSize >= 16 else { return nil }
            return (16, largeSize, pos + 4)
        } else if rawSize == 0 {
            return (8, UInt64(limit - pos), pos + 4)
        } else {
            guard rawSize >= 8 else { return nil }
            return (8, rawSize, pos + 4)
        }
    }

    private static func readTrailingMP4MoovIfPresent(handle: FileHandle, fileSize: UInt64) -> Data? {
        var offset: UInt64 = 0
        var hops = 0
        while offset <= fileSize && fileSize - offset >= 8 && hops < 64 {
            hops += 1
            do {
                try handle.seek(toOffset: offset)
                guard let hdr = try handle.read(upToCount: 16), hdr.count >= 8 else { return nil }
                let info: (hdrLen: UInt64, boxSize: UInt64, isMoov: Bool)? = hdr.withUnsafeBytes { raw in
                    let b = raw.bindMemory(to: UInt8.self)
                    let sz32 = UInt64(readU32BE(b, at: 0))
                    let isMoov = matchesASCII(b, at: 4, "moov")
                    if sz32 == 1 {
                        guard b.count >= 16 else { return nil }
                        let sz64 = readU64BE(b, at: 8)
                        guard sz64 >= 16 else { return nil }
                        return (16, sz64, isMoov)
                    } else if sz32 == 0 {
                        return (8, fileSize - offset, isMoov)
                    } else {
                        guard sz32 >= 8 else { return nil }
                        return (8, sz32, isMoov)
                    }
                }
                guard let info else { return nil }
                if info.isMoov {
                    let payloadSize = info.boxSize - info.hdrLen
                    guard payloadSize > 0,
                          payloadSize <= UInt64(trailingMoovMaxBytes),
                          info.boxSize <= fileSize - offset else { return nil }
                    try handle.seek(toOffset: offset + info.hdrLen)
                    return try handle.read(upToCount: Int(payloadSize))
                }
                guard info.boxSize <= fileSize - offset else { return nil }
                offset += info.boxSize
            } catch {
                return nil
            }
        }
        return nil
    }

    private static func parseMP4Atoms(
        bytes: UnsafeBufferPointer<UInt8>,
        start: Int,
        end: Int,
        maxArtworkPixelSize: Int,
        into out: inout ParsedAudioMetadata
    ) {
        var pos = start
        while let hdr = readMP4AtomHeader(bytes, at: pos, limit: end) {
            let payloadStart = pos + hdr.headerSize
            let clampedEnd: Int
            let isTruncated: Bool
            if hdr.totalSize > UInt64(end - pos) {
                clampedEnd = end
                isTruncated = true
            } else {
                clampedEnd = pos + Int(hdr.totalSize)
                isTruncated = false
            }
            if matchesASCII(bytes, at: hdr.typeOffset, "moov") && clampedEnd > payloadStart {
                parseMP4MoovPayload(
                    bytes: bytes,
                    payloadStart: payloadStart,
                    payloadEnd: clampedEnd,
                    maxArtworkPixelSize: maxArtworkPixelSize,
                    into: &out
                )
            }
            if isTruncated || clampedEnd <= pos { break }
            pos = clampedEnd
        }
    }

    private static func parseMP4MoovPayload(
        bytes: UnsafeBufferPointer<UInt8>,
        payloadStart: Int,
        payloadEnd: Int,
        maxArtworkPixelSize: Int,
        into out: inout ParsedAudioMetadata
    ) {
        var fallbackAlbumArtist: String?
        var pos = payloadStart
        while let hdr = readMP4AtomHeader(bytes, at: pos, limit: payloadEnd) {
            let childStart = pos + hdr.headerSize
            let isTrunc = hdr.totalSize > UInt64(payloadEnd - pos)
            let childEnd = isTrunc ? payloadEnd : (pos + Int(hdr.totalSize))
            guard childEnd >= childStart else { break }

            if matchesASCII(bytes, at: hdr.typeOffset, "mvhd") && !isTrunc {
                parseMP4DurationAtom(bytes: bytes, start: childStart, end: childEnd, into: &out)
            } else if matchesASCII(bytes, at: hdr.typeOffset, "trak") {
                parseMP4Container(bytes: bytes, start: childStart, end: childEnd) { tOff, cStart, cEnd, cTrunc in
                    if matchesASCII(bytes, at: tOff, "mdia") {
                        parseMP4Container(bytes: bytes, start: cStart, end: cEnd) { mOff, mStart, mEnd, mTrunc in
                            if matchesASCII(bytes, at: mOff, "mdhd") && !mTrunc {
                                parseMP4DurationAtom(bytes: bytes, start: mStart, end: mEnd, into: &out)
                            } else if matchesASCII(bytes, at: mOff, "minf") {
                                parseMP4Container(bytes: bytes, start: mStart, end: mEnd) { iOff, iStart, iEnd, _ in
                                    if matchesASCII(bytes, at: iOff, "stbl") {
                                        parseMP4Container(bytes: bytes, start: iStart, end: iEnd) { sOff, sStart, sEnd, sTrunc in
                                            if matchesASCII(bytes, at: sOff, "stsd") && !sTrunc {
                                                parseMP4Stsd(bytes: bytes, start: sStart, end: sEnd, into: &out)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if matchesASCII(bytes, at: hdr.typeOffset, "udta") {
                parseMP4Container(bytes: bytes, start: childStart, end: childEnd) { uOff, uStart, uEnd, _ in
                    if matchesASCII(bytes, at: uOff, "meta") {
                        let metaChildrenStart: Int = {
                            guard uStart + 8 <= uEnd else { return uStart }
                            if readU32BE(bytes, at: uStart) == 0 { return uStart + 4 }
                            return uStart
                        }()
                        parseMP4Container(bytes: bytes, start: metaChildrenStart, end: uEnd) { kOff, kStart, kEnd, _ in
                            if matchesASCII(bytes, at: kOff, "ilst") {
                                parseMP4Ilst(
                                    bytes: bytes,
                                    start: kStart,
                                    end: kEnd,
                                    maxArtworkPixelSize: maxArtworkPixelSize,
                                    fallbackAlbumArtist: &fallbackAlbumArtist,
                                    into: &out
                                )
                            }
                        }
                    }
                }
            }

            if isTrunc || childEnd <= pos { break }
            pos = childEnd
        }
        if out.artist == nil { out.artist = fallbackAlbumArtist }
    }

    private static func parseMP4Container(
        bytes: UnsafeBufferPointer<UInt8>,
        start: Int,
        end: Int,
        visitor: (_ typeOffset: Int, _ payloadStart: Int, _ payloadEnd: Int, _ isTruncated: Bool) -> Void
    ) {
        var pos = start
        while let hdr = readMP4AtomHeader(bytes, at: pos, limit: end) {
            let pStart = pos + hdr.headerSize
            let isTrunc = hdr.totalSize > UInt64(end - pos)
            let pEnd = isTrunc ? end : (pos + Int(hdr.totalSize))
            if pEnd > pStart {
                visitor(hdr.typeOffset, pStart, pEnd, isTrunc)
            }
            if isTrunc || pEnd <= pos { break }
            pos = pEnd
        }
    }

    private static func parseMP4DurationAtom(bytes: UnsafeBufferPointer<UInt8>, start: Int, end: Int, into out: inout ParsedAudioMetadata) {
        // `mvhd` comes first and covers the whole movie; chapter and video tracks can differ by fractions of a second.
        guard out.durationSeconds == nil, 20 <= end - start else { return }
        let version = bytes[start]
        if version == 0 {
            let timescale = readU32BE(bytes, at: start + 12)
            let duration = readU32BE(bytes, at: start + 16)
            if timescale > 0 && duration > 0 && duration != UInt32.max {
                out.durationSeconds = Double(duration) / Double(timescale)
            }
        } else if version == 1 && 32 <= end - start {
            let timescale = readU32BE(bytes, at: start + 20)
            let duration = readU64BE(bytes, at: start + 24)
            if timescale > 0 && duration > 0 && duration != UInt64.max {
                out.durationSeconds = Double(duration) / Double(timescale)
            }
        }
    }

    private static func parseMP4Stsd(bytes: UnsafeBufferPointer<UInt8>, start: Int, end: Int, into out: inout ParsedAudioMetadata) {
        guard 16 <= end - start else { return }
        let entryCount = readU32BE(bytes, at: start + 4)
        guard entryCount >= 1 else { return }
        let entryPos = start + 8
        guard let hdr = readMP4AtomHeader(bytes, at: entryPos, limit: end) else { return }
        let entryEnd = min(end, entryPos + Int(min(hdr.totalSize, UInt64(end - entryPos))))
        let fmtOff = hdr.typeOffset
        let isALAC = matchesASCII(bytes, at: fmtOff, "alac")
        let isMP4A = matchesASCII(bytes, at: fmtOff, "mp4a")
        guard isALAC || isMP4A else { return }

        let bodyStart = entryPos + hdr.headerSize // 28-byte AudioSampleEntry header starts here
        guard 28 <= entryEnd - bodyStart else { return }
        let soundVersion = readU16BE(bytes, at: bodyStart + 8)
        var channels = Int(readU16BE(bytes, at: bodyStart + 16))
        var sampleSize = Int(readU16BE(bytes, at: bodyStart + 18))
        var sampleRate = Int(readU32BE(bytes, at: bodyStart + 24) >> 16)

        var subBoxesStart = bodyStart + 28
        if soundVersion == 1 {
            subBoxesStart += 16
        } else if soundVersion == 2 && 64 <= entryEnd - bodyStart {
            let srBits = readU64BE(bytes, at: bodyStart + 32)
            let srDouble = Double(bitPattern: srBits)
            if srDouble.isFinite,
               srDouble >= 1.0,
               srDouble <= Double(Int32.max),
               let exactRate = Int(exactly: srDouble.rounded()),
               exactRate > 0 {
                sampleRate = exactRate
            }
            channels = Int(readU32BE(bytes, at: bodyStart + 40))
            subBoxesStart += 36
        }

        if isALAC {
            if subBoxesStart < entryEnd {
                parseMP4Container(bytes: bytes, start: subBoxesStart, end: entryEnd) { cOff, cStart, cEnd, cTrunc in
                    // Inner 'alac' specific config FullBox: 4-byte version/flags + 24-byte ALACSpecificConfig
                    if matchesASCII(bytes, at: cOff, "alac"), !cTrunc, 28 <= cEnd - cStart {
                        let cfg = cStart + 4
                        let bd = Int(bytes[cfg + 5])
                        let ch = Int(bytes[cfg + 9])
                        let sr = Int(readU32BE(bytes, at: cfg + 20))
                        if bd > 0 { sampleSize = bd }
                        if ch > 0 { channels = ch }
                        if sr > 0 { sampleRate = sr }
                    }
                }
            }
            if sampleRate > 0 { out.sampleRateHz = sampleRate }
            if sampleSize > 0 { out.bitDepth = sampleSize }
            if channels > 0 { out.channels = channels }
            out.codecLabel = "ALAC"
            out.qualityBadge = formatLosslessQualityBadge(bitDepth: out.bitDepth, sampleRateHz: out.sampleRateHz, codec: "ALAC")
        } else if isMP4A {
            if sampleRate > 0 { out.sampleRateHz = sampleRate }
            if channels > 0 { out.channels = channels }
            out.codecLabel = "AAC"
            out.qualityBadge = "AAC · M4A"
        }
    }

    private static func parseMP4Ilst(
        bytes: UnsafeBufferPointer<UInt8>,
        start: Int,
        end: Int,
        maxArtworkPixelSize: Int,
        fallbackAlbumArtist: inout String?,
        into out: inout ParsedAudioMetadata
    ) {
        parseMP4Container(bytes: bytes, start: start, end: end) { itemTypeOff, itemStart, itemEnd, _ in
            guard 4 <= bytes.count - itemTypeOff else { return }
            let t0 = bytes[itemTypeOff]
            let t1 = bytes[itemTypeOff + 1]
            let t2 = bytes[itemTypeOff + 2]
            let t3 = bytes[itemTypeOff + 3]

            parseMP4Container(bytes: bytes, start: itemStart, end: itemEnd) { dOff, dStart, dEnd, dTrunc in
                guard !dTrunc, matchesASCII(bytes, at: dOff, "data"), 8 < dEnd - dStart else { return }
                let typeIndicator = readU32BE(bytes, at: dStart)
                let valStart = dStart + 8
                let valLen = dEnd - valStart
                guard valLen > 0 else { return }

                if t0 == 0x63 && t1 == 0x6F && t2 == 0x76 && t3 == 0x72 { // covr
                    if out.artworkData == nil {
                        let rawPic = sliceData(bytes, start: valStart, count: valLen)
                        out.artworkData = compactArtworkData(rawPic, maxPixelSize: maxArtworkPixelSize)
                    }
                    return
                }

                let rawText = sliceData(bytes, start: valStart, count: valLen)
                let decoded = (typeIndicator == 2
                    ? String(data: rawText, encoding: .utf16BigEndian)
                    : String(data: rawText, encoding: .utf8))?.trimmedNilIfEmpty
                guard let decoded else { return }

                if t0 == 0xA9 && t1 == 0x6E && t2 == 0x61 && t3 == 0x6D { // ©nam
                    if out.title == nil { out.title = decoded }
                } else if t0 == 0xA9 && t1 == 0x41 && t2 == 0x52 && t3 == 0x54 { // ©ART
                    if out.artist == nil { out.artist = decoded }
                } else if t0 == 0x61 && t1 == 0x41 && t2 == 0x52 && t3 == 0x54 { // aART
                    if fallbackAlbumArtist == nil { fallbackAlbumArtist = decoded }
                } else if t0 == 0xA9 && t1 == 0x61 && t2 == 0x6C && t3 == 0x62 { // ©alb
                    if out.album == nil { out.album = decoded }
                } else if t0 == 0xA9 && t1 == 0x6C && t2 == 0x79 && t3 == 0x72 { // ©lyr
                    if out.embeddedLyrics == nil { out.embeddedLyrics = decoded }
                }
            }
        }
    }
}

package struct RemoteCommandCallbacks: Sendable {
    package var onPlay: @Sendable () -> Void
    package var onPause: @Sendable () -> Void
    package var onTogglePlayPause: @Sendable () -> Void
    package var onNextTrack: @Sendable () -> Void
    package var onPreviousTrack: @Sendable () -> Void
    package var onSeekDelta: @Sendable (TimeInterval) -> Void
    package var onSeekToPosition: @Sendable (TimeInterval) -> Void
    package var onInterruptionBegan: @Sendable () -> Void
    package var onInterruptionEnded: @Sendable (Bool) -> Void
    package var onOldAudioDeviceUnavailable: @Sendable () -> Void

    package init(
        onPlay: @escaping @Sendable () -> Void,
        onPause: @escaping @Sendable () -> Void,
        onTogglePlayPause: @escaping @Sendable () -> Void,
        onNextTrack: @escaping @Sendable () -> Void,
        onPreviousTrack: @escaping @Sendable () -> Void,
        onSeekDelta: @escaping @Sendable (TimeInterval) -> Void,
        onSeekToPosition: @escaping @Sendable (TimeInterval) -> Void,
        onInterruptionBegan: @escaping @Sendable () -> Void = {},
        onInterruptionEnded: @escaping @Sendable (Bool) -> Void = { _ in },
        onOldAudioDeviceUnavailable: @escaping @Sendable () -> Void = {}
    ) {
        self.onPlay = onPlay
        self.onPause = onPause
        self.onTogglePlayPause = onTogglePlayPause
        self.onNextTrack = onNextTrack
        self.onPreviousTrack = onPreviousTrack
        self.onSeekDelta = onSeekDelta
        self.onSeekToPosition = onSeekToPosition
        self.onInterruptionBegan = onInterruptionBegan
        self.onInterruptionEnded = onInterruptionEnded
        self.onOldAudioDeviceUnavailable = onOldAudioDeviceUnavailable
    }
}

#if DEBUG
package enum TestableRemoteCommand: Sendable {
    case play
    case pause
    case togglePlayPause
    case nextTrack
    case previousTrack
    case skipForward(TimeInterval)
    case skipBackward(TimeInterval)
    case changePlaybackPosition(TimeInterval?)
}
private typealias RemoteCommandDebugInvoker = @Sendable (TestableRemoteCommand) -> Bool
#else
private typealias RemoteCommandDebugInvoker = @Sendable (Never) -> Bool
#endif

private final class RegistrationBox: @unchecked Sendable {
    private let lock = NSLock()
    #if canImport(MediaPlayer)
    private var targets: [(MPRemoteCommand, Any)] = []
    #endif
    private var observers: [NSObjectProtocol] = []
    #if DEBUG
    private var debugInvoker: RemoteCommandDebugInvoker?
    #endif

    #if canImport(MediaPlayer)
    func replace(
        targets newTargets: [(MPRemoteCommand, Any)],
        observers newObservers: [NSObjectProtocol],
        debugInvoker newDebugInvoker: RemoteCommandDebugInvoker? = nil
    ) {
        let (oldTargets, oldObservers) = lock.withLock { () -> ([(MPRemoteCommand, Any)], [NSObjectProtocol]) in
            let prevT = targets
            let prevO = observers
            targets = newTargets
            observers = newObservers
            #if DEBUG
            debugInvoker = newDebugInvoker
            #endif
            return (prevT, prevO)
        }
        for (cmd, target) in oldTargets {
            cmd.removeTarget(target)
        }
        for obs in oldObservers {
            NotificationCenter.default.removeObserver(obs)
        }
    }
    #endif

    #if DEBUG
    func invokeForTesting(_ command: TestableRemoteCommand) -> Bool {
        let invoker = lock.withLock { debugInvoker }
        return invoker?(command) ?? false
    }
    #endif

    func clearAll() {
        #if canImport(MediaPlayer)
        let (oldTargets, oldObservers) = lock.withLock { () -> ([(MPRemoteCommand, Any)], [NSObjectProtocol]) in
            let prevT = targets
            let prevO = observers
            targets.removeAll()
            observers.removeAll()
            #if DEBUG
            debugInvoker = nil
            #endif
            return (prevT, prevO)
        }
        for (cmd, target) in oldTargets {
            cmd.removeTarget(target)
        }
        #else
        let oldObservers = lock.withLock { () -> [NSObjectProtocol] in
            let prevO = observers
            observers.removeAll()
            #if DEBUG
            debugInvoker = nil
            #endif
            return prevO
        }
        #endif
        for obs in oldObservers {
            NotificationCenter.default.removeObserver(obs)
        }
    }
}

/// Shared system media-center coordinator for BOTH macOS (Control Center / media keys while window hidden)
/// and iOS/iPadOS (Lock Screen / Dynamic Island).
@MainActor
package final class NowPlayingCoordinator {
    private struct PublishedNowPlayingKey: Equatable {
        let title: String
        let artist: String?
        let album: String?
        let artworkDigest: SHA256Digest?
        let isPlaying: Bool
        let effectiveRateTenths: Int
        let roundedDurationTenths: Int
    }

    private nonisolated let registrations = RegistrationBox()
    private var cachedArtworkDigest: SHA256Digest?
    #if canImport(MediaPlayer)
    private var cachedArtwork: MPMediaItemArtwork?
    #endif
    private var lastPublishedKey: PublishedNowPlayingKey?
    private var lastPublishedElapsed: TimeInterval = 0
    private var lastPublishedRate: Double = 0
    private var lastPublishedUptime: TimeInterval = 0
    private var lastCommandAvailability: (next: Bool, prev: Bool, seek: Bool)?

    package init() {}

    deinit {
        registrations.clearAll()
    }

    @discardableResult
    package func configureAudioSessionIfNeeded() -> String? {
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        do {
            try session.setCategory(.playback, mode: .default, options: [])
            try session.setActive(true)
            return nil
        } catch {
            return "音频会话配置失败：\(error.localizedDescription)"
        }
        #else
        return nil
        #endif
    }

    package func registerRemoteCommands(_ callbacks: RemoteCommandCallbacks) {
        #if canImport(MediaPlayer)
        unregisterRemoteCommands()
        let center = MPRemoteCommandCenter.shared()
        let installed = Self.installRemoteHandlers(center: center, callbacks: callbacks)
        registrations.replace(
            targets: installed.targets,
            observers: installed.observers,
            debugInvoker: installed.debugInvoker
        )
        #endif
    }

    #if DEBUG
    package nonisolated func invokeRemoteCommandForTesting(_ command: TestableRemoteCommand) -> Bool {
        registrations.invokeForTesting(command)
    }
    #endif

    #if canImport(MediaPlayer)
    nonisolated private static func installRemoteHandlers(
        center: MPRemoteCommandCenter,
        callbacks: RemoteCommandCallbacks
    ) -> (
        targets: [(MPRemoteCommand, Any)],
        observers: [NSObjectProtocol],
        debugInvoker: RemoteCommandDebugInvoker?
    ) {
        let handlePlay: @Sendable () -> MPRemoteCommandHandlerStatus = {
            callbacks.onPlay()
            return .success
        }
        let handlePause: @Sendable () -> MPRemoteCommandHandlerStatus = {
            callbacks.onPause()
            return .success
        }
        let handleToggle: @Sendable () -> MPRemoteCommandHandlerStatus = {
            callbacks.onTogglePlayPause()
            return .success
        }
        let handleNext: @Sendable () -> MPRemoteCommandHandlerStatus = {
            callbacks.onNextTrack()
            return .success
        }
        let handlePrev: @Sendable () -> MPRemoteCommandHandlerStatus = {
            callbacks.onPreviousTrack()
            return .success
        }
        let handleSkipForward: @Sendable (TimeInterval) -> MPRemoteCommandHandlerStatus = { delta in
            callbacks.onSeekDelta(delta)
            return .success
        }
        let handleSkipBackward: @Sendable (TimeInterval) -> MPRemoteCommandHandlerStatus = { delta in
            callbacks.onSeekDelta(-delta)
            return .success
        }
        let handleSeekPosition: @Sendable (TimeInterval?) -> MPRemoteCommandHandlerStatus = { pos in
            if let pos {
                callbacks.onSeekToPosition(pos)
                return .success
            }
            return .commandFailed
        }

        let playTarget = center.playCommand.addTarget { _ in handlePlay() }
        let pauseTarget = center.pauseCommand.addTarget { _ in handlePause() }
        let toggleTarget = center.togglePlayPauseCommand.addTarget { _ in handleToggle() }
        let nextTarget = center.nextTrackCommand.addTarget { _ in handleNext() }
        let prevTarget = center.previousTrackCommand.addTarget { _ in handlePrev() }
        center.skipForwardCommand.preferredIntervals = [15]
        let skipFwdTarget = center.skipForwardCommand.addTarget { event in
            let delta = (event as? MPSkipIntervalCommandEvent)?.interval ?? 15
            return handleSkipForward(delta)
        }
        center.skipBackwardCommand.preferredIntervals = [15]
        let skipBackTarget = center.skipBackwardCommand.addTarget { event in
            let delta = (event as? MPSkipIntervalCommandEvent)?.interval ?? 15
            return handleSkipBackward(delta)
        }
        let seekTarget = center.changePlaybackPositionCommand.addTarget { event in
            handleSeekPosition((event as? MPChangePlaybackPositionCommandEvent)?.positionTime)
        }

        #if DEBUG
        let debugInvoker: @Sendable (TestableRemoteCommand) -> Bool = { command in
            let status: MPRemoteCommandHandlerStatus = switch command {
            case .play:
                handlePlay()
            case .pause:
                handlePause()
            case .togglePlayPause:
                handleToggle()
            case .nextTrack:
                handleNext()
            case .previousTrack:
                handlePrev()
            case let .skipForward(delta):
                handleSkipForward(delta)
            case let .skipBackward(delta):
                handleSkipBackward(delta)
            case let .changePlaybackPosition(pos):
                handleSeekPosition(pos)
            }
            return status == .success
        }
        #else
        let debugInvoker: RemoteCommandDebugInvoker? = nil
        #endif

        let targets: [(MPRemoteCommand, Any)] = [
            (center.playCommand, playTarget),
            (center.pauseCommand, pauseTarget),
            (center.togglePlayPauseCommand, toggleTarget),
            (center.nextTrackCommand, nextTarget),
            (center.previousTrackCommand, prevTarget),
            (center.skipForwardCommand, skipFwdTarget),
            (center.skipBackwardCommand, skipBackTarget),
            (center.changePlaybackPositionCommand, seekTarget)
        ]

        var observers: [NSObjectProtocol] = []
        #if os(iOS)
        let nc = NotificationCenter.default
        let session = AVAudioSession.sharedInstance()
        let interruptionToken = nc.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: session,
            queue: .main
        ) { note in
            let typeRaw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            let optionsRaw = note.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0
            guard let typeRaw, let type = AVAudioSession.InterruptionType(rawValue: typeRaw) else { return }
            switch type {
            case .began:
                callbacks.onInterruptionBegan()
            case .ended:
                let options = AVAudioSession.InterruptionOptions(rawValue: optionsRaw)
                callbacks.onInterruptionEnded(options.contains(.shouldResume))
            @unknown default:
                break
            }
        }
        let routeToken = nc.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: session,
            queue: .main
        ) { note in
            guard let reasonRaw = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
                  let reason = AVAudioSession.RouteChangeReason(rawValue: reasonRaw) else { return }
            if reason == .oldDeviceUnavailable {
                callbacks.onOldAudioDeviceUnavailable()
            }
        }
        observers = [interruptionToken, routeToken]
        #endif
        return (targets: targets, observers: observers, debugInvoker: debugInvoker)
    }
    #endif

    package func unregisterRemoteCommands() {
        registrations.clearAll()
        lastCommandAvailability = nil
    }

    package func updateCommandAvailability(canSkipNext: Bool, canSkipPrevious: Bool, hasActiveTrack: Bool) {
        #if canImport(MediaPlayer)
        let nextTuple = (next: canSkipNext, prev: canSkipPrevious, seek: hasActiveTrack)
        if let prev = lastCommandAvailability,
           prev.next == nextTuple.next,
           prev.prev == nextTuple.prev,
           prev.seek == nextTuple.seek {
            return
        }
        lastCommandAvailability = nextTuple
        let center = MPRemoteCommandCenter.shared()
        center.nextTrackCommand.isEnabled = canSkipNext
        center.previousTrackCommand.isEnabled = canSkipPrevious
        center.changePlaybackPositionCommand.isEnabled = hasActiveTrack
        center.skipForwardCommand.isEnabled = hasActiveTrack
        center.skipBackwardCommand.isEnabled = hasActiveTrack
        #endif
    }

    package func updateNowPlaying(
        metadata: NowPlayingMetadata?,
        isPlaying: Bool,
        elapsedSeconds: TimeInterval,
        durationSeconds: TimeInterval,
        playbackRate: Double? = nil,
        forceUpdate: Bool = false
    ) {
        #if canImport(MediaPlayer)
        let center = MPNowPlayingInfoCenter.default()
        guard let metadata else {
            if lastPublishedKey != nil || center.nowPlayingInfo != nil {
                center.nowPlayingInfo = nil
                lastPublishedKey = nil
                lastPublishedElapsed = 0
                lastPublishedRate = 0
                lastPublishedUptime = 0
                #if os(macOS)
                center.playbackState = .stopped
                #endif
            }
            return
        }

        let safeDuration = (durationSeconds > 0 && durationSeconds.isFinite) ? durationSeconds : 0
        let safeElapsed = max(0, elapsedSeconds.isFinite ? elapsedSeconds : 0)
        let resolvedRate = playbackRate ?? (isPlaying ? 1.0 : 0.0)
        let effectiveRate = resolvedRate.isFinite ? max(0.0, resolvedRate) : (isPlaying ? 1.0 : 0.0)
        let effectiveRateTenths = Int((effectiveRate * 10).rounded())
        let nowUptime = ProcessInfo.processInfo.systemUptime
        let key = PublishedNowPlayingKey(
            title: metadata.title,
            artist: metadata.artist,
            album: metadata.album,
            artworkDigest: metadata.artworkDigest,
            isPlaying: isPlaying,
            effectiveRateTenths: effectiveRateTenths,
            roundedDurationTenths: Int((safeDuration * 10).rounded())
        )

        if !forceUpdate, let prevKey = lastPublishedKey, prevKey == key {
            let expectedElapsed = lastPublishedElapsed + max(0, nowUptime - lastPublishedUptime) * lastPublishedRate
            if abs(safeElapsed - expectedElapsed) < 1.5 {
                return
            }
        }

        var info: [String: Any] = [
            MPMediaItemPropertyTitle: metadata.title,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: safeElapsed,
            MPNowPlayingInfoPropertyPlaybackRate: effectiveRate
        ]
        if let artist = metadata.artist, !artist.isEmpty {
            info[MPMediaItemPropertyArtist] = artist
        }
        if let album = metadata.album, !album.isEmpty {
            info[MPMediaItemPropertyAlbumTitle] = album
        }
        if safeDuration > 0 {
            info[MPMediaItemPropertyPlaybackDuration] = safeDuration
        }
        info[MPMediaItemPropertyArtwork] = resolvedArtwork(for: metadata)
        center.nowPlayingInfo = info
        lastPublishedKey = key
        lastPublishedElapsed = safeElapsed
        lastPublishedRate = effectiveRate
        lastPublishedUptime = nowUptime
        #if os(macOS)
        center.playbackState = isPlaying ? .playing : .paused
        #endif
        #endif
    }

    #if canImport(MediaPlayer)
    private nonisolated static let artworkMaxPixelSize = 1024
    private nonisolated static let fallbackVinylPNG = ArtworkPaletteExtractor.defaultVinylArtworkPNGData(dimension: 768)

    private func resolvedArtwork(for metadata: NowPlayingMetadata) -> MPMediaItemArtwork {
        if cachedArtworkDigest == metadata.artworkDigest, let cachedArtwork {
            return cachedArtwork
        }
        let created = metadata.artworkData.flatMap(Self.makeMediaArtwork)
            ?? Self.lazyArtwork(boundsSize: CGSize(width: 768, height: 768)) { Self.fallbackVinylPNG }
        cachedArtworkDigest = metadata.artworkDigest
        cachedArtwork = created
        return created
    }

    /// Reads only the image header; see `lazyArtwork` for when it is decoded.
    nonisolated package static func makeMediaArtwork(from data: Data) -> MPMediaItemArtwork? {
        guard let src = CGImageSourceCreateWithData(
                  data as CFData,
                  [kCGImageSourceShouldCache: false] as CFDictionary
              ),
              let properties = CGImageSourceCopyPropertiesAtIndex(src, 0, nil) as? [CFString: Any],
              let width = (properties[kCGImagePropertyPixelWidth] as? NSNumber)?.doubleValue, width > 0,
              let height = (properties[kCGImagePropertyPixelHeight] as? NSNumber)?.doubleValue, height > 0 else {
            return nil
        }
        let scale = min(1, Double(artworkMaxPixelSize) / max(width, height))
        var size = CGSize(width: (width * scale).rounded(), height: (height * scale).rounded())
        if let orientation = (properties[kCGImagePropertyOrientation] as? NSNumber)?.intValue, orientation >= 5 {
            size = CGSize(width: size.height, height: size.width)
        }
        return lazyArtwork(boundsSize: size) { data }
    }

    /// The system calls the handler off the main thread, so drawing and decoding wait until then
    /// instead of stalling the track change.
    nonisolated private static func lazyArtwork(
        boundsSize: CGSize,
        data: @escaping @Sendable () -> Data?
    ) -> MPMediaItemArtwork {
        MPMediaItemArtwork(boundsSize: boundsSize) { _ in
            let image = data().flatMap(decodeArtwork)
            #if os(macOS)
            return image.map { NSImage(cgImage: $0, size: boundsSize) } ?? NSImage(size: boundsSize)
            #else
            return image.map { UIImage(cgImage: $0) } ?? UIImage()
            #endif
        }
    }

    nonisolated private static func decodeArtwork(_ data: Data) -> CGImage? {
        guard let src = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary) else {
            return nil
        }
        let thumbOptions: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: artworkMaxPixelSize
        ]
        return CGImageSourceCreateThumbnailAtIndex(src, 0, thumbOptions as CFDictionary)
            ?? CGImageSourceCreateImageAtIndex(src, 0, nil)
    }
    #endif
}

package struct LyricsLine: Equatable, Identifiable, Sendable {
    package let id: Int
    package let startTimeSeconds: Double?
    package let primaryText: String
    package let secondaryText: String?

    package init(
        id: Int,
        startTimeSeconds: Double?,
        primaryText: String,
        secondaryText: String? = nil
    ) {
        self.id = id
        self.startTimeSeconds = startTimeSeconds
        self.primaryText = primaryText
        self.secondaryText = secondaryText
    }
}

package struct LyricsDocument: Equatable, Sendable {
    package let isSynchronized: Bool
    package let lines: [LyricsLine]
    package let offsetSeconds: Double

    package init(
        isSynchronized: Bool,
        lines: [LyricsLine],
        offsetSeconds: Double = 0
    ) {
        self.isSynchronized = isSynchronized
        self.lines = lines
        self.offsetSeconds = offsetSeconds
    }

    package static let empty = LyricsDocument(isSynchronized: false, lines: [], offsetSeconds: 0)

    package func activeLineIndex(at playbackSeconds: Double) -> Int? {
        guard isSynchronized, !lines.isEmpty, playbackSeconds.isFinite else {
            return nil
        }
        let target = playbackSeconds + 0.08
        var low = 0
        var high = lines.count - 1
        var matched: Int?
        while low <= high {
            let mid = low + (high - low) / 2
            guard let t = lines[mid].startTimeSeconds else {
                high = mid - 1
                continue
            }
            if t <= target {
                matched = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return matched
    }
}

package enum LyricsParser {
    private static let leadingTimeTagRegex = try! NSRegularExpression(
        pattern: #"^\[(\d{1,3}):(\d{2})(?::(\d{2})\.(\d{1,3})|\.(\d{1,3})|:(\d{1,3}))?\]"#
    )
    /// Word timing inside a line, e.g. `<00:12.34>`; a tag between two spaces takes one of them with it.
    private static let inlineTimeTagPattern: String = {
        let tag = #"[<\[]\d{1,3}:\d{2}[.:]\d{1,3}[>\]]"#
        return "(?<= )\(tag) +|\(tag)"
    }()
    private static let metaTagRegex = try! NSRegularExpression(
        pattern: #"^\[([A-Za-z_][A-Za-z0-9_-]*):(.*)\]$"#
    )

    package static func parse(data: Data) -> LyricsDocument {
        guard !data.isEmpty else { return .empty }
        let decoded = decodeLyricsText(from: data)
        return parse(decoded)
    }

    package static func parse(_ rawText: String) -> LyricsDocument {
        let cleanedInput = rawText
            .replacingOccurrences(of: "\u{FEFF}", with: "")
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")
        guard !cleanedInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            return .empty
        }

        let rawLines = cleanedInput.components(separatedBy: "\n")
        var offsetSeconds: Double = 0
        struct RawTimedEntry {
            let rawTime: Double
            let order: Int
            let text: String
        }
        var timedEntries: [RawTimedEntry] = []
        var plainLines: [String] = []
        var nextOrder = 0

        for line in rawLines {
            let trimmedLine = line.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmedLine.isEmpty { continue }

            let fullRange = NSRange(trimmedLine.startIndex..<trimmedLine.endIndex, in: trimmedLine)
            if let metaMatch = metaTagRegex.firstMatch(in: trimmedLine, options: [], range: fullRange),
               let keyRange = Range(metaMatch.range(at: 1), in: trimmedLine),
               let valRange = Range(metaMatch.range(at: 2), in: trimmedLine) {
                let key = trimmedLine[keyRange].lowercased()
                if key == "offset" {
                    let rawMs = trimmedLine[valRange].trimmingCharacters(in: .whitespacesAndNewlines)
                    if let ms = Double(rawMs), ms.isFinite {
                        offsetSeconds = ms / 1000.0
                    }
                }
                continue
            }

            var cursor = line
            var timestamps: [Double] = []
            while true {
                let leadingTrimmed = cursor.drop(while: { $0 == " " || $0 == "\t" })
                let checkStr = String(leadingTrimmed)
                let range = NSRange(checkStr.startIndex..<checkStr.endIndex, in: checkStr)
                guard let m = leadingTimeTagRegex.firstMatch(in: checkStr, options: [], range: range),
                      let matchedRange = Range(m.range, in: checkStr),
                      let ts = extractTimestampSeconds(match: m, in: checkStr) else {
                    break
                }
                timestamps.append(ts)
                cursor = String(checkStr[matchedRange.upperBound...])
            }

            if !timestamps.isEmpty {
                let lyricBody = cursor
                    .replacingOccurrences(of: inlineTimeTagPattern, with: "", options: .regularExpression)
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                if !lyricBody.isEmpty {
                    for ts in timestamps {
                        timedEntries.append(RawTimedEntry(rawTime: ts, order: nextOrder, text: lyricBody))
                        nextOrder += 1
                    }
                }
            } else {
                plainLines.append(trimmedLine)
            }
        }

        if timedEntries.isEmpty {
            let unsynced = plainLines.enumerated().map { idx, text in
                LyricsLine(id: idx, startTimeSeconds: nil, primaryText: text, secondaryText: nil)
            }
            return LyricsDocument(isSynchronized: false, lines: unsynced, offsetSeconds: offsetSeconds)
        }

        let adjusted = timedEntries.map { entry -> (time: Double, order: Int, text: String) in
            let shifted = max(0.0, entry.rawTime - offsetSeconds)
            return (shifted, entry.order, entry.text)
        }.sorted { lhs, rhs in
            if abs(lhs.time - rhs.time) >= 1e-6 {
                return lhs.time < rhs.time
            }
            return lhs.order < rhs.order
        }

        var merged: [(time: Double, primary: String, secondary: String?)] = []
        merged.reserveCapacity(adjusted.count)
        for item in adjusted {
            if let lastIdx = merged.indices.last, abs(item.time - merged[lastIdx].time) < 0.01 {
                if item.text != merged[lastIdx].primary {
                    if let existingSec = merged[lastIdx].secondary {
                        if existingSec != item.text {
                            merged[lastIdx].secondary = "\(existingSec)\n\(item.text)"
                        }
                    } else {
                        merged[lastIdx].secondary = item.text
                    }
                }
            } else {
                merged.append((time: item.time, primary: item.text, secondary: nil))
            }
        }

        let finalLines = merged.enumerated().map { idx, entry in
            LyricsLine(
                id: idx,
                startTimeSeconds: entry.time,
                primaryText: entry.primary,
                secondaryText: entry.secondary
            )
        }
        return LyricsDocument(isSynchronized: true, lines: finalLines, offsetSeconds: offsetSeconds)
    }

    private static func extractTimestampSeconds(match: NSTextCheckingResult, in text: String) -> Double? {
        func groupStr(_ i: Int) -> String? {
            let r = match.range(at: i)
            guard r.location != NSNotFound, let sr = Range(r, in: text) else { return nil }
            return String(text[sr])
        }
        func parseFraction(_ s: String) -> Double {
            guard let v = Double(s) else { return 0 }
            return switch s.count {
            case 1: v / 10.0
            case 2: v / 100.0
            default: v / 1000.0
            }
        }
        guard let g1 = groupStr(1).flatMap(Double.init),
              let g2 = groupStr(2).flatMap(Double.init) else { return nil }
        if let g3Str = groupStr(3), let g3 = Double(g3Str), let g4Str = groupStr(4) {
            return g1 * 3600.0 + g2 * 60.0 + g3 + parseFraction(g4Str)
        }
        if let g5Str = groupStr(5) {
            return g1 * 60.0 + g2 + parseFraction(g5Str)
        }
        if let g6Str = groupStr(6) {
            return g1 * 60.0 + g2 + parseFraction(g6Str)
        }
        return g1 * 60.0 + g2
    }

    private static func decodeLyricsText(from data: Data) -> String {
        if data.count >= 3,
           data[data.startIndex] == 0xEF,
           data[data.index(after: data.startIndex)] == 0xBB,
           data[data.index(data.startIndex, offsetBy: 2)] == 0xBF {
            let body = data.dropFirst(3)
            if let s = String(data: body, encoding: .utf8) { return s }
        }
        if data.count >= 2 {
            let b0 = data[data.startIndex]
            let b1 = data[data.index(after: data.startIndex)]
            if b0 == 0xFF && b1 == 0xFE, let s = String(data: data.dropFirst(2), encoding: .utf16LittleEndian) {
                return s
            }
            if b0 == 0xFE && b1 == 0xFF, let s = String(data: data.dropFirst(2), encoding: .utf16BigEndian) {
                return s
            }
        }
        let hasNullBytes = data.contains(0)
        if !hasNullBytes, let utf8 = String(data: data, encoding: .utf8) {
            return utf8
        }
        if hasNullBytes, data.count >= 4 && data.count % 2 == 0 {
            let evenZeroes = stride(from: 0, to: min(data.count, 32), by: 2).filter { data[data.index(data.startIndex, offsetBy: $0)] == 0 }.count
            let oddZeroes = stride(from: 1, to: min(data.count, 32), by: 2).filter { data[data.index(data.startIndex, offsetBy: $0)] == 0 }.count
            if oddZeroes >= 3, let le = String(data: data, encoding: .utf16LittleEndian) { return le }
            if evenZeroes >= 3, let be = String(data: data, encoding: .utf16BigEndian) { return be }
        }
        if let s = String(data: data, encoding: .gb18030) { return s }
        if let s = String(data: data, encoding: .utf8) { return s }
        if let s = String(data: data, encoding: .utf16) { return s }
        return String(data: data, encoding: .isoLatin1) ?? ""
    }
}

package struct ArtworkRGBColor: Equatable, Sendable {
    package let r: Double
    package let g: Double
    package let b: Double

    package init(r: Double, g: Double, b: Double) {
        self.r = min(1.0, max(0.0, r))
        self.g = min(1.0, max(0.0, g))
        self.b = min(1.0, max(0.0, b))
    }
}

package struct ArtworkPalette: Equatable, Sendable {
    package let primary: ArtworkRGBColor
    package let secondary: ArtworkRGBColor
    package let accent: ArtworkRGBColor

    package init(
        primary: ArtworkRGBColor,
        secondary: ArtworkRGBColor,
        accent: ArtworkRGBColor
    ) {
        self.primary = primary
        self.secondary = secondary
        self.accent = accent
    }

    package static let emeraldStudioDefault = ArtworkPalette(
        primary: ArtworkRGBColor(r: Double(0x18) / 255.0, g: Double(0x45) / 255.0, b: Double(0x39) / 255.0),
        secondary: ArtworkRGBColor(r: Double(0x0D) / 255.0, g: Double(0x26) / 255.0, b: Double(0x20) / 255.0),
        accent: ArtworkRGBColor(r: Double(0x58) / 255.0, g: Double(0xA8) / 255.0, b: Double(0x8F) / 255.0)
    )
}

package enum ArtworkPaletteExtractor {
    private static let sampleGridSize = 24
    private static let sRGBSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()

    package static func extract(from data: Data?) -> ArtworkPalette {
        guard let data, !data.isEmpty,
              let src = CGImageSourceCreateWithData(
                  data as CFData,
                  [kCGImageSourceShouldCache: false] as CFDictionary
              ) else {
            return .emeraldStudioDefault
        }
        let thumbOpts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: 64
        ]
        guard let cgImage = CGImageSourceCreateThumbnailAtIndex(src, 0, thumbOpts as CFDictionary)
                ?? CGImageSourceCreateImageAtIndex(src, 0, nil),
              cgImage.width > 0,
              cgImage.height > 0 else {
            return .emeraldStudioDefault
        }

        let dim = sampleGridSize
        var rgba = [UInt8](repeating: 0, count: dim * dim * 4)
        let rendered = rgba.withUnsafeMutableBytes { rawBuf -> Bool in
            guard let base = rawBuf.baseAddress,
                  let ctx = CGContext(
                      data: base,
                      width: dim,
                      height: dim,
                      bitsPerComponent: 8,
                      bytesPerRow: dim * 4,
                      space: sRGBSpace,
                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
                  ) else { return false }
            ctx.interpolationQuality = .medium
            ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: dim, height: dim))
            return true
        }
        guard rendered else { return .emeraldStudioDefault }

        struct HueBucket {
            var weight: Double = 0
            var rSum: Double = 0
            var gSum: Double = 0
            var bSum: Double = 0
        }
        var buckets = Array(repeating: HueBucket(), count: 12)
        var totalWeight: Double = 0
        var allR: Double = 0
        var allG: Double = 0
        var allB: Double = 0
        var validPixels = 0

        for idx in stride(from: 0, to: rgba.count, by: 4) {
            let a = Double(rgba[idx + 3]) / 255.0
            if a < 0.35 { continue }
            let invA = a > 0 ? (1.0 / a) : 1.0
            let r = min(1.0, (Double(rgba[idx]) / 255.0) * invA)
            let g = min(1.0, (Double(rgba[idx + 1]) / 255.0) * invA)
            let b = min(1.0, (Double(rgba[idx + 2]) / 255.0) * invA)
            allR += r
            allG += g
            allB += b
            validPixels += 1

            let (h, s, l) = rgbToHSL(r: r, g: g, b: b)
            guard s >= 0.12, l >= 0.06, l <= 0.94 else { continue }
            let midLightFactor = max(0.15, min(1.0, 1.0 - abs(l - 0.50) * 1.4))
            let weight = (0.35 + s * 0.65) * midLightFactor
            let bIdx = min(11, max(0, Int(h / 30.0) % 12))
            buckets[bIdx].weight += weight
            buckets[bIdx].rSum += r * weight
            buckets[bIdx].gSum += g * weight
            buckets[bIdx].bSum += b * weight
            totalWeight += weight
        }

        guard validPixels > 0 else { return .emeraldStudioDefault }

        if totalWeight < 1.5 {
            let avgR = allR / Double(validPixels)
            let avgG = allG / Double(validPixels)
            let avgB = allB / Double(validPixels)
            let (avgH, avgS, avgL) = rgbToHSL(r: avgR, g: avgG, b: avgB)
            let toneH = avgS > 0.03 ? avgH : 164.0
            let toneS = min(0.24, max(0.10, avgS + 0.08))
            return ArtworkPalette(
                primary: hslToRGB(h: toneH, s: toneS, l: min(0.28, max(0.18, avgL * 0.45))),
                secondary: hslToRGB(h: fmod(toneH + 16.0, 360.0), s: toneS * 0.85, l: 0.12),
                accent: hslToRGB(h: toneH, s: min(0.38, toneS + 0.14), l: 0.64)
            )
        }

        var bestIdx = 0
        for i in 1..<buckets.count where buckets[i].weight > buckets[bestIdx].weight {
            bestIdx = i
        }
        let best = buckets[bestIdx]
        let pR = best.rSum / best.weight
        let pG = best.gSum / best.weight
        let pB = best.bSum / best.weight
        let (h1, s1, l1) = rgbToHSL(r: pR, g: pG, b: pB)

        var secondIdx: Int?
        var secondWeight: Double = 0
        for i in 0..<buckets.count where i != bestIdx {
            let dist = min(abs(i - bestIdx), 12 - abs(i - bestIdx))
            if dist >= 1 && buckets[i].weight > secondWeight {
                secondWeight = buckets[i].weight
                secondIdx = i
            }
        }

        let (h2, s2, l2): (Double, Double, Double)
        if let sIdx = secondIdx, secondWeight >= best.weight * 0.14 {
            let sec = buckets[sIdx]
            (h2, s2, l2) = rgbToHSL(r: sec.rSum / sec.weight, g: sec.gSum / sec.weight, b: sec.bSum / sec.weight)
        } else {
            (h2, s2, l2) = (fmod(h1 + 20.0, 360.0), s1 * 0.85, l1 * 0.72)
        }

        let primary = hslToRGB(
            h: h1,
            s: min(0.78, max(0.28, s1)),
            l: min(0.34, max(0.18, l1 * 0.62))
        )
        let secondary = hslToRGB(
            h: h2,
            s: min(0.68, max(0.22, s2)),
            l: min(0.20, max(0.09, l2 * 0.45))
        )
        let accent = hslToRGB(
            h: h1,
            s: min(0.85, max(0.45, s1)),
            l: min(0.74, max(0.58, max(l1, 0.62)))
        )
        return ArtworkPalette(primary: primary, secondary: secondary, accent: accent)
    }

    package static func defaultVinylArtworkPNGData(dimension: Int = 768) -> Data? {
        let dim = max(64, min(2048, dimension))
        guard let ctx = CGContext(
            data: nil,
            width: dim,
            height: dim,
            bitsPerComponent: 8,
            bytesPerRow: 0,
            space: sRGBSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else {
            return nil
        }

        let size = CGFloat(dim)
        let center = CGPoint(x: size * 0.5, y: size * 0.5)

        // 1. Deep pine-emerald studio substrate gradient
        if let bgGrad = CGGradient(
            colorsSpace: sRGBSpace,
            colors: [
                CGColor(srgbRed: 0x1A / 255.0, green: 0x4A / 255.0, blue: 0x3D / 255.0, alpha: 1.0),
                CGColor(srgbRed: 0x0B / 255.0, green: 0x20 / 255.0, blue: 0x1A / 255.0, alpha: 1.0)
            ] as CFArray,
            locations: [0.0, 1.0]
        ) {
            ctx.drawLinearGradient(
                bgGrad,
                start: CGPoint(x: 0, y: size),
                end: CGPoint(x: size, y: 0),
                options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
            )
        }

        // 2. Vinyl disc body
        let discRadius = size * 0.42
        let discRect = CGRect(x: center.x - discRadius, y: center.y - discRadius, width: discRadius * 2, height: discRadius * 2)
        ctx.saveGState()
        ctx.addEllipse(in: discRect)
        ctx.clip()
        if let discGrad = CGGradient(
            colorsSpace: sRGBSpace,
            colors: [
                CGColor(srgbRed: 0x20 / 255.0, green: 0x2A / 255.0, blue: 0x27 / 255.0, alpha: 1.0),
                CGColor(srgbRed: 0x0F / 255.0, green: 0x15 / 255.0, blue: 0x13 / 255.0, alpha: 1.0),
                CGColor(srgbRed: 0x1D / 255.0, green: 0x27 / 255.0, blue: 0x24 / 255.0, alpha: 1.0)
            ] as CFArray,
            locations: [0.0, 0.52, 1.0]
        ) {
            ctx.drawLinearGradient(
                discGrad,
                start: CGPoint(x: center.x - discRadius, y: center.y + discRadius),
                end: CGPoint(x: center.x + discRadius, y: center.y - discRadius),
                options: []
            )
        }

        // Diagonal specular sheen sweep across grooves
        ctx.setFillColor(CGColor(srgbRed: 0.62, green: 0.88, blue: 0.78, alpha: 0.08))
        for baseAngle in [CGFloat.pi * 0.22, CGFloat.pi * 1.22] {
            ctx.beginPath()
            ctx.move(to: center)
            ctx.addArc(center: center, radius: discRadius, startAngle: baseAngle - 0.24, endAngle: baseAngle + 0.24, clockwise: false)
            ctx.closePath()
            ctx.fillPath()
        }
        ctx.restoreGState()

        // Outer vinyl rim & concentric micro-grooves
        ctx.setStrokeColor(CGColor(srgbRed: 0.78, green: 0.92, blue: 0.86, alpha: 0.14))
        ctx.setLineWidth(max(1.0, size * 0.003))
        ctx.strokeEllipse(in: discRect)

        let grooveRadii: [CGFloat] = [0.38, 0.345, 0.31, 0.275, 0.24, 0.205, 0.175]
        ctx.setLineWidth(max(1.0, size * 0.0018))
        for (idx, factor) in grooveRadii.enumerated() {
            let r = size * factor
            let alpha: CGFloat = (idx % 2 == 0) ? 0.085 : 0.045
            ctx.setStrokeColor(CGColor(srgbRed: 0.85, green: 0.95, blue: 0.90, alpha: alpha))
            ctx.strokeEllipse(in: CGRect(x: center.x - r, y: center.y - r, width: r * 2, height: r * 2))
        }

        // 3. Center studio emerald & warm-gold record label
        let labelRadius = size * 0.142
        let labelRect = CGRect(x: center.x - labelRadius, y: center.y - labelRadius, width: labelRadius * 2, height: labelRadius * 2)
        ctx.saveGState()
        ctx.addEllipse(in: labelRect)
        ctx.clip()
        if let labelGrad = CGGradient(
            colorsSpace: sRGBSpace,
            colors: [
                CGColor(srgbRed: 0x26 / 255.0, green: 0x6B / 255.0, blue: 0x58 / 255.0, alpha: 1.0),
                CGColor(srgbRed: 0x15 / 255.0, green: 0x3D / 255.0, blue: 0x32 / 255.0, alpha: 1.0)
            ] as CFArray,
            locations: [0.0, 1.0]
        ) {
            ctx.drawLinearGradient(
                labelGrad,
                start: CGPoint(x: center.x, y: center.y + labelRadius),
                end: CGPoint(x: center.x, y: center.y - labelRadius),
                options: []
            )
        }
        ctx.restoreGState()

        ctx.setStrokeColor(CGColor(srgbRed: 0xD4 / 255.0, green: 0xB4 / 255.0, blue: 0x7A / 255.0, alpha: 0.72))
        ctx.setLineWidth(max(1.5, size * 0.004))
        ctx.strokeEllipse(in: labelRect)

        let innerRingR = size * 0.112
        ctx.setStrokeColor(CGColor(srgbRed: 0xF6 / 255.0, green: 0xF1 / 255.0, blue: 0xE8 / 255.0, alpha: 0.35))
        ctx.setLineWidth(max(1.0, size * 0.002))
        ctx.strokeEllipse(in: CGRect(x: center.x - innerRingR, y: center.y - innerRingR, width: innerRingR * 2, height: innerRingR * 2))

        // 4. Center spindle hole
        let holeRadius = size * 0.022
        let holeRect = CGRect(x: center.x - holeRadius, y: center.y - holeRadius, width: holeRadius * 2, height: holeRadius * 2)
        ctx.setFillColor(CGColor(srgbRed: 0x0B / 255.0, green: 0x1E / 255.0, blue: 0x18 / 255.0, alpha: 1.0))
        ctx.fillEllipse(in: holeRect)
        ctx.setStrokeColor(CGColor(srgbRed: 0xF6 / 255.0, green: 0xF1 / 255.0, blue: 0xE8 / 255.0, alpha: 0.45))
        ctx.setLineWidth(max(1.0, size * 0.002))
        ctx.strokeEllipse(in: holeRect)

        guard let outImage = ctx.makeImage() else { return nil }
        let pngOut = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(pngOut, UTType.png.identifier as CFString, 1, nil) else {
            return nil
        }
        CGImageDestinationAddImage(dest, outImage, nil)
        guard CGImageDestinationFinalize(dest), pngOut.length > 0 else {
            return nil
        }
        return pngOut as Data
    }

    private static func rgbToHSL(r: Double, g: Double, b: Double) -> (h: Double, s: Double, l: Double) {
        let maxC = max(r, max(g, b))
        let minC = min(r, min(g, b))
        let l = (maxC + minC) * 0.5
        let delta = maxC - minC
        guard delta > 1e-6 else { return (0, 0, l) }
        let s = delta / (1.0 - abs(2.0 * l - 1.0))
        var h: Double
        if maxC == r {
            h = 60.0 * ((g - b) / delta).truncatingRemainder(dividingBy: 6.0)
        } else if maxC == g {
            h = 60.0 * (((b - r) / delta) + 2.0)
        } else {
            h = 60.0 * (((r - g) / delta) + 4.0)
        }
        if h < 0 { h += 360.0 }
        return (h, min(1.0, max(0.0, s)), min(1.0, max(0.0, l)))
    }

    private static func hslToRGB(h: Double, s: Double, l: Double) -> ArtworkRGBColor {
        let ch = ((h.truncatingRemainder(dividingBy: 360.0)) + 360.0).truncatingRemainder(dividingBy: 360.0)
        let cs = min(1.0, max(0.0, s))
        let cl = min(1.0, max(0.0, l))
        let c = (1.0 - abs(2.0 * cl - 1.0)) * cs
        let x = c * (1.0 - abs(((ch / 60.0).truncatingRemainder(dividingBy: 2.0)) - 1.0))
        let m = cl - c * 0.5
        let (r1, g1, b1): (Double, Double, Double) = switch ch {
        case 0..<60: (c, x, 0)
        case 60..<120: (x, c, 0)
        case 120..<180: (0, c, x)
        case 180..<240: (0, x, c)
        case 240..<300: (x, 0, c)
        default: (c, 0, x)
        }
        return ArtworkRGBColor(r: r1 + m, g: g1 + m, b: b1 + m)
    }
}
