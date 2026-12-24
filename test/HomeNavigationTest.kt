package com.will.ambienthome.model

import java.util.ArrayDeque
import java.util.Random

/**
 * Independent state-machine, graph-reachability, viewport-geometry, and random-walk
 * oracle test suite for HomeNavigation and AppearanceState.
 * Standalone JVM runner executed automatically by launcher/build.ps1.
 */
object HomeNavigationTest {

    private var passed = 0
    private var failed = 0

    private fun check(name: String, condition: Boolean, detail: String = "") {
        if (condition) {
            passed++
        } else {
            failed++
            System.err.println("  FAIL [$name]${if (detail.isNotEmpty()) ": $detail" else ""}")
        }
    }

    private fun <T> checkEq(name: String, expected: T, actual: T) {
        check(name, expected == actual, "expected=$expected actual=$actual")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testBruteForceBfsReachabilityAndZeroStuckStates()
        testGridIndependentCoordinateOracleAllCatalogSizes()
        testThreeThousandStepRandomWalkWithCatalogMutations()
        testDockViewportAndChevronGeometryOracle()
        testBackAndHomeOverlayTransitionMatrix()
        testAdversarialBoundaryAndDesyncGuards()
        testPerSourceWallpaperIndicesPreserved()
        testExtremeIntOverflow64BitOracleMatrix()
        testCorruptStateNormalizationChevronDiagonalMediaAndHomeMatrix()
        testWave42B1NavigationAndModelSpecs()

        println("HomeNavigationTest: passed=$passed failed=$failed")
        if (failed > 0) {
            System.exit(1)
        }
    }

    private fun checkStateInvariants(
        st: HomeNavigation.NavState,
        appCount: Int,
        topCount: Int,
        hasMedia: Boolean,
        maxVisible: Int
    ): String? {
        val safeApps = appCount.coerceAtLeast(0)
        val safeTop = topCount.coerceAtLeast(1)
        if (st.row != HomeNavigation.ROW_TOP && st.row != HomeNavigation.ROW_CONTENT && st.row != HomeNavigation.ROW_MEDIA) {
            return "invalid row=${st.row}"
        }
        if (st.row == HomeNavigation.ROW_MEDIA && (!hasMedia || st.mode != HomeMode.DOCK)) {
            return "ROW_MEDIA forbidden when hasMedia=$hasMedia mode=${st.mode}"
        }
        if (st.topFocus !in 0 until safeTop) {
            return "topFocus=${st.topFocus} out of 0..${safeTop - 1}"
        }
        if (st.mediaFocus !in 0 until HomeNavigation.MEDIA_BTN_COUNT) {
            return "mediaFocus=${st.mediaFocus} out of 0..${HomeNavigation.MEDIA_BTN_COUNT - 1}"
        }
        if (st.mode == HomeMode.DOCK) {
            if (st.openedGridFromDock) return "openedGridFromDock must be false in DOCK"
            val dockN = safeApps + 1
            if (st.focusIndex !in 0 until dockN) {
                return "dock focusIndex=${st.focusIndex} out of 0..${dockN - 1}"
            }
            val vis = maxVisible.coerceAtLeast(1)
            val scroll = HomeNavigation.computeTargetDockScroll(st.focusIndex, safeApps, vis)
            if (!scroll.isFinite()) return "non-finite dock scroll=$scroll"
            val halfSpan = (vis - 1) / 2f
            if (dockN <= vis) {
                val expectedCenter = (dockN - 1) / 2f
                if (kotlin.math.abs(scroll - expectedCenter) > 1e-4f) {
                    return "uncentered dock scroll=$scroll expected=$expectedCenter (n=$dockN vis=$vis)"
                }
            } else {
                val minScroll = halfSpan
                val maxScroll = (dockN - 1) - halfSpan
                if (scroll < minScroll - 1e-4f || scroll > maxScroll + 1e-4f) {
                    return "dock scroll=$scroll outside [$minScroll, $maxScroll]"
                }
                val leftEdge = scroll - halfSpan
                val rightEdge = scroll + halfSpan
                if (leftEdge < -1e-4f || leftEdge > (dockN - vis) + 1e-4f) {
                    return "dock leftEdge=$leftEdge outside [0, ${dockN - vis}]"
                }
                if (st.focusIndex.toFloat() < leftEdge - 1e-4f || st.focusIndex.toFloat() > rightEdge + 1e-4f) {
                    return "focused=${st.focusIndex} outside viewport [$leftEdge, $rightEdge]"
                }
            }
        } else {
            val expectedPages = if (safeApps == 0) 1 else (safeApps + HomeNavigation.GRID_PER_PAGE - 1) / HomeNavigation.GRID_PER_PAGE
            if (HomeNavigation.gridPageCount(safeApps) != expectedPages) {
                return "gridPageCount($safeApps) mismatch"
            }
            if (safeApps == 0) {
                if (st.focusIndex != 0 || st.gridPage != 0) {
                    return "empty grid must have focusIndex=0 gridPage=0 got $st"
                }
            } else {
                if (st.focusIndex !in 0 until safeApps) {
                    return "grid focusIndex=${st.focusIndex} out of 0..${safeApps - 1}"
                }
                if (st.gridPage != st.focusIndex / HomeNavigation.GRID_PER_PAGE) {
                    return "gridPage=${st.gridPage} desynced from focusIndex=${st.focusIndex}"
                }
                if (st.gridPage !in 0 until expectedPages) {
                    return "gridPage=${st.gridPage} out of 0..${expectedPages - 1}"
                }
            }
        }
        return null
    }

    /**
     * Exhaustive BFS & reverse-BFS graph oracle across varied catalog sizes, modes, top counts,
     * and media-bar states: proves EVERY visible app, top-bar button, and media button is reachable
     * via D-pad, AND ZERO stuck/sink states exist (every reachable state can return to start).
     */
    private fun testBruteForceBfsReachabilityAndZeroStuckStates() {
        val appCounts = intArrayOf(0, 1, 2, 5, 6, 7, 16, 18, 19, 36, 48, 100)
        val topCounts = intArrayOf(1, 3, 7)
        val dirs = arrayOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)

        var allReachable = true
        var zeroStuckStates = true
        var allFocusChangedAccurate = true
        var allInvariantsOk = true
        var failDetail = ""

        for (appCount in appCounts) {
            for (mode in HomeMode.entries) {
                for (topCount in topCounts) {
                    for (hasMedia in booleanArrayOf(false, true)) {
                        val start = HomeNavigation.NavState(mode = mode, row = HomeNavigation.ROW_CONTENT, focusIndex = 0, gridPage = 0, topFocus = 0)
                        val visited = HashSet<HomeNavigation.NavState>()
                        val reverseAdj = HashMap<HomeNavigation.NavState, ArrayList<HomeNavigation.NavState>>()
                        val queue = ArrayDeque<HomeNavigation.NavState>()
                        visited.add(start)
                        queue.add(start)

                        while (queue.isNotEmpty()) {
                            val cur = queue.removeFirst()
                            val invErr = checkStateInvariants(cur, appCount, topCount, hasMedia, maxVisible = 9)
                            if (invErr != null && allInvariantsOk) {
                                allInvariantsOk = false
                                failDetail = "appCount=$appCount mode=$mode top=$topCount media=$hasMedia st=$cur err=$invErr"
                            }
                            for ((dx, dy) in dirs) {
                                val res = HomeNavigation.move(cur, dx, dy, appCount, topCount, hasMedia)
                                if (res.focusChanged != (res.state != cur) && allFocusChangedAccurate) {
                                    allFocusChangedAccurate = false
                                    failDetail = "focusChanged mismatch from $cur ($dx,$dy) -> $res"
                                }
                                reverseAdj.computeIfAbsent(res.state) { ArrayList() }.add(cur)
                                if (visited.add(res.state)) {
                                    queue.add(res.state)
                                }
                            }
                        }

                        // Verify every content tile is reachable
                        val expectedContentCount = if (mode == HomeMode.DOCK) appCount + 1 else appCount
                        val reachedContent = visited
                            .filter { it.row == HomeNavigation.ROW_CONTENT }
                            .map { it.focusIndex }
                            .toSet()
                        if (expectedContentCount > 0 && reachedContent.size != expectedContentCount && allReachable) {
                            allReachable = false
                            failDetail = "content unreachable: mode=$mode apps=$appCount reached=${reachedContent.size}/$expectedContentCount"
                        }

                        // Verify every top-bar button is reachable
                        val reachedTop = visited
                            .filter { it.row == HomeNavigation.ROW_TOP }
                            .map { it.topFocus }
                            .toSet()
                        if (reachedTop.size != topCount && allReachable) {
                            allReachable = false
                            failDetail = "top unreachable: mode=$mode apps=$appCount top=$topCount reached=${reachedTop.size}"
                        }

                        // Verify media row controls reachable iff (DOCK && hasMedia)
                        val reachedMedia = visited
                            .filter { it.row == HomeNavigation.ROW_MEDIA }
                            .map { it.mediaFocus }
                            .toSet()
                        val expectMedia = mode == HomeMode.DOCK && hasMedia
                        if (expectMedia && reachedMedia.size != HomeNavigation.MEDIA_BTN_COUNT && allReachable) {
                            allReachable = false
                            failDetail = "media unreachable: apps=$appCount reached=$reachedMedia"
                        }
                        if (!expectMedia && reachedMedia.isNotEmpty() && allInvariantsOk) {
                            allInvariantsOk = false
                            failDetail = "media leaked when forbidden: mode=$mode hasMedia=$hasMedia"
                        }

                        // Reverse BFS from start: every reachable state MUST have a path back to start (zero stuck states)
                        val canReturn = HashSet<HomeNavigation.NavState>()
                        val rq = ArrayDeque<HomeNavigation.NavState>()
                        canReturn.add(start)
                        rq.add(start)
                        while (rq.isNotEmpty()) {
                            val cur = rq.removeFirst()
                            for (prev in reverseAdj[cur].orEmpty()) {
                                if (canReturn.add(prev)) rq.add(prev)
                            }
                        }
                        if (canReturn.size != visited.size && zeroStuckStates) {
                            zeroStuckStates = false
                            val stuck = visited.first { it !in canReturn }
                            failDetail = "stuck state $stuck in mode=$mode apps=$appCount top=$topCount media=$hasMedia"
                        }
                    }
                }
            }
        }

        check("BFS: every visible app, top-bar button, and media button is D-pad reachable across 144 configs", allReachable, failDetail)
        check("Reverse-BFS: ZERO stuck/sink states exist across all 144 state graphs", zeroStuckStates, failDetail)
        check("BFS: focusChanged flag matches (nextState != prevState) on every D-pad edge", allFocusChangedAccurate, failDetail)
        check("BFS: every visited state satisfies all navigation & viewport invariants", allInvariantsOk, failDetail)
    }

    /**
     * Independent mathematical 2D grid-coordinate oracle for ALL appCount in 0..60 and EVERY tile.
     */
    private fun testGridIndependentCoordinateOracleAllCatalogSizes() {
        val cols = HomeNavigation.GRID_COLS
        val rows = HomeNavigation.GRID_ROWS
        val perPage = HomeNavigation.GRID_PER_PAGE
        var allOk = true
        var failDetail = ""

        for (appCount in 0..60) {
            if (appCount == 0) {
                val empty = HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_CONTENT, focusIndex = 0, gridPage = 0)
                val up = HomeNavigation.move(empty, 0, -1, 0)
                if (up.state.row != HomeNavigation.ROW_TOP || !up.focusChanged) allOk = false
                for ((dx, dy) in arrayOf(0 to 1, -1 to 0, 1 to 0)) {
                    val r = HomeNavigation.move(empty, dx, dy, 0)
                    if (r.focusChanged || r.state != empty) allOk = false
                }
                continue
            }
            val lastRowGlobal = (appCount - 1) / cols
            for (idx in 0 until appCount) {
                val page = idx / perPage
                val local = idx % perPage
                val localRow = local / cols
                val col = local % cols
                val globalRow = idx / cols
                val st = HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_CONTENT, focusIndex = idx, gridPage = page)

                // LEFT
                val rLeft = HomeNavigation.move(st, -1, 0, appCount)
                val expLeft = (idx - 1).coerceAtLeast(0)
                if (rLeft.state.focusIndex != expLeft || rLeft.state.gridPage != expLeft / perPage || rLeft.focusChanged != (expLeft != idx)) {
                    allOk = false; failDetail = "LEFT appCount=$appCount idx=$idx got=$rLeft"; break
                }

                // RIGHT
                val rRight = HomeNavigation.move(st, 1, 0, appCount)
                val expRight = (idx + 1).coerceAtMost(appCount - 1)
                if (rRight.state.focusIndex != expRight || rRight.state.gridPage != expRight / perPage || rRight.focusChanged != (expRight != idx)) {
                    allOk = false; failDetail = "RIGHT appCount=$appCount idx=$idx got=$rRight"; break
                }

                // UP
                val rUp = HomeNavigation.move(st, 0, -1, appCount)
                if (localRow == 0 && page == 0) {
                    if (rUp.state.row != HomeNavigation.ROW_TOP || !rUp.focusChanged) {
                        allOk = false; failDetail = "UP to top appCount=$appCount idx=$idx got=$rUp"; break
                    }
                } else {
                    val expUp = if (localRow == 0) {
                        ((page - 1) * perPage + (rows - 1) * cols + col).coerceAtMost(appCount - 1)
                    } else {
                        idx - cols
                    }
                    if (rUp.state.row != HomeNavigation.ROW_CONTENT || rUp.state.focusIndex != expUp || rUp.state.gridPage != expUp / perPage) {
                        allOk = false; failDetail = "UP appCount=$appCount idx=$idx exp=$expUp got=$rUp"; break
                    }
                }

                // DOWN (must NOT jump sideways on bottom row; upper row snaps to ragged last item)
                val rDown = HomeNavigation.move(st, 0, 1, appCount)
                if (globalRow >= lastRowGlobal) {
                    if (rDown.focusChanged || rDown.state.focusIndex != idx) {
                        allOk = false; failDetail = "DOWN bottom row jumped appCount=$appCount idx=$idx got=$rDown"; break
                    }
                } else {
                    val expDown = (idx + cols).coerceAtMost(appCount - 1)
                    if (rDown.state.focusIndex != expDown || rDown.state.gridPage != expDown / perPage || !rDown.focusChanged) {
                        allOk = false; failDetail = "DOWN appCount=$appCount idx=$idx exp=$expDown got=$rDown"; break
                    }
                }
            }
            if (!allOk) break
        }
        check("Grid independent 2D coordinate oracle matches all 4 directions for appCount 0..60", allOk, failDetail)
    }

    /**
     * 3,000-step deterministic random walk interleaving D-pad, BACK, HOME, OK, Ambient toggle,
     * Dock chevron clicks (including mid-animation partial scroll), air-mouse taps, and mid-session
     * catalog mutations (apps added/removed, topCount changed, media toggled).
     */
    private fun testThreeThousandStepRandomWalkWithCatalogMutations() {
        val rng = Random(0x4E41_562026L)
        val visChoices = intArrayOf(1, 4, 5, 8, 9, 12)
        var walkOk = true
        var failDetail = ""

        for (initPrimary in HomeMode.entries) {
            var persistedMode = initPrimary
            var appCount = 14
            var topCount = 7
            var hasMedia = true
            var maxVisible = 9
            var state = HomeNavigation.NavState(mode = persistedMode)
            var animScroll = HomeNavigation.computeTargetDockScroll(state.focusIndex, appCount, maxVisible)

            for (step in 0 until 1500) {
                val action = rng.nextInt(15)
                when (action) {
                    0 -> state = HomeNavigation.move(state, -1, 0, appCount, topCount, hasMedia).state
                    1 -> state = HomeNavigation.move(state, 1, 0, appCount, topCount, hasMedia).state
                    2 -> state = HomeNavigation.move(state, 0, -1, appCount, topCount, hasMedia).state
                    3 -> state = HomeNavigation.move(state, 0, 1, appCount, topCount, hasMedia).state
                    4 -> {
                        val before = state
                        val back = HomeNavigation.onBack(state, appCount, topCount)
                        // Verify BACK transition semantics
                        if (before.ambientActive) {
                            if (back.state.ambientActive || back.state.mode != before.mode || back.persistDockMode) {
                                walkOk = false; failDetail = "step=$step BACK ambient contract failed"; break
                            }
                        } else if (before.row == HomeNavigation.ROW_TOP || before.row == HomeNavigation.ROW_MEDIA) {
                            if (back.state.row != HomeNavigation.ROW_CONTENT || back.persistDockMode) {
                                walkOk = false; failDetail = "step=$step BACK bar contract failed"; break
                            }
                        } else if (before.mode == HomeMode.GRID) {
                            val expectedPersist = !before.openedGridFromDock
                            if (back.state.mode != HomeMode.DOCK || back.state.openedGridFromDock || back.persistDockMode != expectedPersist) {
                                walkOk = false; failDetail = "step=$step BACK grid contract failed"; break
                            }
                            if (back.persistDockMode) persistedMode = HomeMode.DOCK
                        }
                        state = HomeNavigation.clamp(back.state, appCount, topCount, hasMedia)
                    }
                    5 -> {
                        val before = state
                        val next = HomeNavigation.onHomePressed(state, persistedMode, appCount, topCount)
                        if (next.ambientActive || next.row != HomeNavigation.ROW_CONTENT || next.openedGridFromDock) {
                            walkOk = false; failDetail = "step=$step HOME failed to clear transient overlays"; break
                        }
                        if (before.mode == HomeMode.GRID && before.openedGridFromDock && next.mode != persistedMode) {
                            walkOk = false; failDetail = "step=$step HOME corrupted persistedMode"; break
                        }
                        if (before.mode == HomeMode.GRID && !before.openedGridFromDock && next.mode != HomeMode.GRID) {
                            walkOk = false; failDetail = "step=$step HOME exited primary GRID"; break
                        }
                        state = next
                    }
                    6 -> {
                        // OK press: on Dock "All Apps" tile (focusIndex == appCount), opens temporary GRID
                        if (!state.ambientActive && state.mode == HomeMode.DOCK && state.row == HomeNavigation.ROW_CONTENT && state.focusIndex == appCount) {
                            state = HomeNavigation.clamp(
                                state.copy(mode = HomeMode.GRID, openedGridFromDock = true, focusIndex = 0, gridPage = 0),
                                appCount, topCount, hasMedia
                            )
                        }
                    }
                    7 -> {
                        // Toggle Ambient overlay
                        state = state.copy(ambientActive = !state.ambientActive)
                    }
                    8, 9 -> {
                        // Dock chevron click (left / right) with simulated mid-animation scroll
                        if (state.mode == HomeMode.DOCK) {
                            val dir = if (action == 8) -1 else 1
                            val target = HomeNavigation.computeTargetDockScroll(state.focusIndex, appCount, maxVisible)
                            val lerp = rng.nextFloat()
                            animScroll = animScroll + (target - animScroll) * lerp
                            state = HomeNavigation.scrollDockChevron(state, dir, animScroll, appCount, maxVisible).state
                        }
                    }
                    10 -> {
                        // Air-mouse tap on random content item
                        val maxIdx = if (state.mode == HomeMode.DOCK) appCount else (appCount - 1).coerceAtLeast(0)
                        val tapped = rng.nextInt(maxIdx + 1)
                        state = HomeNavigation.clamp(state.copy(row = HomeNavigation.ROW_CONTENT, focusIndex = tapped, ambientActive = false), appCount, topCount, hasMedia)
                    }
                    11 -> {
                        // Air-mouse tap on random top-bar button
                        val tappedTop = rng.nextInt(topCount)
                        state = HomeNavigation.clamp(state.copy(row = HomeNavigation.ROW_TOP, topFocus = tappedTop, ambientActive = false), appCount, topCount, hasMedia)
                    }
                    12, 13 -> {
                        // Mid-session catalog / layout mutation
                        appCount = when (rng.nextInt(7)) {
                            0 -> 0
                            1 -> 1
                            2 -> (appCount + 1 + rng.nextInt(5)).coerceAtMost(100)
                            3 -> (appCount - 1 - rng.nextInt(5)).coerceAtLeast(0)
                            4 -> 18
                            5 -> 19
                            else -> rng.nextInt(65)
                        }
                        topCount = 1 + rng.nextInt(TopAction.entries.size)
                        hasMedia = rng.nextBoolean()
                        maxVisible = visChoices[rng.nextInt(visChoices.size)]
                        state = HomeNavigation.clamp(state, appCount, topCount, hasMedia)
                    }
                    14 -> {
                        // Settings switch of primary mode (forced mode promotion)
                        persistedMode = if (persistedMode == HomeMode.DOCK) HomeMode.GRID else HomeMode.DOCK
                        state = HomeNavigation.clamp(
                            state.copy(mode = persistedMode, openedGridFromDock = false, row = HomeNavigation.ROW_CONTENT),
                            appCount, topCount, hasMedia
                        )
                    }
                }

                // Update simulated scroll & assert EVERY invariant after EVERY step
                if (state.mode == HomeMode.DOCK) {
                    animScroll = HomeNavigation.computeTargetDockScroll(state.focusIndex, appCount, maxVisible)
                }
                val err = checkStateInvariants(state, appCount, topCount, hasMedia, maxVisible)
                if (err != null) {
                    walkOk = false
                    failDetail = "init=$initPrimary step=$step action=$action apps=$appCount top=$topCount media=$hasMedia vis=$maxVisible st=$state err=$err"
                    break
                }
            }
            if (!walkOk) break
        }
        check("3,000-step deterministic random walk preserves all state & viewport invariants", walkOk, failDetail)
    }

    /**
     * Independent viewport & chevron geometry oracle across BOTH odd and even maxVisible (1..12)
     * and appCounts (0..30): proves every click strictly advances scroll until edge clamp.
     */
    private fun testDockViewportAndChevronGeometryOracle() {
        var fitsNoOpOk = true
        var rightAdvanceOk = true
        var leftAdvanceOk = true
        var rapidAnimOk = true
        var failDetail = ""

        for (maxVis in 1..12) {
            for (appCount in 0..30) {
                val n = appCount + 1
                val halfSpan = (maxVis - 1) / 2f
                if (n <= maxVis) {
                    val st = HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = appCount / 2)
                    val s = HomeNavigation.computeTargetDockScroll(st.focusIndex, appCount, maxVis)
                    val rPos = HomeNavigation.scrollDockChevron(st, 1, s, appCount, maxVis)
                    val rNeg = HomeNavigation.scrollDockChevron(st, -1, s, appCount, maxVis)
                    if (rPos.focusChanged || rNeg.focusChanged || rPos.state != st || rNeg.state != st) {
                        fitsNoOpOk = false
                        failDetail = "fits-on-screen chevron mutated state: n=$n maxVis=$maxVis"
                    }
                    continue
                }

                val minScroll = halfSpan
                val maxScroll = (n - 1) - halfSpan

                // Walk from focusIndex=0 to right end via '>' clicks: EVERY click must visibly advance target scroll until maxScroll
                var st = HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = 0)
                var prevScroll = HomeNavigation.computeTargetDockScroll(0, appCount, maxVis)
                if (kotlin.math.abs(prevScroll - minScroll) > 1e-4f) {
                    rightAdvanceOk = false
                    failDetail = "initial minScroll mismatch n=$n vis=$maxVis got=$prevScroll exp=$minScroll"
                }
                var clicks = 0
                while (prevScroll < maxScroll - 1e-4f && clicks < n + 5) {
                    val res = HomeNavigation.scrollDockChevron(st, dir = 1, currentDockScroll = prevScroll, appCount = appCount, maxVisible = maxVis)
                    val nextScroll = HomeNavigation.computeTargetDockScroll(res.state.focusIndex, appCount, maxVis)
                    if (!res.focusChanged || nextScroll <= prevScroll + 1e-4f || res.state.focusIndex !in 0 until n) {
                        rightAdvanceOk = false
                        failDetail = "'>' stalled: n=$n vis=$maxVis st=$st prevScroll=$prevScroll res=$res nextScroll=$nextScroll"
                        break
                    }
                    st = res.state
                    prevScroll = nextScroll
                    clicks++
                }
                if (kotlin.math.abs(prevScroll - maxScroll) > 1e-4f) {
                    rightAdvanceOk = false
                    failDetail = "'>' never reached maxScroll: n=$n vis=$maxVis final=$prevScroll max=$maxScroll"
                }

                // Walk from focusIndex=n-1 to left end via '<' clicks: EVERY click must visibly decrease target scroll until minScroll
                var stL = HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = n - 1)
                var prevScrollL = HomeNavigation.computeTargetDockScroll(n - 1, appCount, maxVis)
                var clicksL = 0
                while (prevScrollL > minScroll + 1e-4f && clicksL < n + 5) {
                    val res = HomeNavigation.scrollDockChevron(stL, dir = -1, currentDockScroll = prevScrollL, appCount = appCount, maxVisible = maxVis)
                    val nextScroll = HomeNavigation.computeTargetDockScroll(res.state.focusIndex, appCount, maxVis)
                    if (!res.focusChanged || nextScroll >= prevScrollL - 1e-4f || res.state.focusIndex !in 0 until n) {
                        leftAdvanceOk = false
                        failDetail = "'<' stalled: n=$n vis=$maxVis st=$stL prevScroll=$prevScrollL res=$res nextScroll=$nextScroll"
                        break
                    }
                    stL = res.state
                    prevScrollL = nextScroll
                    clicksL++
                }
                if (kotlin.math.abs(prevScrollL - minScroll) > 1e-4f) {
                    leftAdvanceOk = false
                    failDetail = "'<' never reached minScroll: n=$n vis=$maxVis final=$prevScrollL min=$minScroll"
                }
            }
        }

        // Rapid clicks while animation is mid-flight (odd and even maxVisible)
        val st0 = HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = 0)
        val click1 = HomeNavigation.scrollDockChevron(st0, 1, 4.0f, appCount = 14, maxVisible = 9)
        val click2 = HomeNavigation.scrollDockChevron(click1.state, 1, 4.4f, appCount = 14, maxVisible = 9)
        if (click1.state.focusIndex != 5 || click2.state.focusIndex != 6) {
            rapidAnimOk = false
        }
        // dir == 0 is always no-op
        val dirZero = HomeNavigation.scrollDockChevron(click1.state, 0, 5.0f, appCount = 14, maxVisible = 9)
        checkEq("chevron dir=0 is no-op", false, dirZero.focusChanged)
        checkEq("chevron dir=0 preserves state", click1.state, dirZero.state)

        // Chevron from ROW_TOP returns to ROW_CONTENT
        val fromTop = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_TOP, focusIndex = 0)
        val rFromTop = HomeNavigation.scrollDockChevron(fromTop, -1, 4.0f, appCount = 14, maxVisible = 9)
        checkEq("chevron from ROW_TOP returns to ROW_CONTENT", HomeNavigation.ROW_CONTENT, rFromTop.state.row)
        checkEq("chevron from ROW_TOP focusChanged=true", true, rFromTop.focusChanged)

        check("dock chevron is no-op whenever dock fits on screen (maxVis 1..12, apps 0..30)", fitsNoOpOk, failDetail)
        check("dock chevron '>' strictly advances scroll every click for all odd & even maxVis", rightAdvanceOk, failDetail)
        check("dock chevron '<' strictly decreases scroll every click for all odd & even maxVis", leftAdvanceOk, failDetail)
        check("dock chevron rapid click mid-animation advances monotonically", rapidAnimOk)
    }

    private fun testBackAndHomeOverlayTransitionMatrix() {
        // BACK from Grid TopBar stays in GRID and never persists DOCK
        val inGridTop = HomeNavigation.NavState(mode = HomeMode.GRID, openedGridFromDock = false, row = HomeNavigation.ROW_TOP, topFocus = 2, focusIndex = 5)
        val b1 = HomeNavigation.onBack(inGridTop, appCount = 12)
        checkEq("BACK from Grid TopBar stays GRID", HomeMode.GRID, b1.state.mode)
        checkEq("BACK from Grid TopBar returns ROW_CONTENT", HomeNavigation.ROW_CONTENT, b1.state.row)
        checkEq("BACK from Grid TopBar preserves focusIndex", 5, b1.state.focusIndex)
        checkEq("BACK from Grid TopBar persistDockMode=false", false, b1.persistDockMode)

        // Second BACK from primary GRID exits to DOCK with persist=true
        val b2 = HomeNavigation.onBack(b1.state, appCount = 12)
        checkEq("second BACK exits primary GRID to DOCK", HomeMode.DOCK, b2.state.mode)
        checkEq("second BACK persists DOCK", true, b2.persistDockMode)

        // BACK from temp GRID exits to DOCK with persist=false
        val tempGrid = HomeNavigation.NavState(mode = HomeMode.GRID, openedGridFromDock = true, row = HomeNavigation.ROW_CONTENT, focusIndex = 4)
        val bTemp = HomeNavigation.onBack(tempGrid, appCount = 12)
        checkEq("BACK from temp GRID -> DOCK", HomeMode.DOCK, bTemp.state.mode)
        checkEq("BACK from temp GRID clears flag", false, bTemp.state.openedGridFromDock)
        checkEq("BACK from temp GRID persistDockMode=false", false, bTemp.persistDockMode)

        // BACK from Ambient wakes Ambient without mutating mode or row
        val ambTop = HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_TOP, ambientActive = true)
        val bAmb = HomeNavigation.onBack(ambTop, appCount = 10)
        checkEq("BACK wakes Ambient", false, bAmb.state.ambientActive)
        checkEq("BACK waking Ambient preserves GRID", HomeMode.GRID, bAmb.state.mode)
        checkEq("BACK waking Ambient preserves ROW_TOP", HomeNavigation.ROW_TOP, bAmb.state.row)

        // BACK from DOCK content is a clean no-op
        val dockContent = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 2)
        val bDock = HomeNavigation.onBack(dockContent, appCount = 10)
        checkEq("BACK from DOCK content focusChanged=false", false, bDock.focusChanged)
        checkEq("BACK from DOCK content persistDockMode=false", false, bDock.persistDockMode)

        // HOME in temp GRID + TopBar + Ambient -> restores persisted DOCK cleanly
        val messyTemp = HomeNavigation.NavState(mode = HomeMode.GRID, openedGridFromDock = true, row = HomeNavigation.ROW_TOP, topFocus = 2, focusIndex = 3, ambientActive = true)
        val hDock = HomeNavigation.onHomePressed(messyTemp, persistedMode = HomeMode.DOCK, appCount = 10)
        checkEq("HOME closes temp GRID to persisted DOCK", HomeMode.DOCK, hDock.mode)
        checkEq("HOME clears openedGridFromDock", false, hDock.openedGridFromDock)
        checkEq("HOME clears Ambient", false, hDock.ambientActive)
        checkEq("HOME exits TopBar", HomeNavigation.ROW_CONTENT, hDock.row)

        // HOME in temp GRID when persistedMode was switched to GRID keeps GRID & promotes to primary
        val hGrid = HomeNavigation.onHomePressed(messyTemp, persistedMode = HomeMode.GRID, appCount = 12)
        checkEq("HOME keeps GRID when persistedMode=GRID", HomeMode.GRID, hGrid.mode)
        checkEq("HOME clears openedGridFromDock when persistedMode=GRID", false, hGrid.openedGridFromDock)
        checkEq("subsequent BACK now persists DOCK", true, HomeNavigation.onBack(hGrid, 12).persistDockMode)
    }

    private fun testAdversarialBoundaryAndDesyncGuards() {
        // 1. computeTargetDockScroll MUST guard maxVisible <= 0 (never return negative or > n-1)
        val scrollVis0 = HomeNavigation.computeTargetDockScroll(focusIndex = -1, appCount = 5, maxVisible = 0)
        check("computeTargetDockScroll(maxVisible=0) stays in [0, 5] (got $scrollVis0)", scrollVis0 in 0f..5f)
        val scrollVisNeg = HomeNavigation.computeTargetDockScroll(focusIndex = 10, appCount = 5, maxVisible = -3)
        check("computeTargetDockScroll(maxVisible=-3) stays in [0, 5] (got $scrollVisNeg)", scrollVisNeg in 0f..5f)

        // 2. scrollDockChevron MUST clamp BOTH lower & upper bounds even on stale/negative focusIndex or NaN scroll
        val negState = HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = -5)
        val rNeg = HomeNavigation.scrollDockChevron(negState, dir = 1, currentDockScroll = -10f, appCount = 14, maxVisible = 9)
        check("scrollDockChevron(dir=+1) never produces negative focusIndex (got ${rNeg.state.focusIndex})", rNeg.state.focusIndex in 0..14)

        val staleHigh = HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = 100)
        val rHigh = HomeNavigation.scrollDockChevron(staleHigh, dir = -1, currentDockScroll = 50f, appCount = 14, maxVisible = 9)
        check("scrollDockChevron(dir=-1) clamps stale high focusIndex into 0..14 (got ${rHigh.state.focusIndex})", rHigh.state.focusIndex in 0..14)

        val rNan = HomeNavigation.scrollDockChevron(HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = 2), dir = 1, currentDockScroll = Float.NaN, appCount = 14, maxVisible = 9)
        check("scrollDockChevron handles NaN currentDockScroll cleanly (got ${rNan.state.focusIndex})", rNan.state.focusIndex in 0..14)

        val rInf = HomeNavigation.scrollDockChevron(HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = 2), dir = 1, currentDockScroll = Float.POSITIVE_INFINITY, appCount = 14, maxVisible = 9)
        check("scrollDockChevron handles +Infinity scroll cleanly (got ${rInf.state.focusIndex})", rInf.state.focusIndex in 0..14)

        // 3. onBack from ROW_TOP / ROW_MEDIA MUST clamp stale focusIndex when catalog shrank
        val staleTop = HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_TOP, focusIndex = 15, gridPage = 0)
        val backClamped = HomeNavigation.onBack(staleTop, appCount = 5, topCount = 3)
        check("onBack from ROW_TOP clamps stale focusIndex into 0..4 (got ${backClamped.state.focusIndex})", backClamped.state.focusIndex in 0..4)

        val staleMedia = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_MEDIA, focusIndex = 20)
        val backMediaClamped = HomeNavigation.onBack(staleMedia, appCount = 4, topCount = 3)
        check("onBack from ROW_MEDIA clamps stale focusIndex into 0..4 (got ${backMediaClamped.state.focusIndex})", backMediaClamped.state.focusIndex in 0..4)

        // 4. move UP from Grid top row after catalog shrank from 40 -> 5 MUST NOT desync gridPage
        val shrunkGrid = HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_CONTENT, focusIndex = 37, gridPage = 2)
        val rUpShrunk = HomeNavigation.move(shrunkGrid, dx = 0, dy = -1, appCount = 5)
        checkEq("Grid UP after catalog shrink syncs gridPage to focusIndex/18", rUpShrunk.state.focusIndex / HomeNavigation.GRID_PER_PAGE, rUpShrunk.state.gridPage)
        check("Grid UP after catalog shrink keeps focusIndex in 0..4 (got ${rUpShrunk.state.focusIndex})", rUpShrunk.state.focusIndex in 0..4)

        // 5. clamp normalizes corrupt row sentinel and clears openedGridFromDock in DOCK
        val corrupt = HomeNavigation.NavState(mode = HomeMode.DOCK, openedGridFromDock = true, row = 99, focusIndex = -4, topFocus = -2, mediaFocus = 99)
        val fixed = HomeNavigation.clamp(corrupt, appCount = 6, topCount = 4, hasMedia = false)
        checkEq("clamp normalizes corrupt row=99 -> ROW_CONTENT", HomeNavigation.ROW_CONTENT, fixed.row)
        checkEq("clamp clears openedGridFromDock when mode=DOCK", false, fixed.openedGridFromDock)
        checkEq("clamp fixes negative focusIndex", 0, fixed.focusIndex)
        checkEq("clamp fixes negative topFocus", 0, fixed.topFocus)
        checkEq("clamp fixes high mediaFocus", HomeNavigation.MEDIA_BTN_COUNT - 1, fixed.mediaFocus)

        // 6. Dock move with dx == n (full wrap to exact same focusIndex) reports focusChanged=false
        val dockSame = HomeNavigation.move(HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = 2), dx = 6, dy = 0, appCount = 5)
        checkEq("Dock full-cycle dx==n lands on same index", 2, dockSame.state.focusIndex)
        checkEq("Dock full-cycle dx==n reports focusChanged=false", false, dockSame.focusChanged)

        // 7. Large negative dx wraps safely into [0..n-1]
        val rBigNeg = HomeNavigation.move(HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = 0), dx = -5, dy = 0, appCount = 2)
        checkEq("Dock large negative dx=-5 wraps safely into [0..2]", 1, rBigNeg.state.focusIndex)

        // 8. Media bar fallback when hasMedia becomes false mid-navigation
        val mediaSt = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_MEDIA, mediaFocus = 1)
        val rMediaGone = HomeNavigation.move(mediaSt, dx = 1, dy = 0, appCount = 5, hasMedia = false)
        checkEq("move in ROW_MEDIA when media disappears returns to ROW_CONTENT", HomeNavigation.ROW_CONTENT, rMediaGone.state.row)
    }

    private fun testPerSourceWallpaperIndicesPreserved() {
        var ap = AppearanceState()
            .withWallpaperIndex(WallpaperSource.BUILTIN, 4)
            .withWallpaperIndex(WallpaperSource.GRADIENT, 2)
            .withWallpaperIndex(WallpaperSource.CUSTOM, 7)
        checkEq("BUILTIN index=4", 4, ap.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("GRADIENT index=2", 2, ap.wallpaperIndexFor(WallpaperSource.GRADIENT))
        checkEq("CUSTOM index=7", 7, ap.wallpaperIndexFor(WallpaperSource.CUSTOM))
        checkEq("ALL default index=0", 0, ap.wallpaperIndexFor(WallpaperSource.ALL))
        ap = ap.copy(wallpaperSource = WallpaperSource.GRADIENT).withWallpaperIndex(WallpaperSource.GRADIENT, 0)
        checkEq("updating GRADIENT does not clobber BUILTIN", 4, ap.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("negative index clamped to 0", 0, ap.withWallpaperIndex(WallpaperSource.ALL, -3).wallpaperIndexFor(WallpaperSource.ALL))
    }

    private fun testExtremeIntOverflow64BitOracleMatrix() {
        // 1. gridPageCount overflow boundary around Int.MAX_VALUE - 20..Int.MAX_VALUE
        var pageCountOk = true
        var detail = ""
        val specialCounts = intArrayOf(Int.MIN_VALUE, -1, 0, 1, 18, 19, Int.MAX_VALUE - 20, Int.MAX_VALUE - 17, Int.MAX_VALUE - 16, Int.MAX_VALUE - 1, Int.MAX_VALUE)
        for (ac in specialCounts) {
            val safeL = maxOf(0L, ac.toLong())
            val exp = if (safeL == 0L) 1 else ((safeL - 1L) / HomeNavigation.GRID_PER_PAGE.toLong() + 1L).toInt()
            val got = HomeNavigation.gridPageCount(ac)
            if (got != exp) {
                pageCountOk = false
                detail = "appCount=$ac exp=$exp got=$got"
                break
            }
        }
        checkEq("gridPageCount(Int.MAX_VALUE) == 119304648", 119_304_648, HomeNavigation.gridPageCount(Int.MAX_VALUE))
        check("gridPageCount matches 64-bit oracle across Int.MIN..Int.MAX boundaries", pageCountOk, detail)

        // 2. clamp, computeTargetDockScroll, scrollDockChevron at appCount = Int.MAX_VALUE
        val maxDockSt = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = Int.MAX_VALUE)
        val clampedMaxDock = HomeNavigation.clamp(maxDockSt, appCount = Int.MAX_VALUE, topCount = Int.MAX_VALUE, hasMedia = true)
        checkEq("clamp(DOCK, Int.MAX_VALUE) keeps Int.MAX_VALUE focusIndex", Int.MAX_VALUE, clampedMaxDock.focusIndex)
        checkEq("clamp(DOCK, Int.MAX_VALUE) computes exact gridPage", Int.MAX_VALUE / HomeNavigation.GRID_PER_PAGE, clampedMaxDock.gridPage)

        val clampedMaxGrid = HomeNavigation.clamp(
            HomeNavigation.NavState(mode = HomeMode.GRID, focusIndex = Int.MAX_VALUE),
            appCount = Int.MAX_VALUE
        )
        checkEq("clamp(GRID, Int.MAX_VALUE) clamps to Int.MAX_VALUE - 1", Int.MAX_VALUE - 1, clampedMaxGrid.focusIndex)

        var scrollExtremeOk = true
        for (vis in intArrayOf(Int.MIN_VALUE, -5, 0, 1, 9, Int.MAX_VALUE)) {
            for (fi in intArrayOf(Int.MIN_VALUE, 0, 1000, Int.MAX_VALUE)) {
                val sc = HomeNavigation.computeTargetDockScroll(fi, Int.MAX_VALUE, vis)
                if (!sc.isFinite() || sc < 0f) {
                    scrollExtremeOk = false
                    detail = "computeTargetDockScroll(fi=$fi, Int.MAX, vis=$vis) = $sc"
                    break
                }
            }
            if (!scrollExtremeOk) break
        }
        check("computeTargetDockScroll stays finite & non-negative at appCount=Int.MAX_VALUE", scrollExtremeOk, detail)

        var chevronExtremeOk = true
        for (sc in floatArrayOf(-Float.MAX_VALUE, -0.0f, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, Float.NaN, Float.MAX_VALUE)) {
            for (dir in intArrayOf(-1, 1)) {
                val res = HomeNavigation.scrollDockChevron(maxDockSt, dir, sc, appCount = Int.MAX_VALUE, maxVisible = 9)
                if (res.state.focusIndex < 0 || res.state.row != HomeNavigation.ROW_CONTENT) {
                    chevronExtremeOk = false
                    detail = "chevron(dir=$dir, sc=$sc) got=${res.state}"
                    break
                }
            }
            if (!chevronExtremeOk) break
        }
        check("scrollDockChevron stays valid at appCount=Int.MAX_VALUE across extreme/non-finite scrolls", chevronExtremeOk, detail)

        // 3. Dock wrap 64-bit modulo oracle: huge n > Int.MAX_VALUE/2 AND Int.MAX_VALUE + extreme dx
        val hugeHalfDock = HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = 1_000_000_000)
        val rHugeHalf = HomeNavigation.move(hugeHalfDock, dx = 1, dy = 0, appCount = 1_499_999_999)
        checkEq("Dock huge n=1.5B focus=1B dx=+1 -> 1_000_000_001 (no %n+n overflow)", 1_000_000_001, rHugeHalf.state.focusIndex)

        val rMaxWrapPos = HomeNavigation.move(maxDockSt, dx = 1, dy = 0, appCount = Int.MAX_VALUE)
        checkEq("Dock appCount=Int.MAX focus=Int.MAX dx=+1 wraps to 0", 0, rMaxWrapPos.state.focusIndex)
        val rMaxWrapNeg = HomeNavigation.move(HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = 0), dx = -1, dy = 0, appCount = Int.MAX_VALUE)
        checkEq("Dock appCount=Int.MAX focus=0 dx=-1 wraps to Int.MAX_VALUE", Int.MAX_VALUE, rMaxWrapNeg.state.focusIndex)

        val rSmallHugeDx = HomeNavigation.move(HomeNavigation.NavState(mode = HomeMode.DOCK, focusIndex = 2), dx = Int.MAX_VALUE, dy = 0, appCount = 5)
        checkEq("Dock focus=2 appCount=5 dx=Int.MAX_VALUE -> 3 (64-bit mod 6)", 3, rSmallHugeDx.state.focusIndex)

        // 4. Extreme dx / dy across ROW_TOP, ROW_MEDIA, DOCK, GRID checked against 64-bit Long oracle
        val extremeDeltas = intArrayOf(Int.MIN_VALUE, -1_000_000_000, -357_913_942, 357_913_942, 1_000_000_000, Int.MAX_VALUE)
        var extremeMoveOk = true
        for (d in extremeDeltas) {
            // ROW_TOP
            val topSt = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_TOP, topFocus = 3)
            val rTop = HomeNavigation.move(topSt, dx = d, dy = 0, appCount = 10, topCount = 7)
            val expTop = (3L + d.toLong()).coerceIn(0L, 6L).toInt()
            if (rTop.state.topFocus != expTop || rTop.focusChanged != (rTop.state != topSt)) {
                extremeMoveOk = false; detail = "ROW_TOP d=$d exp=$expTop got=$rTop"; break
            }

            // ROW_MEDIA
            val mediaSt = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_MEDIA, mediaFocus = 1)
            val rMed = HomeNavigation.move(mediaSt, dx = d, dy = 0, appCount = 10, hasMedia = true)
            val expMed = (1L + d.toLong()).coerceIn(0L, 2L).toInt()
            if (rMed.state.mediaFocus != expMed || rMed.focusChanged != (rMed.state != mediaSt)) {
                extremeMoveOk = false; detail = "ROW_MEDIA d=$d exp=$expMed got=$rMed"; break
            }

            // DOCK horizontal
            val dockSt = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 4)
            val rDock = HomeNavigation.move(dockSt, dx = d, dy = 0, appCount = 10)
            val nL = 11L
            val expDock = ((((4L + d.toLong()) % nL) + nL) % nL).toInt()
            if (rDock.state.focusIndex != expDock || rDock.focusChanged != (rDock.state != dockSt)) {
                extremeMoveOk = false; detail = "DOCK d=$d exp=$expDock got=$rDock"; break
            }

            // GRID horizontal
            val gridMid = HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_CONTENT, focusIndex = 7, gridPage = 0)
            val rGridX = HomeNavigation.move(gridMid, dx = d, dy = 0, appCount = 30)
            val expGridX = (7L + d.toLong()).coerceIn(0L, 29L).toInt()
            if (rGridX.state.focusIndex != expGridX || rGridX.state.gridPage != expGridX / 18) {
                extremeMoveOk = false; detail = "GRID dx=$d exp=$expGridX got=$rGridX"; break
            }

            // GRID vertical (no dy*6 wrap inversion!)
            val rGridY = HomeNavigation.move(gridMid, dx = 0, dy = d, appCount = 30)
            val expGridY = (7L + d.toLong() * 6L).coerceIn(0L, 29L).toInt()
            if (rGridY.state.focusIndex != expGridY || rGridY.state.gridPage != expGridY / 18) {
                extremeMoveOk = false; detail = "GRID dy=$d exp=$expGridY got=$rGridY"; break
            }
        }
        check("Extreme dx/dy across ROW_TOP/ROW_MEDIA/DOCK/GRID matches 64-bit Long oracle", extremeMoveOk, detail)

        // Corrupt huge gridPage & corrupt row in move()
        val corruptPageGrid = HomeNavigation.NavState(mode = HomeMode.GRID, row = 99, focusIndex = 7, gridPage = Int.MAX_VALUE)
        val rCorruptGrid = HomeNavigation.move(corruptPageGrid, dx = 1, dy = 0, appCount = 30)
        checkEq("move() normalizes corrupt row=99 & gridPage=Int.MAX_VALUE -> row=ROW_CONTENT", HomeNavigation.ROW_CONTENT, rCorruptGrid.state.row)
        checkEq("move() advances from clamped focusIndex 7 -> 8", 8, rCorruptGrid.state.focusIndex)
        checkEq("move() syncs gridPage -> 0", 0, rCorruptGrid.state.gridPage)
    }

    private fun testCorruptStateNormalizationChevronDiagonalMediaAndHomeMatrix() {
        // 1. scrollDockChevron in GRID is ALWAYS a strict no-op
        var gridChevronNoOp = true
        for (dir in intArrayOf(-1, 0, 1)) {
            for (fi in intArrayOf(0, 5, 17, 25)) {
                val gst = HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_CONTENT, focusIndex = fi, gridPage = fi / 18)
                val res = HomeNavigation.scrollDockChevron(gst, dir, currentDockScroll = 4.0f, appCount = 30, maxVisible = 9)
                if (res.state != gst || res.focusChanged || res.animateFocus) {
                    gridChevronNoOp = false
                }
            }
        }
        check("scrollDockChevron in HomeMode.GRID is strict no-op for all dir/focus", gridChevronNoOp)

        // 2. Corrupt NavState normalization across move / onBack / onHomePressed / scrollDockChevron
        val corruptRows = intArrayOf(-1, 99, HomeNavigation.ROW_MEDIA)
        val corruptFoci = intArrayOf(-5, 500)
        val corruptPages = intArrayOf(-2, 99)
        var corruptNormOk = true
        var detail = ""
        for (mode in HomeMode.entries) {
            for (row in corruptRows) {
                for (fi in corruptFoci) {
                    for (gp in corruptPages) {
                        for (amb in booleanArrayOf(false, true)) {
                            val st = HomeNavigation.NavState(
                                mode = mode,
                                openedGridFromDock = true,
                                row = row,
                                topFocus = -2,
                                focusIndex = fi,
                                gridPage = gp,
                                ambientActive = amb,
                                mediaFocus = 99
                            )
                            for (ac in intArrayOf(0, 5, 25)) {
                                for (hasMedia in booleanArrayOf(false, true)) {
                                    // move()
                                    val rm = HomeNavigation.move(st, dx = 1, dy = 0, appCount = ac, topCount = 4, hasMedia = hasMedia)
                                    val errM = checkStateInvariants(rm.state, ac, 4, hasMedia, maxVisible = 9)
                                    if (errM != null || rm.focusChanged != (rm.state != st)) {
                                        corruptNormOk = false; detail = "move corrupt st=$st ac=$ac media=$hasMedia res=$rm err=$errM"; break
                                    }
                                    // onHomePressed()
                                    val rh = HomeNavigation.onHomePressed(st, HomeMode.DOCK, appCount = ac, topCount = 4)
                                    val errH = checkStateInvariants(rh, ac, 4, hasMedia = false, maxVisible = 9)
                                    if (errH != null || rh.ambientActive || rh.row != HomeNavigation.ROW_CONTENT) {
                                        corruptNormOk = false; detail = "onHomePressed corrupt st=$st ac=$ac res=$rh err=$errH"; break
                                    }
                                    // onBack()
                                    val rb = HomeNavigation.onBack(st, appCount = ac, topCount = 4)
                                    val backAllowsMedia = amb && mode == HomeMode.DOCK && row == HomeNavigation.ROW_MEDIA
                                    val errB = checkStateInvariants(rb.state, ac, 4, hasMedia = backAllowsMedia, maxVisible = 9)
                                    if (errB != null) {
                                        corruptNormOk = false; detail = "onBack corrupt st=$st ac=$ac res=$rb err=$errB"; break
                                    }
                                }
                                if (!corruptNormOk) break
                                // scrollDockChevron() on corrupt DOCK state
                                if (mode == HomeMode.DOCK) {
                                    for (dir in intArrayOf(-1, 0, 1)) {
                                        val rc = HomeNavigation.scrollDockChevron(st, dir, currentDockScroll = 3.0f, appCount = ac, maxVisible = 9)
                                        val chevronAllowsMedia = (dir == 0 || ac + 1 <= 9) && row == HomeNavigation.ROW_MEDIA
                                        val errC = checkStateInvariants(rc.state, ac, TopAction.entries.size, hasMedia = chevronAllowsMedia, maxVisible = 9)
                                        if (errC != null) {
                                            corruptNormOk = false; detail = "chevron corrupt st=$st ac=$ac dir=$dir res=$rc err=$errC"; break
                                        }
                                    }
                                }
                                if (!corruptNormOk) break
                            }
                            if (!corruptNormOk) break
                        }
                        if (!corruptNormOk) break
                    }
                    if (!corruptNormOk) break
                }
                if (!corruptNormOk) break
            }
            if (!corruptNormOk) break
        }
        check("Corrupt NavState normalized cleanly across move/onBack/onHomePressed/scrollDockChevron", corruptNormOk, detail)

        // Valid ambientActive states keep focusChanged == false on onBack
        val validAmbMedia = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_MEDIA, focusIndex = 2, mediaFocus = 2, ambientActive = true)
        val backValidAmbMedia = HomeNavigation.onBack(validAmbMedia, appCount = 10, topCount = 7)
        checkEq("onBack valid ambientActive+ROW_MEDIA wakes without focusChanged", false, backValidAmbMedia.focusChanged)
        checkEq("onBack valid ambientActive+ROW_MEDIA preserves ROW_MEDIA", HomeNavigation.ROW_MEDIA, backValidAmbMedia.state.row)
        checkEq("onBack valid ambientActive+ROW_MEDIA clears ambientActive", false, backValidAmbMedia.state.ambientActive)

        val corruptGridAmbMedia = HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_MEDIA, focusIndex = 50, ambientActive = true)
        val backCorruptGridAmb = HomeNavigation.onBack(corruptGridAmbMedia, appCount = 5, topCount = 7)
        checkEq("onBack corrupt GRID+ROW_MEDIA+ambient clamps row -> ROW_CONTENT", HomeNavigation.ROW_CONTENT, backCorruptGridAmb.state.row)
        checkEq("onBack corrupt GRID+ROW_MEDIA+ambient clamps focus -> 4", 4, backCorruptGridAmb.state.focusIndex)

        // 3. Diagonal (dx != 0, dy != 0) vertical-first consistency across GRID (top/mid/bottom), DOCK, ROW_TOP, ROW_MEDIA
        val diagStates = listOf(
            HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_CONTENT, focusIndex = 2, gridPage = 0),
            HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_CONTENT, focusIndex = 8, gridPage = 0),
            HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_CONTENT, focusIndex = 26, gridPage = 1),
            HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, focusIndex = 3),
            HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_TOP, topFocus = 2),
            HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_MEDIA, mediaFocus = 1)
        )
        var diagConsistent = true
        for (st in diagStates) {
            for (dx in intArrayOf(-1, 1)) {
                for (dy in intArrayOf(-1, 1)) {
                    val diag = HomeNavigation.move(st, dx = dx, dy = dy, appCount = 30, topCount = 7, hasMedia = true)
                    val vert = HomeNavigation.move(st, dx = 0, dy = dy, appCount = 30, topCount = 7, hasMedia = true)
                    if (diag != vert) {
                        diagConsistent = false
                        detail = "diagonal ($dx,$dy) on $st diverged from vertical (0,$dy): diag=$diag vert=$vert"
                        break
                    }
                }
                if (!diagConsistent) break
            }
            if (!diagConsistent) break
        }
        check("Diagonal (dx,dy) uniformly obeys vertical-first precedence across grid/dock/bars", diagConsistent, detail)

        // 4. mediaFocus preservation when !mediaAllowed vs reset when entering ROW_MEDIA
        val topKeepMedia = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_TOP, mediaFocus = HomeNavigation.MEDIA_BTN_NEXT)
        checkEq(
            "ROW_TOP DOWN with hasMedia=false preserves mediaFocus",
            HomeNavigation.MEDIA_BTN_NEXT,
            HomeNavigation.move(topKeepMedia, dx = 0, dy = 1, appCount = 8, hasMedia = false).state.mediaFocus
        )
        checkEq(
            "ROW_TOP DOWN with hasMedia=true resets mediaFocus to PLAY_PAUSE",
            HomeNavigation.MEDIA_BTN_PLAY_PAUSE,
            HomeNavigation.move(topKeepMedia, dx = 0, dy = 1, appCount = 8, hasMedia = true).state.mediaFocus
        )
        val dockKeepMedia = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, mediaFocus = HomeNavigation.MEDIA_BTN_OPEN)
        checkEq(
            "DOCK UP with hasMedia=false preserves mediaFocus",
            HomeNavigation.MEDIA_BTN_OPEN,
            HomeNavigation.move(dockKeepMedia, dx = 0, dy = -1, appCount = 8, hasMedia = false).state.mediaFocus
        )
        checkEq(
            "DOCK UP with hasMedia=true resets mediaFocus to PLAY_PAUSE",
            HomeNavigation.MEDIA_BTN_PLAY_PAUSE,
            HomeNavigation.move(dockKeepMedia, dx = 0, dy = -1, appCount = 8, hasMedia = true).state.mediaFocus
        )

        // 5. Exhaustive 48-state onHomePressed idempotency matrix (mode x openedGridFromDock x row x ambientActive x persistedMode)
        var home48Ok = true
        var count48 = 0
        for (mode in HomeMode.entries) {
            for (opened in booleanArrayOf(false, true)) {
                for (row in intArrayOf(HomeNavigation.ROW_TOP, HomeNavigation.ROW_CONTENT, HomeNavigation.ROW_MEDIA)) {
                    for (amb in booleanArrayOf(false, true)) {
                        for (persisted in HomeMode.entries) {
                            count48++
                            val st = HomeNavigation.NavState(
                                mode = mode,
                                openedGridFromDock = opened,
                                row = row,
                                topFocus = 3,
                                focusIndex = 5,
                                gridPage = 0,
                                ambientActive = amb,
                                mediaFocus = 2
                            )
                            val once = HomeNavigation.onHomePressed(st, persisted, appCount = 12, topCount = 7)
                            val twice = HomeNavigation.onHomePressed(once, persisted, appCount = 12, topCount = 7)
                            val inv = checkStateInvariants(once, 12, 7, hasMedia = false, maxVisible = 9)
                            if (twice != once || once.ambientActive || once.row != HomeNavigation.ROW_CONTENT || once.openedGridFromDock || inv != null) {
                                home48Ok = false
                                detail = "48-state HOME failed st=$st persisted=$persisted once=$once twice=$twice inv=$inv"
                                break
                            }
                        }
                        if (!home48Ok) break
                    }
                    if (!home48Ok) break
                }
                if (!home48Ok) break
            }
            if (!home48Ok) break
        }
        checkEq("48-state onHomePressed matrix covered exactly 48 states", 48, count48)
        check("Exhaustive 48-state onHomePressed is strictly idempotent & invariant-clean", home48Ok, detail)
    }

    private fun testWave42B1NavigationAndModelSpecs() {
        // [BUG-077] HomeNavigation.move(GRID, dy < -1) honors dy magnitude from page > 0 top row
        val page1Top = HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_CONTENT, focusIndex = 18, gridPage = 1)
        val jump2 = HomeNavigation.move(page1Top, dx = 0, dy = -2, appCount = 30)
        checkEq("[BUG-077] GRID focus=18 dy=-2 jumps 2 rows -> focusIndex=6", 6, jump2.state.focusIndex)
        checkEq("[BUG-077] GRID focus=18 dy=-2 updates gridPage=0", 0, jump2.state.gridPage)
        val page0Top = HomeNavigation.NavState(mode = HomeMode.GRID, row = HomeNavigation.ROW_CONTENT, focusIndex = 0, gridPage = 0)
        checkEq("[BUG-077] GRID focus=0 dy=-2 moves to ROW_TOP", HomeNavigation.ROW_TOP, HomeNavigation.move(page0Top, dx = 0, dy = -2, appCount = 30).state.row)

        // [BUG-077] scrollDockChevron accepts optional topCount & clamps topFocus
        val chev6 = HomeNavigation::class.java.declaredMethods.firstOrNull { it.name == "scrollDockChevron" && it.parameterCount == 6 }
        check("[BUG-077] scrollDockChevron accepts 6th topCount parameter", chev6 != null)
        if (chev6 != null) {
            val stTop = HomeNavigation.NavState(mode = HomeMode.DOCK, row = HomeNavigation.ROW_CONTENT, topFocus = 6, focusIndex = 2)
            val res = chev6.invoke(HomeNavigation, stTop, 1, 2.0f, 14, 9, 2) as HomeNavigation.MoveResult
            checkEq("[BUG-077] scrollDockChevron clamps topFocus to topCount-1", 1, res.state.topFocus)
        }

        // [BUG-077] NowPlayingState does not duplicate appLabel when title & artist are blank
        val npBlank = NowPlayingState("com.spotify.tv", "Spotify", "", "", true)
        checkEq("[BUG-077] NowPlayingState blank title/artist displayTitle == Spotify", "Spotify", npBlank.displayTitle)
        checkEq("[BUG-077] NowPlayingState blank title/artist displaySubtitle == empty (no duplicate)", "", npBlank.displaySubtitle)
        val npWithTitle = NowPlayingState("com.spotify.tv", "Spotify", "Track 1", "", true)
        checkEq("[BUG-077] NowPlayingState title-only keeps appLabel in subtitle", "Spotify", npWithTitle.displaySubtitle)

        // [ARCH-006] Dead QuickControlState fields (nightActive, wifiSsid) removed
        val qcFields = QuickControlState::class.java.declaredFields.map { it.name }.toSet()
        check("[ARCH-006] QuickControlState removes dead nightActive field", "nightActive" !in qcFields, "fields=$qcFields")
        check("[ARCH-006] QuickControlState removes dead wifiSsid field", "wifiSsid" !in qcFields, "fields=$qcFields")
    }
}
