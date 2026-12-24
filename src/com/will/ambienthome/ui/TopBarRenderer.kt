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
import kotlin.math.floor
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
    private val scrimBmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val scrimDstRect = RectF()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val clockTimePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = tfLight
        textAlign = Paint.Align.LEFT
        letterSpacing = -0.015f
        fontFeatureSettings = "tnum"
    }
    private val actionRects = Array(TopAction.entries.size) { RectF() }
    private val visibleList = ArrayList<TopAction>(TopAction.entries.size)
    private val tmpActionWidths = ArrayList<Float>(TopAction.entries.size)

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
    private var lastClockViewH: Int = -1

    private var lastLayoutW: Int = -1
    private var lastLayoutH: Int = -1
    private var lastLayoutShowClock: Boolean = false
    private var lastLayoutU: Float = -1f
    private var lastLayoutClockRight: Float = -1f
    private var lastLayoutVisMask: Int = -1
    private var lastLayoutWifiW: Float = -1f
    private var lastLayoutWeatherW: Float = -1f
    private var lastLayoutSleepW: Float = -1f

    private var cachedTipSpec: UiDesignSpec.RectSpec = UiDesignSpec.RectSpec.EMPTY
    private var lastTipW: Int = 0
    private var lastTipH: Int = 0
    private var lastTipActionOrd: Int = -1
    private var lastTipBmpW: Int = 0
    private var lastTipClockRight: Float = -1f
    private var lastTipAnchorLeft: Float = -1f
    private var lastTipAnchorRight: Float = -1f
    private var lastTipAnchorTop: Float = -1f
    private var lastTipAnchorBottom: Float = -1f
    private var lastTipU: Float = -1f

    fun syncLabels(
        u: Float,
        status: SystemStatus,
        weather: WeatherSnapshot?,
        sleepBadge: String
    ) {
        if (lastClockU > 0f && lastClockU != u) resetClockBounds()
        textPaint.typeface = tfMedium
        textPaint.textSize = 20.5f * u
        textPaint.fontFeatureSettings = null
        cachedWifiLabel = UiVectorIcons.ellipsize(status.shortLabel, textPaint, 166f * u)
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

    fun indexOfAction(action: TopAction): Int = visibleList.indexOf(action)

    fun clockRightBoundX(w: Int, h: Int, showClock: Boolean): Float {
        if (!showClock || w <= 0 || h <= 0) return 0f
        val u = UiDesignSpec.scaleUnit(h)
        if (lastClockViewW > 0 && (lastClockViewW != w || lastClockViewH != h || lastClockU != u)) {
            resetClockBounds()
        }
        val sx = UiDesignSpec.safeMarginX(w, u)
        val defaultRight = sx + minOf(360f * u, max(0f, w - 2f * sx))
        return max(lastClockRightX, defaultRight).coerceAtMost(max(sx, w - sx))
    }

    private fun resetClockBounds() {
        lastClockRightX = 0f
        lastClockTime = ""
        lastClockDate = ""
        lastClockU = -1f
        lastClockViewW = -1
        lastClockViewH = -1
    }

    fun draw(canvas: Canvas, frame: HomeRenderFrame, u: Float) {
        if (frame.showClock) {
            drawTopClock(canvas, frame.width, frame.height, frame.timeText, frame.dateText, frame.chromeAlpha, frame.nightActive, u)
        }
        updateActionRects(frame.width, frame.height, frame.showClock, u)
        drawActionButtons(canvas, frame, u)
        drawTooltip(canvas, frame.width, frame.height, frame.nav, frame.showClock, frame.chromeAlpha, u)
    }

    fun hitTest(x: Float, y: Float, frame: HomeRenderFrame, u: Float): HomeHitTarget? {
        if (!x.isFinite() || !y.isFinite() || visibleList.isEmpty()) return null
        updateActionRects(frame.width, frame.height, frame.showClock, u)
        for (i in visibleList.indices) {
            val action = visibleList[i]
            if (actionRects[action.ordinal].contains(x, y)) {
                return HomeHitTarget.TopButton(i, action)
            }
        }
        return null
    }

    private fun updateActionRects(w: Int, h: Int, showClock: Boolean, u: Float) {
        val clockRight = if (showClock) clockRightBoundX(w, h, true) else 0f
        var visMask = 0
        for (a in visibleList) visMask = visMask or (1 shl a.ordinal)
        if (lastLayoutW == w && lastLayoutH == h && lastLayoutShowClock == showClock && lastLayoutU == u &&
            lastLayoutClockRight == clockRight && lastLayoutVisMask == visMask &&
            lastLayoutWifiW == cachedWifiLabelW && lastLayoutWeatherW == cachedWeatherLabelW && lastLayoutSleepW == cachedSleepLabelW
        ) return

        val sx = UiDesignSpec.safeMarginX(w, u)
        val btnH = 54f * u
        val gap = 12f * u
        val rightEdge = max(sx, w - sx)
        val minLeft = if (showClock) max(sx, clockRight + 14f * u) else sx
        val availW = (rightEdge - minLeft).coerceAtLeast(btnH)
        var nonWifiW = gap * (visibleList.size - 1).coerceAtLeast(0)
        for (a in visibleList) {
            if (a != TopAction.WIFI) nonWifiW += buttonWidth(a, btnH, u)
        }
        val wifiBudget = (availW - nonWifiW).coerceAtLeast(btnH)
        tmpActionWidths.clear()
        for (a in visibleList) {
            val rawW = buttonWidth(a, btnH, u)
            tmpActionWidths.add(if (a == TopAction.WIFI) rawW.coerceAtMost(wifiBudget).coerceAtLeast(btnH) else rawW)
        }
        val layout = UiDesignSpec.computeTopBarLayout(w, h, tmpActionWidths, showClock, clockRight)
        for (r in actionRects) r.set(0f, 0f, 0f, 0f)
        for (i in visibleList.indices) {
            val r = layout.actionRects.getOrNull(i) ?: UiDesignSpec.RectSpec.EMPTY
            actionRects[visibleList[i].ordinal].set(r.left, r.top, r.right, r.bottom)
        }
        lastLayoutW = w; lastLayoutH = h; lastLayoutShowClock = showClock; lastLayoutU = u
        lastLayoutClockRight = clockRight; lastLayoutVisMask = visMask
        lastLayoutWifiW = cachedWifiLabelW; lastLayoutWeatherW = cachedWeatherLabelW; lastLayoutSleepW = cachedSleepLabelW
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
        scrimBmpPaint.alpha = alpha
        scrimDstRect.set(0f, 0f, cachedScrimSpec.width, cachedScrimSpec.height)
        c.drawBitmap(scrim, null, scrimDstRect, scrimBmpPaint)
        scrimBmpPaint.alpha = 255

        val sx = UiDesignSpec.safeMarginX(w, u)
        val sy = UiDesignSpec.safeMarginY(h, u)
        val lum = NightSchedule.clockLuminanceAlpha(nightActive)
        val effAlpha = (alpha * lum) / 255
        val clockCol = if (nightActive) UiDesignSpec.AMBIENT_TIME_TEXT_NIGHT else UiDesignSpec.TOP_CLOCK_TEXT
        val dateCol = if (nightActive) UiDesignSpec.AMBIENT_DATE_TEXT_NIGHT else UiDesignSpec.TOP_DATE_TEXT

        clockTimePaint.textSize = 104f * u
        UiVectorIcons.drawPenumbraText(c, timeText, sx, sy + 90f * u, clockCol, effAlpha, u, clockTimePaint)

        textPaint.typeface = tfLight
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 26f * u
        textPaint.letterSpacing = 0.03f
        UiVectorIcons.drawPenumbraText(c, dateText, sx + 4f * u, sy + 132f * u, dateCol, effAlpha, u, textPaint)

        if (lastClockTime != timeText || lastClockDate != dateText || lastClockU != u || lastClockViewW != w || lastClockViewH != h) {
            val timeW = clockTimePaint.measureText(timeText)
            val dateW = textPaint.measureText(dateText)
            lastClockRightX = sx + max(timeW, dateW + 4f * u)
            lastClockTime = timeText; lastClockDate = dateText; lastClockU = u; lastClockViewW = w; lastClockViewH = h
        }
        textPaint.letterSpacing = 0f
    }

    private fun drawActionButtons(c: Canvas, frame: HomeRenderFrame, u: Float) {
        val weatherIcon = frame.weather?.icon ?: WeatherIcon.CLOUDY
        val weatherIsDay = frame.weather?.isDay ?: true
        panelBmpPaint.alpha = frame.chromeAlpha

        for (i in visibleList.lastIndex downTo 0) {
            val action = visibleList[i]
            val rect = actionRects[action.ordinal]
            if (rect.isEmpty) continue
            val focused = frame.nav.row == HomeNavigation.ROW_TOP && frame.nav.topFocus == i
            val wPx = floor((rect.width() + 0.01f).toDouble()).toInt().coerceAtLeast(1)
            val hPx = floor((rect.height() + 0.01f).toDouble()).toInt().coerceAtLeast(1)
            if (focused) {
                val halo = surfaceCache.topButtonFocusHalo(wPx, hPx, u)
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
                hPx = hPx,
                focused = focused,
                u = u,
                weatherIsDay = weatherIsDay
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

    internal fun resolveTooltipRect(
        w: Int, h: Int, actionOrd: Int, bmpW: Int, clockRight: Float,
        anchorL: Float, anchorT: Float, anchorR: Float, anchorB: Float, u: Float
    ): UiDesignSpec.RectSpec {
        if (lastTipW != w || lastTipH != h || lastTipActionOrd != actionOrd ||
            lastTipBmpW != bmpW || lastTipClockRight != clockRight || lastTipAnchorLeft != anchorL ||
            lastTipAnchorRight != anchorR || lastTipAnchorTop != anchorT || lastTipAnchorBottom != anchorB || lastTipU != u
        ) {
            cachedTipSpec = UiDesignSpec.computeTopTooltipRect(
                w = w,
                h = h,
                anchorRect = UiDesignSpec.RectSpec(anchorL, anchorT, anchorR, anchorB),
                tooltipW = bmpW.toFloat(),
                clockRightX = clockRight
            )
            lastTipW = w; lastTipH = h; lastTipActionOrd = actionOrd; lastTipBmpW = bmpW
            lastTipClockRight = clockRight; lastTipAnchorLeft = anchorL; lastTipAnchorRight = anchorR
            lastTipAnchorTop = anchorT; lastTipAnchorBottom = anchorB; lastTipU = u
        }
        return cachedTipSpec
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
        if (nav.row != HomeNavigation.ROW_TOP || nav.topFocus !in visibleList.indices) return
        val action = visibleList[nav.topFocus]
        val anchor = actionRects[action.ordinal]
        if (anchor.right <= anchor.left || anchor.bottom <= anchor.top) return
        val sx = UiDesignSpec.safeMarginX(w, u)
        val clockRight = if (showClock) clockRightBoundX(w, h, true) else 0f
        val minLeft = if (clockRight.isFinite() && clockRight > sx) max(sx, clockRight + 16f * u) else sx
        val tipH = (34f * u).roundToInt().coerceAtLeast(1)
        val maxTipW = (w - sx - minLeft).toInt().coerceAtMost(MAX_MICRO_PILL_W)
        if (maxTipW < tipH) return
        val bmp = surfaceCache.tooltipPill(action.tooltip, tipH, u, maxTipW)
        val spec = resolveTooltipRect(w, h, action.ordinal, bmp.width, clockRight, anchor.left, anchor.top, anchor.right, anchor.bottom, u)
        if (spec.isEmpty) return
        panelBmpPaint.alpha = alpha.coerceIn(0, 255)
        c.drawBitmap(bmp, spec.left, spec.top, panelBmpPaint)
        panelBmpPaint.alpha = 255
    }
}
