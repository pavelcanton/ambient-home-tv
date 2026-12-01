package com.will.ambienthome

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.KeyEvent
import com.will.ambienthome.data.AppRepository
import com.will.ambienthome.data.AudioDeviceObserver
import com.will.ambienthome.data.LanWebRemoteRouter
import com.will.ambienthome.data.LanWebRemoteServer
import com.will.ambienthome.data.LauncherStore
import com.will.ambienthome.data.RootBridgeClient
import com.will.ambienthome.data.SettingsBackupCodec
import com.will.ambienthome.data.SleepTimerController
import com.will.ambienthome.data.SystemStatusHelper
import com.will.ambienthome.data.WeatherClient
import com.will.ambienthome.data.WolSender
import com.will.ambienthome.model.APP_VERSION
import com.will.ambienthome.model.AppOrdering
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.DiagnosticsSnapshot
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.NightSchedule
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WebRemoteProtocol
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Лёгкий локальный foreground-сервис LAN Web-пульта (:8765), работающий даже поверх плееров
 * с 0.0% CPU в простое (блокирующий ServerSocket.accept()). Выключается полностью из Настроек.
 */
class LanWebRemoteService : Service(), LanWebRemoteRouter.Backend {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pasteLock = Any()
    private val screenshotLock = ReentrantLock()
    private lateinit var store: LauncherStore
    private var server: LanWebRemoteServer? = null

    @Volatile private var cachedHtml: ByteArray? = null
    @Volatile private var lastScreenshotMs: Long = Long.MIN_VALUE

    override fun onCreate() {
        super.onCreate()
        store = LauncherStore(applicationContext)
        ensurePinGenerated(store)
        startSilentForeground(store.readState().features.webRemote.port)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cfg = store.readState().features.webRemote
        if (!cfg.enabled) {
            server?.stop(); server = null; safeStopForeground(); stopSelf()
            return START_NOT_STICKY
        }
        val current = server
        if (current == null || !current.isRunning() || current.boundPort() != cfg.port) {
            current?.stop(); server = null
            val srv = LanWebRemoteServer(cfg.port, LanWebRemoteRouter(this))
            if (srv.start()) {
                server = srv
                startSilentForeground(srv.boundPort())
            } else {
                safeStopForeground(); stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        server?.stop(); server = null; safeStopForeground()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun currentPin(): String = store.readState().features.webRemote.pin

    override fun htmlShell(): ByteArray {
        cachedHtml?.let { return it }
        return try {
            resources.openRawResource(R.raw.web_remote).use { it.readBytes() }.also { cachedHtml = it }
        } catch (t: Throwable) {
            safeLogWarn("Failed to read web_remote.html", t)
            "<!doctype html><html><body>Ambient Home Remote</body></html>".toByteArray(Charsets.UTF_8)
        }
    }

    override fun statusJson(): Map<String, Any?> {
        val st = store.readState()
        val emptyDiag = DiagnosticsSnapshot(null, 0L, 0L, 0L, "", 0, 0, SystemStatus())
        val diag = safeCollect("diagnostics", emptyDiag) {
            SystemStatusHelper.readDiagnostics(applicationContext, probeTorrServe = true)
        }
        val nightNow = safeCollect("night", false) {
            val cal = Calendar.getInstance()
            NightSchedule.isNightActive(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), st.features.night)
        }
        val sleep = safeCollect("sleep", SleepTimerState()) { SleepTimerController.currentState() }
        val weather = safeCollect("weather", null) { WeatherClient.getCached(st.features.weather) }
        val rawApps = safeCollect("rawApps", emptyList()) {
            AppRepository.loadLightweight(applicationContext, st.features.wol)
        }
        val visibleApps = AppRepository.orderVisible(rawApps, st.layout)
        val apps = visibleApps.map { mapOf("package" to it.packageName, "label" to it.label, "virtual" to it.isVirtual) }
        val pinnedSet = st.layout.pinnedPackages.toSet()
        val hiddenSet = st.layout.hiddenPackages
        val hiddenApps = rawApps.filter { it.packageName in hiddenSet }.distinctBy { it.packageName }
            .sortedBy { it.label.lowercase(Locale.ROOT) }
        val allApps = (visibleApps + hiddenApps).map {
            mapOf(
                "package" to it.packageName, "label" to it.label, "virtual" to it.isVirtual,
                "pinned" to (it.packageName in pinnedSet), "hidden" to (it.packageName in hiddenSet)
            )
        }
        val usb = safeCollect("usb", emptyList()) {
            AudioDeviceObserver.listExternalUsbVolumes(applicationContext).map { mapOf("id" to it.id, "label" to it.label) }
        }
        val modes = safeCollect("displayModes", emptyList()) {
            SystemStatusHelper.readDisplayModes(applicationContext).map { mapOf("w" to it.first, "h" to it.second, "fps" to it.third) }
        }
        val bridgeAvail = safeCollect("bridge", false) { RootBridgeClient.isAvailable(applicationContext) }
        val nightLabel = safeCollect("nightLabel", "") { NightSchedule.describeStatus(st.features.night, nightNow) }
        val volume = safeCollect("volume", mapOf("level" to 0, "max" to 15, "muted" to false)) { readVolumeMap() }
        return linkedMapOf(
            "ok" to true,
            "version" to APP_VERSION,
            "bridgeAvailable" to bridgeAvail,
            "wallpaperSource" to st.appearance.wallpaperSource.name,
            "nightActive" to nightNow,
            "nightMode" to st.features.night.mode.name,
            "nightLabel" to nightLabel,
            "nightStart" to st.features.night.startHour,
            "nightEnd" to st.features.night.endHour,
            "sleepActive" to sleep.active,
            "sleepRemainingSec" to sleep.remainingSec,
            "sleepBadge" to sleep.badgeText,
            "wolConfigured" to st.features.wol.isConfigured,
            "wolName" to st.features.wol.name,
            "wolMac" to st.features.wol.mac,
            "weatherCity" to st.features.weather.cityName,
            "weatherSummary" to (weather?.ambientSummary ?: ""),
            "volume" to volume,
            "layout" to mapOf(
                "dockOrder" to st.layout.dockOrder,
                "pinned" to st.layout.pinnedPackages,
                "hidden" to st.layout.hiddenPackages.sorted()
            ),
            "telemetry" to telemetryMap(diag),
            "apps" to apps,
            "allApps" to allApps,
            "usb" to usb,
            "displayModes" to modes
        )
    }

    private inline fun <T> safeCollect(name: String, fallback: T, block: () -> T): T = try {
        block()
    } catch (t: Throwable) {
        safeLogWarn("statusJson collector '$name' failed", t)
        fallback
    }

    private fun telemetryMap(diag: DiagnosticsSnapshot): Map<String, Any?> = linkedMapOf(
        "socTempC" to diag.socTempC,
        "cpuGov" to diag.cpuGov,
        "cpuFreqMhz" to diag.cpuFreqMhz,
        "gpuFreqMhz" to diag.gpuFreqMhz,
        "memAvailMb" to diag.memAvailMb,
        "memTotalMb" to diag.memTotalMb,
        "storageAvailMb" to diag.storageAvailMb,
        "storageTotalMb" to diag.storageTotalMb,
        "torrServeUp" to diag.torrServeUp,
        "uptimeSec" to diag.uptimeSec,
        "ssid" to diag.status.ssid,
        "ip" to diag.status.ip,
        "rssi" to diag.status.rssi,
        "linkSpeedMbps" to diag.status.linkSpeedMbps
    )

    override fun dispatchKeyOrText(keyCode: Int?, text: String?): Pair<Boolean, String> {
        if (keyCode != null) {
            val res = RootBridgeClient.sendKey(applicationContext, keyCode)
            return res.ok to (if (res.ok) "key_sent" else res.error)
        }
        val payload = text ?: return false to "empty_text"
        if (!RootBridgeClient.isAvailable(applicationContext)) return false to "bridge_fifo_missing"
        synchronized(pasteLock) {
            if (!commitClipboardSync(payload)) return false to "clipboard_failed"
            val res = RootBridgeClient.sendSimple(applicationContext, "PASTE")
            if (res.ok) sleepQuietly(PASTE_SETTLE_MS)
            return res.ok to (if (res.ok) "pasted" else res.error)
        }
    }

    override fun dispatchApp(action: String, pkg: String): Pair<Boolean, String> {
        if (action == "forcestop") {
            val res = RootBridgeClient.sendForceStop(applicationContext, pkg)
            return res.ok to (if (res.ok) "force_stopped" else res.error)
        }
        if (CustomShortcuts.isWolShortcut(pkg)) return dispatchWol()
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        val launch = packageManager.getLeanbackLaunchIntentForPackage(pkg)
            ?: packageManager.getLaunchIntentForPackage(pkg)
            ?: return false to "app_not_found"
        return try {
            startActivity(launch.addFlags(flags))
            true to "launched"
        } catch (t: Throwable) {
            safeLogWarn("Remote launch failed for $pkg", t)
            false to "launch_failed"
        }
    }

    override fun dispatchAction(action: String, params: Map<String, Any?>): Pair<Boolean, String> {
        return when (action) {
            "night_toggle" -> updateNightMode(null)
            "night_on" -> updateNightMode(NightMode.ON)
            "night_off" -> updateNightMode(NightMode.OFF)
            "night_auto" -> updateNightMode(NightMode.AUTO)
            "sleep_timer" -> {
                val mins = LanWebRemoteRouter.parseSleepTimerMinutes(params) ?: return false to "invalid_minutes"
                mainHandler.post { SleepTimerController.startTimer(applicationContext, mins) }
                true to if (mins == 0) "sleep_cancelled" else "sleep_${mins}m"
            }
            "next_wallpaper", "ambient_now" -> if (notifyUiEvent(action)) true to action else false to "home_not_active"
            "volume_set" -> setVolumeLevel(params)
            "volume_mute" -> toggleVolumeMute(params)
            "media_play_pause" -> dispatchGlobalMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "media_play_pause")
            "media_next" -> dispatchGlobalMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT, "media_next")
            "media_prev" -> dispatchGlobalMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "media_prev")
            "wol" -> dispatchWol()
            "hdmi_sleep" -> bridgeToPair(RootBridgeClient.sendSimple(applicationContext, "SLEEP"), "sleep_sent")
            "hdmi_wake" -> bridgeToPair(RootBridgeClient.sendSimple(applicationContext, "WAKE"), "wake_sent")
            "reboot" -> {
                if (params["confirm"] != "REBOOT") false to "confirm_required"
                else bridgeToPair(RootBridgeClient.sendSimple(applicationContext, "REBOOT"), "reboot_sent")
            }
            "afr" -> {
                val fps = LanWebRemoteRouter.parseAfrFps(params) ?: return false to "invalid_afr_mode"
                bridgeToPair(RootBridgeClient.sendAfr(applicationContext, fps), "afr_$fps")
            }
            "usb_eject" -> {
                val rawVol = params["volume"] as? String ?: return false to "invalid_volume"
                if (LanWebRemoteRouter.hasControlChar(rawVol)) return false to "invalid_volume"
                bridgeToPair(RootBridgeClient.sendEject(applicationContext, rawVol.trim { it == ' ' }), "ejected")
            }
            "wifi_reconnect" -> SystemStatusHelper.softReconnectWifi(applicationContext).let { it.success to it.message }
            "config" -> applyRemoteConfig(params)
            else -> false to "unknown_action"
        }
    }

    override fun exportBackupJson(): String = SettingsBackupCodec.encode(store.readState())

    override fun importBackupJson(rawJson: String): Pair<Boolean, String> {
        val decoded = SettingsBackupCodec.decode(rawJson, fallback = store.readState())
            ?: return false to "invalid_backup"
        SettingsBackupCodec.applyImportedState(store, decoded)
        notifyUiEvent("state_changed")
        return true to "backup_restored"
    }

    override fun dispatchDock(op: String, pkg: String, direction: String): Pair<Boolean, String> {
        if (op != "reset" && !WebRemoteProtocol.isValidPackageName(pkg)) return false to "invalid_package"
        if (op == "hide" && (pkg.equals(packageName, ignoreCase = true) || pkg.equals("com.will.ambienthome", ignoreCase = true))) {
            return false to "invalid_dock_op"
        }
        val st = store.readState()
        val visiblePkgs = if (op == "move") {
            AppRepository.orderVisible(AppRepository.loadLightweight(applicationContext, st.features.wol), st.layout)
                .map { it.packageName }
        } else emptyList()
        var applied = false
        store.updateAppsLayout { cur ->
            val next = AppOrdering.applyDockOp(cur, op, pkg, direction, visiblePkgs)
            if (next != null) { applied = true; next } else cur
        }
        if (!applied) return false to "invalid_dock_op"
        notifyUiEvent("state_changed")
        return true to "dock_updated"
    }

    override fun captureScreenshotPng(): Pair<ByteArray?, String> {
        if (!screenshotLock.tryLock()) return null to "rate_limited"
        var dispatched = false
        try {
            if (!RootBridgeClient.isAvailable(applicationContext)) return null to "bridge_fifo_missing"
            val now = LanWebRemoteRouter.monotonicClockMs()
            if (lastScreenshotMs != Long.MIN_VALUE && (now - lastScreenshotMs) in 0L until SCREENSHOT_COOLDOWN_MS) {
                return null to "rate_limited"
            }
            val dir = filesDir ?: return null to "screenshot_failed"
            val shotFile = File(dir, SCREENSHOT_FILENAME)
            val shotPath = shotFile.toPath()
            if (Files.isSymbolicLink(dir.toPath()) || Files.isSymbolicLink(shotPath) ||
                Files.isDirectory(shotPath, LinkOption.NOFOLLOW_LINKS)
            ) return null to "screenshot_failed"
            val deletedOld = try { Files.deleteIfExists(shotPath) } catch (_: Throwable) { false }
            val prevMtime = if (!deletedOld && Files.isRegularFile(shotPath, LinkOption.NOFOLLOW_LINKS)) shotFile.lastModified() else -1L
            val res = RootBridgeClient.sendSimple(applicationContext, "SCREENSHOT")
            if (!res.ok) return null to res.error
            dispatched = true
            val pollStart = LanWebRemoteRouter.monotonicClockMs()
            var ready = false
            while (!Thread.currentThread().isInterrupted && (LanWebRemoteRouter.monotonicClockMs() - pollStart) in 0L..SCREENSHOT_TIMEOUT_MS) {
                if (Files.isSymbolicLink(shotPath)) return null to "screenshot_failed"
                if (Files.isRegularFile(shotPath, LinkOption.NOFOLLOW_LINKS) && (deletedOld || shotFile.lastModified() != prevMtime)) {
                    ready = true
                    break
                }
                if (!sleepInterruptibly(50L)) return null to "screenshot_failed"
            }
            if (Thread.currentThread().isInterrupted) return null to "screenshot_failed"
            if (!ready) return null to "screenshot_timeout"
            val bytes = WebRemoteProtocol.readValidatedScreenshotPng(dir, shotFile)
                ?: return null to "screenshot_failed"
            return bytes to ""
        } finally {
            if (dispatched) lastScreenshotMs = LanWebRemoteRouter.monotonicClockMs()
            screenshotLock.unlock()
        }
    }

    override fun saveWallpaper(safeFileName: String, bytes: ByteArray): Pair<Boolean, String> {
        val saved = saveViaMediaStore(safeFileName, bytes) || saveViaDirectFile(safeFileName, bytes)
        if (!saved) return false to "storage_write_failed"
        var switched = false
        store.updateAppearance { ap ->
            if (ap.wallpaperSource == WallpaperSource.BUILTIN) {
                switched = true
                ap.copy(wallpaperSource = WallpaperSource.ALL)
            } else ap
        }
        if (switched) notifyUiEvent("state_changed")
        notifyUiEvent("wallpaper_uploaded")
        return true to (if (switched) "saved_switched_all:$safeFileName" else "saved:$safeFileName")
    }

    private fun readVolumeMap(): Map<String, Any?> {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return mapOf("level" to 0, "max" to 15, "muted" to false)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
        return mapOf("level" to cur, "max" to max, "muted" to am.isStreamMute(AudioManager.STREAM_MUSIC))
    }

    private fun setVolumeLevel(params: Map<String, Any?>): Pair<Boolean, String> {
        val level = MiniJson.asInt(params["level"]) ?: return false to "invalid_action"
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false to "audio_unavailable"
        return try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, level.coerceIn(0, max), AudioManager.FLAG_SHOW_UI)
            true to "volume_updated"
        } catch (t: Throwable) {
            safeLogWarn("setStreamVolume failed", t)
            false to "audio_unavailable"
        }
    }

    private fun toggleVolumeMute(params: Map<String, Any?>): Pair<Boolean, String> {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false to "audio_unavailable"
        val dir = when (params["muted"] as? Boolean) {
            true -> AudioManager.ADJUST_MUTE
            false -> AudioManager.ADJUST_UNMUTE
            null -> AudioManager.ADJUST_TOGGLE_MUTE
        }
        return try {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
            true to "volume_updated"
        } catch (t: Throwable) {
            safeLogWarn("adjustStreamVolume mute failed", t)
            false to "audio_unavailable"
        }
    }

    private fun dispatchGlobalMediaKey(keyCode: Int, okCode: String): Pair<Boolean, String> {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false to "audio_unavailable"
        return try {
            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
            true to okCode
        } catch (t: Throwable) {
            safeLogWarn("dispatchMediaKeyEvent($keyCode) failed", t)
            false to "audio_unavailable"
        }
    }

    private fun updateNightMode(explicit: NightMode?): Pair<Boolean, String> {
        store.updateFeatures { f ->
            val next = explicit ?: if (f.night.mode == NightMode.ON) NightMode.OFF else NightMode.ON
            f.copy(night = f.night.copy(mode = next))
        }
        notifyUiEvent("state_changed")
        return true to "night_updated"
    }

    private fun applyRemoteConfig(params: Map<String, Any?>): Pair<Boolean, String> {
        var resolvedCity: WeatherConfig? = null
        var searched = false
        val preview = LanWebRemoteRouter.applyRemoteConfigPatch(store.readState(), params) { q ->
            searched = true
            WeatherClient.searchCity(q).firstOrNull()?.let { WeatherConfig(it.name, it.lat, it.lon) }
                .also { resolvedCity = it }
        }
        if (preview.first == null) return false to preview.second
        store.replaceState { cur ->
            LanWebRemoteRouter.applyRemoteConfigPatch(cur, params) { if (searched) resolvedCity else null }.first ?: cur
        }
        notifyUiEvent("state_changed")
        return true to "config_saved"
    }

    private fun dispatchWol(): Pair<Boolean, String> {
        val st = store.readState()
        val ip = SystemStatusHelper.readSystemStatus(applicationContext).ip
        return WolSender.send(st.features.wol, ip).let { it.success to it.message }
    }

    private fun commitClipboardSync(text: String): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return writeClipboardOnMain(text)
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        if (!mainHandler.post { try { ok.set(writeClipboardOnMain(text)) } finally { latch.countDown() } }) return false
        return try {
            latch.await(1500L, TimeUnit.MILLISECONDS) && ok.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
    }

    private fun writeClipboardOnMain(text: String): Boolean = try {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm == null) false else { cm.setPrimaryClip(ClipData.newPlainText("remote", text)); true }
    } catch (t: Throwable) {
        safeLogWarn("setPrimaryClip failed", t); false
    }

    private fun saveViaMediaStore(safeFileName: String, bytes: ByteArray): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val mime = when {
            safeFileName.endsWith(".png") -> "image/png"
            safeFileName.endsWith(".webp") -> "image/webp"
            else -> "image/jpeg"
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, safeFileName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Wallpapers")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = try {
            contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (t: Throwable) { safeLogWarn("MediaStore insert failed", t); null } ?: return false
        return try {
            val stream = contentResolver.openOutputStream(uri)
            if (stream == null) { safeDeleteMediaUri(uri); return false }
            stream.use { it.write(bytes) }
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            if (contentResolver.update(uri, done, null, null) <= 0) { safeDeleteMediaUri(uri); return false }
            true
        } catch (t: Throwable) {
            safeDeleteMediaUri(uri); safeLogWarn("MediaStore wallpaper save failed", t); false
        }
    }

    private fun safeDeleteMediaUri(uri: android.net.Uri) {
        try { contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
    }

    private fun saveViaDirectFile(safeFileName: String, bytes: ByteArray): Boolean {
        var tmp: File? = null
        return try {
            val dir = File("/sdcard/Pictures/Wallpapers").apply { mkdirs() }
            if (Files.isSymbolicLink(dir.toPath())) return false
            val target = File(dir, safeFileName)
            if (Files.isSymbolicLink(target.toPath()) || target.canonicalFile.parent != dir.canonicalPath) return false
            tmp = File.createTempFile(".tmp_wp_", ".part", dir).apply { writeBytes(bytes) }
            if (Files.isSymbolicLink(target.toPath())) return false
            tmp.renameTo(target).also { if (it) tmp = null }
        } catch (t: Throwable) {
            safeLogWarn("Direct wallpaper save failed", t); false
        } finally {
            try { tmp?.delete() } catch (_: Throwable) {}
        }
    }

    private fun startSilentForeground(port: Int) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "LAN Web-пульт", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false); setSound(null, null)
            }
            nm?.createNotificationChannel(ch)
            val note = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Ambient Home Web-пульт")
                .setContentText("Активен в локальной сети (:$port)")
                .setSmallIcon(R.drawable.ic_launcher)
                .setOngoing(true)
                .build()
            startForeground(NOTIFICATION_ID, note)
        } catch (t: Throwable) { safeLogWarn("startForeground failed", t) }
    }

    private fun safeStopForeground() {
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (t: Throwable) { safeLogWarn("stopForeground failed", t) }
    }

    private fun bridgeToPair(res: RootBridgeClient.BridgeResult, okMsg: String): Pair<Boolean, String> =
        res.ok to (if (res.ok) okMsg else res.error)

    private fun sleepQuietly(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    private fun sleepInterruptibly(ms: Long): Boolean = try {
        Thread.sleep(ms); true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt(); false
    }

    companion object {
        private const val TAG = "AmbientHome"
        private const val CHANNEL_ID = "ambient_web_remote"
        private const val NOTIFICATION_ID = 3087
        private const val PASTE_SETTLE_MS = 220L
        private const val SCREENSHOT_COOLDOWN_MS = 2_000L
        private const val SCREENSHOT_TIMEOUT_MS = 8_000L
        private const val SCREENSHOT_FILENAME = "remote_shot.png"

        @Volatile private var uiEventListener: ((String) -> Unit)? = null

        fun setUiEventListener(listener: ((String) -> Unit)?) { uiEventListener = listener }

        private fun isValidSixDigitPin(pin: String): Boolean = pin.length == 6 && pin.all { it in '0'..'9' }

        fun ensurePinGenerated(store: LauncherStore): String {
            val existing = store.readState().features.webRemote.pin
            if (isValidSixDigitPin(existing)) return existing
            return store.updateFeatures { f ->
                if (isValidSixDigitPin(f.webRemote.pin)) f
                else f.copy(webRemote = f.webRemote.copy(pin = LauncherStore.generatePin()))
            }.features.webRemote.pin
        }

        fun syncRunning(ctx: Context, enabled: Boolean) {
            val intent = Intent(ctx, LanWebRemoteService::class.java)
            try {
                if (enabled) ctx.startForegroundService(intent) else ctx.stopService(intent)
            } catch (t: Throwable) { safeLogWarn("LanWebRemoteService syncRunning($enabled) failed", t) }
        }

        private fun notifyUiEvent(event: String): Boolean {
            val listener = uiEventListener ?: return false
            return try { listener.invoke(event); true } catch (t: Throwable) { safeLogWarn("uiEventListener($event) failed", t); false }
        }

        private fun safeLogWarn(msg: String, t: Throwable) {
            try { Log.w(TAG, msg, t) } catch (_: Throwable) {}
        }
    }
}
