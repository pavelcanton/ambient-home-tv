package com.will.ambienthome.data

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.NightSchedule
import com.will.ambienthome.model.WallpaperSource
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
    private val onWallpaperReady: (Bitmap, String) -> Unit
) {

    private companion object {
        const val TAG = "AmbientHome"
    }

    private data class WpRequestKey(
        val source: WallpaperSource,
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

    @Volatile
    private var alive: Boolean = true

    @Volatile
    private var requestGen: Long = 0L

    private var appliedKey: WpRequestKey? = null
    private var appliedWasFallback: Boolean = false
    private var pendingBaseKey: WpRequestKey? = null
    private var pendingPersist: Boolean = false
    private var pendingAdvance: Boolean = false
    private var lastNightActive: Boolean = false

    private val rotateTask = object : Runnable {
        override fun run() {
            if (!resumed || !alive) return
            requestIfNeeded(advance = true, persistImmediately = false)
            scheduleRotation()
        }
    }

    fun syncState(newState: LauncherState, width: Int = screenW, height: Int = screenH) {
        val prevSource = state.appearance.wallpaperSource
        val prevInterval = state.appearance.wallpaperIntervalMin
        state = newState
        if (width > 0) screenW = width
        if (height > 0) screenH = height
        if (resumed && alive) {
            if (newState.appearance.wallpaperIntervalMin != prevInterval) {
                scheduleRotation()
            }
            if (newState.appearance.wallpaperSource == WallpaperSource.ONLINE_DAILY &&
                prevSource != WallpaperSource.ONLINE_DAILY
            ) {
                maybeRefreshDailyOnline()
            }
        }
    }

    fun onResume(newState: LauncherState) {
        resumed = true
        state = newState
        lastNightActive = isNightNow()
        requestIfNeeded(advance = false, persistImmediately = false)
        scheduleRotation()
        maybeRefreshDailyOnline()
    }

    fun onPause() {
        resumed = false
        mainHandler.removeCallbacks(rotateTask)
        store.flushWallpaperIndices()
    }

    fun onDestroy() {
        alive = false
        resumed = false
        mainHandler.removeCallbacks(rotateTask)
    }

    fun checkNightTransition(): Boolean {
        val nowNight = isNightNow()
        if (nowNight != lastNightActive) {
            lastNightActive = nowNight
            requestIfNeeded(advance = false, persistImmediately = false)
            return true
        }
        return false
    }

    fun isNightNow(): Boolean {
        val cal = Calendar.getInstance()
        return NightSchedule.isNightActive(
            hour = cal.get(Calendar.HOUR_OF_DAY),
            minute = cal.get(Calendar.MINUTE),
            config = state.features.night
        )
    }

    fun requestIfNeeded(advance: Boolean, persistImmediately: Boolean, forceReload: Boolean = false) {
        if (!alive) return
        val baseKey = buildBaseKey()
        val appliedSnap = appliedKey
        val baseChanged = appliedSnap?.copy(customSignature = "") != baseKey
        val dynamicSig = baseKey.hasMediaPerm || baseKey.source == WallpaperSource.ONLINE_DAILY
        if (!advance && !forceReload && !dynamicSig && !baseChanged && pendingBaseKey == null) return
        if (!advance && !forceReload && !dynamicSig && pendingBaseKey == baseKey) {
            pendingPersist = pendingPersist || persistImmediately
            return
        }
        val prevGen = requestGen
        val prevBase = pendingBaseKey
        val prevPersist = pendingPersist
        val prevAdvance = pendingAdvance

        val sameSource = prevBase?.source == baseKey.source
        val effectiveAdvance = advance || (sameSource && prevAdvance)
        val effectivePersist = if (sameSource) prevPersist || persistImmediately else persistImmediately
        pendingBaseKey = baseKey
        pendingPersist = effectivePersist
        pendingAdvance = effectiveAdvance
        val gen = prevGen + 1L
        requestGen = gen
        val startIdx = store.wallpaperIndexFor(baseKey.source)
        val wasFallback = appliedWasFallback
        val nightCfg = state.features.night

        val submitted = ioRunner {
            executeBake(gen, baseKey, appliedSnap, startIdx, effectiveAdvance, forceReload, wasFallback, nightCfg)
        }
        if (!submitted) {
            requestGen = prevGen
            pendingBaseKey = prevBase
            pendingPersist = prevPersist
            pendingAdvance = prevAdvance
        }
    }

    private fun executeBake(
        gen: Long,
        baseKey: WpRequestKey,
        appliedSnap: WpRequestKey?,
        startIdx: Int,
        advance: Boolean,
        forceReload: Boolean,
        wasFallback: Boolean,
        nightCfg: com.will.ambienthome.model.NightConfig
    ) {
        if (!alive || gen != requestGen) return
        var fullKey = baseKey
        var result: WallpaperRepository.BakedWallpaper? = null
        try {
            val sig = when {
                baseKey.source == WallpaperSource.ONLINE_DAILY -> OnlineWallpaperProvider.cacheSignature(appContext)
                baseKey.hasMediaPerm -> WallpaperRepository.customFilesSignature()
                else -> ""
            }
            if (!alive || gen != requestGen) return
            fullKey = baseKey.copy(customSignature = sig)
            val keyChanged = forceReload || fullKey != appliedSnap
            if (advance || keyChanged) {
                result = WallpaperRepository.loadAndBakeStep(
                    ctx = appContext,
                    source = fullKey.source,
                    currentIndex = startIdx,
                    advance = advance,
                    forceReloadIfSingle = keyChanged,
                    previousWasFallback = wasFallback,
                    dimPercent = fullKey.dimPercent,
                    targetW = fullKey.width,
                    targetH = fullKey.height,
                    nightActive = fullKey.nightActive,
                    nightConfig = nightCfg
                )
            }
        } catch (t: Throwable) {
            safeLogWarn(TAG, "wallpaper load failed", t)
            result = null
        } finally {
            val posted = try {
                mainHandler.post { onBakeFinished(gen, fullKey, result) }
            } catch (_: Throwable) {
                false
            }
            if (!posted && result != null && !result.bitmap.isRecycled) {
                result.bitmap.recycle()
            }
        }
    }

    private fun onBakeFinished(
        gen: Long,
        reqKey: WpRequestKey,
        result: WallpaperRepository.BakedWallpaper?
    ) {
        if (result == null) {
            if (gen == requestGen) {
                pendingBaseKey = null
                pendingPersist = false
                pendingAdvance = false
            }
            return
        }
        if (!alive || gen != requestGen) {
            if (!result.bitmap.isRecycled) result.bitmap.recycle()
            return
        }
        val shouldPersist = pendingPersist || !resumed
        pendingBaseKey = null
        pendingPersist = false
        pendingAdvance = false
        appliedKey = reqKey
        appliedWasFallback = result.isFallback
        lastNightActive = reqKey.nightActive
        store.recordWallpaperIndex(reqKey.source, result.resolvedIndex, persistImmediately = shouldPersist)
        onWallpaperReady(result.bitmap, result.caption)
    }

    private fun buildBaseKey(): WpRequestKey {
        val ap = state.appearance
        val permRelevant = ap.wallpaperSource.requiresMediaPermission()
        val hasPerm = permRelevant && WallpaperRepository.hasMediaPermission(appContext)
        val nightActive = isNightNow()
        return WpRequestKey(
            source = ap.wallpaperSource,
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
        mainHandler.removeCallbacks(rotateTask)
        val min = state.appearance.wallpaperIntervalMin
        if (!resumed || !alive || min <= 0) return
        mainHandler.postDelayed(rotateTask, min * 60_000L)
    }

    private fun maybeRefreshDailyOnline() {
        if (state.appearance.wallpaperSource != WallpaperSource.ONLINE_DAILY) return
        netRunner {
            val changed = OnlineWallpaperProvider.refreshIfDue(appContext)
            if (changed) {
                mainHandler.post {
                    if (alive && resumed && state.appearance.wallpaperSource == WallpaperSource.ONLINE_DAILY) {
                        requestIfNeeded(advance = false, persistImmediately = false, forceReload = true)
                    }
                }
            }
        }
    }
}
