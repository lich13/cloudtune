package com.gosu.cloudtune.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.net.URL
import kotlinx.coroutines.delay

internal const val PERIODIC_PRIME_MODULUS = 4093L

/**
 * One step of waiting for an ExoPlayer: Robolectric freezes the clock, and a buffering player polls again only
 * through delayed messages, so a wait that never moves the clock hangs whenever the data arrives a moment late.
 */
internal fun advancePlayer() {
    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10L))
    Thread.sleep(10L)
}

internal fun periodicByte(offset: Long, mul: Long, add: Long = 0L): Byte {
    val phase = offset % PERIODIC_PRIME_MODULUS
    return (((phase * mul) + (phase ushr 5) + add) and 0xFFL).toByte()
    }

internal fun makePeriodicBytes(count: Int, startOffset: Long = 0L, mul: Long, add: Long = 0L): ByteArray {
    if (count <= 0) return ByteArray(0)
    val out = ByteArray(count)
    val seedLen = minOf(count, PERIODIC_PRIME_MODULUS.toInt())
    for (i in 0 until seedLen) {
        out[i] = periodicByte(startOffset + i.toLong(), mul, add)
    }
    var filled = seedLen
    while (filled < count) {
        val copyLen = minOf(filled, count - filled)
        System.arraycopy(out, 0, out, filled, copyLen)
        filled += copyLen
    }
    return out
    }

internal fun locateContractsFile(name: String): File {
    var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
    while (dir != null) {
        val candidate = File(dir, "contracts/$name")
        if (candidate.isFile) return candidate
        dir = dir.parentFile
    }
    error("Could not locate contracts/$name from ${System.getProperty("user.dir")}")
    }

internal suspend fun awaitUntil(
    timeoutMs: Long = 10_000L,
    stepMs: Long = 15L,
    predicate: () -> Boolean
    ) {
    val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(1L) * 1_000_000L
    while (!predicate()) {
        if (System.nanoTime() >= deadlineNs) {
            throw AssertionError("Condition was not satisfied within ${timeoutMs}ms")
        }
        delay(stepMs.coerceAtLeast(1L))
    }
    }

internal class PausedRangeSocket(
    val socket: java.net.Socket,
    val headerText: String,
    val bodyPrefix: ByteArray
    ) : AutoCloseable {
    override fun close() {
        runCatching { socket.close() }
    }
    }

internal fun openPausedRangeSocket(
    url: String,
    rangeSpec: String,
    initialBodyBytesToRead: Int
    ): PausedRangeSocket {
    val parsed = URI(url)
    val sock = java.net.Socket()
    var transferred = false
    try {
        sock.receiveBufferSize = 16_384
        sock.soTimeout = 10_000
        sock.tcpNoDelay = true
        sock.connect(java.net.InetSocketAddress("127.0.0.1", parsed.port), 5_000)
        val req = "GET ${parsed.rawPath} HTTP/1.1\r\nHost: 127.0.0.1:${parsed.port}\r\nRange: $rangeSpec\r\nConnection: close\r\n\r\n"
        sock.getOutputStream().apply {
            write(req.toByteArray(Charsets.UTF_8))
            flush()
        }
        val input = sock.getInputStream()
        val raw = java.io.ByteArrayOutputStream()
        val tmp = ByteArray(4096)
        var headerEnd = -1
        while (headerEnd < 0) {
            val n = input.read(tmp)
            if (n <= 0) throw IOException("Premature EOF before HTTP header end")
            raw.write(tmp, 0, n)
            val cur = raw.toByteArray()
            for (i in 0..(cur.size - 4)) {
                if (cur[i] == '\r'.code.toByte() &&
                    cur[i + 1] == '\n'.code.toByte() &&
                    cur[i + 2] == '\r'.code.toByte() &&
                    cur[i + 3] == '\n'.code.toByte()
                ) {
                    headerEnd = i + 4
                    break
                }
            }
        }
        val snapshot = raw.toByteArray()
        val headerText = String(snapshot, 0, headerEnd, Charsets.UTF_8)
        val bodyOut = java.io.ByteArrayOutputStream()
        if (snapshot.size > headerEnd) {
            bodyOut.write(snapshot, headerEnd, snapshot.size - headerEnd)
        }
        while (bodyOut.size() < initialBodyBytesToRead) {
            val want = minOf(tmp.size, initialBodyBytesToRead - bodyOut.size())
            val n = input.read(tmp, 0, want)
            if (n < 0) break
            if (n > 0) bodyOut.write(tmp, 0, n)
        }
        transferred = true
        return PausedRangeSocket(sock, headerText, bodyOut.toByteArray())
    } finally {
        if (!transferred) {
            runCatching { sock.close() }
        }
    }
    }

internal fun drainSocketRemaining(paused: PausedRangeSocket): ByteArray {
    val out = java.io.ByteArrayOutputStream(paused.bodyPrefix.size + 65_536)
    out.write(paused.bodyPrefix)
    val buf = ByteArray(65_536)
    val input = paused.socket.getInputStream()
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        if (n > 0) out.write(buf, 0, n)
    }
    return out.toByteArray()
    }


internal fun ByteArrayOutputStream.writeU16BE(v: Int) {
    write((v ushr 8) and 0xFF)
    write(v and 0xFF)
}

internal fun ByteArrayOutputStream.writeU16LE(v: Int) {
    write(v and 0xFF)
    write((v ushr 8) and 0xFF)
}

internal fun ByteArrayOutputStream.writeU24BE(v: Int) {
    write((v ushr 16) and 0xFF)
    write((v ushr 8) and 0xFF)
    write(v and 0xFF)
}

internal fun ByteArrayOutputStream.writeU32BE(v: Long) {
    write(((v ushr 24) and 0xFFL).toInt())
    write(((v ushr 16) and 0xFFL).toInt())
    write(((v ushr 8) and 0xFFL).toInt())
    write((v and 0xFFL).toInt())
}

internal fun ByteArrayOutputStream.writeU32LE(v: Long) {
    write((v and 0xFFL).toInt())
    write(((v ushr 8) and 0xFFL).toInt())
    write(((v ushr 16) and 0xFFL).toInt())
    write(((v ushr 24) and 0xFFL).toInt())
}

internal fun ByteArrayOutputStream.writeSynchsafe32(v: Int) {
    write((v ushr 21) and 0x7F)
    write((v ushr 14) and 0x7F)
    write((v ushr 7) and 0x7F)
    write(v and 0x7F)
}

internal fun packPcmLittleEndian(planarChannels: Array<IntArray>, numSamples: Int, bitDepth: Int): ByteArray {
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

internal fun build24BitWavBytes(planarChannels: Array<IntArray>, numSamples: Int, sampleRate: Int): ByteArray =
        buildPcmWavBytes(planarChannels, numSamples, sampleRate, bitDepth = 24)

internal fun build16BitWavBytes(planarChannels: Array<IntArray>, numSamples: Int, sampleRate: Int): ByteArray =
        buildPcmWavBytes(planarChannels, numSamples, sampleRate, bitDepth = 16)


internal fun buildPcmWavBytes(planarChannels: Array<IntArray>, numSamples: Int, sampleRate: Int, bitDepth: Int): ByteArray {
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


