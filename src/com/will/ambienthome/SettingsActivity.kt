package com.will.ambienthome

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.will.ambienthome.data.AppRepository
import com.will.ambienthome.data.LauncherStore
import com.will.ambienthome.data.MediaSessionBridge
import com.will.ambienthome.data.RootBridgeClient
import com.will.ambienthome.data.SystemStatusHelper
import com.will.ambienthome.data.WallpaperRepository
import com.will.ambienthome.model.APP_VERSION
import com.will.ambienthome.model.DiagnosticsSnapshot
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.ui.TvDialogs

/**
 * Экран настроек Ambient Home 3.0.2 + закреплённая панель системной диагностики и проверки Wi-Fi.
 * Расширенные секции (Ночной режим, Погода, Таймер сна, Web-пульт, WOL, JSON) вынесены в SettingsExtraHelper.
 */
class SettingsActivity : Activity() {

    companion object {
        private const val TAG = "AmbientHome"
        const val EXTRA_ROTATE_WALLPAPER = "com.will.ambienthome.EXTRA_ROTATE_WALLPAPER"
        const val EXTRA_SKIP_APP_REFRESH = "com.will.ambienthome.EXTRA_SKIP_APP_REFRESH"
        private const val REQ_MEDIA_PERM = 2001
        private const val STATE_EXTERNAL_OPENED = "external_opened"
        private const val STATE_RESET_CONFIRMED = "reset_confirmed"
    }

    private lateinit var store: LauncherStore
    private lateinit var extraHelper: SettingsExtraHelper
    private var state: LauncherState = LauncherState()

    private val localIo = newDaemonSingleExecutor("ambient-settings-io")
    private val netIo = newDaemonSingleExecutor("ambient-settings-net")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dialogSlot = SafeDialogSlot<Dialog>(
        dismissAction = { d -> try { d.dismiss() } catch (_: Throwable) {} }
    )
    private val dialogGen = GenerationGate()
    private val diagGen = GenerationGate()
    private val wifiActionGen = GenerationGate()

    private lateinit var scrollBox: LinearLayout
    private lateinit var diagNetView: TextView
    private lateinit var diagHwView: TextView

    private lateinit var rowMode: TextView
    private lateinit var rowWpSource: TextView
    private lateinit var rowWpNow: TextView
    private lateinit var rowWpInterval: TextView
    private lateinit var rowDim: TextView
    private lateinit var rowClock: TextView
    private lateinit var rowAmbient: TextView
    private lateinit var rowHidden: TextView
    private lateinit var rowResetOrder: TextView
    private lateinit var rowReconnectWifi: TextView
    private lateinit var rowRefreshDiag: TextView

    private var customWallpapersCount: Int = 0
    private var hasMediaPerm: Boolean = true
    private var lastIp: String = ""
    private var bridgeAvailable: Boolean = false
    private var notifGranted: Boolean = false
    private var bootAppLabel: String = ""
    private var wifiActionNote: String = ""
    private var resetOrderConfirmed: Boolean = false
    private var firstResume: Boolean = true
    private var resumed: Boolean = false
    private var externalSettingsOpened: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_SKIP_APP_REFRESH, true))
        if (savedInstanceState != null) {
            resetOrderConfirmed = savedInstanceState.getBoolean(STATE_RESET_CONFIRMED, false)
            if (savedInstanceState.getBoolean(STATE_EXTERNAL_OPENED, false)) markExternalSettingsOpened()
        }
        store = LauncherStore(this)
        state = store.readState()
        resetOrderConfirmed = shouldResetOrderConfirmed(resetOrderConfirmed, state.layout)
        setTitle(R.string.settings)

        setContentView(buildRootLayout())
        extraHelper = SettingsExtraHelper(this, store, mainHandler, ::runLocalIo, ::runNetIo, buildExtraHost())
        buildAppearanceSection()
        extraHelper.buildNightAndAmbientRows()
        extraHelper.buildSmartWidgetsSection()
        extraHelper.buildCompanionAndBackupSection()
        buildAppsSection()
        buildSystemSection()

        hasMediaPerm = WallpaperRepository.hasMediaPermission(this)
        if (savedInstanceState == null && state.appearance.wallpaperSource.requiresMediaPermission() && !hasMediaPerm) {
            ensureWallpaperStoragePermission()
        }
        rowMode.requestFocus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_EXTERNAL_OPENED, externalSettingsOpened)
        outState.putBoolean(STATE_RESET_CONFIRMED, resetOrderConfirmed)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        wifiActionGen.invalidate()
        state = store.readState()
        resetOrderConfirmed = shouldResetOrderConfirmed(resetOrderConfirmed, state.layout)
        hasMediaPerm = WallpaperRepository.hasMediaPermission(this)
        if (!firstResume) wifiActionNote = ""
        firstResume = false
        bindRows()
        loadDiagnosticsAsync()
    }

    override fun onPause() {
        resumed = false
        dialogGen.invalidate()
        diagGen.invalidate()
        wifiActionGen.invalidate()
        extraHelper.onPause()
        super.onPause()
    }

    override fun onStop() {
        dialogSlot.dismissCurrent()
        super.onStop()
    }

    override fun onDestroy() {
        dialogSlot.dismissCurrent()
        mainHandler.removeCallbacksAndMessages(null)
        localIo.shutdownNow()
        netIo.shutdownNow()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MEDIA_PERM) {
            hasMediaPerm = WallpaperRepository.hasMediaPermission(this)
            bindRows()
            if (hasMediaPerm) loadDiagnosticsAsync()
        }
    }

    private fun buildExtraHost(): SettingsExtraHelper.Host = object : SettingsExtraHelper.Host {
        override fun addSection(title: String) = addSectionHeader(title)
        override fun addRow(onClick: () -> Unit): TextView = addRow("", onClick)
        override fun currentState(): LauncherState = state
        override fun currentIp(): String = lastIp
        override fun isBridgeAvailable(): Boolean = bridgeAvailable
        override fun isNotifListenerGranted(): Boolean = notifGranted
        override fun bootAppLabel(): String = bootAppLabel
        override fun isResumedNow(): Boolean = resumed
        override fun onStateChanged(next: LauncherState) {
            state = next
            resetOrderConfirmed = shouldResetOrderConfirmed(resetOrderConfirmed, state.layout)
            bindRows()
        }
        override fun showManagedDialog(build: (() -> Unit) -> Dialog): Dialog? =
            dialogSlot.show(::canShowDialog, build = build)
        override fun nextDialogGen(): Long = dialogGen.next()
        override fun invalidateDialogGen() {
            dialogGen.invalidate()
        }
        override fun isDialogGenCurrent(gen: Long): Boolean = dialogGen.isCurrent(gen)
        override fun markExternalSettingsOpened() = this@SettingsActivity.markExternalSettingsOpened()
        override fun onBootLabelResolved(pkg: String, label: String) {
            if (state.features.bootAutoLaunch.packageName == pkg) {
                bootAppLabel = label
                bindRows()
            }
        }
        override fun onBackupImported(applied: LauncherState) {
            state = applied
            bootAppLabel = ""
            resetOrderConfirmed = shouldResetOrderConfirmed(resetOrderConfirmed, state.layout)
            if (applied.appearance.wallpaperSource.requiresMediaPermission()) {
                ensureWallpaperStoragePermission()
            }
            bindRows()
            loadDiagnosticsAsync()
        }
    }

    private fun buildRootLayout(): LinearLayout {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF090D13.toInt())
            setPadding(dp(56), dp(28), dp(56), dp(24))
        }
        val verName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: APP_VERSION
        } catch (_: Throwable) {
            APP_VERSION
        }
        outer.addView(TextView(this).apply {
            text = "Ambient Home $verName  ·  Настройки"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            setPadding(dp(8), 0, 0, dp(14))
        })
        outer.addView(buildDiagnosticsCard())

        scrollBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(28))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(scrollBox, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        outer.addView(scroll)
        return outer
    }

    private fun buildAppearanceSection() {
        addSectionHeader("Внешний вид, обои и ночной режим")
        rowMode = addRow {
            state = store.updateAppearance {
                it.copy(homeMode = if (it.homeMode == HomeMode.DOCK) HomeMode.GRID else HomeMode.DOCK)
            }
            bindRows()
        }
        rowWpSource = addRow {
            state = store.updateAppearance { it.copy(wallpaperSource = WallpaperSource.next(it.wallpaperSource)) }
            if (state.appearance.wallpaperSource.requiresMediaPermission()) ensureWallpaperStoragePermission()
            bindRows()
        }
        rowWpNow = addRow {
            setResult(
                RESULT_OK,
                Intent().putExtra(EXTRA_ROTATE_WALLPAPER, true).putExtra(EXTRA_SKIP_APP_REFRESH, !externalSettingsOpened)
            )
            finish()
        }
        rowWpInterval = addRow {
            state = store.updateAppearance { it.copy(wallpaperIntervalMin = nextPresetInt(WP_INTERVALS, it.wallpaperIntervalMin)) }
            bindRows()
        }
        rowDim = addRow {
            state = store.updateAppearance { it.copy(dimPercent = nextPresetInt(DIM_VALUES, it.dimPercent)) }
            bindRows()
        }
        rowClock = addRow {
            state = store.updateAppearance { it.copy(showClock = !it.showClock) }
            bindRows()
        }
        rowAmbient = addRow {
            state = store.updateAppearance { it.copy(ambientTimeoutMin = nextPresetInt(AMBIENT_VALUES, it.ambientTimeoutMin)) }
            bindRows()
        }
    }

    private fun buildAppsSection() {
        addSectionHeader("Приложения")
        rowHidden = addRow { openHiddenAppsDialog() }
        rowResetOrder = addRow { openResetOrderConfirmDialog() }
    }

    private fun buildSystemSection() {
        addSectionHeader("Сеть и система")
        rowReconnectWifi = addRow {
            val gen = wifiActionGen.next()
            wifiActionNote = "проверка и сканирование..."
            bindRows()
            runLocalIo {
                val res = SystemStatusHelper.softReconnectWifi(applicationContext)
                val snap = SystemStatusHelper.readDiagnostics(applicationContext, res.status)
                mainHandler.post {
                    if (!resumed || isFinishing || isDestroyed || !wifiActionGen.isCurrent(gen)) return@post
                    diagGen.invalidate()
                    wifiActionNote = res.message
                    lastIp = snap.status.ip
                    bindDiagnostics(snap)
                    bindRows()
                }
            }
        }
        rowRefreshDiag = addRow { loadDiagnosticsAsync() }
        addRow("Настройки Wi-Fi Android") { markExternalSettingsOpened(); AppRepository.openWifiSettings(this) }
        addRow("Системные настройки Android") { markExternalSettingsOpened(); AppRepository.openAndroidSettings(this) }
    }

    private fun markExternalSettingsOpened() {
        externalSettingsOpened = true
        setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_SKIP_APP_REFRESH, false))
    }

    private fun buildDiagnosticsCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(14))
            background = GradientDrawable().apply {
                setColor(0xFF101722.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0x2E7FD8A0)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        diagNetView = TextView(this).apply {
            text = "Сеть: считывание..."
            setTextColor(0xFF7FD8A0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        }
        diagHwView = TextView(this).apply {
            text = "Система: считывание..."
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(6), 0, 0)
        }
        card.addView(diagNetView)
        card.addView(diagHwView)
        return card
    }

    private fun bindRows() {
        bindAppearanceRows()
        extraHelper.bindRows()
        rowHidden.text = settingsLine("Скрытые приложения", formatHiddenAppsRowValue(state.layout.hiddenPackages.size))
        rowResetOrder.text = if (resetOrderConfirmed) "Порядок и избранное (★) сброшены ✓" else "Сбросить порядок и избранное (★)"
        rowReconnectWifi.text = if (wifiActionNote.isEmpty()) "Сканировать / переподключить Wi-Fi (WifiManager)" else "Wi-Fi  ·  $wifiActionNote"
        rowRefreshDiag.text = "Обновить диагностику системы"
    }

    private fun bindAppearanceRows() {
        val ap = state.appearance
        rowMode.text = settingsLine("Режим главного экрана", if (ap.homeMode == HomeMode.DOCK) "Док (Apple TV)" else "Сетка приложений")
        val wpInfo = if (ap.wallpaperSource.requiresMediaPermission()) {
            if (!hasMediaPerm) "${ap.wallpaperSource.label} (нет доступа к фото)"
            else "${ap.wallpaperSource.label} (найдено: $customWallpapersCount)"
        } else ap.wallpaperSource.label
        rowWpSource.text = settingsLine("Источник обоев", wpInfo)
        rowWpNow.text = "Сменить обои сейчас"
        rowWpInterval.text = settingsLine("Автосмена обоев", if (ap.wallpaperIntervalMin <= 0) "Выкл" else "${ap.wallpaperIntervalMin} мин")
        val dimText = if (ap.wallpaperSource == WallpaperSource.GRADIENT) "${ap.dimPercent} % (для фото)" else "${ap.dimPercent} %"
        rowDim.text = settingsLine("Затемнение обоев", dimText)
        rowClock.text = settingsLine("Часы и дата", if (ap.showClock) "Вкл" else "Выкл")
        rowAmbient.text = settingsLine("Ambient-заставка на HOME", if (ap.ambientTimeoutMin <= 0) "Выкл" else "через ${ap.ambientTimeoutMin} мин")
    }

    private fun loadDiagnosticsAsync() {
        val gen = diagGen.next()
        val appCtx = applicationContext
        val bootPkg = state.features.bootAutoLaunch.packageName
        runLocalIo {
            val snap = SystemStatusHelper.readDiagnostics(appCtx)
            val perm = WallpaperRepository.hasMediaPermission(appCtx)
            val customCount = if (perm) WallpaperRepository.listCustomFiles().size else 0
            val bridgeOk = RootBridgeClient.isAvailable(appCtx)
            val notifOk = MediaSessionBridge.isListenerGranted(appCtx)
            val ensuredPin = LanWebRemoteService.ensurePinGenerated(store)
            val resolvedBoot = if (bootPkg.isNotEmpty()) {
                AppRepository.resolveLabels(appCtx, listOf(bootPkg)).firstOrNull()?.second.orEmpty()
            } else ""
            mainHandler.post {
                if (!diagGen.isCurrent(gen) || isFinishing || isDestroyed) return@post
                hasMediaPerm = perm
                customWallpapersCount = customCount
                lastIp = snap.status.ip
                bridgeAvailable = bridgeOk
                notifGranted = notifOk
                if (state.features.bootAutoLaunch.packageName == bootPkg) bootAppLabel = resolvedBoot
                val mergedPin = mergeEnsuredPin(state.features.webRemote.pin, ensuredPin)
                if (mergedPin != state.features.webRemote.pin) {
                    state = state.copy(features = state.features.copy(webRemote = state.features.webRemote.copy(pin = mergedPin)))
                }
                bindDiagnostics(snap)
                bindRows()
            }
        }
    }

    private fun bindDiagnostics(d: DiagnosticsSnapshot) {
        val st = d.status
        diagNetView.text = formatDiagnosticsNetLine(st)
        diagNetView.setTextColor(if (st.isOnline) 0xFF7FD8A0.toInt() else 0xFFF87171.toInt())
        diagHwView.text = d.formatHardwareLine()
    }

    private fun openHiddenAppsDialog() {
        val hidden = state.layout.hiddenPackages.sorted()
        if (hidden.isEmpty()) {
            safeToast("Нет скрытых приложений")
            return
        }
        val gen = dialogGen.next()
        runLocalIo {
            val resolved = sortByRussianLabel(AppRepository.resolveLabels(applicationContext, hidden))
            mainHandler.post {
                if (!canShowDialog() || !dialogGen.isCurrent(gen)) return@post
                dialogSlot.show(::canShowDialog) { onDismiss ->
                    TvDialogs.showHiddenApps(
                        ctx = this,
                        hiddenItems = resolved,
                        onUnhide = { pkg ->
                            state = store.updateAppsLayout { it.copy(hiddenPackages = it.hiddenPackages - pkg) }
                            bindRows()
                        },
                        onDismiss = onDismiss
                    )
                }
            }
        }
    }

    private fun openResetOrderConfirmDialog() {
        dialogGen.invalidate()
        dialogSlot.show(::canShowDialog) { onDismiss ->
            TvDialogs.showConfirm(
                ctx = this,
                title = "Сбросить порядок и избранное (★)?",
                message = "Все закреплённые приложения (★) и ручной порядок в доке вернутся к стандартным.",
                confirmLabel = "Сбросить порядок и избранное",
                onConfirm = {
                    state = store.updateAppsLayout { it.copy(dockOrder = emptyList(), pinnedPackages = emptyList()) }
                    resetOrderConfirmed = true
                    bindRows()
                },
                onDismiss = onDismiss
            )
        }
    }

    private fun addSectionHeader(title: String) {
        scrollBox.addView(TextView(this).apply {
            text = title.uppercase(LOCALE_RU)
            setTextColor(0xFF7FD8A0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            letterSpacing = 0.08f
            setPadding(dp(10), dp(14), 0, dp(8))
        })
    }

    private fun addRow(initialText: String = "", onClick: () -> Unit): TextView {
        val tv = TextView(this).apply {
            text = initialText
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = false
            setBackgroundResource(R.drawable.row_bg)
            setPadding(dp(22), dp(14), dp(22), dp(14))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
            setOnClickListener { onClick() }
        }
        scrollBox.addView(tv)
        return tv
    }

    private fun ensureWallpaperStoragePermission() {
        hasMediaPerm = WallpaperRepository.hasMediaPermission(this)
        if (!hasMediaPerm) {
            try {
                requestPermissions(arrayOf(WallpaperRepository.requiredMediaPermission()), REQ_MEDIA_PERM)
            } catch (t: Throwable) {
                Log.w(TAG, "requestPermissions failed", t)
            }
        }
    }

    private fun canShowDialog(): Boolean = resumed && !isFinishing && !isDestroyed

    private fun safeToast(msg: String) {
        if (!canShowDialog()) return
        try {
            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    private fun runLocalIo(task: () -> Unit) {
        submitGuarded(localIo, !isFinishing && !isDestroyed, { Log.w(TAG, "settings-local-io failed", it) }, task)
    }

    private fun runNetIo(task: () -> Unit) {
        submitGuarded(netIo, !isFinishing && !isDestroyed, { Log.w(TAG, "settings-net-io failed", it) }, task)
    }

    private fun dp(v: Int): Int = Math.round(v * resources.displayMetrics.density)
}
