package com.will.ambienthome.ui

import com.will.ambienthome.model.AmbientClockLayout
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.HomeNavigation
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure JVM / R-free Single Source of Truth for Ambient Home UI ("Obsidian Glass & Warm Cinema Horology").
 * Zero android.* imports, zero R.*, zero data.* — shared by renderers, dialogs, and UiGeometryHardTest.
 */
object UiDesignSpec {

    // Glass, Rim & Scrim Palette Tokens
    const val DOCK_GLASS_TOP: Int = 0xDC141C2B.toInt(); const val DOCK_GLASS_BOT: Int = 0xE2090D15.toInt()
    const val GRID_GLASS_TOP: Int = 0xE4121A28.toInt(); const val GRID_GLASS_BOT: Int = 0xEC080C13.toInt()
    const val RIM_SPECULAR_TOP: Int = 0x4CFFFFFF; const val RIM_SPECULAR_MID: Int = 0x20FFFFFF; const val RIM_SPECULAR_BOT: Int = 0x12FFFFFF
    const val INNER_GLINT_TOP: Int = 0x28FFFFFF; const val INNER_GLINT_BOT: Int = 0x00FFFFFF

    const val TOP_PILL_IDLE_TOP: Int = 0xCC131C2A.toInt(); const val TOP_PILL_IDLE_BOT: Int = 0xD40A0F18.toInt()
    const val TOP_PILL_FOCUS_TOP: Int = 0xEB263852.toInt(); const val TOP_PILL_FOCUS_BOT: Int = 0xEA182538.toInt()
    const val TOP_PILL_TEXT_IDLE: Int = 0xF2FFFFFF.toInt(); const val TOP_PILL_TEXT_FOCUS: Int = 0xFFFFFFFF.toInt()
    const val CLOCK_SCRIM_PEAK: Int = 0xCC06090F.toInt(); const val CLOCK_SCRIM_MID: Int = 0xBA06090F.toInt()
    const val CLOCK_SCRIM_STOP_MID: Float = 0.76f
    const val TOP_CLOCK_TEXT: Int = 0xF5FFFFFF.toInt(); const val TOP_DATE_TEXT: Int = 0xF0FFFFFF.toInt()
    const val TOOLTIP_GLASS_TOP: Int = 0xDA121A26.toInt(); const val TOOLTIP_GLASS_BOT: Int = 0xE00A0F18.toInt(); const val TOOLTIP_TEXT: Int = 0xFFFFFFFF.toInt()

    const val TITLE_PILL_TOP: Int = 0xDC161F2E.toInt(); const val TITLE_PILL_BOT: Int = 0xE20A0F18.toInt(); const val TITLE_PILL_TEXT: Int = 0xFFFFFFFF.toInt()
    const val DOCK_HINT_BG: Int = 0xCC0B1018.toInt(); const val DOCK_HINT_TEXT: Int = 0xE6FFFFFF.toInt()
    const val CHEVRON_BADGE_BG: Int = 0xD4101724.toInt(); const val CHEVRON_STROKE: Int = 0xE6FFFFFF.toInt()
    const val FOCUS_RING_WHITE: Int = 0xFAFFFFFF.toInt(); const val FOCUS_INNER_KEYLINE: Int = 0xCC0A0E16.toInt()

    const val GRID_HEADER_TEXT: Int = 0xF5FFFFFF.toInt(); const val GRID_COUNT_PILL_BG: Int = 0x20FFFFFF; const val GRID_DIVIDER: Int = 0x1EFFFFFF
    const val GRID_HINT_TEXT: Int = 0xC8FFFFFF.toInt(); const val GRID_LABEL_IDLE: Int = 0xE0FFFFFF.toInt(); const val GRID_LABEL_FOCUS: Int = 0xFFFFFFFF.toInt()
    const val GRID_DOT_ACTIVE: Int = 0xFFFFFFFF.toInt(); const val GRID_DOT_INACTIVE: Int = 0x99FFFFFF.toInt()

    const val NOW_PLAYING_TOP: Int = 0xD8131C2A.toInt(); const val NOW_PLAYING_BOT: Int = 0xE00A0F18.toInt()
    const val NOW_PLAYING_TITLE: Int = 0xFFFFFFFF.toInt(); const val NOW_PLAYING_SUB: Int = 0xEB8CE4AE.toInt(); const val NOW_PLAYING_SUB_NIGHT: Int = 0xEFF6D292.toInt()
    const val NOW_PLAYING_ACCENT_PLAYING: Int = 0xFF7FD8A0.toInt(); const val NOW_PLAYING_ACCENT_NIGHT: Int = 0xFFF2C57C.toInt(); const val NOW_PLAYING_ACCENT_PAUSED: Int = 0x66FFFFFF
    const val COUNTDOWN_TOP: Int = 0xEA201614.toInt(); const val COUNTDOWN_BOT: Int = 0xEE140E0D.toInt()
    const val COUNTDOWN_STROKE: Int = 0xCCFBBF24.toInt(); const val COUNTDOWN_TEXT: Int = 0xFFFFFFFF.toInt()

    const val AMBIENT_SCRIM_PEAK: Int = 0xD0080C12.toInt(); const val AMBIENT_SCRIM_NIGHT_PEAK: Int = 0xC8080C12.toInt()
    const val AMBIENT_TIME_TEXT: Int = 0xF5FFFFFF.toInt(); const val AMBIENT_TIME_TEXT_NIGHT: Int = 0xF5FFE6C2.toInt()
    const val AMBIENT_DATE_TEXT: Int = 0xE8FFFFFF.toInt(); const val AMBIENT_DATE_TEXT_NIGHT: Int = 0xEFF5DEC0.toInt()
    const val AMBIENT_META_TEXT: Int = 0xE8DCE8FF.toInt(); const val AMBIENT_META_TEXT_NIGHT: Int = 0xEEF5DFC4.toInt()
    const val AMBIENT_NP_TEXT: Int = 0xF296EBB6.toInt(); const val AMBIENT_NP_TEXT_NIGHT: Int = 0xF4FAE0AC.toInt()
    const val AMBIENT_CAPTION_BG: Int = 0xBE080C12.toInt()
    const val AMBIENT_CAPTION_TEXT: Int = 0xE0FFFFFF.toInt(); const val AMBIENT_CINEMA_GOLD: Int = 0xFFE8B46A.toInt(); const val AMBIENT_PIN_GOLD: Int = 0xFFF5C451.toInt()

    const val ANALOG_DIAL_TOP: Int = 0xCC1B2535.toInt(); const val ANALOG_DIAL_BOT: Int = 0xD80A0E16.toInt()
    const val ANALOG_HOUR_HAND: Int = 0xF5FFFFFF.toInt(); const val ANALOG_MIN_HAND_DAY: Int = 0xEE8CE4AE.toInt(); const val ANALOG_MIN_HAND_NIGHT: Int = 0xEEF2C57C.toInt()
    const val ANALOG_MAJOR_TICK: Int = 0xF0FFFFFF.toInt(); const val ANALOG_MINOR_TICK: Int = 0xADFFFFFF.toInt(); const val ANALOG_PINION_CORE: Int = 0xFF0E141E.toInt()

    const val STATUS_DOT_WIFI_GOOD: Int = 0xFF5CE0A0.toInt(); const val STATUS_DOT_WIFI_MID: Int = 0xFFFBBF24.toInt()
    const val STATUS_DOT_LAN: Int = 0xFF60A5FA.toInt(); const val STATUS_DOT_OFFLINE: Int = 0xFFF87171.toInt()

    const val DIALOG_CARD_TOP: Int = 0xFC161F2E.toInt(); const val DIALOG_CARD_BOT: Int = 0xFC0B1018.toInt()
    const val DIALOG_CARD_RIM: Int = 0x44FFFFFF; const val DIALOG_DIVIDER: Int = 0x1EFFFFFF
    const val DIALOG_SECONDARY_TEXT: Int = 0xB8FFFFFF.toInt(); const val DIALOG_INPUT_BG: Int = 0xFF192230.toInt()

    const val ROW_BG_IDLE_TOP: Int = 0xFF1A2332.toInt(); const val ROW_BG_IDLE_BOT: Int = 0xFF131B27.toInt()
    const val ROW_BG_HOVER_TOP: Int = 0xFF233146.toInt(); const val ROW_BG_HOVER_BOT: Int = 0xFF1B2638.toInt()
    const val ROW_BG_FOCUS_TOP: Int = 0xFF2C415C.toInt(); const val ROW_BG_FOCUS_BOT: Int = 0xFF1E2E44.toInt()
    const val ROW_BG_PRESS_TOP: Int = 0xFF324E54.toInt(); const val ROW_BG_PRESS_BOT: Int = 0xFF223842.toInt()

    const val SETTINGS_BG_TOP: Int = 0xFF0D131D.toInt(); const val SETTINGS_BG_BOT: Int = 0xFF070A10.toInt()
    const val SETTINGS_BG_NIGHT_TOP: Int = 0xFF141110.toInt(); const val SETTINGS_BG_NIGHT_BOT: Int = 0xFF090807.toInt()
    const val SETTINGS_CARD_TOP: Int = 0xF2141D2B.toInt(); const val SETTINGS_CARD_BOT: Int = 0xF50B1018.toInt()
    const val SETTINGS_CARD_NIGHT_TOP: Int = 0xF21C1714.toInt(); const val SETTINGS_CARD_NIGHT_BOT: Int = 0xF50F0C0A.toInt()
    const val SETTINGS_CARD_RIM: Int = RIM_SPECULAR_TOP; const val SETTINGS_CARD_RIM_NIGHT: Int = 0x44F2C57C
    const val SETTINGS_DPAD_FOOTER_TEXT: String = "◀/▶ изменить · OK выбрать · Назад — выход"

    fun settingsBackdropColors(nightActive: Boolean): IntArray = if (nightActive) intArrayOf(SETTINGS_BG_NIGHT_TOP, SETTINGS_BG_NIGHT_BOT) else intArrayOf(SETTINGS_BG_TOP, SETTINGS_BG_BOT)
    fun settingsDiagnosticsCardColors(nightActive: Boolean): IntArray = if (nightActive) intArrayOf(SETTINGS_CARD_NIGHT_TOP, SETTINGS_CARD_NIGHT_BOT) else intArrayOf(SETTINGS_CARD_TOP, SETTINGS_CARD_BOT)
    fun settingsCardRimColor(nightActive: Boolean): Int = if (nightActive) SETTINGS_CARD_RIM_NIGHT else SETTINGS_CARD_RIM
    @JvmOverloads fun maxSettingsColumnWidthPx(safeW: Int, u: Float = 1f): Int {
        val safeU = if (u.isFinite() && u > 0f) u else 0.5f
        return minOf(safeW.coerceAtLeast(0), (1480.0 * safeU.toDouble()).toLong().coerceIn(1L, Int.MAX_VALUE.toLong()).toInt())
    }

    const val FOCUS_ANIM_MS: Float = 165f; const val FOCUS_SCALE_MAX: Float = 1.13f
    const val DOCK_FOCUS_LIFT_U: Float = 5f; const val GRID_FOCUS_LIFT_U: Float = 4f
    const val FOCUS_KEYLINE_EXPAND_U: Float = 1.0f; const val FOCUS_KEYLINE_STROKE_U: Float = 2.2f
    const val FOCUS_RING_EXPAND_U: Float = 3.6f; const val FOCUS_RING_STROKE_U: Float = 3.4f
    const val FOCUS_OUTER_HALO_PAD_U: Float = 14.5f; const val FOCUS_RING_OUTER_PAD_U: Float = 5.3f
    const val DOCK_SCROLL_SNAP_EPS: Float = 0.002f

    // Pure Geometry Value Types
    data class RectSpec(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = (right - left).coerceAtLeast(0f); val height: Float get() = (bottom - top).coerceAtLeast(0f)
        val centerX: Float get() = (left + right) * 0.5f; val centerY: Float get() = (top + bottom) * 0.5f
        val isEmpty: Boolean get() = right <= left || bottom <= top
        fun contains(x: Float, y: Float): Boolean = x.isFinite() && y.isFinite() && !isEmpty && x >= left && x <= right && y >= top && y <= bottom
        fun intersects(other: RectSpec): Boolean = !isEmpty && !other.isEmpty && left < other.right && right > other.left && top < other.bottom && bottom > other.top
        fun containedIn(outer: RectSpec, eps: Float = 0.5f): Boolean = !isEmpty && !outer.isEmpty && left >= outer.left - eps && top >= outer.top - eps && right <= outer.right + eps && bottom <= outer.bottom + eps
        companion object { val EMPTY = RectSpec(0f, 0f, 0f, 0f) }
    }
    class DockLayoutSpec(
        val rect: RectSpec, val totalItems: Int, val maxVisible: Int, val halfSpan: Float, val iconSize: Float, val halfIcon: Float,
        val gap: Float, val step: Float, val padY: Float, val scrollPadX: Float, val tileTop: Float, val chevronZone: Float, val u: Float, val safeTop: Float = 0f
    ) {
        fun canScrollLeft(scroll: Float): Boolean = scroll.isFinite() && totalItems > maxVisible && scroll > halfSpan + 0.15f
        fun canScrollRight(scroll: Float): Boolean = scroll.isFinite() && totalItems > maxVisible && scroll < (totalItems - 1) - halfSpan - 0.15f
    }
    class GridLayoutSpec(
        val panelRect: RectSpec, val padX: Float, val gridLeft: Float, val gridRight: Float, val gridTop: Float, val gridBottom: Float,
        val cellW: Float, val cellH: Float, val iconSize: Float, val headerBaselineY: Float, val dividerY: Float, val dotY: Float, val dotGap: Float, val u: Float
    ) {
        fun dotsStartX(pages: Int): Float = panelRect.centerX - (pages.coerceAtLeast(1) - 1) * dotGap * 0.5f
    }
    class TopBarLayoutSpec(val clockRect: RectSpec, val clockBaselineY: Float, val dateBaselineY: Float, val btnH: Float, val top: Float, val gap: Float, val actionRects: List<RectSpec>, val u: Float)
    class NowPlayingLayoutSpec(val cardRect: RectSpec, val openRect: RectSpec, val playRect: RectSpec, val nextRect: RectSpec, val u: Float)
    class AmbientSafeSpec(
        val corner: Int, val rightAligned: Boolean, val topAnchored: Boolean, val u: Float, val anchorX: Float, val anchorY: Float,
        val analogRadius: Float, val analogCx: Float, val analogCy: Float, val dateY: Float, val subY: Float, val nowPlayingY: Float,
        val maxTextWidth: Float, val clusterRect: RectSpec, val scrimRect: RectSpec
    )
    data class AnalogHandAngles(val hourDeg: Float, val minuteDeg: Float)
    class ClockScrimSpec(val width: Float, val height: Float, val cx: Float, val cy: Float, val rx: Float, val ry: Float)

    fun computeClockScrimSpec(w: Int, h: Int): ClockScrimSpec {
        val sw = w.coerceAtLeast(0); val sh = h.coerceAtLeast(0); val u = scaleUnit(sh)
        val sx = safeMarginX(sw, u); val sy = safeMarginY(sh, u)
        val scrimW = sx + 560f * u; val scrimH = sy + 235f * u
        val cx = sx + 175f * u; val cy = sy + 80f * u
        return ClockScrimSpec(scrimW, scrimH, cx, cy, (scrimW - cx).coerceAtLeast(1f), (scrimH - cy).coerceAtLeast(1f))
    }

    fun clockScrimArgbAt(spec: ClockScrimSpec, x: Float, y: Float): Int {
        if (!x.isFinite() || !y.isFinite() || x < 0f || y < 0f || x > spec.width || y > spec.height) return 0
        val dx = (x - spec.cx) / spec.rx; val dy = (y - spec.cy) / spec.ry
        val d = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceIn(0f, 1f)
        val aPeak = (CLOCK_SCRIM_PEAK ushr 24) and 0xFF
        val aMid = (CLOCK_SCRIM_MID ushr 24) and 0xFF
        val a = if (d <= CLOCK_SCRIM_STOP_MID) {
            (aPeak + (aMid - aPeak) * (d / CLOCK_SCRIM_STOP_MID)).roundToInt()
        } else {
            (aMid * (1f - (d - CLOCK_SCRIM_STOP_MID) / (1f - CLOCK_SCRIM_STOP_MID))).roundToInt()
        }.coerceIn(0, 255)
        return (a shl 24) or (CLOCK_SCRIM_PEAK and 0x00FFFFFF)
    }

    // WCAG 2.2 Contrast Engine
    fun srgbToLinear(c: Int): Double { val cs = c.coerceIn(0, 255) / 255.0; return if (cs <= 0.04045) cs / 12.92 else ((cs + 0.055) / 1.055).pow(2.4) }
    fun relativeLuminance(argb: Int): Double = 0.2126 * srgbToLinear((argb ushr 16) and 0xFF) + 0.7152 * srgbToLinear((argb ushr 8) and 0xFF) + 0.0722 * srgbToLinear(argb and 0xFF)

    fun compositeOver(fgArgb: Int, bgArgb: Int): Int {
        val fa = ((fgArgb ushr 24) and 0xFF) / 255.0; val ba = ((bgArgb ushr 24) and 0xFF) / 255.0; val outA = fa + ba * (1.0 - fa)
        if (outA <= 1e-6) return 0
        val r = ((((fgArgb ushr 16) and 0xFF) * fa + ((bgArgb ushr 16) and 0xFF) * ba * (1.0 - fa)) / outA).roundToInt().coerceIn(0, 255)
        val g = ((((fgArgb ushr 8) and 0xFF) * fa + ((bgArgb ushr 8) and 0xFF) * ba * (1.0 - fa)) / outA).roundToInt().coerceIn(0, 255)
        val b = (((fgArgb and 0xFF) * fa + (bgArgb and 0xFF) * ba * (1.0 - fa)) / outA).roundToInt().coerceIn(0, 255)
        return ((outA * 255.0).roundToInt().coerceIn(0, 255) shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun contrastRatio(fgArgb: Int, bgArgb: Int): Double {
        val opaqueBg = bgArgb or 0xFF000000.toInt()
        val effFg = if (((fgArgb ushr 24) and 0xFF) < 0xFF) compositeOver(fgArgb, opaqueBg) else fgArgb
        val l1 = relativeLuminance(effFg); val l2 = relativeLuminance(opaqueBg)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    // SMPTE 5% Overscan Safe-Area
    fun scaleUnit(h: Int): Float = (h.coerceAtLeast(1) / 1080f).coerceAtLeast(0.5f)
    fun safeMarginX(w: Int, u: Float): Float = if (w <= 0) 0f else max(w * 0.05f, 64f * (if (u.isFinite() && u > 0f) u else 0.5f)).coerceAtMost(w * 0.45f)
    fun safeMarginY(h: Int, u: Float = scaleUnit(h)): Float = if (h <= 0) 0f else max(h * 0.05f, 36f * (if (u.isFinite() && u > 0f) u else 0.5f)).coerceAtMost(h * 0.45f)
    fun safeRect(w: Int, h: Int): RectSpec {
        if (w <= 0 || h <= 0) return RectSpec.EMPTY
        val u = scaleUnit(h); val sx = safeMarginX(w, u); val sy = safeMarginY(h, u)
        return safeBox(sx, sy, w - sx, h - sy)
    }

    // Dock Layout & Hit-Test
    fun maxDockVisible(w: Int, h: Int): Int {
        if (w <= 0 || h <= 0) return 1
        val u = scaleUnit(h); val avail = max(0f, w - 2f * safeMarginX(w, u) - 136f * u)
        return floor(((avail + 34f * u) / (162f * u)).toDouble()).toInt().coerceIn(1, 9)
    }

    fun computeDockLayout(w: Int, h: Int, appCount: Int): DockLayoutSpec {
        val sw = w.coerceAtLeast(0); val sh = h.coerceAtLeast(0)
        val u = scaleUnit(sh)
        val sx = safeMarginX(sw, u); val sy = safeMarginY(sh, u)
        val n = appCount.coerceIn(0, Int.MAX_VALUE - 1) + 1
        val iconSize = 128f * u; val gap = 34f * u; val step = 162f * u
        val padX = 46f * u; val padY = 28f * u; val scrollPadX = 68f * u
        val maxVis = maxDockVisible(sw, sh)
        val maxSafeW = max(0f, sw - 2f * sx); val maxSafeH = max(0f, sh - 2f * sy)
        val rawDockW = if (n <= maxVis) n * iconSize + (n - 1) * gap + padX * 2f
        else maxVis * iconSize + (maxVis - 1) * gap + scrollPadX * 2f
        val dockW = min(maxSafeW, rawDockW)
        val dockH = min(maxSafeH, iconSize + padY * 2f)
        val dockX = (sw - dockW) * 0.5f
        val dockY = max(sy, sh - dockH - sy)
        val effPadY = ((dockH - iconSize) * 0.5f).coerceAtLeast(0f)
        return DockLayoutSpec(
            safeBox(dockX, dockY, dockX + dockW, dockY + dockH), n, maxVis, (maxVis - 1) * 0.5f,
            iconSize, iconSize * 0.5f, gap, step, effPadY, scrollPadX, dockY + effPadY, 48f * u, u, sy
        )
    }

    fun dockTileCenterX(layout: DockLayoutSpec, idx: Int, scroll: Float): Float =
        if (!scroll.isFinite()) layout.rect.centerX else layout.rect.centerX + (idx - scroll) * layout.step

    fun dockEdgeFade(layout: DockLayoutSpec, cx: Float): Float {
        if (!cx.isFinite() || layout.rect.isEmpty) return 0f
        if (layout.totalItems <= layout.maxVisible) return 1f
        val u = layout.u
        val clipLeft = layout.rect.left + 28f * u; val fadeLeftEnd = layout.rect.left + layout.scrollPadX
        val clipRight = layout.rect.right - 28f * u; val fadeRightStart = layout.rect.right - layout.scrollPadX
        val span = (layout.scrollPadX - 28f * u).coerceAtLeast(1f)
        val tileLeft = cx - layout.halfIcon; val tileRight = cx + layout.halfIcon
        return when {
            tileLeft < fadeLeftEnd -> ((tileLeft - clipLeft) / span).coerceIn(0f, 1f)
            tileRight > fadeRightStart -> ((clipRight - tileRight) / span).coerceIn(0f, 1f)
            else -> 1f
        }
    }

    fun dockFocusHaloRect(layout: DockLayoutSpec, idx: Int, scroll: Float, focusProgress: Float): RectSpec {
        val p = if (focusProgress.isFinite()) focusProgress.coerceIn(0f, 1f) else 0f
        val cx = dockTileCenterX(layout, idx, scroll)
        val cy = layout.tileTop + layout.halfIcon + focusLiftPx(p, layout.u, isDock = true)
        val halfDraw = layout.halfIcon * (1f + (FOCUS_SCALE_MAX - 1f) * p)
        val pad = FOCUS_OUTER_HALO_PAD_U * layout.u
        return safeBox(cx - halfDraw - pad, cy - halfDraw - pad, cx + halfDraw + pad, cy + halfDraw + pad)
    }

    fun dockTitlePillRect(layout: DockLayoutSpec, pillW: Float, anchorX: Float = layout.rect.centerX): RectSpec {
        val availW = layout.rect.width
        if (layout.rect.isEmpty || availW <= 0f || !pillW.isFinite()) return RectSpec.EMPTY
        val u = layout.u; val pillH = 44f * u
        val bottom = layout.rect.top - 16f * u; val top = bottom - pillH
        if (top < layout.safeTop.coerceAtLeast(0f)) return RectSpec.EMPTY
        val safeW = pillW.coerceIn(min(pillH, availW), availW)
        val cx = if (anchorX.isFinite()) anchorX else layout.rect.centerX
        val left = (cx - safeW * 0.5f).coerceIn(layout.rect.left, max(layout.rect.left, layout.rect.right - safeW))
        return safeBox(left, top, left + safeW, bottom)
    }

    fun dockHintPillRect(layout: DockLayoutSpec, hintW: Float, titlePill: RectSpec): RectSpec {
        if (titlePill.isEmpty || !hintW.isFinite()) return RectSpec.EMPTY
        val u = layout.u; val h = 34f * u; val w = hintW.coerceAtLeast(0f)
        val right = layout.rect.right - 12f * u; val left = right - w
        if (w <= 0f || left < titlePill.right + 18f * u) return RectSpec.EMPTY
        return safeBox(left, titlePill.centerY - h * 0.5f, right, titlePill.centerY + h * 0.5f)
    }

    /** Returns -2 = left chevron, -3 = right chevron, 0..totalItems-1 = tile index, -1 = none. */
    fun hitTestDock(layout: DockLayoutSpec, scroll: Float, x: Float, y: Float): Int {
        if (!x.isFinite() || !y.isFinite() || !scroll.isFinite() || layout.step <= 0f || !layout.rect.contains(x, y)) return -1
        if (x < layout.rect.left + layout.chevronZone && layout.canScrollLeft(scroll)) return -2
        if (x > layout.rect.right - layout.chevronZone && layout.canScrollRight(scroll)) return -3
        val rawIdx = (x - layout.rect.centerX) / layout.step + scroll
        if (!rawIdx.isFinite()) return -1
        val idx = rawIdx.roundToInt()
        if (idx !in 0 until layout.totalItems) return -1
        val cx = dockTileCenterX(layout, idx, scroll)
        val inTile = abs(x - cx) <= layout.halfIcon * 1.13f &&
            y >= layout.tileTop - 14f * layout.u && y <= layout.tileTop + layout.iconSize + 8f * layout.u
        return if (dockEdgeFade(layout, cx) > 0.25f && inTile) idx else -1
    }

    // Grid Layout & Hit-Test
    fun computeGridLayout(w: Int, h: Int): GridLayoutSpec {
        val sw = w.coerceAtLeast(0); val sh = h.coerceAtLeast(0); val u = scaleUnit(sh)
        val sx = safeMarginX(sw, u); val sy = safeMarginY(sh, u)
        val panelRect = safeBox(sx, sy + 162f * u, sw - sx, sh - sy)
        val padX = min(44f * u, panelRect.width * 0.1f)
        val gridLeft = panelRect.left + padX; val gridRight = max(gridLeft, panelRect.right - padX)
        val gridTop = min(panelRect.bottom, panelRect.top + 82f * u); val gridBottom = max(gridTop, panelRect.bottom - 44f * u)
        val cellW = (gridRight - gridLeft) / HomeNavigation.GRID_COLS
        val cellH = (gridBottom - gridTop) / HomeNavigation.GRID_ROWS
        val iconSize = min(min(cellW * 0.42f, 102f * u), max(0f, cellH * 0.52f))
        return GridLayoutSpec(
            panelRect, padX, gridLeft, gridRight, gridTop, gridBottom, cellW, cellH, iconSize,
            panelRect.top + 48f * u, panelRect.top + 68f * u, panelRect.bottom - 20f * u, 24f * u, u
        )
    }

    fun gridCellRect(layout: GridLayoutSpec, localIdx: Int): RectSpec {
        if (localIdx !in 0 until HomeNavigation.GRID_PER_PAGE || layout.cellW <= 0f || layout.cellH <= 0f) return RectSpec.EMPTY
        val left = layout.gridLeft + (localIdx % HomeNavigation.GRID_COLS) * layout.cellW
        val top = layout.gridTop + (localIdx / HomeNavigation.GRID_COLS) * layout.cellH
        return safeBox(left, top, left + layout.cellW, top + layout.cellH)
    }

    fun gridTileCenterX(layout: GridLayoutSpec, localIdx: Int): Float = layout.gridLeft + layout.cellW * ((localIdx % HomeNavigation.GRID_COLS) + 0.5f)
    fun gridTileCenterY(layout: GridLayoutSpec, localIdx: Int): Float = layout.gridTop + layout.cellH * ((localIdx / HomeNavigation.GRID_COLS) + 0.5f) - 18f * layout.u
    fun gridDotCenterX(layout: GridLayoutSpec, pages: Int, page: Int): Float = layout.dotsStartX(pages) + page * layout.dotGap

    fun gridFocusHaloRect(layout: GridLayoutSpec, localIdx: Int, focusProgress: Float): RectSpec {
        val p = if (focusProgress.isFinite()) focusProgress.coerceIn(0f, 1f) else 0f
        val cx = gridTileCenterX(layout, localIdx); val cy = gridTileCenterY(layout, localIdx) + focusLiftPx(p, layout.u, isDock = false)
        val halfDraw = layout.iconSize * (1f + (FOCUS_SCALE_MAX - 1f) * p) * 0.5f; val pad = FOCUS_OUTER_HALO_PAD_U * layout.u
        return safeBox(cx - halfDraw - pad, cy - halfDraw - pad, cx + halfDraw + pad, cy + halfDraw + pad)
    }

    fun gridLabelBaselineY(layout: GridLayoutSpec, localIdx: Int, focusProgress: Float): Float {
        val p = if (focusProgress.isFinite()) focusProgress.coerceIn(0f, 1f) else 0f
        return gridTileCenterY(layout, localIdx) + layout.iconSize * 0.5f + 46f * layout.u + 4f * layout.u * p
    }

    fun hitTestGridCell(layout: GridLayoutSpec, page: Int, appCount: Int, x: Float, y: Float): Int {
        if (!x.isFinite() || !y.isFinite() || appCount <= 0 || page < 0 || layout.cellW <= 0f || layout.cellH <= 0f) return -1
        if (x < layout.gridLeft || x >= layout.gridRight || y < layout.gridTop || y >= layout.gridBottom) return -1
        val col = floor(((x - layout.gridLeft) / layout.cellW).toDouble()).toInt()
        val row = floor(((y - layout.gridTop) / layout.cellH).toDouble()).toInt()
        if (col !in 0 until HomeNavigation.GRID_COLS || row !in 0 until HomeNavigation.GRID_ROWS) return -1
        val idxLong = page.toLong() * HomeNavigation.GRID_PER_PAGE.toLong() + row * HomeNavigation.GRID_COLS + col
        return if (idxLong in 0L until appCount.toLong()) idxLong.toInt() else -1
    }

    fun hitTestGridDot(layout: GridLayoutSpec, appCount: Int, x: Float, y: Float): Int {
        if (!x.isFinite() || !y.isFinite() || layout.dotGap <= 0f || layout.panelRect.isEmpty) return -1
        val pages = HomeNavigation.gridPageCount(appCount)
        if (pages <= 1 || y < layout.gridBottom || y > layout.panelRect.bottom) return -1
        val startX = layout.dotsStartX(pages)
        val raw = (x - startX) / layout.dotGap
        if (!raw.isFinite()) return -1
        val p = raw.roundToInt()
        return if (p in 0 until pages && abs(x - (startX + p * layout.dotGap)) <= layout.dotGap * 0.65f) p else -1
    }

    // TopBar, Tooltip, NowPlaying & CountdownBanner
    fun computeTopBarLayout(
        w: Int, h: Int, actionWidths: List<Float>, showClock: Boolean = true, clockRightX: Float = 0f
    ): TopBarLayoutSpec {
        val sw = w.coerceAtLeast(0); val sh = h.coerceAtLeast(0); val u = scaleUnit(sh)
        val sx = safeMarginX(sw, u); val sy = safeMarginY(sh, u)
        val btnH = 54f * u; val gap = 12f * u; val rightEdge = max(sx, sw - sx)
        val clockW = if (showClock) min(360f * u, max(0f, (sw - 2f * sx) * 0.55f)) else 0f
        val clockRect = if (showClock) safeBox(sx, sy, sx + clockW, min(sh - sy, sy + 142f * u)) else RectSpec.EMPTY
        val safeClockR = if (clockRightX.isFinite() && clockRightX > sx) min(rightEdge, clockRightX) else sx
        val minLeft = if (showClock && !clockRect.isEmpty) min(rightEdge, max(clockRect.right, safeClockR) + 14f * u) else sx
        val availW = max(0f, rightEdge - minLeft); val maxBtnCap = max(availW, btnH)
        val n = actionWidths.size; val rawW = FloatArray(n); var sumW = 0.0
        for (i in 0 until n) {
            val wi = actionWidths[i]
            rawW[i] = if (wi.isFinite()) wi.coerceIn(btnH, maxBtnCap) else btnH
            sumW += rawW[i].toDouble()
        }
        val totalNeed = sumW + gap.toDouble() * (n - 1).coerceAtLeast(0)
        val scaleD = if (availW <= 0f || totalNeed <= 0.0) 0.0 else if (totalNeed > availW.toDouble()) availW.toDouble() / totalNeed else 1.0
        val effGap = (gap.toDouble() * scaleD).toFloat()
        val maxBtnH = (sh - sy).coerceAtLeast(0f)
        val effH = min(maxBtnH, (btnH.toDouble() * scaleD).toFloat())
        val btnBottom = sy + effH
        val rects = arrayOfNulls<RectSpec>(n); var cursorRight = rightEdge
        for (i in n - 1 downTo 0) {
            if (scaleD <= 0.0 || effH <= 0f) { rects[i] = RectSpec.EMPTY; continue }
            val scaledW = (rawW[i].toDouble() * scaleD).toFloat()
            val itemW = if (abs(rawW[i] - btnH) <= 1e-3f) min(scaledW, effH) else scaledW
            val left = max(minLeft, cursorRight - itemW)
            rects[i] = safeBox(left, sy, cursorRight, btnBottom)
            cursorRight = max(minLeft, left - effGap)
        }
        return TopBarLayoutSpec(clockRect, sy + 90f * u, sy + 132f * u, btnH, sy, effGap, rects.map { it ?: RectSpec.EMPTY }, u)
    }

    fun computeTopTooltipRect(w: Int, h: Int, anchorRect: RectSpec, tooltipW: Float, clockRightX: Float): RectSpec {
        if (w <= 0 || h <= 0 || anchorRect.isEmpty) return RectSpec.EMPTY
        val u = scaleUnit(h); val sx = safeMarginX(w, u); val sy = safeMarginY(h, u)
        val minLeft = if (clockRightX.isFinite() && clockRightX > sx) max(sx, clockRightX + 16f * u) else sx
        val maxAvailW = (w - sx - minLeft).coerceAtLeast(0f)
        if (maxAvailW <= 0f) return RectSpec.EMPTY
        val safeTipW = (if (tooltipW.isFinite()) tooltipW else 0f).coerceIn(0f, maxAvailW)
        if (safeTipW <= 0f) return RectSpec.EMPTY
        val left = (anchorRect.centerX - safeTipW * 0.5f).coerceIn(minLeft, max(minLeft, w - sx - safeTipW))
        val top = (anchorRect.bottom + 14f * u).coerceAtLeast(sy)
        return safeBox(left, top, left + safeTipW, min(h - sy, top + 34f * u))
    }

    fun computeNowPlayingLayout(w: Int, h: Int): NowPlayingLayoutSpec {
        val sw = w.coerceAtLeast(0); val sh = h.coerceAtLeast(0); val u = scaleUnit(sh)
        if (sw <= 0 || sh <= 0) return NowPlayingLayoutSpec(RectSpec.EMPTY, RectSpec.EMPTY, RectSpec.EMPTY, RectSpec.EMPTY, u)
        val sx = safeMarginX(sw, u); val sy = safeMarginY(sh, u)
        val cardW = min(500f * u, max(0f, sw - 2f * sx)); val top = sy + 162f * u
        val cardRect = safeBox(sx, top, sx + cardW, min(sh - sy, top + 76f * u))
        if (cardRect.isEmpty) return NowPlayingLayoutSpec(RectSpec.EMPTY, RectSpec.EMPTY, RectSpec.EMPTY, RectSpec.EMPTY, u)
        val btnSz = min(44f * u, min(max(0f, (cardW - 36f * u) * 0.35f), cardRect.height))
        val btnTop = cardRect.top + (cardRect.height - btnSz) * 0.5f
        val nextLeft = max(sx, cardRect.right - 16f * u - btnSz); val playLeft = max(sx, nextLeft - 10f * u - btnSz)
        return NowPlayingLayoutSpec(
            cardRect, safeBox(sx, cardRect.top, max(sx, playLeft - 8f * u), cardRect.bottom),
            safeBox(playLeft, btnTop, playLeft + btnSz, btnTop + btnSz), safeBox(nextLeft, btnTop, nextLeft + btnSz, btnTop + btnSz), u
        )
    }

    fun computeCountdownBannerRect(
        w: Int, h: Int, mode: HomeMode, textW: Float, clockRightX: Float, @Suppress("UNUSED_PARAMETER") hasNowPlaying: Boolean
    ): RectSpec {
        if (w <= 0 || h <= 0) return RectSpec.EMPTY
        val u = scaleUnit(h); val sx = safeMarginX(w, u); val sy = safeMarginY(h, u)
        val safeTextW = if (textW.isFinite() && textW > 0f) textW else 0f
        return if (mode == HomeMode.DOCK) {
            val maxSafeW = max(0f, w - 2f * sx)
            val bw = (safeTextW + 56f * u).coerceIn(min(360f * u, maxSafeW), maxSafeW)
            val top = sy + 262f * u; val left = (w - bw) * 0.5f
            safeBox(left, top, left + bw, min(h - sy, top + 52f * u))
        } else {
            val slotLeft = if (clockRightX.isFinite() && clockRightX > sx) min(w - sx, clockRightX + 20f * u) else sx
            val slotRight = max(slotLeft, w - sx); val availW = max(0f, slotRight - slotLeft)
            val bw = (safeTextW + 48f * u).coerceIn(min(300f * u, availW), availW)
            val top = sy + 108f * u
            val left = ((w - bw) * 0.5f).coerceIn(slotLeft, max(slotLeft, slotRight - bw))
            safeBox(left, top, left + bw, min(h - sy, top + 46f * u))
        }
    }

    // Ambient Safe-Area & Horology
    fun computeSafeAmbientLayout(w: Int, h: Int, tickCount: Int, style: AmbientClockStyle): AmbientSafeSpec {
        val sw = w.coerceAtLeast(0); val sh = h.coerceAtLeast(0)
        if (sw <= 0 || sh <= 0) {
            return AmbientSafeSpec(0, false, false, 0.5f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, RectSpec.EMPTY, RectSpec.EMPTY)
        }
        val raw = AmbientClockLayout.compute(sw.toFloat(), sh.toFloat(), tickCount, style)
        val u = raw.u; val safe = safeRect(sw, sh)
        // Smoothly scale raw drift so consecutive ticks never plateau at safe-area boundaries
        val driftX = (raw.anchorX - (if (raw.rightAligned) sw - 96f * u else 96f * u)) * (20f / 24f)
        val driftY = (raw.anchorY - (if (raw.topAnchored) 232f * u else sh - 220f * u)) * (16f / 18f)
        val scrimPadX = min(14f * u, safe.width * 0.1f); val scrimPadY = min(10f * u, safe.height * 0.1f)
        val topExt = when (style) {
            AmbientClockStyle.THIN -> 124f * u; AmbientClockStyle.CINEMA -> 120f * u
            AmbientClockStyle.MINIMAL -> 82f * u; AmbientClockStyle.ANALOG -> 166f * u
        }
        val botExt = when (style) {
            AmbientClockStyle.THIN -> 134f * u; AmbientClockStyle.CINEMA -> 140f * u
            AmbientClockStyle.MINIMAL -> 120f * u; AmbientClockStyle.ANALOG -> 124f * u
        }
        val axLo = min(safe.left + scrimPadX, safe.right); val axHi = max(axLo, safe.right - scrimPadX)
        val anchorX = (if (raw.rightAligned) safe.right - scrimPadX - 20f * u + driftX else safe.left + scrimPadX + 20f * u + driftX).coerceIn(axLo, axHi)
        val minAy = safe.top + scrimPadY + topExt; val maxAy = max(minAy, safe.bottom - scrimPadY - botExt)
        val rawAy = if (raw.topAnchored) safe.top + scrimPadY + topExt + 16f * u + driftY else safe.bottom - scrimPadY - botExt - 16f * u + driftY
        val anchorY = rawAy.coerceIn(minAy, maxAy)

        val radius = min(84f * u, min(safe.width * 0.22f, safe.height * 0.22f))
        val analogCx = if (raw.rightAligned) anchorX - radius else anchorX + radius
        val analogCy = anchorY - 76f * u
        val dateY = when (style) {
            AmbientClockStyle.THIN -> anchorY + 50f * u; AmbientClockStyle.CINEMA -> anchorY + 58f * u
            AmbientClockStyle.MINIMAL -> anchorY + 40f * u; AmbientClockStyle.ANALOG -> analogCy + radius + 38f * u
        }
        val subY = when (style) {
            AmbientClockStyle.THIN -> anchorY + 92f * u; AmbientClockStyle.CINEMA -> anchorY + 98f * u
            AmbientClockStyle.MINIMAL -> anchorY + 78f * u; AmbientClockStyle.ANALOG -> analogCy + radius + 74f * u
        }
        val availW = if (raw.rightAligned) max(0f, anchorX - safe.left - scrimPadX) else max(0f, safe.right - anchorX - scrimPadX)
        val maxTextW = min(availW, safe.width * 0.46f)
        val clusterW = max(maxTextW, radius * 2f)
        val cLeft = if (raw.rightAligned) max(safe.left + scrimPadX, anchorX - clusterW) else anchorX
        val cRight = if (raw.rightAligned) anchorX else min(safe.right - scrimPadX, anchorX + clusterW)
        val clusterRect = safeBox(cLeft, max(safe.top + scrimPadY, anchorY - topExt), cRight, min(safe.bottom - scrimPadY, anchorY + botExt))
        val scrimRect = if (clusterRect.isEmpty) RectSpec.EMPTY else safeBox(
            max(safe.left, clusterRect.left - scrimPadX), max(safe.top, clusterRect.top - scrimPadY),
            min(safe.right, clusterRect.right + scrimPadX), min(safe.bottom, clusterRect.bottom + scrimPadY)
        )
        return AmbientSafeSpec(
            raw.corner, raw.rightAligned, raw.topAnchored, u, anchorX, anchorY,
            radius, analogCx, analogCy, dateY, subY, subY + 34f * u, maxTextW, clusterRect, scrimRect
        )
    }

    fun computeCaptionRect(w: Int, h: Int, clockCorner: Int, textW: Float): RectSpec {
        if (w <= 0 || h <= 0) return RectSpec.EMPTY
        val u = min(h / 1080f, w / 1280f)
        if (u <= 0f) return RectSpec.EMPTY
        val safe = safeRect(w, h)
        val maxW = min(safe.width * 0.36f, w * 0.36f)
        val pillH = min(34f * u, safe.height)
        val safeTextW = if (textW.isFinite() && textW > 0f) textW else 0f
        val pillW = min(maxW, safeTextW + 28f * u).coerceAtLeast(min(pillH, maxW))
        val left = if (clockCorner != 3) safe.right - pillW else safe.left
        return safeBox(left, max(safe.top, safe.bottom - pillH), left + pillW, safe.bottom)
    }

    /** Zero-allocation HH:mm(:ss) + 12h AM/PM + Unicode-digit parser returning packed `(hour shl 8) or minute`. */
    fun parseHourMinute(time: String): Int {
        var s = 0; var e = time.length
        while (s < e && isUnicodeSpace(time[s])) s++
        while (e > s && isUnicodeSpace(time[e - 1])) e--
        val firstColon = time.indexOf(':', s)
        if (firstColon < 0 || firstColon >= e) return 0
        val amPm = stripTrailingAmPm(time, firstColon + 1, e)
        if (amPm == -1) return 0
        val numEnd = amPm ushr 2; val meridiem = amPm and 3 // 0=none, 1=AM, 2=PM
        val secondColon = time.indexOf(':', firstColon + 1).let { if (it in (firstColon + 1) until numEnd) it else -1 }
        if (secondColon >= 0 && time.indexOf(':', secondColon + 1) in (secondColon + 1) until numEnd) return 0
        val hParsed = parseStrictSignedSegment(time, s, firstColon)
        if (hParsed == Long.MIN_VALUE) return 0
        val mParsed = parseStrictSignedSegment(time, firstColon + 1, if (secondColon < 0) numEnd else secondColon)
        if (mParsed == Long.MIN_VALUE) return 0
        if (secondColon >= 0) {
            val sParsed = parseStrictSignedSegment(time, secondColon + 1, numEnd)
            if (sParsed == Long.MIN_VALUE || (meridiem != 0 && sParsed !in 0L..59L)) return 0
        }
        val rawH = hParsed.toInt(); val rawM = mParsed.toInt()
        if (meridiem != 0) {
            if (rawH !in 1..12 || rawM !in 0..59) return 0
            val h24 = (rawH % 12) + (if (meridiem == 2) 12 else 0)
            return (h24 shl 8) or rawM
        }
        return (floorModInt(rawH, 24) shl 8) or floorModInt(rawM, 60)
    }

    fun unpackHour(packed: Int): Int = (packed ushr 8) and 0xFF
    fun unpackMinute(packed: Int): Int = packed and 0xFF
    fun analogHourAngleDeg(hour: Int, minute: Int): Float = ((floorModInt(hour, 12) + floorModInt(minute, 60) / 60.0) * 30.0 - 90.0).toFloat()
    fun analogMinuteAngleDeg(minute: Int): Float = (floorModInt(minute, 60) * 6.0 - 90.0).toFloat()
    fun computeAnalogAngles(hour: Int, minute: Int): AnalogHandAngles = AnalogHandAngles(analogHourAngleDeg(hour, minute), analogMinuteAngleDeg(minute))

    // Animation Curves & Responsive Dialogs
    fun focusProgressAt(elapsedMs: Float): Float {
        if (!elapsedMs.isFinite() || elapsedMs <= 0f) return 0f
        if (elapsedMs >= FOCUS_ANIM_MS) return 1f
        val inv = 1f - elapsedMs / FOCUS_ANIM_MS
        return 1f - inv * inv * inv
    }

    fun focusScaleAt(elapsedMs: Float): Float = 1f + (FOCUS_SCALE_MAX - 1f) * focusProgressAt(elapsedMs)
    fun focusProgressFromScale(scale: Float): Float = if (!scale.isFinite()) 0f else ((scale - 1f) / (FOCUS_SCALE_MAX - 1f)).coerceIn(0f, 1f)

    fun focusLiftPx(progress: Float, u: Float, isDock: Boolean): Float {
        val p = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
        val safeU = if (u.isFinite() && u > 0f) u else 0.5f
        return -(if (isDock) DOCK_FOCUS_LIFT_U else GRID_FOCUS_LIFT_U) * safeU * p
    }

    fun stepDockScroll(current: Float, target: Float, dtMs: Float): Float {
        if (!target.isFinite()) return 0f
        if (!current.isFinite()) return target
        if (!dtMs.isFinite() || dtMs <= 0f) return current
        val diff = target.toDouble() - current.toDouble()
        if (abs(diff) <= DOCK_SCROLL_SNAP_EPS.toDouble()) return target
        val alpha = (1.0 - exp(-dtMs.coerceIn(1f, 50f).toDouble() * 0.016)).coerceIn(0.09, 0.55)
        val next = (current.toDouble() + diff * alpha).coerceIn(-Float.MAX_VALUE.toDouble(), Float.MAX_VALUE.toDouble()).toFloat()
        return if (!next.isFinite() || abs(target.toDouble() - next.toDouble()) <= DOCK_SCROLL_SNAP_EPS.toDouble()) target else next
    }

    fun clampDialogContentWidthPx(screenW: Int, desiredPx: Int, padHPx: Int): Int {
        if (screenW <= 0) return desiredPx.coerceAtLeast(0)
        val maxContentW = ((screenW.toDouble() * 0.82).toLong() - padHPx.coerceAtLeast(0).toLong() * 2L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        return desiredPx.coerceIn(1, maxContentW)
    }

    fun clampDialogMaxHeightPx(screenH: Int): Int = if (screenH <= 0) 0 else (screenH.toDouble() * 0.80).toLong().coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    private fun safeBox(l: Float, t: Float, r: Float, b: Float): RectSpec = if (!l.isFinite() || !t.isFinite() || !r.isFinite() || !b.isFinite() || r <= l || b <= t) RectSpec.EMPTY else RectSpec(l, t, r, b)
    private fun floorModInt(value: Int, modulus: Int): Int { val rem = value % modulus; return if (rem < 0) rem + modulus else rem }
    private fun isUnicodeSpace(c: Char): Boolean = c <= ' ' || c.isWhitespace() || c == '\u00A0' || c == '\u202F'

    private fun stripTrailingAmPm(s: String, start: Int, end: Int): Int {
        var j = end; if (j > start && s[j - 1] == '.') j--
        if (j - start >= 2 && (s[j - 1] == 'm' || s[j - 1] == 'M')) {
            var k = j - 1; if (k > start && s[k - 1] == '.') k--
            val ap = if (k > start) when (s[k - 1]) { 'a', 'A' -> 1; 'p', 'P' -> 2; else -> 0 } else 0
            if (ap != 0) {
                var numEnd = k - 1; while (numEnd > start && isUnicodeSpace(s[numEnd - 1])) numEnd--
                return (numEnd shl 2) or ap
            }
        }
        return end shl 2
    }

    private fun parseStrictSignedSegment(s: String, start: Int, end: Int): Long {
        var i = start; var j = end
        while (i < j && isUnicodeSpace(s[i])) i++
        while (j > i && isUnicodeSpace(s[j - 1])) j--
        if (i >= j) return Long.MIN_VALUE
        var neg = false
        when (s[i]) { '-' -> { neg = true; i++ }; '+' -> i++ }
        if (i >= j) return Long.MIN_VALUE
        var acc = 0L
        while (i < j) {
            val d = Character.digit(s[i], 10)
            if (d !in 0..9) return Long.MIN_VALUE
            acc = (acc * 10L + d).coerceAtMost(1_000_000L)
            i++
        }
        return if (neg) -acc else acc
    }
}
