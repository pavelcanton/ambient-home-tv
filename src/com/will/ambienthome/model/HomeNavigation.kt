package com.will.ambienthome.model

import kotlin.math.ceil
import kotlin.math.floor

/**
 * Чистая (без Android View/Canvas) конечная машина навигации главного экрана Ambient Home 3.0.0.
 * Покрывает DPAD (H4a), BACK из топ-бара/медиа (H4b), HOME из временной Сетки / Ambient / Топ-бара (H4c),
 * air-mouse стрелки дока (H4d), динамический топ-бар и пилюлю «Сейчас играет» (ROW_MEDIA).
 */
object HomeNavigation {

    const val ROW_TOP = 0
    const val ROW_CONTENT = 1
    const val ROW_MEDIA = 2

    const val MEDIA_BTN_OPEN = 0
    const val MEDIA_BTN_PLAY_PAUSE = 1
    const val MEDIA_BTN_NEXT = 2
    const val MEDIA_BTN_COUNT = 3

    const val GRID_COLS = 6
    const val GRID_ROWS = 3
    const val GRID_PER_PAGE = GRID_COLS * GRID_ROWS

    data class NavState(
        val mode: HomeMode = HomeMode.DOCK,
        val openedGridFromDock: Boolean = false,
        val row: Int = ROW_CONTENT,
        val topFocus: Int = 0,
        val focusIndex: Int = 0,
        val gridPage: Int = 0,
        val ambientActive: Boolean = false,
        val mediaFocus: Int = MEDIA_BTN_PLAY_PAUSE
    )

    data class MoveResult(
        val state: NavState,
        val focusChanged: Boolean,
        val animateFocus: Boolean
    )

    data class BackResult(
        val state: NavState,
        val persistDockMode: Boolean,
        val focusChanged: Boolean
    )

    fun clamp(
        state: NavState,
        appCount: Int,
        topCount: Int = TopAction.entries.size,
        hasMedia: Boolean = false
    ): NavState {
        val safeCount = appCount.coerceAtLeast(0)
        val maxIdx = if (state.mode == HomeMode.DOCK) {
            (dockTotalLong(safeCount) - 1L).toInt()
        } else {
            safeCount - 1
        }
        val clampedFocus = if (maxIdx < 0) 0 else state.focusIndex.coerceIn(0, maxIdx)
        val clampedPage = if (safeCount == 0) {
            0
        } else {
            (clampedFocus / GRID_PER_PAGE).coerceIn(0, gridPageCount(safeCount) - 1)
        }
        val maxTop = topCount.coerceAtLeast(1) - 1
        val clampedTop = state.topFocus.coerceIn(0, maxTop)
        val validRow = if (state.row == ROW_TOP || state.row == ROW_CONTENT || state.row == ROW_MEDIA) {
            state.row
        } else {
            ROW_CONTENT
        }
        val clampedRow = if (validRow == ROW_MEDIA && (!hasMedia || state.mode != HomeMode.DOCK)) {
            ROW_CONTENT
        } else {
            validRow
        }
        val clampedMedia = state.mediaFocus.coerceIn(0, MEDIA_BTN_COUNT - 1)
        val clampedOpenedGrid = if (state.mode == HomeMode.DOCK) false else state.openedGridFromDock
        return state.copy(
            openedGridFromDock = clampedOpenedGrid,
            row = clampedRow,
            focusIndex = clampedFocus,
            gridPage = clampedPage,
            topFocus = clampedTop,
            mediaFocus = clampedMedia
        )
    }

    fun computeTargetDockScroll(focusIndex: Int, appCount: Int, maxVisible: Int): Float {
        val safeVis = maxVisible.coerceAtLeast(1)
        val nL = dockTotalLong(appCount)
        if (nL <= safeVis.toLong()) return ((nL - 1L).toDouble() / 2.0).toFloat()
        val halfSpan = (safeVis.toDouble() - 1.0) / 2.0
        val maxScroll = (nL - 1L).toDouble() - halfSpan
        return focusIndex.toDouble().coerceIn(halfSpan, maxScroll).toFloat()
    }

    fun move(
        state: NavState,
        dx: Int,
        dy: Int,
        appCount: Int,
        topCount: Int = TopAction.entries.size,
        hasMedia: Boolean = false
    ): MoveResult {
        val safeCount = appCount.coerceAtLeast(0)
        val safeTop = topCount.coerceAtLeast(1)
        val mediaAllowed = hasMedia && state.mode == HomeMode.DOCK
        val raw = when (state.row) {
            ROW_MEDIA -> moveInMediaBar(state, dx, dy, mediaAllowed)
            ROW_TOP -> moveInTopBar(state, dx, dy, safeTop, mediaAllowed)
            else -> {
                val contentState = if (state.row == ROW_CONTENT) state else state.copy(row = ROW_CONTENT)
                if (contentState.mode == HomeMode.DOCK) {
                    moveInDock(contentState, dx, dy, safeCount, mediaAllowed)
                } else {
                    moveInGrid(contentState, dx, dy, safeCount)
                }
            }
        }
        val finalState = clamp(raw.state, safeCount, safeTop, hasMedia)
        val focusChanged = finalState != state
        return MoveResult(
            state = finalState,
            focusChanged = focusChanged,
            animateFocus = if (focusChanged) raw.animateFocus else false
        )
    }

    fun onBack(state: NavState, appCount: Int, topCount: Int = TopAction.entries.size): BackResult {
        if (state.ambientActive) {
            val wakeBase = state.copy(ambientActive = false)
            val next = clamp(
                wakeBase,
                appCount,
                topCount,
                hasMedia = (state.row == ROW_MEDIA && state.mode == HomeMode.DOCK)
            )
            return BackResult(
                state = next,
                persistDockMode = false,
                focusChanged = next != wakeBase
            )
        }
        if (state.row == ROW_TOP || state.row == ROW_MEDIA) {
            val next = clamp(state.copy(row = ROW_CONTENT), appCount, topCount)
            return BackResult(
                state = next,
                persistDockMode = false,
                focusChanged = true
            )
        }
        if (state.mode == HomeMode.GRID) {
            val persist = !state.openedGridFromDock
            val next = clamp(
                state.copy(mode = HomeMode.DOCK, openedGridFromDock = false, row = ROW_CONTENT),
                appCount,
                topCount
            )
            return BackResult(state = next, persistDockMode = persist, focusChanged = true)
        }
        val next = clamp(state, appCount, topCount)
        return BackResult(state = next, persistDockMode = false, focusChanged = next != state)
    }

    fun onHomePressed(
        state: NavState,
        persistedMode: HomeMode,
        appCount: Int,
        topCount: Int = TopAction.entries.size
    ): NavState {
        var next = state.copy(ambientActive = false)
        if (next.row == ROW_TOP || next.row == ROW_MEDIA) {
            next = next.copy(row = ROW_CONTENT)
        }
        if (next.mode == HomeMode.GRID && next.openedGridFromDock) {
            next = next.copy(mode = persistedMode, openedGridFromDock = false, row = ROW_CONTENT)
        }
        return clamp(next, appCount, topCount)
    }

    fun scrollDockChevron(
        state: NavState,
        dir: Int,
        currentDockScroll: Float,
        appCount: Int,
        maxVisible: Int
    ): MoveResult {
        if (state.mode != HomeMode.DOCK) {
            return MoveResult(state, focusChanged = false, animateFocus = false)
        }
        val safeVis = maxVisible.coerceAtLeast(1)
        val safeCount = appCount.coerceAtLeast(0)
        val nL = dockTotalLong(safeCount)
        if (dir == 0 || nL <= safeVis.toLong()) {
            val clamped = clamp(state, safeCount, hasMedia = (state.row == ROW_MEDIA))
            val changed = clamped != state
            return MoveResult(clamped, focusChanged = changed, animateFocus = false)
        }
        val baseFocus = state.focusIndex.toLong().coerceIn(0L, nL - 1L)
        val safeScroll = if (currentDockScroll.isFinite()) {
            currentDockScroll
        } else {
            computeTargetDockScroll(baseFocus.toInt(), safeCount, safeVis)
        }
        val scrollD = safeScroll.toDouble().coerceIn(-1.0, nL.toDouble())
        val targetIdx = if (dir > 0) {
            val pastClamp = floor(scrollD + 0.001).toLong() + 1L
            maxOf(baseFocus + 1L, pastClamp).coerceIn(0L, nL - 1L).toInt()
        } else {
            val pastClamp = ceil(scrollD - 0.001).toLong() - 1L
            minOf(baseFocus - 1L, pastClamp).coerceIn(0L, nL - 1L).toInt()
        }
        val next = clamp(state.copy(row = ROW_CONTENT, focusIndex = targetIdx), safeCount)
        val changed = next != state
        return MoveResult(next, focusChanged = changed, animateFocus = changed)
    }

    fun gridPageCount(appCount: Int): Int {
        val safe = appCount.coerceAtLeast(0)
        return if (safe == 0) 1 else (safe - 1) / GRID_PER_PAGE + 1
    }

    private fun dockTotalLong(appCount: Int): Long = appCount.coerceAtLeast(0).toLong() + 1L

    private fun moveInTopBar(
        state: NavState,
        dx: Int,
        dy: Int,
        topCount: Int,
        mediaAllowed: Boolean
    ): MoveResult {
        if (dy != 0) {
            if (dy > 0) {
                val targetRow = if (mediaAllowed) ROW_MEDIA else ROW_CONTENT
                val nextState = if (targetRow == ROW_MEDIA) {
                    state.copy(row = ROW_MEDIA, mediaFocus = MEDIA_BTN_PLAY_PAUSE)
                } else {
                    state.copy(row = ROW_CONTENT)
                }
                return MoveResult(
                    nextState,
                    focusChanged = true,
                    animateFocus = targetRow == ROW_CONTENT
                )
            }
            return MoveResult(state, focusChanged = false, animateFocus = false)
        }
        if (dx != 0) {
            val maxTop = topCount - 1
            val base = state.topFocus.coerceIn(0, maxTop).toLong()
            val nextTop = (base + dx.toLong()).coerceIn(0L, maxTop.toLong()).toInt()
            val changed = nextTop != state.topFocus
            return MoveResult(state.copy(topFocus = nextTop), focusChanged = changed, animateFocus = false)
        }
        return MoveResult(state, focusChanged = false, animateFocus = false)
    }

    private fun moveInMediaBar(state: NavState, dx: Int, dy: Int, mediaAllowed: Boolean): MoveResult {
        if (!mediaAllowed) {
            return MoveResult(state.copy(row = ROW_CONTENT), focusChanged = true, animateFocus = true)
        }
        if (dy < 0) {
            return MoveResult(state.copy(row = ROW_TOP), focusChanged = true, animateFocus = false)
        }
        if (dy > 0) {
            return MoveResult(state.copy(row = ROW_CONTENT), focusChanged = true, animateFocus = true)
        }
        if (dx != 0) {
            val base = state.mediaFocus.coerceIn(0, MEDIA_BTN_COUNT - 1).toLong()
            val next = (base + dx.toLong()).coerceIn(0L, (MEDIA_BTN_COUNT - 1).toLong()).toInt()
            val changed = next != state.mediaFocus
            return MoveResult(state.copy(mediaFocus = next), focusChanged = changed, animateFocus = false)
        }
        return MoveResult(state, focusChanged = false, animateFocus = false)
    }

    private fun moveInDock(
        state: NavState,
        dx: Int,
        dy: Int,
        appCount: Int,
        mediaAllowed: Boolean
    ): MoveResult {
        if (dy != 0) {
            if (dy < 0) {
                val targetRow = if (mediaAllowed) ROW_MEDIA else ROW_TOP
                val nextState = if (targetRow == ROW_MEDIA) {
                    state.copy(row = ROW_MEDIA, mediaFocus = MEDIA_BTN_PLAY_PAUSE)
                } else {
                    state.copy(row = ROW_TOP)
                }
                return MoveResult(
                    nextState,
                    focusChanged = true,
                    animateFocus = false
                )
            }
            return MoveResult(state, focusChanged = false, animateFocus = false)
        }
        if (dx != 0) {
            val nL = dockTotalLong(appCount)
            if (nL <= 1L) return MoveResult(state, focusChanged = false, animateFocus = false)
            val baseFocus = state.focusIndex.toLong().coerceIn(0L, nL - 1L)
            val nextIdx = ((((baseFocus + dx.toLong()) % nL) + nL) % nL).toInt()
            val changed = nextIdx != state.focusIndex
            return MoveResult(state.copy(focusIndex = nextIdx), focusChanged = changed, animateFocus = changed)
        }
        return MoveResult(state, focusChanged = false, animateFocus = false)
    }

    private fun moveInGrid(state: NavState, dx: Int, dy: Int, appCount: Int): MoveResult {
        if (appCount <= 0) {
            return if (dy < 0) {
                MoveResult(state.copy(row = ROW_TOP), focusChanged = true, animateFocus = false)
            } else {
                MoveResult(state, focusChanged = false, animateFocus = false)
            }
        }
        val maxIdx = appCount - 1
        val safeFocus = state.focusIndex.coerceIn(0, maxIdx)
        val safePage = safeFocus / GRID_PER_PAGE
        val local = safeFocus - safePage * GRID_PER_PAGE
        if (dy != 0) {
            if (dy < 0 && local / GRID_COLS == 0) {
                return moveUpFromGridTopRow(state, safePage, local % GRID_COLS, appCount)
            }
            if (dy > 0 && safeFocus / GRID_COLS >= maxIdx / GRID_COLS) {
                return MoveResult(state, focusChanged = false, animateFocus = false)
            }
            val stepL = dy.toLong() * GRID_COLS.toLong()
            val next = (safeFocus.toLong() + stepL).coerceIn(0L, maxIdx.toLong()).toInt()
            val changed = next != safeFocus
            return MoveResult(
                state = state.copy(focusIndex = next, gridPage = next / GRID_PER_PAGE),
                focusChanged = changed,
                animateFocus = changed
            )
        }
        if (dx != 0) {
            val next = (safeFocus.toLong() + dx.toLong()).coerceIn(0L, maxIdx.toLong()).toInt()
            val changed = next != safeFocus
            return MoveResult(
                state = state.copy(focusIndex = next, gridPage = next / GRID_PER_PAGE),
                focusChanged = changed,
                animateFocus = changed
            )
        }
        return MoveResult(state, focusChanged = false, animateFocus = false)
    }

    private fun moveUpFromGridTopRow(state: NavState, safePage: Int, col: Int, appCount: Int): MoveResult {
        if (safePage <= 0) {
            return MoveResult(state.copy(row = ROW_TOP), focusChanged = true, animateFocus = false)
        }
        val prevPageL = safePage.toLong() - 1L
        val prevIdxL = prevPageL * GRID_PER_PAGE.toLong() + (GRID_ROWS - 1).toLong() * GRID_COLS.toLong() + col.toLong()
        val prevIdx = prevIdxL.coerceIn(0L, (appCount - 1).coerceAtLeast(0).toLong()).toInt()
        return MoveResult(
            state = state.copy(gridPage = prevIdx / GRID_PER_PAGE, focusIndex = prevIdx),
            focusChanged = true,
            animateFocus = true
        )
    }
}
