package com.will.ambienthome

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import com.will.ambienthome.data.AppRepository
import com.will.ambienthome.data.AudioDeviceObserver
import com.will.ambienthome.data.LauncherStore
import com.will.ambienthome.data.MediaSessionBridge
import com.will.ambienthome.data.SleepTimerController
import com.will.ambienthome.data.SystemStatusHelper
import com.will.ambienthome.data.WallpaperController
import com.will.ambienthome.model.AmbientOverlayData
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.AppOrdering
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.HomeNavigation
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.NowPlayingState
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.TopAction
import com.will.ambienthome.ui.HomeCanvasView
import com.will.ambienthome.ui.TvDialogs
import com.will.ambienthome.ui.WallpaperSurfaceView

/**
 * Ambient Home 3.0.2 — главная активность лаунчера на чистом Kotlin.
 * Оркестрация обоев выделена в WallpaperController, фичи и диалоги — в MainFeatureCoordinator,
 * чистые политики жизненного цикла — в AppLifecyclePolicy.
 */
class MainActivity : Activity(), HomeCanvasView.Host {

    private companion object {
        const val TAG = "AmbientHome"
        const val REQ_SETTINGS = 1001
        const val NETWORK_DEBOUNCE_MS = 400L
    }

    private data class PendingSettingsReturn(val rotateExtra: Boolean, val skipRefreshExtra: Boolean)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val localIo = newDaemonSingleExecutor("ambient-local-io")
    private val netIo = newDaemonSingleExecutor("ambient-net-io")
    private val sleepMachine = SleepBlackoutMachine(requireArmedGate = true)
    private val appRefresh = AppRefreshTracker()
    private val dialogSlot = SafeDialogSlot<Dialog>({ d -> try { d.dismiss() } catch (_: Throwable) {} }) { resetAmbientTimer() }

    private lateinit var store: LauncherStore
    private lateinit var wallpaperView: WallpaperSurfaceView
    private lateinit var homeView: HomeCanvasView
    private lateinit var wallpaperController: WallpaperController
    private lateinit var audioObserver: AudioDeviceObserver
    private lateinit var mediaBridge: MediaSessionBridge
    private lateinit var features: MainFeatureCoordinator
    private lateinit var systemObservers: MainSystemObservers

    private var state: LauncherState = LauncherState()
    private var lastStatus: SystemStatus = SystemStatus()
    private var allApps: List<AppEntry> = emptyList()
    private var visibleApps: List<AppEntry> = emptyList()
    private var btAudioConnected: Boolean = false
    private var sleepState: SleepTimerState = SleepTimerState()
    private var nowPlaying: NowPlayingState? = null
    private var ambientCaption: String = ""

    @Volatile
    private var resumed: Boolean = false
    private var loadedOnce: Boolean = false
    private var stateBeforeSettings: LauncherState? = null
    private var pendingSettingsReturn: PendingSettingsReturn? = null

    private val clockTickTask = object : Runnable {
        override fun run() {
            if (!resumed) return
            homeView.updateClockText()
            if (wallpaperController.checkNightTransition()) pushWidgetsState()
            scheduleNextMinuteTick()
        }
    }

    private val ambientIdleTask = Runnable {
        if (!resumed || sleepMachine.ambientBlackout || state.appearance.ambientTimeoutMin <= 0) return@Runnable
        if (sleepMachine.shouldSuppressAmbientIdle(dialogSlot.isShowing, features.bootBannerText, sleepState.warningActive)) {
            resetAmbientTimer()
            return@Runnable
        }
        homeView.setAmbientMode(true)
    }

    private val networkStatusTask = Runnable {
        if (!resumed) return@Runnable
        runLocalIo {
            val st = SystemStatusHelper.readSystemStatus(applicationContext)
            mainHandler.post {
                if (resumed && !isFinishing && !isDestroyed) {
                    lastStatus = st
                    homeView.setSystemStatus(st)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = LauncherStore(this)
        state = store.readState()
        val initW = resources.displayMetrics.widthPixels.coerceAtLeast(1280)
        val initH = resources.displayMetrics.heightPixels.coerceAtLeast(720)

        initViewsAndControllers(initW, initH)
        sleepMachine.onCreateIntent(consumeSleepBlackoutExtra(intent))
        updateKeepScreenOn(!sleepMachine.pendingSleepBlackout)
        applyImmersive()

        LanWebRemoteService.ensurePinGenerated(store)
        LanWebRemoteService.syncRunning(this, state.features.webRemote.enabled)
        refreshAppsAsync(preservePkg = null, onlyIfChanged = false)
        features.checkColdBootAutoLaunch { pkg -> allApps.firstOrNull { it.packageName == pkg }?.label ?: pkg }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        state = store.readState()
        val hasBlackoutExtra = consumeSleepBlackoutExtra(intent)
        if (!hasBlackoutExtra) SleepTimerController.consumePendingBlackout()
        applyBlackoutDecision(sleepMachine.onNewIntent(hasBlackoutExtra, resumed = resumed))
    }

    override fun onResume() {
        super.onResume()
        val first = !loadedOnce
        loadedOnce = true
        resumed = true
        state = store.readState()

        val dec = sleepMachine.onResume(consumeSleepBlackoutExtra(intent))
        if (dec.dismissDialog) dialogSlot.dismissCurrent()
        updateKeepScreenOn(dec.keepScreenOn)

        val settingsRet = pendingSettingsReturn
        pendingSettingsReturn = null
        val prevSettingsState = stateBeforeSettings
        stateBeforeSettings = null
        val settingsPlan = settingsRet?.let {
            planSettingsReturn(prevSettingsState, state, it.rotateExtra, it.skipRefreshExtra, allApps.isNotEmpty())
        }

        applyImmersive()
        homeView.setAmbientMode(dec.enterAmbient, forceSync = dec.forceSyncAmbient)
        homeView.updateClockText()
        homeView.applyAppearance(
            state.appearance.homeMode, state.appearance.showClock,
            forceMode = settingsPlan?.forceMode == true, resetTopFocus = settingsPlan?.shouldResetTopFocus ?: !first
        )
        homeView.requestFocus()

        if (settingsPlan?.syncWebRemote == true) LanWebRemoteService.syncRunning(this, state.features.webRemote.enabled)
        when {
            settingsPlan != null -> when {
                settingsPlan.needsFullAppReload -> refreshAppsAsync(preservePkg = null, onlyIfChanged = false)
                settingsPlan.needsLayoutReapplyOnly -> applyOrderedApps(preservePkg = null)
            }
            !first -> refreshAppsAsync(preservePkg = null, onlyIfChanged = true)
        }

        wallpaperController.onResume(state)
        if (settingsPlan?.rotateWallpaper == true) {
            wallpaperController.requestIfNeeded(advance = true, persistImmediately = true)
        }
        audioObserver.start()
        mediaBridge.start()
        features.onResume()
        SleepTimerController.attachListeners(
            onState = { st -> sleepState = st; pushWidgetsState() },
            onBlackout = {
                SleepTimerController.consumePendingBlackout()
                applyBlackoutDecision(sleepMachine.onSleepTimerBlackout())
            }
        )
        LanWebRemoteService.setUiEventListener { evt -> mainHandler.post { handleRemoteEvent(evt) } }

        systemObservers.start()
        scheduleNetworkStatusRefresh()
        scheduleNextMinuteTick()
        if (dec.cancelAmbientIdle) mainHandler.removeCallbacks(ambientIdleTask) else resetAmbientTimer()
        pushWidgetsState()
    }

    override fun onPause() {
        resumed = false
        mainHandler.removeCallbacks(clockTickTask)
        mainHandler.removeCallbacks(ambientIdleTask)
        mainHandler.removeCallbacks(networkStatusTask)
        wallpaperController.onPause()
        audioObserver.stop()
        mediaBridge.stop()
        features.onPause()
        SleepTimerController.detachListeners()
        LanWebRemoteService.setUiEventListener(null)
        systemObservers.stop()
        super.onPause()
    }

    override fun onStop() {
        dialogSlot.dismissCurrent()
        super.onStop()
    }

    override fun onDestroy() {
        dialogSlot.dismissCurrent()
        mainHandler.removeCallbacksAndMessages(null)
        wallpaperController.onDestroy()
        features.onDestroy()
        audioObserver.stop()
        mediaBridge.stop()
        systemObservers.stop()
        localIo.shutdownNow()
        netIo.shutdownNow()
        wallpaperView.release()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersive()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SETTINGS) {
            val skipRefresh = safeBooleanExtra(data, SettingsActivity.EXTRA_SKIP_APP_REFRESH, false)
            val rotateNow = resultCode == RESULT_OK && safeBooleanExtra(data, SettingsActivity.EXTRA_ROTATE_WALLPAPER, false)
            pendingSettingsReturn = PendingSettingsReturn(rotateExtra = rotateNow, skipRefreshExtra = skipRefresh)
        }
    }

    // ------------------------------------------------------------ HomeCanvasView.Host

    override fun onLaunch(entry: AppEntry) {
        if (CustomShortcuts.isWolShortcut(entry.packageName)) {
            features.perform(MainFeatureCoordinator.Action.WOL)
            return
        }
        if (!AppRepository.launch(this, entry)) refreshAppsAsync(preservePkg = null, onlyIfChanged = false)
    }

    override fun onOpenAppMenu(entry: AppEntry) {
        val idx = visibleApps.indexOfFirst { it.packageName == entry.packageName }
        if (idx < 0) return
        val pinnedSet = state.layout.pinnedPackages.toSet()
        val pinnedCount = visibleApps.count { it.packageName in pinnedSet }
        val isPinned = entry.packageName in pinnedSet
        val bounds = AppOrdering.computeMoveBounds(idx, visibleApps.size, pinnedCount, isPinned)
        dialogSlot.show(::canShowDialog) { onDismiss ->
            TvDialogs.showAppContext(
                ctx = this, entry = entry, isPinned = isPinned,
                canMoveLeft = bounds.canMoveLeft, canMoveRight = bounds.canMoveRight,
                onDismiss = onDismiss, listener = buildAppMenuListener()
            )
        }
    }

    override fun onTopAction(action: TopAction) {
        when (action) {
            TopAction.WEATHER -> features.perform(MainFeatureCoordinator.Action.WEATHER)
            TopAction.BLUETOOTH -> AudioDeviceObserver.openBluetoothSettings(this)
            TopAction.SLEEP_TIMER -> features.perform(MainFeatureCoordinator.Action.SLEEP_PICKER)
            TopAction.WIFI -> AppRepository.openWifiSettings(this)
            TopAction.QUICK_CONTROLS -> features.perform(MainFeatureCoordinator.Action.QUICK_CONTROLS)
            TopAction.ANDROID_SETTINGS -> AppRepository.openAndroidSettings(this)
            TopAction.LAUNCHER_SETTINGS -> openLauncherSettings()
        }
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
            HomeCanvasView.HomeEvent.PERSIST_DOCK_MODE -> state = store.updateAppearance { it.copy(homeMode = HomeMode.DOCK) }
            HomeCanvasView.HomeEvent.USER_ACTIVITY -> {
                SleepTimerController.consumePendingBlackout()
                applyBlackoutDecision(sleepMachine.onUserActivity())
            }
            HomeCanvasView.HomeEvent.CANCEL_COUNTDOWN -> {
                if (!features.cancelBootAutoLaunch() && sleepState.warningActive) SleepTimerController.cancel(this)
            }
        }
    }

    override fun onRequestWallpaperBake(width: Int, height: Int) {
        wallpaperController.syncState(state, width, height)
        wallpaperController.requestIfNeeded(advance = false, persistImmediately = false)
    }

    override fun onAmbientClockUpdate(active: Boolean, time: String, date: String, tickCount: Int) {
        sleepMachine.onAmbientModeReported(active)
        val overlay = AmbientOverlayData(
            clockStyle = state.appearance.clockStyle, showClock = state.appearance.showClock,
            nightActive = wallpaperController.isNightNow(), blackout = sleepMachine.ambientBlackout,
            weatherSummary = features.weatherSnapshot?.ambientSummary.orEmpty(), sleepBadge = sleepState.badgeText,
            caption = ambientCaption, nowPlayingLine = formatNowPlayingAmbientLine(nowPlaying)
        )
        wallpaperView.setAmbientClock(active, time, date, tickCount, overlay)
    }

    // ------------------------------------------------------------ Инициализация и помощники

    private fun initViewsAndControllers(initW: Int, initH: Int) {
        wallpaperView = WallpaperSurfaceView(this)
        homeView = HomeCanvasView(this, this, state.appearance.homeMode, state.appearance.showClock)
        val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        setContentView(FrameLayout(this).apply {
            addView(wallpaperView, lp)
            addView(homeView, FrameLayout.LayoutParams(lp))
        })

        wallpaperController = WallpaperController(applicationContext, store, mainHandler, ::runLocalIo, ::runNetIo) { bmp, cap ->
            val captionChanged = cap != ambientCaption
            ambientCaption = cap
            wallpaperView.setWallpaper(bmp)
            if (captionChanged && sleepMachine.inAmbientMode) homeView.setAmbientMode(true, forceSync = true)
        }
        wallpaperController.syncState(state, initW, initH)
        audioObserver = AudioDeviceObserver(applicationContext, mainHandler) { bt -> btAudioConnected = bt; pushWidgetsState() }
        mediaBridge = MediaSessionBridge(applicationContext, mainHandler) { np -> nowPlaying = np; pushWidgetsState() }
        features = MainFeatureCoordinator(this, store, mainHandler, ::runLocalIo, ::runNetIo, buildFeatureCallbacks())
        systemObservers = MainSystemObservers(
            context = applicationContext, mainHandler = mainHandler,
            onPackagesChanged = { refreshAppsAsync(preservePkg = null, onlyIfChanged = false) },
            onNetworkChanged = { scheduleNetworkStatusRefresh() }
        )
    }

    private fun buildFeatureCallbacks(): MainFeatureCoordinator.Callbacks = object : MainFeatureCoordinator.Callbacks {
        override fun currentState(): LauncherState = state
        override fun currentStatus(): SystemStatus = lastStatus
        override fun isNightNow(): Boolean = wallpaperController.isNightNow()
        override fun isBlackoutActive(): Boolean = sleepMachine.ambientBlackout || sleepMachine.pendingSleepBlackout
        override fun onStateMutated(next: LauncherState, refreshApps: Boolean) {
            state = next
            wallpaperController.syncState(state)
            wallpaperController.requestIfNeeded(advance = false, persistImmediately = false)
            if (refreshApps) refreshAppsAsync(preservePkg = null, onlyIfChanged = false)
            pushWidgetsState()
        }
        override fun showDialog(build: (() -> Unit) -> Dialog): Dialog? = dialogSlot.show(::canShowDialog, build = build)
        override fun onEvent(event: MainFeatureCoordinator.Event, arg: String) = when (event) {
            MainFeatureCoordinator.Event.AMBIENT_NOW -> applyBlackoutDecision(sleepMachine.onRemoteAmbientNow(resumed = canShowDialog()))
            MainFeatureCoordinator.Event.NEXT_WALLPAPER -> wallpaperController.requestIfNeeded(advance = true, persistImmediately = true)
            MainFeatureCoordinator.Event.WIDGETS_DIRTY -> pushWidgetsState()
            MainFeatureCoordinator.Event.LAUNCH_PACKAGE -> launchByPackage(arg)
        }
    }

    private fun buildAppMenuListener(): TvDialogs.AppMenuListener = object : TvDialogs.AppMenuListener {
        override fun onMoveLeft(entry: AppEntry) = shiftApp(entry.packageName, -1)
        override fun onMoveRight(entry: AppEntry) = shiftApp(entry.packageName, +1)
        override fun onTogglePin(entry: AppEntry) {
            state = store.updateAppsLayout { it.copy(pinnedPackages = togglePinnedPackage(it.pinnedPackages, entry.packageName)) }
            applyOrderedApps(preservePkg = entry.packageName)
        }
        override fun onOpenAppInfo(entry: AppEntry) = AppRepository.openAppInfo(this@MainActivity, entry.packageName)
        override fun onHideApp(entry: AppEntry) {
            state = store.updateAppsLayout { it.copy(hiddenPackages = hidePackage(it.hiddenPackages, entry.packageName)) }
            applyOrderedApps(preservePkg = null)
        }
    }

    private fun openLauncherSettings() {
        stateBeforeSettings = state
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, SettingsActivity::class.java), REQ_SETTINGS)
        } catch (t: Throwable) {
            stateBeforeSettings = null
            Log.w(TAG, "Failed to open SettingsActivity", t)
        }
    }

    private fun handleRemoteEvent(evt: String) {
        val active = canShowDialog()
        val prev = state
        val next = if (active && evt == "state_changed") store.readState() else prev
        val plan = planRemoteEvent(evt, prev, next, resumed = active, inAmbientMode = sleepMachine.inAmbientMode)
        if (plan.nextWallpaper) wallpaperController.requestIfNeeded(advance = true, persistImmediately = true)
        if (plan.ambientNow) applyBlackoutDecision(sleepMachine.onRemoteAmbientNow(resumed = active))
        if (plan.mediaPlayPause) mediaBridge.togglePlayPause()
        if (plan.mediaNext) mediaBridge.skipNext()
        if (plan.wallpaperUploaded) wallpaperController.requestIfNeeded(advance = false, persistImmediately = false, forceReload = true)
        if (plan.syncWallpaper) {
            state = next
            homeView.applyAppearance(state.appearance.homeMode, state.appearance.showClock, forceMode = false, resetTopFocus = false)
            wallpaperController.syncState(state)
            wallpaperController.requestIfNeeded(advance = false, persistImmediately = false)
        }
        if (plan.forceWeatherRefresh) features.refreshWeatherIfDue(force = true)
        if (plan.needsFullAppReload) refreshAppsAsync(preservePkg = null, onlyIfChanged = false)
        else if (plan.needsLayoutReapplyOnly) applyOrderedApps(preservePkg = null)
        if (plan.resyncAmbientClock) homeView.setAmbientMode(true, forceSync = true)
        if (plan.pushWidgets) pushWidgetsState()
    }

    private fun applyBlackoutDecision(dec: BlackoutDecision) {
        if (!dec.handled) return
        if (dec.dismissDialog) dialogSlot.dismissCurrent()
        updateKeepScreenOn(dec.keepScreenOn)
        if (dec.cancelAmbientIdle) mainHandler.removeCallbacks(ambientIdleTask)
        if (dec.enterAmbient) homeView.setAmbientMode(true, forceSync = dec.forceSyncAmbient)
        if (dec.homePressed) homeView.onHomePressed(state.appearance.homeMode)
        if (dec.resetAmbientTimer) resetAmbientTimer()
    }

    private fun updateKeepScreenOn(keepOn: Boolean) {
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun consumeSleepBlackoutExtra(incoming: Intent?): Boolean {
        if (!safeBooleanExtra(incoming, SleepTimerController.EXTRA_SLEEP_BLACKOUT, false)) return false
        try { incoming?.removeExtra(SleepTimerController.EXTRA_SLEEP_BLACKOUT) } catch (_: Throwable) {}
        if (SleepTimerController.consumePendingBlackout()) sleepMachine.armInternalBlackout()
        return true
    }

    private fun safeBooleanExtra(incoming: Intent?, key: String, fallback: Boolean): Boolean = try {
        incoming?.getBooleanExtra(key, fallback) ?: fallback
    } catch (t: Throwable) {
        Log.w(TAG, "Ignoring malformed Intent extra $key", t)
        fallback
    }

    private fun canShowDialog(): Boolean = resumed && !isFinishing && !isDestroyed

    private fun pushWidgetsState() = homeView.setWidgetsState(
        nightActive = wallpaperController.isNightNow(), btConnected = btAudioConnected,
        weather = features.weatherSnapshot, sleepTimer = sleepState, nowPlaying = nowPlaying,
        countdownBanner = formatCountdownBanner(features.bootBannerText, sleepState)
    )

    private fun launchByPackage(pkg: String) {
        val existing = allApps.firstOrNull { it.packageName == pkg }
        if (existing != null) { onLaunch(existing); return }
        val intent = packageManager.getLeanbackLaunchIntentForPackage(pkg) ?: packageManager.getLaunchIntentForPackage(pkg) ?: return
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        } catch (t: Throwable) {
            Log.w(TAG, "launchByPackage failed for $pkg", t)
        }
    }

    private fun runLocalIo(task: () -> Unit): Boolean =
        submitGuarded(localIo, !isFinishing && !isDestroyed, { Log.w(TAG, "localIo failed", it) }, task)

    private fun runNetIo(task: () -> Unit): Boolean =
        submitGuarded(netIo, !isFinishing && !isDestroyed, { Log.w(TAG, "netIo failed", it) }, task)

    private fun refreshAppsAsync(preservePkg: String?, onlyIfChanged: Boolean = false) {
        val wol = state.features.wol
        val ticket = appRefresh.beginRefresh(onlyIfChanged = onlyIfChanged, wol = wol, hasApps = allApps.isNotEmpty())
        val submitted = runLocalIo {
            val probe = probePackages(ticket.prevSeq)
            if (ticket.canFastSkip && probe.unchanged) {
                mainHandler.post {
                    if (!isFinishing && !isDestroyed && appRefresh.shouldReorderOnFastSkip(ticket.gen, state.layout)) {
                        applyOrderedApps(preservePkg)
                    }
                }
                return@runLocalIo
            }
            val loaded = try {
                AppRepository.loadAll(applicationContext, wol)
            } catch (t: Throwable) {
                Log.w(TAG, "AppRepository.loadAll failed", t)
                appRefresh.onLoadFailed(ticket.gen)
                return@runLocalIo
            }
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (!appRefresh.commitLoaded(ticket.gen, probe.candidateSeq, wol, state.layout)) return@post
                allApps = loaded
                applyOrderedApps(preservePkg)
            }
        }
        if (!submitted) appRefresh.onLoadFailed(ticket.gen)
    }

    private fun probePackages(prevSeq: Int): ProbeOutcome = try {
        appRefresh.evaluateProbe(prevSeq, packageManager.getChangedPackages(prevSeq.coerceAtLeast(0))?.sequenceNumber)
    } catch (_: Throwable) {
        ProbeOutcome(unchanged = false, candidateSeq = -1)
    }

    private fun applyOrderedApps(preservePkg: String?) {
        appRefresh.commitLayoutApplied(state.layout)
        visibleApps = AppRepository.orderVisible(allApps, state.layout)
        homeView.setApps(visibleApps, state.layout.pinnedPackages.toSet(), preservePkg)
    }

    private fun shiftApp(pkg: String, delta: Int) {
        val shifted = AppOrdering.shiftPackageOrder(visibleApps.map { it.packageName }, state.layout.pinnedPackages, pkg, delta) ?: return
        state = store.updateAppsLayout {
            it.copy(dockOrder = shifted.newDockOrder, pinnedPackages = shifted.newPinnedOrder ?: it.pinnedPackages)
        }
        applyOrderedApps(preservePkg = pkg)
    }

    private fun scheduleNextMinuteTick() {
        mainHandler.removeCallbacks(clockTickTask)
        if (resumed) mainHandler.postDelayed(clockTickTask, computeMinuteTickDelayMs(System.currentTimeMillis()))
    }

    private fun resetAmbientTimer() {
        mainHandler.removeCallbacks(ambientIdleTask)
        if (!resumed || sleepMachine.ambientBlackout) return
        val delay = computeAmbientIdleDelayMs(state.appearance.ambientTimeoutMin)
        if (delay > 0L) mainHandler.postDelayed(ambientIdleTask, delay)
    }

    private fun scheduleNetworkStatusRefresh() {
        mainHandler.removeCallbacks(networkStatusTask)
        if (resumed) mainHandler.postDelayed(networkStatusTask, NETWORK_DEBOUNCE_MS)
    }

    @Suppress("DEPRECATION")
    private fun applyImmersive() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }
}
