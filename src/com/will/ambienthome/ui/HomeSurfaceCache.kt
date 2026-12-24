package com.will.ambienthome.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.TopAction
import com.will.ambienthome.model.WeatherIcon
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Pre-baker for Obsidian Glass panels, 1-quad focus halo + elevation shadow, unified TopBar capsules,
 * frosted micro-pills, NowPlaying/Countdown frames, and top-left clock vignette.
 * Zero per-frame HWUI SDF shaders, zero HWUI bitmap recycling (API 26+ safety), zero data.*.
 */
internal class HomeSurfaceCache(private val tfMedium: Typeface) {

    private companion object {
        const val MAX_TITLE_PILLS = 16
        const val MAX_HALOS = 16
        val RIM_COLORS = intArrayOf(UiDesignSpec.RIM_SPECULAR_TOP, UiDesignSpec.RIM_SPECULAR_MID, UiDesignSpec.RIM_SPECULAR_BOT)
        val RIM_STOPS = floatArrayOf(0f, 0.32f, 1f)
        val CLOCK_SCRIM_COLORS = intArrayOf(UiDesignSpec.CLOCK_SCRIM_PEAK, UiDesignSpec.CLOCK_SCRIM_MID, 0x5806090F, 0x0006090F)
        val CLOCK_SCRIM_STOPS = floatArrayOf(0f, UiDesignSpec.CLOCK_SCRIM_STOP_MID, 0.88f, 1f)
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val tmpRect = RectF()
    private val tmpFm = Paint.FontMetrics()
    private val tmpPath = Path()
    private val tmpPath2 = Path()

    private val dockSlot = SurfaceSlot()
    private val haloSlot = SurfaceSlot()
    private val haloCache = BoundedBitmapLru<Long>(MAX_HALOS)
    private var haloCacheU: Float = 0f
    private var gridShaderL: Float = Float.NaN
    private var gridShaderT: Float = Float.NaN
    private var gridShaderR: Float = Float.NaN
    private var gridShaderB: Float = Float.NaN
    private var gridShaderU: Float = 0f
    private var gridFillShader: LinearGradient? = null
    private var gridGlintShader: LinearGradient? = null
    private var gridRimShader: LinearGradient? = null
    private val clockScrimSlot = SurfaceSlot()
    private val topHaloSlot = SurfaceSlot()
    private val wifiSlot = SurfaceSlot()
    private val weatherSlot = SurfaceSlot()
    private val sleepSlot = SurfaceSlot()
    private val tooltipSlot = SurfaceSlot()
    private val hintSlot = SurfaceSlot()
    private val lastTitleSlot = SurfaceSlot()
    private val npCardSlot = SurfaceSlot()
    private val bannerSlot = SurfaceSlot()

    private var allAppsIdleBmp: Bitmap? = null
    private var allAppsFocusBmp: Bitmap? = null
    private var chevronLeftBmp: Bitmap? = null
    private var chevronRightBmp: Bitmap? = null
    private var chevronU: Float = 0f
    private var topIconU: Float = 0f
    private val topIconBitmaps = arrayOfNulls<Bitmap>(8)
    private val topIconW = IntArray(8)
    private val topIconH = IntArray(8)
    private var mediaBtnSize: Int = 0
    private var mediaBtnU: Float = 0f
    private val mediaBtnBitmaps = arrayOfNulls<Bitmap>(6)
    private var wifiStatusRef: SystemStatus? = null
    private var wifiVisualKey: SystemStatus.WifiPillVisualKey? = null

    private val titlePills = BoundedBitmapLru<String>(MAX_TITLE_PILLS)
    private var titlePillH: Int = 0
    private var titlePillU: Float = 0f
    private var titlePillMaxW: Int = 0

    var haloPadPx: Float = 0f
        private set
    var topHaloPadPx: Float = 0f
        private set

    fun dockPanel(wPx: Int, hPx: Int, u: Float): Bitmap {
        val w = wPx.coerceAtLeast(1)
        val h = hPx.coerceAtLeast(1)
        dockSlot.get(w, h, 1, u)?.let { return it }
        val rad = 38f * u
        val sw = 1.6f * u
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        drawObsidianRect(c, sw * 0.5f, sw * 0.5f, w - sw * 0.5f, h - sw * 0.5f, rad, UiDesignSpec.DOCK_GLASS_TOP, UiDesignSpec.DOCK_GLASS_BOT, sw, u, focused = false)
        bmp.prepareToDraw()
        return dockSlot.put(bmp, w, h, 1, u)
    }

    /** Vector Grid panel with cached LinearGradient shaders (0 offscreen bitmap RAM at 4K, 0 per-frame allocs). */
    fun drawGridPanel(c: Canvas, rect: UiDesignSpec.RectSpec, u: Float, alpha: Int) {
        if (rect.isEmpty || alpha <= 0) return
        val sw = 1.5f * u
        val inset = sw * 0.5f
        val l = rect.left + inset; val t = rect.top + inset
        val r = rect.right - inset; val b = rect.bottom - inset
        if (r <= l || b <= t) return
        val rad = 30f * u
        val gi = sw + 0.6f * u
        if (gridFillShader == null || gridShaderL != l || gridShaderT != t || gridShaderR != r || gridShaderB != b || gridShaderU != u) {
            val glintEnd = maxOf(t + gi + 1f, t + (b - t).coerceAtLeast(1f) * 0.18f)
            gridFillShader = LinearGradient(0f, t, 0f, b, UiDesignSpec.GRID_GLASS_TOP, UiDesignSpec.GRID_GLASS_BOT, Shader.TileMode.CLAMP)
            gridGlintShader = LinearGradient(0f, t + gi, 0f, glintEnd, UiDesignSpec.INNER_GLINT_TOP, UiDesignSpec.INNER_GLINT_BOT, Shader.TileMode.CLAMP)
            gridRimShader = LinearGradient(0f, t, 0f, b, RIM_COLORS, RIM_STOPS, Shader.TileMode.CLAMP)
            gridShaderL = l; gridShaderT = t; gridShaderR = r; gridShaderB = b; gridShaderU = u
        }
        val a = alpha.coerceIn(0, 255)
        tmpRect.set(l, t, r, b)
        fillPaint.alpha = a; fillPaint.shader = gridFillShader
        c.drawRoundRect(tmpRect, rad, rad, fillPaint)
        fillPaint.shader = null; fillPaint.alpha = 255
        if (b - t > 8f) {
            tmpRect.set(l + gi, t + gi, r - gi, b - gi)
            strokePaint.strokeWidth = 1f * u; strokePaint.alpha = a; strokePaint.shader = gridGlintShader
            val glintRad = (rad - gi).coerceAtLeast(1f)
            c.drawRoundRect(tmpRect, glintRad, glintRad, strokePaint)
        }
        tmpRect.set(l, t, r, b)
        strokePaint.strokeWidth = sw; strokePaint.alpha = a; strokePaint.shader = gridRimShader
        c.drawRoundRect(tmpRect, rad, rad, strokePaint)
        strokePaint.shader = null; strokePaint.alpha = 255
    }

    fun focusHalo(accentRgb: Int, baseSizePx: Int, u: Float): Bitmap {
        val rgb = accentRgb and 0x00FFFFFF
        val sz = baseSizePx.coerceAtLeast(8)
        if (haloCacheU != u) { haloCache.clear(); haloSlot.clear(); haloCacheU = u }
        haloSlot.get(rgb, sz, 0, u)?.let { return it }
        val pad = ceil(26f * u).toInt().coerceAtLeast(8)
        val cacheKey = ((rgb.toLong() and 0xFFFFFFL) shl 32) or (sz.toLong() and 0xFFFFFFFFL)
        haloCache[cacheKey]?.takeIf { !it.isRecycled }?.let { cached ->
            haloPadPx = pad.toFloat()
            return haloSlot.put(cached, rgb, sz, 0, u)
        }
        val bmp = Bitmap.createBitmap(sz + pad * 2, sz + pad * 2, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val l = pad.toFloat()
        val fsz = sz.toFloat()
        val rad = fsz * 0.23f

        val shadowY = 9f * u
        for (step in 5 downTo 0) {
            val exp = 1.5f * u + step * 2.1f * u
            fillPaint.color = (6 + (5 - step) * 5) shl 24
            tmpRect.set(l - exp, l + shadowY - exp * 0.5f, l + fsz + exp, l + fsz + shadowY + exp * 0.75f)
            c.drawRoundRect(tmpRect, rad + exp * 0.6f, rad + exp * 0.6f, fillPaint)
        }
        fillPaint.alpha = 255
        strokeRing(c, l, fsz, 9.5f * u, 10f * u, rad + 8f * u, rgb or 0x26000000)
        strokeRing(c, l, fsz, 5.6f * u, 4.4f * u, rad + 4.8f * u, rgb or 0x59000000)
        strokeRing(c, l, fsz, UiDesignSpec.FOCUS_KEYLINE_EXPAND_U * u, UiDesignSpec.FOCUS_KEYLINE_STROKE_U * u, rad + 1.0f * u, UiDesignSpec.FOCUS_INNER_KEYLINE)
        strokeRing(c, l, fsz, UiDesignSpec.FOCUS_RING_EXPAND_U * u, UiDesignSpec.FOCUS_RING_STROKE_U * u, rad + 3.4f * u, UiDesignSpec.FOCUS_RING_WHITE)
        bmp.prepareToDraw()
        haloPadPx = pad.toFloat()
        haloCache[cacheKey] = bmp
        return haloSlot.put(bmp, rgb, sz, 0, u)
    }

    fun chevronBadge(isRight: Boolean, u: Float): Bitmap {
        if (chevronU != u) { chevronLeftBmp = null; chevronRightBmp = null; chevronU = u }
        val existing = if (isRight) chevronRightBmp else chevronLeftBmp
        if (existing != null && !existing.isRecycled) return existing
        val sz = (36f * u).roundToInt().coerceAtLeast(16)
        val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val f = sz.toFloat()
        drawGlassCapsule(c, 1f * u, 1f * u, f - 1f * u, f - 1f * u, 0xD4141D2C.toInt(), UiDesignSpec.CHEVRON_BADGE_BG, 1.2f * u, u, false)
        strokePaint.strokeWidth = 2.8f * u
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeJoin = Paint.Join.ROUND
        strokePaint.color = UiDesignSpec.CHEVRON_STROKE
        val dir = if (isRight) 1f else -1f
        val cx = f * 0.5f + 0.8f * u * dir
        val cy = f * 0.5f
        val dx = 4.6f * u * dir
        val dy = 7.4f * u
        c.drawLine(cx - dx, cy - dy, cx + dx, cy, strokePaint)
        c.drawLine(cx + dx, cy, cx - dx, cy + dy, strokePaint)
        bmp.prepareToDraw()
        if (isRight) chevronRightBmp = bmp else chevronLeftBmp = bmp
        return bmp
    }

    fun clockScrim(spec: UiDesignSpec.ClockScrimSpec, u: Float): Bitmap {
        val bw = (spec.width * 0.5f).roundToInt().coerceAtLeast(16)
        val bh = (spec.height * 0.5f).roundToInt().coerceAtLeast(16)
        val cxKey = (spec.cx * 0.5f).roundToInt()
        clockScrimSlot.get(bw, bh, cxKey, u)?.let { return it }
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val sx = bw / spec.width.coerceAtLeast(1f)
        val sy = bh / spec.height.coerceAtLeast(1f)
        c.save()
        c.translate(spec.cx * sx, spec.cy * sy)
        c.scale(1f, ((spec.ry * sy) / (spec.rx * sx).coerceAtLeast(1f)).coerceAtLeast(0.1f))
        fillPaint.alpha = 255
        fillPaint.shader = RadialGradient(0f, 0f, (spec.rx * sx).coerceAtLeast(1f), CLOCK_SCRIM_COLORS, CLOCK_SCRIM_STOPS, Shader.TileMode.CLAMP)
        c.drawCircle(0f, 0f, (spec.rx * sx).coerceAtLeast(1f), fillPaint)
        fillPaint.shader = null
        c.restore()
        bmp.prepareToDraw()
        return clockScrimSlot.put(bmp, bw, bh, cxKey, u)
    }

    fun allAppsTile(focused: Boolean): Bitmap {
        val existing = if (focused) allAppsFocusBmp else allAppsIdleBmp
        if (existing != null && !existing.isRecycled) return existing
        val sz = 192
        val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val f = sz.toFloat()
        drawObsidianRect(
            c, 1.5f, 1.5f, f - 1.5f, f - 1.5f, f * 0.23f,
            if (focused) 0xFF2B3C54.toInt() else 0xFF1D2838.toInt(),
            if (focused) 0xFF1A2535.toInt() else 0xFF111822.toInt(), 2.2f, 1f, focused = false
        )
        val cell = f * 0.145f
        val gap = f * 0.115f
        val sx = (f - (cell * 3f + gap * 2f)) * 0.5f + cell * 0.5f
        fillPaint.color = if (focused) 0xFFFFFFFF.toInt() else 0xE2FFFFFF.toInt()
        for (r in 0..2) for (col in 0..2) c.drawCircle(sx + col * (cell + gap), sx + r * (cell + gap), cell * 0.5f, fillPaint)
        bmp.prepareToDraw()
        if (focused) allAppsFocusBmp = bmp else allAppsIdleBmp = bmp
        return bmp
    }

    fun topButtonFocusHalo(wPx: Int, hPx: Int, u: Float): Bitmap {
        val w = wPx.coerceAtLeast(1)
        val h = hPx.coerceAtLeast(1)
        topHaloSlot.get(w, h, 0, u)?.let { return it }
        val pad = ceil(9f * u).toInt().coerceAtLeast(4)
        val bmp = Bitmap.createBitmap(w + pad * 2, h + pad * 2, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val minHalf = minOf(w, h) * 0.5f
        val rad = minHalf + 2.5f * u
        strokePaint.strokeWidth = 6f * u
        strokePaint.color = 0x42FFFFFF
        tmpRect.set(pad - 2.6f * u, pad - 2.6f * u, pad + w + 2.6f * u, pad + h + 2.6f * u)
        c.drawRoundRect(tmpRect, rad, rad, strokePaint)
        strokePaint.strokeWidth = 2.4f * u
        strokePaint.color = UiDesignSpec.FOCUS_INNER_KEYLINE
        tmpRect.set(pad - 1.2f * u, pad - 1.2f * u, pad + w + 1.2f * u, pad + h + 1.2f * u)
        c.drawRoundRect(tmpRect, minHalf + 1.2f * u, minHalf + 1.2f * u, strokePaint)
        strokePaint.alpha = 255
        bmp.prepareToDraw()
        topHaloPadPx = pad.toFloat()
        return topHaloSlot.put(bmp, w, h, 0, u)
    }

    fun topButton(
        action: TopAction, status: SystemStatus, wifiLabel: String, extraLabel: String,
        weatherIcon: WeatherIcon, wPx: Int, hPx: Int, focused: Boolean, u: Float, weatherIsDay: Boolean = true
    ): Bitmap {
        val w = wPx.coerceAtLeast(1)
        val h = hPx.coerceAtLeast(1)
        return when (action) {
            TopAction.WIFI -> ensureWifiPill(status, wifiLabel, w, h, focused, u)
            TopAction.WEATHER -> ensureWeatherPill(weatherIcon, weatherIsDay, extraLabel, w, h, focused, u)
            TopAction.SLEEP_TIMER -> ensureSleepPill(extraLabel, w, h, focused, u)
            TopAction.BLUETOOTH -> ensureTopIcon(0, focused, w, h, u)
            TopAction.QUICK_CONTROLS -> ensureTopIcon(1, focused, w, h, u)
            TopAction.ANDROID_SETTINGS -> ensureTopIcon(2, focused, w, h, u)
            TopAction.LAUNCHER_SETTINGS -> ensureTopIcon(3, focused, w, h, u)
        }
    }

    fun titlePill(title: String, accentRgb: Int, isPinned: Boolean, hPx: Int, u: Float, maxWPx: Int = Int.MAX_VALUE): Bitmap {
        val h = hPx.coerceAtLeast(1)
        val capW = maxWPx.coerceAtLeast(h)
        val rgb = accentRgb and 0x00FFFFFF
        val pinFlag = if (isPinned) 1 else 0
        if (titlePillH != h || titlePillU != u || titlePillMaxW != capW) {
            titlePills.clear(); lastTitleSlot.clear(); titlePillH = h; titlePillU = u; titlePillMaxW = capW
        }
        lastTitleSlot.get(rgb, h, pinFlag, u, title)?.let { return it }
        val key = "$title|$rgb|$pinFlag"
        val bmp = titlePills[key]?.takeIf { !it.isRecycled } ?: bakeTitlePill(title, rgb, isPinned, h, u, capW).also { titlePills[key] = it }
        return lastTitleSlot.put(bmp, rgb, h, pinFlag, u, title)
    }

    fun tooltipPill(text: String, hPx: Int, u: Float, maxWPx: Int = MAX_MICRO_PILL_W): Bitmap =
        bakeMicroPill(tooltipSlot, text, hPx.coerceAtLeast(1), 17.5f * u, 32f * u, UiDesignSpec.TOOLTIP_GLASS_TOP, UiDesignSpec.TOOLTIP_GLASS_BOT, UiDesignSpec.TOOLTIP_TEXT, u, maxWPx)

    fun hintPill(text: String, hPx: Int, u: Float, maxWPx: Int = MAX_MICRO_PILL_W): Bitmap =
        bakeMicroPill(hintSlot, text, hPx.coerceAtLeast(1), 16.5f * u, 28f * u, 0xCC121926.toInt(), UiDesignSpec.DOCK_HINT_BG, UiDesignSpec.DOCK_HINT_TEXT, u, maxWPx)

    fun nowPlayingCard(wPx: Int, hPx: Int, openFocused: Boolean, isPlaying: Boolean, u: Float, nightActive: Boolean = false): Bitmap {
        val w = wPx.coerceAtLeast(16)
        val h = hPx.coerceAtLeast(16)
        val flags = (if (openFocused) 1 else 0) or (if (isPlaying) 2 else 0) or (if (nightActive) 4 else 0)
        npCardSlot.get(w, h, flags, u)?.let { return it }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val sw = if (openFocused) 2.8f * u else 1.4f * u
        drawObsidianRect(c, sw * 0.5f, sw * 0.5f, w - sw * 0.5f, h - sw * 0.5f, 22f * u, UiDesignSpec.NOW_PLAYING_TOP, UiDesignSpec.NOW_PLAYING_BOT, sw, u, openFocused)
        fillPaint.color = when {
            !isPlaying -> UiDesignSpec.NOW_PLAYING_ACCENT_PAUSED
            nightActive -> UiDesignSpec.NOW_PLAYING_ACCENT_NIGHT
            else -> UiDesignSpec.NOW_PLAYING_ACCENT_PLAYING
        }
        tmpRect.set(11f * u, 17f * u, 14.2f * u, h - 17f * u)
        c.drawRoundRect(tmpRect, 1.6f * u, 1.6f * u, fillPaint)
        bmp.prepareToDraw()
        return npCardSlot.put(bmp, w, h, flags, u)
    }

    /** kind: 0 = Play, 1 = Pause, 2 = Next. */
    fun mediaButton(kind: Int, focused: Boolean, sizePx: Int, u: Float): Bitmap {
        val sz = sizePx.coerceAtLeast(8)
        if (mediaBtnSize != sz || mediaBtnU != u) { mediaBtnSize = sz; mediaBtnU = u; mediaBtnBitmaps.fill(null) }
        val slot = kind.coerceIn(0, 2) * 2 + (if (focused) 1 else 0)
        mediaBtnBitmaps[slot]?.takeIf { !it.isRecycled }?.let { return it }
        val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val f = sz.toFloat()
        val sw = if (focused) 2.6f * u else 1.2f * u
        drawObsidianRect(
            c, sw * 0.5f, sw * 0.5f, f - sw * 0.5f, f - sw * 0.5f, 14f * u,
            if (focused) UiDesignSpec.TOP_PILL_FOCUS_TOP else 0xA8182233.toInt(),
            if (focused) UiDesignSpec.TOP_PILL_FOCUS_BOT else 0xB80E1520.toInt(), sw, u, focused
        )
        val r = f * 0.21f
        val col = if (focused) 0xFFFFFFFF.toInt() else 0xECFFFFFF.toInt()
        when (kind) {
            0 -> UiVectorIcons.drawPlayGlyph(c, f * 0.5f, f * 0.5f, r, col, fillPaint, tmpPath)
            1 -> UiVectorIcons.drawPauseGlyph(c, f * 0.5f, f * 0.5f, r, col, fillPaint, tmpRect)
            else -> UiVectorIcons.drawNextGlyph(c, f * 0.5f, f * 0.5f, r, col, fillPaint, tmpPath, tmpRect)
        }
        bmp.prepareToDraw()
        mediaBtnBitmaps[slot] = bmp
        return bmp
    }

    /** Pre-baked glass frame for countdown banner (0 Bitmap allocs/sec while digits tick). */
    fun countdownBannerGlass(wPx: Int, hPx: Int, u: Float): Bitmap {
        val w = wPx.coerceAtLeast(16)
        val h = hPx.coerceAtLeast(16)
        bannerSlot.get(w, h, 0, u)?.let { return it }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val sw = 2f * u
        val inset = sw * 0.5f
        val rad = h * 0.5f
        tmpRect.set(inset, inset, w - inset, h - inset)
        fillPaint.alpha = 255
        fillPaint.shader = LinearGradient(0f, inset, 0f, h - inset, UiDesignSpec.COUNTDOWN_TOP, UiDesignSpec.COUNTDOWN_BOT, Shader.TileMode.CLAMP)
        c.drawRoundRect(tmpRect, rad, rad, fillPaint)
        fillPaint.shader = null
        strokePaint.strokeWidth = sw
        strokePaint.color = UiDesignSpec.COUNTDOWN_STROKE
        c.drawRoundRect(tmpRect, rad, rad, strokePaint)
        bmp.prepareToDraw()
        return bannerSlot.put(bmp, w, h, 0, u)
    }

    fun evictPanels(keepDock: Boolean) {
        clearGridShaders()
        if (!keepDock) dockSlot.clear()
    }

    fun release() {
        dockSlot.clear(); clearGridShaders(); haloSlot.clear(); haloCache.clear(); haloCacheU = 0f
        clockScrimSlot.clear(); topHaloSlot.clear()
        wifiSlot.clear(); weatherSlot.clear(); sleepSlot.clear(); tooltipSlot.clear(); hintSlot.clear()
        lastTitleSlot.clear(); npCardSlot.clear(); bannerSlot.clear()
        allAppsIdleBmp = null; allAppsFocusBmp = null
        chevronLeftBmp = null; chevronRightBmp = null; chevronU = 0f
        topIconBitmaps.fill(null); topIconW.fill(0); topIconH.fill(0); topIconU = 0f
        mediaBtnBitmaps.fill(null); mediaBtnSize = 0; mediaBtnU = 0f
        wifiStatusRef = null; wifiVisualKey = null
        titlePills.clear(); titlePillH = 0; titlePillU = 0f; titlePillMaxW = 0
    }

    private fun clearGridShaders() {
        gridFillShader = null; gridGlintShader = null; gridRimShader = null; gridShaderL = Float.NaN
    }

    private fun ensureTopIcon(kind: Int, focused: Boolean, wPx: Int, hPx: Int, u: Float): Bitmap {
        if (topIconU != u) { topIconU = u; topIconBitmaps.fill(null); topIconW.fill(0); topIconH.fill(0) }
        val slot = kind * 2 + (if (focused) 1 else 0)
        if (topIconW[slot] == wPx && topIconH[slot] == hPx) {
            topIconBitmaps[slot]?.takeIf { !it.isRecycled }?.let { return it }
        }
        val bmp = Bitmap.createBitmap(wPx, hPx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val fw = wPx.toFloat(); val fh = hPx.toFloat()
        val minDim = minOf(fw, fh)
        val inset = (if (focused) 1.5f * u else 0.8f * u).coerceAtMost(minDim * 0.25f)
        drawTopButtonFrame(c, inset, inset, fw - inset, fh - inset, focused, u)
        val cx = fw * 0.5f; val cy = fh * 0.5f
        val effU = u * (minDim / fh.coerceAtLeast(1f))
        val col = if (focused) 0xFFFFFFFF.toInt() else 0xE6FFFFFF.toInt()
        when (kind) {
            0 -> UiVectorIcons.drawHeadphonesIcon(c, cx, cy, minDim * 0.25f, if (focused) 0xFFFFFFFF.toInt() else 0xFF7FD8A0.toInt(), effU, fillPaint, strokePaint, tmpRect)
            1 -> UiVectorIcons.drawQuickIcon(c, cx, cy, minDim * 0.22f, col, effU, fillPaint, tmpRect)
            2 -> UiVectorIcons.drawGearIcon(c, cx, cy, minDim * 0.24f, col, effU, strokePaint)
            else -> UiVectorIcons.drawSlidersIcon(c, cx, cy, minDim * 0.42f, col, effU, fillPaint, strokePaint)
        }
        bmp.prepareToDraw()
        topIconW[slot] = wPx; topIconH[slot] = hPx; topIconBitmaps[slot] = bmp
        return bmp
    }

    private fun ensureWifiPill(status: SystemStatus, label: String, wPx: Int, hPx: Int, focused: Boolean, u: Float): Bitmap {
        val fFlag = if (focused) 1 else 0
        val cached = wifiSlot.get(wPx, hPx, fFlag, u, label)
        if (cached != null && wifiStatusRef === status) return cached
        val visualKey = status.visualKey()
        if (cached != null && wifiVisualKey == visualKey) { wifiStatusRef = status; return cached }
        val bmp = Bitmap.createBitmap(wPx, hPx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val inset = (if (focused) 1.5f * u else 0.8f * u).coerceAtMost(minOf(wPx, hPx) * 0.25f)
        drawTopButtonFrame(c, inset, inset, wPx - inset, hPx - inset, focused, u)
        val dotColor = when {
            status.ethernetConnected -> UiDesignSpec.STATUS_DOT_LAN
            status.wifiConnected && status.signalBars >= 3 -> UiDesignSpec.STATUS_DOT_WIFI_GOOD
            status.wifiConnected -> UiDesignSpec.STATUS_DOT_WIFI_MID
            else -> UiDesignSpec.STATUS_DOT_OFFLINE
        }
        val g = computeWifiPillGlyphLayout(wPx, hPx, u)
        val cy = hPx * 0.5f
        if (g.showDot) {
            fillPaint.color = (dotColor and 0x00FFFFFF) or 0x3D000000
            c.drawCircle(g.dotCx, cy, g.dotOuterR, fillPaint)
            fillPaint.color = dotColor
            c.drawCircle(g.dotCx, cy, g.dotInnerR, fillPaint)
        }
        if (status.ethernetConnected) UiVectorIcons.drawEthernetIcon(c, g.iconCx, cy, g.lanHalfW, g.effU, strokePaint, tmpRect)
        else UiVectorIcons.drawWifiIcon(c, g.iconCx, g.iconCy, g.wifiR, status.signalBars, status.isOnline, g.effU, fillPaint, strokePaint, tmpRect)
        drawFittedPillText(c, label, g.textX, cy, wPx, 12f * u, 24f * u, focused, u, tabular = false)
        bmp.prepareToDraw()
        val stored = wifiSlot.put(bmp, wPx, hPx, fFlag, u, label)
        wifiVisualKey = visualKey; wifiStatusRef = status
        return stored
    }

    private fun ensureWeatherPill(icon: WeatherIcon, isDay: Boolean, tempLabel: String, wPx: Int, hPx: Int, focused: Boolean, u: Float): Bitmap {
        val key3 = (icon.code shl 2) or (if (isDay) 2 else 0) or (if (focused) 1 else 0)
        weatherSlot.get(wPx, hPx, key3, u, tempLabel)?.let { return it }
        val bmp = Bitmap.createBitmap(wPx, hPx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val inset = (if (focused) 1.5f * u else 0.8f * u).coerceAtMost(minOf(wPx, hPx) * 0.25f)
        drawTopButtonFrame(c, inset, inset, wPx - inset, hPx - inset, focused, u)
        val g = computePillIconLayout(wPx, hPx, u, 28f * u, 11.5f * u, 48f * u)
        UiVectorIcons.drawWeatherIcon(c, g.iconCx, g.iconCy, g.iconR, icon, g.effU, fillPaint, strokePaint, tmpPath, tmpRect, isDay, tmpPath2)
        drawFittedPillText(c, tempLabel, g.textX, g.iconCy, wPx, 10f * u, 16f * u, focused, u, tabular = true)
        bmp.prepareToDraw()
        return weatherSlot.put(bmp, wPx, hPx, key3, u, tempLabel)
    }

    private fun ensureSleepPill(badge: String, wPx: Int, hPx: Int, focused: Boolean, u: Float): Bitmap {
        val fFlag = if (focused) 1 else 0
        sleepSlot.get(wPx, hPx, fFlag, u, badge)?.let { return it }
        val bmp = Bitmap.createBitmap(wPx, hPx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val inset = (if (focused) 1.5f * u else 0.8f * u).coerceAtMost(minOf(wPx, hPx) * 0.25f)
        drawTopButtonFrame(c, inset, inset, wPx - inset, hPx - inset, focused, u)
        val g = computePillIconLayout(wPx, hPx, u, 26f * u, 9f * u, 44f * u)
        UiVectorIcons.drawCrescentMoon(c, g.iconCx, g.iconCy, g.iconR, UiDesignSpec.AMBIENT_PIN_GOLD, fillPaint, tmpPath, tmpPath2)
        drawFittedPillText(c, badge, g.textX, g.iconCy, wPx, 10f * u, 16f * u, focused, u, tabular = true)
        bmp.prepareToDraw()
        return sleepSlot.put(bmp, wPx, hPx, fFlag, u, badge)
    }

    private fun bakeMicroPill(
        slot: SurfaceSlot, text: String, h: Int, textSize: Float, padW: Float, topCol: Int, botCol: Int, textCol: Int, u: Float, maxWPx: Int
    ): Bitmap {
        val safeH = h.coerceIn(1, MAX_MICRO_PILL_W)
        val cap = maxWPx.coerceIn(safeH, MAX_MICRO_PILL_W)
        slot.get(safeH, cap, 0, u, text)?.let { return it }
        textPaint.typeface = tfMedium; textPaint.textSize = textSize; textPaint.fontFeatureSettings = null; textPaint.textAlign = Paint.Align.CENTER
        val fitted = fitMicroPillText(text, textPaint, padW, safeH, cap)
        val w = fitted.widthPx
        val bmp = Bitmap.createBitmap(w, safeH, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        drawGlassCapsule(c, 0.8f * u, 0.8f * u, w - 0.8f * u, safeH - 0.8f * u, topCol, botCol, 1.2f * u, u, false)
        textPaint.color = textCol; textPaint.getFontMetrics(tmpFm)
        c.drawText(fitted.text, w * 0.5f, safeH * 0.5f - (tmpFm.ascent + tmpFm.descent) * 0.5f, textPaint)
        bmp.prepareToDraw()
        return slot.put(bmp, safeH, cap, 0, u, text)
    }

    private fun bakeTitlePill(title: String, accentRgb: Int, isPinned: Boolean, h: Int, u: Float, maxW: Int): Bitmap {
        textPaint.typeface = tfMedium
        textPaint.textSize = 24f * u
        textPaint.fontFeatureSettings = null
        textPaint.textAlign = Paint.Align.LEFT
        val markerSpace = 18f * u
        val padH = 22f * u
        val chromeW = padH * 2f + markerSpace
        val drawTitle = if (maxW < Int.MAX_VALUE && chromeW + textPaint.measureText(title) > maxW) {
            UiVectorIcons.ellipsize(title, textPaint, (maxW - chromeW).coerceAtLeast(24f * u))
        } else title
        val w = (chromeW + textPaint.measureText(drawTitle)).roundToInt().coerceIn(h, maxW.coerceAtLeast(h))
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        drawGlassCapsule(c, 0.8f * u, 0.8f * u, w - 0.8f * u, h - 0.8f * u, UiDesignSpec.TITLE_PILL_TOP, UiDesignSpec.TITLE_PILL_BOT, 1.3f * u, u, false)
        val cy = h * 0.5f
        val mCx = padH + 5f * u
        if (isPinned) UiVectorIcons.drawStar(c, mCx, cy, 6.2f * u, UiDesignSpec.AMBIENT_PIN_GOLD, fillPaint, tmpPath)
        else { fillPaint.color = accentRgb or 0xFF000000.toInt(); c.drawCircle(mCx, cy, 4.2f * u, fillPaint) }
        textPaint.color = UiDesignSpec.TITLE_PILL_TEXT
        textPaint.getFontMetrics(tmpFm)
        c.drawText(drawTitle, padH + markerSpace, cy - (tmpFm.ascent + tmpFm.descent) * 0.5f, textPaint)
        bmp.prepareToDraw()
        return bmp
    }

    private fun drawFittedPillText(
        c: Canvas, label: String, x: Float, cy: Float, wPx: Int, rightPad: Float, minAvail: Float,
        focused: Boolean, u: Float, tabular: Boolean
    ) {
        val avail = (wPx - x - rightPad).coerceAtLeast(0f)
        if (avail < minAvail) return
        textPaint.typeface = tfMedium
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 20.5f * u
        textPaint.fontFeatureSettings = if (tabular) "tnum" else null
        val fit = if (textPaint.measureText(label) > avail) UiVectorIcons.ellipsize(label, textPaint, avail) else label
        textPaint.color = if (focused) UiDesignSpec.TOP_PILL_TEXT_FOCUS else UiDesignSpec.TOP_PILL_TEXT_IDLE
        textPaint.getFontMetrics(tmpFm)
        c.drawText(fit, x, cy - (tmpFm.ascent + tmpFm.descent) * 0.5f, textPaint)
        textPaint.fontFeatureSettings = null
    }

    private fun drawTopButtonFrame(c: Canvas, l: Float, t: Float, r: Float, b: Float, focused: Boolean, u: Float) {
        drawGlassCapsule(
            c, l, t, r, b,
            if (focused) UiDesignSpec.TOP_PILL_FOCUS_TOP else UiDesignSpec.TOP_PILL_IDLE_TOP,
            if (focused) UiDesignSpec.TOP_PILL_FOCUS_BOT else UiDesignSpec.TOP_PILL_IDLE_BOT,
            if (focused) 2.8f * u else 1.3f * u, u, focused
        )
    }

    private fun drawGlassCapsule(c: Canvas, l: Float, t: Float, r: Float, b: Float, topCol: Int, botCol: Int, sw: Float, u: Float, focused: Boolean) {
        drawObsidianRect(c, l, t, r, b, minOf(r - l, b - t) * 0.5f, topCol, botCol, sw, u, focused)
    }

    private fun drawObsidianRect(c: Canvas, l: Float, t: Float, r: Float, b: Float, rad: Float, topCol: Int, botCol: Int, sw: Float, u: Float, focused: Boolean) {
        tmpRect.set(l, t, r, b)
        fillPaint.alpha = 255
        fillPaint.shader = LinearGradient(0f, t, 0f, b, topCol, botCol, Shader.TileMode.CLAMP)
        c.drawRoundRect(tmpRect, rad, rad, fillPaint)
        fillPaint.shader = null
        val h = (b - t).coerceAtLeast(1f)
        if (!focused && h > 8f) {
            val gi = sw + 0.6f * u
            val glintEnd = maxOf(t + gi + 1f, t + h * 0.18f)
            tmpRect.set(l + gi, t + gi, r - gi, b - gi)
            strokePaint.strokeWidth = 1f * u
            strokePaint.alpha = 255
            strokePaint.shader = LinearGradient(0f, t + gi, 0f, glintEnd, UiDesignSpec.INNER_GLINT_TOP, UiDesignSpec.INNER_GLINT_BOT, Shader.TileMode.CLAMP)
            c.drawRoundRect(tmpRect, (rad - gi).coerceAtLeast(1f), (rad - gi).coerceAtLeast(1f), strokePaint)
            strokePaint.shader = null
        }
        tmpRect.set(l, t, r, b)
        strokePaint.strokeWidth = sw
        if (focused) {
            strokePaint.shader = null
            strokePaint.color = 0xFFFFFFFF.toInt()
        } else {
            strokePaint.alpha = 255
            strokePaint.shader = LinearGradient(0f, t, 0f, b, RIM_COLORS, RIM_STOPS, Shader.TileMode.CLAMP)
        }
        c.drawRoundRect(tmpRect, rad, rad, strokePaint)
        strokePaint.shader = null
    }

    private fun strokeRing(c: Canvas, origin: Float, sz: Float, expand: Float, sw: Float, rad: Float, color: Int) {
        strokePaint.strokeWidth = sw
        strokePaint.color = color
        tmpRect.set(origin - expand, origin - expand, origin + sz + expand, origin + sz + expand)
        c.drawRoundRect(tmpRect, rad, rad, strokePaint)
    }
}
