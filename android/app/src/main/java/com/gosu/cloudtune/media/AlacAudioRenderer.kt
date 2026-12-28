package com.gosu.cloudtune.media

import android.content.Context
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import java.nio.ByteOrder

@OptIn(UnstableApi::class)
class AlacDecoderException : DecoderException {
    val reasonCode: String

    constructor(message: String, reasonCode: String = "ALAC_DECODE_ERROR") : super(message) {
        this.reasonCode = reasonCode
    }

    constructor(message: String, cause: Throwable, reasonCode: String = "ALAC_DECODE_ERROR") : super(message, cause) {
        this.reasonCode = reasonCode
    }
}

data class AlacConfig(
    val frameLength: Int,
    val compatibleVersion: Int,
    val bitDepth: Int,
    val pb: Int,
    val mb: Int,
    val kb: Int,
    val channels: Int,
    val maxRun: Int,
    val maxFrameBytes: Int,
    val avgBitRate: Int,
    val sampleRate: Int
) {
    val pcmEncoding: Int
        get() = when (bitDepth) {
            16 -> C.ENCODING_PCM_16BIT
            20, 24 -> C.ENCODING_PCM_24BIT
            32 -> C.ENCODING_PCM_32BIT
            else -> C.ENCODING_INVALID
        }

    val outputBytesPerSample: Int
        get() = when (bitDepth) {
            16 -> 2
            20, 24 -> 3
            32 -> 4
            else -> 0
        }

    companion object {
        const val MAX_FRAME_LENGTH = 65_536
        const val MAX_CHANNELS = 8
        const val MAX_SAMPLE_RATE = 384_000
        private val SUPPORTED_BIT_DEPTHS = intArrayOf(16, 20, 24, 32)

        @OptIn(UnstableApi::class)
        fun fromFormat(format: Format): AlacConfig? {
            for (initBytes in format.initializationData) {
                parse(initBytes, format.sampleRate)?.let { return it }
            }
            return null
        }

        fun parse(bytes: ByteArray, fallbackSampleRate: Int = Format.NO_VALUE): AlacConfig? {
            val cookieOffset = when {
                bytes.size >= 48 &&
                    bytes[4] == 'f'.code.toByte() &&
                    bytes[5] == 'r'.code.toByte() &&
                    bytes[6] == 'm'.code.toByte() &&
                    bytes[7] == 'a'.code.toByte() &&
                    bytes[8] == 'a'.code.toByte() &&
                    bytes[9] == 'l'.code.toByte() &&
                    bytes[10] == 'a'.code.toByte() &&
                    bytes[11] == 'c'.code.toByte() &&
                    bytes[16] == 'a'.code.toByte() &&
                    bytes[17] == 'l'.code.toByte() &&
                    bytes[18] == 'a'.code.toByte() &&
                    bytes[19] == 'c'.code.toByte() -> {
                    val fullBoxVersion = bytes[20].toInt() and 0xFF
                    if (fullBoxVersion != 0) return null
                    24
                }
                bytes.size >= 36 &&
                    bytes[4] == 'a'.code.toByte() &&
                    bytes[5] == 'l'.code.toByte() &&
                    bytes[6] == 'a'.code.toByte() &&
                    bytes[7] == 'c'.code.toByte() -> {
                    val fullBoxVersion = bytes[8].toInt() and 0xFF
                    if (fullBoxVersion != 0) return null
                    12
                }
                bytes.size >= 28 && readU32BE(bytes, 0) == 0L -> 4
                bytes.size >= 24 -> 0
                else -> return null
            }
            if (bytes.size - cookieOffset < 24) return null

            val frameLenLong = readU32BE(bytes, cookieOffset)
            if (frameLenLong !in 1L..MAX_FRAME_LENGTH.toLong()) return null
            val compatVersion = bytes[cookieOffset + 4].toInt() and 0xFF
            if (compatVersion != 0) return null
            val bitDepth = bytes[cookieOffset + 5].toInt() and 0xFF
            if (SUPPORTED_BIT_DEPTHS.none { it == bitDepth }) return null
            val pb = bytes[cookieOffset + 6].toInt() and 0xFF
            val mb = bytes[cookieOffset + 7].toInt() and 0xFF
            val kb = bytes[cookieOffset + 8].toInt() and 0xFF
            if (kb > 31) return null
            val channels = bytes[cookieOffset + 9].toInt() and 0xFF
            if (channels !in 1..MAX_CHANNELS) return null
            val maxRun = readU16BE(bytes, cookieOffset + 10)
            val maxFrameBytes = readU32BE(bytes, cookieOffset + 12).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val avgBitRate = readU32BE(bytes, cookieOffset + 16).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val rawSampleRate = readU32BE(bytes, cookieOffset + 20)
            val resolvedSampleRate = when {
                rawSampleRate in 1L..MAX_SAMPLE_RATE.toLong() -> rawSampleRate.toInt()
                rawSampleRate == 0L && fallbackSampleRate in 1..MAX_SAMPLE_RATE -> fallbackSampleRate
                else -> return null
            }
            return AlacConfig(
                frameLength = frameLenLong.toInt(),
                compatibleVersion = compatVersion,
                bitDepth = bitDepth,
                pb = pb,
                mb = mb,
                kb = kb,
                channels = channels,
                maxRun = maxRun,
                maxFrameBytes = maxFrameBytes,
                avgBitRate = avgBitRate,
                sampleRate = resolvedSampleRate
            )
        }

        private fun readU16BE(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

        private fun readU32BE(b: ByteArray, off: Int): Long =
            (((b[off].toLong() and 0xFFL) shl 24) or
                ((b[off + 1].toLong() and 0xFFL) shl 16) or
                ((b[off + 2].toLong() and 0xFFL) shl 8) or
                (b[off + 3].toLong() and 0xFFL)) and 0xFFFF_FFFFL
    }
}

internal class AlacBitReader(
    private var data: ByteArray = ByteArray(0),
    private var baseOffset: Int = 0,
    private var byteLimit: Int = 0
) {
    var bitPosition: Long = 0L
        private set
    private var totalBits: Long = 0L

    fun reset(bytes: ByteArray, offset: Int, length: Int) {
        data = bytes
        baseOffset = offset
        byteLimit = offset + length
        bitPosition = 0L
        totalBits = length.toLong().coerceAtLeast(0L) * 8L
    }

    val remainingBits: Long
        get() = totalBits - bitPosition

    fun peek32(): Int {
        val byteIdx = baseOffset + (bitPosition ushr 3).toInt()
        val bitOff = (bitPosition and 7L).toInt()
        val lim = byteLimit
        val b0 = if (byteIdx < lim) (data[byteIdx].toLong() and 0xFFL) else 0L
        val b1 = if (byteIdx + 1 < lim) (data[byteIdx + 1].toLong() and 0xFFL) else 0L
        val b2 = if (byteIdx + 2 < lim) (data[byteIdx + 2].toLong() and 0xFFL) else 0L
        val b3 = if (byteIdx + 3 < lim) (data[byteIdx + 3].toLong() and 0xFFL) else 0L
        val b4 = if (byteIdx + 4 < lim) (data[byteIdx + 4].toLong() and 0xFFL) else 0L
        val acc = (b0 shl 32) or (b1 shl 24) or (b2 shl 16) or (b3 shl 8) or b4
        return ((acc ushr (8 - bitOff)) and 0xFFFF_FFFFL).toInt()
    }

    fun peekBits(n: Int): Int {
        if (n == 0) return 0
        val w = peek32()
        return if (n == 32) w else (w ushr (32 - n))
    }

    fun skipBits(n: Int) {
        val step = n.toLong()
        if (n < 0 || bitPosition + step > totalBits) {
            throw AlacDecoderException("ALAC 比特流意外截断 ($bitPosition + $n > $totalBits)", "ALAC_BITSTREAM_TRUNCATED")
        }
        bitPosition += step
    }

    fun skipBytes(byteCount: Int) {
        if (byteCount < 0) throw AlacDecoderException("无效的 ALAC 跳过字节数: $byteCount", "ALAC_BITSTREAM_TRUNCATED")
        val bits = byteCount.toLong() * 8L
        if (bitPosition + bits > totalBits) {
            throw AlacDecoderException("ALAC 元素越界跳过 ($byteCount 字节)", "ALAC_BITSTREAM_TRUNCATED")
        }
        bitPosition += bits
    }

    fun readBits(n: Int): Int {
        if (n == 0) return 0
        val v = peekBits(n)
        skipBits(n)
        return v
    }

    fun readSignedBits(n: Int): Int = signExtend32(readBits(n), n)

    fun byteAlign() {
        val rem = (bitPosition and 7L).toInt()
        if (rem != 0) {
            skipBits(8 - rem)
        }
    }

    companion object {
        fun signExtend32(value: Int, bits: Int): Int {
            if (bits >= 32) return value
            val shift = 32 - bits
            return (value shl shift) shr shift
        }

        fun signExtend64(value: Long, bits: Int): Long {
            if (bits >= 64) return value
            val shift = 64 - bits
            return (value shl shift) shr shift
        }
    }
}

@OptIn(UnstableApi::class)
class AlacDecoder(
    val config: AlacConfig
) : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, AlacDecoderException>(
    Array(NUM_BUFFERS) { DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL) },
    arrayOfNulls(NUM_BUFFERS)
) {
    private val bitReader = AlacBitReader()
    private val channelSamples = Array(config.channels) { IntArray(config.frameLength) }
    private val predU = IntArray(config.frameLength)
    private val predV = IntArray(config.frameLength)
    private val shiftU = IntArray(config.frameLength)
    private val shiftV = IntArray(config.frameLength)
    private val coefsU = ShortArray(32)
    private val coefsV = ShortArray(32)
    private var scratchArray = ByteArray(0)
    private var lastPassSawClampAmbiguity = false

    init {
        val maxReasonableBytes = (config.frameLength.toLong() * config.channels.toLong() * 4L + 4096L)
            .coerceIn(4096L, MAX_INITIAL_INPUT_BUFFER_BYTES.toLong())
            .toInt()
        val initialInputBytes = if (config.maxFrameBytes > 0) {
            minOf(config.maxFrameBytes, maxReasonableBytes)
        } else {
            maxReasonableBytes
        }
        setInitialInputBufferSize(initialInputBytes)
    }

    override fun getName(): String = "CloudTuneAlacDecoder"

    override fun createInputBuffer(): DecoderInputBuffer =
        DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)

    override fun createOutputBuffer(): SimpleDecoderOutputBuffer =
        SimpleDecoderOutputBuffer(::releaseOutputBuffer)

    override fun createUnexpectedDecodeException(error: Throwable): AlacDecoderException =
        error as? AlacDecoderException ?: AlacDecoderException("ALAC 解码未预期异常", error)

    override fun decode(
        inputBuffer: DecoderInputBuffer,
        outputBuffer: SimpleDecoderOutputBuffer,
        reset: Boolean
    ): AlacDecoderException? {
        if (reset) {
            coefsU.fill(0)
            coefsV.fill(0)
        }
        if (inputBuffer.isEndOfStream) {
            outputBuffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
            return null
        }
        val inData = inputBuffer.data ?: return AlacDecoderException("ALAC 输入缓冲区为空")
        val byteLen = inData.remaining()
        if (byteLen <= 0) {
            outputBuffer.init(inputBuffer.timeUs, 0)
            return null
        }

        val packetBytes: ByteArray
        val packetOffset: Int
        if (inData.hasArray()) {
            packetBytes = inData.array()
            packetOffset = inData.arrayOffset() + inData.position()
        } else {
            if (scratchArray.size < byteLen) {
                scratchArray = ByteArray(byteLen)
            }
            val savedPos = inData.position()
            inData.get(scratchArray, 0, byteLen)
            inData.position(savedPos)
            packetBytes = scratchArray
            packetOffset = 0
        }

        return try {
            val frameSamples = decodePacketIntoChannels(packetBytes, packetOffset, byteLen)
            val totalOutBytes = frameSamples * config.channels * config.outputBytesPerSample
            val outBuf = outputBuffer.init(inputBuffer.timeUs, totalOutBytes)
            outBuf.order(ByteOrder.LITTLE_ENDIAN)
            writeInterleavedLittleEndianPcm(frameSamples, outBuf)
            outBuf.position(0)
            outBuf.limit(totalOutBytes)
            null
        } catch (e: AlacDecoderException) {
            e
        } catch (t: Throwable) {
            AlacDecoderException("ALAC 帧解码异常 (${t.javaClass.simpleName})", t, "ALAC_UNEXPECTED_ERROR")
        }
    }

    internal fun decodePacketToPcmBytes(packet: ByteArray, offset: Int = 0, length: Int = packet.size): ByteArray {
        val frameSamples = decodePacketIntoChannels(packet, offset, length)
        val totalOutBytes = frameSamples * config.channels * config.outputBytesPerSample
        val out = ByteArray(totalOutBytes)
        val bb = java.nio.ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        writeInterleavedLittleEndianPcm(frameSamples, bb)
        return out
    }

    private fun decodePacketIntoChannels(packet: ByteArray, offset: Int, length: Int): Int {
        var primaryError: AlacDecoderException? = null
        try {
            val primarySamples = decodePacketIntoChannelsPass(packet, offset, length, clampOnDecodedValue = false)
            if (!lastPassSawClampAmbiguity || bitReader.remainingBits < 8L) {
                return primarySamples
            }
        } catch (e: AlacDecoderException) {
            if (!lastPassSawClampAmbiguity) throw e
            primaryError = e
        }
        return try {
            decodePacketIntoChannelsPass(packet, offset, length, clampOnDecodedValue = true)
        } catch (_: AlacDecoderException) {
            if (primaryError != null) throw primaryError
            decodePacketIntoChannelsPass(packet, offset, length, clampOnDecodedValue = false)
        }
    }

    private fun decodePacketIntoChannelsPass(
        packet: ByteArray,
        offset: Int,
        length: Int,
        clampOnDecodedValue: Boolean
    ): Int {
        lastPassSawClampAmbiguity = false
        bitReader.reset(packet, offset, length)
        var channelCursor = 0
        var packetSamples = -1
        var sawEndTag = false

        loop@ while (bitReader.remainingBits >= 3L) {
            when (val tag = bitReader.readBits(3)) {
                ID_SCE, ID_LFE -> {
                    if (channelCursor + 1 > config.channels) {
                        throw AlacDecoderException("ALAC 单声道元素超出声道上限 (${config.channels})", "ALAC_CHANNEL_MISMATCH")
                    }
                    val n = decodeSingleChannelElement(channelSamples[channelCursor], clampOnDecodedValue)
                    if (packetSamples < 0) packetSamples = n
                    else if (packetSamples != n) throw AlacDecoderException("ALAC 同包元素采样数不一致 ($packetSamples != $n)", "ALAC_SAMPLE_COUNT_MISMATCH")
                    channelCursor += 1
                }
                ID_CPE -> {
                    if (channelCursor + 2 > config.channels) {
                        throw AlacDecoderException("ALAC 双声道元素超出声道上限 (${config.channels})", "ALAC_CHANNEL_MISMATCH")
                    }
                    val n = decodeChannelPairElement(channelSamples[channelCursor], channelSamples[channelCursor + 1], clampOnDecodedValue)
                    if (packetSamples < 0) packetSamples = n
                    else if (packetSamples != n) throw AlacDecoderException("ALAC 同包元素采样数不一致 ($packetSamples != $n)", "ALAC_SAMPLE_COUNT_MISMATCH")
                    channelCursor += 2
                }
                ID_DSE -> {
                    bitReader.skipBits(4) // elementInstanceTag
                    val alignFlag = bitReader.readBits(1)
                    var count = bitReader.readBits(8)
                    if (count == 255) {
                        count += bitReader.readBits(8)
                    }
                    if (alignFlag != 0) {
                        bitReader.byteAlign()
                    }
                    bitReader.skipBytes(count)
                }
                ID_FIL -> {
                    var count = bitReader.readBits(4)
                    if (count == 15) {
                        count += bitReader.readBits(8) - 1
                    }
                    bitReader.skipBytes(count)
                }
                ID_END -> {
                    bitReader.byteAlign()
                    sawEndTag = true
                    break@loop
                }
                else -> throw AlacDecoderException("不支持的 ALAC 语法元素标签: $tag", "ALAC_UNSUPPORTED_TAG")
            }
        }

        if (!sawEndTag) {
            throw AlacDecoderException("ALAC 数据包缺少 ID_END 终止标记", "ALAC_MISSING_END_TAG")
        }
        if (channelCursor != config.channels) {
            throw AlacDecoderException("ALAC 解码声道数不匹配 ($channelCursor != ${config.channels})", "ALAC_CHANNEL_MISMATCH")
        }
        return packetSamples.coerceAtLeast(0)
    }

    private fun decodeSingleChannelElement(dest: IntArray, clampOnDecodedValue: Boolean): Int {
        bitReader.skipBits(4) // elementInstanceTag
        val unusedHeader = bitReader.readBits(12)
        if (unusedHeader != 0) throw AlacDecoderException("ALAC SCE 保留头非零: $unusedHeader")
        val headerFlags = bitReader.readBits(4)
        val hasSize = (headerFlags ushr 3) and 1
        val bytesShifted = (headerFlags ushr 1) and 3
        val escapeFlag = headerFlags and 1
        if (bytesShifted == 3) throw AlacDecoderException("无效的 ALAC bytesShifted=3")
        val numSamples = readFrameSampleCount(hasSize)

        if (escapeFlag != 0) {
            val bd = config.bitDepth
            for (i in 0 until numSamples) {
                dest[i] = bitReader.readSignedBits(bd)
            }
            return numSamples
        }

        bitReader.skipBits(16) // mixBits(8) + mixRes(8), unused in SCE/LFE
        val modeU = bitReader.readBits(4)
        val denShiftU = bitReader.readBits(4)
        val pbFactorU = bitReader.readBits(3)
        val numU = bitReader.readBits(5)
        if (modeU != 0 && modeU != 15) throw AlacDecoderException("不支持的 ALAC 预测模式: $modeU")
        for (i in 0 until numU) {
            coefsU[i] = bitReader.readSignedBits(16).toShort()
        }
        if (numSamples == 0) return 0

        val shiftBits = bytesShifted * 8
        if (shiftBits >= config.bitDepth) {
            throw AlacDecoderException("ALAC 位移位数非法 ($shiftBits >= ${config.bitDepth})")
        }
        if (shiftBits > 0) {
            for (i in 0 until numSamples) {
                shiftU[i] = bitReader.readBits(shiftBits)
            }
        }

        val chanBits = config.bitDepth - shiftBits
        dynDecomp(
            pb = (config.pb * pbFactorU) ushr 2,
            mb0 = config.mb,
            kb = config.kb,
            maxRun = config.maxRun,
            bitSize = chanBits,
            numSamples = numSamples,
            out = predU,
            clampOnDecodedValue = clampOnDecodedValue
        )
        if (modeU == 15) {
            unpcBlock(predU, predU, numSamples, coefsU, 31, chanBits, 0)
        }
        unpcBlock(predU, dest, numSamples, coefsU, numU, chanBits, denShiftU)

        if (shiftBits > 0) {
            val bd = config.bitDepth
            for (i in 0 until numSamples) {
                dest[i] = AlacBitReader.signExtend32((dest[i] shl shiftBits) or shiftU[i], bd)
            }
        }
        return numSamples
    }

    private fun decodeChannelPairElement(
        destL: IntArray,
        destR: IntArray,
        clampOnDecodedValue: Boolean
    ): Int {
        bitReader.skipBits(4) // elementInstanceTag
        val unusedHeader = bitReader.readBits(12)
        if (unusedHeader != 0) throw AlacDecoderException("ALAC CPE 保留头非零: $unusedHeader")
        val headerFlags = bitReader.readBits(4)
        val hasSize = (headerFlags ushr 3) and 1
        val bytesShifted = (headerFlags ushr 1) and 3
        val escapeFlag = headerFlags and 1
        if (bytesShifted == 3) throw AlacDecoderException("无效的 ALAC bytesShifted=3")
        val numSamples = readFrameSampleCount(hasSize)

        if (escapeFlag != 0) {
            val bd = config.bitDepth
            for (i in 0 until numSamples) {
                destL[i] = bitReader.readSignedBits(bd)
                destR[i] = bitReader.readSignedBits(bd)
            }
            return numSamples
        }

        val mixBits = bitReader.readBits(8)
        val mixRes = bitReader.readSignedBits(8)
        if (mixRes != 0 && mixBits > 32) {
            throw AlacDecoderException("无效的 ALAC 立体声混合位宽: $mixBits")
        }

        val modeU = bitReader.readBits(4)
        val denShiftU = bitReader.readBits(4)
        val pbFactorU = bitReader.readBits(3)
        val numU = bitReader.readBits(5)
        if (modeU != 0 && modeU != 15) throw AlacDecoderException("不支持的 ALAC U 预测模式: $modeU")
        for (i in 0 until numU) {
            coefsU[i] = bitReader.readSignedBits(16).toShort()
        }

        val modeV = bitReader.readBits(4)
        val denShiftV = bitReader.readBits(4)
        val pbFactorV = bitReader.readBits(3)
        val numV = bitReader.readBits(5)
        if (modeV != 0 && modeV != 15) throw AlacDecoderException("不支持的 ALAC V 预测模式: $modeV")
        for (i in 0 until numV) {
            coefsV[i] = bitReader.readSignedBits(16).toShort()
        }
        if (numSamples == 0) return 0

        val shiftBits = bytesShifted * 8
        if (shiftBits >= config.bitDepth) {
            throw AlacDecoderException("ALAC 位移位数非法 ($shiftBits >= ${config.bitDepth})")
        }
        if (shiftBits > 0) {
            for (i in 0 until numSamples) {
                shiftU[i] = bitReader.readBits(shiftBits)
                shiftV[i] = bitReader.readBits(shiftBits)
            }
        }

        val chanBits = config.bitDepth - shiftBits + 1
        if (chanBits > 32) {
            throw AlacDecoderException("ALAC 立体声中间位宽超限 ($chanBits > 32)")
        }
        dynDecomp(
            pb = (config.pb * pbFactorU) ushr 2,
            mb0 = config.mb,
            kb = config.kb,
            maxRun = config.maxRun,
            bitSize = chanBits,
            numSamples = numSamples,
            out = predU,
            clampOnDecodedValue = clampOnDecodedValue
        )
        if (modeU == 15) {
            unpcBlock(predU, predU, numSamples, coefsU, 31, chanBits, 0)
        }
        unpcBlock(predU, destL, numSamples, coefsU, numU, chanBits, denShiftU)

        dynDecomp(
            pb = (config.pb * pbFactorV) ushr 2,
            mb0 = config.mb,
            kb = config.kb,
            maxRun = config.maxRun,
            bitSize = chanBits,
            numSamples = numSamples,
            out = predV,
            clampOnDecodedValue = clampOnDecodedValue
        )
        if (modeV == 15) {
            unpcBlock(predV, predV, numSamples, coefsV, 31, chanBits, 0)
        }
        unpcBlock(predV, destR, numSamples, coefsV, numV, chanBits, denShiftV)

        unmixStereo(destL, destR, numSamples, mixBits, mixRes, shiftBits)
        return numSamples
    }

    private fun readFrameSampleCount(hasSize: Int): Int {
        if (hasSize == 0) return config.frameLength
        val raw = bitReader.readBits(32).toLong() and 0xFFFF_FFFFL
        if (raw > config.frameLength.toLong()) {
            throw AlacDecoderException("ALAC 帧采样数超过配置上限 ($raw > ${config.frameLength})")
        }
        return raw.toInt()
    }

    private fun dynDecomp(
        pb: Int,
        mb0: Int,
        kb: Int,
        @Suppress("UNUSED_PARAMETER") maxRun: Int,
        bitSize: Int,
        numSamples: Int,
        out: IntArray,
        clampOnDecodedValue: Boolean
    ) {
        var mb = mb0.toLong() and 0xFFFF_FFFFL
        var zmode = 0
        var c = 0
        while (c < numSamples) {
            val mShift = ((mb ushr QBSHIFT).toInt() + 3) or 1
            val lg = 31 - Integer.numberOfLeadingZeros(mShift)
            val k = minOf(lg, kb)
            val n = dynGet(k, bitSize)
            val ndecode = n + zmode.toLong()
            val mag = ((ndecode + 1L) ushr 1).toInt()
            out[c] = if ((ndecode and 1L) != 0L) -mag else mag
            c += 1

            if (zmode != 0 && n == N_MAX_MEAN_CLAMP) {
                lastPassSawClampAmbiguity = true
            }
            mb = (pb.toLong() * ndecode + mb - ((pb.toLong() * mb) ushr QBSHIFT)) and 0xFFFF_FFFFL
            val clampCheck = if (clampOnDecodedValue) ndecode else n
            if (clampCheck > N_MAX_MEAN_CLAMP) {
                mb = N_MEAN_CLAMP_VAL
            }
            zmode = 0
            if ((mb shl MMULSHIFT) < QB && c < numSamples) {
                val kz = minOf(
                    kb,
                    (Integer.numberOfLeadingZeros(mb.toInt()) - BITOFF) +
                        ((mb + MOFF) ushr MDENSHIFT).toInt()
                )
                val nz = dynGet(kz, 16).toInt()
                val runEnd = minOf(numSamples.toLong(), c.toLong() + nz.toLong()).toInt()
                while (c < runEnd) {
                    out[c] = 0
                    c += 1
                }
                mb = 0L
                zmode = if (nz < 65_536) 1 else 0
            }
        }
    }

    private fun dynGet(k: Int, maxBits: Int): Long {
        val next32 = bitReader.peek32()
        val offs = Integer.numberOfLeadingZeros(next32.inv())
        if (offs >= MAX_PREFIX) {
            bitReader.skipBits(MAX_PREFIX)
            return bitReader.readBits(maxBits).toLong() and 0xFFFF_FFFFL
        }
        bitReader.skipBits(offs + 1)
        if (k > 1) {
            val m = (1L shl k) - 1L
            val vTop = bitReader.peekBits(k) ushr 1
            return if (vTop >= 1) {
                val vFull = (bitReader.readBits(k).toLong() and 0xFFFF_FFFFL) - 1L
                offs.toLong() * m + vFull
            } else {
                bitReader.skipBits(k - 1)
                offs.toLong() * m
            }
        }
        return offs.toLong()
    }

    private fun unpcBlock(
        pc1: IntArray,
        out: IntArray,
        num: Int,
        coefs: ShortArray,
        numActive: Int,
        chanBits: Int,
        denShift: Int
    ) {
        if (num <= 0) return
        out[0] = AlacBitReader.signExtend32(pc1[0], chanBits)
        if (num == 1) return

        when (numActive) {
            0 -> {
                for (j in 1 until num) {
                    out[j] = AlacBitReader.signExtend32(pc1[j], chanBits)
                }
                return
            }
            31 -> {
                var prev = out[0]
                for (j in 1 until num) {
                    prev = AlacBitReader.signExtend32(pc1[j] + prev, chanBits)
                    out[j] = prev
                }
                return
            }
        }

        val warmupLimit = minOf(num, numActive + 1)
        for (j in 1 until warmupLimit) {
            out[j] = AlacBitReader.signExtend32(pc1[j] + out[j - 1], chanBits)
        }
        if (num <= numActive + 1) return

        val half = if (denShift > 0) (1 shl (denShift - 1)) else 0
        when (numActive) {
            4 -> unpcOrder4(pc1, out, num, coefs, chanBits, denShift, half)
            else -> unpcGeneral(pc1, out, num, coefs, numActive, chanBits, denShift, half)
        }
    }

    private fun unpcOrder4(
        pc1: IntArray,
        out: IntArray,
        num: Int,
        coefs: ShortArray,
        chanBits: Int,
        denShift: Int,
        half: Int
    ) {
        var a0 = coefs[0].toInt()
        var a1 = coefs[1].toInt()
        var a2 = coefs[2].toInt()
        var a3 = coefs[3].toInt()
        for (j in 5 until num) {
            val top = out[j - 5]
            val b0 = top - out[j - 1]
            val b1 = top - out[j - 2]
            val b2 = top - out[j - 3]
            val b3 = top - out[j - 4]
            val sum1 = (half - a0 * b0 - a1 * b1 - a2 * b2 - a3 * b3) shr denShift
            val del = pc1[j]
            var del0 = del
            val sg = signOf(del)
            out[j] = AlacBitReader.signExtend32(del + top + sum1, chanBits)
            if (sg > 0) {
                var sgn = signOf(b3)
                a3 = (a3 - sgn).toShort().toInt()
                del0 -= 1 * ((sgn * b3) shr denShift)
                if (del0 > 0) {
                    sgn = signOf(b2)
                    a2 = (a2 - sgn).toShort().toInt()
                    del0 -= 2 * ((sgn * b2) shr denShift)
                    if (del0 > 0) {
                        sgn = signOf(b1)
                        a1 = (a1 - sgn).toShort().toInt()
                        del0 -= 3 * ((sgn * b1) shr denShift)
                        if (del0 > 0) {
                            a0 = (a0 - signOf(b0)).toShort().toInt()
                        }
                    }
                }
            } else if (sg < 0) {
                var sgn = -signOf(b3)
                a3 = (a3 - sgn).toShort().toInt()
                del0 -= 1 * ((sgn * b3) shr denShift)
                if (del0 < 0) {
                    sgn = -signOf(b2)
                    a2 = (a2 - sgn).toShort().toInt()
                    del0 -= 2 * ((sgn * b2) shr denShift)
                    if (del0 < 0) {
                        sgn = -signOf(b1)
                        a1 = (a1 - sgn).toShort().toInt()
                        del0 -= 3 * ((sgn * b1) shr denShift)
                        if (del0 < 0) {
                            a0 = (a0 + signOf(b0)).toShort().toInt()
                        }
                    }
                }
            }
        }
        coefs[0] = a0.toShort()
        coefs[1] = a1.toShort()
        coefs[2] = a2.toShort()
        coefs[3] = a3.toShort()
    }

    private fun unpcGeneral(
        pc1: IntArray,
        out: IntArray,
        num: Int,
        coefs: ShortArray,
        numActive: Int,
        chanBits: Int,
        denShift: Int,
        half: Int
    ) {
        val lim = numActive + 1
        for (j in lim until num) {
            val top = out[j - lim]
            var sum1 = 0
            for (k in 0 until numActive) {
                sum1 += coefs[k].toInt() * (out[j - 1 - k] - top)
            }
            val del = pc1[j]
            var del0 = del
            val sg = signOf(del)
            val predicted = top + ((sum1 + half) shr denShift)
            out[j] = AlacBitReader.signExtend32(del + predicted, chanBits)
            if (sg > 0) {
                for (k in (numActive - 1) downTo 0) {
                    val dd = top - out[j - 1 - k]
                    val sgn = signOf(dd)
                    coefs[k] = (coefs[k].toInt() - sgn).toShort()
                    del0 -= (numActive - k) * ((sgn * dd) shr denShift)
                    if (del0 <= 0) break
                }
            } else if (sg < 0) {
                for (k in (numActive - 1) downTo 0) {
                    val dd = top - out[j - 1 - k]
                    val sgn = signOf(dd)
                    coefs[k] = (coefs[k].toInt() + sgn).toShort()
                    del0 -= (numActive - k) * (((-sgn) * dd) shr denShift)
                    if (del0 >= 0) break
                }
            }
        }
    }

    private fun unmixStereo(
        uAndDestL: IntArray,
        vAndDestR: IntArray,
        numSamples: Int,
        mixBits: Int,
        mixRes: Int,
        shiftBits: Int
    ) {
        val bd = config.bitDepth
        if (mixRes != 0) {
            val mixResLong = mixRes.toLong()
            for (i in 0 until numSamples) {
                val u = uAndDestL[i].toLong()
                val v = vAndDestR[i].toLong()
                var r = u - ((v * mixResLong) shr mixBits)
                var l = r + v
                if (shiftBits > 0) {
                    l = (l shl shiftBits) or (shiftU[i].toLong() and 0xFFFFL)
                    r = (r shl shiftBits) or (shiftV[i].toLong() and 0xFFFFL)
                }
                uAndDestL[i] = AlacBitReader.signExtend64(l, bd).toInt()
                vAndDestR[i] = AlacBitReader.signExtend64(r, bd).toInt()
            }
        } else {
            for (i in 0 until numSamples) {
                var l = uAndDestL[i].toLong()
                var r = vAndDestR[i].toLong()
                if (shiftBits > 0) {
                    l = (l shl shiftBits) or (shiftU[i].toLong() and 0xFFFFL)
                    r = (r shl shiftBits) or (shiftV[i].toLong() and 0xFFFFL)
                }
                uAndDestL[i] = AlacBitReader.signExtend64(l, bd).toInt()
                vAndDestR[i] = AlacBitReader.signExtend64(r, bd).toInt()
            }
        }
    }

    private fun writeInterleavedLittleEndianPcm(frameSamples: Int, outBuf: java.nio.ByteBuffer) {
        val numCh = config.channels
        val srcOrder = ALAC_SRC_CHANNEL_FOR_PCM_SLOT[numCh]
        when (config.bitDepth) {
            16 -> {
                if (numCh == 2) {
                    val chL = channelSamples[0]
                    val chR = channelSamples[1]
                    for (i in 0 until frameSamples) {
                        outBuf.putShort(chL[i].toShort())
                        outBuf.putShort(chR[i].toShort())
                    }
                } else {
                    for (i in 0 until frameSamples) {
                        for (slot in 0 until numCh) {
                            outBuf.putShort(channelSamples[srcOrder[slot]][i].toShort())
                        }
                    }
                }
            }
            20, 24 -> {
                val leftShift = if (config.bitDepth == 20) 4 else 0
                if (numCh == 2 && leftShift == 0) {
                    val chL = channelSamples[0]
                    val chR = channelSamples[1]
                    for (i in 0 until frameSamples) {
                        val sL = chL[i]
                        outBuf.put((sL and 0xFF).toByte())
                        outBuf.put(((sL ushr 8) and 0xFF).toByte())
                        outBuf.put(((sL ushr 16) and 0xFF).toByte())
                        val sR = chR[i]
                        outBuf.put((sR and 0xFF).toByte())
                        outBuf.put(((sR ushr 8) and 0xFF).toByte())
                        outBuf.put(((sR ushr 16) and 0xFF).toByte())
                    }
                } else {
                    for (i in 0 until frameSamples) {
                        for (slot in 0 until numCh) {
                            val s = channelSamples[srcOrder[slot]][i] shl leftShift
                            outBuf.put((s and 0xFF).toByte())
                            outBuf.put(((s ushr 8) and 0xFF).toByte())
                            outBuf.put(((s ushr 16) and 0xFF).toByte())
                        }
                    }
                }
            }
            32 -> {
                for (i in 0 until frameSamples) {
                    for (slot in 0 until numCh) {
                        outBuf.putInt(channelSamples[srcOrder[slot]][i])
                    }
                }
            }
        }
    }

    companion object {
        private const val NUM_BUFFERS = 4
        private const val MAX_INITIAL_INPUT_BUFFER_BYTES = 256 * 1024
        private const val ID_SCE = 0
        private const val ID_CPE = 1
        private const val ID_LFE = 3
        private const val ID_DSE = 4
        private const val ID_FIL = 6
        private const val ID_END = 7

        private const val QBSHIFT = 9
        private const val QB = 1L shl QBSHIFT
        private const val MMULSHIFT = 2
        private const val MDENSHIFT = QBSHIFT - MMULSHIFT - 1
        private const val MOFF = 1L shl (MDENSHIFT - 2)
        private const val BITOFF = 24
        private const val MAX_PREFIX = 9
        private const val N_MAX_MEAN_CLAMP = 0xFFFFL
        private const val N_MEAN_CLAMP_VAL = 0xFFFFL

        /** Maps output PCM channel slot `0 until channels` -> decoded ALAC bitstream channel index. */
        private val ALAC_SRC_CHANNEL_FOR_PCM_SLOT: Array<IntArray> = arrayOf(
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

        private fun signOf(v: Int): Int = when {
            v > 0 -> 1
            v < 0 -> -1
            else -> 0
        }
    }
}

/**
 * Wraps the primary high-res/float [AudioSink] for ALAC and transparently falls back to a standard
 * 16-bit PCM [AudioSink] if the device AudioTrack rejects 24-bit/32-bit/float initialization
 * ([AudioSink.InitializationException] / `ERROR_CODE_AUDIO_TRACK_INIT_FAILED`).
 */
@OptIn(UnstableApi::class)
internal class Pcm16FallbackAudioSink(
    private val primary: AudioSink,
    private val fallback16: AudioSink
) : AudioSink {
    private var usingFallback: Boolean = false
    private var playing: Boolean = false
    private var lastConfiguredConfig: AudioSink.AudioSinkConfig? = null
    private var listenerRef: AudioSink.Listener? = null
    private var scratchPcm16: ByteArray = ByteArray(0)
    private var pendingSourceBuffer: java.nio.ByteBuffer? = null
    private var pendingDownConvertedBuffer: java.nio.ByteBuffer? = null

    private val active: AudioSink
        get() = if (usingFallback) fallback16 else primary

    private fun clearPendingDownConverted() {
        pendingSourceBuffer = null
        pendingDownConvertedBuffer = null
    }

    override fun setListener(listener: AudioSink.Listener) {
        listenerRef = listener
        primary.setListener(listener)
        fallback16.setListener(listener)
    }

    override fun setPlayerId(playerId: androidx.media3.exoplayer.analytics.PlayerId?) {
        primary.setPlayerId(playerId)
        fallback16.setPlayerId(playerId)
    }

    override fun setClock(clock: androidx.media3.common.util.Clock) {
        primary.setClock(clock)
        fallback16.setClock(clock)
    }

    override fun supportsFormat(format: Format): Boolean =
        primary.supportsFormat(format) ||
            fallback16.supportsFormat(
                Util.getPcmFormat(C.ENCODING_PCM_16BIT, format.channelCount, format.sampleRate)
            )

    override fun getFormatSupport(format: Format): Int {
        val primarySupport = primary.getFormatSupport(format)
        if (primarySupport != AudioSink.SINK_FORMAT_UNSUPPORTED) return primarySupport
        return fallback16.getFormatSupport(
            Util.getPcmFormat(C.ENCODING_PCM_16BIT, format.channelCount, format.sampleRate)
        )
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long = active.getCurrentPositionUs(sourceEnded)

    override fun configure(config: AudioSink.AudioSinkConfig) {
        clearPendingDownConverted()
        lastConfiguredConfig = config
        if (usingFallback) {
            configureFallback16(config)
            return
        }
        try {
            primary.configure(config)
        } catch (cfgErr: AudioSink.ConfigurationException) {
            if (config.format.pcmEncoding == C.ENCODING_PCM_24BIT || config.format.pcmEncoding == C.ENCODING_PCM_32BIT) {
                switchToFallback16(config)
            } else {
                throw cfgErr
            }
        }
    }

    // The renderer pre-rolls buffers while paused, so the fallback must inherit the current play state.
    private fun switchToFallback16(config: AudioSink.AudioSinkConfig) {
        usingFallback = true
        configureFallback16(config)
        if (playing) fallback16.play()
    }

    private fun configureFallback16(config: AudioSink.AudioSinkConfig) {
        val pcm16Format = Util.getPcmFormat(
            C.ENCODING_PCM_16BIT,
            config.format.channelCount,
            config.format.sampleRate
        )
        val builder = AudioSink.AudioSinkConfig.Builder(pcm16Format)
            .setTimeline(config.timeline)
        config.outputChannelMapping?.let { builder.setOutputChannelMapping(it) }
        config.mediaPeriodId?.let { builder.setMediaPeriodId(it) }
        fallback16.configure(builder.build())
    }

    override fun play() {
        playing = true
        active.play()
    }

    override fun handleDiscontinuity() = active.handleDiscontinuity()

    override fun handleBuffer(
        buffer: java.nio.ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int
    ): Boolean {
        if (!usingFallback) {
            return try {
                primary.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            } catch (initErr: AudioSink.InitializationException) {
                val cfg = lastConfiguredConfig
                val fmt = cfg?.format
                if (cfg != null && fmt != null && (fmt.pcmEncoding == C.ENCODING_PCM_24BIT || fmt.pcmEncoding == C.ENCODING_PCM_32BIT)) {
                    runCatching { primary.reset() }
                    clearPendingDownConverted()
                    switchToFallback16(cfg)
                    handleDownConvertedBuffer(buffer, fmt.pcmEncoding, presentationTimeUs, encodedAccessUnitCount)
                } else {
                    throw initErr
                }
            }
        }
        val fmt = lastConfiguredConfig?.format
        if (fmt != null && (fmt.pcmEncoding == C.ENCODING_PCM_24BIT || fmt.pcmEncoding == C.ENCODING_PCM_32BIT)) {
            return handleDownConvertedBuffer(buffer, fmt.pcmEncoding, presentationTimeUs, encodedAccessUnitCount)
        }
        return fallback16.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    private fun handleDownConvertedBuffer(
        sourceBuffer: java.nio.ByteBuffer,
        pcmEncoding: Int,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int
    ): Boolean {
        // Media3 DefaultAudioSink requires the exact same ByteBuffer instance on retries after returning false.
        val downConverted = if (pendingSourceBuffer === sourceBuffer && pendingDownConvertedBuffer != null) {
            pendingDownConvertedBuffer!!
        } else {
            val converted = downConvertToPcm16(sourceBuffer, pcmEncoding)
            pendingSourceBuffer = sourceBuffer
            pendingDownConvertedBuffer = converted
            converted
        }
        val handled = fallback16.handleBuffer(downConverted, presentationTimeUs, encodedAccessUnitCount)
        if (handled) {
            clearPendingDownConverted()
            sourceBuffer.position(sourceBuffer.limit())
        }
        return handled
    }

    private fun downConvertToPcm16(src: java.nio.ByteBuffer, pcmEncoding: Int): java.nio.ByteBuffer {
        val bytesPerSrcSample = if (pcmEncoding == C.ENCODING_PCM_24BIT) 3 else 4
        val startPos = src.position()
        val remaining = src.remaining()
        val sampleCount = remaining / bytesPerSrcSample
        val outBytes = sampleCount * 2
        if (scratchPcm16.size < outBytes) {
            scratchPcm16 = ByteArray(outBytes)
        }
        var inOff = startPos
        var outOff = 0
        if (pcmEncoding == C.ENCODING_PCM_24BIT) {
            // 24-bit signed little-endian -> top 16 bits (bytes 1 and 2)
            for (i in 0 until sampleCount) {
                scratchPcm16[outOff] = src.get(inOff + 1)
                scratchPcm16[outOff + 1] = src.get(inOff + 2)
                inOff += 3
                outOff += 2
            }
        } else {
            // 32-bit signed little-endian -> top 16 bits (bytes 2 and 3)
            for (i in 0 until sampleCount) {
                scratchPcm16[outOff] = src.get(inOff + 2)
                scratchPcm16[outOff + 1] = src.get(inOff + 3)
                inOff += 4
                outOff += 2
            }
        }
        return java.nio.ByteBuffer.wrap(scratchPcm16, 0, outBytes).order(ByteOrder.LITTLE_ENDIAN)
    }

    override fun playToEndOfStream() = active.playToEndOfStream()
    override fun isEnded(): Boolean = active.isEnded()
    override fun hasPendingData(): Boolean = active.hasPendingData()
    override fun setPlaybackParameters(playbackParameters: androidx.media3.common.PlaybackParameters) {
        primary.setPlaybackParameters(playbackParameters)
        fallback16.setPlaybackParameters(playbackParameters)
    }
    override fun getPlaybackParameters(): androidx.media3.common.PlaybackParameters = active.playbackParameters
    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
        primary.setSkipSilenceEnabled(skipSilenceEnabled)
        fallback16.setSkipSilenceEnabled(skipSilenceEnabled)
    }
    override fun getSkipSilenceEnabled(): Boolean = active.skipSilenceEnabled
    override fun setAudioAttributes(audioAttributes: androidx.media3.common.AudioAttributes) {
        primary.setAudioAttributes(audioAttributes)
        fallback16.setAudioAttributes(audioAttributes)
    }
    override fun getAudioAttributes(): androidx.media3.common.AudioAttributes? = active.audioAttributes
    override fun setAudioSessionId(audioSessionId: Int) {
        primary.setAudioSessionId(audioSessionId)
        fallback16.setAudioSessionId(audioSessionId)
    }
    override fun setAuxEffectInfo(auxEffectInfo: androidx.media3.common.AuxEffectInfo) {
        primary.setAuxEffectInfo(auxEffectInfo)
        fallback16.setAuxEffectInfo(auxEffectInfo)
    }
    override fun setPreferredDevice(audioDeviceInfo: android.media.AudioDeviceInfo?) {
        primary.setPreferredDevice(audioDeviceInfo)
        fallback16.setPreferredDevice(audioDeviceInfo)
    }
    override fun enableTunnelingV21() {
        primary.enableTunnelingV21()
        fallback16.enableTunnelingV21()
    }
    override fun disableTunneling() {
        primary.disableTunneling()
        fallback16.disableTunneling()
    }
    override fun setVolume(volume: Float) {
        primary.setVolume(volume)
        fallback16.setVolume(volume)
    }
    override fun pause() {
        playing = false
        active.pause()
    }
    override fun getAudioTrackBufferSizeUs(): Long = active.audioTrackBufferSizeUs
    override fun flush() {
        clearPendingDownConverted()
        primary.flush()
        fallback16.flush()
    }
    override fun reset() {
        clearPendingDownConverted()
        usingFallback = false
        playing = false
        primary.reset()
        fallback16.reset()
    }
    override fun release() {
        clearPendingDownConverted()
        primary.release()
        fallback16.release()
    }
}

@OptIn(UnstableApi::class)
class AlacAudioRenderer(
    context: Context,
    eventHandler: Handler? = null,
    eventListener: AudioRendererEventListener? = null,
    audioSink: AudioSink = Pcm16FallbackAudioSink(
        primary = DefaultAudioSink.Builder(context.applicationContext)
            .setEnableFloatOutput(true)
            .build(),
        fallback16 = DefaultAudioSink.Builder(context.applicationContext)
            .setEnableFloatOutput(false)
            .build()
    )
) : DecoderAudioRenderer<AlacDecoder>(eventHandler, eventListener, audioSink) {

    override fun getName(): String = "CloudTuneAlacAudioRenderer"

    override fun supportsFormatInternal(format: Format): Int {
        if (!MimeTypes.AUDIO_ALAC.equals(format.sampleMimeType, ignoreCase = true)) {
            return C.FORMAT_UNSUPPORTED_TYPE
        }
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) {
            return C.FORMAT_UNSUPPORTED_DRM
        }
        val cfg = AlacConfig.fromFormat(format) ?: return C.FORMAT_EXCEEDS_CAPABILITIES
        val pcmFormat = Util.getPcmFormat(cfg.pcmEncoding, cfg.channels, cfg.sampleRate)
        if (!sinkSupportsFormat(pcmFormat)) {
            return C.FORMAT_EXCEEDS_CAPABILITIES
        }
        return C.FORMAT_HANDLED
    }

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): AlacDecoder {
        if (cryptoConfig != null) {
            throw AlacDecoderException("不支持加密的 ALAC 音频流", "ALAC_DRM_UNSUPPORTED")
        }
        val cfg = AlacConfig.fromFormat(format)
            ?: throw AlacDecoderException("无效或缺失的 ALACSpecificConfig", "ALAC_BAD_CONFIG")
        return AlacDecoder(cfg)
    }

    override fun getOutputFormat(decoder: AlacDecoder): Format {
        val cfg = decoder.config
        return Util.getPcmFormat(cfg.pcmEncoding, cfg.channels, cfg.sampleRate)
    }
}

@OptIn(UnstableApi::class)
class CloudTuneRenderersFactory(context: Context) : DefaultRenderersFactory(context.applicationContext) {
    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>
    ) {
        // Dedicated float-output AudioSink isolated strictly inside AlacAudioRenderer and placed
        // ahead of DefaultRenderersFactory's MediaCodecAudioRenderer. MappingTrackSelector prefers
        // the lower-index audio renderer on equal FORMAT_HANDLED ties, so supported ALAC tracks
        // always route to CloudTuneAlacAudioRenderer even when a device advertises a broken vendor
        // audio/alac MediaCodec (e.g. c2.qti.alac.decoder / c2.mtk.alac.decoder), while delegating
        // to super preserves extensionRendererMode and system fallback for formats AlacAudioRenderer
        // cannot handle (and keeps MediaCodecAudioRenderer's exact unmodified AudioSink for
        // 24-bit FLAC/WAV/AAC/MP3).
        out.add(AlacAudioRenderer(context, eventHandler, eventListener))
        super.buildAudioRenderers(
            context,
            extensionRendererMode,
            mediaCodecSelector,
            enableDecoderFallback,
            audioSink,
            eventHandler,
            eventListener,
            out
        )
    }
}
