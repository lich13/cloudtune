package com.gosu.cloudtune.media

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.Loader
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.gosu.cloudtune.MainActivity
import com.gosu.cloudtune.R
import com.gosu.cloudtune.core.Cloud189Protocol
import com.gosu.cloudtune.core.CloudTuneDiagLog
import com.gosu.cloudtune.core.LocalStreamServer
import com.gosu.cloudtune.core.MediaCacheSession
import com.gosu.cloudtune.core.RecoveryRetryPolicy
import com.gosu.cloudtune.ui.CloudTuneAppRuntime
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object PlaybackSessionBridge {
    @Volatile var onSkipNext: (() -> Unit)? = null
    @Volatile var onSkipPrevious: (() -> Unit)? = null
    @Volatile var canSkipNext: Boolean = false
    @Volatile var canSkipPrevious: Boolean = false
    @Volatile var onQueueAvailabilityChanged: (() -> Unit)? = null

    fun updateAvailability(canNext: Boolean, canPrev: Boolean) {
        if (canSkipNext != canNext || canSkipPrevious != canPrev) {
            canSkipNext = canNext
            canSkipPrevious = canPrev
            onQueueAvailabilityChanged?.invoke()
        }
    }
}

data class ExtractedAudioMetadata(
    val title: String,
    val artist: String?,
    val album: String,
    val artworkBytes: ByteArray?,
    val hiResArtworkBytes: ByteArray? = null,
    val embeddedLyrics: String? = null,
    val durationSeconds: Double? = null,
    val qualityBadge: String? = null,
    val sampleRateHz: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
    val codecLabel: String? = null
)

internal data class StreamingPrefixParseResult(
    val metadata: ExtractedAudioMetadata,
    val hasExtractedMetadata: Boolean,
    val hasArtwork: Boolean
)

private fun tryStrictDecode(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String? =
    try {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, length))
            .toString()
    } catch (_: Throwable) {
        null
    }

object AudioMetadataHelper {
    const val MAX_ARTWORK_DIMENSION_PX = 512
    const val MAX_INLINE_ARTWORK_BYTES = 131_072
    const val MAX_HIRES_ARTWORK_DIMENSION_PX = 1600
    const val MAX_HIRES_ARTWORK_BYTES = 1_048_576
    private const val INITIAL_PREFIX_READ_BYTES = 65_536
    private const val RICH_PREFIX_READ_CAP_BYTES = 4 * 1024 * 1024
    private const val TRAILING_MOOV_MAX_BYTES = 16 * 1024 * 1024

    @Volatile
    internal var retrieverFactory: () -> MediaMetadataRetriever = { MediaMetadataRetriever() }

    /**
     * Inspects an initial prefix (typically 64 KiB) to estimate where the container metadata header ends,
     * avoiding blind multi-megabyte reads when headers + cover art are small or already bounded.
     */
    internal fun estimateMetadataPrefixEnd(prefix: ByteArray, maxCap: Int = RICH_PREFIX_READ_CAP_BYTES): Int? {
        if (prefix.size < 12) return null
        // 1) ID3v2 tag header (MP3/FLAC-with-ID3)
        if (matchesAscii(prefix, 0, "ID3") && prefix.size >= 10) {
            val tagSize = readSynchsafe32(prefix, 6)
            val footer = if ((u8(prefix, 5) and 0x10) != 0) 10 else 0
            val totalTag = 10L + tagSize.toLong() + footer.toLong()
            // Include 4 KiB past ID3v2 end for first MP3 frame header
            val target = totalTag + 4096L
            return minOf(maxCap.toLong(), target).toInt()
        }
        // 2) Native FLAC metadata block chain ("fLaC")
        if (matchesAscii(prefix, 0, "fLaC")) {
            var pos = 4
            while (pos + 4 <= prefix.size) {
                val hdr = u8(prefix, pos)
                val isLast = (hdr and 0x80) != 0
                val blockLen = readU24BE(prefix, pos + 1)
                val nextPos = pos.toLong() + 4L + blockLen.toLong()
                if (isLast) {
                    return minOf(maxCap.toLong(), nextPos).toInt()
                }
                if (nextPos > prefix.size.toLong()) {
                    // At least finish this block + small slack for following blocks
                    return minOf(maxCap.toLong(), nextPos + 65_536L).toInt()
                }
                pos = nextPos.toInt()
            }
            return null
        }
        // 3) ISO BMFF / MP4 / M4A / ALAC: walk top-level boxes in prefix
        if (isMP4Header(prefix)) {
            var pos = 0
            while (pos + 8 <= prefix.size) {
                val atom = readMp4AtomHeader(prefix, pos, prefix.size) ?: break
                val remaining = (prefix.size - pos).toLong()
                if (matchesAscii(prefix, atom.typeOffset, "moov")) {
                    if (atom.totalSize > Long.MAX_VALUE - pos.toLong()) {
                        return null
                    }
                    val boxEnd = pos.toLong() + atom.totalSize
                    return minOf(maxCap.toLong().coerceAtLeast(0L), boxEnd).toInt()
                }
                if (matchesAscii(prefix, atom.typeOffset, "mdat")) {
                    // moov is after mdat (trailing moov); initial prefix is enough for front probe
                    return minOf(prefix.size, INITIAL_PREFIX_READ_BYTES)
                }
                if (atom.totalSize > remaining) {
                    return null
                }
                pos += atom.totalSize.toInt()
            }
            return null
        }
        // 4) RIFF/WAVE: fmt + LIST/id3 chunks usually fit in first 64 KiB
        if (matchesAscii(prefix, 0, "RIFF") && matchesAscii(prefix, 8, "WAVE")) {
            return INITIAL_PREFIX_READ_BYTES
        }
        return null
    }

    fun formatSampleRateKHz(hz: Int): String {
        if (hz <= 0) return ""
        if (hz % 1000 == 0) return "${hz / 1000} kHz"
        val tenths = (hz.toDouble() / 100.0).roundToInt()
        return if (tenths % 10 == 0) {
            "${tenths / 10} kHz"
        } else {
            "${tenths / 10}.${tenths % 10} kHz"
        }
    }

    fun formatLosslessQualityBadge(bitDepth: Int?, sampleRateHz: Int?, codec: String): String {
        val rateLabel = sampleRateHz?.let(::formatSampleRateKHz).orEmpty()
        if (bitDepth != null && bitDepth > 0 && rateLabel.isNotEmpty()) {
            return "$bitDepth-bit / $rateLabel · $codec"
        }
        if (rateLabel.isNotEmpty()) {
            return "$rateLabel · $codec"
        }
        return codec
    }

    fun decodeSampledBitmap(
        rawBytes: ByteArray?,
        maxDimensionPx: Int = MAX_ARTWORK_DIMENSION_PX
    ): Bitmap? {
        if (rawBytes == null || rawBytes.isEmpty() || maxDimensionPx <= 0) return null
        return try {
            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
            val outW = boundsOpts.outWidth
            val outH = boundsOpts.outHeight
            if (outW <= 0 || outH <= 0) return null

            var sample = 1
            while (outW / (sample * 2) >= maxDimensionPx || outH / (sample * 2) >= maxDimensionPx) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
                ?: return null
            val maxDecoded = maxOf(decoded.width, decoded.height)
            if (maxDecoded <= maxDimensionPx) {
                decoded
            } else {
                val scale = maxDimensionPx.toFloat() / maxDecoded.toFloat()
                val targetW = (decoded.width * scale).roundToInt().coerceIn(1, maxDimensionPx)
                val targetH = (decoded.height * scale).roundToInt().coerceIn(1, maxDimensionPx)
                val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                if (scaled !== decoded) {
                    decoded.recycle()
                }
                scaled
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun compactArtworkBytes(
        rawBytes: ByteArray?,
        maxDimensionPx: Int = MAX_ARTWORK_DIMENSION_PX
    ): ByteArray? {
        if (rawBytes == null || rawBytes.isEmpty() || maxDimensionPx <= 0) return null
        return try {
            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
            val outW = boundsOpts.outWidth
            val outH = boundsOpts.outHeight
            if (outW <= 0 || outH <= 0) {
                return if (rawBytes.size <= MAX_INLINE_ARTWORK_BYTES) rawBytes else null
            }
            if (rawBytes.size <= MAX_INLINE_ARTWORK_BYTES && outW <= maxDimensionPx && outH <= maxDimensionPx) {
                return rawBytes
            }
            val bitmap = decodeSampledBitmap(rawBytes, maxDimensionPx)
                ?: return if (rawBytes.size <= MAX_INLINE_ARTWORK_BYTES) rawBytes else null
            try {
                if (bitmap.hasAlpha()) {
                    val pngOut = ByteArrayOutputStream()
                    if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut) &&
                        pngOut.size() in 1..MAX_INLINE_ARTWORK_BYTES
                    ) {
                        return pngOut.toByteArray()
                    }
                }
                val jpegOut = ByteArrayOutputStream()
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, 85, jpegOut) && jpegOut.size() > 0) {
                    if (jpegOut.size() <= MAX_INLINE_ARTWORK_BYTES) {
                        return jpegOut.toByteArray()
                    }
                    val smallerOut = ByteArrayOutputStream()
                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, 70, smallerOut) && smallerOut.size() > 0) {
                        return smallerOut.toByteArray()
                    }
                    return jpegOut.toByteArray()
                }
                if (rawBytes.size <= MAX_INLINE_ARTWORK_BYTES) rawBytes else null
            } finally {
                bitmap.recycle()
            }
        } catch (_: Throwable) {
            if (rawBytes.size <= MAX_INLINE_ARTWORK_BYTES) rawBytes else null
        }
    }

    private class MutableParsedAudio {
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var rawArtwork: ByteArray? = null
        var embeddedLyrics: String? = null
        var sampleRateHz: Int? = null
        var bitDepth: Int? = null
        var channels: Int? = null
        var durationSeconds: Double? = null
        var codecLabel: String? = null
        var qualityBadge: String? = null

        fun mergeFrom(other: MutableParsedAudio) {
            if (title == null) title = other.title
            if (artist == null) artist = other.artist
            if (album == null) album = other.album
            if (rawArtwork == null) rawArtwork = other.rawArtwork
            if (embeddedLyrics == null) embeddedLyrics = other.embeddedLyrics
            if (sampleRateHz == null) sampleRateHz = other.sampleRateHz
            if (bitDepth == null) bitDepth = other.bitDepth
            if (channels == null) channels = other.channels
            if (durationSeconds == null) durationSeconds = other.durationSeconds
            if (codecLabel == null) codecLabel = other.codecLabel
            if (qualityBadge == null) qualityBadge = other.qualityBadge
        }
    }

    private fun compressBitmapToCap(
        bitmap: Bitmap,
        maxBytes: Int,
        primaryQuality: Int,
        fallbackQuality: Int
    ): ByteArray? {
        if (bitmap.hasAlpha()) {
            val pngOut = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut) && pngOut.size() in 1..maxBytes) {
                return pngOut.toByteArray()
            }
        }
        val jpegOut = ByteArrayOutputStream()
        if (bitmap.compress(Bitmap.CompressFormat.JPEG, primaryQuality, jpegOut) && jpegOut.size() > 0) {
            if (jpegOut.size() <= maxBytes) {
                return jpegOut.toByteArray()
            }
            val smallerOut = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, fallbackQuality, smallerOut) && smallerOut.size() > 0) {
                return smallerOut.toByteArray()
            }
            return jpegOut.toByteArray()
        }
        return null
    }

    private fun compactArtworkPairSingleDecode(rawBytes: ByteArray?): Pair<ByteArray?, ByteArray?> {
        if (rawBytes == null || rawBytes.isEmpty()) return null to null
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
            val outW = boundsOpts.outWidth
            val outH = boundsOpts.outHeight
            if (outW <= 0 || outH <= 0) {
                val thumb = if (rawBytes.size <= MAX_INLINE_ARTWORK_BYTES) rawBytes else null
                val hiRes = if (rawBytes.size <= MAX_HIRES_ARTWORK_BYTES) rawBytes else null
                return thumb to hiRes
            }
            if (rawBytes.size <= MAX_INLINE_ARTWORK_BYTES && outW <= MAX_ARTWORK_DIMENSION_PX && outH <= MAX_ARTWORK_DIMENSION_PX) {
                return rawBytes to rawBytes
            }
            val hiResBitmap = decodeSampledBitmap(rawBytes, MAX_HIRES_ARTWORK_DIMENSION_PX)
                ?: return (if (rawBytes.size <= MAX_INLINE_ARTWORK_BYTES) rawBytes else null) to
                    (if (rawBytes.size <= MAX_HIRES_ARTWORK_BYTES) rawBytes else null)
            try {
                val hiResBytes = if (rawBytes.size <= MAX_HIRES_ARTWORK_BYTES && outW <= MAX_HIRES_ARTWORK_DIMENSION_PX && outH <= MAX_HIRES_ARTWORK_DIMENSION_PX) {
                    rawBytes
                } else {
                    compressBitmapToCap(hiResBitmap, MAX_HIRES_ARTWORK_BYTES, 88, 76)
                        ?: (if (rawBytes.size <= MAX_HIRES_ARTWORK_BYTES) rawBytes else null)
                }
                val maxHiDim = maxOf(hiResBitmap.width, hiResBitmap.height)
                val thumbBitmap = if (maxHiDim <= MAX_ARTWORK_DIMENSION_PX) {
                    hiResBitmap
                } else {
                    val scale = MAX_ARTWORK_DIMENSION_PX.toFloat() / maxHiDim.toFloat()
                    val tw = (hiResBitmap.width * scale).roundToInt().coerceIn(1, MAX_ARTWORK_DIMENSION_PX)
                    val th = (hiResBitmap.height * scale).roundToInt().coerceIn(1, MAX_ARTWORK_DIMENSION_PX)
                    Bitmap.createScaledBitmap(hiResBitmap, tw, th, true)
                }
                try {
                    val thumbBytes = compressBitmapToCap(thumbBitmap, MAX_INLINE_ARTWORK_BYTES, 85, 70)
                        ?: (if (rawBytes.size <= MAX_INLINE_ARTWORK_BYTES) rawBytes else null)
                    thumbBytes to hiResBytes
                } finally {
                    if (thumbBitmap !== hiResBitmap) {
                        thumbBitmap.recycle()
                    }
                }
            } finally {
                hiResBitmap.recycle()
            }
        } catch (_: Throwable) {
            val thumb = if (rawBytes.size <= MAX_INLINE_ARTWORK_BYTES) rawBytes else null
            val hiRes = if (rawBytes.size <= MAX_HIRES_ARTWORK_BYTES) rawBytes else null
            thumb to hiRes
        }
    }

    fun parsePrefixBytes(bytes: ByteArray, fileName: String): ExtractedAudioMetadata =
        parsePrefixForStreaming(bytes, fileName).metadata

    internal fun parsePrefixForStreaming(
        bytes: ByteArray,
        fileName: String,
        fallbackTitle: String? = null,
        fallbackArtist: String? = null,
        fallbackAlbum: String = "CloudTune"
    ): StreamingPrefixParseResult {
        val raw = parseRawBytes(bytes, fileName)
        val (compactThumb, hiRes) = compactArtworkPairSingleDecode(raw.rawArtwork)
        val hasArt = compactThumb != null || hiRes != null
        val hasUseful = hasArt ||
            raw.qualityBadge != null ||
            raw.title != null ||
            raw.artist != null ||
            raw.album != null ||
            raw.embeddedLyrics != null
        val defaultTitle = fallbackTitle?.takeIf { it.isNotEmpty() } ?: Cloud189Protocol.cleanedDisplayTitle(fileName)
        val defaultAlbum = fallbackAlbum.ifEmpty { "CloudTune" }
        val extracted = ExtractedAudioMetadata(
            title = raw.title?.takeIf { it.isNotEmpty() } ?: defaultTitle,
            artist = raw.artist?.takeIf { it.isNotEmpty() } ?: fallbackArtist,
            album = raw.album?.takeIf { it.isNotEmpty() } ?: defaultAlbum,
            artworkBytes = compactThumb,
            hiResArtworkBytes = hiRes,
            embeddedLyrics = raw.embeddedLyrics,
            durationSeconds = raw.durationSeconds,
            qualityBadge = raw.qualityBadge,
            sampleRateHz = raw.sampleRateHz,
            bitDepth = raw.bitDepth,
            channels = raw.channels,
            codecLabel = raw.codecLabel
        )
        return StreamingPrefixParseResult(
            metadata = extracted,
            hasExtractedMetadata = hasUseful,
            hasArtwork = hasArt
        )
    }

    fun extract(
        localFile: File?,
        fallbackTitle: String,
        fallbackArtist: String? = null,
        fallbackAlbum: String
    ): ExtractedAudioMetadata {
        val resolvedFallbackTitle = fallbackTitle.ifEmpty {
            localFile?.name?.let(Cloud189Protocol::cleanedDisplayTitle).orEmpty()
        }
        val resolvedFallbackAlbum = fallbackAlbum.ifEmpty { "CloudTune" }
        if (localFile == null || !localFile.isFile || localFile.length() <= 0L) {
            return ExtractedAudioMetadata(resolvedFallbackTitle, fallbackArtist, resolvedFallbackAlbum, null)
        }

        val raw = readRawMetadata(localFile)

        val containerHeaderComplete = raw.qualityBadge != null &&
            raw.durationSeconds != null &&
            raw.title != null &&
            raw.artist != null &&
            raw.album != null &&
            raw.rawArtwork != null

        val needsRetriever = !containerHeaderComplete && (
            raw.title == null ||
                raw.artist == null ||
                raw.album == null ||
                raw.rawArtwork == null ||
                raw.durationSeconds == null
            )

        if (needsRetriever) {
            var retriever: MediaMetadataRetriever? = null
            try {
                val created = retrieverFactory()
                retriever = created
                created.setDataSource(localFile.absolutePath)
                if (raw.title == null) {
                    raw.title = created.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                        ?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (raw.artist == null) {
                    raw.artist = created.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                        ?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (raw.album == null) {
                    raw.album = created.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                        ?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (raw.rawArtwork == null) {
                    raw.rawArtwork = created.embeddedPicture?.takeIf { it.isNotEmpty() }
                }
                if (raw.durationSeconds == null) {
                    val durMs = created.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.trim()?.toLongOrNull()
                    if (durMs != null && durMs > 0L) {
                        raw.durationSeconds = durMs.toDouble() / 1000.0
                    }
                }
            } catch (t: Throwable) {
                // Keep pure binary metadata when platform retriever fails or cannot be constructed
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.WARN,
                    stage = "prep",
                    op = "metadata_extract",
                    reasonCode = CloudTuneDiagLog.classifyThrowableReason(t),
                    exc = CloudTuneDiagLog.describeExceptionChain(t),
                    fileExt = CloudTuneDiagLog.safeFileExt(localFile.name)
                )
            } finally {
                runCatching { retriever?.release() }
            }
        }

        val (compactArt, hiResArt) = compactArtworkPairSingleDecode(raw.rawArtwork)
        return ExtractedAudioMetadata(
            title = raw.title?.takeIf { it.isNotEmpty() } ?: resolvedFallbackTitle,
            artist = raw.artist?.takeIf { it.isNotEmpty() } ?: fallbackArtist,
            album = raw.album?.takeIf { it.isNotEmpty() } ?: resolvedFallbackAlbum,
            artworkBytes = compactArt,
            hiResArtworkBytes = hiResArt,
            embeddedLyrics = raw.embeddedLyrics,
            durationSeconds = raw.durationSeconds,
            qualityBadge = raw.qualityBadge,
            sampleRateHz = raw.sampleRateHz,
            bitDepth = raw.bitDepth,
            channels = raw.channels,
            codecLabel = raw.codecLabel
        )
    }

    /** Embedded cover exactly as stored in the file; skips the text fallbacks and re-encoding done by [extract]. */
    fun extractCoverBytes(file: File): ByteArray? {
        if (!file.isFile || file.length() <= 0L) return null
        readRawMetadata(file).rawArtwork?.let { return it }
        var retriever: MediaMetadataRetriever? = null
        return try {
            retriever = retrieverFactory()
            retriever.setDataSource(file.absolutePath)
            retriever.embeddedPicture?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever?.release() }
        }
    }

    private fun readRawMetadata(localFile: File): MutableParsedAudio {
        var raw = MutableParsedAudio()
        runCatching {
            RandomAccessFile(localFile, "r").use { raf ->
                val fileLen = raf.length()
                val readCap = minOf(fileLen, RICH_PREFIX_READ_CAP_BYTES.toLong()).toInt()
                val initialRead = minOf(readCap, INITIAL_PREFIX_READ_BYTES)
                if (initialRead > 0) {
                    val initBuf = ByteArray(initialRead)
                    var off = 0
                    while (off < initialRead) {
                        val n = raf.read(initBuf, off, initialRead - off)
                        if (n <= 0) break
                        off += n
                    }
                    var trimmedPrefix = if (off == initBuf.size) initBuf else initBuf.copyOf(off)
                    if (fileLen > trimmedPrefix.size && readCap > trimmedPrefix.size) {
                        val estimated = estimateMetadataPrefixEnd(trimmedPrefix, readCap)
                        val desiredRead = when {
                            estimated == null -> readCap
                            estimated > trimmedPrefix.size -> minOf(readCap, estimated)
                            else -> trimmedPrefix.size
                        }
                        if (desiredRead > trimmedPrefix.size) {
                            val expanded = ByteArray(desiredRead)
                            System.arraycopy(trimmedPrefix, 0, expanded, 0, trimmedPrefix.size)
                            var expOff = trimmedPrefix.size
                            while (expOff < desiredRead) {
                                val n = raf.read(expanded, expOff, desiredRead - expOff)
                                if (n <= 0) break
                                expOff += n
                            }
                            trimmedPrefix = if (expOff == expanded.size) expanded else expanded.copyOf(expOff)
                        }
                    }
                    raw = parseRawBytes(trimmedPrefix, localFile.name)
                    if (fileLen > trimmedPrefix.size &&
                        isMP4Header(trimmedPrefix) &&
                        (raw.qualityBadge == null || raw.title == null || raw.rawArtwork == null || raw.durationSeconds == null)
                    ) {
                        val moovBytes = readTrailingMP4Moov(raf, fileLen)
                        if (moovBytes != null) {
                            val moovParsed = MutableParsedAudio()
                            parseMP4MoovPayload(moovBytes, 0, moovBytes.size, moovParsed)
                            raw.mergeFrom(moovParsed)
                        }
                    }
                }
            }
        }
        return raw
    }

    private fun parseRawBytes(bytes: ByteArray, fileName: String): MutableParsedAudio {
        val out = MutableParsedAudio()
        if (bytes.size < 4) return out
        when {
            matchesAscii(bytes, 0, "fLaC") -> parseFLAC(bytes, 0, out)
            matchesAscii(bytes, 0, "ID3") -> {
                val afterId3 = parseID3v2(bytes, 0, out)
                if (afterId3 != null && afterId3 >= 0 && 4 <= bytes.size - afterId3) {
                    when {
                        matchesAscii(bytes, afterId3, "fLaC") -> {
                            val flacOut = MutableParsedAudio()
                            parseFLAC(bytes, afterId3, flacOut)
                            flacOut.mergeFrom(out)
                            return flacOut
                        }
                        matchesAscii(bytes, afterId3, "RIFF") -> {
                            val wavOut = MutableParsedAudio()
                            parseWAV(bytes, afterId3, wavOut)
                            wavOut.mergeFrom(out)
                            return wavOut
                        }
                        else -> parseMP3FrameIfPresent(bytes, afterId3, fileName, out)
                    }
                } else if (fileName.lowercase(Locale.ROOT).endsWith(".mp3")) {
                    if (out.codecLabel == null) out.codecLabel = "MP3"
                    if (out.qualityBadge == null) out.qualityBadge = "MP3"
                }
            }
            matchesAscii(bytes, 0, "RIFF") -> parseWAV(bytes, 0, out)
            isMP4Header(bytes) -> parseMP4Atoms(bytes, 0, bytes.size, out)
            fileName.lowercase(Locale.ROOT).endsWith(".mp3") -> parseMP3FrameIfPresent(bytes, 0, fileName, out)
        }
        return out
    }

    private fun matchesAscii(b: ByteArray, offset: Int, ascii: String): Boolean {
        if (offset < 0 || ascii.length > b.size - offset) return false
        for (i in ascii.indices) {
            if ((b[offset + i].toInt() and 0xFF) != ascii[i].code) return false
        }
        return true
    }

    private fun u8(b: ByteArray, p: Int): Int = b[p].toInt() and 0xFF

    private fun readU16BE(b: ByteArray, p: Int): Int =
        (u8(b, p) shl 8) or u8(b, p + 1)

    private fun readU16LE(b: ByteArray, p: Int): Int =
        u8(b, p) or (u8(b, p + 1) shl 8)

    private fun readU24BE(b: ByteArray, p: Int): Int =
        (u8(b, p) shl 16) or (u8(b, p + 1) shl 8) or u8(b, p + 2)

    private fun readU32BE(b: ByteArray, p: Int): Long =
        ((u8(b, p).toLong() shl 24) or
            (u8(b, p + 1).toLong() shl 16) or
            (u8(b, p + 2).toLong() shl 8) or
            u8(b, p + 3).toLong()) and 0xFFFF_FFFFL

    private fun readU32LE(b: ByteArray, p: Int): Long =
        (u8(b, p).toLong() or
            (u8(b, p + 1).toLong() shl 8) or
            (u8(b, p + 2).toLong() shl 16) or
            (u8(b, p + 3).toLong() shl 24)) and 0xFFFF_FFFFL

    private fun readU64BE(b: ByteArray, p: Int): Long =
        (readU32BE(b, p) shl 32) or readU32BE(b, p + 4)

    private fun readSynchsafe32(b: ByteArray, p: Int): Int =
        ((u8(b, p) and 0x7F) shl 21) or
            ((u8(b, p + 1) and 0x7F) shl 14) or
            ((u8(b, p + 2) and 0x7F) shl 7) or
            (u8(b, p + 3) and 0x7F)

    private fun parseFLAC(b: ByteArray, startOffset: Int, out: MutableParsedAudio) {
        if (startOffset < 0 || 4 > b.size - startOffset || !matchesAscii(b, startOffset, "fLaC")) return
        out.codecLabel = "FLAC"
        var pos = startOffset + 4
        var fallbackAlbumArtist: String? = null
        var fallbackUnsyncedLyrics: String? = null
        var bestPicType = -1L

        while (4 <= b.size - pos) {
            val header = u8(b, pos)
            val isLast = (header and 0x80) != 0
            val blockType = header and 0x7F
            if (blockType == 127) break
            val blockLen = readU24BE(b, pos + 1)
            val blockStart = pos + 4
            val isTruncated = blockLen > b.size - blockStart
            val availableEnd = if (isTruncated) b.size else (blockStart + blockLen)

            when (blockType) {
                0 -> { // STREAMINFO (34 bytes)
                    if (blockLen >= 34 && 34 <= b.size - blockStart) {
                        val b10 = u8(b, blockStart + 10)
                        val b11 = u8(b, blockStart + 11)
                        val b12 = u8(b, blockStart + 12)
                        val b13 = u8(b, blockStart + 13)
                        val sampleRate = (b10 shl 12) or (b11 shl 4) or (b12 ushr 4)
                        val channels = ((b12 ushr 1) and 0x07) + 1
                        val bitDepth = (((b12 and 0x01) shl 4) or (b13 ushr 4)) + 1
                        val totalSamples = ((b13 and 0x0F).toLong() shl 32) or readU32BE(b, blockStart + 14)
                        if (sampleRate > 0) {
                            out.sampleRateHz = sampleRate
                            out.channels = channels
                            out.bitDepth = bitDepth
                            if (totalSamples > 0L) {
                                out.durationSeconds = totalSamples.toDouble() / sampleRate.toDouble()
                            }
                            out.qualityBadge = formatLosslessQualityBadge(bitDepth, sampleRate, "FLAC")
                        }
                    }
                }
                4 -> { // VORBIS_COMMENT (LE lengths)
                    var p = blockStart
                    if (4 <= availableEnd - p) {
                        val vendorLenL = readU32LE(b, p)
                        p += 4
                        if (vendorLenL <= (availableEnd - p).toLong()) {
                            p += vendorLenL.toInt()
                            if (4 <= availableEnd - p) {
                                val count = minOf(readU32LE(b, p), 4096L).toInt()
                                p += 4
                                for (idx in 0 until count) {
                                    if (4 > availableEnd - p) break
                                    val entryLenL = readU32LE(b, p)
                                    p += 4
                                    if (entryLenL > (availableEnd - p).toLong()) break
                                    val entryLen = entryLenL.toInt()
                                    val text = String(b, p, entryLen, Charsets.UTF_8)
                                    p += entryLen
                                    val eq = text.indexOf('=')
                                    if (eq <= 0) continue
                                    val key = text.substring(0, eq).trim().uppercase(Locale.ROOT)
                                    val value = text.substring(eq + 1).trim()
                                    if (value.isEmpty()) continue
                                    when (key) {
                                        "TITLE" -> if (out.title == null) out.title = value
                                        "ARTIST" -> if (out.artist == null) out.artist = value
                                        "ALBUMARTIST", "ALBUM ARTIST" -> if (fallbackAlbumArtist == null) fallbackAlbumArtist = value
                                        "ALBUM" -> if (out.album == null) out.album = value
                                        "LYRICS", "SYNCEDLYRICS" -> if (out.embeddedLyrics == null) out.embeddedLyrics = value
                                        "UNSYNCEDLYRICS" -> if (fallbackUnsyncedLyrics == null) fallbackUnsyncedLyrics = value
                                    }
                                }
                            }
                        }
                    }
                }
                6 -> { // PICTURE (BE fields; require non-truncated block)
                    if (!isTruncated) {
                        val blockEnd = blockStart + blockLen
                        var p = blockStart
                        if (8 <= blockEnd - p) {
                            val picType = readU32BE(b, p)
                            val mimeLenL = readU32BE(b, p + 4)
                            p += 8
                            if (mimeLenL <= (blockEnd - p).toLong()) {
                                p += mimeLenL.toInt()
                                if (4 <= blockEnd - p) {
                                    val descLenL = readU32BE(b, p)
                                    p += 4
                                    if (descLenL <= (blockEnd - p).toLong()) {
                                        p += descLenL.toInt()
                                        if (20 <= blockEnd - p) {
                                            p += 16 // width, height, depth, colors
                                            val picLenL = readU32BE(b, p)
                                            p += 4
                                            if (picLenL in 1L..(blockEnd - p).toLong()) {
                                                val shouldReplace = out.rawArtwork == null || (picType == 3L && bestPicType != 3L)
                                                if (shouldReplace) {
                                                    out.rawArtwork = b.copyOfRange(p, p + picLenL.toInt())
                                                    bestPicType = picType
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (isTruncated || isLast) break
            pos = blockStart + blockLen
        }

        if (out.artist == null) out.artist = fallbackAlbumArtist
        if (out.embeddedLyrics == null) out.embeddedLyrics = fallbackUnsyncedLyrics
        if (out.qualityBadge == null) out.qualityBadge = "FLAC"
    }

    private fun parseWAV(b: ByteArray, startOffset: Int, out: MutableParsedAudio) {
        if (startOffset < 0 || 12 > b.size - startOffset ||
            !matchesAscii(b, startOffset, "RIFF") ||
            !matchesAscii(b, startOffset + 8, "WAVE")
        ) return
        out.codecLabel = "WAV"
        var pos = startOffset + 12
        var byteRate = 0L

        while (8 <= b.size - pos) {
            val chunkSizeL = readU32LE(b, pos + 4)
            val dataStart = pos + 8

            if (matchesAscii(b, pos, "fmt ")) {
                if (chunkSizeL >= 16L && 16 <= b.size - dataStart) {
                    val audioFormat = readU16LE(b, dataStart)
                    val channels = readU16LE(b, dataStart + 2)
                    val sampleRate = readU32LE(b, dataStart + 4).toInt()
                    byteRate = readU32LE(b, dataStart + 8)
                    var bitsPerSample = readU16LE(b, dataStart + 14)
                    if (audioFormat == 0xFFFE && chunkSizeL >= 26L && 20 <= b.size - dataStart) {
                        val validBits = readU16LE(b, dataStart + 18)
                        if (validBits > 0) bitsPerSample = validBits
                    }
                    if (channels > 0) out.channels = channels
                    if (sampleRate > 0) out.sampleRateHz = sampleRate
                    if (bitsPerSample > 0) out.bitDepth = bitsPerSample
                    out.qualityBadge = formatLosslessQualityBadge(out.bitDepth, out.sampleRateHz, "WAV")
                }
            } else if (matchesAscii(b, pos, "data")) {
                if (chunkSizeL > 0L) {
                    if (byteRate > 0L) {
                        out.durationSeconds = chunkSizeL.toDouble() / byteRate.toDouble()
                    } else {
                        val sr = out.sampleRateHz ?: 0
                        val ch = out.channels ?: 0
                        val bd = out.bitDepth ?: 0
                        if (sr > 0 && ch > 0 && bd > 0) {
                            val computedRate = sr.toDouble() * ch.toDouble() * bd.toDouble() / 8.0
                            if (computedRate > 0.0) {
                                out.durationSeconds = chunkSizeL.toDouble() / computedRate
                            }
                        }
                    }
                }
            } else if (matchesAscii(b, pos, "ID3 ") || matchesAscii(b, pos, "id3 ")) {
                if (dataStart < b.size && chunkSizeL > 0L) {
                    val sliceLen = minOf(chunkSizeL, (b.size - dataStart).toLong()).toInt()
                    val id3Slice = b.copyOfRange(dataStart, dataStart + sliceLen)
                    parseID3v2(id3Slice, 0, out)
                }
            }

            val pad = (chunkSizeL and 1L)
            val totalAdvance = chunkSizeL + pad
            if (totalAdvance < 0L || totalAdvance > (b.size - dataStart).toLong()) break
            pos = dataStart + totalAdvance.toInt()
        }
        if (out.qualityBadge == null) out.qualityBadge = "WAV"
    }

    private fun deunsynchronise(b: ByteArray, start: Int, end: Int): ByteArray {
        val out = ByteArrayOutputStream(max(0, end - start))
        var i = start
        while (i < end) {
            val cur = b[i]
            out.write(cur.toInt())
            if ((cur.toInt() and 0xFF) == 0xFF && i + 1 < end && b[i + 1].toInt() == 0) {
                i += 2
            } else {
                i += 1
            }
        }
        return out.toByteArray()
    }

    private fun findID3NullTerminator(b: ByteArray, start: Int, end: Int, encoding: Int): Pair<Int, Int> {
        if (encoding == 1 || encoding == 2) {
            var i = start
            while (i + 1 < end) {
                if (b[i].toInt() == 0 && b[i + 1].toInt() == 0) {
                    return i to (i + 2)
                }
                i += 2
            }
            return end to end
        } else {
            var i = start
            while (i < end) {
                if (b[i].toInt() == 0) {
                    return i to (i + 1)
                }
                i += 1
            }
            return end to end
        }
    }

    private fun decodeID3String(
        b: ByteArray,
        start: Int,
        end: Int,
        encoding: Int,
        joinNullSeparated: Boolean = true
    ): String? {
        if (end <= start) return null
        val len = end - start
        val decoded = when (encoding) {
            0 -> decodeLegacyID3Text(b, start, len)
            1 -> {
                if (len >= 2) {
                    val b0 = u8(b, start)
                    val b1 = u8(b, start + 1)
                    when {
                        b0 == 0xFF && b1 == 0xFE -> String(b, start + 2, len - 2, Charsets.UTF_16LE)
                        b0 == 0xFE && b1 == 0xFF -> String(b, start + 2, len - 2, Charsets.UTF_16BE)
                        else -> String(b, start, len, Charsets.UTF_16LE)
                    }
                } else {
                    null
                }
            }
            2 -> String(b, start, len, Charsets.UTF_16BE)
            3 -> String(b, start, len, Charsets.UTF_8)
            else -> String(b, start, len, Charsets.UTF_8)
        } ?: return null

        var clean = decoded.trimEnd('\u0000')
        clean = if (joinNullSeparated && clean.contains('\u0000')) {
            clean.split('\u0000').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" / ")
        } else {
            clean.replace("\u0000", "")
        }
        return clean.trim().takeIf { it.isNotEmpty() }
    }

    // Old Chinese taggers wrote raw GBK (or UTF-8) under the Latin-1 marker. Adjacent high bytes are
    // required so lone accented letters ("Beyoncé", "Amélie") keep decoding as Latin-1.
    private fun decodeLegacyID3Text(b: ByteArray, start: Int, len: Int): String {
        if ((start until start + len - 1).any { b[it] < 0 && b[it + 1] < 0 }) {
            tryStrictDecode(b, start, len, Charsets.UTF_8)?.let { return it }
            tryStrictDecode(b, start, len, Charset.forName("GB18030"))?.let { return it }
        }
        return String(b, start, len, Charsets.ISO_8859_1)
    }

    private class Id3Accumulator(
        var fallbackAlbumArtist: String? = null,
        var bestPicType: Int = -1
    )

    private fun parseID3v2(b: ByteArray, startOffset: Int, out: MutableParsedAudio): Int? {
        if (startOffset < 0 || 10 > b.size - startOffset || !matchesAscii(b, startOffset, "ID3")) return null
        val major = u8(b, startOffset + 3)
        if (major !in 2..4) return null
        val flags = u8(b, startOffset + 5)
        val tagSize = readSynchsafe32(b, startOffset + 6)
        val hasFooter = major == 4 && (flags and 0x10) != 0
        val totalTagEnd = startOffset + 10 + tagSize + (if (hasFooter) 10 else 0)

        val bodyAvailable = min(tagSize, b.size - (startOffset + 10))
        if (bodyAvailable <= 0) return totalTagEnd

        val tagLevelUnsync = (flags and 0x80) != 0
        val body = if (tagLevelUnsync && major <= 3) {
            deunsynchronise(b, startOffset + 10, startOffset + 10 + bodyAvailable)
        } else {
            b.copyOfRange(startOffset + 10, startOffset + 10 + bodyAvailable)
        }

        var pos = 0
        if ((flags and 0x40) != 0 && major >= 3 && 4 <= body.size) {
            if (major == 4) {
                val extSize = readSynchsafe32(body, 0)
                if (extSize in 6..body.size) pos = extSize else return totalTagEnd
            } else {
                val extSizeL = readU32BE(body, 0)
                if (extSizeL <= (body.size - 4).toLong()) pos = 4 + extSizeL.toInt() else return totalTagEnd
            }
        }

        val acc = Id3Accumulator()

        if (major == 2) {
            while (6 <= body.size - pos) {
                if (body[pos].toInt() == 0) break
                val id = String(body, pos, 3, Charsets.US_ASCII)
                if (!id.all { it in 'A'..'Z' || it in '0'..'9' }) break
                val frameSize = readU24BE(body, pos + 3)
                val payloadStart = pos + 6
                if (frameSize <= 0 || frameSize > body.size - payloadStart) break
                val payloadEnd = payloadStart + frameSize
                parseID3FramePayload(id, true, body, payloadStart, payloadEnd, out, acc)
                pos = payloadEnd
            }
        } else {
            while (10 <= body.size - pos) {
                if (body[pos].toInt() == 0) break
                val id = String(body, pos, 4, Charsets.US_ASCII)
                if (!id.all { it in 'A'..'Z' || it in '0'..'9' }) break
                val frameSize = if (major == 4 &&
                    (u8(body, pos + 4) and 0x80) == 0 &&
                    (u8(body, pos + 5) and 0x80) == 0 &&
                    (u8(body, pos + 6) and 0x80) == 0 &&
                    (u8(body, pos + 7) and 0x80) == 0
                ) {
                    readSynchsafe32(body, pos + 4)
                } else {
                    val szL = readU32BE(body, pos + 4)
                    if (szL > Int.MAX_VALUE.toLong()) break
                    szL.toInt()
                }
                val flag2 = u8(body, pos + 9)
                val payloadStart = pos + 10
                if (frameSize <= 0 || frameSize > body.size - payloadStart) break
                val payloadEnd = payloadStart + frameSize
                pos = payloadEnd

                val compressedOrEncrypted = if (major == 4) (flag2 and 0x0C) != 0 else (flag2 and 0xC0) != 0
                if (compressedOrEncrypted) continue

                var fStart = payloadStart
                val hasGroup = if (major == 4) (flag2 and 0x40) != 0 else (flag2 and 0x20) != 0
                if (hasGroup) {
                    if (fStart + 1 > payloadEnd) continue
                    fStart += 1
                }
                if (major == 4 && (flag2 and 0x01) != 0) {
                    if (fStart + 4 > payloadEnd) continue
                    fStart += 4
                }
                if (major == 4 && (tagLevelUnsync || (flag2 and 0x02) != 0)) {
                    val unsynced = deunsynchronise(body, fStart, payloadEnd)
                    parseID3FramePayload(id, false, unsynced, 0, unsynced.size, out, acc)
                } else {
                    parseID3FramePayload(id, false, body, fStart, payloadEnd, out, acc)
                }
            }
        }

        if (out.artist == null) out.artist = acc.fallbackAlbumArtist
        return totalTagEnd
    }

    private fun parseID3FramePayload(
        frameId: String,
        isV22: Boolean,
        b: ByteArray,
        start: Int,
        end: Int,
        out: MutableParsedAudio,
        acc: Id3Accumulator
    ) {
        if (end <= start) return
        val enc = u8(b, start)
        when (frameId) {
            "TIT2", "TT2" -> if (out.title == null) out.title = decodeID3String(b, start + 1, end, enc)
            "TPE1", "TP1" -> if (out.artist == null) out.artist = decodeID3String(b, start + 1, end, enc)
            "TPE2", "TP2" -> if (acc.fallbackAlbumArtist == null) acc.fallbackAlbumArtist = decodeID3String(b, start + 1, end, enc)
            "TALB", "TAL" -> if (out.album == null) out.album = decodeID3String(b, start + 1, end, enc)
            "USLT", "ULT" -> {
                if (out.embeddedLyrics == null && end - start > 4) {
                    val (_, lyricsStart) = findID3NullTerminator(b, start + 4, end, enc)
                    if (lyricsStart < end) {
                        out.embeddedLyrics = decodeID3String(b, lyricsStart, end, enc, joinNullSeparated = false)
                    }
                }
            }
            "APIC", "PIC" -> {
                var p = start + 1
                if (isV22) {
                    if (p + 4 > end) return
                    p += 3
                } else {
                    val (_, afterMime) = findID3NullTerminator(b, p, end, 0)
                    p = afterMime
                }
                if (p + 1 > end) return
                val picType = u8(b, p)
                p += 1
                val (_, imgStart) = findID3NullTerminator(b, p, end, enc)
                if (imgStart >= end) return
                if (out.rawArtwork == null || (picType == 3 && acc.bestPicType != 3)) {
                    out.rawArtwork = b.copyOfRange(imgStart, end)
                    acc.bestPicType = picType
                }
            }
        }
    }

    private fun parseMP3FrameIfPresent(b: ByteArray, startOffset: Int, fileName: String, out: MutableParsedAudio) {
        val scanEnd = min(b.size, max(0, startOffset) + 8192)
        var p = max(0, startOffset)
        val kbpsMpeg1L3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
        val kbpsMpeg2L3 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
        while (p + 4 <= scanEnd) {
            val b0 = u8(b, p)
            val b1 = u8(b, p + 1)
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
                val versionBits = (b1 ushr 3) and 0x03
                val layerBits = (b1 ushr 1) and 0x03
                val b2 = u8(b, p + 2)
                val brIdx = (b2 ushr 4) and 0x0F
                val srIdx = (b2 ushr 2) and 0x03
                val chMode = (u8(b, p + 3) ushr 6) and 0x03
                if (versionBits != 1 && layerBits == 1 && brIdx in 1..14 && srIdx < 3) {
                    val baseSr = when (srIdx) {
                        0 -> 44_100
                        1 -> 48_000
                        else -> 32_000
                    }
                    val sr = when (versionBits) {
                        3 -> baseSr
                        2 -> baseSr / 2
                        else -> baseSr / 4
                    }
                    val kbps = (if (versionBits == 3) kbpsMpeg1L3 else kbpsMpeg2L3)[brIdx]
                    if (out.sampleRateHz == null) out.sampleRateHz = sr
                    if (out.channels == null) out.channels = if (chMode == 3) 1 else 2
                    out.codecLabel = "MP3"
                    out.qualityBadge = if (kbps > 0) "$kbps kbps · MP3" else "${formatSampleRateKHz(sr)} · MP3"
                    return
                }
            }
            p += 1
        }
        if (fileName.lowercase(Locale.ROOT).endsWith(".mp3")) {
            if (out.codecLabel == null) out.codecLabel = "MP3"
            if (out.qualityBadge == null) out.qualityBadge = "MP3"
        }
    }

    private fun isMP4Header(b: ByteArray): Boolean {
        if (b.size < 8) return false
        return matchesAscii(b, 4, "ftyp") ||
            matchesAscii(b, 4, "moov") ||
            matchesAscii(b, 4, "free") ||
            matchesAscii(b, 4, "skip") ||
            matchesAscii(b, 4, "wide")
    }

    private data class Mp4AtomHeader(val headerSize: Int, val totalSize: Long, val typeOffset: Int)

    private fun readMp4AtomHeader(b: ByteArray, pos: Int, limit: Int): Mp4AtomHeader? {
        if (pos < 0 || 8 > limit - pos) return null
        val sz32 = readU32BE(b, pos)
        return when (sz32) {
            1L -> {
                if (16 > limit - pos) return null
                val sz64 = readU64BE(b, pos + 8)
                if (sz64 < 16L) null else Mp4AtomHeader(16, sz64, pos + 4)
            }
            0L -> Mp4AtomHeader(8, (limit - pos).toLong(), pos + 4)
            else -> if (sz32 < 8L) null else Mp4AtomHeader(8, sz32, pos + 4)
        }
    }

    private fun readTrailingMP4Moov(raf: RandomAccessFile, fileLen: Long): ByteArray? {
        var offset = 0L
        var hops = 0
        val hdr = ByteArray(16)
        while (offset <= fileLen && fileLen - offset >= 8L && hops < 64) {
            hops += 1
            raf.seek(offset)
            val n = raf.read(hdr, 0, minOf(16L, fileLen - offset).toInt())
            if (n < 8) return null
            val sz32 = readU32BE(hdr, 0)
            val isMoov = matchesAscii(hdr, 4, "moov")
            val (hdrLen, boxSize) = when (sz32) {
                1L -> {
                    if (n < 16) return null
                    val sz64 = readU64BE(hdr, 8)
                    if (sz64 < 16L) return null
                    16L to sz64
                }
                0L -> 8L to (fileLen - offset)
                else -> if (sz32 < 8L) return null else (8L to sz32)
            }
            if (isMoov) {
                val payloadLen = boxSize - hdrLen
                if (payloadLen <= 0L || payloadLen > TRAILING_MOOV_MAX_BYTES.toLong() || boxSize > fileLen - offset) {
                    return null
                }
                raf.seek(offset + hdrLen)
                val moovBuf = ByteArray(payloadLen.toInt())
                raf.readFully(moovBuf)
                return moovBuf
            }
            if (boxSize > fileLen - offset) return null
            offset += boxSize
        }
        return null
    }

    private fun parseMP4Atoms(b: ByteArray, start: Int, end: Int, out: MutableParsedAudio) {
        var pos = start
        while (true) {
            val hdr = readMp4AtomHeader(b, pos, end) ?: break
            val pStart = pos + hdr.headerSize
            val isTrunc = hdr.totalSize > (end - pos).toLong()
            val pEnd = if (isTrunc) end else (pos + hdr.totalSize.toInt())
            if (matchesAscii(b, hdr.typeOffset, "moov") && pEnd > pStart) {
                parseMP4MoovPayload(b, pStart, pEnd, out)
            }
            if (isTrunc || pEnd <= pos) break
            pos = pEnd
        }
    }

    private inline fun walkMp4Children(
        b: ByteArray,
        start: Int,
        end: Int,
        visitor: (typeOff: Int, pStart: Int, pEnd: Int, isTrunc: Boolean) -> Unit
    ) {
        var pos = start
        while (true) {
            val hdr = readMp4AtomHeader(b, pos, end) ?: break
            val pStart = pos + hdr.headerSize
            val isTrunc = hdr.totalSize > (end - pos).toLong()
            val pEnd = if (isTrunc) end else (pos + hdr.totalSize.toInt())
            if (pEnd > pStart) {
                visitor(hdr.typeOffset, pStart, pEnd, isTrunc)
            }
            if (isTrunc || pEnd <= pos) break
            pos = pEnd
        }
    }

    private fun parseMP4MoovPayload(b: ByteArray, payloadStart: Int, payloadEnd: Int, out: MutableParsedAudio) {
        var fallbackAlbumArtist: String? = null
        walkMp4Children(b, payloadStart, payloadEnd) { tOff, cStart, cEnd, cTrunc ->
            when {
                matchesAscii(b, tOff, "mvhd") && !cTrunc -> parseMP4Duration(b, cStart, cEnd, out)
                matchesAscii(b, tOff, "trak") -> {
                    walkMp4Children(b, cStart, cEnd) { dOff, dStart, dEnd, _ ->
                        if (matchesAscii(b, dOff, "mdia")) {
                            walkMp4Children(b, dStart, dEnd) { mOff, mStart, mEnd, mTrunc ->
                                if (matchesAscii(b, mOff, "mdhd") && !mTrunc) {
                                    parseMP4Duration(b, mStart, mEnd, out)
                                } else if (matchesAscii(b, mOff, "minf")) {
                                    walkMp4Children(b, mStart, mEnd) { iOff, iStart, iEnd, _ ->
                                        if (matchesAscii(b, iOff, "stbl")) {
                                            walkMp4Children(b, iStart, iEnd) { sOff, sStart, sEnd, sTrunc ->
                                                if (matchesAscii(b, sOff, "stsd") && !sTrunc) {
                                                    parseMP4Stsd(b, sStart, sEnd, out)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                matchesAscii(b, tOff, "udta") -> {
                    walkMp4Children(b, cStart, cEnd) { uOff, uStart, uEnd, _ ->
                        if (matchesAscii(b, uOff, "meta")) {
                            val metaStart = if (uStart + 8 <= uEnd && readU32BE(b, uStart) == 0L) uStart + 4 else uStart
                            walkMp4Children(b, metaStart, uEnd) { kOff, kStart, kEnd, _ ->
                                if (matchesAscii(b, kOff, "ilst")) {
                                    fallbackAlbumArtist = parseMP4Ilst(b, kStart, kEnd, fallbackAlbumArtist, out)
                                }
                            }
                        }
                    }
                }
            }
        }
        if (out.artist == null) out.artist = fallbackAlbumArtist
    }

    private fun parseMP4Duration(b: ByteArray, start: Int, end: Int, out: MutableParsedAudio) {
        if (20 > end - start) return
        val version = u8(b, start)
        if (version == 0) {
            val timescale = readU32BE(b, start + 12)
            val duration = readU32BE(b, start + 16)
            if (timescale > 0L && duration > 0L && duration != 0xFFFF_FFFFL) {
                out.durationSeconds = duration.toDouble() / timescale.toDouble()
            }
        } else if (version == 1 && 32 <= end - start) {
            val timescale = readU32BE(b, start + 20)
            val duration = readU64BE(b, start + 24)
            if (timescale > 0L && duration > 0L) {
                out.durationSeconds = duration.toDouble() / timescale.toDouble()
            }
        }
    }

    private fun parseMP4Stsd(b: ByteArray, start: Int, end: Int, out: MutableParsedAudio) {
        if (16 > end - start) return
        val entryCount = readU32BE(b, start + 4)
        if (entryCount < 1L) return
        val entryPos = start + 8
        val hdr = readMp4AtomHeader(b, entryPos, end) ?: return
        val entryEnd = min(end, entryPos + minOf(hdr.totalSize, (end - entryPos).toLong()).toInt())
        val isAlac = matchesAscii(b, hdr.typeOffset, "alac")
        val isMp4a = matchesAscii(b, hdr.typeOffset, "mp4a")
        if (!isAlac && !isMp4a) return

        val bodyStart = entryPos + hdr.headerSize
        if (28 > entryEnd - bodyStart) return
        val soundVersion = readU16BE(b, bodyStart + 8)
        var channels = readU16BE(b, bodyStart + 16)
        var sampleSize = readU16BE(b, bodyStart + 18)
        var sampleRate = (readU32BE(b, bodyStart + 24) ushr 16).toInt()

        var subStart = bodyStart + 28
        if (soundVersion == 1) {
            subStart += 16
        } else if (soundVersion == 2 && 64 <= entryEnd - bodyStart) {
            val srDouble = Double.fromBits(readU64BE(b, bodyStart + 32))
            if (srDouble.isFinite() && srDouble > 0.0) sampleRate = srDouble.roundToInt()
            channels = readU32BE(b, bodyStart + 40).toInt()
            subStart += 36
        }

        if (isAlac) {
            if (subStart < entryEnd) {
                walkMp4Children(b, subStart, entryEnd) { cOff, cStart, cEnd, cTrunc ->
                    if (matchesAscii(b, cOff, "alac") && !cTrunc && 28 <= cEnd - cStart) {
                        val cfg = cStart + 4
                        val bd = u8(b, cfg + 5)
                        val ch = u8(b, cfg + 9)
                        val sr = readU32BE(b, cfg + 20).toInt()
                        if (bd > 0) sampleSize = bd
                        if (ch > 0) channels = ch
                        if (sr > 0) sampleRate = sr
                    }
                }
            }
            if (sampleRate > 0) out.sampleRateHz = sampleRate
            if (sampleSize > 0) out.bitDepth = sampleSize
            if (channels > 0) out.channels = channels
            out.codecLabel = "ALAC"
            out.qualityBadge = formatLosslessQualityBadge(out.bitDepth, out.sampleRateHz, "ALAC")
        } else {
            if (sampleRate > 0) out.sampleRateHz = sampleRate
            if (channels > 0) out.channels = channels
            out.codecLabel = "AAC"
            out.qualityBadge = "AAC · M4A"
        }
    }

    private fun parseMP4Ilst(
        b: ByteArray,
        start: Int,
        end: Int,
        initialAlbumArtist: String?,
        out: MutableParsedAudio
    ): String? {
        var fallbackAlbumArtist = initialAlbumArtist
        walkMp4Children(b, start, end) { itemOff, iStart, iEnd, _ ->
            if (4 > b.size - itemOff) return@walkMp4Children
            val t0 = u8(b, itemOff)
            val t1 = u8(b, itemOff + 1)
            val t2 = u8(b, itemOff + 2)
            val t3 = u8(b, itemOff + 3)

            walkMp4Children(b, iStart, iEnd) { dOff, dStart, dEnd, dTrunc ->
                if (dTrunc || !matchesAscii(b, dOff, "data") || 8 >= dEnd - dStart) return@walkMp4Children
                val typeIndicator = readU32BE(b, dStart)
                val valStart = dStart + 8
                val valLen = dEnd - valStart
                if (valLen <= 0) return@walkMp4Children

                if (t0 == 0x63 && t1 == 0x6F && t2 == 0x76 && t3 == 0x72) { // covr
                    if (out.rawArtwork == null) {
                        out.rawArtwork = b.copyOfRange(valStart, dEnd)
                    }
                    return@walkMp4Children
                }

                val decoded = (if (typeIndicator == 2L) {
                    String(b, valStart, valLen, Charsets.UTF_16BE)
                } else {
                    String(b, valStart, valLen, Charsets.UTF_8)
                }).trim().takeIf { it.isNotEmpty() } ?: return@walkMp4Children

                if (t0 == 0xA9 && t1 == 0x6E && t2 == 0x61 && t3 == 0x6D) {
                    if (out.title == null) out.title = decoded
                } else if (t0 == 0xA9 && t1 == 0x41 && t2 == 0x52 && t3 == 0x54) {
                    if (out.artist == null) out.artist = decoded
                } else if (t0 == 0x61 && t1 == 0x41 && t2 == 0x52 && t3 == 0x54) {
                    if (fallbackAlbumArtist == null) fallbackAlbumArtist = decoded
                } else if (t0 == 0xA9 && t1 == 0x61 && t2 == 0x6C && t3 == 0x62) {
                    if (out.album == null) out.album = decoded
                } else if (t0 == 0xA9 && t1 == 0x6C && t2 == 0x79 && t3 == 0x72) {
                    if (out.embeddedLyrics == null) out.embeddedLyrics = decoded
                }
            }
        }
        return fallbackAlbumArtist
    }
}

@OptIn(UnstableApi::class)
class CloudTuneCacheDataSource(
    private val runtime: CloudTuneAppRuntime
) : BaseDataSource(true) {
    private var currentUri: Uri? = null
    private var activeLease: LocalStreamServer.InProcessStreamLease? = null
    private var activeSession: MediaCacheSession? = null
    private var localFileRaf: RandomAccessFile? = null
    private var cursorOffset: Long = 0L
    private var endOffsetExclusive: Long? = null
    private var deliveredStorageEpoch: Long? = null
    private var opened: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        val openStartNs = System.nanoTime()
        deliveredStorageEpoch = null
        transferInitializing(dataSpec)
        val uri = dataSpec.uri
        if (uri.scheme != "cloudtune" || uri.host != "stream") {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "cache",
                op = "ds_open",
                hostCategoryOverride = "local-stream",
                reasonCode = "PROTOCOL_INVALID"
            )
            throw IOException("不支持的流协议: ${uri.scheme}")
        }
        val segments = uri.pathSegments
        if (segments.size < 2) {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "cache",
                op = "ds_open",
                hostCategoryOverride = "local-stream",
                reasonCode = "PROTOCOL_INVALID"
            )
            throw IOException("无效的 cloudtune 流路径")
        }
        val accountHash = segments[0]
        val token = segments[1]
        val lease = runtime.acquireInProcessStreamLease(accountHash, token) ?: run {
            CloudTuneDiagLog.record(
                level = CloudTuneDiagLog.Level.WARN,
                stage = "cache",
                op = "ds_open",
                hostCategoryOverride = "local-stream",
                reasonCode = "LEASE_INVALID"
            )
            throw IOException("媒体流令牌已失效或已切换账号")
        }
        activeLease = lease
        currentUri = uri

        try {
            val reg = lease.registration
            val cm = lease.cacheManager
            val cached = cm.existingCachedFile(reg.trackId, expectedSizeBytes = reg.expectedSize.takeIf { it > 0L })
            if (cached != null && cached.isFile && cached.length() > 0L) {
                val raf = RandomAccessFile(cached, "r")
                val fileLen = try {
                    raf.length()
                } catch (t: Throwable) {
                    runCatching { raf.close() }
                    throw if (t is IOException) t else IOException(t.message ?: "读取本地缓存长度失败", t)
                }
                if (lease.isClosedOrRevoked) {
                    runCatching { raf.close() }
                    throw IOException("媒体流令牌已失效")
                }
                if (dataSpec.position < 0L || dataSpec.position > fileLen) {
                    runCatching { raf.close() }
                    throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
                }
                try {
                    raf.seek(dataSpec.position)
                } catch (t: Throwable) {
                    runCatching { raf.close() }
                    throw if (t is IOException) t else IOException(t.message ?: "定位本地缓存失败", t)
                }
                localFileRaf = raf
                cursorOffset = dataSpec.position
                val actualReadable = (fileLen - dataSpec.position).coerceAtLeast(0L)
                val internalCap = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                    minOf(dataSpec.length, actualReadable)
                } else {
                    actualReadable
                }
                endOffsetExclusive = dataSpec.position + internalCap
                opened = true
                transferStarted(dataSpec)
                return if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else actualReadable
            }

            if (dataSpec.position < 0L) {
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            val session = lease.bindAndAttachSession(dataSpec.position)
            activeSession = session
            if (session.knownTotalSize == null || session.knownSupportsRange == null) {
                session.ensureMetadataProbedBlocking(
                    isLeaseRevoked = { lease.isClosedOrRevoked },
                    registerCancelHook = { cb -> lease.registerRevokeHook(cb) }
                )
            }
            if (lease.isClosedOrRevoked || session.isSessionRevoked) {
                throw IOException("媒体流令牌已失效")
            }
            val total = session.knownTotalSize
            if (total != null && dataSpec.position > total) {
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            // Note: even when upstream is 200-only (knownSupportsRange == false) and dataSpec.position > 0,
            // MediaCacheSession seamlessly serves local intervals or runs sequential skip-from-0 recovery.
            cursorOffset = dataSpec.position
            val boundedEnd = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                if (Long.MAX_VALUE - dataSpec.position < dataSpec.length) {
                    Long.MAX_VALUE
                } else {
                    dataSpec.position + dataSpec.length
                }
            } else {
                null
            }
            endOffsetExclusive = when {
                boundedEnd != null && total != null -> minOf(boundedEnd, total)
                boundedEnd != null -> boundedEnd
                else -> total
            }
            val returnLen: Long = when {
                dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                total != null -> (total - dataSpec.position).coerceAtLeast(0L)
                else -> C.LENGTH_UNSET.toLong()
            }
            opened = true
            transferStarted(dataSpec)
            return returnLen
        } catch (t: Throwable) {
            if (t !is CancellationException) {
                val durMs = ((System.nanoTime() - openStartNs) / 1_000_000L).coerceAtLeast(0L)
                val reason = if (t !is DataSourceException && lease.isClosedOrRevoked) {
                    "LEASE_INVALID"
                } else {
                    CloudTuneDiagLog.classifyThrowableReason(t)
                }
                CloudTuneDiagLog.record(
                    level = CloudTuneDiagLog.Level.WARN,
                    stage = "cache",
                    op = "ds_open",
                    hostCategoryOverride = "local-stream",
                    httpStatus = CloudTuneDiagLog.extractHttpStatus(t),
                    reasonCode = reason,
                    exc = CloudTuneDiagLog.describeExceptionChain(t),
                    durMs = durMs,
                    fileExt = CloudTuneDiagLog.safeFileExt(lease.registration.fileName)
                )
            }
            currentUri = null
            activeSession = null
            activeLease = null
            deliveredStorageEpoch = null
            runCatching { localFileRaf?.close() }
            localFileRaf = null
            runCatching { lease.close() }
            throw if (t is IOException) t else IOException(t.message ?: "打开流失败", t)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val lease = activeLease
        if (lease != null && lease.isClosedOrRevoked) {
            throw IOException("媒体流令牌已失效")
        }
        val endExcl = endOffsetExclusive
        if (endExcl != null && cursorOffset >= endExcl) {
            return C.RESULT_END_OF_INPUT
        }
        val maxToRead = if (endExcl != null) {
            minOf(length.toLong(), endExcl - cursorOffset).toInt()
        } else {
            length
        }

        val raf = localFileRaf
        if (raf != null) {
            val n = raf.read(buffer, offset, maxToRead)
            if (n < 0) return C.RESULT_END_OF_INPUT
            cursorOffset += n.toLong()
            bytesTransferred(n)
            return n
        }

        val session = activeSession ?: throw IOException("流会话未打开")
        val n = session.readThroughSessionBlocking(
            offset = cursorOffset,
            dest = buffer,
            destOffset = offset,
            maxLength = maxToRead,
            windowCapEnd = endExcl,
            isLeaseRevoked = lease?.let { l -> { l.isClosedOrRevoked } },
            registerCancelHook = lease?.let { l -> { cb -> l.registerRevokeHook(cb) } },
            expectedDeliveredEpoch = deliveredStorageEpoch,
            onEpochObserved = { ep -> if (deliveredStorageEpoch == null) deliveredStorageEpoch = ep }
        )
        if (n < 0) return C.RESULT_END_OF_INPUT
        cursorOffset += n.toLong()
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        currentUri = null
        val raf = localFileRaf
        localFileRaf = null
        activeSession = null
        deliveredStorageEpoch = null
        val lease = activeLease
        activeLease = null
        try {
            runCatching { raf?.close() }
            runCatching { lease?.close() }
        } finally {
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

@OptIn(UnstableApi::class)
class CloudTuneMediaDataSourceFactory(
    context: Context,
    private val runtime: CloudTuneAppRuntime
) : DataSource.Factory {
    private val defaultFactory = DefaultDataSource.Factory(context.applicationContext)

    override fun createDataSource(): DataSource = object : DataSource {
        private val transferListeners = ArrayList<androidx.media3.datasource.TransferListener>(2)
        private var activeDelegate: DataSource? = null

        override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
            transferListeners.add(transferListener)
            activeDelegate?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val scheme = dataSpec.uri.scheme?.lowercase(Locale.US)
            val delegate: DataSource = when (scheme) {
                "cloudtune" -> CloudTuneCacheDataSource(runtime)
                "file", null, "" -> FileDataSource()
                else -> defaultFactory.createDataSource()
            }
            for (listener in transferListeners) {
                delegate.addTransferListener(listener)
            }
            activeDelegate = delegate
            return delegate.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val d = activeDelegate ?: throw IOException("DataSource not opened")
            return d.read(buffer, offset, length)
        }

        override fun getUri(): Uri? = activeDelegate?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            activeDelegate?.responseHeaders ?: emptyMap()

        override fun close() {
            val d = activeDelegate
            activeDelegate = null
            d?.close()
        }
    }
}

@OptIn(UnstableApi::class)
class CloudTuneLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val err = loadErrorInfo.exception
        if (RecoveryRetryPolicy.isTerminalNonRetryableError(err)) {
            return C.TIME_UNSET
        }
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is Loader.UnexpectedLoaderException ||
                cur is HttpDataSource.CleartextNotPermittedException ||
                cur is ParserException
            ) {
                return C.TIME_UNSET
            }
            if (cur is DataSourceException && cur.reason == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE) {
                return C.TIME_UNSET
            }
            val next = cur.cause
            if (next === cur) break
            cur = next
            depth += 1
        }
        val msg = err.message.orEmpty()
        if (msg.contains("已失效") || msg.contains("已取消") || msg.contains("已切换账号")) {
            return C.TIME_UNSET
        }
        if (loadErrorInfo.errorCount > MAX_LOAD_RETRIES) {
            return C.TIME_UNSET
        }
        // No deadline from loadDurationMs: one progressive load task spans the whole track and its
        // clock is never reset by retries, so any elapsed-time cap turns late blips into fatal errors.
        return RecoveryRetryPolicy.backoffDelayMillis(
            attempt = loadErrorInfo.errorCount,
            baseMs = 300L,
            maxMs = 3_000L,
            remainingDeadlineMs = Long.MAX_VALUE
        ) ?: C.TIME_UNSET
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = MAX_LOAD_RETRIES

    companion object {
        // Media3 resets the error count to 1 (not 0) after a retry that made progress.
        private const val MAX_LOAD_RETRIES = 2
    }
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var exoPlayer: ExoPlayer? = null
    internal val activePlayerForTest: ExoPlayer? get() = exoPlayer
    private var boundRuntime: CloudTuneAppRuntime? = null
    private var mediaSession: MediaSession? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val registeredListeners = CopyOnWriteArraySet<Player.Listener>()

    override fun onCreate() {
        super.onCreate()
        val runtime = CloudTuneAppRuntime.getOrCreate(applicationContext)
        boundRuntime = runtime
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(applicationContext)
                .build()
                .apply {
                    setSmallIcon(R.drawable.ic_stat_cloudtune)
                }
        )

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 60_000,
                /* maxBufferMs = */ 180_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 2_500
            )
            .setTargetBufferBytes(32 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val rawPlayer = ExoPlayer.Builder(this, CloudTuneRenderersFactory(applicationContext))
            .setMediaSourceFactory(runtime.createMediaSourceFactory(applicationContext))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        exoPlayer = rawPlayer
        runtime.bindRawServicePlayer(rawPlayer)

        val forwardingPlayer = object : ForwardingPlayer(rawPlayer) {
            override fun addListener(listener: Player.Listener) {
                registeredListeners.add(listener)
                super.addListener(listener)
            }

            override fun removeListener(listener: Player.Listener) {
                registeredListeners.remove(listener)
                super.removeListener(listener)
            }

            override fun getAvailableCommands(): Player.Commands {
                val builder = super.getAvailableCommands().buildUpon()
                if (PlaybackSessionBridge.canSkipNext) {
                    builder.add(Player.COMMAND_SEEK_TO_NEXT)
                    builder.add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                } else {
                    builder.remove(Player.COMMAND_SEEK_TO_NEXT)
                    builder.remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                }
                if (PlaybackSessionBridge.canSkipPrevious) {
                    builder.add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    builder.add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                } else {
                    builder.remove(Player.COMMAND_SEEK_TO_PREVIOUS)
                    builder.remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                }
                return builder.build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                return when (command) {
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> PlaybackSessionBridge.canSkipNext
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> PlaybackSessionBridge.canSkipPrevious
                    else -> super.isCommandAvailable(command)
                }
            }

            override fun hasNextMediaItem(): Boolean = PlaybackSessionBridge.canSkipNext

            override fun hasPreviousMediaItem(): Boolean = PlaybackSessionBridge.canSkipPrevious

            override fun seekToNext() {
                PlaybackSessionBridge.onSkipNext?.invoke() ?: super.seekToNext()
            }

            override fun seekToNextMediaItem() {
                PlaybackSessionBridge.onSkipNext?.invoke() ?: super.seekToNextMediaItem()
            }

            override fun seekToPrevious() {
                PlaybackSessionBridge.onSkipPrevious?.invoke() ?: super.seekToPrevious()
            }

            override fun seekToPreviousMediaItem() {
                PlaybackSessionBridge.onSkipPrevious?.invoke() ?: super.seekToPreviousMediaItem()
            }
        }

        PlaybackSessionBridge.onQueueAvailabilityChanged = {
            mainHandler.post {
                val cmds = forwardingPlayer.availableCommands
                for (listener in registeredListeners) {
                    listener.onAvailableCommandsChanged(cmds)
                }
            }
        }

        val sessionActivityIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val sessionPendingIntent = PendingIntent.getActivity(
            this,
            0,
            sessionActivityIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val sessionCallback = object : MediaSession.Callback {
            override fun onPlaybackResumption(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                isForPlayback: Boolean
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                val restored = runtime.preparePlaybackResumptionSnapshot(isForPlayback = isForPlayback)
                return if (restored != null) {
                    Futures.immediateFuture(restored)
                } else {
                    Futures.immediateFailedFuture(UnsupportedOperationException("无可恢复的播放进度"))
                }
            }
        }

        mediaSession = MediaSession.Builder(this, forwardingPlayer)
            .setSessionActivity(sessionPendingIntent)
            .setCallback(sessionCallback)
            .build()
        runtime.bindSkipBridge()
        runtime.bootstrap()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        boundRuntime?.persistActiveResumptionFromPlayer(exoPlayer, force = true)
        val player = mediaSession?.player
        val runtimeActive = boundRuntime?.hasActiveOrRecoveringPlayback() == true
        val playerActive = player != null &&
            player.playWhenReady &&
            player.mediaItemCount > 0 &&
            player.playbackState != Player.STATE_ENDED
        if (!runtimeActive && !playerActive) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        val rawPlayer = exoPlayer
        boundRuntime?.persistActiveResumptionFromPlayer(rawPlayer, force = true)
        boundRuntime?.unbindRawServicePlayer(rawPlayer)
        boundRuntime = null
        PlaybackSessionBridge.onQueueAvailabilityChanged = null
        PlaybackSessionBridge.onSkipNext = null
        PlaybackSessionBridge.onSkipPrevious = null
        registeredListeners.clear()
        mediaSession?.release()
        mediaSession = null
        rawPlayer?.release()
        exoPlayer = null
        super.onDestroy()
    }
}

object QrCodeHelper {
    private const val QR_DARK_PINE = 0xFF13271F.toInt()
    private const val QR_WARM_LIGHT = 0xFFF6F1E8.toInt()

    /** Fixed `#13271F` modules on `#F6F1E8` warm light substrate across both light and dark themes. */
    fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap? {
        if (content.isBlank() || sizePx <= 0) return null
        return runCatching {
            val modules = QrByteEncoder.encodeUtf8(content)
            val qrDim = modules.size
            val quietZone = 2
            val fullDim = qrDim + quietZone * 2
            val pixels = IntArray(sizePx * sizePx) { QR_WARM_LIGHT }
            val scale = sizePx / fullDim
            if (scale >= 1) {
                val renderedSize = fullDim * scale
                val marginOffset = (sizePx - renderedSize) / 2
                for (my in 0 until qrDim) {
                    val rowModules = modules[my]
                    val startY = marginOffset + (my + quietZone) * scale
                    for (mx in 0 until qrDim) {
                        if (!rowModules[mx]) continue
                        val startX = marginOffset + (mx + quietZone) * scale
                        for (dy in 0 until scale) {
                            val rowBase = (startY + dy) * sizePx + startX
                            for (dx in 0 until scale) {
                                pixels[rowBase + dx] = QR_DARK_PINE
                            }
                        }
                    }
                }
            } else {
                for (py in 0 until sizePx) {
                    val my = (py * fullDim) / sizePx - quietZone
                    if (my !in 0 until qrDim) continue
                    val rowModules = modules[my]
                    val rowBase = py * sizePx
                    for (px in 0 until sizePx) {
                        val mx = (px * fullDim) / sizePx - quietZone
                        if (mx in 0 until qrDim && rowModules[mx]) {
                            pixels[rowBase + px] = QR_DARK_PINE
                        }
                    }
                }
            }
            Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
            }
        }.getOrNull()
    }

    fun saveQrBitmapToGallery(context: Context, bitmap: Bitmap): Boolean {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "CloudTune_Tianyi_QR_${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/CloudTune")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = runCatching {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull() ?: return false
        var published = false
        return try {
            val compressed = resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            } ?: false
            if (!compressed) return false
            val publishValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            published = resolver.update(uri, publishValues, null, null) > 0
            published
        } catch (_: Throwable) {
            false
        } finally {
            if (!published) {
                runCatching { resolver.delete(uri, null, null) }
            }
        }
    }
}

data class LyricsLine(
    val id: Int,
    val startTimeSeconds: Double?,
    val primaryText: String,
    val secondaryText: String? = null
)

data class LyricsDocument(
    val isSynchronized: Boolean,
    val lines: List<LyricsLine>,
    val offsetSeconds: Double = 0.0
) {
    fun activeLineIndex(playbackSeconds: Double): Int? {
        if (!isSynchronized || lines.isEmpty() || !playbackSeconds.isFinite()) return null
        val target = playbackSeconds + 0.08
        var low = 0
        var high = lines.lastIndex
        var matched: Int? = null
        while (low <= high) {
            val mid = low + (high - low) / 2
            val t = lines[mid].startTimeSeconds
            if (t == null) {
                high = mid - 1
                continue
            }
            if (t <= target) {
                matched = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return matched
    }

    companion object {
        val empty = LyricsDocument(isSynchronized = false, lines = emptyList(), offsetSeconds = 0.0)
    }
}

object LyricsParser {
    private val leadingTimeTagRegex = Regex(
        """^\[(\d{1,3}):(\d{2})(?::(\d{2})\.(\d{1,3})|\.(\d{1,3})|:(\d{1,3}))?\]"""
    )
    private val metaTagRegex = Regex("""^\[([A-Za-z_][A-Za-z0-9_-]*):(.*)\]$""")

    fun parse(bytes: ByteArray): LyricsDocument {
        if (bytes.isEmpty()) return LyricsDocument.empty
        return parse(decodeLyricsBytes(bytes))
    }

    fun parse(rawText: String): LyricsDocument {
        val cleanedInput = rawText
            .replace("\uFEFF", "")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        if (cleanedInput.isBlank()) return LyricsDocument.empty

        class RawTimedEntry(val rawTime: Double, val order: Int, val text: String)

        var offsetSeconds = 0.0
        val timedEntries = ArrayList<RawTimedEntry>()
        val plainLines = ArrayList<String>()
        var nextOrder = 0

        for (line in cleanedInput.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue

            val metaMatch = metaTagRegex.matchEntire(trimmed)
            if (metaMatch != null) {
                val key = metaMatch.groupValues[1].lowercase(Locale.ROOT)
                if (key == "offset") {
                    val ms = metaMatch.groupValues[2].trim().toDoubleOrNull()
                    if (ms != null && ms.isFinite()) {
                        offsetSeconds = ms / 1000.0
                    }
                }
                continue
            }

            var cursor = line
            val timestamps = ArrayList<Double>(2)
            while (true) {
                val leadingTrimmed = cursor.trimStart(' ', '\t')
                val m = leadingTimeTagRegex.find(leadingTrimmed) ?: break
                val ts = extractTimestampSeconds(m) ?: break
                timestamps.add(ts)
                cursor = leadingTrimmed.substring(m.range.last + 1)
            }

            if (timestamps.isNotEmpty()) {
                val body = cursor.trim()
                if (body.isNotEmpty()) {
                    for (ts in timestamps) {
                        timedEntries.add(RawTimedEntry(ts, nextOrder++, body))
                    }
                }
            } else {
                plainLines.add(trimmed)
            }
        }

        if (timedEntries.isEmpty()) {
            val unsynced = plainLines.mapIndexed { idx, text ->
                LyricsLine(id = idx, startTimeSeconds = null, primaryText = text, secondaryText = null)
            }
            return LyricsDocument(isSynchronized = false, lines = unsynced, offsetSeconds = offsetSeconds)
        }

        class ShiftedEntry(val time: Double, val order: Int, val text: String)
        val adjusted = timedEntries.map { e ->
            ShiftedEntry(max(0.0, e.rawTime - offsetSeconds), e.order, e.text)
        }.sortedWith { a, b ->
            if (abs(a.time - b.time) >= 1e-6) {
                a.time.compareTo(b.time)
            } else {
                a.order.compareTo(b.order)
            }
        }

        class MergedEntry(val time: Double, val primary: String, var secondary: String? = null)
        val merged = ArrayList<MergedEntry>(adjusted.size)
        for (item in adjusted) {
            val prev = merged.lastOrNull()
            if (prev != null && abs(item.time - prev.time) < 0.01) {
                if (item.text != prev.primary) {
                    val existingSec = prev.secondary
                    if (existingSec == null) {
                        prev.secondary = item.text
                    } else if (existingSec != item.text) {
                        prev.secondary = "$existingSec\n${item.text}"
                    }
                }
            } else {
                merged.add(MergedEntry(item.time, item.text, null))
            }
        }

        val finalLines = merged.mapIndexed { idx, entry ->
            LyricsLine(
                id = idx,
                startTimeSeconds = entry.time,
                primaryText = entry.primary,
                secondaryText = entry.secondary
            )
        }
        return LyricsDocument(isSynchronized = true, lines = finalLines, offsetSeconds = offsetSeconds)
    }

    private fun extractTimestampSeconds(match: MatchResult): Double? {
        fun parseFrac(s: String): Double {
            val v = s.toDoubleOrNull() ?: return 0.0
            return when (s.length) {
                1 -> v / 10.0
                2 -> v / 100.0
                else -> v / 1000.0
            }
        }
        val g1 = match.groups[1]?.value?.toDoubleOrNull() ?: return null
        val g2 = match.groups[2]?.value?.toDoubleOrNull() ?: return null
        val g3 = match.groups[3]?.value?.toDoubleOrNull()
        val g4 = match.groups[4]?.value
        if (g3 != null && g4 != null) {
            return g1 * 3600.0 + g2 * 60.0 + g3 + parseFrac(g4)
        }
        val g5 = match.groups[5]?.value
        if (g5 != null) {
            return g1 * 60.0 + g2 + parseFrac(g5)
        }
        val g6 = match.groups[6]?.value
        if (g6 != null) {
            return g1 * 60.0 + g2 + parseFrac(g6)
        }
        return g1 * 60.0 + g2
    }

    private fun decodeLyricsBytes(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            tryStrictDecode(bytes, 3, bytes.size - 3, Charsets.UTF_8)?.let { return it }
        }
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            }
        }
        val hasNull = bytes.any { it.toInt() == 0 }
        if (!hasNull) {
            tryStrictDecode(bytes, 0, bytes.size, Charsets.UTF_8)?.let { return it }
        } else if (bytes.size >= 4 && bytes.size % 2 == 0) {
            val sampleLen = min(bytes.size, 32)
            var evenZeroes = 0
            var oddZeroes = 0
            for (i in 0 until sampleLen step 2) {
                if (bytes[i].toInt() == 0) evenZeroes++
                if (i + 1 < sampleLen && bytes[i + 1].toInt() == 0) oddZeroes++
            }
            if (oddZeroes >= 3) return String(bytes, Charsets.UTF_16LE)
            if (evenZeroes >= 3) return String(bytes, Charsets.UTF_16BE)
        }
        for (charsetName in listOf("GB18030", "GBK")) {
            val cs = runCatching { Charset.forName(charsetName) }.getOrNull() ?: continue
            tryStrictDecode(bytes, 0, bytes.size, cs)?.let { return it }
        }
        return String(bytes, Charsets.UTF_8)
    }
}

data class ArtworkRGBColor(
    val r: Double,
    val g: Double,
    val b: Double
)

data class ArtworkPalette(
    val primary: ArtworkRGBColor,
    val secondary: ArtworkRGBColor,
    val accent: ArtworkRGBColor
) {
    companion object {
        val emeraldStudioDefault = ArtworkPalette(
            primary = ArtworkRGBColor(0x18 / 255.0, 0x45 / 255.0, 0x39 / 255.0),
            secondary = ArtworkRGBColor(0x0D / 255.0, 0x26 / 255.0, 0x20 / 255.0),
            accent = ArtworkRGBColor(0x58 / 255.0, 0xA8 / 255.0, 0x8F / 255.0)
        )
    }
}

object ArtworkPaletteExtractor {
    private const val SAMPLE_GRID_SIZE = 24

    fun extract(bytes: ByteArray?): ArtworkPalette {
        if (bytes == null || bytes.isEmpty()) return ArtworkPalette.emeraldStudioDefault
        val decoded = AudioMetadataHelper.decodeSampledBitmap(bytes, maxDimensionPx = 64)
            ?: return ArtworkPalette.emeraldStudioDefault
        return try {
            extractFromBitmap(decoded)
        } finally {
            decoded.recycle()
        }
    }

    fun extractFromBitmap(bitmap: Bitmap?): ArtworkPalette {
        if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0) {
            return ArtworkPalette.emeraldStudioDefault
        }
        val dim = SAMPLE_GRID_SIZE
        val scaled = if (bitmap.width == dim && bitmap.height == dim) {
            bitmap
        } else {
            runCatching { Bitmap.createScaledBitmap(bitmap, dim, dim, true) }.getOrNull()
                ?: return ArtworkPalette.emeraldStudioDefault
        }
        val pixels = IntArray(dim * dim)
        try {
            scaled.getPixels(pixels, 0, dim, 0, 0, dim, dim)
        } catch (_: Throwable) {
            return ArtworkPalette.emeraldStudioDefault
        } finally {
            if (scaled !== bitmap) {
                scaled.recycle()
            }
        }

        class HueBucket {
            var weight = 0.0
            var rSum = 0.0
            var gSum = 0.0
            var bSum = 0.0
        }

        val buckets = Array(12) { HueBucket() }
        var totalWeight = 0.0
        var allR = 0.0
        var allG = 0.0
        var allB = 0.0
        var validPixels = 0
        val hsl = DoubleArray(3)

        for (argb in pixels) {
            val a = ((argb ushr 24) and 0xFF) / 255.0
            if (a < 0.35) continue
            val r = ((argb ushr 16) and 0xFF) / 255.0
            val g = ((argb ushr 8) and 0xFF) / 255.0
            val b = (argb and 0xFF) / 255.0
            allR += r
            allG += g
            allB += b
            validPixels++

            rgbToHsl(r, g, b, hsl)
            val h = hsl[0]
            val s = hsl[1]
            val l = hsl[2]
            if (s < 0.12 || l < 0.06 || l > 0.94) continue
            val midLightFactor = (1.0 - abs(l - 0.50) * 1.4).coerceIn(0.15, 1.0)
            val weight = (0.35 + s * 0.65) * midLightFactor
            val bIdx = ((h / 30.0).toInt() % 12).coerceIn(0, 11)
            val bucket = buckets[bIdx]
            bucket.weight += weight
            bucket.rSum += r * weight
            bucket.gSum += g * weight
            bucket.bSum += b * weight
            totalWeight += weight
        }

        if (validPixels == 0) return ArtworkPalette.emeraldStudioDefault

        if (totalWeight < 1.5) {
            rgbToHsl(allR / validPixels, allG / validPixels, allB / validPixels, hsl)
            val toneH = if (hsl[1] > 0.03) hsl[0] else 164.0
            val toneS = (hsl[1] + 0.08).coerceIn(0.10, 0.24)
            return ArtworkPalette(
                primary = hslToRgb(toneH, toneS, (hsl[2] * 0.45).coerceIn(0.18, 0.28)),
                secondary = hslToRgb((toneH + 16.0) % 360.0, toneS * 0.85, 0.12),
                accent = hslToRgb(toneH, (toneS + 0.14).coerceAtMost(0.38), 0.64)
            )
        }

        var bestIdx = 0
        for (i in 1 until buckets.size) {
            if (buckets[i].weight > buckets[bestIdx].weight) bestIdx = i
        }
        val best = buckets[bestIdx]
        rgbToHsl(best.rSum / best.weight, best.gSum / best.weight, best.bSum / best.weight, hsl)
        val h1 = hsl[0]
        val s1 = hsl[1]
        val l1 = hsl[2]

        var secondIdx = -1
        var secondWeight = 0.0
        for (i in buckets.indices) {
            if (i == bestIdx) continue
            val dist = min(abs(i - bestIdx), 12 - abs(i - bestIdx))
            if (dist >= 1 && buckets[i].weight > secondWeight) {
                secondWeight = buckets[i].weight
                secondIdx = i
            }
        }

        val h2: Double
        val s2: Double
        val l2: Double
        if (secondIdx >= 0 && secondWeight >= best.weight * 0.14) {
            val sec = buckets[secondIdx]
            rgbToHsl(sec.rSum / sec.weight, sec.gSum / sec.weight, sec.bSum / sec.weight, hsl)
            h2 = hsl[0]
            s2 = hsl[1]
            l2 = hsl[2]
        } else {
            h2 = (h1 + 20.0) % 360.0
            s2 = s1 * 0.85
            l2 = l1 * 0.72
        }

        return ArtworkPalette(
            primary = hslToRgb(h1, s1.coerceIn(0.28, 0.78), (l1 * 0.62).coerceIn(0.18, 0.34)),
            secondary = hslToRgb(h2, s2.coerceIn(0.22, 0.68), (l2 * 0.45).coerceIn(0.09, 0.20)),
            accent = hslToRgb(h1, s1.coerceIn(0.45, 0.85), max(l1, 0.62).coerceIn(0.58, 0.74))
        )
    }

    private fun rgbToHsl(r: Double, g: Double, b: Double, out: DoubleArray) {
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val l = (maxC + minC) * 0.5
        val delta = maxC - minC
        if (delta <= 1e-6) {
            out[0] = 0.0
            out[1] = 0.0
            out[2] = l
            return
        }
        val s = delta / (1.0 - abs(2.0 * l - 1.0))
        var h = when (maxC) {
            r -> 60.0 * (((g - b) / delta) % 6.0)
            g -> 60.0 * (((b - r) / delta) + 2.0)
            else -> 60.0 * (((r - g) / delta) + 4.0)
        }
        if (h < 0.0) h += 360.0
        out[0] = h
        out[1] = s.coerceIn(0.0, 1.0)
        out[2] = l.coerceIn(0.0, 1.0)
    }

    private fun hslToRgb(h: Double, s: Double, l: Double): ArtworkRGBColor {
        val ch = ((h % 360.0) + 360.0) % 360.0
        val cs = s.coerceIn(0.0, 1.0)
        val cl = l.coerceIn(0.0, 1.0)
        val c = (1.0 - abs(2.0 * cl - 1.0)) * cs
        val x = c * (1.0 - abs(((ch / 60.0) % 2.0) - 1.0))
        val m = cl - c * 0.5
        val (r1, g1, b1) = when {
            ch < 60.0 -> Triple(c, x, 0.0)
            ch < 120.0 -> Triple(x, c, 0.0)
            ch < 180.0 -> Triple(0.0, c, x)
            ch < 240.0 -> Triple(0.0, x, c)
            ch < 300.0 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        return ArtworkRGBColor(
            r = (r1 + m).coerceIn(0.0, 1.0),
            g = (g1 + m).coerceIn(0.0, 1.0),
            b = (b1 + m).coerceIn(0.0, 1.0)
        )
    }
}
