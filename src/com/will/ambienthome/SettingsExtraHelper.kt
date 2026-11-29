package com.will.ambienthome

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.os.Handler
import android.provider.Settings
import android.widget.TextView
import android.widget.Toast
import com.will.ambienthome.data.AppRepository
import com.will.ambienthome.data.LauncherStore
import com.will.ambienthome.data.SettingsBackupCodec
import com.will.ambienthome.data.SleepTimerController
import com.will.ambienthome.data.WeatherClient
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.NightSchedule
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.ui.FeatureDialogs
import java.util.Calendar

/**
 * Помощник расширенных секций настроек Ambient Home 3.0.2:
 * Ночной режим, Стили часов, Таймер сна, Погода, Автозапуск, Web-пульт, Wake-on-LAN и JSON-бэкап.
 */
internal class SettingsExtraHelper(
    private val activity: Activity,
    private val store: LauncherStore,
    private val mainHandler: Handler,
    private val ioRunner: (() -> Unit) -> Unit,
    private val netRunner: (() -> Unit) -> Unit,
    private val host: Host
) {

    interface Host {
        fun addSection(title: String)
        fun addRow(onClick: () -> Unit): TextView
        fun currentState(): LauncherState
        fun currentIp(): String
        fun isBridgeAvailable(): Boolean
        fun isNotifListenerGranted(): Boolean
        fun bootAppLabel(): String
        fun isResumedNow(): Boolean
        fun onStateChanged(next: LauncherState)
        fun showManagedDialog(build: (() -> Unit) -> Dialog): Dialog?
        fun nextDialogGen(): Long
        fun invalidateDialogGen()
        fun isDialogGenCurrent(gen: Long): Boolean
        fun markExternalSettingsOpened()
        fun onBootLabelResolved(pkg: String, label: String)
        fun onBackupImported(applied: LauncherState)
    }

    private val citySearchGen = GenerationGate()
    private val backupGen = GenerationGate()

    private lateinit var rowClockStyle: TextView
    private lateinit var rowNightMode: TextView
    private lateinit var rowNightWindow: TextView
    private lateinit var rowSleepTimer: TextView
    private lateinit var rowWeather: TextView
    private lateinit var rowNowPlaying: TextView
    private lateinit var rowBootLaunch: TextView
    private lateinit var rowWebRemote: TextView
    private lateinit var rowWol: TextView
    private lateinit var rowBackupExport: TextView
    private lateinit var rowBackupImport: TextView

    private var backupNote: String = ""

    fun onPause() {
        citySearchGen.invalidate()
        backupGen.invalidate()
    }

    fun buildNightAndAmbientRows() {
        rowClockStyle = host.addRow {
            val next = store.updateAppearance { it.copy(clockStyle = AmbientClockStyle.next(it.clockStyle)) }
            host.onStateChanged(next)
        }
        rowNightMode = host.addRow {
            val next = store.updateFeatures { f ->
                f.copy(night = f.night.copy(mode = NightMode.next(f.night.mode)))
            }
            host.onStateChanged(next)
        }
        rowNightWindow = host.addRow {
            val cur = host.currentState().features.night
            val (s, e) = nextNightWindow(cur.startHour, cur.endHour)
            val next = store.updateFeatures { f -> f.copy(night = f.night.copy(startHour = s, endHour = e)) }
            host.onStateChanged(next)
        }
        rowSleepTimer = host.addRow { openSleepDialog() }
    }

    fun buildSmartWidgetsSection() {
        host.addSection("Умные виджеты и автозапуск")
        rowWeather = host.addRow { openCityPicker() }
        rowNowPlaying = host.addRow { openNowPlayingDialog() }
        rowBootLaunch = host.addRow { openBootAppPicker() }
    }

    fun buildCompanionAndBackupSection() {
        host.addSection("LAN Web-пульт, Wake-on-LAN и бэкап")
        rowWebRemote = host.addRow { openWebRemoteDialog() }
        rowWol = host.addRow { openWolDialog() }
        rowBackupExport = host.addRow { exportBackup() }
        rowBackupImport = host.addRow { importBackup() }
    }

    fun bindRows() {
        val st = host.currentState()
        val cal = Calendar.getInstance()
        val nightNow = NightSchedule.isNightActive(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), st.features.night)
        rowClockStyle.text = settingsLine("Стиль Ambient-часов", "${st.appearance.clockStyle.label} (4-corner hop 15 мин)")
        rowNightMode.text = settingsLine("Ночной кино-режим", NightSchedule.describeStatus(st.features.night, nightNow))
        rowNightWindow.text = settingsLine("Расписание ночного режима", "${NightSchedule.formatSchedule(st.features.night)} · dim ${st.features.night.nightDimPercent}%")
        val sleep = SleepTimerController.currentState()
        val sleepVal = formatSleepLabel(sleep)
        val sleepModeVal = if (host.isBridgeAvailable() && st.features.sleepHdmiOff) "HDMI-off через мост" else "чёрный экран"
        rowSleepTimer.text = settingsLine("Таймер сна", "$sleepVal ($sleepModeVal)")

        val w = st.features.weather
        rowWeather.text = settingsLine("Погода (Open-Meteo)", if (w.isConfigured) w.cityName else "Выкл (нажмите для выбора города)")
        rowNowPlaying.text = settingsLine("Пилюля «Сейчас играет»", if (host.isNotifListenerGranted()) "Активна (0% в простое)" else "Нет гранта NotificationListener")
        val boot = st.features.bootAutoLaunch
        rowBootLaunch.text = settingsLine(
            "Автозапуск после ребута",
            formatBootLaunchRowValue(boot.enabled, boot.packageName, host.bootAppLabel())
        )

        val web = st.features.webRemote
        val url = formatWebRemoteUrl(host.currentIp(), web.port)
        val pinText = web.pin.ifEmpty { "…" }
        rowWebRemote.text = settingsLine("LAN Web-пульт", if (web.enabled) "$url  ·  PIN $pinText" else "Выкл")
        val wol = st.features.wol
        rowWol.text = settingsLine("Wake-on-LAN ПК", if (wol.isConfigured) "${wol.name} (${wol.mac})" else "Не настроен (нажмите для ввода MAC)")
        rowBackupExport.text = if (backupNote.isEmpty()) "Экспорт настроек в JSON" else "Экспорт JSON · $backupNote"
        rowBackupImport.text = "Импорт настроек из JSON (ambient_home_backup.json)"
    }

    private fun openSleepDialog() {
        host.invalidateDialogGen()
        val st = host.currentState()
        val appCtx = activity.applicationContext
        host.showManagedDialog { onDismiss ->
            FeatureDialogs.showSleepTimerPicker(
                ctx = activity,
                current = SleepTimerController.currentState(),
                hdmiOffEnabled = st.features.sleepHdmiOff,
                bridgeAvailable = host.isBridgeAvailable(),
                onPickMinutes = { mins ->
                    SleepTimerController.startTimer(appCtx, mins)
                    toast(if (mins > 0) "Таймер сна: $mins мин" else "Таймер сна выключен")
                    bindRows()
                },
                onToggleHdmiOff = {
                    val next = store.updateFeatures { it.copy(sleepHdmiOff = !it.sleepHdmiOff) }
                    host.onStateChanged(next)
                    openSleepDialog()
                },
                onDismiss = onDismiss
            )
        }
    }

    private fun openNowPlayingDialog() {
        host.invalidateDialogGen()
        val granted = host.isNotifListenerGranted()
        val cmd = "adb shell cmd notification allow_listener ${activity.packageName}/${activity.packageName}.data.AmbientNotificationListener"
        host.showManagedDialog { onDismiss ->
            FeatureDialogs.showNotificationAccessInfo(
                ctx = activity,
                granted = granted,
                adbCommand = cmd,
                onOpenSettings = { openNotificationListenerSettings() },
                onDismiss = onDismiss
            )
        }
    }

    private fun openNotificationListenerSettings() {
        host.markExternalSettingsOpened()
        try {
            activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (_: Throwable) {
            toast("Экран недоступен на этом Android TV — используйте команду ADB")
        }
    }

    private fun openCityPicker() {
        host.invalidateDialogGen()
        host.showManagedDialog { onDismiss ->
            FeatureDialogs.showCityPicker(
                ctx = activity,
                presets = WeatherClient.RU_CITY_PRESETS,
                currentCity = host.currentState().features.weather.cityName,
                onPick = { city ->
                    citySearchGen.invalidate()
                    val next = store.updateFeatures { it.copy(weather = WeatherConfig(city.name, city.lat, city.lon)) }
                    host.onStateChanged(next)
                },
                onSearchPrompt = { openCitySearch() },
                onDisable = {
                    citySearchGen.invalidate()
                    val next = store.updateFeatures { it.copy(weather = WeatherConfig()) }
                    host.onStateChanged(next)
                },
                onDismiss = onDismiss
            )
        }
    }

    private fun openCitySearch() {
        host.invalidateDialogGen()
        host.showManagedDialog { onDismiss ->
            FeatureDialogs.showTextInput(
                ctx = activity,
                title = "Поиск города (Open-Meteo)",
                hint = "Введите название города",
                initialValue = host.currentState().features.weather.cityName,
                onSubmit = { raw ->
                    val query = validateCitySearchQuery(raw)
                    if (query == null) {
                        toast("Введите минимум 2 символа")
                        return@showTextInput
                    }
                    toast("Поиск города…")
                    val gen = citySearchGen.next()
                    netRunner {
                        val found = WeatherClient.searchCity(query).firstOrNull()
                        mainHandler.post {
                            if (!host.isResumedNow() || activity.isFinishing || activity.isDestroyed || !citySearchGen.isCurrent(gen)) return@post
                            if (found != null) {
                                val next = store.updateFeatures {
                                    it.copy(weather = WeatherConfig(found.name, found.lat, found.lon))
                                }
                                host.onStateChanged(next)
                                toast("Выбран город: ${found.name}")
                            } else {
                                toast("Город не найден")
                            }
                        }
                    }
                },
                onDismiss = onDismiss
            )
        }
    }

    private fun openBootAppPicker() {
        val gen = host.nextDialogGen()
        val appCtx = activity.applicationContext
        ioRunner {
            val apps = AppRepository.loadLightweight(appCtx)
            val sorted = sortByRussianLabel(apps.map { it.packageName to it.label })
            val labelsByPkg = HashMap<String, String>(sorted.size * 2)
            val choices = ArrayList<Pair<String, String>>(sorted.size + 1)
            choices.add("" to "Выкл (оставаться на Ambient Home)")
            for ((pkg, label) in sorted) {
                labelsByPkg[pkg] = label
                choices.add(pkg to "$label  ($pkg)")
            }
            mainHandler.post {
                if (!host.isResumedNow() || activity.isFinishing || activity.isDestroyed || !host.isDialogGenCurrent(gen)) {
                    return@post
                }
                host.showManagedDialog { onDismiss ->
                    FeatureDialogs.showChoiceList(
                        ctx = activity,
                        title = "Автозапуск после холодного ребута",
                        items = choices,
                        onPick = { pkg ->
                            val next = store.updateFeatures { f ->
                                f.copy(bootAutoLaunch = f.bootAutoLaunch.copy(enabled = pkg.isNotEmpty(), packageName = pkg))
                            }
                            host.onStateChanged(next)
                            host.onBootLabelResolved(pkg, labelsByPkg[pkg].orEmpty())
                        },
                        onDismiss = onDismiss
                    )
                }
            }
        }
    }

    private fun openWebRemoteDialog() {
        host.invalidateDialogGen()
        val st = host.currentState()
        val pin = st.features.webRemote.pin.ifBlank { LanWebRemoteService.ensurePinGenerated(store) }
        val url = formatWebRemoteUrl(host.currentIp(), st.features.webRemote.port)
        host.showManagedDialog { onDismiss ->
            FeatureDialogs.showWebRemoteInfo(
                ctx = activity,
                enabled = st.features.webRemote.enabled,
                url = url,
                pin = pin,
                onToggleEnabled = {
                    val next = store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = !f.webRemote.enabled)) }
                    LanWebRemoteService.syncRunning(activity.applicationContext, next.features.webRemote.enabled)
                    host.onStateChanged(next)
                    toast(if (next.features.webRemote.enabled) "Web-пульт включён" else "Web-пульт выключен")
                    openWebRemoteDialog()
                },
                onRotatePin = {
                    val newPin = LauncherStore.generatePin()
                    val next = store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(pin = newPin)) }
                    host.onStateChanged(next)
                    toast("Новый PIN: $newPin")
                    openWebRemoteDialog()
                },
                onDismiss = onDismiss
            )
        }
    }

    private fun openWolDialog() {
        host.invalidateDialogGen()
        val cur = host.currentState().features.wol
        host.showManagedDialog { onDismiss ->
            FeatureDialogs.showTextInput(
                ctx = activity,
                title = "Wake-on-LAN MAC-адрес ПК",
                hint = "AA:BB:CC:DD:EE:FF (пусто — убрать плитку)",
                initialValue = cur.mac,
                onSubmit = { raw ->
                    when (val action = classifyWolInput(raw, cur.mac)) {
                        WolInputAction.NoOp -> Unit
                        WolInputAction.Clear -> {
                            val next = store.updateFeatures { f -> f.copy(wol = f.wol.copy(mac = "")) }
                            host.onStateChanged(next)
                            toast("Плитка WOL скрыта")
                        }
                        WolInputAction.Invalid -> toast("Некорректный MAC-адрес")
                        is WolInputAction.Save -> {
                            val next = store.updateFeatures { f -> f.copy(wol = f.wol.copy(mac = action.normalizedMac)) }
                            host.onStateChanged(next)
                            toast("MAC сохранён: ${action.normalizedMac} · плитка WOL на главном экране")
                        }
                    }
                },
                onDismiss = onDismiss
            )
        }
    }

    private fun exportBackup() {
        val snapshot = host.currentState()
        val gen = backupGen.next()
        val appCtx = activity.applicationContext
        ioRunner {
            val res = SettingsBackupCodec.exportToDisk(appCtx, snapshot)
            mainHandler.post {
                if (!host.isResumedNow() || activity.isFinishing || activity.isDestroyed || !backupGen.isCurrent(gen)) return@post
                backupNote = res.message
                toast(res.message)
                bindRows()
            }
        }
    }

    private fun importBackup() {
        val current = host.currentState()
        val gen = backupGen.next()
        val appCtx = activity.applicationContext
        ioRunner {
            val res = SettingsBackupCodec.importFromDisk(appCtx, current)
            mainHandler.post {
                if (!host.isResumedNow() || activity.isFinishing || activity.isDestroyed || !backupGen.isCurrent(gen)) return@post
                val restored = res.state
                if (res.success && restored != null) {
                    val applied = SettingsBackupCodec.applyImportedState(store, restored)
                    LanWebRemoteService.syncRunning(appCtx, applied.features.webRemote.enabled)
                    host.onBackupImported(applied)
                }
                toast(res.message)
            }
        }
    }

    private fun toast(msg: String) {
        if (!host.isResumedNow() || activity.isFinishing || activity.isDestroyed) return
        try {
            Toast.makeText(activity.applicationContext, msg, Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {
        }
    }
}
