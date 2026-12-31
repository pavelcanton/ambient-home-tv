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
import kotlin.math.abs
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

    internal companion object {
        const val BLACKOUT_BRIGHTNESS_DIM: Int = 0; const val BLACKOUT_BRIGHTNESS_ULTRA_DIM: Int = 1; const val BLACKOUT_BRIGHTNESS_TRUE_BLACK: Int = 2
        const val BLACKOUT_ALPHA_DIM: Int = 92; const val BLACKOUT_ALPHA_ULTRA_DIM: Int = 36; const val BLACKOUT_ALPHA_TRUE_BLACK: Int = 0
        const val AMBIENT_WEATHER_CREDIT: String = " · Open-Meteo (CC BY 4.0)"
        val LOCALE_RU: Locale = Locale.forLanguageTag("ru")
        val SCRIM_STOPS = floatArrayOf(0f, 0.58f, 1f); val DIAL_STOPS = floatArrayOf(0f, 1f)
        fun blackoutClockAlphaForPreset(preset: Int): Int = when (preset) {
            BLACKOUT_BRIGHTNESS_ULTRA_DIM -> BLACKOUT_ALPHA_ULTRA_DIM
            BLACKOUT_BRIGHTNESS_TRUE_BLACK -> BLACKOUT_ALPHA_TRUE_BLACK
            else -> BLACKOUT_ALPHA_DIM
        }
        fun nextBlackoutBrightnessPreset(current: Int): Int = when (current) {
            BLACKOUT_BRIGHTNESS_DIM -> BLACKOUT_BRIGHTNESS_ULTRA_DIM
            BLACKOUT_BRIGHTNESS_ULTRA_DIM -> BLACKOUT_BRIGHTNESS_TRUE_BLACK
            else -> BLACKOUT_BRIGHTNESS_DIM
        }
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { style = Paint.Style.FILL }
    private val tfThin = Typeface.create("sans-serif-thin", Typeface.NORMAL)
    private val tfLight = Typeface.create("sans-serif-light", Typeface.NORMAL)
    private val tfMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val tmpRect = RectF(); private val tmpFm = Paint.FontMetrics()
    private val tmpPath = Path(); private val tmpPath2 = Path()
    private val scrimColors = IntArray(3); private val dialColors = IntArray(2)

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
    private var boundsWeather: String = ""; private var boundsWeatherHasIcon: Boolean = false
    private var boundsSleep: String = ""; private var boundsNp: String = ""
    private var tightLeft: Float = 0f; private var tightTop: Float = 0f; private var tightRight: Float = 0f; private var tightBottom: Float = 0f
    private var cachedCreditKey: String? = null; private var cachedCreditVal: String? = null

    private var cachedDateKey: String = ""; private var cachedDateStyle: AmbientClockStyle? = null
    private var cachedDateMaxW: Float = -1f; private var cachedDateU: Float = -1f
    private var cachedDateSpacing: Float = -1f; private var cachedDateDraw: String = ""
    private var cachedWeatherKey: String = ""; private var cachedWeatherMaxW: Float = -1f
    private var cachedWeatherU: Float = -1f; private var cachedWeatherDraw: String = ""
    private var cachedSleepKey: String = ""; private var cachedSleepMaxW: Float = -1f
    private var cachedSleepU: Float = -1f; private var cachedSleepDraw: String = ""
    private var cachedNpKey: String = ""; private var cachedNpMaxW: Float = -1f
    private var cachedNpU: Float = -1f; private var cachedNpDraw: String = ""
    private var metaShowWeather: Boolean = false; private var metaShowSleep: Boolean = false
    private var metaIconSlot: Float = 0f; private var metaMoonSlot: Float = 0f; private var metaSepW: Float = 0f
    private var metaWeatherText: String = ""; private var metaWeatherW: Float = 0f
    private var metaSleepText: String = ""; private var metaSleepW: Float = 0f; private var metaTotalW: Float = 0f
    private var cachedCapKey: String = ""; private var cachedCapW: Int = -1; private var cachedCapH: Int = -1
    private var cachedCapCorner: Int = -1; private var cachedCapDraw: String = ""
    private var cachedCapRect: UiDesignSpec.RectSpec = UiDesignSpec.RectSpec.EMPTY
    var blackoutBrightnessPreset: Int = BLACKOUT_BRIGHTNESS_DIM

    @JvmOverloads
    fun draw(
        canvas: Canvas, timeText: String, dateText: String, tickCount: Int,
        overlay: AmbientOverlayData, blackoutPreset: Int = blackoutBrightnessPreset
    ) {
        if (timeText.isEmpty()) return
        val cw = canvas.width; val ch = canvas.height
        if (cw <= 0 || ch <= 0) return

        val alpha = if (overlay.blackout) blackoutClockAlphaForPreset(blackoutPreset) else NightSchedule.clockLuminanceAlpha(overlay.nightActive)
        if (alpha <= 0) return
        val layout = getLayout(cw, ch, tickCount, overlay.clockStyle)

        if (!overlay.blackout) {
            drawCornerVignette(canvas, cw, ch, tickCount, timeText, dateText, overlay, layout)
        }
        when (overlay.clockStyle) {
            AmbientClockStyle.THIN -> drawThinStyle(canvas, timeText, dateText, layout, alpha, overlay.nightActive)
            AmbientClockStyle.CINEMA -> drawCinemaStyle(canvas, timeText, dateText, layout, alpha, overlay.nightActive)
            AmbientClockStyle.MINIMAL -> drawMinimalStyle(canvas, timeText, dateText, layout, alpha, overlay.nightActive)
            AmbientClockStyle.ANALOG -> drawAnalogStyle(canvas, timeText, dateText, layout, alpha, overlay.nightActive)
        }
        drawAmbientMeta(canvas, overlay, layout, alpha)
        if (!overlay.blackout && overlay.caption.isNotBlank()) {
            drawPhotoCaption(canvas, overlay.caption, cw, ch, layout.corner, alpha)
        }
    }

    fun drawCaptionOnly(canvas: Canvas, overlay: AmbientOverlayData, tickCount: Int) {
        if (overlay.blackout || overlay.caption.isBlank()) return
        val cw = canvas.width; val ch = canvas.height
        if (cw <= 0 || ch <= 0) return
        val layout = getLayout(cw, ch, tickCount, overlay.clockStyle)
        val alpha = NightSchedule.clockLuminanceAlpha(overlay.nightActive)
        drawPhotoCaption(canvas, overlay.caption, cw, ch, layout.corner, alpha)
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
        val hasWeatherIcon = overlay.weatherIcon != null
        if (boundsW == cw && boundsH == ch && boundsTick == tickCount && boundsStyle == overlay.clockStyle &&
            boundsTime == timeText && boundsDate == dateText && boundsWeather == overlay.weatherSummary &&
            boundsWeatherHasIcon == hasWeatherIcon && boundsSleep == overlay.sleepBadge && boundsNp == overlay.nowPlayingLine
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
        val dateSpacing = when (overlay.clockStyle) {
            AmbientClockStyle.THIN -> 0.04f; AmbientClockStyle.CINEMA -> 0.10f
            AmbientClockStyle.MINIMAL, AmbientClockStyle.ANALOG -> 0.03f
        }
        textPaint.letterSpacing = dateSpacing
        val thinDx = if (overlay.clockStyle == AmbientClockStyle.THIN) (if (l.rightAligned) -4f * u else 6f * u) else 0f
        val drawDate = getCachedDate(dateText, overlay.clockStyle, (l.maxTextWidth - abs(thinDx)).coerceAtLeast(0f), u, dateSpacing)
        maxW = max(maxW, abs(thinDx) + textPaint.measureText(drawDate))
        textPaint.letterSpacing = 0f

        val hasWeather = overlay.weatherSummary.isNotBlank() && !overlay.blackout
        val hasSleep = overlay.sleepBadge.isNotBlank()
        val hasNp = overlay.nowPlayingLine.isNotBlank() && !overlay.blackout
        if (hasWeather || hasSleep) {
            val weatherText = if (hasWeather) formatAmbientWeatherCredit(overlay.weatherSummary) else ""
            fitMetaRow(hasWeather, hasWeatherIcon, weatherText, hasSleep, overlay.sleepBadge, l.maxTextWidth, u)
            textPaint.fontFeatureSettings = null
            maxW = max(maxW, min(metaTotalW, l.maxTextWidth))
        }
        if (hasNp) {
            textPaint.textSize = 21f * u
            val npBudget = (l.maxTextWidth - 20f * u).coerceAtLeast(0f)
            if (npBudget > 0f) {
                val npDraw = getCachedNp(overlay.nowPlayingLine, npBudget, u)
                val npW = 20f * u + textPaint.measureText(npDraw)
                if (npW <= l.maxTextWidth) maxW = max(maxW, npW)
            }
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
        boundsWeather = overlay.weatherSummary; boundsWeatherHasIcon = hasWeatherIcon
        boundsSleep = overlay.sleepBadge; boundsNp = overlay.nowPlayingLine
    }

    private fun drawThinStyle(c: Canvas, time: String, date: String, l: UiDesignSpec.AmbientSafeSpec, alpha: Int, night: Boolean) {
        val u = l.u
        textPaint.textAlign = if (l.rightAligned) Paint.Align.RIGHT else Paint.Align.LEFT
        textPaint.typeface = tfThin; textPaint.textSize = 150f * u; textPaint.letterSpacing = -0.02f; textPaint.fontFeatureSettings = "tnum"
        val timeCol = if (night) UiDesignSpec.AMBIENT_TIME_TEXT_NIGHT else UiDesignSpec.AMBIENT_TIME_TEXT
        val dateCol = if (night) UiDesignSpec.AMBIENT_DATE_TEXT_NIGHT else UiDesignSpec.AMBIENT_DATE_TEXT
        UiVectorIcons.drawPenumbraText(c, time, l.anchorX, l.anchorY, timeCol, alpha, u, textPaint)
        textPaint.fontFeatureSettings = null; textPaint.typeface = tfLight; textPaint.textSize = 33f * u; textPaint.letterSpacing = 0.04f
        val dx = if (l.rightAligned) -4f * u else 6f * u
        val drawDate = getCachedDate(date, AmbientClockStyle.THIN, (l.maxTextWidth - abs(dx)).coerceAtLeast(0f), u, 0.04f)
        UiVectorIcons.drawPenumbraText(c, drawDate, l.anchorX + dx, l.dateY, dateCol, alpha, u, textPaint)
        textPaint.letterSpacing = 0f
    }

    private fun drawCinemaStyle(c: Canvas, time: String, date: String, l: UiDesignSpec.AmbientSafeSpec, alpha: Int, night: Boolean) {
        val u = l.u
        textPaint.textAlign = if (l.rightAligned) Paint.Align.RIGHT else Paint.Align.LEFT
        textPaint.typeface = tfMedium; textPaint.textSize = 142f * u; textPaint.letterSpacing = 0.02f; textPaint.fontFeatureSettings = "tnum"
        val mainCol = if (night) UiDesignSpec.AMBIENT_TIME_TEXT_NIGHT else 0xF5FFF5E6.toInt()
        val dateCol = if (night) UiDesignSpec.AMBIENT_DATE_TEXT_NIGHT else UiDesignSpec.AMBIENT_DATE_TEXT
        UiVectorIcons.drawPenumbraText(c, time, l.anchorX, l.anchorY, mainCol, alpha, u, textPaint)
        val leftOff = if (l.rightAligned) 0f else min(4f * u, l.maxTextWidth.coerceAtLeast(0f))
        val lineW = min(140f * u, (l.maxTextWidth - leftOff).coerceAtLeast(0f))
        if (lineW > 0f) {
            val lineLeft = if (l.rightAligned) l.anchorX - lineW else l.anchorX + leftOff
            fillPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.AMBIENT_CINEMA_GOLD, (alpha * 78) / 100)
            tmpRect.set(lineLeft, l.anchorY + 17f * u, lineLeft + lineW, l.anchorY + 21f * u)
            c.drawRoundRect(tmpRect, 2f * u, 2f * u, fillPaint)
        }
        textPaint.fontFeatureSettings = null; textPaint.typeface = tfLight; textPaint.textSize = 29f * u; textPaint.letterSpacing = 0.10f
        val drawDate = getCachedDate(date, AmbientClockStyle.CINEMA, l.maxTextWidth, u, 0.10f)
        UiVectorIcons.drawPenumbraText(c, drawDate, l.anchorX, l.dateY, dateCol, alpha, u, textPaint)
        textPaint.letterSpacing = 0f
    }

    private fun drawMinimalStyle(c: Canvas, time: String, date: String, l: UiDesignSpec.AmbientSafeSpec, alpha: Int, night: Boolean) {
        val u = l.u
        textPaint.textAlign = if (l.rightAligned) Paint.Align.RIGHT else Paint.Align.LEFT
        textPaint.typeface = tfLight; textPaint.textSize = 98f * u; textPaint.letterSpacing = 0.01f; textPaint.fontFeatureSettings = "tnum"
        val timeCol = if (night) UiDesignSpec.AMBIENT_TIME_TEXT_NIGHT else UiDesignSpec.AMBIENT_TIME_TEXT
        val dateCol = if (night) UiDesignSpec.AMBIENT_DATE_TEXT_NIGHT else UiDesignSpec.AMBIENT_DATE_TEXT
        UiVectorIcons.drawPenumbraText(c, time, l.anchorX, l.anchorY, timeCol, alpha, u, textPaint)
        textPaint.fontFeatureSettings = null; textPaint.textSize = 26f * u; textPaint.letterSpacing = 0.03f
        val drawDate = getCachedDate(date, AmbientClockStyle.MINIMAL, l.maxTextWidth, u, 0.03f)
        UiVectorIcons.drawPenumbraText(c, drawDate, l.anchorX, l.dateY, dateCol, alpha, u, textPaint)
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
        val drawDate = getCachedDate(date, AmbientClockStyle.ANALOG, l.maxTextWidth, u, 0.03f)
        val dateCol = if (night) UiDesignSpec.AMBIENT_DATE_TEXT_NIGHT else UiDesignSpec.AMBIENT_DATE_TEXT
        UiVectorIcons.drawPenumbraText(c, drawDate, l.anchorX, l.dateY, dateCol, alpha, u, textPaint)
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

    private fun fitMetaRow(
        hasWeather: Boolean, hasWeatherIcon: Boolean, weatherRaw: String,
        hasSleep: Boolean, sleepRaw: String, maxTextWidth: Float, u: Float
    ) {
        val maxW = maxTextWidth.coerceAtLeast(0f)
        textPaint.typeface = tfLight; textPaint.textSize = 23f * u; textPaint.fontFeatureSettings = "tnum"
        metaShowWeather = false; metaShowSleep = false
        metaIconSlot = 0f; metaMoonSlot = 0f; metaSepW = 0f
        metaWeatherText = ""; metaWeatherW = 0f; metaSleepText = ""; metaSleepW = 0f; metaTotalW = 0f
        if (maxW <= 0f) return
        val iconSlot = if (hasWeather && hasWeatherIcon) 26f * u else 0f
        val moonSlot = 21f * u
        val sepW = if (hasWeather && hasSleep) textPaint.measureText("  ·  ") else 0f
        if (hasWeather && hasSleep) {
            val rawW = textPaint.measureText(weatherRaw); val rawS = textPaint.measureText(sleepRaw)
            val chrome = iconSlot + sepW + moonSlot
            if (chrome + rawW + rawS <= maxW) {
                metaShowWeather = true; metaShowSleep = true; metaIconSlot = iconSlot; metaMoonSlot = moonSlot; metaSepW = sepW
                metaWeatherText = weatherRaw; metaWeatherW = rawW; metaSleepText = sleepRaw; metaSleepW = rawS
                metaTotalW = chrome + rawW + rawS; return
            }
            val textAvail = maxW - chrome
            if (textAvail > 0f) {
                val sleepMax = min(rawS, max(textAvail * 0.42f, textAvail - rawW))
                val sTxt = getCachedSleep(sleepRaw, sleepMax, u); val sW = textPaint.measureText(sTxt)
                val wMax = (textAvail - sW).coerceAtLeast(0f)
                val wTxt = if (wMax > 0f) getCachedWeather(weatherRaw, wMax, u) else ""
                val wW = if (wTxt.isNotEmpty()) textPaint.measureText(wTxt) else 0f
                val tot = chrome + wW + sW
                if (wTxt.isNotEmpty() && tot <= maxW + 0.001f) {
                    metaShowWeather = true; metaShowSleep = true; metaIconSlot = iconSlot; metaMoonSlot = moonSlot; metaSepW = sepW
                    metaWeatherText = wTxt; metaWeatherW = wW; metaSleepText = sTxt; metaSleepW = sW; metaTotalW = min(tot, maxW); return
                }
            }
            // Ultra-narrow fallback: prioritize sleep badge alone within maxW
            val sBudget = (maxW - moonSlot).coerceAtLeast(0f)
            if (sBudget > 0f) {
                val sTxt = getCachedSleep(sleepRaw, sBudget, u); val sW = textPaint.measureText(sTxt)
                if (moonSlot + sW <= maxW + 0.001f) {
                    metaShowSleep = true; metaMoonSlot = moonSlot; metaSleepText = sTxt; metaSleepW = sW; metaTotalW = min(moonSlot + sW, maxW)
                }
            }
            return
        }
        if (hasWeather) {
            val slot = if (hasWeatherIcon && maxW >= iconSlot) iconSlot else 0f
            val budget = (maxW - slot).coerceAtLeast(0f)
            if (budget > 0f) {
                val wTxt = getCachedWeather(weatherRaw, budget, u); val wW = textPaint.measureText(wTxt)
                if (slot + wW <= maxW + 0.001f) {
                    metaShowWeather = true; metaIconSlot = slot; metaWeatherText = wTxt; metaWeatherW = wW; metaTotalW = min(slot + wW, maxW)
                }
            }
        } else if (hasSleep) {
            val budget = (maxW - moonSlot).coerceAtLeast(0f)
            if (budget > 0f) {
                val sTxt = getCachedSleep(sleepRaw, budget, u); val sW = textPaint.measureText(sTxt)
                if (moonSlot + sW <= maxW + 0.001f) {
                    metaShowSleep = true; metaMoonSlot = moonSlot; metaSleepText = sTxt; metaSleepW = sW; metaTotalW = min(moonSlot + sW, maxW)
                }
            }
        }
    }

    private fun formatAmbientWeatherCredit(raw: String): String {
        if (cachedCreditKey == raw) cachedCreditVal?.let { return it }
        val clean = raw.trim()
        val out = if (clean.isEmpty() || clean.contains("Open-Meteo")) clean else clean + AMBIENT_WEATHER_CREDIT
        cachedCreditKey = raw; cachedCreditVal = out
        return out
    }

    private fun drawAmbientMeta(c: Canvas, overlay: AmbientOverlayData, l: UiDesignSpec.AmbientSafeSpec, alpha: Int) {
        val u = l.u
        val hasWeather = overlay.weatherSummary.isNotBlank() && !overlay.blackout
        val hasSleep = overlay.sleepBadge.isNotBlank()
        var curY = l.subY

        textPaint.typeface = tfLight
        textPaint.fontFeatureSettings = "tnum"
        if (hasWeather || hasSleep) {
            val weatherIcon = overlay.weatherIcon
            val weatherText = if (hasWeather) formatAmbientWeatherCredit(overlay.weatherSummary) else ""
            fitMetaRow(hasWeather, weatherIcon != null, weatherText, hasSleep, overlay.sleepBadge, l.maxTextWidth, u)
            if (metaShowWeather || metaShowSleep) {
                val sleepCol = UiVectorIcons.scaleAlpha(UiDesignSpec.AMBIENT_PIN_GOLD, alpha)
                val moonR = 7.5f * u
                var cursorX = if (l.rightAligned) l.anchorX - metaTotalW else l.anchorX
                val metaCol = if (overlay.nightActive) UiDesignSpec.AMBIENT_META_TEXT_NIGHT else UiDesignSpec.AMBIENT_META_TEXT
                textPaint.textAlign = Paint.Align.LEFT
                textPaint.getFontMetrics(tmpFm)
                val glyphCy = curY + (tmpFm.ascent + tmpFm.descent) * 0.5f
                if (metaShowWeather) {
                    if (weatherIcon != null && metaIconSlot > 0f) {
                        fillPaint.alpha = 255; strokePaint.alpha = 255
                        UiVectorIcons.drawWeatherIcon(
                            c, cursorX + 10f * u, glyphCy, 10f * u, weatherIcon, u,
                            fillPaint, strokePaint, tmpPath, tmpRect, overlay.weatherIsDay, tmpPath2, alpha)
                        fillPaint.alpha = 255; strokePaint.alpha = 255
                        cursorX += metaIconSlot
                    }
                    UiVectorIcons.drawPenumbraText(c, metaWeatherText, cursorX, curY, metaCol, alpha, u, textPaint)
                    cursorX += metaWeatherW
                }
                if (metaShowWeather && metaShowSleep) {
                    UiVectorIcons.drawPenumbraText(c, "  ·  ", cursorX, curY, metaCol, alpha, u, textPaint)
                    cursorX += metaSepW
                }
                if (metaShowSleep) {
                    UiVectorIcons.drawCrescentMoon(c, cursorX + moonR, glyphCy, moonR, sleepCol, fillPaint, tmpPath, tmpPath2)
                    UiVectorIcons.drawPenumbraText(c, metaSleepText, cursorX + metaMoonSlot, curY, metaCol, alpha, u, textPaint)
                }
            }
            curY = l.nowPlayingY
        }

        if (overlay.nowPlayingLine.isNotBlank() && !overlay.blackout) {
            textPaint.textSize = 21f * u
            textPaint.fontFeatureSettings = null
            val noteSlot = 20f * u
            val npBudget = (l.maxTextWidth - noteSlot).coerceAtLeast(0f)
            if (npBudget > 0f) {
                val npText = getCachedNp(overlay.nowPlayingLine, npBudget, u)
                val totalW = noteSlot + textPaint.measureText(npText)
                if (totalW <= l.maxTextWidth + 0.001f) {
                    val startX = if (l.rightAligned) l.anchorX - totalW else l.anchorX
                    val npBaseCol = if (overlay.nightActive) UiDesignSpec.AMBIENT_NP_TEXT_NIGHT else UiDesignSpec.AMBIENT_NP_TEXT
                    val npIconCol = UiVectorIcons.scaleAlpha(npBaseCol, alpha)
                    textPaint.textAlign = Paint.Align.LEFT
                    textPaint.getFontMetrics(tmpFm)
                    val glyphCy = curY + (tmpFm.ascent + tmpFm.descent) * 0.5f
                    UiVectorIcons.drawMusicNote(c, startX + 6.5f * u, glyphCy, 6.8f * u, npIconCol, fillPaint, strokePaint)
                    UiVectorIcons.drawPenumbraText(c, npText, startX + noteSlot, curY, npBaseCol, alpha, u, textPaint)
                }
            }
        }
        textPaint.fontFeatureSettings = null
    }

    private fun drawPhotoCaption(c: Canvas, caption: String, cw: Int, ch: Int, clockCorner: Int, alpha: Int) {
        val capU = min(ch / 1080f, cw / 1280f)
        if (capU <= 0f) return
        textPaint.typeface = tfLight
        textPaint.textSize = 19f * capU
        textPaint.fontFeatureSettings = null
        if (cachedCapKey != caption || cachedCapW != cw || cachedCapH != ch || cachedCapCorner != clockCorner) {
            val safe = UiDesignSpec.safeRect(cw, ch)
            val maxTextW = (min(safe.width * 0.36f, cw * 0.36f) - 28f * capU).coerceAtLeast(24f * capU)
            cachedCapDraw = UiVectorIcons.ellipsize(caption, textPaint, maxTextW)
            cachedCapRect = UiDesignSpec.computeCaptionRect(cw, ch, clockCorner, textPaint.measureText(cachedCapDraw))
            cachedCapKey = caption; cachedCapW = cw; cachedCapH = ch; cachedCapCorner = clockCorner
        }
        val r = cachedCapRect
        if (r.isEmpty) return
        tmpRect.set(r.left, r.top, r.right, r.bottom)
        // Не снижаем альфу подложки в ночном режиме, чтобы удерживать WCAG >= 6.33:1
        fillPaint.color = UiDesignSpec.AMBIENT_CAPTION_BG
        c.drawRoundRect(tmpRect, r.height * 0.5f, r.height * 0.5f, fillPaint)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.AMBIENT_CAPTION_TEXT, alpha)
        textPaint.getFontMetrics(tmpFm)
        c.drawText(cachedCapDraw, r.centerX, r.centerY - (tmpFm.ascent + tmpFm.descent) * 0.5f, textPaint)
    }

    private fun getCachedDate(raw: String, style: AmbientClockStyle, maxW: Float, u: Float, spacing: Float): String {
        if (cachedDateKey != raw || cachedDateStyle != style || cachedDateMaxW != maxW || cachedDateU != u || cachedDateSpacing != spacing) {
            cachedDateDraw = UiVectorIcons.ellipsize(if (style == AmbientClockStyle.CINEMA) raw.uppercase(LOCALE_RU) else raw, textPaint, maxW)
            cachedDateKey = raw; cachedDateStyle = style; cachedDateMaxW = maxW; cachedDateU = u; cachedDateSpacing = spacing
        }
        return cachedDateDraw
    }

    private fun getCachedWeather(raw: String, maxW: Float, u: Float): String {
        if (cachedWeatherKey != raw || cachedWeatherMaxW != maxW || cachedWeatherU != u) {
            var out = UiVectorIcons.ellipsize(raw, textPaint, maxW)
            if (out != raw && raw.endsWith(AMBIENT_WEATHER_CREDIT)) {
                val cw = textPaint.measureText(AMBIENT_WEATHER_CREDIT)
                if (maxW >= cw + 36f * u) {
                    val head = UiVectorIcons.ellipsize(raw.substring(0, raw.length - AMBIENT_WEATHER_CREDIT.length), textPaint, maxW - cw)
                    if (head.isNotEmpty() && textPaint.measureText(head + AMBIENT_WEATHER_CREDIT) <= maxW + 0.001f) out = head + AMBIENT_WEATHER_CREDIT
                }
            }
            cachedWeatherDraw = out; cachedWeatherKey = raw; cachedWeatherMaxW = maxW; cachedWeatherU = u
        }
        return cachedWeatherDraw
    }

    private fun getCachedSleep(raw: String, maxW: Float, u: Float): String {
        if (cachedSleepKey != raw || cachedSleepMaxW != maxW || cachedSleepU != u) {
            cachedSleepDraw = UiVectorIcons.ellipsize(raw, textPaint, maxW); cachedSleepKey = raw; cachedSleepMaxW = maxW; cachedSleepU = u
        }
        return cachedSleepDraw
    }

    private fun getCachedNp(raw: String, maxW: Float, u: Float): String {
        if (cachedNpKey != raw || cachedNpMaxW != maxW || cachedNpU != u) {
            cachedNpDraw = UiVectorIcons.ellipsize(raw, textPaint, maxW); cachedNpKey = raw; cachedNpMaxW = maxW; cachedNpU = u
        }
        return cachedNpDraw
    }
}
