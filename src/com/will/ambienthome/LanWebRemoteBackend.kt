package com.will.ambienthome

import android.content.*
import android.hardware.display.DisplayManager
import android.media.*
import android.net.*
import android.net.wifi.*
import android.os.*
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import com.will.ambienthome.data.*
import com.will.ambienthome.model.*
import java.io.File
import java.nio.file.*
import java.util.Calendar
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.roundToInt

/**
 * Реализация [LanWebRemoteRouter.Backend] для локального LAN Web-пульта Ambient Home.
 * Root package `com.will.ambienthome` сохраняет лимит `data/` = 15/15 и 0 циклов.
 */
internal class LanWebRemoteBackend(
    private val appCtx: Context,
    private val store: LauncherStore,
    private val mainHandler: Handler,
    private val notifyUiEvent: (RemoteEvent) -> Boolean,
    private val onWebRemoteConfigChanged: (Boolean) -> Unit = {},
    private val balEligibleCheck: () -> Boolean = { checkBalEligible(appCtx) }
) : LanWebRemoteRouter.Backend {

    private val pasteLock = ReentrantLock()
    private val screenshotLock = ReentrantLock()
    private val geocodeGate = Semaphore(1)
    private val pendingHomeLock = Any()
    private val pendingHomeTasks = ArrayList<Runnable>()
    private val isShutDown = AtomicBoolean(false)
    private val pendingConfigSyncTask = Runnable { if (!isShutDown.get()) onWebRemoteConfigChanged(store.readState().features.webRemote.enabled) }

    @Volatile private var cachedHtml: ByteArray? = null
    @Volatile private var lastScreenshotMs: Long = Long.MIN_VALUE
    @Volatile private var cachedTorrInstalled: Boolean = false
    @Volatile private var cachedTorrInstalledAtMs: Long = Long.MIN_VALUE

    internal var procRoot: File = File("/")
    internal var postOnMain: (Runnable) -> Boolean = { r -> quiet { mainHandler.post(r) } ?: false }
    internal var postDelayedOnMain: (Runnable, Long) -> Boolean = { r, d -> quiet { mainHandler.postDelayed(r, d) } ?: false }
    internal var removeMainCallbacks: (Runnable) -> Unit = { r -> quiet { mainHandler.removeCallbacks(r) } }
    internal var clipboardWriter: (String) -> Boolean = { writeClipboardOnMain(it) }
    internal var clipboardSyncTimeoutMs: Long = CLIPBOARD_SYNC_TIMEOUT_MS
    internal var pasteLockTimeoutMs: Long = PASTE_LOCK_TIMEOUT_MS
    internal var pasteAckTimeoutMs: Long = PASTE_ACK_TIMEOUT_MS
    internal var sendPasteCommand: (Context, String) -> Pair<RootBridgeClient.BridgeResult, Boolean> = { ctx, nonce -> RootBridgeClient.sendPaste(ctx, nonce) to true }
    internal var displayModesProvider: (() -> List<Triple<Int, Int, Float>>)? = null
    internal var nowPlayingReader: () -> NowPlayingState? = { MediaSessionBridge.readNowPlaying(appCtx) }
    internal var mediaSessionDispatcher: (String) -> Boolean? = { MediaSessionBridge.dispatchMediaAction(appCtx, it, allowFallbackKey = false).takeIf { ok -> ok } }
    internal var audioMediaKeyDispatcher: (Int, String) -> Pair<Boolean, String> = { code, okCode -> if (MediaSessionBridge.dispatchFallbackMediaKey(appCtx, code)) true to okCode else false to "audio_unavailable" }

    fun shutdown() {
        cancelPendingHomeTasks(markShutDown = true)
        safeRemoveCallbacks(pendingConfigSyncTask)
    }
    private fun drainPendingHomeTasksLocked(): List<Runnable> =
        if (pendingHomeTasks.isEmpty()) emptyList() else ArrayList(pendingHomeTasks).also { pendingHomeTasks.clear() }
    private fun cancelPendingHomeTasks(markShutDown: Boolean = false) {
        val snap = synchronized(pendingHomeLock) {
            if (markShutDown) isShutDown.set(true)
            drainPendingHomeTasksLocked()
        }
        for (r in snap) safeRemoveCallbacks(r)
    }
    fun trackPendingHomeTaskForTest(r: Runnable) { synchronized(pendingHomeLock) { if (!isShutDown.get()) pendingHomeTasks.add(r) } }
    fun pendingHomeTaskCount(): Int = synchronized(pendingHomeLock) { pendingHomeTasks.size }
    private fun safeRemoveCallbacks(r: Runnable) { quiet { removeMainCallbacks(r) } }
    private fun safePostDelayed(r: Runnable, delayMs: Long): Boolean = quiet { postDelayedOnMain(r, delayMs) } ?: false

    override fun currentPin(): String = store.readWebRemotePin()

    override fun htmlShell(): ByteArray = cachedHtml ?: try {
        appCtx.resources.openRawResource(R.raw.web_remote).use { it.readBytes() }.also { cachedHtml = it }
    } catch (t: Throwable) {
        logWarn("Failed to read web_remote.html", t)
        "<!doctype html><html><body>Ambient Home Remote</body></html>".toByteArray(Charsets.UTF_8)
    }

    override fun statusJson(): Map<String, Any?> {
        val st = store.readState()
        val diag = safeCollect("diagnostics", EMPTY_DIAG) { SystemStatusHelper.readDiagnostics(appCtx, probeTorrServe = true) }
        cachedTorrInstalled = diag.torrServeInstalled; cachedTorrInstalledAtMs = LanWebRemoteRouter.monotonicClockMs()
        val bridgeErr = safeCollect<String?>("bridge", "bridge_io_error") { RootBridgeClient.probeAvailabilityError(appCtx) }
        val nightNow = safeCollect("night", false) { isNightNow(st.features.night) }
        val sleep = safeCollect("sleep", SleepTimerState()) { SleepTimerController.currentState() }
        val weather = safeCollect("weather", null) { WeatherClient.getCached(st.features.weather) }
        val rawApps = safeCollect("rawApps", emptyList()) { AppRepository.loadLightweight(appCtx, st.features.wol) }
        val (apps, allApps) = RemoteApiHelpers.buildStatusAppLists(AppRepository.orderVisible(rawApps, st.layout), rawApps, st.layout.pinnedPackages.toSet(), st.layout.hiddenPackages, RootBridgeClient::canForceStop)
        val usb = safeCollect("usb", emptyList()) { AudioDeviceObserver.listExternalUsbVolumes(appCtx).map { mapOf("id" to it.id, "label" to it.label) } }
        val modes = RemoteApiHelpers.formatDisplayModes(safeCollect("displayModes", emptyList()) { readExactDisplayModes() })
        val activeRate = safeCollect("activeFps", 0f) { activeDisplayRefreshRate() }
        val (undoAvail, undoWr) = safeCollect("backupUndo", false to null) { SettingsBackupCodec.inspectPreImportUndo(appCtx, st) }
        return linkedMapOf(
            "ok" to true, "version" to APP_VERSION, "bridgeAvailable" to (bridgeErr == null), "bridgeError" to bridgeErr,
            "balEligible" to safeCollect("balEligible", false) { balEligibleCheck() }, "notifListenerGranted" to safeCollect("notifListener", false) { MediaSessionBridge.isListenerGranted(appCtx) },
            "wallpaperSource" to st.appearance.wallpaperSource.name, "wallpaperLocked" to st.appearance.wallpaperLocked,
            "clockStyle" to st.appearance.clockStyle.name, "homeMode" to st.appearance.homeMode.name,
            "nightActive" to nightNow, "nightMode" to st.features.night.mode.name, "nightLabel" to safeCollect("nightLabel", "") { NightSchedule.describeStatus(st.features.night, nightNow) },
            "nightStart" to st.features.night.startHour, "nightEnd" to st.features.night.endHour,
            "sleepActive" to sleep.active, "sleepRemainingSec" to sleep.remainingSec, "sleepBadge" to sleep.badgeText, "sleepHdmiOff" to st.features.sleepHdmiOff,
            "activeDisplayFps" to (if (activeRate > 0f) activeRate.roundToInt() else 0), "activeDisplayRefreshRate" to activeRate,
            "torrServeInstalled" to diag.torrServeInstalled, "nowPlaying" to safeCollect("nowPlaying", null) { readNowPlayingMap() },
            "wolConfigured" to st.features.wol.isConfigured, "wolName" to st.features.wol.name, "wolMac" to st.features.wol.mac,
            "weatherCity" to st.features.weather.cityName, "weatherSummary" to (weather?.ambientSummary ?: ""),
            "volume" to safeCollect("volume", DEFAULT_VOLUME) { readVolumeMap() }, "layout" to mapOf("dockOrder" to st.layout.dockOrder, "pinned" to st.layout.pinnedPackages, "hidden" to st.layout.hiddenPackages.sorted()),
            "backupUndoAvailable" to undoAvail, "hasBackupUndo" to undoAvail,
            "backupUndoDisablesWebRemote" to (undoWr?.enabled == false), "backupUndoWebRemotePort" to undoWr?.port, "webRemotePort" to st.features.webRemote.port,
            "uploadedWallpapers" to safeCollect("wallpapers", emptyList()) { listWallpapers() },
            "telemetry" to RemoteApiHelpers.buildTelemetryMap(diag), "apps" to apps, "allApps" to allApps, "usb" to usb, "displayModes" to modes
        )
    }

    override fun statusLiteJson(): Map<String, Any?> {
        val st = store.readState()
        val lite = safeCollect("liteMetrics", EMPTY_LITE) { RemoteApiHelpers.readLiteProcMetrics(File(procRoot, "proc"), File(procRoot, "sys/class/thermal")) }
        val nightNow = safeCollect("night", false) { isNightNow(st.features.night) }
        val sleep = safeCollect("sleep", SleepTimerState()) { SleepTimerController.currentState() }
        val activeRate = safeCollect("activeFps", 0f) { activeDisplayRefreshRate() }
        return linkedMapOf(
            "ok" to true, "bridgeAvailable" to safeCollect("bridge", false) { RootBridgeClient.isAvailable(appCtx) },
            "volume" to safeCollect("volume", DEFAULT_VOLUME) { readVolumeMap() },
            "nightActive" to nightNow, "nightMode" to st.features.night.mode.name,
            "nightLabel" to safeCollect("nightLabel", "") { NightSchedule.describeStatus(st.features.night, nightNow) },
            "sleepActive" to sleep.active, "sleepRemainingSec" to sleep.remainingSec, "sleepBadge" to sleep.badgeText, "sleepHdmiOff" to st.features.sleepHdmiOff,
            "nowPlaying" to safeCollect("nowPlaying", null) { readNowPlayingMap() },
            "socTempC" to lite.socTempC, "wifiRssi" to safeCollect("wifiRssi", -127) { readLiteWifiRssi() },
            "ram" to mapOf("availMb" to lite.memAvailMb, "totalMb" to lite.memTotalMb), "uptimeSec" to lite.uptimeSec,
            "activeDisplayFps" to (if (activeRate > 0f) activeRate.roundToInt() else 0),
            "torrServeInstalled" to safeCollect("torrInstalled", false) { cachedTorrServeInstalled() }
        )
    }

    private fun appEntryMap(a: AppEntry, pinned: Set<String>, hidden: Set<String>, includeHidden: Boolean): Map<String, Any?> =
        linkedMapOf<String, Any?>("package" to a.packageName, "label" to a.label, "virtual" to a.isVirtual, "pinned" to (a.packageName in pinned), "canForceStop" to (!a.isVirtual && RootBridgeClient.canForceStop(a.packageName))).apply { if (includeHidden) put("hidden", a.packageName in hidden) }

    private inline fun <T> safeCollect(name: String, fallback: T, block: () -> T): T =
        try { block() } catch (t: Throwable) { logWarn("statusJson '$name' failed", t); fallback }

    override fun dispatchKeyOrText(keyCode: Int?, text: String?): Pair<Boolean, String> {
        if (keyCode != null) return bridgeToPair(RootBridgeClient.sendKey(appCtx, keyCode), "key_sent")
        val payload = text ?: return false to "empty_text"
        if (isShutDown.get() || Thread.currentThread().isInterrupted) return false to "clipboard_failed"
        val locked = try { pasteLock.tryLock(pasteLockTimeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false to "clipboard_failed" }
        if (!locked) return false to "service_unavailable"
        try {
            if (isShutDown.get() || Thread.currentThread().isInterrupted || !commitClipboardSync(payload)) return false to "clipboard_failed"
            val prep = RemoteApiHelpers.preparePasteAck(safeFilesDir(), PASTE_ACK_FILENAME)
            val nonce = RemoteApiHelpers.nextPasteAckNonce()
            val (res, nonceSent) = sendPasteCommand(appCtx, nonce)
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
        val (validUrl, urlErr) = WebRemoteProtocol.validateOpenUrl(url)
        if (validUrl == null) return false to urlErr
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(validUrl).normalizeScheme()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply { if (!pkg.isNullOrEmpty()) setPackage(pkg) }
            appCtx.startActivity(intent); true to "url_opened"
        } catch (t: Throwable) { logWarn("Remote openUrl failed", t); false to "open_url_failed" }
    }
    override fun dispatchApp(action: String, pkg: String): Pair<Boolean, String> {
        if (action == "forcestop") return bridgeToPair(RootBridgeClient.sendForceStop(appCtx, pkg), "force_stopped")
        if (CustomShortcuts.isWolShortcut(pkg)) return dispatchWol()
        if (!balEligibleCheck()) return false to "bal_blocked_not_default_home"
        return if (AppRepository.launchByPackage(appCtx, pkg)) true to "launched" else false to "launch_failed"
    }

    override fun dispatchAction(action: String, params: Map<String, Any?>): Pair<Boolean, String> {
        MEDIA_KEY_CODES[action]?.let { return dispatchMediaTransport(action, it) }
        return when (action) {
            "night_toggle" -> updateNightMode(null); "night_on" -> updateNightMode(NightMode.ON)
            "night_off" -> updateNightMode(NightMode.OFF); "night_auto" -> updateNightMode(NightMode.AUTO)
            "sleep_timer" -> LanWebRemoteRouter.parseSleepTimerMinutes(params)?.let { m -> SleepTimerController.armFromRemote(appCtx, m); true to if (m == 0) "sleep_cancelled" else "sleep_${m}m" } ?: (false to "invalid_minutes")
            "next_wallpaper" -> stepWallpaper(RemoteEvent.NEXT_WALLPAPER, +1); "prev_wallpaper" -> stepWallpaper(RemoteEvent.PREV_WALLPAPER, -1)
            "ambient_now" -> openHomeAndNotify(RemoteEvent.AMBIENT_NOW); "audio_blackout" -> openHomeAndNotify(RemoteEvent.AUDIO_BLACKOUT)
            "volume_set" -> setVolumeLevel(params); "volume_step" -> stepVolumeLevel(params); "volume_mute" -> toggleVolumeMute(params)
            "app_info" -> openSettingsAction("app_info", "app_not_found") { AppRepository.openAppInfo(appCtx, (params["package"] as? String)?.trim { it == ' ' }.orEmpty()) }
            "open_bt_settings" -> openSettingsAction("open_bt_settings") { AudioDeviceObserver.openBluetoothSettings(appCtx) }
            "open_wifi_settings" -> openSettingsAction("open_wifi_settings") { AppRepository.openWifiSettings(appCtx) }
            "open_android_settings" -> openSettingsAction("open_android_settings") { AppRepository.openAndroidSettings(appCtx) }
            "wol" -> dispatchWol()
            "hdmi_sleep" -> bridgeToPair(RootBridgeClient.sendSimple(appCtx, "SLEEP"), "sleep_sent")
            "hdmi_wake" -> { SleepTimerController.onUserWake(appCtx); bridgeToPair(RootBridgeClient.sendSimple(appCtx, "WAKE"), "wake_sent") }
            "reboot" -> if (params["confirm"] != "REBOOT") false to "confirm_required" else bridgeToPair(RootBridgeClient.sendSimple(appCtx, "REBOOT"), "reboot_sent")
            "afr" -> dispatchAfr(params)
            "usb_eject" -> (params["volume"] as? String)?.takeUnless(WebRemoteProtocol::hasControlChar)?.let { bridgeToPair(RootBridgeClient.sendEject(appCtx, it.trim { c -> c == ' ' }), "ejected") } ?: (false to "invalid_volume")
            "wifi_reconnect" -> SystemStatusHelper.softReconnectWifi(appCtx).let { it.success to it.message }
            "undo_backup" -> rollbackBackup()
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
            action.startsWith("night_") -> store.readState().features.night.let { n -> val act = isNightNow(n); mapOf("nightActive" to act, "nightMode" to n.mode.name, "nightLabel" to NightSchedule.describeStatus(n, act)) }
            action == "sleep_timer" -> SleepTimerController.currentState().let { s -> mapOf("sleepActive" to s.active, "sleepRemainingSec" to s.remainingSec, "sleepBadge" to s.badgeText, "sleepHdmiOff" to store.readState().features.sleepHdmiOff) }
            action == "afr" -> LanWebRemoteRouter.parseAfrRate(params)?.let { rate ->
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
            SettingsBackupCodec.ImportStatus.APPLIED -> { notifyUiEvent(RemoteEvent.STATE_CHANGED); maybeSyncWebRemote(res.beforeState, res.afterState); Triple(true, "backup_restored", res.warnings) }
        }
    }
    override fun rollbackBackup(): Pair<Boolean, String> {
        val res = SettingsBackupCodec.restorePreImportUndo(appCtx, store)
        if (!res.success || res.state == null) return false to when {
            res.notFound -> "undo_unavailable"; res.unsupportedFutureSchema -> "unsupported_schema_version"
            res.message == "Ошибка записи отката" -> "storage_write_failed"; else -> "invalid_backup"
        }
        notifyUiEvent(RemoteEvent.STATE_CHANGED); maybeSyncWebRemote(res.previousState, res.state)
        return true to "backup_rolled_back"
    }
    private fun maybeSyncWebRemote(before: LauncherState?, after: LauncherState?) {
        val b = before?.features?.webRemote ?: return; val a = after?.features?.webRemote ?: return
        if (a.enabled != b.enabled || a.port != b.port) synchronized(pendingHomeLock) {
            if (!isShutDown.get()) { safeRemoveCallbacks(pendingConfigSyncTask); safePostDelayed(pendingConfigSyncTask, 350L) }
        }
    }

    override fun listWallpapers(): List<Map<String, Any?>> = WallpaperRepository.listUploadedWallpapers(appCtx).map { linkedMapOf<String, Any?>("name" to it.name, "sizeBytes" to it.sizeBytes, "modifiedMs" to it.modifiedMs) }
    override fun selectWallpaper(safeFileName: String): Pair<Boolean, String> {
        val file = WallpaperRepository.resolveUploadedWallpaper(appCtx, safeFileName) ?: return false to "wallpaper_not_found"
        repeat(3) {
            val target = customTargetSource(store.readState().appearance.wallpaperSource)
            val idx = WallpaperRepository.indexOfCustomFile(appCtx, target, file)
            if (idx < 0) return false to "wallpaper_not_found"
            var retry = false
            val (code, _, _) = store.replaceStateIfChanged({ cur ->
                if (customTargetSource(cur.appearance.wallpaperSource) != target) { retry = true; null }
                else cur.copy(appearance = cur.appearance.copy(wallpaperSource = target).withWallpaperIndex(target, idx))
            })
            if (!retry) {
                if (code < 0) return false to "wallpaper_not_found"
                notifyUiEvent(RemoteEvent.WALLPAPER_UPLOADED); return true to "wallpaper_selected:$safeFileName"
            }
        }
        return false to "wallpaper_not_found"
    }
    override fun deleteWallpaper(safeFileName: String): Pair<Boolean, String> {
        if (!WallpaperRepository.deleteUploadedWallpaper(appCtx, safeFileName)) return false to "wallpaper_not_found"
        notifyUiEvent(RemoteEvent.WALLPAPER_UPLOADED); return true to "wallpaper_deleted:$safeFileName"
    }

    override fun dispatchDock(op: String, pkg: String, direction: String, includeHidden: Boolean): Pair<Boolean, String> {
        if (op != "reset" && !WebRemoteProtocol.isValidPackageName(pkg)) return false to "invalid_package"
        if (op == "hide" && (pkg.equals(appCtx.packageName, ignoreCase = true) || pkg.equals("com.will.ambienthome", ignoreCase = true))) return false to "invalid_dock_op"
        val rawApps = if (op == "move") AppRepository.loadLightweight(appCtx, store.readState().features.wol) else emptyList()
        var applied = false; var changed = false; var limitExceeded = false
        store.updateAppsLayout { cur ->
            if ((op == "pin" && pkg !in cur.pinnedPackages && cur.pinnedPackages.size >= AppOrdering.MAX_LAYOUT_ITEMS) ||
                (op == "hide" && pkg !in cur.hiddenPackages && cur.hiddenPackages.size >= AppOrdering.MAX_LAYOUT_ITEMS)) {
                limitExceeded = true; return@updateAppsLayout cur
            }
            val vis = if (op == "move") AppRepository.orderVisible(rawApps, cur).map { it.packageName } else emptyList()
            val next = AppOrdering.applyDockOp(cur, op, pkg, direction, vis, includeHidden)
            if (next != null) { applied = true; changed = (next != cur); next } else cur
        }
        if (limitExceeded) return false to "dock_limit_exceeded"
        if (!applied) return false to "invalid_dock_op"
        if (changed) notifyUiEvent(RemoteEvent.STATE_CHANGED)
        return true to (if (changed) "dock_updated" else "dock_unchanged")
    }

    override fun captureScreenshotPng(): Pair<ByteArray?, String> {
        if (isShutDown.get() || Thread.currentThread().isInterrupted) return null to "screenshot_failed"
        if (!screenshotLock.tryLock()) return null to "screenshot_rate_limited"
        var dispatched = false
        try {
            if (isShutDown.get() || Thread.currentThread().isInterrupted) return null to "screenshot_failed"
            val now = LanWebRemoteRouter.monotonicClockMs()
            if (lastScreenshotMs != Long.MIN_VALUE && (now - lastScreenshotMs) in 0L until SCREENSHOT_COOLDOWN_MS) return null to "screenshot_rate_limited"
            val p = RemoteApiHelpers.prepareScreenshotFiles(safeFilesDir(), SCREENSHOT_FILENAME, SCREENSHOT_ERR_FILENAME) ?: return null to "screenshot_failed"
            if (isShutDown.get() || Thread.currentThread().isInterrupted) return null to "screenshot_failed"
            val res = RootBridgeClient.sendSimple(appCtx, "SCREENSHOT")
            if (!res.ok) return null to res.error
            dispatched = true
            val shotPath = p.shotFile.toPath(); val errPath = p.errFile.toPath()
            val pollStart = LanWebRemoteRouter.monotonicClockMs(); var ready = false
            while (!isShutDown.get() && !Thread.currentThread().isInterrupted && (LanWebRemoteRouter.monotonicClockMs() - pollStart) in 0L..SCREENSHOT_TIMEOUT_MS) {
                if (WebRemoteProtocol.isSymlinkPath(shotPath) || Files.isSymbolicLink(shotPath) || WebRemoteProtocol.isSymlinkPath(errPath) || Files.isSymbolicLink(errPath)) return null to "screenshot_failed"
                if (Files.isRegularFile(shotPath, LinkOption.NOFOLLOW_LINKS) && (p.delShot || p.shotFile.lastModified() != p.prevShotMtime)) { ready = true; break }
                if (Files.isRegularFile(errPath, LinkOption.NOFOLLOW_LINKS) && (p.delErr || p.errFile.lastModified() != p.prevErrMtime)) RemoteApiHelpers.readScreenshotError(p.errFile)?.let { return null to it }
                if (!sleepInterruptibly(50L)) return null to "screenshot_failed"
            }
            if (isShutDown.get() || Thread.currentThread().isInterrupted) return null to "screenshot_failed"
            if (!ready) return null to "screenshot_timeout"
            return (WebRemoteProtocol.readValidatedScreenshotPng(p.dir, p.shotFile) ?: return null to "screenshot_failed") to ""
        } finally {
            if (dispatched) lastScreenshotMs = LanWebRemoteRouter.monotonicClockMs()
            screenshotLock.unlock()
        }
    }

    override fun saveWallpaper(safeFileName: String, bytes: ByteArray): Pair<Boolean, String> {
        val cleanName = WebRemoteProtocol.sanitizeWallpaperFilename(safeFileName) ?: return false to "invalid_filename"
        if (bytes.isEmpty()) return false to "empty_upload"
        if (bytes.size > WebRemoteProtocol.MAX_UPLOAD_BYTES) return false to "payload_too_large"
        if (!WebRemoteProtocol.hasValidImageUpload(bytes, cleanName)) return false to "invalid_image_magic"
        val savedFile = WallpaperRepository.saveUploadedWallpaper(appCtx, cleanName, bytes) ?: return false to "storage_write_failed"
        repeat(3) {
            val target = customTargetSource(store.readState().appearance.wallpaperSource)
            val idx = WallpaperRepository.indexOfCustomFile(appCtx, target, savedFile)
            if (idx < 0) return false to "wallpaper_not_found"
            var retry = false; var switched = false
            val (code, _, _) = store.replaceStateIfChanged({ cur ->
                if (customTargetSource(cur.appearance.wallpaperSource) != target) { retry = true; null }
                else {
                    switched = (cur.appearance.wallpaperSource != target)
                    cur.copy(appearance = cur.appearance.copy(wallpaperSource = target).withWallpaperIndex(target, idx))
                }
            })
            if (!retry) {
                if (code < 0) return false to "wallpaper_not_found"
                notifyUiEvent(RemoteEvent.WALLPAPER_UPLOADED)
                return true to (if (switched) "saved_switched_all:$cleanName" else "saved:$cleanName")
            }
        }
        return false to "wallpaper_not_found"
    }
    private fun stepWallpaper(event: RemoteEvent, delta: Int): Pair<Boolean, String> {
        if (notifyUiEvent(event)) return true to event.actionCode
        repeat(3) {
            val previewSrc = store.readState().appearance.wallpaperSource
            val previewCount = WallpaperRepository.playlistSize(appCtx, previewSrc).coerceAtLeast(1)
            var matched = false
            store.updateAppearance { ap ->
                if (ap.wallpaperSource != previewSrc) ap
                else { matched = true; ap.withWallpaperIndex(previewSrc, WallpaperSource.nextIndex(ap.wallpaperIndexFor(previewSrc), previewCount, delta)) }
            }
            if (matched) return true to event.actionCode
        }
        return true to event.actionCode
    }
    private fun openHomeAndNotify(event: RemoteEvent): Pair<Boolean, String> {
        cancelPendingHomeTasks()
        if (notifyUiEvent(event)) return true to event.actionCode
        if (!balEligibleCheck()) {
            if (!RootBridgeClient.sendKey(appCtx, KeyEvent.KEYCODE_HOME).ok) return false to "bal_blocked_not_default_home"
            scheduleHomeRetryCallbacks(event); return true to event.actionCode
        }
        return try {
            appCtx.startActivity(buildHomeLaunchIntent(appCtx.packageName)); scheduleHomeRetryCallbacks(event); true to event.actionCode
        } catch (t: Throwable) { logWarn("openHomeAndNotify($event) failed", t); false to "home_not_active" }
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
                pendingHomeTasks.add(task)
                if (!safePostDelayed(task, d)) pendingHomeTasks.remove(task)
            }
        }
        for (old in superseded) safeRemoveCallbacks(old)
    }

    private fun readVolumeMap(): Map<String, Any?> {
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return DEFAULT_VOLUME
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return mapOf("level" to am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max), "max" to max, "muted" to am.isStreamMute(AudioManager.STREAM_MUSIC))
    }
    private inline fun withAudio(opName: String, block: (AudioManager) -> Pair<Boolean, String>): Pair<Boolean, String> {
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false to "audio_unavailable"
        return try { block(am) } catch (t: Throwable) { logWarn("$opName failed", t); false to "audio_unavailable" }
    }
    private fun setVolumeLevel(params: Map<String, Any?>): Pair<Boolean, String> {
        val level = MiniJson.asInt(params["level"]) ?: return false to "invalid_action"
        return withAudio("setStreamVolume") { am ->
            am.setStreamVolume(AudioManager.STREAM_MUSIC, level.coerceIn(0, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)), AudioManager.FLAG_SHOW_UI); true to "volume_updated"
        }
    }
    private fun stepVolumeLevel(params: Map<String, Any?>): Pair<Boolean, String> {
        val delta = MiniJson.asInt(params["delta"]) ?: return false to "invalid_action"
        if (delta !in -5..5 || delta == 0) return false to "invalid_action"
        return withAudio("stepVolumeLevel") { am ->
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, (am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max) + delta).coerceIn(0, max), AudioManager.FLAG_SHOW_UI); true to "volume_updated"
        }
    }
    private fun toggleVolumeMute(params: Map<String, Any?>): Pair<Boolean, String> {
        val dir = when (params["muted"] as? Boolean) { true -> AudioManager.ADJUST_MUTE; false -> AudioManager.ADJUST_UNMUTE; null -> AudioManager.ADJUST_TOGGLE_MUTE }
        return withAudio("adjustStreamVolume") { am ->
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
            true to (if (am.isStreamMute(AudioManager.STREAM_MUSIC)) "volume_muted" else "volume_unmuted")
        }
    }

    private fun dispatchMediaTransport(action: String, fallbackKeyCode: Int): Pair<Boolean, String> =
        if (quiet { mediaSessionDispatcher(action) } == true) true to action else audioMediaKeyDispatcher(fallbackKeyCode, action)
    private fun updateNightMode(explicit: NightMode?): Pair<Boolean, String> {
        store.updateFeatures { f -> f.copy(night = f.night.copy(mode = explicit ?: if (isNightNow(f.night)) NightMode.OFF else NightMode.ON)) }
        notifyUiEvent(RemoteEvent.STATE_CHANGED); return true to "night_updated"
    }
    private fun isNightNow(cfg: NightConfig): Boolean = Calendar.getInstance().let { NightSchedule.isNightActive(it.get(Calendar.HOUR_OF_DAY), it.get(Calendar.MINUTE), cfg) }
    private fun readNowPlayingMap(): Map<String, Any?>? = nowPlayingReader()?.let { RemoteApiHelpers.formatNowPlayingMap(it) }
    private fun currentDisplayMode(): Display.Mode? = quiet { (appCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)?.mode }
    private fun readExactDisplayModes(): List<Triple<Int, Int, Float>> {
        displayModesProvider?.let { return it() }
        val raw = quiet {
            (appCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)?.supportedModes
                ?.filter { it.physicalWidth > 0 && it.physicalHeight > 0 && it.refreshRate.isFinite() && it.refreshRate > 0f }
                ?.map { Triple(it.physicalWidth, it.physicalHeight, it.refreshRate) }?.distinct()
        }.orEmpty()
        return raw.ifEmpty { SystemStatusHelper.readDisplayModes(appCtx).map { Triple(it.first, it.second, it.third.toFloat()) } }
    }
    private fun activeDisplayRefreshRate(): Float = quiet {
        currentDisplayMode()?.refreshRate?.takeIf { it.isFinite() && it > 0f } ?: SystemStatusHelper.activeDisplayFps(appCtx).toFloat()
    } ?: 0f

    private fun dispatchAfr(params: Map<String, Any?>): Pair<Boolean, String> {
        val rate = LanWebRemoteRouter.parseAfrRate(params) ?: return false to "invalid_afr_mode"
        if (rate == 0.0) return bridgeToPair(RootBridgeClient.sendAfr(appCtx, 0), "afr_0")
        val t = resolveAfrTargetFor(params, rate) ?: return false to "invalid_afr_mode"
        return bridgeToPair(RootBridgeClient.sendAfr(appCtx, t.width, t.height, t.refreshRateStr), "afr_${t.refreshRateStr}")
    }
    private fun resolveAfrTargetFor(params: Map<String, Any?>, rate: Double): RemoteApiHelpers.AfrTarget? {
        val cur = currentDisplayMode()
        return RemoteApiHelpers.resolveAfrTarget(params, rate, readExactDisplayModes(), cur?.physicalWidth ?: 0, cur?.physicalHeight ?: 0)
    }

    private fun resolveAfrDimensions(params: Map<String, Any?>, fps: Int): Pair<Int, Int>? {
        if (params.containsKey("w") || params.containsKey("h")) {
            val w = MiniJson.asInt(params["w"]) ?: return null; val h = MiniJson.asInt(params["h"]) ?: return null
            return if (w in 640..4096 && h in 480..2160) (w to h) else null
        }
        val cur = currentDisplayMode()
        return selectBestAfrDimensions(SystemStatusHelper.readDisplayModes(appCtx), cur?.physicalWidth ?: 0, cur?.physicalHeight ?: 0, fps)
    }
    fun selectBestAfrDimensions(modes: List<Triple<Int, Int, Int>>, curW: Int, curH: Int, fps: Int): Pair<Int, Int> =
        RemoteApiHelpers.selectBestAfrDimensionsInt(modes, curW, curH, fps)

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
            if (patched == null) { commitErr = err.ifEmpty { "invalid_action" }; null } else patched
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
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return@quiet -127
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@quiet -127
        val ti = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) caps.transportInfo as? WifiInfo else null
        (ti?.rssi ?: (appCtx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo?.rssi ?: -127).coerceAtLeast(-127)
    } ?: -127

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
        private const val TAG = "AmbientHome"
        private const val PASTE_SETTLE_MS = 220L; private const val PASTE_LOCK_TIMEOUT_MS = 250L; private const val PASTE_ACK_TIMEOUT_MS = 5_500L; private const val PASTE_ACK_POLL_MS = 20L
        private const val CLIPBOARD_SYNC_TIMEOUT_MS = 1_500L; private const val SCREENSHOT_COOLDOWN_MS = 2_000L
        private const val SCREENSHOT_TIMEOUT_MS = 8_000L; private const val TORRSERVE_INSTALLED_TTL_MS = 15_000L
        private const val SCREENSHOT_FILENAME = "remote_shot.png"; private const val SCREENSHOT_ERR_FILENAME = "remote_shot.err"; private const val PASTE_ACK_FILENAME = "bridge_paste.ack"
        private val HOME_RETRY_DELAYS_MS = longArrayOf(250L, 650L, 1200L)
        private val EMPTY_DIAG = DiagnosticsSnapshot(null, 0L, 0L, 0L, "", 0, 0, SystemStatus())
        private val EMPTY_LITE = RemoteApiHelpers.LiteProcMetrics(null, 0L, 0L, 0L)
        private val DEFAULT_VOLUME = mapOf("level" to 0, "max" to 15, "muted" to false)
        private val MEDIA_KEY_CODES = mapOf(
            "media_play" to KeyEvent.KEYCODE_MEDIA_PLAY, "media_pause" to KeyEvent.KEYCODE_MEDIA_PAUSE,
            "media_play_pause" to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "media_next" to KeyEvent.KEYCODE_MEDIA_NEXT,
            "media_prev" to KeyEvent.KEYCODE_MEDIA_PREVIOUS, "media_rewind" to KeyEvent.KEYCODE_MEDIA_REWIND,
            "media_ff" to KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, "media_stop" to KeyEvent.KEYCODE_MEDIA_STOP
        )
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
