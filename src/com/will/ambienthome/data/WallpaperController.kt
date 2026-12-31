package com.will.ambienthome.data

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.NightSchedule
import com.will.ambienthome.model.WallpaperSource
import java.io.File
import java.util.Calendar

/**
 * Контроллер оркестрации обоев (выделен из MainActivity для Deslop).
 * Отвечает за коалесцинг запросов, перепекание при смене ночного режима/сигнатуры файлов,
 * авторотацию по таймеру и обновление «Фото дня» (Bing/Wikimedia) при активном HOME.
 */
class WallpaperController(
    private val appContext: Context,
    private val store: LauncherStore,
    private val mainHandler: Handler,
    private val ioRunner: (() -> Unit) -> Boolean,
    private val netRunner: (() -> Unit) -> Boolean = ioRunner,
    private val onOnlineRefreshFailed: () -> Unit = {},
    private val onWallpaperReady: (Bitmap, String) -> Unit
) {

    internal companion object {
        const val TAG = "AmbientHome"
        private const val CANCELLED_RETRY_DELAY_MS = 15_000L

        @Volatile
        internal var bitmapRecycler: (Bitmap) -> Unit = { bmp ->
            try { if (!bmp.isRecycled) bmp.recycle() } catch (_: Throwable) {}
        }

        internal fun recycleQuietly(bmp: Bitmap?) {
            if (bmp != null) try { bitmapRecycler(bmp) } catch (_: Throwable) {}
        }
    }

    private data class WpRequestKey(
        val source: WallpaperSource,
        val index: Int,
        val dimPercent: Int,
        val nightActive: Boolean,
        val nightDim: Int,
        val hasMediaPerm: Boolean,
        val customSignature: String,
        val width: Int,
        val height: Int
    )

    private var state: LauncherState = LauncherState()
    private var screenW: Int = 1920
    private var screenH: Int = 1080
    private var resumed: Boolean = false
    @Volatile private var paused: Boolean = false

    @Volatile
    private var alive: Boolean = true

    @Volatile
    private var requestGen: Long = 0L

    private var appliedKey: WpRequestKey? = null
    private var appliedWasFallback: Boolean = false
    private var fallbackSource: WallpaperSource? = null
    private var fallbackIndex: Int = -1
    private var pendingBaseKey: WpRequestKey? = null
    private var pendingPersist: Boolean = false
    private var pendingDelta: Int = 0
    private var pendingForceReload: Boolean = false
    private var lastNightActive: Boolean = false
    private var lastDayStamp: Int = -1
    private val dailyRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val dailyRefreshForcePending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val queuedResult = java.util.concurrent.atomic.AtomicReference<Pair<Long, WallpaperRepository.BakedWallpaper?>?>(null)

    @Volatile internal var mainPoster: ((Runnable) -> Boolean)? = null
    @Volatile internal var mainDelayedPoster: ((Runnable, Long) -> Boolean)? = null
    @Volatile internal var postDelayedMainHook: ((Runnable, Long) -> Boolean)? = null
    @Volatile internal var mainCallbacksRemover: ((Runnable) -> Unit)? = null
    @Volatile internal var dailyRefresher: ((Context, Boolean) -> OnlineWallpaperProvider.RefreshOutcome)? = null
    @Volatile internal var calendarProvider: (() -> Calendar)? = null
    @Volatile internal var dailyDelayProvider: ((Boolean) -> Long)? = null

    var currentDailyFile: File? = null
        private set

    private val rotateTask = object : Runnable {
        override fun run() {
            if (!resumed || !alive) return
            if (!state.appearance.wallpaperLocked) {
                requestStep(delta = 1, persistImmediately = false)
            }
            scheduleRotation()
        }
    }

    private val dailyRefreshTask = Runnable {
        if (!resumed || !alive || state.appearance.wallpaperSource != WallpaperSource.ONLINE_DAILY) return@Runnable
        maybeRefreshDailyOnline(force = false)
    }

    private fun postMain(r: Runnable): Boolean = try {
        mainPoster?.invoke(r) ?: mainHandler.post(r)
    } catch (t: Throwable) {
        safeLogWarn(TAG, "mainHandler.post failed", t)
        false
    }

    private fun postMainDelayed(r: Runnable, delayMs: Long): Boolean = try {
        postDelayedMainHook?.invoke(r, delayMs) ?: mainDelayedPoster?.invoke(r, delayMs) ?: mainHandler.postDelayed(r, delayMs)
    } catch (t: Throwable) {
        safeLogWarn(TAG, "mainHandler.postDelayed failed", t)
        false
    }

    private fun removeMainCallbacks(r: Runnable) {
        try {
            mainCallbacksRemover?.invoke(r) ?: mainHandler.removeCallbacks(r)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "mainHandler.removeCallbacks failed", t)
        }
    }

    private fun currentDayStamp(): Int {
        val cal = calendarProvider?.invoke() ?: Calendar.getInstance()
        return cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)
    }

    fun syncState(newState: LauncherState, width: Int = screenW, height: Int = screenH) {
        val prevSource = state.appearance.wallpaperSource
        val prevInterval = state.appearance.wallpaperIntervalMin
        val prevLocked = state.appearance.wallpaperLocked
        state = newState
        if (width > 0) screenW = width
        if (height > 0) screenH = height
        if (resumed && alive) {
            if (newState.appearance.wallpaperIntervalMin != prevInterval ||
                newState.appearance.wallpaperLocked != prevLocked
            ) {
                scheduleRotation()
            }
            if (newState.appearance.wallpaperSource == WallpaperSource.ONLINE_DAILY &&
                prevSource != WallpaperSource.ONLINE_DAILY
            ) {
                maybeRefreshDailyOnline()
            } else if (newState.appearance.wallpaperSource != WallpaperSource.ONLINE_DAILY &&
                prevSource == WallpaperSource.ONLINE_DAILY
            ) {
                removeMainCallbacks(dailyRefreshTask)
            }
        }
    }

    fun onResume(newState: LauncherState) {
        paused = false
        resumed = true
        state = newState
        lastDayStamp = currentDayStamp()
        requestIfNeeded(advance = false, persistImmediately = false)
        scheduleRotation()
        maybeRefreshDailyOnline()
    }

    fun onPause() {
        paused = true
        resumed = false
        removeMainCallbacks(rotateTask)
        removeMainCallbacks(dailyRefreshTask)
        store.flushWallpaperIndices()
    }

    fun onDestroy() {
        alive = false
        paused = true
        resumed = false
        queuedResult.getAndSet(null)?.second?.let { recycleQuietly(it.bitmap) }
        removeMainCallbacks(rotateTask)
        removeMainCallbacks(dailyRefreshTask)
    }

    internal fun shouldDispatchBake(gen: Long): Boolean = alive && gen == requestGen

    internal fun publishQueuedResult(gen: Long, result: WallpaperRepository.BakedWallpaper?): Boolean {
        val entry = gen to result
        while (true) {
            if (!shouldDispatchBake(gen)) {
                recycleQuietly(result?.bitmap)
                return false
            }
            val cur = queuedResult.get()
            if (cur != null && cur.first > gen) {
                recycleQuietly(result?.bitmap)
                return false
            }
            if (queuedResult.compareAndSet(cur, entry)) {
                if (cur != null && cur.second?.bitmap !== result?.bitmap) {
                    recycleQuietly(cur.second?.bitmap)
                }
                if (!shouldDispatchBake(gen)) {
                    if (queuedResult.compareAndSet(entry, null)) {
                        recycleQuietly(result?.bitmap)
                    }
                    return false
                }
                return true
            }
        }
    }

    internal fun consumeQueuedResult(gen: Long): WallpaperRepository.BakedWallpaper? {
        val cur = queuedResult.get() ?: return null
        if (cur.first != gen) return null
        return if (queuedResult.compareAndSet(cur, null)) cur.second else null
    }

    internal fun recycleUnpostedResult(gen: Long) {
        consumeQueuedResult(gen)?.let { recycleQuietly(it.bitmap) }
    }

    fun checkNightTransition(): Boolean {
        val today = currentDayStamp()
        if (lastDayStamp != -1 && today != lastDayStamp) {
            lastDayStamp = today
            if (resumed && alive && state.appearance.wallpaperSource == WallpaperSource.ONLINE_DAILY) {
                maybeRefreshDailyOnline(force = false)
            }
        } else if (lastDayStamp == -1) {
            lastDayStamp = today
        }
        val nowNight = isNightNow()
        if (nowNight != lastNightActive && pendingBaseKey?.nightActive != nowNight) {
            return requestStepChecked(delta = 0, persistImmediately = false, forceReload = false)
        }
        return false
    }

    fun onTimeOrDateChanged(): Boolean {
        lastDayStamp = currentDayStamp()
        val nightChanged = checkNightTransition()
        if (resumed && alive && state.appearance.wallpaperSource == WallpaperSource.ONLINE_DAILY) {
            maybeRefreshDailyOnline(force = false)
        }
        return nightChanged
    }

    fun isNightNow(): Boolean {
        val cal = calendarProvider?.invoke() ?: Calendar.getInstance()
        return NightSchedule.isNightActive(
            hour = cal.get(Calendar.HOUR_OF_DAY),
            minute = cal.get(Calendar.MINUTE),
            config = state.features.night
        )
    }

    fun requestIfNeeded(advance: Boolean, persistImmediately: Boolean, forceReload: Boolean = false) =
        requestStep(if (advance) 1 else 0, persistImmediately, forceReload)

    fun requestStep(delta: Int, persistImmediately: Boolean, forceReload: Boolean = false) {
        requestStepChecked(delta, persistImmediately, forceReload)
    }

    private fun requestStepChecked(delta: Int, persistImmediately: Boolean, forceReload: Boolean): Boolean {
        if (!alive) return false
        val baseKey = buildBaseKey()
        val appliedSnap = appliedKey
        val baseChanged = appliedSnap?.copy(customSignature = "") != baseKey
        val dynamicSig = baseKey.source.requiresMediaPermission() || baseKey.source == WallpaperSource.ONLINE_DAILY
        if (delta == 0 && !forceReload && !dynamicSig && !baseChanged && pendingBaseKey == null) return false
        if (delta == 0 && !forceReload && !dynamicSig && pendingBaseKey == baseKey) {
            pendingPersist = pendingPersist || persistImmediately
            return true
        }
        val prevGen = requestGen
        val prevBase = pendingBaseKey
        val prevPersist = pendingPersist
        val prevDelta = pendingDelta
        val prevForce = pendingForceReload

        val isAbsoluteReload = delta == 0 && forceReload
        val coalescePending = prevBase != null &&
            prevBase.source == baseKey.source &&
            prevBase.index == baseKey.index &&
            !isAbsoluteReload
        val effectiveDelta = if (coalescePending) {
            (prevDelta.toLong() + delta.toLong()).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        } else {
            delta
        }
        val effectivePersist = if (coalescePending) prevPersist || persistImmediately else persistImmediately
        val effectiveForce = if (coalescePending) prevForce || forceReload else forceReload
        pendingBaseKey = baseKey
        pendingPersist = effectivePersist
        pendingDelta = effectiveDelta
        pendingForceReload = effectiveForce
        val gen = prevGen + 1L
        requestGen = gen
        val startIdx = baseKey.index
        val wasFallback = appliedWasFallback
        val nightCfg = state.features.night

        val submitted = try {
            ioRunner {
                executeBake(gen, baseKey, appliedSnap, startIdx, effectiveDelta, effectiveForce, wasFallback, nightCfg)
            }
        } catch (t: Throwable) {
            safeLogWarn(TAG, "ioRunner rejected wallpaper bake", t)
            false
        }
        if (!submitted) {
            // Keep requestGen strictly monotonic (never roll back after volatile publication)
            // and clear pending state cleanly so aborted prevGen workers cannot strand it.
            pendingBaseKey = null
            pendingPersist = false
            pendingDelta = 0
            pendingForceReload = false
            queuedResult.getAndSet(null)?.second?.let { recycleQuietly(it.bitmap) }
            return false
        }
        return true
    }

    private fun executeBake(
        gen: Long,
        baseKey: WpRequestKey,
        appliedSnap: WpRequestKey?,
        startIdx: Int,
        delta: Int,
        forceReload: Boolean,
        wasFallback: Boolean,
        nightCfg: com.will.ambienthome.model.NightConfig
    ) {
        if (!alive || gen != requestGen) return
        var fullKey = baseKey
        var result: WallpaperRepository.BakedWallpaper? = null
        try {
            var preScannedCustom: List<File>? = null
            var preScannedDaily: List<OnlineWallpaperProvider.CachedWallpaper>? = null
            val sig = when {
                baseKey.source == WallpaperSource.ONLINE_DAILY -> {
                    val scan = OnlineWallpaperProvider.scanDailySnapshot(appContext)
                    preScannedDaily = scan.items
                    scan.signature
                }
                baseKey.source.requiresMediaPermission() -> {
                    val scan = WallpaperRepository.scanCustomSnapshot(appContext)
                    preScannedCustom = scan.files
                    scan.signature
                }
                else -> ""
            }
            if (!alive || gen != requestGen) return
            fullKey = baseKey.copy(customSignature = sig)
            val keyChanged = forceReload || fullKey != appliedSnap
            if (delta != 0 || keyChanged) {
                result = WallpaperRepository.loadAndBakeDelta(
                    ctx = appContext,
                    source = fullKey.source,
                    currentIndex = startIdx,
                    delta = delta,
                    forceReloadIfSingle = keyChanged,
                    previousWasFallback = wasFallback,
                    dimPercent = fullKey.dimPercent,
                    targetW = fullKey.width,
                    targetH = fullKey.height,
                    nightActive = fullKey.nightActive,
                    nightConfig = nightCfg,
                    preScannedCustomFiles = preScannedCustom,
                    preScannedDailyItems = preScannedDaily
                )
            }
        } catch (t: Throwable) {
            safeLogWarn(TAG, "wallpaper load failed", t)
            result = null
        } finally {
            val finalKey = fullKey
            val published = publishQueuedResult(gen, result)
            result = null
            if (published) {
                val posted = postMain(Runnable {
                    if (!shouldDispatchBake(gen)) {
                        recycleUnpostedResult(gen)
                        return@Runnable
                    }
                    val delivered = consumeQueuedResult(gen)
                    onBakeFinished(gen, finalKey, delivered)
                })
                if (!posted) {
                    recycleUnpostedResult(gen)
                    clearPendingIfCurrent(gen)
                }
            } else {
                clearPendingIfCurrent(gen)
            }
        }
    }

    private fun clearPendingIfCurrent(gen: Long) {
        if (gen == requestGen) {
            pendingBaseKey = null; pendingPersist = false; pendingDelta = 0; pendingForceReload = false
        }
    }

    private fun onBakeFinished(
        gen: Long,
        reqKey: WpRequestKey,
        result: WallpaperRepository.BakedWallpaper?
    ) {
        if (result == null) {
            clearPendingIfCurrent(gen)
            return
        }
        if (!shouldDispatchBake(gen)) {
            recycleQuietly(result.bitmap)
            return
        }
        val shouldPersist = pendingPersist || !resumed
        pendingBaseKey = null
        pendingPersist = false
        pendingDelta = 0
        pendingForceReload = false
        appliedKey = reqKey.copy(index = result.resolvedIndex)
        appliedWasFallback = result.isFallback
        if (result.isFallback) {
            fallbackSource = reqKey.source
            fallbackIndex = result.resolvedIndex
        } else {
            fallbackSource = null
            fallbackIndex = -1
        }
        lastNightActive = reqKey.nightActive
        currentDailyFile = if (reqKey.source == WallpaperSource.ONLINE_DAILY && !result.isFallback) result.sourceFile else null
        if (!result.isFallback) {
            store.recordWallpaperIndex(reqKey.source, result.resolvedIndex, persistImmediately = shouldPersist)
        }
        onWallpaperReady(result.bitmap, result.caption)
    }

    private fun buildBaseKey(): WpRequestKey {
        val ap = state.appearance
        val permRelevant = ap.wallpaperSource.requiresMediaPermission()
        val hasPerm = permRelevant && WallpaperRepository.hasMediaPermission(appContext)
        val nightActive = isNightNow()
        val effIdx = if (appliedWasFallback && fallbackSource == ap.wallpaperSource && fallbackIndex >= 0) {
            fallbackIndex
        } else {
            store.wallpaperIndexFor(ap.wallpaperSource)
        }
        return WpRequestKey(
            source = ap.wallpaperSource,
            index = effIdx,
            dimPercent = if (ap.wallpaperSource == WallpaperSource.GRADIENT) 0 else ap.dimPercent,
            nightActive = nightActive,
            nightDim = if (nightActive && ap.wallpaperSource != WallpaperSource.GRADIENT) {
                state.features.night.nightDimPercent
            } else {
                0
            },
            hasMediaPerm = hasPerm,
            customSignature = "",
            width = screenW,
            height = screenH
        )
    }

    private fun scheduleRotation() {
        removeMainCallbacks(rotateTask)
        val min = state.appearance.wallpaperIntervalMin
        if (!resumed || !alive || min <= 0 || state.appearance.wallpaperLocked) return
        postMainDelayed(rotateTask, min * 60_000L)
    }

    private fun scheduleDailyRefresh(afterFailure: Boolean = false) {
        removeMainCallbacks(dailyRefreshTask)
        if (!resumed || !alive || state.appearance.wallpaperSource != WallpaperSource.ONLINE_DAILY) return
        val delayMs = try {
            dailyDelayProvider?.invoke(afterFailure) ?: if (afterFailure) {
                OnlineWallpaperProvider.FAILURE_BACKOFF_MS
            } else {
                OnlineWallpaperProvider.nextRefreshDelayMs(hasCache = !appliedWasFallback)
            }
        } catch (t: Throwable) {
            safeLogWarn(TAG, "dailyDelayProvider failed", t)
            if (afterFailure) OnlineWallpaperProvider.FAILURE_BACKOFF_MS else OnlineWallpaperProvider.REFRESH_INTERVAL_MS
        }.coerceIn(1_000L, OnlineWallpaperProvider.REFRESH_INTERVAL_MS)
        postMainDelayed(dailyRefreshTask, delayMs)
    }

    fun forceRefreshDailyOnline() = maybeRefreshDailyOnline(force = true)

    private fun notifyOnlineRefreshFailed() {
        try { onOnlineRefreshFailed() } catch (t: Throwable) { safeLogWarn(TAG, "onOnlineRefreshFailed failed", t) }
    }

    @Volatile private var dailyWorkerStarted = false
    private val dailyQueueResubmitted = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun maybeRefreshDailyOnline(force: Boolean = false) {
        if (!alive || paused || state.appearance.wallpaperSource != WallpaperSource.ONLINE_DAILY) return
        if (!dailyRefreshInFlight.compareAndSet(false, true)) {
            if (force) {
                dailyRefreshForcePending.set(true)
                if (!dailyWorkerStarted && dailyQueueResubmitted.compareAndSet(false, true)) {
                    submitDailyRefreshWorker(force = true, ownsFlight = false)
                }
            }
            return
        }
        dailyQueueResubmitted.set(false)
        submitDailyRefreshWorker(force = force, ownsFlight = true)
    }

    private fun submitDailyRefreshWorker(force: Boolean, ownsFlight: Boolean) {
        val submitted = try {
            netRunner {
                if (!ownsFlight && !dailyRefreshInFlight.compareAndSet(false, true)) {
                    if (dailyWorkerStarted) return@netRunner
                }
                dailyWorkerStarted = true
                dailyQueueResubmitted.set(false)
                try {
                    var effForce = force || dailyRefreshForcePending.getAndSet(false)
                    while (true) {
                        dailyRefreshForcePending.set(false)
                        if (!alive || paused || state.appearance.wallpaperSource != WallpaperSource.ONLINE_DAILY) return@netRunner
                        val outcome = try {
                            dailyRefresher?.invoke(appContext, effForce)
                                ?: OnlineWallpaperProvider.refreshIfDueDetailed(appContext, force = effForce)
                        } catch (t: Throwable) {
                            safeLogWarn(TAG, "OnlineWallpaper refresh failed", t)
                            OnlineWallpaperProvider.RefreshOutcome.FAILED
                        }
                        if (!alive) return@netRunner
                        if (!effForce && dailyRefreshForcePending.getAndSet(false) &&
                            (outcome == OnlineWallpaperProvider.RefreshOutcome.SKIPPED_THROTTLED || outcome == OnlineWallpaperProvider.RefreshOutcome.UP_TO_DATE)
                        ) {
                            effForce = true
                            continue
                        }
                        postMain(Runnable {
                            if (!alive || state.appearance.wallpaperSource != WallpaperSource.ONLINE_DAILY) return@Runnable
                            if (outcome == OnlineWallpaperProvider.RefreshOutcome.FAILED) notifyOnlineRefreshFailed()
                            if (!paused) {
                                if (outcome == OnlineWallpaperProvider.RefreshOutcome.UPDATED) {
                                    requestStep(delta = 0, persistImmediately = false, forceReload = true)
                                }
                                if (outcome == OnlineWallpaperProvider.RefreshOutcome.CANCELLED) {
                                    removeMainCallbacks(dailyRefreshTask)
                                    postMainDelayed(dailyRefreshTask, CANCELLED_RETRY_DELAY_MS)
                                } else if (resumed) {
                                    scheduleDailyRefresh(afterFailure = outcome == OnlineWallpaperProvider.RefreshOutcome.FAILED)
                                }
                            }
                        })
                        break
                    }
                } finally {
                    dailyWorkerStarted = false
                    dailyRefreshInFlight.set(false)
                    if (dailyRefreshForcePending.getAndSet(false)) maybeRefreshDailyOnline(force = true)
                }
            }
        } catch (t: Throwable) {
            safeLogWarn(TAG, "netRunner rejected daily wallpaper refresh", t)
            false
        }
        if (!submitted && ownsFlight) {
            dailyRefreshForcePending.set(false)
            dailyRefreshInFlight.set(false)
            if (alive && !paused && state.appearance.wallpaperSource == WallpaperSource.ONLINE_DAILY) {
                notifyOnlineRefreshFailed()
                if (resumed) scheduleDailyRefresh(afterFailure = true)
            }
        }
    }
}
