package com.will.ambienthome

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.Configuration
import android.os.*
import android.util.Log
import android.view.*
import android.widget.FrameLayout
import com.will.ambienthome.data.*
import com.will.ambienthome.model.*
import com.will.ambienthome.ui.*

/** Ambient Home 3.2.2 — главная активность лаунчера на чистом Kotlin. */
class MainActivity : Activity(), HomeCanvasView.Host {

    private companion object {
        const val TAG = "AmbientHome"
        const val REQ_SETTINGS = 1001
        const val NETWORK_DEBOUNCE_MS = 400L
    }

    internal class PendingSettingsReturn(val rotateExtra: Boolean, val skipRefreshExtra: Boolean, val refreshDailyExtra: Boolean = false)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val localIo = newDaemonSingleExecutor("ambient-local-io")
    private val netIo = newDaemonSingleExecutor("ambient-net-io")
    private val sleepMachine = SleepBlackoutMachine(requireArmedGate = true)
    private val appRefresh = AppRefreshTracker()
    private val netRecovery = ConnectivityRecoveryTracker()
    private val recoveryGate = OnlineRecoveryGate()
    private val dialogSlot = SafeDialogSlot<Dialog>(
        dismissAction = { d -> try { d.dismiss() } catch (_: Throwable) {} },
        onError = { Log.w(TAG, "Dialog show failed", it) },
        onIdleReset = { resetAmbientTimer() },
        isShownCheck = { d -> try { d.isShowing } catch (_: Throwable) { false } }
    )

    private lateinit var store: LauncherStore; private lateinit var wallpaperView: WallpaperSurfaceView
    private lateinit var homeView: HomeCanvasView; private lateinit var wallpaperController: WallpaperController
    private lateinit var audioObserver: AudioDeviceObserver; private lateinit var mediaBridge: MediaSessionBridge
    private lateinit var features: MainFeatureCoordinator; private lateinit var systemObservers: MainSystemObservers

    private var state: LauncherState = LauncherState(); private var lastStatus: SystemStatus = SystemStatus()
    private var allApps: List<AppEntry> = emptyList(); private var visibleApps: List<AppEntry> = emptyList()
    private var btAudioConnected: Boolean = false; private var sleepState: SleepTimerState = SleepTimerState()
    private var nowPlaying: NowPlayingState? = null; private var ambientCaption: String = ""
    private var loadedOnce: Boolean = false
    private var stateBeforeSettings: LauncherState? = null; private var pendingSettingsReturn: PendingSettingsReturn? = null

    @Volatile private var resumed: Boolean = false
    @Volatile internal var activityAliveCheck: (() -> Boolean)? = null
    @Volatile internal var resumedStateReconciler: ((LauncherState, LauncherState) -> Unit)? = null
    @Volatile internal var refreshAppsHook: ((String?, Boolean) -> Unit)? = null
    @Volatile internal var keepScreenOnHook: ((Boolean) -> Unit)? = null

    private val clockTickTask = Runnable { syncClockAndNightSchedule(false) }
    private val packageRefreshTask = Runnable {
        if (resumed && !isFinishing && !isDestroyed) refreshAppsAsync(preservePkg = null, onlyIfChanged = false)
    }
    private val syncAmbientExitTask = Runnable {
        if (resumed && !isFinishing && !isDestroyed && !sleepMachine.inAmbientMode) {
            sleepMachine.clearPendingDeferredExit()
            homeView.setAmbientMode(false, forceSync = false, blackout = false)
        }
    }
    private val ambientIdleTask = Runnable {
        if (!resumed || sleepMachine.ambientBlackout || state.appearance.ambientTimeoutMin <= 0) return@Runnable
        if (sleepMachine.shouldSuppressAmbientIdle(dialogSlot.isShowing, features.bootBannerText, sleepState.warningActive)) {
            resetAmbientTimer(); return@Runnable
        }
        sleepMachine.clearPendingDeferredExit(); homeView.setAmbientMode(true)
    }
    private val networkStatusTask = Runnable {
        if (!resumed) return@Runnable
        runLocalIo {
            val st = SystemStatusHelper.readSystemStatus(applicationContext)
            val validated = hasValidatedInternet(applicationContext)
            mainHandler.post {
                if (!resumed || isFinishing || isDestroyed) return@post
                val missing = isOnlineDataMissing(state, features.weatherSnapshot != null, wallpaperController.currentDailyFile != null)
                val recoveredOnline = recoveryGate.onStatusRead(st.isOnline, validated, missing, SystemClock.elapsedRealtime(), netRecovery)
                lastStatus = st; homeView.setSystemStatus(st)
                if (recoveredOnline) { features.refreshWeatherIfDue(force = true); wallpaperController.forceRefreshDailyOnline() }
            }
        }
    }

    private fun syncClockAndNightSchedule(timeChanged: Boolean) {
        if (!resumed) return
        homeView.updateClockText()
        if (if (timeChanged) wallpaperController.onTimeOrDateChanged() else wallpaperController.checkNightTransition()) pushWidgetsState()
        scheduleNextMinuteTick()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = LauncherStore(this); state = store.readState()
        val dm = resources.displayMetrics
        initViewsAndControllers(dm.widthPixels.coerceAtLeast(1280), dm.heightPixels.coerceAtLeast(720))
        sleepMachine.onCreateIntent(consumeSleepBlackoutExtra(intent))
        updateKeepScreenOn(!sleepMachine.pendingSleepBlackout); applyImmersive()
        if (!isValidWebRemotePin(state.features.webRemote.pin)) runLocalIo {
            val pin = LanWebRemoteService.ensurePinGenerated(store)
            mainHandler.post {
                val merged = mergeEnsuredPin(state.features.webRemote.pin, pin)
                if (!isFinishing && !isDestroyed && merged != state.features.webRemote.pin) {
                    state = state.copy(features = state.features.copy(webRemote = state.features.webRemote.copy(pin = merged)))
                }
            }
        }
        LanWebRemoteService.syncRunning(this, state.features.webRemote.enabled)
        refreshAppsAsync(preservePkg = null, onlyIfChanged = false); triggerColdBootCheck()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        val hasBlackoutExtra = consumeSleepBlackoutExtra(intent)
        if (!hasBlackoutExtra) SleepTimerController.consumePendingBlackout()
        processNewIntent(hasBlackoutExtra) { store.readState() }
    }

    internal fun processNewIntent(hasBlackoutExtra: Boolean, readStore: () -> LauncherState): BlackoutDecision {
        val dec = sleepMachine.onNewIntent(hasBlackoutExtra, resumed = resumed)
        if (!dec.handled) return dec
        val mode = applyNewIntentState(readStore())
        if (::homeView.isInitialized) applyBlackoutDecision(dec, mode)
        return dec
    }

    internal fun applyNewIntentState(freshStoreState: LauncherState): HomeMode {
        val prev = state
        val res = resolveNewIntentState(prev, freshStoreState, resumed)
        state = res.nextActivityState
        if (res.needsReconcile) {
            val hook = resumedStateReconciler
            if (hook != null) hook(prev, res.nextActivityState) else reconcileResumedStateDiff(prev, res.nextActivityState)
        }
        return res.homeModeForPress
    }

    override fun onResume() {
        super.onResume()
        val first = !loadedOnce; loadedOnce = true; resumed = true
        val prevState = state; state = store.readState()
        val dec = sleepMachine.onResume(consumeSleepBlackoutExtra(intent))
        if (dec.dismissDialog) dialogSlot.dismissCurrent()
        updateKeepScreenOn(dec.keepScreenOn)

        val settingsRet = pendingSettingsReturn; pendingSettingsReturn = null
        val prevSettingsState = stateBeforeSettings; stateBeforeSettings = null
        val settingsPlan = settingsRet?.let {
            planSettingsReturn(prevSettingsState, state, it.rotateExtra, it.skipRefreshExtra, hasNonVirtualApps(allApps), it.refreshDailyExtra)
        }
        val forceMode = shouldForceHomeModeOnResume(first, prevState, state, settingsPlan)
        val forceWeather = settingsPlan?.forceWeatherRefresh == true || (!first && prevState.features.weather != state.features.weather)

        applyImmersive()
        homeView.setAmbientMode(dec.enterAmbient, forceSync = dec.forceSyncAmbient, blackout = dec.blackout, audioBlackout = sleepMachine.audioBlackout)
        homeView.updateClockText()
        homeView.applyAppearance(state.appearance.homeMode, state.appearance.showClock, forceMode = forceMode, resetTopFocus = settingsPlan?.shouldResetTopFocus ?: !first, dockPinnedOnly = state.appearance.dockPinnedOnly)
        homeView.requestFocus()

        if (settingsPlan?.syncWebRemote == true) LanWebRemoteService.syncRunning(this, state.features.webRemote.enabled)
        dispatchResumeAppRefresh(first, settingsPlan)

        wallpaperController.onResume(state)
        if (settingsPlan?.rotateWallpaper == true) wallpaperController.requestIfNeeded(advance = true, persistImmediately = true)
        if (settingsPlan?.refreshDailyWallpaper == true) wallpaperController.forceRefreshDailyOnline()
        audioObserver.start(); mediaBridge.start()
        SleepTimerController.restoreIfNeeded(applicationContext)
        SleepTimerController.attachListeners(
            onState = { st -> sleepState = st; applyBlackoutDecision(sleepMachine.onSleepWarningActive(st.warningActive)); pushWidgetsState() },
            onBlackout = { SleepTimerController.consumePendingBlackout(); applyBlackoutDecision(sleepMachine.onSleepTimerBlackout()) }
        )
        features.onResume(forceWeather = forceWeather)
        if (settingsPlan?.refreshDailyWallpaper == true) features.showToast("Обновление Фото дня…")
        LanWebRemoteService.setUiEventListener { evt -> mainHandler.post { handleRemoteEvent(evt) } }
        systemObservers.start(); scheduleNetworkStatusRefresh(); scheduleNextMinuteTick()
        if (dec.cancelAmbientIdle || sleepMachine.ambientBlackout) mainHandler.removeCallbacks(ambientIdleTask) else resetAmbientTimer()
        triggerColdBootCheck(); pushWidgetsState()
    }

    internal fun dispatchResumeAppRefresh(first: Boolean, settingsPlan: SettingsReturnPlan?) {
        when {
            settingsPlan != null -> if (settingsPlan.needsFullAppReload) invokeRefreshApps(null, false) else {
                if (settingsPlan.needsLayoutReapplyOnly && ::homeView.isInitialized) applyOrderedApps(preservePkg = null)
                invokeRefreshApps(null, true)
            }
            !first -> invokeRefreshApps(null, true)
        }
    }

    private fun invokeRefreshApps(preservePkg: String?, onlyIfChanged: Boolean) {
        refreshAppsHook?.let { it(preservePkg, onlyIfChanged); return }
        refreshAppsAsync(preservePkg = preservePkg, onlyIfChanged = onlyIfChanged)
    }

    override fun onPause() {
        handleActivityPause()
        wallpaperController.onPause(); audioObserver.stop(); mediaBridge.stop(); features.onPause()
        SleepTimerController.detachListeners(); LanWebRemoteService.setUiEventListener(null); systemObservers.stop()
        super.onPause()
    }

    internal fun handleActivityPause() {
        resumed = false; sleepMachine.onPause()
        if (::homeView.isInitialized) homeView.clearReorderMode(redraw = false)
        removeMain(clockTickTask); removeMain(ambientIdleTask)
        removeMain(networkStatusTask); removeMain(packageRefreshTask); removeMain(syncAmbientExitTask)
    }

    override fun onStop() { sleepMachine.onPause(); dialogSlot.dismissCurrent(); super.onStop() }

    override fun onDestroy() {
        dialogSlot.dismissCurrent(); mainHandler.removeCallbacksAndMessages(null)
        wallpaperController.onDestroy(); features.onDestroy(); audioObserver.stop(); mediaBridge.stop()
        systemObservers.stop(); localIo.shutdownNow(); netIo.shutdownNow(); wallpaperView.release()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) applyImmersive() }
    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); applyImmersive() }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            homeView.trimMemory(full = true); AppRepository.clearTileCache()
        } else if (level >= TRIM_MEMORY_UI_HIDDEN || level >= TRIM_MEMORY_RUNNING_LOW) {
            homeView.trimMemory(full = false)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data); handleActivityResult(requestCode, resultCode, data)
    }

    internal fun handleActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_SETTINGS) {
            val skipRefresh = safeBooleanExtra(data, SettingsActivity.EXTRA_SKIP_APP_REFRESH, false)
            val rotateNow = resultCode == RESULT_OK && safeBooleanExtra(data, SettingsActivity.EXTRA_ROTATE_WALLPAPER, false)
            val refreshDaily = resultCode == RESULT_OK && safeBooleanExtra(data, SettingsActivity.EXTRA_REFRESH_DAILY, false)
            pendingSettingsReturn = PendingSettingsReturn(rotateExtra = rotateNow, skipRefreshExtra = skipRefresh, refreshDailyExtra = refreshDaily)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        handlePermissionResult(requestCode)
    }

    internal fun handlePermissionResult(requestCode: Int) { if (::features.isInitialized) features.onRequestPermissionsResult(requestCode) }

    override fun onLaunch(entry: AppEntry) {
        if (CustomShortcuts.isWolShortcut(entry.packageName)) { features.perform(MainFeatureCoordinator.Action.WOL); return }
        if (!AppRepository.launch(this, entry)) {
            features.showToast("Не удалось открыть «${entry.label}»")
            refreshAppsAsync(preservePkg = null, onlyIfChanged = false)
        }
    }

    override fun onOpenAppMenu(entry: AppEntry) {
        val idx = visibleApps.indexOfFirst { it.packageName == entry.packageName }; if (idx < 0) return
        val pinnedSet = state.layout.pinnedPackages.toSet()
        val isPinned = entry.packageName in pinnedSet
        val bounds = AppOrdering.computeMoveBounds(idx, visibleApps.size, visibleApps.count { it.packageName in pinnedSet }, isPinned)
        showManagedDialog { onDismiss ->
            TvDialogs.showAppContext(this, entry, isPinned, bounds.canMoveLeft, bounds.canMoveRight, onDismiss, buildAppMenuListener())
        }
    }

    override fun onShiftAppOrder(packageName: String, delta: Int): Boolean = shiftApp(packageName, delta)

    override fun onAmbientAudioBlackoutShortcut(preset: Int): Boolean {
        if (!canShowDialog()) return false
        val safePreset = preset.coerceIn(0, 2)
        if (::homeView.isInitialized) homeView.blackoutBrightnessPreset = safePreset
        applyBlackoutDecision(sleepMachine.onAudioBlackout(resumed = true, preset = safePreset))
        return true
    }

    override fun onTopAction(action: TopAction) = when (action) {
        TopAction.WEATHER -> features.perform(MainFeatureCoordinator.Action.WEATHER)
        TopAction.BLUETOOTH -> { AudioDeviceObserver.openBluetoothSettings(this); Unit }
        TopAction.SLEEP_TIMER -> features.perform(MainFeatureCoordinator.Action.SLEEP_PICKER)
        TopAction.WIFI -> { AppRepository.openWifiSettings(this); Unit }
        TopAction.QUICK_CONTROLS -> features.perform(MainFeatureCoordinator.Action.QUICK_CONTROLS)
        TopAction.ANDROID_SETTINGS -> { AppRepository.openAndroidSettings(this); Unit }
        TopAction.LAUNCHER_SETTINGS -> openLauncherSettings()
    }

    override fun onMediaAction(button: Int) {
        when (button) {
            HomeNavigation.MEDIA_BTN_PLAY_PAUSE -> mediaBridge.togglePlayPause()
            HomeNavigation.MEDIA_BTN_NEXT -> mediaBridge.skipNext()
            else -> nowPlaying?.packageName?.let { launchByPackage(it) }
        }
    }

    override fun onHomeEvent(event: HomeCanvasView.HomeEvent) {
        when (event) {
            HomeCanvasView.HomeEvent.PERSIST_DOCK_MODE -> { state = store.updateAppearance { it.copy(homeMode = HomeMode.DOCK) } }
            HomeCanvasView.HomeEvent.USER_ACTIVITY -> { SleepTimerController.consumePendingBlackout(); applyBlackoutDecision(sleepMachine.onUserActivity()) }
            HomeCanvasView.HomeEvent.CANCEL_COUNTDOWN -> { if (!features.cancelBootAutoLaunch() && sleepState.warningActive) SleepTimerController.cancel(this) }
            HomeCanvasView.HomeEvent.SNOOZE_SLEEP -> { if (sleepState.warningActive) SleepTimerController.snooze(applicationContext, 15) }
            HomeCanvasView.HomeEvent.PREV_WALLPAPER -> wallpaperController.requestStep(-1, persistImmediately = true)
            HomeCanvasView.HomeEvent.NEXT_WALLPAPER -> wallpaperController.requestStep(+1, persistImmediately = true)
            HomeCanvasView.HomeEvent.MEDIA_PREV -> { wakeFromSleepBlackoutIfNeeded(); if (::mediaBridge.isInitialized) mediaBridge.skipPrevious() }
            HomeCanvasView.HomeEvent.MEDIA_PLAY_PAUSE -> { wakeFromSleepBlackoutIfNeeded(); if (::mediaBridge.isInitialized) mediaBridge.togglePlayPause() }
            HomeCanvasView.HomeEvent.MEDIA_NEXT -> { wakeFromSleepBlackoutIfNeeded(); if (::mediaBridge.isInitialized) mediaBridge.skipNext() }
            HomeCanvasView.HomeEvent.TOGGLE_NIGHT -> features.toggleNightMode()
            HomeCanvasView.HomeEvent.AMBIENT_NOW -> applyBlackoutDecision(sleepMachine.onRemoteAmbientNow(resumed = canShowDialog()))
            HomeCanvasView.HomeEvent.OPEN_SETTINGS -> openLauncherSettings()
        }
    }

    private fun wakeFromSleepBlackoutIfNeeded() {
        if (sleepMachine.ambientBlackout && !sleepMachine.audioBlackout) {
            SleepTimerController.consumePendingBlackout(); applyBlackoutDecision(sleepMachine.onUserActivity())
        }
    }

    override fun onRequestWallpaperBake(width: Int, height: Int) {
        wallpaperController.syncState(state, width, height)
        wallpaperController.requestIfNeeded(advance = false, persistImmediately = false)
    }

    override fun onAmbientClockUpdate(active: Boolean, time: String, date: String, tickCount: Int) {
        sleepMachine.onAmbientModeReported(active)
        val w = features.weatherSnapshot
        val overlay = AmbientOverlayData(
            clockStyle = state.appearance.clockStyle, showClock = state.appearance.showClock,
            nightActive = wallpaperController.isNightNow(), blackout = sleepMachine.ambientBlackout,
            weatherSummary = w?.ambientSummary.orEmpty(), weatherIcon = w?.icon, weatherIsDay = w?.isDay ?: true,
            sleepBadge = sleepState.badgeText, caption = ambientCaption, nowPlayingLine = formatNowPlayingAmbientLine(nowPlaying)
        )
        wallpaperView.setAmbientClock(active, time, date, tickCount, overlay, homeView.blackoutBrightnessPreset)
    }

    private fun initViewsAndControllers(initW: Int, initH: Int) {
        wallpaperView = WallpaperSurfaceView(this)
        homeView = HomeCanvasView(this, this, state.appearance.homeMode, state.appearance.showClock, state.appearance.dockPinnedOnly)
        val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        setContentView(FrameLayout(this).apply { addView(wallpaperView, lp); addView(homeView, FrameLayout.LayoutParams(lp)) })
        wallpaperController = WallpaperController(
            applicationContext, store, mainHandler, { runLocalIo(it) }, { runNetIo(it) },
            onOnlineRefreshFailed = { recoveryGate.markFetchFailed(SystemClock.elapsedRealtime(), netRecovery) }
        ) { bmp, cap ->
            val captionChanged = cap != ambientCaption
            ambientCaption = cap; wallpaperView.setWallpaper(bmp, cap); markOnlineRecoveryIfMissing()
            if (captionChanged && sleepMachine.inAmbientMode) {
                homeView.setAmbientMode(true, forceSync = true, blackout = sleepMachine.ambientBlackout, audioBlackout = sleepMachine.audioBlackout)
            }
        }
        wallpaperController.syncState(state, initW, initH)
        audioObserver = AudioDeviceObserver(applicationContext, mainHandler) { bt -> btAudioConnected = bt; pushWidgetsState() }
        mediaBridge = MediaSessionBridge(applicationContext, mainHandler) { np -> nowPlaying = np; pushWidgetsState() }
        features = MainFeatureCoordinator(this, store, mainHandler, { runLocalIo(it) }, { runNetIo(it) }, buildFeatureCallbacks())
        systemObservers = MainSystemObservers(
            context = applicationContext, mainHandler = mainHandler,
            onPackagesChanged = { schedulePackageRefresh() },
            onNetworkChanged = { scheduleNetworkStatusRefresh() },
            onTimeChanged = { syncClockAndNightSchedule(true) }
        )
    }

    private fun buildFeatureCallbacks(): MainFeatureCoordinator.Callbacks = object : MainFeatureCoordinator.Callbacks {
        override fun currentState(): LauncherState = state
        override fun currentStatus(): SystemStatus = lastStatus
        override fun isNightNow(): Boolean = wallpaperController.isNightNow()
        override fun isBlackoutActive(): Boolean = sleepMachine.ambientBlackout || sleepMachine.pendingSleepBlackout
        override fun currentDailyWallpaperFile(): java.io.File? = wallpaperController.currentDailyFile
        override fun onOnlineDataNeeded() { recoveryGate.markFetchFailed(SystemClock.elapsedRealtime(), netRecovery) }
        override fun onStateMutated(next: LauncherState, refreshApps: Boolean) {
            state = next; wallpaperController.syncState(state); wallpaperController.requestIfNeeded(advance = false, persistImmediately = false)
            markOnlineRecoveryIfMissing()
            if (refreshApps) refreshAppsAsync(preservePkg = null, onlyIfChanged = false)
            pushWidgetsState()
        }
        override fun showDialog(build: (() -> Unit) -> Dialog): Dialog? = showManagedDialog(build)
        override fun onEvent(event: MainFeatureCoordinator.Event, arg: String) = when (event) {
            MainFeatureCoordinator.Event.AMBIENT_NOW -> applyBlackoutDecision(sleepMachine.onRemoteAmbientNow(resumed = canShowDialog()))
            MainFeatureCoordinator.Event.AUDIO_BLACKOUT -> applyBlackoutDecision(sleepMachine.onAudioBlackout(resumed = canShowDialog(), preset = if (::homeView.isInitialized) homeView.blackoutBrightnessPreset else 0))
            MainFeatureCoordinator.Event.NEXT_WALLPAPER -> wallpaperController.requestStep(+1, persistImmediately = true)
            MainFeatureCoordinator.Event.REFRESH_DAILY_WALLPAPER -> wallpaperController.forceRefreshDailyOnline()
            MainFeatureCoordinator.Event.WIDGETS_DIRTY -> pushWidgetsState()
            MainFeatureCoordinator.Event.LAUNCH_PACKAGE -> launchByPackage(arg)
            MainFeatureCoordinator.Event.REFRESH_NETWORK -> scheduleNetworkStatusRefresh()
        }
    }

    private fun buildAppMenuListener(): TvDialogs.AppMenuListener = object : TvDialogs.AppMenuListener {
        override fun onMoveLeft(entry: AppEntry) { shiftApp(entry.packageName, -1) }
        override fun onMoveRight(entry: AppEntry) { shiftApp(entry.packageName, +1) }
        override fun onStartReorder(entry: AppEntry) { if (::homeView.isInitialized) homeView.startReorderMode(entry.packageName) }
        override fun onMoveToStart(entry: AppEntry) { moveAppToStart(entry.packageName) }
        override fun onTogglePin(entry: AppEntry) {
            state = store.updateAppsLayout { it.copy(pinnedPackages = togglePinnedPackage(it.pinnedPackages, entry.packageName)) }
            applyOrderedApps(preservePkg = entry.packageName)
        }
        override fun onOpenAppInfo(entry: AppEntry) { AppRepository.openAppInfo(this@MainActivity, entry.packageName) }
        override fun onHideApp(entry: AppEntry) {
            state = store.updateAppsLayout {
                it.copy(
                    hiddenPackages = hidePackage(it.hiddenPackages, entry.packageName),
                    pinnedPackages = it.pinnedPackages.filterNot { p -> p == entry.packageName },
                    dockOrder = it.dockOrder.filterNot { p -> p == entry.packageName }
                )
            }
            applyOrderedApps(preservePkg = null)
        }
    }

    private fun openLauncherSettings() {
        stateBeforeSettings = state
        try { @Suppress("DEPRECATION") startActivityForResult(Intent(this, SettingsActivity::class.java), REQ_SETTINGS) }
        catch (t: Throwable) { stateBeforeSettings = null; Log.w(TAG, "Failed to open SettingsActivity", t) }
    }

    internal fun handleRemoteEvent(evt: RemoteEvent) {
        val active = canShowDialog()
        val prev = state
        val next = if (active && evt.requiresStateReload && ::store.isInitialized) store.readState() else prev
        val plan = planRemoteEvent(evt, prev, next, resumed = active, inAmbientMode = sleepMachine.inAmbientMode)
        if (plan.wakeFromBlackout) { SleepTimerController.consumePendingBlackout(); applyBlackoutDecision(sleepMachine.onRemoteWake(resumed = active)) }
        if (plan.nextWallpaper && ::wallpaperController.isInitialized) wallpaperController.requestStep(+1, persistImmediately = true)
        if (plan.prevWallpaper && ::wallpaperController.isInitialized) wallpaperController.requestStep(-1, persistImmediately = true)
        if (plan.ambientNow) applyBlackoutDecision(sleepMachine.onRemoteAmbientNow(resumed = active))
        if (plan.audioBlackout) {
            val preset = LanWebRemoteBackend.consumeAudioBlackoutPreset().coerceIn(0, 2)
            if (active && ::homeView.isInitialized) homeView.blackoutBrightnessPreset = preset
            applyBlackoutDecision(sleepMachine.onAudioBlackout(resumed = active, preset = preset))
        }
        applyRemoteStatePlan(plan, next)
    }

    private fun reconcileResumedStateDiff(prev: LauncherState, next: LauncherState) {
        if (!::homeView.isInitialized || !::wallpaperController.isInitialized || !::features.isInitialized) return
        applyRemoteStatePlan(planRemoteEvent(RemoteEvent.STATE_CHANGED, prev, next, resumed = true, inAmbientMode = sleepMachine.inAmbientMode), next)
    }

    private fun applyRemoteStatePlan(plan: RemoteEventPlan, next: LauncherState) {
        if (plan.syncWallpaper) {
            state = next
            if (::homeView.isInitialized) homeView.applyAppearance(state.appearance.homeMode, state.appearance.showClock, forceMode = plan.forceMode, resetTopFocus = false, dockPinnedOnly = state.appearance.dockPinnedOnly)
            if (::wallpaperController.isInitialized) {
                wallpaperController.syncState(state)
                wallpaperController.requestIfNeeded(advance = false, persistImmediately = false, forceReload = plan.wallpaperUploaded)
            }
            markOnlineRecoveryIfMissing()
            if (plan.resetAmbientTimer) resetAmbientTimer()
        }
        if (plan.forceWeatherRefresh && ::features.isInitialized) features.refreshWeatherIfDue(force = true)
        if (plan.needsFullAppReload) refreshAppsAsync(preservePkg = null, onlyIfChanged = false)
        else if (plan.needsLayoutReapplyOnly && ::homeView.isInitialized) applyOrderedApps(preservePkg = null)
        if (plan.resyncAmbientClock && ::homeView.isInitialized) homeView.setAmbientMode(true, forceSync = true, blackout = sleepMachine.ambientBlackout, audioBlackout = sleepMachine.audioBlackout)
        if (plan.pushWidgets && ::homeView.isInitialized) pushWidgetsState()
    }

    private fun applyBlackoutDecision(dec: BlackoutDecision, persistedMode: HomeMode = state.appearance.homeMode) {
        if (!dec.handled) return
        if (dec.dismissDialog) dialogSlot.dismissCurrent()
        updateKeepScreenOn(dec.keepScreenOn)
        if (dec.cancelAmbientIdle) removeMain(ambientIdleTask)
        if (dec.exitAmbient || dec.enterAmbient) removeMain(syncAmbientExitTask)
        if (::homeView.isInitialized) {
            if (dec.exitAmbient) homeView.setAmbientMode(false, forceSync = true, blackout = false)
            else if (dec.deferExitAmbient) { removeMain(syncAmbientExitTask); try { mainHandler.post(syncAmbientExitTask) } catch (_: Throwable) {} }
            if (dec.enterAmbient) homeView.setAmbientMode(true, forceSync = dec.forceSyncAmbient, blackout = dec.blackout, audioBlackout = sleepMachine.audioBlackout)
            if (dec.homePressed) homeView.onHomePressed(persistedMode)
        }
        if (dec.resetAmbientTimer) resetAmbientTimer()
    }

    private fun updateKeepScreenOn(keepOn: Boolean) {
        keepScreenOnHook?.let { it(keepOn); return }
        if (keepOn) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun consumeSleepBlackoutExtra(incoming: Intent?): Boolean {
        if (!safeBooleanExtra(incoming, SleepTimerController.EXTRA_SLEEP_BLACKOUT, false)) return false
        try { incoming?.removeExtra(SleepTimerController.EXTRA_SLEEP_BLACKOUT) } catch (_: Throwable) {}
        if (SleepTimerController.consumePendingBlackout()) sleepMachine.armInternalBlackout()
        return true
    }

    private fun safeBooleanExtra(incoming: Intent?, key: String, fallback: Boolean): Boolean = try {
        incoming?.getBooleanExtra(key, fallback) ?: fallback
    } catch (t: Throwable) { Log.w(TAG, "Ignoring malformed Intent extra $key", t); fallback }

    private fun isActivityAlive(): Boolean = activityAliveCheck?.invoke() ?: try { !isFinishing && !isDestroyed } catch (_: Throwable) { true }
    private fun canShowDialog(): Boolean = resumed && isActivityAlive()
    private fun showManagedDialog(build: (() -> Unit) -> Dialog): Dialog? = dialogSlot.show({ canShowDialog() }, build = build)

    private fun pushWidgetsState() = homeView.setWidgetsState(
        wallpaperController.isNightNow(), btAudioConnected, features.weatherSnapshot, sleepState, nowPlaying,
        formatCountdownBanner(features.bootBannerText, sleepState)
    )

    private fun launchByPackage(pkg: String) {
        allApps.firstOrNull { it.packageName == pkg }?.let { onLaunch(it); return }
        if (!AppRepository.launchByPackage(this, pkg)) features.showToast("Не удалось открыть приложение")
    }

    private fun triggerColdBootCheck() = features.checkColdBootAutoLaunch(hasNonVirtualApps(allApps)) { pkg ->
        allApps.firstOrNull { it.packageName == pkg }?.label ?: pkg
    }

    private fun runLocalIo(task: () -> Unit): Boolean = submitGuarded(localIo, !isFinishing && !isDestroyed, { Log.w(TAG, "localIo failed", it) }, task)
    private fun runNetIo(task: () -> Unit): Boolean = submitGuarded(netIo, !isFinishing && !isDestroyed, { Log.w(TAG, "netIo failed", it) }, task)

    private fun refreshAppsAsync(preservePkg: String?, onlyIfChanged: Boolean = false) {
        val wol = state.features.wol
        val ticket = appRefresh.beginRefresh(onlyIfChanged = onlyIfChanged, wol = wol, hasApps = hasNonVirtualApps(allApps))
        val submitted = runLocalIo {
            if (!appRefresh.isCurrent(ticket.gen)) return@runLocalIo
            val probe = probePackages(ticket.prevSeq)
            if (ticket.canFastSkip && probe.unchanged) {
                mainHandler.post { if (!isFinishing && !isDestroyed && appRefresh.shouldReorderOnFastSkip(ticket.gen, state.layout)) applyOrderedApps(preservePkg) }
                return@runLocalIo
            }
            val (loaded, queryComplete) = try { AppRepository.loadAllWithStatus(applicationContext, wol) }
            catch (t: Throwable) { Log.w(TAG, "AppRepository.loadAll failed", t); appRefresh.onLoadFailed(ticket.gen); return@runLocalIo }
            mainHandler.post { if (!isFinishing && !isDestroyed) applyLoadedAppsResult(ticket.gen, probe.candidateSeq, wol, loaded, queryComplete, preservePkg) }
        }
        if (!submitted) appRefresh.onLoadFailed(ticket.gen)
    }

    internal fun applyLoadedAppsResult(gen: Long, candidateSeq: Int, wol: WolTarget, loaded: List<AppEntry>, queryComplete: Boolean, preservePkg: String?): Boolean {
        val committed = appRefresh.commitLoaded(gen, candidateSeq, wol, state.layout, queryComplete)
        if (!committed && !appRefresh.canApplyPartialEntries(gen, queryComplete, allApps, loaded)) return false
        allApps = loaded
        if (::homeView.isInitialized) applyOrderedApps(preservePkg)
        if (hasNonVirtualApps(allApps) && ::features.isInitialized) triggerColdBootCheck()
        return true
    }

    private fun probePackages(prevSeq: Int): ProbeOutcome = try {
        appRefresh.evaluateProbe(prevSeq, packageManager.getChangedPackages(prevSeq.coerceAtLeast(0))?.sequenceNumber)
    } catch (_: Throwable) { ProbeOutcome(unchanged = false, candidateSeq = -1) }

    private fun applyOrderedApps(preservePkg: String?) {
        appRefresh.commitLayoutApplied(state.layout)
        visibleApps = AppRepository.orderVisible(allApps, state.layout)
        if (::homeView.isInitialized) homeView.setApps(visibleApps, state.layout.pinnedPackages.toSet(), preservePkg, state.appearance.dockPinnedOnly)
    }

    internal fun shiftApp(pkg: String, delta: Int): Boolean {
        val shifted = AppOrdering.shiftPackageOrder(visibleApps.map { it.packageName }, state.layout.pinnedPackages, pkg, delta) ?: return false
        state = store.updateAppsLayout { it.copy(dockOrder = shifted.newDockOrder, pinnedPackages = shifted.newPinnedOrder ?: it.pinnedPackages) }
        applyOrderedApps(preservePkg = pkg); return true
    }

    internal fun moveAppToStart(pkg: String): Boolean {
        val moved = AppOrdering.moveToStart(visibleApps.map { it.packageName }, pkg, state.layout.pinnedPackages) ?: return false
        state = store.updateAppsLayout { it.copy(dockOrder = moved.newDockOrder, pinnedPackages = moved.newPinnedOrder ?: it.pinnedPackages) }
        applyOrderedApps(preservePkg = pkg); return true
    }

    private fun removeMain(r: Runnable) { try { mainHandler.removeCallbacks(r) } catch (_: Throwable) {} }
    private fun postDelayedMain(r: Runnable, delayMs: Long) { try { mainHandler.postDelayed(r, delayMs) } catch (_: Throwable) {} }
    private fun scheduleNextMinuteTick() { removeMain(clockTickTask); if (resumed) postDelayedMain(clockTickTask, computeMinuteTickDelayMs(System.currentTimeMillis())) }
    private fun scheduleNetworkStatusRefresh() { removeMain(networkStatusTask); if (resumed) postDelayedMain(networkStatusTask, NETWORK_DEBOUNCE_MS) }
    private fun schedulePackageRefresh() { removeMain(packageRefreshTask); if (resumed) postDelayedMain(packageRefreshTask, NETWORK_DEBOUNCE_MS) }

    private fun resetAmbientTimer() {
        removeMain(ambientIdleTask)
        if (!resumed || sleepMachine.ambientBlackout) return
        val delay = computeAmbientIdleDelayMs(state.appearance.ambientTimeoutMin)
        if (delay > 0L) postDelayedMain(ambientIdleTask, delay)
    }

    private fun markOnlineRecoveryIfMissing() {
        if (!::features.isInitialized || !::wallpaperController.isInitialized) return
        recoveryGate.markDataMissingIfOffline(isOnlineDataMissing(state, features.weatherSnapshot != null, wallpaperController.currentDailyFile != null), netRecovery)
    }

    @Suppress("DEPRECATION")
    private fun applyImmersive() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }
}
