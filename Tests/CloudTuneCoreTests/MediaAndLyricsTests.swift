import CloudTuneCore
import CoreFoundation
import CoreGraphics
import Foundation
import ImageIO
import Testing
import UniformTypeIdentifiers
#if canImport(MediaPlayer)
import MediaPlayer
#endif

private final class LockedCollector<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var storage: T

    init(_ initial: T) {
        self.storage = initial
    }

    func withValue<R>(_ body: (inout T) -> R) -> R {
        lock.withLock { body(&storage) }
    }
}

private struct SyntheticUpstreamFetcher: UpstreamStreamFetcher {
    let handler: @Sendable (URL, String?) async throws -> (Int, [String: String], AsyncThrowingStream<Data, Error>)

    func openUpstream(url: URL, rangeHeader: String?) async throws -> OpenedUpstreamStream {
        let opened = try await handler(url, rangeHeader)
        return OpenedUpstreamStream(
            statusCode: opened.0,
            headers: opened.1,
            finalURL: url,
            requestHadRange: rangeHeader != nil,
            chunks: opened.2
        )
    }
}

private func mediaTestsRepoRootURL() -> URL {
    URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
}

@Suite("CloudTune v1.3 Media Prefix Parser, Early Stream Metadata, LRC Lyrics & Palette Tests", .timeLimit(.minutes(3)))
struct MediaAndLyricsTests {
    // MARK: - Binary Fixture Builders

    private static func makeSolidPNG(width: Int, height: Int, r: UInt8, g: UInt8, b: UInt8) throws -> Data {
        let space = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        let ctx = try #require(CGContext(
            data: nil,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: 0,
            space: space,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ))
        ctx.setFillColor(CGColor(
            srgbRed: CGFloat(r) / 255.0,
            green: CGFloat(g) / 255.0,
            blue: CGFloat(b) / 255.0,
            alpha: 1.0
        ))
        ctx.fill(CGRect(x: 0, y: 0, width: width, height: height))
        let img = try #require(ctx.makeImage())
        let out = NSMutableData()
        let dest = try #require(CGImageDestinationCreateWithData(out, UTType.png.identifier as CFString, 1, nil))
        CGImageDestinationAddImage(dest, img, nil)
        #expect(CGImageDestinationFinalize(dest))
        return out as Data
    }

    private static func appendU16BE(_ v: UInt16, to d: inout Data) {
        d.append(UInt8((v >> 8) & 0xFF))
        d.append(UInt8(v & 0xFF))
    }

    private static func appendU16LE(_ v: UInt16, to d: inout Data) {
        d.append(UInt8(v & 0xFF))
        d.append(UInt8((v >> 8) & 0xFF))
    }

    private static func appendU24BE(_ v: Int, to d: inout Data) {
        d.append(UInt8((v >> 16) & 0xFF))
        d.append(UInt8((v >> 8) & 0xFF))
        d.append(UInt8(v & 0xFF))
    }

    private static func appendU32BE(_ v: UInt32, to d: inout Data) {
        d.append(UInt8((v >> 24) & 0xFF))
        d.append(UInt8((v >> 16) & 0xFF))
        d.append(UInt8((v >> 8) & 0xFF))
        d.append(UInt8(v & 0xFF))
    }

    private static func appendU32LE(_ v: UInt32, to d: inout Data) {
        d.append(UInt8(v & 0xFF))
        d.append(UInt8((v >> 8) & 0xFF))
        d.append(UInt8((v >> 16) & 0xFF))
        d.append(UInt8((v >> 24) & 0xFF))
    }

    private static func appendSynchsafe32(_ v: Int, to d: inout Data) {
        d.append(UInt8((v >> 21) & 0x7F))
        d.append(UInt8((v >> 14) & 0x7F))
        d.append(UInt8((v >> 7) & 0x7F))
        d.append(UInt8(v & 0x7F))
    }

    private static func makeSyntheticFLAC(
        sampleRate: Int,
        channels: Int,
        bitDepth: Int,
        totalSamples: UInt64,
        comments: [(String, String)],
        paddingBeforePictureBytes: Int = 0,
        picturePNG: Data?,
        trailingAudioBytes: Int = 4096
    ) -> Data {
        var out = Data("fLaC".utf8)

        // Block 0: STREAMINFO (34 bytes)
        var streamInfo = Data(repeating: 0, count: 34)
        let chMinus1 = max(0, channels - 1) & 0x07
        let bpsMinus1 = max(0, bitDepth - 1) & 0x1F
        streamInfo[10] = UInt8((sampleRate >> 12) & 0xFF)
        streamInfo[11] = UInt8((sampleRate >> 4) & 0xFF)
        streamInfo[12] = UInt8(((sampleRate & 0x0F) << 4) | (chMinus1 << 1) | ((bpsMinus1 >> 4) & 0x01))
        streamInfo[13] = UInt8(((bpsMinus1 & 0x0F) << 4) | Int((totalSamples >> 32) & 0x0F))
        streamInfo[14] = UInt8((totalSamples >> 24) & 0xFF)
        streamInfo[15] = UInt8((totalSamples >> 16) & 0xFF)
        streamInfo[16] = UInt8((totalSamples >> 8) & 0xFF)
        streamInfo[17] = UInt8(totalSamples & 0xFF)

        let hasMoreAfterStream = !comments.isEmpty || paddingBeforePictureBytes > 0 || picturePNG != nil
        out.append(hasMoreAfterStream ? 0x00 : 0x80)
        appendU24BE(34, to: &out)
        out.append(streamInfo)

        // Block 4: VORBIS_COMMENT (LE)
        if !comments.isEmpty {
            var vorbis = Data()
            let vendor = Data("CloudTuneTest".utf8)
            appendU32LE(UInt32(vendor.count), to: &vorbis)
            vorbis.append(vendor)
            appendU32LE(UInt32(comments.count), to: &vorbis)
            for (k, v) in comments {
                let entry = Data("\(k)=\(v)".utf8)
                appendU32LE(UInt32(entry.count), to: &vorbis)
                vorbis.append(entry)
            }
            let hasMore = paddingBeforePictureBytes > 0 || picturePNG != nil
            out.append((hasMore ? 0x00 : 0x80) | 4)
            appendU24BE(vorbis.count, to: &out)
            out.append(vorbis)
        }

        // Optional Block 1: PADDING (to push PICTURE past 64 KB threshold in streaming tests)
        if paddingBeforePictureBytes > 0 {
            let hasMore = picturePNG != nil
            out.append((hasMore ? 0x00 : 0x80) | 1)
            appendU24BE(paddingBeforePictureBytes, to: &out)
            out.append(Data(repeating: 0, count: paddingBeforePictureBytes))
        }

        // Block 6: PICTURE (BE)
        if let picturePNG {
            var pic = Data()
            appendU32BE(3, to: &pic) // Front Cover
            let mime = Data("image/png".utf8)
            appendU32BE(UInt32(mime.count), to: &pic)
            pic.append(mime)
            let desc = Data("Cover".utf8)
            appendU32BE(UInt32(desc.count), to: &pic)
            pic.append(desc)
            appendU32BE(1800, to: &pic)
            appendU32BE(1800, to: &pic)
            appendU32BE(32, to: &pic)
            appendU32BE(0, to: &pic)
            appendU32BE(UInt32(picturePNG.count), to: &pic)
            pic.append(picturePNG)

            out.append(0x80 | 6)
            appendU24BE(pic.count, to: &out)
            out.append(pic)
        }

        if trailingAudioBytes > 0 {
            out.append(Data(repeating: 0x5A, count: trailingAudioBytes))
        }
        return out
    }

    private static func utf16LEWithBOM(_ s: String) -> Data {
        var d = Data([0xFF, 0xFE])
        d.append(s.data(using: .utf16LittleEndian)!)
        return d
    }

    private static func makeSyntheticID3v24MP3(
        title: String,
        artist: String,
        album: String,
        lyrics: String,
        artworkPNG: Data
    ) -> Data {
        var frames = Data()

        func addFrame(_ id: String, flags2: UInt8 = 0, payload: Data) {
            frames.append(Data(id.utf8))
            appendSynchsafe32(payload.count, to: &frames)
            frames.append(0)
            frames.append(flags2)
            frames.append(payload)
        }

        // TIT2 & TPE1 in UTF-16 with BOM (encoding = 1)
        var tit2 = Data([1])
        tit2.append(utf16LEWithBOM(title))
        addFrame("TIT2", payload: tit2)

        var tpe1 = Data([1])
        tpe1.append(utf16LEWithBOM(artist))
        addFrame("TPE1", payload: tpe1)

        // TALB in UTF-16BE without BOM (encoding = 2)
        var talb = Data([2])
        talb.append(album.data(using: .utf16BigEndian)!)
        addFrame("TALB", payload: talb)

        // USLT in UTF-16 with BOM (encoding = 1, lang = "zho", descriptor = "desc\0\0")
        var uslt = Data([1])
        uslt.append(Data("zho".utf8))
        uslt.append(utf16LEWithBOM("desc"))
        uslt.append(contentsOf: [0x00, 0x00])
        uslt.append(utf16LEWithBOM(lyrics))
        addFrame("USLT", payload: uslt)

        // APIC with v2.4 unsynchronisation flag (0xFF -> 0xFF 0x00)
        var rawApic = Data([3]) // UTF-8 description
        rawApic.append(Data("image/png".utf8))
        rawApic.append(0)
        rawApic.append(3) // Front Cover
        rawApic.append(Data("Front".utf8))
        rawApic.append(0)
        rawApic.append(artworkPNG)

        var unsyncedApic = Data()
        for byte in rawApic {
            unsyncedApic.append(byte)
            if byte == 0xFF {
                unsyncedApic.append(0x00)
            }
        }
        addFrame("APIC", flags2: 0x02, payload: unsyncedApic)

        var tag = Data("ID3".utf8)
        tag.append(contentsOf: [4, 0, 0]) // v2.4.0
        appendSynchsafe32(frames.count, to: &tag)
        tag.append(frames)
        // Append MPEG1 Layer 3 320kbps 44.1kHz stereo frame header: 0xFF 0xFB 0xE0 0x00
        tag.append(contentsOf: [0xFF, 0xFB, 0xE0, 0x00])
        tag.append(Data(repeating: 0, count: 512))
        return tag
    }

    private static func makeSyntheticWAV(
        sampleRate: UInt32,
        channels: UInt16,
        bitDepth: UInt16,
        durationSeconds: Int,
        id3Title: String? = nil
    ) -> Data {
        let bytesPerSample = UInt32(channels) * UInt32(bitDepth / 8)
        let byteRate = sampleRate * bytesPerSample
        let dataChunkSize = byteRate * UInt32(durationSeconds)

        var fmt = Data("fmt ".utf8)
        appendU32LE(16, to: &fmt)
        appendU16LE(1, to: &fmt) // PCM
        appendU16LE(channels, to: &fmt)
        appendU32LE(sampleRate, to: &fmt)
        appendU32LE(byteRate, to: &fmt)
        appendU16LE(UInt16(bytesPerSample), to: &fmt)
        appendU16LE(bitDepth, to: &fmt)

        var id3Chunk = Data()
        if let id3Title {
            var tit2 = Data([3]) // UTF-8
            tit2.append(Data(id3Title.utf8))
            var id3 = Data("ID3".utf8)
            id3.append(contentsOf: [3, 0, 0])
            appendSynchsafe32(10 + tit2.count, to: &id3)
            id3.append(Data("TIT2".utf8))
            appendU32BE(UInt32(tit2.count), to: &id3)
            id3.append(contentsOf: [0, 0])
            id3.append(tit2)

            id3Chunk.append(Data("ID3 ".utf8))
            appendU32LE(UInt32(id3.count), to: &id3Chunk)
            id3Chunk.append(id3)
            if id3.count % 2 == 1 { id3Chunk.append(0) }
        }

        var dataHdr = Data("data".utf8)
        appendU32LE(dataChunkSize, to: &dataHdr)
        // Only write 1 KB of PCM samples so prefix parser exercises virtual dataChunkSize duration math
        let samplePayload = Data(repeating: 0, count: 1024)

        var riff = Data("RIFF".utf8)
        appendU32LE(UInt32(4 + fmt.count + id3Chunk.count + 8) + dataChunkSize, to: &riff)
        riff.append(Data("WAVE".utf8))
        riff.append(fmt)
        riff.append(id3Chunk)
        riff.append(dataHdr)
        riff.append(samplePayload)
        return riff
    }

    private static func makeAtom(_ type: String, payload: Data) -> Data {
        var box = Data()
        appendU32BE(UInt32(8 + payload.count), to: &box)
        box.append(Data(type.utf8))
        box.append(payload)
        return box
    }

    private static func makeSyntheticM4A(
        isALAC: Bool,
        sampleRate: UInt32,
        bitDepth: UInt8,
        title: String,
        artist: String,
        album: String,
        lyrics: String,
        artworkPNG: Data,
        placeMoovAfterLargeMdat: Bool = false
    ) -> Data {
        let ftyp = makeAtom("ftyp", payload: Data("M4A \0\0\0\0M4A mp42".utf8))

        // mdhd v0: version/flags(4) + ctime(4) + mtime(4) + timescale(4) + duration(4) + lang/qual(4)
        var mdhdPayload = Data(repeating: 0, count: 12)
        appendU32BE(sampleRate, to: &mdhdPayload)
        appendU32BE(sampleRate * 180, to: &mdhdPayload) // 180s
        mdhdPayload.append(contentsOf: [0, 0, 0, 0])
        let mdhd = makeAtom("mdhd", payload: mdhdPayload)

        // stsd AudioSampleEntry
        var sampleEntryPayload = Data(repeating: 0, count: 6)
        appendU16BE(1, to: &sampleEntryPayload) // data_reference_index
        appendU16BE(0, to: &sampleEntryPayload) // soundVersion
        sampleEntryPayload.append(Data(repeating: 0, count: 6))
        appendU16BE(2, to: &sampleEntryPayload) // channels = 2
        appendU16BE(UInt16(bitDepth), to: &sampleEntryPayload)
        appendU16BE(0, to: &sampleEntryPayload)
        appendU16BE(0, to: &sampleEntryPayload)
        appendU32BE((min(sampleRate, 65535) << 16), to: &sampleEntryPayload)

        if isALAC {
            var alacCfg = Data(repeating: 0, count: 4) // version+flags
            appendU32BE(4096, to: &alacCfg) // frameLength
            alacCfg.append(0) // compatibleVersion
            alacCfg.append(bitDepth)
            alacCfg.append(contentsOf: [40, 10, 14, 2]) // pb, mb, kb, channels=2
            appendU16BE(255, to: &alacCfg)
            appendU32BE(0, to: &alacCfg)
            appendU32BE(0, to: &alacCfg)
            appendU32BE(sampleRate, to: &alacCfg)
            sampleEntryPayload.append(makeAtom("alac", payload: alacCfg))
        }
        let sampleEntry = makeAtom(isALAC ? "alac" : "mp4a", payload: sampleEntryPayload)

        var stsdPayload = Data(repeating: 0, count: 4)
        appendU32BE(1, to: &stsdPayload)
        stsdPayload.append(sampleEntry)
        let stsd = makeAtom("stsd", payload: stsdPayload)
        let trak = makeAtom("trak", payload: makeAtom("mdia", payload: mdhd + makeAtom("minf", payload: makeAtom("stbl", payload: stsd))))

        func makeIlstItem(typeBytes: [UInt8], dataType: UInt32, value: Data) -> Data {
            var dataPayload = Data()
            appendU32BE(dataType, to: &dataPayload)
            appendU32BE(0, to: &dataPayload)
            dataPayload.append(value)
            let dataAtom = makeAtom("data", payload: dataPayload)

            var item = Data()
            appendU32BE(UInt32(8 + dataAtom.count), to: &item)
            item.append(contentsOf: typeBytes)
            item.append(dataAtom)
            return item
        }

        let ilstPayload =
            makeIlstItem(typeBytes: [0xA9, 0x6E, 0x61, 0x6D], dataType: 1, value: Data(title.utf8)) +
            makeIlstItem(typeBytes: [0xA9, 0x41, 0x52, 0x54], dataType: 1, value: Data(artist.utf8)) +
            makeIlstItem(typeBytes: [0xA9, 0x61, 0x6C, 0x62], dataType: 1, value: Data(album.utf8)) +
            makeIlstItem(typeBytes: [0xA9, 0x6C, 0x79, 0x72], dataType: 1, value: Data(lyrics.utf8)) +
            makeIlstItem(typeBytes: [0x63, 0x6F, 0x76, 0x72], dataType: 14, value: artworkPNG)

        let meta = makeAtom("meta", payload: Data([0, 0, 0, 0]) + makeAtom("ilst", payload: ilstPayload))
        let udta = makeAtom("udta", payload: meta)
        let moov = makeAtom("moov", payload: trak + udta)

        if placeMoovAfterLargeMdat {
            let mdat = makeAtom("mdat", payload: Data(repeating: 0x11, count: 4 * 1024 * 1024 + 65_536))
            return ftyp + mdat + moov
        } else {
            let mdat = makeAtom("mdat", payload: Data(repeating: 0x11, count: 2048))
            return ftyp + moov + mdat
        }
    }

    // MARK: - Tests

    @Test("Binary prefix parser handles FLAC, ID3v2.4 UTF-16/USLT/APIC, WAV, M4A ALAC/AAC, track title cleaning & 4 KB truncation safely")
    func verifyBinaryPrefixAndRichFileParsing() async throws {
        // 1) Track title cleaning
        #expect(Cloud189Protocol.cleanedDisplayTitle(fromFileName: "01. Goldberg Variations, BWV 988 - Aria.flac") == "Goldberg Variations, BWV 988 - Aria")
        #expect(Cloud189Protocol.cleanedDisplayTitle(fromFileName: "02 - Waltz for Debby.mp3") == "Waltz for Debby")
        #expect(Cloud189Protocol.cleanedDisplayTitle(fromFileName: "1-03 Summer (Live).m4a") == "Summer (Live)")
        #expect(Cloud189Protocol.cleanedDisplayTitle(fromFileName: "04. Clair de Lune, L. 75 No. 3.wav") == "Clair de Lune, L. 75 No. 3")
        #expect(Cloud189Protocol.cleanedDisplayTitle(fromFileName: "2025 室内乐现场录音.flac") == "2025 室内乐现场录音")

        // Tiny / degenerate prefix safety (never crashes)
        for len in [0, 1, 3, 7, 15] {
            let tiny = AudioMetadataReader.parsePrefixData(Data(repeating: 0xFF, count: len), fileName: "tiny.flac")
            #expect(tiny.title == nil)
        }

        let crimsonLargePNG = try Self.makeSolidPNG(width: 2000, height: 1500, r: 214, g: 40, b: 40)

        // 2) Full & 4 KB truncated FLAC (24-bit / 96 kHz + Vorbis + >1600px PNG Picture)
        let flacData = Self.makeSyntheticFLAC(
            sampleRate: 96_000,
            channels: 2,
            bitDepth: 24,
            totalSamples: 96_000 * 245,
            comments: [
                ("title", "Waltz for Debby"),
                ("albumartist", "Bill Evans Trio"),
                ("Album", "Sunday at the Village Vanguard"),
                ("Lyrics", "[00:05.00]Opening piano phrase")
            ],
            picturePNG: crimsonLargePNG
        )

        let truncated4KB = AudioMetadataReader.parsePrefixData(flacData.prefix(4096), fileName: "02. Waltz.flac")
        #expect(truncated4KB.codecLabel == "FLAC")
        #expect(truncated4KB.qualityBadge == "24-bit / 96 kHz · FLAC")
        #expect(truncated4KB.sampleRateHz == 96_000)
        #expect(truncated4KB.bitDepth == 24)
        #expect(truncated4KB.channels == 2)
        #expect(abs((truncated4KB.durationSeconds ?? 0) - 245.0) < 0.01)
        #expect(truncated4KB.title == "Waltz for Debby")
        #expect(truncated4KB.artist == "Bill Evans Trio")
        #expect(truncated4KB.album == "Sunday at the Village Vanguard")
        #expect(truncated4KB.embeddedLyrics == "[00:05.00]Opening piano phrase")

        let fullFlac = AudioMetadataReader.parsePrefixData(flacData, fileName: "02. Waltz.flac", maxArtworkPixelSize: 1600)
        let flacArt = try #require(fullFlac.artworkData)
        let artSrc = try #require(CGImageSourceCreateWithData(flacArt as CFData, nil))
        let artProps = try #require(CGImageSourceCopyPropertiesAtIndex(artSrc, 0, nil) as? [CFString: Any])
        #expect((artProps[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue == 1600)
        #expect((artProps[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue == 1200)

        // Check 44.1 kHz decimal badge formatting
        let cdFlac = Self.makeSyntheticFLAC(
            sampleRate: 44_100,
            channels: 2,
            bitDepth: 16,
            totalSamples: 44_100 * 60,
            comments: [],
            picturePNG: nil
        )
        #expect(AudioMetadataReader.parsePrefixData(cdFlac, fileName: "cd.flac").qualityBadge == "16-bit / 44.1 kHz · FLAC")

        // 3) ID3v2.4 with UTF-16 BOM TIT2/TPE1, UTF-16BE TALB, USLT & unsynchronised APIC
        let mp3Data = Self.makeSyntheticID3v24MP3(
            title: "夜曲 Nocturne",
            artist: "肖邦 / Rubinstein",
            album: "浪漫主义钢琴集",
            lyrics: "[00:10.00]月光下的琴声",
            artworkPNG: crimsonLargePNG
        )
        let mp3Meta = AudioMetadataReader.parsePrefixData(mp3Data, fileName: "05. Nocturne.mp3")
        #expect(mp3Meta.title == "夜曲 Nocturne")
        #expect(mp3Meta.artist == "肖邦 / Rubinstein")
        #expect(mp3Meta.album == "浪漫主义钢琴集")
        #expect(mp3Meta.embeddedLyrics == "[00:10.00]月光下的琴声")
        #expect(mp3Meta.artworkData != nil)
        #expect(mp3Meta.qualityBadge == "320 kbps · MP3")

        // 4) WAV prefix with virtual data chunk size & embedded ID3 chunk
        let wavData = Self.makeSyntheticWAV(sampleRate: 96_000, channels: 2, bitDepth: 24, durationSeconds: 312, id3Title: "Clair de Lune")
        let wavMeta = AudioMetadataReader.parsePrefixData(wavData, fileName: "04. Clair.wav")
        #expect(wavMeta.qualityBadge == "24-bit / 96 kHz · WAV")
        #expect(wavMeta.title == "Clair de Lune")
        #expect(abs((wavMeta.durationSeconds ?? 0) - 312.0) < 0.01)

        // 5) M4A ALAC (front moov + trailing moov > 4 MB via readRichMetadata) & AAC
        let alacFront = Self.makeSyntheticM4A(
            isALAC: true,
            sampleRate: 96_000,
            bitDepth: 24,
            title: "Summer",
            artist: "久石让",
            album: "菊次郎的夏天",
            lyrics: "[00:01.00]Summer breeze",
            artworkPNG: crimsonLargePNG
        )
        let alacFrontParsed = AudioMetadataReader.parsePrefixData(alacFront, fileName: "03. Summer.m4a")
        #expect(alacFrontParsed.qualityBadge == "24-bit / 96 kHz · ALAC")
        #expect(alacFrontParsed.title == "Summer")
        #expect(alacFrontParsed.artist == "久石让")
        #expect(alacFrontParsed.embeddedLyrics == "[00:01.00]Summer breeze")
        #expect(alacFrontParsed.artworkData != nil)

        let aacFront = Self.makeSyntheticM4A(
            isALAC: false,
            sampleRate: 48_000,
            bitDepth: 16,
            title: "AAC Track",
            artist: "Artist",
            album: "Album",
            lyrics: "Plain lyric",
            artworkPNG: crimsonLargePNG
        )
        #expect(AudioMetadataReader.parsePrefixData(aacFront, fileName: "aac.m4a").qualityBadge == "AAC · M4A")

        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-media-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        let trailingMoovURL = tempDir.appendingPathComponent("03. TrailingMoov.m4a")
        let trailingMoovData = Self.makeSyntheticM4A(
            isALAC: true,
            sampleRate: 48_000,
            bitDepth: 24,
            title: "Trailing Moov Sonata",
            artist: "Glenn Gould",
            album: "Bach Studio",
            lyrics: "[00:02.00]Aria",
            artworkPNG: crimsonLargePNG,
            placeMoovAfterLargeMdat: true
        )
        try trailingMoovData.write(to: trailingMoovURL, options: .atomic)
        let rich = await AudioMetadataReader.readRichMetadata(from: trailingMoovURL, fallbackTitle: "", fallbackAlbum: "")
        #expect(rich.nowPlaying.title == "Trailing Moov Sonata")
        #expect(rich.nowPlaying.artist == "Glenn Gould")
        #expect(rich.parsed.qualityBadge == "24-bit / 48 kHz · ALAC")
        #expect(rich.parsed.artworkData != nil)

        // 6) A FLAC cover larger than 4 MiB is still read from local files
        let hugeCoverURL = tempDir.appendingPathComponent("04. HugeCover.flac")
        try Self.makeSyntheticFLAC(
            sampleRate: 44_100,
            channels: 2,
            bitDepth: 16,
            totalSamples: 44_100 * 60,
            comments: [("TITLE", "Huge Cover")],
            picturePNG: crimsonLargePNG + Data(count: 5 * 1024 * 1024)
        ).write(to: hugeCoverURL, options: .atomic)
        let hugeCover = await AudioMetadataReader.readRichMetadata(from: hugeCoverURL, fallbackTitle: "", fallbackAlbum: "")
        #expect(hugeCover.parsed.title == "Huge Cover")
        #expect(hugeCover.parsed.artworkData != nil)

        // 7) The movie header decides the MP4 duration, not whichever track (chapters, video) comes last
        func durationAtom(_ type: String, milliseconds: UInt32) -> Data {
            var payload = Data(count: 12)
            Self.appendU32BE(1000, to: &payload)
            Self.appendU32BE(milliseconds, to: &payload)
            return Self.makeAtom(type, payload: payload + Data(count: 4))
        }
        let tracks = [200_000, 199_400].map { ms in
            Self.makeAtom("trak", payload: Self.makeAtom("mdia", payload: durationAtom("mdhd", milliseconds: ms)))
        }
        let chaptered = Self.makeAtom("ftyp", payload: Data("M4A \0\0\0\0M4A mp42".utf8))
            + Self.makeAtom("moov", payload: durationAtom("mvhd", milliseconds: 200_010) + tracks[0] + tracks[1])
        #expect(AudioMetadataReader.parsePrefixData(chaptered, fileName: "chapters.m4a").durationSeconds == 200.01)
    }

    @Test("ID3 text marked Latin-1 is read as GBK or UTF-8 only when the bytes clearly are, and Western accents stay intact")
    func verifyLegacyID3TextEncodingDetection() throws {
        let gb18030 = String.Encoding(
            rawValue: CFStringConvertEncodingToNSStringEncoding(CFStringEncoding(CFStringEncodings.GB_18030_2000.rawValue))
        )
        func parsedTitle(_ bytes: Data) -> String? {
            var frame = Data("TIT2".utf8)
            Self.appendU32BE(UInt32(bytes.count + 1), to: &frame)
            frame.append(contentsOf: [0, 0, 0]) // flags, then encoding 0
            frame.append(bytes)
            var tag = Data([0x49, 0x44, 0x33, 3, 0, 0])
            Self.appendSynchsafe32(frame.count, to: &tag)
            return AudioMetadataReader.parsePrefixData(tag + frame, fileName: "legacy.mp3").title
        }
        for title in ["周杰伦", "李娜", "朱镕基", "鄧麗君", "DJ阿杰", "Love 爱", "張學友 LIVE", "黄家驹 - 海阔天空 (Live)"] {
            #expect(parsedTitle(try #require(title.data(using: gb18030))) == title)
        }
        for title in ["Beyoncé", "周杰伦"] {
            #expect(parsedTitle(Data(title.utf8)) == title)
        }
        for title in ["Beyoncé", "Björk", "Größe", "Motörhead", "créée", "Sigur Rós", "Ação", "CANÇÃO DO CORAÇÃO", "Nº 1", "BÊNÇÃOS", "2ª CANÇÃO", "«CANÇÕES»", "Plain"] {
            #expect(parsedTitle(try #require(title.data(using: .isoLatin1))) == title)
        }
    }

    @Test("StreamProxyServer emits two-stage onEarlyMetadata without extra upstream connections or probe triggers")
    func verifyStreamProxyEarlyMetadataCallback() async throws {
        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cloudtune-early-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)

        let coverPNG = try Self.makeSolidPNG(width: 512, height: 512, r: 24, g: 120, b: 92)
        // Push PICTURE block past 64 KB (96 KB padding) so stage-1 callback fires at 64 KB with specs/tags, and stage-2 fires once cover arrives!
        let flacStreamBytes = Self.makeSyntheticFLAC(
            sampleRate: 96_000,
            channels: 2,
            bitDepth: 24,
            totalSamples: 96_000 * 180,
            comments: [
                ("TITLE", "Live Stream Prelude"),
                ("ARTIST", "Chamber Ensemble"),
                ("ALBUM", "Concert Hall")
            ],
            paddingBeforePictureBytes: 96 * 1024,
            picturePNG: coverPNG,
            trailingAudioBytes: 96 * 1024
        )

        let upstreamCalls = LockedCollector<[(range: String?, permitsInUse: Int)]>([])
        let earlyCallbacks = LockedCollector<[(String, String, ParsedAudioMetadata)]>([])
        let semaphore = GlobalTransferSemaphore(maxPermits: 1)

        let fetcher = SyntheticUpstreamFetcher { _, rangeHeader in
            let inUse = await semaphore.activePermits
            upstreamCalls.withValue { $0.append((rangeHeader, inUse)) }
            let total = UInt64(flacStreamBytes.count)
            let span = RangeHeaderValidator.parseRequestRange(rangeHeader)?.resolve(totalLength: total) ?? (start: 0, end: total - 1)
            let stream = AsyncThrowingStream<Data, Error> { cont in
                var offset = Int(span.start)
                while offset <= Int(span.end) {
                    let end = min(Int(span.end) + 1, offset + 16 * 1024)
                    cont.yield(flacStreamBytes.subdata(in: offset..<end))
                    offset = end
                }
                cont.finish()
            }
            return (206, ["content-range": "bytes \(span.start)-\(span.end)/\(total)"], stream)
        }

        let proxy = try StreamProxyServer(
            semaphore: semaphore,
            fetcher: fetcher,
            onEarlyMetadata: { accountHash, trackId, meta in
                earlyCallbacks.withValue { $0.append((accountHash, trackId, meta)) }
            }
        )
        let cacheStore = try CacheStore(cacheDirectory: tempDir.appendingPathComponent("cache"))
        let streamURL = await proxy.registerSource(
            StreamSourceRegistration(
                accountHash: "acc_early",
                trackId: "track_flac_1",
                remoteURL: URL(string: "https://media.example.invalid/prelude.flac")!,
                cacheDestinationURL: tempDir.appendingPathComponent("cache/track_flac_1.flac"),
                expectedSize: UInt64(flacStreamBytes.count),
                fileName: "01. Prelude.flac",
                cacheLimitBytes: 64 * 1024 * 1024
            ),
            cacheStore: cacheStore
        )

        // 1) 2-byte Range probe, answered from the first slice of the actual stream
        var probeReq = URLRequest(url: streamURL)
        probeReq.setValue("bytes=0-1", forHTTPHeaderField: "Range")
        let (_, _) = try await URLSession.shared.data(for: probeReq)

        // 2) Full playback stream from 0 emits early specs/tags at 64 KB AND enriched cover within 1.5 MB on the single stream connection!
        let (receivedBytes, _) = try await URLSession.shared.data(from: streamURL)
        #expect(receivedBytes == flacStreamBytes)

        // The first slice may already have cached this small file whole; the body then comes from disk without waiting for the parser.
        let deadline = ContinuousClock.now + .seconds(10)
        while earlyCallbacks.withValue({ $0.count }) < 2 && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        let events = earlyCallbacks.withValue { $0 }
        try #require(events.count == 2)
        #expect(events[0].0 == "acc_early")
        #expect(events[0].1 == "track_flac_1")
        #expect(events[0].2.qualityBadge == "24-bit / 96 kHz · FLAC")
        #expect(events[0].2.title == "Live Stream Prelude")
        #expect(events[0].2.artworkData == nil)

        #expect(events[1].2.qualityBadge == "24-bit / 96 kHz · FLAC")
        #expect(events[1].2.artworkData != nil)

        // Probe, playback and metadata share a single upstream open
        #expect(upstreamCalls.withValue { $0.count } == 1)
        await proxy.shutdown()
    }

    @Test("LyricsParser supports multi-tag lines, [offset:], bilingual merge, GB18030 decoding, plain fallback & activeLineIndex binary search")
    func verifyLyricsParserAndBinarySearch() throws {
        let lrcText = """
        [ti:菊次郎的夏天]
        [ar:久石让]
        [offset:+500]
        [00:15.20][01:32.40]副歌主题回旋
        [00:05.000]Opening piano motif
        [00:05.004]开场钢琴动机
        [00:42:50]Mid-phrase colon centiseconds
        [01:02:03.25]Encore hour-format marker
        """

        let gb18030Enc = String.Encoding(
            rawValue: CFStringConvertEncodingToNSStringEncoding(CFStringEncoding(CFStringEncodings.GB_18030_2000.rawValue))
        )
        let gbBytes = try #require(lrcText.data(using: gb18030Enc))
        // Ensure gbBytes is NOT valid UTF-8 so GB18030 fallback is genuinely exercised
        #expect(String(data: gbBytes, encoding: .utf8) == nil)

        let doc = LyricsParser.parse(data: gbBytes)
        #expect(doc.isSynchronized == true)
        #expect(abs(doc.offsetSeconds - 0.5) < 1e-6)
        #expect(doc.lines.count == 5)

        // [00:05.000] shifted by +500ms -> 4.5s, merged with [00:05.004] -> 4.504s (delta 0.004 < 0.01s)
        #expect(abs((doc.lines[0].startTimeSeconds ?? -1) - 4.5) < 0.01)
        #expect(doc.lines[0].primaryText == "Opening piano motif")
        #expect(doc.lines[0].secondaryText == "开场钢琴动机")

        // Multi-tag [00:15.20] -> 14.70s and [01:32.40] -> 91.90s sorted properly around [00:42:50] -> 42.00s
        #expect(abs((doc.lines[1].startTimeSeconds ?? -1) - 14.70) < 0.01)
        #expect(doc.lines[1].primaryText == "副歌主题回旋")
        #expect(abs((doc.lines[2].startTimeSeconds ?? -1) - 42.00) < 0.01)
        #expect(abs((doc.lines[3].startTimeSeconds ?? -1) - 91.90) < 0.01)
        #expect(doc.lines[3].primaryText == "副歌主题回旋")
        #expect(abs((doc.lines[4].startTimeSeconds ?? -1) - 3722.75) < 0.01)

        // Binary search with +0.08s lookahead
        #expect(doc.activeLineIndex(at: 1.0) == nil)
        #expect(doc.activeLineIndex(at: 4.43) == 0) // 4.43 + 0.08 = 4.51 >= 4.50
        #expect(doc.activeLineIndex(at: 20.0) == 1)
        #expect(doc.activeLineIndex(at: 92.0) == 3)

        // Word-by-word timing tags never show up in the text
        let wordTimed = LyricsParser.parse("""
        [00:01.00]<00:01.00> When <00:01.40> the <00:01.80> music <00:02.20>
        [00:03.00]<00:03.00>你<00:03.20>好[00:03.40]世界
        [00:05.00]Track 3 <Live> [2:30]
        """)
        #expect(wordTimed.lines.map(\.primaryText) == ["When the music", "你好世界", "Track 3 <Live> [2:30]"])

        // Plain unsynchronized lyrics fallback
        let plainDoc = LyricsParser.parse("第一行纯文本歌词\n第二行纯文本歌词")
        #expect(plainDoc.isSynchronized == false)
        #expect(plainDoc.lines.count == 2)
        #expect(plainDoc.activeLineIndex(at: 10.0) == nil)
    }

    @Test("ArtworkPaletteExtractor luminance clamping, defaultVinylArtworkPNGData & RepresentativeFixture lyrics/qualityBadge parity")
    func verifyPaletteDefaultVinylAndRepresentativeFixture() async throws {
        #expect(ArtworkPaletteExtractor.extract(from: nil) == .emeraldStudioDefault)

        let rubyPNG = try Self.makeSolidPNG(width: 128, height: 128, r: 220, g: 38, b: 38)
        let rubyPalette = ArtworkPaletteExtractor.extract(from: rubyPNG)
        #expect(rubyPalette.primary.r > rubyPalette.primary.g)
        #expect(rubyPalette.primary.r > rubyPalette.primary.b)
        #expect(rubyPalette.accent.r > rubyPalette.primary.r)

        let vinyl1 = try #require(ArtworkPaletteExtractor.defaultVinylArtworkPNGData(dimension: 768))
        let vinyl2 = try #require(ArtworkPaletteExtractor.defaultVinylArtworkPNGData(dimension: 768))
        #expect(vinyl1 == vinyl2)
        let vinylSrc = try #require(CGImageSourceCreateWithData(vinyl1 as CFData, nil))
        let vinylProps = try #require(CGImageSourceCopyPropertiesAtIndex(vinylSrc, 0, nil) as? [CFString: Any])
        #expect((vinylProps[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue == 768)
        #expect((vinylProps[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue == 768)

        #if canImport(MediaPlayer)
        await MainActor.run {
            let coord = NowPlayingCoordinator()
            coord.updateNowPlaying(
                metadata: NowPlayingMetadata(title: "No Cover Track", artist: "Artist", album: "Album", artworkData: nil),
                isPlaying: true,
                elapsedSeconds: 12,
                durationSeconds: 180,
                forceUpdate: true
            )
            let vinylArtwork = MPNowPlayingInfoCenter.default().nowPlayingInfo?[MPMediaItemPropertyArtwork] as? MPMediaItemArtwork
            #expect((vinylArtwork?.image(at: CGSize(width: 256, height: 256))?.size.width ?? 0) > 0)
            coord.updateNowPlaying(metadata: nil, isPlaying: false, elapsedSeconds: 0, durationSeconds: 0, forceUpdate: true)
        }
        #endif

        let fixtureURL = mediaTestsRepoRootURL().appendingPathComponent("contracts/representative-state.json")
        let fixture = try RepresentativeFixture.load(from: fixtureURL)
        #expect(fixture.nowPlaying.qualityBadge == "24-bit / 96 kHz · FLAC")
        let fixtureLrc = try #require(fixture.nowPlaying.lyricsLrc)
        let fixtureLyricsDoc = LyricsParser.parse(fixtureLrc)
        #expect(fixtureLyricsDoc.isSynchronized == true)
        #expect(fixtureLyricsDoc.lines.count == 10)
        let activeIdx = try #require(fixtureLyricsDoc.activeLineIndex(at: fixture.nowPlaying.currentTimeSeconds))
        #expect(!fixtureLyricsDoc.lines[activeIdx].primaryText.isEmpty)
        #expect(fixtureLyricsDoc.lines[activeIdx].secondaryText != nil)
    }
}
