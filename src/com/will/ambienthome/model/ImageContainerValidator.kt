package com.will.ambienthome.model

import java.util.zip.CRC32

/**
 * Структурные валидаторы контейнеров PNG (W3C PNG §5.6/§11.2), JPEG (ITU-T T.81) и WebP (RFC 9649 §2.7).
 * Листовой модуль без зависимостей от других файлов проекта (0 Android-зависимостей, 0 циклов).
 */
internal object ImageContainerValidator {

    const val MAX_IMAGE_AXIS = 16_384
    const val MAX_IMAGE_PIXELS = 64_000_000L
    const val MIN_PNG_BYTES = 67
    private const val MAX_PNG_CHUNKS = 65_536
    private const val MAX_JPEG_SEGMENTS = 2048
    private const val MAX_WEBP_CHUNKS = 256
    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    fun u8(b: ByteArray, o: Int): Int = b[o].toInt() and 0xFF
    fun u24Le(b: ByteArray, o: Int): Int = u8(b, o) or (u8(b, o + 1) shl 8) or (u8(b, o + 2) shl 16)
    fun readIntBe(b: ByteArray, o: Int): Int =
        (u8(b, o) shl 24) or (u8(b, o + 1) shl 16) or (u8(b, o + 2) shl 8) or u8(b, o + 3)
    fun readIntLe(b: ByteArray, o: Int): Int =
        u8(b, o) or (u8(b, o + 1) shl 8) or (u8(b, o + 2) shl 16) or (u8(b, o + 3) shl 24)
    fun hasAscii4(b: ByteArray, o: Int, c0: Char, c1: Char, c2: Char, c3: Char): Boolean =
        b[o] == c0.code.toByte() && b[o + 1] == c1.code.toByte() &&
            b[o + 2] == c2.code.toByte() && b[o + 3] == c3.code.toByte()
    private fun isPrintableFourCc(b: ByteArray, o: Int): Boolean =
        u8(b, o) in 0x20..0x7E && u8(b, o + 1) in 0x20..0x7E &&
            u8(b, o + 2) in 0x20..0x7E && u8(b, o + 3) in 0x20..0x7E
    fun isValidImageDims(w: Int, h: Int): Boolean =
        w in 1..MAX_IMAGE_AXIS && h in 1..MAX_IMAGE_AXIS && w.toLong() * h.toLong() <= MAX_IMAGE_PIXELS

    fun isPngMagic(bytes: ByteArray): Boolean =
        bytes.size >= PNG_MAGIC.size && PNG_MAGIC.indices.all { bytes[it] == PNG_MAGIC[it] }

    fun isLegalJpegStartMarker(marker: Int): Boolean =
        marker in 0xC0..0xFE && marker !in 0xD0..0xDA && marker != 0xC8 && marker != 0xDC

    /** Проверяет SOI + опциональные 0xFF fill-байты (ITU-T T.81 §B.1.1.2) + легальный стартовый маркер. */
    fun hasValidJpegHeaderPrefix(bytes: ByteArray, len: Int = bytes.size): Boolean {
        val lim = minOf(len, bytes.size)
        if (lim < 4 || u8(bytes, 0) != 0xFF || u8(bytes, 1) != 0xD8 || u8(bytes, 2) != 0xFF) return false
        var idx = 3
        while (idx < lim && u8(bytes, idx) == 0xFF) idx++
        return idx < lim && isLegalJpegStartMarker(u8(bytes, idx))
    }

    fun detectImageExtension(bytes: ByteArray): String? = when {
        hasValidJpegHeaderPrefix(bytes, minOf(bytes.size, 65_536)) -> "jpg"
        isPngMagic(bytes) -> "png"
        bytes.size >= 12 && hasAscii4(bytes, 0, 'R', 'I', 'F', 'F') && hasAscii4(bytes, 8, 'W', 'E', 'B', 'P') -> "webp"
        else -> null
    }

    /**
     * Полная структурная проверка PNG (W3C PNG §5.4-5.6, §10.1, §11.2):
     * - сигнатура, 13B IHDR + лимиты осей/МП;
     * - CRC32 каждого чанка, reserved bit 5 третьего байта типа == 0;
     * - обязательный валидный PLTE до IDAT при colorType==3 (запрещён для 0/4);
     * - строго последовательные IDAT-чанки + RFC 1950 zlib header (CM=8, CINFO<=7, FDICT=0, FCHECK%31==0, >=10B);
     * - отклонение любых неизвестных критических чанков.
     */
    fun isValidPngStructure(bytes: ByteArray): Boolean {
        if (bytes.size < MIN_PNG_BYTES || !isPngMagic(bytes) || readIntBe(bytes, 8) != 13 || !hasAscii4(bytes, 12, 'I', 'H', 'D', 'R')) return false
        if (!isValidImageDims(readIntBe(bytes, 16), readIntBe(bytes, 20))) return false
        val bd = u8(bytes, 24); val ct = u8(bytes, 25)
        if (u8(bytes, 26) != 0 || u8(bytes, 27) != 0 || u8(bytes, 28) !in 0..1) return false
        val okDepth = when (ct) {
            0 -> bd in intArrayOf(1, 2, 4, 8, 16)
            2, 4, 6 -> bd == 8 || bd == 16
            3 -> bd in intArrayOf(1, 2, 4, 8)
            else -> false
        }
        val crc = CRC32()
        crc.update(bytes, 12, 17)
        if (!okDepth || crc.value.toInt() != readIntBe(bytes, 29)) return false

        var pos = 33
        var idatBytes = 0L
        var z0 = -1; var z1 = -1
        var sawPlte = false; var sawIdat = false; var idatClosed = false; var sawIend = false; var chunks = 0

        while (pos < bytes.size) {
            if (sawIend || ++chunks > MAX_PNG_CHUNKS || pos + 12 > bytes.size) return false
            val len = readIntBe(bytes, pos)
            val next = pos.toLong() + 12L + len.toLong()
            if (len < 0 || next > bytes.size.toLong()) return false
            for (i in 4..7) {
                val c = u8(bytes, pos + i)
                if (c !in 0x41..0x5A && c !in 0x61..0x7A) return false
            }
            if (u8(bytes, pos + 6) !in 0x41..0x5A) return false
            crc.reset()
            crc.update(bytes, pos + 4, 4 + len)
            if (crc.value.toInt() != readIntBe(bytes, pos + 8 + len)) return false

            val isCritical = (u8(bytes, pos + 4) and 0x20) == 0
            when {
                hasAscii4(bytes, pos + 4, 'I', 'H', 'D', 'R') -> return false
                hasAscii4(bytes, pos + 4, 'P', 'L', 'T', 'E') -> {
                    if (sawPlte || sawIdat || ct == 0 || ct == 4) return false
                    if (len < 3 || len > 768 || len % 3 != 0) return false
                    if (ct == 3 && (len / 3) > (1 shl bd)) return false
                    sawPlte = true
                }
                hasAscii4(bytes, pos + 4, 'I', 'D', 'A', 'T') -> {
                    if (idatClosed || (ct == 3 && !sawPlte)) return false
                    sawIdat = true
                    for (k in 0 until minOf(len, 2)) {
                        val zb = u8(bytes, pos + 8 + k)
                        if (z0 < 0) z0 = zb else if (z1 < 0) z1 = zb
                    }
                    idatBytes += len.toLong()
                }
                hasAscii4(bytes, pos + 4, 'I', 'E', 'N', 'D') -> {
                    if (len != 0) return false
                    sawIend = true
                }
                else -> {
                    if (isCritical) return false
                    if (sawIdat) idatClosed = true
                }
            }
            pos = next.toInt()
        }
        val validZlib = idatBytes >= 10L && z0 >= 0 && z1 >= 0 &&
            (z0 and 0x0F) == 8 && (z0 ushr 4) <= 7 && (z1 and 0x20) == 0 && (((z0 shl 8) or z1) % 31) == 0
        return validZlib && sawIend && (ct != 3 || sawPlte)
    }

    private fun isSofMarker(m: Int): Boolean = m in 0xC0..0xCF && m != 0xC4 && m != 0xC8 && m != 0xCC

    /** Единый O(1)-RAM потоковый ITU-T T.81 валидатор JPEG (SOI, 0xFF fill, single SOF, SOS Ns<=Nf, RST, EOI). */
    open class StreamingJpegValidatorCore(
        private val allowTrailingAfterEoi: Boolean = true
    ) {
        private var state = 0
        private var afterSkipState = 4
        private var curMarker = 0
        private var segLen = 0
        private var segRem = 0
        private var segments = 0
        private var sofIdx = 0
        private var sofComps = 0
        private var compByteIdx = 0
        private val sofHead = ByteArray(6)
        private var seenSof = false
        private var seenSos = false
        private var seenScanByte = false
        private var hasScanByteInCurSos = false
        private var hasScanByteSinceRst = false
        private var seenEoi = false
        private var failed = false
        private var consumedBytes: Long = 0L
        var eoiEndOffset: Long = -1L; private set

        open fun feed(buf: ByteArray, off: Int, len: Int): Boolean {
            if (failed) return false
            if (off < 0 || len < 0 || off > buf.size || len > buf.size - off) return fail()
            if (len == 0) return true
            if (state == 12) return if (allowTrailingAfterEoi) true else fail()
            var i = off
            val end = off + len
            while (i < end) {
                if (state == 12) return if (allowTrailingAfterEoi) true else fail()
                if (state == 9) {
                    val skip = minOf(segRem, end - i)
                    segRem -= skip
                    i += skip
                    consumedBytes += skip.toLong()
                    if (segRem == 0) state = afterSkipState
                    continue
                }
                val b = buf[i++].toInt() and 0xFF
                consumedBytes++
                when (state) {
                    0 -> if (b == 0xFF) state = 1 else return fail()
                    1 -> if (b == 0xD8) state = 2 else return fail()
                    2 -> if (b == 0xFF) state = 3 else return fail()
                    3 -> if (b == 0xFF) Unit else if (!isLegalJpegStartMarker(b) || !beginMarker(b)) return fail()
                    4 -> if (b == 0xFF) state = 5 else return fail()
                    5 -> if (b != 0xFF && !beginMarker(b)) return fail()
                    6 -> { segLen = b shl 8; state = 7 }
                    7 -> {
                        segLen = segLen or b
                        if (segLen < 2) return fail()
                        segRem = segLen - 2
                        if (isSofMarker(curMarker)) {
                            if (seenSof || segLen < 8) return fail()
                            sofIdx = 0
                            state = 8
                        } else if (curMarker == 0xDA) {
                            if (!seenSof || segLen < 8 || (segLen - 6) % 2 != 0) return fail()
                            state = 13
                        } else {
                            afterSkipState = 4
                            state = if (segRem == 0) 4 else 9
                        }
                    }
                    8 -> {
                        sofHead[sofIdx++] = b.toByte()
                        segRem--
                        if (sofIdx == 6) {
                            val prec = u8(sofHead, 0)
                            val h = (u8(sofHead, 1) shl 8) or u8(sofHead, 2)
                            val w = (u8(sofHead, 3) shl 8) or u8(sofHead, 4)
                            val comps = u8(sofHead, 5)
                            if ((curMarker == 0xC0 && prec != 8) || prec !in 2..16 || comps !in 1..4 ||
                                segLen != 8 + comps * 3 || !isValidImageDims(w, h)
                            ) return fail()
                            sofComps = comps
                            seenSof = true
                            compByteIdx = 0
                            state = if (segRem == 0) 4 else 14
                        }
                    }
                    14 -> {
                        segRem--
                        if (compByteIdx % 3 == 1) {
                            val hi = (b ushr 4) and 0x0F
                            val vi = b and 0x0F
                            if (hi !in 1..4 || vi !in 1..4) return fail()
                        }
                        compByteIdx++
                        if (segRem == 0) state = 4
                    }
                    13 -> {
                        segRem--
                        if (b !in 1..sofComps || segLen != 6 + 2 * b || segRem <= 0) return fail()
                        seenSos = true
                        hasScanByteInCurSos = false
                        hasScanByteSinceRst = false
                        afterSkipState = 10
                        state = 9
                    }
                    10 -> if (b == 0xFF) state = 11 else {
                        hasScanByteInCurSos = true
                        hasScanByteSinceRst = true
                        seenScanByte = true
                    }
                    11 -> when {
                        b == 0x00 -> {
                            hasScanByteInCurSos = true
                            hasScanByteSinceRst = true
                            seenScanByte = true
                            state = 10
                        }
                        b == 0xFF -> state = 15
                        b in 0xD0..0xD7 -> {
                            if (!hasScanByteSinceRst) return fail()
                            hasScanByteSinceRst = false
                            state = 10
                        }
                        b == 0xD9 -> {
                            if (!hasScanByteInCurSos) return fail()
                            seenEoi = true; eoiEndOffset = consumedBytes; state = 12
                        }
                        b == 0xD8 || b == 0x01 -> return fail()
                        b in 0xC0..0xFE -> if (!hasScanByteInCurSos || !beginMarker(b)) return fail()
                        else -> return fail()
                    }
                    15 -> when {
                        b == 0xFF -> Unit
                        b in 0xD0..0xD7 -> {
                            if (!hasScanByteSinceRst) return fail()
                            hasScanByteSinceRst = false
                            state = 10
                        }
                        b == 0xD9 -> {
                            if (!hasScanByteInCurSos) return fail()
                            seenEoi = true; eoiEndOffset = consumedBytes; state = 12
                        }
                        b == 0x00 || b == 0x01 || b == 0xD8 -> return fail()
                        b in 0xC0..0xFE -> if (!hasScanByteInCurSos || !beginMarker(b)) return fail()
                        else -> return fail()
                    }
                    else -> return fail()
                }
            }
            return !failed
        }

        open fun isCompleteValid(): Boolean = !failed && seenSof && seenSos && seenScanByte && seenEoi

        private fun beginMarker(m: Int): Boolean {
            if (++segments > MAX_JPEG_SEGMENTS) return fail()
            if (m == 0xD9) {
                return if (seenSof && seenSos && seenScanByte) {
                    seenEoi = true; eoiEndOffset = consumedBytes; state = 12; true
                } else fail()
            }
            if (m !in 0xC0..0xFE || m == 0xD8 || m == 0xC8 || m in 0xD0..0xD7) return fail()
            if (isSofMarker(m) && seenSof) return fail()
            if (m == 0xDA && !seenSof) return fail()
            curMarker = m
            state = 6
            return true
        }

        private fun fail(): Boolean {
            failed = true
            return false
        }
    }

    /** Строгая структурная проверка JPEG для загрузок (exact EOF на EOI без хвостовых polyglot-байтов). */
    fun isValidJpegStructure(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val v = StreamingJpegValidatorCore(allowTrailingAfterEoi = false)
        return v.feed(bytes, 0, bytes.size) && v.isCompleteValid()
    }

    /** Обрезает валидный JPEG ровно по маркеру EOI (0xFF 0xD9) для безопасного копирования из daily-кэша. */
    fun trimJpegToEoiOrNull(bytes: ByteArray): ByteArray? {
        if (bytes.size < 4) return null
        val v = StreamingJpegValidatorCore(allowTrailingAfterEoi = true)
        if (!v.feed(bytes, 0, bytes.size) || !v.isCompleteValid()) return null
        val end = v.eoiEndOffset
        if (end !in 4L..bytes.size.toLong()) return null
        val endInt = end.toInt()
        return if (endInt == bytes.size) bytes else bytes.copyOf(endInt)
    }

    private fun isValidWebpVp8(b: ByteArray, o: Int, sz: Int, targetW: Int = MAX_IMAGE_AXIS, targetH: Int = MAX_IMAGE_AXIS, exactDims: Boolean = false): Boolean {
        if (sz < 10 || o + 10 > b.size || (u8(b, o) and 1) != 0 ||
            u8(b, o + 3) != 0x9D || u8(b, o + 4) != 0x01 || u8(b, o + 5) != 0x2A
        ) return false
        val firstPartSize = u24Le(b, o) ushr 5
        if (firstPartSize > sz - 10) return false
        val w = u8(b, o + 6) or ((u8(b, o + 7) and 0x3F) shl 8)
        val h = u8(b, o + 8) or ((u8(b, o + 9) and 0x3F) shl 8)
        val dimsMatch = if (exactDims) (w == targetW && h == targetH) else (w <= targetW && h <= targetH)
        return dimsMatch && isValidImageDims(w, h)
    }

    private fun isValidWebpVp8L(b: ByteArray, o: Int, sz: Int, targetW: Int = MAX_IMAGE_AXIS, targetH: Int = MAX_IMAGE_AXIS, exactDims: Boolean = false): Boolean {
        if (sz < 5 || o + 5 > b.size || u8(b, o) != 0x2F) return false
        val bits = readIntLe(b, o + 1)
        val w = (bits and 0x3FFF) + 1
        val h = ((bits ushr 14) and 0x3FFF) + 1
        val dimsMatch = if (exactDims) (w == targetW && h == targetH) else (w <= targetW && h <= targetH)
        return ((bits ushr 29) and 0x7) == 0 && dimsMatch && isValidImageDims(w, h)
    }

    private fun vp8LHasAlpha(b: ByteArray, o: Int): Boolean = ((readIntLe(b, o + 1) ushr 28) and 1) != 0

    private fun isValidWebpAnmf(b: ByteArray, pos: Int, sz: Int, cw: Int, ch: Int, allowAlpha: Boolean): Int {
        if (sz < 24 || (u8(b, pos + 23) and 0xFC) != 0) return -1
        val fx = u24Le(b, pos + 8).toLong() * 2L; val fy = u24Le(b, pos + 11).toLong() * 2L
        val fw = u24Le(b, pos + 14) + 1; val fh = u24Le(b, pos + 17) + 1
        if (!isValidImageDims(fw, fh) || fx + fw.toLong() > cw.toLong() || fy + fh.toLong() > ch.toLong()) return -1
        val end = pos + 8 + sz; var sub = pos + 24; var hasFrame = false; var frameAlpha = false; var seenAlph = false; var pendingAlph = false; var subs = 0
        while (sub < end) {
            if (++subs > MAX_WEBP_CHUNKS || sub + 8 > end || !isPrintableFourCc(b, sub)) return -1
            val sSz = readIntLe(b, sub + 4); val sPayEnd = sub.toLong() + 8L + sSz.toLong()
            val sPad = sSz and 1; val sNext = sPayEnd + sPad.toLong()
            if (sSz < 0 || sNext > end.toLong() || (sPad == 1 && b[sPayEnd.toInt()] != 0.toByte())) return -1
            if (pendingAlph && !hasAscii4(b, sub, 'V', 'P', '8', ' ')) return -1
            when {
                hasAscii4(b, sub, 'V', 'P', '8', 'X') || hasAscii4(b, sub, 'A', 'N', 'I', 'M') || hasAscii4(b, sub, 'A', 'N', 'M', 'F') -> return -1
                hasAscii4(b, sub, 'A', 'L', 'P', 'H') ->
                    if (!allowAlpha || seenAlph || hasFrame || sSz < 1) return -1 else { seenAlph = true; pendingAlph = true }
                hasAscii4(b, sub, 'V', 'P', '8', ' ') ->
                    if (hasFrame || !isValidWebpVp8(b, sub + 8, sSz, fw, fh, exactDims = true)) return -1 else { frameAlpha = seenAlph; pendingAlph = false; hasFrame = true }
                hasAscii4(b, sub, 'V', 'P', '8', 'L') -> {
                    if (seenAlph || hasFrame || !isValidWebpVp8L(b, sub + 8, sSz, fw, fh, exactDims = true)) return -1
                    val a = vp8LHasAlpha(b, sub + 8); if (a && !allowAlpha) return -1
                    frameAlpha = a; hasFrame = true
                }
            }
            sub = sNext.toInt()
        }
        return if (!hasFrame || pendingAlph) -1 else if (frameAlpha) 1 else 0
    }

    /** Полная структурная проверка WebP (RFC 9649 §2.7: обязательный 0x00 pad, флаги VP8X, точные размеры холста/кадров). */
    fun isValidWebpStructure(bytes: ByteArray): Boolean {
        if (bytes.size < 20 || !hasAscii4(bytes, 0, 'R', 'I', 'F', 'F') || !hasAscii4(bytes, 8, 'W', 'E', 'B', 'P')) return false
        val riffSize = readIntLe(bytes, 4)
        if (riffSize < 12 || riffSize.toLong() + 8L != bytes.size.toLong()) return false
        val cSize = readIntLe(bytes, 16)
        val cPayEnd = 20L + cSize.toLong(); val cPad = cSize and 1; val cEnd = cPayEnd + cPad.toLong()
        if (cSize < 0 || cEnd > bytes.size.toLong() || (cPad == 1 && bytes[cPayEnd.toInt()] != 0.toByte())) return false
        return when {
            hasAscii4(bytes, 12, 'V', 'P', '8', ' ') -> cEnd == bytes.size.toLong() && isValidWebpVp8(bytes, 20, cSize)
            hasAscii4(bytes, 12, 'V', 'P', '8', 'L') -> cEnd == bytes.size.toLong() && isValidWebpVp8L(bytes, 20, cSize)
            hasAscii4(bytes, 12, 'V', 'P', '8', 'X') -> {
                if (cSize != 10 || bytes.size < 30 || (u8(bytes, 20) and 0xC1) != 0 ||
                    bytes[21] != 0.toByte() || bytes[22] != 0.toByte() || bytes[23] != 0.toByte()
                ) return false
                val cw = u24Le(bytes, 24) + 1; val ch = u24Le(bytes, 27) + 1
                if (!isValidImageDims(cw, ch)) return false
                val flags = u8(bytes, 20)
                val isAnim = (flags and 0x02) != 0; val hasAlphaFlag = (flags and 0x10) != 0
                var pos = 30; var hasImg = false; var seenAnim = false; var seenAnmf = false; var seenAlph = false; var pendingAlph = false; var anyFrameAlpha = false; var chunks = 0
                while (pos < bytes.size) {
                    if (++chunks > MAX_WEBP_CHUNKS || pos + 8 > bytes.size || !isPrintableFourCc(bytes, pos)) return false
                    val sz = readIntLe(bytes, pos + 4)
                    val payEnd = pos.toLong() + 8L + sz.toLong(); val pad = sz and 1; val next = payEnd + pad.toLong()
                    if (sz < 0 || next > bytes.size.toLong() || (pad == 1 && bytes[payEnd.toInt()] != 0.toByte())) return false
                    if (pendingAlph && !hasAscii4(bytes, pos, 'V', 'P', '8', ' ')) return false
                    when {
                        hasAscii4(bytes, pos, 'V', 'P', '8', 'X') -> return false
                        hasAscii4(bytes, pos, 'A', 'L', 'P', 'H') ->
                            if (isAnim || !hasAlphaFlag || seenAlph || hasImg || sz < 1) return false else { seenAlph = true; pendingAlph = true }
                        hasAscii4(bytes, pos, 'V', 'P', '8', ' ') ->
                            if (isAnim || hasImg || hasAlphaFlag != pendingAlph || !isValidWebpVp8(bytes, pos + 8, sz, cw, ch, exactDims = true)) return false else { pendingAlph = false; hasImg = true }
                        hasAscii4(bytes, pos, 'V', 'P', '8', 'L') ->
                            if (isAnim || seenAlph || hasImg || !isValidWebpVp8L(bytes, pos + 8, sz, cw, ch, exactDims = true) || vp8LHasAlpha(bytes, pos + 8) != hasAlphaFlag) return false else hasImg = true
                        hasAscii4(bytes, pos, 'A', 'N', 'I', 'M') ->
                            if (!isAnim || seenAnim || seenAnmf || sz != 6) return false else seenAnim = true
                        hasAscii4(bytes, pos, 'A', 'N', 'M', 'F') -> {
                            val fr = if (!isAnim || !seenAnim) -1 else isValidWebpAnmf(bytes, pos, sz, cw, ch, hasAlphaFlag)
                            if (fr < 0) return false else { seenAnmf = true; hasImg = true; if (fr == 1) anyFrameAlpha = true }
                        }
                    }
                    pos = next.toInt()
                }
                hasImg && !pendingAlph && (!isAnim || (seenAnim && (!hasAlphaFlag || anyFrameAlpha)))
            }
            else -> false
        }
    }
}
