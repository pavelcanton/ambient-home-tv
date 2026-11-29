package com.will.ambienthome.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import com.will.ambienthome.model.SleepTimerState
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Receiver пробуждения таймера сна даже когда поверх HOME работает SmartTube/Кинопоиск/Nova.
 */
class SleepTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == SleepTimerController.ACTION_SLEEP_FIRE) {
            val expectedGen = try {
                if (intent.hasExtra(SleepTimerController.EXTRA_GENERATION)) {
                    intent.getLongExtra(SleepTimerController.EXTRA_GENERATION, -1L)
                } else {
                    null
                }
            } catch (_: Throwable) {
                -1L
            }
            val pending = try {
                goAsync()
            } catch (_: Throwable) {
                null
            }
            SleepTimerController.onAlarmFired(context.applicationContext, pending, expectedGen)
        }
    }
}

/**
 * Чистый потокобезопасный автомат поколений для SleepTimerController (100% JVM-тестируемый).
 * Гарантирует строгую идемпотентность срабатывания и корректный откат громкости при отмене fade.
 */
internal class SleepTriggerState {
    private var armed: Boolean = false
    private var fading: Boolean = false
    private var deadlineElapsedMs: Long = 0L
    private var generation: Long = 0L
    private var savedVolume: Int = -1

    @Synchronized
    internal fun arm(newDeadlineElapsedMs: Long): Pair<Long, Int> {
        val restoreVol = if (savedVolume > 0) savedVolume else -1
        generation++
        fading = false
        savedVolume = -1
        armed = true
        deadlineElapsedMs = newDeadlineElapsedMs
        return generation to restoreVol
    }

    @Synchronized
    internal fun tryBeginSleep(
        expectedGen: Long? = null,
        nowElapsedMs: Long? = null,
        toleranceMs: Long = 2_000L
    ): Long {
        if (!armed || fading) return -1L
        if (expectedGen != null && expectedGen != generation) return -1L
        if (nowElapsedMs != null) {
            val safeTol = toleranceMs.coerceAtLeast(0L)
            val tooEarly = nowElapsedMs < deadlineElapsedMs &&
                nowElapsedMs <= Long.MAX_VALUE - safeTol &&
                nowElapsedMs + safeTol < deadlineElapsedMs
            if (tooEarly) return -1L
        }
        armed = false
        deadlineElapsedMs = 0L
        fading = true
        generation++
        return generation
    }

    @Synchronized
    internal fun recordOriginalVolume(gen: Long, volume: Int) {
        if (gen == generation && fading) savedVolume = volume
    }

    @Synchronized
    internal fun completeFade(gen: Long): Boolean {
        if (gen != generation || !fading) return false
        fading = false
        return true
    }

    @Synchronized
    internal fun consumeSavedVolume(gen: Long): Int {
        if (gen != generation) return -1
        val v = if (savedVolume > 0) savedVolume else -1
        savedVolume = -1
        return v
    }

    @Synchronized
    internal fun cancel(): Pair<Long, Int> {
        val restoreVol = if (savedVolume > 0) savedVolume else -1
        generation++
        armed = false
        fading = false
        deadlineElapsedMs = 0L
        savedVolume = -1
        return generation to restoreVol
    }

    @Synchronized
    internal fun isCurrent(gen: Long, requireFading: Boolean = false): Boolean =
        gen == generation && (!requireFading || fading)

    @Synchronized
    internal fun snapshotDeadline(): Long? = if (armed) deadlineElapsedMs else null
}

/**
 * Контроллер «Таймера сна» для гостиной (15/30/60/90 мин):
 * - 15-секундное отменяемое предупреждение на HOME;
 * - плавное 5-секундное затухание громкости STREAM_MUSIC + управляемый AudioFocus + KEYCODE_MEDIA_PAUSE;
 * - переход в сверхтёмный чёрный ночной Ambient + опциональный KEYCODE_SLEEP (223) через remote.fifo.
 */
object SleepTimerController {

    private const val TAG = "AmbientHome"
    const val ACTION_SLEEP_FIRE = "com.will.ambienthome.ACTION_SLEEP_TIMER_FIRE"
    const val EXTRA_SLEEP_BLACKOUT = "com.will.ambienthome.EXTRA_SLEEP_BLACKOUT"
    internal const val EXTRA_GENERATION = "com.will.ambienthome.EXTRA_SLEEP_GENERATION"
    private const val WARNING_SEC = 15
    private const val FADE_STEPS = 5
    private const val FADE_STEP_MS = 900L
    private const val RESTORE_DELAY_MS = 800L

    private val handler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val triggerState = SleepTriggerState()
    private val stateLock = Any()
    private val pendingBlackoutToken = AtomicBoolean(false)

    internal var elapsedClockMs: () -> Long = { OnlineWallpaperProvider.safeElapsedMs() }

    @Volatile
    private var appCtxRef: Context? = null

    private var stateListener: ((SleepTimerState) -> Unit)? = null
    private var blackoutListener: (() -> Unit)? = null
    private var fadeAudioManager: AudioManager? = null
    private var activeFocusRequest: AudioFocusRequest? = null
    private var pendingFadeTask: Runnable? = null
    private var pendingRestoreTask: Runnable? = null
    private var pendingBroadcast: BroadcastReceiver.PendingResult? = null

    private val tickTask = object : Runnable {
        override fun run() {
            synchronized(stateLock) {
                if (stateListener == null) return
                val dl = triggerState.snapshotDeadline()
                if (dl == null) {
                    emitState(SleepTimerState())
                    return
                }
                val remMs = dl - elapsedClockMs()
                if (remMs <= 0L) {
                    val ctx = appCtxRef
                    if (ctx != null) triggerSleepOnceLocked(ctx, null, expectedGen = null) else emitState(SleepTimerState())
                    return
                }
                val remSec = remainingSeconds(remMs)
                emitState(SleepTimerState(active = true, remainingSec = remSec, warningActive = remSec <= WARNING_SEC))
                handler.postDelayed(this, nextTickDelayMs(remMs))
            }
        }
    }

    fun consumePendingBlackout(): Boolean = pendingBlackoutToken.getAndSet(false)

    internal fun armPendingBlackoutForTest() {
        pendingBlackoutToken.set(true)
    }

    internal fun remainingSeconds(remMs: Long): Int =
        if (remMs <= 0L) 0 else ((remMs - 1L) / 1000L + 1L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

    fun attachListeners(
        onState: (SleepTimerState) -> Unit,
        onBlackout: () -> Unit
    ) {
        runOnMain {
            synchronized(stateLock) {
                stateListener = onState
                blackoutListener = onBlackout
                emitState(currentState())
                if (triggerState.snapshotDeadline() != null) {
                    handler.removeCallbacks(tickTask)
                    handler.post(tickTask)
                }
            }
        }
    }

    fun detachListeners() {
        runOnMain {
            synchronized(stateLock) {
                stateListener = null
                blackoutListener = null
                handler.removeCallbacks(tickTask)
            }
        }
    }

    fun startTimer(ctx: Context, minutes: Int) {
        val appCtx = ctx.applicationContext
        appCtxRef = appCtx
        if (minutes <= 0) {
            cancel(appCtx)
            return
        }
        val delayMs = minutes.coerceIn(1, 240) * 60_000L
        runOnMain {
            synchronized(stateLock) {
                val deadline = elapsedClockMs() + delayMs
                val (gen, restoreVol) = triggerState.arm(deadline)
                clearPendingRunnables()
                restoreVolumeAndAbandonFocus(appCtx, restoreVol)
                finishPendingBroadcast()
                scheduleAlarm(appCtx, deadline, gen)
                handler.removeCallbacks(tickTask)
                if (stateListener != null) handler.post(tickTask)
            }
        }
    }

    internal fun nextTickDelayMs(remMs: Long): Long {
        if (remMs <= 0L) return 0L
        if (remMs <= 60_000L) {
            val subSec = remMs % 1000L
            return (if (subSec == 0L) 1000L else subSec) + 25L
        }
        val subMin = remMs % 60_000L
        val toBoundary = if (subMin == 0L) 60_000L else subMin
        return (toBoundary + 50L).coerceAtLeast(200L)
    }

    fun cancel(ctx: Context) {
        val appCtx = ctx.applicationContext
        runOnMain {
            synchronized(stateLock) {
                val (_, restoreVol) = triggerState.cancel()
                handler.removeCallbacks(tickTask)
                clearPendingRunnables()
                restoreVolumeAndAbandonFocus(appCtx, restoreVol)
                finishPendingBroadcast()
                cancelAlarm(appCtx)
                emitState(SleepTimerState())
            }
        }
    }

    fun currentState(): SleepTimerState {
        val dl = triggerState.snapshotDeadline() ?: return SleepTimerState()
        val remMs = dl - elapsedClockMs()
        if (remMs <= 0L) return SleepTimerState()
        val remSec = remainingSeconds(remMs)
        return SleepTimerState(active = true, remainingSec = remSec, warningActive = remSec <= WARNING_SEC)
    }

    internal fun onAlarmFired(
        appCtx: Context,
        pending: BroadcastReceiver.PendingResult? = null,
        expectedGen: Long? = null
    ) {
        appCtxRef = appCtx
        runOnMain {
            synchronized(stateLock) {
                triggerSleepOnceLocked(appCtx, pending, expectedGen)
            }
        }
    }

    private fun triggerSleepOnceLocked(
        appCtx: Context,
        pending: BroadcastReceiver.PendingResult?,
        expectedGen: Long?
    ) {
        val gen = triggerState.tryBeginSleep(expectedGen = expectedGen, nowElapsedMs = elapsedClockMs())
        if (gen < 0L) {
            safeFinishBroadcast(pending)
            return
        }
        try {
            cancelAlarm(appCtx)
            handler.removeCallbacks(tickTask)
            clearPendingRunnables()
            finishPendingBroadcast()
            pendingBroadcast = pending
            emitState(SleepTimerState())
            executeSleepSequenceLocked(appCtx, gen)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "SleepTimer triggerSleepOnce failed", t)
            val (_, restoreVol) = triggerState.cancel()
            clearPendingRunnables()
            restoreVolumeAndAbandonFocus(appCtx, restoreVol)
            finishPendingBroadcast()
        }
    }

    private fun executeSleepSequenceLocked(appCtx: Context, gen: Long) {
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val origVol = try {
            am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        } catch (_: Throwable) {
            0
        }
        fadeAudioManager = am
        triggerState.recordOriginalVolume(gen, origVol)
        fadeStepLocked(appCtx, am, origVol, step = 1, gen = gen)
    }

    private fun fadeStepLocked(appCtx: Context, am: AudioManager?, origVol: Int, step: Int, gen: Long) {
        if (!triggerState.isCurrent(gen, requireFading = true)) return
        if (am != null && origVol > 0 && step <= FADE_STEPS) {
            val targetVol = ((origVol * (FADE_STEPS - step)) / FADE_STEPS).coerceAtLeast(0)
            try {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
            } catch (_: Throwable) {
            }
            if (step < FADE_STEPS) {
                val nextTask = Runnable {
                    synchronized(stateLock) {
                        fadeStepLocked(appCtx, am, origVol, step + 1, gen)
                    }
                }
                pendingFadeTask = nextTask
                if (handler.postDelayed(nextTask, FADE_STEP_MS)) {
                    return
                }
                pendingFadeTask = null
            }
        }
        pendingFadeTask = null
        finishSleepLocked(appCtx, am, origVol, gen)
    }

    private fun finishSleepLocked(appCtx: Context, am: AudioManager?, origVol: Int, gen: Long) {
        if (!triggerState.completeFade(gen)) {
            finishPendingBroadcast()
            return
        }
        try {
            pausePlaybackAndStealFocus(am)
            schedulePostSleepCleanupLocked(am, origVol, gen)
            val listener = blackoutListener
            if (listener != null) {
                try {
                    listener.invoke()
                } catch (t: Throwable) {
                    safeLogWarn(TAG, "SleepTimer blackoutListener failed", t)
                    launchBlackoutHome(appCtx)
                }
            } else {
                launchBlackoutHome(appCtx)
            }
            dispatchHdmiSleepAsync(appCtx)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "SleepTimer finishSleep failed", t)
            finishPendingBroadcast()
        }
    }

    private fun dispatchHdmiSleepAsync(appCtx: Context) {
        try {
            Thread({
                try {
                    val hdmiOff = try {
                        LauncherStore(appCtx).readState().features.sleepHdmiOff
                    } catch (_: Throwable) {
                        true
                    }
                    if (hdmiOff && RootBridgeClient.isAvailable(appCtx)) {
                        val res = RootBridgeClient.sendSimple(appCtx, "SLEEP")
                        safeLogInfo(TAG, "SleepTimer HDMI-off via bridge: ok=${res.ok} err=${res.error}")
                    }
                } catch (t: Throwable) {
                    safeLogWarn(TAG, "SleepTimer HDMI-off worker failed", t)
                }
            }, "ambient-sleep-hdmi").apply { isDaemon = true }.start()
        } catch (t: Throwable) {
            safeLogWarn(TAG, "SleepTimer HDMI-off thread start failed", t)
        }
    }

    private fun schedulePostSleepCleanupLocked(am: AudioManager?, origVol: Int, gen: Long) {
        if (am == null) {
            triggerState.consumeSavedVolume(gen)
            fadeAudioManager = null
            finishPendingBroadcast()
            return
        }
        val cleanupTask = Runnable {
            synchronized(stateLock) {
                pendingRestoreTask = null
                if (!triggerState.isCurrent(gen)) {
                    finishPendingBroadcast()
                    return@synchronized
                }
                restoreAfterSleepLocked(am, origVol, gen)
            }
        }
        pendingRestoreTask = cleanupTask
        if (!handler.postDelayed(cleanupTask, RESTORE_DELAY_MS)) {
            pendingRestoreTask = null
            restoreAfterSleepLocked(am, origVol, gen)
        }
    }

    private fun restoreAfterSleepLocked(am: AudioManager, origVol: Int, gen: Long) {
        val restoreVol = triggerState.consumeSavedVolume(gen)
        val vol = if (restoreVol > 0) restoreVol else origVol
        if (vol > 0) {
            try {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0)
            } catch (_: Throwable) {
            }
        }
        abandonFocus(am)
        fadeAudioManager = null
        finishPendingBroadcast()
    }

    private fun launchBlackoutHome(appCtx: Context) {
        pendingBlackoutToken.set(true)
        try {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                component = android.content.ComponentName(appCtx.packageName, "${appCtx.packageName}.MainActivity")
                putExtra(EXTRA_SLEEP_BLACKOUT, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            appCtx.startActivity(intent)
        } catch (t: Throwable) {
            pendingBlackoutToken.set(false)
            safeLogWarn(TAG, "SleepTimer launchBlackoutHome failed", t)
        }
    }

    private fun pausePlaybackAndStealFocus(am: AudioManager?) {
        if (am == null) return
        try {
            abandonFocus(am)
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setOnAudioFocusChangeListener { }
                .build()
            activeFocusRequest = req
            am.requestAudioFocus(req)
            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        } catch (t: Throwable) {
            safeLogWarn(TAG, "SleepTimer pausePlayback failed", t)
        }
    }

    private fun restoreVolumeAndAbandonFocus(appCtx: Context, restoreVol: Int) {
        val am = fadeAudioManager ?: (appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
        fadeAudioManager = null
        if (am != null && restoreVol > 0) {
            try {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, restoreVol, 0)
            } catch (_: Throwable) {
            }
        }
        abandonFocus(am)
    }

    private fun abandonFocus(am: AudioManager?) {
        val req = activeFocusRequest ?: return
        activeFocusRequest = null
        if (am == null) return
        try {
            am.abandonAudioFocusRequest(req)
        } catch (_: Throwable) {
        }
    }

    private fun clearPendingRunnables() {
        pendingFadeTask?.let { handler.removeCallbacks(it) }
        pendingFadeTask = null
        pendingRestoreTask?.let { handler.removeCallbacks(it) }
        pendingRestoreTask = null
    }

    private fun finishPendingBroadcast() {
        val pending = pendingBroadcast ?: return
        pendingBroadcast = null
        safeFinishBroadcast(pending)
    }

    private fun safeFinishBroadcast(pending: BroadcastReceiver.PendingResult?) {
        if (pending == null) return
        try {
            pending.finish()
        } catch (_: Throwable) {
        }
    }

    private fun scheduleAlarm(appCtx: Context, triggerAtElapsedMs: Long, gen: Long) {
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = alarmPendingIntent(appCtx, gen)
        try {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "AlarmManager schedule failed", t)
        }
    }

    private fun cancelAlarm(appCtx: Context) {
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            am.cancel(alarmPendingIntent(appCtx, null))
        } catch (_: Throwable) {
        }
    }

    private fun alarmPendingIntent(appCtx: Context, gen: Long? = null): PendingIntent {
        val intent = Intent(appCtx, SleepTimerReceiver::class.java).apply {
            action = ACTION_SLEEP_FIRE
            if (gen != null) putExtra(EXTRA_GENERATION, gen)
        }
        return PendingIntent.getBroadcast(
            appCtx,
            3001,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun runOnMain(action: () -> Unit) {
        val mainLooper = try {
            Looper.getMainLooper()
        } catch (_: Throwable) {
            null
        }
        if (mainLooper == null || Looper.myLooper() === mainLooper) {
            action()
        } else {
            val posted = try {
                handler.post(action)
            } catch (_: Throwable) {
                false
            }
            if (!posted) action()
        }
    }

    private fun emitState(st: SleepTimerState) {
        try {
            stateListener?.invoke(st)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "SleepTimer stateListener failed", t)
        }
    }
}
