package com.will.ambienthome

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.will.ambienthome.data.*
import com.will.ambienthome.model.*
import com.will.ambienthome.ui.*
import java.util.Calendar

/**
 * Экран настроек Ambient Home 3.2.1 + закреплённая панель системной диагностики и проверки Wi-Fi.
 * Расширенные секции (Ночной режим, Погода, Таймер сна, Web-пульт, WOL, JSON) вынесены в SettingsExtraHelper.
 */
class SettingsActivity : Activity() {

    companion object {
        private const val TAG = "AmbientHome"
        const val EXTRA_ROTATE_WALLPAPER = "com.will.ambienthome.EXTRA_ROTATE_WALLPAPER"
        const val EXTRA_SKIP_APP_REFRESH = "com.will.ambienthome.EXTRA_SKIP_APP_REFRESH"
        private const val REQ_MEDIA_PERM = 2001
        private const val POST_RECONNECT_POLL_MS = 3_500L
        private const val STATE_EXTERNAL_OPENED = "external_opened"
        private const val STATE_RESET_CONFIRMED = "reset_confirmed"

        internal fun formatDockPinnedOnlyValue(enabled: Boolean, pinnedCount: Int): String = when {
            !enabled -> "Выкл (все приложения)"
            pinnedCount > 0 -> "Вкл ($pinnedCount ★)"
            else -> "Вкл (нет ★ — показаны все)"
        }

        internal fun formatDiagTimestamp(nowMs: Long = System.currentTimeMillis()): String {
            val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
            return String.format(
                LOCALE_RU, "Обновлено %02d:%02d:%02d",
                cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), cal.get(Calendar.SECOND)
            )
        }

        internal fun conciseWifiRowNote(res: WifiActionResult): String = when {
            res.message.contains("выключен", ignoreCase = true) -> "Wi-Fi выключен"
            res.message.contains("Поиск сетей", ignoreCase = true) -> "Поиск сетей запущен"
            res.message.contains("уже подключён", ignoreCase = true) -> "Уже подключён"
            res.message.contains("ограничил", ignoreCase = true) -> "Откройте настройки Wi-Fi"
            res.success -> "Переподключение запрошено"
            else -> "Откройте настройки Wi-Fi"
        }
    }

    private lateinit var store: LauncherStore
    private lateinit var extraHelper: SettingsExtraHelper
    private var state: LauncherState = LauncherState()

    private val localIo = newDaemonSingleExecutor("ambient-settings-io")
    private val netIo = newDaemonSingleExecutor("ambient-settings-net")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dialogSlot = SafeDialogSlot<Dialog>(
        dismissAction = { d -> try { d.dismiss() } catch (_: Throwable) {} },
        onError = { Log.w(TAG, "Dialog show failed", it) },
        isShownCheck = { d -> try { d.isShowing } catch (_: Throwable) { false } }
    )
    private val dialogGen = GenerationGate()
    private val diagGen = GenerationGate()
    private val netDiagGen = GenerationGate()
    private val wifiActionGen = GenerationGate()

    private lateinit var scrollBox: LinearLayout
    private lateinit var diagNetView: TextView
    private lateinit var diagHwView: TextView

    private lateinit var rowMode: SettingRow; private lateinit var rowDockPinnedOnly: SettingRow
    private lateinit var rowWpSource: SettingRow; private lateinit var rowWpNow: SettingRow
    private lateinit var rowWpInterval: SettingRow; private lateinit var rowWpLock: SettingRow
    private lateinit var rowDim: SettingRow; private lateinit var rowClock: SettingRow
    private lateinit var rowAmbient: SettingRow; private lateinit var rowHidden: SettingRow
    private lateinit var rowResetOrder: SettingRow; private lateinit var rowReconnectWifi: SettingRow
    private lateinit var rowRefreshDiag: SettingRow

    private var customWallpapersCount: Int = 0; private var uploadedWallpapersCount: Int = 0
    private var hasMediaPerm: Boolean = true; private var hasPreImportUndo: Boolean = false
    private var lastIp: String = ""; private var lastSsid: String = ""
    private var bridgeAvailable: Boolean = false; private var notifGranted: Boolean = false
    private var bootAppLabel: String = ""; private var wifiActionNote: String = ""
    private var diagActionNote: String = ""; private var postReconnectNetGen: Long = 0L
    private var resetOrderConfirmed: Boolean = false; private var firstResume: Boolean = true
    private var resumed: Boolean = false; private var externalSettingsOpened: Boolean = false

    @Volatile internal var diagnosticsBinder: ((DiagnosticsSnapshot) -> Unit)? = null; @Volatile internal var rowsBinder: (() -> Unit)? = null
    @Volatile internal var toastEmitter: ((String, Boolean) -> Unit)? = null; @Volatile internal var delayedPoster: ((Runnable, Long) -> Boolean)? = null
    @Volatile internal var callbacksRemover: ((Runnable) -> Unit)? = null; @Volatile internal var mainPoster: ((Runnable) -> Boolean)? = null
    @Volatile internal var activityAliveCheck: (() -> Boolean)? = null; @Volatile internal var appContextProvider: (() -> android.content.Context)? = null
    @Volatile internal var localIoSubmitter: ((() -> Unit) -> Boolean)? = null
    @Volatile internal var wifiReconnector: ((android.content.Context) -> WifiActionResult)? = null
    @Volatile internal var diagnosticsReader: ((android.content.Context, SystemStatus?) -> DiagnosticsSnapshot)? = null
    @Volatile internal var mediaPermChecker: (() -> Boolean)? = null

    private var postReconnectDiagTask: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_SKIP_APP_REFRESH, true))
        if (savedInstanceState != null) {
            resetOrderConfirmed = savedInstanceState.getBoolean(STATE_RESET_CONFIRMED, false)
            if (savedInstanceState.getBoolean(STATE_EXTERNAL_OPENED, false)) markExternalSettingsOpened()
        }
        store = LauncherStore(this); state = store.readState()
        resetOrderConfirmed = shouldResetOrderConfirmed(resetOrderConfirmed, state.layout)
        setTitle(R.string.settings); setContentView(buildRootLayout())
        extraHelper = SettingsExtraHelper(this, store, mainHandler, { runLocalIo(it) }, { runNetIo(it) }, buildExtraHost())
        buildAppearanceSection(); extraHelper.buildNightAndAmbientRows(); extraHelper.buildSmartWidgetsSection()
        extraHelper.buildCompanionAndBackupSection(); buildAppsSection(); buildSystemSection()
        hasMediaPerm = WallpaperRepository.hasMediaPermission(this)
        rowMode.requestFocus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_EXTERNAL_OPENED, externalSettingsOpened)
        outState.putBoolean(STATE_RESET_CONFIRMED, resetOrderConfirmed)
    }

    override fun onResume() {
        super.onResume(); resumed = true; wifiActionGen.invalidate()
        state = store.readState()
        resetOrderConfirmed = shouldResetOrderConfirmed(resetOrderConfirmed, state.layout)
        hasMediaPerm = WallpaperRepository.hasMediaPermission(this)
        SleepTimerController.restoreIfNeeded(applicationContext)
        if (!firstResume) wifiActionNote = ""
        firstResume = false
        extraHelper.onResume()
        bindRows(); loadDiagnosticsAsync(userInitiated = false)
    }

    override fun onPause() {
        resumed = false; dialogGen.invalidate(); diagGen.invalidate(); netDiagGen.invalidate(); wifiActionGen.invalidate()
        cancelPostReconnectPoll()
        extraHelper.onPause(); super.onPause()
    }

    override fun onStop() { dialogSlot.dismissCurrent(); super.onStop() }

    override fun onDestroy() {
        cancelPostReconnectPoll()
        if (::extraHelper.isInitialized) extraHelper.onDestroy()
        dialogSlot.dismissCurrent(); mainHandler.removeCallbacksAndMessages(null)
        localIo.shutdownNow(); netIo.shutdownNow(); super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data); handleActivityResult(requestCode, resultCode, data?.data)
    }

    internal fun handleActivityResult(requestCode: Int, resultCode: Int, dataUri: android.net.Uri?) {
        if (requestCode == SettingsExtraHelper.REQ_IMPORT_BACKUP && resultCode == RESULT_OK && dataUri != null && ::extraHelper.isInitialized) {
            extraHelper.onSafImportUri(dataUri)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        handlePermissionResult(requestCode)
    }

    internal fun handlePermissionResult(requestCode: Int) {
        if (requestCode == REQ_MEDIA_PERM) {
            hasMediaPerm = mediaPermChecker?.invoke() ?: WallpaperRepository.hasMediaPermission(this)
            bindRowsSafe(); if (hasMediaPerm) loadDiagnosticsAsync(userInitiated = false)
        } else if (::extraHelper.isInitialized) {
            extraHelper.onRequestPermissionsResult(requestCode)
        }
    }

    private fun buildExtraHost(): SettingsExtraHelper.Host = object : SettingsExtraHelper.Host {
        override fun addSection(title: String) = addSectionHeader(title)
        override fun addRow(onClick: () -> Unit): SettingRow = addSettingRow("", onClick = onClick)
        override fun addCyclicRow(onStep: (Int) -> Unit): SettingRow = addSettingRow("", onStep = onStep)
        override fun currentState(): LauncherState = state
        override fun currentIp(): String = lastIp
        override fun currentSsid(): String = lastSsid
        override fun isBridgeAvailable(): Boolean = bridgeAvailable
        override fun isNotifListenerGranted(): Boolean = notifGranted
        override fun bootAppLabel(): String = bootAppLabel
        override fun hasPreImportUndo(): Boolean = hasPreImportUndo
        override fun isResumedNow(): Boolean = resumed
        override fun onStateChanged(next: LauncherState) {
            state = next; resetOrderConfirmed = shouldResetOrderConfirmed(resetOrderConfirmed, state.layout); bindRows()
        }
        override fun showManagedDialog(build: (() -> Unit) -> Dialog): Dialog? = showDialogSafe(build)
        override fun nextDialogGen(): Long = dialogGen.next()
        override fun invalidateDialogGen() { dialogGen.invalidate() }
        override fun isDialogGenCurrent(gen: Long): Boolean = dialogGen.isCurrent(gen)
        override fun markExternalSettingsOpened() = this@SettingsActivity.markExternalSettingsOpened()
        override fun onBootLabelResolved(pkg: String, label: String) {
            if (state.features.bootAutoLaunch.packageName == pkg) { bootAppLabel = label; bindRows() }
        }
        override fun onBackupImported(applied: LauncherState) = applyBackupImported(applied)
    }

    internal fun applyBackupImported(applied: LauncherState) {
        state = applied; bootAppLabel = ""
        resetOrderConfirmed = shouldResetOrderConfirmed(resetOrderConfirmed, state.layout)
        if (resumed) { bindRowsSafe(); loadDiagnosticsAsync(userInitiated = false) }
    }

    private fun buildRootLayout(): LinearLayout {
        val dm = resources.displayMetrics
        val padH = maxOf(dp(56), (dm.widthPixels * 0.05f).toInt())
        val padV = maxOf(dp(28), (dm.heightPixels * 0.05f).toInt())
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF090D13.toInt())
            setPadding(padH, padV, padH, (padV * 0.85f).toInt())
        }
        val verName = try { packageManager.getPackageInfo(packageName, 0).versionName ?: APP_VERSION } catch (_: Throwable) { APP_VERSION }
        outer.addView(TextView(this).apply {
            text = "Ambient Home $verName  ·  Настройки"; setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f); setPadding(dp(8), 0, 0, dp(14))
        })
        outer.addView(buildDiagnosticsCard())
        scrollBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(4), 0, dp(28)) }
        val scroll = ScrollView(this).apply {
            isFillViewport = true; isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(dp(36))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(scrollBox, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        outer.addView(scroll)
        return outer
    }

    private fun buildAppearanceSection() {
        addSectionHeader("Внешний вид, обои и ночной режим")
        rowMode = addSettingRow(onStep = {
            state = store.updateAppearance { it.copy(homeMode = if (it.homeMode == HomeMode.DOCK) HomeMode.GRID else HomeMode.DOCK) }
            bindRows()
        })
        rowDockPinnedOnly = addSettingRow(onStep = { toggleDockPinnedOnly() })
        rowWpSource = addSettingRow(onClick = { openWallpaperSourcePicker() })
        rowWpNow = addSettingRow(onClick = {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_ROTATE_WALLPAPER, true).putExtra(EXTRA_SKIP_APP_REFRESH, !externalSettingsOpened))
            finish()
        })
        rowWpInterval = addSettingRow(onStep = { delta ->
            state = store.updateAppearance { it.copy(wallpaperIntervalMin = stepPresetInt(WP_INTERVALS, it.wallpaperIntervalMin, delta)) }
            bindRows()
        })
        rowWpLock = addSettingRow(onStep = {
            state = store.updateAppearance { it.copy(wallpaperLocked = !it.wallpaperLocked) }; bindRows()
        })
        rowDim = addSettingRow(onStep = { delta ->
            state = store.updateAppearance { it.copy(dimPercent = stepPresetInt(DIM_VALUES, it.dimPercent, delta)) }; bindRows()
        })
        rowClock = addSettingRow(onStep = {
            state = store.updateAppearance { it.copy(showClock = !it.showClock) }; bindRows()
        })
        rowAmbient = addSettingRow(onStep = { delta ->
            state = store.updateAppearance { it.copy(ambientTimeoutMin = stepPresetInt(AMBIENT_VALUES, it.ambientTimeoutMin, delta)) }
            bindRows()
        })
    }

    internal fun toggleDockPinnedOnly(): LauncherState {
        state = store.updateAppearance { it.copy(dockPinnedOnly = !it.dockPinnedOnly) }
        bindRowsSafe()
        return state
    }

    private fun openWallpaperSourcePicker() {
        dialogGen.invalidate()
        val items = WallpaperSource.entries.map { src ->
            src.name to "${if (src == state.appearance.wallpaperSource) "✓ " else ""}${src.label}"
        }
        showDialogSafe { onDismiss ->
            FeatureDialogs.showChoiceList(
                ctx = this, title = "Источник обоев", items = items,
                onPick = { key ->
                    val picked = WallpaperSource.entries.firstOrNull { it.name == key } ?: WallpaperSource.ALL
                    state = store.updateAppearance { it.copy(wallpaperSource = picked) }
                    maybeRequestMediaPermission(picked, explicitOptIn = true); bindRows()
                },
                onDismiss = onDismiss
            )
        }
    }

    private fun buildAppsSection() {
        addSectionHeader("Приложения")
        rowHidden = addSettingRow(onClick = { openHiddenAppsDialog() })
        rowResetOrder = addSettingRow(onClick = { openResetOrderConfirmDialog() })
    }

    private fun buildSystemSection() {
        addSectionHeader("Сеть и система")
        rowReconnectWifi = addSettingRow(onClick = { startWifiReconnectAsync() })
        rowRefreshDiag = addSettingRow(onClick = { loadDiagnosticsAsync(userInitiated = true) })
        addSettingRow("Настройки Wi-Fi Android", onClick = { markExternalSettingsOpened(); AppRepository.openWifiSettings(this) })
        addSettingRow("Системные настройки Android", onClick = { markExternalSettingsOpened(); AppRepository.openAndroidSettings(this) })
    }

    internal fun startWifiReconnectAsync() {
        cancelPostReconnectPoll()
        val gen = wifiActionGen.next(); val nGen = netDiagGen.next()
        wifiActionNote = "переподключение…"; bindRowsSafe()
        val appCtx = resolveAppContext()
        val submitted = submitLocalIo {
            val res = safeDiagProbe(WifiActionResult(false, "Ошибка переподключения Wi-Fi", SystemStatus())) { wifiReconnector?.invoke(appCtx) ?: SystemStatusHelper.softReconnectWifi(appCtx) }
            val snap = safeDiagProbe(defaultDiagnosticsSnapshot().copy(status = res.status ?: SystemStatus())) { diagnosticsReader?.invoke(appCtx, res.status) ?: SystemStatusHelper.readDiagnostics(appCtx, res.status) }
            postMain { if (isActivityAlive()) applyWifiReconnectResult(gen, nGen, res, snap) }
        }
        if (!submitted) {
            wifiActionGen.invalidateIfCurrent(gen); netDiagGen.invalidateIfCurrent(nGen)
            wifiActionNote = "ошибка запуска"; safeToast("Не удалось запустить переподключение Wi-Fi", long = true); bindRowsSafe()
        }
    }

    private fun markExternalSettingsOpened() {
        externalSettingsOpened = true
        setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_SKIP_APP_REFRESH, false))
    }

    private fun buildDiagnosticsCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(14), dp(22), dp(14))
            background = GradientDrawable().apply {
                setColor(0xFF101722.toInt()); cornerRadius = dp(16).toFloat(); setStroke(dp(1), 0x2E7FD8A0)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        diagNetView = TextView(this).apply { text = "Сеть: считывание..."; setTextColor(0xFF7FD8A0.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f) }
        diagHwView = TextView(this).apply { text = "Система: считывание..."; setTextColor(0xCCFFFFFF.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); setPadding(0, dp(6), 0, 0) }
        card.addView(diagNetView); card.addView(diagHwView)
        return card
    }

    private fun bindRows() {
        bindAppearanceRows()
        extraHelper.bindRows()
        rowHidden.bind("Скрытые приложения", formatHiddenAppsRowValue(state.layout.hiddenPackages.size))
        rowResetOrder.bind(if (resetOrderConfirmed) "Порядок и избранное сброшены ✓" else "Сбросить порядок и избранное")
        rowReconnectWifi.bind("Переподключить Wi-Fi", wifiActionNote)
        rowRefreshDiag.bind("Обновить диагностику системы", diagActionNote)
    }

    private fun bindRowsSafe() { rowsBinder?.invoke() ?: bindRows() }

    private fun bindAppearanceRows() {
        val ap = state.appearance
        rowMode.bind("Режим главного экрана", if (ap.homeMode == HomeMode.DOCK) "Док (Apple TV)" else "Сетка приложений")
        rowDockPinnedOnly.bind("В доке только избранное", formatDockPinnedOnlyValue(ap.dockPinnedOnly, state.layout.pinnedPackages.size))
        val wpInfo = if (ap.wallpaperSource.requiresMediaPermission()) {
            if (!hasMediaPerm && customWallpapersCount == 0) "${ap.wallpaperSource.label} (нет доступа)" else "${ap.wallpaperSource.label} ($customWallpapersCount)"
        } else ap.wallpaperSource.label
        rowWpSource.bind("Источник обоев", wpInfo)
        rowWpNow.bind("Сменить обои сейчас")
        rowWpInterval.bind("Автосмена обоев", if (ap.wallpaperIntervalMin <= 0) "Выкл" else "${ap.wallpaperIntervalMin} мин")
        rowWpLock.bind("Пауза автосмены обоев", if (ap.wallpaperLocked) "Вкл" else "Выкл")
        rowDim.bind("Затемнение обоев", if (ap.wallpaperSource == WallpaperSource.GRADIENT) "${ap.dimPercent}% (для фото)" else "${ap.dimPercent}%")
        rowClock.bind("Часы и дата", if (ap.showClock) "Вкл" else "Выкл")
        rowAmbient.bind("Заставка на главном экране", if (ap.ambientTimeoutMin <= 0) "Выкл" else "через ${ap.ambientTimeoutMin} мин")
    }

    internal fun loadDiagnosticsAsync(userInitiated: Boolean = false) {
        val gen = diagGen.next(); val nGen = netDiagGen.next()
        diagActionNote = "обновление…"; if (userInitiated) bindRowsSafe()
        val appCtx = resolveAppContext(); val bootPkg = state.features.bootAutoLaunch.packageName; val wolName = state.features.wol.name
        val submitted = submitLocalIo { runDiagnosticsWorker(gen, nGen, appCtx, bootPkg, wolName) }
        if (!submitted) {
            diagGen.invalidateIfCurrent(gen); netDiagGen.invalidateIfCurrent(nGen)
            diagActionNote = "ошибка обновления"; if (userInitiated) safeToast("Не удалось обновить диагностику"); bindRowsSafe()
        }
    }

    private fun runDiagnosticsWorker(gen: Long, nGen: Long, appCtx: android.content.Context, bootPkg: String, wolName: String) {
        val b = collectSettingsDiagnosticsBatch(
            readDiagnostics = { diagnosticsReader?.invoke(appCtx, null) ?: SystemStatusHelper.readDiagnostics(appCtx) }, readMediaPerm = { WallpaperRepository.hasMediaPermission(appCtx) },
            readCustomCount = { WallpaperRepository.listCustomFiles(appCtx).size }, readUploadedCount = { WallpaperRepository.listUploadedWallpapers(appCtx).size },
            readUndoAvail = { SettingsBackupCodec.hasPreImportUndo(appCtx) }, readBridgeOk = { RootBridgeClient.isAvailable(appCtx) },
            readNotifOk = { MediaSessionBridge.isListenerGranted(appCtx) }, readEnsuredPin = { LanWebRemoteService.ensurePinGenerated(store) },
            readResolvedBoot = { if (bootPkg.isNotEmpty()) AppRepository.resolveLabels(appCtx, listOf(bootPkg), wolName).firstOrNull()?.second.orEmpty() else "" }
        )
        postMain {
            if (isActivityAlive()) applyDiagnosticsResult(gen, nGen, b.snap, b.perm, b.customCount, b.uploadedCount, b.undoAvail, b.bridgeOk, b.notifOk, bootPkg, b.resolvedBoot, b.ensuredPin)
        }
    }

    internal fun applyDiagnosticsResult(
        dGen: Long, nGen: Long, snap: DiagnosticsSnapshot, perm: Boolean, customCount: Int, uploadedCount: Int,
        undoAvail: Boolean, bridgeOk: Boolean, notifOk: Boolean, bootPkg: String, resolvedBoot: String, ensuredPin: String
    ): Boolean {
        if (!diagGen.isCurrent(dGen)) return false
        hasMediaPerm = perm; customWallpapersCount = customCount; uploadedWallpapersCount = uploadedCount
        hasPreImportUndo = undoAvail; bridgeAvailable = bridgeOk; notifGranted = notifOk
        if (state.features.bootAutoLaunch.packageName == bootPkg) bootAppLabel = resolvedBoot
        val mergedPin = mergeEnsuredPin(state.features.webRemote.pin, ensuredPin)
        if (mergedPin != state.features.webRemote.pin) {
            state = state.copy(features = state.features.copy(webRemote = state.features.webRemote.copy(pin = mergedPin)))
        }
        if (shouldApplyWifiReconnectDiagnostics(netDiagGen, nGen)) {
            lastIp = snap.status.ip; lastSsid = snap.status.ssid
            bindDiagnosticsSafe(snap)
        }
        diagActionNote = formatDiagTimestamp()
        bindRowsSafe()
        return true
    }

    internal fun applyWifiReconnectResult(wGen: Long, nGen: Long, res: WifiActionResult, snap: DiagnosticsSnapshot): Boolean {
        if (!resumed || !wifiActionGen.isCurrent(wGen)) return false
        wifiActionNote = conciseWifiRowNote(res)
        safeToast(res.message, long = true)
        if (shouldApplyWifiReconnectDiagnostics(netDiagGen, nGen)) {
            lastIp = snap.status.ip; lastSsid = snap.status.ssid
            bindDiagnosticsSafe(snap)
            schedulePostReconnectPoll(nGen)
        }
        bindRowsSafe()
        return true
    }

    private fun ensurePostReconnectTask(): Runnable =
        postReconnectDiagTask ?: Runnable { pollPostReconnectDiagnostics() }.also { postReconnectDiagTask = it }

    private fun schedulePostReconnectPoll(nGen: Long) {
        cancelPostReconnectPoll()
        postReconnectNetGen = nGen
        val task = ensurePostReconnectTask()
        delayedPoster?.invoke(task, POST_RECONNECT_POLL_MS) ?: try { mainHandler.postDelayed(task, POST_RECONNECT_POLL_MS) } catch (_: Throwable) {}
    }

    internal fun cancelPostReconnectPoll() {
        postReconnectNetGen = 0L
        val task = postReconnectDiagTask ?: return
        callbacksRemover?.invoke(task) ?: try { mainHandler.removeCallbacks(task) } catch (_: Throwable) {}
    }

    internal fun pollPostReconnectDiagnostics() {
        val expectedNetGen = postReconnectNetGen
        if (!resumed || !isActivityAlive() || !shouldApplyWifiReconnectDiagnostics(netDiagGen, expectedNetGen)) return
        val appCtx = resolveAppContext()
        submitLocalIo {
            val snap = safeDiagProbe(defaultDiagnosticsSnapshot()) { diagnosticsReader?.invoke(appCtx, null) ?: SystemStatusHelper.readDiagnostics(appCtx) }
            postMain {
                if (!resumed || !isActivityAlive() || !shouldApplyWifiReconnectDiagnostics(netDiagGen, expectedNetGen)) return@postMain
                lastIp = snap.status.ip; lastSsid = snap.status.ssid
                diagActionNote = formatDiagTimestamp(); bindDiagnosticsSafe(snap); bindRowsSafe()
            }
        }
    }

    private fun bindDiagnosticsSafe(d: DiagnosticsSnapshot) { diagnosticsBinder?.invoke(d) ?: bindDiagnostics(d) }

    private fun bindDiagnostics(d: DiagnosticsSnapshot) {
        val st = d.status
        diagNetView.text = formatDiagnosticsNetLine(st)
        diagNetView.setTextColor(if (st.isOnline) 0xFF7FD8A0.toInt() else 0xFFF87171.toInt())
        diagHwView.text = d.formatHardwareLine()
    }

    internal fun unhideAllApps(): LauncherState {
        state = store.updateAppsLayout { it.copy(hiddenPackages = emptySet()) }
        safeToast("Все скрытые приложения возвращены")
        bindRowsSafe()
        return state
    }

    private fun openHiddenAppsDialog() {
        val hidden = state.layout.hiddenPackages.sorted()
        if (hidden.isEmpty()) { safeToast("Нет скрытых приложений"); return }
        val gen = dialogGen.next(); val wolName = state.features.wol.name
        runLocalIo {
            val resolved = sortByRussianLabel(AppRepository.resolveLabels(applicationContext, hidden, wolName))
            mainHandler.post {
                if (!canShowDialog() || !dialogGen.isCurrent(gen)) return@post
                showDialogSafe { onDismiss ->
                    TvDialogs.showHiddenApps(
                        ctx = this, hiddenItems = resolved,
                        onUnhide = { pkg -> state = store.updateAppsLayout { it.copy(hiddenPackages = it.hiddenPackages - pkg) }; bindRows() },
                        onUnhideAll = { unhideAllApps() }, onDismiss = onDismiss
                    )
                }
            }
        }
    }

    private fun openResetOrderConfirmDialog() {
        dialogGen.invalidate()
        val hiddenCount = state.layout.hiddenPackages.size
        showDialogSafe { onDismiss ->
            TvDialogs.showConfirm(
                ctx = this, title = "Сбросить порядок и избранное?",
                message = "Закреплённые приложения и ручной порядок вернутся к стандартным. Скрытые приложения останутся скрытыми.",
                confirmLabel = "Сбросить порядок и избранное",
                secondaryLabel = if (hiddenCount > 0) "Сбросить и вернуть скрытые ($hiddenCount)" else "",
                onSecondary = if (hiddenCount > 0) { { state = store.updateAppsLayout { AppsLayoutState() }; resetOrderConfirmed = true; bindRows() } } else null,
                onConfirm = { state = store.updateAppsLayout { it.copy(dockOrder = emptyList(), pinnedPackages = emptyList()) }; resetOrderConfirmed = true; bindRows() },
                onDismiss = onDismiss
            )
        }
    }

    private fun addSectionHeader(title: String) {
        scrollBox.addView(TextView(this).apply {
            text = title.uppercase(LOCALE_RU); setTextColor(0xFF7FD8A0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); letterSpacing = 0.08f; setPadding(dp(10), dp(14), 0, dp(8))
        })
    }

    private fun addSettingRow(initialTitle: String = "", onClick: (() -> Unit)? = null, onStep: ((Int) -> Unit)? = null): SettingRow {
        val cyclic = onStep != null
        val screenW = resources.displayMetrics.widthPixels
        val maxValW = ((screenW - maxOf(dp(56), (screenW * 0.05f).toInt()) * 2 - dp(44)) * 0.56f).toInt().coerceAtLeast(dp(140))
        val titleTv = TextView(this).apply {
            text = initialTitle; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valueTv = TextView(this).apply {
            setTextColor(if (cyclic) 0xE67FD8A0.toInt() else 0xD8FFFFFF.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            gravity = Gravity.END; maxLines = 1; maxWidth = maxValW; ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE; setPadding(dp(16), 0, 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            isFocusable = true; isFocusableInTouchMode = false; setBackgroundResource(R.drawable.row_bg)
            setPadding(dp(22), dp(13), dp(22), dp(13))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
            accessibilityDelegate = TvDialogs.buttonA11yDelegate()
            addView(titleTv); addView(valueTv)
            setOnClickListener { if (onStep != null) onStep(+1) else onClick?.invoke() }
            if (onStep != null) {
                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN) when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> { onStep(-1); true }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { onStep(+1); true }
                        else -> false
                    } else false
                }
            }
        }
        scrollBox.addView(box)
        return SettingRow(box, titleTv, valueTv, cyclic)
    }

    private fun maybeRequestMediaPermission(source: WallpaperSource, explicitOptIn: Boolean) {
        hasMediaPerm = WallpaperRepository.hasMediaPermission(this)
        if (shouldPromptMediaPermission(source, hasMediaPerm, uploadedWallpapersCount, explicitOptIn)) ensureWallpaperStoragePermission()
    }

    private fun ensureWallpaperStoragePermission() {
        try { requestPermissions(arrayOf(WallpaperRepository.requiredMediaPermission()), REQ_MEDIA_PERM) }
        catch (t: Throwable) { Log.w(TAG, "requestPermissions failed", t) }
    }

    private fun isActivityAlive(): Boolean = activityAliveCheck?.invoke() ?: (!isFinishing && !isDestroyed)
    private fun resolveAppContext(): android.content.Context = appContextProvider?.invoke() ?: applicationContext
    private fun postMain(block: () -> Unit): Boolean = Runnable { block() }.let { r -> mainPoster?.invoke(r) ?: try { mainHandler.post(r) } catch (_: Throwable) { false } }
    private fun canShowDialog(): Boolean = resumed && isActivityAlive()
    private fun showDialogSafe(build: (() -> Unit) -> Dialog): Dialog? = dialogSlot.show({ canShowDialog() }, build = build)
    private fun safeToast(msg: String, long: Boolean = false) {
        val custom = toastEmitter
        if (custom != null) { custom(msg, long); return }
        if (canShowDialog()) try { Toast.makeText(resolveAppContext(), msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
    }
    private fun submitLocalIo(task: () -> Unit): Boolean = localIoSubmitter?.invoke(task) ?: submitGuarded(localIo, isActivityAlive(), { Log.w(TAG, "settings-local-io failed", it) }, task)
    private fun runLocalIo(task: () -> Unit) { submitLocalIo(task) }
    private fun runNetIo(task: () -> Unit) { submitGuarded(netIo, isActivityAlive(), { Log.w(TAG, "settings-net-io failed", it) }, task) }
    private fun dp(v: Int): Int = Math.round(v * resources.displayMetrics.density)
}
