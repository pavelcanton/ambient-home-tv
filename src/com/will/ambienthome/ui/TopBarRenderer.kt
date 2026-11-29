package com.will.ambienthome.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.will.ambienthome.model.HomeNavigation
import com.will.ambienthome.model.NightSchedule
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.TopAction
import com.will.ambienthome.model.WeatherIcon
import com.will.ambienthome.model.WeatherSnapshot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Top bar renderer: top-left clock & date (flush (0,0) corner vignette, dedicated tnum paint,
 * cached clock bounds, 2-step penumbra shadow), unified capsule status pills & circular icon buttons,
 * focused soft outer halo, and frosted tooltip capsule. Zero per-frame allocations or measureText thrash.
 */
internal class TopBarRenderer(
    private val surfaceCache: HomeSurfaceCache,
    private val tfLight: Typeface,
    private val tfMedium: Typeface
) {

    private val panelBmpPaint = Paint()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val clockTimePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = tfLight
        textAlign = Paint.Align.LEFT
        letterSpacing = -0.015f
        fontFeatureSettings = "tnum"
    }
    private val actionRects = Array(TopAction.entries.size) { RectF() }
    private val visibleList = ArrayList<TopAction>(TopAction.entries.size)

    private var cachedWifiLabel: String = "Нет сети"
    private var cachedWifiLabelW: Float = 0f
    private var cachedWeatherLabel: String = ""
    private var cachedWeatherLabelW: Float = 0f
    private var cachedSleepLabel: String = ""
    private var cachedSleepLabelW: Float = 0f

    private var cachedScrimSpec: UiDesignSpec.ClockScrimSpec = UiDesignSpec.computeClockScrimSpec(1920, 1080)
    private var lastScrimW: Int = -1
    private var lastScrimH: Int = -1

    private var lastClockRightX: Float = 0f
    private var lastClockTime: String = ""
    private var lastClockDate: String = ""
    private var lastClockU: Float = -1f
    private var lastClockViewW: Int = -1

    private var cachedTipSpec: UiDesignSpec.RectSpec = UiDesignSpec.RectSpec.EMPTY
    private var lastTipW: Int = 0
    private var lastTipH: Int = 0
    private var lastTipActionOrd: Int = -1
    private var lastTipBmpW: Int = 0
    private var lastTipClockRight: Float = -1f
    private var lastTipAnchorLeft: Float = -1f

    fun syncLabels(
        u: Float,
        status: SystemStatus,
        weather: WeatherSnapshot?,
        sleepBadge: String
    ) {
        textPaint.typeface = tfMedium
        textPaint.textSize = 20.5f * u
        textPaint.fontFeatureSettings = null
        cachedWifiLabel = UiVectorIcons.ellipsize(status.shortLabel, textPaint, 185f * u)
        cachedWifiLabelW = textPaint.measureText(cachedWifiLabel)
        textPaint.fontFeatureSettings = "tnum"
        cachedWeatherLabel = weather?.pillTempText.orEmpty()
        cachedWeatherLabelW = if (cachedWeatherLabel.isNotEmpty()) textPaint.measureText(cachedWeatherLabel) else 0f
        cachedSleepLabel = sleepBadge
        cachedSleepLabelW = if (cachedSleepLabel.isNotEmpty()) textPaint.measureText(cachedSleepLabel) else 0f
        textPaint.fontFeatureSettings = null
    }

    fun syncVisibleActions(hasWeather: Boolean, btConnected: Boolean, sleepActive: Boolean): Int {
        visibleList.clear()
        if (hasWeather) visibleList.add(TopAction.WEATHER)
        if (btConnected) visibleList.add(TopAction.BLUETOOTH)
        if (sleepActive) visibleList.add(TopAction.SLEEP_TIMER)
        visibleList.add(TopAction.WIFI)
        visibleList.add(TopAction.QUICK_CONTROLS)
        visibleList.add(TopAction.ANDROID_SETTINGS)
        visibleList.add(TopAction.LAUNCHER_SETTINGS)
        return visibleList.size
    }

    fun actionAt(index: Int): TopAction =
        visibleList.getOrElse(index) { TopAction.LAUNCHER_SETTINGS }

    fun clockRightBoundX(w: Int, h: Int, showClock: Boolean): Float {
        if (!showClock) return 0f
        val u = UiDesignSpec.scaleUnit(h)
        val sx = UiDesignSpec.safeMarginX(w, u)
        return max(lastClockRightX, sx + 360f * u)
    }

    fun draw(canvas: Canvas, frame: HomeRenderFrame, u: Float) {
        updateActionRects(frame.width, frame.height, u)
        if (frame.showClock) {
            drawTopClock(canvas, frame.width, frame.height, frame.timeText, frame.dateText, frame.chromeAlpha, frame.nightActive, u)
        }
        drawActionButtons(canvas, frame, u)
        drawTooltip(canvas, frame.width, frame.height, frame.nav, frame.showClock, frame.chromeAlpha, u)
    }

    fun hitTest(x: Float, y: Float, frame: HomeRenderFrame, u: Float): HomeRenderer.HitTarget? {
        if (!x.isFinite() || !y.isFinite()) return null
        updateActionRects(frame.width, frame.height, u)
        for (i in visibleList.indices) {
            val action = visibleList[i]
            if (actionRects[action.ordinal].contains(x, y)) {
                return HomeRenderer.HitTarget.TopButton(i, action)
            }
        }
        return null
    }

    private fun updateActionRects(w: Int, h: Int, u: Float) {
        val sx = UiDesignSpec.safeMarginX(w, u)
        val sy = UiDesignSpec.safeMarginY(h, u)
        val btnH = 54f * u
        val gap = 12f * u
        var cursorRight = max(sx, w - sx)
        for (i in visibleList.lastIndex downTo 0) {
            val action = visibleList[i]
            val btnW = buttonWidth(action, btnH, u)
            val left = cursorRight - btnW
            actionRects[action.ordinal].set(left, sy, cursorRight, sy + btnH)
            cursorRight = left - gap
        }
    }

    private fun drawTopClock(
        c: Canvas,
        w: Int,
        h: Int,
        timeText: String,
        dateText: String,
        alpha: Int,
        nightActive: Boolean,
        u: Float
    ) {
        if (lastScrimW != w || lastScrimH != h) {
            cachedScrimSpec = UiDesignSpec.computeClockScrimSpec(w, h)
            lastScrimW = w; lastScrimH = h
        }
        val scrim = surfaceCache.clockScrim(cachedScrimSpec, u)
        panelBmpPaint.alpha = alpha
        c.drawBitmap(scrim, 0f, 0f, panelBmpPaint)
        panelBmpPaint.alpha = 255

        val sx = UiDesignSpec.safeMarginX(w, u)
        val sy = UiDesignSpec.safeMarginY(h, u)
        val lum = NightSchedule.clockLuminanceAlpha(nightActive)
        val effAlpha = (alpha * lum) / 255

        clockTimePaint.textSize = 104f * u
        UiVectorIcons.drawPenumbraText(c, timeText, sx, sy + 90f * u, UiDesignSpec.TOP_CLOCK_TEXT, effAlpha, u, clockTimePaint)

        textPaint.typeface = tfLight
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 26f * u
        textPaint.letterSpacing = 0.03f
        UiVectorIcons.drawPenumbraText(c, dateText, sx + 4f * u, sy + 132f * u, UiDesignSpec.TOP_DATE_TEXT, effAlpha, u, textPaint)

        if (lastClockTime != timeText || lastClockDate != dateText || lastClockU != u || lastClockViewW != w) {
            val timeW = clockTimePaint.measureText(timeText)
            val dateW = textPaint.measureText(dateText)
            lastClockRightX = sx + max(timeW, dateW + 4f * u)
            lastClockTime = timeText; lastClockDate = dateText; lastClockU = u; lastClockViewW = w
        }
        textPaint.letterSpacing = 0f
    }

    private fun drawActionButtons(c: Canvas, frame: HomeRenderFrame, u: Float) {
        val btnH = 54f * u
        val btnPx = btnH.roundToInt().coerceAtLeast(1)
        val weatherIcon = frame.weather?.icon ?: WeatherIcon.CLOUDY
        panelBmpPaint.alpha = frame.chromeAlpha

        for (i in visibleList.lastIndex downTo 0) {
            val action = visibleList[i]
            val rect = actionRects[action.ordinal]
            val focused = frame.nav.row == HomeNavigation.ROW_TOP && frame.nav.topFocus == i
            val wPx = rect.width().roundToInt().coerceAtLeast(btnPx)
            if (focused) {
                val halo = surfaceCache.topButtonFocusHalo(wPx, btnPx, u)
                val pad = surfaceCache.topHaloPadPx
                c.drawBitmap(halo, rect.left - pad, rect.top - pad, panelBmpPaint)
            }
            val extra = when (action) {
                TopAction.WEATHER -> cachedWeatherLabel
                TopAction.SLEEP_TIMER -> cachedSleepLabel
                else -> ""
            }
            val bmp = surfaceCache.topButton(
                action = action,
                status = frame.status,
                wifiLabel = cachedWifiLabel,
                extraLabel = extra,
                weatherIcon = weatherIcon,
                wPx = wPx,
                hPx = btnPx,
                focused = focused,
                u = u
            )
            c.drawBitmap(bmp, rect.left, rect.top, panelBmpPaint)
        }
        panelBmpPaint.alpha = 255
    }

    private fun buttonWidth(action: TopAction, btnH: Float, u: Float): Float = when (action) {
        TopAction.WIFI -> (cachedWifiLabelW + 86f * u).coerceIn(136f * u, 256f * u)
        TopAction.WEATHER -> (cachedWeatherLabelW + 66f * u).coerceIn(96f * u, 156f * u)
        TopAction.SLEEP_TIMER -> (cachedSleepLabelW + 62f * u).coerceIn(96f * u, 148f * u)
        else -> btnH
    }

    private fun drawTooltip(
        c: Canvas,
        w: Int,
        h: Int,
        nav: HomeNavigation.NavState,
        showClock: Boolean,
        alpha: Int,
        u: Float
    ) {
        if (nav.row != HomeNavigation.ROW_TOP || visibleList.isEmpty()) return
        val action = visibleList.getOrElse(nav.topFocus) { TopAction.LAUNCHER_SETTINGS }
        val anchor = actionRects[action.ordinal]
        val tipH = (34f * u).roundToInt().coerceAtLeast(1)
        val bmp = surfaceCache.tooltipPill(action.tooltip, tipH, u)
        val clockRight = if (showClock) clockRightBoundX(w, h, true) else 0f
        if (lastTipW != w || lastTipH != h || lastTipActionOrd != action.ordinal ||
            lastTipBmpW != bmp.width || lastTipClockRight != clockRight || lastTipAnchorLeft != anchor.left
        ) {
            cachedTipSpec = UiDesignSpec.computeTopTooltipRect(
                w = w,
                h = h,
                anchorRect = UiDesignSpec.RectSpec(anchor.left, anchor.top, anchor.right, anchor.bottom),
                tooltipW = bmp.width.toFloat(),
                clockRightX = clockRight
            )
            lastTipW = w; lastTipH = h; lastTipActionOrd = action.ordinal
            lastTipBmpW = bmp.width; lastTipClockRight = clockRight; lastTipAnchorLeft = anchor.left
        }
        if (cachedTipSpec.isEmpty) return
        panelBmpPaint.alpha = alpha
        c.drawBitmap(bmp, cachedTipSpec.left, cachedTipSpec.top, panelBmpPaint)
        panelBmpPaint.alpha = 255
    }
}
