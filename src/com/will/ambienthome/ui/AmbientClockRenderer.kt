package com.will.ambienthome.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AmbientOverlayData
import com.will.ambienthome.model.NightSchedule
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Ambient clock & subtle overlay renderer on HWC WallpaperSurfaceView (runs 1x/min, 0 steady-state allocs).
 * Features a seamless tight-bounds feathered RadialGradient corner vignette (zero hard-edge slab),
 * 4 styles including Horological Analog Dial (unit-cached RadialGradient, double bezel, 12 o'clock twin baton,
 * legible minor ticks, counterweight hands with cast shadows, ringed pinion cap), and zero-emoji vectors.
 */
internal class AmbientClockRenderer {

    private companion object {
        val LOCALE_RU: Locale = Locale.forLanguageTag("ru")
        val SCRIM_STOPS = floatArrayOf(0f, 0.58f, 1f)
        val DIAL_STOPS = floatArrayOf(0f, 1f)
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tfThin = Typeface.create("sans-serif-thin", Typeface.NORMAL)
    private val tfLight = Typeface.create("sans-serif-light", Typeface.NORMAL)
    private val tfMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val tmpRect = RectF()
    private val tmpFm = Paint.FontMetrics()
    private val tmpPath = Path()
    private val tmpPath2 = Path()
    private val scrimColors = IntArray(3)
    private val dialColors = IntArray(2)

    private var cachedLayout: UiDesignSpec.AmbientSafeSpec = UiDesignSpec.computeSafeAmbientLayout(0, 0, 0, AmbientClockStyle.THIN)
    private var lastW: Int = -1; private var lastH: Int = -1; private var lastTick: Int = -1
    private var lastStyle: AmbientClockStyle? = null

    private var cachedScrimShader: RadialGradient? = null
    private var lastScrimPeakA: Int = -1
    private var cachedDialShader: RadialGradient? = null
    private var lastDialAlpha: Int = -1

    private var boundsW: Int = -1; private var boundsH: Int = -1; private var boundsTick: Int = -1
    private var boundsStyle: AmbientClockStyle? = null
    private var boundsTime: String = ""; private var boundsDate: String = ""
    private var boundsWeather: String = ""; private var boundsSleep: String = ""; private var boundsNp: String = ""
    private var tightLeft: Float = 0f; private var tightTop: Float = 0f; private var tightRight: Float = 0f; private var tightBottom: Float = 0f

    private var cachedDateKey: String = ""; private var cachedDateStyle: AmbientClockStyle? = null
    private var cachedDateMaxW: Float = -1f; private var cachedDateU: Float = -1f; private var cachedDateDraw: String = ""
    private var cachedWeatherKey: String = ""; private var cachedWeatherMaxW: Float = -1f
    private var cachedWeatherU: Float = -1f; private var cachedWeatherDraw: String = ""
    private var cachedNpKey: String = ""; private var cachedNpMaxW: Float = -1f
    private var cachedNpU: Float = -1f; private var cachedNpDraw: String = ""
    private var cachedCapKey: String = ""; private var cachedCapW: Int = -1; private var cachedCapH: Int = -1
    private var cachedCapCorner: Int = -1; private var cachedCapDraw: String = ""
    private var cachedCapRect: UiDesignSpec.RectSpec = UiDesignSpec.RectSpec.EMPTY

    fun draw(
        canvas: Canvas,
        timeText: String,
        dateText: String,
        tickCount: Int,
        overlay: AmbientOverlayData
    ) {
        if (timeText.isEmpty()) return
        val cw = canvas.width
        val ch = canvas.height
        if (cw <= 0 || ch <= 0) return

        val layout = getLayout(cw, ch, tickCount, overlay.clockStyle)
        val alpha = if (overlay.blackout) 92 else NightSchedule.clockLuminanceAlpha(overlay.nightActive)

        if (!overlay.blackout) {
            drawCornerVignette(canvas, cw, ch, tickCount, timeText, dateText, overlay, layout)
        }
        when (overlay.clockStyle) {
            AmbientClockStyle.THIN -> drawThinStyle(canvas, timeText, dateText, layout, alpha)
            AmbientClockStyle.CINEMA -> drawCinemaStyle(canvas, timeText, dateText, layout, alpha, overlay.nightActive)
            AmbientClockStyle.MINIMAL -> drawMinimalStyle(canvas, timeText, dateText, layout, alpha)
            AmbientClockStyle.ANALOG -> drawAnalogStyle(canvas, timeText, dateText, layout, alpha, overlay.nightActive)
        }
        drawAmbientMeta(canvas, overlay, layout, alpha)
        if (!overlay.blackout && overlay.caption.isNotBlank()) {
            drawPhotoCaption(canvas, overlay.caption, cw, ch, layout.corner, alpha, layout.u)
        }
    }

    private fun getLayout(cw: Int, ch: Int, tickCount: Int, style: AmbientClockStyle): UiDesignSpec.AmbientSafeSpec {
        if (lastW != cw || lastH != ch || lastTick != tickCount || lastStyle != style) {
            cachedLayout = UiDesignSpec.computeSafeAmbientLayout(cw, ch, tickCount, style)
            lastW = cw; lastH = ch; lastTick = tickCount; lastStyle = style
        }
        return cachedLayout
    }

    private fun drawCornerVignette(
        c: Canvas, cw: Int, ch: Int, tickCount: Int, timeText: String, dateText: String,
        overlay: AmbientOverlayData, l: UiDesignSpec.AmbientSafeSpec
    ) {
        updateTightBounds(cw, ch, tickCount, timeText, dateText, overlay, l)
        val u = l.u
        val peakA = if (overlay.nightActive) (UiDesignSpec.AMBIENT_SCRIM_NIGHT_PEAK ushr 24) and 0xFF
        else (UiDesignSpec.AMBIENT_SCRIM_PEAK ushr 24) and 0xFF
        if (cachedScrimShader == null || lastScrimPeakA != peakA) {
            scrimColors[0] = (peakA shl 24) or 0x080C12
            scrimColors[1] = (((peakA * 88) / 100) shl 24) or 0x080C12
            scrimColors[2] = 0x00080C12
            cachedScrimShader = RadialGradient(0f, 0f, 1f, scrimColors, SCRIM_STOPS, Shader.TileMode.CLAMP)
            lastScrimPeakA = peakA
        }
        val cx = (tightLeft + tightRight) * 0.5f
        val cy = (tightTop + tightBottom) * 0.5f
        val halfW = max((tightRight - tightLeft) * 0.5f, 44f * u)
        val halfH = max((tightBottom - tightTop) * 0.5f, 44f * u)
        val rx = halfW * 2.15f + 42f * u
        val ry = halfH * 2.15f + 36f * u
        c.save()
        c.translate(cx, cy)
        c.scale(rx, ry)
        fillPaint.alpha = 255
        fillPaint.shader = cachedScrimShader
        c.drawCircle(0f, 0f, 1f, fillPaint)
        fillPaint.shader = null
        c.restore()
    }

    private fun updateTightBounds(
        cw: Int, ch: Int, tickCount: Int, timeText: String, dateText: String,
        overlay: AmbientOverlayData, l: UiDesignSpec.AmbientSafeSpec
    ) {
        if (boundsW == cw && boundsH == ch && boundsTick == tickCount && boundsStyle == overlay.clockStyle &&
            boundsTime == timeText && boundsDate == dateText && boundsWeather == overlay.weatherSummary &&
            boundsSleep == overlay.sleepBadge && boundsNp == overlay.nowPlayingLine
        ) return
        val u = l.u
        textPaint.letterSpacing = 0f
        textPaint.fontFeatureSettings = "tnum"
        var maxW = when (overlay.clockStyle) {
            AmbientClockStyle.THIN -> { textPaint.typeface = tfThin; textPaint.textSize = 150f * u; textPaint.measureText(timeText) }
            AmbientClockStyle.CINEMA -> { textPaint.typeface = tfMedium; textPaint.textSize = 142f * u; textPaint.measureText(timeText) }
            AmbientClockStyle.MINIMAL -> { textPaint.typeface = tfLight; textPaint.textSize = 98f * u; textPaint.measureText(timeText) }
            AmbientClockStyle.ANALOG -> l.analogRadius * 2f
        }
        textPaint.fontFeatureSettings = null
        textPaint.typeface = tfLight
        textPaint.textSize = when (overlay.clockStyle) {
            AmbientClockStyle.THIN -> 33f * u; AmbientClockStyle.CINEMA -> 29f * u
            AmbientClockStyle.MINIMAL -> 26f * u; AmbientClockStyle.ANALOG -> 28f * u
        }
        val drawDate = getCachedDate(dateText, overlay.clockStyle, l.maxTextWidth, u)
        maxW = max(maxW, textPaint.measureText(drawDate))

        val hasWeather = overlay.weatherSummary.isNotBlank()
        val hasSleep = overlay.sleepBadge.isNotBlank()
        val hasNp = overlay.nowPlayingLine.isNotBlank()
        if (hasWeather || hasSleep) {
            textPaint.textSize = 23f * u
            val wText = if (hasWeather) getCachedWeather(overlay.weatherSummary, l.maxTextWidth, u) else ""
            val metaW = (if (hasWeather) textPaint.measureText(wText) else 0f) +
                (if (hasWeather && hasSleep) textPaint.measureText("  ·  ") else 0f) +
                (if (hasSleep) 21f * u + textPaint.measureText(overlay.sleepBadge) else 0f)
            maxW = max(maxW, min(metaW, l.maxTextWidth))
        }
        if (hasNp) {
            textPaint.textSize = 21f * u
            val npDraw = getCachedNp(overlay.nowPlayingLine, (l.maxTextWidth - 20f * u).coerceAtLeast(48f * u), u)
            maxW = max(maxW, 20f * u + textPaint.measureText(npDraw))
        }
        val cappedW = min(maxW, max(l.maxTextWidth, l.analogRadius * 2f))
        tightLeft = if (l.rightAligned) l.anchorX - cappedW else l.anchorX
        tightRight = if (l.rightAligned) l.anchorX else l.anchorX + cappedW
        tightTop = when (overlay.clockStyle) {
            AmbientClockStyle.THIN -> l.anchorY - 118f * u
            AmbientClockStyle.CINEMA -> l.anchorY - 114f * u
            AmbientClockStyle.MINIMAL -> l.anchorY - 76f * u
            AmbientClockStyle.ANALOG -> l.analogCy - l.analogRadius - 6f * u
        }
        tightBottom = when {
            hasNp && (hasWeather || hasSleep) -> l.nowPlayingY + 10f * u
            hasNp || hasWeather || hasSleep -> l.subY + 10f * u
            else -> l.dateY + 10f * u
        }
        boundsW = cw; boundsH = ch; boundsTick = tickCount; boundsStyle = overlay.clockStyle
        boundsTime = timeText; boundsDate = dateText
        boundsWeather = overlay.weatherSummary; boundsSleep = overlay.sleepBadge; boundsNp = overlay.nowPlayingLine
    }

    private fun drawThinStyle(c: Canvas, time: String, date: String, l: UiDesignSpec.AmbientSafeSpec, alpha: Int) {
        val u = l.u
        textPaint.textAlign = if (l.rightAligned) Paint.Align.RIGHT else Paint.Align.LEFT
        textPaint.typeface = tfThin
        textPaint.textSize = 150f * u
        textPaint.letterSpacing = -0.02f
        textPaint.fontFeatureSettings = "tnum"
        UiVectorIcons.drawPenumbraText(c, time, l.anchorX, l.anchorY, UiDesignSpec.AMBIENT_TIME_TEXT, alpha, u, textPaint)

        textPaint.fontFeatureSettings = null
        textPaint.typeface = tfLight
        textPaint.textSize = 33f * u
        textPaint.letterSpacing = 0.04f
        val dx = if (l.rightAligned) -4f * u else 6f * u
        val drawDate = getCachedDate(date, AmbientClockStyle.THIN, l.maxTextWidth, u)
        UiVectorIcons.drawPenumbraText(c, drawDate, l.anchorX + dx, l.dateY, UiDesignSpec.AMBIENT_DATE_TEXT, alpha, u, textPaint)
        textPaint.letterSpacing = 0f
    }

    private fun drawCinemaStyle(
        c: Canvas, time: String, date: String, l: UiDesignSpec.AmbientSafeSpec, alpha: Int, night: Boolean
    ) {
        val u = l.u
        textPaint.textAlign = if (l.rightAligned) Paint.Align.RIGHT else Paint.Align.LEFT
        textPaint.typeface = tfMedium
        textPaint.textSize = 142f * u
        textPaint.letterSpacing = 0.02f
        textPaint.fontFeatureSettings = "tnum"
        val mainCol = if (night) 0xF5FFE3B8.toInt() else 0xF5FFF5E6.toInt()
        UiVectorIcons.drawPenumbraText(c, time, l.anchorX, l.anchorY, mainCol, alpha, u, textPaint)

        val lineW = 140f * u
        val lineLeft = if (l.rightAligned) l.anchorX - lineW else l.anchorX + 4f * u
        fillPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.AMBIENT_CINEMA_GOLD, (alpha * 78) / 100)
        tmpRect.set(lineLeft, l.anchorY + 17f * u, lineLeft + lineW, l.anchorY + 21f * u)
        c.drawRoundRect(tmpRect, 2f * u, 2f * u, fillPaint)

        textPaint.fontFeatureSettings = null
        textPaint.typeface = tfLight
        textPaint.textSize = 29f * u
        textPaint.letterSpacing = 0.10f
        val drawDate = getCachedDate(date, AmbientClockStyle.CINEMA, l.maxTextWidth, u)
        UiVectorIcons.drawPenumbraText(c, drawDate, l.anchorX, l.dateY, UiDesignSpec.AMBIENT_DATE_TEXT, alpha, u, textPaint)
        textPaint.letterSpacing = 0f
    }

    private fun drawMinimalStyle(c: Canvas, time: String, date: String, l: UiDesignSpec.AmbientSafeSpec, alpha: Int) {
        val u = l.u
        textPaint.textAlign = if (l.rightAligned) Paint.Align.RIGHT else Paint.Align.LEFT
        textPaint.typeface = tfLight
        textPaint.textSize = 98f * u
        textPaint.letterSpacing = 0.01f
        textPaint.fontFeatureSettings = "tnum"
        UiVectorIcons.drawPenumbraText(c, time, l.anchorX, l.anchorY, UiDesignSpec.AMBIENT_TIME_TEXT, alpha, u, textPaint)

        textPaint.fontFeatureSettings = null
        textPaint.textSize = 26f * u
        textPaint.letterSpacing = 0.03f
        val drawDate = getCachedDate(date, AmbientClockStyle.MINIMAL, l.maxTextWidth, u)
        UiVectorIcons.drawPenumbraText(c, drawDate, l.anchorX, l.dateY, UiDesignSpec.AMBIENT_DATE_TEXT, alpha, u, textPaint)
        textPaint.letterSpacing = 0f
    }

    private fun drawAnalogStyle(
        c: Canvas, time: String, date: String, l: UiDesignSpec.AmbientSafeSpec, alpha: Int, night: Boolean
    ) {
        val u = l.u
        drawAnalogDial(c, l.analogCx, l.analogCy, l.analogRadius, time, alpha, night, u)

        textPaint.textAlign = if (l.rightAligned) Paint.Align.RIGHT else Paint.Align.LEFT
        textPaint.typeface = tfLight
        textPaint.textSize = 28f * u
        textPaint.letterSpacing = 0.03f
        textPaint.fontFeatureSettings = null
        val drawDate = getCachedDate(date, AmbientClockStyle.ANALOG, l.maxTextWidth, u)
        UiVectorIcons.drawPenumbraText(c, drawDate, l.anchorX, l.dateY, UiDesignSpec.AMBIENT_DATE_TEXT, alpha, u, textPaint)
        textPaint.letterSpacing = 0f
    }

    private fun drawAnalogDial(
        c: Canvas, cx: Float, cy: Float, r: Float, time: String, alpha: Int, night: Boolean, u: Float
    ) {
        // Soft outer drop halo
        fillPaint.color = UiVectorIcons.scaleAlpha(0x36000000, alpha)
        c.drawCircle(cx, cy + 2.5f * u, r + 4.5f * u, fillPaint)

        // Unit-centered smoked sapphire crystal face (keyed ONLY on alpha -> 0 allocs/day!)
        if (cachedDialShader == null || lastDialAlpha != alpha) {
            dialColors[0] = UiVectorIcons.scaleAlpha(UiDesignSpec.ANALOG_DIAL_TOP, alpha)
            dialColors[1] = UiVectorIcons.scaleAlpha(UiDesignSpec.ANALOG_DIAL_BOT, alpha)
            cachedDialShader = RadialGradient(0f, -0.24f, 1.15f, dialColors, DIAL_STOPS, Shader.TileMode.CLAMP)
            lastDialAlpha = alpha
        }
        c.save()
        c.translate(cx, cy)
        c.scale(r, r)
        fillPaint.alpha = 255
        fillPaint.shader = cachedDialShader
        c.drawCircle(0f, 0f, 1f, fillPaint)
        fillPaint.shader = null
        c.restore()

        // Double bezel + inner chapter circle
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeWidth = 2.2f * u
        strokePaint.color = UiVectorIcons.scaleAlpha(0xD2FFFFFF.toInt(), alpha)
        c.drawCircle(cx, cy, r, strokePaint)
        strokePaint.strokeWidth = 1.0f * u
        strokePaint.color = UiVectorIcons.scaleAlpha(0x38FFFFFF, alpha)
        c.drawCircle(cx, cy, r * 0.945f, strokePaint)
        strokePaint.color = UiVectorIcons.scaleAlpha(0x29FFFFFF, alpha)
        c.drawCircle(cx, cy, r * 0.73f, strokePaint)

        // 12 o'clock twin baton + 3/6/9 cardinals + legible minor batons (>= 0xAD)
        val majorCol = UiVectorIcons.scaleAlpha(UiDesignSpec.ANALOG_MAJOR_TICK, alpha)
        val minorCol = UiVectorIcons.scaleAlpha(UiDesignSpec.ANALOG_MINOR_TICK, alpha)
        for (i in 0 until 12) {
            if (i == 0) {
                strokePaint.strokeWidth = 2.4f * u
                strokePaint.color = majorCol
                val sep = 3.2f * u
                c.drawLine(cx - sep, cy - r * 0.90f, cx - sep, cy - r * 0.74f, strokePaint)
                c.drawLine(cx + sep, cy - r * 0.90f, cx + sep, cy - r * 0.74f, strokePaint)
                continue
            }
            val ang = Math.toRadians(i * 30.0 - 90.0)
            val ca = cos(ang).toFloat(); val sa = sin(ang).toFloat()
            val major = i % 3 == 0
            val rIn = r * (if (major) 0.75f else 0.81f)
            val rOut = r * 0.90f
            strokePaint.strokeWidth = (if (major) 3.4f else 2.2f) * u
            strokePaint.color = if (major) majorCol else minorCol
            c.drawLine(cx + ca * rIn, cy + sa * rIn, cx + ca * rOut, cy + sa * rOut, strokePaint)
        }

        val packed = UiDesignSpec.parseHourMinute(time)
        val h = UiDesignSpec.unpackHour(packed); val m = UiDesignSpec.unpackMinute(packed)
        val hourDeg = UiDesignSpec.analogHourAngleDeg(h, m).toDouble()
        val minDeg = UiDesignSpec.analogMinuteAngleDeg(m).toDouble()
        val minColor = if (night) UiDesignSpec.ANALOG_MIN_HAND_NIGHT else UiDesignSpec.ANALOG_MIN_HAND_DAY

        drawCounterweightHand(c, cx, cy, hourDeg, r * 0.50f, r * 0.14f, 5.2f * u, UiVectorIcons.scaleAlpha(UiDesignSpec.ANALOG_HOUR_HAND, alpha), alpha, u)
        drawCounterweightHand(c, cx, cy, minDeg, r * 0.72f, r * 0.19f, 3.2f * u, UiVectorIcons.scaleAlpha(minColor, alpha), alpha, u)

        fillPaint.color = UiVectorIcons.scaleAlpha(minColor, alpha)
        c.drawCircle(cx, cy, 5.8f * u, fillPaint)
        fillPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.ANALOG_PINION_CORE, alpha)
        c.drawCircle(cx, cy, 2.4f * u, fillPaint)
    }

    private fun drawCounterweightHand(
        c: Canvas, cx: Float, cy: Float, deg: Double, tipLen: Float, tailLen: Float, width: Float, color: Int, alpha: Int, u: Float
    ) {
        val rad = Math.toRadians(deg)
        val ca = cos(rad).toFloat(); val sa = sin(rad).toFloat()
        val sx = cx - ca * tailLen; val sy = cy - sa * tailLen
        val ex = cx + ca * tipLen; val ey = cy + sa * tipLen
        strokePaint.strokeWidth = width
        strokePaint.color = UiVectorIcons.scaleAlpha(0x58000000, alpha)
        c.drawLine(sx + 1.5f * u, sy + 2.4f * u, ex + 1.5f * u, ey + 2.4f * u, strokePaint)
        strokePaint.color = color
        c.drawLine(sx, sy, ex, ey, strokePaint)
    }

    private fun drawAmbientMeta(c: Canvas, overlay: AmbientOverlayData, l: UiDesignSpec.AmbientSafeSpec, alpha: Int) {
        val u = l.u
        val hasWeather = overlay.weatherSummary.isNotBlank() && !overlay.blackout
        val hasSleep = overlay.sleepBadge.isNotBlank()
        var curY = l.subY

        textPaint.typeface = tfLight
        textPaint.fontFeatureSettings = "tnum"
        if (hasWeather || hasSleep) {
            textPaint.textSize = 23f * u
            val sleepCol = UiVectorIcons.scaleAlpha(UiDesignSpec.AMBIENT_PIN_GOLD, alpha)
            val moonR = 7.5f * u; val moonSlot = 21f * u
            val sep = "  ·  "
            val sepW = if (hasWeather && hasSleep) textPaint.measureText(sep) else 0f
            val sleepTextW = if (hasSleep) textPaint.measureText(overlay.sleepBadge) else 0f
            val weatherBudget = (l.maxTextWidth - (if (hasSleep) moonSlot + sleepTextW + sepW else 0f)).coerceAtLeast(48f * u)
            val weatherText = if (hasWeather) getCachedWeather(overlay.weatherSummary, weatherBudget, u) else ""
            val weatherW = if (hasWeather) textPaint.measureText(weatherText) else 0f
            val totalW = weatherW + sepW + (if (hasSleep) moonSlot + sleepTextW else 0f)
            var cursorX = if (l.rightAligned) l.anchorX - totalW else l.anchorX

            textPaint.textAlign = Paint.Align.LEFT
            if (hasWeather) {
                UiVectorIcons.drawPenumbraText(c, weatherText, cursorX, curY, UiDesignSpec.AMBIENT_META_TEXT, alpha, u, textPaint)
                cursorX += weatherW
            }
            if (hasWeather && hasSleep) {
                UiVectorIcons.drawPenumbraText(c, sep, cursorX, curY, UiDesignSpec.AMBIENT_META_TEXT, alpha, u, textPaint)
                cursorX += sepW
            }
            if (hasSleep) {
                textPaint.getFontMetrics(tmpFm)
                val glyphCy = curY + (tmpFm.ascent + tmpFm.descent) * 0.5f
                UiVectorIcons.drawCrescentMoon(c, cursorX + moonR, glyphCy, moonR, sleepCol, fillPaint, tmpPath, tmpPath2)
                UiVectorIcons.drawPenumbraText(c, overlay.sleepBadge, cursorX + moonSlot, curY, UiDesignSpec.AMBIENT_META_TEXT, alpha, u, textPaint)
            }
            curY = l.nowPlayingY
        }

        if (overlay.nowPlayingLine.isNotBlank() && !overlay.blackout) {
            textPaint.textSize = 21f * u
            textPaint.fontFeatureSettings = null
            val noteSlot = 20f * u
            val npBudget = (l.maxTextWidth - noteSlot).coerceAtLeast(48f * u)
            val npText = getCachedNp(overlay.nowPlayingLine, npBudget, u)
            val totalW = noteSlot + textPaint.measureText(npText)
            val startX = if (l.rightAligned) l.anchorX - totalW else l.anchorX
            val npBaseCol = if (overlay.nightActive) UiDesignSpec.AMBIENT_NP_TEXT_NIGHT else UiDesignSpec.AMBIENT_NP_TEXT
            val npIconCol = UiVectorIcons.scaleAlpha(npBaseCol, alpha)
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.getFontMetrics(tmpFm)
            val glyphCy = curY + (tmpFm.ascent + tmpFm.descent) * 0.5f
            UiVectorIcons.drawMusicNote(c, startX + 6.5f * u, glyphCy, 6.8f * u, npIconCol, fillPaint, strokePaint)
            UiVectorIcons.drawPenumbraText(c, npText, startX + noteSlot, curY, npBaseCol, alpha, u, textPaint)
        }
        textPaint.fontFeatureSettings = null
    }

    private fun drawPhotoCaption(c: Canvas, caption: String, cw: Int, ch: Int, clockCorner: Int, alpha: Int, u: Float) {
        textPaint.typeface = tfLight
        textPaint.textSize = 19f * u
        textPaint.fontFeatureSettings = null
        if (cachedCapKey != caption || cachedCapW != cw || cachedCapH != ch || cachedCapCorner != clockCorner) {
            val safe = UiDesignSpec.safeRect(cw, ch)
            val maxTextW = (min(safe.width * 0.36f, cw * 0.36f) - 28f * u).coerceAtLeast(24f * u)
            cachedCapDraw = UiVectorIcons.ellipsize(caption, textPaint, maxTextW)
            cachedCapRect = UiDesignSpec.computeCaptionRect(cw, ch, clockCorner, textPaint.measureText(cachedCapDraw))
            cachedCapKey = caption; cachedCapW = cw; cachedCapH = ch; cachedCapCorner = clockCorner
        }
        val r = cachedCapRect
        if (r.isEmpty) return
        tmpRect.set(r.left, r.top, r.right, r.bottom)
        fillPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.AMBIENT_CAPTION_BG, alpha)
        c.drawRoundRect(tmpRect, r.height * 0.5f, r.height * 0.5f, fillPaint)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.AMBIENT_CAPTION_TEXT, alpha)
        textPaint.getFontMetrics(tmpFm)
        c.drawText(cachedCapDraw, r.centerX, r.centerY - (tmpFm.ascent + tmpFm.descent) * 0.5f, textPaint)
    }

    private fun getCachedDate(raw: String, style: AmbientClockStyle, maxW: Float, u: Float): String {
        if (cachedDateKey != raw || cachedDateStyle != style || cachedDateMaxW != maxW || cachedDateU != u) {
            val formatted = if (style == AmbientClockStyle.CINEMA) raw.uppercase(LOCALE_RU) else raw
            cachedDateDraw = UiVectorIcons.ellipsize(formatted, textPaint, maxW)
            cachedDateKey = raw; cachedDateStyle = style; cachedDateMaxW = maxW; cachedDateU = u
        }
        return cachedDateDraw
    }

    private fun getCachedWeather(raw: String, maxW: Float, u: Float): String {
        if (cachedWeatherKey != raw || cachedWeatherMaxW != maxW || cachedWeatherU != u) {
            cachedWeatherDraw = UiVectorIcons.ellipsize(raw, textPaint, maxW)
            cachedWeatherKey = raw; cachedWeatherMaxW = maxW; cachedWeatherU = u
        }
        return cachedWeatherDraw
    }

    private fun getCachedNp(raw: String, maxW: Float, u: Float): String {
        if (cachedNpKey != raw || cachedNpMaxW != maxW || cachedNpU != u) {
            cachedNpDraw = UiVectorIcons.ellipsize(raw, textPaint, maxW)
            cachedNpKey = raw; cachedNpMaxW = maxW; cachedNpU = u
        }
        return cachedNpDraw
    }
}
