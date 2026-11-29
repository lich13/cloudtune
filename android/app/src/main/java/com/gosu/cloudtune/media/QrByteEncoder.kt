package com.gosu.cloudtune.media

/**
 * Pure-Kotlin ISO/IEC 18004 QR Code encoder supporting Versions 1–40 in Byte mode (UTF-8)
 * at Error Correction Level M, including full 8-mask penalty evaluation.
 */
internal object QrByteEncoder {
    // ISO/IEC 18004 Table 9 — Level M: EC codewords per block for versions 1..40
    private val EC_CODEWORDS_PER_BLOCK_M = intArrayOf(
        0,
        10, 16, 26, 18, 24, 16, 18, 22, 22, 26,
        30, 22, 22, 24, 24, 28, 28, 26, 26, 26,
        26, 28, 28, 28, 28, 28, 28, 28, 28, 28,
        28, 28, 28, 28, 28, 28, 28, 28, 28, 28
    )

    // ISO/IEC 18004 Table 9 — Level M: Total number of error correction blocks for versions 1..40
    private val NUM_EC_BLOCKS_M = intArrayOf(
        0,
        1, 1, 1, 2, 2, 4, 4, 4, 5, 5,
        5, 8, 9, 9, 10, 10, 11, 13, 14, 16,
        17, 17, 18, 20, 21, 23, 25, 26, 28, 29,
        31, 33, 35, 37, 38, 40, 43, 45, 47, 49
    )

    fun encodeUtf8(content: String): Array<BooleanArray> {
        val payload = content.toByteArray(Charsets.UTF_8)
        require(payload.isNotEmpty()) { "QR payload must not be empty" }

        var chosenVersion = -1
        var dataCapacityBytes = 0
        for (ver in 1..40) {
            val totalCodewords = getNumRawDataModules(ver) / 8
            val numBlocks = NUM_EC_BLOCKS_M[ver]
            val ecPerBlock = EC_CODEWORDS_PER_BLOCK_M[ver]
            val dataCodewords = totalCodewords - numBlocks * ecPerBlock
            val countBits = if (ver <= 9) 8 else 16
            val neededBits = 4 + countBits + payload.size * 8
            if (neededBits <= dataCodewords * 8) {
                chosenVersion = ver
                dataCapacityBytes = dataCodewords
                break
            }
        }
        require(chosenVersion in 1..40) { "QR payload exceeds Version 40-M capacity (${payload.size} bytes)" }

        val dataCodewords = buildDataCodewords(payload, chosenVersion, dataCapacityBytes)
        val allCodewords = addEccAndInterleave(dataCodewords, chosenVersion)

        val size = chosenVersion * 4 + 17
        val modules = Array(size) { BooleanArray(size) }
        val isFunction = Array(size) { BooleanArray(size) }

        drawFunctionPatterns(chosenVersion, size, modules, isFunction)
        drawCodewords(allCodewords, size, modules, isFunction)

        var bestMask = 0
        var minPenalty = Int.MAX_VALUE
        for (mask in 0..7) {
            applyMask(mask, size, modules, isFunction)
            drawFormatBits(mask, size, modules, isFunction)
            val penalty = computePenaltyScore(size, modules)
            if (penalty < minPenalty) {
                minPenalty = penalty
                bestMask = mask
            }
            applyMask(mask, size, modules, isFunction) // revert XOR
        }

        applyMask(bestMask, size, modules, isFunction)
        drawFormatBits(bestMask, size, modules, isFunction)
        return modules
    }

    private fun buildDataCodewords(payload: ByteArray, version: Int, capacityBytes: Int): ByteArray {
        val capacityBits = capacityBytes * 8
        val bits = ArrayList<Int>(capacityBits)
        fun appendBits(value: Int, len: Int) {
            for (i in len - 1 downTo 0) {
                bits.add((value ushr i) and 1)
            }
        }
        // Byte mode indicator = 0100
        appendBits(0b0100, 4)
        appendBits(payload.size, if (version <= 9) 8 else 16)
        for (b in payload) {
            appendBits(b.toInt() and 0xFF, 8)
        }
        // Terminator up to 4 zero bits
        val terminator = minOf(4, capacityBits - bits.size)
        repeat(terminator) { bits.add(0) }
        // Pad to byte boundary
        while (bits.size % 8 != 0) {
            bits.add(0)
        }
        // Pad bytes 0xEC, 0x11 alternating
        var padIndex = 0
        while (bits.size < capacityBits) {
            appendBits(if (padIndex % 2 == 0) 0xEC else 0x11, 8)
            padIndex++
        }
        val out = ByteArray(capacityBytes)
        for (i in 0 until capacityBytes) {
            var v = 0
            for (b in 0 until 8) {
                v = (v shl 1) or bits[i * 8 + b]
            }
            out[i] = v.toByte()
        }
        return out
    }

    private fun addEccAndInterleave(data: ByteArray, version: Int): ByteArray {
        val numBlocks = NUM_EC_BLOCKS_M[version]
        val blockEccLen = EC_CODEWORDS_PER_BLOCK_M[version]
        val rawCodewords = getNumRawDataModules(version) / 8
        val numShortBlocks = numBlocks - (rawCodewords % numBlocks)
        val shortBlockLen = rawCodewords / numBlocks
        val shortDataLen = shortBlockLen - blockEccLen

        val rsDivisor = reedSolomonDivisor(blockEccLen)
        val dataBlocks = ArrayList<ByteArray>(numBlocks)
        val eccBlocks = ArrayList<ByteArray>(numBlocks)
        var offset = 0
        for (i in 0 until numBlocks) {
            val dataLen = shortDataLen + if (i < numShortBlocks) 0 else 1
            val blockData = data.copyOfRange(offset, offset + dataLen)
            offset += dataLen
            dataBlocks.add(blockData)
            eccBlocks.add(reedSolomonRemainder(blockData, rsDivisor))
        }

        val result = ByteArray(rawCodewords)
        var pos = 0
        val maxDataLen = shortDataLen + 1
        for (col in 0 until maxDataLen) {
            for (blk in 0 until numBlocks) {
                if (col < dataBlocks[blk].size) {
                    result[pos++] = dataBlocks[blk][col]
                }
            }
        }
        for (col in 0 until blockEccLen) {
            for (blk in 0 until numBlocks) {
                result[pos++] = eccBlocks[blk][col]
            }
        }
        return result
    }

    private fun getNumRawDataModules(ver: Int): Int {
        val size = ver * 4 + 17
        var total = size * size
        total -= 3 * 64 // 3 finder patterns + separators (8x8 each)
        total -= 2 * 15 + 1 // 2 format info strips + dark module
        total -= 2 * (size - 16) // 2 timing patterns
        if (ver >= 2) {
            val numAlign = ver / 7 + 2
            total -= (numAlign * numAlign - 3) * 25 // alignment patterns (5x5)
            total += (numAlign - 2) * 2 * 5 // overlap between alignment and timing patterns
        }
        if (ver >= 7) {
            total -= 2 * 18 // 2 version info blocks (3x6)
        }
        return total
    }

    private fun alignmentPatternPositions(ver: Int, size: Int): IntArray {
        if (ver == 1) return IntArray(0)
        val numAlign = ver / 7 + 2
        val step = if (ver == 32) {
            26
        } else {
            ((ver * 4 + numAlign * 2 + 1) / (numAlign * 2 - 2)) * 2
        }
        val positions = IntArray(numAlign)
        positions[0] = 6
        var pos = size - 7
        for (i in numAlign - 1 downTo 1) {
            positions[i] = pos
            pos -= step
        }
        return positions
    }

    private fun drawFunctionPatterns(
        ver: Int,
        size: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>
    ) {
        fun setFunctionModule(x: Int, y: Int, isDark: Boolean) {
            modules[y][x] = isDark
            isFunction[y][x] = true
        }

        // Timing patterns
        for (i in 0 until size) {
            setFunctionModule(6, i, i % 2 == 0)
            setFunctionModule(i, 6, i % 2 == 0)
        }

        // Finder patterns (3 corners) + white separators
        fun drawFinder(cx: Int, cy: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val x = cx + dx
                    val y = cy + dy
                    if (x in 0 until size && y in 0 until size) {
                        val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                        setFunctionModule(x, y, dist != 2 && dist != 4)
                    }
                }
            }
        }
        drawFinder(3, 3)
        drawFinder(size - 4, 3)
        drawFinder(3, size - 4)

        // Alignment patterns
        val alignPos = alignmentPatternPositions(ver, size)
        for (i in alignPos.indices) {
            for (j in alignPos.indices) {
                if ((i == 0 && j == 0) ||
                    (i == 0 && j == alignPos.lastIndex) ||
                    (i == alignPos.lastIndex && j == 0)
                ) continue
                val cx = alignPos[j]
                val cy = alignPos[i]
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                        setFunctionModule(cx + dx, cy + dy, dist != 1)
                    }
                }
            }
        }

        // Reserve format bits + dark module
        drawFormatBits(0, size, modules, isFunction)

        // Version blocks for ver >= 7
        if (ver >= 7) {
            var rem = ver
            repeat(12) {
                rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25)
            }
            val bits = (ver shl 12) or rem
            for (i in 0 until 18) {
                val dark = ((bits ushr i) and 1) != 0
                val a = size - 11 + (i % 3)
                val b = i / 3
                setFunctionModule(a, b, dark)
                setFunctionModule(b, a, dark)
            }
        }
    }

    private fun drawFormatBits(
        mask: Int,
        size: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>
    ) {
        fun setFn(x: Int, y: Int, dark: Boolean) {
            modules[y][x] = dark
            isFunction[y][x] = true
        }
        // EC Level M format indicator = 00
        val data = (0b00 shl 3) or mask
        var rem = data
        repeat(10) {
            rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
        }
        val bits = ((data shl 10) or rem) xor 0x5412

        for (i in 0..5) setFn(8, i, ((bits ushr i) and 1) != 0)
        setFn(8, 7, ((bits ushr 6) and 1) != 0)
        setFn(8, 8, ((bits ushr 7) and 1) != 0)
        setFn(7, 8, ((bits ushr 8) and 1) != 0)
        for (i in 9..14) setFn(14 - i, 8, ((bits ushr i) and 1) != 0)

        for (i in 0..7) setFn(size - 1 - i, 8, ((bits ushr i) and 1) != 0)
        for (i in 8..14) setFn(8, size - 15 + i, ((bits ushr i) and 1) != 0)
        setFn(8, size - 8, true) // fixed dark module
    }

    private fun drawCodewords(
        codewords: ByteArray,
        size: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>
    ) {
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    if (!isFunction[y][x] && bitIdx < totalBits) {
                        val byteVal = codewords[bitIdx ushr 3].toInt() and 0xFF
                        modules[y][x] = ((byteVal ushr (7 - (bitIdx and 7))) and 1) != 0
                        bitIdx++
                    }
                }
            }
            right -= 2
        }
    }

    private fun applyMask(
        mask: Int,
        size: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>
    ) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                if (isFunction[y][x]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (y / 2 + x / 3) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                    else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                }
                if (invert) modules[y][x] = !modules[y][x]
            }
        }
    }

    private fun computePenaltyScore(size: Int, modules: Array<BooleanArray>): Int {
        var score = 0
        // N1: 5+ consecutive same-color modules in row/col
        for (y in 0 until size) {
            var runColor = modules[y][0]
            var runLen = 1
            for (x in 1 until size) {
                if (modules[y][x] == runColor) {
                    runLen++
                    if (runLen == 5) score += 3 else if (runLen > 5) score += 1
                } else {
                    runColor = modules[y][x]
                    runLen = 1
                }
            }
        }
        for (x in 0 until size) {
            var runColor = modules[0][x]
            var runLen = 1
            for (y in 1 until size) {
                if (modules[y][x] == runColor) {
                    runLen++
                    if (runLen == 5) score += 3 else if (runLen > 5) score += 1
                } else {
                    runColor = modules[y][x]
                    runLen = 1
                }
            }
        }
        // N2: 2x2 blocks
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = modules[y][x]
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) {
                    score += 3
                }
            }
        }
        // N3: Finder-like 1:1:3:1:1 patterns preceded or followed by 4 light modules
        fun hasLightRun(rowOrCol: Boolean, fixed: Int, from: Int, toExclusive: Int): Boolean {
            if (from < 0 || toExclusive > size) return false
            for (k in from until toExclusive) {
                val dark = if (rowOrCol) modules[fixed][k] else modules[k][fixed]
                if (dark) return false
            }
            return true
        }
        for (i in 0 until size) {
            for (j in 0..size - 7) {
                if (modules[i][j] && !modules[i][j + 1] && modules[i][j + 2] &&
                    modules[i][j + 3] && modules[i][j + 4] && !modules[i][j + 5] && modules[i][j + 6]
                ) {
                    if (hasLightRun(true, i, j - 4, j) || hasLightRun(true, i, j + 7, j + 11)) score += 40
                }
                if (modules[j][i] && !modules[j + 1][i] && modules[j + 2][i] &&
                    modules[j + 3][i] && modules[j + 4][i] && !modules[j + 5][i] && modules[j + 6][i]
                ) {
                    if (hasLightRun(false, i, j - 4, j) || hasLightRun(false, i, j + 7, j + 11)) score += 40
                }
            }
        }
        // N4: Dark module balance
        var darkCount = 0
        for (y in 0 until size) {
            for (x in 0 until size) {
                if (modules[y][x]) darkCount++
            }
        }
        val total = size * size
        val k = (kotlin.math.abs(darkCount * 20 - total * 10) + total - 1) / total - 1
        if (k > 0) score += k * 10
        return score
    }

    private fun gfMultiply(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            z = z xor (((y ushr i) and 1) * x)
        }
        return z
    }

    private fun reedSolomonDivisor(degree: Int): ByteArray {
        val result = ByteArray(degree)
        result[degree - 1] = 1
        var root = 1
        repeat(degree) {
            for (j in 0 until degree) {
                result[j] = gfMultiply(result[j].toInt() and 0xFF, root).toByte()
                if (j + 1 < degree) {
                    result[j] = (result[j].toInt() xor result[j + 1].toInt()).toByte()
                }
            }
            root = gfMultiply(root, 0x02)
        }
        return result
    }

    private fun reedSolomonRemainder(data: ByteArray, divisor: ByteArray): ByteArray {
        val result = ByteArray(divisor.size)
        for (b in data) {
            val factor = (b.toInt() xor result[0].toInt()) and 0xFF
            System.arraycopy(result, 1, result, 0, result.size - 1)
            result[result.lastIndex] = 0
            for (i in result.indices) {
                result[i] = (result[i].toInt() xor gfMultiply(divisor[i].toInt() and 0xFF, factor)).toByte()
            }
        }
        return result
    }
}
