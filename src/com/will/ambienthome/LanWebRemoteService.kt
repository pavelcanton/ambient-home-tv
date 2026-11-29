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
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import com.will.ambienthome.data.AppRepository
import com.will.ambienthome.data.AudioDeviceObserver
import com.will.ambienthome.data.LanWebRemoteRouter
import com.will.ambienthome.data.LanWebRemoteServer
import com.will.ambienthome.data.LauncherStore
import com.will.ambienthome.data.RootBridgeClient
import com.will.ambienthome.data.SleepTimerController
import com.will.ambienthome.data.SystemStatusHelper
import com.will.ambienthome.data.WeatherClient
import com.will.ambienthome.data.WolSender
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.DiagnosticsSnapshot
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.NightSchedule
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.WeatherConfig
import java.io.File
import java.nio.file.Files
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Лёгкий локальный foreground-сервис LAN Web-пульта (:8765), работающий даже поверх плееров
 * с 0.0% CPU в простое (блокирующий ServerSocket.accept()). Выключается полностью из Настроек.
 */
class LanWebRemoteService : Service(), LanWebRemoteRouter.Backend {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pasteLock = Any()
    private lateinit var store: LauncherStore
    private var server: LanWebRemoteServer? = null

    @Volatile
    private var cachedHtml: ByteArray? = null

    override fun onCreate() {
        super.onCreate()
        store = LauncherStore(applicationContext)
        ensurePinGenerated(store)
        val cfg = store.readState().features.webRemote
        startSilentForeground(cfg.port)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cfg = store.readState().features.webRemote
        if (!cfg.enabled) {
            server?.stop()
            server = null
            safeStopForeground()
            stopSelf()
            return START_NOT_STICKY
        }
        val current = server
        if (current == null || !current.isRunning() || current.boundPort() != cfg.port) {
            current?.stop()
            server = null
            val router = LanWebRemoteRouter(this)
            val srv = LanWebRemoteServer(cfg.port, router)
            if (srv.start()) {
                server = srv
                startSilentForeground(srv.boundPort())
            } else {
                safeStopForeground()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        safeStopForeground()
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
        val diag = safeCollect("diagnostics", emptyDiag) { SystemStatusHelper.readDiagnostics(applicationContext) }
        val nightNow = safeCollect("night", false) {
            val cal = Calendar.getInstance()
            NightSchedule.isNightActive(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), st.features.night)
        }
        val sleep = safeCollect("sleep", SleepTimerState()) { SleepTimerController.currentState() }
        val weather = safeCollect("weather", null) { WeatherClient.getCached(st.features.weather) }
        val apps = safeCollect("apps", emptyList()) {
            AppRepository.orderVisible(AppRepository.loadLightweight(applicationContext, st.features.wol), st.layout)
                .map { mapOf("package" to it.packageName, "label" to it.label, "virtual" to it.isVirtual) }
        }
        val usb = safeCollect("usb", emptyList()) {
            AudioDeviceObserver.listExternalUsbVolumes(applicationContext)
                .map { mapOf("id" to it.id, "label" to it.label) }
        }
        val modes = safeCollect("displayModes", emptyList()) {
            SystemStatusHelper.readDisplayModes(applicationContext)
                .map { mapOf("w" to it.first, "h" to it.second, "fps" to it.third) }
        }
        val bridgeAvail = safeCollect("bridge", false) { RootBridgeClient.isAvailable(applicationContext) }
        val nightLabel = safeCollect("nightLabel", "") { NightSchedule.describeStatus(st.features.night, nightNow) }
        return linkedMapOf(
            "ok" to true,
            "version" to "3.1.0",
            "bridgeAvailable" to bridgeAvail,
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
            "telemetry" to telemetryMap(diag),
            "apps" to apps,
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

    private fun telemetryMap(diag: DiagnosticsSnapshot): Map<String, Any?> = mapOf(
        "socTempC" to diag.socTempC,
        "cpuGov" to diag.cpuGov,
        "cpuFreqMhz" to diag.cpuFreqMhz,
        "gpuFreqMhz" to diag.gpuFreqMhz,
        "memAvailMb" to diag.memAvailMb,
        "memTotalMb" to diag.memTotalMb,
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
        if (!RootBridgeClient.isAvailable(applicationContext)) {
            return false to "bridge_fifo_missing"
        }
        synchronized(pasteLock) {
            val clipOk = commitClipboardSync(payload)
            if (!clipOk) return false to "clipboard_failed"
            val res = RootBridgeClient.sendSimple(applicationContext, "PASTE")
            return res.ok to (if (res.ok) "pasted" else res.error)
        }
    }

    override fun dispatchApp(action: String, pkg: String): Pair<Boolean, String> {
        if (action == "forcestop") {
            val res = RootBridgeClient.sendForceStop(applicationContext, pkg)
            return res.ok to (if (res.ok) "force_stopped" else res.error)
        }
        if (CustomShortcuts.isWolShortcut(pkg)) {
            return dispatchWol()
        }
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
                val mins = LanWebRemoteRouter.parseSleepTimerMinutes(params)
                    ?: return false to "invalid_minutes"
                mainHandler.post { SleepTimerController.startTimer(applicationContext, mins) }
                true to if (mins == 0) "sleep_cancelled" else "sleep_${mins}m"
            }
            "next_wallpaper", "ambient_now", "media_play_pause", "media_next" -> {
                if (notifyUiEvent(action)) true to action else false to "home_not_active"
            }
            "wol" -> dispatchWol()
            "hdmi_sleep" -> bridgeToPair(RootBridgeClient.sendSimple(applicationContext, "SLEEP"), "sleep_sent")
            "hdmi_wake" -> bridgeToPair(RootBridgeClient.sendSimple(applicationContext, "WAKE"), "wake_sent")
            "afr" -> {
                val fps = LanWebRemoteRouter.parseAfrFps(params)
                    ?: return false to "invalid_afr_mode"
                bridgeToPair(RootBridgeClient.sendAfr(applicationContext, fps), "afr_$fps")
            }
            "usb_eject" -> {
                val rawVol = params["volume"] as? String ?: return false to "invalid_volume"
                if (LanWebRemoteRouter.hasControlChar(rawVol)) return false to "invalid_volume"
                val vol = rawVol.trim { it == ' ' }
                bridgeToPair(RootBridgeClient.sendEject(applicationContext, vol), "ejected")
            }
            "wifi_reconnect" -> {
                val res = SystemStatusHelper.softReconnectWifi(applicationContext)
                res.success to res.message
            }
            "config" -> applyRemoteConfig(params)
            else -> false to "unknown_action"
        }
    }

    override fun saveWallpaper(safeFileName: String, bytes: ByteArray): Pair<Boolean, String> {
        val saved = saveViaMediaStore(safeFileName, bytes) || saveViaDirectFile(safeFileName, bytes)
        if (saved) {
            notifyUiEvent("wallpaper_uploaded")
            return true to "saved:$safeFileName"
        }
        return false to "storage_write_failed"
    }

    private fun updateNightMode(explicit: NightMode?): Pair<Boolean, String> {
        store.updateFeatures { f ->
            val next = explicit ?: when (f.night.mode) {
                NightMode.ON -> NightMode.OFF
                else -> NightMode.ON
            }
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
            LanWebRemoteRouter.applyRemoteConfigPatch(cur, params) {
                if (searched) resolvedCity else null
            }.first ?: cur
        }
        notifyUiEvent("state_changed")
        return true to "config_saved"
    }

    private fun dispatchWol(): Pair<Boolean, String> {
        val st = store.readState()
        val ip = SystemStatusHelper.readSystemStatus(applicationContext).ip
        val res = WolSender.send(st.features.wol, ip)
        return res.success to res.message
    }

    private fun commitClipboardSync(text: String): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return writeClipboardOnMain(text)
        }
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val posted = mainHandler.post {
            try {
                ok.set(writeClipboardOnMain(text))
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return false
        return try {
            latch.await(1500L, TimeUnit.MILLISECONDS) && ok.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun writeClipboardOnMain(text: String): Boolean = try {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm == null) {
            false
        } else {
            cm.setPrimaryClip(ClipData.newPlainText("remote", text))
            true
        }
    } catch (t: Throwable) {
        safeLogWarn("setPrimaryClip failed", t)
        false
    }

    private fun saveViaMediaStore(safeFileName: String, bytes: ByteArray): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val mime = if (safeFileName.endsWith(".png")) "image/png" else "image/jpeg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, safeFileName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Wallpapers")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = try {
            contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (t: Throwable) {
            safeLogWarn("MediaStore insert failed", t)
            null
        } ?: return false
        return try {
            val stream = contentResolver.openOutputStream(uri)
            if (stream == null) {
                safeDeleteMediaUri(uri)
                return false
            }
            stream.use { it.write(bytes) }
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            if (contentResolver.update(uri, done, null, null) <= 0) {
                safeDeleteMediaUri(uri)
                return false
            }
            true
        } catch (t: Throwable) {
            safeDeleteMediaUri(uri)
            safeLogWarn("MediaStore wallpaper save failed", t)
            false
        }
    }

    private fun safeDeleteMediaUri(uri: android.net.Uri) {
        try {
            contentResolver.delete(uri, null, null)
        } catch (_: Throwable) {
        }
    }

    private fun saveViaDirectFile(safeFileName: String, bytes: ByteArray): Boolean {
        var tmp: File? = null
        return try {
            val dir = File("/sdcard/Pictures/Wallpapers")
            dir.mkdirs()
            if (Files.isSymbolicLink(dir.toPath())) return false
            val dirCanon = dir.canonicalPath
            val target = File(dir, safeFileName)
            if (Files.isSymbolicLink(target.toPath())) return false
            if (target.canonicalFile.parent != dirCanon) return false
            tmp = File.createTempFile(".tmp_wp_", ".part", dir)
            tmp.writeBytes(bytes)
            if (Files.isSymbolicLink(target.toPath())) return false
            val renamed = tmp.renameTo(target)
            if (renamed) tmp = null
            renamed
        } catch (t: Throwable) {
            safeLogWarn("Direct wallpaper save failed", t)
            false
        } finally {
            try {
                tmp?.delete()
            } catch (_: Throwable) {
            }
        }
    }

    private fun startSilentForeground(port: Int) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "LAN Web-пульт", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                setSound(null, null)
            }
            nm?.createNotificationChannel(ch)
            val note = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Ambient Home Web-пульт")
                .setContentText("Активен в локальной сети (:$port)")
                .setSmallIcon(R.drawable.ic_launcher)
                .setOngoing(true)
                .build()
            startForeground(NOTIFICATION_ID, note)
        } catch (t: Throwable) {
            safeLogWarn("startForeground failed", t)
        }
    }

    private fun safeStopForeground() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (t: Throwable) {
            safeLogWarn("stopForeground failed", t)
        }
    }

    private fun bridgeToPair(res: RootBridgeClient.BridgeResult, okMsg: String): Pair<Boolean, String> =
        res.ok to (if (res.ok) okMsg else res.error)

    companion object {
        private const val TAG = "AmbientHome"
        private const val CHANNEL_ID = "ambient_web_remote"
        private const val NOTIFICATION_ID = 3087

        @Volatile
        private var uiEventListener: ((String) -> Unit)? = null

        fun setUiEventListener(listener: ((String) -> Unit)?) {
            uiEventListener = listener
        }

        private fun isValidSixDigitPin(pin: String): Boolean =
            pin.length == 6 && pin.all { it in '0'..'9' }

        fun ensurePinGenerated(store: LauncherStore): String {
            val existing = store.readState().features.webRemote.pin
            if (isValidSixDigitPin(existing)) return existing
            val updated = store.updateFeatures { f ->
                if (isValidSixDigitPin(f.webRemote.pin)) f
                else f.copy(webRemote = f.webRemote.copy(pin = LauncherStore.generatePin()))
            }
            return updated.features.webRemote.pin
        }

        fun syncRunning(ctx: Context, enabled: Boolean) {
            val intent = Intent(ctx, LanWebRemoteService::class.java)
            try {
                if (enabled) ctx.startForegroundService(intent) else ctx.stopService(intent)
            } catch (t: Throwable) {
                safeLogWarn("LanWebRemoteService syncRunning($enabled) failed", t)
            }
        }

        private fun notifyUiEvent(event: String): Boolean {
            val listener = uiEventListener ?: return false
            return try {
                listener.invoke(event)
                true
            } catch (t: Throwable) {
                safeLogWarn("uiEventListener($event) failed", t)
                false
            }
        }

        private fun safeLogWarn(msg: String, t: Throwable) {
            try {
                Log.w(TAG, msg, t)
            } catch (_: Throwable) {
            }
        }
    }
}
