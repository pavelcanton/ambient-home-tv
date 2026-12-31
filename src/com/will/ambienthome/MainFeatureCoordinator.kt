package com.will.ambienthome

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.pm.PackageManager
import android.os.*
import android.widget.Toast
import com.will.ambienthome.data.*
import com.will.ambienthome.model.*
import com.will.ambienthome.ui.*
import java.io.File
import java.util.Calendar

/** Координатор интерактивных фич главного экрана Ambient Home 3.2.2. */
internal class MainFeatureCoordinator(
    private val activity: Activity, private val store: LauncherStore, private val mainHandler: Handler,
    private val ioRunner: (() -> Unit) -> Boolean, private val netRunner: (() -> Unit) -> Boolean = ioRunner,
    private val host: Callbacks
) {
    private companion object { const val POST_RECONNECT_REFRESH_MS = 3_500L; const val WOL_COOLDOWN_MS = 1_500L }

    enum class Action { QUICK_CONTROLS, WEATHER, SLEEP_PICKER, WOL }
    enum class Event { AMBIENT_NOW, AUDIO_BLACKOUT, NEXT_WALLPAPER, REFRESH_DAILY_WALLPAPER, WIDGETS_DIRTY, LAUNCH_PACKAGE, REFRESH_NETWORK }

    interface Callbacks {
        fun currentState(): LauncherState; fun currentStatus(): SystemStatus
        fun isNightNow(): Boolean; fun isBlackoutActive(): Boolean
        fun currentDailyWallpaperFile(): File?
        fun onStateMutated(next: LauncherState, refreshApps: Boolean = false)
        fun showDialog(build: (() -> Unit) -> Dialog): Dialog?
        fun onEvent(event: Event, arg: String = "")
        fun onOnlineDataNeeded() {}
    }

    var weatherSnapshot: WeatherSnapshot? = null; private set
    var bootBannerText: String = ""; private set

    private val bootGen = GenerationGate(); private val bootTracker = ColdBootLaunchTracker()
    private val weatherGuard = WeatherSyncGuard(); private val citySearchGen = GenerationGate()
    private val dialogProbeGen = GenerationGate(); private val wifiReconnectGen = GenerationGate()
    private val ejectGate = CoalescedActionGate(); private val saveDailyGate = CoalescedActionGate()
    private val wolGate = CoalescedActionGate(cooldownMs = WOL_COOLDOWN_MS)

    private var weatherSnapshotCfg: WeatherConfig? = null; private var lastWeatherFetchedElapsedMs: Long = 0L
    private var lastWeatherFailureCfg: WeatherConfig? = null; private var lastWeatherFailureElapsedMs: Long = 0L
    private var inFlightWeatherToken: Long = 0L; private var inFlightWeatherCfg: WeatherConfig? = null
    private var inFlightWeatherForce: Boolean = false; private var inFlightWeatherUserInitiated: Boolean = false
    private var pendingForceWeatherFollowup: Boolean = false

    private var awaitingWebRemoteStatus: Boolean = false; private var awaitingNotifPermission: Boolean = false
    private var autoStartNotifPrompted: Boolean = false
    private var pendingWebRemoteStatus: LanWebRemoteService.ServerStatus? = null
    private var ownedStatusListener: ((LanWebRemoteService.ServerStatus) -> Unit)? = null
    private var ownedExactPermListener: ((Boolean) -> Unit)? = null; private var lastExactAlarmsGranted: Boolean? = null
    private var activeWebRemoteDialog: Dialog? = null
    private var bootPendingPkg: String = ""; private var bootPendingLabel: String = ""
    private var bootWaitStartMs: Long = 0L; private var bootCountdownStartMs: Long = 0L
    private var bootWaitingWifi: Boolean = false; private var resumed: Boolean = false
    private var lastBootHasLoadedApps: Boolean = false; private var lastBootResolveLabel: ((String) -> String)? = null

    @Volatile internal var mainPoster: ((Runnable) -> Boolean)? = null; @Volatile internal var mainDelayedPoster: ((Runnable, Long) -> Boolean)? = null
    @Volatile internal var mainCallbacksRemover: ((Runnable) -> Unit)? = null; @Volatile internal var elapsedClockMs: (() -> Long)? = null
    @Volatile internal var uptimeClockMs: (() -> Long)? = null; @Volatile internal var bootIdReader: (() -> String)? = null
    @Volatile internal var weatherFetcher: ((WeatherConfig, Boolean) -> WeatherClient.ForecastFetchResult)? = null
    @Volatile internal var usbVolumesReader: ((Context) -> List<UsbVolumeInfo>)? = null; @Volatile internal var bridgeAvailabilityReader: ((Context) -> Boolean)? = null
    @Volatile internal var pinEnsurer: (() -> String)? = null; @Volatile internal var wifiReconnector: ((Context) -> WifiActionResult)? = null
    @Volatile internal var usbEjector: ((Context, String) -> RootBridgeClient.BridgeResult)? = null; @Volatile internal var storageSettingsOpener: ((Context) -> Boolean)? = null
    @Volatile internal var wolSender: ((WolTarget, String) -> WolSender.WolResult)? = null; @Volatile internal var dailyWallpaperSaver: ((Context, File) -> File?)? = null
    @Volatile internal var sdkIntProvider: (() -> Int)? = null; @Volatile internal var notifPermissionChecker: (() -> Boolean)? = null
    @Volatile internal var notifPermissionRequester: ((Array<String>, Int) -> Unit)? = null
    @Volatile internal var exactAlarmChecker: ((Context) -> Boolean)? = null; @Volatile internal var exactAlarmSettingsOpener: ((Context) -> Boolean)? = null
    @Volatile internal var citySearcher: ((String) -> WeatherClient.CitySearchResult)? = null; @Volatile internal var webRemoteSync: ((Context, Boolean) -> Unit)? = null
    @Volatile internal var webRemoteDialogUpdater: ((Dialog?, Boolean, String, String, String, String) -> Boolean)? = null
    @Volatile internal var toastEmitter: ((String, Boolean) -> Unit)? = null; @Volatile internal var activityAliveCheck: (() -> Boolean)? = null
    @Volatile internal var appContextProvider: (() -> Context)? = null; @Volatile internal var quickControlsDialogBuilder: ((QuickControlState, () -> Unit) -> Dialog)? = null
    @Volatile internal var sleepPickerDialogBuilder: ((Boolean, () -> Unit) -> Dialog)? = null
    @Volatile internal var webRemoteDialogBuilder: ((Boolean, String, String, String, String, () -> Unit) -> Dialog)? = null

    private val weatherRefreshTask = object : Runnable { override fun run() { if (!resumed) return; refreshWeatherIfDue(force = false); scheduleNextWeatherRefresh() } }
    private val postReconnectTask = Runnable { if (resumed && isActivityAlive()) host.onEvent(Event.REFRESH_NETWORK) }
    private val bootTickTask = object : Runnable {
        override fun run() {
            if (!resumed || !isActivityAlive() || bootPendingPkg.isEmpty()) return
            if (host.isBlackoutActive()) { cancelBootAutoLaunch(); return }
            val now = nowUptimeMs()
            if (bootWaitingWifi) {
                if (host.currentStatus().isOnline || BootAutoLaunch.isWifiWaitTimedOut(now - bootWaitStartMs)) { bootWaitingWifi = false; bootCountdownStartMs = now }
                else { bootBannerText = BootAutoLaunch.bannerText(bootPendingLabel, 3, waitingWifi = true); host.onEvent(Event.WIDGETS_DIRTY); postMainDelayed(this, 600L); return }
            }
            val rem = BootAutoLaunch.countdownRemainingSec(now - bootCountdownStartMs)
            if (rem <= 0) { val pkg = bootPendingPkg; cancelBootAutoLaunch(); host.onEvent(Event.LAUNCH_PACKAGE, pkg); return }
            bootBannerText = BootAutoLaunch.bannerText(bootPendingLabel, rem, waitingWifi = false)
            host.onEvent(Event.WIDGETS_DIRTY); postMainDelayed(this, 500L)
        }
    }

    fun onResume(forceWeather: Boolean = false) {
        resumed = true; awaitingNotifPermission = false; attachExactPermListener()
        val exactNow = try { checkExactAlarms(resolveAppContext()) } catch (_: Throwable) { true }
        val prevExact = lastExactAlarmsGranted; lastExactAlarmsGranted = exactNow
        if (prevExact == true && !exactNow && SleepTimerController.currentState().active) toast(SleepTimerController.exactAlarmDisclosure(false), long = true)
        val pending = pendingWebRemoteStatus; pendingWebRemoteStatus = null
        if (pending != null) onWebRemoteStatus(pending)
        else if (awaitingWebRemoteStatus) {
            val err = LanWebRemoteService.lastStartError
            if (LanWebRemoteService.isServerRunning || err.isNotEmpty()) {
                onWebRemoteStatus(LanWebRemoteService.ServerStatus(LanWebRemoteService.isServerRunning, host.currentState().features.webRemote.port, err))
            } else if (ownedStatusListener == null) attachOwnedStatusListener()
        }
        maybeRequestNotifPermission(explicitToggle = false); refreshWeatherIfDue(force = forceWeather); scheduleNextWeatherRefresh()
    }

    internal fun onRequestPermissionsResult(requestCode: Int) {
        if (requestCode == REQ_NOTIF_PERM) {
            val wasAwaiting = awaitingNotifPermission; awaitingNotifPermission = false
            if (wasAwaiting && resumed) lastBootResolveLabel?.let { resolver -> checkColdBootAutoLaunch(lastBootHasLoadedApps, resolver) }
        }
    }

    fun onPause() {
        resumed = false; detachExactPermListener()
        if (!(awaitingNotifPermission && awaitingWebRemoteStatus)) { awaitingWebRemoteStatus = false; pendingWebRemoteStatus = null; detachOwnedStatusListener() }
        val hadBootBanner = bootBannerText.isNotEmpty()
        if (bootPendingPkg.isEmpty()) bootTracker.onCheckAborted(); invalidateTransientState()
        if (hadBootBanner) host.onEvent(Event.WIDGETS_DIRTY)
    }

    fun onDestroy() {
        resumed = false; awaitingNotifPermission = false; awaitingWebRemoteStatus = false; pendingWebRemoteStatus = null
        activeWebRemoteDialog = null; lastBootResolveLabel = null; detachOwnedStatusListener(); detachExactPermListener()
        bootTracker.onCheckAborted(); clearInFlightWeather(); weatherGuard.onDisabled(); invalidateTransientState()
    }

    private fun clearInFlightWeather() {
        inFlightWeatherToken = 0L; inFlightWeatherCfg = null; inFlightWeatherForce = false; inFlightWeatherUserInitiated = false; pendingForceWeatherFollowup = false
    }
    private fun invalidateTransientState() {
        bootGen.invalidate(); citySearchGen.invalidate(); dialogProbeGen.invalidate(); wifiReconnectGen.invalidate()
        ejectGate.invalidate(); saveDailyGate.invalidate(); wolGate.invalidate()
        removeMainCallbacks(weatherRefreshTask); removeMainCallbacks(bootTickTask); removeMainCallbacks(postReconnectTask)
        bootPendingPkg = ""; bootBannerText = ""
    }

    fun checkColdBootAutoLaunch(hasLoadedApps: Boolean = true, resolveLabel: (String) -> String) {
        lastBootHasLoadedApps = hasLoadedApps; lastBootResolveLabel = resolveLabel
        if (awaitingNotifPermission) return
        val cfg = host.currentState().features.bootAutoLaunch
        if (!bootTracker.shouldCheck(cfg.enabled, cfg.packageName, hasLoadedApps, resumed)) return
        val token = bootTracker.beginCheck(); val gen = bootGen.next()
        val submitted = try {
            ioRunner {
                try {
                    val bootId = bootIdReader?.invoke() ?: SystemStatusHelper.readBootId()
                    if (!BootAutoLaunch.shouldTrigger(bootId, cfg)) {
                        if (!postMain { if (bootGen.isCurrent(gen)) bootTracker.onCheckNotDue(token) else bootTracker.onCheckAborted(token) }) bootTracker.onCheckAborted(token)
                        return@ioRunner
                    }
                    val posted = postMain {
                        val liveCfg = host.currentState().features.bootAutoLaunch
                        val canRun = !awaitingNotifPermission && isActivityAlive() && bootGen.isCurrent(gen) &&
                            bootTracker.canStartCountdown(token, liveCfg.enabled, liveCfg.packageName, resumed, host.isBlackoutActive()) &&
                            BootAutoLaunch.shouldTrigger(bootId, liveCfg)
                        if (!canRun) {
                            if (!awaitingNotifPermission && bootId.isNotEmpty() && liveCfg.lastHandledBootId == bootId) bootTracker.onCheckNotDue(token)
                            else bootTracker.onCheckAborted(token)
                            return@postMain
                        }
                        if (!bootTracker.onCountdownStarted(token)) return@postMain
                        val (updated, stamped) = stampHandledBootId(bootId)
                        host.onStateMutated(updated, refreshApps = false)
                        val livePkg = updated.features.bootAutoLaunch.packageName
                        if (!stamped || !updated.features.bootAutoLaunch.enabled || livePkg.isBlank()) return@postMain
                        bootPendingPkg = livePkg; bootPendingLabel = resolveLabel(livePkg)
                        bootWaitStartMs = nowUptimeMs(); bootWaitingWifi = !host.currentStatus().isOnline
                        bootCountdownStartMs = bootWaitStartMs; postMain(bootTickTask)
                    }
                    if (!posted) bootTracker.onCheckAborted(token)
                } catch (_: Throwable) { bootTracker.onCheckAborted(token) }
            }
        } catch (_: Throwable) { false }
        if (!submitted) bootTracker.onCheckAborted(token)
    }

    private fun stampHandledBootId(bootId: String): Pair<LauncherState, Boolean> {
        var stamped = false
        val next = store.updateFeatures { f ->
            if (!BootAutoLaunch.shouldTrigger(bootId, f.bootAutoLaunch)) f else { stamped = true; f.copy(bootAutoLaunch = f.bootAutoLaunch.copy(lastHandledBootId = bootId)) }
        }
        return next to stamped
    }
    fun cancelBootAutoLaunch(): Boolean {
        if (bootPendingPkg.isEmpty()) return false
        bootTracker.onUserCancelled(); bootGen.invalidate(); bootPendingPkg = ""; bootBannerText = ""; removeMainCallbacks(bootTickTask)
        host.onEvent(Event.WIDGETS_DIRTY); return true
    }
    fun perform(action: Action) = when (action) {
        Action.QUICK_CONTROLS -> openQuickControls(); Action.WEATHER -> openWeatherDialog(); Action.SLEEP_PICKER -> openSleepPicker(); Action.WOL -> triggerWol()
    }

    private fun scheduleNextWeatherRefresh() {
        removeMainCallbacks(weatherRefreshTask)
        val cfg = host.currentState().features.weather; if (!resumed || !cfg.isConfigured) return
        val now = nowElapsedMs()
        val fallback = computeNextWeatherRefreshDelayMs(WeatherClient.REFRESH_TTL_MS, if (weatherSnapshotCfg == cfg) lastWeatherFetchedElapsedMs else 0L, now)
        postMainDelayed(weatherRefreshTask, resolveWeatherRefreshDelayMs(cfg, now, lastWeatherFailureElapsedMs, lastWeatherFailureCfg, fallback))
    }

    private fun clearDisabledWeatherState(notifyWidgets: Boolean) {
        clearInFlightWeather(); weatherGuard.onDisabled(); removeMainCallbacks(weatherRefreshTask)
        val hadSnap = weatherSnapshot != null
        weatherSnapshot = null; weatherSnapshotCfg = null
        lastWeatherFetchedElapsedMs = 0L; lastWeatherFailureElapsedMs = 0L; lastWeatherFailureCfg = null
        syncSolarScheduleFromSnapshot(null)
        if (notifyWidgets && hadSnap) host.onEvent(Event.WIDGETS_DIRTY)
    }

    internal fun syncSolarScheduleFromSnapshot(snap: WeatherSnapshot?) {
        val cur = host.currentState()
        if (resolveNightWithWeatherSolar(cur.features.weather, cur.features.night, snap) == cur.features.night) return
        var changed = false
        val next = store.updateFeatures { f ->
            val target = resolveNightWithWeatherSolar(f.weather, f.night, snap)
            if (target == f.night) f else { changed = true; f.copy(night = target) }
        }
        if (changed) host.onStateMutated(next, refreshApps = false)
    }

    fun refreshWeatherIfDue(force: Boolean) = refreshWeatherIfDue(force, userInitiated = false)

    fun refreshWeatherIfDue(force: Boolean, userInitiated: Boolean) {
        val cfg = host.currentState().features.weather
        if (!cfg.isConfigured) { clearDisabledWeatherState(notifyWidgets = true); return }
        val cached = WeatherClient.getCached(cfg)
        if (cached != null) {
            if (weatherSnapshot != cached || weatherSnapshotCfg != cfg) { weatherSnapshot = cached; weatherSnapshotCfg = cfg; host.onEvent(Event.WIDGETS_DIRTY) }
            syncSolarScheduleFromSnapshot(cached)
        } else {
            val sc = weatherSnapshotCfg
            if (weatherGuard.shouldEvictCachedOnSwitch(weatherSnapshot?.cityName, cfg, false, sc?.latitude ?: Double.NaN, sc?.longitude ?: Double.NaN)) {
                weatherSnapshot = null; weatherSnapshotCfg = null; host.onEvent(Event.WIDGETS_DIRTY)
            }
        }
        if (inFlightWeatherToken != 0L && weatherGuard.isCurrent(inFlightWeatherToken) && inFlightWeatherCfg == cfg) {
            if (userInitiated && !inFlightWeatherUserInitiated) { inFlightWeatherUserInitiated = true; toast("Обновление погоды…") }
            if (force && !inFlightWeatherForce) pendingForceWeatherFollowup = true
            return
        }
        val nowMs = nowElapsedMs()
        if (!force) {
            if (WeatherClient.isInFailureBackoff(cfg, nowMs)) { host.onOnlineDataNeeded(); return }
            if (!WeatherClient.isStale(cfg, nowMs)) return
        }
        if (userInitiated) toast("Обновление погоды…")
        val token = weatherGuard.beginFetch()
        inFlightWeatherToken = token; inFlightWeatherCfg = cfg
        inFlightWeatherForce = force; inFlightWeatherUserInitiated = userInitiated; pendingForceWeatherFollowup = false
        val submitted = try {
            netRunner {
                val res = try { weatherFetcher?.invoke(cfg, force) ?: WeatherClient.fetchForecastDetailed(cfg, force) }
                catch (_: Throwable) { WeatherClient.ForecastFetchResult(null, false, false, WeatherClient.ForecastFailureReason.NETWORK) }
                val posted = postMain { applyWeatherFetchResult(token, cfg, userInitiated, res) }
                if (!posted && inFlightWeatherToken == token) clearInFlightWeather()
            }
        } catch (_: Throwable) { false }
        if (!submitted) {
            if (inFlightWeatherToken == token) clearInFlightWeather()
            lastWeatherFailureElapsedMs = nowElapsedMs(); lastWeatherFailureCfg = cfg
            scheduleNextWeatherRefresh(); host.onOnlineDataNeeded()
            if (userInitiated) toast("Не удалось обновить погоду")
        }
    }

    private fun applyWeatherFetchResult(token: Long, cfg: WeatherConfig, fallbackUserInitiated: Boolean, res: WeatherClient.ForecastFetchResult) {
        val ownsFlight = inFlightWeatherToken == token
        val wantFeedback = if (ownsFlight) inFlightWeatherUserInitiated else fallbackUserInitiated
        val wantForceFollowup = ownsFlight && pendingForceWeatherFollowup
        if (ownsFlight) clearInFlightWeather()
        if (!isActivityAlive() || !weatherGuard.canApplyResult(token, cfg, host.currentState().features.weather)) return
        if (wantForceFollowup && !res.isFresh) { refreshWeatherIfDue(force = true, userInitiated = wantFeedback); return }
        when {
            res.isFresh && res.snapshot != null -> {
                weatherSnapshot = res.snapshot; weatherSnapshotCfg = cfg
                lastWeatherFetchedElapsedMs = nowElapsedMs(); lastWeatherFailureElapsedMs = 0L; lastWeatherFailureCfg = null
                syncSolarScheduleFromSnapshot(res.snapshot); scheduleNextWeatherRefresh(); host.onEvent(Event.WIDGETS_DIRTY)
                if (wantFeedback) toast("Погода обновлена")
            }
            res.failureReason == WeatherClient.ForecastFailureReason.NONE -> {
                res.snapshot?.let { snap ->
                    if (weatherSnapshot != snap || weatherSnapshotCfg != cfg) { weatherSnapshot = snap; weatherSnapshotCfg = cfg; host.onEvent(Event.WIDGETS_DIRTY) }
                    syncSolarScheduleFromSnapshot(snap)
                    if (wantFeedback) toast("Погода актуальна")
                }
            }
            else -> {
                res.snapshot?.let { snap ->
                    if (weatherSnapshot == null) { weatherSnapshot = snap; weatherSnapshotCfg = cfg; host.onEvent(Event.WIDGETS_DIRTY) }
                    syncSolarScheduleFromSnapshot(snap)
                }
                if (res.failureReason != WeatherClient.ForecastFailureReason.BACKOFF) { lastWeatherFailureElapsedMs = nowElapsedMs(); lastWeatherFailureCfg = cfg }
                scheduleNextWeatherRefresh()
                if (res.failureReason != WeatherClient.ForecastFailureReason.CANCELLED && res.failureReason != WeatherClient.ForecastFailureReason.NOT_CONFIGURED) host.onOnlineDataNeeded()
                if (wantFeedback) toast(res.errorMessageRu.ifEmpty { "Не удалось обновить погоду" })
            }
        }
    }

    internal fun triggerWol() {
        val token = wolGate.tryBegin(nowElapsedMs()); if (token == 0L) return
        val target = host.currentState().features.wol; val localIp = host.currentStatus().ip
        val submitted = try {
            netRunner {
                val res = try { wolSender?.invoke(target, localIp) ?: WolSender.send(target, localIp) } catch (_: Throwable) { WolSender.WolResult(false, "Не удалось отправить WOL") }
                if (!postMain { if (wolGate.finish(token, nowElapsedMs()) && resumed && isActivityAlive()) toast(res.message) }) wolGate.abort(token)
            }
        } catch (_: Throwable) { false }
        if (!submitted) wolGate.abort(token)
    }

    internal fun openQuickControls() {
        val gen = dialogProbeGen.next(); val appCtx = resolveAppContext()
        val initialPin = host.currentState().features.webRemote.pin
        ioRunner {
            val ensuredPin = if (isValidWebRemotePin(initialPin)) initialPin else (pinEnsurer?.invoke() ?: LanWebRemoteService.ensurePinGenerated(store))
            val usbVolumes = usbVolumesReader?.invoke(appCtx) ?: AudioDeviceObserver.listExternalUsbVolumes(appCtx)
            val exactOk = checkExactAlarms(appCtx)
            postMain {
                if (!resumed || !isActivityAlive() || !dialogProbeGen.isCurrent(gen)) return@postMain
                lastExactAlarmsGranted = exactOk
                val st = syncMergedPin(host.currentState(), ensuredPin); val sleep = SleepTimerController.currentState()
                val effNight = resolveNightWithWeatherSolar(st.features.weather, st.features.night, weatherSnapshot)
                val rawErr = if (!LanWebRemoteService.isServerRunning) LanWebRemoteService.lastStartError else ""
                val qc = QuickControlState(
                    NightSchedule.describeStatus(effNight, host.isNightNow()), formatSleepLabel(sleep, exactOk),
                    st.features.webRemote.enabled, formatWebRemoteUrl(host.currentStatus().ip, st.features.webRemote.port),
                    mergeEnsuredPin(st.features.webRemote.pin, ensuredPin), usbVolumes, st.appearance.wallpaperLocked,
                    host.currentDailyWallpaperFile() != null, localizeWebRemoteErrorHint(rawErr, st.features.webRemote.port)
                )
                host.showDialog { onDismiss ->
                    quickControlsDialogBuilder?.invoke(qc, onDismiss) ?: TvDialogs.showQuickControls(activity, qc, onDismiss, buildQuickControlsListener())
                }
            }
        }
    }

    private fun buildQuickControlsListener(): TvDialogs.QuickControlsListener = object : TvDialogs.QuickControlsListener {
        override fun onAmbientNow() = host.onEvent(Event.AMBIENT_NOW)
        override fun onAudioBlackout() = host.onEvent(Event.AUDIO_BLACKOUT)
        override fun onNextWallpaper() = host.onEvent(Event.NEXT_WALLPAPER)
        override fun onToggleWallpaperLock(): Boolean = toggleWallpaperLock()
        override fun onSaveDailyToCustom(onResult: (Boolean) -> Unit) = saveDailyWallpaper(onResult)
        override fun onToggleNight(): Boolean = toggleNightMode()
        override fun onOpenSleepTimer() = openSleepPicker()
        override fun onOpenWebRemote() = openWebRemoteDialog()
        override fun onReconnectWifi() = reconnectWifi()
        override fun onEjectUsb(vol: UsbVolumeInfo) = ejectUsb(vol)
    }

    private fun openWeatherDialog() {
        dialogProbeGen.invalidate(); val snap = weatherSnapshot ?: run { openCityPicker(); return }
        host.showDialog { onDismiss -> WeatherForecastDialog.show(activity, snap, { refreshWeatherIfDue(force = true, userInitiated = true) }, { openCityPicker() }, onDismiss) }
    }

    internal fun openSleepPicker() {
        val gen = dialogProbeGen.next(); val appCtx = resolveAppContext()
        ioRunner {
            val bridgeOk = bridgeAvailabilityReader?.invoke(appCtx) ?: RootBridgeClient.isAvailable(appCtx)
            val exactOk = checkExactAlarms(appCtx)
            postMain {
                if (!resumed || !isActivityAlive() || !dialogProbeGen.isCurrent(gen)) return@postMain
                lastExactAlarmsGranted = exactOk
                val st = host.currentState(); val notice = SleepTimerController.exactAlarmDisclosure(exactOk)
                host.showDialog { onDismiss ->
                    sleepPickerDialogBuilder?.invoke(bridgeOk, onDismiss) ?: showSharedSleepPickerDialog(
                        activity, appCtx, store, st.features.sleepHdmiOff, bridgeOk, exactOk, notice, onDismiss,
                        { host.onStateMutated(it) }, { openSleepPicker() }, { openExactAlarmSettingsSafe() }, { toast(it) }, null
                    )
                }
            }
        }
    }

    private fun openCityPicker() {
        dialogProbeGen.invalidate(); val cur = host.currentState().features.weather.cityName
        host.showDialog { onDismiss ->
            FeatureDialogs.showCityPicker(
                activity, WeatherClient.RU_CITY_PRESETS, cur,
                onPick = { city -> citySearchGen.invalidate(); host.onStateMutated(store.updateFeatures { it.copy(weather = WeatherConfig(city.name, city.lat, city.lon)) }); refreshWeatherIfDue(force = true) },
                onSearchPrompt = { openCitySearchInput() },
                onDisable = {
                    citySearchGen.invalidate(); clearDisabledWeatherState(notifyWidgets = false)
                    host.onStateMutated(store.updateFeatures { f -> f.copy(weather = WeatherConfig(), night = f.night.copy(sunriseMin = NightConfig.UNSET_SOLAR_MIN, sunsetMin = NightConfig.UNSET_SOLAR_MIN)) })
                },
                onDismiss = onDismiss
            )
        }
    }

    private fun openCitySearchInput() {
        dialogProbeGen.invalidate()
        host.showDialog { onDismiss -> FeatureDialogs.showTextInput(activity, "Поиск города", "Например: Москва или Казань", host.currentState().features.weather.cityName, { searchCityAsync(it) }, onDismiss) }
    }

    internal fun searchCityAsync(raw: String) {
        val query = validateCitySearchQuery(raw) ?: run { toast("Введите минимум 2 символа"); return }
        toast("Поиск города…"); val searchToken = citySearchGen.next()
        netRunner {
            val res = citySearcher?.invoke(query) ?: WeatherClient.searchCityDetailed(query)
            postMain {
                if (!resumed || !isActivityAlive() || !citySearchGen.isCurrent(searchToken)) return@postMain
                applyCitySearchResult(query, res, store, { host.onStateMutated(it) }, { toast(it) }) { refreshWeatherIfDue(force = true) }
            }
        }
    }

    internal fun openWebRemoteDialog() {
        val st = host.currentState()
        if (isValidWebRemotePin(st.features.webRemote.pin)) { dialogProbeGen.invalidate(); showWebRemoteDialogWithPin(st, st.features.webRemote.pin); return }
        val gen = dialogProbeGen.next()
        ioRunner {
            val ensuredPin = pinEnsurer?.invoke() ?: LanWebRemoteService.ensurePinGenerated(store)
            postMain {
                if (!resumed || !isActivityAlive() || !dialogProbeGen.isCurrent(gen)) return@postMain
                val synced = syncMergedPin(host.currentState(), ensuredPin)
                showWebRemoteDialogWithPin(synced, mergeEnsuredPin(synced.features.webRemote.pin, ensuredPin))
            }
        }
    }

    private fun showWebRemoteDialogWithPin(st: LauncherState, pin: String) {
        val url = formatWebRemoteUrl(host.currentStatus().ip, st.features.webRemote.port); val ssid = host.currentStatus().ssid
        val startErr = if (!LanWebRemoteService.isServerRunning) localizeWebRemoteErrorHint(LanWebRemoteService.lastStartError, st.features.webRemote.port) else ""
        val shown = showTrackedDialog({ activeWebRemoteDialog }, { activeWebRemoteDialog = it }, { host.showDialog(it) }) { wrappedDismiss ->
            webRemoteDialogBuilder?.invoke(st.features.webRemote.enabled, url, pin, ssid, startErr, wrappedDismiss) ?: FeatureDialogs.showWebRemoteInfo(
                ctx = activity, enabled = st.features.webRemote.enabled, url = url, pin = pin, ssid = ssid, startError = startErr,
                onToggleEnabled = { toggleWebRemoteFromDialog() },
                onRotatePin = { val newPin = LauncherStore.generatePin(); host.onStateMutated(store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(pin = newPin)) }); toast("Новый PIN: $newPin"); openWebRemoteDialog() },
                onDismiss = wrappedDismiss, onOpenWifiSettings = { AppRepository.openWifiSettings(activity) }
            )
        }
        if (shown != null && st.features.webRemote.enabled && !LanWebRemoteService.isServerRunning && startErr.isEmpty() && ownedStatusListener == null) {
            awaitingWebRemoteStatus = true; attachOwnedStatusListener()
        }
    }

    internal fun toggleWebRemoteFromDialog() {
        val next = store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = !f.webRemote.enabled)) }
        if (next.features.webRemote.enabled) {
            maybeRequestNotifPermission(explicitToggle = true, webRemoteEnabled = true)
            awaitingWebRemoteStatus = true; pendingWebRemoteStatus = null; attachOwnedStatusListener()
        } else { awaitingWebRemoteStatus = false; awaitingNotifPermission = false; pendingWebRemoteStatus = null; detachOwnedStatusListener() }
        webRemoteSync?.invoke(resolveAppContext(), next.features.webRemote.enabled) ?: LanWebRemoteService.syncRunning(resolveAppContext(), next.features.webRemote.enabled)
        host.onStateMutated(next)
        toast(if (next.features.webRemote.enabled) "Запуск Web-пульта…" else "Web-пульт выключен"); openWebRemoteDialog()
    }

    internal fun maybeRequestNotifPermission(explicitToggle: Boolean, webRemoteEnabled: Boolean = host.currentState().features.webRemote.enabled) {
        val sdk = sdkIntProvider?.invoke() ?: Build.VERSION.SDK_INT; if (sdk < 33) return
        val granted = try { notifPermissionChecker?.invoke() ?: (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) } catch (_: Throwable) { true }
        if (!shouldRequestNotifPermissionForWebRemote(sdk, webRemoteEnabled, granted, autoStartNotifPrompted, host.isBlackoutActive(), explicitToggle)) return
        autoStartNotifPrompted = true; awaitingNotifPermission = true
        val perms = arrayOf(Manifest.permission.POST_NOTIFICATIONS)
        try { notifPermissionRequester?.invoke(perms, REQ_NOTIF_PERM) ?: activity.requestPermissions(perms, REQ_NOTIF_PERM) }
        catch (t: Throwable) { awaitingNotifPermission = false; logAppWarn("requestPermissions(POST_NOTIFICATIONS) failed", t) }
    }

    internal fun toggleNightMode(): Boolean {
        val cal = Calendar.getInstance(); val hour = cal.get(Calendar.HOUR_OF_DAY); val minute = cal.get(Calendar.MINUTE)
        var enabledNow = false; val snap = weatherSnapshot
        val next = store.updateFeatures { f ->
            val eff = resolveNightWithWeatherSolar(f.weather, f.night, snap)
            val target = if (NightSchedule.isNightActive(hour, minute, eff)) NightMode.OFF else NightMode.ON
            enabledNow = (target == NightMode.ON); f.copy(night = eff.copy(mode = target))
        }
        host.onStateMutated(next)
        toast(if (enabledNow) "Ночной кино-режим включён" else "Ночной кино-режим выключен")
        return enabledNow
    }

    private fun toggleWallpaperLock(): Boolean {
        val next = store.updateAppearance { it.copy(wallpaperLocked = !it.wallpaperLocked) }
        host.onStateMutated(next)
        toast(if (next.appearance.wallpaperLocked) "Автосмена обоев на паузе" else "Автосмена обоев возобновлена")
        return next.appearance.wallpaperLocked
    }

    internal fun saveDailyWallpaper(onResult: (Boolean) -> Unit = {}) {
        val file = host.currentDailyWallpaperFile() ?: run { onResult(false); return }
        val token = saveDailyGate.tryBegin(nowElapsedMs()); if (token == 0L) { onResult(false); return }
        val appCtx = resolveAppContext()
        val submitted = try {
            ioRunner {
                val saved = try { dailyWallpaperSaver?.invoke(appCtx, file) ?: WallpaperRepository.saveDailyToCustom(appCtx, file) } catch (_: Throwable) { null }
                val posted = postMain {
                    if (!saveDailyGate.finish(token, nowElapsedMs())) { onResult(false); return@postMain }
                    if (resumed && isActivityAlive()) toast(if (saved != null) "Фото дня сохранено в «Свои обои»" else "Не удалось сохранить фото дня")
                    onResult(saved != null)
                }
                if (!posted) saveDailyGate.abort(token)
            }
        } catch (_: Throwable) { false }
        if (!submitted) { saveDailyGate.abort(token); onResult(false) }
    }

    internal fun reconnectWifi() {
        toast("Переподключение Wi-Fi…"); val gen = wifiReconnectGen.next()
        removeMainCallbacks(postReconnectTask); val appCtx = resolveAppContext()
        ioRunner {
            val res = wifiReconnector?.invoke(appCtx) ?: SystemStatusHelper.softReconnectWifi(appCtx)
            postMain {
                if (!resumed || !isActivityAlive() || !wifiReconnectGen.isCurrent(gen)) return@postMain
                toast(res.message, long = true); removeMainCallbacks(postReconnectTask)
                postMainDelayed(postReconnectTask, POST_RECONNECT_REFRESH_MS)
            }
        }
    }

    internal fun ejectUsb(vol: UsbVolumeInfo) {
        val token = ejectGate.tryBegin(nowElapsedMs()); if (token == 0L) return
        val appCtx = resolveAppContext()
        val submitted = try {
            ioRunner {
                val res = try { usbEjector?.invoke(appCtx, vol.id) ?: RootBridgeClient.sendEject(appCtx, vol.id) } catch (_: Throwable) { RootBridgeClient.BridgeResult(false, "eject_failed") }
                val posted = postMain {
                    if (!ejectGate.finish(token, nowElapsedMs()) || !resumed || !isActivityAlive()) return@postMain
                    if (res.ok) toast("USB безопасно извлечён: ${vol.label}")
                    else if (!(storageSettingsOpener?.invoke(activity) ?: AudioDeviceObserver.openStorageSettings(activity))) toast("Не удалось открыть настройки хранилища")
                }
                if (!posted) ejectGate.abort(token)
            }
        } catch (_: Throwable) { false }
        if (!submitted) ejectGate.abort(token)
    }

    internal fun onWebRemoteStatus(st: LanWebRemoteService.ServerStatus) {
        if (!awaitingWebRemoteStatus || !isActivityAlive()) return
        val cur = host.currentState().features.webRemote
        if (isTransientStoppedWebRemoteStatus(cur.enabled, st)) return
        val err = if (st.running) "" else localizeWebRemoteErrorHint(st.error, st.port.takeIf { it > 0 } ?: cur.port)
        activeWebRemoteDialog?.let { dlg ->
            val u = formatWebRemoteUrl(host.currentStatus().ip, cur.port); val s = host.currentStatus().ssid
            val rebound = webRemoteDialogUpdater?.invoke(dlg, cur.enabled, u, cur.pin, s, err) ?: FeatureDialogs.updateWebRemoteInfo(dlg, cur.enabled, u, cur.pin, s, err)
            if (!rebound && resumed && err.isNotEmpty()) openWebRemoteDialog()
        }
        if (!resumed) { pendingWebRemoteStatus = st; return }
        awaitingWebRemoteStatus = false; pendingWebRemoteStatus = null; detachOwnedStatusListener()
        if (st.running) toast("Web-пульт запущен (:${st.port})") else if (err.isNotEmpty()) toast("Web-пульт: $err", long = true)
    }

    private fun attachOwnedStatusListener() { val l: (LanWebRemoteService.ServerStatus) -> Unit = { st -> postMain { onWebRemoteStatus(st) } }; ownedStatusListener = l; WebRemoteStatusSlot.attach(l) }
    private fun detachOwnedStatusListener() { val old = ownedStatusListener ?: return; ownedStatusListener = null; WebRemoteStatusSlot.detach(old) }
    private fun checkExactAlarms(appCtx: Context): Boolean = exactAlarmChecker?.invoke(appCtx) ?: SleepTimerController.canScheduleExactAlarms(appCtx)
    private fun openExactAlarmSettingsSafe(): Boolean = exactAlarmSettingsOpener?.invoke(activity) ?: SleepTimerController.openExactAlarmSettings(activity)
    private fun onExactAlarmPermChanged(granted: Boolean) {
        if (!resumed || !isActivityAlive()) return
        lastExactAlarmsGranted = granted
        if (!granted && SleepTimerController.currentState().active) toast(SleepTimerController.exactAlarmDisclosure(false), long = true)
        host.onEvent(Event.WIDGETS_DIRTY)
    }
    private fun attachExactPermListener() {
        if (ownedExactPermListener != null) return
        val l: (Boolean) -> Unit = { g -> postMain { onExactAlarmPermChanged(g) } }
        ownedExactPermListener = l; ExactAlarmPermSlot.attach(l)
    }
    private fun detachExactPermListener() { val old = ownedExactPermListener ?: return; ownedExactPermListener = null; ExactAlarmPermSlot.detach(old) }

    private fun syncMergedPin(st: LauncherState, ensuredPin: String): LauncherState {
        val merged = mergeEnsuredPin(st.features.webRemote.pin, ensuredPin)
        if (merged == st.features.webRemote.pin) return st
        return st.copy(features = st.features.copy(webRemote = st.features.webRemote.copy(pin = merged))).also { host.onStateMutated(it, refreshApps = false) }
    }

    internal fun showToast(msg: String, long: Boolean = false) = toast(msg, long)
    private fun toast(msg: String, long: Boolean = false) {
        if (!resumed || !isActivityAlive()) return
        toastEmitter?.let { it(msg, long); return }
        try { Toast.makeText(resolveAppContext(), msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
    }

    private fun nowElapsedMs(): Long = elapsedClockMs?.invoke() ?: SystemClock.elapsedRealtime()
    private fun nowUptimeMs(): Long = uptimeClockMs?.invoke() ?: SystemClock.uptimeMillis()
    private fun isActivityAlive(): Boolean = activityAliveCheck?.invoke() ?: (!activity.isFinishing && !activity.isDestroyed)
    private fun resolveAppContext(): Context = appContextProvider?.invoke() ?: activity.applicationContext
    private fun postMain(block: () -> Unit): Boolean = postMain(Runnable { block() })
    private fun postMain(r: Runnable): Boolean = mainPoster?.invoke(r) ?: try { mainHandler.post(r) } catch (_: Throwable) { false }
    private fun postMainDelayed(r: Runnable, delayMs: Long) { mainDelayedPoster?.invoke(r, delayMs) ?: try { mainHandler.postDelayed(r, delayMs) } catch (_: Throwable) {} }
    private fun removeMainCallbacks(r: Runnable) { mainCallbacksRemover?.invoke(r) ?: try { mainHandler.removeCallbacks(r) } catch (_: Throwable) {} }
}
