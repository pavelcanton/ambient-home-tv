package com.will.ambienthome.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AmbientOverlayData
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.BootAutoLaunch
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.HomeNavigation
import com.will.ambienthome.model.MiniQr
import com.will.ambienthome.model.NowPlayingState
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.TopAction
import com.will.ambienthome.model.WeatherIcon
import com.will.ambienthome.model.WeatherSnapshot
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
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

    private fun printTestFileSha256() {
        val f = listOfNotNull(
            resolveLauncherDir()?.let { File(it, "test/UiGeometryHardTest.kt") },
            File("test/UiGeometryHardTest.kt"),
            File("launcher/test/UiGeometryHardTest.kt")
        ).firstOrNull { it.isFile } ?: error("Cannot locate UiGeometryHardTest.kt for TEST_FILE_SHA256")
        val dig = MessageDigest.getInstance("SHA-256").digest(f.readBytes())
        println("TEST_FILE_SHA256=${dig.joinToString("") { "%02x".format(it) }}")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        printTestFileSha256()
        val onlyArg = args.firstOrNull { it.startsWith("--only=") }?.substringAfter("--only=")?.trim()
        if (!onlyArg.isNullOrEmpty()) {
            when (onlyArg) {
                "BUG-015" -> testBug015RepeatCountGuards()
                "BUG-016" -> testBug016SetAmbientModeBlackoutAndChromeAlpha()
                "UX-001" -> testUx001MediaTalkBackAccessibility()
                "BUG-017" -> testBug017WifiPillCacheKeyAndAtomicCommit()
                "BUG-018" -> testBug018TopBarShrunkRectsAndPillEllipsize()
                "BUG-019" -> testBug019NowPlayingBoundsAndEmptyButtons()
                "PERF-002" -> testPerf002HaloLruDockRetentionAndZeroAllocDraw()
                "BUG-064" -> testBug064UiVectorIconsGraphemeEllipsize()
                "PERF-003" -> testPerf003HardwareCanvasAndCachedAnimScale()
                "QW-UI-03" -> testQwUi03QuickControlsTopFocusAnchor()
                "QW-UI-05" -> testQwUi05NightCinemaVisualCoherence()
                "QW-FT-01" -> testQwFt01DockPinnedOnlyCanvasAndRenderer()
                "UX-003" -> testUx003TopTooltipClockClearanceAndSafeTop()
                "UX-004" -> testUx004WcagNightDim30AndTopClockBox()
                "BUG-035" -> testBug035DrawWifiIconMasterAlphaAndSingleScale()
                "BUG-036" -> testBug036SnapGraphemeIndexNoDanglingZwjOrSurrogate()
                "BUG-037" -> testBug037GlyphDrawablesAndroidContract()
                "BUG-027" -> testBug027OnHomePressedClearsBlackoutAndGuards()
                "BUG-028" -> testBug028CountdownPrecedenceAmbientWakeAndBootCancel()
                "BUG-031" -> testBug031PreserveFocusOnDockAllApps()
                "CONCURRENCY-025" -> testConcurrency025AnimScaleObserverAndVolatile()
                "BUG-029" -> testBug029HomeRendererDefensiveGuards()
                "BUG-030" -> testBug030WallpaperSurfaceViewHardening()
                "TEST-005" -> testTest005M15CoverageSuite()
                "MATH-003" -> testMath003DockTitlePillNarrowContainment()
                "MATH-004" -> testMath004ExtremeFloatOverflowGuards()
                "MATH-005" -> testMath005ContrastAlphaAndStrictParseHourMinute()
                "PERF-013" -> testPerf013ZeroFrameAllocsTopBarAndDockTitlePill()
                "PERF-014" -> testPerf014PrecomputedStarAndBezierCrescentMoon()
                "UX-QW-06" -> testUxQw06VectorDockGlass4kHaloCapSquareTopBarAndSettingsCap()
                else -> {
                    failed++
                    failures.add("Unknown --only target: $onlyArg")
                }
            }
            println("UiGeometryHardTest[$onlyArg]: passed=$passed failed=$failed")
            if (failures.isNotEmpty()) {
                for (f in failures.take(30)) println("  FAIL: $f")
                System.exit(1)
            }
            return
        }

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
        testLeanbackBannerManifestAndWebpContract()
        testMathOverflowAndNarrowViewportBounds()
        testBug015RepeatCountGuards()
        testBug016SetAmbientModeBlackoutAndChromeAlpha()
        testUx001MediaTalkBackAccessibility()
        testBug017WifiPillCacheKeyAndAtomicCommit()
        testBug018TopBarShrunkRectsAndPillEllipsize()
        testBug019NowPlayingBoundsAndEmptyButtons()
        testPerf002HaloLruDockRetentionAndZeroAllocDraw()
        testBug064UiVectorIconsGraphemeEllipsize()
        testPerf003HardwareCanvasAndCachedAnimScale()
        testQwUi03QuickControlsTopFocusAnchor()
        testQwUi05NightCinemaVisualCoherence()
        testQwFt01DockPinnedOnlyCanvasAndRenderer()
        testUx003TopTooltipClockClearanceAndSafeTop()
        testUx004WcagNightDim30AndTopClockBox()
        testBug035DrawWifiIconMasterAlphaAndSingleScale()
        testBug036SnapGraphemeIndexNoDanglingZwjOrSurrogate()
        testBug037GlyphDrawablesAndroidContract()
        testBug027OnHomePressedClearsBlackoutAndGuards()
        testBug028CountdownPrecedenceAmbientWakeAndBootCancel()
        testBug031PreserveFocusOnDockAllApps()
        testConcurrency025AnimScaleObserverAndVolatile()
        testBug029HomeRendererDefensiveGuards()
        testBug030WallpaperSurfaceViewHardening()
        testTest005M15CoverageSuite()
        testMath003DockTitlePillNarrowContainment()
        testMath004ExtremeFloatOverflowGuards()
        testMath005ContrastAlphaAndStrictParseHourMinute()
        testPerf013ZeroFrameAllocsTopBarAndDockTitlePill()
        testPerf014PrecomputedStarAndBezierCrescentMoon()
        testUxQw06VectorDockGlass4kHaloCapSquareTopBarAndSettingsCap()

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
            val peakA = (UiDesignSpec.CLOCK_SCRIM_PEAK ushr 24) and 0xFF
            check(spec.width > sx + 400f * u && spec.height > sy + 180f * u, "clockScrim too small at ${w}x$h")
            check(((UiDesignSpec.clockScrimArgbAt(spec, 0f, 0f) ushr 24) and 0xFF) == 0, "[TEST-014][TEST-016] Flush (0,0) zero-seam alpha must be 0 at ${w}x$h")
            check(((UiDesignSpec.clockScrimArgbAt(spec, spec.cx, spec.cy) ushr 24) and 0xFF) == peakA, "[TEST-014][TEST-016] clockScrim peak alpha mismatch at ${w}x$h")
            check(((UiDesignSpec.clockScrimArgbAt(spec, sx, sy) ushr 24) and 0xFF) in 1 until peakA, "[TEST-014][TEST-016] clockScrim intermediate decay at (sx,sy) out of range at ${w}x$h")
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

        // 5. V-37 & T1-1.3: dockTitlePillRect anchorX clamping & default centerX parity
        val pillDefault = UiDesignSpec.dockTitlePillRect(dock, 260f)
        val pillCenter = UiDesignSpec.dockTitlePillRect(dock, 260f, dock.rect.centerX)
        check(pillDefault == pillCenter, "dockTitlePillRect default anchorX must equal dock.rect.centerX")
        val pillFarLeft = UiDesignSpec.dockTitlePillRect(dock, 260f, -999f)
        check(pillFarLeft.left >= dock.rect.left - 0.1f && pillFarLeft.right <= dock.rect.right + 0.1f, "dockTitlePillRect far-left must clamp inside dock")
        val pillFarRight = UiDesignSpec.dockTitlePillRect(dock, 260f, 99999f)
        check(pillFarRight.right <= dock.rect.right + 0.1f && pillFarRight.left >= dock.rect.left - 0.1f, "dockTitlePillRect far-right must clamp inside dock")
        val pillNan = UiDesignSpec.dockTitlePillRect(dock, 260f, Float.NaN)
        check(pillNan == pillDefault, "dockTitlePillRect NaN anchorX must fall back to centerX")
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

        // Enforce strict ui ⇸ data import boundary & QrCodeView 0-Bitmap invariant (NEVER silently skip!)
        val uiDir = resolveUiSourceDir()
        check(uiDir != null && uiDir.isDirectory, "[TEST-014][TEST-015] Cannot locate launcher/src/com/will/ambienthome/ui (refusing silent skip)")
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

    internal fun resolveLauncherDir(): File? {
        System.getProperty("ambient.repo.root")?.takeIf { it.isNotBlank() }?.let { prop ->
            val f = File(prop)
            return listOf(File(f, "launcher"), f).firstOrNull { File(it, "src/com/will/ambienthome/ui").isDirectory }
        }
        val candidates = ArrayList<File>()
        System.getenv("AMBIENT_REPO_ROOT")?.takeIf { it.isNotBlank() }?.let { env ->
            candidates.add(File(env, "launcher")); candidates.add(File(env))
        }
        var cur: File? = File("").absoluteFile
        for (i in 0 until 10) {
            if (cur == null) break
            candidates.add(File(cur, "launcher")); candidates.add(cur)
            cur = cur.parentFile
        }
        val codeDir = try {
            UiGeometryHardTest::class.java.protectionDomain?.codeSource?.location?.toURI()?.let { File(it) }
        } catch (_: Exception) { null }
        var c2 = codeDir
        for (i in 0 until 10) {
            if (c2 == null) break
            candidates.add(File(c2, "launcher")); candidates.add(c2)
            c2 = c2.parentFile
        }
        return candidates.firstOrNull { File(it, "src/com/will/ambienthome/ui").isDirectory }
    }

    internal fun resolveUiSourceDir(): File? {
        System.getProperty("ambient.ui.dir")?.takeIf { it.isNotBlank() }?.let { prop ->
            val explicit = File(prop)
            return if (explicit.isDirectory) explicit else null
        }
        return resolveLauncherDir()?.let { File(it, "src/com/will/ambienthome/ui") }?.takeIf { it.isDirectory }
    }

    private fun testLeanbackBannerManifestAndWebpContract() {
        val launcherDir = resolveLauncherDir()
        val manifestFile = listOfNotNull(
            launcherDir?.let { File(it, "AndroidManifest.xml") },
            File("AndroidManifest.xml"),
            File("launcher/AndroidManifest.xml"),
            File("../AndroidManifest.xml")
        ).firstOrNull { it.isFile }
        check(manifestFile != null, "[FEAT-001] AndroidManifest.xml must be located")
        if (manifestFile != null) {
            val xml = manifestFile.readText(Charsets.UTF_8)
            check(xml.contains("android:banner=\"@drawable/tv_banner\""), "[FEAT-001] AndroidManifest.xml must declare android:banner=\"@drawable/tv_banner\"")
        }

        val bannerFile = listOfNotNull(
            launcherDir?.let { File(it, "res/drawable-xhdpi/tv_banner.webp") },
            File("res/drawable-xhdpi/tv_banner.webp"),
            File("launcher/res/drawable-xhdpi/tv_banner.webp"),
            File("../res/drawable-xhdpi/tv_banner.webp")
        ).firstOrNull { it.isFile }
        check(bannerFile != null, "[FEAT-001] res/drawable-xhdpi/tv_banner.webp must exist")
        if (bannerFile != null) {
            val b = bannerFile.readBytes()
            check(b.size in 100..8192, "[FEAT-001] tv_banner.webp size must be in 100..8192 bytes, got ${b.size}")
            val riff = if (b.size >= 12) String(b, 0, 4, Charsets.US_ASCII) else ""
            val webp = if (b.size >= 12) String(b, 8, 4, Charsets.US_ASCII) else ""
            check(riff == "RIFF" && webp == "WEBP", "[FEAT-001] tv_banner.webp must have RIFF....WEBP header")
            if (b.size >= 12) {
                val u32 = { o: Int -> (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24) }
                check(u32(4) + 8 == b.size, "[FEAT-001] tv_banner.webp RIFF size must match exact file length")
                var pos = 12; var w = -1; var h = -1; var metaViolation = ""
                while (pos + 8 <= b.size) {
                    val fourcc = String(b, pos, 4, Charsets.US_ASCII)
                    val len = u32(pos + 4)
                    val pad = len + (len and 1)
                    if (len < 0 || pos + 8 + pad > b.size) { metaViolation = "MALFORMED_CHUNK"; break }
                    if (fourcc.equals("EXIF", true) || fourcc.equals("XMP ", true) || fourcc.equals("ICCP", true)) metaViolation = fourcc
                    if (fourcc == "VP8X") {
                        if (len < 10 || (b[pos + 8].toInt() and 0x2C) != 0) metaViolation = "VP8X_META"
                        else {
                            w = 1 + ((b[pos + 12].toInt() and 0xFF) or ((b[pos + 13].toInt() and 0xFF) shl 8) or ((b[pos + 14].toInt() and 0xFF) shl 16))
                            h = 1 + ((b[pos + 15].toInt() and 0xFF) or ((b[pos + 16].toInt() and 0xFF) shl 8) or ((b[pos + 17].toInt() and 0xFF) shl 16))
                        }
                    } else if (fourcc == "VP8 " && len >= 10 && (b[pos + 11].toInt() and 0xFF) == 0x9D && (b[pos + 12].toInt() and 0xFF) == 0x01 && (b[pos + 13].toInt() and 0xFF) == 0x2A) {
                        w = ((b[pos + 14].toInt() and 0xFF) or ((b[pos + 15].toInt() and 0xFF) shl 8)) and 0x3FFF
                        h = ((b[pos + 16].toInt() and 0xFF) or ((b[pos + 17].toInt() and 0xFF) shl 8)) and 0x3FFF
                    } else if (fourcc == "VP8L" && len >= 5 && (b[pos + 8].toInt() and 0xFF) == 0x2F) {
                        val bits = u32(pos + 9)
                        w = (bits and 0x3FFF) + 1
                        h = ((bits ushr 14) and 0x3FFF) + 1
                    }
                    pos += 8 + pad
                }
                check(metaViolation.isEmpty() && pos == b.size, "[FEAT-001] tv_banner.webp must have 0 EXIF/XMP/ICCP/VP8X metadata chunks (violation=$metaViolation)")
                check(w == 320 && h == 180, "[FEAT-001] tv_banner.webp dimensions must be 320x180, got ${w}x$h")
            }
        }
    }

    private fun testMathOverflowAndNarrowViewportBounds() {
        // [MATH-009][MATH-010] Signed 32-bit Int overflow protection across computeDockLayout, hitTestGridCell, clampDialogContentWidthPx
        val dockMax = UiDesignSpec.computeDockLayout(1920, 1080, Int.MAX_VALUE)
        check(dockMax.totalItems == Int.MAX_VALUE && dockMax.totalItems > 0, "[MATH-010] computeDockLayout(Int.MAX_VALUE) overflowed: ${dockMax.totalItems}")
        val grid = UiDesignSpec.computeGridLayout(1920, 1080)
        val cell0 = UiDesignSpec.gridCellRect(grid, 0)
        check(UiDesignSpec.hitTestGridCell(grid, 238609295, 20, cell0.centerX, cell0.centerY) == -1, "[MATH-010] hitTestGridCell huge page wraparound must return -1")
        check(UiDesignSpec.hitTestGridCell(grid, Int.MAX_VALUE, Int.MAX_VALUE, cell0.centerX, cell0.centerY) == -1, "[MATH-010] hitTestGridCell Int.MAX_VALUE page must return -1")
        check(UiDesignSpec.clampDialogContentWidthPx(1920, 600, Int.MAX_VALUE) == 1, "[MATH-010] clampDialogContentWidthPx(padH=Int.MAX_VALUE) must clamp to 1")
        check(UiDesignSpec.clampDialogContentWidthPx(Int.MAX_VALUE, 600, 52) == 600, "[MATH-010] clampDialogContentWidthPx(screenW=Int.MAX_VALUE) must return 600")

        // [MATH-011] Narrow & low-height viewport bounds without breaking standard 720p/1080p/4K geometry
        val tb640 = UiDesignSpec.computeTopBarLayout(640, 480, listOf(156f, 54f, 148f, 256f, 54f, 54f, 54f))
        check(tb640.actionRects.all { it.isEmpty || (it.left >= 0f && !it.intersects(tb640.clockRect)) }, "[MATH-011] 640x480 7-action TopBar overflow/overlap: ${tb640.actionRects}")
        for ((nw, nh) in listOf(640 to 480, 480 to 360, 320 to 240, 800 to 600)) {
            val safe = UiDesignSpec.safeRect(nw, nh)
            val tb = UiDesignSpec.computeTopBarLayout(nw, nh, listOf(156f, 54f, 148f, 256f, 54f, 54f, 54f))
            for ((i, r) in tb.actionRects.withIndex()) {
                checkFinite(r, "[MATH-011] narrow TopBar[$i] ${nw}x$nh")
                if (!r.isEmpty) {
                    check(r.left >= safe.left - 0.1f && r.left >= 0f && r.right <= safe.right + 0.1f, "[MATH-011] narrow TopBar[$i] out of safe bounds at ${nw}x$nh: $r vs $safe")
                    check(!r.intersects(tb.clockRect), "[MATH-011] narrow TopBar[$i] overlaps clockRect at ${nw}x$nh: $r vs ${tb.clockRect}")
                    for (j in i + 1 until tb.actionRects.size) {
                        check(!r.intersects(tb.actionRects[j]), "[MATH-011] narrow TopBar[$i] overlaps [$j] at ${nw}x$nh")
                    }
                }
            }
        }
        val dockLow = UiDesignSpec.computeDockLayout(1920, 120, 5)
        val pillLow = UiDesignSpec.dockTitlePillRect(dockLow, 260f)
        val safeLow = UiDesignSpec.safeRect(1920, 120)
        check(pillLow.isEmpty || (pillLow.top >= safeLow.top - 0.1f && pillLow.top >= 0f), "[MATH-011] dockTitlePillRect(1920x120) negative top: $pillLow")
    }

    // ------------------------------------------------------------ Wave 4.2D1 Reflection & Stub Helpers

    @Suppress("UNCHECKED_CAST")
    private fun <T> unsafeAlloc(cls: Class<T>): T {
        val unsafeCls = Class.forName("sun.misc.Unsafe")
        val f = unsafeCls.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        return unsafeCls.getMethod("allocateInstance", Class::class.java).invoke(unsafe, cls) as T
    }

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun getField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun hasField(target: Any, name: String): Boolean =
        target.javaClass.declaredFields.any { it.name == name }

    private fun readUiFile(name: String): String {
        val dir = resolveUiSourceDir() ?: error("Cannot resolve ui source dir")
        return File(dir, name).readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    private fun unwrapCause(t: Throwable): Throwable =
        if (t is InvocationTargetException && t.cause != null) t.cause!! else t

    private class RecordingHost : HomeCanvasView.Host {
        val launched = ArrayList<String>()
        val menus = ArrayList<String>()
        val topActions = ArrayList<TopAction>()
        val mediaButtons = ArrayList<Int>()
        val events = ArrayList<HomeCanvasView.HomeEvent>()
        val ambientUpdates = ArrayList<Boolean>()
        override fun onLaunch(entry: AppEntry) { launched.add(entry.packageName) }
        override fun onOpenAppMenu(entry: AppEntry) { menus.add(entry.packageName) }
        override fun onTopAction(action: TopAction) { topActions.add(action) }
        override fun onMediaAction(button: Int) { mediaButtons.add(button) }
        override fun onHomeEvent(event: HomeCanvasView.HomeEvent) { events.add(event) }
        override fun onRequestWallpaperBake(width: Int, height: Int) = Unit
        override fun onAmbientClockUpdate(active: Boolean, time: String, date: String, tickCount: Int) { ambientUpdates.add(active) }
    }

    private class FixedWidthTestPaint : Paint() {
        override fun measureText(text: String?): Float = (text?.length ?: 0) * 10f
        override fun breakText(text: String?, measureForwards: Boolean, maxWidth: Float, measuredWidth: FloatArray?): Int {
            val s = text ?: return 0
            val count = floor((maxWidth / 10f).toDouble()).toInt().coerceIn(0, s.length)
            if (measuredWidth != null && measuredWidth.isNotEmpty()) measuredWidth[0] = count * 10f
            return count
        }
    }

    // ------------------------------------------------------------ [BUG-015] Repeat-count guards in ambient & countdown

    private fun testBug015RepeatCountGuards() {
        val host = RecordingHost()
        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        setField(hcv, "host", host)
        setField(hcv, "ambientBlackout", false)
        setField(hcv, "countdownBanner", "")
        setField(hcv, "sleepTimer", SleepTimerState())
        setField(hcv, "suppressNextCenterKeyUp", false)

        val amb2 = HomeCanvasView::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("handleAmbientKey") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        val cd2 = HomeCanvasView::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("handleCountdownKey") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        check(amb2 != null, "[BUG-015] HomeCanvasView must expose isFirstPress-guarded handleAmbientKey(keyCode, isFirstPress)")
        check(cd2 != null, "[BUG-015] HomeCanvasView must expose isFirstPress-guarded handleCountdownKey(keyCode, isFirstPress)")

        if (amb2 != null) {
            host.events.clear()
            check(amb2.invoke(hcv, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, true) == true, "[BUG-015] ambient MEDIA_PLAY_PAUSE first press consumed")
            check(amb2.invoke(hcv, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, false) == true, "[BUG-015] ambient MEDIA_PLAY_PAUSE repeat consumed")
            check(amb2.invoke(hcv, KeyEvent.KEYCODE_MEDIA_NEXT, false) == true, "[BUG-015] ambient MEDIA_NEXT repeat consumed")
            check(amb2.invoke(hcv, KeyEvent.KEYCODE_MEDIA_PREVIOUS, false) == true, "[BUG-015] ambient MEDIA_PREVIOUS repeat consumed")
            check(amb2.invoke(hcv, KeyEvent.KEYCODE_DPAD_LEFT, true) == true, "[BUG-015] ambient DPAD_LEFT first press consumed")
            check(amb2.invoke(hcv, KeyEvent.KEYCODE_DPAD_LEFT, false) == true, "[BUG-015] ambient DPAD_LEFT repeat consumed")
            check(amb2.invoke(hcv, KeyEvent.KEYCODE_DPAD_RIGHT, true) == true, "[BUG-015] ambient DPAD_RIGHT first press consumed")
            check(amb2.invoke(hcv, KeyEvent.KEYCODE_DPAD_RIGHT, false) == true, "[BUG-015] ambient DPAD_RIGHT repeat consumed")
            check(amb2.invoke(hcv, KeyEvent.KEYCODE_DPAD_UP, false) == false, "[BUG-015] unhandled ambient key returns false")
            check(
                host.events == listOf(
                    HomeCanvasView.HomeEvent.MEDIA_PLAY_PAUSE,
                    HomeCanvasView.HomeEvent.PREV_WALLPAPER,
                    HomeCanvasView.HomeEvent.NEXT_WALLPAPER
                ),
                "[BUG-015] ambient repeat presses leaked host.onHomeEvent: ${host.events}"
            )
            setField(hcv, "ambientBlackout", true)
            host.events.clear()
            check(amb2.invoke(hcv, KeyEvent.KEYCODE_DPAD_LEFT, false) == false, "[BUG-015] blackout DPAD_LEFT returns false")
            check(amb2.invoke(hcv, KeyEvent.KEYCODE_DPAD_RIGHT, true) == false, "[BUG-015] blackout DPAD_RIGHT returns false")
            check(amb2.invoke(hcv, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, false) == true, "[BUG-015] blackout media repeat consumed")
            check(host.events.isEmpty(), "[BUG-015] blackout media repeat must emit 0 events: ${host.events}")
        }

        if (cd2 != null) {
            host.events.clear()
            setField(hcv, "countdownBanner", "")
            check(cd2.invoke(hcv, KeyEvent.KEYCODE_DPAD_CENTER, true) == false, "[BUG-015] empty countdownBanner returns false")
            check(host.events.isEmpty(), "[BUG-015] empty countdownBanner emits 0 events")

            setField(hcv, "countdownBanner", "Сон через 10с")
            setField(hcv, "sleepTimer", SleepTimerState(active = true, remainingSec = 10, warningActive = true))
            setField(hcv, "suppressNextCenterKeyUp", false)
            check(cd2.invoke(hcv, KeyEvent.KEYCODE_DPAD_CENTER, true) == true, "[BUG-015] countdown CENTER first press consumed")
            check(
                host.events == listOf(HomeCanvasView.HomeEvent.USER_ACTIVITY, HomeCanvasView.HomeEvent.SNOOZE_SLEEP),
                "[BUG-015] countdown CENTER first press must emit USER_ACTIVITY + SNOOZE_SLEEP: ${host.events}"
            )
            check(getField(hcv, "suppressNextCenterKeyUp") == true, "[BUG-015] countdown CENTER sets suppressNextCenterKeyUp")

            host.events.clear()
            setField(hcv, "suppressNextCenterKeyUp", false)
            check(cd2.invoke(hcv, KeyEvent.KEYCODE_DPAD_CENTER, false) == true, "[BUG-015] countdown CENTER repeat consumed")
            check(host.events.isEmpty(), "[BUG-015] countdown CENTER repeat must emit 0 events: ${host.events}")
            check(getField(hcv, "suppressNextCenterKeyUp") == true, "[BUG-015] countdown CENTER repeat preserves suppressNextCenterKeyUp")

            check(cd2.invoke(hcv, KeyEvent.KEYCODE_BACK, true) == true, "[BUG-015] countdown BACK first press consumed")
            check(
                host.events == listOf(HomeCanvasView.HomeEvent.USER_ACTIVITY, HomeCanvasView.HomeEvent.CANCEL_COUNTDOWN),
                "[BUG-015] countdown BACK first press must emit USER_ACTIVITY + CANCEL_COUNTDOWN: ${host.events}"
            )
            host.events.clear()
            check(cd2.invoke(hcv, KeyEvent.KEYCODE_BACK, false) == true, "[BUG-015] countdown BACK repeat consumed")
            check(host.events.isEmpty(), "[BUG-015] countdown BACK repeat must emit 0 events: ${host.events}")
        }

        val src = readUiFile("HomeCanvasView.kt")
        val onKeyStart = src.indexOf("override fun onKeyDown(")
        val onKeyEnd = src.indexOf("private fun handleAmbientKey(", onKeyStart.coerceAtLeast(0))
        val onKeyBody = if (onKeyStart >= 0 && onKeyEnd > onKeyStart) src.substring(onKeyStart, onKeyEnd) else ""
        check(
            onKeyBody.contains("event.repeatCount == 0") &&
                onKeyBody.contains("handleAmbientKey(keyCode,") &&
                onKeyBody.contains("handleCountdownKey(keyCode,"),
            "[BUG-015] onKeyDown must pass event.repeatCount == 0 into handleAmbientKey and handleCountdownKey"
        )
    }

    // ------------------------------------------------------------ [BUG-016] setAmbientMode blackout sync & chromeAlpha

    private fun testBug016SetAmbientModeBlackoutAndChromeAlpha() {
        val host = RecordingHost()
        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        setField(hcv, "host", host)
        setField(hcv, "cachedTime", "22:30")
        setField(hcv, "cachedDate", "Пятница, 13 декабря")
        setField(hcv, "minuteTickCount", 5)
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, ambientActive = true))
        setField(hcv, "ambientBlackout", false)
        setField(hcv, "animEnabled", true)
        setField(hcv, "chromeAlpha", 255)

        // 1. Toggle blackout ON while already in Ambient with forceSync=false -> MUST call syncAmbientClock()
        hcv.setAmbientMode(enabled = true, forceSync = false, blackout = true)
        check(getField(hcv, "ambientBlackout") == true, "[BUG-016] ambientBlackout must become true")
        check(host.ambientUpdates == listOf(true), "[BUG-016] blackout toggle with forceSync=false dropped syncAmbientClock(): ${host.ambientUpdates}")

        // 2. Toggle blackout OFF while still in Ambient with forceSync=false -> MUST call syncAmbientClock()
        hcv.setAmbientMode(enabled = true, forceSync = false, blackout = false)
        check(getField(hcv, "ambientBlackout") == false, "[BUG-016] ambientBlackout must become false")
        check(host.ambientUpdates == listOf(true, true), "[BUG-016] blackout clear with forceSync=false dropped syncAmbientClock(): ${host.ambientUpdates}")

        // 3. No-op call with identical enabled + blackout + forceSync=false -> MUST early-return without redundant sync
        hcv.setAmbientMode(enabled = true, forceSync = false, blackout = false)
        check(host.ambientUpdates.size == 2, "[BUG-016] identical ambient/blackout state with forceSync=false must not redundantly sync")

        // 4. Already awake (changed=false) + setAmbientMode(false, forceSync=true) MUST NOT zero chromeAlpha=0
        host.ambientUpdates.clear()
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, ambientActive = false))
        setField(hcv, "ambientBlackout", false)
        setField(hcv, "animEnabled", true)
        setField(hcv, "chromeAlpha", 255)
        var threw: Throwable? = null
        try {
            hcv.setAmbientMode(enabled = false, forceSync = true, blackout = false)
        } catch (t: Throwable) {
            threw = t
        }
        check(threw == null, "[BUG-016] setAmbientMode(false, forceSync=true) while awake must not touch wake animation/invalidate: $threw")
        check(getField(hcv, "chromeAlpha") == 255, "[BUG-016] setAmbientMode(false, forceSync=true) while awake blanked chromeAlpha=${getField(hcv, "chromeAlpha")}")
        check(host.ambientUpdates == listOf(false), "[BUG-016] setAmbientMode(false, forceSync=true) must still call syncAmbientClock(): ${host.ambientUpdates}")
    }

    // ------------------------------------------------------------ [UX-001] ROW_MEDIA TalkBack accessibility

    private fun testUx001MediaTalkBackAccessibility() {
        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        val announceM = HomeCanvasView::class.java.getDeclaredMethod("announceFocusChange").apply { isAccessible = true }

        // 1. Live announceFocusChange() with blank displayTitle MUST still announce (hits View.announceForAccessibility)
        setField(hcv, "nowPlaying", NowPlayingState("com.music", "", "", "", isPlaying = false))
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_MEDIA, mediaFocus = HomeNavigation.MEDIA_BTN_PLAY_PAUSE))
        var hitAnnounceStub = false
        try {
            announceM.invoke(hcv)
        } catch (t: Throwable) {
            val root = unwrapCause(t)
            hitAnnounceStub = root is RuntimeException && root.message == "Stub!" &&
                root.stackTrace.any { "${it.className}.${it.methodName}".contains("View.announceForAccessibility") }
        }
        check(hitAnnounceStub, "[UX-001] announceFocusChange() with blank displayTitle must still call announceForAccessibility")

        // 2. All 3 ROW_MEDIA buttons + playing/paused states produce distinct non-empty Russian descriptions
        val textM = HomeCanvasView::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("focusAnnouncementText") && it.parameterCount == 0
        }?.apply { isAccessible = true }
        check(textM != null, "[UX-001] HomeCanvasView must expose focusAnnouncementText() for ROW_MEDIA TalkBack verification")
        if (textM != null) {
            fun labelFor(btn: Int, np: NowPlayingState?): String {
                setField(hcv, "nowPlaying", np)
                setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_MEDIA, mediaFocus = btn))
                return textM.invoke(hcv) as String
            }
            val playing = NowPlayingState("com.music", "Music", "Bohemian Rhapsody", "Queen", isPlaying = true)
            val paused = playing.copy(isPlaying = false)
            val openTitled = labelFor(HomeNavigation.MEDIA_BTN_OPEN, playing)
            val pauseTitled = labelFor(HomeNavigation.MEDIA_BTN_PLAY_PAUSE, playing)
            val playTitled = labelFor(HomeNavigation.MEDIA_BTN_PLAY_PAUSE, paused)
            val nextTitled = labelFor(HomeNavigation.MEDIA_BTN_NEXT, playing)
            check(setOf(openTitled, pauseTitled, playTitled, nextTitled).size == 4, "[UX-001] Titled ROW_MEDIA labels must all be distinct: $openTitled | $pauseTitled | $playTitled | $nextTitled")
            check(openTitled.contains("Bohemian Rhapsody") && pauseTitled.contains("Bohemian Rhapsody") && nextTitled.contains("Bohemian Rhapsody"), "[UX-001] Titled labels must include track title")
            check(pauseTitled != playTitled, "[UX-001] Play/Pause label must reflect isPlaying state")

            val blankPlaying = NowPlayingState("com.music", "", "", "", isPlaying = true)
            val blankPaused = blankPlaying.copy(isPlaying = false)
            val openBlank = labelFor(HomeNavigation.MEDIA_BTN_OPEN, blankPlaying)
            val pauseBlank = labelFor(HomeNavigation.MEDIA_BTN_PLAY_PAUSE, blankPlaying)
            val playBlank = labelFor(HomeNavigation.MEDIA_BTN_PLAY_PAUSE, blankPaused)
            val nextBlank = labelFor(HomeNavigation.MEDIA_BTN_NEXT, blankPlaying)
            val blankSet = setOf(openBlank, pauseBlank, playBlank, nextBlank)
            check(blankSet.all { it.isNotBlank() } && blankSet.size == 4, "[UX-001] Blank-title ROW_MEDIA labels must be non-empty and mutually distinct: $blankSet")

            val nullOpen = labelFor(HomeNavigation.MEDIA_BTN_OPEN, null)
            val nullPlay = labelFor(HomeNavigation.MEDIA_BTN_PLAY_PAUSE, null)
            val nullNext = labelFor(HomeNavigation.MEDIA_BTN_NEXT, null)
            check(setOf(nullOpen, nullPlay, nullNext).all { it.isNotBlank() } && setOf(nullOpen, nullPlay, nullNext).size == 3, "[UX-001] Null-state ROW_MEDIA labels must be non-empty & distinct")
        }
    }

    // ------------------------------------------------------------ [BUG-017] ensureWifiPill label key & atomic commit

    private fun testBug017WifiPillCacheKeyAndAtomicCommit() {
        val cache = unsafeAlloc(HomeSurfaceCache::class.java)
        val wifiSlotField = HomeSurfaceCache::class.java.getDeclaredField("wifiSlot").apply { isAccessible = true }
        val slotCls = wifiSlotField.type
        val slot = slotCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        wifiSlotField.set(cache, slot)

        val ensureWifiM = HomeSurfaceCache::class.java.getDeclaredMethod(
            "ensureWifiPill",
            SystemStatus::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Float::class.javaPrimitiveType
        ).apply { isAccessible = true }

        val st1 = SystemStatus(wifiConnected = true, ssid = "HomeNet", rssi = -50)
        val st2 = SystemStatus(wifiConnected = true, ssid = "OfficeNet", rssi = -50)

        // 1. Fallible Bitmap.createBitmap failure MUST NOT mutate wifiVisualKey or wifiStatusRef
        setField(cache, "wifiStatusRef", st1)
        setField(cache, "wifiVisualKey", st1.visualKey())
        var root1: Throwable? = null
        try {
            ensureWifiM.invoke(cache, st2, "OfficeNet", 180, 54, false, 1f)
        } catch (t: Throwable) {
            root1 = unwrapCause(t)
        }
        check(
            root1 is RuntimeException && root1.stackTrace.any { "${it.className}.${it.methodName}".contains("Bitmap.createBitmap") },
            "[BUG-017] Cold miss must reach Bitmap.createBitmap, got $root1"
        )
        check(
            getField(cache, "wifiVisualKey") == st1.visualKey(),
            "[BUG-017] wifiVisualKey was poisoned BEFORE Bitmap.createBitmap succeeded: got ${getField(cache, "wifiVisualKey")}"
        )
        check(
            getField(cache, "wifiStatusRef") === st1,
            "[BUG-017] wifiStatusRef was mutated BEFORE Bitmap.createBitmap succeeded"
        )

        // 2. Label change with identical SystemStatus ref MUST miss wifiSlot cache (NOT return stale bitmap)
        val stubBmp = unsafeAlloc(Bitmap::class.java)
        setField(slot, "bmp", stubBmp)
        setField(slot, "k1", 180)
        setField(slot, "k2", 54)
        setField(slot, "k3", 0)
        setField(slot, "u", 1f)
        setField(slot, "tag", "")
        setField(cache, "wifiStatusRef", st1)
        setField(cache, "wifiVisualKey", st1.visualKey())

        var root2: Throwable? = null
        try {
            ensureWifiM.invoke(cache, st1, "Truncated…", 180, 54, false, 1f)
        } catch (t: Throwable) {
            root2 = unwrapCause(t)
        }
        val missedToCreate = root2 is RuntimeException &&
            root2.stackTrace.any { "${it.className}.${it.methodName}".contains("Bitmap.createBitmap") }
        check(
            missedToCreate,
            "[BUG-017] Changed label with same status ref must cache-miss to Bitmap.createBitmap (got ${root2?.stackTrace?.firstOrNull()})"
        )

        // 3. Matching label + status ref hits cached slot (reaches Bitmap.isRecycled)
        setField(slot, "tag", "HomeNet")
        var root3: Throwable? = null
        try {
            ensureWifiM.invoke(cache, st1, "HomeNet", 180, 54, false, 1f)
        } catch (t: Throwable) {
            root3 = unwrapCause(t)
        }
        val hitToRecycled = root3 is RuntimeException &&
            root3.stackTrace.any { "${it.className}.${it.methodName}".contains("Bitmap.isRecycled") }
        check(hitToRecycled, "[BUG-017] Matching label + status ref must hit wifiSlot cache (got ${root3?.stackTrace?.firstOrNull()})")
    }

    // ------------------------------------------------------------ [BUG-018] Shrunk TopBar icon bitmaps & pill ellipsize

    private fun testBug018TopBarShrunkRectsAndPillEllipsize() {
        // 1. ensureTopIcon MUST accept both wPx and hPx (5 parameters: kind, focused, wPx, hPx, u)
        val ensureTop5 = HomeSurfaceCache::class.java.declaredMethods.firstOrNull {
            it.name == "ensureTopIcon" && it.parameterCount == 5
        }?.apply { isAccessible = true }
        check(ensureTop5 != null, "[BUG-018] HomeSurfaceCache.ensureTopIcon must accept both wPx and hPx (5 params)")

        // 2. Live topButton(QUICK_CONTROLS, wPx=28, hPx=54) must pass shrunk wPx=28 through 5-arg ensureTopIcon
        if (ensureTop5 != null) {
            val cache = unsafeAlloc(HomeSurfaceCache::class.java)
            setField(cache, "topIconBitmaps", arrayOfNulls<Bitmap>(8))
            if (hasField(cache, "topIconW")) setField(cache, "topIconW", IntArray(8))
            if (hasField(cache, "topIconH")) setField(cache, "topIconH", IntArray(8))
            setField(cache, "topIconU", 1f)
            var root: Throwable? = null
            try {
                cache.topButton(TopAction.QUICK_CONTROLS, SystemStatus(), "", "", WeatherIcon.CLEAR, 28, 54, false, 1f)
            } catch (t: Throwable) {
                root = unwrapCause(t)
            }
            val passedThrough = root is RuntimeException &&
                root.stackTrace.any { "${it.className}.${it.methodName}".contains("ensureTopIcon") } &&
                root.stackTrace.any { "${it.className}.${it.methodName}".contains("Bitmap.createBitmap") }
            check(passedThrough, "[BUG-018] topButton(QUICK_CONTROLS, 28x54) must invoke ensureTopIcon -> Bitmap.createBitmap: $root")
        }

        // 3. Constrained viewports: shrunk TopBar action draw rects strictly inside actionRect & safeRect with 0 neighbor overlap
        var sawCompressedCircular = false
        for ((w, h) in listOf(640 to 480, 480 to 360, 800 to 600, 1024 to 768, 1280 to 720, 1920 to 1080)) {
            val u = UiDesignSpec.scaleUnit(h)
            val safe = UiDesignSpec.safeRect(w, h)
            val widths = listOf(156f * u, 54f * u, 148f * u, 256f * u, 54f * u, 54f * u, 54f * u)
            val tb = UiDesignSpec.computeTopBarLayout(w, h, widths)
            val drawnRects = ArrayList<UiDesignSpec.RectSpec>()
            for ((i, r) in tb.actionRects.withIndex()) {
                if (r.isEmpty) continue
                if (i >= 4 && r.width < tb.btnH - 0.5f) sawCompressedCircular = true
                val wPx = floor((r.width + 0.01f).toDouble()).toInt().coerceAtLeast(1)
                val hPx = floor((r.height + 0.01f).toDouble()).toInt().coerceAtLeast(1)
                val drawBox = UiDesignSpec.RectSpec(r.left, r.top, r.left + wPx, r.top + hPx)
                check(drawBox.containedIn(r, eps = 0.05f), "[BUG-018] TopBar[$i] drawBox $drawBox overflows actionRect $r at ${w}x$h")
                check(drawBox.containedIn(safe, eps = 0.5f), "[BUG-018] TopBar[$i] drawBox $drawBox bleeds outside safeRect $safe at ${w}x$h")
                for (prev in drawnRects) {
                    check(!drawBox.intersects(prev), "[BUG-018] TopBar[$i] drawBox overlaps neighbor at ${w}x$h")
                }
                drawnRects.add(drawBox)
            }
        }
        check(sawCompressedCircular, "[BUG-018] Test must exercise compressed circular TopBar rects (w < h)")

        // 4. Weather & Sleep pills must ellipsize within wPx and TopButtonDrawSpec helper scales icon to min(w, h)
        val cacheSrc = readUiFile("HomeSurfaceCache.kt")
        val weatherStart = cacheSrc.indexOf("private fun ensureWeatherPill(")
        val sleepStart = cacheSrc.indexOf("private fun ensureSleepPill(")
        val sleepEnd = cacheSrc.indexOf("private fun bakeMicroPill(", sleepStart.coerceAtLeast(0))
        val weatherBody = if (weatherStart >= 0 && sleepStart > weatherStart) cacheSrc.substring(weatherStart, sleepStart) else ""
        val sleepBody = if (sleepStart >= 0 && sleepEnd > sleepStart) cacheSrc.substring(sleepStart, sleepEnd) else ""
        check(
            weatherBody.contains("drawFittedPillText(") || weatherBody.contains("UiVectorIcons.ellipsize("),
            "[BUG-018] ensureWeatherPill must ellipsize label to wPx"
        )
        check(
            sleepBody.contains("drawFittedPillText(") || sleepBody.contains("UiVectorIcons.ellipsize("),
            "[BUG-018] ensureSleepPill must ellipsize badge to wPx"
        )
    }

    // ------------------------------------------------------------ [BUG-019] NowPlaying short/narrow bounds & empty buttons

    private fun testBug019NowPlayingBoundsAndEmptyButtons() {
        // 1. Short & narrow viewports: playRect/nextRect MUST NEVER protrude outside cardRect or safeRect
        val testViewports = listOf(
            1920 to 130, 1280 to 130, 640 to 135, 800 to 125, 320 to 140,
            80 to 480, 100 to 480, 140 to 480, 1280 to 720, 1920 to 1080, 3840 to 2160
        )
        for ((w, h) in testViewports) {
            val safe = UiDesignSpec.safeRect(w, h)
            val np = UiDesignSpec.computeNowPlayingLayout(w, h)
            if (np.cardRect.isEmpty) continue
            check(np.cardRect.containedIn(safe), "[BUG-019] cardRect outside safeRect at ${w}x$h: ${np.cardRect} vs $safe")
            if (!np.playRect.isEmpty) {
                check(np.playRect.containedIn(np.cardRect, eps = 0.05f), "[BUG-019] playRect protrudes outside cardRect at ${w}x$h: ${np.playRect} vs ${np.cardRect}")
                check(np.playRect.containedIn(safe, eps = 0.5f), "[BUG-019] playRect protrudes outside safeRect at ${w}x$h: ${np.playRect} vs $safe")
            }
            if (!np.nextRect.isEmpty) {
                check(np.nextRect.containedIn(np.cardRect, eps = 0.05f), "[BUG-019] nextRect protrudes outside cardRect at ${w}x$h: ${np.nextRect} vs ${np.cardRect}")
                check(np.nextRect.containedIn(safe, eps = 0.5f), "[BUG-019] nextRect protrudes outside safeRect at ${w}x$h: ${np.nextRect} vs $safe")
            }
            if (!np.playRect.isEmpty && !np.nextRect.isEmpty) {
                check(!np.playRect.intersects(np.nextRect), "[BUG-019] playRect overlaps nextRect at ${w}x$h")
            }
        }

        // 2. Live HomeWidgetsRenderer.drawNowPlayingCard skips rendering when cardRect is too short (< 16px)
        val widgets = unsafeAlloc(HomeWidgetsRenderer::class.java)
        setField(widgets, "lastNpLayoutW", -1)
        setField(widgets, "lastNpLayoutH", -1)
        val drawNpM = HomeWidgetsRenderer::class.java.declaredMethods.firstOrNull {
            it.name == "drawNowPlayingCard"
        }?.apply { isAccessible = true }
        check(drawNpM != null, "[BUG-019] drawNowPlayingCard method must exist")
        if (drawNpM != null) {
            val npState = NowPlayingState("com.music", "Music", "Track", "Artist", isPlaying = true)
            val navMedia = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_MEDIA, mediaFocus = HomeNavigation.MEDIA_BTN_PLAY_PAUSE)
            val fakeCanvas = unsafeAlloc(Canvas::class.java)
            var threw: Throwable? = null
            try {
                if (drawNpM.parameterCount == 8) {
                    drawNpM.invoke(widgets, fakeCanvas, 1920, 122, npState, navMedia, 255, false, 0.5f)
                } else {
                    drawNpM.invoke(widgets, fakeCanvas, 1920, 122, npState, navMedia, 255, 0.5f)
                }
            } catch (t: Throwable) {
                threw = unwrapCause(t)
            }
            check(threw == null, "[BUG-019] drawNowPlayingCard on degenerate 1920x122 (height=5px) must skip rendering cleanly without drawing, got $threw")
        }

        // 3. Narrow 80x480 viewport where playRect/nextRect are EMPTY -> planNowPlayingDraw MUST skip buttons & halo
        val helperCls = try { Class.forName("com.will.ambienthome.ui.HomeRenderTypesKt") } catch (_: Throwable) { null }
        val planM = helperCls?.declaredMethods?.firstOrNull {
            it.name.startsWith("planNowPlayingDraw") && it.parameterCount == 3
        }?.apply { isAccessible = true }
        check(planM != null, "[BUG-019] planNowPlayingDraw pure guard must exist in HomeRenderTypes")
        if (planM != null) {
            val narrowLayout = UiDesignSpec.computeNowPlayingLayout(80, 480)
            check(!narrowLayout.cardRect.isEmpty && narrowLayout.playRect.isEmpty && narrowLayout.nextRect.isEmpty, "[BUG-019] 80x480 must produce non-empty cardRect with empty buttons")
            val planNarrow = planM.invoke(null, narrowLayout, true, HomeNavigation.MEDIA_BTN_PLAY_PAUSE)!!
            check(getField(planNarrow, "drawPlay") == false, "[BUG-019] narrow 80x480 must skip play button")
            check(getField(planNarrow, "drawNext") == false, "[BUG-019] narrow 80x480 must skip next button")
            check(getField(planNarrow, "drawHaloFor") == -1, "[BUG-019] narrow 80x480 must skip detached focus halo at (0,0)")

            val normalLayout = UiDesignSpec.computeNowPlayingLayout(1920, 1080)
            val planNormal = planM.invoke(null, normalLayout, true, HomeNavigation.MEDIA_BTN_NEXT)!!
            check(
                getField(planNormal, "drawCard") == true &&
                    getField(planNormal, "drawPlay") == true &&
                    getField(planNormal, "drawNext") == true &&
                    getField(planNormal, "drawHaloFor") == HomeNavigation.MEDIA_BTN_NEXT,
                "[BUG-019] normal 1920x1080 must enable card, play, next, and NEXT halo"
            )
        }
    }

    // ------------------------------------------------------------ [PERF-002] Halo LRU, dockSlot retention & 0-alloc draw

    private fun testPerf002HaloLruDockRetentionAndZeroAllocDraw() {
        val cache = unsafeAlloc(HomeSurfaceCache::class.java)
        val dockSlotField = HomeSurfaceCache::class.java.declaredFields.firstOrNull { it.name == "dockSlot" }?.apply { isAccessible = true }
        val dockFillField = HomeSurfaceCache::class.java.declaredFields.firstOrNull { it.name == "dockFillShader" }?.apply { isAccessible = true }
        val renderer = unsafeAlloc(HomeRenderer::class.java)
        setField(renderer, "surfaceCache", cache)
        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        setField(hcv, "renderer", renderer)
        setField(hcv, "host", RecordingHost())
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, ambientActive = false))
        setField(hcv, "cachedTime", "22:00")
        setField(hcv, "cachedDate", "Пн")

        if (dockFillField != null) {
            val stubShader = unsafeAlloc(android.graphics.LinearGradient::class.java)
            dockFillField.set(cache, stubShader)
            cache.drawGridPanel(unsafeAlloc(Canvas::class.java), UiDesignSpec.RectSpec.EMPTY, 1f, 0)
            check(dockFillField.get(cache) === stubShader, "[PERF-002] drawGridPanel() evicted dockFillShader on transient Grid switch")
            try { hcv.setAmbientMode(enabled = true) } catch (_: Throwable) {}
            check(dockFillField.get(cache) === stubShader, "[PERF-002] setAmbientMode(true) evicted dockFillShader on transient Ambient toggle")
            hcv.trimMemory(full = false)
            check(dockFillField.get(cache) == null, "[PERF-002] trimMemory(full=false) must evict dockFillShader on memory pressure")
        } else if (dockSlotField != null) {
            val dockSlot = dockSlotField.type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            val stubDockBmp = unsafeAlloc(Bitmap::class.java)
            setField(dockSlot, "bmp", stubDockBmp)
            dockSlotField.set(cache, dockSlot)
            cache.drawGridPanel(unsafeAlloc(Canvas::class.java), UiDesignSpec.RectSpec.EMPTY, 1f, 0)
            check(getField(dockSlot, "bmp") === stubDockBmp, "[PERF-002] drawGridPanel() evicted dockSlot on transient Grid switch")
            try { hcv.setAmbientMode(enabled = true) } catch (_: Throwable) {}
            check(getField(dockSlot, "bmp") === stubDockBmp, "[PERF-002] setAmbientMode(true) evicted dockSlot on transient Ambient toggle")
            hcv.trimMemory(full = false)
            check(getField(dockSlot, "bmp") == null, "[PERF-002] trimMemory(full=false) must still evict dockSlot on memory pressure")
        }

        // 3. Bounded LRU haloCache (capacity 16) replacing capacity-1 haloSlot thrash
        val haloCacheField = HomeSurfaceCache::class.java.declaredFields.firstOrNull { it.name == "haloCache" }
        check(haloCacheField != null, "[PERF-002] HomeSurfaceCache must have bounded LRU haloCache field")
        if (haloCacheField != null) {
            val lruCls = try { Class.forName("com.will.ambienthome.ui.BoundedBitmapLru") } catch (_: Throwable) { null }
            check(lruCls != null, "[PERF-002] BoundedBitmapLru class must exist for bounded halo cache")
            if (lruCls != null) {
                @Suppress("UNCHECKED_CAST")
                val lru = lruCls.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(16) as MutableMap<Long, Bitmap>
                for (i in 0 until 20) lru[i.toLong()] = unsafeAlloc(Bitmap::class.java)
                check(lru.size == 16, "[PERF-002] BoundedBitmapLru(16) must cap at 16 entries, got ${lru.size}")
                check(!lru.containsKey(0L) && !lru.containsKey(3L) && lru.containsKey(4L) && lru.containsKey(19L), "[PERF-002] BoundedBitmapLru must evict 4 oldest entries")
                lru[4L]
                lru[20L] = unsafeAlloc(Bitmap::class.java)
                check(lru.size == 16 && lru.containsKey(4L) && !lru.containsKey(5L), "[PERF-002] BoundedBitmapLru must honor access-order LRU promotion")
            }
        }

        // 4. HomeRenderer eliminates per-frame RectSpec & empty-grid ellipsize allocations in onDraw()
        val rFields = HomeRenderer::class.java.declaredFields.map { it.name }.toSet()
        val hasTitleCache = ("cachedDockTitleL" in rFields && "cachedDockHintL" in rFields) ||
            ("cachedDockTitleRect" in rFields && "cachedDockHintRect" in rFields)
        check(
            hasTitleCache && "cachedGridEmptyDraw" in rFields,
            "[PERF-002] HomeRenderer must cache dock title/hint geometry and GRID_EMPTY_TEXT ellipsize across frames"
        )
    }

    // ------------------------------------------------------------ [BUG-064] Grapheme-safe UiVectorIcons.ellipsize

    private fun testBug064UiVectorIconsGraphemeEllipsize() {
        val paint = unsafeAlloc(FixedWidthTestPaint::class.java)

        // 1. NFD Cyrillic й (и + \u0306) & ё (е + \u0308) must normalize to NFC and never drop combining marks
        val nfdCyr = "и\u0306е\u0308АБВ"
        val resNfd = UiVectorIcons.ellipsize(nfdCyr, paint, 20f) // avail=10f (1 UTF-16 unit after ellipsis)
        check(resNfd == "й…", "[BUG-064] NFD Cyrillic 'и\\u0306' truncated at 1 unit must be 'й…', got '$resNfd'")

        // 2. Non-precomposable combining mark (q + \u0308): cutting between base and combining mark must snap back
        val nonPrecomp = "q\u0308XYZ"
        val resCombSplit = UiVectorIcons.ellipsize(nonPrecomp, paint, 20f) // avail=10f -> rawCount=1 splits q|\u0308
        check(resCombSplit == "…", "[BUG-064] Non-precomposable combining cluster must not split at rawCount=1, got '$resCombSplit'")
        val resCombKeep = UiVectorIcons.ellipsize(nonPrecomp, paint, 30f) // avail=20f -> rawCount=2 keeps q\u0308
        check(resCombKeep == "q\u0308…", "[BUG-064] Non-precomposable combining cluster must fit intact at rawCount=2, got '$resCombKeep'")

        // 3. ZWJ family emoji: cutting anywhere inside family must snap cleanly to 'A…' (0 dangling ZWJ)
        val zwjFamily = "A\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66ZZ"
        for (mw in intArrayOf(30, 40, 50, 60, 70, 80, 90, 100, 110, 120)) {
            val out = UiVectorIcons.ellipsize(zwjFamily, paint, mw.toFloat())
            check(out == "A…", "[BUG-064] ZWJ family split at maxWidth=$mw: got '$out' (len=${out.length})")
        }
        check(UiVectorIcons.ellipsize(zwjFamily, paint, 130f) == "A\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66…", "[BUG-064] Intact ZWJ family fits at maxWidth=130")

        // 4. ZWJ technologist: cutting right after ZWJ must not leave dangling \u200D
        val zwjTech = "A\uD83D\uDC69\u200D\uD83D\uDCBBZZ"
        val outTech = UiVectorIcons.ellipsize(zwjTech, paint, 50f) // avail=40f -> rawCount=4 ends on \u200D
        check(outTech == "A…", "[BUG-064] ZWJ technologist left dangling ZWJ: got '$outTech'")

        // 5. Regional Indicator flag pair (🇷🇺): cutting after first RI must snap back (0 orphan RI)
        val flag = "A\uD83C\uDDF7\uD83C\uDDFAZZ"
        val outFlag = UiVectorIcons.ellipsize(flag, paint, 40f) // avail=30f -> rawCount=3 splits 🇷|🇺
        check(outFlag == "A…", "[BUG-064] Regional Indicator flag split: got '$outFlag'")
        check(UiVectorIcons.ellipsize(flag, paint, 60f) == "A\uD83C\uDDF7\uD83C\uDDFA…", "[BUG-064] Intact flag fits at maxWidth=60")

        // 6. Skin-tone modifier (👍🏽 = U+1F44D U+1F3FD): cutting between base emoji and Fitzpatrick modifier must snap back
        val skinTone = "A\uD83D\uDC4D\uD83C\uDFFDZZ"
        val outSkin = UiVectorIcons.ellipsize(skinTone, paint, 40f) // avail=30f -> rawCount=3 splits 👍|🏽
        check(outSkin == "A…", "[BUG-064] Skin-tone modifier stripped: got '$outSkin'")
        check(UiVectorIcons.ellipsize(skinTone, paint, 60f) == "A\uD83D\uDC4D\uD83C\uDFFD…", "[BUG-064] Intact skin-tone emoji fits at maxWidth=60")

        // 7. VS16 variation selector (❤️ = \u2764\uFE0F): cutting before \uFE0F must snap back
        val heartVs16 = "A\u2764\uFE0FZ"
        val outVs16 = UiVectorIcons.ellipsize(heartVs16, paint, 30f) // avail=20f -> rawCount=2 splits ❤|\uFE0F
        check(outVs16 == "A…", "[BUG-064] VS16 variation selector stripped: got '$outVs16'")

        // 8. Normal ASCII/Cyrillic & edge cases
        check(UiVectorIcons.ellipsize("Привет мир", paint, 70f) == "Привет…", "[BUG-064] Normal Cyrillic truncation mismatch")
        check(UiVectorIcons.ellipsize("Коротко", paint, 200f) == "Коротко", "[BUG-064] Fitting text must remain untouched")
        check(UiVectorIcons.ellipsize("", paint, 50f) == "", "[BUG-064] Empty text returns empty")
        check(UiVectorIcons.ellipsize("abc", paint, 0f) == "…", "[BUG-064] Zero maxWidth returns ellipsis")
    }

    // ------------------------------------------------------------ [PERF-003] Hardware canvas & cached anim scale

    private fun testPerf003HardwareCanvasAndCachedAnimScale() {
        // 1. WallpaperSurfaceView.lockSurfaceCanvas uses lockHardwareCanvas() with safe software fallback
        val surf = unsafeAlloc(WallpaperSurfaceView::class.java)
        val lockM = WallpaperSurfaceView::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("lockSurfaceCanvas") && it.parameterCount == 1
        }?.apply { isAccessible = true }
        check(lockM != null, "[PERF-003] WallpaperSurfaceView must expose lockSurfaceCanvas(SurfaceHolder) with lockHardwareCanvas fallback")

        if (lockM != null) {
            val hwCanvas = unsafeAlloc(Canvas::class.java)
            val swCanvas = unsafeAlloc(Canvas::class.java)

            fun makeHolder(onHw: () -> Canvas?, onSw: () -> Canvas?): SurfaceHolder =
                Proxy.newProxyInstance(SurfaceHolder::class.java.classLoader, arrayOf(SurfaceHolder::class.java)) { _, m, _ ->
                    when (m.name) {
                        "lockHardwareCanvas" -> onHw()
                        "lockCanvas" -> onSw()
                        else -> null
                    }
                } as SurfaceHolder

            var hwCalls = 0; var swCalls = 0
            val h1 = makeHolder({ hwCalls++; hwCanvas }, { swCalls++; swCanvas })
            check(lockM.invoke(surf, h1) === hwCanvas && hwCalls == 1 && swCalls == 0, "[PERF-003] Must prefer lockHardwareCanvas() without calling software lockCanvas()")

            hwCalls = 0; swCalls = 0
            val h2 = makeHolder({ hwCalls++; throw IllegalStateException("hw unsupported") }, { swCalls++; swCanvas })
            check(lockM.invoke(surf, h2) === swCanvas && hwCalls == 1 && swCalls == 1, "[PERF-003] Must fall back to lockCanvas() when lockHardwareCanvas() throws")

            hwCalls = 0; swCalls = 0
            val h3 = makeHolder({ hwCalls++; null }, { swCalls++; swCanvas })
            check(lockM.invoke(surf, h3) === swCanvas && hwCalls == 1 && swCalls == 1, "[PERF-003] Must fall back to lockCanvas() when lockHardwareCanvas() returns null")

            hwCalls = 0; swCalls = 0
            val h4 = makeHolder({ hwCalls++; throw RuntimeException("hw fail") }, { swCalls++; throw RuntimeException("sw fail") })
            check(lockM.invoke(surf, h4) == null && hwCalls == 1 && swCalls == 1, "[PERF-003] Must return null safely when both hardware & software lock fail")
        }
        val wpSrc = readUiFile("WallpaperSurfaceView.kt")
        check(wpSrc.contains("lockHardwareCanvas(") && wpSrc.contains("lockSurfaceCanvas("), "[PERF-003] WallpaperSurfaceView.renderNow() must delegate to lockSurfaceCanvas with lockHardwareCanvas()")

        // 2. HomeCanvasView ambient wake does NOT invoke synchronous Settings.Global.getFloat Binder IPC
        val host = RecordingHost()
        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        setField(hcv, "host", host)
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, ambientActive = true))
        setField(hcv, "ambientBlackout", false)
        setField(hcv, "animEnabled", false)
        setField(hcv, "chromeAlpha", 0)
        setField(hcv, "cachedTime", "22:00")
        setField(hcv, "cachedDate", "Пн")
        try { hcv.setAmbientMode(enabled = false) } catch (_: Throwable) {}
        check(getField(hcv, "animEnabled") == false, "[PERF-003] setAmbientMode(false) must use cached animEnabled without calling Settings.Global.getFloat")
        check(getField(hcv, "chromeAlpha") == 255, "[PERF-003] setAmbientMode(false) with cached animEnabled=false must snap chromeAlpha=255")
        check(host.ambientUpdates == listOf(false), "[PERF-003] setAmbientMode(false) must reach syncAmbientClock() without Binder IPC")

        // 3. AnimScaleObserver ContentObserver lifecycle helper exists and updates cached animEnabled
        val obsCls = try { Class.forName("com.will.ambienthome.ui.AnimScaleObserver") } catch (_: Throwable) { null }
        check(obsCls != null, "[PERF-003] AnimScaleObserver must exist to observe ANIMATOR_DURATION_SCALE via ContentObserver")
        if (obsCls != null) {
            var curScale = 1f
            var latestEnabled: Boolean? = null
            val ctor = obsCls.getDeclaredConstructor(Function0::class.java, Function1::class.java).apply { isAccessible = true }
            val obs = ctor.newInstance({ curScale }, { enabled: Boolean -> latestEnabled = enabled; Unit })
            val refreshM = obsCls.getDeclaredMethod("refresh").apply { isAccessible = true }
            val detachM = obsCls.getDeclaredMethod("detach").apply { isAccessible = true }
            check(refreshM.invoke(obs) == true && latestEnabled == true, "[PERF-003] scale=1f -> animEnabled=true")
            curScale = 0f
            check(refreshM.invoke(obs) == false && latestEnabled == false, "[PERF-003] scale=0f -> animEnabled=false")
            curScale = 0.5f
            check(refreshM.invoke(obs) == true && latestEnabled == true, "[PERF-003] scale=0.5f -> animEnabled=true")
            detachM.invoke(obs)
            detachM.invoke(obs)
            check(true, "[PERF-003] detach() is idempotent when unattached")
        }
        val hcvSrc = readUiFile("HomeCanvasView.kt")
        check(
            hcvSrc.contains("animScaleObserver.attach(") && hcvSrc.contains("animScaleObserver.detach("),
            "[PERF-003] HomeCanvasView must register/unregister ContentObserver on attach/detach"
        )
    }

    // ------------------------------------------------------------ [QW-UI-03] Quick Controls topFocus anchor

    private fun testQwUi03QuickControlsTopFocusAnchor() {
        check(HomeNavigation.NavState().topFocus == 0, "[QW-UI-03] HomeNavigation.NavState default topFocus=0 contract must remain unchanged")

        val topBar = unsafeAlloc(TopBarRenderer::class.java)
        setField(topBar, "visibleList", ArrayList<TopAction>(TopAction.entries.size))
        val renderer = unsafeAlloc(HomeRenderer::class.java)
        setField(renderer, "topBar", topBar)

        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        setField(hcv, "renderer", renderer)
        setField(hcv, "host", RecordingHost())
        setField(hcv, "apps", listOf(
            AppEntry("com.one", "Main", "One", true, 1L),
            AppEntry("com.two", "Main", "Two", true, 2L)
        ))
        setField(hcv, "animEnabled", false)
        val dispatchMove = HomeCanvasView::class.java.getDeclaredMethod("dispatchMove", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).apply { isAccessible = true }

        // 1. Base 4-action TopBar: pressing UP from Dock lands on QUICK_CONTROLS (idx=1), NOT WIFI (idx=0)
        val c4 = topBar.syncVisibleActions(hasWeather = false, btConnected = false, sleepActive = false)
        setField(hcv, "visibleTopCount", c4)
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 0, topFocus = 0))
        try { dispatchMove.invoke(hcv, 0, -1) } catch (_: Throwable) {}
        val nav4 = getField(hcv, "nav") as HomeNavigation.NavState
        check(nav4.row == HomeNavigation.ROW_TOP, "[QW-UI-03] UP from Dock enters ROW_TOP (4 actions)")
        check(
            topBar.actionAt(nav4.topFocus) == TopAction.QUICK_CONTROLS,
            "[QW-UI-03] UP from Dock must land on QUICK_CONTROLS (4 actions), got ${topBar.actionAt(nav4.topFocus)} (idx=${nav4.topFocus})"
        )

        // 2. Full 7-action TopBar: pressing UP from Dock lands on QUICK_CONTROLS (idx=4), NOT WEATHER (idx=0)
        val c7 = topBar.syncVisibleActions(hasWeather = true, btConnected = true, sleepActive = true)
        setField(hcv, "visibleTopCount", c7)
        if (hasField(hcv, "topFocusUserPicked")) setField(hcv, "topFocusUserPicked", false)
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 0, topFocus = 0))
        try { dispatchMove.invoke(hcv, 0, -1) } catch (_: Throwable) {}
        val nav7 = getField(hcv, "nav") as HomeNavigation.NavState
        check(nav7.row == HomeNavigation.ROW_TOP, "[QW-UI-03] UP from Dock enters ROW_TOP (7 actions)")
        check(
            topBar.actionAt(nav7.topFocus) == TopAction.QUICK_CONTROLS,
            "[QW-UI-03] UP from Dock must land on QUICK_CONTROLS (7 actions), got ${topBar.actionAt(nav7.topFocus)} (idx=${nav7.topFocus})"
        )

        // 3. Explicit user selection on ROW_TOP is remembered across DOWN -> UP
        try { dispatchMove.invoke(hcv, 1, 0) } catch (_: Throwable) {}
        val navRight = getField(hcv, "nav") as HomeNavigation.NavState
        check(topBar.actionAt(navRight.topFocus) == TopAction.ANDROID_SETTINGS, "[QW-UI-03] RIGHT from QUICK_CONTROLS moves to ANDROID_SETTINGS")
        try { dispatchMove.invoke(hcv, 0, 1) } catch (_: Throwable) {}
        try { dispatchMove.invoke(hcv, 0, -1) } catch (_: Throwable) {}
        val navReturn = getField(hcv, "nav") as HomeNavigation.NavState
        check(
            topBar.actionAt(navReturn.topFocus) == TopAction.ANDROID_SETTINGS,
            "[QW-UI-03] Explicitly picked top action must be preserved across DOWN->UP, got ${topBar.actionAt(navReturn.topFocus)}"
        )

        // 4. applyAppearance(resetTopFocus=true) resets anchor back to QUICK_CONTROLS
        try { hcv.applyAppearance(HomeMode.DOCK, showClock = true, forceMode = false, resetTopFocus = true) } catch (_: Throwable) {}
        try { dispatchMove.invoke(hcv, 0, -1) } catch (_: Throwable) {}
        val navReset = getField(hcv, "nav") as HomeNavigation.NavState
        check(
            topBar.actionAt(navReset.topFocus) == TopAction.QUICK_CONTROLS,
            "[QW-UI-03] resetTopFocus=true must re-anchor next UP to QUICK_CONTROLS, got ${topBar.actionAt(navReset.topFocus)}"
        )
    }

    // ------------------------------------------------------------ [QW-UI-05] Warm Night Cinema SSOT & WCAG >= 4.5:1

    private fun testQwUi05NightCinemaVisualCoherence() {
        val tokenNames = listOf(
            "AMBIENT_TIME_TEXT_NIGHT",
            "AMBIENT_DATE_TEXT_NIGHT",
            "AMBIENT_META_TEXT_NIGHT",
            "NOW_PLAYING_ACCENT_NIGHT",
            "NOW_PLAYING_SUB_NIGHT"
        )
        val tokens = LinkedHashMap<String, Int>()
        for (name in tokenNames) {
            val f = UiDesignSpec::class.java.declaredFields.firstOrNull { it.name == name }?.apply { isAccessible = true }
            check(f != null, "[QW-UI-05] Missing SSOT night token UiDesignSpec.$name")
            if (f != null) tokens[name] = f.getInt(null)
        }
        if (tokens.size == tokenNames.size) {
            val white = 0xFFFFFFFF.toInt()
            val backdrops = intArrayOf(0xFF0A0E15.toInt(), 0xFF9EA2A8.toInt(), 0xFFEDEDED.toInt(), white)
            fun scaleA(argb: Int, m: Int): Int = ((((argb ushr 24) and 0xFF) * m / 255) shl 24) or (argb and 0x00FFFFFF)

            for ((name, col) in tokens) {
                val r = (col ushr 16) and 0xFF; val g = (col ushr 8) and 0xFF; val b = col and 0xFF
                check(r > b && r >= g, "[QW-UI-05] Night token $name must be warm-shifted (R>B, R>=G): RGB=($r,$g,$b)")
            }

            // Unscaled worst-case dim=0% over all 4 backdrops >= 4.5:1
            val ambientNightTokens = listOf("AMBIENT_TIME_TEXT_NIGHT", "AMBIENT_DATE_TEXT_NIGHT", "AMBIENT_META_TEXT_NIGHT")
            for (name in ambientNightTokens) {
                val col = tokens[name]!!
                for (bg in backdrops) {
                    val surf = UiDesignSpec.compositeOver(UiDesignSpec.AMBIENT_SCRIM_NIGHT_PEAK, bg)
                    val fg = UiDesignSpec.compositeOver(col, surf)
                    val cr = UiDesignSpec.contrastRatio(fg, surf)
                    check(cr >= 4.5, "[QW-UI-05] $name unscaled WCAG CR=${"%.2f".format(cr)} < 4.5 on bg=0x${Integer.toHexString(bg)}")
                }
            }
            for (name in listOf("NOW_PLAYING_ACCENT_NIGHT", "NOW_PLAYING_SUB_NIGHT")) {
                val col = tokens[name]!!
                for (bg in backdrops) {
                    val surf = UiDesignSpec.compositeOver(UiDesignSpec.NOW_PLAYING_TOP, bg)
                    val fg = UiDesignSpec.compositeOver(col, surf)
                    val cr = UiDesignSpec.contrastRatio(fg, surf)
                    check(cr >= 4.5, "[QW-UI-05] $name WCAG CR=${"%.2f".format(cr)} < 4.5 on bg=0x${Integer.toHexString(bg)}")
                }
            }

            // Alpha=184 night clock dim over 55% night-dimmed white wallpaper + nightPeak/nightMid scrim >= 4.5:1
            val nightPeak = UiDesignSpec.AMBIENT_SCRIM_NIGHT_PEAK
            val nightMid = (((((nightPeak ushr 24) and 0xFF) * 88) / 100) shl 24) or (nightPeak and 0x00FFFFFF)
            val nightWallpaper = UiDesignSpec.compositeOver(0x8C000000.toInt(), white)
            for (name in ambientNightTokens) {
                val col = tokens[name]!!
                for (scrim in intArrayOf(nightPeak, nightMid)) {
                    val bg = UiDesignSpec.compositeOver(scrim, nightWallpaper)
                    val fg = UiDesignSpec.compositeOver(scaleA(col, 184), bg)
                    val cr = UiDesignSpec.contrastRatio(fg, bg)
                    check(cr >= 4.5, "[QW-UI-05] $name at alpha=184 WCAG CR=${"%.2f".format(cr)} < 4.5")
                }
            }
        }

        val ambSrc = readUiFile("AmbientClockRenderer.kt")
        check(
            ambSrc.contains("UiDesignSpec.AMBIENT_TIME_TEXT_NIGHT") &&
                ambSrc.contains("UiDesignSpec.AMBIENT_DATE_TEXT_NIGHT") &&
                ambSrc.contains("UiDesignSpec.AMBIENT_META_TEXT_NIGHT"),
            "[QW-UI-05] AmbientClockRenderer must apply warm night SSOT tokens across time, date, and meta"
        )
        val widSrc = readUiFile("HomeWidgetsRenderer.kt")
        val cacheSrc = readUiFile("HomeSurfaceCache.kt")
        check(widSrc.contains("UiDesignSpec.NOW_PLAYING_SUB_NIGHT"), "[QW-UI-05] HomeWidgetsRenderer must apply NOW_PLAYING_SUB_NIGHT under nightActive")
        check(cacheSrc.contains("UiDesignSpec.NOW_PLAYING_ACCENT_NIGHT"), "[QW-UI-05] HomeSurfaceCache.nowPlayingCard must apply NOW_PLAYING_ACCENT_NIGHT under nightActive")
    }

    // ------------------------------------------------------------ [QW-FT-01] Optional Favorites-Only Dock (dockPinnedOnly)

    private fun testQwFt01DockPinnedOnlyCanvasAndRenderer() {
        val allSix = listOf(
            AppEntry("com.p1", "Main", "Pin 1", true, 1L),
            AppEntry("com.p2", "Main", "Pin 2", true, 2L),
            AppEntry("com.a1", "Main", "App 1", true, 3L),
            AppEntry("com.a2", "Main", "App 2", true, 4L),
            AppEntry("com.a3", "Main", "App 3", true, 5L),
            AppEntry("com.a4", "Main", "App 4", true, 6L)
        )
        val pinnedTwo = setOf("com.p1", "com.p2")

        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        check(hasField(hcv, "dockPinnedOnly"), "[QW-FT-01] HomeCanvasView must track dockPinnedOnly state")
        val activeDockM = HomeCanvasView::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("activeDockApps") && it.parameterCount == 0
        }?.apply { isAccessible = true }
        val recomputeM = HomeCanvasView::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("recomputeDockApps") && it.parameterCount == 0
        }?.apply { isAccessible = true }
        check(activeDockM != null && recomputeM != null, "[QW-FT-01] HomeCanvasView must expose activeDockApps() & recomputeDockApps()")
        check(hasField(HomeRenderFrame(), "dockApps"), "[QW-FT-01] HomeRenderFrame must carry separate dockApps list for Dock vs Grid")

        if (activeDockM != null && recomputeM != null && hasField(hcv, "dockPinnedOnly")) {
            val host = RecordingHost()
            setField(hcv, "host", host)
            setField(hcv, "apps", allSix)
            setField(hcv, "pinnedSet", pinnedTwo)
            setField(hcv, "visibleTopCount", 4)
            setField(hcv, "animEnabled", false)
            setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 0))

            // 1. Default dockPinnedOnly=false shows all 6 apps in Dock
            setField(hcv, "dockPinnedOnly", false)
            recomputeM.invoke(hcv)
            @Suppress("UNCHECKED_CAST")
            val dockAll = activeDockM.invoke(hcv) as List<AppEntry>
            check(dockAll.size == 6, "[QW-FT-01] dockPinnedOnly=false must keep all 6 apps in Dock, got ${dockAll.size}")

            // 2. dockPinnedOnly=true with 2 pinned shows strictly 2 pinned apps in Dock while Grid keeps all 6
            setField(hcv, "dockPinnedOnly", true)
            recomputeM.invoke(hcv)
            @Suppress("UNCHECKED_CAST")
            val dockPinned = activeDockM.invoke(hcv) as List<AppEntry>
            check(dockPinned.map { it.packageName } == listOf("com.p1", "com.p2"), "[QW-FT-01] dockPinnedOnly=true must filter Dock to pinned apps: ${dockPinned.map { it.packageName }}")

            // 3. Index 2 in Dock is All Apps tile -> activating switches to GRID with all 6 visible apps
            setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 2))
            val activateM = HomeCanvasView::class.java.getDeclaredMethod("activateCurrent").apply { isAccessible = true }
            try { activateM.invoke(hcv) } catch (_: Throwable) {}
            val navGrid = getField(hcv, "nav") as HomeNavigation.NavState
            check(navGrid.mode == HomeMode.GRID && navGrid.openedGridFromDock, "[QW-FT-01] OK on index 2 (All Apps) in 2-pinned Dock must open Grid: $navGrid")
            @Suppress("UNCHECKED_CAST")
            val gridApps = getField(hcv, "apps") as List<AppEntry>
            check(gridApps.size == 6, "[QW-FT-01] Grid must still contain all 6 visible apps")

            // 4. BACK from Grid focused on unpinned app #5 clamps focus cleanly into 2-pinned Dock [0..2]
            setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.GRID, openedGridFromDock = true, row = HomeNavigation.ROW_CONTENT, focusIndex = 5))
            val backM = HomeCanvasView::class.java.getDeclaredMethod("handleBackKey").apply { isAccessible = true }
            try { backM.invoke(hcv) } catch (_: Throwable) {}
            val navBack = getField(hcv, "nav") as HomeNavigation.NavState
            check(navBack.mode == HomeMode.DOCK && navBack.focusIndex in 0..2, "[QW-FT-01] BACK from Grid idx=5 must clamp into 2-pinned Dock [0..2], got $navBack")

            // 5. Unpinning the last app seamlessly falls back to all 6 visible apps in Dock
            setField(hcv, "pinnedSet", emptySet<String>())
            recomputeM.invoke(hcv)
            @Suppress("UNCHECKED_CAST")
            val dockFallback = activeDockM.invoke(hcv) as List<AppEntry>
            check(dockFallback.size == 6, "[QW-FT-01] 0 pinned apps with dockPinnedOnly=true must fall back to all 6 apps, got ${dockFallback.size}")

            // 6. HomeRenderer.hitTest honors dockApps (2) in DOCK mode and full apps (6) in GRID mode
            val renderer = unsafeAlloc(HomeRenderer::class.java)
            val topBar = unsafeAlloc(TopBarRenderer::class.java)
            setField(topBar, "visibleList", ArrayList<TopAction>())
            val widgets = unsafeAlloc(HomeWidgetsRenderer::class.java)
            setField(renderer, "topBar", topBar)
            setField(renderer, "widgets", widgets)
            setField(renderer, "lastDockW", -1); setField(renderer, "lastGridW", -1)
            setField(renderer, "viewportH", 1080); setField(renderer, "u", 1f)

            val frame = HomeRenderFrame()
            frame.updateCore(
                1920, 1080, HomeNavigation.NavState(mode = HomeMode.DOCK), allSix, SystemStatus(),
                false, "", "", HomeNavigation.computeTargetDockScroll(0, 2, 9), 1f, 255, false
            )
            setField(frame, "dockApps", allSix.take(2))
            val dock2 = UiDesignSpec.computeDockLayout(1920, 1080, 2)
            val allAppsCx = UiDesignSpec.dockTileCenterX(dock2, 2, HomeNavigation.computeTargetDockScroll(0, 2, 9))
            val hitDock = renderer.hitTest(allAppsCx, dock2.tileTop + dock2.halfIcon, frame)
            check(hitDock == HomeHitTarget.AppTile(2), "[QW-FT-01] HomeRenderer.hitTest in 2-pinned DOCK must hit All Apps at index 2, got $hitDock")

            frame.updateCore(
                1920, 1080, HomeNavigation.NavState(mode = HomeMode.GRID), allSix, SystemStatus(),
                false, "", "", 0f, 1f, 255, false
            )
            val grid = UiDesignSpec.computeGridLayout(1920, 1080)
            val cell5 = UiDesignSpec.gridCellRect(grid, 5)
            val hitGrid = renderer.hitTest(cell5.centerX, cell5.centerY, frame)
            check(hitGrid == HomeHitTarget.AppTile(5), "[QW-FT-01] HomeRenderer.hitTest in GRID must hit unpinned app at index 5, got $hitGrid")
        }
    }

    // ------------------------------------------------------------ CC7 Stage 2A Recording Android Test Harnesses

    internal class RecordingRectF : RectF() {
        override fun set(left: Float, top: Float, right: Float, bottom: Float) {
            this.left = left; this.top = top; this.right = right; this.bottom = bottom
        }
        override fun set(src: RectF) {
            this.left = src.left; this.top = src.top; this.right = src.right; this.bottom = src.bottom
        }
    }

    internal class RecordingPath : Path() {
        var moveCount: Int = 0
        var lineCount: Int = 0
        var cubicCount: Int = 0
        var closeCount: Int = 0
        var addCircleCount: Int = 0
        var opCount: Int = 0
        override fun reset() { moveCount = 0; lineCount = 0; cubicCount = 0; closeCount = 0; addCircleCount = 0; opCount = 0 }
        override fun moveTo(x: Float, y: Float) { moveCount++ }
        override fun lineTo(x: Float, y: Float) { lineCount++ }
        override fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) { cubicCount++ }
        override fun close() { closeCount++ }
        override fun addCircle(x: Float, y: Float, radius: Float, dir: Direction) { addCircleCount++ }
        override fun op(path: Path, op: Op): Boolean { opCount++; return true }
    }

    internal class RecordingPaint : Paint() {
        private var col: Int = 0xFF000000.toInt()
        private var alp: Int = 255
        private var cf: ColorFilter? = null
        private var sz: Float = 16f
        private var alignVal: Align = Align.LEFT
        private var sh: Shader? = null
        private var sw: Float = 1f
        var lastTextSize: Float = 16f
        var lastLetterSpacing: Float = 0f
        var lastFontFeatures: String? = null
        var lastRawSetAlpha: Int = 255
        override fun setColor(color: Int) { col = color; alp = (color ushr 24) and 0xFF }
        override fun getColor(): Int = col
        override fun setAlpha(a: Int) { lastRawSetAlpha = a; alp = a and 0xFF; col = (alp shl 24) or (col and 0x00FFFFFF) }
        override fun getAlpha(): Int = alp
        override fun setColorFilter(filter: ColorFilter?): ColorFilter? { cf = filter; return filter }
        override fun getColorFilter(): ColorFilter? = cf
        override fun setTypeface(typeface: Typeface?): Typeface? = typeface
        override fun setTextSize(textSize: Float) { sz = textSize; lastTextSize = textSize }
        override fun getTextSize(): Float = sz
        override fun setTextAlign(align: Align?) { if (align != null) alignVal = align }
        override fun setLetterSpacing(letterSpacing: Float) { lastLetterSpacing = letterSpacing }
        override fun setFontFeatureSettings(settings: String?) { lastFontFeatures = settings }
        override fun setStrokeWidth(width: Float) { sw = width }
        override fun setStrokeCap(cap: Cap?) = Unit
        override fun setStrokeJoin(join: Join?) = Unit
        override fun setShader(shader: Shader?): Shader? { sh = shader; return shader }
        override fun setStyle(style: Style?) = Unit
        override fun getFontMetrics(metrics: FontMetrics?): Float {
            if (metrics != null) { metrics.ascent = -sz * 0.8f; metrics.descent = sz * 0.2f }
            return sz
        }
        override fun measureText(text: String?): Float = (text?.length ?: 0) * (sz * 0.55f)
        override fun breakText(text: String?, measureForwards: Boolean, maxWidth: Float, measuredWidth: FloatArray?): Int {
            val s = text ?: return 0
            val cw = (sz * 0.55f).coerceAtLeast(1f)
            val cnt = floor((maxWidth / cw).toDouble()).toInt().coerceIn(0, s.length)
            if (measuredWidth != null && measuredWidth.isNotEmpty()) measuredWidth[0] = cnt * cw
            return cnt
        }
    }

    internal data class DrawnTextOp(val text: String, val x: Float, val y: Float, val color: Int, val alpha: Int, val width: Float)
    internal data class DrawnRectOp(val left: Float, val top: Float, val right: Float, val bottom: Float, val color: Int)

    internal class RecordingCanvas : Canvas() {
        var cw: Int = 1920
        var ch: Int = 1080
        var throwOnDrawBitmap: RuntimeException? = null
        var throwOnDrawColor: RuntimeException? = null
        val colorsDrawn = ArrayList<Int>()
        val drawOpColors = ArrayList<Int>()
        val texts = ArrayList<DrawnTextOp>()
        val roundRects = ArrayList<DrawnRectOp>()
        var bitmapDrawCount: Int = 0
        override fun getWidth(): Int = cw
        override fun getHeight(): Int = ch
        override fun save(): Int = 1
        override fun restore() = Unit
        override fun translate(dx: Float, dy: Float) = Unit
        override fun scale(sx: Float, sy: Float) = Unit
        override fun drawColor(color: Int) {
            throwOnDrawColor?.let { throw it }
            colorsDrawn.add(color)
        }
        override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
            drawOpColors.add(paint.color)
        }
        override fun drawLine(startX: Float, startY: Float, stopX: Float, stopY: Float, paint: Paint) {
            drawOpColors.add(paint.color)
        }
        override fun drawArc(oval: RectF, startAngle: Float, sweepAngle: Float, useCenter: Boolean, paint: Paint) {
            drawOpColors.add(paint.color)
        }
        override fun drawRect(left: Float, top: Float, right: Float, bottom: Float, paint: Paint) {
            drawOpColors.add(paint.color)
        }
        override fun drawRoundRect(rect: RectF, rx: Float, ry: Float, paint: Paint) {
            drawOpColors.add(paint.color)
            roundRects.add(DrawnRectOp(rect.left, rect.top, rect.right, rect.bottom, paint.color))
        }
        override fun drawPath(path: Path, paint: Paint) {
            drawOpColors.add(paint.color)
        }
        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
            drawOpColors.add(paint.color)
            texts.add(DrawnTextOp(text, x, y, paint.color, paint.alpha, paint.measureText(text)))
        }
        override fun drawBitmap(bitmap: Bitmap, left: Float, top: Float, paint: Paint?) {
            throwOnDrawBitmap?.let { throw it }
            bitmapDrawCount++
        }
        override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: RectF, paint: Paint?) {
            throwOnDrawBitmap?.let { throw it }
            bitmapDrawCount++
        }
        override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) {
            throwOnDrawBitmap?.let { throw it }
            bitmapDrawCount++
        }
    }

    internal class TestSurface : Surface(null as android.graphics.SurfaceTexture?) {
        var valid: Boolean = true
        override fun isValid(): Boolean = valid
    }

    internal class TestColorFilter : ColorFilter()

    private fun newRecCanvas(w: Int = 1920, h: Int = 1080): RecordingCanvas =
        unsafeAlloc(RecordingCanvas::class.java).apply {
            cw = w; ch = h
            setField(this, "colorsDrawn", ArrayList<Int>())
            setField(this, "drawOpColors", ArrayList<Int>())
            setField(this, "texts", ArrayList<DrawnTextOp>())
            setField(this, "roundRects", ArrayList<DrawnRectOp>())
        }

    private fun newRecPaint(): RecordingPaint =
        unsafeAlloc(RecordingPaint::class.java).apply {
            setField(this, "col", 0xFF000000.toInt())
            setField(this, "alp", 255)
            setField(this, "sz", 16f)
            setField(this, "lastTextSize", 16f)
            setField(this, "alignVal", Paint.Align.LEFT)
            setField(this, "sw", 1f)
        }

    private fun newRecRectF(): RecordingRectF = unsafeAlloc(RecordingRectF::class.java)
    private fun newRecPath(): RecordingPath = unsafeAlloc(RecordingPath::class.java)

    // ------------------------------------------------------------ [UX-003] TopTooltip clock clearance & safe top

    private fun testUx003TopTooltipClockClearanceAndSafeTop() {
        val viewports = listOf(640 to 480, 800 to 600, 1024 to 768, 1280 to 720, 1920 to 1080)
        for ((w, h) in viewports) {
            val u = UiDesignSpec.scaleUnit(h)
            val sx = UiDesignSpec.safeMarginX(w, u)
            val sy = UiDesignSpec.safeMarginY(h, u)
            val safe = UiDesignSpec.safeRect(w, h)
            val tb = UiDesignSpec.computeTopBarLayout(w, h, listOf(156f * u, 54f * u, 148f * u, 256f * u, 54f * u, 54f * u, 54f * u))
            val clockR = tb.clockRect.right
            val minLeft = max(sx, clockR + 16f * u)
            for (tipW in floatArrayOf(140f * u, 260f * u, 500f * u, 1600f * u)) {
                val anchor = tb.actionRects.firstOrNull { !it.isEmpty } ?: continue
                val tip = UiDesignSpec.computeTopTooltipRect(w, h, anchor, tipW, clockR)
                if (!tip.isEmpty) {
                    check(tip.left >= minLeft - 0.05f, "[UX-003] Tooltip left=${tip.left} breached clock clearance minLeft=$minLeft at ${w}x$h tipW=$tipW")
                    check(!tip.intersects(tb.clockRect), "[UX-003] Tooltip overlaps clockRect at ${w}x$h tipW=$tipW: $tip vs ${tb.clockRect}")
                    check(tip.containedIn(safe, eps = 0.05f), "[UX-003] Tooltip exited safeRect at ${w}x$h tipW=$tipW: $tip vs $safe")
                }
            }
            // When clock fills up to right safe edge (no space right of clock) -> MUST return RectSpec.EMPTY
            val noSpaceTip = UiDesignSpec.computeTopTooltipRect(w, h, UiDesignSpec.RectSpec(w - sx - 50f, sy, w - sx, sy + 54f * u), 200f * u, w - sx)
            check(noSpaceTip.isEmpty, "[UX-003] Tooltip with zero right-of-clock width must return EMPTY at ${w}x$h, got $noSpaceTip")

            // Off-top anchor must clamp tip.top >= sy
            val highAnchor = UiDesignSpec.RectSpec(w - sx - 60f, -100f, w - sx, -20f)
            val clampedTop = UiDesignSpec.computeTopTooltipRect(w, h, highAnchor, 140f * u, clockR)
            check(clampedTop.isEmpty || clampedTop.top >= sy - 0.01f, "[UX-003] Tooltip top=${clampedTop.top} < sy=$sy at ${w}x$h")
        }
    }

    // ------------------------------------------------------------ [UX-004] WCAG 2.2 AA Night dim 30..82% & TopClock full box

    private fun testUx004WcagNightDim30AndTopClockBox() {
        val white = 0xFFFFFFFF.toInt()
        fun scaleA(argb: Int, m: Int): Int = ((((argb ushr 24) and 0xFF) * m / 255) shl 24) or (argb and 0x00FFFFFF)

        // 1. All 4 ambient night text tokens >= 4.5:1 across legal 30..82% nightDimPercent at both peak & mid (88%) scrim over #FFFFFF
        val nightPeak = UiDesignSpec.AMBIENT_SCRIM_NIGHT_PEAK
        val nightMid = (((((nightPeak ushr 24) and 0xFF) * 88) / 100) shl 24) or (nightPeak and 0x00FFFFFF)
        val nightTokens = listOf(
            "AMBIENT_TIME_TEXT_NIGHT" to UiDesignSpec.AMBIENT_TIME_TEXT_NIGHT,
            "AMBIENT_DATE_TEXT_NIGHT" to UiDesignSpec.AMBIENT_DATE_TEXT_NIGHT,
            "AMBIENT_META_TEXT_NIGHT" to UiDesignSpec.AMBIENT_META_TEXT_NIGHT,
            "AMBIENT_NP_TEXT_NIGHT" to UiDesignSpec.AMBIENT_NP_TEXT_NIGHT
        )
        for (dimPct in intArrayOf(30, 40, 55, 70, 82)) {
            val dimA = Math.round(dimPct * 255.0 / 100.0).toInt().coerceIn(0, 255)
            val dimmedWhite = UiDesignSpec.compositeOver(dimA shl 24, white)
            for ((name, tok) in nightTokens) {
                for ((scName, scrim) in listOf("peak" to nightPeak, "mid88" to nightMid)) {
                    val bg = UiDesignSpec.compositeOver(scrim, dimmedWhite)
                    val fg = UiDesignSpec.compositeOver(scaleA(tok, 184), bg)
                    val cr = UiDesignSpec.contrastRatio(fg, bg)
                    check(cr >= 4.5, "[UX-004] Night $name ($scName, dim=$dimPct%) WCAG CR=${"%.2f".format(cr)} < 4.5")
                }
            }
        }

        // 2. Day TopClock digits (alpha=245) maintain >= 3.0:1 across full bounding box (sx..sx+360u, sy..sy+104u) on all standardViewports
        for ((w, h) in standardViewports) {
            val u = UiDesignSpec.scaleUnit(h)
            val sx = UiDesignSpec.safeMarginX(w, u)
            val sy = UiDesignSpec.safeMarginY(h, u)
            val spec = UiDesignSpec.computeClockScrimSpec(w, h)
            check(((UiDesignSpec.clockScrimArgbAt(spec, 0f, 0f) ushr 24) and 0xFF) == 0, "[UX-004] Flush (0,0) seam must remain 0 at ${w}x$h")
            for (xOff in floatArrayOf(0f, 90f, 180f, 270f, 360f)) {
                for (yOff in floatArrayOf(0f, 14f, 48f, 90f, 104f)) {
                    val scrimAt = UiDesignSpec.clockScrimArgbAt(spec, sx + xOff * u, sy + yOff * u)
                    val bg = UiDesignSpec.compositeOver(scrimAt, white)
                    val fg = UiDesignSpec.compositeOver(scaleA(UiDesignSpec.TOP_CLOCK_TEXT, 245), bg)
                    val cr = UiDesignSpec.contrastRatio(fg, bg)
                    check(cr >= 3.0, "[UX-004] Day TopClock at ${w}x$h (+${xOff}u,+${yOff}u) CR=${"%.2f".format(cr)} < 3.0")
                }
            }
        }
    }

    // ------------------------------------------------------------ [BUG-035] drawWifiIcon masterAlpha & single-scale

    private fun testBug035DrawWifiIconMasterAlphaAndSingleScale() {
        val c0 = newRecCanvas()
        val fp = newRecPaint(); val sp = newRecPaint(); val rf = newRecRectF()
        UiVectorIcons.drawWifiIcon(c0, 50f, 40f, 16f, bars = 4, online = true, u = 1f, fillPaint = fp, strokePaint = sp, tmpRect = rf, activeColor = 0xFFFFFFFF.toInt(), masterAlpha = 0)
        check(c0.drawOpColors.size == 4, "[BUG-035] drawWifiIcon online must issue 4 draw ops (dot + 3 arcs), got ${c0.drawOpColors.size}")
        check(c0.drawOpColors.all { ((it ushr 24) and 0xFF) == 0 }, "[BUG-035] drawWifiIcon(masterAlpha=0) leaked opaque active elements: ${c0.drawOpColors.map { Integer.toHexString(it) }}")

        val c64 = newRecCanvas()
        UiVectorIcons.drawWifiIcon(c64, 50f, 40f, 16f, bars = 2, online = true, u = 1f, fillPaint = fp, strokePaint = sp, tmpRect = rf, activeColor = 0xFFFFFFFF.toInt(), masterAlpha = 64)
        val alphas64 = c64.drawOpColors.map { (it ushr 24) and 0xFF }
        val expectedDim = (0x78 * 64) / 255
        check(alphas64 == listOf(64, 64, expectedDim, expectedDim), "[BUG-035] drawWifiIcon(masterAlpha=64, bars=2) alpha mismatch: $alphas64 vs [64, 64, $expectedDim, $expectedDim]")

        val cOff = newRecCanvas()
        UiVectorIcons.drawWifiIcon(cOff, 50f, 40f, 16f, bars = 0, online = false, u = 1f, fillPaint = fp, strokePaint = sp, tmpRect = rf, activeColor = 0xFFFFFFFF.toInt(), masterAlpha = 0)
        check(cOff.drawOpColors.size == 5 && cOff.drawOpColors.all { ((it ushr 24) and 0xFF) == 0 }, "[BUG-035] drawWifiIcon offline(masterAlpha=0) must be 100% transparent")

        // DialogGlyphDrawable must pass unscaled base `color` (not `effCol`) into drawWifiIcon so alpha isn't double-scaled
        val vecSrc = readUiFile("UiVectorIcons.kt")
        val wifiLine = vecSrc.lines().firstOrNull { it.contains("DialogGlyph.WIFI") || it.contains("drawWifiIcon(c, cx, cy + r * 0.58f") }
        val wifiBlockIdx = vecSrc.indexOf("DialogGlyph.WIFI")
        val wifiSnippet = if (wifiBlockIdx >= 0) vecSrc.substring(wifiBlockIdx, min(vecSrc.length, wifiBlockIdx + 220)) else ""
        check(wifiSnippet.contains(", color, drawableAlpha)") && !wifiSnippet.contains(", effCol, drawableAlpha)"),
            "[BUG-035] DialogGlyphDrawable WIFI branch must pass unscaled color (not effCol) to drawWifiIcon: $wifiLine")
    }

    // ------------------------------------------------------------ [BUG-036] snapGraphemeIndex ZWJ & high surrogate

    private fun testBug036SnapGraphemeIndexNoDanglingZwjOrSurrogate() {
        val paint = unsafeAlloc(FixedWidthTestPaint::class.java)
        check(UiVectorIcons.snapGraphemeIndex("A\u200DB", 2) == 1, "[BUG-036] snapGraphemeIndex('A\\u200DB', 2) must back up to 1, got ${UiVectorIcons.snapGraphemeIndex("A\u200DB", 2)}")
        check(UiVectorIcons.snapGraphemeIndex("A\uD83DB", 2) == 1, "[BUG-036] snapGraphemeIndex('A\\uD83DB', 2) must back up to 1, got ${UiVectorIcons.snapGraphemeIndex("A\uD83DB", 2)}")
        check(UiVectorIcons.snapGraphemeIndex("A\u200D\u200DB", 3) == 1, "[BUG-036] multiple trailing ZWJ must back up to 1")
        check(UiVectorIcons.snapGraphemeIndex("A\uD83D\u200DB", 3) == 1, "[BUG-036] high surrogate + ZWJ must back up to 1")
        check(UiVectorIcons.snapGraphemeIndex("\u200DB", 1) == 0, "[BUG-036] leading ZWJ must back up to 0")
        check(UiVectorIcons.snapGraphemeIndex("\uD83DB", 1) == 0, "[BUG-036] leading unpaired high surrogate must back up to 0")
        check(UiVectorIcons.ellipsize("A\u200DBZ", paint, 30f) == "A…", "[BUG-036] ellipsize('A\\u200DBZ', 30f) must be 'A…', got '${UiVectorIcons.ellipsize("A\u200DBZ", paint, 30f)}'")
        check(UiVectorIcons.ellipsize("A\uD83DBZ", paint, 30f) == "A…", "[BUG-036] ellipsize('A\\uD83DBZ', 30f) must be 'A…', got '${UiVectorIcons.ellipsize("A\uD83DBZ", paint, 30f)}'")
    }

    // ------------------------------------------------------------ [BUG-037] WeatherGlyphDrawable & DialogGlyphDrawable contract

    private fun testBug037GlyphDrawablesAndroidContract() {
        val wCls = Class.forName("com.will.ambienthome.ui.UiVectorIcons\$WeatherGlyphDrawable")
        val dCls = Class.forName("com.will.ambienthome.ui.UiVectorIcons\$DialogGlyphDrawable")

        fun verifyDrawableSubclass(cls: Class<*>, label: String) {
            val d = unsafeAlloc(cls) as Drawable
            setField(d, "fill", newRecPaint())
            setField(d, "stroke", newRecPaint())
            setField(d, "p1", newRecPath())
            setField(d, "p2", newRecPath())
            setField(d, "rf", newRecRectF())
            setField(d, "drawableAlpha", 255)
            if (hasField(d, "color")) setField(d, "color", 0xFF7FD8A0.toInt())

            // 1. Overridden getAlpha() returns real alpha without hitting Android Drawable.getAlpha() stub
            val a0 = try { d.alpha } catch (t: Throwable) { -999 }
            check(a0 == 255, "[BUG-037] $label must override getAlpha() returning 255, got $a0")

            // 2. Overridden getColorFilter() returns real ColorFilter without hitting stub
            var cf0Threw = false
            val cf0 = try { d.colorFilter } catch (_: Throwable) { cf0Threw = true; null }
            check(!cf0Threw && cf0 == null, "[BUG-037] $label must override getColorFilter() returning null initially")

            // 3. setAlpha mutation must invoke invalidateSelf() (reaching Drawable.invalidateSelf stub on JVM)
            var invOnAlpha = false
            try { d.alpha = 128 } catch (t: Throwable) {
                invOnAlpha = unwrapCause(t).stackTrace.any { "${it.className}.${it.methodName}".contains("Drawable.invalidateSelf") }
            }
            check(invOnAlpha, "[BUG-037] $label.setAlpha(128) must invoke invalidateSelf()")
            check((try { d.alpha } catch (_: Throwable) { -1 }) == 128, "[BUG-037] $label.getAlpha() must reflect mutated 128")

            // Redundant setAlpha(128) must NOT spuriously invalidateSelf()
            var invSameAlpha = false
            try { d.alpha = 128 } catch (_: Throwable) { invSameAlpha = true }
            check(!invSameAlpha, "[BUG-037] $label.setAlpha(same=128) should not spuriously invalidate")

            // 4. setColorFilter mutation must store & invoke invalidateSelf()
            val testCf = unsafeAlloc(TestColorFilter::class.java)
            var invOnCf = false
            try { d.colorFilter = testCf } catch (t: Throwable) {
                invOnCf = unwrapCause(t).stackTrace.any { "${it.className}.${it.methodName}".contains("Drawable.invalidateSelf") }
            }
            check(invOnCf, "[BUG-037] $label.setColorFilter(cf) must invoke invalidateSelf()")
            check((try { d.colorFilter } catch (_: Throwable) { null }) === testCf, "[BUG-037] $label.getColorFilter() must return stored filter")

            // 5. draw() with drawableAlpha == 0 MUST return early without touching bounds/canvas
            setField(d, "drawableAlpha", 0)
            val recCanvas = newRecCanvas()
            var draw0Threw: Throwable? = null
            try { d.draw(recCanvas) } catch (t: Throwable) { draw0Threw = t }
            check(draw0Threw == null && recCanvas.drawOpColors.isEmpty(), "[BUG-037] $label.draw() with alpha==0 must return early cleanly: $draw0Threw")
        }

        verifyDrawableSubclass(wCls, "WeatherGlyphDrawable")
        verifyDrawableSubclass(dCls, "DialogGlyphDrawable")

        // Verify bounds.isEmpty early-return guard present in both draw() methods
        val vecSrc = readUiFile("UiVectorIcons.kt")
        val wStart = vecSrc.indexOf("private class WeatherGlyphDrawable")
        val dStart = vecSrc.indexOf("private class DialogGlyphDrawable")
        val wSrc = if (wStart >= 0 && dStart > wStart) vecSrc.substring(wStart, dStart) else ""
        val dSrc = if (dStart >= 0) vecSrc.substring(dStart) else ""
        check(wSrc.contains(".isEmpty") && dSrc.contains(".isEmpty"), "[BUG-037] Both Drawable subclasses must return early when bounds.isEmpty")
    }

    // ------------------------------------------------------------ [BUG-027] onHomePressed clears blackout, chromeAlpha & input guards

    private fun testBug027OnHomePressedClearsBlackoutAndGuards() {
        val host = RecordingHost()
        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        val app1 = AppEntry("com.one.tv", "com.one.tv.Main", "One", true, 1L)
        setField(hcv, "host", host)
        setField(hcv, "apps", listOf(app1))
        setField(hcv, "dockApps", listOf(app1))
        setField(hcv, "visibleTopCount", 4)
        setField(hcv, "cachedTime", "22:30")
        setField(hcv, "cachedDate", "Пн")
        setField(hcv, "minuteTickCount", 3)
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 0, ambientActive = true))
        setField(hcv, "ambientBlackout", true)
        setField(hcv, "suppressNextCenterKeyUp", true)
        setField(hcv, "suppressNextTouchUp", true)
        setField(hcv, "centerLongPressed", true)
        setField(hcv, "pressScale", 0.96f)
        setField(hcv, "animEnabled", false)
        setField(hcv, "chromeAlpha", 0)

        try { hcv.onHomePressed(HomeMode.DOCK) } catch (_: Throwable) {}
        val navAfter = getField(hcv, "nav") as HomeNavigation.NavState
        check(!navAfter.ambientActive, "[BUG-027] onHomePressed must exit ambientActive")
        check(getField(hcv, "ambientBlackout") == false, "[BUG-027] onHomePressed must clear ambientBlackout=false")
        check(getField(hcv, "suppressNextCenterKeyUp") == false, "[BUG-027] onHomePressed must clear suppressNextCenterKeyUp")
        check(getField(hcv, "suppressNextTouchUp") == false, "[BUG-027] onHomePressed must clear suppressNextTouchUp")
        check(getField(hcv, "centerLongPressed") == false, "[BUG-027] onHomePressed must clear centerLongPressed")
        check(getField(hcv, "pressScale") == 1f, "[BUG-027] onHomePressed must reset pressScale=1f")
        check(getField(hcv, "chromeAlpha") == 255, "[BUG-027] onHomePressed with animEnabled=false must reconcile chromeAlpha=255")
        check(host.ambientUpdates == listOf(false), "[BUG-027] onHomePressed must notify host ambient exit once: ${host.ambientUpdates}")

        // Subsequent setAmbientMode(false) MUST be a clean no-op (no extra syncAmbientClock or invalidate)
        var noopThrew: Throwable? = null
        try { hcv.setAmbientMode(false) } catch (t: Throwable) { noopThrew = t }
        check(noopThrew == null && host.ambientUpdates.size == 1, "[BUG-027] Subsequent setAmbientMode(false) must be a clean no-op: threw=$noopThrew updates=${host.ambientUpdates}")

        // Also test animEnabled=true fade-in reconciliation
        if (hasField(hcv, "uptimeClockMs")) {
            setField(hcv, "uptimeClockMs", { 7777L })
            setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, ambientActive = true))
            setField(hcv, "ambientBlackout", true)
            setField(hcv, "animEnabled", true)
            setField(hcv, "chromeAlpha", 255)
            try { hcv.onHomePressed(HomeMode.DOCK) } catch (_: Throwable) {}
            check(getField(hcv, "chromeAlpha") == 0 && getField(hcv, "chromeAnimStartMs") == 7777L,
                "[BUG-027] onHomePressed with animEnabled=true must arm chromeAlpha=0 fade-in")
        }
    }

    // ------------------------------------------------------------ [BUG-028] Countdown precedence, ambient wake & boot cancel

    private fun testBug028CountdownPrecedenceAmbientWakeAndBootCancel() {
        val hcvSrc = readUiFile("HomeCanvasView.kt")
        val onKeyIdx = hcvSrc.indexOf("override fun onKeyDown(")
        val ambKeyCall = hcvSrc.indexOf("handleAmbientKey(", onKeyIdx.coerceAtLeast(0))
        val cdKeyCall = hcvSrc.indexOf("handleCountdownKey(", onKeyIdx.coerceAtLeast(0))
        check(cdKeyCall in 0 until ambKeyCall, "[BUG-028] onKeyDown must evaluate handleCountdownKey BEFORE handleAmbientKey (cd=$cdKeyCall, amb=$ambKeyCall)")

        val host = RecordingHost()
        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        setField(hcv, "host", host)
        setField(hcv, "cachedTime", "22:30"); setField(hcv, "cachedDate", "Пн")
        setField(hcv, "animEnabled", false)
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, ambientActive = true))
        setField(hcv, "ambientBlackout", true)
        setField(hcv, "sleepTimer", SleepTimerState(active = true, remainingSec = 10, warningActive = true))
        setField(hcv, "countdownBanner", "Таймер сна: 10 с  ·  OK: +15 мин  ·  Назад: отмена")

        // 1. Live handleKeyDown during ambient + countdown: DPAD_RIGHT & MEDIA_PLAY_PAUSE must cancel countdown & wake ambient, NOT switch wallpaper
        val handleKeyDownM = HomeCanvasView::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("handleKeyDown") && it.parameterCount == 3
        }?.apply { isAccessible = true }
        check(handleKeyDownM != null, "[BUG-028] HomeCanvasView must expose handleKeyDown for direct onKeyDown precedence execution")
        if (handleKeyDownM != null) {
            for (kc in intArrayOf(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
                host.events.clear(); host.ambientUpdates.clear()
                setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, ambientActive = true))
                setField(hcv, "ambientBlackout", false)
                try { handleKeyDownM.invoke(hcv, kc, true, null) } catch (_: Throwable) {}
                check(host.events == listOf(HomeCanvasView.HomeEvent.USER_ACTIVITY, HomeCanvasView.HomeEvent.CANCEL_COUNTDOWN),
                    "[BUG-028] key=$kc during ambient+countdown must emit USER_ACTIVITY+CANCEL_COUNTDOWN, got ${host.events}")
                val navNow = getField(hcv, "nav") as HomeNavigation.NavState
                check(!navNow.ambientActive, "[BUG-028] key=$kc during ambient+countdown must wake ambient")
            }
        }

        // 2. handleCountdownKey wakes ambient cleanly when snoozing sleep warning with OK
        host.events.clear(); host.ambientUpdates.clear()
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, ambientActive = true))
        setField(hcv, "ambientBlackout", true)
        setField(hcv, "suppressNextCenterKeyUp", false)
        try { hcv.handleCountdownKey(KeyEvent.KEYCODE_DPAD_CENTER, true) } catch (_: Throwable) {}
        val navAfterSnooze = getField(hcv, "nav") as HomeNavigation.NavState
        check(!navAfterSnooze.ambientActive && getField(hcv, "ambientBlackout") == false, "[BUG-028] handleCountdownKey must wake ambient & clear blackout")
        check(host.events == listOf(HomeCanvasView.HomeEvent.USER_ACTIVITY, HomeCanvasView.HomeEvent.SNOOZE_SLEEP), "[BUG-028] Sleep warning OK emits SNOOZE_SLEEP: ${host.events}")
        check(getField(hcv, "suppressNextCenterKeyUp") == true, "[BUG-028] Sleep warning OK preserves suppressNextCenterKeyUp=true after wake")

        // 3. OK on cold-boot auto-launch banner MUST emit CANCEL_COUNTDOWN (NOT SNOOZE_SLEEP) even when sleepTimer.warningActive=true!
        for (waitingWifi in booleanArrayOf(false, true)) {
            host.events.clear()
            setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, ambientActive = false))
            setField(hcv, "sleepTimer", SleepTimerState(active = true, remainingSec = 10, warningActive = true))
            setField(hcv, "countdownBanner", BootAutoLaunch.bannerText("SmartTube", 3, waitingWifi))
            hcv.handleCountdownKey(KeyEvent.KEYCODE_DPAD_CENTER, true)
            check(host.events == listOf(HomeCanvasView.HomeEvent.USER_ACTIVITY, HomeCanvasView.HomeEvent.CANCEL_COUNTDOWN),
                "[BUG-028] Cold-boot banner (waitingWifi=$waitingWifi) + OK must emit CANCEL_COUNTDOWN, not SNOOZE_SLEEP: ${host.events}")
        }
    }

    // ------------------------------------------------------------ [BUG-031] preserveFocusOnList Dock 'All apps' tile

    private fun testBug031PreserveFocusOnDockAllApps() {
        val apps3 = (1..3).map { i -> AppEntry("com.a$i", "Main", "App $i", true, i.toLong()) }
        val apps5 = (1..5).map { i -> AppEntry("com.a$i", "Main", "App $i", true, i.toLong()) }
        val apps2 = apps3.take(2)

        val helperCls = Class.forName("com.will.ambienthome.ui.HomeRenderTypesKt")
        val preserve7 = helperCls.declaredMethods.firstOrNull {
            it.name.startsWith("preserveFocusOnList") && it.parameterCount == 7
        }?.apply { isAccessible = true }
        check(preserve7 != null, "[BUG-031] preserveFocusOnList must accept oldDockSize parameter to preserve 'All apps' focus")
        if (preserve7 != null) {
            val navAllApps = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 3)
            val grown = preserve7.invoke(null, navAllApps, apps5, null, 4, false, false, 3) as HomeNavigation.NavState
            check(grown.focusIndex == 5, "[BUG-031] Growing dock 3->5 while on 'All apps' must keep focusIndex==5, got ${grown.focusIndex}")

            val shrunk = preserve7.invoke(null, navAllApps, apps2, null, 4, false, false, 3) as HomeNavigation.NavState
            check(shrunk.focusIndex == 2, "[BUG-031] Shrinking dock 3->2 while on 'All apps' must keep focusIndex==2, got ${shrunk.focusIndex}")

            // Focused on real app #1 (not All Apps) stays on that app
            val navApp1 = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 1)
            val keptApp = preserve7.invoke(null, navApp1, apps5, "com.a2", 4, false, false, 3) as HomeNavigation.NavState
            check(keptApp.focusIndex == 1, "[BUG-031] Focused real app must stay at index 1, got ${keptApp.focusIndex}")

            // In GRID mode, focusIndex==3 is a regular cell (not virtual All Apps)
            val navGrid = HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_CONTENT, focusIndex = 3)
            val keptGrid = preserve7.invoke(null, navGrid, apps5, null, 4, false, false, 3) as HomeNavigation.NavState
            check(keptGrid.focusIndex == 3, "[BUG-031] GRID mode must not jump focusIndex to list.size, got ${keptGrid.focusIndex}")
        }

        // Live HomeCanvasView.setApps preserves 'All apps' focus when dock grows 3 -> 5
        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        setField(hcv, "host", RecordingHost())
        setField(hcv, "apps", apps3); setField(hcv, "dockApps", apps3); setField(hcv, "pinnedSet", emptySet<String>())
        setField(hcv, "visibleTopCount", 4); setField(hcv, "animEnabled", false)
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 3))
        try { hcv.setApps(apps5, emptySet()) } catch (_: Throwable) {}
        val navAfterSetApps = getField(hcv, "nav") as HomeNavigation.NavState
        check(navAfterSetApps.focusIndex == 5, "[BUG-031] HomeCanvasView.setApps growing dock 3->5 must keep focus on All Apps (idx=5), got ${navAfterSetApps.focusIndex}")
    }

    // ------------------------------------------------------------ [CONCURRENCY-025] AnimScaleObserver & @Volatile animEnabled

    private fun testConcurrency025AnimScaleObserverAndVolatile() {
        val animField = HomeCanvasView::class.java.getDeclaredField("animEnabled")
        check(Modifier.isVolatile(animField.modifiers), "[CONCURRENCY-025] HomeCanvasView.animEnabled must be @Volatile")

        var scale = Float.NaN
        var lastVal: Boolean? = null
        val obs = AnimScaleObserver(readScale = { scale }, onScaleChanged = { lastVal = it })

        // Float.NaN and infinities MUST NOT disable animations
        check(obs.refresh() && lastVal == true, "[CONCURRENCY-025] Float.NaN scale must keep animations enabled (true), got $lastVal")
        scale = Float.POSITIVE_INFINITY
        check(obs.refresh() && lastVal == true, "[CONCURRENCY-025] +Inf scale must keep animations enabled")
        scale = Float.NEGATIVE_INFINITY
        check(obs.refresh() && lastVal == true, "[CONCURRENCY-025] -Inf scale must keep animations enabled")
        scale = 0f
        check(!obs.refresh() && lastVal == false, "[CONCURRENCY-025] 0f scale must disable animations")
        scale = 1f
        check(obs.refresh() && lastVal == true, "[CONCURRENCY-025] 1f scale must enable animations")

        // RuntimeException is caught cleanly -> defaults to true
        val obsEx = AnimScaleObserver(readScale = { throw IllegalStateException("settings_fail") }, onScaleChanged = { lastVal = it })
        check(obsEx.refresh() && lastVal == true, "[CONCURRENCY-025] Exception in readScale must default to enabled=true")

        // JVM Error MUST propagate (NEVER swallowed by catch Throwable!)
        val obsErr = AnimScaleObserver(readScale = { throw AssertionError("jvm_error_probe") }, onScaleChanged = { lastVal = it })
        var errorPropagated = false
        try {
            obsErr.refresh()
        } catch (e: AssertionError) {
            errorPropagated = e.message == "jvm_error_probe"
        }
        check(errorPropagated, "[CONCURRENCY-025] AnimScaleObserver.refresh must propagate JVM Error instead of swallowing Throwable")

        val rtSrc = readUiFile("HomeRenderTypes.kt")
        val obsStart = rtSrc.indexOf("internal class AnimScaleObserver")
        val obsEnd = rtSrc.indexOf("internal class HomeClockFormatter", obsStart.coerceAtLeast(0))
        val obsSrc = if (obsStart >= 0 && obsEnd > obsStart) rtSrc.substring(obsStart, obsEnd) else ""
        check(!obsSrc.contains("catch (_: Throwable)") && !obsSrc.contains(": Throwable)"), "[CONCURRENCY-025] AnimScaleObserver must catch Exception, never Throwable")
        check(obsSrc.contains("Looper.getMainLooper()"), "[CONCURRENCY-025] AnimScaleObserver.attach must fall back to Handler(Looper.getMainLooper()) when handler==null")
    }

    // ------------------------------------------------------------ [BUG-029] HomeRenderer defensive guards

    private fun testBug029HomeRendererDefensiveGuards() {
        val renderer = unsafeAlloc(HomeRenderer::class.java)
        val recCanvas = newRecCanvas(1920, 1080)
        val recTilePaint = newRecPaint()
        val recFillPaint = newRecPaint()
        val recTextPaint = newRecPaint()
        val recTmpRect = newRecRectF()
        val recFm = unsafeAlloc(Paint.FontMetrics::class.java)
        val nightFilter = unsafeAlloc(android.graphics.LightingColorFilter::class.java)
        setField(renderer, "tilePaint", recTilePaint)
        setField(renderer, "fillPaint", recFillPaint)
        setField(renderer, "textPaint", recTextPaint)
        setField(renderer, "tmpRect", recTmpRect)
        setField(renderer, "tmpFm", recFm)
        setField(renderer, "nightTileFilter", nightFilter)
        setField(renderer, "u", 1f)
        setField(renderer, "viewportH", 1080)

        // 1. drawTileSurface: checks !bmp.isRecycled BEFORE Canvas.drawBitmap, and draws placeholder when bmp==null
        val drawTileM = HomeRenderer::class.java.declaredMethods.firstOrNull { it.name == "drawTileSurface" }!!.apply { isAccessible = true }
        drawTileM.invoke(renderer, recCanvas, null, 10f, 10f, 100f, 113, false, 1f, 1f, 0x336699, 200, false)
        check(recCanvas.roundRects.size == 1 && recCanvas.bitmapDrawCount == 0, "[BUG-029] null bitmap draws rounded placeholder")

        val stubBmp = unsafeAlloc(Bitmap::class.java)
        var hitIsRecycled = false
        try {
            drawTileM.invoke(renderer, recCanvas, stubBmp, 10f, 10f, 100f, 113, false, 1f, 1f, 0x336699, 128, true)
        } catch (t: Throwable) {
            hitIsRecycled = unwrapCause(t).stackTrace.any { "${it.className}.${it.methodName}".contains("Bitmap.isRecycled") }
        }
        check(hitIsRecycled && recCanvas.bitmapDrawCount == 0, "[BUG-029] drawTileSurface must check !bmp.isRecycled BEFORE c.drawBitmap")

        // Verify finally block restores tilePaint alpha & colorFilter
        val rendSrc = readUiFile("HomeRenderer.kt")
        val tileStart = rendSrc.indexOf("private fun drawTileSurface(")
        val tileSrc = if (tileStart >= 0) rendSrc.substring(tileStart) else ""
        check(tileSrc.contains("bmp != null && !bmp.isRecycled") && tileSrc.contains("finally {"),
            "[BUG-029] drawTileSurface must guard !bmp.isRecycled and restore tilePaint in finally")

        // 2. syncUnitForHeight invalidates scale-dependent caches on 1080p <-> 4K resolution switch + drawGridHeader keyed on u
        val syncUnitM = HomeRenderer::class.java.getDeclaredMethod("syncUnitForHeight", Int::class.javaPrimitiveType).apply { isAccessible = true }
        setField(renderer, "lastGridCountPage", 0)
        setField(renderer, "lastGridCountTotal", 12)
        setField(renderer, "lastGridHintAvailW", 500f)
        setField(renderer, "lastGridHintU", 1f)
        setField(renderer, "lastGridEmptyMaxW", 900f)
        setField(renderer, "lastGridEmptyU", 1f)
        syncUnitM.invoke(renderer, 2160)
        check(getField(renderer, "u") == 2f, "[BUG-029] syncUnitForHeight(2160) updates u=2f")
        check(getField(renderer, "lastGridCountPage") == -1 && getField(renderer, "lastGridCountTotal") == -1,
            "[BUG-029] syncUnitForHeight(2160) must invalidate grid count cache")
        check(getField(renderer, "lastGridHintU") == -1f && getField(renderer, "lastGridEmptyU") == -1f,
            "[BUG-029] syncUnitForHeight(2160) must invalidate grid hint/empty u caches")

        val drawHeaderM = HomeRenderer::class.java.declaredMethods.firstOrNull { it.name == "drawGridHeader" }!!.apply { isAccessible = true }
        val grid4k = UiDesignSpec.computeGridLayout(3840, 2160)
        setField(renderer, "cachedGridCountText", "12")
        var hdrThrew: Throwable? = null
        var hdrW4k = 0f
        var hdrW1080 = 0f
        try {
            drawHeaderM.invoke(renderer, recCanvas, grid4k, 12, 0, 255)
            hdrW4k = getField(renderer, "cachedGridHeaderW") as Float
            syncUnitM.invoke(renderer, 1080)
            val grid1080 = UiDesignSpec.computeGridLayout(1920, 1080)
            drawHeaderM.invoke(renderer, recCanvas, grid1080, 12, 0, 255)
            hdrW1080 = getField(renderer, "cachedGridHeaderW") as Float
        } catch (t: Throwable) {
            hdrThrew = unwrapCause(t)
        }
        check(hdrThrew == null && hdrW4k > hdrW1080 * 1.8f && hdrW1080 > 0f,
            "[BUG-029] drawGridHeader must re-measure cachedGridHeaderW across 4K->1080p: 4K=$hdrW4k 1080p=$hdrW1080 threw=$hdrThrew")
        val grid1080 = UiDesignSpec.computeGridLayout(1920, 1080)
        // Negative currentPage clamps cleanly to 0 (never aliases lastGridCountPage=-1 or renders '0/2')
        var negHdrThrew: Throwable? = null
        try { drawHeaderM.invoke(renderer, recCanvas, grid1080, 24, -1, 255) } catch (t: Throwable) { negHdrThrew = unwrapCause(t) }
        check(negHdrThrew == null && getField(renderer, "cachedGridCountText") == "24 · 1/2",
            "[BUG-029] drawGridHeader clamps negative currentPage to 0: text=${getField(renderer, "cachedGridCountText")} threw=$negHdrThrew")

        // 3. drawDockTitlePill falls back to dockApps[idx].label (NEVER mislabels real app as 'Все приложения')
        val resolveTitleM = HomeRenderer::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("resolveDockTitle") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        check(resolveTitleM != null, "[BUG-029] HomeRenderer must expose resolveDockTitle fallback helper")
        if (resolveTitleM != null) {
            val appA = AppEntry("com.a", "Main", "YouTube TV", true, 1L)
            setField(renderer, "cachedDockTitles", emptyArray<String>())
            check(resolveTitleM.invoke(renderer, 0, listOf(appA)) == "YouTube TV", "[BUG-029] Stale empty cachedDockTitles must fall back to dockApps[0].label")
            check(resolveTitleM.invoke(renderer, 1, listOf(appA)) == "Все приложения", "[BUG-029] Index == dockApps.size must return 'Все приложения'")
        }

        // 4. drawGridCells clamps gridPage >= 0 (never throws IndexOutOfBoundsException on negative page)
        val drawCellsM = HomeRenderer::class.java.declaredMethods.firstOrNull { it.name == "drawGridCells" }!!.apply { isAccessible = true }
        setField(renderer, "cachedGridPinned", BooleanArray(0))
        setField(renderer, "cachedGridLabels", arrayOf("App 1"))
        val app1 = AppEntry("com.one", "Main", "App 1", true, 1L)
        val negFrame = HomeRenderFrame().apply {
            updateCore(1920, 1080, HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_TOP, gridPage = -1), listOf(app1), SystemStatus(), false, "", "", 0f, 1f, 255, false)
        }
        var negThrew: Throwable? = null
        try { drawCellsM.invoke(renderer, recCanvas, grid1080, negFrame) } catch (t: Throwable) { negThrew = unwrapCause(t) }
        check(negThrew == null, "[BUG-029] drawGridCells(gridPage=-1) must clamp cleanly without crash, got $negThrew")

        val hugeFrame = HomeRenderFrame().apply {
            updateCore(1920, 1080, HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_TOP, gridPage = Int.MAX_VALUE), listOf(app1), SystemStatus(), false, "", "", 0f, 1f, 255, false)
        }
        var hugeThrew: Throwable? = null
        try { drawCellsM.invoke(renderer, recCanvas, grid1080, hugeFrame) } catch (t: Throwable) { hugeThrew = unwrapCause(t) }
        check(hugeThrew == null, "[BUG-029] drawGridCells(gridPage=Int.MAX_VALUE) must not wrap/crash, got $hugeThrew")
    }

    // ------------------------------------------------------------ [BUG-030] WallpaperSurfaceView hardening

    private fun testBug030WallpaperSurfaceViewHardening() {
        fun newSurf(): WallpaperSurfaceView = unsafeAlloc(WallpaperSurfaceView::class.java).apply {
            setField(this, "blitPaint", newRecPaint())
            setField(this, "scalePaint", newRecPaint())
            setField(this, "srcRect", unsafeAlloc(Rect::class.java))
            setField(this, "dstRect", unsafeAlloc(Rect::class.java))
            setField(this, "overlay", AmbientOverlayData())
            setField(this, "ambientTime", "")
            setField(this, "ambientDate", "")
            setField(this, "lockRetryTask", Runnable { })
        }

        fun makeHolder(surface: Surface?, lockCanvas: () -> Canvas?, onUnlock: (Canvas) -> Unit = {}): SurfaceHolder =
            Proxy.newProxyInstance(SurfaceHolder::class.java.classLoader, arrayOf(SurfaceHolder::class.java)) { _, m, args ->
                when (m.name) {
                    "getSurface" -> surface
                    "lockHardwareCanvas" -> lockCanvas()
                    "lockCanvas" -> null
                    "unlockCanvasAndPost" -> { onUnlock(args[0] as Canvas); null }
                    else -> null
                }
            } as SurfaceHolder

        val renderNowM = WallpaperSurfaceView::class.java.getDeclaredMethod("renderNow").apply { isAccessible = true }

        // 1. setWallpaper rejects recycled input BEFORE clobbering currentBitmap
        val s1 = newSurf()
        val prevBmp = unsafeAlloc(Bitmap::class.java)
        val incomingBmp = unsafeAlloc(Bitmap::class.java)
        setField(s1, "currentBitmap", prevBmp)
        setField(s1, "surfaceReady", false)
        var setWpHitRecycled = false
        try { s1.setWallpaper(incomingBmp) } catch (t: Throwable) {
            setWpHitRecycled = unwrapCause(t).stackTrace.any { "${it.className}.${it.methodName}".contains("Bitmap.isRecycled") }
        }
        check(setWpHitRecycled && getField(s1, "currentBitmap") === prevBmp, "[BUG-030] setWallpaper must check bmp.isRecycled before replacing currentBitmap")

        // 2. surfaceChanged ignores width<=0 || height<=0 and updates lastRenderedW/H ONLY on render success
        val s2 = newSurf()
        var retries = 0
        if (hasField(s2, "retryPoster")) setField(s2, "retryPoster", { _: Runnable, _: Long -> retries++; true })
        val nullSurfHolder = makeHolder(surface = null, lockCanvas = { null })
        if (hasField(s2, "holderOverride")) setField(s2, "holderOverride", nullSurfHolder)
        var zeroChangeThrew: Throwable? = null
        try {
            s2.surfaceChanged(nullSurfHolder, 0, 0, 1080)
            s2.surfaceChanged(nullSurfHolder, 0, 1920, -4)
        } catch (t: Throwable) {
            zeroChangeThrew = unwrapCause(t)
        }
        check(zeroChangeThrew == null && getField(s2, "lastRenderedW") == 0 && getField(s2, "lastRenderedH") == 0 && retries == 0,
            "[BUG-030] surfaceChanged with width<=0||height<=0 must return early without mutating dimensions or rendering (threw=$zeroChangeThrew)")
        check(hasField(s2, "holderOverride") && hasField(s2, "retryPoster"),
            "[BUG-030] WallpaperSurfaceView must expose holderOverride/retryPoster seams for JVM surface/draw failure testing")

        if (hasField(s2, "holderOverride") && hasField(s2, "retryPoster")) {
            s2.surfaceChanged(nullSurfHolder, 0, 1920, 1080)
            check(getField(s2, "lastRenderedW") == 0 && getField(s2, "lastRenderedH") == 0,
                "[BUG-030] Failed surfaceChanged render must NOT eagerly set lastRenderedW/H to 1920x1080")
            check(retries == 1, "[BUG-030] Null h.surface while surfaceReady must schedule bounded retry, got retries=$retries")

            // 3. Invalid surface (!isValid) while surfaceReady schedules bounded retry cleanly
            retries = 0
            setField(s2, "lockRetryCount", 0); setField(s2, "lockRetryScheduled", false)
            val invalidSurf = unsafeAlloc(TestSurface::class.java).apply { valid = false }
            val invalidHolder = makeHolder(invalidSurf, { null })
            setField(s2, "holderOverride", invalidHolder)
            renderNowM.invoke(s2)
            check(retries == 1, "[BUG-030] !surface.isValid while surfaceReady must schedule bounded retry, got retries=$retries")

            // 4. Draw Exception caught cleanly via logWarn (no UI crash), clears partial canvas, unlocks, schedules retry
            retries = 0
            setField(s2, "lockRetryCount", 0); setField(s2, "lockRetryScheduled", false); setField(s2, "contentDirty", true)
            setField(s2, "ambientActive", true); setField(s2, "ambientTime", "12:00")
            setField(s2, "overlay", AmbientOverlayData(showClock = true, blackout = false))
            val validSurf = unsafeAlloc(TestSurface::class.java).apply { valid = true }
            val failDrawCanvas = newRecCanvas(1920, 1080)
            // clockRenderer is null -> draw throws NullPointerException inside draw block!
            var unlocked = 0
            val drawFailHolder = makeHolder(validSurf, { failDrawCanvas }, { unlocked++ })
            setField(s2, "holderOverride", drawFailHolder)
            var drawThrew: Throwable? = null
            try { renderNowM.invoke(s2) } catch (t: Throwable) { drawThrew = unwrapCause(t) }
            check(drawThrew == null, "[BUG-030] renderNow must catch draw Exception without crashing UI thread: $drawThrew")
            check(unlocked == 1 && getField(s2, "contentDirty") == true && retries == 1,
                "[BUG-030] Draw Exception must unlock surface, keep contentDirty=true, and schedule retry (unlocked=$unlocked retries=$retries)")
            check(failDrawCanvas.colorsDrawn.size >= 2, "[BUG-030] Draw Exception must clear half-drawn buffer before unlock")

            // 5. unlockCanvasAndPost Exception must NOT let Log.w abort retry scheduling!
            retries = 0
            setField(s2, "lockRetryCount", 0); setField(s2, "lockRetryScheduled", false); setField(s2, "ambientActive", false)
            val okCanvas = newRecCanvas(1920, 1080)
            val unlockFailHolder = makeHolder(validSurf, { okCanvas }, { throw IllegalStateException("post_fail") })
            setField(s2, "holderOverride", unlockFailHolder)
            var unlockThrew: Throwable? = null
            try { renderNowM.invoke(s2) } catch (t: Throwable) { unlockThrew = unwrapCause(t) }
            check(unlockThrew == null && retries == 1 && getField(s2, "lastRenderedW") == 0,
                "[BUG-030] unlockCanvasAndPost failure must use logWarn and still schedule retry: threw=$unlockThrew retries=$retries")

            // 6. Happy path updates lastRenderedW/H and clears contentDirty
            retries = 0
            setField(s2, "lockRetryCount", 0); setField(s2, "lockRetryScheduled", false); setField(s2, "contentDirty", true)
            val happyHolder = makeHolder(validSurf, { okCanvas }, {})
            setField(s2, "holderOverride", happyHolder)
            renderNowM.invoke(s2)
            check(getField(s2, "contentDirty") == false && getField(s2, "lastRenderedW") == 1920 && getField(s2, "lastRenderedH") == 1080,
                "[BUG-030] Successful renderNow must clear contentDirty and record 1920x1080")
        }

        // 7. Verify drawBackground clears canvas when bmp.width<=0||bmp.height<=0
        val wpSrc = readUiFile("WallpaperSurfaceView.kt")
        val bgIdx = wpSrc.indexOf("private fun drawBackground(")
        val bgBody = if (bgIdx >= 0) wpSrc.substring(bgIdx, wpSrc.indexOf("private fun computeCenterCrop", bgIdx)) else ""
        check(bgBody.contains("bmp.width > 0 && bmp.height > 0"), "[BUG-030] drawBackground must fall through to clear canvas when bmp.width<=0||bmp.height<=0")
        check(!wpSrc.contains("Log.w(TAG, \"WallpaperSurfaceView.unlockCanvasAndPost"), "[BUG-030] renderNow must call logWarn (not unguarded Log.w) in finally")
    }

    // ------------------------------------------------------------ [TEST-005] M15_UI_CANVAS_RENDER comprehensive coverage

    private fun testTest005M15CoverageSuite() {
        // 1. SurfaceSlot hit/miss/put/clear
        val slot = SurfaceSlot()
        check(slot.get(10, 20, 1, 1f, "a") == null, "[TEST-005] empty SurfaceSlot misses")
        val stubBmp = unsafeAlloc(Bitmap::class.java)
        check(slot.put(stubBmp, 10, 20, 1, 1f, "a") === stubBmp, "[TEST-005] SurfaceSlot.put returns bitmap")
        check(slot.get(11, 20, 1, 1f, "a") == null, "[TEST-005] SurfaceSlot k1 mismatch misses")
        check(slot.get(10, 21, 1, 1f, "a") == null, "[TEST-005] SurfaceSlot k2 mismatch misses")
        check(slot.get(10, 20, 2, 1f, "a") == null, "[TEST-005] SurfaceSlot k3 mismatch misses")
        check(slot.get(10, 20, 1, 2f, "a") == null, "[TEST-005] SurfaceSlot u mismatch misses")
        check(slot.get(10, 20, 1, 1f, "b") == null, "[TEST-005] SurfaceSlot tag mismatch misses")
        var hitRecycled = false
        try { slot.get(10, 20, 1, 1f, "a") } catch (t: Throwable) {
            hitRecycled = unwrapCause(t).stackTrace.any { "${it.className}.${it.methodName}".contains("Bitmap.isRecycled") }
        }
        check(hitRecycled, "[TEST-005] SurfaceSlot matching key checks !isRecycled")
        slot.clear()
        check(slot.bmp == null && slot.tag == "", "[TEST-005] SurfaceSlot.clear resets fields")

        // 2. computeTopButtonDrawSpec boundaries
        val d1 = computeTopButtonDrawSpec(180.4f, 54.0f, 68f, 12f)
        check(d1.wPx == 180 && d1.hPx == 54 && d1.iconDiameterPx == 54f && d1.textAvailPx == 100f, "[TEST-005] computeTopButtonDrawSpec normal: $d1")
        val d2 = computeTopButtonDrawSpec(-5f, 0f, 68f, 12f)
        check(d2.wPx == 1 && d2.hPx == 1 && d2.iconDiameterPx == 1f && d2.textAvailPx == 0f, "[TEST-005] computeTopButtonDrawSpec degenerate clamp: $d2")

        // 3. HomeClockFormatter live formatting & idempotency across timezones
        val prevTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            val fmt = HomeClockFormatter()
            check(fmt.updateNow(0L), "[TEST-005] HomeClockFormatter first update returns true")
            check(fmt.timeText == "00:00" && fmt.dateText.isNotEmpty() && fmt.dateText[0].isUpperCase(),
                "[TEST-005] HomeClockFormatter formats 00:00 + capitalized RU date: '${fmt.timeText}' '${fmt.dateText}'")
            check(!fmt.updateNow(30_000L), "[TEST-005] HomeClockFormatter same minute returns false")
            check(fmt.updateNow(60_000L) && fmt.timeText == "00:01", "[TEST-005] HomeClockFormatter next minute returns true: ${fmt.timeText}")
        } finally {
            TimeZone.setDefault(prevTz)
        }

        // 4. hasWidgetsVisualChange exhaustive field matrix
        val stIdle = SleepTimerState(active = false, remainingSec = 0, warningActive = false)
        val stAct1 = SleepTimerState(active = true, remainingSec = 300, warningActive = false)
        val stAct2 = SleepTimerState(active = true, remainingSec = 299, warningActive = false)
        val stWarn1 = SleepTimerState(active = true, remainingSec = 10, warningActive = true)
        val stWarn2 = SleepTimerState(active = true, remainingSec = 9, warningActive = true)
        val np1 = NowPlayingState("p", "App", "T1", "A1", true)
        val w1 = WeatherSnapshot("Moscow", 5, 3, 10, WeatherIcon.CLEAR, "Ясно")
        check(!hasWidgetsVisualChange(false, false, false, false, null, null, stIdle, stIdle, null, null, "", ""), "[TEST-005] identical widgets -> false")
        check(hasWidgetsVisualChange(false, true, false, false, null, null, stIdle, stIdle, null, null, "", ""), "[TEST-005] nightActive change -> true")
        check(hasWidgetsVisualChange(false, false, false, true, null, null, stIdle, stIdle, null, null, "", ""), "[TEST-005] btConnected change -> true")
        check(hasWidgetsVisualChange(false, false, false, false, null, w1, stIdle, stIdle, null, null, "", ""), "[TEST-005] weather change -> true")
        check(!hasWidgetsVisualChange(false, false, false, false, null, null, stAct1, stAct2, null, null, "", ""), "[TEST-005] non-warning same badge minute -> false")
        check(hasWidgetsVisualChange(false, false, false, false, null, null, stWarn1, stWarn2, null, null, "", ""), "[TEST-005] warning remainingSec tick -> true")
        check(hasWidgetsVisualChange(false, false, false, false, null, null, stIdle, stIdle, null, np1, "", ""), "[TEST-005] nowPlaying change -> true")
        check(hasWidgetsVisualChange(false, false, false, false, null, null, stIdle, stIdle, null, null, "", "Banner"), "[TEST-005] banner change -> true")

        // 5. HomeCanvasView.dispatchHitTarget covering ALL 6 HomeHitTarget variants
        val host = RecordingHost()
        val hcv = unsafeAlloc(HomeCanvasView::class.java)
        val apps = (0 until 20).map { i -> AppEntry("com.app$i", "Main", "App $i", true, i.toLong()) }
        val topBar = unsafeAlloc(TopBarRenderer::class.java).apply { setField(this, "visibleList", ArrayList<TopAction>()) }
        topBar.syncVisibleActions(false, false, false)
        val renderer = unsafeAlloc(HomeRenderer::class.java).apply { setField(this, "topBar", topBar) }
        setField(hcv, "host", host); setField(hcv, "renderer", renderer)
        setField(hcv, "apps", apps); setField(hcv, "dockApps", apps); setField(hcv, "visibleTopCount", 4)
        setField(hcv, "animEnabled", false)
        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 0))
        val dispatchHitM = HomeCanvasView::class.java.getDeclaredMethod("dispatchHitTarget", HomeHitTarget::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).apply { isAccessible = true }

        dispatchHitM.invoke(hcv, HomeHitTarget.None, 1920, 1080)
        check(host.topActions.isEmpty() && host.launched.isEmpty(), "[TEST-005] dispatchHitTarget(None) is no-op")

        try { dispatchHitM.invoke(hcv, HomeHitTarget.TopButton(1, TopAction.QUICK_CONTROLS), 1920, 1080) } catch (_: Throwable) {}
        check((getField(hcv, "nav") as HomeNavigation.NavState).let { it.row == HomeNavigation.ROW_TOP && it.topFocus == 1 }, "[TEST-005] dispatchHitTarget(TopButton) updates nav")

        try { dispatchHitM.invoke(hcv, HomeHitTarget.MediaControl(HomeNavigation.MEDIA_BTN_NEXT), 1920, 1080) } catch (_: Throwable) {}
        check((getField(hcv, "nav") as HomeNavigation.NavState).let { it.row == HomeNavigation.ROW_MEDIA && it.mediaFocus == HomeNavigation.MEDIA_BTN_NEXT }, "[TEST-005] dispatchHitTarget(MediaControl) updates nav")

        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 0))
        setField(hcv, "dockScroll", 4f)
        try { dispatchHitM.invoke(hcv, HomeHitTarget.DockChevron(1), 1920, 1080) } catch (_: Throwable) {}
        check((getField(hcv, "nav") as HomeNavigation.NavState).focusIndex > 0, "[TEST-005] dispatchHitTarget(DockChevron) advances focus")

        setField(hcv, "nav", HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_CONTENT, focusIndex = 0, gridPage = 0))
        try { dispatchHitM.invoke(hcv, HomeHitTarget.GridPageDot(1), 1920, 1080) } catch (_: Throwable) {}
        check((getField(hcv, "nav") as HomeNavigation.NavState).let { it.gridPage == 1 && it.focusIndex == HomeNavigation.GRID_PER_PAGE }, "[TEST-005] dispatchHitTarget(GridPageDot) switches page")

        try { dispatchHitM.invoke(hcv, HomeHitTarget.AppTile(2), 1920, 1080) } catch (_: Throwable) {}
        check((getField(hcv, "nav") as HomeNavigation.NavState).focusIndex == 2, "[TEST-005] dispatchHitTarget(AppTile) focuses target app")

        // 6. WallpaperSurfaceView.computeCenterCrop LIVE pure-JVM boundary tests (direct Rect fields)
        val wsv = unsafeAlloc(WallpaperSurfaceView::class.java)
        val cropM = WallpaperSurfaceView::class.java.getDeclaredMethod("computeCenterCrop", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Rect::class.java).apply { isAccessible = true }
        val rOut = unsafeAlloc(Rect::class.java)
        var cropErr: Throwable? = null
        try {
            // Ultrawide 2560x1080 -> 16:9 1920x1080: crop horizontal center [320..2240, 0..1080]
            cropM.invoke(wsv, 2560, 1080, 1920, 1080, rOut)
            check(rOut.left == 320 && rOut.top == 0 && rOut.right == 2240 && rOut.bottom == 1080,
                "[TEST-005] computeCenterCrop(2560x1080 -> 1920x1080) mismatch: (${rOut.left},${rOut.top},${rOut.right},${rOut.bottom})")
            // Portrait 1080x1920 -> 16:9 1920x1080: crop vertical center (cropH = round(1080/(16/9)) = 608, top = (1920-608)/2 = 656)
            cropM.invoke(wsv, 1080, 1920, 1920, 1080, rOut)
            check(rOut.left == 0 && rOut.right == 1080 && rOut.top == 656 && rOut.bottom == 1264,
                "[TEST-005] computeCenterCrop(1080x1920 -> 1920x1080) mismatch: (${rOut.left},${rOut.top},${rOut.right},${rOut.bottom})")
            // Exact aspect match 1920x1080 -> 1280x720: full rect [0..1920, 0..1080]
            cropM.invoke(wsv, 1920, 1080, 1280, 720, rOut)
            check(rOut.left == 0 && rOut.top == 0 && rOut.right == 1920 && rOut.bottom == 1080,
                "[TEST-005] computeCenterCrop(1920x1080 -> 1280x720) mismatch: (${rOut.left},${rOut.top},${rOut.right},${rOut.bottom})")
        } catch (t: Throwable) {
            cropErr = unwrapCause(t)
        }
        check(cropErr == null, "[TEST-005] WallpaperSurfaceView.computeCenterCrop must run cleanly on JVM without Rect.set stub crash: $cropErr")
    }

    // ------------------------------------------------------------ Wave B Stage 1 TDD Proofs (MATH-003..005, PERF-013..014, UX-QW-06)

    private fun testMath003DockTitlePillNarrowContainment() {
        val widths = intArrayOf(40, 60, 100, 140, 160, 180)
        val heights = intArrayOf(200, 400, 1080, 2160)
        var sawNarrowerThanPillH = false
        for (w in widths) {
            for (h in heights) {
                val safe = UiDesignSpec.safeRect(w, h)
                val dock = UiDesignSpec.computeDockLayout(w, h, 5)
                val pillH = 44f * dock.u
                if (!dock.rect.isEmpty && dock.rect.width < pillH - 0.5f) sawNarrowerThanPillH = true
                for (reqW in floatArrayOf(10f, pillH, 240f, 1200f)) {
                    for (ax in floatArrayOf(dock.rect.centerX, dock.rect.left - 200f, dock.rect.right + 200f)) {
                        val pill = UiDesignSpec.dockTitlePillRect(dock, reqW, ax)
                        checkFinite(pill, "[MATH-003] dockTitlePillRect ${w}x$h reqW=$reqW")
                        if (!pill.isEmpty) {
                            check(
                                pill.left >= dock.rect.left - 0.1f && pill.right <= dock.rect.right + 0.1f &&
                                    pill.width <= dock.rect.width + 0.1f && pill.containedIn(safe, eps = 0.25f),
                                "[MATH-003] dockTitlePillRect $pill overflowed dock=${dock.rect} or safe=$safe at ${w}x$h"
                            )
                        }
                    }
                }
            }
        }
        check(sawNarrowerThanPillH, "[MATH-003] Must exercise narrow viewport where dock.rect.width < pillH")
        val dock1080 = UiDesignSpec.computeDockLayout(1920, 1080, 5)
        checkNear(UiDesignSpec.dockTitlePillRect(dock1080, 240f).width, 240f, 0.01f, "[MATH-003] Standard 1080p pill width preserved")
    }

    private fun testMath004ExtremeFloatOverflowGuards() {
        val fwd = UiDesignSpec.stepDockScroll(-Float.MAX_VALUE, Float.MAX_VALUE, 16f)
        val bwd = UiDesignSpec.stepDockScroll(Float.MAX_VALUE, -Float.MAX_VALUE, 16f)
        check(fwd.isFinite() && fwd > -Float.MAX_VALUE && fwd < Float.MAX_VALUE, "[MATH-004] stepDockScroll(-MAX, MAX) overflowed: $fwd")
        check(bwd.isFinite() && bwd > -Float.MAX_VALUE && bwd < Float.MAX_VALUE, "[MATH-004] stepDockScroll(MAX, -MAX) overflowed: $bwd")
        val expectedMid = (5.0 * (1.0 - kotlin.math.exp(-16.0 * 0.016))).toFloat()
        checkNear(UiDesignSpec.stepDockScroll(0f, 5f, 16f), expectedMid, 1e-5f, "[MATH-004] Normal stepDockScroll easing preserved")

        val safe = UiDesignSpec.safeRect(1920, 1080)
        val tb = UiDesignSpec.computeTopBarLayout(1920, 1080, listOf(Float.MAX_VALUE, 54f, Float.MAX_VALUE))
        check(tb.actionRects.size == 3, "[MATH-004] computeTopBarLayout must return 3 rects")
        for ((i, r) in tb.actionRects.withIndex()) {
            checkFinite(r, "[MATH-004] extreme TopBar[$i]")
            check(!r.isEmpty && r.containedIn(safe, eps = 0.25f) && !r.intersects(tb.clockRect),
                "[MATH-004] extreme TopBar[$i] collapsed or overflowed: $r")
            for (j in i + 1 until tb.actionRects.size) {
                check(!r.intersects(tb.actionRects[j]), "[MATH-004] extreme TopBar[$i] overlaps [$j]")
            }
        }
    }

    private fun testMath005ContrastAlphaAndStrictParseHourMinute() {
        val black = 0xFF000000.toInt()
        val white = 0xFFFFFFFF.toInt()
        val crTransparent = UiDesignSpec.contrastRatio(0x00FFFFFF, black)
        check(abs(crTransparent - 1.0) < 1e-6, "[MATH-005] Fully transparent white over black must have contrast 1.0, got $crTransparent")

        val compHalf = UiDesignSpec.compositeOver(0x80FFFFFF.toInt(), black)
        val expectedHalfCr = UiDesignSpec.contrastRatio(compHalf, black)
        val actualHalfCr = UiDesignSpec.contrastRatio(0x80FFFFFF.toInt(), black)
        check(abs(actualHalfCr - expectedHalfCr) < 1e-6 && actualHalfCr in 5.0..6.0,
            "[MATH-005] Semi-transparent white contrastRatio must composite over background (~5.32), got $actualHalfCr")
        check(abs(UiDesignSpec.contrastRatio(white, black) - 21.0) < 0.01, "[MATH-005] Opaque white/black contrast remains 21.0")

        fun hm(s: String): Pair<Int, Int> {
            val p = UiDesignSpec.parseHourMinute(s)
            return UiDesignSpec.unpackHour(p) to UiDesignSpec.unpackMinute(p)
        }
        check(hm("2:30 PM") == (14 to 30), "[MATH-005] '2:30 PM' must parse to (14,30), got ${hm("2:30 PM")}")
        check(hm("2:30\u202Fpm") == (14 to 30), "[MATH-005] NNBSP '2:30 pm' must parse to (14,30), got ${hm("2:30\u202Fpm")}")
        check(hm("12:05 AM") == (0 to 5), "[MATH-005] '12:05 AM' must parse to (0,5), got ${hm("12:05 AM")}")
        check(hm("12:45 p.m.") == (12 to 45), "[MATH-005] '12:45 p.m.' must parse to (12,45), got ${hm("12:45 p.m.")}")
        check(hm("\t09:45\u00A0") == (9 to 45), "[MATH-005] Tab/NBSP padded '09:45' must parse to (9,45), got ${hm("\t09:45\u00A0")}")
        check(hm("٠٩:٣٠") == (9 to 30), "[MATH-005] Arabic-Indic '09:30' must parse to (9,30), got ${hm("٠٩:٣٠")}")
        check(hm("12:30xyz") == (0 to 0), "[MATH-005] Trailing garbage '12:30xyz' must reject to (0,0), got ${hm("12:30xyz")}")
        check(hm("13:15 PM") == (0 to 0), "[MATH-005] Out-of-range 12h '13:15 PM' must reject to (0,0), got ${hm("13:15 PM")}")
    }

    private class IteratorCountingArrayList<E> : ArrayList<E>() {
        var iteratorCalls: Int = 0
        override fun iterator(): MutableIterator<E> {
            iteratorCalls++
            return super.iterator()
        }
    }

    private fun testPerf013ZeroFrameAllocsTopBarAndDockTitlePill() {
        val trackedList = IteratorCountingArrayList<TopAction>()
        val tb = unsafeAlloc(TopBarRenderer::class.java).apply {
            setField(this, "textPaint", newRecPaint())
            setField(this, "clockTimePaint", newRecPaint())
            setField(this, "panelBmpPaint", newRecPaint())
            setField(this, "visibleList", trackedList)
            setField(this, "tmpActionWidths", ArrayList<Float>())
            setField(this, "actionRects", Array(TopAction.entries.size) { newRecRectF() })
            setField(this, "lastLayoutW", -1); setField(this, "lastClockU", -1f)
        }
        tb.syncVisibleActions(hasWeather = true, btConnected = false, sleepActive = true)
        trackedList.iteratorCalls = 0
        val updateRectsM = TopBarRenderer::class.java.getDeclaredMethod(
            "updateActionRects", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Float::class.javaPrimitiveType
        ).apply { isAccessible = true }
        updateRectsM.invoke(tb, 1920, 1080, true, 1f)
        updateRectsM.invoke(tb, 1920, 1080, true, 1f)
        updateRectsM.invoke(tb, 1920, 1080, true, 1f)
        check(trackedList.iteratorCalls == 0,
            "[PERF-013] TopBarRenderer.updateActionRects allocated ArrayList\$Itr (${trackedList.iteratorCalls} calls)")
        check(hasField(tb, "visibleMask"), "[PERF-013] TopBarRenderer must precompute visibleMask in syncVisibleActions()")

        val rFields = HomeRenderer::class.java.declaredFields.associateBy { it.name }
        check(
            "cachedDockTitleRect" !in rFields && "cachedDockHintRect" !in rFields &&
                rFields["cachedDockTitleL"]?.type == Float::class.javaPrimitiveType &&
                rFields["cachedDockHintL"]?.type == Float::class.javaPrimitiveType,
            "[PERF-013] HomeRenderer must store dock title/hint coordinates in primitive Float fields instead of allocating RectSpec"
        )
    }

    private fun testPerf014PrecomputedStarAndBezierCrescentMoon() {
        val c = newRecCanvas(200, 200)
        val fp = newRecPaint()
        val p1 = newRecPath()
        val p2 = newRecPath()
        UiVectorIcons.drawCrescentMoon(c, 100f, 100f, 24f, 0xFFF5C451.toInt(), fp, p1, p2)
        check(p1.opCount == 0 && p2.opCount == 0 && p1.addCircleCount == 0,
            "[PERF-014] drawCrescentMoon must NOT invoke Path.op(DIFFERENCE) or addCircle (op=${p1.opCount}, circles=${p1.addCircleCount})")
        check(p1.moveCount == 1 && p1.cubicCount == 6 && p1.closeCount == 1,
            "[PERF-014] drawCrescentMoon must build closed 6-Bezier crescent Path (move=${p1.moveCount}, cubic=${p1.cubicCount}, close=${p1.closeCount})")

        val pStar = newRecPath()
        UiVectorIcons.drawStar(c, 80f, 80f, 12f, 0xFFF5C451.toInt(), fp, pStar)
        check(pStar.moveCount == 1 && pStar.lineCount == 9 && pStar.closeCount == 1,
            "[PERF-014] drawStar must emit 10 vertices and close Path")
        val starXF = UiVectorIcons::class.java.declaredFields.firstOrNull { it.name == "STAR_UNIT_X" }?.apply { isAccessible = true }
        val starYF = UiVectorIcons::class.java.declaredFields.firstOrNull { it.name == "STAR_UNIT_Y" }?.apply { isAccessible = true }
        check(starXF != null && starYF != null, "[PERF-014] UiVectorIcons must precompute STAR_UNIT_X and STAR_UNIT_Y tables")
        if (starXF != null && starYF != null) {
            val sx = starXF.get(UiVectorIcons) as FloatArray
            val sy = starYF.get(UiVectorIcons) as FloatArray
            check(sx.size == 10 && sy.size == 10 && abs(hypot(sx[0].toDouble(), sy[0].toDouble()) - 1.0) < 1e-4 &&
                abs(hypot(sx[1].toDouble(), sy[1].toDouble()) - 0.44) < 1e-4,
                "[PERF-014] STAR_UNIT_X/Y radii must equal 1.0 (outer) and 0.44 (inner)")
        }
    }

    private fun testUxQw06VectorDockGlass4kHaloCapSquareTopBarAndSettingsCap() {
        val hasOldDockBmp = HomeSurfaceCache::class.java.declaredMethods.any { it.name == "dockPanel" }
        val drawDockM = HomeSurfaceCache::class.java.declaredMethods.firstOrNull {
            it.name == "drawDockPanel" && it.parameterCount == 4
        }?.apply { isAccessible = true }
        check(!hasOldDockBmp && drawDockM != null, "[UX-QW-06] HomeSurfaceCache must replace offscreen dockPanel Bitmap with vector drawDockPanel")
        if (drawDockM != null) {
            val cache = unsafeAlloc(HomeSurfaceCache::class.java).apply {
                setField(this, "fillPaint", newRecPaint())
                setField(this, "strokePaint", newRecPaint())
                setField(this, "tmpRect", newRecRectF())
                setField(this, "dockFillShader", unsafeAlloc(android.graphics.LinearGradient::class.java))
                setField(this, "dockGlintShader", unsafeAlloc(android.graphics.LinearGradient::class.java))
                setField(this, "dockRimShader", unsafeAlloc(android.graphics.LinearGradient::class.java))
                val dock4k = UiDesignSpec.computeDockLayout(3840, 2160, 7)
                val inset = 1.6f * 2f * 0.5f
                setField(this, "dockShaderL", dock4k.rect.left + inset); setField(this, "dockShaderT", dock4k.rect.top + inset)
                setField(this, "dockShaderR", dock4k.rect.right - inset); setField(this, "dockShaderB", dock4k.rect.bottom - inset)
                setField(this, "dockShaderU", 2f)
            }
            val c4k = newRecCanvas(3840, 2160)
            val dock4k = UiDesignSpec.computeDockLayout(3840, 2160, 7)
            drawDockM.invoke(cache, c4k, dock4k.rect, 2f, 255)
            check(c4k.roundRects.size == 3 && c4k.bitmapDrawCount == 0,
                "[UX-QW-06] drawDockPanel at 4K must render 3 vector roundRects (fill+glint+rim) with 0 bitmaps, got rects=${c4k.roundRects.size}")
        }

        val cacheCompCls = try { Class.forName("com.will.ambienthome.ui.HomeSurfaceCache\$Companion") } catch (_: Throwable) { null }
        val cacheCompInst = HomeSurfaceCache::class.java.declaredFields.firstOrNull { it.name == "Companion" }?.apply { isAccessible = true }?.get(null)
        val haloSideM = cacheCompCls?.declaredMethods?.firstOrNull {
            it.name.startsWith("computeHaloBitmapSidePx") && it.parameterCount == 2
        }?.apply { isAccessible = true }
        check(haloSideM != null && cacheCompInst != null, "[UX-QW-06] HomeSurfaceCache must expose computeHaloBitmapSidePx for 4K halo budget")
        if (haloSideM != null && cacheCompInst != null) {
            val side1080 = haloSideM.invoke(cacheCompInst, 197, 1f) as Int
            val side4k = haloSideM.invoke(cacheCompInst, 393, 2f) as Int
            val peakBytes4k = 16L * side4k.toLong() * side4k.toLong() * 4L
            check(side1080 == 197, "[UX-QW-06] 1080p focusHalo side must remain unscaled 197px, got $side1080")
            check(side4k in 128..197 && peakBytes4k <= 2_500_000L,
                "[UX-QW-06] 4K 16-entry focusHalo LRU peak RAM must be <= 2.5 MB, got side=$side4k ($peakBytes4k bytes)")
        }

        for ((w, h) in listOf(640 to 480, 800 to 600, 1024 to 768)) {
            val u = UiDesignSpec.scaleUnit(h)
            val btnH = 54f * u
            val widths = listOf(156f * u, btnH, 148f * u, 256f * u, btnH, btnH, btnH)
            val tb = UiDesignSpec.computeTopBarLayout(w, h, widths)
            for (idx in intArrayOf(1, 4, 5, 6)) {
                val r = tb.actionRects[idx]
                check(!r.isEmpty && abs(r.width - r.height) <= 0.5f,
                    "[UX-QW-06] TopBar circular button[$idx] distorted at ${w}x$h: w=${r.width} h=${r.height}")
            }
        }

        val maxColM = UiDesignSpec::class.java.declaredMethods.firstOrNull {
            it.name == "maxSettingsColumnWidthPx" && it.parameterCount == 2
        }?.apply { isAccessible = true }
        val bgColM = UiDesignSpec::class.java.declaredMethods.firstOrNull {
            it.name == "settingsBackdropColors" && it.parameterCount == 1
        }?.apply { isAccessible = true }
        check(maxColM != null && bgColM != null, "[UX-QW-06] UiDesignSpec must expose maxSettingsColumnWidthPx & settingsBackdropColors")
        if (maxColM != null) {
            check(maxColM.invoke(UiDesignSpec, 2400, 1f) == 1480, "[UX-QW-06] 21:9 2560x1080 safeW=2400 caps to 1480px")
            check(maxColM.invoke(UiDesignSpec, 3456, 2f) == 2960, "[UX-QW-06] 4K safeW=3456 caps to 2960px")
            check(maxColM.invoke(UiDesignSpec, 1152, 1f) == 1152, "[UX-QW-06] Compact safeW=1152 stays 1152px")
        }
    }
}
