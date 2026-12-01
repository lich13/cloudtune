package com.gosu.cloudtune.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import com.gosu.cloudtune.media.ArtworkPalette
import com.gosu.cloudtune.media.ArtworkPaletteExtractor
import com.gosu.cloudtune.media.AudioMetadataHelper
import com.gosu.cloudtune.media.ExtractedAudioMetadata
import com.gosu.cloudtune.media.LyricsParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class MediaAndLyricsTest {
    private fun locateContractsFile(name: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            val candidate = File(dir, "contracts/$name")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("Could not locate contracts/$name")
    }

    private fun makeSolidPng(width: Int, height: Int, argb: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(argb)
        val out = ByteArrayOutputStream()
        assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
        bmp.recycle()
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.writeU16BE(v: Int) {
        write((v ushr 8) and 0xFF)
        write(v and 0xFF)
    }

    private fun ByteArrayOutputStream.writeU16LE(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeU24BE(v: Int) {
        write((v ushr 16) and 0xFF)
        write((v ushr 8) and 0xFF)
        write(v and 0xFF)
    }

    private fun ByteArrayOutputStream.writeU32BE(v: Long) {
        write(((v ushr 24) and 0xFFL).toInt())
        write(((v ushr 16) and 0xFFL).toInt())
        write(((v ushr 8) and 0xFFL).toInt())
        write((v and 0xFFL).toInt())
    }

    private fun ByteArrayOutputStream.writeU32LE(v: Long) {
        write((v and 0xFFL).toInt())
        write(((v ushr 8) and 0xFFL).toInt())
        write(((v ushr 16) and 0xFFL).toInt())
        write(((v ushr 24) and 0xFFL).toInt())
    }

    private fun ByteArrayOutputStream.writeSynchsafe32(v: Int) {
        write((v ushr 21) and 0x7F)
        write((v ushr 14) and 0x7F)
        write((v ushr 7) and 0x7F)
        write(v and 0x7F)
    }

    private fun makeSyntheticFlac(
        sampleRate: Int,
        channels: Int,
        bitDepth: Int,
        totalSamples: Long,
        comments: List<Pair<String, String>>,
        paddingBeforePicBytes: Int = 0,
        picturePng: ByteArray?,
        trailingAudioBytes: Int = 4096
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))

        val si = ByteArray(34)
        val chM1 = (channels - 1).coerceAtLeast(0) and 0x07
        val bdM1 = (bitDepth - 1).coerceAtLeast(0) and 0x1F
        si[10] = ((sampleRate ushr 12) and 0xFF).toByte()
        si[11] = ((sampleRate ushr 4) and 0xFF).toByte()
        si[12] = (((sampleRate and 0x0F) shl 4) or (chM1 shl 1) or ((bdM1 ushr 4) and 0x01)).toByte()
        si[13] = (((bdM1 and 0x0F) shl 4) or ((totalSamples ushr 32) and 0x0FL).toInt()).toByte()
        si[14] = ((totalSamples ushr 24) and 0xFFL).toByte()
        si[15] = ((totalSamples ushr 16) and 0xFFL).toByte()
        si[16] = ((totalSamples ushr 8) and 0xFFL).toByte()
        si[17] = (totalSamples and 0xFFL).toByte()

        val hasAfterSi = comments.isNotEmpty() || paddingBeforePicBytes > 0 || picturePng != null
        out.write(if (hasAfterSi) 0x00 else 0x80)
        out.writeU24BE(34)
        out.write(si)

        if (comments.isNotEmpty()) {
            val vb = ByteArrayOutputStream()
            val vendor = "CloudTuneAndroidTest".toByteArray(Charsets.UTF_8)
            vb.writeU32LE(vendor.size.toLong())
            vb.write(vendor)
            vb.writeU32LE(comments.size.toLong())
            for ((k, v) in comments) {
                val entry = "$k=$v".toByteArray(Charsets.UTF_8)
                vb.writeU32LE(entry.size.toLong())
                vb.write(entry)
            }
            val vbBytes = vb.toByteArray()
            val hasMore = paddingBeforePicBytes > 0 || picturePng != null
            out.write((if (hasMore) 0x00 else 0x80) or 4)
            out.writeU24BE(vbBytes.size)
            out.write(vbBytes)
        }

        if (paddingBeforePicBytes > 0) {
            val hasMore = picturePng != null
            out.write((if (hasMore) 0x00 else 0x80) or 1)
            out.writeU24BE(paddingBeforePicBytes)
            out.write(ByteArray(paddingBeforePicBytes))
        }

        if (picturePng != null) {
            val pic = ByteArrayOutputStream()
            pic.writeU32BE(3L)
            val mime = "image/png".toByteArray(Charsets.US_ASCII)
            pic.writeU32BE(mime.size.toLong())
            pic.write(mime)
            val desc = "Front".toByteArray(Charsets.UTF_8)
            pic.writeU32BE(desc.size.toLong())
            pic.write(desc)
            pic.writeU32BE(2000L)
            pic.writeU32BE(1500L)
            pic.writeU32BE(32L)
            pic.writeU32BE(0L)
            pic.writeU32BE(picturePng.size.toLong())
            pic.write(picturePng)
            val picBytes = pic.toByteArray()
            out.write(0x80 or 6)
            out.writeU24BE(picBytes.size)
            out.write(picBytes)
        }

        if (trailingAudioBytes > 0) {
            out.write(ByteArray(trailingAudioBytes) { 0x42 })
        }
        return out.toByteArray()
    }

    private fun utf16LeWithBom(s: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0xFF)
        out.write(0xFE)
        out.write(s.toByteArray(Charsets.UTF_16LE))
        return out.toByteArray()
    }

    private fun makeSyntheticId3v24Mp3(
        title: String,
        artist: String,
        album: String,
        lyrics: String,
        artworkPng: ByteArray
    ): ByteArray {
        val frames = ByteArrayOutputStream()
        fun addFrame(id: String, flag2: Int = 0, payload: ByteArray) {
            frames.write(id.toByteArray(Charsets.US_ASCII))
            frames.writeSynchsafe32(payload.size)
            frames.write(0)
            frames.write(flag2)
            frames.write(payload)
        }

        addFrame("TIT2", payload = byteArrayOf(1) + utf16LeWithBom(title))
        addFrame("TPE1", payload = byteArrayOf(1) + utf16LeWithBom(artist))
        addFrame("TALB", payload = byteArrayOf(2) + album.toByteArray(Charsets.UTF_16BE))

        val uslt = ByteArrayOutputStream()
        uslt.write(1)
        uslt.write("zho".toByteArray(Charsets.US_ASCII))
        uslt.write(utf16LeWithBom("desc"))
        uslt.write(0)
        uslt.write(0)
        uslt.write(utf16LeWithBom(lyrics))
        addFrame("USLT", payload = uslt.toByteArray())

        val apicRaw = ByteArrayOutputStream()
        apicRaw.write(3)
        apicRaw.write("image/png".toByteArray(Charsets.US_ASCII))
        apicRaw.write(0)
        apicRaw.write(3)
        apicRaw.write("Cover".toByteArray(Charsets.UTF_8))
        apicRaw.write(0)
        apicRaw.write(artworkPng)

        val apicUnsync = ByteArrayOutputStream()
        for (b in apicRaw.toByteArray()) {
            apicUnsync.write(b.toInt())
            if ((b.toInt() and 0xFF) == 0xFF) apicUnsync.write(0)
        }
        addFrame("APIC", flag2 = 0x02, payload = apicUnsync.toByteArray())

        val frameBytes = frames.toByteArray()
        val mp3 = ByteArrayOutputStream()
        mp3.write("ID3".toByteArray(Charsets.US_ASCII))
        mp3.write(byteArrayOf(4, 0, 0))
        mp3.writeSynchsafe32(frameBytes.size)
        mp3.write(frameBytes)
        mp3.write(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0xE0.toByte(), 0x00))
        mp3.write(ByteArray(512))
        return mp3.toByteArray()
    }

    private fun makeSyntheticWav(
        sampleRate: Long,
        channels: Int,
        bitDepth: Int,
        durationSeconds: Int,
        id3Title: String? = null
    ): ByteArray {
        val bytesPerSample = channels * (bitDepth / 8)
        val byteRate = sampleRate * bytesPerSample
        val dataChunkSize = byteRate * durationSeconds

        val fmt = ByteArrayOutputStream()
        fmt.write("fmt ".toByteArray(Charsets.US_ASCII))
        fmt.writeU32LE(16L)
        fmt.writeU16LE(1)
        fmt.writeU16LE(channels)
        fmt.writeU32LE(sampleRate)
        fmt.writeU32LE(byteRate)
        fmt.writeU16LE(bytesPerSample)
        fmt.writeU16LE(bitDepth)

        val id3Chunk = ByteArrayOutputStream()
        if (id3Title != null) {
            val tit2Payload = byteArrayOf(3) + id3Title.toByteArray(Charsets.UTF_8)
            val id3 = ByteArrayOutputStream()
            id3.write("ID3".toByteArray(Charsets.US_ASCII))
            id3.write(byteArrayOf(3, 0, 0))
            id3.writeSynchsafe32(10 + tit2Payload.size)
            id3.write("TIT2".toByteArray(Charsets.US_ASCII))
            id3.writeU32BE(tit2Payload.size.toLong())
            id3.write(byteArrayOf(0, 0))
            id3.write(tit2Payload)
            val id3Bytes = id3.toByteArray()
            id3Chunk.write("ID3 ".toByteArray(Charsets.US_ASCII))
            id3Chunk.writeU32LE(id3Bytes.size.toLong())
            id3Chunk.write(id3Bytes)
            if (id3Bytes.size % 2 == 1) id3Chunk.write(0)
        }

        val riff = ByteArrayOutputStream()
        riff.write("RIFF".toByteArray(Charsets.US_ASCII))
        riff.writeU32LE(4L + fmt.size() + id3Chunk.size() + 8L + dataChunkSize)
        riff.write("WAVE".toByteArray(Charsets.US_ASCII))
        riff.write(fmt.toByteArray())
        riff.write(id3Chunk.toByteArray())
        riff.write("data".toByteArray(Charsets.US_ASCII))
        riff.writeU32LE(dataChunkSize)
        riff.write(ByteArray(1024))
        return riff.toByteArray()
    }

    private fun makeMp4Atom(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(8 + payload.size)
        out.writeU32BE((8 + payload.size).toLong())
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    private fun makeSyntheticM4a(
        isAlac: Boolean,
        sampleRate: Long,
        bitDepth: Int,
        title: String,
        artist: String,
        album: String,
        lyrics: String,
        artworkPng: ByteArray
    ): ByteArray {
        val ftyp = makeMp4Atom("ftyp", "M4A \u0000\u0000\u0000\u0000M4A mp42".toByteArray(Charsets.ISO_8859_1))

        val mdhdPayload = ByteArrayOutputStream()
        mdhdPayload.write(ByteArray(12))
        mdhdPayload.writeU32BE(sampleRate)
        mdhdPayload.writeU32BE(sampleRate * 200L)
        mdhdPayload.write(ByteArray(4))
        val mdhd = makeMp4Atom("mdhd", mdhdPayload.toByteArray())

        val se = ByteArrayOutputStream()
        se.write(ByteArray(6))
        se.writeU16BE(1)
        se.writeU16BE(0)
        se.write(ByteArray(6))
        se.writeU16BE(2)
        se.writeU16BE(bitDepth)
        se.writeU16BE(0)
        se.writeU16BE(0)
        se.writeU32BE(minOf(sampleRate, 65535L) shl 16)
        if (isAlac) {
            val cfg = ByteArrayOutputStream()
            cfg.write(ByteArray(4))
            cfg.writeU32BE(4096L)
            cfg.write(0)
            cfg.write(bitDepth)
            cfg.write(byteArrayOf(40, 10, 14, 2))
            cfg.writeU16BE(255)
            cfg.writeU32BE(0L)
            cfg.writeU32BE(0L)
            cfg.writeU32BE(sampleRate)
            se.write(makeMp4Atom("alac", cfg.toByteArray()))
        }
        val sampleEntry = makeMp4Atom(if (isAlac) "alac" else "mp4a", se.toByteArray())

        val stsdPayload = ByteArrayOutputStream()
        stsdPayload.write(ByteArray(4))
        stsdPayload.writeU32BE(1L)
        stsdPayload.write(sampleEntry)
        val stsd = makeMp4Atom("stsd", stsdPayload.toByteArray())
        val trak = makeMp4Atom("trak", makeMp4Atom("mdia", mdhd + makeMp4Atom("minf", makeMp4Atom("stbl", stsd))))

        fun makeIlstItem(typeBytes: ByteArray, dataType: Long, value: ByteArray): ByteArray {
            val dp = ByteArrayOutputStream()
            dp.writeU32BE(dataType)
            dp.writeU32BE(0L)
            dp.write(value)
            val dataAtom = makeMp4Atom("data", dp.toByteArray())
            val item = ByteArrayOutputStream()
            item.writeU32BE((8 + dataAtom.size).toLong())
            item.write(typeBytes)
            item.write(dataAtom)
            return item.toByteArray()
        }

        val ilstPayload =
            makeIlstItem(byteArrayOf(0xA9.toByte(), 0x6E, 0x61, 0x6D), 1L, title.toByteArray(Charsets.UTF_8)) +
                makeIlstItem(byteArrayOf(0xA9.toByte(), 0x41, 0x52, 0x54), 1L, artist.toByteArray(Charsets.UTF_8)) +
                makeIlstItem(byteArrayOf(0xA9.toByte(), 0x61, 0x6C, 0x62), 1L, album.toByteArray(Charsets.UTF_8)) +
                makeIlstItem(byteArrayOf(0xA9.toByte(), 0x6C, 0x79, 0x72), 1L, lyrics.toByteArray(Charsets.UTF_8)) +
                makeIlstItem(byteArrayOf(0x63, 0x6F, 0x76, 0x72), 14L, artworkPng)

        val meta = makeMp4Atom("meta", ByteArray(4) + makeMp4Atom("ilst", ilstPayload))
        val moov = makeMp4Atom("moov", trak + makeMp4Atom("udta", meta))
        return ftyp + moov + makeMp4Atom("mdat", ByteArray(1024))
    }

    @Test
    fun verifyBinaryPrefixTruncationDualArtworkResolutionAndRichExtract() {
        assertEquals("Goldberg Variations, BWV 988 - Aria", Cloud189Protocol.cleanedDisplayTitle("01. Goldberg Variations, BWV 988 - Aria.flac"))
        assertEquals("Waltz for Debby", Cloud189Protocol.cleanedDisplayTitle("02 - Waltz for Debby.mp3"))
        assertEquals("Summer (Live)", Cloud189Protocol.cleanedDisplayTitle("1-03 Summer (Live).m4a"))
        assertEquals("Clair de Lune, L. 75 No. 3", Cloud189Protocol.cleanedDisplayTitle("04. Clair de Lune, L. 75 No. 3.wav"))
        assertEquals("2025 室内乐现场录音", Cloud189Protocol.cleanedDisplayTitle("2025 室内乐现场录音.flac"))

        for (len in listOf(0, 1, 3, 7, 15)) {
            val tiny = AudioMetadataHelper.parsePrefixBytes(ByteArray(len) { 0xFF.toByte() }, "01. Tiny.flac")
            assertEquals("Tiny", tiny.title)
            assertNull(tiny.qualityBadge)
        }

        val largeCrimsonPng = makeSolidPng(2000, 1500, Color.rgb(214, 40, 40))
        val flacBytes = makeSyntheticFlac(
            sampleRate = 96_000,
            channels = 2,
            bitDepth = 24,
            totalSamples = 96_000L * 245L,
            comments = listOf(
                "title" to "Waltz for Debby",
                "albumartist" to "Bill Evans Trio",
                "album" to "Sunday at the Village Vanguard",
                "lyrics" to "[00:05.00]Opening piano phrase"
            ),
            picturePng = largeCrimsonPng
        )

        // 4 KB truncated prefix safely extracts STREAMINFO + VORBIS_COMMENT without crashing
        val truncMeta = AudioMetadataHelper.parsePrefixBytes(flacBytes.copyOf(4096), "02. Waltz.flac")
        assertEquals("24-bit / 96 kHz · FLAC", truncMeta.qualityBadge)
        assertEquals("Waltz for Debby", truncMeta.title)
        assertEquals("Bill Evans Trio", truncMeta.artist)
        assertEquals("Sunday at the Village Vanguard", truncMeta.album)
        assertEquals("[00:05.00]Opening piano phrase", truncMeta.embeddedLyrics)
        assertTrue(abs((truncMeta.durationSeconds ?: 0.0) - 245.0) < 0.01)

        // Full prefix extracts both 512px Binder-safe artworkBytes AND 1600px hiResArtworkBytes
        val fullFlac = AudioMetadataHelper.parsePrefixBytes(flacBytes, "02. Waltz.flac")
        val thumbBytes = requireNotNull(fullFlac.artworkBytes)
        val hiResBytes = requireNotNull(fullFlac.hiResArtworkBytes)
        assertTrue(thumbBytes.size <= AudioMetadataHelper.MAX_INLINE_ARTWORK_BYTES)
        val thumbBmp = requireNotNull(BitmapFactory.decodeByteArray(thumbBytes, 0, thumbBytes.size))
        val hiResBmp = requireNotNull(BitmapFactory.decodeByteArray(hiResBytes, 0, hiResBytes.size))
        assertEquals(512, thumbBmp.width)
        assertEquals(1600, hiResBmp.width)
        assertEquals(1200, hiResBmp.height)
        thumbBmp.recycle()
        hiResBmp.recycle()

        val cdFlac = makeSyntheticFlac(44_100, 2, 16, 44_100L * 60L, emptyList(), picturePng = null)
        assertEquals("16-bit / 44.1 kHz · FLAC", AudioMetadataHelper.parsePrefixBytes(cdFlac, "cd.flac").qualityBadge)

        // ID3v2.4 UTF-16 BOM + USLT + unsync APIC
        val mp3Bytes = makeSyntheticId3v24Mp3(
            title = "夜曲 Nocturne",
            artist = "肖邦 / Rubinstein",
            album = "浪漫主义钢琴集",
            lyrics = "[00:10.00]月光下的琴声",
            artworkPng = largeCrimsonPng
        )
        val mp3Meta = AudioMetadataHelper.parsePrefixBytes(mp3Bytes, "05. Nocturne.mp3")
        assertEquals("夜曲 Nocturne", mp3Meta.title)
        assertEquals("肖邦 / Rubinstein", mp3Meta.artist)
        assertEquals("浪漫主义钢琴集", mp3Meta.album)
        assertEquals("[00:10.00]月光下的琴声", mp3Meta.embeddedLyrics)
        assertNotNull(mp3Meta.hiResArtworkBytes)
        assertEquals("320 kbps · MP3", mp3Meta.qualityBadge)

        // WAV & M4A (ALAC + AAC)
        val wavBytes = makeSyntheticWav(96_000L, 2, 24, 312, id3Title = "Clair de Lune")
        val wavMeta = AudioMetadataHelper.parsePrefixBytes(wavBytes, "04. Clair.wav")
        assertEquals("24-bit / 96 kHz · WAV", wavMeta.qualityBadge)
        assertEquals("Clair de Lune", wavMeta.title)
        assertTrue(abs((wavMeta.durationSeconds ?: 0.0) - 312.0) < 0.01)

        val alacBytes = makeSyntheticM4a(true, 48_000L, 24, "Summer", "久石让", "菊次郎的夏天", "[00:01.00]Breeze", largeCrimsonPng)
        val alacMeta = AudioMetadataHelper.parsePrefixBytes(alacBytes, "03. Summer.m4a")
        assertEquals("24-bit / 48 kHz · ALAC", alacMeta.qualityBadge)
        assertEquals("Summer", alacMeta.title)
        assertEquals("[00:01.00]Breeze", alacMeta.embeddedLyrics)

        val aacBytes = makeSyntheticM4a(false, 48_000L, 16, "AAC", "Artist", "Album", "Plain", largeCrimsonPng)
        assertEquals("AAC · M4A", AudioMetadataHelper.parsePrefixBytes(aacBytes, "aac.m4a").qualityBadge)

        // Local file extract() combines pure binary + fallback cleanly
        val tempDir = Files.createTempDirectory("cloudtune-media-kt").toFile()
        try {
            val flacFile = File(tempDir, "02. Waltz.flac").apply { writeBytes(flacBytes) }
            val extracted = AudioMetadataHelper.extract(flacFile, fallbackTitle = "Fallback", fallbackAlbum = "FallbackAlbum")
            assertEquals("Waltz for Debby", extracted.title)
            assertEquals("24-bit / 96 kHz · FLAC", extracted.qualityBadge)
            assertNotNull(extracted.hiResArtworkBytes)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifyLocalStreamServerEarlyMetadataCallbackWithoutExtraQuota() {
        val tempDir = Files.createTempDirectory("cloudtune-stream-early").toFile()
        val coverPng = makeSolidPng(512, 512, Color.rgb(24, 120, 92))
        val flacStream = makeSyntheticFlac(
            sampleRate = 96_000,
            channels = 2,
            bitDepth = 24,
            totalSamples = 96_000L * 180L,
            comments = listOf("TITLE" to "Streamed Prelude", "ARTIST" to "Chamber Trio"),
            paddingBeforePicBytes = 96 * 1024,
            picturePng = coverPng,
            trailingAudioBytes = 96 * 1024
        )

        val upstreamOpens = AtomicInteger(0)
        val earlyEvents = Collections.synchronizedList(mutableListOf<Triple<String, String, ExtractedAudioMetadata>>())
        val limiter = GlobalTransferLimiter(1)

        val opener = UpstreamStreamOpener { _, rangeHeader ->
            upstreamOpens.incrementAndGet()
            if (rangeHeader == "bytes=0-1") {
                OpenedUpstreamStream(
                    statusCode = 206,
                    headers = mapOf("content-length" to "2", "content-range" to "bytes 0-1/${flacStream.size}"),
                    bodyStream = ByteArrayInputStream(flacStream.copyOf(2))
                )
            } else {
                OpenedUpstreamStream(
                    statusCode = 200,
                    headers = mapOf("content-length" to flacStream.size.toString()),
                    bodyStream = ByteArrayInputStream(flacStream)
                )
            }
        }

        val server = LocalStreamServer(
            limiter = limiter,
            opener = opener,
            onEarlyMetadata = { accountHash, trackId, meta ->
                earlyEvents.add(Triple(accountHash, trackId, meta))
            }
        )
        try {
            val cacheManager = CacheManager(File(tempDir, "cache"))
            val streamUrl = server.registerSource(
                StreamSourceRegistration(
                    accountHash = "acc_kt",
                    trackId = "trk_kt_1",
                    remoteUrl = "https://media.example.invalid/prelude.flac",
                    cacheDestination = File(tempDir, "cache/trk_kt_1.flac"),
                    expectedSize = flacStream.size.toLong(),
                    fileName = "01. Prelude.flac",
                    cacheLimitBytes = 64L * 1024L * 1024L
                ),
                cacheManager = cacheManager
            )

            // 1) 2-byte probe does NOT trigger onEarlyMetadata
            val probeConn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=0-1")
            }
            assertEquals(206, probeConn.responseCode)
            assertEquals(2, probeConn.inputStream.use { it.readBytes().size })
            assertTrue(earlyEvents.isEmpty())

            // 2) Full playback stream triggers stage-1 (specs/tags at >=64KB) and stage-2 (artwork) on 1 single connection
            val fullConn = URL(streamUrl).openConnection() as HttpURLConnection
            assertEquals(200, fullConn.responseCode)
            val body = fullConn.inputStream.use { it.readBytes() }
            assertEquals(flacStream.size, body.size)

            assertEquals(2, earlyEvents.size)
            assertEquals("acc_kt", earlyEvents[0].first)
            assertEquals("trk_kt_1", earlyEvents[0].second)
            assertEquals("24-bit / 96 kHz · FLAC", earlyEvents[0].third.qualityBadge)
            assertEquals("Streamed Prelude", earlyEvents[0].third.title)
            assertNull(earlyEvents[0].third.hiResArtworkBytes)

            assertNotNull(earlyEvents[1].third.hiResArtworkBytes)
            assertNotNull(earlyEvents[1].third.artworkBytes)
            assertEquals(2, upstreamOpens.get())
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifyLyricsParserGb18030MultiTagOffsetBilingualPaletteAndFixture() {
        val lrcRaw = """
            [ti:菊次郎的夏天]
            [ar:久石让]
            [offset:+500]
            [00:15.20][01:32.40]副歌主题回旋
            [00:05.000]Opening piano motif
            [00:05.004]开场钢琴动机
            [00:42:50]Mid-phrase colon centiseconds
            [01:02:03.25]Encore hour-format marker
        """.trimIndent()

        val gbBytes = lrcRaw.toByteArray(Charset.forName("GB18030"))
        val doc = LyricsParser.parse(gbBytes)
        assertTrue(doc.isSynchronized)
        assertEquals(0.5, doc.offsetSeconds, 1e-6)
        assertEquals(5, doc.lines.size)
        assertEquals(4.5, doc.lines[0].startTimeSeconds ?: -1.0, 0.01)
        assertEquals("Opening piano motif", doc.lines[0].primaryText)
        assertEquals("开场钢琴动机", doc.lines[0].secondaryText)
        assertEquals("副歌主题回旋", doc.lines[1].primaryText)
        assertEquals(14.70, doc.lines[1].startTimeSeconds ?: -1.0, 0.01)
        assertEquals(42.00, doc.lines[2].startTimeSeconds ?: -1.0, 0.01)
        assertEquals(91.90, doc.lines[3].startTimeSeconds ?: -1.0, 0.01)
        assertEquals(3722.75, doc.lines[4].startTimeSeconds ?: -1.0, 0.01)

        assertNull(doc.activeLineIndex(1.0))
        assertEquals(0, doc.activeLineIndex(4.43))
        assertEquals(1, doc.activeLineIndex(20.0))
        assertEquals(3, doc.activeLineIndex(92.0))

        val plainDoc = LyricsParser.parse("第一行纯文本歌词\n第二行纯文本歌词")
        assertFalse(plainDoc.isSynchronized)
        assertEquals(2, plainDoc.lines.size)
        assertNull(plainDoc.activeLineIndex(10.0))

        assertEquals(ArtworkPalette.emeraldStudioDefault, ArtworkPaletteExtractor.extract(null))
        val rubyPng = makeSolidPng(128, 128, Color.rgb(220, 38, 38))
        val rubyPalette = ArtworkPaletteExtractor.extract(rubyPng)
        assertTrue(rubyPalette.primary.r > rubyPalette.primary.g)
        assertTrue(rubyPalette.primary.r > rubyPalette.primary.b)
        assertTrue(rubyPalette.accent.r > rubyPalette.primary.r)

        val fixture = RepresentativeFixture.fromJsonString(
            locateContractsFile("representative-state.json").readText(Charsets.UTF_8)
        )
        assertEquals("24-bit / 96 kHz · FLAC", fixture.qualityBadge)
        val fixtureLrc = requireNotNull(fixture.lyricsLrc)
        val fixtureDoc = LyricsParser.parse(fixtureLrc)
        assertTrue(fixtureDoc.isSynchronized)
        assertEquals(10, fixtureDoc.lines.size)
        val activeIdx = requireNotNull(fixtureDoc.activeLineIndex(fixture.currentTimeSeconds))
        assertTrue(fixtureDoc.lines[activeIdx].primaryText.isNotEmpty())
        assertNotNull(fixtureDoc.lines[activeIdx].secondaryText)
    }

    @Test
    fun verifyCloudTuneCacheDataSourceMedia3EofOutOfRangeAndBoundedLengthContract() {
        val tempDir = Files.createTempDirectory("cloudtune-ds-contract").toFile()
        val upstreamSocket = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val assetBytes = ByteArray(1024) { ((it * 13 + 7) and 0xFF).toByte() }
        val serverThread = Thread {
            while (!upstreamSocket.isClosed) {
                val client = runCatching { upstreamSocket.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        client.use { s ->
                            val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            var rangeHdr: String? = null
                            while (true) {
                                val line = reader.readLine() ?: return@use
                                if (line.isEmpty()) break
                                if (line.lowercase(java.util.Locale.US).startsWith("range:")) {
                                    rangeHdr = line.substringAfter(':').trim()
                                }
                            }
                            val parsed = RangeHeaderValidator.parseRequestRange(rangeHdr)
                            val resolved = parsed?.resolve(assetBytes.size.toLong()) ?: (0L to (assetBytes.size - 1).toLong())
                            val slice = assetBytes.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                            val out = s.getOutputStream()
                            val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                                "Accept-Ranges: bytes\r\n" +
                                "Content-Range: bytes ${resolved.first}-${resolved.second}/${assetBytes.size}\r\n" +
                                "Content-Length: ${slice.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                            out.write(slice)
                            out.flush()
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val rt = com.gosu.cloudtune.ui.CloudTuneAppRuntime(
            accountStore = com.gosu.cloudtune.data.AccountStore(tempDir),
            credentialStore = null,
            enableLiveLoops = true
        )
        try {
            val acct = "ds-user@example.invalid"
            val acctHash = Cloud189Protocol.accountBucketHash(acct)
            rt.isAuthenticated = true
            rt.accountName = acct
            rt.accountStorageKey = acct
            val srv = requireNotNull(rt.streamServer)
            val cm = CacheManager(File(tempDir, "ds-cache"))

            // Helper to test all 4 Media3 DataSource.open/read contract invariants on any cloudtune:// URI
            fun assertMedia3DataSourceContract(uriString: String) {
                val uri = android.net.Uri.parse(uriString)
                val total = assetBytes.size.toLong()
                val scratch = ByteArray(1024)

                // (a) position == total (unbounded) -> open() returns 0L, read() returns C.RESULT_END_OF_INPUT
                val dsExactUnbounded = com.gosu.cloudtune.media.CloudTuneCacheDataSource(rt)
                assertEquals(
                    0L,
                    dsExactUnbounded.open(
                        androidx.media3.datasource.DataSpec.Builder()
                            .setUri(uri)
                            .setPosition(total)
                            .setLength(androidx.media3.common.C.LENGTH_UNSET.toLong())
                            .build()
                    )
                )
                assertEquals(androidx.media3.common.C.RESULT_END_OF_INPUT, dsExactUnbounded.read(scratch, 0, 64))
                dsExactUnbounded.close()

                // (b) position == total (bounded length = 256) -> open() returns 256L, read() returns C.RESULT_END_OF_INPUT
                val dsExactBounded = com.gosu.cloudtune.media.CloudTuneCacheDataSource(rt)
                assertEquals(
                    256L,
                    dsExactBounded.open(
                        androidx.media3.datasource.DataSpec.Builder()
                            .setUri(uri)
                            .setPosition(total)
                            .setLength(256L)
                            .build()
                    )
                )
                assertEquals(androidx.media3.common.C.RESULT_END_OF_INPUT, dsExactBounded.read(scratch, 0, 64))
                dsExactBounded.close()

                // (c) position > total -> open() throws DataSourceException(ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
                val dsBeyond = com.gosu.cloudtune.media.CloudTuneCacheDataSource(rt)
                val thrown = runCatching {
                    dsBeyond.open(
                        androidx.media3.datasource.DataSpec.Builder()
                            .setUri(uri)
                            .setPosition(total + 1L)
                            .setLength(androidx.media3.common.C.LENGTH_UNSET.toLong())
                            .build()
                    )
                }.exceptionOrNull()
                dsBeyond.close()
                assertTrue("Expected DataSourceException, got $thrown", thrown is androidx.media3.datasource.DataSourceException)
                assertEquals(
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                    (thrown as androidx.media3.datasource.DataSourceException).reason
                )

                // (d) Bounded request crossing EOF (position = total - 100, length = 500) -> open() returns 500L, reads 100 bytes then EOF
                val dsCrossing = com.gosu.cloudtune.media.CloudTuneCacheDataSource(rt)
                assertEquals(
                    500L,
                    dsCrossing.open(
                        androidx.media3.datasource.DataSpec.Builder()
                            .setUri(uri)
                            .setPosition(total - 100L)
                            .setLength(500L)
                            .build()
                    )
                )
                val out = ByteArrayOutputStream()
                while (true) {
                    val n = dsCrossing.read(scratch, 0, scratch.size)
                    if (n == androidx.media3.common.C.RESULT_END_OF_INPUT) break
                    assertTrue(n > 0)
                    out.write(scratch, 0, n)
                }
                dsCrossing.close()
                org.junit.Assert.assertArrayEquals(
                    assetBytes.copyOfRange((total - 100L).toInt(), total.toInt()),
                    out.toByteArray()
                )
            }

            // Branch 1: Live MediaCacheSession (incomplete cache)
            val sessionUri = srv.registerInProcessSource(
                StreamSourceRegistration(
                    token = "tok-live-ds",
                    accountHash = acctHash,
                    trackId = "track-live-ds",
                    remoteUrl = "http://127.0.0.1:${upstreamSocket.localPort}/asset.flac",
                    cacheDestination = cm.cacheFile("track-live-ds", "asset.flac"),
                    expectedSize = assetBytes.size.toLong(),
                    fileName = "asset.flac",
                    cacheLimitBytes = 16L * 1024 * 1024,
                    cacheThreads = 2
                ),
                cm
            )
            assertMedia3DataSourceContract(sessionUri)

            // Branch 2: Completed local cache file
            val cachedDest = cm.cacheFile("track-cached-ds", "cached.flac").apply {
                parentFile?.mkdirs()
                writeBytes(assetBytes)
            }
            cm.recordCompletedFile("track-cached-ds", cachedDest, assetBytes.size.toLong(), 16L * 1024 * 1024)
            val cachedUri = srv.registerInProcessSource(
                StreamSourceRegistration(
                    token = "tok-cached-ds",
                    accountHash = acctHash,
                    trackId = "track-cached-ds",
                    remoteUrl = "http://127.0.0.1:${upstreamSocket.localPort}/cached.flac",
                    cacheDestination = cachedDest,
                    expectedSize = assetBytes.size.toLong(),
                    fileName = "cached.flac",
                    cacheLimitBytes = 16L * 1024 * 1024,
                    cacheThreads = 2
                ),
                cm
            )
            assertMedia3DataSourceContract(cachedUri)
        } finally {
            rt.streamServer?.close()
            rt.scope.cancel()
            runCatching { upstreamSocket.close() }
            serverThread.join(1000L)
            tempDir.deleteRecursively()
        }
    }

    private class BitPacker {
        private val bytes = ByteArrayOutputStream()
        private var currentByte = 0
        private var bitsFilled = 0

        fun writeBits(value: Int, numBits: Int) {
            var remaining = numBits
            while (remaining > 0) {
                val space = 8 - bitsFilled
                val take = minOf(space, remaining)
                val shift = remaining - take
                val chunk = (value ushr shift) and ((1 shl take) - 1)
                currentByte = (currentByte shl take) or chunk
                bitsFilled += take
                remaining -= take
                if (bitsFilled == 8) {
                    bytes.write(currentByte)
                    currentByte = 0
                    bitsFilled = 0
                }
            }
        }

        fun byteAlignZero() {
            if (bitsFilled > 0) {
                bytes.write(currentByte shl (8 - bitsFilled))
                currentByte = 0
                bitsFilled = 0
            }
        }

        fun toByteArray(): ByteArray {
            byteAlignZero()
            return bytes.toByteArray()
        }
    }

    private fun buildAlacCookie(
        frameLength: Int,
        bitDepth: Int,
        numChannels: Int,
        sampleRate: Int,
        asFullBox: Boolean = false
    ): ByteArray {
        val raw = ByteArrayOutputStream()
        fun writeU32(v: Int) {
            raw.write((v ushr 24) and 0xFF)
            raw.write((v ushr 16) and 0xFF)
            raw.write((v ushr 8) and 0xFF)
            raw.write(v and 0xFF)
        }
        writeU32(frameLength)
        raw.write(0) // compatibleVersion
        raw.write(bitDepth)
        raw.write(40) // pb
        raw.write(10) // mb
        raw.write(14) // kb
        raw.write(numChannels)
        raw.writeU16BE(255) // maxRun
        writeU32(0) // maxFrameBytes
        writeU32(0) // avgBitRate
        writeU32(sampleRate)
        val cookie24 = raw.toByteArray()
        if (!asFullBox) return cookie24
        val box = ByteArrayOutputStream()
        val boxSize = 12 + cookie24.size
        box.write((boxSize ushr 24) and 0xFF)
        box.write((boxSize ushr 16) and 0xFF)
        box.write((boxSize ushr 8) and 0xFF)
        box.write(boxSize and 0xFF)
        box.write("alac".toByteArray(Charsets.US_ASCII))
        box.write(byteArrayOf(0, 0, 0, 0)) // version + flags
        box.write(cookie24)
        return box.toByteArray()
    }

    private fun packPcmLittleEndian(planarChannels: Array<IntArray>, numSamples: Int, bitDepth: Int): ByteArray {
        val chCount = planarChannels.size
        val out = ByteArrayOutputStream()
        val bytesPerSample = when (bitDepth) {
            16 -> 2
            20, 24 -> 3
            32 -> 4
            else -> error("Unsupported bitDepth $bitDepth")
        }
        for (i in 0 until numSamples) {
            for (ch in 0 until chCount) {
                val s = planarChannels[ch][i]
                when (bytesPerSample) {
                    2 -> {
                        out.write(s and 0xFF)
                        out.write((s ushr 8) and 0xFF)
                    }
                    3 -> {
                        val v24 = if (bitDepth == 20) (s shl 4) else s
                        out.write(v24 and 0xFF)
                        out.write((v24 ushr 8) and 0xFF)
                        out.write((v24 ushr 16) and 0xFF)
                    }
                    4 -> {
                        out.write(s and 0xFF)
                        out.write((s ushr 8) and 0xFF)
                        out.write((s ushr 16) and 0xFF)
                        out.write((s ushr 24) and 0xFF)
                    }
                }
            }
        }
        return out.toByteArray()
    }

    private fun encodeAlacRiceSymbol(bits: BitPacker, unsignedVal: Long, k: Int, kb: Int, bitSize: Int) {
        val kClamped = minOf(k, kb)
        val divisor = (1L shl kClamped) - 1L
        val q = if (divisor > 0L) unsignedVal / divisor else unsignedVal
        val r = if (divisor > 0L) (unsignedVal % divisor).toInt() else 0
        if (q >= 9L) {
            bits.writeBits(0x1FF, 9)
            bits.writeBits(unsignedVal.toInt(), bitSize)
        } else {
            val qInt = q.toInt()
            if (qInt > 0) {
                bits.writeBits((1 shl qInt) - 1, qInt)
            }
            bits.writeBits(0, 1)
            if (kClamped > 1) {
                if (r == 0) {
                    bits.writeBits(0, kClamped - 1)
                } else {
                    bits.writeBits(r + 1, kClamped)
                }
            }
        }
    }

    private fun encodeAlacAdaptiveRiceBlock(
        bits: BitPacker,
        residuals: IntArray,
        numSamples: Int,
        bitSize: Int,
        mb0: Int = 10,
        pb: Int = 40,
        kb: Int = 14,
        clampOnDecodedValue: Boolean = false
    ) {
        var mb = mb0.toLong()
        var zmode = 0
        var c = 0
        while (c < numSamples) {
            val k = (31 - Integer.numberOfLeadingZeros((((mb ushr 9).toInt() + 3) or 1))).coerceIn(0, kb)
            val res = residuals[c].toLong()
            val mag = kotlin.math.abs(res)
            val ndecode = if (res >= 0L) (mag shl 1) else ((mag shl 1) - 1L)
            val n = ndecode - zmode.toLong()
            encodeAlacRiceSymbol(bits, n, k, kb, bitSize)
            c += 1
            mb = (pb.toLong() * ndecode + mb - ((pb.toLong() * mb) ushr 9)) and 0xFFFF_FFFFL
            val clampCheck = if (clampOnDecodedValue) ndecode else n
            if (clampCheck > 0xFFFFL) {
                mb = 0xFFFFL
            }
            zmode = 0
            if (mb <= 127L && c < numSamples) {
                val kz = minOf(kb, (Integer.numberOfLeadingZeros(mb.toInt()) - 24) + ((mb + 16L) ushr 6).toInt())
                var nz = 0
                while (c + nz < numSamples && residuals[c + nz] == 0 && nz < 65_535) {
                    nz += 1
                }
                encodeAlacRiceSymbol(bits, nz.toLong(), kz, kb, 16)
                c += nz
                mb = 0L
                zmode = if (nz < 65_536) 1 else 0
            }
        }
    }

    private fun decodePacketWithAlacDecoder(
        decoder: com.gosu.cloudtune.media.AlacDecoder,
        packet: ByteArray,
        timeUs: Long = 0L
    ): ByteArray {
        val inBuf = requireNotNull(decoder.dequeueInputBuffer())
        inBuf.clear()
        inBuf.ensureSpaceForWrite(packet.size)
        inBuf.data!!.put(packet)
        inBuf.timeUs = timeUs
        inBuf.flip()
        decoder.queueInputBuffer(inBuf)
        var outBuf: androidx.media3.decoder.SimpleDecoderOutputBuffer? = null
        val deadline = System.nanoTime() + 15_000_000_000L
        while (outBuf == null && System.nanoTime() < deadline) {
            outBuf = decoder.dequeueOutputBuffer()
            if (outBuf == null) Thread.sleep(2L)
        }
        val resolved = requireNotNull(outBuf)
        try {
            val data = requireNotNull(resolved.data)
            val bytes = ByteArray(data.remaining())
            data.get(bytes)
            return bytes
        } finally {
            resolved.release()
        }
    }

    private fun signExtendTest(v: Int, bits: Int): Int {
        if (bits >= 32) return v
        val shift = 32 - bits
        return (v shl shift) shr shift
    }

    private fun forwardPredictAlacChannel(
        chanBits: IntArray,
        numSamples: Int,
        bitSize: Int,
        numActive: Int,
        denShift: Int,
        initCoefs: ShortArray
    ): IntArray {
        val out = IntArray(numSamples)
        if (numSamples <= 0) return out
        out[0] = chanBits[0]
        if (numSamples == 1) return out
        if (numActive == 0) {
            System.arraycopy(chanBits, 0, out, 0, numSamples)
            return out
        }
        for (i in 1..minOf(numActive, numSamples - 1)) {
            out[i] = signExtendTest(chanBits[i] - chanBits[i - 1], bitSize)
        }
        if (numActive == 31) {
            for (i in 1 until numSamples) {
                out[i] = signExtendTest(chanBits[i] - chanBits[i - 1], bitSize)
            }
            return out
        }
        val coefs = initCoefs.copyOf(numActive)
        val denHalf = if (denShift > 0) (1 shl (denShift - 1)) else 0
        val lim = numActive + 1
        for (i in lim until numSamples) {
            val top = chanBits[i - lim]
            var sum = 0
            for (j in 0 until numActive) {
                sum += coefs[j].toInt() * (chanBits[i - 1 - j] - top)
            }
            val pred = (sum + denHalf) shr denShift
            val del = signExtendTest(chanBits[i] - top - pred, bitSize)
            out[i] = del
            var del0 = del
            val sg = Integer.signum(del)
            if (sg > 0) {
                for (j in (numActive - 1) downTo 0) {
                    val dd = top - chanBits[i - 1 - j]
                    val sgn = Integer.signum(dd)
                    coefs[j] = (coefs[j].toInt() - sgn).toShort()
                    del0 -= (numActive - j) * ((sgn * dd) shr denShift)
                    if (del0 <= 0) break
                }
            } else if (sg < 0) {
                for (j in (numActive - 1) downTo 0) {
                    val dd = top - chanBits[i - 1 - j]
                    val sgn = Integer.signum(dd)
                    coefs[j] = (coefs[j].toInt() + sgn).toShort()
                    del0 -= (numActive - j) * (((-sgn) * dd) shr denShift)
                    if (del0 >= 0) break
                }
            }
        }
        return out
    }

    private fun buildSyntheticAlacPacket(
        bitstreamChannels: Array<IntArray>,
        elementTags: List<Int>,
        numSamples: Int,
        defaultFrameLength: Int,
        bitDepth: Int,
        escape: Boolean = false,
        bytesShifted: Int = 0,
        numActive: Int = 4,
        mode: Int = 0,
        mixBits: Int = 2,
        mixRes: Int = 1,
        includeFillerAndDse: Boolean = false,
        customCoefs: ShortArray? = null
    ): ByteArray {
        val bits = BitPacker()
        if (includeFillerAndDse) {
            // ID_DSE (4): instanceTag=0, byteAlignFlag=1, count=3 (<255), aligned 3 bytes
            bits.writeBits(4, 3)
            bits.writeBits(0, 4)
            bits.writeBits(1, 1)
            bits.writeBits(3, 8)
            bits.byteAlignZero()
            bits.writeBits(0xA5, 8)
            bits.writeBits(0x5A, 8)
            bits.writeBits(0x3C, 8)
            // ID_FIL (6) short count=2 and extended count=15 + 2 - 1 = 16 bytes
            bits.writeBits(6, 3)
            bits.writeBits(2, 4)
            bits.writeBits(0x1234, 16)
            bits.writeBits(6, 3)
            bits.writeBits(15, 4)
            bits.writeBits(2, 8)
            repeat(16) { bits.writeBits(0xAB, 8) }
        }
        val hasSize = numSamples != defaultFrameLength
        var chCursor = 0
        for (tag in elementTags) {
            val isStereo = (tag == 1)
            bits.writeBits(tag, 3)
            bits.writeBits(0, 4) // elementInstanceTag
            bits.writeBits(0, 12) // unusedHeader
            bits.writeBits(if (hasSize) 1 else 0, 1)
            bits.writeBits(bytesShifted, 2)
            bits.writeBits(if (escape) 1 else 0, 1)
            if (hasSize) {
                bits.writeBits((numSamples ushr 16) and 0xFFFF, 16)
                bits.writeBits(numSamples and 0xFFFF, 16)
            }
            if (escape) {
                for (i in 0 until numSamples) {
                    bits.writeBits(bitstreamChannels[chCursor][i], bitDepth)
                    if (isStereo) bits.writeBits(bitstreamChannels[chCursor + 1][i], bitDepth)
                }
            } else {
                val shiftBits = bytesShifted * 8
                val chanBitSize = bitDepth - shiftBits + (if (isStereo) 1 else 0)
                val effMixBits = if (isStereo) mixBits else 0
                val effMixRes = if (isStereo) mixRes else 0
                bits.writeBits(effMixBits, 8)
                bits.writeBits(effMixRes, 8)
                val chCountInElem = if (isStereo) 2 else 1
                val chanMain = Array(chCountInElem) { IntArray(numSamples) }
                val shiftTail = Array(chCountInElem) { IntArray(numSamples) }
                if (!isStereo) {
                    for (i in 0 until numSamples) {
                        val s = bitstreamChannels[chCursor][i]
                        if (shiftBits > 0) shiftTail[0][i] = s and ((1 shl shiftBits) - 1)
                        chanMain[0][i] = s shr shiftBits
                    }
                } else {
                    for (i in 0 until numSamples) {
                        val lRaw = bitstreamChannels[chCursor][i]
                        val rRaw = bitstreamChannels[chCursor + 1][i]
                        if (shiftBits > 0) {
                            shiftTail[0][i] = lRaw and ((1 shl shiftBits) - 1)
                            shiftTail[1][i] = rRaw and ((1 shl shiftBits) - 1)
                        }
                        val l = lRaw shr shiftBits
                        val r = rRaw shr shiftBits
                        if (effMixRes != 0) {
                            val v = l - r
                            val u = r + ((effMixRes * v) shr effMixBits)
                            chanMain[0][i] = u
                            chanMain[1][i] = v
                        } else {
                            chanMain[0][i] = l
                            chanMain[1][i] = r
                        }
                    }
                }
                val denShift = 9
                val baseCoefs = shortArrayOf(760, -520, 310, -180, 95, -48, 24, -12, 8, -5, 3, -2)
                val encodedResiduals = Array(chCountInElem) { elemCh ->
                    val pQuant = denShift
                    val ricemodifier = 4
                    bits.writeBits(mode, 4)
                    bits.writeBits(pQuant, 4)
                    bits.writeBits(ricemodifier, 3)
                    bits.writeBits(numActive, 5)
                    val coefs = ShortArray(numActive) { idx ->
                        when {
                            numActive == 31 -> 0
                            customCoefs != null && idx < customCoefs.size -> customCoefs[idx]
                            else -> baseCoefs[idx % baseCoefs.size]
                        }
                    }
                    for (c in coefs) {
                        bits.writeBits(c.toInt() and 0xFFFF, 16)
                    }
                    if (mode == 15) {
                        val firResidual = forwardPredictAlacChannel(chanMain[elemCh], numSamples, chanBitSize, numActive, denShift, coefs)
                        forwardPredictAlacChannel(firResidual, numSamples, chanBitSize, 31, 0, ShortArray(0))
                    } else {
                        forwardPredictAlacChannel(chanMain[elemCh], numSamples, chanBitSize, numActive, denShift, coefs)
                    }
                }
                if (shiftBits > 0) {
                    for (i in 0 until numSamples) {
                        bits.writeBits(shiftTail[0][i], shiftBits)
                        if (isStereo) bits.writeBits(shiftTail[1][i], shiftBits)
                    }
                }
                for (elemCh in 0 until chCountInElem) {
                    encodeAlacAdaptiveRiceBlock(bits, encodedResiduals[elemCh], numSamples, chanBitSize)
                }
            }
            chCursor += if (isStereo) 2 else 1
        }
        bits.writeBits(7, 3) // ID_END
        return bits.toByteArray()
    }

    @Test
    fun verifyAlacDecoderMatrixPredictorsBitDepthsChannelLayoutsEscapeAndFlush() {
        // 1) AlacConfig 24-byte raw + 36-byte FullBox + validation edge cases
        val cookie24 = buildAlacCookie(frameLength = 4096, bitDepth = 24, numChannels = 2, sampleRate = 48_000, asFullBox = false)
        val cookie36 = buildAlacCookie(frameLength = 4096, bitDepth = 24, numChannels = 2, sampleRate = 48_000, asFullBox = true)
        val cookie28 = byteArrayOf(0, 0, 0, 0) + cookie24
        val frmaBox = mp4Box("frma", "alac".toByteArray(Charsets.US_ASCII))
        val cookie48Frma = frmaBox + cookie36
        val badFrmaCookie = mp4Box("frma", "mp4a".toByteArray(Charsets.US_ASCII)) + cookie36
        assertEquals(24, cookie24.size)
        assertEquals(36, cookie36.size)
        assertEquals(28, cookie28.size)
        assertEquals(48, cookie48Frma.size)
        val cfgRaw = requireNotNull(com.gosu.cloudtune.media.AlacConfig.parse(cookie24))
        val cfgBox = requireNotNull(com.gosu.cloudtune.media.AlacConfig.parse(cookie36))
        val cfg28 = requireNotNull(com.gosu.cloudtune.media.AlacConfig.parse(cookie28))
        val cfgFrma = requireNotNull(com.gosu.cloudtune.media.AlacConfig.parse(cookie48Frma))
        assertEquals(cfgRaw, cfgBox)
        assertEquals(cfgRaw, cfg28)
        assertEquals(cfgRaw, cfgFrma)
        assertNull(com.gosu.cloudtune.media.AlacConfig.parse(badFrmaCookie))
        assertEquals(androidx.media3.common.C.ENCODING_PCM_24BIT, cfgRaw.pcmEncoding)
        assertEquals(3, cfgRaw.outputBytesPerSample)

        val badBitDepthCookie = buildAlacCookie(frameLength = 4096, bitDepth = 12, numChannels = 2, sampleRate = 48_000)
        assertNull(com.gosu.cloudtune.media.AlacConfig.parse(badBitDepthCookie))
        val badChannelsCookie = buildAlacCookie(frameLength = 4096, bitDepth = 16, numChannels = 9, sampleRate = 48_000)
        assertNull(com.gosu.cloudtune.media.AlacConfig.parse(badChannelsCookie))

        // 2) Bit depths (16, 20, 24, 32), predictors (0, 4, 8, 12, 31), bytesShifted (0, 1, 2), zero-runs, escapeFlag=1, short tail frame
        data class MatrixCase(
            val bitDepth: Int,
            val numChannels: Int,
            val elementTags: List<Int>,
            val numActive: Int,
            val bytesShifted: Int,
            val escape: Boolean,
            val numSamples: Int,
            val mode: Int = 0
        )
        val defaultFrameLen = 256
        val matrix = listOf(
            MatrixCase(16, 1, listOf(0), 0, 0, false, 256),
            MatrixCase(16, 2, listOf(1), 4, 0, false, 256),
            MatrixCase(20, 2, listOf(1), 8, 0, false, 256),
            MatrixCase(24, 2, listOf(1), 4, 1, false, 256),
            MatrixCase(24, 2, listOf(1), 8, 1, false, 173), // short tail frame (hasSize == 1)
            MatrixCase(24, 2, listOf(1), 12, 0, false, 256), // general 1..30 FIR branch
            MatrixCase(24, 2, listOf(1), 31, 0, false, 256), // order-31 delta pass branch (mode == 0)
            MatrixCase(24, 2, listOf(1), 4, 0, false, 256, mode = 15), // two-pass delta + FIR branch (mode == 15)
            MatrixCase(32, 2, listOf(1), 8, 2, false, 256),  // 32-bit with 2-byte shifted tail
            MatrixCase(24, 2, listOf(1), 0, 0, true, 129),   // escapeFlag == 1 + short tail frame
            MatrixCase(16, 3, listOf(0, 1), 4, 0, false, 128),             // 3.0 layout [SCE, CPE] -> [L, R, C]
            MatrixCase(16, 6, listOf(0, 1, 1, 3), 4, 0, false, 128),       // 5.1 layout [SCE, CPE, CPE, LFE]
            MatrixCase(16, 8, listOf(0, 1, 1, 1, 3), 4, 0, false, 128)     // 7.1 layout [SCE, CPE, CPE, CPE, LFE]
        )
        val srcSlotTable = arrayOf(
            intArrayOf(),
            intArrayOf(0),
            intArrayOf(0, 1),
            intArrayOf(1, 2, 0),
            intArrayOf(1, 2, 0, 3),
            intArrayOf(1, 2, 0, 3, 4),
            intArrayOf(1, 2, 0, 5, 3, 4),
            intArrayOf(1, 2, 0, 6, 3, 4, 5),
            intArrayOf(3, 4, 0, 7, 5, 6, 1, 2)
        )

        for (tc in matrix) {
            val cfg = requireNotNull(
                com.gosu.cloudtune.media.AlacConfig.parse(
                    buildAlacCookie(defaultFrameLen, tc.bitDepth, tc.numChannels, 48_000, asFullBox = (tc.bitDepth == 24))
                )
            )
            val decoder = com.gosu.cloudtune.media.AlacDecoder(cfg)
            try {
                val maxAmp = (1L shl (tc.bitDepth - 2)) - 1L
                val bitstreamChans = Array(tc.numChannels) { ch ->
                    IntArray(tc.numSamples) { idx ->
                        // Include a 48-sample zero plateau to exercise Rice zmode / zero-run decoding
                        if (idx in 40 until 88) {
                            (ch + 1) * 256
                        } else {
                            val wave = kotlin.math.sin((idx + 1) * 0.13 * (ch + 1)) * maxAmp * 0.65 +
                                kotlin.math.cos((idx + 3) * 0.037 * (ch + 2)) * maxAmp * 0.25
                            signExtendTest(wave.toInt(), tc.bitDepth)
                        }
                    }
                }
                val remappedPcmChans = Array(tc.numChannels) { outSlot ->
                    bitstreamChans[srcSlotTable[tc.numChannels][outSlot]]
                }
                val expectedPcm = packPcmLittleEndian(remappedPcmChans, tc.numSamples, tc.bitDepth)
                val packet = buildSyntheticAlacPacket(
                    bitstreamChannels = bitstreamChans,
                    elementTags = tc.elementTags,
                    numSamples = tc.numSamples,
                    defaultFrameLength = defaultFrameLen,
                    bitDepth = tc.bitDepth,
                    escape = tc.escape,
                    bytesShifted = tc.bytesShifted,
                    numActive = tc.numActive,
                    mode = tc.mode,
                    includeFillerAndDse = (tc.numChannels >= 3)
                )
                val actualPcm = decodePacketWithAlacDecoder(decoder, packet)
                org.junit.Assert.assertArrayEquals("Mismatch for $tc", expectedPcm, actualPcm)

                // Verify flush() resets decoder state cleanly for seeks and decodes identically again
                decoder.flush()
                val afterFlushPcm = decodePacketWithAlacDecoder(decoder, packet, timeUs = 1_000_000L)
                org.junit.Assert.assertArrayEquals("Post-flush mismatch for $tc", expectedPcm, afterFlushPcm)
            } finally {
                decoder.release()
            }
        }

        // 3) Edge-case hardening:
        //    (a) mb == 0 zero-run (pbFactor = 0 -> pb = 0 after first zero run) matches Apple CoreAudio `afconvert`
        val zeroMbSamples = IntArray(530).apply {
            this[0] = 100
            this[11] = 200
            this[527] = 300
            this[528] = -400
            this[529] = 500
        }
        val zeroMbBits = BitPacker().apply {
            writeBits(0, 3); writeBits(0, 4); writeBits(0, 12); writeBits(1, 1); writeBits(0, 2); writeBits(0, 1)
            writeBits(zeroMbSamples.size, 16).also { /* upper 16 if needed: 0 */ }
        }
        val zeroMbPacket = BitPacker().apply {
            writeBits(0, 3) // ID_SCE
            writeBits(0, 4)
            writeBits(0, 12)
            writeBits(1, 1) // hasSize = 1
            writeBits(0, 2) // bytesShifted = 0
            writeBits(0, 1) // escape = 0
            writeBits(0, 16)
            writeBits(zeroMbSamples.size, 16)
            writeBits(0, 16) // mixBits / mixRes
            writeBits(0, 4)  // mode = 0
            writeBits(9, 4)  // denShift = 9
            writeBits(0, 3)  // pbFactor = 0 -> pb = 0 => mb stays 0 after first zero run!
            writeBits(0, 5)  // numU = 0
            encodeAlacAdaptiveRiceBlock(this, zeroMbSamples, zeroMbSamples.size, bitSize = 16, mb0 = 10, pb = 0, kb = 14)
            writeBits(7, 3)  // ID_END
        }.toByteArray()
        assertTrue(zeroMbBits.toByteArray().isNotEmpty())
        val expectedZeroMbPcm = packPcmLittleEndian(arrayOf(zeroMbSamples), zeroMbSamples.size, 16)
        val zeroMbCfg = requireNotNull(com.gosu.cloudtune.media.AlacConfig.parse(buildAlacCookie(4096, 16, 1, 48_000)))
        val zeroMbDec = com.gosu.cloudtune.media.AlacDecoder(zeroMbCfg)
        try {
            org.junit.Assert.assertArrayEquals(expectedZeroMbPcm, zeroMbDec.decodePacketToPcmBytes(zeroMbPacket))
        } finally {
            zeroMbDec.release()
        }
        val afBin = File("/usr/bin/afconvert")
        if (afBin.canExecute()) {
            val tmpAfDir = Files.createTempDirectory("alac-mb0").toFile()
            try {
                val m4a = File(tmpAfDir, "mb0.m4a").apply {
                    writeBytes(buildAlacM4aContainer(listOf(zeroMbPacket), intArrayOf(zeroMbSamples.size), 4096, 16, 1, 48_000))
                }
                val wav = File(tmpAfDir, "mb0.wav")
                val rc = ProcessBuilder(afBin.absolutePath, "-f", "WAVE", "-d", "LEI16", m4a.absolutePath, wav.absolutePath)
                    .redirectErrorStream(true).start().waitFor()
                assertEquals(0, rc)
                val wavBytes = wav.readBytes()
                val afPcm = wavBytes.copyOfRange(wavBytes.size - expectedZeroMbPcm.size, wavBytes.size)
                org.junit.Assert.assertArrayEquals("mb==0 zero-run must match Apple CoreAudio afconvert", expectedZeroMbPcm, afPcm)
            } finally {
                tmpAfDir.deleteRecursively()
            }
        }

        //    (b) Untrusted huge maxFrameBytes in ALACSpecificConfig must NOT OOM; valid 0-sample & numU=31+mode=15 frames work;
        //        malformed/truncated bitstreams throw AlacDecoderException cleanly
        val hugeMaxFrameCookie = buildAlacCookie(4096, 24, 2, 48_000).also {
            it[12] = 0x7F.toByte(); it[13] = 0xFF.toByte(); it[14] = 0xFF.toByte(); it[15] = 0xFF.toByte()
        }
        val hugeCfg = requireNotNull(com.gosu.cloudtune.media.AlacConfig.parse(hugeMaxFrameCookie))
        val hugeDec = com.gosu.cloudtune.media.AlacDecoder(hugeCfg)
        try {
            val zeroSamplePkt = buildSyntheticAlacPacket(
                bitstreamChannels = arrayOf(IntArray(0), IntArray(0)),
                elementTags = listOf(1),
                numSamples = 0,
                defaultFrameLength = 4096,
                bitDepth = 24,
                numActive = 4
            )
            assertEquals(0, decodePacketWithAlacDecoder(hugeDec, zeroSamplePkt).size)

            val order31Mode15Chans = Array(2) { ch -> IntArray(64) { idx -> (idx - 32) * (ch + 3) * 100 } }
            val order31Mode15Pkt = buildSyntheticAlacPacket(
                bitstreamChannels = order31Mode15Chans,
                elementTags = listOf(1),
                numSamples = 64,
                defaultFrameLength = 4096,
                bitDepth = 24,
                numActive = 31,
                mode = 15
            )
            org.junit.Assert.assertArrayEquals(
                packPcmLittleEndian(order31Mode15Chans, 64, 24),
                decodePacketWithAlacDecoder(hugeDec, order31Mode15Pkt)
            )

            val malformedCases = listOf(
                // Truncated mid-Rice escape
                byteArrayOf(0x20, 0x00, 0x02, 0x00, 0x00, 0x00, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF.toByte(), 0x80.toByte()),
                // Invalid bytesShifted == 3
                BitPacker().apply {
                    writeBits(1, 3); writeBits(0, 4); writeBits(0, 12); writeBits(0, 1); writeBits(3, 2); writeBits(0, 1); writeBits(7, 3)
                }.toByteArray(),
                // Invalid mixBits > 32 with mixRes != 0
                BitPacker().apply {
                    writeBits(1, 3); writeBits(0, 4); writeBits(0, 12); writeBits(1, 1); writeBits(0, 2); writeBits(0, 1)
                    writeBits(0, 16); writeBits(4, 16); writeBits(64, 8); writeBits(1, 8); writeBits(7, 3)
                }.toByteArray()
            )
            for (bad in malformedCases) {
                org.junit.Assert.assertThrows(com.gosu.cloudtune.media.AlacDecoderException::class.java) {
                    hugeDec.decodePacketToPcmBytes(bad)
                }
            }
        } finally {
            hugeDec.release()
        }

        //    (c) Exact 32-bit int32_t FIR accumulator wraparound matching Apple dp_dec.c / FFmpeg / CoreAudio:
        //        On 24-bit mono 3-sample frame with numActive=1, denShift=9, coefs=[512], samples=[0, 5_000_000, -3_388_608],
        //        512 * 5_000_000 = 2_560_000_000 wraps in 32-bit Int to -1_734_967_296 -> (-1_734_967_296 + 256) >> 9 = -3_388_608
        //        (whereas 64-bit Long sum1 erroneously produced +5_000_000!). Verify both unpcGeneral (order 1) and unpcOrder4 (order 4).
        val wrapMonoSamples = intArrayOf(0, 5_000_000, -3_388_608)
        val wrapResiduals = forwardPredictAlacChannel(
            chanBits = wrapMonoSamples,
            numSamples = 3,
            bitSize = 24,
            numActive = 1,
            denShift = 9,
            initCoefs = shortArrayOf(512)
        )
        org.junit.Assert.assertArrayEquals(intArrayOf(0, 5_000_000, 0), wrapResiduals)
        val wrapOrder1Packet = buildSyntheticAlacPacket(
            bitstreamChannels = arrayOf(wrapMonoSamples),
            elementTags = listOf(0),
            numSamples = 3,
            defaultFrameLength = 4096,
            bitDepth = 24,
            numActive = 1,
            customCoefs = shortArrayOf(512)
        )
        val expectedWrapMonoPcm = packPcmLittleEndian(arrayOf(wrapMonoSamples), 3, 24)
        val wrapMonoCfg = requireNotNull(com.gosu.cloudtune.media.AlacConfig.parse(buildAlacCookie(4096, 24, 1, 48_000)))
        val wrapMonoDec = com.gosu.cloudtune.media.AlacDecoder(wrapMonoCfg)
        try {
            org.junit.Assert.assertArrayEquals(
                "unpcGeneral must match dp_dec.c 32-bit FIR wraparound [0, 5000000, -3388608]",
                expectedWrapMonoPcm,
                wrapMonoDec.decodePacketToPcmBytes(wrapOrder1Packet)
            )
        } finally {
            wrapMonoDec.release()
        }

        val wrapOrder4Samples = intArrayOf(0, 0, 0, 0, 5_000_000, -3_388_608, 4_200_000, -4_100_000)
        val wrapOrder4Packet = buildSyntheticAlacPacket(
            bitstreamChannels = arrayOf(wrapOrder4Samples),
            elementTags = listOf(0),
            numSamples = wrapOrder4Samples.size,
            defaultFrameLength = 4096,
            bitDepth = 24,
            numActive = 4,
            customCoefs = shortArrayOf(512, 512, -512, 512)
        )
        val expectedWrapOrder4Pcm = packPcmLittleEndian(arrayOf(wrapOrder4Samples), wrapOrder4Samples.size, 24)
        val wrapOrder4Dec = com.gosu.cloudtune.media.AlacDecoder(wrapMonoCfg)
        try {
            org.junit.Assert.assertArrayEquals(
                "unpcOrder4 must match dp_dec.c 32-bit FIR wraparound",
                expectedWrapOrder4Pcm,
                wrapOrder4Dec.decodePacketToPcmBytes(wrapOrder4Packet)
            )
        } finally {
            wrapOrder4Dec.release()
        }

        val ffWrapBin = listOf("/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/usr/bin/ffmpeg")
            .map(::File)
            .firstOrNull { it.canExecute() }
        if (ffWrapBin != null) {
            val tmpWrapDir = Files.createTempDirectory("alac-wrap32").toFile()
            try {
                val wrapM4a = File(tmpWrapDir, "wrap32.m4a").apply {
                    writeBytes(buildAlacM4aContainer(listOf(wrapOrder1Packet), intArrayOf(3), 4096, 24, 1, 48_000))
                }
                val wrapRefPcm = File(tmpWrapDir, "wrap32.s24le")
                val rc = ProcessBuilder(
                    ffWrapBin.absolutePath, "-v", "error", "-y",
                    "-i", wrapM4a.absolutePath, "-f", "s24le", "-acodec", "pcm_s24le", wrapRefPcm.absolutePath
                ).redirectErrorStream(true).start().waitFor()
                assertEquals(0, rc)
                org.junit.Assert.assertArrayEquals("32-bit FIR wraparound must match FFmpeg bit-for-bit", expectedWrapMonoPcm, wrapRefPcm.readBytes())
            } finally {
                tmpWrapDir.deleteRecursively()
            }
        }
        // 32-bit stereo with bytesShifted == 0 (chanBits == 33 > 32) must surface AlacDecoderException cleanly
        val cfg32Stereo = requireNotNull(com.gosu.cloudtune.media.AlacConfig.parse(buildAlacCookie(64, 32, 2, 48_000)))
        val dec32Stereo = com.gosu.cloudtune.media.AlacDecoder(cfg32Stereo)
        try {
            val unshifted32Stereo = BitPacker().apply {
                writeBits(1, 3); writeBits(0, 4); writeBits(0, 12); writeBits(0, 1); writeBits(0, 2); writeBits(0, 1)
                writeBits(2, 8); writeBits(1, 8)
                writeBits(0, 4); writeBits(9, 4); writeBits(4, 3); writeBits(0, 5)
                writeBits(0, 4); writeBits(9, 4); writeBits(4, 3); writeBits(0, 5)
                writeBits(7, 3)
            }.toByteArray()
            org.junit.Assert.assertThrows(com.gosu.cloudtune.media.AlacDecoderException::class.java) {
                dec32Stereo.decodePacketToPcmBytes(unshifted32Stereo)
            }
        } finally {
            dec32Stereo.release()
        }

        // (d) Both Apple ag_enc.c (raw n > 65535 -> k=12) and FFmpeg alacenc.c (ndecode > 65535 -> k=7)
        //     Rice mean clamp rules after a zero run (zmode == 1, raw n == 65535, sample +32768) must decode bit-exact.
        val clampSamples = intArrayOf(0, 32_768, 500)
        val expectedClampPcm = packPcmLittleEndian(arrayOf(clampSamples), clampSamples.size, 24)
        val appleClampPacket = buildSyntheticAlacPacket(
            bitstreamChannels = arrayOf(clampSamples),
            elementTags = listOf(0),
            numSamples = clampSamples.size,
            defaultFrameLength = 4096,
            bitDepth = 24,
            numActive = 0
        )
        val ffmpegClampPacket = BitPacker().apply {
            writeBits(0, 3) // ID_SCE
            writeBits(0, 4) // tag
            writeBits(0, 12) // unused
            writeBits(1, 1); writeBits(0, 2); writeBits(0, 1) // hasSize=1, bytesShifted=0, escape=0
            writeBits(0, 16); writeBits(clampSamples.size, 16)
            writeBits(0, 16) // mixBits + mixRes
            writeBits(0, 4); writeBits(9, 4); writeBits(4, 3); writeBits(0, 5) // mode=0, denShift=9, pbFactor=4, numActive=0
            encodeAlacAdaptiveRiceBlock(this, clampSamples, clampSamples.size, bitSize = 24, clampOnDecodedValue = true)
            writeBits(7, 3) // ID_END
        }.toByteArray()
        val clampCfg = requireNotNull(com.gosu.cloudtune.media.AlacConfig.parse(buildAlacCookie(4096, 24, 1, 48_000)))
        val clampDec = com.gosu.cloudtune.media.AlacDecoder(clampCfg)
        try {
            org.junit.Assert.assertArrayEquals(
                "Apple ag_enc.c zmode=1 raw n=65535 vector must decode bit-exact",
                expectedClampPcm,
                clampDec.decodePacketToPcmBytes(appleClampPacket)
            )
            org.junit.Assert.assertArrayEquals(
                "FFmpeg alacenc.c zmode=1 ndecode=65536 vector must decode bit-exact",
                expectedClampPcm,
                clampDec.decodePacketToPcmBytes(ffmpegClampPacket)
            )
        } finally {
            clampDec.release()
        }
        if (ffWrapBin != null) {
            val tmpFfClamp = Files.createTempDirectory("alac-ff-clamp").toFile()
            try {
                // 600-sample stereo 24-bit WAV with zero run followed by +32768 spike to exercise FFmpeg alacenc clamp
                val ffStereo = Array(2) { ch ->
                    IntArray(600) { idx ->
                        when {
                            idx < 100 -> 0
                            idx == 100 -> 32_768
                            else -> if (ch == 0) 32_768 else 32_768 + ((idx - 100) % 17)
                        }
                    }
                }
                val srcWav = File(tmpFfClamp, "ff-clamp.wav").apply {
                    writeBytes(build24BitWavBytes(ffStereo, 600, 48_000))
                }
                val ffM4a = File(tmpFfClamp, "ff-clamp.m4a")
                val rc = ProcessBuilder(
                    ffWrapBin.absolutePath, "-v", "error", "-y",
                    "-i", srcWav.absolutePath, "-c:a", "alac", ffM4a.absolutePath
                ).redirectErrorStream(true).start().waitFor()
                assertEquals(0, rc)
                org.junit.Assert.assertArrayEquals(
                    "FFmpeg-encoded zmode=1/32768 stereo ALAC must decode bit-exact",
                    packPcmLittleEndian(ffStereo, 600, 24),
                    extractAndDecodeAlacM4aBytes(ffM4a)
                )
            } finally {
                tmpFfClamp.deleteRecursively()
            }
        }
    }

    private fun mp4Box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(8 + payload.size)
        val total = 8 + payload.size
        out.write((total ushr 24) and 0xFF)
        out.write((total ushr 16) and 0xFF)
        out.write((total ushr 8) and 0xFF)
        out.write(total and 0xFF)
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.writeU32BE(v: Int) {
        write((v ushr 24) and 0xFF)
        write((v ushr 16) and 0xFF)
        write((v ushr 8) and 0xFF)
        write(v and 0xFF)
    }

    private fun buildAlacM4aContainer(
        packets: List<ByteArray>,
        packetSamples: IntArray,
        frameLength: Int,
        bitDepth: Int,
        numChannels: Int,
        sampleRate: Int
    ): ByteArray {
        val totalSamples = packetSamples.sum()
        val ftypPayload = ByteArrayOutputStream().apply {
            write("M4A ".toByteArray(Charsets.US_ASCII))
            writeU32BE(0)
            write("M4A ".toByteArray(Charsets.US_ASCII))
            write("mp42".toByteArray(Charsets.US_ASCII))
            write("isom".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val ftyp = mp4Box("ftyp", ftypPayload)

        fun buildMoov(chunkOffset: Int): ByteArray {
            val mvhd = mp4Box("mvhd", ByteArrayOutputStream().apply {
                writeU32BE(0) // v0 + flags
                writeU32BE(0); writeU32BE(0)
                writeU32BE(sampleRate)
                writeU32BE(totalSamples)
                writeU32BE(0x00010000) // rate 1.0
                writeU16BE(0x0100); writeU16BE(0) // volume 1.0 + reserved
                writeU32BE(0); writeU32BE(0)
                // identity matrix (9 * u32)
                intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000).forEach { writeU32BE(it) }
                repeat(6) { writeU32BE(0) } // pre_defined
                writeU32BE(2) // next_track_ID
            }.toByteArray())

            val tkhd = mp4Box("tkhd", ByteArrayOutputStream().apply {
                writeU32BE(0x00000007) // flags: enabled | in_movie | in_preview
                writeU32BE(0); writeU32BE(0)
                writeU32BE(1) // track_ID
                writeU32BE(0)
                writeU32BE(totalSamples)
                writeU32BE(0); writeU32BE(0)
                writeU16BE(0); writeU16BE(0)
                writeU16BE(0x0100); writeU16BE(0)
                intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000).forEach { writeU32BE(it) }
                writeU32BE(0); writeU32BE(0)
            }.toByteArray())

            val mdhd = mp4Box("mdhd", ByteArrayOutputStream().apply {
                writeU32BE(0)
                writeU32BE(0); writeU32BE(0)
                writeU32BE(sampleRate)
                writeU32BE(totalSamples)
                writeU16BE(0x55C4); writeU16BE(0)
            }.toByteArray())

            val hdlr = mp4Box("hdlr", ByteArrayOutputStream().apply {
                writeU32BE(0)
                writeU32BE(0)
                write("soun".toByteArray(Charsets.US_ASCII))
                writeU32BE(0); writeU32BE(0); writeU32BE(0)
                write("SoundHandler\u0000".toByteArray(Charsets.US_ASCII))
            }.toByteArray())

            val smhd = mp4Box("smhd", ByteArray(8))
            val dref = mp4Box("dref", ByteArrayOutputStream().apply {
                writeU32BE(0)
                writeU32BE(1)
                write(mp4Box("url ", byteArrayOf(0, 0, 0, 1)))
            }.toByteArray())
            val dinf = mp4Box("dinf", dref)

            val alacFullBox = buildAlacCookie(frameLength, bitDepth, numChannels, sampleRate, asFullBox = true)
            val alacSampleEntry = mp4Box("alac", ByteArrayOutputStream().apply {
                write(ByteArray(6)) // reserved
                writeU16BE(1) // data_reference_index
                writeU32BE(0); writeU32BE(0)
                writeU16BE(numChannels)
                writeU16BE(bitDepth)
                writeU16BE(0); writeU16BE(0)
                writeU32BE((sampleRate and 0xFFFF) shl 16)
                write(alacFullBox)
            }.toByteArray())
            val stsd = mp4Box("stsd", ByteArrayOutputStream().apply {
                writeU32BE(0)
                writeU32BE(1)
                write(alacSampleEntry)
            }.toByteArray())

            val stts = mp4Box("stts", ByteArrayOutputStream().apply {
                writeU32BE(0)
                writeU32BE(packetSamples.size)
                for (s in packetSamples) {
                    writeU32BE(1)
                    writeU32BE(s)
                }
            }.toByteArray())

            val stsc = mp4Box("stsc", ByteArrayOutputStream().apply {
                writeU32BE(0)
                writeU32BE(1)
                writeU32BE(1) // first_chunk
                writeU32BE(packets.size) // samples_per_chunk
                writeU32BE(1) // sample_description_index
            }.toByteArray())

            val stsz = mp4Box("stsz", ByteArrayOutputStream().apply {
                writeU32BE(0)
                writeU32BE(0)
                writeU32BE(packets.size)
                for (p in packets) writeU32BE(p.size)
            }.toByteArray())

            val stco = mp4Box("stco", ByteArrayOutputStream().apply {
                writeU32BE(0)
                writeU32BE(1)
                writeU32BE(chunkOffset)
            }.toByteArray())

            val stbl = mp4Box("stbl", stsd + stts + stsc + stsz + stco)
            val minf = mp4Box("minf", smhd + dinf + stbl)
            val mdia = mp4Box("mdia", mdhd + hdlr + minf)
            val trak = mp4Box("trak", tkhd + mdia)
            return mp4Box("moov", mvhd + trak)
        }

        val placeholderMoov = buildMoov(0)
        val mdatPayloadOffset = ftyp.size + placeholderMoov.size + 8
        val moov = buildMoov(mdatPayloadOffset)
        assertEquals(placeholderMoov.size, moov.size)
        val mdatBody = ByteArrayOutputStream().apply { packets.forEach { write(it) } }.toByteArray()
        val mdat = mp4Box("mdat", mdatBody)
        return ftyp + moov + mdat
    }

    private fun build24BitWavBytes(planarChannels: Array<IntArray>, numSamples: Int, sampleRate: Int): ByteArray =
        buildPcmWavBytes(planarChannels, numSamples, sampleRate, bitDepth = 24)

    private fun build16BitWavBytes(planarChannels: Array<IntArray>, numSamples: Int, sampleRate: Int): ByteArray =
        buildPcmWavBytes(planarChannels, numSamples, sampleRate, bitDepth = 16)

    private fun flacCrc8(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        var crc = 0
        for (i in offset until offset + length) {
            crc = crc xor (bytes[i].toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 0x80) != 0) ((crc shl 1) xor 0x07) and 0xFF else (crc shl 1) and 0xFF
            }
        }
        return crc
    }

    private fun flacCrc16(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        var crc = 0
        for (i in offset until offset + length) {
            crc = crc xor ((bytes[i].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x8005) and 0xFFFF else (crc shl 1) and 0xFFFF
            }
        }
        return crc
    }

    /**
     * Synthesizes a valid RFC 9639 24-bit FLAC stream in memory (`fLaC` + 34-byte `STREAMINFO` +
     * fixed-blocksize audio frames with 16-bit blocksize, CRC-8, `SUBFRAME_VERBATIM` 24-bit BE samples, and CRC-16).
     */
    private fun build24BitFlacBytes(planarChannels: Array<IntArray>, numSamples: Int, sampleRate: Int): ByteArray {
        val chCount = planarChannels.size
        require(chCount in 1..8)
        val blockSize = 512
        val out = ByteArrayOutputStream(64 + numSamples * chCount * 3)
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        // Last metadata block (0x80 | type 0 = STREAMINFO), length = 34 (0x000022)
        out.write(0x80)
        out.write(0x00)
        out.write(0x00)
        out.write(34)
        // minBlockSize = 512, maxBlockSize = 512
        out.write((blockSize ushr 8) and 0xFF); out.write(blockSize and 0xFF)
        out.write((blockSize ushr 8) and 0xFF); out.write(blockSize and 0xFF)
        // minFrameSize = 0 (24b), maxFrameSize = 0 (24b)
        repeat(6) { out.write(0) }
        val packedInfo = ((sampleRate.toLong() and 0xFFFFFL) shl 44) or
            (((chCount - 1).toLong() and 0x7L) shl 41) or
            (((24 - 1).toLong() and 0x1FL) shl 36) or
            (numSamples.toLong() and 0xFFFFFFFFFL)
        for (shift in 56 downTo 0 step 8) {
            out.write(((packedInfo ushr shift) and 0xFFL).toInt())
        }
        // 16-byte MD5 (all zeros = unset per RFC 9639)
        repeat(16) { out.write(0) }

        val srCode = if (sampleRate == 48_000) 0xA else 0x0
        var cursor = 0
        var frameIdx = 0
        while (cursor < numSamples) {
            require(frameIdx < 2048)
            val frameSamples = minOf(blockSize, numSamples - cursor)
            val frameBuf = ByteArrayOutputStream(16 + frameSamples * chCount * 3)
            frameBuf.write(0xFF)
            frameBuf.write(0xF8) // sync 0x3FFE + reserved 0 + fixed-blocksize 0
            frameBuf.write((0x7 shl 4) or srCode) // 16-bit blockSize-1 at end of header + sampleRate
            frameBuf.write((((chCount - 1) and 0xF) shl 4) or (0x6 shl 1)) // independent channels + 24-bit (110) + reserved 0
            if (frameIdx < 0x80) {
                frameBuf.write(frameIdx)
            } else {
                frameBuf.write(0xC0 or ((frameIdx ushr 6) and 0x1F))
                frameBuf.write(0x80 or (frameIdx and 0x3F))
            }
            frameBuf.write(((frameSamples - 1) ushr 8) and 0xFF)
            frameBuf.write((frameSamples - 1) and 0xFF)
            val hdrBytes = frameBuf.toByteArray()
            frameBuf.write(flacCrc8(hdrBytes))
            for (ch in 0 until chCount) {
                frameBuf.write(0x02) // pad=0, type=000001 (SUBFRAME_VERBATIM), wasted=0
                val src = planarChannels[ch]
                for (i in 0 until frameSamples) {
                    val s = src[cursor + i]
                    frameBuf.write((s ushr 16) and 0xFF)
                    frameBuf.write((s ushr 8) and 0xFF)
                    frameBuf.write(s and 0xFF)
                }
            }
            val bodyBeforeFooter = frameBuf.toByteArray()
            val crc16 = flacCrc16(bodyBeforeFooter)
            frameBuf.write((crc16 ushr 8) and 0xFF)
            frameBuf.write(crc16 and 0xFF)
            out.write(frameBuf.toByteArray())
            cursor += frameSamples
            frameIdx += 1
        }
        return out.toByteArray()
    }

    private fun decodeVerbatim24BitFlacFrameToPcmLe(
        frameBytes: ByteArray,
        output24BitPacked: Boolean
    ): ByteArray {
        if (frameBytes.size < 10 || (frameBytes[0].toInt() and 0xFF) != 0xFF || (frameBytes[1].toInt() and 0xFE) != 0xF8) {
            return ByteArray(0)
        }
        val chCount = ((frameBytes[3].toInt() ushr 4) and 0xF) + 1
        val utf8Len = if ((frameBytes[4].toInt() and 0x80) == 0) 1 else 2
        val bsOffset = 4 + utf8Len
        val frameSamples = (((frameBytes[bsOffset].toInt() and 0xFF) shl 8) or (frameBytes[bsOffset + 1].toInt() and 0xFF)) + 1
        val headerLen = bsOffset + 3
        val channelSubframeStride = 1 + frameSamples * 3
        if (headerLen + chCount * channelSubframeStride + 2 > frameBytes.size) {
            return ByteArray(0)
        }
        val bytesPerOutSample = if (output24BitPacked) 3 else 2
        val pcm = ByteArray(frameSamples * chCount * bytesPerOutSample)
        var outIdx = 0
        for (i in 0 until frameSamples) {
            for (ch in 0 until chCount) {
                val base = headerLen + ch * channelSubframeStride + 1 + i * 3
                val b2 = frameBytes[base].toInt()
                val b1 = frameBytes[base + 1].toInt() and 0xFF
                val b0 = frameBytes[base + 2].toInt() and 0xFF
                val s24 = (b2 shl 16) or (b1 shl 8) or b0
                if (output24BitPacked) {
                    pcm[outIdx++] = (s24 and 0xFF).toByte()
                    pcm[outIdx++] = ((s24 ushr 8) and 0xFF).toByte()
                    pcm[outIdx++] = ((s24 ushr 16) and 0xFF).toByte()
                } else {
                    val s16 = (s24 shr 8)
                    pcm[outIdx++] = (s16 and 0xFF).toByte()
                    pcm[outIdx++] = ((s16 ushr 8) and 0xFF).toByte()
                }
            }
        }
        return pcm
    }

    private fun buildPcmWavBytes(planarChannels: Array<IntArray>, numSamples: Int, sampleRate: Int, bitDepth: Int): ByteArray {
        val bytesPerSample = bitDepth / 8
        val pcm = packPcmLittleEndian(planarChannels, numSamples, bitDepth)
        val chCount = planarChannels.size
        val byteRate = sampleRate * chCount * bytesPerSample
        val blockAlign = chCount * bytesPerSample
        val out = ByteArrayOutputStream(44 + pcm.size)
        fun writeU32LE(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        writeU32LE(36 + pcm.size)
        out.write("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        writeU32LE(16)
        out.writeU16LE(1) // PCM
        out.writeU16LE(chCount)
        writeU32LE(sampleRate)
        writeU32LE(byteRate)
        out.writeU16LE(blockAlign)
        out.writeU16LE(bitDepth)
        out.write("data".toByteArray(Charsets.US_ASCII))
        writeU32LE(pcm.size)
        out.write(pcm)
        return out.toByteArray()
    }

    private fun extractAndDecodeAlacM4aBytes(m4aFile: File): ByteArray {
        val extractor = androidx.media3.extractor.mp4.Mp4Extractor(
            androidx.media3.extractor.text.SubtitleParser.Factory.UNSUPPORTED
        )
        var capturedFormat: androidx.media3.common.Format? = null
        val packets = ArrayList<ByteArray>()
        val trackOut = object : androidx.media3.extractor.TrackOutput {
            private val sampleScratch = ByteArrayOutputStream()
            override fun format(format: androidx.media3.common.Format) {
                capturedFormat = format
            }
            override fun sampleData(
                input: androidx.media3.common.DataReader,
                length: Int,
                allowEndOfInput: Boolean,
                sampleDataPart: Int
            ): Int {
                val tmp = ByteArray(minOf(length, 16_384))
                val n = input.read(tmp, 0, tmp.size)
                if (n == androidx.media3.common.C.RESULT_END_OF_INPUT) {
                    if (allowEndOfInput) return androidx.media3.common.C.RESULT_END_OF_INPUT
                    throw java.io.EOFException()
                }
                if (n > 0) sampleScratch.write(tmp, 0, n)
                return n
            }
            override fun sampleData(data: androidx.media3.common.util.ParsableByteArray, length: Int, sampleDataPart: Int) {
                val tmp = ByteArray(length)
                data.readBytes(tmp, 0, length)
                sampleScratch.write(tmp)
            }
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: androidx.media3.extractor.TrackOutput.CryptoData?) {
                val all = sampleScratch.toByteArray()
                sampleScratch.reset()
                if (size in 1..all.size) {
                    packets.add(all.copyOfRange(0, size))
                    if (all.size > size) {
                        sampleScratch.write(all, size, all.size - size)
                    }
                }
            }
        }
        val discardOut = androidx.media3.extractor.DiscardingTrackOutput()
        val extractorOut = object : androidx.media3.extractor.ExtractorOutput {
            override fun track(id: Int, type: Int): androidx.media3.extractor.TrackOutput =
                if (type == androidx.media3.common.C.TRACK_TYPE_AUDIO) trackOut else discardOut
            override fun endTracks() = Unit
            override fun seekMap(seekMap: androidx.media3.extractor.SeekMap) = Unit
        }
        extractor.init(extractorOut)
        m4aFile.inputStream().use { fis ->
            val len = m4aFile.length()
            var input = androidx.media3.extractor.DefaultExtractorInput(
                androidx.media3.common.DataReader { b, off, l ->
                    val r = fis.read(b, off, l)
                    if (r < 0) androidx.media3.common.C.RESULT_END_OF_INPUT else r
                },
                0L,
                len
            )
            val posHolder = androidx.media3.extractor.PositionHolder()
            while (true) {
                val rc = extractor.read(input, posHolder)
                if (rc == androidx.media3.extractor.Extractor.RESULT_END_OF_INPUT) break
                if (rc == androidx.media3.extractor.Extractor.RESULT_SEEK) {
                    fis.channel.position(posHolder.position)
                    input = androidx.media3.extractor.DefaultExtractorInput(
                        androidx.media3.common.DataReader { b, off, l ->
                            val r = fis.read(b, off, l)
                            if (r < 0) androidx.media3.common.C.RESULT_END_OF_INPUT else r
                        },
                        posHolder.position,
                        len
                    )
                }
            }
        }
        extractor.release()

        val fmt = requireNotNull(capturedFormat) { "Expected audio/alac format from Mp4Extractor" }
        assertEquals(androidx.media3.common.MimeTypes.AUDIO_ALAC, fmt.sampleMimeType)
        val cfg = requireNotNull(com.gosu.cloudtune.media.AlacConfig.fromFormat(fmt))
        val decoder = com.gosu.cloudtune.media.AlacDecoder(cfg)
        val decodedOut = ByteArrayOutputStream()
        try {
            for (pkt in packets) {
                decodedOut.write(decodePacketWithAlacDecoder(decoder, pkt))
            }
        } finally {
            decoder.release()
        }
        return decodedOut.toByteArray()
    }

    @Test
    fun verifyAlacMp4ExoPlayerEndToEndPlaybackFlacWavNonRegressionAndErrorRouting() {
        val tempDir = Files.createTempDirectory("cloudtune-alac-e2e").toFile()
        val ctx: android.content.Context = org.robolectric.RuntimeEnvironment.getApplication()
        val player = androidx.media3.exoplayer.ExoPlayer.Builder(
            ctx,
            com.gosu.cloudtune.media.CloudTuneRenderersFactory(ctx)
        ).build()
        try {
            // 1) Multi-frame 24-bit / 48 kHz stereo ALAC .m4a (2 full frames + 1 short tail frame)
            val frameLen = 512
            val packetSamples = intArrayOf(512, 512, 237)
            val totalSamples = packetSamples.sum()
            val fullPlanar = Array(2) { ch ->
                IntArray(totalSamples) { idx ->
                    val maxAmp = (1 shl 22) - 1
                    val v = (kotlin.math.sin((idx + 1) * 0.09 * (ch + 1)) * maxAmp * 0.6).toInt()
                    signExtendTest(v, 24)
                }
            }
            val expectedAllPcm = packPcmLittleEndian(fullPlanar, totalSamples, 24)
            var offset = 0
            val packets = packetSamples.mapIndexed { pktIdx, count ->
                val sliceChans = Array(2) { ch -> fullPlanar[ch].copyOfRange(offset, offset + count) }
                offset += count
                buildSyntheticAlacPacket(
                    bitstreamChannels = sliceChans,
                    elementTags = listOf(1),
                    numSamples = count,
                    defaultFrameLength = frameLen,
                    bitDepth = 24,
                    bytesShifted = if (pktIdx == 1) 1 else 0,
                    numActive = if (pktIdx == 0) 4 else 8
                )
            }
            val m4aBytes = buildAlacM4aContainer(
                packets = packets,
                packetSamples = packetSamples,
                frameLength = frameLen,
                bitDepth = 24,
                numChannels = 2,
                sampleRate = 48_000
            )
            val m4aFile = File(tempDir, "fixture-24bit.m4a").apply { writeBytes(m4aBytes) }
            val decodedFromMp4 = extractAndDecodeAlacM4aBytes(m4aFile)
            org.junit.Assert.assertArrayEquals(expectedAllPcm, decodedFromMp4)

            // Also cross-verify with macOS system `/usr/bin/afconvert` encoder when present on host
            val afconvertBin = File("/usr/bin/afconvert")
            if (afconvertBin.canExecute()) {
                val srcWav = File(tempDir, "af-src.wav").apply {
                    writeBytes(build24BitWavBytes(fullPlanar, totalSamples, 48_000))
                }
                val sysM4a = File(tempDir, "af-encoded.m4a")
                val proc = ProcessBuilder(
                    afconvertBin.absolutePath, "-f", "m4af", "-d", "alac", srcWav.absolutePath, sysM4a.absolutePath
                ).redirectErrorStream(true).start()
                if (proc.waitFor() == 0 && sysM4a.isFile) {
                    val sysDecoded = extractAndDecodeAlacM4aBytes(sysM4a)
                    org.junit.Assert.assertArrayEquals("System afconvert ALAC must decode bit-exact", expectedAllPcm, sysDecoded)
                }
            }

            // Optional read-only full-song bit-exact verification when CLOUDTUNE_ALAC_VERIFY_SAMPLE is provided
            val externalSamplePath = System.getenv("CLOUDTUNE_ALAC_VERIFY_SAMPLE")?.trim()?.takeIf { it.isNotEmpty() }
            if (externalSamplePath != null) {
                val sampleFile = File(externalSamplePath)
                assertTrue("CLOUDTUNE_ALAC_VERIFY_SAMPLE does not exist", sampleFile.isFile)
                val ffmpegCandidates = listOf("/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/usr/bin/ffmpeg")
                val ffmpegBin = ffmpegCandidates.map(::File).firstOrNull { it.canExecute() }
                assertNotNull("ffmpeg required when CLOUDTUNE_ALAC_VERIFY_SAMPLE is set", ffmpegBin)
                val refPcmFile = File(tempDir, "ref-sample.s24le")
                val ffProc = ProcessBuilder(
                    ffmpegBin!!.absolutePath, "-v", "error", "-y",
                    "-i", sampleFile.absolutePath,
                    "-f", "s24le", "-acodec", "pcm_s24le",
                    refPcmFile.absolutePath
                ).redirectErrorStream(true).start()
                assertEquals("ffmpeg decode failed", 0, ffProc.waitFor())
                val refBytes = refPcmFile.readBytes()
                val actualSamplePcm = extractAndDecodeAlacM4aBytes(sampleFile)
                assertEquals("Decoded PCM byte count mismatch", refBytes.size, actualSamplePcm.size)
                org.junit.Assert.assertArrayEquals("Full-song ALAC PCM must match reference bit-for-bit", refBytes, actualSamplePcm)
            }

            // 2) Robolectric ExoPlayer end-to-end ALAC .m4a playback + 24-bit WAV non-regression
            var playerErr: androidx.media3.common.PlaybackException? = null
            player.addListener(object : androidx.media3.common.Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    playerErr = error
                }
            })
            player.setMediaItem(androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(m4aFile)))
            player.prepare()
            player.play()
            val readyDeadline = System.nanoTime() + 15_000_000_000L
            while (
                playerErr == null &&
                player.playbackState != androidx.media3.common.Player.STATE_READY &&
                player.playbackState != androidx.media3.common.Player.STATE_ENDED &&
                System.nanoTime() < readyDeadline
            ) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            assertNull("ALAC .m4a playback threw error: $playerErr", playerErr)
            assertTrue(
                "Expected STATE_READY or STATE_ENDED for ALAC .m4a, got ${player.playbackState}",
                player.playbackState == androidx.media3.common.Player.STATE_READY ||
                    player.playbackState == androidx.media3.common.Player.STATE_ENDED
            )
            assertTrue(
                "Audio track must be supported by AlacAudioRenderer",
                player.currentTracks.isTypeSupported(androidx.media3.common.C.TRACK_TYPE_AUDIO)
            )

            // Non-regression: AlacAudioRenderer strictly rejects non-ALAC (24-bit WAV / FLAC / AAC),
            // leaving WAV routed through default MediaCodecAudioRenderer / default AudioSink
            val standaloneAlacRenderer = com.gosu.cloudtune.media.AlacAudioRenderer(ctx)
            val raw24Fmt = androidx.media3.common.Format.Builder()
                .setSampleMimeType(androidx.media3.common.MimeTypes.AUDIO_RAW)
                .setPcmEncoding(androidx.media3.common.C.ENCODING_PCM_24BIT)
                .setChannelCount(2)
                .setSampleRate(48_000)
                .build()
            val flac24Fmt = androidx.media3.common.Format.Builder()
                .setSampleMimeType(androidx.media3.common.MimeTypes.AUDIO_FLAC)
                .setChannelCount(2)
                .setSampleRate(48_000)
                .build()
            assertEquals(
                androidx.media3.exoplayer.RendererCapabilities.create(androidx.media3.common.C.FORMAT_UNSUPPORTED_TYPE),
                standaloneAlacRenderer.supportsFormat(raw24Fmt)
            )
            assertEquals(
                androidx.media3.exoplayer.RendererCapabilities.create(androidx.media3.common.C.FORMAT_UNSUPPORTED_TYPE),
                standaloneAlacRenderer.supportsFormat(flac24Fmt)
            )
            // Use 2.0s (96,000 samples at 48 kHz, > DefaultAudioSink 750ms MAX_BUFFER_DURATION_US) for WAV/FLAC e2e
            // so ExoPlayer transitions immediately to STATE_READY under Robolectric ShadowAudioTrack.
            val e2eAudioSamples = 48_000 * 2
            val full24PlanarLong = Array(2) { ch ->
                IntArray(e2eAudioSamples) { idx ->
                    val maxAmp = (1 shl 22) - 1
                    val v = (kotlin.math.sin((idx + 1) * 0.05 * (ch + 1)) * maxAmp * 0.55).toInt()
                    signExtendTest(v, 24)
                }
            }
            val pcm16Planar = Array(2) { ch -> IntArray(e2eAudioSamples) { idx -> full24PlanarLong[ch][idx] shr 8 } }
            val wav16File = File(tempDir, "fixture-16bit.wav").apply {
                writeBytes(build16BitWavBytes(pcm16Planar, e2eAudioSamples, 48_000))
            }
            val wav24File = File(tempDir, "fixture-24bit.wav").apply {
                writeBytes(build24BitWavBytes(full24PlanarLong, e2eAudioSamples, 48_000))
            }
            val flac24Bytes = build24BitFlacBytes(full24PlanarLong, e2eAudioSamples, 48_000)
            val flac24File = File(tempDir, "fixture-24bit.flac").apply {
                writeBytes(flac24Bytes)
            }
            val expectedLong24Pcm = packPcmLittleEndian(full24PlanarLong, e2eAudioSamples, 24)
            val ffFlacCheck = listOf("/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/usr/bin/ffmpeg")
                .map(::File)
                .firstOrNull { it.canExecute() }
            if (ffFlacCheck != null) {
                val flacRefOut = File(tempDir, "flac-ref.s24le")
                val ffRc = ProcessBuilder(
                    ffFlacCheck.absolutePath, "-v", "error", "-y",
                    "-i", flac24File.absolutePath, "-f", "s24le", "-acodec", "pcm_s24le", flacRefOut.absolutePath
                ).redirectErrorStream(true).start().waitFor()
                assertEquals("Synthesized 24-bit FLAC must decode cleanly via FFmpeg", 0, ffRc)
                org.junit.Assert.assertArrayEquals(expectedLong24Pcm, flacRefOut.readBytes())
            }

            fun playAndAssertAudioSupported(label: String, mediaFile: File) {
                var subErr: androidx.media3.common.PlaybackException? = null
                val subPlayer = androidx.media3.exoplayer.ExoPlayer.Builder(
                    ctx,
                    com.gosu.cloudtune.media.CloudTuneRenderersFactory(ctx)
                ).build()
                try {
                    subPlayer.addListener(object : androidx.media3.common.Player.Listener {
                        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                            subErr = error
                        }
                    })
                    subPlayer.setMediaItem(androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(mediaFile)))
                    subPlayer.prepare()
                    subPlayer.play()
                    val deadline = System.nanoTime() + 15_000_000_000L
                    while (
                        subErr == null &&
                        subPlayer.playbackState != androidx.media3.common.Player.STATE_READY &&
                        subPlayer.playbackState != androidx.media3.common.Player.STATE_ENDED &&
                        System.nanoTime() < deadline
                    ) {
                        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                        Thread.sleep(10L)
                    }
                    assertNull("$label playback threw error: $subErr", subErr)
                    assertTrue(
                        "Expected STATE_READY or STATE_ENDED for $label, got ${subPlayer.playbackState}",
                        subPlayer.playbackState == androidx.media3.common.Player.STATE_READY ||
                            subPlayer.playbackState == androidx.media3.common.Player.STATE_ENDED
                    )
                    assertTrue("$label audio track must be supported", subPlayer.currentTracks.isTypeSupported(androidx.media3.common.C.TRACK_TYPE_AUDIO))
                } finally {
                    subPlayer.release()
                }
            }

            playAndAssertAudioSupported("16-bit WAV", wav16File)
            playAndAssertAudioSupported("24-bit WAV", wav24File)

            // Register standard Android `c2.android.flac.decoder` in Robolectric ShadowMediaCodecList + ShadowMediaCodec
            // (and clear MediaCodecUtil's static decoder cache) so Media3 FlacExtractor -> CloudTuneRenderersFactory ->
            // MediaCodecAudioRenderer -> default AudioSink runs end-to-end!
            val flacCodecName = "c2.android.flac.decoder"
            val decodedFlacFrames = AtomicInteger(0)
            // ShadowMediaCodecList.reset() clears MediaCodecList.sAllCodecInfos / sRegularCodecInfos cached by earlier WAV/ALAC runs.
            org.robolectric.shadows.ShadowMediaCodecList.reset()
            org.robolectric.shadows.ShadowMediaCodecList.addCodec(
                org.robolectric.shadows.MediaCodecInfoBuilder.newBuilder()
                    .setName(flacCodecName)
                    .setIsEncoder(false)
                    .setIsSoftwareOnly(true)
                    .setCapabilities(
                        org.robolectric.shadows.MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                            .setMediaFormat(
                                android.media.MediaFormat().apply {
                                    setString(android.media.MediaFormat.KEY_MIME, android.media.MediaFormat.MIMETYPE_AUDIO_FLAC)
                                    setString("sample-rate-ranges", "8000-192000")
                                    setString("channel-ranges", "1-8")
                                    setInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE, 262_144)
                                    setInteger("max-channel-count", 8)
                                    setString("bitrate-range", "1-21000000")
                                }
                            )
                            .build()
                    )
                    .build()
            )
            org.robolectric.shadows.ShadowMediaCodec.addDecoder(
                flacCodecName,
                org.robolectric.shadows.ShadowMediaCodec.CodecConfig(
                    /* inputBufferSize = */ 65_536,
                    /* outputBufferSize = */ 65_536,
                    org.robolectric.shadows.ShadowMediaCodec.CodecConfig.Codec { inBuf, outBuf ->
                        val frame = ByteArray(inBuf.remaining())
                        inBuf.get(frame)
                        // Default ShadowMediaCodec outputFormat omits KEY_PCM_ENCODING -> MediaCodecAudioRenderer treats output as 16-bit PCM
                        val pcm = decodeVerbatim24BitFlacFrameToPcmLe(frame, output24BitPacked = false)
                        if (pcm.isNotEmpty() && outBuf.remaining() >= pcm.size) {
                            decodedFlacFrames.incrementAndGet()
                            outBuf.put(pcm)
                        }
                    }
                )
            )
            androidx.media3.exoplayer.mediacodec.MediaCodecUtil.clearDecoderInfoCache()
            try {
                playAndAssertAudioSupported("24-bit FLAC", flac24File)
                assertTrue("Expected MediaCodecAudioRenderer to decode >= 1 real 24-bit FLAC frame", decodedFlacFrames.get() > 0)
            } finally {
                org.robolectric.shadows.ShadowMediaCodec.clearCodecs()
                org.robolectric.shadows.ShadowMediaCodecList.reset()
                androidx.media3.exoplayer.mediacodec.MediaCodecUtil.clearDecoderInfoCache()
            }

            // 3) Precise error code routing: 4005 & 4004 fail-fast on loopback (0 full-download fallbacks),
            //    while 4003 & 3001 retain FallbackToFullDownloadOnce on first loopback failure
            val fullDownloadHits = AtomicInteger(0)
            val errTransport = ScriptedHttpTransport { url, _, _, _, _ ->
                when {
                    url.contains("getSessionForPC.action") ->
                        CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"err@example.invalid","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray())
                    url.contains("getFileDownloadUrl.action") -> {
                        fullDownloadHits.incrementAndGet()
                        CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileDownloadUrl":"http://127.0.0.1:1/offline.m4a"}""".toByteArray())
                    }
                    else -> CloudHttpResponse(404, emptyMap(), ByteArray(0))
                }
            }
            val rt = com.gosu.cloudtune.ui.CloudTuneAppRuntime(
                cloudClient = Cloud189Client(errTransport),
                accountStore = com.gosu.cloudtune.data.AccountStore(File(tempDir, "acct")),
                credentialStore = null,
                enableLiveLoops = false
            )
            kotlinx.coroutines.runBlocking {
                rt.cloudClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=1")
                rt.activateAccount("err@example.invalid", "err@example.invalid")
            }

            for (definitiveCode in listOf(
                androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
            )) {
                fullDownloadHits.set(0)
                val tr = TrackSummary("u-$definitiveCode", "Unsupported.m4a", "Music", 59_128_109L)
                rt.handlePlaybackError(
                    track = tr,
                    message = "format unsupported",
                    wasLoopback = true,
                    explicitIsDecode = true,
                    errorCode = definitiveCode
                )
                Thread.sleep(30L)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                assertEquals("Code $definitiveCode must NOT trigger FallbackToFullDownloadOnce", 0, fullDownloadHits.get())
                assertTrue(rt.statusMessage?.contains("不受系统解码器支持") == true)
            }

            for (recoverableCode in listOf(
                androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED,
                androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
            )) {
                fullDownloadHits.set(0)
                val tr = TrackSummary("r-$recoverableCode", "ContainerSeekTail.m4a", "Music", 8_388_608L)
                rt.playTrack(tr, forceStreamProxy = true)
                fullDownloadHits.set(0)
                rt.handlePlaybackError(
                    track = tr,
                    message = "decode/parse error",
                    wasLoopback = true,
                    explicitIsDecode = true,
                    errorCode = recoverableCode
                )
                val waitFallback = System.nanoTime() + 15_000_000_000L
                while (fullDownloadHits.get() < 1 && System.nanoTime() < waitFallback) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    Thread.sleep(10L)
                }
                assertTrue(
                    "Code $recoverableCode on first loopback error MUST trigger FallbackToFullDownloadOnce",
                    fullDownloadHits.get() >= 1
                )
            }
            rt.scope.cancel()
        } finally {
            player.release()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifyAlacBypassesVendorMediaCodecValidatesCacheSizeAndSurfacesDiagnostics() {
        val tempDir = Files.createTempDirectory("cloudtune-alac-vendor-bypass").toFile()
        val ctx: android.content.Context = org.robolectric.RuntimeEnvironment.getApplication()
        val poisonedCodecName = "c2.qti.alac.decoder"
        val poisonedCodecHits = AtomicInteger(0)
        try {
            // 1) Poison ShadowMediaCodecList with a broken vendor Qualcomm ALAC MediaCodec claiming audio/alac support
            org.robolectric.shadows.ShadowMediaCodecList.reset()
            org.robolectric.shadows.ShadowMediaCodecList.addCodec(
                org.robolectric.shadows.MediaCodecInfoBuilder.newBuilder()
                    .setName(poisonedCodecName)
                    .setIsEncoder(false)
                    .setIsSoftwareOnly(false)
                    .setCapabilities(
                        org.robolectric.shadows.MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                            .setMediaFormat(
                                android.media.MediaFormat().apply {
                                    setString(android.media.MediaFormat.KEY_MIME, androidx.media3.common.MimeTypes.AUDIO_ALAC)
                                    setString("sample-rate-ranges", "8000-192000")
                                    setString("channel-ranges", "1-8")
                                    setInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE, 262_144)
                                    setInteger("max-channel-count", 8)
                                    setString("bitrate-range", "1-21000000")
                                }
                            )
                            .build()
                    )
                    .build()
            )
            org.robolectric.shadows.ShadowMediaCodec.addDecoder(
                poisonedCodecName,
                org.robolectric.shadows.ShadowMediaCodec.CodecConfig(
                    65_536,
                    65_536,
                    org.robolectric.shadows.ShadowMediaCodec.CodecConfig.Codec { _, _ ->
                        poisonedCodecHits.incrementAndGet()
                        throw IllegalStateException("broken vendor ALAC MediaCodec must never be invoked")
                    }
                )
            )
            androidx.media3.exoplayer.mediacodec.MediaCodecUtil.clearDecoderInfoCache()

            // Verify renderer ordering: AlacAudioRenderer is index 0 ahead of super's MediaCodecAudioRenderer,
            // so even when a vendor audio/alac MediaCodec also claims FORMAT_HANDLED, MappingTrackSelector
            // prefers AlacAudioRenderer without dropping system fallback for unsupported/DRM tracks.
            val factory = com.gosu.cloudtune.media.CloudTuneRenderersFactory(ctx)
            val renderers = factory.createRenderers(
                android.os.Handler(android.os.Looper.getMainLooper()),
                object : androidx.media3.exoplayer.video.VideoRendererEventListener {},
                object : androidx.media3.exoplayer.audio.AudioRendererEventListener {},
                { _ -> },
                { _ -> }
            )
            val audioRenderers = renderers.filter { it.trackType == androidx.media3.common.C.TRACK_TYPE_AUDIO }
            assertEquals("Expected AlacAudioRenderer + system MediaCodecAudioRenderer", 2, audioRenderers.size)
            assertEquals("CloudTuneAlacAudioRenderer", audioRenderers[0].name)
            val alacCookie = buildAlacCookie(4096, 24, 2, 48_000, asFullBox = false)
            val alacFmt = androidx.media3.common.Format.Builder()
                .setSampleMimeType(androidx.media3.common.MimeTypes.AUDIO_ALAC)
                .setChannelCount(2)
                .setSampleRate(48_000)
                .setInitializationData(listOf(alacCookie))
                .build()
            assertEquals(
                androidx.media3.common.C.FORMAT_HANDLED,
                androidx.media3.exoplayer.RendererCapabilities.getFormatSupport(audioRenderers[0].capabilities.supportsFormat(alacFmt))
            )
            assertEquals(
                "System MediaCodecAudioRenderer sees poisoned vendor codec (proving tie-break is actively exercised)",
                androidx.media3.common.C.FORMAT_HANDLED,
                androidx.media3.exoplayer.RendererCapabilities.getFormatSupport(audioRenderers[1].capabilities.supportsFormat(alacFmt))
            )

            // Play a real 24-bit/48kHz ALAC .m4a and assert CloudTuneAlacDecoder renders all PCM output buffers
            val packetSamples = intArrayOf(512, 512, 237)
            val totalSamples = packetSamples.sum()
            val planar = Array(2) { ch ->
                IntArray(totalSamples) { idx ->
                    val maxAmp = (1 shl 22) - 1
                    signExtendTest((kotlin.math.sin((idx + 1) * 0.08 * (ch + 1)) * maxAmp * 0.5).toInt(), 24)
                }
            }
            var off = 0
            val pkts = packetSamples.map { count ->
                val slice = Array(2) { ch -> planar[ch].copyOfRange(off, off + count) }
                off += count
                buildSyntheticAlacPacket(slice, listOf(1), count, defaultFrameLength = 512, bitDepth = 24, numActive = 4)
            }
            val m4aFile = File(tempDir, "vendor-hijack-test.m4a").apply {
                writeBytes(buildAlacM4aContainer(pkts, packetSamples, 512, 24, 2, 48_000))
            }

            fun playAlacAndAssertSoftwareDecoder(file: File, minRenderedFrames: Int) {
                val initializedDecoders = java.util.concurrent.CopyOnWriteArrayList<String>()
                var err: androidx.media3.common.PlaybackException? = null
                val exo = androidx.media3.exoplayer.ExoPlayer.Builder(ctx, com.gosu.cloudtune.media.CloudTuneRenderersFactory(ctx)).build()
                try {
                    exo.addListener(object : androidx.media3.common.Player.Listener {
                        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                            err = error
                        }
                    })
                    exo.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                        override fun onAudioDecoderInitialized(
                            eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                            decoderName: String,
                            initializedTimestampMs: Long,
                            initializationDurationMs: Long
                        ) {
                            initializedDecoders.add(decoderName)
                        }
                    })
                    exo.setMediaItem(androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(file)))
                    exo.prepare()
                    exo.play()
                    val deadline = System.nanoTime() + 15_000_000_000L
                    while (
                        err == null &&
                        (
                            (exo.playbackState != androidx.media3.common.Player.STATE_READY &&
                                exo.playbackState != androidx.media3.common.Player.STATE_ENDED) ||
                                initializedDecoders.isEmpty() ||
                                (exo.audioDecoderCounters?.renderedOutputBufferCount ?: 0) < minRenderedFrames
                            ) &&
                        System.nanoTime() < deadline
                    ) {
                        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                        Thread.sleep(10L)
                    }
                    assertNull("ALAC playback failed while vendor codec registered: $err", err)
                    assertTrue(
                        "Expected STATE_READY or STATE_ENDED for ALAC, got ${exo.playbackState}",
                        exo.playbackState == androidx.media3.common.Player.STATE_READY ||
                            exo.playbackState == androidx.media3.common.Player.STATE_ENDED
                    )
                    assertEquals(listOf("CloudTuneAlacDecoder"), initializedDecoders.toList())
                    assertTrue(
                        "Expected CloudTuneAlacDecoder to render >= $minRenderedFrames PCM buffers, got ${exo.audioDecoderCounters?.renderedOutputBufferCount}",
                        (exo.audioDecoderCounters?.renderedOutputBufferCount ?: 0) >= minRenderedFrames
                    )
                    assertEquals("Broken vendor ALAC MediaCodec must receive 0 calls", 0, poisonedCodecHits.get())
                } finally {
                    exo.release()
                }
            }

            playAlacAndAssertSoftwareDecoder(m4aFile, minRenderedFrames = pkts.size)
            val afBin = File("/usr/bin/afconvert")
            if (afBin.canExecute()) {
                val srcWav = File(tempDir, "af-hijack.wav").apply {
                    writeBytes(build24BitWavBytes(planar, totalSamples, 48_000))
                }
                val afM4a = File(tempDir, "af-hijack.m4a")
                val rc = ProcessBuilder(afBin.absolutePath, "-f", "m4af", "-d", "alac", srcWav.absolutePath, afM4a.absolutePath)
                    .redirectErrorStream(true).start().waitFor()
                if (rc == 0 && afM4a.isFile) {
                    playAlacAndAssertSoftwareDecoder(afM4a, minRenderedFrames = 1)
                }
            }

            // 2) Cache integrity: size mismatch eviction, on-disk post-commit truncation across restart (even when
            //    expectedSizeBytes == null), and stale library snapshot smaller than probed remote size preserved offline
            val cacheRoot = File(tempDir, "cache-size-guard")
            val cm = CacheManager(cacheRoot)
            val truncFile = cm.cacheFile("trk-trunc", "Broken.m4a").apply { writeBytes(ByteArray(512) { 0x33 }) }
            cm.recordCompletedFile("trk-trunc", truncFile, 512L, 16L * 1024 * 1024)
            assertNotNull(cm.existingCachedFile("trk-trunc", expectedSizeBytes = 512L))
            assertNull("Truncated cache file must be evicted when expectedSizeBytes mismatches", cm.existingCachedFile("trk-trunc", expectedSizeBytes = 4096L))
            assertFalse("Evicted truncated cache file should be deleted from disk", truncFile.exists())
            assertEquals(0L, cm.usageBytes())

            // Stale smaller library snapshot (1000) vs probed actual full file (2048) recorded atomically via promoteSessionPayloadToCache
            val stagedFull = File(tempDir, "staged-full.part").apply { writeBytes(ByteArray(2048) { 0x55 }) }
            val fullDest = cm.cacheFile("trk-probed", "Probed.m4a")
            cm.promoteSessionPayloadToCache(
                trackId = "trk-probed",
                stagedPayloadFile = stagedFull,
                destinationFile = fullDest,
                sizeBytes = 2048L,
                limitBytes = 16L * 1024 * 1024,
                sourceExpectedSizeBytes = 1000L
            )
            assertNotNull(
                "Committed cache with sourceExpectedSizeBytes=1000 must still hit offline for stale snapshot 1000",
                cm.existingCachedFile("trk-probed", expectedSizeBytes = 1000L)
            )
            // Corrupt on disk to 700 bytes, restart CacheManager -> must NOT overwrite recordedSize=2048 or serve truncated file!
            fullDest.writeBytes(ByteArray(700) { 0x55 })
            val cmRestarted = CacheManager(cacheRoot)
            assertNull("On-disk post-commit truncation must be rejected across restart even when expectedSizeBytes is null", cmRestarted.existingCachedFile("trk-probed"))
            assertFalse("Corrupt file truncated after commit must be deleted on restart", fullDest.exists())
            assertEquals(0L, cmRestarted.usageBytes())

            // In-flight download with older expectedSizeBytes must NOT be coalesced for a newer size of the same track ID
            val oldBytes = ByteArray(1024) { 0x11 }
            val newBytes = ByteArray(2048) { 0x22 }
            val oldGate = java.util.concurrent.CountDownLatch(1)
            val oldStarted = java.util.concurrent.CountDownLatch(1)
            val useNewPayload = java.util.concurrent.atomic.AtomicBoolean(false)
            val coalesceCm = CacheManager(File(tempDir, "cache-coalesce"))
            val coalesceEngine = TransferEngine(
                limiter = GlobalTransferLimiter(urgentPermits = 2, sharedPermits = 4),
                opener = { url, range ->
                    val isOldFetch = !useNewPayload.get()
                    val payload = if (isOldFetch) oldBytes else newBytes
                    if (isOldFetch && range != "bytes=0-0") {
                        oldStarted.countDown()
                        oldGate.await(10L, java.util.concurrent.TimeUnit.SECONDS)
                        useNewPayload.set(true)
                    }
                    if (range == "bytes=0-0") {
                        OpenedUpstreamStream(
                            statusCode = 206,
                            headers = mapOf("content-range" to "bytes 0-0/${payload.size}", "content-length" to "1"),
                            bodyStream = java.io.ByteArrayInputStream(byteArrayOf(payload[0])),
                            finalUrl = url,
                            totalSize = payload.size.toLong(),
                            supportsRange = true
                        )
                    } else {
                        val parsed = range?.let { RangeHeaderValidator.parseRequestRange(it)?.resolve(payload.size.toLong()) }
                        val slice = if (parsed != null) payload.copyOfRange(parsed.first.toInt(), parsed.second.toInt() + 1) else payload
                        OpenedUpstreamStream(
                            statusCode = if (parsed != null) 206 else 200,
                            headers = if (parsed != null) {
                                mapOf("content-range" to "bytes ${parsed.first}-${parsed.second}/${payload.size}", "content-length" to slice.size.toString())
                            } else {
                                mapOf("content-length" to slice.size.toString())
                            },
                            bodyStream = java.io.ByteArrayInputStream(slice),
                            finalUrl = url,
                            totalSize = payload.size.toLong(),
                            supportsRange = true
                        )
                    }
                },
                cachedFileResolver = { _, trackId, exp -> coalesceCm.existingCachedFile(trackId, expectedSizeBytes = exp) }
            ) { _ ->
                "https://cdn.example.invalid/track-versioned"
            }
            kotlinx.coroutines.runBlocking {
                val oldJob = async(kotlinx.coroutines.Dispatchers.IO) {
                    coalesceEngine.downloadTrackToCache(
                        track = TrackSummary("trk-ver", "Song.m4a", "Music", 1024L),
                        cacheManager = coalesceCm,
                        parallelThreads = 1,
                        cacheLimitBytes = 16L * 1024 * 1024,
                        kind = "prefetch"
                    )
                }
                assertTrue(oldStarted.await(10L, java.util.concurrent.TimeUnit.SECONDS))
                assertFalse(
                    "hasInFlightCacheDownload must reject incompatible expectedSizeBytes",
                    coalesceEngine.hasInFlightCacheDownload(coalesceCm.cacheFile("trk-ver", "Song.m4a"), expectedSizeBytes = 2048L)
                )
                val newJob = async(kotlinx.coroutines.Dispatchers.IO) {
                    coalesceEngine.downloadTrackToCache(
                        track = TrackSummary("trk-ver", "Song.m4a", "Music", 2048L),
                        cacheManager = coalesceCm,
                        parallelThreads = 1,
                        cacheLimitBytes = 16L * 1024 * 1024,
                        kind = "playback"
                    )
                }
                Thread.sleep(50L)
                oldGate.countDown()
                oldJob.await()
                val newFile = newJob.await()
                assertEquals(2048L, newFile.length())
                org.junit.Assert.assertArrayEquals(newBytes, newFile.readBytes())
            }

            // 3) Prepare-stage failure containing "unsupported" must NOT trigger unsupported-codec banner,
            //    diagnostics must strip/never emit untrusted exception messages containing paths or tokens,
            //    and decode corruption must not claim "不受系统解码器支持"
            val failPrepareTransport = ScriptedHttpTransport { url, _, _, _, _ ->
                when {
                    url.contains("getSessionForPC.action") ->
                        CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"diag@example.invalid","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray())
                    url.contains("getFileDownloadUrl.action") ->
                        throw CloudTuneException("unsupported upstream redirect parameter")
                    else -> CloudHttpResponse(404, emptyMap(), ByteArray(0))
                }
            }
            val rt = com.gosu.cloudtune.ui.CloudTuneAppRuntime(
                cloudClient = Cloud189Client(failPrepareTransport),
                accountStore = com.gosu.cloudtune.data.AccountStore(File(tempDir, "acct-diag")),
                credentialStore = null,
                enableLiveLoops = false
            )
            rt.retryBaseDelayMs = 60_000L
            try {
                kotlinx.coroutines.runBlocking {
                    rt.cloudClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=1")
                    rt.activateAccount("diag@example.invalid", "diag@example.invalid")
                }
                rt.playTrack(TrackSummary("t-prep", "Song.m4a", "Music", 4096L), forceStreamProxy = true)
                val waitPrep = System.nanoTime() + 10_000_000_000L
                while ((rt.statusMessage == null || !rt.statusMessage!!.contains("正在重试")) && System.nanoTime() < waitPrep) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    Thread.sleep(10L)
                }
                assertTrue("Prepare-stage error must retry transiently, got: ${rt.statusMessage}", rt.statusMessage?.contains("正在重试") == true)
                assertFalse("Prepare-stage error must never claim unsupported codec", rt.statusMessage?.contains("不受系统解码器支持") == true)

                val alacErr = androidx.media3.exoplayer.ExoPlaybackException.createForRenderer(
                    com.gosu.cloudtune.media.AlacDecoderException(
                        "failed reading /Users/secret/music.m4a?token=abc123",
                        "ALAC_MISSING_END_TAG"
                    ),
                    "CloudTuneAlacAudioRenderer",
                    0,
                    alacFmt,
                    androidx.media3.common.C.FORMAT_HANDLED,
                    null,
                    false,
                    androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED
                )
                val diag = rt.extractSanitizedPlaybackDiagnostic(alacErr)
                assertTrue(diag.contains("ERROR_CODE_DECODING_FAILED"))
                assertTrue(diag.contains("CloudTuneAlacAudioRenderer"))
                assertTrue(diag.contains("audio/alac"))
                assertTrue(diag.contains("ALAC_MISSING_END_TAG"))
                assertFalse("Diagnostic must never leak file paths", diag.contains("/Users/"))
                assertFalse("Diagnostic must never leak secret segments", diag.contains("secret"))
                assertFalse("Diagnostic must never leak query tokens", diag.contains("token="))

                val corruptAction = PlaybackDecisionPolicy.classifyPlaybackFailure(
                    fileName = "Song.m4a",
                    wasLoopbackStream = false,
                    wasDownloadPhaseTimeout = false,
                    isDecodeOrFormatUnsupported = true,
                    priorAttemptCount = 0,
                    isDecodeOrContainerCorrupt = true,
                    diagnosticDetail = diag
                ) as PlaybackFailureAction.StopImmediatelyUnsupportedCodec
                assertTrue(corruptAction.userMessage.contains("本地完整文件解码或封装异常（.m4a）"))
                assertFalse("Decode corruption must not blame system codec support", corruptAction.userMessage.contains("不受系统解码器支持"))
                assertTrue(corruptAction.userMessage.contains("[$diag]"))

                val unsupportedAction = PlaybackDecisionPolicy.classifyPlaybackFailure(
                    fileName = "Song.m4a",
                    wasLoopbackStream = false,
                    wasDownloadPhaseTimeout = false,
                    isDecodeOrFormatUnsupported = true,
                    priorAttemptCount = 0,
                    isDefinitiveCodecUnsupported = true,
                    diagnosticDetail = "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED"
                ) as PlaybackFailureAction.StopImmediatelyUnsupportedCodec
                assertTrue(unsupportedAction.userMessage.contains("本地完整文件编码不受系统解码器支持（.m4a）"))
                assertTrue(unsupportedAction.userMessage.contains("[ERROR_CODE_DECODING_FORMAT_UNSUPPORTED]"))
            } finally {
                rt.scope.cancel()
            }
        } finally {
            org.robolectric.shadows.ShadowMediaCodec.clearCodecs()
            org.robolectric.shadows.ShadowMediaCodecList.reset()
            androidx.media3.exoplayer.mediacodec.MediaCodecUtil.clearDecoderInfoCache()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifyDataSourceRevokeInterleavingAbaListenerIsolationPrefetchGateAndVideoResumePosition() {
        val tempDir = Files.createTempDirectory("cloudtune-ds-aba-vid").toFile()
        val ctx: android.content.Context = org.robolectric.RuntimeEnvironment.getApplication()
        val audioExo = androidx.media3.exoplayer.ExoPlayer.Builder(
            ctx,
            com.gosu.cloudtune.media.CloudTuneRenderersFactory(ctx)
        ).build()
        try {
            // 1) CloudTuneCacheDataSource.open() interleaved with revokeSource(): instant wakeup & no resurrection
            val probeEntered = java.util.concurrent.CountDownLatch(1)
            val probeUnblock = java.util.concurrent.CountDownLatch(1)
            val limiter = GlobalTransferLimiter(urgentPermits = 1, sharedPermits = 3)
            val slowProbeServer = LocalStreamServer(
                limiter = limiter,
                opener = { _, _ ->
                    probeEntered.countDown()
                    probeUnblock.await(15L, java.util.concurrent.TimeUnit.SECONDS)
                    throw java.io.IOException("aborted probe")
                }
            )
            val rt = com.gosu.cloudtune.ui.CloudTuneAppRuntime(
                accountStore = com.gosu.cloudtune.data.AccountStore(File(tempDir, "acct1")),
                credentialStore = null,
                limiter = limiter,
                enableLiveLoops = true
            )
            val acct = "interleave@example.invalid"
            val acctHash = Cloud189Protocol.accountBucketHash(acct)
            rt.isAuthenticated = true
            rt.accountName = acct
            rt.accountStorageKey = acct
            val cm = CacheManager(File(tempDir, "cm1"))
            val reg = StreamSourceRegistration(
                token = "tok-interleave",
                accountHash = acctHash,
                trackId = "trk-interleave",
                remoteUrl = "https://cdn.example.invalid/interleave.m4a",
                cacheDestination = cm.cacheFile("trk-interleave", "interleave.m4a"),
                expectedSize = 0L, // unknown size forces ensureMetadataProbedBlocking inside open()
                fileName = "interleave.m4a",
                cacheLimitBytes = 32L * 1024 * 1024,
                cacheThreads = 2
            )
            val uriStr = requireNotNull(rt.streamServer).registerInProcessSource(reg, cm)
            // Also verify directly on slowProbeServer lease + DataSource wakeup speed
            val slowUri = slowProbeServer.registerInProcessSource(reg, cm)
            val customRt = object {
                val lease = slowProbeServer.acquireInProcessLease(acctHash, reg.token)
            }
            assertNotNull(customRt.lease)
            customRt.lease!!.close()

            // Test real CloudTuneCacheDataSource against slow upstream socket blocked in headers
            val blockedUpstream = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
            val acceptedLatch = java.util.concurrent.CountDownLatch(1)
            val holdSocketRef = java.util.concurrent.atomic.AtomicReference<java.net.Socket?>()
            val upstreamAcceptor = Thread {
                val s = runCatching { blockedUpstream.accept() }.getOrNull()
                holdSocketRef.set(s)
                acceptedLatch.countDown()
                runCatching { Thread.sleep(15_000L) }
                runCatching { s?.close() }
            }.apply { isDaemon = true; start() }

            val liveReg = StreamSourceRegistration(
                token = "tok-live-revoke",
                accountHash = acctHash,
                trackId = "trk-live-revoke",
                remoteUrl = "http://127.0.0.1:${blockedUpstream.localPort}/hang.m4a",
                cacheDestination = cm.cacheFile("trk-live-revoke", "hang.m4a"),
                expectedSize = 0L,
                fileName = "hang.m4a",
                cacheLimitBytes = 32L * 1024 * 1024,
                cacheThreads = 2
            )
            val liveUri = android.net.Uri.parse(rt.streamServer.registerInProcessSource(liveReg, cm))
            val ds = com.gosu.cloudtune.media.CloudTuneCacheDataSource(rt)
            val openErrorRef = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val openDone = java.util.concurrent.CountDownLatch(1)
            val openThread = Thread {
                try {
                    ds.open(androidx.media3.datasource.DataSpec.Builder().setUri(liveUri).setPosition(0L).build())
                } catch (t: Throwable) {
                    openErrorRef.set(t)
                } finally {
                    ds.close()
                    openDone.countDown()
                }
            }.apply { isDaemon = true; start() }

            assertTrue("Expected blocked upstream accept", acceptedLatch.await(15L, java.util.concurrent.TimeUnit.SECONDS))
            val tRevokeStart = System.nanoTime()
            rt.streamServer.revokeSource(liveReg.token)
            assertTrue("open() must wake immediately on revokeSource without 25s socket timeout", openDone.await(3000L, java.util.concurrent.TimeUnit.MILLISECONDS))
            val elapsedMs = (System.nanoTime() - tRevokeStart) / 1_000_000L
            assertTrue("Expected fast wakeup (< 3000ms), got ${elapsedMs}ms", elapsedMs < 3000L)
            assertNotNull("Expected IOException from revoked open()", openErrorRef.get())
            assertNull("Revoked token must not acquire new lease", rt.acquireInProcessStreamLease(acctHash, liveReg.token))
            runCatching { holdSocketRef.get()?.close() }
            runCatching { blockedUpstream.close() }
            upstreamAcceptor.interrupt()
            openThread.join(2000L)
            probeUnblock.countDown()
            slowProbeServer.close()
            assertTrue(uriStr.startsWith("cloudtune://stream/"))
            assertTrue(slowUri.startsWith("cloudtune://stream/"))

            // 2) A -> B -> A late Player.Listener callback isolation + Music -> openVideoInApp -> closeVideoPlayer -> resume at paused position
            val numSamples = 48_000 * 10 // 10.0 seconds at 48 kHz
            val wavBytes = build16BitWavBytes(
                Array(2) { IntArray(numSamples) { idx -> (kotlin.math.sin(idx * 0.05) * 16_000).toInt() } },
                numSamples,
                48_000
            )
            val mediaUpstream = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
            val mediaServerThread = Thread {
                while (!mediaUpstream.isClosed) {
                    val c = runCatching { mediaUpstream.accept() }.getOrNull() ?: break
                    Thread {
                        runCatching {
                            c.use { sock ->
                                val rdr = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                                var rng: String? = null
                                while (true) {
                                    val line = rdr.readLine() ?: return@use
                                    if (line.isEmpty()) break
                                    if (line.lowercase(java.util.Locale.US).startsWith("range:")) rng = line.substringAfter(':').trim()
                                }
                                val parsed = RangeHeaderValidator.parseRequestRange(rng)
                                val resolved = parsed?.resolve(wavBytes.size.toLong()) ?: (0L to (wavBytes.size - 1).toLong())
                                val slice = wavBytes.copyOfRange(resolved.first.toInt(), resolved.second.toInt() + 1)
                                val hdr = "HTTP/1.1 206 Partial Content\r\nAccept-Ranges: bytes\r\n" +
                                    "Content-Range: bytes ${resolved.first}-${resolved.second}/${wavBytes.size}\r\n" +
                                    "Content-Length: ${slice.size}\r\nConnection: close\r\n\r\n"
                                sock.getOutputStream().write(hdr.toByteArray(Charsets.ISO_8859_1))
                                sock.getOutputStream().write(slice)
                                sock.getOutputStream().flush()
                            }
                        }
                    }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }

            val transport = ScriptedHttpTransport { url, _, _, _, _ ->
                when {
                    url.contains("getSessionForPC.action") ->
                        CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"aba@example.invalid","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray())
                    url.contains("getFileDownloadUrl.action") ->
                        CloudHttpResponse(200, emptyMap(), """{"res_code":0,"fileDownloadUrl":"http://127.0.0.1:${mediaUpstream.localPort}/song.wav"}""".toByteArray())
                    else -> CloudHttpResponse(404, emptyMap(), ByteArray(0))
                }
            }
            val abaRt = com.gosu.cloudtune.ui.CloudTuneAppRuntime(
                cloudClient = Cloud189Client(transport),
                accountStore = com.gosu.cloudtune.data.AccountStore(File(tempDir, "acct2")),
                credentialStore = null,
                enableLiveLoops = true,
                dispatcher = kotlinx.coroutines.Dispatchers.Main.immediate,
                ioDispatcher = kotlinx.coroutines.Dispatchers.IO
            )
            kotlinx.coroutines.runBlocking {
                abaRt.cloudClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=aba")
                abaRt.activateAccount("aba@example.invalid", "aba@example.invalid")
            }
            val capturedListeners = java.util.concurrent.CopyOnWriteArrayList<androidx.media3.common.Player.Listener>()
            val forwardingPlayer = object : androidx.media3.common.ForwardingPlayer(audioExo) {
                private var overrideCurrentItem: androidx.media3.common.MediaItem? = null
                private var overrideError: androidx.media3.common.PlaybackException? = null
                private var overrideState: Int? = null
                fun withSimulatedStaleItem(stale: androidx.media3.common.MediaItem, block: () -> Unit) {
                    overrideCurrentItem = stale
                    try {
                        block()
                    } finally {
                        overrideCurrentItem = null
                    }
                }
                fun withSimulatedOptimisticControllerState(
                    item: androidx.media3.common.MediaItem,
                    err: androidx.media3.common.PlaybackException?,
                    state: Int,
                    block: () -> Unit
                ) {
                    overrideCurrentItem = item
                    overrideError = err
                    overrideState = state
                    try {
                        block()
                    } finally {
                        overrideCurrentItem = null
                        overrideError = null
                        overrideState = null
                    }
                }
                override fun getCurrentMediaItem(): androidx.media3.common.MediaItem? =
                    overrideCurrentItem ?: super.getCurrentMediaItem()
                override fun getPlayerError(): androidx.media3.common.PlaybackException? =
                    overrideError ?: super.getPlayerError()
                override fun getPlaybackState(): Int =
                    overrideState ?: super.getPlaybackState()
                override fun addListener(listener: androidx.media3.common.Player.Listener) {
                    capturedListeners.add(listener)
                    super.addListener(listener)
                }
            }
            abaRt.attachAudioPlayer(forwardingPlayer)

            val trackA = TrackSummary("song-A", "SongA.wav", "Music", wavBytes.size.toLong())
            val trackB = TrackSummary("song-B", "SongB.wav", "Music", wavBytes.size.toLong())
            abaRt.tracks = listOf(trackA, trackB)
            abaRt.shuffle = false

            // Play A (gen 1), capture its MediaItem, then switch -> B -> A (gen 3)
            abaRt.playTrack(trackA, modeOverride = PlaybackMode.DOWNLOAD_FIRST)
            val waitGen1 = System.nanoTime() + 15_000_000_000L
            while (audioExo.currentMediaItem == null && System.nanoTime() < waitGen1) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            val staleGen1Item = requireNotNull(audioExo.currentMediaItem) {
                "Expected MediaItem on audioExo; status=${abaRt.statusMessage}, lastUrl=${abaRt.lastPreparedPlaybackUrl}, loading=${abaRt.loadingTrackId}"
            }
            val gen1Val = staleGen1Item.mediaMetadata.extras?.getInt(com.gosu.cloudtune.ui.CloudTuneAppRuntime.EXTRA_PLAYBACK_GENERATION, -1) ?: -1
            assertTrue(gen1Val > 0)

            abaRt.playTrack(trackB, modeOverride = PlaybackMode.DOWNLOAD_FIRST)
            abaRt.playTrack(trackA, modeOverride = PlaybackMode.DOWNLOAD_FIRST)
            val waitGen3 = System.nanoTime() + 15_000_000_000L
            while (
                (audioExo.currentMediaItem == null ||
                    audioExo.currentMediaItem?.mediaMetadata?.extras?.getInt(com.gosu.cloudtune.ui.CloudTuneAppRuntime.EXTRA_PLAYBACK_GENERATION, -1) == gen1Val ||
                    audioExo.playbackState != androidx.media3.common.Player.STATE_READY) &&
                System.nanoTime() < waitGen3
            ) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            val gen3Item = requireNotNull(audioExo.currentMediaItem)
            val gen3Val = gen3Item.mediaMetadata.extras?.getInt(com.gosu.cloudtune.ui.CloudTuneAppRuntime.EXTRA_PLAYBACK_GENERATION, -1) ?: -1
            assertTrue("Expected strictly newer generation for second play of A ($gen3Val > $gen1Val)", gen3Val > gen1Val)

            // Fire late onPlayerError(4005) & STATE_ENDED carrying staleGen1Item -> MUST NOT affect active A (gen 3)!
            val statusBeforeStale = abaRt.statusMessage
            forwardingPlayer.withSimulatedStaleItem(staleGen1Item) {
                for (l in capturedListeners) {
                    l.onPlayerError(
                        androidx.media3.common.PlaybackException(
                            "stale unsupported",
                            null,
                            androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                        )
                    )
                    l.onPlaybackStateChanged(androidx.media3.common.Player.STATE_ENDED)
                }
            }
            assertEquals("Stale A(gen1) event must not switch track", "song-A", abaRt.currentTrackId)
            assertEquals("Stale A(gen1) error must not corrupt status", statusBeforeStale, abaRt.statusMessage)
            assertTrue("Active A(gen3) must stay playing", abaRt.isPlaying)

            // 2b) Delayed async IPC onPlayerError / STATE_ENDED from A(gen 1) arriving AFTER MediaController.currentMediaItem
            //     has ALREADY optimistically moved to A(gen 3) (withPlaybackService rawPlayer origin recorder bound):
            val rawPlayerListeners = java.util.concurrent.CopyOnWriteArrayList<androidx.media3.common.Player.Listener>()
            val mockRawServicePlayer = object : androidx.media3.common.ForwardingPlayer(audioExo) {
                var rawCurrentItem: androidx.media3.common.MediaItem? = staleGen1Item
                override fun getCurrentMediaItem(): androidx.media3.common.MediaItem? = rawCurrentItem
                override fun addListener(listener: androidx.media3.common.Player.Listener) {
                    rawPlayerListeners.add(listener)
                }
                override fun removeListener(listener: androidx.media3.common.Player.Listener) {
                    rawPlayerListeners.remove(listener)
                }
            }
            abaRt.bindRawServicePlayer(mockRawServicePlayer)
            try {
                val delayedGen1Err = androidx.media3.common.PlaybackException(
                    "delayed ipc gen1 error",
                    null,
                    androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                )
                // Synchronously record A(gen 1) origin on PlaybackService's rawPlayer, AND even if a second rawPlayer error
                // fires on B(gen 2) before IPC delivers delayedGen1Err, delayedGen1Err must still map to gen 1 without mutating Bundle.EMPTY!
                val otherTrackItem = androidx.media3.common.MediaItem.Builder()
                    .setMediaId("song-B")
                    .setMediaMetadata(
                        androidx.media3.common.MediaMetadata.Builder()
                            .setExtras(android.os.Bundle().apply { putInt(com.gosu.cloudtune.ui.CloudTuneAppRuntime.EXTRA_PLAYBACK_GENERATION, gen1Val + 1) })
                            .build()
                    )
                    .build()
                val secondRawErr = androidx.media3.common.PlaybackException(
                    "later gen2 error",
                    null,
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                )
                mockRawServicePlayer.rawCurrentItem = staleGen1Item
                for (rl in rawPlayerListeners) {
                    rl.onPlayerError(delayedGen1Err)
                    rl.onPlaybackStateChanged(androidx.media3.common.Player.STATE_ENDED)
                }
                mockRawServicePlayer.rawCurrentItem = otherTrackItem
                for (rl in rawPlayerListeners) {
                    rl.onPlayerError(secondRawErr)
                }
                assertTrue("Bundle.EMPTY must never be mutated", android.os.Bundle.EMPTY.isEmpty)
                // Deliver async IPC to controller listener AFTER controller.currentMediaItem already moved to gen3Item!
                forwardingPlayer.withSimulatedOptimisticControllerState(
                    item = gen3Item,
                    err = delayedGen1Err,
                    state = androidx.media3.common.Player.STATE_ENDED
                ) {
                    for (l in capturedListeners) {
                        l.onPlayerError(delayedGen1Err)
                        l.onPlaybackStateChanged(androidx.media3.common.Player.STATE_ENDED)
                    }
                }
                assertEquals("Delayed IPC A(gen1) ENDED must NOT skip active A(gen3)", "song-A", abaRt.currentTrackId)
                assertEquals("Delayed IPC A(gen1) error must NOT overwrite status of A(gen3)", statusBeforeStale, abaRt.statusMessage)
                assertTrue("Active A(gen3) must remain playing", abaRt.isPlaying)
            } finally {
                abaRt.unbindRawServicePlayer(mockRawServicePlayer)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            }

            // 3) Music playing at ~1.25s -> openVideoInApp -> closeVideoPlayer -> togglePlayback resumes from paused position
            val videoClip = TrackSummary("vid-resume", "Clip.mp4", "Videos", wavBytes.size.toLong())
            abaRt.seekTo(1.25)
            abaRt.openVideoInApp(videoClip)
            val waitVid = System.nanoTime() + 15_000_000_000L
            while (
                (abaRt.activeVideoUrl == null ||
                    audioExo.playWhenReady ||
                    audioExo.isPlaying ||
                    audioExo.playbackState != androidx.media3.common.Player.STATE_READY) &&
                System.nanoTime() < waitVid
            ) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            val pauseSettled = java.util.concurrent.CountDownLatch(1)
            android.os.Handler(audioExo.playbackLooper).post { pauseSettled.countDown() }
            assertTrue(
                "ExoPlayer playback thread must settle after openVideoInApp pause()",
                pauseSettled.await(15L, java.util.concurrent.TimeUnit.SECONDS)
            )
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertNotNull("In-app video URL must be prepared", abaRt.activeVideoUrl)
            assertFalse("Audio must pause when in-app video opens", abaRt.isPlaying)
            assertFalse("ExoPlayer must stay paused while in-app video is open", audioExo.isPlaying)
            assertEquals("Audio ExoPlayer must finish seek in STATE_READY while paused", androidx.media3.common.Player.STATE_READY, audioExo.playbackState)
            assertEquals("Audio MediaItem must stay loaded while video plays", 1, audioExo.mediaItemCount)
            val pausedPositionMs = audioExo.currentPosition
            assertTrue(
                "Paused audio position must stay in 1200..1900ms without resetting to 0 (got ${pausedPositionMs}ms)",
                pausedPositionMs in 1200L..1900L
            )
            Thread.sleep(30L)
            val holdSettled = java.util.concurrent.CountDownLatch(1)
            android.os.Handler(audioExo.playbackLooper).post { holdSettled.countDown() }
            assertTrue(holdSettled.await(15L, java.util.concurrent.TimeUnit.SECONDS))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(
                "Paused audio position must remain unchanged while in-app video is open",
                pausedPositionMs,
                audioExo.currentPosition
            )

            abaRt.closeVideoPlayer()
            assertNull(abaRt.activeVideoUrl)
            abaRt.togglePlayback()
            val waitResume = System.nanoTime() + 15_000_000_000L
            while (
                (!audioExo.isPlaying || audioExo.playbackState != androidx.media3.common.Player.STATE_READY) &&
                System.nanoTime() < waitResume
            ) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            val resumeSettled = java.util.concurrent.CountDownLatch(1)
            android.os.Handler(audioExo.playbackLooper).post { resumeSettled.countDown() }
            assertTrue(
                "ExoPlayer playback thread must settle after togglePlayback resume",
                resumeSettled.await(15L, java.util.concurrent.TimeUnit.SECONDS)
            )
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue("Audio runtime must resume after closing video", abaRt.isPlaying)
            assertTrue("Audio ExoPlayer must resume playing after closing video", audioExo.isPlaying)
            assertTrue(
                "Resumed audio must keep position >= pausedPositionMs ($pausedPositionMs), got ${audioExo.currentPosition}",
                audioExo.currentPosition >= pausedPositionMs
            )

            // 4) togglePlayback when mediaItemCount == 0 must not prematurely set isPlaying = true before async prep completes,
            //    and rapid openVideoInApp(vid1) -> openVideoInApp(vid2) immediately revokes vid1's stream token
            val vidClip2 = TrackSummary("vid-2", "Clip2.mp4", "Videos", wavBytes.size.toLong())
            abaRt.openVideoInApp(videoClip)
            val waitVid1Again = System.nanoTime() + 15_000_000_000L
            while (abaRt.activeVideoUrl == null && System.nanoTime() < waitVid1Again) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            val firstVidUri = android.net.Uri.parse(requireNotNull(abaRt.activeVideoUrl))
            val firstVidAcctHash = firstVidUri.pathSegments[0]
            val firstVidTok = firstVidUri.pathSegments[1]
            assertNotNull(abaRt.acquireInProcessStreamLease(firstVidAcctHash, firstVidTok)?.also { it.close() })
            abaRt.openVideoInApp(vidClip2)
            assertNull(
                "Switching to second in-app video must immediately revoke first video stream token",
                abaRt.acquireInProcessStreamLease(firstVidAcctHash, firstVidTok)
            )
            abaRt.closeVideoPlayer()

            audioExo.stop()
            audioExo.clearMediaItems()
            val trackUnprepared = TrackSummary("song-unprep", "Unprep.wav", "Music", wavBytes.size.toLong())
            abaRt.activeTrack = trackUnprepared
            abaRt.currentTrackId = trackUnprepared.id
            abaRt.isPlaying = false
            abaRt.togglePlayback()
            assertFalse("togglePlayback on empty mediaItemCount must stay isPlaying=false until async preparation finishes", abaRt.isPlaying)

            abaRt.streamServer?.close()
            abaRt.scope.cancel()
            rt.streamServer.close()
            rt.scope.cancel()
            runCatching { mediaUpstream.close() }
            mediaServerThread.join(1000L)
        } finally {
            audioExo.release()
            tempDir.deleteRecursively()
        }
    }
}
