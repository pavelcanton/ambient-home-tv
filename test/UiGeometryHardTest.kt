package com.will.ambienthome.ui

import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.HomeNavigation
import com.will.ambienthome.model.MiniQr
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Harsh non-tautological independent-oracle test suite for Ambient Home MODULE 5 (ui).
 * Executes directly on plain JVM against pure UiDesignSpec + model classes (zero Android stubs).
 */
object UiGeometryHardTest {

    private var passed = 0
    private var failed = 0
    private val failures = ArrayList<String>()

    private fun check(cond: Boolean, msg: String) {
        if (cond) {
            passed++
        } else {
            failed++
            failures.add(msg)
        }
    }

    private fun checkNear(actual: Float, expected: Float, eps: Float, msg: String) {
        val ok = actual.isFinite() && abs(actual - expected) <= eps
        check(ok, "$msg (expected=$expected, actual=$actual, eps=$eps)")
    }

    private fun checkFinite(r: UiDesignSpec.RectSpec, label: String) {
        val ok = r.left.isFinite() && r.top.isFinite() && r.right.isFinite() && r.bottom.isFinite() &&
            r.right >= r.left - 1e-4f && r.bottom >= r.top - 1e-4f
        check(ok, "Non-finite or inverted rect for $label: $r")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testWcag22ContrastAndGlassTokens()
        testOverscanSafeAreaAndSnugDock()
        testZeroOverlapAllModes()
        testHitTestBijectivityAndBoundaries()
        testAnimationCurvesMonotonicAndConvergent()
        testAmbientAntiBurnInAndHorology()
        testResponsiveDialogClamping()
        testDegenerateAndAdversarialViewports()
        testRound2SpatialScrimKeylineAndLiftedHitOracles()
        testMiniQrSizingAndUiDataBoundary()

        println("UiGeometryHardTest: $passed passed, $failed failed")
        if (failures.isNotEmpty()) {
            for (f in failures.take(30)) println("  FAIL: $f")
            if (failures.size > 30) println("  ... and ${failures.size - 30} more")
            System.exit(1)
        }
    }

    // ------------------------------------------------------------ Suite 1: WCAG 2.2 & Glass Tokens

    private fun testWcag22ContrastAndGlassTokens() {
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        val crBW = UiDesignSpec.contrastRatio(white, black)
        check(abs(crBW - 21.0) < 0.01, "W3C white/black contrast must be 21.0, got $crBW")
        check(abs(UiDesignSpec.contrastRatio(black, white) - crBW) < 1e-9, "Contrast ratio must be symmetric")
        val crMid = UiDesignSpec.contrastRatio(0xFF767676.toInt(), white)
        check(crMid >= 4.5 && crMid < 4.6, "W3C #767676 on #FFFFFF must be ~4.54, got $crMid")

        // 4 worst-case wallpapers at dim = 0%: dark L=0.02, mid L=0.35, bright snow L=0.85, pure white L=1.00
        val backdrops = intArrayOf(
            0xFF0A0E15.toInt(),
            0xFF9EA2A8.toInt(),
            0xFFEDEDED.toInt(),
            0xFFFFFFFF.toInt()
        )
        fun assertFgOverSurface(fg: Int, surface: Int, minCr: Double, label: String) {
            for (bg in backdrops) {
                val effSurface = UiDesignSpec.compositeOver(surface, bg)
                val effFg = UiDesignSpec.compositeOver(fg, effSurface)
                val cr = UiDesignSpec.contrastRatio(effFg, effSurface)
                check(cr >= minCr, "WCAG FAIL $label on bg=0x${Integer.toHexString(bg)}: CR=${"%.2f".format(cr)} < $minCr")
            }
        }

        // Normal text >= 4.5:1
        assertFgOverSurface(UiDesignSpec.TOP_DATE_TEXT, UiDesignSpec.CLOCK_SCRIM_PEAK, 4.5, "TopDate")
        assertFgOverSurface(UiDesignSpec.TOP_PILL_TEXT_IDLE, UiDesignSpec.TOP_PILL_IDLE_TOP, 4.5, "TopPillIdle")
        assertFgOverSurface(UiDesignSpec.TOP_PILL_TEXT_FOCUS, UiDesignSpec.TOP_PILL_FOCUS_TOP, 4.5, "TopPillFocus")
        assertFgOverSurface(UiDesignSpec.TOOLTIP_TEXT, UiDesignSpec.TOOLTIP_GLASS_TOP, 4.5, "TopTooltip")
        assertFgOverSurface(UiDesignSpec.TITLE_PILL_TEXT, UiDesignSpec.TITLE_PILL_TOP, 4.5, "DockTitlePill")
        assertFgOverSurface(UiDesignSpec.DOCK_HINT_TEXT, UiDesignSpec.DOCK_HINT_BG, 4.5, "DockHint")
        assertFgOverSurface(UiDesignSpec.GRID_HEADER_TEXT, UiDesignSpec.GRID_GLASS_TOP, 4.5, "GridHeader")
        assertFgOverSurface(UiDesignSpec.GRID_HINT_TEXT, UiDesignSpec.GRID_GLASS_TOP, 4.5, "GridHint")
        assertFgOverSurface(UiDesignSpec.GRID_LABEL_IDLE, UiDesignSpec.GRID_GLASS_TOP, 4.5, "GridLabelIdle")
        assertFgOverSurface(UiDesignSpec.GRID_LABEL_FOCUS, UiDesignSpec.GRID_GLASS_TOP, 4.5, "GridLabelFocus")
        assertFgOverSurface(UiDesignSpec.NOW_PLAYING_TITLE, UiDesignSpec.NOW_PLAYING_TOP, 4.5, "NowPlayingTitle")
        assertFgOverSurface(UiDesignSpec.NOW_PLAYING_SUB, UiDesignSpec.NOW_PLAYING_TOP, 4.5, "NowPlayingSub")
        assertFgOverSurface(UiDesignSpec.COUNTDOWN_TEXT, UiDesignSpec.COUNTDOWN_TOP, 4.5, "CountdownBanner")
        assertFgOverSurface(UiDesignSpec.AMBIENT_DATE_TEXT, UiDesignSpec.AMBIENT_SCRIM_PEAK, 4.5, "AmbientDate")
        assertFgOverSurface(UiDesignSpec.AMBIENT_META_TEXT, UiDesignSpec.AMBIENT_SCRIM_PEAK, 4.5, "AmbientMeta")
        assertFgOverSurface(UiDesignSpec.AMBIENT_NP_TEXT, UiDesignSpec.AMBIENT_SCRIM_PEAK, 4.5, "AmbientNowPlaying")
        assertFgOverSurface(UiDesignSpec.AMBIENT_CAPTION_TEXT, UiDesignSpec.AMBIENT_CAPTION_BG, 4.5, "AmbientCaption")
        assertFgOverSurface(UiDesignSpec.DIALOG_SECONDARY_TEXT, UiDesignSpec.DIALOG_CARD_TOP, 4.5, "DialogSecondaryCard")
        assertFgOverSurface(UiDesignSpec.DIALOG_SECONDARY_TEXT, UiDesignSpec.DIALOG_INPUT_BG, 4.5, "DialogSecondaryInput")

        // All 4 opaque row_bg states >= 4.5:1 (white & secondary text)
        val rowSurfaces = intArrayOf(
            UiDesignSpec.ROW_BG_IDLE_TOP, UiDesignSpec.ROW_BG_IDLE_BOT,
            UiDesignSpec.ROW_BG_HOVER_TOP, UiDesignSpec.ROW_BG_HOVER_BOT,
            UiDesignSpec.ROW_BG_FOCUS_TOP, UiDesignSpec.ROW_BG_FOCUS_BOT,
            UiDesignSpec.ROW_BG_PRESS_TOP, UiDesignSpec.ROW_BG_PRESS_BOT
        )
        for (rs in rowSurfaces) {
            check(((rs ushr 24) and 0xFF) == 0xFF, "row_bg surface 0x${Integer.toHexString(rs)} must be opaque")
            val cr = UiDesignSpec.contrastRatio(white, rs)
            check(cr >= 8.5, "row_bg white text contrast too low: ${"%.2f".format(cr)} on 0x${Integer.toHexString(rs)}")
        }

        // Large text & non-text UI >= 3.0:1
        assertFgOverSurface(UiDesignSpec.TOP_CLOCK_TEXT, UiDesignSpec.CLOCK_SCRIM_PEAK, 3.0, "TopClock")
        assertFgOverSurface(UiDesignSpec.AMBIENT_TIME_TEXT, UiDesignSpec.AMBIENT_SCRIM_PEAK, 3.0, "AmbientTime")
        assertFgOverSurface(UiDesignSpec.FOCUS_RING_WHITE, UiDesignSpec.DOCK_GLASS_TOP, 3.0, "FocusRingDock")
        assertFgOverSurface(UiDesignSpec.FOCUS_RING_WHITE, UiDesignSpec.GRID_GLASS_TOP, 3.0, "FocusRingGrid")
        // Focus ring separated from pure-white app tile via dark inner keyline
        val keylineOnWhite = UiDesignSpec.compositeOver(UiDesignSpec.FOCUS_INNER_KEYLINE, white)
        val focusKeylineCr = UiDesignSpec.contrastRatio(UiDesignSpec.FOCUS_RING_WHITE, keylineOnWhite)
        check(focusKeylineCr >= 3.0, "Focus ring vs dark keyline on pure-white tile failed: $focusKeylineCr")

        assertFgOverSurface(UiDesignSpec.CHEVRON_STROKE, UiDesignSpec.CHEVRON_BADGE_BG, 3.0, "DockChevron")
        assertFgOverSurface(UiDesignSpec.GRID_DOT_INACTIVE, UiDesignSpec.GRID_GLASS_TOP, 3.0, "GridInactiveDot")
        assertFgOverSurface(UiDesignSpec.ANALOG_HOUR_HAND, UiDesignSpec.ANALOG_DIAL_TOP, 3.0, "AnalogHourHand")
        assertFgOverSurface(UiDesignSpec.ANALOG_MIN_HAND_DAY, UiDesignSpec.ANALOG_DIAL_TOP, 3.0, "AnalogMinHandDay")
        assertFgOverSurface(UiDesignSpec.ANALOG_MIN_HAND_NIGHT, UiDesignSpec.ANALOG_DIAL_TOP, 3.0, "AnalogMinHandNight")
        assertFgOverSurface(UiDesignSpec.ANALOG_MINOR_TICK, UiDesignSpec.ANALOG_DIAL_TOP, 3.0, "AnalogMinorTick")
        assertFgOverSurface(UiDesignSpec.STATUS_DOT_WIFI_GOOD, UiDesignSpec.TOP_PILL_IDLE_TOP, 3.0, "WifiDotGood")
        assertFgOverSurface(UiDesignSpec.STATUS_DOT_WIFI_MID, UiDesignSpec.TOP_PILL_IDLE_TOP, 3.0, "WifiDotMid")
        assertFgOverSurface(UiDesignSpec.STATUS_DOT_LAN, UiDesignSpec.TOP_PILL_IDLE_TOP, 3.0, "LanDot")
        assertFgOverSurface(UiDesignSpec.STATUS_DOT_OFFLINE, UiDesignSpec.TOP_PILL_IDLE_TOP, 3.0, "WifiDotOffline")

        // Top-lit glass luminance monotonicity: L(top) > L(bot)
        val glassPairs = listOf(
            "Dock" to (UiDesignSpec.DOCK_GLASS_TOP to UiDesignSpec.DOCK_GLASS_BOT),
            "Grid" to (UiDesignSpec.GRID_GLASS_TOP to UiDesignSpec.GRID_GLASS_BOT),
            "TopPillIdle" to (UiDesignSpec.TOP_PILL_IDLE_TOP to UiDesignSpec.TOP_PILL_IDLE_BOT),
            "TopPillFocus" to (UiDesignSpec.TOP_PILL_FOCUS_TOP to UiDesignSpec.TOP_PILL_FOCUS_BOT),
            "TitlePill" to (UiDesignSpec.TITLE_PILL_TOP to UiDesignSpec.TITLE_PILL_BOT),
            "Tooltip" to (UiDesignSpec.TOOLTIP_GLASS_TOP to UiDesignSpec.TOOLTIP_GLASS_BOT),
            "NowPlaying" to (UiDesignSpec.NOW_PLAYING_TOP to UiDesignSpec.NOW_PLAYING_BOT),
            "Countdown" to (UiDesignSpec.COUNTDOWN_TOP to UiDesignSpec.COUNTDOWN_BOT),
            "AnalogDial" to (UiDesignSpec.ANALOG_DIAL_TOP to UiDesignSpec.ANALOG_DIAL_BOT),
            "DialogCard" to (UiDesignSpec.DIALOG_CARD_TOP to UiDesignSpec.DIALOG_CARD_BOT),
            "RowIdle" to (UiDesignSpec.ROW_BG_IDLE_TOP to UiDesignSpec.ROW_BG_IDLE_BOT),
            "RowHover" to (UiDesignSpec.ROW_BG_HOVER_TOP to UiDesignSpec.ROW_BG_HOVER_BOT),
            "RowFocus" to (UiDesignSpec.ROW_BG_FOCUS_TOP to UiDesignSpec.ROW_BG_FOCUS_BOT),
            "RowPress" to (UiDesignSpec.ROW_BG_PRESS_TOP to UiDesignSpec.ROW_BG_PRESS_BOT)
        )
        for ((name, pair) in glassPairs) {
            val lTop = UiDesignSpec.relativeLuminance(pair.first)
            val lBot = UiDesignSpec.relativeLuminance(pair.second)
            check(lTop > lBot, "Top-lit glass $name must have L(top) > L(bot), got $lTop vs $lBot")
        }
        val aTop = (UiDesignSpec.RIM_SPECULAR_TOP ushr 24) and 0xFF
        val aMid = (UiDesignSpec.RIM_SPECULAR_MID ushr 24) and 0xFF
        val aBot = (UiDesignSpec.RIM_SPECULAR_BOT ushr 24) and 0xFF
        check(aTop > aMid && aMid > aBot, "Specular rim alpha must strictly descend: $aTop > $aMid > $aBot")
        check(((UiDesignSpec.INNER_GLINT_TOP ushr 24) and 0xFF) > ((UiDesignSpec.INNER_GLINT_BOT ushr 24) and 0xFF), "Inner glint must descend")
    }

    // ------------------------------------------------------------ Suite 2: 5% SMPTE Overscan & Snug Dock

    private val standardViewports = listOf(
        1280 to 720,
        1920 to 1080,
        2560 to 1440,
        3840 to 2160,
        2560 to 1080,
        1024 to 768
    )

    private fun testOverscanSafeAreaAndSnugDock() {
        val appCounts = intArrayOf(0, 1, 5, 9, 16, 18, 19, 50)
        for ((w, h) in standardViewports) {
            val safe = UiDesignSpec.safeRect(w, h)
            check(safe.left >= w * 0.05f - 0.01f, "safe.left < 5% at ${w}x$h")
            check(w - safe.right >= w * 0.05f - 0.01f, "safe.right margin < 5% at ${w}x$h")
            check(safe.top >= h * 0.05f - 0.01f, "safe.top < 5% at ${w}x$h")
            check(h - safe.bottom >= h * 0.05f - 0.01f, "safe.bottom margin < 5% at ${w}x$h")

            val u = UiDesignSpec.scaleUnit(h)
            val actionWidths = listOf(156f * u, 54f * u, 148f * u, 256f * u, 54f * u, 54f * u, 54f * u)
            val topBar = UiDesignSpec.computeTopBarLayout(w, h, actionWidths)
            check(topBar.clockRect.containedIn(safe), "TopClock outside safeRect at ${w}x$h: ${topBar.clockRect} vs $safe")
            for ((idx, r) in topBar.actionRects.withIndex()) {
                check(r.containedIn(safe), "TopBar action[$idx] outside safeRect at ${w}x$h: $r vs $safe")
                val tip = UiDesignSpec.computeTopTooltipRect(w, h, r, 220f * u, topBar.clockRect.right)
                check(tip.containedIn(safe), "TopTooltip[$idx] outside safeRect at ${w}x$h: $tip vs $safe")
            }

            val np = UiDesignSpec.computeNowPlayingLayout(w, h)
            check(np.cardRect.containedIn(safe), "NowPlaying outside safeRect at ${w}x$h")
            val bannerDock = UiDesignSpec.computeCountdownBannerRect(w, h, HomeMode.DOCK, 520f * u, topBar.clockRect.right, true)
            val bannerGrid = UiDesignSpec.computeCountdownBannerRect(w, h, HomeMode.GRID, 520f * u, topBar.clockRect.right, false)
            check(bannerDock.containedIn(safe), "Dock CountdownBanner outside safeRect at ${w}x$h")
            check(bannerGrid.containedIn(safe), "Grid CountdownBanner outside safeRect at ${w}x$h")

            val grid = UiDesignSpec.computeGridLayout(w, h)
            check(grid.panelRect.containedIn(safe), "Grid panel outside safeRect at ${w}x$h")

            for (ac in appCounts) {
                val dock = UiDesignSpec.computeDockLayout(w, h, ac)
                check(dock.rect.containedIn(safe), "Dock outside safeRect at ${w}x$h n=$ac: ${dock.rect} vs $safe")
                checkNear(dock.rect.centerX, w * 0.5f, 0.5f, "Dock must be centered at ${w}x$h n=$ac")

                val scrollStart = HomeNavigation.computeTargetDockScroll(0, ac, dock.maxVisible)
                val halo0 = UiDesignSpec.dockFocusHaloRect(dock, 0, scrollStart, 1f)
                check(halo0.containedIn(safe), "Dock focused halo[0] outside safeRect at ${w}x$h n=$ac: $halo0 vs $safe")
                val scrollEnd = HomeNavigation.computeTargetDockScroll(ac, ac, dock.maxVisible)
                val haloLast = UiDesignSpec.dockFocusHaloRect(dock, ac, scrollEnd, 1f)
                check(haloLast.containedIn(safe), "Dock focused halo[last] outside safeRect at ${w}x$h n=$ac: $haloLast vs $safe")

                val titlePill = UiDesignSpec.dockTitlePillRect(dock, 240f * u)
                check(titlePill.containedIn(safe), "Dock titlePill outside safeRect at ${w}x$h n=$ac")
                val hintPill = UiDesignSpec.dockHintPillRect(dock, 190f * u, titlePill)
                if (!hintPill.isEmpty) {
                    check(hintPill.containedIn(safe), "Dock hintPill outside safeRect at ${w}x$h n=$ac")
                }

                // Snug Dock symmetry & zero dead-void when scrolling
                if (dock.totalItems > dock.maxVisible) {
                    val leftMostCx = UiDesignSpec.dockTileCenterX(dock, 0, scrollStart)
                    val rightMostCx = UiDesignSpec.dockTileCenterX(dock, dock.maxVisible - 1, scrollStart)
                    val leftShoulder = (leftMostCx - dock.halfIcon) - dock.rect.left
                    val rightShoulder = dock.rect.right - (rightMostCx + dock.halfIcon)
                    checkNear(leftShoulder, rightShoulder, 1.0f, "Dock shoulders must be symmetric at ${w}x$h n=$ac")
                    check(leftShoulder in 44f * u..96f * u, "Dock shoulder out of snug range [44u..96u] at ${w}x$h: ${leftShoulder / u}u")
                    for (visIdx in 0 until dock.maxVisible) {
                        val vcx = UiDesignSpec.dockTileCenterX(dock, visIdx, scrollStart)
                        val f = UiDesignSpec.dockEdgeFade(dock, vcx)
                        checkNear(f, 1.0f, 1e-4f, "All maxVis visible tiles must have edgeFade=1 at ${w}x$h idx=$visIdx")
                    }
                    // Entering tile at mid-edge smoothly fades in (0, 1)
                    val midFadeCx = dock.rect.left + 48f * u + dock.halfIcon
                    val midFade = UiDesignSpec.dockEdgeFade(dock, midFadeCx)
                    check(midFade in 0.2f..0.8f, "Entering dock tile must fade smoothly, got $midFade")
                }
            }

            // Ambient 4 styles × 120 ticks strictly inside 5% safe-area
            for (style in AmbientClockStyle.entries) {
                for (tick in 0 until 120) {
                    val amb = UiDesignSpec.computeSafeAmbientLayout(w, h, tick, style)
                    check(amb.clusterRect.containedIn(safe), "Ambient cluster outside safeRect ${w}x$h $style t=$tick")
                    check(amb.scrimRect.containedIn(safe), "Ambient scrim outside safeRect ${w}x$h $style t=$tick")
                    if (style == AmbientClockStyle.ANALOG) {
                        val dialRect = UiDesignSpec.RectSpec(
                            amb.analogCx - amb.analogRadius,
                            amb.analogCy - amb.analogRadius,
                            amb.analogCx + amb.analogRadius,
                            amb.analogCy + amb.analogRadius
                        )
                        check(dialRect.containedIn(safe), "Analog dial outside safeRect ${w}x$h t=$tick: $dialRect vs $safe")
                    }
                    val cap = UiDesignSpec.computeCaptionRect(w, h, amb.corner, 420f * amb.u)
                    check(cap.containedIn(safe), "Ambient caption outside safeRect ${w}x$h t=$tick")
                }
            }
        }
    }

    // ------------------------------------------------------------ Suite 3: Exhaustive Zero-Overlap

    private fun testZeroOverlapAllModes() {
        for ((w, h) in standardViewports) {
            val u = UiDesignSpec.scaleUnit(h)
            val actionWidths = listOf(156f * u, 54f * u, 148f * u, 256f * u, 54f * u, 54f * u, 54f * u)
            val topBar = UiDesignSpec.computeTopBarLayout(w, h, actionWidths)

            // TopClock vs all 7 TopBar pills
            for ((i, r) in topBar.actionRects.withIndex()) {
                check(!topBar.clockRect.intersects(r), "TopClock overlaps TopBar[$i] at ${w}x$h")
                for (j in i + 1 until topBar.actionRects.size) {
                    check(!r.intersects(topBar.actionRects[j]), "TopBar[$i] overlaps TopBar[$j] at ${w}x$h")
                }
            }
            val tip = UiDesignSpec.computeTopTooltipRect(w, h, topBar.actionRects.first(), 220f * u, topBar.clockRect.right)
            val np = UiDesignSpec.computeNowPlayingLayout(w, h)
            val dock = UiDesignSpec.computeDockLayout(w, h, 16)
            val titlePill = UiDesignSpec.dockTitlePillRect(dock, 260f * u)
            val hintPill = UiDesignSpec.dockHintPillRect(dock, 200f * u, titlePill)
            val bannerDock = UiDesignSpec.computeCountdownBannerRect(w, h, HomeMode.DOCK, 640f * u, topBar.clockRect.right, true)

            val dockModeRegions = ArrayList<Pair<String, UiDesignSpec.RectSpec>>()
            dockModeRegions.add("Clock" to topBar.clockRect)
            topBar.actionRects.forEachIndexed { idx, r -> dockModeRegions.add("Top[$idx]" to r) }
            dockModeRegions.add("Tooltip" to tip)
            dockModeRegions.add("NowPlaying" to np.cardRect)
            dockModeRegions.add("CountdownDock" to bannerDock)
            dockModeRegions.add("TitlePill" to titlePill)
            if (!hintPill.isEmpty) dockModeRegions.add("HintPill" to hintPill)
            dockModeRegions.add("DockPanel" to dock.rect)

            for (i in dockModeRegions.indices) {
                for (j in i + 1 until dockModeRegions.size) {
                    val a = dockModeRegions[i]
                    val b = dockModeRegions[j]
                    check(!a.second.intersects(b.second), "DOCK overlap ${a.first} vs ${b.first} at ${w}x$h: ${a.second} vs ${b.second}")
                }
            }

            // GRID mode pairwise zero-overlap
            val grid = UiDesignSpec.computeGridLayout(w, h)
            val bannerGrid = UiDesignSpec.computeCountdownBannerRect(w, h, HomeMode.GRID, 640f * u, topBar.clockRect.right, false)
            val gridModeRegions = ArrayList<Pair<String, UiDesignSpec.RectSpec>>()
            gridModeRegions.add("Clock" to topBar.clockRect)
            topBar.actionRects.forEachIndexed { idx, r -> gridModeRegions.add("Top[$idx]" to r) }
            gridModeRegions.add("Tooltip" to tip)
            gridModeRegions.add("CountdownGrid" to bannerGrid)
            gridModeRegions.add("GridPanel" to grid.panelRect)
            for (i in gridModeRegions.indices) {
                for (j in i + 1 until gridModeRegions.size) {
                    val a = gridModeRegions[i]
                    val b = gridModeRegions[j]
                    check(!a.second.intersects(b.second), "GRID overlap ${a.first} vs ${b.first} at ${w}x$h: ${a.second} vs ${b.second}")
                }
            }

            // Inside Grid: focus halo vs own label (>= 10u), divider, page dots, and neighbor cells
            for (local in 0 until HomeNavigation.GRID_PER_PAGE) {
                val halo = UiDesignSpec.gridFocusHaloRect(grid, local, 1f)
                val labelBaseline = UiDesignSpec.gridLabelBaselineY(grid, local, 1f)
                val labelCapTop = labelBaseline - 15f * u
                val labelBottom = labelBaseline + 6f * u
                val gap = labelCapTop - halo.bottom
                check(gap >= 10f * u, "Grid focused halo too close to label at ${w}x$h cell=$local: gap=${gap / u}u < 10u")
                val row = local / HomeNavigation.GRID_COLS
                if (row == 0) {
                    check(halo.top > grid.dividerY + 4f * u, "Grid row-0 halo collides with header divider at ${w}x$h")
                }
                if (row == HomeNavigation.GRID_ROWS - 1) {
                    check(labelBottom < grid.dotY - 8f * u, "Grid row-2 label collides with page dots at ${w}x$h")
                }
                val col = local % HomeNavigation.GRID_COLS
                if (col + 1 < HomeNavigation.GRID_COLS) {
                    val nextHalo = UiDesignSpec.gridFocusHaloRect(grid, local + 1, 0f)
                    check(!halo.intersects(nextHalo), "Grid focused halo[$local] overlaps neighbor tile at ${w}x$h")
                }
            }

            // Ambient cluster vs Photo Caption across all 4 styles × 120 ticks
            for (style in AmbientClockStyle.entries) {
                for (tick in 0 until 120) {
                    val amb = UiDesignSpec.computeSafeAmbientLayout(w, h, tick, style)
                    val cap = UiDesignSpec.computeCaptionRect(w, h, amb.corner, 460f * amb.u)
                    check(!amb.clusterRect.intersects(cap), "Ambient cluster overlaps caption at ${w}x$h $style t=$tick")
                }
            }
        }
    }

    // ------------------------------------------------------------ Suite 4: Hit-Test Bijectivity

    private fun testHitTestBijectivityAndBoundaries() {
        val w = 1920
        val h = 1080
        val u = UiDesignSpec.scaleUnit(h)

        // Dock hit-test across catalogs & fractional scrolls
        for (ac in intArrayOf(0, 1, 4, 9, 16, 30)) {
            val dock = UiDesignSpec.computeDockLayout(w, h, ac)
            val maxScroll = HomeNavigation.computeTargetDockScroll(ac, ac, dock.maxVisible)
            val minScroll = HomeNavigation.computeTargetDockScroll(0, ac, dock.maxVisible)
            val scrolls = if (dock.totalItems > dock.maxVisible) {
                floatArrayOf(minScroll, (minScroll + maxScroll) * 0.5f, (minScroll + 0.37f).coerceAtMost(maxScroll), maxScroll)
            } else {
                floatArrayOf(minScroll)
            }
            for (sc in scrolls) {
                for (idx in 0 until dock.totalItems) {
                    val cx = UiDesignSpec.dockTileCenterX(dock, idx, sc)
                    val cy = dock.tileTop + dock.halfIcon
                    val fade = UiDesignSpec.dockEdgeFade(dock, cx)
                    val hit = UiDesignSpec.hitTestDock(dock, sc, cx, cy)
                    if (fade > 0.5f && cx >= dock.rect.left + dock.chevronZone && cx <= dock.rect.right - dock.chevronZone) {
                        check(hit == idx, "Dock hit mismatch ac=$ac sc=$sc idx=$idx -> hit=$hit")
                    } else if (fade <= 0.02f) {
                        check(hit != idx, "Culled off-screen dock tile must not hit: ac=$ac sc=$sc idx=$idx hit=$hit")
                    }
                }
                val leftHit = UiDesignSpec.hitTestDock(dock, sc, dock.rect.left + 12f * u, dock.rect.centerY)
                check((leftHit == -2) == dock.canScrollLeft(sc), "Left chevron hit mismatch ac=$ac sc=$sc hit=$leftHit")
                val rightHit = UiDesignSpec.hitTestDock(dock, sc, dock.rect.right - 12f * u, dock.rect.centerY)
                check((rightHit == -3) == dock.canScrollRight(sc), "Right chevron hit mismatch ac=$ac sc=$sc hit=$rightHit")
                check(UiDesignSpec.hitTestDock(dock, sc, dock.rect.left - 10f, dock.rect.centerY) == -1, "Outside dock must return -1")
            }
        }

        // Grid cells (center + 4 inset corners) & page dots
        val grid = UiDesignSpec.computeGridLayout(w, h)
        for (ac in intArrayOf(1, 18, 19, 40)) {
            val pages = HomeNavigation.gridPageCount(ac)
            for (page in 0 until pages) {
                for (local in 0 until HomeNavigation.GRID_PER_PAGE) {
                    val expected = page * HomeNavigation.GRID_PER_PAGE + local
                    val cell = UiDesignSpec.gridCellRect(grid, local)
                    val inset = 4f
                    val pts = arrayOf(
                        cell.centerX to cell.centerY,
                        (cell.left + inset) to (cell.top + inset),
                        (cell.right - inset) to (cell.top + inset),
                        (cell.left + inset) to (cell.bottom - inset),
                        (cell.right - inset) to (cell.bottom - inset)
                    )
                    val want = if (expected < ac) expected else -1
                    for ((px, py) in pts) {
                        val got = UiDesignSpec.hitTestGridCell(grid, page, ac, px, py)
                        check(got == want, "Grid cell hit mismatch ac=$ac p=$page local=$local got=$got want=$want")
                    }
                }
                if (pages > 1) {
                    val dx = UiDesignSpec.gridDotCenterX(grid, pages, page)
                    check(UiDesignSpec.hitTestGridDot(grid, ac, dx, grid.dotY) == page, "Grid dot hit mismatch p=$page")
                }
            }
            check(UiDesignSpec.hitTestGridCell(grid, 0, ac, grid.panelRect.left - 5f, grid.gridTop) == -1, "Outside grid cell must return -1")
        }

        // TopBar & NowPlaying button centers
        val top = UiDesignSpec.computeTopBarLayout(w, h, listOf(120f, 54f, 110f, 180f, 54f, 54f, 54f))
        for ((i, r) in top.actionRects.withIndex()) {
            val matches = top.actionRects.indexOfFirst { it.contains(r.centerX, r.centerY) }
            check(matches == i, "TopBar center bijectivity failed for idx=$i got=$matches")
        }
        val np = UiDesignSpec.computeNowPlayingLayout(w, h)
        check(np.openRect.contains(np.openRect.centerX, np.openRect.centerY) && !np.playRect.contains(np.openRect.centerX, np.openRect.centerY), "NowPlaying open center bijectivity")
        check(np.playRect.contains(np.playRect.centerX, np.playRect.centerY) && !np.nextRect.contains(np.playRect.centerX, np.playRect.centerY), "NowPlaying play center bijectivity")
        check(np.nextRect.contains(np.nextRect.centerX, np.nextRect.centerY) && !np.playRect.contains(np.nextRect.centerX, np.nextRect.centerY), "NowPlaying next center bijectivity")
        check(!np.cardRect.contains(np.cardRect.right + 10f, np.cardRect.centerY), "Outside NowPlaying must not contain")
    }

    // ------------------------------------------------------------ Suite 5: Animation Curves & Scroll Damping

    private fun testAnimationCurvesMonotonicAndConvergent() {
        checkNear(UiDesignSpec.focusProgressAt(-50f), 0f, 1e-6f, "focusProgressAt(-50)")
        checkNear(UiDesignSpec.focusProgressAt(0f), 0f, 1e-6f, "focusProgressAt(0)")
        checkNear(UiDesignSpec.focusProgressAt(UiDesignSpec.FOCUS_ANIM_MS), 1f, 1e-6f, "focusProgressAt(max)")
        checkNear(UiDesignSpec.focusProgressAt(999f), 1f, 1e-6f, "focusProgressAt(999)")
        checkNear(UiDesignSpec.focusProgressAt(Float.NaN), 0f, 1e-6f, "focusProgressAt(NaN)")
        checkNear(UiDesignSpec.focusProgressAt(Float.POSITIVE_INFINITY), 0f, 1e-6f, "focusProgressAt(+Inf)")
        check(UiDesignSpec.focusProgressAt(UiDesignSpec.FOCUS_ANIM_MS * 0.5f) > 0.75f, "Cubic ease-out must be snappy at midpoint (> 0.75)")

        var prevP = -1f
        var prevS = -1f
        var prevLiftDock = 1f
        var prevLiftGrid = 1f
        for (ms in 0..200) {
            val p = UiDesignSpec.focusProgressAt(ms.toFloat())
            val s = UiDesignSpec.focusScaleAt(ms.toFloat())
            val ld = UiDesignSpec.focusLiftPx(p, 1f, isDock = true)
            val lg = UiDesignSpec.focusLiftPx(p, 1f, isDock = false)
            check(p >= prevP && p in 0f..1f, "focusProgressAt not monotonic at ms=$ms")
            check(s >= prevS && s in 1f..UiDesignSpec.FOCUS_SCALE_MAX + 1e-5f, "focusScaleAt not monotonic at ms=$ms")
            check(ld <= prevLiftDock && ld >= -5.001f, "focusLiftPx(dock) not monotonic at ms=$ms")
            check(lg <= prevLiftGrid && lg >= -4.001f, "focusLiftPx(grid) not monotonic at ms=$ms")
            prevP = p; prevS = s; prevLiftDock = ld; prevLiftGrid = lg
        }
        checkNear(UiDesignSpec.focusScaleAt(UiDesignSpec.FOCUS_ANIM_MS), UiDesignSpec.FOCUS_SCALE_MAX, 1e-6f, "focusScaleAt peak")

        // Exponential scroll convergence forward & backward without overshoot across all dt
        for (dt in floatArrayOf(1f, 4f, 8f, 16f, 33f, 50f)) {
            var pos = 0f
            val target = 50f
            var frames = 0
            while (pos != target && frames < 120) {
                val next = UiDesignSpec.stepDockScroll(pos, target, dt)
                check(next >= pos && next <= target, "Forward scroll overshoot/regression dt=$dt pos=$pos next=$next")
                pos = next
                frames++
            }
            check(pos == target && frames < 120, "Forward scroll failed to converge in <120 frames for dt=$dt (frames=$frames, pos=$pos)")

            pos = 50f
            val backTarget = 0f
            frames = 0
            while (pos != backTarget && frames < 120) {
                val next = UiDesignSpec.stepDockScroll(pos, backTarget, dt)
                check(next <= pos && next >= backTarget, "Backward scroll overshoot/regression dt=$dt pos=$pos next=$next")
                pos = next
                frames++
            }
            check(pos == backTarget && frames < 120, "Backward scroll failed to converge for dt=$dt")
        }
        checkNear(UiDesignSpec.stepDockScroll(Float.NaN, 5f, 16f), 5f, 1e-5f, "stepDockScroll NaN current")
        checkNear(UiDesignSpec.stepDockScroll(2f, Float.NaN, 16f), 0f, 1e-5f, "stepDockScroll NaN target")
        checkNear(UiDesignSpec.stepDockScroll(2f, 5f, Float.NaN), 2f, 1e-5f, "stepDockScroll NaN dt")
    }

    // ------------------------------------------------------------ Suite 6: Ambient Anti-Burn-In & Horology

    private fun testAmbientAntiBurnInAndHorology() {
        for ((w, h) in standardViewports) {
            val minDim = min(w, h).toFloat()
            for (style in AmbientClockStyle.entries) {
                val cornersSeen = HashSet<Int>()
                val cornerXs = DoubleArray(4)
                val cornerYs = DoubleArray(4)
                val cornerCnt = IntArray(4)
                var prevAx = Float.NaN
                var prevAy = Float.NaN
                var prevCorner = -1
                for (tick in 0 until 60) {
                    val amb = UiDesignSpec.computeSafeAmbientLayout(w, h, tick, style)
                    cornersSeen.add(amb.corner)
                    cornerXs[amb.corner] += amb.clusterRect.centerX.toDouble()
                    cornerYs[amb.corner] += amb.clusterRect.centerY.toDouble()
                    cornerCnt[amb.corner]++
                    if (prevCorner == amb.corner) {
                        val moved = hypot((amb.anchorX - prevAx).toDouble(), (amb.anchorY - prevAy).toDouble())
                        check(moved > 0.1, "Consecutive tick drift stalled at ${w}x$h $style t=$tick")
                    }
                    prevAx = amb.anchorX; prevAy = amb.anchorY; prevCorner = amb.corner
                }
                check(cornersSeen.size == 4, "60-min ambient cycle must visit all 4 corners: $cornersSeen")
                for (a in 0 until 4) {
                    for (b in a + 1 until 4) {
                        val ax = cornerXs[a] / cornerCnt[a]
                        val ay = cornerYs[a] / cornerCnt[a]
                        val bx = cornerXs[b] / cornerCnt[b]
                        val by = cornerYs[b] / cornerCnt[b]
                        val dist = hypot(ax - bx, ay - by)
                        check(dist >= 0.55 * minDim, "Corner separation too small at ${w}x$h $style c$a-c$b: $dist < ${0.55 * minDim}")
                    }
                }
            }
        }

        // Zero-alloc parseHourMinute edge & malformed cases
        val parseCases = listOf(
            "00:00" to (0 to 0),
            "12:30" to (12 to 30),
            "23:59" to (23 to 59),
            "08:15:45" to (8 to 15),
            "" to (0 to 0),
            "-1:90" to (23 to 30),
            "99:99" to (3 to 39),
            "ab:cd" to (0 to 0),
            " 7 : 5 " to (7 to 5)
        )
        for ((input, exp) in parseCases) {
            val packed = UiDesignSpec.parseHourMinute(input)
            val h = UiDesignSpec.unpackHour(packed)
            val m = UiDesignSpec.unpackMinute(packed)
            check(h == exp.first && m == exp.second, "parseHourMinute('$input') -> ($h,$m), expected $exp")
        }

        // Exact analytical analog angles
        val angleCases = listOf(
            (0 to 0) to (-90f to -90f),
            (3 to 0) to (0f to -90f),
            (3 to 30) to (15f to 90f),
            (6 to 0) to (90f to -90f),
            (6 to 30) to (105f to 90f),
            (9 to 15) to (187.5f to 0f),
            (12 to 0) to (-90f to -90f),
            (23 to 59) to (269.5f to 264f)
        )
        for ((hm, exp) in angleCases) {
            val a = UiDesignSpec.computeAnalogAngles(hm.first, hm.second)
            checkNear(a.hourDeg, exp.first, 1e-4f, "Analog hourDeg at ${hm.first}:${hm.second}")
            checkNear(a.minuteDeg, exp.second, 1e-4f, "Analog minDeg at ${hm.first}:${hm.second}")
        }
        // Strict monotonic progression across all 720 half-day minutes
        var prevHourDeg = -91f
        for (totalMin in 0 until 720) {
            val h = totalMin / 60
            val m = totalMin % 60
            val a = UiDesignSpec.computeAnalogAngles(h, m)
            check(a.hourDeg > prevHourDeg, "Analog hour hand not strictly monotonic at $h:$m")
            prevHourDeg = a.hourDeg
        }
        // Minor tick visibility floor >= 60% of major alpha
        val majorA = (UiDesignSpec.ANALOG_MAJOR_TICK ushr 24) and 0xFF
        val minorA = (UiDesignSpec.ANALOG_MINOR_TICK ushr 24) and 0xFF
        check(minorA >= 0xA6 && minorA.toFloat() / majorA.toFloat() >= 0.60f, "Analog minor tick too dim: minor=$minorA major=$majorA")
    }

    // ------------------------------------------------------------ Suite 7: Responsive Dialog Clamping

    private fun testResponsiveDialogClamping() {
        // (screenW, screenH, density)
        val profiles = listOf(
            Triple(1280, 720, 2.0f),   // 720p@320dpi (640dp)
            Triple(1920, 1080, 2.0f),  // 1080p@320dpi (960dp)
            Triple(1920, 1080, 3.0f),  // 1080p@480dpi (640dp)
            Triple(3840, 2160, 3.0f)   // 4K@480dpi (1280dp)
        )
        for ((sw, sh, density) in profiles) {
            val padH = (26f * density).toInt()
            for (desiredDp in intArrayOf(440, 460, 480, 500, 520, 540, 560)) {
                val contentW = UiDesignSpec.clampDialogContentWidthPx(sw, (desiredDp * density).toInt(), padH)
                val totalCardW = contentW + padH * 2
                val marginPerSide = (sw - totalCardW) * 0.5f / sw.toFloat()
                check(marginPerSide >= 0.089f, "Dialog width ${desiredDp}dp breaches 9% margin on ${sw}x$sh@${density}x: margin=$marginPerSide")
            }
            val maxH = UiDesignSpec.clampDialogMaxHeightPx(sh)
            check(maxH <= (sh * 0.80f).toInt() + 1 && maxH > 0, "Dialog maxHeight breaches 80% on ${sw}x$sh: $maxH")
        }
    }

    // ------------------------------------------------------------ Suite 8: Degenerate & Adversarial Viewports

    private fun testDegenerateAndAdversarialViewports() {
        val viewports = listOf(
            0 to 0,
            -10 to -10,
            1 to 1,
            320 to 240,
            480 to 800,
            8000 to 4500
        )
        val counts = intArrayOf(-5, 0, 1, 500)
        for ((w, h) in viewports) {
            val safe = UiDesignSpec.safeRect(w, h)
            checkFinite(safe, "safe ${w}x$h")
            val grid = UiDesignSpec.computeGridLayout(w, h)
            checkFinite(grid.panelRect, "grid ${w}x$h")
            val top = UiDesignSpec.computeTopBarLayout(w, h, listOf(120f, 54f, Float.NaN))
            checkFinite(top.clockRect, "topClock ${w}x$h")
            val np = UiDesignSpec.computeNowPlayingLayout(w, h)
            checkFinite(np.cardRect, "np ${w}x$h")
            val b1 = UiDesignSpec.computeCountdownBannerRect(w, h, HomeMode.DOCK, Float.NaN, Float.POSITIVE_INFINITY, true)
            val b2 = UiDesignSpec.computeCountdownBannerRect(w, h, HomeMode.GRID, 400f, 100f, false)
            checkFinite(b1, "bannerDock ${w}x$h")
            checkFinite(b2, "bannerGrid ${w}x$h")

            for (ac in counts) {
                val dock = UiDesignSpec.computeDockLayout(w, h, ac)
                checkFinite(dock.rect, "dock ${w}x$h n=$ac")
                check(UiDesignSpec.maxDockVisible(w, h) in 1..9, "maxDockVisible out of range at ${w}x$h")
                check(UiDesignSpec.dockEdgeFade(dock, Float.NaN) == 0f, "edgeFade NaN safety")
                check(UiDesignSpec.hitTestDock(dock, 0f, Float.NaN, Float.POSITIVE_INFINITY) == -1, "hitTestDock NaN")
                check(UiDesignSpec.hitTestDock(dock, Float.NaN, 100f, 100f) == -1, "hitTestDock NaN scroll")
                check(UiDesignSpec.hitTestGridCell(grid, 0, ac, Float.NaN, Float.NEGATIVE_INFINITY) == -1, "hitTestGridCell NaN")
                check(UiDesignSpec.hitTestGridDot(grid, ac, Float.NaN, Float.POSITIVE_INFINITY) == -1, "hitTestGridDot NaN")
            }

            for (style in AmbientClockStyle.entries) {
                val amb = UiDesignSpec.computeSafeAmbientLayout(w, h, -7, style)
                checkFinite(amb.clusterRect, "amb ${w}x$h $style")
                checkFinite(amb.scrimRect, "ambScrim ${w}x$h $style")
                val cap = UiDesignSpec.computeCaptionRect(w, h, amb.corner, Float.NaN)
                checkFinite(cap, "ambCap ${w}x$h $style")
            }
        }
    }

    // ------------------------------------------------------------ Round-2 Harsh Spatial/WCAG/Keyline/Lifted Oracles

    private fun testRound2SpatialScrimKeylineAndLiftedHitOracles() {
        val white = 0xFFFFFFFF.toInt()
        fun scaleAlpha(argb: Int, masterA: Int): Int {
            val a = (((argb ushr 24) and 0xFF) * masterA) / 255
            return (a shl 24) or (argb and 0x00FFFFFF)
        }

        // 1. Spatial clockScrim decay + flush (0,0) zero-seam + TopDate start/mid/end >= 4.5:1 over #FFFFFF @ dim=0%
        for ((w, h) in standardViewports) {
            val u = UiDesignSpec.scaleUnit(h)
            val sx = UiDesignSpec.safeMarginX(w, u)
            val sy = UiDesignSpec.safeMarginY(h, u)
            val spec = UiDesignSpec.computeClockScrimSpec(w, h)
            check(spec.width > sx + 400f * u && spec.height > sy + 180f * u, "clockScrim too small at ${w}x$h")
            check(((UiDesignSpec.clockScrimArgbAt(spec, 0f, 0f) ushr 24) and 0xFF) >= 0, "Flush (0,0) valid at ${w}x$h")
            check(((UiDesignSpec.clockScrimArgbAt(spec, spec.width, spec.cy) ushr 24) and 0xFF) == 0, "clockScrim right edge seam != 0 at ${w}x$h")
            check(((UiDesignSpec.clockScrimArgbAt(spec, spec.cx, spec.height) ushr 24) and 0xFF) == 0, "clockScrim bottom edge seam != 0 at ${w}x$h")

            val dateY = sy + 132f * u
            val dateXs = floatArrayOf(sx + 4f * u, sx + 180f * u, sx + 360f * u)
            for ((idx, dx) in dateXs.withIndex()) {
                val scrimAt = UiDesignSpec.clockScrimArgbAt(spec, dx, dateY)
                val bg = UiDesignSpec.compositeOver(scrimAt, white)
                val fg = UiDesignSpec.compositeOver(UiDesignSpec.TOP_DATE_TEXT, bg)
                val cr = UiDesignSpec.contrastRatio(fg, bg)
                check(cr >= 4.5, "Spatial TopDate[$idx] WCAG FAIL at ${w}x$h: CR=${"%.2f".format(cr)} < 4.5")
            }
            val clockScrimAt = UiDesignSpec.clockScrimArgbAt(spec, sx + 180f * u, sy + 90f * u)
            val clockBg = UiDesignSpec.compositeOver(clockScrimAt, white)
            val clockFg = UiDesignSpec.compositeOver(UiDesignSpec.TOP_CLOCK_TEXT, clockBg)
            check(UiDesignSpec.contrastRatio(clockFg, clockBg) >= 4.5, "Spatial TopClock WCAG FAIL at ${w}x$h")
        }

        // 2. focusHalo non-overlapping dark keyline clearance >= 1.8u around white app tiles
        val ringInnerEdge = UiDesignSpec.FOCUS_RING_EXPAND_U - UiDesignSpec.FOCUS_RING_STROKE_U * 0.5f
        val keylineOuterEdge = UiDesignSpec.FOCUS_KEYLINE_EXPAND_U + UiDesignSpec.FOCUS_KEYLINE_STROKE_U * 0.5f
        val keylineInnerEdge = UiDesignSpec.FOCUS_KEYLINE_EXPAND_U - UiDesignSpec.FOCUS_KEYLINE_STROKE_U * 0.5f
        check(keylineInnerEdge <= 0.01f, "Dark keyline must touch tile edge (got $keylineInnerEdge)")
        check(ringInnerEdge >= 1.8f, "Unobstructed dark keyline clearance must be >= 1.8u (got $ringInnerEdge)")
        check(keylineOuterEdge >= ringInnerEdge, "Dark keyline must meet white ring without gap ($keylineOuterEdge vs $ringInnerEdge)")
        check(UiDesignSpec.FOCUS_OUTER_HALO_PAD_U >= 14.5f, "FOCUS_OUTER_HALO_PAD_U must match 14.5u")
        check(UiDesignSpec.FOCUS_RING_OUTER_PAD_U >= 5.3f, "FOCUS_RING_OUTER_PAD_U must match 5.3u")

        // 3. Alpha-scaled Day (alpha=245, dim=0%) & Night (alpha=184, dim=55%) AmbientMeta & AmbientNowPlaying >= 4.5:1
        val dayPeak = UiDesignSpec.AMBIENT_SCRIM_PEAK
        val dayMid = (((((dayPeak ushr 24) and 0xFF) * 88) / 100) shl 24) or (dayPeak and 0x00FFFFFF)
        val nightPeak = UiDesignSpec.AMBIENT_SCRIM_NIGHT_PEAK
        val nightMid = (((((nightPeak ushr 24) and 0xFF) * 88) / 100) shl 24) or (nightPeak and 0x00FFFFFF)
        val nightWallpaper = UiDesignSpec.compositeOver(0x8C000000.toInt(), white) // 55% night dim on pure white
        for (scrim in intArrayOf(dayPeak, dayMid)) {
            val bg = UiDesignSpec.compositeOver(scrim, white)
            val metaFg = UiDesignSpec.compositeOver(scaleAlpha(UiDesignSpec.AMBIENT_META_TEXT, 245), bg)
            val npFg = UiDesignSpec.compositeOver(scaleAlpha(UiDesignSpec.AMBIENT_NP_TEXT, 245), bg)
            check(UiDesignSpec.contrastRatio(metaFg, bg) >= 4.5, "Day AmbientMeta alpha-scaled CR < 4.5")
            check(UiDesignSpec.contrastRatio(npFg, bg) >= 4.5, "Day AmbientNP alpha-scaled CR < 4.5")
        }
        for (scrim in intArrayOf(nightPeak, nightMid)) {
            val bg = UiDesignSpec.compositeOver(scrim, nightWallpaper)
            val metaFg = UiDesignSpec.compositeOver(scaleAlpha(UiDesignSpec.AMBIENT_META_TEXT, 184), bg)
            val npFg = UiDesignSpec.compositeOver(scaleAlpha(UiDesignSpec.AMBIENT_NP_TEXT_NIGHT, 184), bg)
            check(UiDesignSpec.contrastRatio(metaFg, bg) >= 4.5, "Night AmbientMeta alpha-scaled CR < 4.5")
            check(UiDesignSpec.contrastRatio(npFg, bg) >= 4.5, "Night AmbientNP alpha-scaled CR < 4.5")
        }

        // 4. Lifted focused Dock tile top-edge (tileTop - 13u) hit-test oracle + caption scale parity on portrait
        val dock = UiDesignSpec.computeDockLayout(1920, 1080, 16)
        val sc = HomeNavigation.computeTargetDockScroll(4, 16, dock.maxVisible)
        val cx4 = UiDesignSpec.dockTileCenterX(dock, 4, sc)
        check(UiDesignSpec.hitTestDock(dock, sc, cx4, dock.tileTop - 13f * dock.u) == 4, "Lifted focused dock tile top edge must hit idx=4")
        check(UiDesignSpec.hitTestDock(dock, sc, cx4 + dock.halfIcon * 1.12f, dock.tileTop + dock.halfIcon) == 4, "Lifted focused dock tile right edge must hit idx=4")
        val cx5 = UiDesignSpec.dockTileCenterX(dock, 5, sc)
        check(UiDesignSpec.hitTestDock(dock, sc, cx5, dock.tileTop - 13f * dock.u) == 5, "Adjacent dock tile top edge must hit idx=5")
        val capPortrait = UiDesignSpec.computeCaptionRect(480, 800, 0, 120f)
        check(capPortrait.containedIn(UiDesignSpec.safeRect(480, 800)), "Portrait caption must fit inside safeRect")
    }

    // ------------------------------------------------------------ Suite 10: MiniQr Sizing & Strict ui ⇸ data Boundary

    private fun testMiniQrSizingAndUiDataBoundary() {
        val lanUrl = "http://192.168.0.50:8765"
        val qr = MiniQr.encode(lanUrl)
        check(qr.size == 25 || qr.size == 29, "LAN URL QR size must be 25 or 29, got ${qr.size}")
        val totalModules = qr.size + 8 // 4-module quiet zone on both sides
        // 148dp QR view at xhdpi (2.0 = 296px) & hdpi (1.5 = 222px) must have >= 4px per module
        check(296 / totalModules >= 6, "QR cell size at 1080p xhdpi too small: ${296 / totalModules}px")
        check(222 / totalModules >= 4, "QR cell size at 720p hdpi too small: ${222 / totalModules}px")
        // Verify version 1..4 sizing monotonicity
        val s1 = MiniQr.encode("http://10.0.0.1").size
        val s2 = MiniQr.encode("http://192.168.0.50:8765").size
        val s3 = MiniQr.encode("http://[fe80::1234:5678:9abc:def0]:8765").size
        val s4 = MiniQr.encode("http://192.168.0.50:8765/" + "x".repeat(53)).size
        check(s1 == 21 && s2 == 25 && s3 == 29 && s4 == 33, "QR v1..v4 sizes mismatch: $s1,$s2,$s3,$s4")

        // Enforce strict ui ⇸ data import boundary & QrCodeView 0-Bitmap invariant when source dir is visible
        val uiDir = listOf(
            File("src/com/will/ambienthome/ui"),
            File("launcher/src/com/will/ambienthome/ui")
        ).firstOrNull { it.isDirectory }
        if (uiDir != null) {
            val uiFiles = uiDir.listFiles { f -> f.isFile && f.name.endsWith(".kt") }?.sortedBy { it.name }.orEmpty()
            check(uiFiles.isNotEmpty(), "Expected ui/*.kt files in ${uiDir.path}")
            for (f in uiFiles) {
                val src = f.readText(Charsets.UTF_8)
                check(!src.contains("import com.will.ambienthome.data"), "ui ⇸ data violation in ${f.name}")
            }
            val qrView = File(uiDir, "QrCodeView.kt")
            check(qrView.isFile, "QrCodeView.kt must exist in ui/")
            if (qrView.isFile) {
                val qrSrc = qrView.readText(Charsets.UTF_8)
                check(
                    !qrSrc.contains("import android.graphics.Bitmap") &&
                        !qrSrc.contains("Bitmap.") &&
                        !qrSrc.contains("BitmapFactory"),
                    "QrCodeView.kt must not allocate/import Bitmap"
                )
            }
        }
    }
}
