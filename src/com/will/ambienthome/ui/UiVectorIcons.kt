package com.will.ambienthome.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import com.will.ambienthome.model.WeatherIcon
import com.will.ambienthome.model.snapToGraphemeBoundary
import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan

/**
 * Shared zero-alloc Canvas vector glyph helpers, monochrome dialog icon drawables,
 * and deduplicated text ellipsize / alpha utilities across the UI module.
 * Zero R.*, zero data.*, zero HWUI bitmap recycling.
 */
internal object UiVectorIcons {

    private const val MAX_COMBINING_MARKS_RUN = 8
    private const val MAX_FINITE_ELLIPSIZE_CLUSTERS = 512
    private val SLIDER_OFFSETS = floatArrayOf(-0.34f, 0f, 0.34f)
    private val SLIDER_KNOBS = floatArrayOf(-0.22f, 0.25f, -0.10f)
    private val QUICK_SIGNS = floatArrayOf(-1f, 1f)
    private val CHAR_BREAK_ITERATOR = object : ThreadLocal<BreakIterator>() {
        override fun initialValue(): BreakIterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    }
    internal val STAR_UNIT_X = FloatArray(10) { i -> (cos(Math.toRadians(i * 36.0 - 90.0)) * if (i % 2 == 0) 1.0 else 0.44).toFloat() }
    internal val STAR_UNIT_Y = FloatArray(10) { i -> (sin(Math.toRadians(i * 36.0 - 90.0)) * if (i % 2 == 0) 1.0 else 0.44).toFloat() }
    internal val MOON_BEZIER_XY: FloatArray = buildUnitCrescentBeziers()

    private fun buildUnitCrescentBeziers(): FloatArray {
        val dx = 0.44; val dy = -0.22; val r2 = 0.80; val d = hypot(dx, dy); val theta0 = atan2(dy, dx)
        val alpha1 = acos(((1.0 + d * d - r2 * r2) / (2.0 * d)).coerceIn(-1.0, 1.0))
        val tStart = theta0 + alpha1; val sweep1 = 2.0 * Math.PI - 2.0 * alpha1
        val p1x = cos(tStart); val p1y = sin(tStart); val p2x = cos(tStart + sweep1); val p2y = sin(tStart + sweep1)
        val phi2 = atan2(p2y - dy, p2x - dx); val phi1 = atan2(p1y - dy, p1x - dx)
        var sweep2 = phi1 - phi2
        while (sweep2 > 0.0) sweep2 -= 2.0 * Math.PI
        while (sweep2 <= -2.0 * Math.PI) sweep2 += 2.0 * Math.PI
        val mid = phi2 + sweep2 * 0.5
        if (hypot(dx + r2 * cos(mid), dy + r2 * sin(mid)) > 1.0) sweep2 += 2.0 * Math.PI
        val out = FloatArray(38); out[0] = p1x.toFloat(); out[1] = p1y.toFloat(); var o = 2
        fun appendArc(cx: Double, cy: Double, r: Double, a0: Double, totalSweep: Double) {
            val seg = totalSweep / 3.0; val k = (4.0 / 3.0) * tan(seg * 0.25)
            for (s in 0 until 3) {
                val a = a0 + s * seg; val b = a + seg; val ca = cos(a); val sa = sin(a); val cb = cos(b); val sb = sin(b)
                out[o++] = (cx + r * (ca - k * sa)).toFloat(); out[o++] = (cy + r * (sa + k * ca)).toFloat()
                out[o++] = (cx + r * (cb + k * sb)).toFloat(); out[o++] = (cy + r * (sb - k * cb)).toFloat()
                out[o++] = (cx + r * cb).toFloat(); out[o++] = (cy + r * sb).toFloat()
            }
        }
        appendArc(0.0, 0.0, 1.0, tStart, sweep1); appendArc(dx, dy, r2, phi2, sweep2)
        return out
    }

    enum class DialogGlyph {
        ARROW_LEFT, ARROW_RIGHT, CHEVRON_SWAP, STAR_FILLED, STAR_OUTLINE, INFO, HIDE, MOON, WALLPAPER,
        CINEMA, PHONE, WIFI, EJECT, REFRESH, PIN_LOC, SEARCH, KEY, PLAY, STOP, GEAR, RETURN_ARROW, CLOSE, CHECK, CLOCK
    }

    fun scaleAlpha(argb: Int, masterAlpha: Int): Int {
        val m = masterAlpha.coerceIn(0, 255)
        return ((((argb ushr 24) and 0xFF) * m / 255) shl 24) or (argb and 0x00FFFFFF)
    }
    internal fun combineAlpha(paintAlpha: Int, masterAlpha: Int): Int = (paintAlpha.coerceIn(0, 255) * masterAlpha.coerceIn(0, 255)) / 255
    internal fun weatherTintColor(baseArgb: Int, paintAlpha: Int, masterAlpha: Int = 255): Int = scaleAlpha(baseArgb, combineAlpha(paintAlpha, masterAlpha))
    private fun isFastSingleUnitChar(c: Char): Boolean = c in '\u0020'..'\u007E'
    private fun isCombiningChar(cp: Int): Boolean = when (Character.getType(cp)) {
        Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt() -> true
        else -> false
    }

    internal fun snapGraphemeIndex(text: String, maxUtf16Len: Int): Int {
        if (maxUtf16Len <= 0 || text.isEmpty()) return 0
        if (maxUtf16Len >= text.length) return text.length
        if (isFastSingleUnitChar(text[maxUtf16Len - 1]) && text[maxUtf16Len] < '\u0300' && text[maxUtf16Len] != '\n') {
            var asciiPrefix = true
            for (i in 0 until maxUtf16Len) if (!isFastSingleUnitChar(text[i])) { asciiPrefix = false; break }
            if (asciiPrefix) return maxUtf16Len
        }
        val rulePos = snapToGraphemeBoundary(text, maxUtf16Len)
        if (rulePos <= 0) return 0
        val bi = CHAR_BREAK_ITERATOR.get()!!
        return try {
            bi.setText(text)
            var pos = if (bi.isBoundary(rulePos)) rulePos else bi.preceding(rulePos).coerceAtLeast(0)
            while (pos > 0 && (text[pos - 1] == '\u200D' || Character.isHighSurrogate(text[pos - 1]))) pos--
            pos
        } finally {
            bi.setText("")
        }
    }

    private fun capInputForEllipsize(text: String, capClusters: Boolean): Pair<String, Boolean> {
        val len = text.length
        var allBelow300 = true; var marksRun = 0; var needsCopy = false; var clusters = 0; var cutAt = len
        var i = 0
        while (i < len) {
            val c = text[i]
            if (c >= '\u0300') allBelow300 = false
            val cp = if (c.isHighSurrogate() && i + 1 < len && text[i + 1].isLowSurrogate()) Character.toCodePoint(c, text[i + 1]) else c.code
            val step = if (cp > 0xFFFF) 2 else 1
            if (isCombiningChar(cp)) {
                marksRun++
                if (marksRun > MAX_COMBINING_MARKS_RUN) needsCopy = true
            } else {
                if (capClusters && clusters >= MAX_FINITE_ELLIPSIZE_CLUSTERS) { cutAt = i; break }
                marksRun = 0; clusters++
            }
            i += step
        }
        val truncated = cutAt < len
        if (!needsCopy && !truncated) return text to false
        if (!needsCopy) return text.substring(0, cutAt) to true
        val sb = StringBuilder(minOf(cutAt, 2048))
        var j = 0; marksRun = 0
        while (j < cutAt) {
            val c = text[j]
            val cp = if (c.isHighSurrogate() && j + 1 < cutAt && text[j + 1].isLowSurrogate()) Character.toCodePoint(c, text[j + 1]) else c.code
            val step = if (cp > 0xFFFF) 2 else 1
            if (isCombiningChar(cp)) {
                if (marksRun < MAX_COMBINING_MARKS_RUN) { marksRun++; sb.append(text, j, j + step) }
            } else {
                marksRun = 0; sb.append(text, j, j + step)
            }
            j += step
        }
        return sb.toString() to (truncated || allBelow300.not() && false)
    }

    fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (text.isEmpty()) return ""
        if (maxWidth.isNaN() || maxWidth <= 0f) return "…"
        val infiniteW = maxWidth == Float.POSITIVE_INFINITY
        val (bounded, preCut) = capInputForEllipsize(text, capClusters = !infiniteW)
        var hasHigh = false
        for (i in 0 until bounded.length) if (bounded[i] >= '\u0300') { hasHigh = true; break }
        val src = if (!hasHigh || Normalizer.isNormalized(bounded, Normalizer.Form.NFC)) bounded
        else Normalizer.normalize(bounded, Normalizer.Form.NFC)
        if (infiniteW) return src
        if (!preCut && paint.measureText(src) <= maxWidth) return src
        val ellipsis = "…"
        val ellipsisW = paint.measureText(ellipsis)
        val avail = (maxWidth - ellipsisW).coerceAtLeast(0f)
        val rawCount = paint.breakText(src, true, avail, null).coerceIn(0, src.length)
        var count = snapGraphemeIndex(src, rawCount)
        if (count <= 0) return ellipsis
        var out = src.substring(0, count) + ellipsis
        while (count > 0 && paint.measureText(out) > maxWidth + 0.01f) {
            count = snapGraphemeIndex(src, count - 1)
            if (count <= 0) return ellipsis
            out = src.substring(0, count) + ellipsis
        }
        return out
    }

    fun drawPenumbraText(c: Canvas, text: String, x: Float, y: Float, color: Int, alpha: Int, u: Float, paint: Paint) {
        paint.color = scaleAlpha(0x38000000, alpha); c.drawText(text, x, y + 3.5f * u, paint)
        paint.color = scaleAlpha(0x6E000000, alpha); c.drawText(text, x, y + 1.4f * u, paint)
        paint.color = scaleAlpha(color, alpha); c.drawText(text, x, y, paint)
    }

    /** Closed 2-arc Bezier crescent moon (zero Skia CSG Path.op(DIFFERENCE), zero per-frame trig). */
    @JvmOverloads
    fun drawCrescentMoon(c: Canvas, cx: Float, cy: Float, r: Float, color: Int, fillPaint: Paint, path: Path, @Suppress("UNUSED_PARAMETER") tmpPath: Path = path) {
        path.reset()
        val xy = MOON_BEZIER_XY
        path.moveTo(cx + r * xy[0], cy + r * xy[1])
        var i = 2
        while (i < xy.size) {
            path.cubicTo(cx + r * xy[i], cy + r * xy[i + 1], cx + r * xy[i + 2], cy + r * xy[i + 3], cx + r * xy[i + 4], cy + r * xy[i + 5])
            i += 6
        }
        path.close()
        fillPaint.color = color
        c.drawPath(path, fillPaint)
    }

    /** Crisp 5-point vector star using precomputed unit-circle vertices (0 per-frame trig). */
    fun drawStar(c: Canvas, cx: Float, cy: Float, outerR: Float, color: Int, fillPaint: Paint, path: Path) {
        path.reset()
        path.moveTo(cx + outerR * STAR_UNIT_X[0], cy + outerR * STAR_UNIT_Y[0])
        for (i in 1 until 10) path.lineTo(cx + outerR * STAR_UNIT_X[i], cy + outerR * STAR_UNIT_Y[i])
        path.close()
        fillPaint.color = color
        c.drawPath(path, fillPaint)
    }

    /** Crisp vector eighth-note (replaces raw Unicode/emoji ♫ in NowPlaying & Ambient). */
    fun drawMusicNote(c: Canvas, cx: Float, cy: Float, r: Float, color: Int, fillPaint: Paint, strokePaint: Paint) {
        fillPaint.color = color; strokePaint.color = color
        strokePaint.strokeWidth = (r * 0.24f).coerceAtLeast(1.4f); strokePaint.strokeCap = Paint.Cap.ROUND
        val stemX = cx + r * 0.16f; val headY = cy + r * 0.48f
        c.drawCircle(cx - r * 0.22f, headY, r * 0.36f, fillPaint)
        c.drawLine(stemX, headY - r * 0.10f, stemX, cy - r * 0.72f, strokePaint)
        c.drawLine(stemX, cy - r * 0.72f, stemX + r * 0.56f, cy - r * 0.34f, strokePaint)
    }

    fun drawPlayGlyph(c: Canvas, cx: Float, cy: Float, r: Float, color: Int, fillPaint: Paint, path: Path) {
        val ox = r * 0.14f; path.reset()
        path.moveTo(cx - r * 0.62f + ox, cy - r * 0.78f); path.lineTo(cx + r * 0.86f + ox, cy)
        path.lineTo(cx - r * 0.62f + ox, cy + r * 0.78f); path.close()
        fillPaint.color = color; c.drawPath(path, fillPaint)
    }

    fun drawPauseGlyph(c: Canvas, cx: Float, cy: Float, r: Float, color: Int, fillPaint: Paint, tmpRect: RectF) {
        fillPaint.color = color
        val barW = r * 0.44f; val halfH = r * 0.78f; val gap = r * 0.26f; val rad = barW * 0.35f
        tmpRect.set(cx - gap - barW, cy - halfH, cx - gap, cy + halfH); c.drawRoundRect(tmpRect, rad, rad, fillPaint)
        tmpRect.set(cx + gap, cy - halfH, cx + gap + barW, cy + halfH); c.drawRoundRect(tmpRect, rad, rad, fillPaint)
    }

    fun drawNextGlyph(c: Canvas, cx: Float, cy: Float, r: Float, color: Int, fillPaint: Paint, path: Path, tmpRect: RectF) {
        fillPaint.color = color; path.reset()
        path.moveTo(cx - r * 0.76f, cy - r * 0.72f); path.lineTo(cx + r * 0.34f, cy)
        path.lineTo(cx - r * 0.76f, cy + r * 0.72f); path.close(); c.drawPath(path, fillPaint)
        val barW = r * 0.32f
        tmpRect.set(cx + r * 0.44f, cy - r * 0.70f, cx + r * 0.44f + barW, cy + r * 0.70f)
        c.drawRoundRect(tmpRect, barW * 0.35f, barW * 0.35f, fillPaint)
    }

    /** Connected 8-tooth mechanical cogwheel (unmistakably Settings, NEVER looks like a Sun). */
    fun drawGearIcon(c: Canvas, cx: Float, cy: Float, r: Float, color: Int, u: Float, strokePaint: Paint) {
        strokePaint.color = color; strokePaint.strokeCap = Paint.Cap.BUTT; strokePaint.strokeWidth = 3.2f * u
        c.drawCircle(cx, cy, r * 0.64f, strokePaint); strokePaint.strokeWidth = 4.2f * u
        val inner = r * 0.68f; val outer = r * 1.06f
        for (i in 0 until 8) {
            val ang = i * (Math.PI / 4.0); val ca = cos(ang).toFloat(); val sa = sin(ang).toFloat()
            c.drawLine(cx + ca * inner, cy + sa * inner, cx + ca * outer, cy + sa * outer, strokePaint)
        }
        strokePaint.strokeCap = Paint.Cap.ROUND
    }

    fun drawSlidersIcon(c: Canvas, cx: Float, cy: Float, size: Float, color: Int, u: Float, fillPaint: Paint, strokePaint: Paint) {
        val half = size * 0.5f; strokePaint.strokeWidth = 2.5f * u; strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.color = color; fillPaint.color = color
        for (i in 0..2) {
            val y = cy + SLIDER_OFFSETS[i] * size
            c.drawLine(cx - half, y, cx + half, y, strokePaint); c.drawCircle(cx + SLIDER_KNOBS[i] * size, y, 4.0f * u, fillPaint)
        }
    }

    fun drawHeadphonesIcon(c: Canvas, cx: Float, cy: Float, r: Float, color: Int, u: Float, fillPaint: Paint, strokePaint: Paint, tmpRect: RectF) {
        strokePaint.strokeWidth = 2.6f * u; strokePaint.strokeCap = Paint.Cap.ROUND; strokePaint.color = color
        tmpRect.set(cx - r, cy - r * 0.85f, cx + r, cy + r * 0.85f); c.drawArc(tmpRect, 180f, 180f, false, strokePaint)
        fillPaint.color = color
        tmpRect.set(cx - r - 2f * u, cy, cx - r + 4.5f * u, cy + r * 0.9f); c.drawRoundRect(tmpRect, 2.5f * u, 2.5f * u, fillPaint)
        tmpRect.set(cx + r - 4.5f * u, cy, cx + r + 2f * u, cy + r * 0.9f); c.drawRoundRect(tmpRect, 2.5f * u, 2.5f * u, fillPaint)
    }

    fun drawQuickIcon(c: Canvas, cx: Float, cy: Float, r: Float, color: Int, u: Float, fillPaint: Paint, tmpRect: RectF) {
        fillPaint.color = color; val gap = r * 0.56f; val box = r * 0.42f
        for (sx in QUICK_SIGNS) for (sy in QUICK_SIGNS) {
            val ox = sx * gap; val oy = sy * gap
            tmpRect.set(cx + ox - box, cy + oy - box, cx + ox + box, cy + oy + box); c.drawRoundRect(tmpRect, 3f * u, 3f * u, fillPaint)
        }
    }

    fun drawEthernetIcon(c: Canvas, cx: Float, cy: Float, size: Float, u: Float, strokePaint: Paint, tmpRect: RectF) {
        strokePaint.strokeWidth = 2.2f * u; strokePaint.strokeCap = Paint.Cap.ROUND; strokePaint.color = 0xFFFFFFFF.toInt()
        val half = size * 0.72f; val box = size * 0.24f
        tmpRect.set(cx - box, cy - half, cx + box, cy - half + box * 1.8f); c.drawRoundRect(tmpRect, 2f * u, 2f * u, strokePaint)
        c.drawLine(cx, cy - half + box * 1.8f, cx, cy, strokePaint)
        c.drawLine(cx - half * 0.75f, cy, cx + half * 0.75f, cy, strokePaint)
        c.drawLine(cx - half * 0.75f, cy, cx - half * 0.75f, cy + half * 0.45f, strokePaint)
        c.drawLine(cx + half * 0.75f, cy, cx + half * 0.75f, cy + half * 0.45f, strokePaint)
        tmpRect.set(cx - half * 0.75f - box, cy + half * 0.45f, cx - half * 0.75f + box, cy + half * 0.45f + box * 1.8f)
        c.drawRoundRect(tmpRect, 2f * u, 2f * u, strokePaint)
        tmpRect.set(cx + half * 0.75f - box, cy + half * 0.45f, cx + half * 0.75f + box, cy + half * 0.45f + box * 1.8f)
        c.drawRoundRect(tmpRect, 2f * u, 2f * u, strokePaint)
    }

    /** Wi-Fi arcs; when offline draws dim arcs + crisp coral diagonal slash (fixes dead offline branch). */
    fun drawWifiIcon(
        c: Canvas, cx: Float, bottomY: Float, radius: Float, bars: Int, online: Boolean, u: Float,
        fillPaint: Paint, strokePaint: Paint, tmpRect: RectF, activeColor: Int = 0xFFFFFFFF.toInt(), masterAlpha: Int = 255
    ) {
        val actCol = scaleAlpha(activeColor, masterAlpha)
        val dimCol = scaleAlpha(0x78FFFFFF, masterAlpha)
        fillPaint.color = if (online && bars >= 1) actCol else dimCol
        c.drawCircle(cx, bottomY, 2.4f * u, fillPaint)
        strokePaint.strokeWidth = 2.3f * u
        strokePaint.strokeCap = Paint.Cap.ROUND
        for (arc in 1..3) {
            val r = radius * (0.40f + arc * 0.24f)
            tmpRect.set(cx - r, bottomY - r, cx + r, bottomY + r)
            strokePaint.color = if (online && bars >= arc + 1) actCol else dimCol
            c.drawArc(tmpRect, 225f, 90f, false, strokePaint)
        }
        if (!online) {
            strokePaint.strokeWidth = 2.5f * u
            strokePaint.color = scaleAlpha(UiDesignSpec.STATUS_DOT_OFFLINE, masterAlpha)
            c.drawLine(cx - radius * 0.76f, bottomY - radius * 0.96f, cx + radius * 0.76f, bottomY + radius * 0.14f, strokePaint)
        }
    }

    fun drawWeatherIcon(
        c: Canvas, cx: Float, cy: Float, r: Float, icon: WeatherIcon, u: Float, fillPaint: Paint, strokePaint: Paint,
        path: Path, tmpRect: RectF, isDay: Boolean = true, tmpPath2: Path? = null, masterAlpha: Int = 255
    ) {
        val origFillA = fillPaint.alpha
        val origStrokeA = strokePaint.alpha
        val effFillA = combineAlpha(origFillA, masterAlpha)
        val effStrokeA = combineAlpha(origStrokeA, masterAlpha)
        try {
            if (icon == WeatherIcon.CLEAR) {
                if (!isDay) {
                    drawCrescentMoon(c, cx, cy, r * 0.72f, scaleAlpha(0xFFFDE68A.toInt(), effFillA), fillPaint, path, tmpPath2 ?: Path())
                    return
                }
                fillPaint.color = scaleAlpha(0xFFFBBF24.toInt(), effFillA)
                c.drawCircle(cx, cy, r * 0.48f, fillPaint)
                strokePaint.color = scaleAlpha(0xFFFBBF24.toInt(), effStrokeA)
                strokePaint.strokeWidth = 1.9f * u
                strokePaint.strokeCap = Paint.Cap.ROUND
                for (i in 0 until 8) {
                    val ang = i * (Math.PI / 4.0)
                    val ca = cos(ang).toFloat(); val sa = sin(ang).toFloat()
                    c.drawLine(cx + ca * r * 0.68f, cy + sa * r * 0.68f, cx + ca * r * 1.02f, cy + sa * r * 1.02f, strokePaint)
                }
                return
            }
            if (icon == WeatherIcon.PARTLY_CLOUDY) {
                if (isDay) {
                    fillPaint.color = scaleAlpha(0xFFFCD34D.toInt(), effFillA)
                    c.drawCircle(cx - r * 0.34f, cy - r * 0.30f, r * 0.38f, fillPaint)
                } else {
                    drawCrescentMoon(c, cx - r * 0.32f, cy - r * 0.28f, r * 0.42f, scaleAlpha(0xFFFDE68A.toInt(), effFillA), fillPaint, path, tmpPath2 ?: Path())
                }
            }
            val cloudCol = when (icon) {
                WeatherIcon.SNOW -> 0xFFE0F2FE.toInt()
                WeatherIcon.STORM -> 0xFFCBD5E1.toInt()
                else -> 0xFFE5E7EB.toInt()
            }
            fillPaint.color = scaleAlpha(cloudCol, effFillA)
            val baseY = cy + r * 0.24f
            c.drawCircle(cx - r * 0.36f, baseY - r * 0.16f, r * 0.32f, fillPaint)
            c.drawCircle(cx + r * 0.34f, baseY - r * 0.14f, r * 0.28f, fillPaint)
            c.drawCircle(cx - r * 0.02f, baseY - r * 0.36f, r * 0.42f, fillPaint)
            tmpRect.set(cx - r * 0.62f, baseY - r * 0.24f, cx + r * 0.58f, baseY + r * 0.18f)
            c.drawRoundRect(tmpRect, r * 0.20f, r * 0.20f, fillPaint)

            when (icon) {
                WeatherIcon.FOG -> {
                    strokePaint.color = scaleAlpha(0xCCCBD5E1.toInt(), effStrokeA)
                    strokePaint.strokeWidth = 2.0f * u; strokePaint.strokeCap = Paint.Cap.ROUND
                    c.drawLine(cx - r * 0.56f, baseY + r * 0.48f, cx + r * 0.56f, baseY + r * 0.48f, strokePaint)
                    c.drawLine(cx - r * 0.38f, baseY + r * 0.78f, cx + r * 0.38f, baseY + r * 0.78f, strokePaint)
                }
                WeatherIcon.RAIN -> {
                    strokePaint.color = scaleAlpha(0xFF60A5FA.toInt(), effStrokeA)
                    strokePaint.strokeWidth = 2.0f * u; strokePaint.strokeCap = Paint.Cap.ROUND
                    c.drawLine(cx - r * 0.30f, baseY + r * 0.36f, cx - r * 0.46f, baseY + r * 0.78f, strokePaint)
                    c.drawLine(cx + r * 0.16f, baseY + r * 0.36f, cx, baseY + r * 0.78f, strokePaint)
                }
                WeatherIcon.SNOW -> {
                    fillPaint.color = scaleAlpha(0xFFBAE6FD.toInt(), effFillA)
                    val dr = (1.9f * u).coerceAtLeast(1.4f)
                    c.drawCircle(cx - r * 0.38f, baseY + r * 0.56f, dr, fillPaint)
                    c.drawCircle(cx, baseY + r * 0.72f, dr, fillPaint)
                    c.drawCircle(cx + r * 0.38f, baseY + r * 0.56f, dr, fillPaint)
                }
                WeatherIcon.STORM -> {
                    path.reset()
                    path.moveTo(cx + r * 0.08f, baseY + r * 0.16f)
                    path.lineTo(cx - r * 0.26f, baseY + r * 0.58f)
                    path.lineTo(cx + r * 0.02f, baseY + r * 0.58f)
                    path.lineTo(cx - r * 0.14f, baseY + r * 0.98f)
                    path.lineTo(cx + r * 0.32f, baseY + r * 0.46f)
                    path.lineTo(cx + r * 0.04f, baseY + r * 0.46f)
                    path.close()
                    fillPaint.color = scaleAlpha(0xFFFBBF24.toInt(), effFillA)
                    c.drawPath(path, fillPaint)
                }
                else -> Unit
            }
        } finally {
            fillPaint.alpha = origFillA
            strokePaint.alpha = origStrokeA
        }
    }

    fun dialogDrawable(ctx: Context, glyph: DialogGlyph, color: Int, sizeDp: Int = 20): Drawable =
        DialogGlyphDrawable(glyph, color, Math.round(sizeDp * ctx.resources.displayMetrics.density).coerceAtLeast(12))

    fun rowAffordanceDrawable(ctx: Context, cyclic: Boolean, color: Int = 0xB8FFFFFF.toInt(), sizeDp: Int = 18): Drawable =
        dialogDrawable(ctx, if (cyclic) DialogGlyph.CHEVRON_SWAP else DialogGlyph.ARROW_RIGHT, color, sizeDp)

    fun weatherDrawable(ctx: Context, icon: WeatherIcon, isDay: Boolean = true, sizeDp: Int = 22): Drawable =
        WeatherGlyphDrawable(icon, isDay, Math.round(sizeDp * ctx.resources.displayMetrics.density).coerceAtLeast(12))

    private class WeatherGlyphDrawable(private val icon: WeatherIcon, private val isDay: Boolean, private val sizePx: Int) : Drawable() {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val p1 = Path(); private val p2 = Path(); private val rf = RectF()
        private var drawableAlpha: Int = 255
        private var drawableCf: ColorFilter? = null
        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx
        override fun getAlpha(): Int = drawableAlpha
        override fun getColorFilter(): ColorFilter? = drawableCf
        override fun draw(c: Canvas) {
            if (drawableAlpha <= 0) return
            val b = bounds; if (b.isEmpty) return
            val s = minOf(b.width(), b.height()).toFloat().coerceAtLeast(1f)
            fill.alpha = 255; stroke.alpha = 255
            drawWeatherIcon(c, b.exactCenterX(), b.exactCenterY(), s * 0.42f, icon, s / 24f, fill, stroke, p1, rf, isDay, p2, drawableAlpha)
        }
        override fun setAlpha(alpha: Int) { val next = alpha.coerceIn(0, 255); if (drawableAlpha != next) { drawableAlpha = next; invalidateSelf() } }
        override fun setColorFilter(cf: ColorFilter?) { if (drawableCf != cf) { drawableCf = cf; fill.colorFilter = cf; stroke.colorFilter = cf; invalidateSelf() } }
        @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private class DialogGlyphDrawable(private val glyph: DialogGlyph, private val color: Int, private val sizePx: Int) : Drawable() {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = this@DialogGlyphDrawable.color }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; this.color = this@DialogGlyphDrawable.color
        }
        private val p1 = Path(); private val p2 = Path(); private val rf = RectF()
        private var drawableAlpha: Int = 255
        private var drawableCf: ColorFilter? = null
        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx
        override fun getAlpha(): Int = drawableAlpha
        override fun getColorFilter(): ColorFilter? = drawableCf

        override fun draw(c: Canvas) {
            if (drawableAlpha <= 0) return
            val b = bounds; if (b.isEmpty) return
            val cx = b.exactCenterX(); val cy = b.exactCenterY()
            val s = minOf(b.width(), b.height()).toFloat().coerceAtLeast(1f); val r = s * 0.38f; val u = s / 20f
            val effCol = scaleAlpha(color, drawableAlpha)
            fill.color = effCol; stroke.color = effCol; stroke.strokeWidth = (1.9f * u).coerceAtLeast(1.5f)
            when (glyph) {
                DialogGlyph.ARROW_LEFT -> drawChevron(c, cx, cy, r, -1f)
                DialogGlyph.ARROW_RIGHT -> drawChevron(c, cx, cy, r, 1f)
                DialogGlyph.CHEVRON_SWAP -> { drawChevron(c, cx - r * 0.48f, cy, r * 0.72f, -1f); drawChevron(c, cx + r * 0.48f, cy, r * 0.72f, 1f) }
                DialogGlyph.STAR_FILLED -> drawStar(c, cx, cy, r * 1.08f, effCol, fill, p1)
                DialogGlyph.STAR_OUTLINE -> drawStarOutline(c, cx, cy, r * 1.02f)
                DialogGlyph.INFO -> {
                    c.drawCircle(cx, cy, r, stroke)
                    c.drawCircle(cx, cy - r * 0.42f, r * 0.14f, fill)
                    c.drawLine(cx, cy - r * 0.12f, cx, cy + r * 0.48f, stroke)
                }
                DialogGlyph.HIDE -> {
                    c.drawCircle(cx, cy, r, stroke)
                    c.drawLine(cx - r * 0.68f, cy - r * 0.68f, cx + r * 0.68f, cy + r * 0.68f, stroke)
                }
                DialogGlyph.MOON -> drawCrescentMoon(c, cx, cy, r, effCol, fill, p1, p2)
                DialogGlyph.WALLPAPER -> {
                    rf.set(cx - r, cy - r * 0.78f, cx + r, cy + r * 0.78f)
                    c.drawRoundRect(rf, 2.5f * u, 2.5f * u, stroke)
                    c.drawCircle(cx - r * 0.42f, cy - r * 0.28f, r * 0.18f, fill)
                    p1.reset()
                    p1.moveTo(cx - r * 0.78f, cy + r * 0.56f)
                    p1.lineTo(cx - r * 0.10f, cy - r * 0.04f)
                    p1.lineTo(cx + r * 0.28f, cy + r * 0.30f)
                    p1.lineTo(cx + r * 0.54f, cy + r * 0.06f)
                    p1.lineTo(cx + r * 0.82f, cy + r * 0.56f)
                    c.drawPath(p1, stroke)
                }
                DialogGlyph.CINEMA -> {
                    rf.set(cx - r, cy - r * 0.74f, cx + r, cy + r * 0.74f)
                    c.drawRoundRect(rf, 2.5f * u, 2.5f * u, stroke)
                    c.drawLine(cx - r, cy - r * 0.24f, cx + r, cy - r * 0.24f, stroke)
                    c.drawLine(cx - r * 0.35f, cy - r * 0.74f, cx - r * 0.10f, cy - r * 0.24f, stroke)
                    c.drawLine(cx + r * 0.25f, cy - r * 0.74f, cx + r * 0.50f, cy - r * 0.24f, stroke)
                }
                DialogGlyph.PHONE -> {
                    rf.set(cx - r * 0.60f, cy - r, cx + r * 0.60f, cy + r)
                    c.drawRoundRect(rf, 2.6f * u, 2.6f * u, stroke)
                    c.drawCircle(cx, cy + r * 0.62f, r * 0.13f, fill)
                }
                DialogGlyph.WIFI -> {
                    drawWifiIcon(c, cx, cy + r * 0.58f, r * 1.15f, 4, true, u * 0.68f, fill, stroke, rf, color, drawableAlpha)
                }
                DialogGlyph.EJECT -> {
                    p1.reset()
                    p1.moveTo(cx, cy - r * 0.86f)
                    p1.lineTo(cx + r * 0.82f, cy + r * 0.14f)
                    p1.lineTo(cx - r * 0.82f, cy + r * 0.14f)
                    p1.close()
                    c.drawPath(p1, fill)
                    rf.set(cx - r * 0.82f, cy + r * 0.44f, cx + r * 0.82f, cy + r * 0.76f)
                    c.drawRoundRect(rf, 1.5f * u, 1.5f * u, fill)
                }
                DialogGlyph.REFRESH -> {
                    rf.set(cx - r * 0.88f, cy - r * 0.88f, cx + r * 0.88f, cy + r * 0.88f)
                    c.drawArc(rf, -55f, 290f, false, stroke)
                    c.drawLine(cx + r * 0.54f, cy - r * 0.88f, cx + r * 0.62f, cy - r * 0.36f, stroke)
                    c.drawLine(cx + r * 0.12f, cy - r * 0.42f, cx + r * 0.62f, cy - r * 0.36f, stroke)
                }
                DialogGlyph.PIN_LOC -> {
                    c.drawCircle(cx, cy - r * 0.24f, r * 0.58f, stroke)
                    c.drawCircle(cx, cy - r * 0.24f, r * 0.20f, fill)
                    c.drawLine(cx - r * 0.44f, cy + r * 0.16f, cx, cy + r * 0.92f, stroke)
                    c.drawLine(cx + r * 0.44f, cy + r * 0.16f, cx, cy + r * 0.92f, stroke)
                }
                DialogGlyph.SEARCH -> {
                    c.drawCircle(cx - r * 0.18f, cy - r * 0.18f, r * 0.64f, stroke)
                    c.drawLine(cx + r * 0.28f, cy + r * 0.28f, cx + r * 0.90f, cy + r * 0.90f, stroke)
                }
                DialogGlyph.KEY -> {
                    c.drawCircle(cx - r * 0.46f, cy, r * 0.42f, stroke)
                    c.drawLine(cx - r * 0.04f, cy, cx + r * 0.94f, cy, stroke)
                    c.drawLine(cx + r * 0.54f, cy, cx + r * 0.54f, cy + r * 0.38f, stroke)
                    c.drawLine(cx + r * 0.86f, cy, cx + r * 0.86f, cy + r * 0.34f, stroke)
                }
                DialogGlyph.PLAY -> drawPlayGlyph(c, cx, cy, r * 0.92f, effCol, fill, p1)
                DialogGlyph.STOP -> {
                    rf.set(cx - r * 0.72f, cy - r * 0.72f, cx + r * 0.72f, cy + r * 0.72f)
                    c.drawRoundRect(rf, 2.2f * u, 2.2f * u, fill)
                }
                DialogGlyph.GEAR -> drawGearIcon(c, cx, cy, r * 0.92f, effCol, u * 0.64f, stroke)
                DialogGlyph.RETURN_ARROW -> {
                    c.drawLine(cx + r * 0.72f, cy - r * 0.56f, cx + r * 0.72f, cy + r * 0.22f, stroke)
                    c.drawLine(cx + r * 0.72f, cy + r * 0.22f, cx - r * 0.64f, cy + r * 0.22f, stroke)
                    c.drawLine(cx - r * 0.22f, cy - r * 0.22f, cx - r * 0.68f, cy + r * 0.22f, stroke)
                    c.drawLine(cx - r * 0.22f, cy + r * 0.66f, cx - r * 0.68f, cy + r * 0.22f, stroke)
                }
                DialogGlyph.CLOSE -> {
                    c.drawLine(cx - r * 0.66f, cy - r * 0.66f, cx + r * 0.66f, cy + r * 0.66f, stroke)
                    c.drawLine(cx + r * 0.66f, cy - r * 0.66f, cx - r * 0.66f, cy + r * 0.66f, stroke)
                }
                DialogGlyph.CHECK -> {
                    p1.reset()
                    p1.moveTo(cx - r * 0.72f, cy + r * 0.04f)
                    p1.lineTo(cx - r * 0.16f, cy + r * 0.58f)
                    p1.lineTo(cx + r * 0.76f, cy - r * 0.52f)
                    c.drawPath(p1, stroke)
                }
                DialogGlyph.CLOCK -> {
                    c.drawCircle(cx, cy, r * 0.94f, stroke)
                    c.drawLine(cx, cy, cx, cy - r * 0.54f, stroke)
                    c.drawLine(cx, cy, cx + r * 0.44f, cy + r * 0.18f, stroke)
                    c.drawCircle(cx, cy, r * 0.12f, fill)
                }
            }
        }

        private fun drawChevron(c: Canvas, cx: Float, cy: Float, r: Float, dir: Float) {
            c.drawLine(cx - r * 0.34f * dir, cy - r * 0.68f, cx + r * 0.36f * dir, cy, stroke)
            c.drawLine(cx + r * 0.36f * dir, cy, cx - r * 0.34f * dir, cy + r * 0.68f, stroke)
        }

        private fun drawStarOutline(c: Canvas, cx: Float, cy: Float, outerR: Float) {
            p1.reset()
            p1.moveTo(cx + outerR * STAR_UNIT_X[0], cy + outerR * STAR_UNIT_Y[0])
            for (i in 1 until 10) p1.lineTo(cx + outerR * STAR_UNIT_X[i], cy + outerR * STAR_UNIT_Y[i])
            p1.close()
            c.drawPath(p1, stroke)
        }

        override fun setAlpha(alpha: Int) {
            val next = alpha.coerceIn(0, 255)
            if (drawableAlpha == next) return
            drawableAlpha = next
            val eff = scaleAlpha(color, drawableAlpha)
            fill.color = eff; stroke.color = eff; invalidateSelf()
        }

        override fun setColorFilter(cf: ColorFilter?) {
            if (drawableCf == cf) return
            drawableCf = cf; fill.colorFilter = cf; stroke.colorFilter = cf; invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
