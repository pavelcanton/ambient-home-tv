package com.will.ambienthome.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LightingColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.HomeNavigation
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.TopAction
import com.will.ambienthome.model.WeatherSnapshot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Home screen layout, rendering, and hit-testing engine backed by UiDesignSpec.
 * Features Obsidian Glass panels, 1-quad pre-baked focus halo with elevation shadow & dark inner keyline,
 * optical lift, 2-pass Grid Z-order with focused label clearance, and 0 per-frame allocations.
 */
internal class HomeRenderer {

    private companion object {
        const val ALL_APPS_TITLE = "Все приложения"
        const val DOCK_HINT_TEXT = "Удерж. OK — меню"
        const val REORDER_HINT_TEXT = "← / → переместить  ·  OK — готово"
        const val GRID_HINT_TEXT = "OK — открыть   ·   Удерж. OK — меню   ·   Назад — док"
        const val GRID_EMPTY_TEXT = "Все приложения скрыты  ·  откройте настройки лаунчера"
        const val REORDER_HALO_RGB = 0x7FD8A0
    }

    private val panelBmpPaint = Paint()
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val nightTileFilter = LightingColorFilter(0xFFDCD6CC.toInt(), 0)
    private val starPath = Path()
    private val tmpRect = RectF()
    private val tmpFm = Paint.FontMetrics()

    private val tfLight = Typeface.create("sans-serif-light", Typeface.NORMAL)
    private val tfMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val surfaceCache = HomeSurfaceCache(tfMedium)
    private val topBar = TopBarRenderer(surfaceCache, tfLight, tfMedium)
    private val widgets = HomeWidgetsRenderer(surfaceCache, tfLight, tfMedium)

    private var u: Float = 1f; private var viewportH: Int = 1080
    private var cachedDockTitles: Array<String> = emptyArray()
    private var cachedDockPinned: BooleanArray = BooleanArray(0); private var cachedGridPinned: BooleanArray = BooleanArray(0)
    private var cachedGridCountText: String = "0"; private var lastGridCountPage: Int = -1; private var lastGridCountTotal: Int = -1
    private var cachedGridLabels: Array<String> = emptyArray()
    private var cachedGridHeaderW: Float = 0f; private var lastGridHeaderU: Float = -1f; private var cachedGridCountW: Float = 0f
    private var cachedGridHintW: Float = 0f; private var cachedGridHintDraw: String = GRID_HINT_TEXT
    private var lastGridHintAvailW: Float = -1f; private var lastGridHintU: Float = -1f; private var lastGridHintReorder: Boolean = false
    private var gridReordering: Boolean = false
    private var cachedGridEmptyDraw: String = GRID_EMPTY_TEXT; private var lastGridEmptyMaxW: Float = -1f; private var lastGridEmptyU: Float = -1f

    private var cachedDockTitleValid: Boolean = false
    private var cachedDockTitleL: Float = 0f; private var cachedDockTitleT: Float = 0f
    private var cachedDockTitleR: Float = 0f; private var cachedDockTitleB: Float = 0f
    private var cachedDockHintValid: Boolean = false; private var cachedDockHintL: Float = 0f; private var cachedDockHintT: Float = 0f
    private var lastTitleDockLeft: Float = Float.NaN; private var lastTitleDockTop: Float = Float.NaN; private var lastTitleDockW: Float = -1f
    private var lastTitlePillW: Int = -1; private var lastTitleAnchorCx: Float = Float.NaN
    private var lastHintPillW: Int = -1; private var lastHintVisible: Boolean = false

    private var cachedDockLayout: UiDesignSpec.DockLayoutSpec = UiDesignSpec.computeDockLayout(1920, 1080, 0)
    private var lastDockW: Int = -1; private var lastDockH: Int = -1; private var lastDockApps: Int = -1
    private var cachedGridLayout: UiDesignSpec.GridLayoutSpec = UiDesignSpec.computeGridLayout(1920, 1080)
    private var lastGridW: Int = -1; private var lastGridH: Int = -1

    fun syncViewport(
        w: Int, h: Int, status: SystemStatus, weather: WeatherSnapshot?, btConnected: Boolean,
        sleepTimer: SleepTimerState, apps: List<AppEntry>, pinned: Set<String>, dockApps: List<AppEntry> = apps
    ): Int {
        syncUnitForHeight(h)
        val topCount = syncTopMeta(status, weather, btConnected, sleepTimer)
        syncApps(apps, pinned, w, dockApps)
        return topCount
    }

    fun syncTopMeta(status: SystemStatus, weather: WeatherSnapshot?, btConnected: Boolean, sleepTimer: SleepTimerState): Int {
        topBar.syncLabels(u, status, weather, sleepTimer.badgeText)
        return topBar.syncVisibleActions(weather != null, btConnected, sleepTimer.active)
    }

    fun syncApps(apps: List<AppEntry>, pinned: Set<String>, viewWidth: Int, dockApps: List<AppEntry> = apps) {
        val count = apps.size
        val dockCount = dockApps.size
        cachedGridCountText = count.toString()
        val dock = getDockLayout(viewWidth, viewportH, dockCount)
        val viewportTitleCap = (viewWidth - 280f * u).coerceAtLeast(120f * u)
        val maxDockTitleW = if (!dock.rect.isEmpty) {
            min(viewportTitleCap, (dock.rect.width - 64f * u).coerceAtLeast(80f * u))
        } else viewportTitleCap
        textPaint.typeface = tfMedium
        textPaint.textSize = 24f * u
        cachedDockTitles = Array(dockCount) { i ->
            UiVectorIcons.ellipsize(dockApps[i].label, textPaint, maxDockTitleW)
        }
        cachedDockPinned = BooleanArray(dockCount) { i -> dockApps[i].packageName in pinned }
        cachedGridPinned = BooleanArray(count) { i -> apps[i].packageName in pinned }

        val grid = getGridLayout(viewWidth, viewportH)
        val maxLabelW = (grid.cellW.coerceAtLeast(100f * u) - 22f * u).coerceAtLeast(56f * u)
        textPaint.typeface = tfMedium
        textPaint.textSize = 20f * u
        cachedGridLabels = Array(count) { i ->
            UiVectorIcons.ellipsize(apps[i].label, textPaint, maxLabelW)
        }
        lastGridCountPage = -1
        lastGridCountTotal = -1
        textPaint.typeface = tfMedium
        textPaint.textSize = 25f * u
        cachedGridHeaderW = textPaint.measureText(ALL_APPS_TITLE)
        lastGridHeaderU = u
        textPaint.textSize = 17f * u
        cachedGridCountW = textPaint.measureText(cachedGridCountText)
        textPaint.typeface = tfLight
        textPaint.textSize = 17.5f * u
        cachedGridHintW = textPaint.measureText(GRID_HINT_TEXT)
        lastGridHintAvailW = -1f
        lastGridHintU = -1f
    }

    fun topActionAt(index: Int): TopAction = topBar.actionAt(index)

    fun topActionIndex(action: TopAction): Int = topBar.indexOfAction(action)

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

    fun hitTest(x: Float, y: Float, frame: HomeRenderFrame): HomeHitTarget {
        if (!x.isFinite() || !y.isFinite() || frame.width <= 0 || frame.height <= 0) return HomeHitTarget.None
        syncUnitForHeight(frame.height)
        topBar.hitTest(x, y, frame, u)?.let { return it }
        widgets.hitTestMedia(x, y, frame)?.let { return it }
        return if (frame.nav.mode == HomeMode.DOCK) {
            val dock = getDockLayout(frame.width, frame.height, frame.dockApps.size)
            when (val code = UiDesignSpec.hitTestDock(dock, frame.dockScroll, x, y)) {
                -2 -> HomeHitTarget.DockChevron(-1)
                -3 -> HomeHitTarget.DockChevron(1)
                in 0 until dock.totalItems -> HomeHitTarget.AppTile(code)
                else -> HomeHitTarget.None
            }
        } else {
            val grid = getGridLayout(frame.width, frame.height)
            val cellIdx = UiDesignSpec.hitTestGridCell(grid, frame.nav.gridPage, frame.apps.size, x, y)
            if (cellIdx >= 0) return HomeHitTarget.AppTile(cellIdx)
            val dotPage = UiDesignSpec.hitTestGridDot(grid, frame.apps.size, x, y)
            if (dotPage >= 0) HomeHitTarget.GridPageDot(dotPage) else HomeHitTarget.None
        }
    }

    internal fun release(panelsOnly: Boolean = false, keepDock: Boolean = false) {
        if (panelsOnly) surfaceCache.evictPanels(keepDock = keepDock) else surfaceCache.release()
    }

    private fun syncUnitForHeight(h: Int) {
        val safeH = h.coerceAtLeast(1)
        if (safeH != viewportH) {
            viewportH = safeH
            u = UiDesignSpec.scaleUnit(safeH)
            lastGridCountPage = -1
            lastGridCountTotal = -1
            lastGridHeaderU = -1f
            lastGridHintAvailW = -1f
            lastGridHintU = -1f
            lastGridEmptyMaxW = -1f
            lastGridEmptyU = -1f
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
        val dock = getDockLayout(frame.width, frame.height, frame.dockApps.size)
        if (dock.rect.isEmpty) return
        surfaceCache.drawDockPanel(c, dock.rect, u, frame.chromeAlpha.coerceIn(0, 255))
        drawDockTiles(c, frame, dock)
        drawDockChevrons(c, dock, frame.dockScroll, frame.chromeAlpha)
        drawDockTitlePill(c, dock, frame)
    }

    private fun drawDockTiles(c: Canvas, frame: HomeRenderFrame, dock: UiDesignSpec.DockLayoutSpec) {
        val dockApps = frame.dockApps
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
                val isApp = i < dockApps.size
                val isGrabbed = isFocused && isApp && frame.reorderIndex == i
                val bmp = if (isApp) dockApps[i].tileBitmap else surfaceCache.allAppsTile(isFocused)
                val accentRgb = if (isGrabbed) REORDER_HALO_RGB else if (isApp) dockApps[i].accentColor else AppEntry.DEFAULT_ACCENT
                val tileScale = when {
                    isFocused -> frame.focusScale * frame.pressScale
                    i == frame.prevFocusIndex && frame.prevFocusScale > 1.001f -> frame.prevFocusScale
                    else -> 1f
                }
                val tileP = UiDesignSpec.focusProgressFromScale(tileScale)
                val liftY = if (isFocused) UiDesignSpec.focusLiftPx(p, u, isDock = true)
                else if (tileScale > 1.001f) UiDesignSpec.focusLiftPx(tileP, u, isDock = true)
                else 0f
                val topY = dock.tileTop + liftY
                drawTileSurface(
                    c, bmp, cx - dock.halfIcon, topY,
                    dock.iconSize, peakSizePx, isFocused, tileScale, edgeScale, accentRgb, itemAlpha,
                    dimmedNight = frame.nightActive && !isFocused && isApp
                )
                if (isGrabbed) {
                    drawReorderChevrons(c, cx, topY + dock.halfIcon, dock.iconSize * tileScale * edgeScale, frame.reorderCanLeft, frame.reorderCanRight, itemAlpha)
                }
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

    internal fun resolveDockTitle(idx: Int, dockApps: List<AppEntry>): String = when {
        idx in cachedDockTitles.indices && idx in dockApps.indices -> cachedDockTitles[idx]
        idx in dockApps.indices -> dockApps[idx].label
        else -> ALL_APPS_TITLE
    }

    private fun drawDockTitlePill(c: Canvas, dock: UiDesignSpec.DockLayoutSpec, frame: HomeRenderFrame) {
        val nav = frame.nav
        if (nav.row != HomeNavigation.ROW_CONTENT) return
        val dockApps = frame.dockApps
        val idx = nav.focusIndex
        val isApp = idx in dockApps.indices
        val isGrabbed = isApp && frame.reorderIndex == idx
        val title = resolveDockTitle(idx, dockApps)
        val accentRgb = if (isGrabbed) REORDER_HALO_RGB else if (isApp) dockApps[idx].accentColor else AppEntry.DEFAULT_ACCENT
        val isPinned = isApp && idx in cachedDockPinned.indices && cachedDockPinned[idx]
        val pillH = (44f * u).roundToInt().coerceAtLeast(1)
        val maxPillW = dock.rect.width.roundToInt().coerceAtLeast(pillH)
        val pillBmp = surfaceCache.titlePill(title, accentRgb, isPinned, pillH, u, maxPillW)
        val anchorCx = UiDesignSpec.dockTileCenterX(dock, idx, frame.dockScroll)
        val showHintNow = isApp && (frame.showHint || isGrabbed)
        val hintLabel = if (isGrabbed) REORDER_HINT_TEXT else DOCK_HINT_TEXT
        val hintBmp = if (showHintNow) surfaceCache.hintPill(hintLabel, (34f * u).roundToInt().coerceAtLeast(1), u, maxPillW) else null
        val hintW = hintBmp?.width ?: -1
        if (lastTitleDockLeft != dock.rect.left || lastTitleDockTop != dock.rect.top ||
            lastTitleDockW != dock.rect.width || lastTitlePillW != pillBmp.width ||
            lastTitleAnchorCx != anchorCx || lastHintPillW != hintW || lastHintVisible != showHintNow
        ) {
            val availW = dock.rect.width
            val fPillH = 44f * u
            val tBottom = dock.rect.top - 16f * u
            val tTop = tBottom - fPillH
            if (dock.rect.isEmpty || availW <= 0f || tTop < dock.safeTop.coerceAtLeast(0f)) {
                cachedDockTitleValid = false; cachedDockHintValid = false
            } else {
                val safeW = pillBmp.width.toFloat().coerceIn(min(fPillH, availW), availW)
                val cx = if (anchorCx.isFinite()) anchorCx else dock.rect.centerX
                val tLeft = (cx - safeW * 0.5f).coerceIn(dock.rect.left, maxOf(dock.rect.left, dock.rect.right - safeW))
                val tRight = tLeft + safeW
                cachedDockTitleValid = safeW > 0f && tBottom > tTop
                cachedDockTitleL = tLeft; cachedDockTitleT = tTop; cachedDockTitleR = tRight; cachedDockTitleB = tBottom
                cachedDockHintValid = false
                if (hintBmp != null && cachedDockTitleValid) {
                    val hw = hintBmp.width.toFloat(); val hh = hintBmp.height.toFloat()
                    val hTop = (tTop + tBottom) * 0.5f - hh * 0.5f
                    val hRight = dock.rect.right - 12f * u; val hLeft = hRight - hw
                    if (hw > 0f && hLeft >= tRight + 18f * u) {
                        cachedDockHintValid = true; cachedDockHintL = hLeft; cachedDockHintT = hTop
                    } else {
                        val leftEdge = dock.rect.left + 12f * u
                        if (hw > 0f && leftEdge + hw + 18f * u <= tLeft) {
                            cachedDockHintValid = true; cachedDockHintL = leftEdge; cachedDockHintT = hTop
                        }
                    }
                }
            }
            lastTitleDockLeft = dock.rect.left; lastTitleDockTop = dock.rect.top
            lastTitleDockW = dock.rect.width; lastTitlePillW = pillBmp.width
            lastTitleAnchorCx = anchorCx; lastHintPillW = hintW; lastHintVisible = showHintNow
        }
        if (!cachedDockTitleValid) return
        drawAlphaBitmap(c, pillBmp, cachedDockTitleL, cachedDockTitleT, frame.chromeAlpha)
        if (hintBmp != null && cachedDockHintValid) {
            drawAlphaBitmap(c, hintBmp, cachedDockHintL, cachedDockHintT, frame.chromeAlpha)
        }
    }

    private fun drawGrid(c: Canvas, frame: HomeRenderFrame) {
        val grid = getGridLayout(frame.width, frame.height)
        if (grid.panelRect.isEmpty) return
        surfaceCache.drawGridPanel(c, grid.panelRect, u, frame.chromeAlpha)
        gridReordering = frame.reorderIndex >= 0
        drawGridHeader(c, grid, frame.apps.size, frame.nav.gridPage, frame.chromeAlpha)
        if (frame.apps.isEmpty()) {
            drawGridEmptyState(c, grid, frame.chromeAlpha)
            return
        }
        drawGridCells(c, grid, frame)
        drawGridPageDots(c, grid, frame.apps.size, frame.nav.gridPage, frame.chromeAlpha)
    }

    private fun drawGridHeader(
        c: Canvas, grid: UiDesignSpec.GridLayoutSpec, appCount: Int, currentPage: Int, alpha: Int
    ) {
        val reordering = gridReordering
        val headerY = grid.headerBaselineY
        val titleX = grid.panelRect.left + 44f * u
        textPaint.typeface = tfMedium
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 25f * u
        if (lastGridHeaderU != u) {
            cachedGridHeaderW = textPaint.measureText(ALL_APPS_TITLE)
            textPaint.typeface = tfLight
            textPaint.textSize = 17.5f * u
            cachedGridHintW = textPaint.measureText(GRID_HINT_TEXT)
            textPaint.typeface = tfMedium
            textPaint.textSize = 25f * u
            lastGridHeaderU = u
        }
        textPaint.color = UiVectorIcons.scaleAlpha(UiDesignSpec.GRID_HEADER_TEXT, alpha)
        c.drawText(ALL_APPS_TITLE, titleX, headerY, textPaint)

        // Subtle count / page micro-capsule beside header
        val pages = HomeNavigation.gridPageCount(appCount)
        val safePage = currentPage.coerceIn(0, (pages - 1).coerceAtLeast(0))
        if (lastGridCountPage != safePage || lastGridCountTotal != appCount) {
            cachedGridCountText = if (pages > 1) "$appCount · ${safePage + 1}/$pages" else appCount.toString()
            textPaint.textSize = 17f * u
            cachedGridCountW = textPaint.measureText(cachedGridCountText)
            lastGridCountPage = safePage
            lastGridCountTotal = appCount
        }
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
        c.drawText(cachedGridCountText, (tmpRect.left + tmpRect.right) * 0.5f, pillCy - (tmpFm.ascent + tmpFm.descent) * 0.5f, textPaint)

        val pillRight = pillLeft + pillW
        val hintRight = grid.panelRect.right - 44f * u
        val availHintW = hintRight - (pillRight + 20f * u)
        if (availHintW >= 20f * u) {
            textPaint.typeface = if (reordering) tfMedium else tfLight
            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.textSize = 17.5f * u
            if (lastGridHintAvailW != availHintW || lastGridHintU != u || lastGridHintReorder != reordering) {
                val rawHint = if (reordering) REORDER_HINT_TEXT else GRID_HINT_TEXT
                val rawW = if (reordering) textPaint.measureText(rawHint) else cachedGridHintW
                cachedGridHintDraw = if (rawW <= availHintW) rawHint else UiVectorIcons.ellipsize(rawHint, textPaint, availHintW)
                lastGridHintAvailW = availHintW; lastGridHintU = u; lastGridHintReorder = reordering
            }
            textPaint.color = UiVectorIcons.scaleAlpha(if (reordering) UiDesignSpec.AMBIENT_PIN_GOLD else UiDesignSpec.GRID_HINT_TEXT, alpha)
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
        val maxW = (grid.panelRect.width - 80f * u).coerceAtLeast(100f * u)
        if (lastGridEmptyMaxW != maxW || lastGridEmptyU != u) {
            cachedGridEmptyDraw = UiVectorIcons.ellipsize(GRID_EMPTY_TEXT, textPaint, maxW)
            lastGridEmptyMaxW = maxW; lastGridEmptyU = u
        }
        c.drawText(cachedGridEmptyDraw, grid.panelRect.centerX, (grid.gridTop + grid.gridBottom) * 0.5f, textPaint)
    }

    private fun drawGridCells(c: Canvas, grid: UiDesignSpec.GridLayoutSpec, frame: HomeRenderFrame) {
        val safePage = frame.nav.gridPage.coerceAtLeast(0)
        val startLong = safePage.toLong() * HomeNavigation.GRID_PER_PAGE.toLong()
        if (startLong >= frame.apps.size.toLong()) return
        val start = startLong.toInt()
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
                val tileScale = when {
                    focused -> frame.focusScale * frame.pressScale
                    i == frame.prevFocusIndex && frame.prevFocusScale > 1.001f -> frame.prevFocusScale
                    else -> 1f
                }
                val tileP = UiDesignSpec.focusProgressFromScale(tileScale)
                val liftY = if (focused) UiDesignSpec.focusLiftPx(p, u, isDock = false)
                else if (tileScale > 1.001f) UiDesignSpec.focusLiftPx(tileP, u, isDock = false)
                else 0f
                val entry = frame.apps[i]
                val isGrabbed = focused && frame.reorderIndex == i
                val accentRgb = if (isGrabbed) REORDER_HALO_RGB else entry.accentColor
                drawTileSurface(
                    c, entry.tileBitmap, cx - halfIcon, cy - halfIcon + liftY,
                    grid.iconSize, peakSizePx, focused, tileScale, 1f, accentRgb, frame.chromeAlpha,
                    dimmedNight = frame.nightActive && !focused
                )
                if (isGrabbed) {
                    drawReorderChevrons(c, cx, cy + liftY, grid.iconSize * tileScale, frame.reorderCanLeft, frame.reorderCanRight, frame.chromeAlpha)
                }
                if (i in cachedGridPinned.indices && cachedGridPinned[i]) {
                    val halfDraw = grid.iconSize * tileScale * 0.5f
                    val badgeCx = cx + halfDraw - 10f * u
                    val badgeCy = cy + liftY - halfDraw + 10f * u
                    fillPaint.color = UiVectorIcons.scaleAlpha(0xD80A0F18.toInt(), frame.chromeAlpha)
                    c.drawCircle(badgeCx, badgeCy, 10.5f * u, fillPaint)
                    UiVectorIcons.drawStar(c, badgeCx, badgeCy, 6.2f * u, UiVectorIcons.scaleAlpha(UiDesignSpec.AMBIENT_PIN_GOLD, frame.chromeAlpha), fillPaint, starPath)
                }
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

    private fun drawReorderChevrons(
        c: Canvas, cx: Float, cy: Float, drawSize: Float, canLeft: Boolean, canRight: Boolean, alpha: Int
    ) {
        if (!canLeft && !canRight) return
        val half = drawSize * 0.5f + 12f * u
        if (canLeft) {
            val b = surfaceCache.chevronBadge(isRight = false, u = u)
            drawAlphaBitmap(c, b, cx - half - b.width * 0.5f, cy - b.height * 0.5f, alpha)
        }
        if (canRight) {
            val b = surfaceCache.chevronBadge(isRight = true, u = u)
            drawAlphaBitmap(c, b, cx + half - b.width * 0.5f, cy - b.height * 0.5f, alpha)
        }
    }

    private fun drawAlphaBitmap(c: Canvas, bmp: Bitmap, left: Float, top: Float, alpha: Int) {
        panelBmpPaint.alpha = alpha.coerceIn(0, 255)
        c.drawBitmap(bmp, left, top, panelBmpPaint)
        panelBmpPaint.alpha = 255
    }

    private fun drawTileSurface(
        c: Canvas, bmp: Bitmap?, x: Float, y: Float, size: Float, peakSizePx: Int, focused: Boolean,
        tileScale: Float, extraScale: Float, accentRgb: Int, alpha: Int, dimmedNight: Boolean = false
    ) {
        val safeAlpha = alpha.coerceIn(0, 255)
        val drawSize = size * tileScale * extraScale; val offset = (size - drawSize) * 0.5f
        val l = x + offset; val t = y + offset
        if (focused) {
            val haloBmp = surfaceCache.focusHalo(accentRgb, peakSizePx, u)
            val scaledPad = surfaceCache.haloPadPx * (drawSize / peakSizePx.toFloat())
            tmpRect.set(l - scaledPad, t - scaledPad, l + drawSize + scaledPad, t + drawSize + scaledPad)
            tilePaint.alpha = safeAlpha; c.drawBitmap(haloBmp, null, tmpRect, tilePaint); tilePaint.alpha = 255
        }
        tmpRect.set(l, t, l + drawSize, t + drawSize)
        if (bmp != null && !bmp.isRecycled) {
            tilePaint.alpha = safeAlpha
            if (dimmedNight) tilePaint.colorFilter = nightTileFilter
            try { c.drawBitmap(bmp, null, tmpRect, tilePaint) }
            finally { tilePaint.colorFilter = null; tilePaint.alpha = 255 }
        } else {
            val rad = drawSize * 0.23f
            fillPaint.color = UiVectorIcons.scaleAlpha(0xFF1F2937.toInt(), safeAlpha)
            c.drawRoundRect(tmpRect, rad, rad, fillPaint)
        }
    }
}
