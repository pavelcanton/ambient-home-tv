package com.will.ambienthome.model

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Генератор самодостаточных PWA-иконок (SVG, PNG 180/192/512, ICO 32x32) и manifest.json
 * на чистом Kotlin (Deflater + CRC32, 0 бинарников в git, 0 ослаблений CSP).
 */
object WebRemoteIcons {

    private const val BG_R = 9
    private const val BG_G = 13
    private const val BG_B = 20
    private const val CARD_R = 18
    private const val CARD_G = 28
    private const val CARD_B = 44
    private const val ACC_R = 127
    private const val ACC_G = 216
    private const val ACC_B = 160

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    private val _svgBytes: ByteArray = (
        """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 192 192">""" +
            """<rect width="192" height="192" rx="42" fill="#090d14"/>""" +
            """<rect x="14" y="14" width="164" height="164" rx="34" fill="#121c2c" stroke="#23364f" stroke-width="4"/>""" +
            """<circle cx="96" cy="96" r="46" fill="none" stroke="#7fd8a0" stroke-width="12"/>""" +
            """<circle cx="96" cy="96" r="18" fill="#7fd8a0"/>""" +
            """</svg>"""
        ).toByteArray(Charsets.UTF_8)

    private val _png192Bytes: ByteArray by lazy { renderIconPng(192) }
    private val _png512Bytes: ByteArray by lazy { renderIconPng(512) }
    private val _appleTouchPngBytes: ByteArray by lazy { renderIconPng(180) }
    private val _faviconIcoBytes: ByteArray by lazy { buildIcoWrappingPng(renderIconPng(32), 32) }

    private val _manifestBytes: ByteArray = MiniJson.stringify(
        linkedMapOf(
            "id" to "/",
            "name" to "Ambient Home Remote",
            "short_name" to "Ambient TV",
            "description" to "Локальный LAN-пульт управления Ambient Home для Android TV",
            "start_url" to "/",
            "scope" to "/",
            "display" to "standalone",
            "orientation" to "any",
            "background_color" to "#090d14",
            "theme_color" to "#090d14",
            "lang" to "ru",
            "icons" to listOf(
                linkedMapOf("src" to "/icon.svg", "sizes" to "any", "type" to "image/svg+xml", "purpose" to "any"),
                linkedMapOf("src" to "/icon-192.png", "sizes" to "192x192", "type" to "image/png", "purpose" to "any maskable"),
                linkedMapOf("src" to "/icon-512.png", "sizes" to "512x512", "type" to "image/png", "purpose" to "any maskable")
            )
        )
    ).toByteArray(Charsets.UTF_8)

    val svgBytes: ByteArray get() = _svgBytes.copyOf()
    val png192Bytes: ByteArray get() = _png192Bytes.copyOf()
    val png512Bytes: ByteArray get() = _png512Bytes.copyOf()
    val appleTouchPngBytes: ByteArray get() = _appleTouchPngBytes.copyOf()
    val faviconIcoBytes: ByteArray get() = _faviconIcoBytes.copyOf()
    val manifestBytes: ByteArray get() = _manifestBytes.copyOf()

    internal fun renderIconPng(size: Int): ByteArray {
        val s = size.coerceIn(16, 512)
        val stride = 1 + s * 3
        val raw = ByteArray(s * stride)
        val half = (s - 1) * 0.5
        val rCard = s * 0.42
        val rRing = s * 0.24
        val ringHalfW = maxOf(1.2, s * 0.032)
        val rDot = s * 0.095
        for (y in 0 until s) {
            val rowOff = y * stride
            raw[rowOff] = 0
            val dy = y - half
            val ay = abs(dy)
            for (x in 0 until s) {
                val dx = x - half
                val ax = abs(dx)
                val dist = sqrt(dx * dx + dy * dy)
                val inCard = ax <= rCard && ay <= rCard
                val ringDist = abs(dist - rRing)
                val accentAlpha = when {
                    dist <= rDot -> ((rDot - dist + 0.7).coerceIn(0.0, 1.0))
                    ringDist <= ringHalfW + 0.8 -> ((ringHalfW + 0.8 - ringDist).coerceIn(0.0, 1.0))
                    else -> 0.0
                }
                val baseR = if (inCard) CARD_R else BG_R
                val baseG = if (inCard) CARD_G else BG_G
                val baseB = if (inCard) CARD_B else BG_B
                val pxOff = rowOff + 1 + x * 3
                raw[pxOff] = (baseR + (ACC_R - baseR) * accentAlpha).toInt().coerceIn(0, 255).toByte()
                raw[pxOff + 1] = (baseG + (ACC_G - baseG) * accentAlpha).toInt().coerceIn(0, 255).toByte()
                raw[pxOff + 2] = (baseB + (ACC_B - baseB) * accentAlpha).toInt().coerceIn(0, 255).toByte()
            }
        }
        val ihdr = ByteArray(13)
        putIntBe(ihdr, 0, s)
        putIntBe(ihdr, 4, s)
        ihdr[8] = 8
        ihdr[9] = 2
        val idat = zlibCompress(raw)
        val out = ByteArrayOutputStream(PNG_SIGNATURE.size + idat.size + 64)
        out.write(PNG_SIGNATURE)
        writePngChunk(out, "IHDR", ihdr)
        writePngChunk(out, "IDAT", idat)
        writePngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    internal fun buildIcoWrappingPng(pngBytes: ByteArray, size: Int): ByteArray {
        require(ImageContainerValidator.isValidPngStructure(pngBytes)) {
            "ICO payload must be a structurally valid PNG"
        }
        val ihdrW = readIntBe(pngBytes, 16)
        val ihdrH = readIntBe(pngBytes, 20)
        require(ihdrW in 1..256 && ihdrH in 1..256) {
            "ICO PNG dimensions out of 1..256 range: ${ihdrW}x$ihdrH"
        }
        require(size in 1..256 && size == ihdrW && size == ihdrH) {
            "ICO size=$size does not match PNG IHDR ${ihdrW}x$ihdrH"
        }
        val bitDepth = pngBytes[24].toInt() and 0xFF
        val colorType = pngBytes[25].toInt() and 0xFF
        val bpp = when (colorType) {
            0, 3 -> bitDepth
            2 -> bitDepth * 3
            4 -> bitDepth * 2
            6 -> bitDepth * 4
            else -> throw IllegalArgumentException("Unsupported PNG colorType=$colorType")
        }
        val out = ByteArray(22 + pngBytes.size)
        out[2] = 1; out[4] = 1
        out[6] = (if (ihdrW == 256) 0 else ihdrW).toByte()
        out[7] = (if (ihdrH == 256) 0 else ihdrH).toByte()
        out[10] = 1
        out[12] = (bpp and 0xFF).toByte()
        out[13] = ((bpp ushr 8) and 0xFF).toByte()
        putIntLe(out, 14, pngBytes.size)
        putIntLe(out, 18, 22)
        pngBytes.copyInto(out, 22)
        return out
    }

    private fun readIntBe(src: ByteArray, off: Int): Int =
        ((src[off].toInt() and 0xFF) shl 24) or ((src[off + 1].toInt() and 0xFF) shl 16) or
            ((src[off + 2].toInt() and 0xFF) shl 8) or (src[off + 3].toInt() and 0xFF)

    private fun zlibCompress(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(minOf(input.size / 4 + 64, 16_384))
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n) else break
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val lenBuf = ByteArray(4)
        putIntBe(lenBuf, 0, data.size)
        out.write(lenBuf)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32().apply { update(typeBytes); update(data) }.value.toInt()
        putIntBe(lenBuf, 0, crc)
        out.write(lenBuf)
    }

    private fun putIntBe(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v ushr 24).toByte(); dst[off + 1] = (v ushr 16).toByte()
        dst[off + 2] = (v ushr 8).toByte(); dst[off + 3] = v.toByte()
    }

    private fun putIntLe(dst: ByteArray, off: Int, v: Int) {
        dst[off] = v.toByte(); dst[off + 1] = (v ushr 8).toByte()
        dst[off + 2] = (v ushr 16).toByte(); dst[off + 3] = (v ushr 24).toByte()
    }
}
