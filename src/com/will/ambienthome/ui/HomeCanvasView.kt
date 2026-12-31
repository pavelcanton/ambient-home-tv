package com.will.ambienthome.ui

import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.AppOrdering
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.HomeNavigation
import com.will.ambienthome.model.NowPlayingState
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.TopAction
import com.will.ambienthome.model.WeatherSnapshot
import kotlin.math.abs

/**
 * Compact View controller for Ambient Home 3.2.2 (60fps zero-alloc on Mali-450).
 * Navigation delegated to HomeNavigation; rendering to HomeRenderer + TopBarRenderer + HomeWidgetsRenderer;
 * physics curves & safe-area geometry sourced from UiDesignSpec.
 */
class HomeCanvasView(
    context: Context, private val host: Host, initialMode: HomeMode,
    initialShowClock: Boolean, initialDockPinnedOnly: Boolean = false
) : View(context) {

    enum class HomeEvent {
        PERSIST_DOCK_MODE, USER_ACTIVITY, CANCEL_COUNTDOWN, SNOOZE_SLEEP,
        PREV_WALLPAPER, NEXT_WALLPAPER, MEDIA_PREV, MEDIA_PLAY_PAUSE, MEDIA_NEXT,
        TOGGLE_NIGHT, AMBIENT_NOW, OPEN_SETTINGS
    }

    interface Host {
        fun onLaunch(entry: AppEntry); fun onOpenAppMenu(entry: AppEntry)
        fun onTopAction(action: TopAction); fun onMediaAction(button: Int)
        fun onHomeEvent(event: HomeEvent); fun onRequestWallpaperBake(width: Int, height: Int)
        fun onAmbientClockUpdate(active: Boolean, time: String, date: String, tickCount: Int)
        fun onShiftAppOrder(packageName: String, delta: Int): Boolean = false
        fun onAmbientAudioBlackoutShortcut(preset: Int): Boolean = false
    }

    private val renderer = HomeRenderer(); private val renderFrame = HomeRenderFrame(); private val clockFormatter = HomeClockFormatter()
    private var apps: List<AppEntry> = emptyList(); private var dockApps: List<AppEntry> = emptyList(); private var pinnedSet: Set<String> = emptySet()
    private var dockPinnedOnly: Boolean = initialDockPinnedOnly; private var topFocusUserPicked: Boolean = false
    private var status: SystemStatus = SystemStatus(); private var nav = HomeNavigation.NavState(mode = initialMode)
    private var nightActive: Boolean = false; private var btConnected: Boolean = false
    private var weather: WeatherSnapshot? = null; private var sleepTimer: SleepTimerState = SleepTimerState()
    private var nowPlaying: NowPlayingState? = null; private var countdownBanner: String = ""; private var visibleTopCount: Int = 4

    private var dockScroll: Float = 0f; private var targetDockScroll: Float = 0f; private var lastFrameMs: Long = 0L
    private var focusScale: Float = UiDesignSpec.FOCUS_SCALE_MAX; private var focusAnimStartMs: Long = 0L; private var focusAnimating: Boolean = false
    private var prevFocusIndex: Int = -1; private var prevFocusScale: Float = 1f
    private var prevFocusStartScale: Float = 1f; private var prevFocusAnimStartMs: Long = 0L
    private var chromeAlpha: Int = 255; private var chromeAnimStartMs: Long = 0L
    private var pressScale: Float = 1f; private var ambientBlackout: Boolean = false; private var audioBlackout: Boolean = false
    var blackoutBrightnessPreset: Int = AmbientClockRenderer.BLACKOUT_BRIGHTNESS_DIM
    private var reorderingPkg: String? = null
    private var reorderIdxCached: Int = -1; private var reorderCanLeftCached: Boolean = false; private var reorderCanRightCached: Boolean = false
    val isReordering: Boolean get() = reorderingPkg != null
    @Volatile private var animEnabled: Boolean = true
    internal var uptimeClockMs: () -> Long = { SystemClock.uptimeMillis() }

    private var minuteTickCount: Int = 0; private var cachedTime: String = ""; private var cachedDate: String = ""
    private var showClockEnabled: Boolean = initialShowClock; private var showHintUntilMs: Long = SystemClock.uptimeMillis() + 14_000L
    private val hideHintTask = Runnable { if (!nav.ambientActive && nav.mode == HomeMode.DOCK) invalidate() }
    private val animScaleObserver = AnimScaleObserver(
        readScale = { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) },
        onScaleChanged = { animEnabled = it }
    )
    private var lastBakedW: Int = 0; private var lastBakedH: Int = 0
    private var centerLongPressed: Boolean = false; private var suppressNextCenterKeyUp: Boolean = false; private var suppressNextTouchUp: Boolean = false

    init {
        isFocusable = true; isFocusableInTouchMode = true; updateClockText()
        visibleTopCount = renderer.syncTopMeta(status, weather, btConnected, sleepTimer); anchorTopFocusIfDefault()
    }

    // ------------------------------------------------------------ Public narrow API (7 methods)

    fun setApps(visibleApps: List<AppEntry>, pinned: Set<String>, preservePackage: String? = null, dockPinnedOnly: Boolean = this.dockPinnedOnly) {
        val prevPkg = preservePackage ?: currentFocusedApp()?.packageName
        val oldDockSize = if (apps.isNotEmpty()) activeDockApps().size else -1
        apps = visibleApps; pinnedSet = pinned; this.dockPinnedOnly = dockPinnedOnly
        recomputeDockApps()
        nav = preserveFocusOnList(nav, activeApps(), prevPkg, visibleTopCount, hasMediaNow(), oldDockSize = oldDockSize)
        syncReorderBounds()
        renderer.syncApps(apps, pinnedSet, currentViewWidth(), activeDockApps())
        updateTargetDockScroll(snap = true)
        if (!nav.ambientActive) invalidate()
    }

    fun setSystemStatus(newStatus: SystemStatus) {
        val visualChanged = status.visualKey() != newStatus.visualKey(); status = newStatus
        if (visualChanged) { syncTopActionsAndClamp { renderer.syncTopMeta(status, weather, btConnected, sleepTimer) }; if (!nav.ambientActive) invalidate() }
    }

    fun setWidgetsState(
        nightActive: Boolean, btConnected: Boolean, weather: WeatherSnapshot?,
        sleepTimer: SleepTimerState, nowPlaying: NowPlayingState?, countdownBanner: String
    ) {
        val changed = hasWidgetsVisualChange(
            this.nightActive, nightActive, this.btConnected, btConnected, this.weather, weather,
            this.sleepTimer, sleepTimer, this.nowPlaying, nowPlaying, this.countdownBanner, countdownBanner
        )
        this.nightActive = nightActive; this.btConnected = btConnected; this.weather = weather
        this.sleepTimer = sleepTimer; this.nowPlaying = nowPlaying; this.countdownBanner = countdownBanner
        if (!changed) return
        syncTopActionsAndClamp { renderer.syncTopMeta(status, weather, btConnected, sleepTimer) }
        if (nav.ambientActive) syncAmbientClock() else invalidate()
    }

    fun applyAppearance(
        mode: HomeMode, showClock: Boolean, forceMode: Boolean = false,
        resetTopFocus: Boolean = false, dockPinnedOnly: Boolean = this.dockPinnedOnly
    ) {
        val clockChanged = showClockEnabled != showClock; showClockEnabled = showClock
        val pinnedModeChanged = this.dockPinnedOnly != dockPinnedOnly
        if (pinnedModeChanged) {
            val prevPkg = currentFocusedApp()?.packageName; val oldDockSize = if (apps.isNotEmpty()) activeDockApps().size else -1
            this.dockPinnedOnly = dockPinnedOnly; recomputeDockApps()
            nav = preserveFocusOnList(nav, activeApps(), prevPkg, visibleTopCount, hasMediaNow(), oldDockSize = oldDockSize)
            syncReorderBounds(); renderer.syncApps(apps, pinnedSet, currentViewWidth(), activeDockApps()); updateTargetDockScroll(snap = true)
        }
        val modeUpdated = forceMode && (nav.mode != mode || nav.openedGridFromDock)
        if (modeUpdated) switchMode(mode, fromDockButton = false)
        val topReset = resetTopFocus && (nav.row == HomeNavigation.ROW_TOP || nav.row == HomeNavigation.ROW_MEDIA)
        if (topReset) { nav = nav.copy(row = HomeNavigation.ROW_CONTENT); triggerFocusAnim() }
        if (resetTopFocus) { topFocusUserPicked = false; anchorTopFocusIfDefault() }
        if (clockChanged && nav.ambientActive) syncAmbientClock()
        if (topReset || ((clockChanged || pinnedModeChanged) && !nav.ambientActive && !modeUpdated)) invalidate()
    }

    fun onHomePressed(persistedMode: HomeMode) {
        val hadReorder = clearReorderMode(redraw = false); val wasAmbient = nav.ambientActive; val prev = nav
        val prevPkg = currentFocusedApp()?.packageName
        var next = HomeNavigation.onHomePressed(nav, persistedMode, activeApps().size, visibleTopCount)
        if (next.mode != prev.mode) next = preserveFocusOnList(next, activeApps(next.mode), prevPkg, visibleTopCount, hasMediaNow(next.mode), fallbackZero = true)
        nav = next
        if (wasAmbient) { reconcileAmbientWake(); syncAmbientClock() }
        if (nav != prev || wasAmbient || hadReorder) {
            updateTargetDockScroll(snap = nav.mode != prev.mode)
            if (nav.row == HomeNavigation.ROW_CONTENT) triggerFocusAnim()
            invalidate()
        }
    }

    fun updateClockText() {
        val changed = clockFormatter.updateNow(); cachedTime = clockFormatter.timeText; cachedDate = clockFormatter.dateText
        if (!changed) return
        minuteTickCount++
        if (nav.ambientActive) syncAmbientClock() else if (showClockEnabled) invalidate()
    }

    @JvmOverloads
    fun setAmbientMode(enabled: Boolean, forceSync: Boolean = false, blackout: Boolean = false, audioBlackout: Boolean = false) {
        val changed = nav.ambientActive != enabled
        val nextBlackout = enabled && blackout
        val nextAudio = nextBlackout && audioBlackout
        val blackoutChanged = ambientBlackout != nextBlackout || this.audioBlackout != nextAudio
        if (!changed && !blackoutChanged && !forceSync) return
        ambientBlackout = nextBlackout; this.audioBlackout = nextAudio
        if (changed) {
            nav = nav.copy(ambientActive = enabled)
            if (enabled) {
                clearReorderMode(redraw = false); dockScroll = targetDockScroll
                focusAnimating = false; focusScale = UiDesignSpec.FOCUS_SCALE_MAX
                prevFocusIndex = -1; prevFocusScale = 1f; pressScale = 1f; lastFrameMs = 0L
                centerLongPressed = false; suppressNextCenterKeyUp = true; suppressNextTouchUp = true
                renderer.release(panelsOnly = true, keepDock = true)
            } else reconcileAmbientWake()
        }
        syncAmbientClock()
        if (changed) invalidate()
    }

    private fun reconcileAmbientWake(suppressCenterUp: Boolean = false) {
        ambientBlackout = false; audioBlackout = false
        centerLongPressed = false; suppressNextTouchUp = false; pressScale = 1f
        suppressNextCenterKeyUp = suppressCenterUp
        if (animEnabled) { chromeAlpha = 0; chromeAnimStartMs = uptimeClockMs() } else chromeAlpha = 255
    }

    private fun reorderBoundsFor(list: List<AppEntry>, pkg: String): Pair<Int, AppOrdering.MoveBounds>? {
        val idx = list.indexOfFirst { it.packageName == pkg }; if (idx < 0) return null
        return idx to AppOrdering.computeMoveBounds(idx, list.size, list.count { it.packageName in pinnedSet }, pkg in pinnedSet)
    }

    fun startReorderMode(packageName: String = currentFocusedApp()?.packageName.orEmpty()): Boolean {
        if (nav.ambientActive || packageName.isBlank()) return false
        val (idx, bounds) = reorderBoundsFor(activeApps(), packageName) ?: return false
        if (!bounds.canMoveLeft && !bounds.canMoveRight) return false
        reorderingPkg = packageName
        nav = nav.copy(row = HomeNavigation.ROW_CONTENT, focusIndex = idx, gridPage = if (nav.mode == HomeMode.GRID) idx / HomeNavigation.GRID_PER_PAGE else nav.gridPage)
        syncReorderBounds(); updateTargetDockScroll(snap = false); triggerFocusAnim(); invalidate(); return true
    }

    @JvmOverloads
    fun clearReorderMode(redraw: Boolean = true): Boolean {
        if (reorderingPkg == null) return false
        reorderingPkg = null; reorderIdxCached = -1; reorderCanLeftCached = false; reorderCanRightCached = false
        if (redraw && !nav.ambientActive) invalidate(); return true
    }

    private fun syncReorderBounds() {
        val pkg = reorderingPkg ?: run { reorderIdxCached = -1; reorderCanLeftCached = false; reorderCanRightCached = false; return }
        val (idx, bounds) = reorderBoundsFor(activeApps(), pkg) ?: run { reorderingPkg = null; reorderIdxCached = -1; reorderCanLeftCached = false; reorderCanRightCached = false; return }
        reorderIdxCached = idx; reorderCanLeftCached = bounds.canMoveLeft; reorderCanRightCached = bounds.canMoveRight
    }

    private fun stepReorder(delta: Int): Boolean {
        val pkg = reorderingPkg ?: return false
        val (_, bounds) = reorderBoundsFor(activeApps(), pkg) ?: run { clearReorderMode(); return true }
        if ((delta < 0 && !bounds.canMoveLeft) || (delta > 0 && !bounds.canMoveRight)) return true
        if (!host.onShiftAppOrder(pkg, delta)) {
            val vis = apps.map { it.packageName }
            val shifted = AppOrdering.shiftPackageOrder(vis, vis.filter { it in pinnedSet }, pkg, delta) ?: return true
            val byPkg = apps.associateBy { it.packageName }
            setApps(shifted.newDockOrder.mapNotNull { byPkg[it] }, pinnedSet, preservePackage = pkg)
        } else { syncReorderBounds(); invalidate() }
        return true
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); animScaleObserver.attach(context.contentResolver, handler); scheduleHintHide() }
    override fun onDetachedFromWindow() {
        clearReorderMode(redraw = false); animScaleObserver.detach(); removeCallbacks(hideHintTask)
        resetInputGuards(); lastFrameMs = 0L; renderer.release(); super.onDetachedFromWindow()
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) { super.onWindowFocusChanged(hasWindowFocus); if (!hasWindowFocus) { clearReorderMode(redraw = true); resetInputGuards() } }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        syncTopActionsAndClamp { renderer.syncViewport(w, h, status, weather, btConnected, sleepTimer, apps, pinnedSet, activeDockApps()) }
        if (w > 0 && h > 0 && (w != lastBakedW || h != lastBakedH)) {
            lastBakedW = w; lastBakedH = h; updateTargetDockScroll(snap = true); host.onRequestWallpaperBake(w, h)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width; val h = height
        if (w <= 0 || h <= 0) return
        if (nav.ambientActive) { lastFrameMs = 0L; return }
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameMs == 0L) 16f else (now - lastFrameMs).coerceIn(1L, 50L).toFloat()
        val needsNextFrame = stepFocusAndScroll(now, dt)
        lastFrameMs = if (needsNextFrame) now else 0L
        populateRenderFrame(w, h, chromeAlpha, now); renderer.draw(canvas, renderFrame)
        if (needsNextFrame) postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------ D-pad & Air-Mouse

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isVolumeKey(keyCode)) return super.onKeyDown(keyCode, event)
        return handleKeyDown(keyCode, event.repeatCount == 0, event)
    }

    internal fun handleKeyDown(keyCode: Int, isFirstPress: Boolean, event: KeyEvent? = null): Boolean {
        if (handleCountdownKey(keyCode, isFirstPress)) return true
        val wasAmbient = nav.ambientActive
        if (wasAmbient && handleAmbientKey(keyCode, isFirstPress)) return true
        host.onHomeEvent(HomeEvent.USER_ACTIVITY)
        if (wasAmbient) {
            if (nav.ambientActive) { nav = nav.copy(ambientActive = false); reconcileAmbientWake(suppressCenterUp = isCenterKey(keyCode)); syncAmbientClock(); invalidate() }
            else if (isCenterKey(keyCode)) suppressNextCenterKeyUp = true
            return true
        }
        return if (event != null) handleActiveKeyDown(keyCode, event) else false
    }

    private fun handleAmbientKey(keyCode: Int): Boolean = handleAmbientKey(keyCode, isFirstPress = true)

    internal fun handleAmbientKey(keyCode: Int, isFirstPress: Boolean): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (!ambientBlackout) {
                if (isFirstPress && !host.onAmbientAudioBlackoutShortcut(blackoutBrightnessPreset)) setAmbientMode(true, forceSync = true, blackout = true, audioBlackout = true)
                return true
            }
            if (!audioBlackout) return false
            if (isFirstPress) {
                blackoutBrightnessPreset = AmbientClockRenderer.nextBlackoutBrightnessPreset(blackoutBrightnessPreset)
                host.onAmbientAudioBlackoutShortcut(blackoutBrightnessPreset); syncAmbientClock()
            }
            return true
        }
        val evt = when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> HomeEvent.MEDIA_PLAY_PAUSE
            KeyEvent.KEYCODE_MEDIA_NEXT -> HomeEvent.MEDIA_NEXT
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> HomeEvent.MEDIA_PREV
            KeyEvent.KEYCODE_DPAD_LEFT -> if (!ambientBlackout) HomeEvent.PREV_WALLPAPER else null
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (!ambientBlackout) HomeEvent.NEXT_WALLPAPER else null
            else -> null
        } ?: return false
        if (ambientBlackout && !audioBlackout) {
            if (isFirstPress) {
                host.onHomeEvent(HomeEvent.USER_ACTIVITY)
                val navCur = nav as HomeNavigation.NavState?
                val woke = navCur != null && navCur.ambientActive
                if (woke) { nav = navCur!!.copy(ambientActive = false); reconcileAmbientWake(); syncAmbientClock() }
                host.onHomeEvent(evt)
                if (woke) invalidate()
            }
            return true
        }
        if (isFirstPress) host.onHomeEvent(evt)
        return true
    }

    internal fun handleCountdownKey(keyCode: Int, isFirstPress: Boolean): Boolean {
        if (countdownBanner.isEmpty()) return false
        if (isFirstPress) {
            host.onHomeEvent(HomeEvent.USER_ACTIVITY)
            val isBoot = isBootCountdownBanner(countdownBanner)
            host.onHomeEvent(if (!isBoot && sleepTimer.warningActive && isCenterKey(keyCode)) HomeEvent.SNOOZE_SLEEP else HomeEvent.CANCEL_COUNTDOWN)
        }
        val navCur = nav as HomeNavigation.NavState?
        if (navCur != null && navCur.ambientActive) {
            nav = navCur.copy(ambientActive = false)
            reconcileAmbientWake(suppressCenterUp = isCenterKey(keyCode))
            syncAmbientClock(); invalidate()
        } else if (isCenterKey(keyCode)) suppressNextCenterKeyUp = true
        return true
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean {
        if (nav.ambientActive || reorderingPkg != null) { suppressNextCenterKeyUp = true; centerLongPressed = false; return true }
        if (isCenterKey(keyCode) && !suppressNextCenterKeyUp) {
            val entry = currentFocusedApp()
            if (entry != null) { centerLongPressed = true; host.onOpenAppMenu(entry); return true }
            if (nav.row == HomeNavigation.ROW_TOP) {
                val act = renderer.topActionAt(nav.topFocus)
                if (act == TopAction.LAUNCHER_SETTINGS || act == TopAction.ANDROID_SETTINGS || act == TopAction.QUICK_CONTROLS) {
                    centerLongPressed = true; host.onTopAction(TopAction.QUICK_CONTROLS); return true
                }
            }
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (isCenterKey(keyCode)) handleCenterKeyUp(event.isTracking, event.isCanceled) else super.onKeyUp(keyCode, event)

    internal fun handleCenterKeyUp(isTracking: Boolean, isCanceled: Boolean): Boolean {
        if (pressScale != 1f) { pressScale = 1f; if (!nav.ambientActive) invalidate() }
        if (nav.ambientActive || suppressNextCenterKeyUp) { suppressNextCenterKeyUp = false; centerLongPressed = false; return true }
        if (isTracking && !centerLongPressed && !isCanceled) activateCurrent()
        centerLongPressed = false
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            host.onHomeEvent(HomeEvent.USER_ACTIVITY)
            if (countdownBanner.isNotEmpty()) { host.onHomeEvent(HomeEvent.CANCEL_COUNTDOWN); if (nav.ambientActive) setAmbientMode(false); suppressNextTouchUp = true }
            else if (nav.ambientActive) { setAmbientMode(false); suppressNextTouchUp = true } else suppressNextTouchUp = false
            true
        }
        MotionEvent.ACTION_CANCEL -> { suppressNextTouchUp = false; true }
        MotionEvent.ACTION_UP -> handleTouchActionUp(event.x, event.y)
        else -> super.onTouchEvent(event)
    }

    internal fun handleTouchActionUp(x: Float, y: Float): Boolean {
        if (nav.ambientActive || suppressNextTouchUp) { suppressNextTouchUp = false; return true }
        val vw = currentViewWidth(); val vh = currentViewHeight()
        populateRenderFrame(vw, vh, 255, SystemClock.uptimeMillis()); dispatchHitTarget(renderer.hitTest(x, y, renderFrame), vw, vh)
        return true
    }

    internal fun handleReorderKey(keyCode: Int, isFirstPress: Boolean): Boolean = if (reorderingPkg == null) false else when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT -> stepReorder(-1)
        KeyEvent.KEYCODE_DPAD_RIGHT -> stepReorder(1)
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> true
        KeyEvent.KEYCODE_BACK -> { if (isFirstPress) clearReorderMode(); true }
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MENU -> {
            if (isFirstPress) { suppressNextCenterKeyUp = true; centerLongPressed = false; clearReorderMode() }; true
        }
        else -> false
    }

    private fun handleActiveKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (reorderingPkg != null) return handleReorderKey(keyCode, event.repeatCount == 0) || dispatchHotkey(keyCode, event.repeatCount) || super.onKeyDown(keyCode, event)
        if (dispatchHotkey(keyCode, event.repeatCount)) return true
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> dispatchMove(-1, 0)
            KeyEvent.KEYCODE_DPAD_RIGHT -> dispatchMove(1, 0)
            KeyEvent.KEYCODE_DPAD_UP -> dispatchMove(0, -1)
            KeyEvent.KEYCODE_DPAD_DOWN -> dispatchMove(0, 1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount == 0) {
                    suppressNextCenterKeyUp = false; centerLongPressed = false; event.startTracking()
                    if (animEnabled && nav.row == HomeNavigation.ROW_CONTENT) { pressScale = 0.96f; invalidate() }
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    internal fun dispatchHotkey(keyCode: Int, repeatCount: Int): Boolean {
        if (keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9) {
            val list = activeApps(); val slot = keyCode - KeyEvent.KEYCODE_1
            return if (slot in list.indices) { if (repeatCount == 0) host.onLaunch(list[slot]); true } else false
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_MENU -> { if (repeatCount == 0) (currentFocusedApp()?.let { host.onOpenAppMenu(it) } ?: host.onTopAction(TopAction.QUICK_CONTROLS)); true }
            KeyEvent.KEYCODE_SETTINGS -> { if (repeatCount == 0) host.onTopAction(TopAction.ANDROID_SETTINGS); true }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (repeatCount == 0) host.onHomeEvent(HomeEvent.MEDIA_PLAY_PAUSE); true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { if (repeatCount == 0) host.onHomeEvent(HomeEvent.MEDIA_NEXT); true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (repeatCount == 0) host.onHomeEvent(HomeEvent.MEDIA_PREV); true }
            KeyEvent.KEYCODE_PROG_RED -> { if (repeatCount == 0) host.onHomeEvent(HomeEvent.TOGGLE_NIGHT); true }
            KeyEvent.KEYCODE_PROG_GREEN -> { if (repeatCount == 0) host.onHomeEvent(HomeEvent.NEXT_WALLPAPER); true }
            KeyEvent.KEYCODE_PROG_YELLOW -> { if (repeatCount == 0) host.onHomeEvent(HomeEvent.AMBIENT_NOW); true }
            KeyEvent.KEYCODE_PROG_BLUE -> { if (repeatCount == 0) host.onHomeEvent(HomeEvent.OPEN_SETTINGS); true }
            KeyEvent.KEYCODE_BACK -> if (repeatCount == 0) handleBackKey() else true
            else -> false
        }
    }

    private fun syncTopActionsAndClamp(update: () -> Int) {
        val prevAction = if (nav.row == HomeNavigation.ROW_TOP) renderer.topActionAt(nav.topFocus) else null
        val nextCount = update()
        remapTopFocus(prevAction, if (prevAction != null) renderer.topActionIndex(prevAction) else -1, nextCount); anchorTopFocusIfDefault()
    }

    internal fun remapTopFocus(prevAction: TopAction?, newActionIdx: Int, newTopCount: Int) {
        visibleTopCount = newTopCount
        val nextNav = if (prevAction != null && nav.row == HomeNavigation.ROW_TOP && newActionIdx >= 0) nav.copy(topFocus = newActionIdx) else nav
        nav = HomeNavigation.clamp(nextNav, activeApps().size, visibleTopCount, hasMediaNow())
    }

    private fun handleBackKey(): Boolean {
        val prevPkg = currentFocusedApp()?.packageName
        val res = HomeNavigation.onBack(nav, activeApps().size, visibleTopCount)
        val modeChanged = res.state.mode != nav.mode
        nav = if (modeChanged) preserveFocusOnList(res.state, activeApps(res.state.mode), prevPkg, visibleTopCount, hasMediaNow(res.state.mode), fallbackZero = true) else res.state
        if (res.persistDockMode) host.onHomeEvent(HomeEvent.PERSIST_DOCK_MODE)
        if (res.focusChanged) { updateTargetDockScroll(snap = modeChanged); triggerFocusAnim(); invalidate() }
        return true
    }

    private fun populateRenderFrame(w: Int, h: Int, alpha: Int, now: Long) {
        val progress = if (sleepTimer.warningActive && sleepTimer.remainingSec in 1..15) sleepTimer.remainingSec / 15f else -1f
        renderFrame.updateCore(w, h, nav, apps, status, showClockEnabled, cachedTime, cachedDate, dockScroll, focusScale, alpha, now < showHintUntilMs, prevFocusIndex, prevFocusScale, pressScale, activeDockApps())
        renderFrame.updateWidgets(nightActive, btConnected, weather, sleepTimer, nowPlaying, countdownBanner, progress)
        renderFrame.updateReorder(reorderIdxCached, reorderCanLeftCached, reorderCanRightCached)
    }

    private fun dispatchHitTarget(hit: HomeHitTarget, viewWidth: Int, viewHeight: Int) {
        if (reorderingPkg != null) clearReorderMode(redraw = false)
        when (hit) {
            is HomeHitTarget.TopButton -> { topFocusUserPicked = true; nav = nav.copy(row = HomeNavigation.ROW_TOP, topFocus = hit.index); invalidate(); host.onTopAction(hit.action) }
            is HomeHitTarget.MediaControl -> { nav = nav.copy(row = HomeNavigation.ROW_MEDIA, mediaFocus = hit.button); invalidate(); host.onMediaAction(hit.button) }
            is HomeHitTarget.DockChevron -> {
                val res = HomeNavigation.scrollDockChevron(nav, hit.dir, dockScroll, activeDockApps().size, renderer.maxDockVisible(viewWidth, viewHeight))
                nav = res.state; if (res.focusChanged) { updateTargetDockScroll(snap = false); if (res.animateFocus) triggerFocusAnim(); invalidate() }
            }
            is HomeHitTarget.AppTile -> { nav = nav.copy(row = HomeNavigation.ROW_CONTENT, focusIndex = hit.index); if (nav.mode == HomeMode.DOCK) updateTargetDockScroll(snap = false); triggerFocusAnim(); invalidate(); activateCurrent() }
            is HomeHitTarget.GridPageDot -> {
                val nextIdx = (hit.page * HomeNavigation.GRID_PER_PAGE).coerceIn(0, (apps.size - 1).coerceAtLeast(0))
                nav = nav.copy(row = HomeNavigation.ROW_CONTENT, gridPage = hit.page, focusIndex = nextIdx); triggerFocusAnim(); invalidate()
            }
            HomeHitTarget.None -> Unit
        }
    }

    private fun dispatchMove(dx: Int, dy: Int): Boolean {
        anchorTopFocusIfDefault(); val prevIdx = if (nav.row == HomeNavigation.ROW_CONTENT) nav.focusIndex else -1
        val res = HomeNavigation.move(nav, dx, dy, activeApps().size, visibleTopCount, hasMediaNow())
        nav = res.state
        if (res.focusChanged) {
            if (nav.row == HomeNavigation.ROW_TOP && dx != 0) topFocusUserPicked = true
            if (nav.mode == HomeMode.DOCK) updateTargetDockScroll(snap = !animEnabled)
            if (res.animateFocus) triggerFocusAnim(leavingIndex = prevIdx)
            announceFocusChange(); invalidate()
        }
        return true
    }

    private fun switchMode(newMode: HomeMode, fromDockButton: Boolean) {
        clearReorderMode(redraw = false); val prevPkg = currentFocusedApp()?.packageName
        nav = preserveFocusOnList(nav.copy(mode = newMode, openedGridFromDock = fromDockButton, row = HomeNavigation.ROW_CONTENT), activeApps(newMode), prevPkg, visibleTopCount, hasMediaNow(newMode), fallbackZero = true)
        updateTargetDockScroll(snap = true); triggerFocusAnim(); invalidate()
    }

    private fun activateCurrent() {
        if (nav.row == HomeNavigation.ROW_TOP) { host.onTopAction(renderer.topActionAt(nav.topFocus)); return }
        if (nav.row == HomeNavigation.ROW_MEDIA) { host.onMediaAction(nav.mediaFocus); return }
        if (nav.mode == HomeMode.DOCK && nav.focusIndex == activeDockApps().size) { switchMode(HomeMode.GRID, fromDockButton = true); return }
        currentFocusedApp()?.let { host.onLaunch(it) }
    }

    private fun syncAmbientClock() = host.onAmbientClockUpdate(nav.ambientActive, cachedTime, cachedDate, minuteTickCount)
    fun trimMemory(full: Boolean) = renderer.release(panelsOnly = !full, keepDock = false)
    internal fun recomputeDockApps() { dockApps = AppOrdering.filterDockEntries(apps, pinnedSet, dockPinnedOnly) }
    internal fun activeDockApps(): List<AppEntry> = if (!dockPinnedOnly) apps else (dockApps.takeIf { it.isNotEmpty() || apps.isEmpty() } ?: apps)
    private fun activeApps(mode: HomeMode = nav.mode): List<AppEntry> = if (mode == HomeMode.DOCK) activeDockApps() else apps

    private fun anchorTopFocusIfDefault() {
        if (nav.row != HomeNavigation.ROW_TOP && !topFocusUserPicked) {
            val qcIdx = renderer.topActionIndex(TopAction.QUICK_CONTROLS)
            if (qcIdx in 0 until visibleTopCount && nav.topFocus != qcIdx) nav = nav.copy(topFocus = qcIdx)
        }
    }

    private fun hasMediaNow(): Boolean = hasMediaNow(nav.mode)
    private fun hasMediaNow(mode: HomeMode): Boolean = nowPlaying != null && mode == HomeMode.DOCK
    private fun currentFocusedApp(): AppEntry? {
        val list = activeApps(); return if (nav.row == HomeNavigation.ROW_CONTENT && nav.focusIndex in list.indices) list[nav.focusIndex] else null
    }
    private fun currentViewWidth(): Int = if (width > 0) width else resources.displayMetrics.widthPixels
    private fun currentViewHeight(): Int = if (height > 0) height else resources.displayMetrics.heightPixels
    private fun isCenterKey(keyCode: Int): Boolean = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
    private fun isVolumeKey(keyCode: Int): Boolean = keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE

    private fun resetInputGuards() {
        val scaleChanged = pressScale != 1f
        suppressNextCenterKeyUp = false; suppressNextTouchUp = false; centerLongPressed = false; pressScale = 1f
        if (scaleChanged && !nav.ambientActive) invalidate()
    }

    private fun updateTargetDockScroll(snap: Boolean) {
        targetDockScroll = HomeNavigation.computeTargetDockScroll(nav.focusIndex, activeDockApps().size, renderer.maxDockVisible(currentViewWidth(), currentViewHeight()))
        if (snap || !animEnabled) dockScroll = targetDockScroll
    }

    private fun stepFocusAndScroll(now: Long, dtMs: Float): Boolean {
        if (!animEnabled) {
            focusScale = UiDesignSpec.FOCUS_SCALE_MAX; focusAnimating = false
            prevFocusScale = 1f; prevFocusIndex = -1; chromeAlpha = 255; dockScroll = targetDockScroll
            return false
        }
        var active = false
        if (chromeAlpha < 255) {
            chromeAlpha = (((now - chromeAnimStartMs) / 160f).coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255)
            if (chromeAlpha < 255) active = true
        }
        if (focusAnimating) {
            val elapsed = (now - focusAnimStartMs).toFloat()
            focusScale = UiDesignSpec.focusScaleAt(elapsed)
            if (elapsed >= UiDesignSpec.FOCUS_ANIM_MS) { focusScale = UiDesignSpec.FOCUS_SCALE_MAX; focusAnimating = false } else active = true
        }
        if (prevFocusIndex >= 0 && prevFocusScale > 1.001f) {
            val t = ((now - prevFocusAnimStartMs) / 140f).coerceIn(0f, 1f)
            prevFocusScale = prevFocusStartScale + (1f - prevFocusStartScale) * t
            if (t >= 1f) { prevFocusScale = 1f; prevFocusIndex = -1 } else active = true
        }
        if (abs(targetDockScroll - dockScroll) > UiDesignSpec.DOCK_SCROLL_SNAP_EPS) {
            dockScroll = UiDesignSpec.stepDockScroll(dockScroll, targetDockScroll, dtMs)
            if (abs(targetDockScroll - dockScroll) > UiDesignSpec.DOCK_SCROLL_SNAP_EPS) active = true
        } else dockScroll = targetDockScroll
        return active
    }

    private fun scheduleHintHide() {
        removeCallbacks(hideHintTask)
        val remaining = showHintUntilMs - SystemClock.uptimeMillis()
        if (remaining > 0L) postDelayed(hideHintTask, remaining + 60L)
    }

    private fun triggerFocusAnim(leavingIndex: Int = -1) {
        if (!animEnabled) { focusScale = UiDesignSpec.FOCUS_SCALE_MAX; focusAnimating = false; prevFocusIndex = -1; prevFocusScale = 1f; return }
        if (leavingIndex >= 0 && leavingIndex != nav.focusIndex) {
            prevFocusIndex = leavingIndex; prevFocusStartScale = focusScale; prevFocusScale = focusScale; prevFocusAnimStartMs = SystemClock.uptimeMillis()
        }
        focusScale = 1f; focusAnimStartMs = SystemClock.uptimeMillis(); focusAnimating = true
    }

    internal fun focusAnnouncementText(): String = when (nav.row) {
        HomeNavigation.ROW_TOP -> renderer.topActionAt(nav.topFocus).tooltip
        HomeNavigation.ROW_MEDIA -> formatMediaFocusAnnouncement(nav.mediaFocus, nowPlaying)
        else -> currentFocusedApp()?.label ?: if (nav.mode == HomeMode.DOCK && nav.focusIndex == activeDockApps().size) "Все приложения" else ""
    }

    @Suppress("DEPRECATION")
    private fun announceFocusChange() { val label = focusAnnouncementText(); if (label.isNotEmpty()) announceForAccessibility(label) }
}
