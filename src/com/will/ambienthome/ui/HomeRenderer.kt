package com.will.ambienthome.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.HomeNavigation
import com.will.ambienthome.model.NowPlayingState
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.TopAction
import com.will.ambienthome.model.WeatherSnapshot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Reusable Home frame snapshot (allocated once in HomeCanvasView and mutated in-place before draw()).
 * Guarantees zero GC allocations per frame at 60fps on Mali-450.
 */
internal class HomeRenderFrame {
    var width: Int = 0
        private set
    var height: Int = 0
        private set
    var nav: HomeNavigation.NavState = HomeNavigation.NavState()
        private set
    var apps: List<AppEntry> = emptyList()
        private set
    var status: SystemStatus = SystemStatus()
        private set
    var showClock: Boolean = true
        private set
    var timeText: String = ""
        private set
    var dateText: String = ""
        private set
    var dockScroll: Float = 0f
        private set
    var focusScale: Float = 1f
        private set
    var chromeAlpha: Int = 255
        private set
    var showHint: Boolean = false
        private set
    var nightActive: Boolean = false
        private set
    var btConnected: Boolean = false
        private set
    var weather: WeatherSnapshot? = null
        private set
    var sleepTimer: SleepTimerState = SleepTimerState()
        private set
    var nowPlaying: NowPlayingState? = null
        private set
    var countdownBanner: String = ""
        private set

    internal fun updateCore(
        width: Int, height: Int, nav: HomeNavigation.NavState, apps: List<AppEntry>,
        status: SystemStatus, showClock: Boolean, timeText: String, dateText: String,
        dockScroll: Float, focusScale: Float, chromeAlpha: Int, showHint: Boolean
    ) {
        this.width = width; this.height = height; this.nav = nav; this.apps = apps
        this.status = status; this.showClock = showClock; this.timeText = timeText; this.dateText = dateText
        this.dockScroll = dockScroll; this.focusScale = focusScale; this.chromeAlpha = chromeAlpha; this.showHint = showHint
    }

    internal fun updateWidgets(
        nightActive: Boolean,
        btConnected: Boolean,
        weather: WeatherSnapshot?,
        sleepTimer: SleepTimerState,
        nowPlaying: NowPlayingState?,
        countdownBanner: String
    ) {
        this.nightActive = nightActive
        this.btConnected = btConnected
        this.weather = weather
        this.sleepTimer = sleepTimer
        this.nowPlaying = nowPlaying
        this.countdownBanner = countdownBanner
    }
}

/**
 * Home screen layout, rendering, and hit-testing engine backed by UiDesignSpec.
 * Features Obsidian Glass panels, 1-quad pre-baked focus halo with elevation shadow & dark inner keyline,
 * optical lift, 2-pass Grid Z-order with focused label clearance, and 0 per-frame allocations.
 */
internal class HomeRenderer {

    sealed class HitTarget {
        data class TopButton(val index: Int, val action: TopAction) : HitTarget()
        data class MediaControl(val button: Int) : HitTarget()
        data class DockChevron(val dir: Int) : HitTarget()
        data class AppTile(val index: Int) : HitTarget()
        data class GridPageDot(val page: Int) : HitTarget()
        object None : HitTarget()
    }

    private companion object {
        const val ALL_APPS_TITLE = "Все приложения"
        const val DOCK_HINT_TEXT = "Удерж. OK — меню"
        const val GRID_HINT_TEXT = "OK — открыть   ·   Удерж. OK — меню   ·   Назад — док"
        const val GRID_EMPTY_TEXT = "Все приложения скрыты  ·  откройте настройки лаунчера"
    }

    private val panelBmpPaint = Paint()
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tmpRect = RectF()
    private val tmpFm = Paint.FontMetrics()

    private val tfLight = Typeface.create("sans-serif-light", Typeface.NORMAL)
    private val tfMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val surfaceCache = HomeSurfaceCache(tfMedium)
    private val topBar = TopBarRenderer(surfaceCache, tfLight, tfMedium)
    private val widgets = HomeWidgetsRenderer(surfaceCache, tfLight, tfMedium)

    private var u: Float = 1f
    private var viewportH: Int = 1080
    private var cachedDockTitles: Array<String> = emptyArray()
    private var cachedDockPinned: BooleanArray = BooleanArray(0)
    private var cachedGridCountText: String = "0"
    private var cachedGridLabels: Array<String> = emptyArray()
    private var cachedGridHeaderW: Float = 0f
    private var cachedGridCountW: Float = 0f
    private var cachedGridHintW: Float = 0f
    private var cachedGridHintDraw: String = GRID_HINT_TEXT
    private var lastGridHintAvailW: Float = -1f
    private var lastGridHintU: Float = -1f

    private var cachedDockLayout: UiDesignSpec.DockLayoutSpec = UiDesignSpec.computeDockLayout(1920, 1080, 0)
    private var lastDockW: Int = -1
    private var lastDockH: Int = -1
    private var lastDockApps: Int = -1

    private var cachedGridLayout: UiDesignSpec.GridLayoutSpec = UiDesignSpec.computeGridLayout(1920, 1080)
    private var lastGridW: Int = -1
    private var lastGridH: Int = -1

    fun syncViewport(
        w: Int,
        h: Int,
        status: SystemStatus,
        weather: WeatherSnapshot?,
        btConnected: Boolean,
        sleepTimer: SleepTimerState,
        apps: List<AppEntry>,
        pinned: Set<String>
    ): Int {
        syncUnitForHeight(h)
        val topCount = syncTopMeta(status, weather, btConnected, sleepTimer)
        syncApps(apps, pinned, w)
        return topCount
    }

    fun syncTopMeta(
        status: SystemStatus,
        weather: WeatherSnapshot?,
        btConnected: Boolean,
        sleepTimer: SleepTimerState
    ): Int {
        topBar.syncLabels(u, status, weather, sleepTimer.badgeText)
        return topBar.syncVisibleActions(weather != null, btConnected, sleepTimer.active)
    }

    fun syncApps(apps: List<AppEntry>, pinned: Set<String>, viewWidth: Int) {
        val count = apps.size
        cachedGridCountText = count.toString()
        val maxDockTitleW = (viewWidth - 280f * u).coerceAtLeast(220f * u)
        textPaint.typeface = tfMedium
        textPaint.textSize = 24f * u
        cachedDockTitles = Array(count) { i ->
            UiVectorIcons.ellipsize(apps[i].label, textPaint, maxDockTitleW)
        }
        cachedDockPinned = BooleanArray(count) { i -> apps[i].packageName in pinned }

        val grid = getGridLayout(viewWidth, viewportH)
        val maxLabelW = (grid.cellW.coerceAtLeast(100f * u) - 22f * u).coerceAtLeast(56f * u)
        textPaint.typeface = tfMedium
        textPaint.textSize = 20f * u
        cachedGridLabels = Array(count) { i ->
            val e = apps[i]
            val raw = if (cachedDockPinned[i]) "★ ${e.label}" else e.label
            UiVectorIcons.ellipsize(raw, textPaint, maxLabelW)
        }
        textPaint.typeface = tfMedium
        textPaint.textSize = 25f * u
        cachedGridHeaderW = textPaint.measureText(ALL_APPS_TITLE)
        textPaint.textSize = 17f * u
        cachedGridCountW = textPaint.measureText(cachedGridCountText)
        textPaint.typeface = tfLight
        textPaint.textSize = 17.5f * u
        cachedGridHintW = textPaint.measureText(GRID_HINT_TEXT)
        lastGridHintAvailW = -1f
    }

    fun topActionAt(index: Int): TopAction = topBar.actionAt(index)

    fun maxDockVisible(viewWidth: Int, viewHeight: Int = viewportH): Int =
        UiDesignSpec.maxDockVisible(viewWidth, viewHeight.coerceAtLeast(1))

    fun draw(canvas: Canvas, frame: HomeRenderFrame) {
        if (frame.width <= 0 || frame.height <= 0) return
        syncUnitForHeight(frame.height)
        topBar.draw(canvas, frame, u)
        if (frame.nav.mode == HomeMode.DOCK) {
            drawDock(canvas, frame)
        } else {
            drawGrid(canvas, frame)
        }
        val clockRightX = topBar.clockRightBoundX(frame.width, frame.height, frame.showClock)
        widgets.draw(canvas, frame, u, clockRightX)
    }

    fun hitTest(x: Float, y: Float, frame: HomeRenderFrame): HitTarget {
        if (!x.isFinite() || !y.isFinite() || frame.width <= 0 || frame.height <= 0) return HitTarget.None
        syncUnitForHeight(frame.height)
        topBar.hitTest(x, y, frame, u)?.let { return it }
        widgets.hitTestMedia(x, y, frame)?.let { return it }
        return if (frame.nav.mode == HomeMode.DOCK) {
            val dock = getDockLayout(frame.width, frame.height, frame.apps.size)
            when (val code = UiDesignSpec.hitTestDock(dock, frame.dockScroll, x, y)) {
                -2 -> HitTarget.DockChevron(-1)
                -3 -> HitTarget.DockChevron(1)
                in 0 until dock.totalItems -> HitTarget.AppTile(code)
                else -> HitTarget.None
            }
        } else {
            val grid = getGridLayout(frame.width, frame.height)
            val cellIdx = UiDesignSpec.hitTestGridCell(grid, frame.nav.gridPage, frame.apps.size, x, y)
            if (cellIdx >= 0) return HitTarget.AppTile(cellIdx)
            val dotPage = UiDesignSpec.hitTestGridDot(grid, frame.apps.size, x, y)
            if (dotPage >= 0) HitTarget.GridPageDot(dotPage) else HitTarget.None
        }
    }

    internal fun release(panelsOnly: Boolean = false) {
        if (panelsOnly) surfaceCache.evictPanels(keepDock = false) else surfaceCache.release()
    }

    private fun syncUnitForHeight(h: Int) {
        val safeH = h.coerceAtLeast(1)
        if (safeH != viewportH) {
            viewportH = safeH
            u = UiDesignSpec.scaleUnit(safeH)
        }
    }

    private fun getDockLayout(w: Int, h: Int, appCount: Int): UiDesignSpec.DockLayoutSpec {
        if (lastDockW != w || lastDockH != h || lastDockApps != appCount) {
            cachedDockLayout = UiDesignSpec.computeDockLayout(w, h, appCount)
            lastDockW = w; lastDockH = h; lastDockApps = appCount
        }
        return cachedDockLayout
    }

    private fun getGridLayout(w: Int, h: Int): UiDesignSpec.GridLayoutSpec {
        if (lastGridW != w || lastGridH != h) {
            cachedGridLayout = UiDesignSpec.computeGridLayout(w, h)
            lastGridW = w; lastGridH = h
        }
        return cachedGridLayout
    }

    private fun drawDock(c: Canvas, frame: HomeRenderFrame) {
        val dock = getDockLayout(frame.width, frame.height, frame.apps.size)
        if (dock.rect.isEmpty) return
        val dockBg = surfaceCache.panel(true, dock.rect.width.roundToInt(), dock.rect.height.roundToInt(), u)
        drawAlphaBitmap(c, dockBg, dock.rect.left, dock.rect.top, frame.chromeAlpha)
        drawDockTiles(c, frame, dock)
        drawDockChevrons(c, dock, frame.dockScroll, frame.chromeAlpha)
        drawDockTitlePill(c, dock, frame)
    }

    private fun drawDockTiles(c: Canvas, frame: HomeRenderFrame, dock: UiDesignSpec.DockLayoutSpec) {
        val p = UiDesignSpec.focusProgressFromScale(frame.focusScale)
        val peakSizePx = (dock.iconSize * UiDesignSpec.FOCUS_SCALE_MAX).roundToInt().coerceAtLeast(8)
        for (pass in 0..1) {
            for (i in 0 until dock.totalItems) {
                val isFocused = frame.nav.row == HomeNavigation.ROW_CONTENT && i == frame.nav.focusIndex
                if ((pass == 0 && isFocused) || (pass == 1 && !isFocused)) continue
                val cx = UiDesignSpec.dockTileCenterX(dock, i, frame.dockScroll)
                val edgeFade = UiDesignSpec.dockEdgeFade(dock, cx)
                if (edgeFade <= 0.02f) continue

                val itemAlpha = (frame.chromeAlpha * edgeFade).roundToInt().coerceIn(0, 255)
                val edgeScale = 0.88f + 0.12f * edgeFade
                val isApp = i < frame.apps.size
                val bmp = if (isApp) frame.apps[i].tileBitmap else surfaceCache.allAppsTile(isFocused)
                val accentRgb = if (isApp) frame.apps[i].accentColor else AppEntry.DEFAULT_ACCENT
                val liftY = if (isFocused) UiDesignSpec.focusLiftPx(p, u, isDock = true) else 0f
                drawTileSurface(
                    c, bmp, cx - dock.halfIcon, dock.tileTop + liftY,
                    dock.iconSize, peakSizePx, isFocused, frame.focusScale, edgeScale, accentRgb, itemAlpha
                )
            }
        }
    }

    private fun drawDockChevrons(c: Canvas, dock: UiDesignSpec.DockLayoutSpec, scroll: Float, alpha: Int) {
        val cy = dock.rect.centerY
        if (dock.canScrollLeft(scroll)) {
            val badge = surfaceCache.chevronBadge(isRight = false, u = u)
            drawAlphaBitmap(c, badge, dock.rect.left + 26f * u - badge.width * 0.5f, cy - badge.height * 0.5f, alpha)
        }
        if (dock.canScrollRight(scroll)) {
            val badge = surfaceCache.chevronBadge(isRight = true, u = u)
            drawAlphaBitmap(c, badge, dock.rect.right - 26f * u - badge.width * 0.5f, cy - badge.height * 0.5f, alpha)
        }
    }

    private fun drawDockTitlePill(c: Canvas, dock: UiDesignSpec.DockLayoutSpec, frame: HomeRenderFrame) {
        val nav = frame.nav
        if (nav.row != HomeNavigation.ROW_CONTENT) return
        val idx = nav.focusIndex
        val isApp = idx in frame.apps.indices && idx in cachedDockTitles.indices
        val title = if (isApp) cachedDockTitles[idx] else ALL_APPS_TITLE
        val accentRgb = if (isApp) frame.apps[idx].accentColor else AppEntry.DEFAULT_ACCENT
        val isPinned = isApp && idx in cachedDockPinned.indices && cachedDockPinned[idx]
        val pillH = (44f * u).roundToInt().coerceAtLeast(1)
        val pillBmp = surfaceCache.titlePill(title, accentRgb, isPinned, pillH, u)
        val pillW = pillBmp.width.toFloat()
        val pillBottom = dock.rect.top - 16f * u
        val pillLeft = dock.rect.centerX - pillW * 0.5f
        val pillTop = pillBottom - pillBmp.height
        val pillRight = pillLeft + pillW
        drawAlphaBitmap(c, pillBmp, pillLeft, pillTop, frame.chromeAlpha)

        if (isApp && frame.showHint) {
            val hintH = (34f * u).roundToInt().coerceAtLeast(1)
            val hintBmp = surfaceCache.hintPill(DOCK_HINT_TEXT, hintH, u)
            val hintRight = dock.rect.right - 12f * u
            val hintLeft = hintRight - hintBmp.width
            if (hintLeft >= pillRight + 18f * u) {
                val hintTop = (pillTop + pillBottom) * 0.5f - hintBmp.height * 0.5f
                drawAlphaBitmap(c, hintBmp, hintLeft, hintTop, frame.chromeAlpha)
            }
        }
    }

    private fun drawGrid(c: Canvas, frame: HomeRenderFrame) {
        val grid = getGridLayout(frame.width, frame.height)
        if (grid.panelRect.isEmpty) return
        val gridBg = surfaceCache.panel(false, grid.panelRect.width.roundToInt(), grid.panelRect.height.roundToInt(), u)
        drawAlphaBitmap(c, gridBg, grid.panelRect.left, grid.panelRect.top, frame.chromeAlpha)
        drawGridHeader(c, grid, frame.chromeAlpha)
        if (frame.apps.isEmpty()) {
            drawGridEmptyState(c, grid, frame.chromeAlpha)
            return
        }
        drawGridCells(c, grid, frame)
        drawGridPageDots(c, grid, frame.apps.size, frame.nav.gridPage, frame.chromeAlpha)
    }

    private fun drawGridHeader(c: Canvas, grid: UiDesignSpec.GridLayoutSpec, alpha: Int) {
        val headerY = grid.headerBaselineY
        val titleX = grid.panelRect.left + 44f * u
        textPaint.typeface = tfMedium
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 25f * u
        textPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.GRID_HEADER_TEXT, alpha)
        c.drawText(ALL_APPS_TITLE, titleX, headerY, textPaint)

        // Subtle count micro-capsule beside header
        val pillLeft = titleX + cachedGridHeaderW + 14f * u
        val pillH = 28f * u
        val pillW = (cachedGridCountW + 22f * u).coerceAtLeast(pillH)
        val pillCy = headerY - 8.5f * u
        tmpRect.set(pillLeft, pillCy - pillH * 0.5f, pillLeft + pillW, pillCy + pillH * 0.5f)
        fillPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.GRID_COUNT_PILL_BG, alpha)
        c.drawRoundRect(tmpRect, pillH * 0.5f, pillH * 0.5f, fillPaint)
        textPaint.textSize = 17f * u
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.GRID_HEADER_TEXT, alpha)
        textPaint.getFontMetrics(tmpFm)
        c.drawText(cachedGridCountText, tmpRect.centerX(), pillCy - (tmpFm.ascent + tmpFm.descent) * 0.5f, textPaint)

        val pillRight = pillLeft + pillW
        val hintRight = grid.panelRect.right - 44f * u
        val availHintW = hintRight - (pillRight + 20f * u)
        if (availHintW >= 20f * u) {
            textPaint.typeface = tfLight
            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.textSize = 17.5f * u
            if (lastGridHintAvailW != availHintW || lastGridHintU != u) {
                cachedGridHintDraw = if (cachedGridHintW <= availHintW) GRID_HINT_TEXT
                else UiVectorIcons.ellipsize(GRID_HINT_TEXT, textPaint, availHintW)
                lastGridHintAvailW = availHintW; lastGridHintU = u
            }
            textPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.GRID_HINT_TEXT, alpha)
            c.drawText(cachedGridHintDraw, hintRight, headerY, textPaint)
        }

        fillPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.GRID_DIVIDER, alpha)
        c.drawRect(grid.panelRect.left + 40f * u, grid.dividerY, grid.panelRect.right - 40f * u, grid.dividerY + 1.2f * u, fillPaint)
    }

    private fun drawGridEmptyState(c: Canvas, grid: UiDesignSpec.GridLayoutSpec, alpha: Int) {
        textPaint.typeface = tfLight
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = 25f * u
        textPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.GRID_HEADER_TEXT, alpha)
        c.drawText(GRID_EMPTY_TEXT, grid.panelRect.centerX, (grid.gridTop + grid.gridBottom) * 0.5f, textPaint)
    }

    private fun drawGridCells(c: Canvas, grid: UiDesignSpec.GridLayoutSpec, frame: HomeRenderFrame) {
        val start = frame.nav.gridPage * HomeNavigation.GRID_PER_PAGE
        val end = min(frame.apps.size, start + HomeNavigation.GRID_PER_PAGE)
        val halfIcon = grid.iconSize * 0.5f
        val p = UiDesignSpec.focusProgressFromScale(frame.focusScale)
        val peakSizePx = (grid.iconSize * UiDesignSpec.FOCUS_SCALE_MAX).roundToInt().coerceAtLeast(8)

        // 2-pass Z-order: unfocused pass 0, focused topmost pass 1
        for (pass in 0..1) {
            for (i in start until end) {
                val focused = frame.nav.row == HomeNavigation.ROW_CONTENT && i == frame.nav.focusIndex
                if ((pass == 0 && focused) || (pass == 1 && !focused)) continue
                val local = i - start
                val cx = UiDesignSpec.gridTileCenterX(grid, local)
                val cy = UiDesignSpec.gridTileCenterY(grid, local)
                val liftY = if (focused) UiDesignSpec.focusLiftPx(p, u, isDock = false) else 0f
                val entry = frame.apps[i]
                drawTileSurface(
                    c, entry.tileBitmap, cx - halfIcon, cy - halfIcon + liftY,
                    grid.iconSize, peakSizePx, focused, frame.focusScale, 1f, entry.accentColor, frame.chromeAlpha
                )
                textPaint.typeface = if (focused) tfMedium else tfLight
                textPaint.textAlign = Paint.Align.CENTER
                textPaint.textSize = 20f * u
                textPaint.color = UiVectorIcons.scaleAlpha(
                    if (focused) UiDesignSpec.GRID_LABEL_FOCUS else UiDesignSpec.GRID_LABEL_IDLE,
                    frame.chromeAlpha
                )
                val label = if (i in cachedGridLabels.indices) cachedGridLabels[i] else entry.label
                val labelY = UiDesignSpec.gridLabelBaselineY(grid, local, if (focused) p else 0f)
                c.drawText(label, cx, labelY, textPaint)
            }
        }
    }

    private fun drawGridPageDots(c: Canvas, grid: UiDesignSpec.GridLayoutSpec, appCount: Int, currentPage: Int, alpha: Int) {
        val pages = HomeNavigation.gridPageCount(appCount)
        if (pages <= 1) return
        val dotY = grid.dotY
        val pillW = 22f * u
        val pillH = 7.5f * u
        val pillRad = pillH * 0.5f
        val dotR = 3.8f * u
        for (p in 0 until pages) {
            val cx = UiDesignSpec.gridDotCenterX(grid, pages, p)
            if (p == currentPage) {
                fillPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.GRID_DOT_ACTIVE, alpha)
                tmpRect.set(cx - pillW * 0.5f, dotY - pillH * 0.5f, cx + pillW * 0.5f, dotY + pillH * 0.5f)
                c.drawRoundRect(tmpRect, pillRad, pillRad, fillPaint)
            } else {
                fillPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.GRID_DOT_INACTIVE, alpha)
                c.drawCircle(cx, dotY, dotR, fillPaint)
            }
        }
    }

    private fun drawAlphaBitmap(c: Canvas, bmp: Bitmap, left: Float, top: Float, alpha: Int) {
        panelBmpPaint.alpha = alpha
        c.drawBitmap(bmp, left, top, panelBmpPaint)
        panelBmpPaint.alpha = 255
    }

    private fun drawTileSurface(
        c: Canvas,
        bmp: Bitmap?,
        x: Float,
        y: Float,
        size: Float,
        peakSizePx: Int,
        focused: Boolean,
        focusScale: Float,
        extraScale: Float,
        accentRgb: Int,
        alpha: Int
    ) {
        val drawSize = size * (if (focused) focusScale else 1f) * extraScale
        val offset = (size - drawSize) * 0.5f
        val l = x + offset
        val t = y + offset
        if (focused) {
            val haloBmp = surfaceCache.focusHalo(accentRgb, peakSizePx, u)
            val k = drawSize / peakSizePx.toFloat()
            val scaledPad = surfaceCache.haloPadPx * k
            tmpRect.set(l - scaledPad, t - scaledPad, l + drawSize + scaledPad, t + drawSize + scaledPad)
            tilePaint.alpha = alpha
            c.drawBitmap(haloBmp, null, tmpRect, tilePaint)
            tilePaint.alpha = 255
        }
        tmpRect.set(l, t, l + drawSize, t + drawSize)
        if (bmp != null) {
            tilePaint.alpha = alpha
            c.drawBitmap(bmp, null, tmpRect, tilePaint)
            tilePaint.alpha = 255
        } else {
            val rad = drawSize * 0.23f
            fillPaint.color = UiVectorIcons.scaleAlpha(0xFF1F2937.toInt(), alpha)
            c.drawRoundRect(tmpRect, rad, rad, fillPaint)
        }
    }
}
