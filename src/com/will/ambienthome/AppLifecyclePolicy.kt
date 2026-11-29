package com.will.ambienthome

import com.will.ambienthome.model.AppsLayoutState
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.NowPlayingState
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WolTarget
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong

/**
 * Чистые политики жизненного цикла, диалогов, валидации, расписаний и форматирования
 * для модуля приложения Ambient Home 3.0.2 (0 зависимостей от R и ui.*, 100% JVM-тестируемые).
 */
internal val LOCALE_RU: Locale = Locale.forLanguageTag("ru")
internal val WP_INTERVALS: IntArray = intArrayOf(0, 5, 10, 15, 30, 60)
internal val DIM_VALUES: IntArray = intArrayOf(0, 15, 22, 35, 50)
internal val AMBIENT_VALUES: IntArray = intArrayOf(0, 3, 5, 10, 15)
internal val NIGHT_WINDOWS: List<Pair<Int, Int>> = listOf(22 to 7, 21 to 7, 23 to 8, 20 to 6)

private const val MAX_AMBIENT_TIMEOUT_MIN = 240
private const val ACTION_PKG_ADDED = "android.intent.action.PACKAGE_ADDED"
private const val ACTION_PKG_REMOVED = "android.intent.action.PACKAGE_REMOVED"
private const val ACTION_PKG_REPLACED = "android.intent.action.PACKAGE_REPLACED"
private const val ACTION_PKG_CHANGED = "android.intent.action.PACKAGE_CHANGED"

/** Потокобезопасный генератор монотонных токенов для отсечения устаревших асинхронных колбэков. */
internal class GenerationGate {
    private val seq = AtomicLong(0L)
    fun next(): Long = seq.incrementAndGet()
    fun invalidate(): Long = seq.incrementAndGet()
    fun invalidateIfCurrent(token: Long): Boolean = token > 0L && seq.compareAndSet(token, token + 1L)
    fun current(): Long = seq.get()
    fun isCurrent(token: Long): Boolean = token > 0L && token == seq.get()
}

/**
 * Безопасный слот активного диалога: закрывает предыдущее окно ДО показа нового,
 * глотает IllegalArgumentException/BadTokenException, защищён от реентерабельности и устаревшего onDismiss.
 */
internal class SafeDialogSlot<T : Any>(
    private val dismissAction: (T) -> Unit,
    private val onIdleReset: () -> Unit = {}
) {
    var active: T? = null
        private set

    val isShowing: Boolean
        get() = active != null

    fun dismissCurrent() {
        val old = active ?: return
        active = null
        try {
            dismissAction(old)
        } catch (_: Throwable) {
        }
    }

    fun show(
        canShow: () -> Boolean,
        onIdleReset: () -> Unit = this.onIdleReset,
        build: (onDismissed: () -> Unit) -> T
    ): T? {
        if (!canShow()) return null
        dismissCurrent()
        var created: T? = null
        var dismissedDuringBuild = false
        val onDismissed: () -> Unit = {
            val target = created
            if (target == null) {
                dismissedDuringBuild = true
            } else if (active === target) {
                active = null
                onIdleReset()
            }
        }
        return try {
            val dlg = build(onDismissed)
            if (dismissedDuringBuild) {
                active = null
                onIdleReset()
                null
            } else {
                created = dlg
                active = dlg
                dlg
            }
        } catch (_: Throwable) {
            active = null
            null
        }
    }
}

internal data class BlackoutDecision(
    val handled: Boolean = false,
    val dismissDialog: Boolean = false,
    val enterAmbient: Boolean = false,
    val forceSyncAmbient: Boolean = false,
    val blackout: Boolean = false,
    val keepScreenOn: Boolean = true,
    val cancelAmbientIdle: Boolean = false,
    val resetAmbientTimer: Boolean = false,
    val homePressed: Boolean = false
)

/**
 * Автомат переходов чёрного экрана таймера сна, Ambient-режима и флага FLAG_KEEP_SCREEN_ON.
 * Опционально поддерживает одноразовый внутрипроцессный gate против подделки EXTRA_SLEEP_BLACKOUT.
 */
internal class SleepBlackoutMachine(
    private val requireArmedGate: Boolean = false
) {
    var ambientBlackout: Boolean = false
        private set
    var pendingSleepBlackout: Boolean = false
        private set
    var inAmbientMode: Boolean = false
        private set
    private var armedBlackout: Boolean = false

    fun armInternalBlackout() {
        armedBlackout = true
    }

    fun onCreateIntent(hasBlackoutExtra: Boolean) {
        if (authorizeBlackoutExtra(hasBlackoutExtra)) pendingSleepBlackout = true
    }

    fun onNewIntent(hasBlackoutExtra: Boolean, resumed: Boolean): BlackoutDecision {
        if (hasBlackoutExtra) {
            if (!authorizeBlackoutExtra(true)) {
                return BlackoutDecision(handled = false, blackout = ambientBlackout, keepScreenOn = !ambientBlackout)
            }
            if (resumed) {
                pendingSleepBlackout = false
                ambientBlackout = true
                inAmbientMode = true
                return enterBlackoutDecision()
            }
            pendingSleepBlackout = true
            return BlackoutDecision(
                handled = true, dismissDialog = true, blackout = ambientBlackout,
                keepScreenOn = false, cancelAmbientIdle = true
            )
        }
        ambientBlackout = false
        pendingSleepBlackout = false
        inAmbientMode = false
        armedBlackout = false
        return BlackoutDecision(
            handled = true, dismissDialog = true, blackout = false,
            keepScreenOn = true, resetAmbientTimer = true, homePressed = true
        )
    }

    fun onResume(hasBlackoutExtra: Boolean): BlackoutDecision {
        val blackoutOnResume = pendingSleepBlackout || authorizeBlackoutExtra(hasBlackoutExtra)
        pendingSleepBlackout = false
        ambientBlackout = blackoutOnResume
        inAmbientMode = blackoutOnResume
        return BlackoutDecision(
            handled = true, dismissDialog = blackoutOnResume, enterAmbient = blackoutOnResume,
            forceSyncAmbient = blackoutOnResume, blackout = blackoutOnResume, keepScreenOn = !blackoutOnResume,
            cancelAmbientIdle = blackoutOnResume, resetAmbientTimer = !blackoutOnResume
        )
    }

    fun onSleepTimerBlackout(): BlackoutDecision {
        pendingSleepBlackout = false
        armedBlackout = false
        ambientBlackout = true
        inAmbientMode = true
        return enterBlackoutDecision()
    }

    fun onRemoteAmbientNow(resumed: Boolean): BlackoutDecision {
        if (!resumed) return BlackoutDecision(handled = false, blackout = ambientBlackout, keepScreenOn = !ambientBlackout)
        ambientBlackout = false
        pendingSleepBlackout = false
        inAmbientMode = true
        return BlackoutDecision(
            handled = true, dismissDialog = true, enterAmbient = true, forceSyncAmbient = true,
            blackout = false, keepScreenOn = true, cancelAmbientIdle = true
        )
    }

    fun onUserActivity(): BlackoutDecision {
        ambientBlackout = false
        pendingSleepBlackout = false
        return BlackoutDecision(handled = true, blackout = false, keepScreenOn = true, resetAmbientTimer = true)
    }

    fun onAmbientModeReported(active: Boolean) {
        inAmbientMode = active
        if (!active) ambientBlackout = false
    }

    fun shouldSuppressAmbientIdle(dialogShowing: Boolean, bootBannerText: String, sleepWarningActive: Boolean): Boolean =
        dialogShowing || bootBannerText.isNotEmpty() || sleepWarningActive

    private fun enterBlackoutDecision(): BlackoutDecision = BlackoutDecision(
        handled = true, dismissDialog = true, enterAmbient = true, forceSyncAmbient = true,
        blackout = true, keepScreenOn = false, cancelAmbientIdle = true
    )

    private fun authorizeBlackoutExtra(hasBlackoutExtra: Boolean): Boolean {
        if (!hasBlackoutExtra) return false
        if (!requireArmedGate) {
            armedBlackout = false
            return true
        }
        if (!armedBlackout) return false
        armedBlackout = false
        return true
    }
}

internal data class ProbeOutcome(val unchanged: Boolean, val candidateSeq: Int)

internal data class RefreshTicket(val gen: Long, val canFastSkip: Boolean, val prevSeq: Int)

/** Трекер поколений загрузки приложений: фиксирует lastPkgSeq строго после успешного loadAll(). */
internal class AppRefreshTracker {
    private val gate = GenerationGate()

    @Volatile
    var lastPkgSeq: Int = -1
        private set
    var lastLoadedWol: WolTarget? = null
        private set
    var lastAppliedLayout: AppsLayoutState? = null
        private set

    fun beginRefresh(onlyIfChanged: Boolean, wol: WolTarget, hasApps: Boolean): RefreshTicket =
        RefreshTicket(gate.next(), onlyIfChanged && hasApps && wol == lastLoadedWol, lastPkgSeq)

    fun evaluateProbe(prevSeq: Int, changedSeq: Int?): ProbeOutcome = when {
        changedSeq != null -> ProbeOutcome(unchanged = false, candidateSeq = changedSeq)
        prevSeq < 0 -> ProbeOutcome(unchanged = false, candidateSeq = 0)
        else -> ProbeOutcome(unchanged = true, candidateSeq = prevSeq)
    }

    fun shouldReorderOnFastSkip(gen: Long, currentLayout: AppsLayoutState): Boolean =
        gate.isCurrent(gen) && currentLayout != lastAppliedLayout

    fun commitLoaded(gen: Long, candidateSeq: Int, wol: WolTarget, layout: AppsLayoutState): Boolean {
        if (!gate.isCurrent(gen)) return false
        if (candidateSeq >= 0) lastPkgSeq = candidateSeq
        lastLoadedWol = wol
        lastAppliedLayout = layout
        return true
    }

    fun commitLayoutApplied(layout: AppsLayoutState) {
        lastAppliedLayout = layout
    }

    fun onLoadFailed(gen: Long) {
        gate.invalidateIfCurrent(gen)
    }

    fun isCurrent(gen: Long): Boolean = gate.isCurrent(gen)
}

internal data class SettingsReturnPlan(
    val forceMode: Boolean,
    val wolChanged: Boolean,
    val layoutChanged: Boolean,
    val needsFullAppReload: Boolean,
    val needsLayoutReapplyOnly: Boolean,
    val rotateWallpaper: Boolean,
    val syncWebRemote: Boolean,
    val shouldResetTopFocus: Boolean
)

internal fun planSettingsReturn(
    prev: LauncherState?,
    next: LauncherState,
    rotateExtra: Boolean,
    skipRefreshExtra: Boolean,
    hasLoadedApps: Boolean
): SettingsReturnPlan {
    val forceMode = prev != null && prev.appearance.homeMode != next.appearance.homeMode
    val wolChanged = prev != null && prev.features.wol != next.features.wol
    val layoutChanged = prev != null && prev.layout != next.layout
    val needsFullAppReload = !hasLoadedApps || !skipRefreshExtra || wolChanged
    return SettingsReturnPlan(
        forceMode = forceMode,
        wolChanged = wolChanged,
        layoutChanged = layoutChanged,
        needsFullAppReload = needsFullAppReload,
        needsLayoutReapplyOnly = !needsFullAppReload && layoutChanged,
        rotateWallpaper = rotateExtra,
        syncWebRemote = prev == null || prev.features.webRemote != next.features.webRemote,
        shouldResetTopFocus = true
    )
}

internal data class RemoteEventPlan(
    val nextWallpaper: Boolean = false,
    val ambientNow: Boolean = false,
    val mediaPlayPause: Boolean = false,
    val mediaNext: Boolean = false,
    val wallpaperUploaded: Boolean = false,
    val syncWallpaper: Boolean = false,
    val forceWeatherRefresh: Boolean = false,
    val needsFullAppReload: Boolean = false,
    val needsLayoutReapplyOnly: Boolean = false,
    val resyncAmbientClock: Boolean = false,
    val pushWidgets: Boolean = false
)

internal fun planRemoteEvent(
    event: String,
    prev: LauncherState,
    next: LauncherState,
    resumed: Boolean,
    inAmbientMode: Boolean
): RemoteEventPlan {
    if (!resumed) return RemoteEventPlan()
    return when (event) {
        "next_wallpaper" -> RemoteEventPlan(nextWallpaper = true)
        "ambient_now" -> RemoteEventPlan(ambientNow = true)
        "media_play_pause" -> RemoteEventPlan(mediaPlayPause = true)
        "media_next" -> RemoteEventPlan(mediaNext = true)
        "wallpaper_uploaded" -> RemoteEventPlan(wallpaperUploaded = true)
        "state_changed" -> {
            val wolChanged = prev.features.wol != next.features.wol
            val layoutChanged = prev.layout != next.layout
            val ambientVisualChanged = prev.appearance.clockStyle != next.appearance.clockStyle ||
                prev.appearance.showClock != next.appearance.showClock ||
                prev.features.night != next.features.night
            RemoteEventPlan(
                syncWallpaper = true,
                forceWeatherRefresh = prev.features.weather != next.features.weather,
                needsFullAppReload = wolChanged,
                needsLayoutReapplyOnly = !wolChanged && layoutChanged,
                resyncAmbientClock = inAmbientMode && ambientVisualChanged,
                pushWidgets = true
            )
        }
        else -> RemoteEventPlan()
    }
}

/** Защита прогноза погоды от возврата устаревших сетевых ответов и отображения старого города. */
internal class WeatherSyncGuard {
    private val gate = GenerationGate()
    fun onDisabled(): Long = gate.invalidate()
    fun shouldEvictCachedOnSwitch(currentSnapshotCity: String?, targetCfg: WeatherConfig, hasCacheHit: Boolean): Boolean =
        !targetCfg.isConfigured || (!hasCacheHit && currentSnapshotCity != null && currentSnapshotCity != targetCfg.cityName)
    fun beginFetch(): Long = gate.next()
    fun canApplyResult(token: Long, requestCfg: WeatherConfig, currentCfg: WeatherConfig): Boolean =
        gate.isCurrent(token) && currentCfg.isConfigured && requestCfg == currentCfg
}

internal sealed class WolInputAction {
    object NoOp : WolInputAction()
    object Clear : WolInputAction()
    object Invalid : WolInputAction()
    data class Save(val normalizedMac: String) : WolInputAction()
}

internal fun nextPresetInt(values: IntArray, current: Int): Int {
    if (values.isEmpty()) return current
    val idx = values.indexOf(current)
    if (idx >= 0) return values[(idx + 1) % values.size]
    for (v in values) if (v > current) return v
    return values[0]
}

internal fun nextNightWindow(startHour: Int, endHour: Int): Pair<Int, Int> {
    val idx = NIGHT_WINDOWS.indexOfFirst { it.first == startHour && it.second == endHour }
    return if (idx >= 0) NIGHT_WINDOWS[(idx + 1) % NIGHT_WINDOWS.size] else NIGHT_WINDOWS[0]
}

internal fun validateCitySearchQuery(raw: String): String? {
    if (raw.any { it.code < 0x20 || it.code == 0x7F }) return null
    val trimmed = raw.trim()
    return if (trimmed.length in 2..64) trimmed else null
}

internal fun classifyWolInput(raw: String, currentMac: String): WolInputAction {
    if (raw.any { it.code < 0x20 || it.code == 0x7F }) return WolInputAction.Invalid
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return if (currentMac.isBlank()) WolInputAction.NoOp else WolInputAction.Clear
    val norm = CustomShortcuts.normalizeMac(trimmed) ?: return WolInputAction.Invalid
    return WolInputAction.Save(norm)
}

internal fun computeMinuteTickDelayMs(nowMs: Long): Long =
    (60_000L - Math.floorMod(nowMs, 60_000L)) + 60L

internal fun computeAmbientIdleDelayMs(timeoutMin: Int): Long =
    if (timeoutMin <= 0) 0L else timeoutMin.coerceAtMost(MAX_AMBIENT_TIMEOUT_MIN).toLong() * 60_000L

internal fun shouldConsumePackageBroadcast(action: String?, replacing: Boolean): Boolean = when (action) {
    ACTION_PKG_ADDED, ACTION_PKG_REMOVED -> !replacing
    ACTION_PKG_REPLACED, ACTION_PKG_CHANGED -> true
    else -> false
}

internal fun shouldResetOrderConfirmed(currentConfirmed: Boolean, layout: AppsLayoutState): Boolean =
    currentConfirmed && layout.dockOrder.isEmpty() && layout.pinnedPackages.isEmpty()

internal fun mergeEnsuredPin(currentPin: String, ensuredPin: String): String =
    if (currentPin.length != 6 && ensuredPin.length == 6) ensuredPin else currentPin

internal fun togglePinnedPackage(pinned: List<String>, pkg: String): List<String> {
    val clean = pinned.distinct()
    if (pkg.isBlank()) return clean
    return if (pkg in clean) clean - pkg else listOf(pkg) + clean
}

internal fun hidePackage(hidden: Set<String>, pkg: String): Set<String> =
    if (pkg.isBlank()) hidden else hidden + pkg

internal fun settingsLine(name: String, value: String): String = "$name    ·   $value"

internal fun formatWebRemoteUrl(ip: String, port: Int): String =
    "http://${ip.trim().ifEmpty { "<IP ТВ>" }}:$port"

internal fun formatSleepLabel(sleep: SleepTimerState): String =
    if (sleep.active && sleep.badgeText.isNotEmpty()) "осталось ${sleep.badgeText}" else "Выкл"

internal fun formatNowPlayingAmbientLine(np: NowPlayingState?): String {
    if (np == null) return ""
    val title = np.displayTitle.trim()
    val app = np.appLabel.trim()
    return when {
        title.isEmpty() && app.isEmpty() -> ""
        title.isEmpty() -> app
        app.isEmpty() || title.equals(app, ignoreCase = true) -> title
        else -> "$title · $app"
    }
}

internal fun formatCountdownBanner(bootBanner: String, sleep: SleepTimerState): String = when {
    bootBanner.isNotEmpty() -> bootBanner
    sleep.warningActive && sleep.remainingSec > 0 ->
        "Таймер сна: выключение через ${sleep.remainingSec} с  ·  Нажмите кнопку для отмены"
    else -> ""
}

internal fun formatDiagnosticsNetLine(st: SystemStatus): String = when {
    st.ethernetConnected -> "Сеть: Ethernet · IP ${st.ip.ifEmpty { "—" }}"
    st.wifiConnected -> {
        val parts = ArrayList<String>(4)
        parts.add("Wi-Fi: ${st.ssid.ifEmpty { "подключён" }}")
        parts.add("IP ${st.ip.ifEmpty { "—" }}")
        if (st.rssi > -120) parts.add("${st.rssi} dBm")
        if (st.linkSpeedMbps > 0) parts.add("${st.linkSpeedMbps} Мбит/с")
        parts.joinToString(" · ")
    }
    else -> "Сеть: НЕТ ПОДКЛЮЧЕНИЯ"
}

internal fun formatBootLaunchRowValue(enabled: Boolean, pkg: String, resolvedLabel: String): String {
    if (!enabled || pkg.isBlank()) return "Выкл"
    val cleanLabel = resolvedLabel.trim()
    return if (cleanLabel.isEmpty() || cleanLabel == pkg) pkg else "$cleanLabel ($pkg)"
}

internal fun formatHiddenAppsRowValue(count: Int): String =
    if (count <= 0) "Нет" else "$count (нажмите, чтобы вернуть)"

internal fun sortByRussianLabel(items: List<Pair<String, String>>): List<Pair<String, String>> =
    items.sortedWith(compareBy<Pair<String, String>> { it.second.lowercase(LOCALE_RU) }.thenBy { it.first })

internal fun newDaemonSingleExecutor(threadName: String): ExecutorService =
    Executors.newSingleThreadExecutor { r -> Thread(r, threadName).apply { isDaemon = true } }

internal fun submitGuarded(
    exec: ExecutorService,
    canSubmit: Boolean,
    onError: (Throwable) -> Unit,
    task: () -> Unit
): Boolean {
    if (!canSubmit || exec.isShutdown) return false
    return try {
        exec.execute { try { task() } catch (t: Throwable) { onError(t) } }
        true
    } catch (e: RejectedExecutionException) {
        onError(e)
        false
    }
}
