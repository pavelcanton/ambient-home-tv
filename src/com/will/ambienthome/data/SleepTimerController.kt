package com.will.ambienthome.data

import android.app.*
import android.content.*
import android.media.*
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.system.*
import com.will.ambienthome.model.*
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.*

class SleepTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED) {
            SleepTimerController.onExactAlarmPermissionChanged(context.applicationContext, try { goAsync() } catch (_: Throwable) { null }); return
        }
        if (action != SleepTimerController.ACTION_SLEEP_FIRE) return
        val expectedGen = try {
            val has = intent.hasExtra(SleepTimerController.EXTRA_GENERATION)
            SleepTimerController.parseReceiverGeneration(has, if (has) intent.getLongExtra(SleepTimerController.EXTRA_GENERATION, -1L) else -1L)
        } catch (_: Throwable) { null } ?: return
        SleepTimerController.onAlarmFired(context.applicationContext, try { goAsync() } catch (_: Throwable) { null }, expectedGen)
    }
}

/** Потокобезопасный автомат поколений для SleepTimerController (100% JVM-тестируемый). */
internal class SleepTriggerState {
    private var armed = false; private var fading = false; private var postSleepActive = false; private var deadlineElapsedMs = 0L; private var generation = 0L; private var savedVolume = -1
    private fun nextGeneration(): Long = if (generation <= 0L || generation == Long.MAX_VALUE) 1L else generation + 1L
    @Synchronized internal fun arm(newDeadlineElapsedMs: Long): Pair<Long, Int> {
        val restoreVol = if (savedVolume > 0) savedVolume else -1
        generation = nextGeneration(); fading = false; postSleepActive = false; savedVolume = -1; armed = true; deadlineElapsedMs = newDeadlineElapsedMs; return generation to restoreVol
    }
    @Synchronized internal fun tryBeginSleep(expectedGen: Long? = null, nowElapsedMs: Long? = null, toleranceMs: Long = 2_000L, maxPastGraceMs: Long = SleepTimerController.MAX_PAST_GRACE_MS): Long {
        if (!armed || fading || (expectedGen != null && expectedGen != generation)) return -1L
        if (nowElapsedMs != null) {
            if (SleepTimerPolicy.isTooEarly(nowElapsedMs, deadlineElapsedMs, toleranceMs)) return -1L
            if (SleepTimerPolicy.isExpiredPastGrace(nowElapsedMs, deadlineElapsedMs, maxPastGraceMs)) { armed = false; deadlineElapsedMs = 0L; generation = nextGeneration(); return -1L }
        }
        armed = false; deadlineElapsedMs = 0L; fading = true; postSleepActive = false; generation = nextGeneration(); return generation
    }
    @Synchronized internal fun expireIfPastGrace(nowElapsedMs: Long, maxPastGraceMs: Long = SleepTimerController.MAX_PAST_GRACE_MS): Boolean {
        if (!armed || fading || !SleepTimerPolicy.isExpiredPastGrace(nowElapsedMs, deadlineElapsedMs, maxPastGraceMs)) return false
        armed = false; deadlineElapsedMs = 0L; generation = nextGeneration(); return true
    }
    @Synchronized internal fun recordOriginalVolume(gen: Long, volume: Int) { if (gen == generation && fading) savedVolume = volume }
    @Synchronized internal fun completeFade(gen: Long): Boolean { if (gen != generation || !fading) return false; fading = false; postSleepActive = true; return true }
    @Synchronized internal fun finishPostSleep(gen: Long) { if (gen == generation) postSleepActive = false }
    @Synchronized internal fun isBusy(): Boolean = armed || fading || postSleepActive
    @Synchronized internal fun abortPostSleep(): Pair<Boolean, Int> {
        if (armed || (!fading && !postSleepActive)) return false to -1
        fading = false; postSleepActive = false; val v = if (savedVolume > 0) savedVolume else -1; savedVolume = -1; generation = nextGeneration(); return true to v
    }
    @Synchronized internal fun consumeSavedVolume(gen: Long): Int { if (gen != generation) return -1; val v = if (savedVolume > 0) savedVolume else -1; savedVolume = -1; return v }
    @Synchronized internal fun cancel(): Pair<Long, Int> {
        val restoreVol = if (savedVolume > 0) savedVolume else -1
        generation = nextGeneration(); armed = false; fading = false; postSleepActive = false; deadlineElapsedMs = 0L; savedVolume = -1; return generation to restoreVol
    }
    @Synchronized internal fun currentGeneration(): Long = generation
    @Synchronized internal fun isCurrent(gen: Long, requireFading: Boolean = false): Boolean = gen == generation && (!requireFading || fading)
    @Synchronized internal fun isFading(): Boolean = fading
    @Synchronized internal fun snapshotStatus(): Pair<Boolean, Long?> = if (fading) (true to null) else (false to if (armed) deadlineElapsedMs else null)
    @Synchronized internal fun snapshotDeadline(): Long? = if (armed) deadlineElapsedMs else null
    @Synchronized internal fun snapshotArmed(): Pair<Long, Long>? = if (armed) (deadlineElapsedMs to generation) else null
    @Synchronized internal fun restore(savedDeadlineMs: Long, savedGen: Long): Long {
        if (armed || fading || postSleepActive) return -1L
        val safeSaved = savedGen.coerceIn(1L, Long.MAX_VALUE - 1L); val next = nextGeneration()
        generation = if (safeSaved > next) safeSaved else next; armed = true; postSleepActive = false; deadlineElapsedMs = savedDeadlineMs; return generation
    }
    @Synchronized internal fun earlyDeadline(expectedGen: Long?, nowElapsedMs: Long, toleranceMs: Long = 2_000L): Pair<Long, Long>? =
        if (!armed || fading || (expectedGen != null && expectedGen != generation)) null else if (SleepTimerPolicy.isTooEarly(nowElapsedMs, deadlineElapsedMs, toleranceMs)) (deadlineElapsedMs to generation) else null
}

/** Контроллер «Таймера сна»: предупреждение 15с, отменяемый fade, восстановление аудио ДО HDMI SLEEP, off-main I/O, API 31+ exact alarms. */
object SleepTimerController {
    private const val TAG = "AmbientHome"
    const val ACTION_SLEEP_FIRE = "com.will.ambienthome.ACTION_SLEEP_TIMER_FIRE"
    const val EXTRA_SLEEP_BLACKOUT = "com.will.ambienthome.EXTRA_SLEEP_BLACKOUT"
    internal const val EXTRA_GENERATION = "com.will.ambienthome.EXTRA_SLEEP_GENERATION"
    private const val PREFS_NAME = "ambient_sleep_timer"; private const val KEY_DEADLINE = "deadline_ms"; private const val KEY_BOOT_ID = "boot_id"; private const val KEY_GEN = "gen"
    private const val MAX_TIMER_MS = 240L * 60_000L; internal const val MAX_PAST_GRACE_MS = 5L * 60_000L; internal const val BROADCAST_ANR_GUARD_MS = 8_500L
    private const val BRIDGE_BLACKOUT_WINDOW_MS = MonotonicWindow.BLACKOUT_TTL_MS; private const val WARNING_SEC = 15; private const val FADE_STEPS = 5; private const val FADE_STEP_MS = 900L; private const val RESTORE_DELAY_MS = 800L
    private const val SLEEP_FIFO_NAME = "remote.fifo"
    private val SLEEP_FIFO_CMD = "SLEEP\n".toByteArray(Charsets.UTF_8); private val HOME_FIFO_CMD = "KEY 3\n".toByteArray(Charsets.UTF_8)

    internal enum class RestoreAction { NONE, SCHEDULE_FUTURE, TRIGGER_OVERDUE, EXPIRED }
    private class BlackoutToken(val triggerGen: Long, val armedAtMs: Long)

    private val handler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val sleepIo: ExecutorService by lazy { ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(64)) { r -> Thread(r, "ambient-sleep-io").apply { isDaemon = true } } }
    private val anrGuardIo: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ambient-sleep-anr-guard").apply { isDaemon = true } }
    private val triggerState = SleepTriggerState(); private val stateLock = Any(); private val focusLock = Any()
    private val pendingBlackoutToken = AtomicReference<BlackoutToken?>(null)

    @Volatile internal var elapsedClockMs: () -> Long = { safeElapsedMs() }
    @Volatile internal var hdmiSleepDispatcher: (Context) -> Pair<Boolean, String> = { dispatchFifoToDir(safeFilesDir(it), SLEEP_FIFO_CMD) }
    @Volatile internal var bridgeHomeDispatcher: (Context) -> Pair<Boolean, String> = { dispatchFifoToDir(safeFilesDir(it), HOME_FIFO_CMD) }
    @Volatile internal var sleepPauseDispatcher: (Context) -> Boolean = { MediaSessionBridge.dispatchMediaAction(it, "media_pause") }
    @Volatile internal var ioDispatcher: ((() -> Unit) -> Unit)? = null; @Volatile internal var audioVolGetter: ((Context) -> Int)? = null
    @Volatile internal var audioVolSetter: ((Context, Int) -> Unit)? = null; @Volatile internal var audioFocusAbandoner: ((Context) -> Unit)? = null
    @Volatile internal var audioFocusOpsForTest: Pair<() -> Any, (Any) -> Unit>? = null
    @Volatile internal var postDelayedHook: ((Runnable, Long) -> Boolean)? = null; @Volatile internal var removeCallbackHook: ((Runnable) -> Unit)? = null
    @Volatile internal var postHook: ((Runnable) -> Boolean)? = null; @Volatile internal var alarmSchedulerHook: ((Context, Long, Long) -> Unit)? = null
    @Volatile internal var alarmCancellerHook: ((Context) -> Unit)? = null; @Volatile internal var prefsHook: ((Context) -> SharedPreferences?)? = null
    @Volatile internal var bootIdHook: (() -> String)? = null; @Volatile internal var exactAlarmCheckHook: ((Context) -> Boolean)? = null
    @Volatile internal var restoreDelayMs: Long = RESTORE_DELAY_MS; @Volatile internal var broadcastAnrGuardMs: Long = BROADCAST_ANR_GUARD_MS

    @Volatile private var appCtxRef: Context? = null; @Volatile private var cachedBootId: String = ""
    @Volatile private var bridgeBlackoutGen: Long = -1L; @Volatile private var bridgeBlackoutArmedAtMs: Long = Long.MIN_VALUE
    @Volatile private var stateListener: ((SleepTimerState) -> Unit)? = null; @Volatile private var blackoutListener: (() -> Unit)? = null; @Volatile private var exactPermListener: ((Boolean) -> Unit)? = null
    @Volatile private var fadeAudioManager: AudioManager? = null; @Volatile private var activeFocusRequest: AudioFocusRequest? = null
    @Volatile private var activeTestFocusToken: Pair<Any, (Any) -> Unit>? = null
    private var pendingFadeTask: Runnable? = null; private var pendingRestoreTask: Runnable? = null; private var pendingRearmTask: Runnable? = null
    private var pendingAnrGuardFuture: ScheduledFuture<*>? = null; private var pendingBroadcastFinisher: (() -> Unit)? = null; private var tickRunning = false

    private val tickTask = object : Runnable {
        override fun run() {
            var emit: SleepTimerState? = null; var triggerCtx: Context? = null
            synchronized(stateLock) {
                if (tickRunning || stateListener == null) return
                tickRunning = true
                try {
                    if (dropExpiredLocked(appCtxRef)) { emit = SleepTimerState(); return@synchronized }
                    val dl = triggerState.snapshotDeadline(); if (dl == null) { emit = currentState(); return@synchronized }
                    val remMs = SleepTimerPolicy.saturatingSubPositive(dl, elapsedClockMs())
                    if (remMs <= 0L) { if (appCtxRef != null) triggerCtx = appCtxRef else emit = SleepTimerState(); return@synchronized }
                    val remSec = remainingSeconds(remMs); emit = SleepTimerState(active = true, remainingSec = remSec, warningActive = remSec <= WARNING_SEC)
                    postDelayedMain(this, nextTickDelayMs(remMs))
                } finally { tickRunning = false }
            }
            emit?.let { emitState(it) }; triggerCtx?.let { triggerSleepOnce(it, null, null) }
        }
    }

    internal fun currentElapsedMs(): Long = elapsedClockMs()
    internal fun currentGenerationForPolicy(): Long = triggerState.currentGeneration()
    fun consumePendingBlackout(): Boolean {
        val tok = pendingBlackoutToken.getAndSet(null) ?: return false
        return tok.triggerGen == triggerState.currentGeneration() && MonotonicWindow.isFresh(tok.armedAtMs, elapsedClockMs(), BRIDGE_BLACKOUT_WINDOW_MS)
    }
    internal fun armPendingBlackoutForTest() { pendingBlackoutToken.set(BlackoutToken(triggerState.currentGeneration(), elapsedClockMs())) }
    internal fun remainingSeconds(remMs: Long): Int = SleepTimerPolicy.remainingSeconds(remMs)
    private fun fadingState(): SleepTimerState = SleepTimerState(active = true, remainingSec = 1, warningActive = true)
    private fun clearBlackoutGatesLocked() { pendingBlackoutToken.set(null); bridgeBlackoutGen = -1L; bridgeBlackoutArmedAtMs = Long.MIN_VALUE }

    fun attachListeners(onState: (SleepTimerState) -> Unit, onBlackout: () -> Unit) {
        synchronized(stateLock) { stateListener = onState; blackoutListener = onBlackout }
        runOnMain {
            var deliverBridgeBlackout = false; var needRestoreCtx: Context? = null; val snap: SleepTimerState
            synchronized(stateLock) {
                if (stateListener !== onState) return@runOnMain
                val bGen = bridgeBlackoutGen
                if (bGen > 0L && triggerState.isCurrent(bGen) && MonotonicWindow.isFresh(bridgeBlackoutArmedAtMs, elapsedClockMs(), BRIDGE_BLACKOUT_WINDOW_MS)) {
                    bridgeBlackoutGen = -1L; bridgeBlackoutArmedAtMs = Long.MIN_VALUE; deliverBridgeBlackout = true
                }
                dropExpiredLocked(appCtxRef)
                val (_, dlNow) = triggerState.snapshotStatus()
                if (!triggerState.isBusy()) needRestoreCtx = appCtxRef
                snap = currentState()
                if (dlNow != null) { safeRemoveCallback(tickTask); safePost(tickTask) }
            }
            emitState(snap)
            if (deliverBridgeBlackout) try { onBlackout() } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer bridge blackout failed", t) }
            needRestoreCtx?.let { restoreIfNeeded(it) }
        }
    }
    fun detachListeners() {
        synchronized(stateLock) { stateListener = null; blackoutListener = null; safeRemoveCallback(tickTask) }
    }
    fun setExactAlarmPermissionListener(listener: ((Boolean) -> Unit)?) { exactPermListener = listener }
    internal fun classifyRestoredDeadline(deadlineMs: Long, nowElapsedMs: Long, maxPastGraceMs: Long = MAX_PAST_GRACE_MS): RestoreAction = when {
        nowElapsedMs < deadlineMs -> RestoreAction.SCHEDULE_FUTURE
        SleepTimerPolicy.isExpiredPastGrace(nowElapsedMs, deadlineMs, maxPastGraceMs) -> RestoreAction.EXPIRED
        else -> RestoreAction.TRIGGER_OVERDUE
    }
    fun restoreIfNeeded(ctx: Context) {
        val appCtx = ctx.applicationContext; appCtxRef = appCtx
        runSleepIo {
            val bootId = readBootIdSafe(); val sp = resolvePrefsSafe(appCtx)
            var triggerGen: Long? = null; var scheduleTick = false; var expired = false
            synchronized(stateLock) {
                if (dropExpiredLocked(appCtx)) { expired = true; return@synchronized }
                val (_, dlNow) = triggerState.snapshotStatus()
                if (triggerState.isBusy()) { if (stateListener != null && dlNow != null) scheduleTick = true; return@synchronized }
                val now = elapsedClockMs()
                val (dl, gen) = rehydrateIdleLocked(appCtx, sp, bootId, now) ?: return@synchronized
                when (classifyRestoredDeadline(dl, now)) {
                    RestoreAction.SCHEDULE_FUTURE -> { dispatchScheduleAlarm(appCtx, dl, gen); if (stateListener != null) scheduleTick = true }
                    RestoreAction.TRIGGER_OVERDUE -> triggerGen = gen
                    else -> Unit
                }
            }
            if (expired) emitState(SleepTimerState())
            else if (triggerGen != null) runOnMain { triggerSleepOnce(appCtx, null, triggerGen) }
            else if (scheduleTick) runOnMain { synchronized(stateLock) { if (stateListener != null) { safeRemoveCallback(tickTask); safePost(tickTask) } } }
        }
    }
    fun startTimer(ctx: Context, minutes: Int) = armTimerSync(ctx, minutes)
    fun armFromRemote(ctx: Context, minutes: Int): SleepTimerState { armTimerSync(ctx, minutes); return currentState() }
    internal fun parseReceiverGeneration(hasExtra: Boolean, rawGen: Long): Long? = if (hasExtra && rawGen > 0L) rawGen else null
    internal fun saturatingAdd(a: Long, b: Long): Long = SleepTimerPolicy.saturatingAdd(a, b)
    internal fun computeSnoozeTargetMinutes(active: Boolean, remainingSec: Int, addMinutes: Int): Int = SleepTimerPolicy.computeSnoozeTargetMinutes(active, remainingSec, addMinutes)
    internal fun nextTickDelayMs(remMs: Long): Long = SleepTimerPolicy.nextTickDelayMs(remMs)

    fun snooze(ctx: Context, addMinutes: Int = 15): Int {
        val appCtx = ctx.applicationContext; appCtxRef = appCtx
        return synchronized(stateLock) {
            if (!triggerState.isBusy()) rehydrateLocked(appCtx)
            dropExpiredLocked(appCtx)
            val cur = currentState()
            computeSnoozeTargetMinutes(cur.active, cur.remainingSec, addMinutes).also { armTimerLocked(appCtx, it) }
        }
    }
    private fun armTimerSync(ctx: Context, minutes: Int) {
        val appCtx = ctx.applicationContext; appCtxRef = appCtx
        if (minutes <= 0) { cancel(appCtx); return }
        synchronized(stateLock) { armTimerLocked(appCtx, minutes) }; emitState(currentState())
    }
    private fun armTimerLocked(appCtx: Context, minutes: Int) {
        clearBlackoutGatesLocked()
        val deadline = saturatingAdd(elapsedClockMs(), minutes.coerceIn(1, 240) * 60_000L)
        val (gen, restoreVol) = triggerState.arm(deadline)
        val submitted = runSleepIo { val bid = readBootIdSafe(); synchronized(stateLock) { if (triggerState.isCurrent(gen)) persistDeadline(resolvePrefsSafe(appCtx), deadline, bid, gen) } }
        if (!submitted) {
            val fastBid = bootIdHook?.let { try { it() } catch (_: Throwable) { "" } } ?: cachedBootId
            if (fastBid.isNotBlank()) persistDeadline(resolvePrefsSafe(appCtx), deadline, fastBid, gen) else clearPersisted(resolvePrefsSafe(appCtx))
        }
        clearPendingRunnables(); restoreVolumeAndAbandonFocus(appCtx, restoreVol); finishPendingBroadcast()
        dispatchScheduleAlarm(appCtx, deadline, gen); safeRemoveCallback(tickTask)
        if (stateListener != null) safePost(tickTask)
    }
    @JvmOverloads fun onUserWake(ctx: Context? = null): Boolean {
        val woke = synchronized(stateLock) {
            val (aborted, restoreVol) = triggerState.abortPostSleep(); if (!aborted) return@synchronized false
            clearBlackoutGatesLocked(); clearPendingRunnables()
            val targetCtx = ctx?.applicationContext ?: appCtxRef
            if (targetCtx != null) restoreVolumeAndAbandonFocus(targetCtx, restoreVol) else {
                val am = fadeAudioManager; fadeAudioManager = null
                if (am != null && restoreVol > 0) try { am.setStreamVolume(AudioManager.STREAM_MUSIC, restoreVol, 0) } catch (_: Throwable) {}
                abandonFocus(am)
            }
            finishPendingBroadcast(); true
        }
        if (woke) emitState(currentState()); return woke
    }
    fun cancel(ctx: Context) {
        val appCtx = ctx.applicationContext
        synchronized(stateLock) {
            clearBlackoutGatesLocked(); val (_, restoreVol) = triggerState.cancel()
            clearPersisted(resolvePrefsSafe(appCtx)); safeRemoveCallback(tickTask); clearPendingRunnables()
            restoreVolumeAndAbandonFocus(appCtx, restoreVol); finishPendingBroadcast(); dispatchCancelAlarm(appCtx)
        }
        emitState(currentState())
    }
    fun currentState(): SleepTimerState {
        val (isFading, dl) = triggerState.snapshotStatus(); if (isFading) return fadingState(); if (dl == null) return SleepTimerState()
        val remMs = SleepTimerPolicy.saturatingSubPositive(dl, elapsedClockMs()); if (remMs <= 0L) return SleepTimerState()
        val remSec = remainingSeconds(remMs); return SleepTimerState(active = true, remainingSec = remSec, warningActive = remSec <= WARNING_SEC)
    }

    private fun once(fn: (() -> Unit)?): (() -> Unit)? = fn?.let { f -> val d = AtomicBoolean(false); { if (d.compareAndSet(false, true)) try { f() } catch (_: Throwable) {} } }
    private fun wrapPendingResult(pending: BroadcastReceiver.PendingResult?): (() -> Unit)? = pending?.let { once { it.finish() } }
    internal fun onAlarmFired(appCtx: Context, pending: BroadcastReceiver.PendingResult? = null, expectedGen: Long? = null) = dispatchAlarmWithFinisher(appCtx, wrapPendingResult(pending), expectedGen)
    internal fun onAlarmFiredWithFinisher(appCtx: Context, finishOnce: (() -> Unit)?, expectedGen: Long? = null) = dispatchAlarmWithFinisher(appCtx, finishOnce, expectedGen)
    private fun dispatchAlarmWithFinisher(appCtx: Context, finishOnce: (() -> Unit)?, expectedGen: Long?) {
        appCtxRef = appCtx; val safeFinisher = once(finishOnce)
        val preGuard = safeFinisher?.let { f -> try { anrGuardIo.schedule({ f() }, broadcastAnrGuardMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS) } catch (_: Throwable) { null } }
        val guardedFin: (() -> Unit)? = safeFinisher?.let { f -> { preGuard?.cancel(false); f() } }
        val task = {
            var adopted = false
            try { adopted = triggerSleepOnce(appCtx, guardedFin, expectedGen) } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer onAlarmFired failed", t) } finally { if (!adopted) guardedFin?.invoke() }
        }
        try { runOnMain(task) } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer alarm dispatch failed", t); guardedFin?.invoke() }
    }
    private fun dropExpiredLocked(appCtx: Context?): Boolean {
        if (!triggerState.expireIfPastGrace(elapsedClockMs(), MAX_PAST_GRACE_MS)) return false
        if (appCtx != null) { clearPersisted(resolvePrefsSafe(appCtx)); dispatchCancelAlarm(appCtx) }
        safeRemoveCallback(tickTask); return true
    }
    private fun triggerSleepOnce(appCtx: Context, finisher: (() -> Unit)?, expectedGen: Long?): Boolean {
        var expired = false; var startedGen = -1L; var am: AudioManager? = null; var origVol = 0; val safeFin = once(finisher)
        synchronized(stateLock) {
            if (!triggerState.isBusy()) rehydrateLocked(appCtx)
            if (dropExpiredLocked(appCtx)) { expired = true; return@synchronized }
            val now = elapsedClockMs()
            val gen = triggerState.tryBeginSleep(expectedGen = expectedGen, nowElapsedMs = now, maxPastGraceMs = MAX_PAST_GRACE_MS)
            if (gen < 0L) { triggerState.earlyDeadline(expectedGen, now)?.let { rearmEarlyAlarmLocked(appCtx, it.first, it.second, now) }; return@synchronized }
            adoptPendingBroadcastLocked(safeFin)
            try {
                clearPersisted(resolvePrefsRaw(appCtx)); dispatchCancelAlarm(appCtx); safeRemoveCallback(tickTask); clearPendingRunnables(keepAnrGuard = true)
                am = if (audioVolGetter != null) null else appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                origVol = try { audioVolGetter?.invoke(appCtx) ?: am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0 } catch (_: Throwable) { 0 }
                fadeAudioManager = am; triggerState.recordOriginalVolume(gen, origVol); startedGen = gen
            } catch (t: Throwable) {
                safeLogWarn(TAG, "SleepTimer triggerSleepOnce failed", t)
                val (_, restoreVol) = triggerState.cancel(); clearPendingRunnables(); restoreVolumeAndAbandonFocus(appCtx, restoreVol)
                finishPendingBroadcastIf(safeFin); expired = true; startedGen = 0L
            }
        }
        if (startedGen > 0L) { emitState(fadingState(), live = false); fadeStep(appCtx, am, origVol, step = 1, gen = startedGen, finisher = safeFin); return true }
        if (expired) emitState(SleepTimerState())
        return startedGen == 0L
    }
    private fun rearmEarlyAlarmLocked(appCtx: Context, deadlineMs: Long, armGen: Long, nowMs: Long) {
        dispatchScheduleAlarm(appCtx, deadlineMs, armGen); val rem = deadlineMs - nowMs
        if (rem in 1L..60_000L) {
            pendingRearmTask?.let { safeRemoveCallback(it) }
            val task = Runnable { synchronized(stateLock) { pendingRearmTask = null }; triggerSleepOnce(appCtx, null, armGen) }
            pendingRearmTask = task; postDelayedMain(task, rem + 50L)
        }
    }
    private fun fadeStep(appCtx: Context, am: AudioManager?, origVol: Int, step: Int, gen: Long, finisher: (() -> Unit)?) {
        var nextTask: Runnable? = null
        val runFinish = synchronized(stateLock) {
            if (!triggerState.isCurrent(gen, requireFading = true)) return
            val volSetter = audioVolSetter
            if ((am != null || volSetter != null) && origVol > 0 && step <= FADE_STEPS) {
                val targetVol = ((origVol * (FADE_STEPS - step)) / FADE_STEPS).coerceAtLeast(0)
                try { if (volSetter != null) volSetter(appCtx, targetVol) else am?.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0) } catch (_: Throwable) {}
                if (step < FADE_STEPS) { nextTask = Runnable { fadeStep(appCtx, am, origVol, step + 1, gen, finisher) }; pendingFadeTask = nextTask; false } else { pendingFadeTask = null; true }
            } else { pendingFadeTask = null; true }
        }
        val nt = nextTask
        if (nt != null) { if (postDelayedMain(nt, FADE_STEP_MS)) return; synchronized(stateLock) { if (pendingFadeTask === nt) pendingFadeTask = null; if (!triggerState.isCurrent(gen, requireFading = true)) return } }
        if (runFinish || nt != null) finishSleepLocked(appCtx, am, origVol, gen, finisher)
    }
    private fun finishSleepLocked(appCtx: Context, am: AudioManager?, origVol: Int, gen: Long, finisher: (() -> Unit)?) {
        val listener = synchronized(stateLock) { if (!triggerState.completeFade(gen)) { finishPendingBroadcastIf(finisher); return }; blackoutListener }
        try {
            emitState(SleepTimerState()); pausePlaybackAndStealFocus(appCtx, am, gen)
            if (triggerState.isCurrent(gen)) {
                if (listener != null) try { listener.invoke() } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer blackoutListener failed", t); launchBlackoutHome(appCtx, gen) }
                else launchBlackoutHome(appCtx, gen)
            }
            synchronized(stateLock) {
                if (!triggerState.isCurrent(gen)) { abandonFocus(am ?: fadeAudioManager); if (!triggerState.isFading()) fadeAudioManager = null; finishPendingBroadcastIf(finisher) }
                else schedulePostSleepCleanupLocked(appCtx, am, origVol, gen, finisher)
            }
        } catch (t: Throwable) {
            safeLogWarn(TAG, "SleepTimer finishSleep failed", t)
            synchronized(stateLock) {
                if (triggerState.isCurrent(gen)) {
                    val saved = triggerState.consumeSavedVolume(gen); triggerState.finishPostSleep(gen)
                    clearPendingRunnables(keepAnrGuard = true); applyAudioRestore(appCtx, am ?: fadeAudioManager, if (saved > 0) saved else origVol); fadeAudioManager = null
                } else { abandonFocus(am ?: fadeAudioManager); if (!triggerState.isFading()) fadeAudioManager = null }
                finishPendingBroadcastIf(finisher)
            }
        }
    }
    private fun dispatchHdmiSleepThenFinishLocked(appCtx: Context, gen: Long, finisher: (() -> Unit)?) {
        if (!dispatchHdmiSleepAsync(appCtx, gen) { synchronized(stateLock) { finishPendingBroadcastIf(finisher) } }) finishPendingBroadcastIf(finisher)
    }
    private fun dispatchHdmiSleepAsync(appCtx: Context, gen: Long, onDone: () -> Unit = {}): Boolean {
        val worker = Runnable {
            try {
                if (triggerState.isCurrent(gen) && (try { LauncherStore(appCtx).readState().features.sleepHdmiOff } catch (_: Throwable) { true }) && triggerState.isCurrent(gen)) {
                    val (ok, err) = hdmiSleepDispatcher(appCtx); safeLogInfo(TAG, "SleepTimer HDMI-off via bridge: ok=$ok err=$err")
                }
            } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer HDMI-off worker failed", t) }
            finally { triggerState.finishPostSleep(gen); try { onDone() } catch (_: Throwable) {} }
        }
        val submitted = runSleepIo { worker.run() }
        if (!submitted) triggerState.finishPostSleep(gen)
        return submitted
    }

    internal fun dispatchHdmiSleepToDir(filesDir: File?, precheckFifo: (File) -> String? = { SleepTimerPolicy.precheckSleepFifo(it) }, writeFifo: (String, ByteArray) -> Pair<Boolean, String> = { p, b -> writeSleepFifoAndroid(p, b) }): Pair<Boolean, String> =
        dispatchFifoToDir(filesDir, SLEEP_FIFO_CMD, precheckFifo, writeFifo)
    private fun dispatchFifoToDir(filesDir: File?, cmd: ByteArray, precheckFifo: (File) -> String? = { SleepTimerPolicy.precheckSleepFifo(it) }, writeFifo: (String, ByteArray) -> Pair<Boolean, String> = { p, b -> writeSleepFifoAndroid(p, b) }): Pair<Boolean, String> = try {
        val fifo = SleepTimerPolicy.resolveSafeSleepFifo(filesDir, SLEEP_FIFO_NAME) ?: return false to "bridge_fifo_missing"
        precheckFifo(fifo)?.let { return false to it }
        writeFifo(fifo.absolutePath, cmd)
    } catch (_: SecurityException) { false to "bridge_permission_denied" }
    catch (_: java.nio.file.AccessDeniedException) { false to "bridge_permission_denied" }
    catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer FIFO dispatch failed", t); false to "bridge_io_error" }
    private fun safeFilesDir(ctx: Context): File? = try { ctx.filesDir } catch (_: Throwable) { null }
    private fun writeSleepFifoAndroid(path: String, bytes: ByteArray): Pair<Boolean, String> = try {
        if (!OsConstants.S_ISFIFO(Os.lstat(path).st_mode)) false to "bridge_not_fifo" else {
            val fd = retryFifoEintr { Os.open(path, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW, 0) }
            try {
                if (!OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)) false to "bridge_not_fifo"
                else if (retryFifoEintr { Os.write(fd, bytes, 0, bytes.size) } == bytes.size) true to "" else false to "bridge_short_write"
            } finally { try { Os.close(fd) } catch (_: Throwable) {} }
        }
    } catch (e: ErrnoException) {
        false to when (e.errno) {
            OsConstants.ENXIO, OsConstants.EPIPE -> "bridge_not_running"; OsConstants.EAGAIN -> "bridge_busy"; OsConstants.EACCES -> "bridge_permission_denied"
            OsConstants.ELOOP -> "bridge_not_fifo"; OsConstants.ENOENT -> "bridge_fifo_missing"; else -> "bridge_errno_${e.errno}"
        }
    } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer FIFO write failed", t); false to "bridge_io_error" }
    private inline fun <T> retryFifoEintr(block: () -> T): T {
        var last: ErrnoException? = null
        repeat(3) { try { return block() } catch (e: ErrnoException) { if (e.errno != OsConstants.EINTR) throw e; last = e } }
        throw last!!
    }

    private fun schedulePostSleepCleanupLocked(appCtx: Context, am: AudioManager?, origVol: Int, gen: Long, finisher: (() -> Unit)?) {
        if (am == null && audioVolSetter == null && audioFocusAbandoner == null && activeFocusRequest == null && activeTestFocusToken == null) {
            triggerState.consumeSavedVolume(gen); fadeAudioManager = null; dispatchHdmiSleepThenFinishLocked(appCtx, gen, finisher); return
        }
        var self: Runnable? = null
        val cleanupTask = Runnable {
            synchronized(stateLock) {
                if (pendingRestoreTask === self) pendingRestoreTask = null
                if (!triggerState.isCurrent(gen)) { finishPendingBroadcastIf(finisher); return@synchronized }
                restoreAfterSleepLocked(appCtx, am, origVol, gen, finisher)
            }
        }
        self = cleanupTask; pendingRestoreTask = cleanupTask
        if (!postDelayedMain(cleanupTask, restoreDelayMs)) { pendingRestoreTask = null; restoreAfterSleepLocked(appCtx, am, origVol, gen, finisher) }
    }
    private fun restoreAfterSleepLocked(appCtx: Context, am: AudioManager?, origVol: Int, gen: Long, finisher: (() -> Unit)?) {
        applyAudioRestore(appCtx, am, triggerState.consumeSavedVolume(gen).let { if (it > 0) it else origVol })
        fadeAudioManager = null; dispatchHdmiSleepThenFinishLocked(appCtx, gen, finisher)
    }
    private fun applyAudioRestore(appCtx: Context, am: AudioManager?, vol: Int) {
        val volSetter = audioVolSetter
        if (vol > 0) try { if (volSetter != null) volSetter(appCtx, vol) else am?.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0) } catch (_: Throwable) {}
        audioFocusAbandoner?.let { try { it(appCtx) } catch (_: Throwable) {} }
        abandonFocus(am)
    }
    internal fun evaluateBlackoutBalFallback(balEligible: Boolean, dispatchHomeKey: () -> Boolean, startActivity: () -> Boolean): String =
        when { balEligible && startActivity() -> "started"; dispatchHomeKey() -> "bridge_home"; else -> "bal_blocked" }
    internal fun launchBlackoutHomeWith(appCtx: Context, gen: Long, balEligible: Boolean, startActivity: () -> Boolean, dispatchHomeKeyAsync: ((Boolean) -> Unit) -> Unit): String {
        if (gen <= 0L || !triggerState.isCurrent(gen)) return "stale"
        if (balEligible) {
            val tok = BlackoutToken(gen, elapsedClockMs()); pendingBlackoutToken.set(tok)
            if (!triggerState.isCurrent(gen)) { pendingBlackoutToken.compareAndSet(tok, null); return "stale" }
            val started = try { startActivity() } catch (t: Throwable) { pendingBlackoutToken.compareAndSet(tok, null); throw t }
            if (started) { if (!triggerState.isCurrent(gen)) { pendingBlackoutToken.compareAndSet(tok, null); return "stale" }; return "started" }
            pendingBlackoutToken.compareAndSet(tok, null)
        }
        synchronized(stateLock) {
            if (!triggerState.isCurrent(gen)) return "stale"
            pendingBlackoutToken.set(null); bridgeBlackoutGen = gen; bridgeBlackoutArmedAtMs = elapsedClockMs()
        }
        dispatchHomeKeyAsync { ok ->
            if (!ok) {
                synchronized(stateLock) { if (bridgeBlackoutGen == gen) { bridgeBlackoutGen = -1L; bridgeBlackoutArmedAtMs = Long.MIN_VALUE } }
                safeLogWarn(TAG, "SleepTimer blackout blocked by BAL (not default HOME)", null)
            }
        }
        return "bridge_home_async"
    }
    private fun isBalEligible(appCtx: Context): Boolean = try {
        appCtx.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName == appCtx.packageName || Settings.canDrawOverlays(appCtx)
    } catch (_: Throwable) { false }
    internal fun buildBlackoutHomeIntent(packageName: String): Intent = Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_HOME); setPackage(packageName); putExtra(EXTRA_SLEEP_BLACKOUT, true); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
    private fun launchBlackoutHome(appCtx: Context, gen: Long) {
        if (!triggerState.isCurrent(gen)) return
        val bal = isBalEligible(appCtx); if (!triggerState.isCurrent(gen)) return
        launchBlackoutHomeWith(appCtx, gen, bal,
            startActivity = { try { appCtx.startActivity(buildBlackoutHomeIntent(appCtx.packageName)); true } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer launchBlackoutHome failed", t); false } },
            dispatchHomeKeyAsync = { onResult -> if (!runSleepIo { onResult(if (triggerState.isCurrent(gen)) try { bridgeHomeDispatcher(appCtx).first } catch (_: Throwable) { false } else false) }) onResult(false) })
    }
    private fun pausePlaybackAndStealFocus(appCtx: Context, am: AudioManager?, gen: Long) {
        if (!triggerState.isCurrent(gen)) return
        val testOps = audioFocusOpsForTest
        if (testOps != null) {
            abandonFocus(am); if (!triggerState.isCurrent(gen)) return
            try {
                val tok = testOps.first()
                val keep = synchronized(focusLock) { if (triggerState.isCurrent(gen)) { activeTestFocusToken?.let { p -> try { p.second(p.first) } catch (_: Throwable) {} }; activeTestFocusToken = tok to testOps.second; true } else false }
                if (!keep) try { testOps.second(tok) } catch (_: Throwable) {} else if (!triggerState.isCurrent(gen)) abandonFocus(am)
            } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer testFocusOps failed", t) }
        } else if (am != null) try {
            abandonFocus(am); if (!triggerState.isCurrent(gen)) return
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()).setOnAudioFocusChangeListener { }.build()
            am.requestAudioFocus(req)
            val keep = synchronized(focusLock) { if (triggerState.isCurrent(gen)) { val p = activeFocusRequest; activeFocusRequest = req; if (p != null && p !== req) try { am.abandonAudioFocusRequest(p) } catch (_: Throwable) {}; true } else false }
            if (!keep) try { am.abandonAudioFocusRequest(req) } catch (_: Throwable) {} else if (!triggerState.isCurrent(gen)) abandonFocus(am)
        } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer requestAudioFocus failed", t) }
        if (triggerState.isCurrent(gen)) try { sleepPauseDispatcher(appCtx) } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer pausePlayback failed", t) }
    }
    private fun restoreVolumeAndAbandonFocus(appCtx: Context, restoreVol: Int) {
        val am = fadeAudioManager ?: (if (audioVolSetter != null) null else try { appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Throwable) { null })
        fadeAudioManager = null; applyAudioRestore(appCtx, am, restoreVol)
    }
    private fun abandonFocus(am: AudioManager?) {
        var req: AudioFocusRequest? = null; var testTok: Pair<Any, (Any) -> Unit>? = null
        synchronized(focusLock) { req = activeFocusRequest; activeFocusRequest = null; testTok = activeTestFocusToken; activeTestFocusToken = null }
        testTok?.let { try { it.second(it.first) } catch (_: Throwable) {} }
        if (req != null && am != null) try { am.abandonAudioFocusRequest(req!!) } catch (_: Throwable) {}
    }
    private fun clearPendingRunnables(keepAnrGuard: Boolean = false) {
        pendingFadeTask?.let { safeRemoveCallback(it) }; pendingFadeTask = null; pendingRestoreTask?.let { safeRemoveCallback(it) }; pendingRestoreTask = null
        pendingRearmTask?.let { safeRemoveCallback(it) }; pendingRearmTask = null; if (!keepAnrGuard) { pendingAnrGuardFuture?.cancel(false); pendingAnrGuardFuture = null }
    }
    private fun adoptPendingBroadcastLocked(finisher: (() -> Unit)?) {
        finishPendingBroadcast(); if (finisher == null) return; pendingBroadcastFinisher = finisher
        pendingAnrGuardFuture = try { anrGuardIo.schedule({ try { finisher() } catch (_: Throwable) {} }, broadcastAnrGuardMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS) } catch (_: Throwable) { null }
    }
    private fun finishPendingBroadcastIf(expected: (() -> Unit)?) { if (expected != null && pendingBroadcastFinisher === expected) finishPendingBroadcast() }
    private fun finishPendingBroadcast() { pendingAnrGuardFuture?.cancel(false); pendingAnrGuardFuture = null; val f = pendingBroadcastFinisher ?: return; pendingBroadcastFinisher = null; try { f() } catch (_: Throwable) {} }

    internal fun shouldUseExactAlarm(sdkInt: Int, canScheduleExact: () -> Boolean): Boolean = sdkInt < 31 || try { canScheduleExact() } catch (_: Throwable) { false }
    internal fun supportsExactAlarmSettings(sdkInt: Int): Boolean = sdkInt >= 31
    fun canScheduleExactAlarms(ctx: Context): Boolean = exactAlarmCheckHook?.let { try { it(ctx) } catch (_: Throwable) { false } } ?: try {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return Build.VERSION.SDK_INT < 31
        shouldUseExactAlarm(Build.VERSION.SDK_INT) { am.canScheduleExactAlarms() }
    } catch (_: Throwable) { Build.VERSION.SDK_INT < 31 }
    internal fun buildExactAlarmSettingsAction(packageName: String): Pair<String, String> = Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM to "package:$packageName"
    fun buildExactAlarmSettingsIntent(packageName: String): Intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    fun openExactAlarmSettings(ctx: Context): Boolean = if (!supportsExactAlarmSettings(Build.VERSION.SDK_INT)) false else try { ctx.startActivity(buildExactAlarmSettingsIntent(ctx.packageName)); true } catch (t: Throwable) { safeLogWarn(TAG, "openExactAlarmSettings failed", t); false }
    fun exactAlarmDisclosure(exactGranted: Boolean): String = if (exactGranted) "" else "Точность таймера сна ограничена системой (в режиме сна возможна задержка). Выдайте разрешение «Точные будильники» в настройках."
    fun exactAlarmDisclosure(ctx: Context): String = exactAlarmDisclosure(canScheduleExactAlarms(ctx))
    internal fun handleExactAlarmPermissionChanged(exactGranted: Boolean, activeArmed: Pair<Long, Long>?, nowElapsedMs: Long, scheduleFn: (Long, Long) -> Unit, onOverdue: (Long) -> Unit = {}, onExpired: () -> Unit = {}): Boolean {
        val (dl, gen) = activeArmed ?: return false
        return when (classifyRestoredDeadline(dl, nowElapsedMs)) {
            RestoreAction.EXPIRED -> { onExpired(); false }; RestoreAction.TRIGGER_OVERDUE -> { onOverdue(gen); false }; RestoreAction.SCHEDULE_FUTURE -> { scheduleFn(dl, gen); true }; RestoreAction.NONE -> false
        }
    }
    @JvmOverloads fun onExactAlarmPermissionChanged(ctx: Context, pending: BroadcastReceiver.PendingResult? = null) = onExactAlarmPermissionChangedWithFinisher(ctx, wrapPendingResult(pending))
    internal fun onExactAlarmPermissionChangedWithFinisher(ctx: Context, finishOnce: (() -> Unit)?) {
        val appCtx = ctx.applicationContext; appCtxRef = appCtx; val safeFin = once(finishOnce)
        val guard = safeFin?.let { f -> try { anrGuardIo.schedule({ f() }, broadcastAnrGuardMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS) } catch (_: Throwable) { null } }
        val complete: (() -> Unit)? = safeFin?.let { f -> { guard?.cancel(false); f() } }
        val submitted = runSleepIo {
            var handedOff = false
            try {
                val bootId = readBootIdSafe(); val sp = resolvePrefsSafe(appCtx); val exact = canScheduleExactAlarms(appCtx); var dueGen: Long? = null; var expired = false; var scheduleTick = false
                synchronized(stateLock) {
                    if (!triggerState.isBusy()) rehydrateIdleLocked(appCtx, sp, bootId, elapsedClockMs())
                    if (handleExactAlarmPermissionChanged(exact, triggerState.snapshotArmed(), elapsedClockMs(), { dl, g -> dispatchScheduleAlarm(appCtx, dl, g) }, { g -> dueGen = g }, { if (dropExpiredLocked(appCtx)) expired = true }) && stateListener != null) scheduleTick = true
                }
                if (expired) emitState(SleepTimerState()) else if (scheduleTick) runOnMain { synchronized(stateLock) { if (stateListener != null) { safeRemoveCallback(tickTask); safePost(tickTask) } } }
                exactPermListener?.let { pl -> runOnMain { try { pl(exact) } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer exactPermListener failed", t) } } }
                dueGen?.let { g -> handedOff = true; dispatchAlarmWithFinisher(appCtx, complete, g) }
            } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer onExactAlarmPermissionChanged failed", t) } finally { if (!handedOff) complete?.invoke() }
        }
        if (!submitted) complete?.invoke()
    }
    private fun dispatchScheduleAlarm(appCtx: Context, triggerAtElapsedMs: Long, gen: Long) { alarmSchedulerHook?.let { try { it(appCtx, triggerAtElapsedMs, gen) } catch (t: Throwable) { safeLogWarn(TAG, "alarmSchedulerHook failed", t) }; return }; scheduleAlarm(appCtx, triggerAtElapsedMs, gen) }
    private fun dispatchCancelAlarm(appCtx: Context) { alarmCancellerHook?.let { try { it(appCtx) } catch (t: Throwable) { safeLogWarn(TAG, "alarmCancellerHook failed", t) }; return }; cancelAlarm(appCtx) }
    private fun scheduleAlarm(appCtx: Context, triggerAtElapsedMs: Long, gen: Long) {
        try {
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return; val pi = alarmPendingIntent(appCtx, gen)
            try {
                if (shouldUseExactAlarm(Build.VERSION.SDK_INT) { am.canScheduleExactAlarms() }) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi)
                else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi)
            } catch (_: SecurityException) { try { am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi) } catch (t: Throwable) { safeLogWarn(TAG, "AlarmManager schedule failed", t) } }
        } catch (t: Throwable) { safeLogWarn(TAG, "AlarmManager schedule failed", t) }
    }
    private fun cancelAlarm(appCtx: Context) {
        try {
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = PendingIntent.getBroadcast(appCtx, 3001, Intent(appCtx, SleepTimerReceiver::class.java).apply { action = ACTION_SLEEP_FIRE }, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) ?: return
            try { am.cancel(pi) } catch (_: Throwable) {}; try { pi.cancel() } catch (_: Throwable) {}
        } catch (t: Throwable) { safeLogWarn(TAG, "AlarmManager cancel failed", t) }
    }
    private fun alarmPendingIntent(appCtx: Context, gen: Long? = null): PendingIntent =
        PendingIntent.getBroadcast(appCtx, 3001, Intent(appCtx, SleepTimerReceiver::class.java).apply { action = ACTION_SLEEP_FIRE; if (gen != null) putExtra(EXTRA_GENERATION, gen) }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    internal fun rehydrateFromPrefs(sp: SharedPreferences?, bootId: String, nowElapsedMs: Long, alreadyArmed: Boolean): Pair<Long, Long>? =
        if (alreadyArmed || bootId.isBlank()) null else readPersistedDeadline(sp, bootId, nowElapsedMs).also { if (it == null) clearPersisted(sp) }
    private fun hasPersistedEntry(sp: SharedPreferences?): Boolean = sp != null && try { sp.contains(KEY_DEADLINE) || sp.contains(KEY_BOOT_ID) || sp.contains(KEY_GEN) } catch (_: Throwable) { false }
    private fun rehydrateIdleLocked(appCtx: Context?, sp: SharedPreferences?, bootId: String, nowElapsedMs: Long): Pair<Long, Long>? {
        val hadPersisted = bootId.isNotBlank() && hasPersistedEntry(sp)
        val restored = rehydrateFromPrefs(sp, bootId, nowElapsedMs, alreadyArmed = false)
        if (restored == null) { if (hadPersisted && appCtx != null) dispatchCancelAlarm(appCtx); return null }
        val gen = triggerState.restore(restored.first, restored.second); return if (gen > 0L) (restored.first to gen) else null
    }
    private fun rehydrateLocked(appCtx: Context): Boolean = rehydrateIdleLocked(appCtx, resolvePrefsSafe(appCtx), readBootIdSafe(), elapsedClockMs()) != null
    private fun readBootIdSafe(): String = bootIdHook?.let { try { it() } catch (_: Throwable) { "" } }
        ?: cachedBootId.ifEmpty { try { SystemStatusHelper.readBootId().also { if (it.isNotEmpty()) cachedBootId = it } } catch (_: Throwable) { "" } }
    private fun resolvePrefsRaw(appCtx: Context): SharedPreferences? = prefsHook?.invoke(appCtx) ?: sleepPrefs(appCtx)
    private fun resolvePrefsSafe(appCtx: Context): SharedPreferences? = try { resolvePrefsRaw(appCtx) } catch (_: Throwable) { null }
    private fun sleepPrefs(appCtx: Context): SharedPreferences? = try { appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) } catch (_: Throwable) { null }
    internal fun persistDeadline(sp: SharedPreferences?, deadlineElapsedMs: Long, bootId: String, gen: Long) { if (sp != null && bootId.isNotBlank()) try { sp.edit().putLong(KEY_DEADLINE, deadlineElapsedMs).putString(KEY_BOOT_ID, bootId).putLong(KEY_GEN, gen).apply() } catch (_: Throwable) {} }
    internal fun clearPersisted(sp: SharedPreferences?) { if (sp != null) try { sp.edit().remove(KEY_DEADLINE).remove(KEY_BOOT_ID).remove(KEY_GEN).apply() } catch (_: Throwable) {} }
    internal fun readPersistedDeadline(sp: SharedPreferences?, currentBootId: String, nowElapsedMs: Long): Pair<Long, Long>? {
        if (sp == null || currentBootId.isBlank() || (try { sp.getString(KEY_BOOT_ID, "").orEmpty() } catch (_: Throwable) { "" }) != currentBootId) return null
        val dl = try { sp.getLong(KEY_DEADLINE, 0L) } catch (_: Throwable) { 0L }; val gen = try { sp.getLong(KEY_GEN, 1L) } catch (_: Throwable) { 1L }
        return if (dl <= 0L || dl < saturatingAdd(nowElapsedMs, -MAX_PAST_GRACE_MS) || dl > saturatingAdd(nowElapsedMs, MAX_TIMER_MS + 60_000L)) null else (dl to gen.coerceIn(1L, Long.MAX_VALUE - 1L))
    }
    private fun runSleepIo(task: () -> Unit): Boolean {
        ioDispatcher?.let { return try { it(task); true } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer IO failed", t); false } }
        return try { sleepIo.execute { try { task() } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer IO failed", t) } }; true } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer IO submit failed", t); false }
    }
    private fun safeRemoveCallback(r: Runnable) { removeCallbackHook?.let { it(r); return }; try { handler.removeCallbacks(r) } catch (_: Throwable) {} }
    private fun safePost(r: Runnable) { postHook?.let { it(r); return }; try { handler.post(r) } catch (_: Throwable) {} }
    private fun postDelayedMain(r: Runnable, delayMs: Long): Boolean = postDelayedHook?.invoke(r, delayMs) ?: try { handler.postDelayed(r, delayMs) } catch (_: Throwable) { false }
    private fun runOnMain(action: () -> Unit) {
        postHook?.let { if (!it(Runnable { action() })) action(); return }
        val mainLooper = try { Looper.getMainLooper() } catch (_: Throwable) { null }
        if (mainLooper == null || Looper.myLooper() === mainLooper) action() else try { handler.post(action) } catch (_: Throwable) {}
    }
    private fun emitState(st: SleepTimerState, live: Boolean = true) {
        val gen = triggerState.currentGeneration()
        runOnMain { val l = stateListener ?: return@runOnMain; val v = if (!live && triggerState.currentGeneration() == gen) st else currentState(); try { l(v) } catch (t: Throwable) { safeLogWarn(TAG, "SleepTimer stateListener failed", t) } }
    }
}
