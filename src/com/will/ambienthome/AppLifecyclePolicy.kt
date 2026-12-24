package com.will.ambienthome

import com.will.ambienthome.data.SleepTimerController
import com.will.ambienthome.model.*
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Чистые политики жизненного цикла, диалогов, валидации, расписаний и форматирования
 * для модуля приложения Ambient Home 3.2.1 (0 зависимостей от R и ui.*, 100% JVM-тестируемые).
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
    private val onError: (Throwable) -> Unit = {},
    private val onIdleReset: () -> Unit = {},
    private val isShownCheck: (T) -> Boolean = { true }
) {
    var active: T? = null
        private set
    val isShowing: Boolean get() = active != null

    fun dismissCurrent() {
        val old = active ?: return
        active = null
        try { dismissAction(old) } catch (_: Throwable) {}
    }

    fun show(
        canShow: () -> Boolean,
        onIdleReset: () -> Unit = this.onIdleReset,
        build: (onDismissed: () -> Unit) -> T?
    ): T? {
        if (!canShow()) return null
        dismissCurrent()
        var created: T? = null
        var dismissedDuringBuild = false
        val onDismissed: () -> Unit = {
            val target = created
            if (target == null) dismissedDuringBuild = true
            else if (active === target) { active = null; onIdleReset() }
        }
        return try {
            val dlg = build(onDismissed)
            if (dlg == null || dismissedDuringBuild || !isShownCheck(dlg)) {
                active = null; onIdleReset(); null
            } else {
                created = dlg; active = dlg; dlg
            }
        } catch (t: Throwable) {
            onError(t); active = null; null
        }
    }
}

internal data class BlackoutDecision(
    val handled: Boolean = false, val dismissDialog: Boolean = false, val enterAmbient: Boolean = false,
    val forceSyncAmbient: Boolean = false, val blackout: Boolean = false, val keepScreenOn: Boolean = true,
    val cancelAmbientIdle: Boolean = false, val resetAmbientTimer: Boolean = false,
    val homePressed: Boolean = false, val exitAmbient: Boolean = false, val deferExitAmbient: Boolean = false
)

/**
 * Автомат переходов чёрного экрана таймера сна, Ambient-режима и флага FLAG_KEEP_SCREEN_ON.
 * Опционально поддерживает одноразовый внутрипроцессный gate против подделки EXTRA_SLEEP_BLACKOUT.
 */
internal class SleepBlackoutMachine(
    private val requireArmedGate: Boolean = false,
    private val elapsedClockMs: () -> Long = { SleepTimerController.currentElapsedMs() },
    private val pendingTtlMs: Long = MonotonicWindow.BLACKOUT_TTL_MS,
    private val sleepGenProvider: () -> Long = { SleepTimerController.currentGenerationForPolicy() },
    private val onUserWakeHook: () -> Unit = { SleepTimerController.onUserWake() }
) {
    var ambientBlackout: Boolean = false; private set
    var audioBlackout: Boolean = false; private set
    var inAmbientMode: Boolean = false; private set
    private var pendingBlackoutAtMs: Long = Long.MIN_VALUE
    private var pendingBlackoutGen: Long = Long.MIN_VALUE
    private var armedBlackoutAtMs: Long = Long.MIN_VALUE
    private var armedBlackoutGen: Long = Long.MIN_VALUE
    private var sleepWarningActive: Boolean = false
    private var pendingDeferredExit: Boolean = false

    val pendingSleepBlackout: Boolean
        get() = isTokenLive(pendingBlackoutAtMs, pendingBlackoutGen)

    fun armInternalBlackout() { armedBlackoutAtMs = elapsedClockMs(); armedBlackoutGen = sleepGenProvider() }
    fun clearPendingDeferredExit() { pendingDeferredExit = false }

    fun onCreateIntent(hasBlackoutExtra: Boolean) {
        if (authorizeBlackoutExtra(hasBlackoutExtra)) armPending()
    }

    fun onNewIntent(hasBlackoutExtra: Boolean, resumed: Boolean): BlackoutDecision {
        if (hasBlackoutExtra) {
            if (!authorizeBlackoutExtra(true)) {
                return BlackoutDecision(handled = false, blackout = ambientBlackout, keepScreenOn = !ambientBlackout || audioBlackout)
            }
            sleepWarningActive = false; pendingDeferredExit = false
            if (resumed) {
                clearPending(); ambientBlackout = true; audioBlackout = false; inAmbientMode = true
                return enterBlackoutDecision()
            }
            armPending()
            return BlackoutDecision(handled = true, dismissDialog = true, blackout = ambientBlackout, keepScreenOn = false, cancelAmbientIdle = true)
        }
        val shouldWake = resumed || ambientBlackout || pendingSleepBlackout
        ambientBlackout = false; audioBlackout = false; clearPending(); inAmbientMode = false
        pendingDeferredExit = false; clearArmed(); sleepWarningActive = false; if (shouldWake) onUserWakeHook()
        return BlackoutDecision(handled = true, dismissDialog = true, blackout = false, keepScreenOn = true, resetAmbientTimer = true, homePressed = true)
    }

    fun onResume(hasBlackoutExtra: Boolean): BlackoutDecision {
        val authorized = authorizeBlackoutExtra(hasBlackoutExtra)
        val blackoutOnResume = pendingSleepBlackout || authorized
        clearArmed(); clearPending(); sleepWarningActive = false; pendingDeferredExit = false
        ambientBlackout = blackoutOnResume; audioBlackout = false; inAmbientMode = blackoutOnResume
        return BlackoutDecision(
            handled = true, dismissDialog = blackoutOnResume, enterAmbient = blackoutOnResume,
            forceSyncAmbient = blackoutOnResume, blackout = blackoutOnResume, keepScreenOn = !blackoutOnResume,
            cancelAmbientIdle = blackoutOnResume, resetAmbientTimer = !blackoutOnResume
        )
    }

    fun onSleepTimerBlackout(): BlackoutDecision {
        clearPending(); clearArmed(); sleepWarningActive = false; pendingDeferredExit = false
        ambientBlackout = true; audioBlackout = false; inAmbientMode = true
        return enterBlackoutDecision()
    }

    fun onAudioBlackout(resumed: Boolean): BlackoutDecision {
        if (!resumed) return BlackoutDecision(handled = false, blackout = ambientBlackout, keepScreenOn = !ambientBlackout || audioBlackout)
        clearPending(); clearArmed(); sleepWarningActive = false; pendingDeferredExit = false
        ambientBlackout = true; audioBlackout = true; inAmbientMode = true; onUserWakeHook()
        return BlackoutDecision(handled = true, dismissDialog = true, enterAmbient = true, forceSyncAmbient = true, blackout = true, keepScreenOn = true, cancelAmbientIdle = true)
    }

    fun onRemoteAmbientNow(resumed: Boolean): BlackoutDecision {
        if (!resumed) return BlackoutDecision(handled = false, blackout = ambientBlackout, keepScreenOn = !ambientBlackout || audioBlackout)
        ambientBlackout = false; audioBlackout = false; clearPending(); clearArmed(); sleepWarningActive = false
        pendingDeferredExit = false; inAmbientMode = true; onUserWakeHook()
        return BlackoutDecision(handled = true, dismissDialog = true, enterAmbient = true, forceSyncAmbient = true, blackout = false, keepScreenOn = true, cancelAmbientIdle = true)
    }

    fun onSleepWarningActive(warningActive: Boolean): BlackoutDecision {
        if (warningActive) {
            clearArmed(); sleepWarningActive = true
            if (!inAmbientMode && !ambientBlackout && !audioBlackout) {
                return BlackoutDecision(handled = false, blackout = false, keepScreenOn = true)
            }
            ambientBlackout = false; audioBlackout = false; clearPending(); inAmbientMode = false; pendingDeferredExit = false
            return BlackoutDecision(handled = true, exitAmbient = true, blackout = false, keepScreenOn = true, cancelAmbientIdle = false, resetAmbientTimer = true)
        }
        val wasWarning = sleepWarningActive
        sleepWarningActive = false
        if (wasWarning && !inAmbientMode && !ambientBlackout && !audioBlackout) {
            return BlackoutDecision(handled = true, blackout = false, keepScreenOn = true, resetAmbientTimer = true)
        }
        return BlackoutDecision(handled = false, blackout = ambientBlackout, keepScreenOn = !ambientBlackout || audioBlackout)
    }

    fun onUserActivity(): BlackoutDecision {
        val wasAmbient = inAmbientMode || ambientBlackout || audioBlackout
        ambientBlackout = false; audioBlackout = false; clearPending(); inAmbientMode = false
        if (wasAmbient) pendingDeferredExit = true
        clearArmed(); sleepWarningActive = false; onUserWakeHook()
        return BlackoutDecision(handled = true, exitAmbient = false, deferExitAmbient = wasAmbient, blackout = false, keepScreenOn = true, resetAmbientTimer = true)
    }

    fun onAmbientModeReported(active: Boolean) {
        if (active && pendingDeferredExit) return
        if (!active) { pendingDeferredExit = false; ambientBlackout = false; audioBlackout = false }
        inAmbientMode = active
    }

    fun shouldSuppressAmbientIdle(dialogShowing: Boolean, bootBannerText: String, sleepWarningActive: Boolean): Boolean =
        dialogShowing || bootBannerText.isNotEmpty() || sleepWarningActive

    private fun isTokenLive(armedAtMs: Long, gen: Long): Boolean =
        armedAtMs != Long.MIN_VALUE && gen == sleepGenProvider() && MonotonicWindow.isFresh(armedAtMs, elapsedClockMs(), pendingTtlMs)

    private fun armPending() { pendingBlackoutAtMs = elapsedClockMs(); pendingBlackoutGen = sleepGenProvider() }
    private fun clearPending() { pendingBlackoutAtMs = Long.MIN_VALUE; pendingBlackoutGen = Long.MIN_VALUE }
    private fun clearArmed() { armedBlackoutAtMs = Long.MIN_VALUE; armedBlackoutGen = Long.MIN_VALUE }

    private fun enterBlackoutDecision(): BlackoutDecision = BlackoutDecision(
        handled = true, dismissDialog = true, enterAmbient = true, forceSyncAmbient = true,
        blackout = true, keepScreenOn = false, cancelAmbientIdle = true
    )

    private fun authorizeBlackoutExtra(hasBlackoutExtra: Boolean): Boolean {
        if (!hasBlackoutExtra) return false
        if (!requireArmedGate) { clearArmed(); return true }
        val live = isTokenLive(armedBlackoutAtMs, armedBlackoutGen)
        clearArmed()
        return live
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

    fun commitLoaded(gen: Long, candidateSeq: Int, wol: WolTarget, layout: AppsLayoutState, queryComplete: Boolean = true): Boolean {
        if (!queryComplete || !gate.isCurrent(gen)) return false
        if (candidateSeq >= 0) lastPkgSeq = candidateSeq
        lastLoadedWol = wol; lastAppliedLayout = layout
        return true
    }

    fun commitLayoutApplied(layout: AppsLayoutState) { lastAppliedLayout = layout }
    fun onLoadFailed(gen: Long) { gate.invalidateIfCurrent(gen) }
    fun isCurrent(gen: Long): Boolean = gate.isCurrent(gen)
    fun canApplyPartialFallback(gen: Long, queryComplete: Boolean, currentAppsEmpty: Boolean, loadedNotEmpty: Boolean): Boolean =
        !queryComplete && currentAppsEmpty && loadedNotEmpty && gate.isCurrent(gen)
}

internal data class SettingsReturnPlan(
    val forceMode: Boolean, val wolChanged: Boolean, val layoutChanged: Boolean, val needsFullAppReload: Boolean,
    val needsLayoutReapplyOnly: Boolean, val rotateWallpaper: Boolean, val syncWebRemote: Boolean,
    val shouldResetTopFocus: Boolean, val forceWeatherRefresh: Boolean = false
)

internal fun planSettingsReturn(
    prev: LauncherState?, next: LauncherState, rotateExtra: Boolean, skipRefreshExtra: Boolean, hasLoadedApps: Boolean
): SettingsReturnPlan {
    val forceMode = prev != null && prev.appearance.homeMode != next.appearance.homeMode
    val wolChanged = prev != null && prev.features.wol != next.features.wol
    val layoutChanged = prev != null && prev.layout != next.layout
    val needsFullAppReload = !hasLoadedApps || !skipRefreshExtra || wolChanged
    return SettingsReturnPlan(
        forceMode = forceMode, wolChanged = wolChanged, layoutChanged = layoutChanged,
        needsFullAppReload = needsFullAppReload, needsLayoutReapplyOnly = !needsFullAppReload && layoutChanged,
        rotateWallpaper = rotateExtra, syncWebRemote = prev == null || prev.features.webRemote != next.features.webRemote,
        shouldResetTopFocus = true, forceWeatherRefresh = prev != null && prev.features.weather != next.features.weather
    )
}

internal data class RemoteEventPlan(
    val nextWallpaper: Boolean = false, val prevWallpaper: Boolean = false, val ambientNow: Boolean = false,
    val audioBlackout: Boolean = false, val wallpaperUploaded: Boolean = false, val syncWallpaper: Boolean = false,
    val forceMode: Boolean = false, val resetAmbientTimer: Boolean = false, val forceWeatherRefresh: Boolean = false,
    val needsFullAppReload: Boolean = false, val needsLayoutReapplyOnly: Boolean = false,
    val resyncAmbientClock: Boolean = false, val pushWidgets: Boolean = false
)

internal fun planRemoteEvent(
    event: RemoteEvent, prev: LauncherState, next: LauncherState, resumed: Boolean, inAmbientMode: Boolean
): RemoteEventPlan {
    if (!resumed) return RemoteEventPlan()
    return when (event) {
        RemoteEvent.NEXT_WALLPAPER -> RemoteEventPlan(nextWallpaper = true)
        RemoteEvent.PREV_WALLPAPER -> RemoteEventPlan(prevWallpaper = true)
        RemoteEvent.AMBIENT_NOW -> RemoteEventPlan(ambientNow = true)
        RemoteEvent.AUDIO_BLACKOUT -> RemoteEventPlan(audioBlackout = true)
        RemoteEvent.STATE_CHANGED, RemoteEvent.WALLPAPER_UPLOADED -> {
            val isUpload = event == RemoteEvent.WALLPAPER_UPLOADED
            val wolChanged = prev.features.wol != next.features.wol
            val layoutChanged = prev.layout != next.layout
            val ambientVisualChanged = prev.appearance.clockStyle != next.appearance.clockStyle ||
                prev.appearance.showClock != next.appearance.showClock || prev.features.night != next.features.night
            RemoteEventPlan(
                wallpaperUploaded = isUpload, syncWallpaper = true,
                forceMode = prev.appearance.homeMode != next.appearance.homeMode,
                resetAmbientTimer = prev.appearance.ambientTimeoutMin != next.appearance.ambientTimeoutMin,
                forceWeatherRefresh = prev.features.weather != next.features.weather,
                needsFullAppReload = wolChanged, needsLayoutReapplyOnly = !wolChanged && layoutChanged,
                resyncAmbientClock = inAmbientMode && ambientVisualChanged, pushWidgets = true
            )
        }
    }
}

/** Защита прогноза погоды от возврата устаревших сетевых ответов и отображения старого города. */
internal class WeatherSyncGuard {
    private val gate = GenerationGate()
    fun onDisabled(): Long = gate.invalidate()
    fun shouldEvictCachedOnSwitch(
        currentSnapshotCity: String?,
        targetCfg: WeatherConfig,
        hasCacheHit: Boolean,
        currentLat: Double = Double.NaN,
        currentLon: Double = Double.NaN
    ): Boolean {
        if (!targetCfg.isConfigured) return true
        if (hasCacheHit || currentSnapshotCity == null) return false
        if (currentSnapshotCity != targetCfg.cityName) return true
        return !currentLat.isNaN() && !currentLon.isNaN() &&
            (Math.abs(currentLat - targetCfg.latitude) > 1e-4 || Math.abs(currentLon - targetCfg.longitude) > 1e-4)
    }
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

internal fun stepPresetInt(values: IntArray, current: Int, delta: Int): Int {
    if (values.isEmpty()) return current
    val step = if (delta < 0) -1 else 1
    val idx = values.indexOf(current)
    if (idx >= 0) return values[Math.floorMod(idx + step, values.size)]
    if (step > 0) {
        for (v in values) if (v > current) return v
        return values[0]
    }
    for (i in values.lastIndex downTo 0) if (values[i] < current) return values[i]
    return values[values.lastIndex]
}

internal fun nextPresetInt(values: IntArray, current: Int): Int = stepPresetInt(values, current, +1)

internal fun stepNightWindow(startHour: Int, endHour: Int, delta: Int): Pair<Int, Int> {
    val idx = NIGHT_WINDOWS.indexOfFirst { it.first == startHour && it.second == endHour }
    val step = if (delta < 0) -1 else 1
    return if (idx >= 0) NIGHT_WINDOWS[Math.floorMod(idx + step, NIGHT_WINDOWS.size)] else NIGHT_WINDOWS[0]
}

internal fun nextNightWindow(startHour: Int, endHour: Int): Pair<Int, Int> = stepNightWindow(startHour, endHour, +1)

internal fun validateCitySearchQuery(raw: String): String? {
    if (WebRemoteProtocol.hasForbiddenTextChar(raw)) return null
    for (i in raw.indices) {
        val c = raw[i]
        if (c.isHighSurrogate() && (i + 1 >= raw.length || !raw[i + 1].isLowSurrogate())) return null
        if (c.isLowSurrogate() && (i == 0 || !raw[i - 1].isHighSurrogate())) return null
        if (c.category == CharCategory.FORMAT || c == '\u180E' || c == '\u034F' || c == '\u2800' || c == '\u3164' || c == '\uFFA0') return null
    }
    val trimmed = raw.trim { it.isWhitespace() || Character.isSpaceChar(it) }
    return if (trimmed.length in 2..64) trimmed else null
}

internal fun classifyWolInput(raw: String, currentMac: String): WolInputAction {
    if (WebRemoteProtocol.hasForbiddenTextChar(raw)) return WolInputAction.Invalid
    val trimmed = raw.trim { it == ' ' }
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

internal fun isValidWebRemotePin(pin: String): Boolean =
    pin.length == 6 && pin.all { it in '0'..'9' }

internal fun mergeEnsuredPin(currentPin: String, ensuredPin: String): String = when {
    isValidWebRemotePin(currentPin) -> currentPin
    isValidWebRemotePin(ensuredPin) -> ensuredPin
    else -> ""
}

internal fun togglePinnedPackage(pinned: List<String>, pkg: String): List<String> =
    AppOrdering.togglePinnedPackage(pinned, pkg)

internal fun hidePackage(hidden: Set<String>, pkg: String): Set<String> =
    if (pkg.isBlank()) hidden else hidden + pkg

internal sealed class BackupImportOutcome<out S> {
    data class Applied<S>(val state: S) : BackupImportOutcome<S>()
    data class Unchanged<S>(val state: S) : BackupImportOutcome<S>()
    object UndoSaveFailed : BackupImportOutcome<Nothing>()
    object InvalidBackup : BackupImportOutcome<Nothing>()
    object UnsupportedFutureSchema : BackupImportOutcome<Nothing>()
}

internal fun <S> executeBackupImportSafe(
    decode: () -> S?,
    isUnchanged: (S) -> Boolean,
    saveUndo: () -> Boolean,
    applyImport: (S) -> S?,
    isUnsupportedFuture: () -> Boolean = { false }
): BackupImportOutcome<S> {
    if (isUnsupportedFuture()) return BackupImportOutcome.UnsupportedFutureSchema
    val decoded = decode() ?: return BackupImportOutcome.InvalidBackup
    if (isUnchanged(decoded)) return BackupImportOutcome.Unchanged(decoded)
    if (!saveUndo()) return BackupImportOutcome.UndoSaveFailed
    val applied = applyImport(decoded) ?: return BackupImportOutcome.InvalidBackup
    return BackupImportOutcome.Applied(applied)
}

internal fun <S> executeBackupImportOrdered(saveUndo: () -> Boolean, applyImport: () -> S?): Pair<Boolean, S?> {
    if (!saveUndo()) return false to null
    val applied = applyImport() ?: return true to null
    return true to applied
}

internal class ConnectivityRecoveryTracker {
    private var onlineDataPending: Boolean = false
    private var wasOffline: Boolean = false
    fun markOnlineDataNeeded() { onlineDataPending = true }
    fun onStatusRead(isOnline: Boolean): Boolean {
        if (!isOnline) { wasOffline = true; return false }
        val shouldRecover = wasOffline || onlineDataPending
        wasOffline = false; onlineDataPending = false
        return shouldRecover
    }
}

internal fun isOnlineDataMissing(state: LauncherState, hasWeatherSnapshot: Boolean, hasDailyWallpaper: Boolean): Boolean =
    (state.features.weather.isConfigured && !hasWeatherSnapshot) ||
    (state.appearance.wallpaperSource == WallpaperSource.ONLINE_DAILY && !hasDailyWallpaper)

internal fun shouldForceHomeModeOnResume(firstResume: Boolean, prevState: LauncherState, nextState: LauncherState, settingsPlan: SettingsReturnPlan?): Boolean =
    settingsPlan?.forceMode == true || (!firstResume && prevState.appearance.homeMode != nextState.appearance.homeMode)

internal fun computeNextWeatherRefreshDelayMs(ttlMs: Long, fetchedElapsedMs: Long, nowElapsedMs: Long, slackMs: Long = 1_500L): Long {
    val safeTtl = ttlMs.coerceAtLeast(1_000L)
    val safeSlack = slackMs.coerceIn(0L, 60_000L)
    if (fetchedElapsedMs <= 0L || nowElapsedMs < fetchedElapsedMs) return safeTtl + safeSlack
    val remaining = safeTtl - (nowElapsedMs - fetchedElapsedMs)
    return (if (remaining > 0L) remaining else safeTtl) + safeSlack
}

internal fun shouldApplyWifiReconnectDiagnostics(diagGate: GenerationGate, submittedDiagGen: Long): Boolean =
    diagGate.isCurrent(submittedDiagGen)

internal class ColdBootLaunchTracker {
    private val gate = GenerationGate()
    @Volatile private var activeToken: Long = 0L
    @Volatile private var settled: Boolean = false
    @Synchronized fun shouldCheck(enabled: Boolean, pkg: String, hasLoadedApps: Boolean, resumed: Boolean): Boolean =
        enabled && pkg.isNotBlank() && hasLoadedApps && resumed && activeToken == 0L && !settled
    @Synchronized fun beginCheck(): Long = gate.next().also { activeToken = it }
    @Synchronized fun isCurrent(token: Long): Boolean = token > 0L && token == activeToken && gate.isCurrent(token) && !settled
    @Synchronized fun markChecking() { beginCheck() }
    @Synchronized fun onCheckAborted() { if (activeToken != 0L) { gate.invalidate(); activeToken = 0L } }
    @Synchronized fun onCheckAborted(token: Long): Boolean {
        if (!isCurrent(token)) return false; gate.invalidateIfCurrent(token); activeToken = 0L; return true
    }
    @Synchronized fun onCheckNotDue() { gate.invalidate(); activeToken = 0L; settled = true }
    @Synchronized fun onCheckNotDue(token: Long): Boolean {
        if (!isCurrent(token)) return false; gate.invalidateIfCurrent(token); activeToken = 0L; settled = true; return true
    }
    @Synchronized fun onCountdownStarted() { gate.invalidate(); activeToken = 0L; settled = true }
    @Synchronized fun onCountdownStarted(token: Long): Boolean {
        if (!isCurrent(token)) return false; gate.invalidateIfCurrent(token); activeToken = 0L; settled = true; return true
    }
    @Synchronized fun onUserCancelled() { gate.invalidate(); activeToken = 0L; settled = true }
    @Synchronized fun canStartCountdown(token: Long, enabled: Boolean, pkg: String, resumed: Boolean, blackoutActive: Boolean): Boolean =
        isCurrent(token) && enabled && pkg.isNotBlank() && resumed && !blackoutActive
}

internal fun shouldPromptMediaPermission(source: WallpaperSource, hasMediaPerm: Boolean, uploadedCount: Int, explicitExternalOptIn: Boolean): Boolean =
    source.requiresMediaPermission() && !hasMediaPerm && uploadedCount <= 0 && explicitExternalOptIn

internal fun settingsLine(name: String, value: String): String = "$name    ·   $value"
internal fun formatWebRemoteUrl(ip: String, port: Int): String = "http://${ip.trim().ifEmpty { "<IP ТВ>" }}:$port"
internal fun formatSleepLabel(sleep: SleepTimerState): String =
    if (sleep.active && sleep.badgeText.isNotEmpty()) "осталось ${sleep.badgeText}" else "Выкл"

internal fun formatSleepLabel(sleep: SleepTimerState, exactAlarmsGranted: Boolean): String = when {
    !sleep.active || sleep.badgeText.isEmpty() -> "Выкл"
    exactAlarmsGranted -> "осталось ${sleep.badgeText}"
    else -> "~${sleep.badgeText} (приблизительно)"
}

internal fun formatNowPlayingAmbientLine(np: NowPlayingState?): String {
    if (np == null) return ""
    val title = np.displayTitle.trim(); val app = np.appLabel.trim()
    return when {
        title.isEmpty() && app.isEmpty() -> ""
        title.isEmpty() -> app
        app.isEmpty() || title.equals(app, ignoreCase = true) -> title
        else -> "$title · $app"
    }
}

internal fun formatCountdownBanner(bootBanner: String, sleep: SleepTimerState): String = when {
    bootBanner.isNotEmpty() -> bootBanner
    sleep.warningActive && sleep.remainingSec > 0 -> "Таймер сна: ${sleep.remainingSec} с  ·  OK: +15 мин  ·  Назад: отмена"
    else -> ""
}

internal fun formatDiagnosticsNetLine(st: SystemStatus): String = when {
    st.ethernetConnected -> "Сеть: Ethernet · IP ${st.ip.ifEmpty { "—" }}"
    st.wifiConnected -> {
        val parts = ArrayList<String>(4)
        parts.add("Wi-Fi: ${st.ssid.ifEmpty { "подключён" }}"); parts.add("IP ${st.ip.ifEmpty { "—" }}")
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

internal fun formatHiddenAppsRowValue(count: Int): String = if (count <= 0) "Нет" else "$count (нажмите, чтобы вернуть)"
internal fun sortByRussianLabel(items: List<Pair<String, String>>): List<Pair<String, String>> =
    items.sortedWith(compareBy<Pair<String, String>> { it.second.lowercase(LOCALE_RU) }.thenBy { it.first })
internal fun newDaemonSingleExecutor(threadName: String): ExecutorService =
    Executors.newSingleThreadExecutor { r -> Thread(r, threadName).apply { isDaemon = true } }

internal fun submitGuarded(exec: ExecutorService, canSubmit: Boolean, onError: (Throwable) -> Unit, task: () -> Unit): Boolean {
    if (!canSubmit) return false
    return try {
        if (exec.isShutdown) return false
        exec.execute { try { task() } catch (t: Throwable) { try { onError(t) } catch (_: Throwable) {} } }
        true
    } catch (t: Throwable) { try { onError(t) } catch (_: Throwable) {}; false }
}
