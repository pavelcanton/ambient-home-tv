package com.will.ambienthome

import android.content.*
import android.hardware.display.DisplayManager
import android.media.*
import android.net.*
import android.net.wifi.*
import android.os.*
import android.provider.Settings
import android.util.Log
import android.view.*
import com.will.ambienthome.data.*
import com.will.ambienthome.model.*
import java.io.File
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.roundToInt

/** Реализация [LanWebRemoteRouter.Backend] для локального LAN Web-пульта Ambient Home 3.2.2 (`data/` = 15/15, 0 циклов). */
internal class LanWebRemoteBackend(
    private val appCtx: Context, private val store: LauncherStore, private val mainHandler: Handler,
    private val notifyUiEvent: (RemoteEvent) -> Boolean,
    private val onWebRemoteConfigChanged: (Boolean) -> Unit = {},
    private val balEligibleCheck: () -> Boolean = { checkBalEligible(appCtx) }
) : LanWebRemoteRouter.Backend {

    internal class LiteNetSnap(val isActive: Boolean, val hasWifi: Boolean, val hasEthernet: Boolean, val isVpn: Boolean, val hasNotVpn: Boolean, val transportRssi: Int?)

    private val pasteLock = ReentrantLock(); private val screenshotLock = ReentrantLock(); private val geocodeGate = Semaphore(1)
    private val dailyRefreshInFlight = AtomicBoolean(false); private val isShutDown = AtomicBoolean(false)
    private val pendingHomeLock = Any(); private val pendingHomeTasks = ArrayList<Runnable>()
    private val pendingConfigSyncTask = Runnable { if (!isShutDown.get()) onWebRemoteConfigChanged(store.readState().features.webRemote.enabled) }
    private val defaultSendPaste: (Context, String) -> Pair<RootBridgeClient.BridgeResult, Boolean> = { ctx, nonce -> RootBridgeClient.sendPaste(ctx, nonce) to true }

    @Volatile private var cachedHtml: ByteArray? = null
    @Volatile private var lastScreenshotMs: Long = Long.MIN_VALUE
    @Volatile private var cachedTorrInstalled: Boolean = false
    @Volatile private var cachedTorrInstalledAtMs: Long = Long.MIN_VALUE
    @Volatile private var activeDailyThread: Thread? = null

    internal var procRoot: File = File("/"); internal var sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }
    internal var fileKeyReader: (Path, BasicFileAttributes) -> Any? = { _, a -> a.fileKey() }
    internal var wifiNetworksReader: (() -> Pair<List<LiteNetSnap>, () -> Int?>)? = null
    internal var audioStreamOps: Triple<() -> Pair<Int, Int>, () -> Boolean, (Int) -> Unit>? = null
    internal var nowHourMinuteProvider: () -> Pair<Int, Int> = { Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) to it.get(Calendar.MINUTE) } }
    internal var bootIdReader: (() -> String)? = null; internal var dailyRefreshRunner: ((() -> Unit) -> Boolean)? = null
    internal var dailyWallpaperRefresher: (Context) -> Boolean = { ctx -> OnlineWallpaperProvider.refreshIfDue(ctx, force = true) }
    internal var postOnMain: (Runnable) -> Boolean = { r -> quiet { mainHandler.post(r) } ?: false }
    internal var postDelayedOnMain: (Runnable, Long) -> Boolean = { r, d -> quiet { mainHandler.postDelayed(r, d) } ?: false }
    internal var removeMainCallbacks: (Runnable) -> Unit = { r -> quiet { mainHandler.removeCallbacks(r) } }
    internal var clipboardWriter: (String) -> Boolean = { writeClipboardOnMain(it) }
    internal var clipboardSyncTimeoutMs: Long = CLIPBOARD_SYNC_TIMEOUT_MS
    internal var pasteLockTimeoutMs: Long = PASTE_LOCK_TIMEOUT_MS; internal var pasteAckTimeoutMs: Long = PASTE_ACK_TIMEOUT_MS
    internal var sendPasteCommand: (Context, String) -> Pair<RootBridgeClient.BridgeResult, Boolean> = defaultSendPaste
    internal var displayModesProvider: (() -> List<Triple<Int, Int, Float>>)? = null
    internal var nowPlayingReader: () -> NowPlayingState? = { MediaSessionBridge.readNowPlaying(appCtx) }
    internal var mediaSessionDispatcher: (String) -> Boolean? = { MediaSessionBridge.dispatchMediaAction(appCtx, it, allowFallbackKey = false).takeIf { ok -> ok } }
    internal var audioMediaKeyDispatcher: (Int, String) -> Pair<Boolean, String> = { code, okCode -> if (MediaSessionBridge.dispatchFallbackMediaKey(appCtx, code)) true to okCode else false to "audio_unavailable" }

    fun shutdown() {
        cancelPendingHomeTasks(markShutDown = true); safeRemoveCallbacks(pendingConfigSyncTask)
        quiet { activeDailyThread?.interrupt() }; activeDailyThread = null
        if (screenshotLock.tryLock()) try { cleanupScreenshotDir(safeFilesDir(), null) } finally { screenshotLock.unlock() }
    }
    private fun drainPendingHomeTasksLocked(): List<Runnable> = if (pendingHomeTasks.isEmpty()) emptyList() else ArrayList(pendingHomeTasks).also { pendingHomeTasks.clear() }
    private fun cancelPendingHomeTasks(markShutDown: Boolean = false) {
        val snap = synchronized(pendingHomeLock) { if (markShutDown) isShutDown.set(true); drainPendingHomeTasksLocked() }
        for (r in snap) safeRemoveCallbacks(r)
    }
    fun trackPendingHomeTaskForTest(r: Runnable) { synchronized(pendingHomeLock) { if (!isShutDown.get()) pendingHomeTasks.add(r) } }
    fun pendingHomeTaskCount(): Int = synchronized(pendingHomeLock) { pendingHomeTasks.size }
    private fun safeRemoveCallbacks(r: Runnable) { quiet { removeMainCallbacks(r) } }
    private fun safePostDelayed(r: Runnable, delayMs: Long): Boolean = quiet { postDelayedOnMain(r, delayMs) } ?: false

    override fun currentPin(): String = store.readWebRemotePin()
    override fun htmlShell(): ByteArray = cachedHtml ?: try {
        appCtx.resources.openRawResource(R.raw.web_remote).use { it.readBytes() }.also { cachedHtml = it }
    } catch (t: Throwable) { logWarn("Failed to read web_remote.html", t); "<!doctype html><html><body>Ambient Home Remote</body></html>".toByteArray(Charsets.UTF_8) }

    override fun statusJson(): Map<String, Any?> {
        val st = store.readState()
        val diag = safeCollect("diagnostics", EMPTY_DIAG) { SystemStatusHelper.readDiagnostics(appCtx, probeTorrServe = true) }
        cachedTorrInstalled = diag.torrServeInstalled; cachedTorrInstalledAtMs = LanWebRemoteRouter.monotonicClockMs()
        val bridgeErr = safeCollect<String?>("bridge", "bridge_io_error") { RootBridgeClient.probeAvailabilityError(appCtx) }
        val weather = safeCollect("weather", null) { WeatherClient.getCached(st.features.weather) }
        val effNight = safeCollect("effNight", st.features.night) { enrichNight(st.features.weather, st.features.night, weather) }
        val nightNow = safeCollect("night", false) { isNightNow(effNight) }
        val (sunriseStr, sunsetStr) = resolveSolarStrings(effNight, weather)
        val sleep = safeCollect("sleep", SleepTimerState()) { SleepTimerController.currentState() }
        val rawApps = safeCollect("rawApps", emptyList()) { AppRepository.loadLightweight(appCtx, st.features.wol) }
        val (apps, allApps) = RemoteApiHelpers.buildStatusAppLists(AppRepository.orderVisible(rawApps, st.layout), rawApps, st.layout.pinnedPackages.toSet(), st.layout.hiddenPackages, RootBridgeClient::canForceStop)
        val usb = safeCollect("usb", emptyList()) { AudioDeviceObserver.listExternalUsbVolumes(appCtx).map { mapOf("id" to it.id, "label" to it.label) } }
        val modes = RemoteApiHelpers.formatDisplayModes(safeCollect("displayModes", emptyList()) { readExactDisplayModes() })
        val activeRate = safeCollect("activeFps", 0f) { activeDisplayRefreshRate() }
        val undo = safeCollect("backupUndo", SettingsBackupCodec.PreImportUndoInfo(false)) { SettingsBackupCodec.inspectPreImportUndoDetailed(appCtx, st) }
        return linkedMapOf(
            "ok" to true, "version" to APP_VERSION, "bridgeAvailable" to (bridgeErr == null), "bridgeError" to bridgeErr,
            "balEligible" to safeCollect("balEligible", false) { balEligibleCheck() }, "notifListenerGranted" to safeCollect("notifListener", false) { MediaSessionBridge.isListenerGranted(appCtx) },
            "wallpaperSource" to st.appearance.wallpaperSource.name, "wallpaperLocked" to st.appearance.wallpaperLocked,
            "wallpaperIntervalMin" to st.appearance.wallpaperIntervalMin, "dimPercent" to st.appearance.dimPercent,
            "ambientTimeoutMin" to st.appearance.ambientTimeoutMin, "dockPinnedOnly" to st.appearance.dockPinnedOnly, "showClock" to st.appearance.showClock,
            "clockStyle" to st.appearance.clockStyle.name, "homeMode" to st.appearance.homeMode.name,
            "nightActive" to nightNow, "nightMode" to effNight.mode.name, "nightLabel" to safeCollect("nightLabel", "") { NightSchedule.describeStatus(effNight, nightNow) },
            "nightStart" to effNight.startHour, "nightEnd" to effNight.endHour, "nightDimPercent" to effNight.nightDimPercent,
            "useSunSchedule" to effNight.useSunSchedule, "nightUseSunSchedule" to effNight.useSunSchedule, "sunrise" to sunriseStr, "sunset" to sunsetStr,
            "sleepActive" to sleep.active, "sleepRemainingSec" to sleep.remainingSec, "sleepBadge" to sleep.badgeText, "sleepHdmiOff" to st.features.sleepHdmiOff,
            "activeDisplayFps" to (if (activeRate > 0f) activeRate.roundToInt() else 0), "activeDisplayRefreshRate" to activeRate,
            "torrServeInstalled" to diag.torrServeInstalled, "nowPlaying" to safeCollect("nowPlaying", null) { readNowPlayingMap() },
            "wolConfigured" to st.features.wol.isConfigured, "wolName" to st.features.wol.name, "wolMac" to st.features.wol.mac,
            "weatherCity" to st.features.weather.cityName, "weatherSummary" to (weather?.ambientSummary ?: ""),
            "volume" to safeCollect("volume", DEFAULT_VOLUME) { readVolumeMap() }, "layout" to mapOf("dockOrder" to st.layout.dockOrder, "pinned" to st.layout.pinnedPackages, "hidden" to st.layout.hiddenPackages.sorted()),
            "backupUndoAvailable" to undo.available, "hasBackupUndo" to undo.available,
            "backupUndoSummary" to (if (undo.available) undo.summary else ""), "backupUndoSavedAtMs" to (if (undo.available) undo.savedAtMs else 0L),
            "backupUndoChangeCount" to (if (undo.available) undo.changeCount else 0),
            "backupUndoDisablesWebRemote" to (undo.available && undo.webRemote?.enabled == false), "backupUndoWebRemotePort" to (if (undo.available) undo.webRemote?.port else null), "webRemotePort" to st.features.webRemote.port,
            "uploadedWallpapers" to safeCollect("wallpapers", emptyList()) { listWallpapers() },
            "telemetry" to RemoteApiHelpers.buildTelemetryMap(diag), "apps" to apps, "allApps" to allApps, "usb" to usb, "displayModes" to modes
        )
    }

    override fun statusLiteJson(): Map<String, Any?> {
        val st = store.readState()
        val lite = safeCollect("liteMetrics", EMPTY_LITE) { RemoteApiHelpers.readLiteProcMetrics(File(procRoot, "proc"), File(procRoot, "sys/class/thermal")) }
        val effNight = safeCollect("effNight", st.features.night) { enrichNight(st.features.weather, st.features.night, null) }
        val nightNow = safeCollect("night", false) { isNightNow(effNight) }
        val sleep = safeCollect("sleep", SleepTimerState()) { SleepTimerController.currentState() }
        val activeRate = safeCollect("activeFps", 0f) { activeDisplayRefreshRate() }
        return linkedMapOf(
            "ok" to true, "bridgeAvailable" to safeCollect("bridge", false) { RootBridgeClient.isAvailable(appCtx) }, "volume" to safeCollect("volume", DEFAULT_VOLUME) { readVolumeMap() },
            "nightActive" to nightNow, "nightMode" to effNight.mode.name, "useSunSchedule" to effNight.useSunSchedule,
            "nightLabel" to safeCollect("nightLabel", "") { NightSchedule.describeStatus(effNight, nightNow) },
            "sleepActive" to sleep.active, "sleepRemainingSec" to sleep.remainingSec, "sleepBadge" to sleep.badgeText, "sleepHdmiOff" to st.features.sleepHdmiOff,
            "nowPlaying" to safeCollect("nowPlaying", null) { readNowPlayingMap() }, "socTempC" to lite.socTempC, "wifiRssi" to safeCollect("wifiRssi", -127) { readLiteWifiRssi() },
            "ram" to mapOf("availMb" to lite.memAvailMb, "totalMb" to lite.memTotalMb), "uptimeSec" to lite.uptimeSec,
            "activeDisplayFps" to (if (activeRate > 0f) activeRate.roundToInt() else 0), "torrServeInstalled" to safeCollect("torrInstalled", false) { cachedTorrServeInstalled() }
        )
    }
    private fun appEntryMap(a: AppEntry, pinned: Set<String>, hidden: Set<String>, includeHidden: Boolean): Map<String, Any?> =
        linkedMapOf<String, Any?>("package" to a.packageName, "label" to a.label, "virtual" to a.isVirtual, "pinned" to (a.packageName in pinned), "canForceStop" to (!a.isVirtual && RootBridgeClient.canForceStop(a.packageName))).apply { if (includeHidden) put("hidden", a.packageName in hidden) }
    private inline fun <T> safeCollect(name: String, fallback: T, block: () -> T): T = try { block() } catch (t: Throwable) { logWarn("statusJson '$name' failed", t); fallback }

    override fun dispatchKeyOrText(keyCode: Int?, text: String?): Pair<Boolean, String> {
        if (keyCode != null) { if (keyCode != KeyEvent.KEYCODE_SLEEP) wakeUserFromRemote(); return bridgeToPair(RootBridgeClient.sendKey(appCtx, keyCode), "key_sent") }
        val payload = text ?: return false to "empty_text"
        if (isShutDown.get() || Thread.currentThread().isInterrupted) return false to "clipboard_failed"
        val locked = try { pasteLock.tryLock(pasteLockTimeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false to "clipboard_failed" }
        if (!locked) return false to "service_unavailable"
        try {
            if (isShutDown.get() || Thread.currentThread().isInterrupted) return false to "clipboard_failed"
            val dir = safeFilesDir(); val prep = RemoteApiHelpers.preparePasteAck(dir, PASTE_ACK_FILENAME)
            if (prep == null && (dir != null || sendPasteCommand !== defaultSendPaste)) return false to "paste_failed"
            if (!commitClipboardSync(payload)) return false to "clipboard_failed"
            wakeUserFromRemote()
            val nonce = RemoteApiHelpers.nextPasteAckNonce(); val (res, nonceSent) = sendPasteCommand(appCtx, nonce)
            if (res.ok) {
                if (prep == null) return if (!nonceSent && sleepInterruptibly(PASTE_SETTLE_MS) && !isShutDown.get()) true to "pasted" else false to "paste_failed"
                return when (RemoteApiHelpers.awaitPasteAck(prep, if (nonceSent) nonce else null, pasteAckTimeoutMs.coerceAtLeast(PASTE_SETTLE_MS), PASTE_ACK_POLL_MS, isShutDown, LanWebRemoteRouter::monotonicClockMs, ::sleepInterruptibly)) {
                    RemoteApiHelpers.PasteAckOutcome.ACK_OK -> true to "pasted"
                    RemoteApiHelpers.PasteAckOutcome.TIMEOUT -> if (!nonceSent) true to "pasted" else false to "paste_timeout"
                    RemoteApiHelpers.PasteAckOutcome.ACK_FAILED, RemoteApiHelpers.PasteAckOutcome.SHUTDOWN -> false to "paste_failed"
                }
            }
            return if (res.error == "bridge_fifo_missing" || res.error == "bridge_not_running") true to "copied_only" else false to res.error
        } finally { pasteLock.unlock() }
    }

    override fun openUrl(url: String, pkg: String?): Pair<Boolean, String> {
        if (!balEligibleCheck()) return false to "bal_blocked_not_default_home"
        val (validUrl, urlErr) = WebRemoteProtocol.validateOpenUrl(url); if (validUrl == null) return false to urlErr
        wakeUserFromRemote()
        return try {
            appCtx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(validUrl).normalizeScheme()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply { if (!pkg.isNullOrEmpty()) setPackage(pkg) })
            true to "url_opened"
        } catch (t: Throwable) { logWarn("Remote openUrl failed", t); false to "open_url_failed" }
    }
    override fun dispatchApp(action: String, pkg: String): Pair<Boolean, String> {
        if (action == "forcestop") return bridgeToPair(RootBridgeClient.sendForceStop(appCtx, pkg), "force_stopped")
        if (CustomShortcuts.isWolShortcut(pkg)) return dispatchWol()
        if (!balEligibleCheck()) return false to "bal_blocked_not_default_home"
        wakeUserFromRemote()
        return if (AppRepository.launchByPackage(appCtx, pkg)) true to "launched" else false to "launch_failed"
    }

    override fun dispatchAction(action: String, params: Map<String, Any?>): Pair<Boolean, String> {
        MEDIA_KEY_CODES[action]?.let { return dispatchMediaTransport(action, it) }
        return when (action) {
            "night_toggle" -> updateNightMode(null); "night_on" -> updateNightMode(NightMode.ON)
            "night_off" -> updateNightMode(NightMode.OFF); "night_auto" -> updateNightMode(NightMode.AUTO)
            "sleep_timer" -> LanWebRemoteRouter.parseSleepTimerMinutes(params)?.let { m -> SleepTimerController.armFromRemote(appCtx, m); true to if (m == 0) "sleep_cancelled" else "sleep_${m}m" } ?: (false to "invalid_minutes")
            "next_wallpaper" -> stepWallpaper(RemoteEvent.NEXT_WALLPAPER, +1); "prev_wallpaper" -> stepWallpaper(RemoteEvent.PREV_WALLPAPER, -1)
            "ambient_now" -> { wakeUserFromRemote(); openHomeAndNotify(RemoteEvent.AMBIENT_NOW) }
            "audio_blackout" -> parseAudioBlackoutPreset(params)?.let { p -> pendingAudioBlackoutPreset = p; openHomeAndNotify(RemoteEvent.AUDIO_BLACKOUT) } ?: (false to "invalid_action")
            "refresh_daily_wallpaper", "force_refresh_daily", "forcerefreshdailyonline" -> forceRefreshDailyOnline()
            "volume_set" -> setVolumeLevel(params); "volume_step" -> stepVolumeLevel(params); "volume_mute" -> toggleVolumeMute(params)
            "app_info" -> openSettingsAction("app_info", "app_not_found") { AppRepository.openAppInfo(appCtx, (params["package"] as? String)?.trim { it == ' ' }.orEmpty()) }
            "open_bt_settings" -> openSettingsAction("open_bt_settings") { AudioDeviceObserver.openBluetoothSettings(appCtx) }
            "open_wifi_settings" -> openSettingsAction("open_wifi_settings") { AppRepository.openWifiSettings(appCtx) }
            "open_android_settings" -> openSettingsAction("open_android_settings") { AppRepository.openAndroidSettings(appCtx) }
            "wol" -> dispatchWol(); "hdmi_sleep" -> bridgeToPair(RootBridgeClient.sendSimple(appCtx, "SLEEP"), "sleep_sent")
            "hdmi_wake" -> { wakeUserFromRemote(); val evt = RemoteEvent.markHdmiWakeEvent(); if (!notifyUiEvent(evt)) RemoteEvent.consumePendingHdmiWake(); bridgeToPair(RootBridgeClient.sendSimple(appCtx, "WAKE"), "wake_sent") }
            "reboot" -> if (params["confirm"] != "REBOOT") false to "confirm_required" else bridgeToPair(RootBridgeClient.sendSimple(appCtx, "REBOOT"), "reboot_sent")
            "afr" -> dispatchAfr(params); "wifi_reconnect" -> SystemStatusHelper.softReconnectWifi(appCtx).let { it.success to it.message }; "undo_backup" -> rollbackBackup()
            "usb_eject" -> (params["volume"] as? String)?.takeUnless(WebRemoteProtocol::hasControlChar)?.let { bridgeToPair(RootBridgeClient.sendEject(appCtx, it.trim { c -> c == ' ' }), "ejected") } ?: (false to "invalid_volume")
            "select_wallpaper" -> wpFilename(params)?.let { selectWallpaper(it) } ?: (false to "invalid_filename")
            "delete_wallpaper" -> wpFilename(params)?.let { deleteWallpaper(it) } ?: (false to "invalid_filename")
            "config" -> applyRemoteConfig(params)
            else -> false to "unknown_action"
        }
    }

    override fun actionStateSlice(action: String, params: Map<String, Any?>): Map<String, Any?>? = try {
        when {
            action in MEDIA_KEY_CODES -> mapOf("nowPlaying" to readNowPlayingMap())
            action == "volume_set" || action == "volume_step" || action == "volume_mute" -> mapOf("volume" to readVolumeMap())
            action.startsWith("night_") -> store.readState().let { st -> val n = enrichNight(st.features.weather, st.features.night, null); val act = isNightNow(n); mapOf("nightActive" to act, "nightMode" to n.mode.name, "nightLabel" to NightSchedule.describeStatus(n, act), "useSunSchedule" to n.useSunSchedule) }
            action == "sleep_timer" -> SleepTimerController.currentState().let { s -> mapOf("sleepActive" to s.active, "sleepRemainingSec" to s.remainingSec, "sleepBadge" to s.badgeText, "sleepHdmiOff" to store.readState().features.sleepHdmiOff) }
            action == "afr" && isAfrSupportedSdk() -> LanWebRemoteRouter.parseAfrRate(params)?.let { rate ->
                if (rate == 0.0) mapOf("activeDisplayFps" to 0, "activeDisplayRefreshRate" to 0f, "activeDisplayRefreshRateStr" to "0")
                else resolveAfrTargetFor(params, rate)?.let { mapOf("activeDisplayFps" to it.refreshRate.roundToInt(), "activeDisplayRefreshRate" to it.refreshRate, "activeDisplayRefreshRateStr" to it.refreshRateStr) }
            }
            else -> null
        }
    } catch (t: Throwable) { logWarn("actionStateSlice($action) failed", t); null }

    override fun exportBackupJson(): String = SettingsBackupCodec.encode(store.readState())
    override fun importBackupJson(rawJson: String): Pair<Boolean, String> = importBackupJsonDetailed(rawJson).let { it.first to it.second }
    override fun importBackupJsonDetailed(rawJson: String): Triple<Boolean, String, List<String>> {
        val res = SettingsBackupCodec.applyImportedJsonWithContext(appCtx, store, rawJson)
        return when (res.status) {
            SettingsBackupCodec.ImportStatus.UNSUPPORTED_FUTURE_SCHEMA -> Triple(false, "unsupported_schema_version", emptyList())
            SettingsBackupCodec.ImportStatus.INVALID_JSON -> Triple(false, "invalid_backup", emptyList())
            SettingsBackupCodec.ImportStatus.UNDO_WRITE_FAILED -> Triple(false, "storage_write_failed", emptyList())
            SettingsBackupCodec.ImportStatus.NO_OP -> Triple(true, "backup_unchanged", res.warnings)
            SettingsBackupCodec.ImportStatus.APPLIED -> { onBackupStateApplied(res.beforeState, res.afterState); Triple(true, "backup_restored", res.warnings) }
        }
    }
    override fun rollbackBackup(): Pair<Boolean, String> {
        val res = SettingsBackupCodec.restorePreImportUndo(appCtx, store)
        if (!res.success || res.state == null) return false to when {
            res.notFound -> "undo_unavailable"; res.unsupportedFutureSchema -> "unsupported_schema_version"
            res.message == "Ошибка записи отката" -> "storage_write_failed"; else -> "invalid_backup"
        }
        onBackupStateApplied(res.previousState, res.state); return true to "backup_rolled_back"
    }
    private fun onBackupStateApplied(before: LauncherState?, after: LauncherState?) {
        val bBoot = before?.features?.bootAutoLaunch; val aBoot = after?.features?.bootAutoLaunch
        if (bBoot != null && aBoot != null) resolveCurrentBootId().takeIf { it.isNotEmpty() }?.let { bootId ->
            val stamped = BackupSchemaCodec.resolveRestoredBootConfig(aBoot, bBoot, bootId)
            if (stamped != aBoot) store.updateFeatures { f -> if (f.bootAutoLaunch == aBoot) f.copy(bootAutoLaunch = stamped) else f }
        }
        notifyUiEvent(RemoteEvent.STATE_CHANGED)
        val bWeb = before?.features?.webRemote ?: return; val aWeb = after?.features?.webRemote ?: return
        if (aWeb.enabled != bWeb.enabled || aWeb.port != bWeb.port) synchronized(pendingHomeLock) {
            if (!isShutDown.get()) { safeRemoveCallbacks(pendingConfigSyncTask); safePostDelayed(pendingConfigSyncTask, 350L) }
        }
    }
    private fun resolveCurrentBootId(): String {
        bootIdReader?.let { return quiet { it() }.orEmpty().trim() }
        if (procRoot != File("/")) quiet { File(procRoot, "proc/sys/kernel/random/boot_id").takeIf { it.isFile && it.canRead() }?.bufferedReader()?.use { it.readLine()?.trim() } }?.takeIf { it.isNotEmpty() }?.let { return it }
        return (quiet { SettingsBackupCodec.bootIdProvider() }.orEmpty().ifEmpty { quiet { SystemStatusHelper.readBootId() }.orEmpty() }).trim()
    }

    override fun listWallpapers(): List<Map<String, Any?>> = WallpaperRepository.listUploadedWallpapers(appCtx).map { linkedMapOf<String, Any?>("name" to it.name, "sizeBytes" to it.sizeBytes, "modifiedMs" to it.modifiedMs) }
    override fun selectWallpaper(safeFileName: String): Pair<Boolean, String> {
        val file = WallpaperRepository.resolveUploadedWallpaper(appCtx, safeFileName) ?: return false to "wallpaper_not_found"
        return if (commitCustomWallpaperFile(file) != null) true to "wallpaper_selected:$safeFileName" else false to "wallpaper_not_found"
    }
    override fun deleteWallpaper(safeFileName: String): Pair<Boolean, String> {
        if (!WallpaperRepository.deleteUploadedWallpaper(appCtx, safeFileName)) return false to "wallpaper_not_found"
        notifyUiEvent(RemoteEvent.WALLPAPER_UPLOADED); return true to "wallpaper_deleted:$safeFileName"
    }
    private fun commitCustomWallpaperFile(file: File): Boolean? {
        repeat(3) {
            val target = customTargetSource(store.readState().appearance.wallpaperSource)
            val idx = WallpaperRepository.indexOfCustomFile(appCtx, target, file); if (idx < 0) return null
            var retry = false; var switched = false
            val (code, _, _) = store.replaceStateIfChanged({ cur ->
                if (customTargetSource(cur.appearance.wallpaperSource) != target) { retry = true; null }
                else { switched = (cur.appearance.wallpaperSource != target); cur.copy(appearance = cur.appearance.copy(wallpaperSource = target).withWallpaperIndex(target, idx)) }
            })
            if (!retry) return if (code < 0) null else { notifyUiEvent(RemoteEvent.WALLPAPER_UPLOADED); switched }
        }
        return null
    }

    override fun dispatchDock(op: String, pkg: String, direction: String, includeHidden: Boolean): Pair<Boolean, String> {
        if (op != "reset" && !WebRemoteProtocol.isValidPackageName(pkg)) return false to "invalid_package"
        if (op == "hide" && (pkg.equals(appCtx.packageName, ignoreCase = true) || pkg.equals("com.will.ambienthome", ignoreCase = true))) return false to "invalid_dock_op"
        val rawApps = if (op == "move") AppRepository.loadLightweight(appCtx, store.readState().features.wol) else emptyList()
        var applied = false; var changed = false; var limitExceeded = false
        store.updateAppsLayout { cur ->
            if ((op == "pin" && pkg !in cur.pinnedPackages && cur.pinnedPackages.size >= AppOrdering.MAX_LAYOUT_ITEMS) ||
                (op == "hide" && pkg !in cur.hiddenPackages && cur.hiddenPackages.size >= AppOrdering.MAX_LAYOUT_ITEMS)) { limitExceeded = true; return@updateAppsLayout cur }
            val vis = if (op == "move") AppRepository.orderVisible(rawApps, cur).map { it.packageName } else emptyList()
            AppOrdering.applyDockOp(cur, op, pkg, direction, vis, includeHidden)?.also { applied = true; changed = (it != cur) } ?: cur
        }
        if (limitExceeded) return false to "dock_limit_exceeded"
        if (!applied) return false to "invalid_dock_op"
        if (changed) notifyUiEvent(RemoteEvent.STATE_CHANGED)
        return true to (if (changed) "dock_updated" else "dock_unchanged")
    }

    override fun captureScreenshotPng(): Pair<ByteArray?, String> {
        if (isShutDown.get() || Thread.currentThread().isInterrupted) return null to "screenshot_failed"
        if (!screenshotLock.tryLock()) return null to "screenshot_rate_limited"
        var dispatched = false; var prep: RemoteApiHelpers.ScreenshotPrep? = null
        try {
            if (isShutDown.get() || Thread.currentThread().isInterrupted) return null to "screenshot_failed"
            val now = LanWebRemoteRouter.monotonicClockMs()
            if (lastScreenshotMs != Long.MIN_VALUE && (now - lastScreenshotMs) in 0L until SCREENSHOT_COOLDOWN_MS) return null to "screenshot_rate_limited"
            val p = RemoteApiHelpers.prepareScreenshotFiles(safeFilesDir(), SCREENSHOT_FILENAME, SCREENSHOT_ERR_FILENAME) ?: return null to "screenshot_failed"
            prep = p; if (isShutDown.get() || Thread.currentThread().isInterrupted) return null to "screenshot_failed"
            val shotPath = p.shotFile.toPath(); val errPath = p.errFile.toPath()
            val preShot = if (!p.delShot) readRegularAttrs(shotPath) else null; val preShotKey = preShot?.let { quiet { fileKeyReader(shotPath, it) } }
            val preErr = if (!p.delErr) readRegularAttrs(errPath) else null; val preErrKey = preErr?.let { quiet { fileKeyReader(errPath, it) } }
            val res = RootBridgeClient.sendSimple(appCtx, "SCREENSHOT"); if (!res.ok) return null to res.error
            dispatched = true; val pollStart = LanWebRemoteRouter.monotonicClockMs(); var ready = false
            while (!isShutDown.get() && !Thread.currentThread().isInterrupted && (LanWebRemoteRouter.monotonicClockMs() - pollStart) in 0L..SCREENSHOT_TIMEOUT_MS) {
                if (WebRemoteProtocol.isSymlinkPath(shotPath) || Files.isSymbolicLink(shotPath) || WebRemoteProtocol.isSymlinkPath(errPath) || Files.isSymbolicLink(errPath)) return null to "screenshot_failed"
                val curShot = readRegularAttrs(shotPath)
                if (curShot != null && isFreshBridgeFile(curShot, quiet { fileKeyReader(shotPath, curShot) }, p.delShot, p.prevShotMtime, preShot, preShotKey)) { ready = true; break }
                val curErr = readRegularAttrs(errPath)
                if (curErr != null && isFreshBridgeFile(curErr, quiet { fileKeyReader(errPath, curErr) }, p.delErr, p.prevErrMtime, preErr, preErrKey)) {
                    RemoteApiHelpers.readScreenshotError(p.errFile, p.trustedRoot)?.let { return null to it }
                }
                if (!sleepInterruptibly(50L)) return null to "screenshot_failed"
            }
            if (isShutDown.get() || Thread.currentThread().isInterrupted) return null to "screenshot_failed"
            if (!ready) return null to "screenshot_timeout"
            return (WebRemoteProtocol.readValidatedScreenshotPng(p.dir, p.shotFile) ?: return null to "screenshot_failed") to ""
        } finally {
            if (dispatched) lastScreenshotMs = LanWebRemoteRouter.monotonicClockMs()
            cleanupScreenshotPrep(prep); screenshotLock.unlock()
        }
    }
    private fun readRegularAttrs(path: Path): BasicFileAttributes? = quiet { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }?.takeIf { it.isRegularFile && !it.isSymbolicLink && !it.isOther }
    private fun isFreshBridgeFile(cur: BasicFileAttributes, curKey: Any?, deletedOld: Boolean, prevMtime: Long, prev: BasicFileAttributes?, prevKey: Any?): Boolean =
        deletedOld || cur.lastModifiedTime().toMillis() != prevMtime || (curKey != null && prevKey != null && curKey != prevKey) || (prev != null && cur.size() != prev.size())
    private fun cleanupScreenshotPrep(p: RemoteApiHelpers.ScreenshotPrep?) { if (p != null) cleanupScreenshotDir(p.dir, p.trustedRoot) }
    private fun cleanupScreenshotDir(dir: File?, trustedRoot: Path?) {
        val d = dir?.toPath() ?: return; if (RemoteApiHelpers.hasUnsafeBridgeAncestor(d, trustedRoot)) return
        for (name in arrayOf(SCREENSHOT_FILENAME, SCREENSHOT_ERR_FILENAME)) d.resolve(name).let { c -> if (readRegularAttrs(c) != null) quiet { Files.deleteIfExists(c) } }
    }

    override fun saveWallpaper(safeFileName: String, bytes: ByteArray): Pair<Boolean, String> {
        val cleanName = WebRemoteProtocol.sanitizeWallpaperFilename(safeFileName) ?: return false to "invalid_filename"
        if (bytes.isEmpty()) return false to "empty_upload"
        if (bytes.size > WebRemoteProtocol.MAX_UPLOAD_BYTES) return false to "payload_too_large"
        if (!WebRemoteProtocol.hasValidImageUpload(bytes, cleanName)) return false to "invalid_image_magic"
        val savedFile = WallpaperRepository.saveUploadedWallpaper(appCtx, cleanName, bytes) ?: return false to "storage_write_failed"
        val switched = commitCustomWallpaperFile(savedFile) ?: return false to "wallpaper_not_found"
        return true to (if (switched) "saved_switched_all:$cleanName" else "saved:$cleanName")
    }
    fun forceRefreshDailyOnline(): Pair<Boolean, String> {
        if (isShutDown.get() || Thread.currentThread().isInterrupted) return false to "service_unavailable"
        if (!dailyRefreshInFlight.compareAndSet(false, true)) return true to "daily_wallpaper_refreshed"
        val task: () -> Unit = {
            try {
                val updated = !isShutDown.get() && (quiet { dailyWallpaperRefresher(appCtx) } == true)
                if (!isShutDown.get()) notifyUiEvent(if (updated) RemoteEvent.WALLPAPER_UPLOADED else RemoteEvent.STATE_CHANGED)
            } finally { activeDailyThread = null; dailyRefreshInFlight.set(false) }
        }
        val runner = dailyRefreshRunner
        val started = if (runner != null) (quiet { runner(task) } == true)
        else quiet { Thread(task, "ambient-remote-potd").apply { isDaemon = true; activeDailyThread = this; start() }; true } == true
        if (!started) { dailyRefreshInFlight.set(false); return false to "service_unavailable" }
        return true to "daily_wallpaper_refreshed"
    }
    private fun stepWallpaper(event: RemoteEvent, delta: Int): Pair<Boolean, String> {
        if (notifyUiEvent(event)) return true to event.actionCode
        repeat(3) {
            val previewSrc = store.readState().appearance.wallpaperSource
            val previewCount = WallpaperRepository.playlistSize(appCtx, previewSrc).coerceAtLeast(1)
            var matched = false
            store.updateAppearance { ap ->
                if (ap.wallpaperSource != previewSrc) ap else { matched = true; ap.withWallpaperIndex(previewSrc, WallpaperSource.nextIndex(ap.wallpaperIndexFor(previewSrc), previewCount, delta)) }
            }
            if (matched) return true to event.actionCode
        }
        return true to event.actionCode
    }
    private fun openHomeAndNotify(event: RemoteEvent): Pair<Boolean, String> {
        cancelPendingHomeTasks(); if (notifyUiEvent(event)) return true to event.actionCode
        if (!balEligibleCheck()) {
            if (!RootBridgeClient.sendKey(appCtx, KeyEvent.KEYCODE_HOME).ok) return false to "bal_blocked_not_default_home"
            scheduleHomeRetryCallbacks(event); return true to event.actionCode
        }
        return try { appCtx.startActivity(buildHomeLaunchIntent(appCtx.packageName)); scheduleHomeRetryCallbacks(event); true to event.actionCode }
        catch (t: Throwable) { logWarn("openHomeAndNotify($event) failed", t); false to "home_not_active" }
    }
    private fun scheduleHomeRetryCallbacks(event: RemoteEvent) {
        val delivered = AtomicBoolean(false); val superseded: List<Runnable>
        synchronized(pendingHomeLock) {
            if (isShutDown.get()) return
            superseded = drainPendingHomeTasksLocked()
            for (d in HOME_RETRY_DELAYS_MS) {
                lateinit var task: Runnable
                task = Runnable {
                    val active = synchronized(pendingHomeLock) { !isShutDown.get() && pendingHomeTasks.remove(task) }
                    if (active && !delivered.get() && notifyUiEvent(event)) delivered.set(true)
                }
                pendingHomeTasks.add(task); if (!safePostDelayed(task, d)) pendingHomeTasks.remove(task)
            }
        }
        for (old in superseded) safeRemoveCallbacks(old)
    }

    private fun resolveAudioOps(): Triple<() -> Pair<Int, Int>, () -> Boolean, (Int) -> Unit>? = audioStreamOps ?: (appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.let { am ->
        Triple({ am.getStreamVolume(AudioManager.STREAM_MUSIC) to am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }, { am.isStreamMute(AudioManager.STREAM_MUSIC) }, { lv -> am.setStreamVolume(AudioManager.STREAM_MUSIC, lv, AudioManager.FLAG_SHOW_UI) })
    }
    private fun readVolumeMap(): Map<String, Any?> = resolveAudioOps()?.let { (readLvMax, readMute, _) ->
        val (lv, rawMax) = readLvMax(); val max = rawMax.coerceAtLeast(1); mapOf("level" to lv.coerceIn(0, max), "max" to max, "muted" to readMute())
    } ?: DEFAULT_VOLUME
    private fun setVolumeLevel(params: Map<String, Any?>): Pair<Boolean, String> {
        val hasPct = params.containsKey("percent") && params["percent"] != null; val hasLvl = params.containsKey("level") && params["level"] != null
        if (!hasPct && !hasLvl) return false to "invalid_action"
        if (hasPct && MiniJson.asInt(params["percent"])?.let { it in 0..100 } != true) return false to "invalid_percent"
        if (hasLvl && MiniJson.asInt(params["level"])?.let { it in 0..100 } != true) return false to "invalid_action"
        val (readLvMax, _, writeLv) = resolveAudioOps() ?: return false to "audio_unavailable"
        return try {
            val target = LanWebRemoteRouter.resolveVolumeSetLevel(params, readLvMax().second.coerceAtLeast(1)) ?: return false to "invalid_action"
            writeLv(target); true to "volume_updated"
        } catch (t: Throwable) { logWarn("setStreamVolume failed", t); false to "audio_unavailable" }
    }
    private fun stepVolumeLevel(params: Map<String, Any?>): Pair<Boolean, String> {
        val delta = MiniJson.asInt(params["delta"])?.takeIf { it in -5..5 && it != 0 } ?: return false to "invalid_action"
        val (readLvMax, _, writeLv) = resolveAudioOps() ?: return false to "audio_unavailable"
        return try {
            val (lv, rawMax) = readLvMax(); val max = rawMax.coerceAtLeast(1); writeLv((lv.coerceIn(0, max) + delta).coerceIn(0, max)); true to "volume_updated"
        } catch (t: Throwable) { logWarn("stepVolumeLevel failed", t); false to "audio_unavailable" }
    }
    private fun toggleVolumeMute(params: Map<String, Any?>): Pair<Boolean, String> {
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false to "audio_unavailable"
        val dir = when (params["muted"] as? Boolean) { true -> AudioManager.ADJUST_MUTE; false -> AudioManager.ADJUST_UNMUTE; null -> AudioManager.ADJUST_TOGGLE_MUTE }
        return try { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI); true to (if (am.isStreamMute(AudioManager.STREAM_MUSIC)) "volume_muted" else "volume_unmuted") }
        catch (t: Throwable) { logWarn("adjustStreamVolume failed", t); false to "audio_unavailable" }
    }

    private fun dispatchMediaTransport(action: String, fallbackKeyCode: Int): Pair<Boolean, String> =
        if (quiet { mediaSessionDispatcher(action) } == true) true to action else audioMediaKeyDispatcher(fallbackKeyCode, action)
    private fun updateNightMode(explicit: NightMode?): Pair<Boolean, String> {
        store.updateFeatures { f -> val eff = enrichNight(f.weather, f.night, null); f.copy(night = eff.copy(mode = explicit ?: if (isNightNow(eff)) NightMode.OFF else NightMode.ON)) }
        notifyUiEvent(RemoteEvent.STATE_CHANGED); return true to "night_updated"
    }
    private fun enrichNight(weather: WeatherConfig, night: NightConfig, preloaded: WeatherSnapshot?): NightConfig {
        if (!weather.isConfigured) return night.copy(sunriseMin = NightConfig.UNSET_SOLAR_MIN, sunsetMin = NightConfig.UNSET_SOLAR_MIN)
        val snap = preloaded ?: quiet { WeatherClient.getCached(weather) } ?: return night
        return NightSchedule.withSolarTimes(night, snap.sunrise, snap.sunset)
    }
    private fun resolveSolarStrings(night: NightConfig, weather: WeatherSnapshot?): Pair<String, String> =
        (weather?.sunrise?.takeIf { NightSchedule.parseSolarMinuteOfDay(it) in 0..1439 } ?: formatSolarHm(if (night.hasSolarWindow) night.sunriseMin else -1)) to
            (weather?.sunset?.takeIf { NightSchedule.parseSolarMinuteOfDay(it) in 0..1439 } ?: formatSolarHm(if (night.hasSolarWindow) night.sunsetMin else -1))
    private fun formatSolarHm(minOfDay: Int): String = if (minOfDay in 0..1439) String.format(Locale.US, "%02d:%02d", minOfDay / 60, minOfDay % 60) else ""
    private fun isNightNow(cfg: NightConfig): Boolean = nowHourMinuteProvider().let { (h, m) -> NightSchedule.isNightActive(h, m, cfg) }
    private fun readNowPlayingMap(): Map<String, Any?>? = nowPlayingReader()?.let { RemoteApiHelpers.formatNowPlayingMap(it) }
    private fun currentDisplayMode(): Display.Mode? = quiet { (appCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)?.mode }
    private fun readExactDisplayModes(): List<Triple<Int, Int, Float>> = displayModesProvider?.invoke() ?: quiet {
        (appCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)?.supportedModes
            ?.filter { it.physicalWidth > 0 && it.physicalHeight > 0 && it.refreshRate.isFinite() && it.refreshRate > 0f }?.map { Triple(it.physicalWidth, it.physicalHeight, it.refreshRate) }?.distinct()
    }.orEmpty().ifEmpty { SystemStatusHelper.readDisplayModes(appCtx).map { Triple(it.first, it.second, it.third.toFloat()) } }
    private fun activeDisplayRefreshRate(): Float = quiet { currentDisplayMode()?.refreshRate?.takeIf { it.isFinite() && it > 0f } ?: SystemStatusHelper.activeDisplayFps(appCtx).toFloat() } ?: 0f

    private fun isAfrSupportedSdk(): Boolean = sdkIntProvider().let { it == 0 || it >= 33 }
    private fun dispatchAfr(params: Map<String, Any?>): Pair<Boolean, String> {
        if (!isAfrSupportedSdk()) return false to "unsupported_android_version"
        val rate = LanWebRemoteRouter.parseAfrRate(params) ?: return false to "invalid_afr_mode"
        if (rate == 0.0) return bridgeToPair(RootBridgeClient.sendAfr(appCtx, 0), "afr_0")
        val t = resolveAfrTargetFor(params, rate) ?: return false to "invalid_afr_mode"
        return bridgeToPair(RootBridgeClient.sendAfr(appCtx, t.width, t.height, t.refreshRateStr), "afr_${t.refreshRateStr}")
    }
    private fun resolveAfrTargetFor(params: Map<String, Any?>, rate: Double): RemoteApiHelpers.AfrTarget? =
        currentDisplayMode().let { cur -> RemoteApiHelpers.resolveAfrTarget(params, rate, readExactDisplayModes(), cur?.physicalWidth ?: 0, cur?.physicalHeight ?: 0) }
    private fun resolveAfrDimensions(params: Map<String, Any?>, fps: Int): Pair<Int, Int>? {
        if (params.containsKey("w") || params.containsKey("h")) {
            val w = MiniJson.asInt(params["w"]) ?: return null; val h = MiniJson.asInt(params["h"]) ?: return null
            return if (w in 640..4096 && h in 480..2160) (w to h) else null
        }
        return currentDisplayMode().let { cur -> selectBestAfrDimensions(SystemStatusHelper.readDisplayModes(appCtx), cur?.physicalWidth ?: 0, cur?.physicalHeight ?: 0, fps) }
    }
    fun selectBestAfrDimensions(modes: List<Triple<Int, Int, Int>>, curW: Int, curH: Int, fps: Int): Pair<Int, Int> = RemoteApiHelpers.selectBestAfrDimensionsInt(modes, curW, curH, fps)

    private fun applyRemoteConfig(params: Map<String, Any?>): Pair<Boolean, String> {
        var resolvedCity: WeatherConfig? = null; var searched = false
        val preview = LanWebRemoteRouter.applyRemoteConfigPatchDetailed(store.readState(), params) { q ->
            if (!geocodeGate.tryAcquire()) return@applyRemoteConfigPatchDetailed null to "service_unavailable"
            try {
                searched = true; val res = WeatherClient.searchCityDetailed(q); val first = res.results.firstOrNull()
                if (first != null) WeatherConfig(first.name, first.lat, first.lon).also { resolvedCity = it } to ""
                else null to (if (res.networkError) "weather_network_error" else "city_not_found")
            } finally { geocodeGate.release() }
        }
        if (preview.first == null) return false to preview.second
        var commitErr = ""
        val (code, _, _) = store.replaceStateIfChanged({ cur ->
            val (patched, err) = LanWebRemoteRouter.applyRemoteConfigPatchDetailed(cur, params) { if (searched) resolvedCity to "" else null to "city_not_found" }
            if (patched == null) { commitErr = err.ifEmpty { "invalid_action" }; null }
            else enrichNight(patched.features.weather, patched.features.night, null).let { n -> if (n == patched.features.night) patched else patched.copy(features = patched.features.copy(night = n)) }
        })
        if (code < 0) return false to commitErr.ifEmpty { "invalid_action" }
        if (code == 1) notifyUiEvent(RemoteEvent.STATE_CHANGED)
        return true to "config_saved"
    }

    private fun dispatchWol(): Pair<Boolean, String> = WolSender.send(store.readState().features.wol, SystemStatusHelper.readSystemStatus(appCtx).ip).let { it.success to it.message }
    private fun commitClipboardSync(text: String): Boolean = RemoteApiHelpers.runClipboardSync(text, clipboardSyncTimeoutMs, isShutDown, ::isOnMainLooper, clipboardWriter, postOnMain, ::safeRemoveCallbacks)
    private fun isOnMainLooper(): Boolean = quiet { Looper.myLooper()?.let { it == Looper.getMainLooper() } } ?: false
    private fun writeClipboardOnMain(text: String): Boolean = try {
        (appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.let { it.setPrimaryClip(ClipData.newPlainText("remote", text)); true } ?: false
    } catch (t: Throwable) { logWarn("setPrimaryClip failed", t); false }

    @Suppress("DEPRECATION")
    private fun readLiteWifiRssi(): Int = quiet {
        wifiNetworksReader?.invoke()?.let { return@quiet resolveLiteWifiRssi(it.first, it.second) }
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@quiet -127
        val activeNet = cm.activeNetwork; val activeCaps = activeNet?.let { quiet { cm.getNetworkCapabilities(it) } }
        val nets = LinkedHashSet<Network>().apply { if (activeNet != null) add(activeNet) }
        val needAll = activeCaps == null || activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || !activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            (!activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        if (needAll) quiet { cm.allNetworks?.forEach { if (it != null) nets.add(it) } }
        val snaps = ArrayList<LiteNetSnap>(nets.size); val canReadTransport = sdkIntProvider() >= Build.VERSION_CODES.Q
        for (net in nets) {
            val caps = (if (net == activeNet) activeCaps else null) ?: quiet { cm.getNetworkCapabilities(net) } ?: continue
            val tiRssi = if (canReadTransport) (caps.transportInfo as? WifiInfo)?.rssi else null
            snaps.add(LiteNetSnap(net == activeNet, caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI), caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET), caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN), caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN), tiRssi))
        }
        resolveLiteWifiRssi(snaps) { (appCtx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo?.rssi }
    } ?: -127
    internal fun resolveLiteWifiRssi(nets: List<LiteNetSnap>, fallbackConnRssi: () -> Int?): Int {
        val physical = nets.filter { !it.isVpn && it.hasNotVpn && (it.hasWifi || it.hasEthernet) }.maxByOrNull { (if (it.isActive) 100 else 0) + (if (it.hasEthernet) 2 else 1) }
        val selected = physical ?: nets.firstOrNull { it.isActive && (it.hasWifi || it.hasEthernet) } ?: return -127
        if (!selected.hasWifi) return -127
        return selected.transportRssi?.takeIf { it > -127 } ?: quiet { fallbackConnRssi() }?.takeIf { it > -127 } ?: -127
    }

    private fun parseAudioBlackoutPreset(params: Map<String, Any?>): Int? {
        val tb = params["trueBlack"]; if (tb != null && tb !is Boolean) return null
        val raw = params["preset"] ?: return if (tb == true) 2 else 0
        val mapped = when (raw) {
            is Number -> MiniJson.asInt(raw)?.takeIf { it in 0..2 }
            is String -> when (raw.trim().uppercase(Locale.ROOT)) { "DIM" -> 0; "ULTRA_DIM" -> 1; "TRUE_OLED_BLACK", "TRUE_BLACK" -> 2; else -> null }
            else -> null
        } ?: return null
        return if (tb == true && mapped != 2) 2 else mapped
    }
    private fun wakeUserFromRemote() { quiet { SleepTimerController.onUserWake(appCtx) } }
    private fun cachedTorrServeInstalled(): Boolean {
        val now = LanWebRemoteRouter.monotonicClockMs()
        if (cachedTorrInstalledAtMs != Long.MIN_VALUE && (now - cachedTorrInstalledAtMs) in 0L until TORRSERVE_INSTALLED_TTL_MS) return cachedTorrInstalled
        return SystemStatusHelper.isTorrServeInstalled(appCtx).also { cachedTorrInstalled = it; cachedTorrInstalledAtMs = now }
    }
    private fun safeFilesDir(): File? = quiet { appCtx.filesDir }
    private fun wpFilename(params: Map<String, Any?>): String? = WebRemoteProtocol.sanitizeWallpaperFilename(((params["name"] ?: params["filename"]) as? String).orEmpty())
    private fun customTargetSource(src: WallpaperSource): WallpaperSource = if (src == WallpaperSource.CUSTOM || src == WallpaperSource.ALL) src else WallpaperSource.ALL
    private inline fun <T> quiet(block: () -> T): T? = try { block() } catch (_: Throwable) { null }
    private inline fun openSettingsAction(okCode: String, failCode: String = "settings_open_failed", block: () -> Boolean): Pair<Boolean, String> {
        if (!balEligibleCheck()) return false to "bal_blocked_not_default_home"
        return try { if (block()) true to okCode else false to failCode } catch (t: Throwable) { logWarn("$okCode failed", t); false to failCode }
    }
    private fun bridgeToPair(res: RootBridgeClient.BridgeResult, okMsg: String): Pair<Boolean, String> = res.ok to (if (res.ok) okMsg else res.error)
    private fun sleepInterruptibly(ms: Long): Boolean = try { Thread.sleep(ms); true } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
    private fun logWarn(msg: String, t: Throwable) { quiet { Log.w(TAG, msg, t) } }

    companion object {
        private const val TAG = "AmbientHome"; private const val CLIPBOARD_SYNC_TIMEOUT_MS = 1_500L; private const val SCREENSHOT_COOLDOWN_MS = 2_000L
        private const val PASTE_SETTLE_MS = 220L; private const val PASTE_LOCK_TIMEOUT_MS = 250L; private const val PASTE_ACK_TIMEOUT_MS = 5_500L; private const val PASTE_ACK_POLL_MS = 20L
        private const val SCREENSHOT_TIMEOUT_MS = 8_000L; private const val TORRSERVE_INSTALLED_TTL_MS = 15_000L
        private const val SCREENSHOT_FILENAME = "remote_shot.png"; private const val SCREENSHOT_ERR_FILENAME = "remote_shot.err"; private const val PASTE_ACK_FILENAME = "bridge_paste.ack"
        private val HOME_RETRY_DELAYS_MS = longArrayOf(250L, 650L, 1200L)
        private val EMPTY_DIAG = DiagnosticsSnapshot(null, 0L, 0L, 0L, "", 0, 0, SystemStatus())
        private val EMPTY_LITE = RemoteApiHelpers.LiteProcMetrics(null, 0L, 0L, 0L)
        private val DEFAULT_VOLUME = mapOf("level" to 0, "max" to 15, "muted" to false)
        @Volatile private var pendingAudioBlackoutPreset: Int = 0
        private val MEDIA_KEY_CODES = mapOf(
            "media_play" to KeyEvent.KEYCODE_MEDIA_PLAY, "media_pause" to KeyEvent.KEYCODE_MEDIA_PAUSE,
            "media_play_pause" to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "media_next" to KeyEvent.KEYCODE_MEDIA_NEXT,
            "media_prev" to KeyEvent.KEYCODE_MEDIA_PREVIOUS, "media_rewind" to KeyEvent.KEYCODE_MEDIA_REWIND,
            "media_ff" to KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, "media_stop" to KeyEvent.KEYCODE_MEDIA_STOP
        )
        fun consumeAudioBlackoutPreset(): Int = pendingAudioBlackoutPreset.also { pendingAudioBlackoutPreset = 0 }
        internal fun buildHomeLaunchIntent(packageName: String): Intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME); setPackage(packageName); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        fun evaluateBalEligibility(hasVisibleActivity: Boolean, isDefaultHomeRole: Boolean, canDrawOverlays: Boolean): Boolean = hasVisibleActivity || isDefaultHomeRole || canDrawOverlays
        fun checkBalEligible(ctx: Context, hasUiListener: () -> Boolean = { false }): Boolean {
            if (hasUiListener()) return true
            val isHome = try { ctx.packageManager?.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName == ctx.packageName } catch (_: Throwable) { false }
            return evaluateBalEligibility(false, isHome, try { Settings.canDrawOverlays(ctx) } catch (_: Throwable) { false })
        }
    }
}
