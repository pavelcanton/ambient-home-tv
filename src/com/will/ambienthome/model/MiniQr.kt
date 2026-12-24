package com.will.ambienthome.model

import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlin.math.abs

/**
 * Компактный zero-dep QR-кодер ISO/IEC 18004 на чистом Kotlin (Byte mode, Versions 1–4, ECC-L).
 * Кодирует LAN URL до 78 байт UTF-8 (без PIN в URL). 100% JVM-тестируемость.
 */
object MiniQr {

    class Matrix(
        val version: Int,
        val size: Int,
        modules: BooleanArray
    ) {
        private val modules: BooleanArray = modules.copyOf()

        init {
            require(version in 1..40 && size == 17 + 4 * version && this.modules.size.toLong() == size.toLong() * size.toLong()) {
                "Invalid QR matrix: version=$version size=$size modules=${this.modules.size}"
            }
        }

        fun get(x: Int, y: Int): Boolean =
            x in 0 until size && y in 0 until size && modules[y * size + x]
    }

    const val MAX_UTF8_BYTES: Int = 78

    private val DATA_CW_COUNTS = intArrayOf(0, 19, 34, 55, 80)
    private val EC_CW_COUNTS = intArrayOf(0, 7, 10, 15, 20)
    private val MAX_BYTE_CAPS = intArrayOf(0, 17, 32, 53, 78)

    fun encodeOrNull(text: String): Matrix? = try {
        encode(text)
    } catch (_: IllegalArgumentException) {
        null
    }

    fun encode(text: String): Matrix {
        val payload = encodeUtf8Strict(text)
        val version = (1..4).firstOrNull { payload.size <= MAX_BYTE_CAPS[it] }
            ?: throw IllegalArgumentException("Payload exceeds QR v4-L capacity ($MAX_UTF8_BYTES bytes): ${payload.size}")
        val dataCw = buildDataCodewords(payload, DATA_CW_COUNTS[version])
        val ecCw = computeReedSolomon(dataCw, EC_CW_COUNTS[version])
        val allCw = ByteArray(dataCw.size + ecCw.size).also {
            System.arraycopy(dataCw, 0, it, 0, dataCw.size)
            System.arraycopy(ecCw, 0, it, dataCw.size, ecCw.size)
        }

        val size = 17 + version * 4
        val isFunc = BooleanArray(size * size)
        val base = BooleanArray(size * size)
        drawFunctionPatterns(version, size, base, isFunc)
        placeCodewords(size, allCw, base, isFunc)

        var bestPenalty = Int.MAX_VALUE
        var bestModules = base
        for (mask in 0 until 8) {
            val cand = base.copyOf()
            applyMask(size, cand, isFunc, mask)
            drawFormatBits(size, cand, isFunc, mask)
            val pen = computePenalty(size, cand)
            if (pen < bestPenalty) {
                bestPenalty = pen
                bestModules = cand
            }
        }
        return Matrix(version = version, size = size, modules = bestModules)
    }

    private fun encodeUtf8Strict(text: String): ByteArray {
        if (text.length > MAX_UTF8_BYTES) {
            throw IllegalArgumentException("Payload exceeds QR v4-L capacity ($MAX_UTF8_BYTES bytes)")
        }
        val enc = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val bb = try {
            enc.encode(CharBuffer.wrap(text))
        } catch (e: CharacterCodingException) {
            throw IllegalArgumentException("Invalid UTF-16 surrogate in QR payload", e)
        }
        return ByteArray(bb.remaining()).also { bb.get(it) }
    }

    private fun buildDataCodewords(payload: ByteArray, dataCwCount: Int): ByteArray {
        val totalBits = dataCwCount * 8
        val bits = BooleanArray(totalBits)
        var pos = 0
        fun putBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) if (pos < totalBits) bits[pos++] = ((value ushr i) and 1) != 0
        }
        putBits(0b0100, 4) // Byte mode
        putBits(payload.size, 8) // 8-bit char count for v1..v9
        for (b in payload) putBits(b.toInt() and 0xFF, 8)
        putBits(0, minOf(4, totalBits - pos))
        while (pos % 8 != 0 && pos < totalBits) pos++
        var padByte = 0xEC
        while (pos + 8 <= totalBits) {
            putBits(padByte, 8)
            padByte = if (padByte == 0xEC) 0x11 else 0xEC
        }
        return ByteArray(dataCwCount) { i ->
            var v = 0
            for (b in 0 until 8) if (bits[i * 8 + b]) v = v or (1 shl (7 - b))
            v.toByte()
        }
    }

    internal fun computeReedSolomon(data: ByteArray, ecLen: Int): ByteArray {
        require(ecLen in 1..255) { "Invalid Reed-Solomon ecLen: $ecLen" }
        val gen = rsGeneratorPoly(ecLen)
        val rem = IntArray(ecLen)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecLen - 1)
            rem[ecLen - 1] = 0
            for (j in 0 until ecLen) rem[j] = rem[j] xor gfMul(gen[j], factor)
        }
        return ByteArray(ecLen) { rem[it].toByte() }
    }

    internal fun rsGeneratorPoly(degree: Int): IntArray {
        require(degree in 1..255) { "Invalid Reed-Solomon degree: $degree" }
        val res = IntArray(degree).apply { this[degree - 1] = 1 }
        var root = 1
        for (i in 0 until degree) {
            for (j in 0 until degree) {
                res[j] = gfMul(res[j], root)
                if (j + 1 < degree) res[j] = res[j] xor res[j + 1]
            }
            root = gfMul(root, 2)
        }
        return res
    }

    internal fun gfMul(a: Int, b: Int): Int {
        var x = a and 0xFF
        var y = b and 0xFF
        var acc = 0
        repeat(8) {
            if ((y and 1) != 0) acc = acc xor x
            val hi = x and 0x80
            x = (x shl 1) and 0xFF
            if (hi != 0) x = x xor 0x1D
            y = y ushr 1
        }
        return acc
    }

    private fun drawFunctionPatterns(version: Int, size: Int, mods: BooleanArray, isFunc: BooleanArray) {
        for (i in 0 until size) {
            setFunc(size, mods, isFunc, 6, i, i % 2 == 0)
            setFunc(size, mods, isFunc, i, 6, i % 2 == 0)
        }
        drawFinder(size, mods, isFunc, 3, 3)
        drawFinder(size, mods, isFunc, size - 4, 3)
        drawFinder(size, mods, isFunc, 3, size - 4)
        if (version >= 2) {
            val c = size - 7
            for (dy in -2..2) for (dx in -2..2) {
                setFunc(size, mods, isFunc, c + dx, c + dy, maxOf(abs(dx), abs(dy)) != 1)
            }
        }
        drawFormatBits(size, mods, isFunc, 0)
    }

    private fun drawFinder(size: Int, mods: BooleanArray, isFunc: BooleanArray, cx: Int, cy: Int) {
        for (dy in -4..4) for (dx in -4..4) {
            val x = cx + dx
            val y = cy + dy
            if (x in 0 until size && y in 0 until size) {
                val dist = maxOf(abs(dx), abs(dy))
                setFunc(size, mods, isFunc, x, y, dist != 2 && dist != 4)
            }
        }
    }

    private fun drawFormatBits(size: Int, mods: BooleanArray, isFunc: BooleanArray, mask: Int) {
        val data = (0b01 shl 3) or (mask and 0x7) // ECC-L = 01
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        val bits = ((data shl 10) or rem) xor 0x5412

        for (i in 0..5) setFunc(size, mods, isFunc, 8, i, ((bits ushr i) and 1) != 0)
        setFunc(size, mods, isFunc, 8, 7, ((bits ushr 6) and 1) != 0)
        setFunc(size, mods, isFunc, 8, 8, ((bits ushr 7) and 1) != 0)
        setFunc(size, mods, isFunc, 7, 8, ((bits ushr 8) and 1) != 0)
        for (i in 9 until 15) setFunc(size, mods, isFunc, 14 - i, 8, ((bits ushr i) and 1) != 0)
        for (i in 0 until 8) setFunc(size, mods, isFunc, size - 1 - i, 8, ((bits ushr i) and 1) != 0)
        for (i in 8 until 15) setFunc(size, mods, isFunc, 8, size - 15 + i, ((bits ushr i) and 1) != 0)
        setFunc(size, mods, isFunc, 8, size - 8, true) // Dark module
    }

    private fun placeCodewords(size: Int, allCw: ByteArray, mods: BooleanArray, isFunc: BooleanArray) {
        var bitIdx = 0
        val totalBits = allCw.size * 8
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) for (j in 0 until 2) {
                val x = right - j
                val y = if (((right + 1) and 2) == 0) size - 1 - vert else vert
                val idx = y * size + x
                if (!isFunc[idx] && bitIdx < totalBits) {
                    val cw = allCw[bitIdx ushr 3].toInt() and 0xFF
                    mods[idx] = ((cw ushr (7 - (bitIdx and 7))) and 1) != 0
                    bitIdx++
                }
            }
            right -= 2
        }
    }

    private fun applyMask(size: Int, mods: BooleanArray, isFunc: BooleanArray, mask: Int) {
        for (y in 0 until size) for (x in 0 until size) {
            val idx = y * size + x
            if (isFunc[idx]) continue
            val invert = when (mask) {
                0 -> (x + y) % 2 == 0
                1 -> y % 2 == 0
                2 -> x % 3 == 0
                3 -> (x + y) % 3 == 0
                4 -> ((y / 2) + (x / 3)) % 2 == 0
                5 -> (x * y) % 2 + (x * y) % 3 == 0
                6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
            }
            if (invert) mods[idx] = !mods[idx]
        }
    }

    private fun computePenalty(size: Int, mods: BooleanArray): Int {
        var penalty = 0
        for (y in 0 until size) penalty += linePenalty(size) { x -> mods[y * size + x] }
        for (x in 0 until size) penalty += linePenalty(size) { y -> mods[y * size + x] }
        for (y in 0 until size - 1) for (x in 0 until size - 1) {
            val c = mods[y * size + x]
            if (c == mods[y * size + x + 1] && c == mods[(y + 1) * size + x] && c == mods[(y + 1) * size + x + 1]) {
                penalty += 3
            }
        }
        var dark = 0
        for (m in mods) if (m) dark++
        val total = size * size
        return penalty + (abs(dark * 20 - total * 10) / total) * 10
    }

    private inline fun linePenalty(size: Int, at: (Int) -> Boolean): Int {
        var p = 0
        var runColor = at(0)
        var runLen = 1
        for (i in 1 until size) {
            val c = at(i)
            if (c == runColor) {
                runLen++
                if (runLen == 5) p += 3 else if (runLen > 5) p += 1
            } else {
                runColor = c
                runLen = 1
            }
        }
        for (i in 0..size - 11) {
            if (matchesFinder(i, at, 0b10111010000) || matchesFinder(i, at, 0b00001011101)) p += 40
        }
        return p
    }

    private inline fun matchesFinder(start: Int, at: (Int) -> Boolean, pat: Int): Boolean {
        for (k in 0 until 11) if (at(start + k) != (((pat ushr (10 - k)) and 1) != 0)) return false
        return true
    }

    private fun setFunc(size: Int, mods: BooleanArray, isFunc: BooleanArray, x: Int, y: Int, dark: Boolean) {
        val idx = y * size + x
        mods[idx] = dark
        isFunc[idx] = true
    }
}
