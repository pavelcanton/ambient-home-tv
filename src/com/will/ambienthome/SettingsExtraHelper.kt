package com.will.ambienthome

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.View
import android.widget.*
import com.will.ambienthome.data.*
import com.will.ambienthome.model.*
import com.will.ambienthome.ui.*
import java.io.InputStream
import java.util.Calendar
import java.util.concurrent.ExecutorService

internal class SettingRow(
    val root: LinearLayout, private val titleTv: TextView, private val valueTv: TextView, private val cyclic: Boolean
) {
    fun bind(title: String, value: String = "") {
        titleTv.text = title; valueTv.visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
        if (value.isNotEmpty()) valueTv.text = if (cyclic) "◀  $value  ▶" else value
    }
    fun requestFocus() { root.requestFocus() }
}

/** Помощник расширенных секций настроек Ambient Home 3.2.1. */
internal class SettingsExtraHelper(
    private val activity: Activity, private val store: LauncherStore, private val mainHandler: Handler,
    private val ioRunner: (() -> Unit) -> Unit, private val netRunner: (() -> Unit) -> Unit, private val host: Host
) {

    companion object { const val REQ_IMPORT_BACKUP = 2002 }

    interface Host {
        fun addSection(title: String); fun addRow(onClick: () -> Unit): SettingRow; fun addCyclicRow(onStep: (Int) -> Unit): SettingRow
        fun currentState(): LauncherState; fun currentIp(): String; fun currentSsid(): String
        fun isBridgeAvailable(): Boolean; fun isNotifListenerGranted(): Boolean; fun bootAppLabel(): String
        fun hasPreImportUndo(): Boolean; fun isResumedNow(): Boolean; fun onStateChanged(next: LauncherState)
        fun showManagedDialog(build: (() -> Unit) -> Dialog): Dialog?; fun nextDialogGen(): Long
        fun invalidateDialogGen(); fun isDialogGenCurrent(gen: Long): Boolean; fun markExternalSettingsOpened()
        fun onBootLabelResolved(pkg: String, label: String); fun onBackupImported(applied: LauncherState)
    }

    private val citySearchGen = GenerationGate(); private val exportGen = GenerationGate()
    private val statusLock = Any(); private val safLock = Any()
    @Volatile private var destroyed: Boolean = false
    @Volatile private var awaitingWebRemoteStatus: Boolean = false
    @Volatile private var awaitingNotifPermission: Boolean = false
    @Volatile private var pendingWebRemoteStatus: LanWebRemoteService.ServerStatus? = null
    @Volatile private var ownedStatusListener: ((LanWebRemoteService.ServerStatus) -> Unit)? = null
    private var ownedExactPermListener: ((Boolean) -> Unit)? = null; private var lastExactAlarmsGranted: Boolean? = null
    private var activeWebRemoteDialog: Dialog? = null; private var safExecutor: ExecutorService? = null

    @Volatile internal var mainPoster: ((Runnable) -> Boolean)? = null; @Volatile internal var bootIdReader: (() -> String)? = null
    @Volatile internal var pinEnsurer: (() -> String)? = null; @Volatile internal var backupExporter: ((Context, LauncherState) -> SettingsBackupCodec.BackupResult)? = null
    @Volatile internal var webRemoteSync: ((Context, Boolean) -> Unit)? = null; @Volatile internal var webRemoteDialogUpdater: ((Dialog?, Boolean, String, String, String, String) -> Boolean)? = null
    @Volatile internal var webRemoteDialogBuilder: ((Boolean, String, String, String, String, () -> Unit) -> Dialog)? = null
    @Volatile internal var toastEmitter: ((String) -> Unit)? = null; @Volatile internal var activityAliveCheck: (() -> Boolean)? = null
    @Volatile internal var appContextProvider: (() -> Context)? = null; @Volatile internal var rowsBinder: (() -> Unit)? = null
    @Volatile internal var exactAlarmChecker: ((Context) -> Boolean)? = null; @Volatile internal var exactAlarmSettingsOpener: ((Context) -> Boolean)? = null
    @Volatile internal var bridgeAvailabilityReader: ((Context) -> Boolean)? = null
    @Volatile internal var sleepPickerDialogBuilder: ((Boolean, Boolean, String, () -> Unit) -> Dialog)? = null
    @Volatile internal var sdkIntProvider: (() -> Int)? = null; @Volatile internal var notifPermissionChecker: (() -> Boolean)? = null
    @Volatile internal var notifPermissionRequester: ((Array<String>, Int) -> Unit)? = null
    @Volatile internal var safPickerOpener: (() -> Boolean)? = null
    @Volatile internal var confirmDialogBuilder: ((String, String, String, () -> Unit, () -> Unit) -> Dialog)? = null
    @Volatile internal var safStreamOpener: ((Context, Uri) -> Pair<String?, InputStream?>)? = null
    @Volatile internal var safReadTimeoutMs: Long = SAF_BACKUP_READ_TIMEOUT_MS
    @Volatile internal var citySearcher: ((String) -> WeatherClient.CitySearchResult)? = null
    @Volatile internal var appsLoader: ((Context) -> List<Pair<String, String>>)? = null
    @Volatile internal var choiceListDialogBuilder: ((String, List<Pair<String, String>>, (String) -> Unit, () -> Unit) -> Dialog)? = null

    private lateinit var rowClockStyle: SettingRow; private lateinit var rowNightMode: SettingRow
    private lateinit var rowNightWindow: SettingRow; private lateinit var rowSleepTimer: SettingRow
    private lateinit var rowWeather: SettingRow; private lateinit var rowNowPlaying: SettingRow
    private lateinit var rowBootLaunch: SettingRow; private lateinit var rowWebRemote: SettingRow
    private lateinit var rowWol: SettingRow; private lateinit var rowBackupExport: SettingRow
    private lateinit var rowBackupImport: SettingRow; private lateinit var rowBackupRollback: SettingRow

    private var backupNote: String = ""

    fun onResume() {
        awaitingNotifPermission = false; attachExactPermListener()
        val exactNow = try { checkExactAlarms(resolveAppContext()) } catch (t: Throwable) { logAppWarn("checkExactAlarms failed", t); true }
        val prevExact = lastExactAlarmsGranted; lastExactAlarmsGranted = exactNow
        if (prevExact == true && !exactNow && SleepTimerController.currentState().active) toast(SleepTimerController.exactAlarmDisclosure(false))
        val pending = pendingWebRemoteStatus; pendingWebRemoteStatus = null
        if (pending != null) onWebRemoteStatus(pending)
        else if (awaitingWebRemoteStatus) {
            val err = LanWebRemoteService.lastStartError
            if (LanWebRemoteService.isServerRunning || err.isNotEmpty()) onWebRemoteStatus(LanWebRemoteService.ServerStatus(LanWebRemoteService.isServerRunning, host.currentState().features.webRemote.port, err))
            else if (ownedStatusListener == null) attachWebRemoteStatusListenerForToggle()
        }
    }

    internal fun onRequestPermissionsResult(requestCode: Int) { if (requestCode == REQ_NOTIF_PERM) awaitingNotifPermission = false }

    fun onPause() {
        citySearchGen.invalidate(); exportGen.invalidate(); detachExactPermListener()
        if (!(awaitingNotifPermission && awaitingWebRemoteStatus)) clearWebRemoteStatusState()
    }

    fun onDestroy() {
        destroyed = true; citySearchGen.invalidate(); exportGen.invalidate()
        activeWebRemoteDialog = null; detachExactPermListener(); clearWebRemoteStatusState()
        synchronized(safLock) { safExecutor?.shutdownNow(); safExecutor = null }
    }

    fun buildNightAndAmbientRows() {
        rowClockStyle = host.addCyclicRow { d -> AmbientClockStyle.entries.let { e -> host.onStateChanged(store.updateAppearance { it.copy(clockStyle = e[Math.floorMod(it.clockStyle.ordinal + d, e.size)]) }) } }
        rowNightMode = host.addCyclicRow { d -> NightMode.entries.let { e -> host.onStateChanged(store.updateFeatures { f -> f.copy(night = f.night.copy(mode = e[Math.floorMod(f.night.mode.ordinal + d, e.size)])) }) } }
        rowNightWindow = host.addCyclicRow { d -> stepNightWindowLocked(d) }
        rowSleepTimer = host.addRow { openSleepDialog() }
    }

    internal fun stepNightWindowLocked(delta: Int): LauncherState = store.updateFeatures { f ->
        val (s, e) = stepNightWindow(f.night.startHour, f.night.endHour, delta)
        f.copy(night = f.night.copy(startHour = s, endHour = e))
    }.also { host.onStateChanged(it) }

    fun buildSmartWidgetsSection() {
        host.addSection("Умные виджеты и автозапуск")
        rowWeather = host.addRow { openCityPicker() }; rowNowPlaying = host.addRow { openNowPlayingDialog() }; rowBootLaunch = host.addRow { openBootAppPicker() }
    }

    fun buildCompanionAndBackupSection() {
        host.addSection("LAN Web-пульт, Wake-on-LAN и бэкап")
        rowWebRemote = host.addRow { openWebRemoteDialog() }; rowWol = host.addRow { openWolDialog() }
        rowBackupExport = host.addRow { exportBackup() }; rowBackupImport = host.addRow { importBackup() }; rowBackupRollback = host.addRow { rollbackBackup() }
    }

    fun bindRows() {
        val st = host.currentState()
        val cal = Calendar.getInstance()
        val nightNow = NightSchedule.isNightActive(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), st.features.night)
        rowClockStyle.bind("Стиль часов заставки", st.appearance.clockStyle.label)
        rowNightMode.bind("Ночной кино-режим", NightSchedule.describeStatus(st.features.night, nightNow))
        rowNightWindow.bind("Расписание ночного режима", "${NightSchedule.formatSchedule(st.features.night)} · затемнение ${st.features.night.nightDimPercent}%")
        rowSleepTimer.bind("Таймер сна", formatSleepRowValue())

        val w = st.features.weather
        rowWeather.bind("Погода", if (w.isConfigured) w.cityName else "Выкл")
        rowNowPlaying.bind("Виджет «Сейчас играет»", if (host.isNotifListenerGranted()) "Активен" else "Требуется доступ")
        val boot = st.features.bootAutoLaunch
        rowBootLaunch.bind("Автозапуск при включении", formatBootLaunchRowValue(boot.enabled, boot.packageName, host.bootAppLabel()))

        val web = st.features.webRemote
        val url = formatWebRemoteUrl(host.currentIp(), web.port)
        val pinText = if (isValidWebRemotePin(web.pin)) "${web.pin.substring(0, 3)} ${web.pin.substring(3)}" else "…"
        val webErr = if (!LanWebRemoteService.isServerRunning) LanWebRemoteService.lastStartError else ""
        rowWebRemote.bind("LAN Web-пульт", when { !web.enabled -> "Выкл"; webErr.isNotEmpty() -> "Ошибка: $webErr"; else -> "$url · PIN $pinText" })
        val wol = st.features.wol
        rowWol.bind("Wake-on-LAN ПК", if (wol.isConfigured) "${wol.name} (${wol.mac})" else "Не настроен")
        rowBackupExport.bind("Экспорт настроек в JSON", backupNote)
        rowBackupImport.bind("Импорт настроек из JSON", SettingsBackupCodec.BACKUP_FILENAME)
        rowBackupRollback.bind("Откатить последний импорт", if (host.hasPreImportUndo()) "Доступен" else "Нет резервной копии")
    }

    internal fun formatSleepRowValue(): String {
        val st = host.currentState()
        val exactOk = lastExactAlarmsGranted ?: try { checkExactAlarms(resolveAppContext()) } catch (_: Throwable) { true }
        val sleepVal = formatSleepLabel(SleepTimerController.currentState(), exactOk)
        val sleepModeVal = if (host.isBridgeAvailable() && st.features.sleepHdmiOff) "выключение HDMI" else "чёрный экран"
        return "$sleepVal · $sleepModeVal"
    }

    internal fun openSleepDialog() {
        val gen = host.nextDialogGen(); val appCtx = resolveAppContext()
        ioRunner {
            val bridgeOk = bridgeAvailabilityReader?.invoke(appCtx) ?: RootBridgeClient.isAvailable(appCtx)
            val exactOk = checkExactAlarms(appCtx)
            postMain {
                if (!host.isResumedNow() || !isActivityAlive() || !host.isDialogGenCurrent(gen)) return@postMain
                lastExactAlarmsGranted = exactOk
                val st = host.currentState(); val notice = SleepTimerController.exactAlarmDisclosure(exactOk)
                host.showManagedDialog { onDismiss ->
                    sleepPickerDialogBuilder?.invoke(bridgeOk, exactOk, notice, onDismiss) ?: showSharedSleepPickerDialog(
                        activity, appCtx, store, st.features.sleepHdmiOff, bridgeOk, exactOk, notice, onDismiss,
                        { host.onStateChanged(it) }, { openSleepDialog() }, { openExactAlarmSettingsSafe() }, { toast(it) }, { bindRowsSafe() }
                    )
                }
            }
        }
    }

    private fun openNowPlayingDialog() {
        host.invalidateDialogGen()
        val cmd = "adb shell cmd notification allow_listener ${activity.packageName}/${activity.packageName}.data.AmbientNotificationListener"
        host.showManagedDialog { onDismiss ->
            FeatureDialogs.showNotificationAccessInfo(activity, host.isNotifListenerGranted(), cmd, { openNotificationListenerSettings() }, onDismiss)
        }
    }

    private fun openNotificationListenerSettings(): Boolean = try {
        activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); host.markExternalSettingsOpened(); true
    } catch (t: Throwable) { logAppWarn("openNotificationListenerSettings failed", t); false }

    private fun openCityPicker() {
        host.invalidateDialogGen()
        host.showManagedDialog { onDismiss ->
            FeatureDialogs.showCityPicker(
                ctx = activity, presets = WeatherClient.RU_CITY_PRESETS, currentCity = host.currentState().features.weather.cityName,
                onPick = { c -> citySearchGen.invalidate(); host.onStateChanged(store.updateFeatures { it.copy(weather = WeatherConfig(c.name, c.lat, c.lon)) }) },
                onSearchPrompt = { openCitySearch() },
                onDisable = { citySearchGen.invalidate(); host.onStateChanged(store.updateFeatures { it.copy(weather = WeatherConfig()) }) }, onDismiss = onDismiss
            )
        }
    }

    private fun openCitySearch() {
        host.invalidateDialogGen()
        host.showManagedDialog { onDismiss ->
            FeatureDialogs.showTextInput(activity, "Поиск города", "Введите название города", host.currentState().features.weather.cityName, { searchCityAsync(it) }, onDismiss)
        }
    }

    internal fun searchCityAsync(raw: String) {
        val query = validateCitySearchQuery(raw) ?: run { toast("Введите минимум 2 символа"); return }
        toast("Поиск города…"); val gen = citySearchGen.next()
        netRunner {
            val res = citySearcher?.invoke(query) ?: WeatherClient.searchCityDetailed(query)
            postMain {
                if (!host.isResumedNow() || !isActivityAlive() || !citySearchGen.isCurrent(gen)) return@postMain
                applyCitySearchResult(query, res, store, { host.onStateChanged(it) }, { toast(it) }, null)
            }
        }
    }

    internal fun openBootAppPicker() {
        val gen = host.nextDialogGen(); val appCtx = resolveAppContext()
        ioRunner {
            val currentBootId = bootIdReader?.invoke() ?: SystemStatusHelper.readBootId()
            val rawApps = appsLoader?.invoke(appCtx) ?: AppRepository.loadLightweight(appCtx).map { it.packageName to it.label }
            val sorted = sortByRussianLabel(rawApps)
            val labelsByPkg = HashMap<String, String>(sorted.size * 2)
            val choices = ArrayList<Pair<String, String>>(sorted.size + 1).apply {
                add("" to "Выкл (оставаться на Ambient Home)")
                for ((pkg, label) in sorted) { labelsByPkg[pkg] = label; add(pkg to "$label  ($pkg)") }
            }
            postMain {
                if (!host.isResumedNow() || !isActivityAlive() || !host.isDialogGenCurrent(gen)) return@postMain
                host.showManagedDialog { onDismiss ->
                    val onPick: (String) -> Unit = { p -> applyBootAutoLaunchPick(p, labelsByPkg[p].orEmpty(), currentBootId) }
                    choiceListDialogBuilder?.invoke("Автозапуск после холодной перезагрузки", choices, onPick, onDismiss)
                        ?: FeatureDialogs.showChoiceList(activity, "Автозапуск после холодной перезагрузки", choices, onPick, onDismiss)
                }
            }
        }
    }

    private fun persistBootAutoLaunch(pkg: String, currentBootId: String): LauncherState = store.updateFeatures { f ->
        val handledId = if (pkg.isNotEmpty() && currentBootId.isNotEmpty()) currentBootId else f.bootAutoLaunch.lastHandledBootId
        f.copy(bootAutoLaunch = f.bootAutoLaunch.copy(enabled = pkg.isNotEmpty(), packageName = pkg, lastHandledBootId = handledId))
    }

    internal fun applyBootAutoLaunchPick(pkg: String, label: String, currentBootId: String): LauncherState =
        persistBootAutoLaunch(pkg, currentBootId).also { host.onStateChanged(it); host.onBootLabelResolved(pkg, label) }

    internal fun openWebRemoteDialog() {
        val st = host.currentState()
        if (isValidWebRemotePin(st.features.webRemote.pin)) {
            host.invalidateDialogGen(); showWebRemoteDialogWithPin(st, st.features.webRemote.pin); return
        }
        val gen = host.nextDialogGen()
        ioRunner {
            val ensuredPin = pinEnsurer?.invoke() ?: LanWebRemoteService.ensurePinGenerated(store)
            postMain {
                if (!host.isResumedNow() || !isActivityAlive() || !host.isDialogGenCurrent(gen)) return@postMain
                val cur = host.currentState()
                val merged = mergeEnsuredPin(cur.features.webRemote.pin, ensuredPin)
                val synced = if (merged != cur.features.webRemote.pin) {
                    cur.copy(features = cur.features.copy(webRemote = cur.features.webRemote.copy(pin = merged))).also { host.onStateChanged(it) }
                } else cur
                showWebRemoteDialogWithPin(synced, mergeEnsuredPin(synced.features.webRemote.pin, ensuredPin))
            }
        }
    }

    private fun showWebRemoteDialogWithPin(st: LauncherState, pin: String) {
        val url = formatWebRemoteUrl(host.currentIp(), st.features.webRemote.port)
        val ssid = host.currentSsid()
        val startErr = if (!LanWebRemoteService.isServerRunning) LanWebRemoteService.lastStartError else ""
        val shown = showTrackedDialog({ activeWebRemoteDialog }, { activeWebRemoteDialog = it }, { host.showManagedDialog(it) }) { wrappedDismiss ->
            webRemoteDialogBuilder?.invoke(st.features.webRemote.enabled, url, pin, ssid, startErr, wrappedDismiss)
                ?: FeatureDialogs.showWebRemoteInfo(
                    ctx = activity, enabled = st.features.webRemote.enabled, url = url, pin = pin, ssid = ssid, startError = startErr,
                    onToggleEnabled = { toggleWebRemoteFromDialog() },
                    onRotatePin = {
                        val newPin = LauncherStore.generatePin()
                        host.onStateChanged(store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(pin = newPin)) })
                        toast("Новый PIN: $newPin"); openWebRemoteDialog()
                    },
                    onDismiss = wrappedDismiss,
                    onOpenWifiSettings = { host.markExternalSettingsOpened(); AppRepository.openWifiSettings(activity) }
                )
        }
        if (shown != null && st.features.webRemote.enabled && !LanWebRemoteService.isServerRunning && startErr.isEmpty() && ownedStatusListener == null) {
            attachWebRemoteStatusListenerForToggle()
        }
    }

    internal fun toggleWebRemoteFromDialog() {
        val next = store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = !f.webRemote.enabled)) }
        if (next.features.webRemote.enabled) {
            maybeRequestNotifPermissionIfNeeded(); attachWebRemoteStatusListenerForToggle()
        } else clearWebRemoteStatusState()
        syncWebRemote(resolveAppContext(), next.features.webRemote.enabled)
        host.onStateChanged(next)
        toast(if (next.features.webRemote.enabled) "Запуск Web-пульта…" else "Web-пульт выключен")
        openWebRemoteDialog()
    }

    internal fun maybeRequestNotifPermissionIfNeeded() {
        val sdk = sdkIntProvider?.invoke() ?: Build.VERSION.SDK_INT
        if (sdk < 33 || !host.isResumedNow() || !isActivityAlive()) return
        val granted = try {
            notifPermissionChecker?.invoke() ?: (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        } catch (t: Throwable) { logAppWarn("checkSelfPermission(POST_NOTIFICATIONS) failed", t); true }
        if (granted) return
        awaitingNotifPermission = true
        val perms = arrayOf(Manifest.permission.POST_NOTIFICATIONS)
        try { notifPermissionRequester?.invoke(perms, REQ_NOTIF_PERM) ?: activity.requestPermissions(perms, REQ_NOTIF_PERM) }
        catch (t: Throwable) { awaitingNotifPermission = false; logAppWarn("requestPermissions(POST_NOTIFICATIONS) failed", t) }
    }

    internal fun attachWebRemoteStatusListenerForToggle() = synchronized(statusLock) {
        if (destroyed) return@synchronized
        awaitingWebRemoteStatus = true; pendingWebRemoteStatus = null
        val listener: (LanWebRemoteService.ServerStatus) -> Unit = { srvSt -> postMain { onWebRemoteStatus(srvSt) } }
        ownedStatusListener = listener; WebRemoteStatusSlot.attach(listener)
    }

    private fun detachOwnedStatusListener() = synchronized(statusLock) {
        val old = ownedStatusListener ?: return@synchronized
        ownedStatusListener = null; WebRemoteStatusSlot.detach(old)
    }

    private fun clearWebRemoteStatusState() = synchronized(statusLock) {
        awaitingWebRemoteStatus = false; awaitingNotifPermission = false; pendingWebRemoteStatus = null
        val old = ownedStatusListener; ownedStatusListener = null
        if (old != null) WebRemoteStatusSlot.detach(old)
    }

    private fun syncWebRemote(appCtx: Context, enabled: Boolean) {
        webRemoteSync?.invoke(appCtx, enabled) ?: LanWebRemoteService.syncRunning(appCtx, enabled)
    }

    private fun syncWebRemoteAfterBackupApply(appCtx: Context, enabled: Boolean) {
        if (enabled && isActivityAlive()) {
            if (host.isResumedNow()) {
                postMain { maybeRequestNotifPermissionIfNeeded() }
                attachWebRemoteStatusListenerForToggle()
            } else awaitingWebRemoteStatus = true
        } else clearWebRemoteStatusState()
        syncWebRemote(appCtx, enabled)
    }

    private fun openWolDialog() {
        host.invalidateDialogGen(); val cur = host.currentState().features.wol
        host.showManagedDialog { onDismiss ->
            FeatureDialogs.showTextInput(
                activity, "Wake-on-LAN MAC-адрес ПК", "AA:BB:CC:DD:EE:FF (пусто — убрать плитку)", cur.mac,
                onSubmit = { raw ->
                    when (val action = applyWolDialogInput(raw).first) {
                        WolInputAction.NoOp -> Unit
                        WolInputAction.Clear -> toast("Плитка WOL скрыта")
                        WolInputAction.Invalid -> toast("Некорректный MAC-адрес (нужен unicast AA:BB:CC:DD:EE:FF)")
                        is WolInputAction.Save -> toast("MAC сохранён: ${action.normalizedMac} · плитка WOL на главном экране")
                    }
                }, onDismiss = onDismiss
            )
        }
    }

    private fun persistWolMac(mac: String): LauncherState = store.updateFeatures { f -> f.copy(wol = f.wol.copy(mac = mac)) }

    internal fun applyWolDialogInput(raw: String): Pair<WolInputAction, LauncherState?> {
        val currentMac = store.readState().features.wol.mac
        return when (val action = classifyWolInput(raw, currentMac)) {
            WolInputAction.NoOp -> WolInputAction.NoOp to null
            WolInputAction.Invalid -> WolInputAction.Invalid to null
            WolInputAction.Clear -> persistWolMac("").let { host.onStateChanged(it); WolInputAction.Clear to it }
            is WolInputAction.Save -> {
                val verified = CustomShortcuts.normalizeMac(action.normalizedMac) ?: return WolInputAction.Invalid to null
                val next = persistWolMac(verified)
                if (next.features.wol.mac != verified) return WolInputAction.Invalid to null
                host.onStateChanged(next); WolInputAction.Save(verified) to next
            }
        }
    }

    internal fun exportBackup() {
        val gen = exportGen.next(); val appCtx = resolveAppContext()
        ioRunner {
            val fresh = store.readState()
            val res = backupExporter?.invoke(appCtx, fresh) ?: SettingsBackupCodec.exportToDisk(appCtx, fresh)
            postMain {
                if (!host.isResumedNow() || !isActivityAlive() || !exportGen.isCurrent(gen)) return@postMain
                backupNote = if (res.success && !res.mirrored) "${res.message} (скачайте через Web-пульт)" else res.message
                val toastMsg = if (res.success && !res.mirrored) "${res.message}\nПеред удалением APK скачайте копию через LAN Web-пульт" else res.message
                toast(toastMsg); bindRowsSafe()
            }
        }
    }

    private fun importBackup() {
        val gen = host.nextDialogGen(); val appCtx = resolveAppContext()
        ioRunner {
            val res = SettingsBackupCodec.importFromDisk(appCtx, store.readState())
            postMain { handleLoadedBackupResult(gen, res, allowSafFallback = true) }
        }
    }

    fun onSafImportUri(uri: Uri) {
        val gen = host.nextDialogGen(); val appCtx = resolveAppContext(); val exec = getOrCreateSafExecutor()
        try {
            exec.execute {
                val cur = store.readState()
                val (res, label) = readSafBackupWithTimeout(appCtx, uri, safReadTimeoutMs, exec, safStreamOpener) { s, name ->
                    SettingsBackupCodec.importFromInputStream(s, cur, name)
                }
                postMain { handleLoadedBackupResult(gen, res, allowSafFallback = false, explicitLabel = label) }
            }
        } catch (t: Throwable) {
            logAppWarn("onSafImportUri submit failed", t)
            postMain { handleLoadedBackupResult(gen, SettingsBackupCodec.BackupResult(false, "Ошибка чтения бэкапа"), allowSafFallback = false) }
        }
    }

    private fun getOrCreateSafExecutor(): ExecutorService = synchronized(safLock) {
        safExecutor?.takeIf { !it.isShutdown } ?: newSafBackupExecutor().also { safExecutor = it }
    }

    private fun openSafBackupPicker(): Boolean = safPickerOpener?.invoke() ?: try {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "*/*"))
        }
        @Suppress("DEPRECATION")
        activity.startActivityForResult(intent, REQ_IMPORT_BACKUP)
        true
    } catch (t: Throwable) { logAppWarn("openSafBackupPicker failed", t); false }

    internal fun formatBackupImportWarnings(warnings: List<String>): String {
        if (warnings.isEmpty()) return "Настройки импортированы"
        val more = if (warnings.size > 3) " (+${warnings.size - 3})" else ""
        return "Настройки импортированы · пропущены поля: ${warnings.take(3).joinToString(", ")}$more"
    }

    internal fun formatBackupApplyToast(res: SettingsBackupCodec.ImportApplyResult): String = when (res.status) {
        SettingsBackupCodec.ImportStatus.APPLIED -> formatBackupImportWarnings(res.warnings)
        SettingsBackupCodec.ImportStatus.NO_OP -> "Настройки уже совпадают с бэкапом"
        SettingsBackupCodec.ImportStatus.UNDO_WRITE_FAILED -> "Не удалось сохранить резервный откат"
        SettingsBackupCodec.ImportStatus.UNSUPPORTED_FUTURE_SCHEMA -> "Бэкап создан в более новой версии приложения"
        SettingsBackupCodec.ImportStatus.INVALID_JSON -> "Некорректный JSON бэкапа"
    }

    internal fun executeTvBackupApply(appCtx: Context, res: SettingsBackupCodec.BackupResult): SettingsBackupCodec.ImportApplyResult {
        res.rawJson?.let { return SettingsBackupCodec.applyImportedJsonWithContext(appCtx, store, it) }
        val restored = res.state ?: return SettingsBackupCodec.ImportApplyResult(SettingsBackupCodec.ImportStatus.INVALID_JSON)
        return applyBackupStateFallbackLocked(appCtx, restored)
    }

    private fun applyBackupStateFallbackLocked(appCtx: Context, restored: LauncherState): SettingsBackupCodec.ImportApplyResult =
        SettingsBackupCodec.withBackupIoLock {
            val (code, before, after) = store.replaceStateIfChanged(
                { cur -> SettingsBackupCodec.mergeRestoredState(restored, cur) },
                { cur -> executeBackupImportOrdered({ SettingsBackupCodec.savePreImportUndo(appCtx, cur) }, {}).first }, true
            )
            when (code) {
                1 -> SettingsBackupCodec.ImportApplyResult(SettingsBackupCodec.ImportStatus.APPLIED, before, after)
                0 -> SettingsBackupCodec.ImportApplyResult(SettingsBackupCodec.ImportStatus.NO_OP, before, after)
                -2 -> SettingsBackupCodec.ImportApplyResult(SettingsBackupCodec.ImportStatus.UNDO_WRITE_FAILED, before, before)
                else -> SettingsBackupCodec.ImportApplyResult(SettingsBackupCodec.ImportStatus.INVALID_JSON, before, before)
            }
        }

    internal fun commitBackupImportAsync(appCtx: Context, res: SettingsBackupCodec.BackupResult, applyGen: Long) {
        ioRunner {
            val applyRes = executeTvBackupApply(appCtx, res)
            finishBackupApplyOnIo(appCtx, if (applyRes.status == SettingsBackupCodec.ImportStatus.APPLIED) applyRes.afterState else null, applyGen, formatBackupApplyToast(applyRes))
        }
    }

    internal fun handleLoadedBackupResult(gen: Long, res: SettingsBackupCodec.BackupResult, allowSafFallback: Boolean, explicitLabel: String? = null) {
        if (!host.isResumedNow() || !isActivityAlive() || !host.isDialogGenCurrent(gen)) return
        val restored = res.state
        if (!res.success || restored == null) {
            if (allowSafFallback && openSafBackupPicker()) return
            toast(if (allowSafFallback) "${res.message} · можно импортировать через LAN Web-пульт" else res.message); return
        }
        val appCtx = resolveAppContext()
        val fileLabel = resolveBackupConfirmFileLabel(res.sourceFile?.name, explicitLabel, allowDefaultFilename = allowSafFallback)
        val msg = "Файл: $fileLabel\n${SettingsBackupCodec.formatBackupSummary(restored)}\n\nТекущие настройки будут сохранены в резервный откат."
        val onConfirm: () -> Unit = { commitBackupImportAsync(appCtx, res, host.nextDialogGen()) }
        host.invalidateDialogGen()
        host.showManagedDialog { onDismiss ->
            confirmDialogBuilder?.invoke("Импортировать настройки?", msg, "Импортировать", onConfirm, onDismiss)
                ?: TvDialogs.showConfirm(activity, "Импортировать настройки?", msg, "Импортировать", onConfirm = onConfirm, onDismiss = onDismiss)
        }
    }

    internal fun commitBackupRollbackAsync(appCtx: Context, rbGen: Long) {
        ioRunner {
            val rbRes = SettingsBackupCodec.restorePreImportUndo(appCtx, store)
            val applied = if (rbRes.success) rbRes.state else null
            finishBackupApplyOnIo(appCtx, applied, rbGen, if (applied != null) "Настройки откачены к резервной копии" else rbRes.message)
        }
    }

    private fun finishBackupApplyOnIo(appCtx: Context, applied: LauncherState?, gen: Long, toastMsg: String) {
        if (applied != null) syncWebRemoteAfterBackupApply(appCtx, applied.features.webRemote.enabled)
        postMain {
            if (applied != null && isActivityAlive()) host.onBackupImported(applied)
            if (host.isResumedNow() && isActivityAlive() && host.isDialogGenCurrent(gen)) toast(toastMsg)
        }
    }

    private fun rollbackBackup() {
        val gen = host.nextDialogGen(); val appCtx = resolveAppContext()
        ioRunner {
            val available = SettingsBackupCodec.hasPreImportUndo(appCtx)
            postMain {
                if (!host.isResumedNow() || !isActivityAlive() || !host.isDialogGenCurrent(gen)) return@postMain
                if (!available) { toast("Резервная копия отката недоступна"); return@postMain }
                host.invalidateDialogGen()
                host.showManagedDialog { onDismiss ->
                    TvDialogs.showConfirm(activity, "Откатить последний импорт?", "Настройки вернутся к состоянию, сохранённому перед последним импортом JSON.", "Откатить", onConfirm = { commitBackupRollbackAsync(appCtx, host.nextDialogGen()) }, onDismiss = onDismiss)
                }
            }
        }
    }

    internal fun onWebRemoteStatus(st: LanWebRemoteService.ServerStatus) {
        if (!awaitingWebRemoteStatus || !isActivityAlive()) return
        val cur = host.currentState().features.webRemote
        if (isTransientStoppedWebRemoteStatus(cur.enabled, st)) return
        val err = if (st.running) "" else st.error
        activeWebRemoteDialog?.let { dlg ->
            val u = formatWebRemoteUrl(host.currentIp(), cur.port); val s = host.currentSsid()
            val rebound = webRemoteDialogUpdater?.invoke(dlg, cur.enabled, u, cur.pin, s, err) ?: FeatureDialogs.updateWebRemoteInfo(dlg, cur.enabled, u, cur.pin, s, err)
            if (!rebound && host.isResumedNow() && err.isNotEmpty()) openWebRemoteDialog()
        }
        if (!host.isResumedNow()) { pendingWebRemoteStatus = st; return }
        awaitingWebRemoteStatus = false; pendingWebRemoteStatus = null; detachOwnedStatusListener()
        if (st.running) toast("Web-пульт запущен (:${st.port})") else if (st.error.isNotEmpty()) toast("Web-пульт: ${st.error}")
        bindRowsSafe()
    }

    private fun toast(msg: String) {
        if (!host.isResumedNow() || !isActivityAlive()) return
        toastEmitter?.let { it(msg); return }
        try { Toast.makeText(resolveAppContext(), msg, Toast.LENGTH_LONG).show() } catch (t: Throwable) { logAppWarn("toast failed", t) }
    }

    private fun checkExactAlarms(appCtx: Context): Boolean = exactAlarmChecker?.invoke(appCtx) ?: SleepTimerController.canScheduleExactAlarms(appCtx)
    private fun openExactAlarmSettingsSafe(): Boolean = (exactAlarmSettingsOpener?.invoke(activity) ?: SleepTimerController.openExactAlarmSettings(activity)).also { if (it) host.markExternalSettingsOpened() }
    private fun onExactAlarmPermChanged(granted: Boolean) {
        if (!host.isResumedNow() || !isActivityAlive()) return
        lastExactAlarmsGranted = granted
        if (!granted && SleepTimerController.currentState().active) toast(SleepTimerController.exactAlarmDisclosure(false))
        bindRowsSafe()
    }
    private fun attachExactPermListener() {
        if (ownedExactPermListener != null) return
        val l: (Boolean) -> Unit = { g -> postMain { onExactAlarmPermChanged(g) } }
        ownedExactPermListener = l; ExactAlarmPermSlot.attach(l)
    }
    private fun detachExactPermListener() { val old = ownedExactPermListener ?: return; ownedExactPermListener = null; ExactAlarmPermSlot.detach(old) }
    private fun bindRowsSafe() { rowsBinder?.invoke() ?: bindRows() }
    private fun isActivityAlive(): Boolean = activityAliveCheck?.invoke() ?: (!activity.isFinishing && !activity.isDestroyed)
    private fun resolveAppContext(): Context = appContextProvider?.invoke() ?: activity.applicationContext
    private fun postMain(block: () -> Unit) {
        val r = Runnable { block() }; mainPoster?.invoke(r) ?: try { mainHandler.post(r) } catch (t: Throwable) { logAppWarn("postMain failed", t) }
    }
}
