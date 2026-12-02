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
    private fun makeSolidPng(width: Int, height: Int, argb: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(argb)
        val out = ByteArrayOutputStream()
        assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
        bmp.recycle()
        return out.toByteArray()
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

    @Test
    fun verifyNetworkMonitorRealCallbacksAndMonotonicEpochAdvance() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val shadowCm = org.robolectric.Shadows.shadowOf(cm)

        val net1 = org.robolectric.shadows.ShadowNetwork.newInstance(1001)
        val net2 = org.robolectric.shadows.ShadowNetwork.newInstance(2002)
        val net3 = org.robolectric.shadows.ShadowNetwork.newInstance(3003)

        val wifiCaps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().apply {
            org.robolectric.Shadows.shadowOf(this).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            org.robolectric.Shadows.shadowOf(this).addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        }
        val vpnCaps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().apply {
            org.robolectric.Shadows.shadowOf(this).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            org.robolectric.Shadows.shadowOf(this).addTransportType(android.net.NetworkCapabilities.TRANSPORT_VPN)
        }
        val cellCaps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().apply {
            org.robolectric.Shadows.shadowOf(this).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            org.robolectric.Shadows.shadowOf(this).addTransportType(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
        }

        // Cold-start with activeNetwork != null and caps == null -> NO spurious epoch bump when initial callbacks arrive!
        shadowCm.setDefaultNetworkActive(true)
        shadowCm.setNetworkCapabilities(net1, null)
        // Use reflection/Robolectric shadow activeNetwork if available; drive real registered NetworkCallback directly!
        val monitor = CloudTuneNetworkMonitor(ctx)
        val events = Collections.synchronizedList(mutableListOf<Pair<CloudTuneNetworkMonitor.Snapshot, Boolean>>())
        monitor.addListener { snap, adv -> events += (snap to adv) }
        monitor.start()
        try {
            val cb = requireNotNull(monitor.registeredCallbackForTest) { "Expected registered NetworkCallback" }
            val epochAfterStart = monitor.networkEpoch
            val httpEpochBefore = CloudTuneHttp.currentNetworkEpoch

            // 1) Initial onAvailable(net1) + onCapabilitiesChanged(net1, wifiCaps)
            cb.onAvailable(net1)
            cb.onCapabilitiesChanged(net1, wifiCaps)
            val epochAfterWifi = monitor.networkEpoch
            assertTrue("Online state after Wi-Fi capabilities", monitor.isOnline)
            assertEquals("wifi", monitor.snapshot.transportKey)

            // 2) Same-handle VPN onCapabilitiesChanged(net1, vpnCaps) MUST NOT bump networkEpoch!
            cb.onCapabilitiesChanged(net1, vpnCaps)
            assertEquals(
                "Same-handle VPN capability change MUST NOT advance networkEpoch",
                epochAfterWifi,
                monitor.networkEpoch
            )
            assertEquals("vpn", monitor.snapshot.transportKey)

            // 3) Genuine Wi-Fi (net1) -> 5G (net2) switch advances epoch ONCE and advances CloudTuneHttp monotonically
            cb.onAvailable(net2)
            assertEquals("Interface handoff net1->net2 must advance epoch by 1", epochAfterWifi + 1L, monitor.networkEpoch)
            assertTrue(
                "CloudTuneHttp monotonic epoch must advance on handoff",
                CloudTuneHttp.currentNetworkEpoch > httpEpochBefore
            )
            cb.onCapabilitiesChanged(net2, cellCaps)
            assertEquals("Classifying new handle net2 transport must not double-bump epoch", epochAfterWifi + 1L, monitor.networkEpoch)
            assertEquals("cellular", monitor.snapshot.transportKey)

            // 4) Stale onLost(net1) after switching to net2 MUST be ignored (stays online on net2!)
            cb.onLost(net1)
            assertTrue("Stale onLost(net1) after switching to net2 must NOT mark offline", monitor.isOnline)
            assertEquals("cellular", monitor.snapshot.transportKey)
            assertEquals(epochAfterWifi + 1L, monitor.networkEpoch)

            // 5) Genuine onLost(net2) marks offline, then onAvailable(net3) reconnects and advances epoch
            cb.onLost(net2)
            assertFalse("Losing active handle net2 must mark offline", monitor.isOnline)
            assertEquals("offline", monitor.snapshot.transportKey)
            val httpEpochBeforeReconnect = CloudTuneHttp.currentNetworkEpoch
            cb.onAvailable(net3)
            assertTrue("Reconnect on net3 must mark online", monitor.isOnline)
            assertEquals(epochAfterWifi + 2L, monitor.networkEpoch)
            assertTrue(CloudTuneHttp.currentNetworkEpoch > httpEpochBeforeReconnect)

            // 6) Post-stop() late callbacks MUST be ignored completely!
            val epochBeforeStop = monitor.networkEpoch
            val httpEpochBeforeStop = CloudTuneHttp.currentNetworkEpoch
            val eventsBeforeStop = events.size
            monitor.stop()
            cb.onLost(net3)
            cb.onAvailable(net1)
            cb.onCapabilitiesChanged(net1, wifiCaps)
            assertEquals("Post-stop late callbacks must not bump monitor epoch", epochBeforeStop, monitor.networkEpoch)
            assertEquals("Post-stop late callbacks must not bump CloudTuneHttp epoch", httpEpochBeforeStop, CloudTuneHttp.currentNetworkEpoch)
            assertEquals("Post-stop late callbacks must not notify listeners", eventsBeforeStop, events.size)
            assertTrue("Start epoch baseline sanity", epochAfterStart >= 1L)
        } finally {
            monitor.stop()
        }

        // 7) Second independent monitor still monotonically advances CloudTuneHttp.currentNetworkEpoch
        val beforeSecond = CloudTuneHttp.currentNetworkEpoch
        val monitor2 = CloudTuneNetworkMonitor(null)
        monitor2.simulateNetworkTransitionForTest(online = true, transportKey = "wifi", networkHandle = 1L)
        monitor2.simulateNetworkTransitionForTest(online = true, transportKey = "cellular", networkHandle = 2L)
        assertTrue(
            "CloudTuneHttp.advanceNetworkEpoch() must be globally monotonic across monitors",
            CloudTuneHttp.currentNetworkEpoch > beforeSecond
        )
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test
    fun verifyLoadErrorPolicyAndPlaybackRecoveryP1P2P3P4Invariants() = kotlinx.coroutines.runBlocking {
        // === 1) CloudTuneLoadErrorHandlingPolicy fail-fast & MAX_LOAD_RETRIES == 1 ===
        val policy = com.gosu.cloudtune.media.CloudTuneLoadErrorHandlingPolicy()
        assertEquals(1, policy.getMinimumLoadableRetryCount(androidx.media3.common.C.DATA_TYPE_MEDIA))
        val streamUri = android.net.Uri.parse("cloudtune://stream/h/t/a.flac")
        @Suppress("DEPRECATION")
        val dummyLoadEvent = androidx.media3.exoplayer.source.LoadEventInfo(
            1L,
            androidx.media3.datasource.DataSpec(streamUri),
            streamUri,
            emptyMap(),
            0L,
            0L,
            0L
        )
        val dummyMediaLoad = androidx.media3.exoplayer.source.MediaLoadData(androidx.media3.common.C.DATA_TYPE_MEDIA)
        fun retryDelay(err: java.io.IOException, count: Int = 1): Long =
            policy.getRetryDelayMsFor(
                androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(dummyLoadEvent, dummyMediaLoad, err, count)
            )

        assertEquals(
            androidx.media3.common.C.TIME_UNSET,
            retryDelay(androidx.media3.exoplayer.upstream.Loader.UnexpectedLoaderException(RuntimeException("boom")))
        )
        assertEquals(
            androidx.media3.common.C.TIME_UNSET,
            retryDelay(
                androidx.media3.datasource.HttpDataSource.CleartextNotPermittedException(
                    java.io.IOException("cleartext"),
                    androidx.media3.datasource.DataSpec(android.net.Uri.parse("http://cdn.example.invalid/a.flac"))
                )
            )
        )
        assertEquals(
            androidx.media3.common.C.TIME_UNSET,
            retryDelay(java.io.IOException("wrapped", java.net.UnknownServiceException("CLEARTEXT not permitted")))
        )
        assertEquals(
            androidx.media3.common.C.TIME_UNSET,
            retryDelay(java.io.FileNotFoundException("missing"))
        )
        assertEquals(
            androidx.media3.common.C.TIME_UNSET,
            retryDelay(androidx.media3.common.ParserException.createForMalformedContainer("bad", null))
        )
        assertEquals(
            androidx.media3.common.C.TIME_UNSET,
            retryDelay(java.io.IOException("wrapped", CloudTuneException("expired", isSessionExpired = true)))
        )
        assertEquals(
            androidx.media3.common.C.TIME_UNSET,
            retryDelay(java.io.IOException("wrapped", CloudTuneException("forbidden", httpStatusCode = 403)))
        )
        assertTrue("First transient IO error may retry once", retryDelay(java.io.IOException("transient reset"), count = 1) != androidx.media3.common.C.TIME_UNSET)
        assertEquals("Second transient IO error exceeds MAX_LOAD_RETRIES=1", androidx.media3.common.C.TIME_UNSET, retryDelay(java.io.IOException("transient reset"), count = 2))

        val tempDir = Files.createTempDirectory("cloudtune-p1-p4").toFile()
        try {
            val ctx = org.robolectric.RuntimeEnvironment.getApplication()
            val urlFetchCount = AtomicInteger(0)
            val transport = ScriptedHttpTransport { url, _, _, _, _ ->
                when {
                    url.contains("getSessionForPC.action") ->
                        CloudHttpResponse(200, emptyMap(), """{"res_code":0,"loginName":"p14@example.invalid","sessionKey":"sk","sessionSecret":"ss"}""".toByteArray())
                    url.contains("getFileDownloadUrl.action") -> {
                        val n = urlFetchCount.incrementAndGet()
                        CloudHttpResponse(
                            200,
                            emptyMap(),
                            """{"res_code":0,"fileDownloadUrl":"https://cdn$n.example.invalid/song.flac?expires=2100000000"}""".toByteArray()
                        )
                    }
                    else -> CloudHttpResponse(200, emptyMap(), "{}".toByteArray())
                }
            }
            val cloudClient = Cloud189Client(transport)
            cloudClient.exchangeRedirectForSessionWithEpoch("https://m.cloud.189.cn/cb?paras=p14")

            val rt = com.gosu.cloudtune.ui.CloudTuneAppRuntime(
                appContext = ctx,
                cloudClient = cloudClient,
                accountStore = com.gosu.cloudtune.data.AccountStore(tempDir),
                credentialStore = null,
                enableLiveLoops = true,
                dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
                ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
            )
            rt.retryBaseDelayMs = 10L
            rt.allowIndefiniteOnlineBackoff = false
            rt.activateAccount("p14@example.invalid", "P14 User")

            val baseExo = androidx.media3.exoplayer.ExoPlayer.Builder(ctx).build()
            val controllerListeners = java.util.concurrent.CopyOnWriteArrayList<androidx.media3.common.Player.Listener>()
            val rawListeners = java.util.concurrent.CopyOnWriteArrayList<androidx.media3.common.Player.Listener>()
            var fakeItem: androidx.media3.common.MediaItem? = null
            var fakeError: androidx.media3.common.PlaybackException? = null
            var fakeIsPlaying = false
            var fakeState = androidx.media3.common.Player.STATE_IDLE
            var fakePosMs = 1000L
            val replacedItems = Collections.synchronizedList(mutableListOf<androidx.media3.common.MediaItem>())

            val fakeController = object : androidx.media3.common.ForwardingPlayer(baseExo) {
                override fun setMediaItem(mediaItem: androidx.media3.common.MediaItem) { fakeItem = mediaItem }
                override fun setMediaItem(mediaItem: androidx.media3.common.MediaItem, startPositionMs: Long) { fakeItem = mediaItem }
                override fun prepare() {}
                override fun play() {}
                override fun pause() { fakeIsPlaying = false }
                override fun getCurrentMediaItem(): androidx.media3.common.MediaItem? = fakeItem
                override fun getCurrentMediaItemIndex(): Int = if (fakeItem != null) 0 else -1
                override fun getMediaItemCount(): Int = if (fakeItem != null) 1 else 0
                override fun getPlayerError(): androidx.media3.common.PlaybackException? = fakeError
                override fun isPlaying(): Boolean = fakeIsPlaying
                override fun getPlaybackState(): Int = fakeState
                override fun getCurrentPosition(): Long = fakePosMs
                override fun replaceMediaItem(index: Int, mediaItem: androidx.media3.common.MediaItem) {
                    fakeItem = mediaItem
                    replacedItems += mediaItem
                }
                override fun addListener(listener: androidx.media3.common.Player.Listener) { controllerListeners += listener }
                override fun removeListener(listener: androidx.media3.common.Player.Listener) { controllerListeners -= listener }
            }

            val bgThread = android.os.HandlerThread("fake-raw-player-looper").apply { start() }
            var rawCurrentItem: androidx.media3.common.MediaItem? = null
            val rawReplacedItems = Collections.synchronizedList(mutableListOf<androidx.media3.common.MediaItem>())
            val fakeRawPlayer = object : androidx.media3.common.ForwardingPlayer(baseExo) {
                override fun getApplicationLooper(): android.os.Looper = bgThread.looper
                override fun getCurrentMediaItem(): androidx.media3.common.MediaItem? = rawCurrentItem
                override fun getCurrentMediaItemIndex(): Int = if (rawCurrentItem != null) 0 else -1
                override fun getMediaItemCount(): Int = if (rawCurrentItem != null) 1 else 0
                override fun replaceMediaItem(index: Int, mediaItem: androidx.media3.common.MediaItem) {
                    rawCurrentItem = mediaItem
                    rawReplacedItems += mediaItem
                }
                override fun addListener(listener: androidx.media3.common.Player.Listener) { rawListeners += listener }
                override fun removeListener(listener: androidx.media3.common.Player.Listener) { rawListeners -= listener }
            }

            try {
                rt.attachAudioPlayer(fakeController)
                rt.bindRawServicePlayer(fakeRawPlayer)

                // === P3 (startControllerPlayback): attached controller must NOT prematurely set isPlaying=true ===
                val track = TrackSummary("trk-p14", "TestSong.flac", "Music", 4_000_000L)
                rt.playTrack(track, modeOverride = PlaybackMode.STREAM_CACHE)
                assertFalse("Real attached controller must NOT prematurely set isPlaying=true before onIsPlayingChanged(true)", rt.isPlaying)
                assertEquals(PlaybackRecoveryState.RECOVERING_POSITION, rt.recoveryState)
                assertEquals(1, urlFetchCount.get())

                // === P1: ExoPlaybackException("Source error") wrapping CloudTuneException(isSessionExpired=true) triggers re-login ===
                CloudTuneDiagLog.clear()
                rawCurrentItem = fakeItem
                val rawAuthExoErr = androidx.media3.exoplayer.ExoPlaybackException.createForSource(
                    java.io.IOException("probe failed", CloudTuneException("session gone", isSessionExpired = true)),
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                )
                assertEquals("Source error", rawAuthExoErr.message)
                // Simulate PlaybackService rawPlayer seeing full cause while MediaController IPC receives stripped cause=null!
                rawListeners.forEach { it.onPlayerError(rawAuthExoErr) }
                val strippedIpcErr = object : androidx.media3.common.PlaybackException(
                    rawAuthExoErr.message,
                    null,
                    rawAuthExoErr.errorCode,
                    android.os.Bundle.EMPTY,
                    rawAuthExoErr.timestampMs
                ) {}
                fakeError = strippedIpcErr
                controllerListeners.forEach { it.onPlayerError(strippedIpcErr) }
                assertEquals(PlaybackRecoveryState.FAILED_PERMANENT, rt.recoveryState)
                assertEquals("天翼云盘登录会话已失效，请重新登录", rt.statusMessage)
                assertTrue(
                    "DiagLog must record SESSION_EXPIRED playback event",
                    CloudTuneDiagLog.snapshot().any { it.stage == "playback" && it.reasonCode == "SESSION_EXPIRED" }
                )

                // === P1 + P3: HTTP 403 cause & CLEARTEXT error fail fast immediately with diagnostic banner ===
                rt.playTrack(track, modeOverride = PlaybackMode.STREAM_CACHE)
                rawCurrentItem = fakeItem
                val raw403ExoErr = androidx.media3.exoplayer.ExoPlaybackException.createForSource(
                    java.io.IOException("forbidden", CloudTuneException("HTTP 403", httpStatusCode = 403)),
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                )
                rawListeners.forEach { it.onPlayerError(raw403ExoErr) }
                fakeError = raw403ExoErr
                controllerListeners.forEach { it.onPlayerError(raw403ExoErr) }
                assertEquals(PlaybackRecoveryState.FAILED_PERMANENT, rt.recoveryState)
                assertTrue("Banner must expose [HTTP 403], got=${rt.statusMessage}", rt.statusMessage.orEmpty().contains("[HTTP 403]"))

                rt.playTrack(track, modeOverride = PlaybackMode.STREAM_CACHE)
                rawCurrentItem = fakeItem
                val cleartextErr = androidx.media3.common.PlaybackException(
                    "Source error",
                    null,
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED
                )
                rawListeners.forEach { it.onPlayerError(cleartextErr) }
                fakeError = cleartextErr
                controllerListeners.forEach { it.onPlayerError(cleartextErr) }
                assertEquals(PlaybackRecoveryState.FAILED_PERMANENT, rt.recoveryState)
                assertTrue("Banner must expose [CLEARTEXT], got=${rt.statusMessage}", rt.statusMessage.orEmpty().contains("[CLEARTEXT]"))

                // === P2: Recovery retry refreshes CDN URL + extractor reopen preserves refreshed URL on MediaCacheSession ===
                val beforeRetryFetches = urlFetchCount.get()
                rt.playTrack(track, modeOverride = PlaybackMode.STREAM_CACHE, isRecoveryRetry = true)
                assertEquals(
                    "Recovery retry MUST rotate/refresh download URL via refreshDownloadUrl",
                    beforeRetryFetches + 1,
                    urlFetchCount.get()
                )
                // Extractor reopen via obtainAndAttachSessionForLease MUST NOT overwrite a refreshed session remoteUrl
                val srv = requireNotNull(rt.streamServer)
                val acctHash = Cloud189Protocol.accountBucketHash("p14@example.invalid")
                val cm = CacheManager(File(tempDir, "p2-reopen-cache"))
                val tok = "p2-reopen-tok"
                val regInitial = StreamSourceRegistration(
                    token = tok,
                    accountHash = acctHash,
                    trackId = "trk-p2-reopen",
                    remoteUrl = "https://old-cdn.example.invalid/song.flac",
                    cacheDestination = cm.cacheFile("trk-p2-reopen", "song.flac"),
                    expectedSize = 4096L,
                    fileName = "song.flac",
                    cacheLimitBytes = 32L * 1024 * 1024
                )
                srv.registerInProcessSource(regInitial, cm)
                val leaseA = requireNotNull(srv.acquireInProcessLease(acctHash, tok))
                val sessA = leaseA.bindAndAttachSession(0L)
                // Simulate session URL refreshed to fresher URL (e.g. via registerSourceInternal or urlRefresher)
                sessA.updateRegistration(regInitial.copy(remoteUrl = "https://fresh-cdn.example.invalid/song.flac"), preserveRefreshedUrl = false)
                assertEquals("https://fresh-cdn.example.invalid/song.flac", sessA.currentRemoteUrl)
                leaseA.close()
                // Extractor reopens the SAME token (still carrying original regInitial with old-cdn URL!)
                val leaseB = requireNotNull(srv.acquireInProcessLease(acctHash, tok))
                val sessB = leaseB.bindAndAttachSession(512L)
                assertTrue(sessA === sessB)
                assertEquals(
                    "Extractor reopen MUST preserve refreshed session remoteUrl instead of reverting to stale registration URL",
                    "https://fresh-cdn.example.invalid/song.flac",
                    sessB.currentRemoteUrl
                )
                leaseB.close()

                // === P3: Bounded retry budget across repeated offline/online + transient STATE_READY ===
                rt.playTrack(track, modeOverride = PlaybackMode.STREAM_CACHE)
                // Simulate transient STATE_READY without playing progress -> MUST NOT reset recoveryAttempts!
                rt.handlePlaybackError(track, "transient socket", wasLoopback = true, explicitIsDecode = false)
                assertEquals(1, rt.currentRecoveryAttemptsForTest)
                fakeState = androidx.media3.common.Player.STATE_READY
                fakeIsPlaying = false
                controllerListeners.forEach { it.onPlaybackStateChanged(androidx.media3.common.Player.STATE_READY) }
                assertEquals("Transient STATE_READY must NOT reset recoveryAttempts", 1, rt.currentRecoveryAttemptsForTest)

                // Exhaust offline/online recovery reset budget (cap = 2 per userPlaySessionId) -> terminates in FAILED_PERMANENT
                for (cycle in 1..4) {
                    rt.networkMonitor.simulateNetworkTransitionForTest(online = false, transportKey = "offline", networkHandle = null)
                    rt.handlePlaybackError(track, "socket drop", wasLoopback = true, explicitIsDecode = false)
                    if (rt.recoveryState == PlaybackRecoveryState.FAILED_PERMANENT) break
                    rt.networkMonitor.simulateNetworkTransitionForTest(online = true, transportKey = "wifi", networkHandle = 100L + cycle)
                    kotlinx.coroutines.delay(30L)
                }
                assertEquals(
                    "Repeated offline/online flaps in same user play session MUST terminate in FAILED_PERMANENT after cap=2 resets",
                    PlaybackRecoveryState.FAILED_PERMANENT,
                    rt.recoveryState
                )

                // === Codex R5: Confirming 500ms+ sustained playback MUST clear recoveryAttempts but MUST NOT reset epochRecoveryResetsForSession cap ===
                rt.stablePlaybackConfirmWindowMs = 60L
                rt.playTrack(track, modeOverride = PlaybackMode.STREAM_CACHE)
                assertEquals(0, rt.currentRecoveryAttemptsForTest)
                for (cycle in 1..4) {
                    fakeIsPlaying = false
                    fakeState = androidx.media3.common.Player.STATE_IDLE
                    rt.networkMonitor.simulateNetworkTransitionForTest(online = false, transportKey = "offline", networkHandle = null)
                    rt.handlePlaybackError(
                        track = track,
                        message = "net drop $cycle",
                        wasLoopback = true,
                        explicitIsDecode = false
                    )
                    if (rt.recoveryState == PlaybackRecoveryState.FAILED_PERMANENT) break
                    rt.networkMonitor.simulateNetworkTransitionForTest(online = true, transportKey = "wifi", networkHandle = 200L + cycle)
                    kotlinx.coroutines.delay(30L)
                    // Simulate brief sustained playback confirmation (position advances +600ms while playing)
                    fakePosMs = 1000L * cycle
                    fakeState = androidx.media3.common.Player.STATE_READY
                    fakeIsPlaying = true
                    controllerListeners.forEach { it.onIsPlayingChanged(true) }
                    fakePosMs += 600L
                    kotlinx.coroutines.delay(90L)
                    assertEquals(0, rt.currentRecoveryAttemptsForTest)
                }
                assertEquals(
                    "Session epoch reset cap (2) must not be bypassed by brief playback progress across repeated reconnects",
                    PlaybackRecoveryState.FAILED_PERMANENT,
                    rt.recoveryState
                )

                // === Codex R7: HTTP 401 (non-session-expired CDN) and HTTP 416 fail fast in playback recovery ===
                for (terminalCode in listOf(401, 416)) {
                    rt.playTrack(track, modeOverride = PlaybackMode.STREAM_CACHE)
                    rt.handlePlaybackError(
                        track = track,
                        message = "Source error",
                        wasLoopback = true,
                        explicitIsDecode = false,
                        httpStatusCode = terminalCode,
                        reasonCode = "HTTP_$terminalCode"
                    )
                    assertEquals(
                        "HTTP $terminalCode must fail fast to FAILED_PERMANENT instead of looping recovery",
                        PlaybackRecoveryState.FAILED_PERMANENT,
                        rt.recoveryState
                    )
                }

                // === Codex R12: Login QR start failure records sanitized stage=auth entry in CloudTuneDiagLog ===
                CloudTuneDiagLog.clear()
                val failingLoginTransport = ScriptedHttpTransport { _, _, _, _, _ ->
                    CloudHttpResponse(
                        statusCode = 503,
                        headers = emptyMap(),
                        body = """{"res_code":"ServiceBusy","res_message":"登录服务繁忙"}""".toByteArray(Charsets.UTF_8)
                    )
                }
                val loginRt = com.gosu.cloudtune.ui.CloudTuneAppRuntime(
                    appContext = ctx,
                    cloudClient = Cloud189Client(transport = failingLoginTransport),
                    accountStore = com.gosu.cloudtune.data.AccountStore(File(tempDir, "login-diag-accounts")),
                    credentialStore = null,
                    enableLiveLoops = true,
                    dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
                    ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
                )
                try {
                    loginRt.beginQrLogin()
                    val waitAuthDiag = System.currentTimeMillis() + 3_000L
                    while (CloudTuneDiagLog.snapshot().none { it.stage == "auth" } && System.currentTimeMillis() < waitAuthDiag) {
                        kotlinx.coroutines.delay(15L)
                    }
                    val authEntry = CloudTuneDiagLog.snapshot().lastOrNull { it.stage == "auth" }
                    assertNotNull("Login failure must record a structured stage=auth diagnostic entry", authEntry)
                    assertEquals(CloudTuneDiagLog.Level.ERROR, authEntry!!.level)
                    assertEquals(503, authEntry.httpStatus)
                } finally {
                    loginRt.networkMonitor.stop()
                    loginRt.scope.cancel()
                }

                // === P4: Async metadata replacement verifies player/track/generation on rawPlayer.applicationLooper ===
                rt.playTrack(track, modeOverride = PlaybackMode.STREAM_CACHE)
                val genForP4 = rt.currentPlaybackGenerationForTest
                rawCurrentItem = fakeItem
                rawReplacedItems.clear()
                rt.updateCurrentMediaItemMetadataSafely(expectedGen = genForP4, expectedTrackId = track.id) { mb ->
                    mb.setTitle("Updated Studio Title")
                }
                // Wait for bgThread looper to run posted Runnable
                val looperFlush1 = java.util.concurrent.CountDownLatch(1)
                android.os.Handler(bgThread.looper).post { looperFlush1.countDown() }
                assertTrue(looperFlush1.await(5L, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(1, rawReplacedItems.size)
                assertEquals("Updated Studio Title", rawReplacedItems.last().mediaMetadata.title?.toString())

                // Now stall bgThread, enqueue metadata update for genForP4, then advance playbackGeneration (replay) BEFORE looper runs -> MUST drop!
                val blockBg = java.util.concurrent.CountDownLatch(1)
                val bgEntered = java.util.concurrent.CountDownLatch(1)
                android.os.Handler(bgThread.looper).post {
                    bgEntered.countDown()
                    blockBg.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                }
                assertTrue(bgEntered.await(5L, java.util.concurrent.TimeUnit.SECONDS))
                rt.updateCurrentMediaItemMetadataSafely(expectedGen = genForP4, expectedTrackId = track.id) { mb ->
                    mb.setTitle("Stale After Replay")
                }
                // Replay advances playbackGeneration before bgThread executes!
                rt.playTrack(track, modeOverride = PlaybackMode.STREAM_CACHE)
                blockBg.countDown()
                val looperFlush2 = java.util.concurrent.CountDownLatch(1)
                android.os.Handler(bgThread.looper).post { looperFlush2.countDown() }
                assertTrue(looperFlush2.await(5L, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("Stale metadata update after replay MUST be dropped on looper", 1, rawReplacedItems.size)

                // Also verify service rebind drops queued update for old rawPlayer!
                val genBeforeRebind = rt.currentPlaybackGenerationForTest
                rawCurrentItem = fakeItem
                val blockBg2 = java.util.concurrent.CountDownLatch(1)
                val bgEntered2 = java.util.concurrent.CountDownLatch(1)
                android.os.Handler(bgThread.looper).post {
                    bgEntered2.countDown()
                    blockBg2.await(5L, java.util.concurrent.TimeUnit.SECONDS)
                }
                assertTrue(bgEntered2.await(5L, java.util.concurrent.TimeUnit.SECONDS))
                rt.updateCurrentMediaItemMetadataSafely(expectedGen = genBeforeRebind, expectedTrackId = track.id) { mb ->
                    mb.setTitle("Stale After Rebind")
                }
                rt.unbindRawServicePlayer(fakeRawPlayer)
                blockBg2.countDown()
                val looperFlush3 = java.util.concurrent.CountDownLatch(1)
                android.os.Handler(bgThread.looper).post { looperFlush3.countDown() }
                assertTrue(looperFlush3.await(5L, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("Stale metadata update after service unbind/rebind MUST be dropped", 1, rawReplacedItems.size)
            } finally {
                rt.unbindRawServicePlayer(fakeRawPlayer)
                rt.streamServer?.close()
                rt.networkMonitor.stop()
                rt.scope.cancel()
                bgThread.quitSafely()
                baseExo.release()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
