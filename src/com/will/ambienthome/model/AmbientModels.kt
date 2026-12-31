package com.will.ambienthome.model

/**
 * Чистые модели данных для возможностей Ambient Home 3.2.2:
 * стили часов, ночной кино-режим, погода, «Сейчас играет», таймер сна,
 * холодный автозапуск, Wake-on-LAN, USB и LAN Web-пульт.
 */

enum class AmbientClockStyle(val code: Int, val label: String) {
    THIN(0, "Тонкие"),
    CINEMA(1, "Кино"),
    MINIMAL(2, "Минимал"),
    ANALOG(3, "Аналоговые");

    companion object {
        fun fromCode(code: Int): AmbientClockStyle =
            entries.firstOrNull { it.code == code } ?: THIN

        fun next(current: AmbientClockStyle): AmbientClockStyle {
            val all = entries
            return all[(all.indexOf(current) + 1) % all.size]
        }
    }
}

enum class NightMode(val code: Int, val label: String) {
    AUTO(0, "Авто"),
    ON(1, "Вкл"),
    OFF(2, "Выкл");

    companion object {
        fun fromCode(code: Int): NightMode =
            entries.firstOrNull { it.code == code } ?: AUTO

        fun next(current: NightMode): NightMode {
            val all = entries
            return all[(all.indexOf(current) + 1) % all.size]
        }
    }
}

data class NightConfig(
    val mode: NightMode = NightMode.AUTO,
    val startHour: Int = DEFAULT_START_HOUR,
    val endHour: Int = DEFAULT_END_HOUR,
    val nightDimPercent: Int = DEFAULT_NIGHT_DIM,
    val useSunSchedule: Boolean = false,
    val sunriseMin: Int = UNSET_SOLAR_MIN,
    val sunsetMin: Int = UNSET_SOLAR_MIN
) {
    val hasSolarWindow: Boolean
        get() = sunriseMin in 0..1439 && sunsetMin in 0..1439 && sunriseMin != sunsetMin

    companion object {
        const val DEFAULT_START_HOUR = 22
        const val DEFAULT_END_HOUR = 7
        const val DEFAULT_NIGHT_DIM = 55
        const val UNSET_SOLAR_MIN = -1
        val NIGHT_DIM_PRESETS: IntArray = intArrayOf(30, 40, 50, 55, 68, 82)
    }
}

enum class WeatherIcon(val code: Int) {
    CLEAR(0),
    PARTLY_CLOUDY(1),
    CLOUDY(2),
    FOG(3),
    RAIN(4),
    SNOW(5),
    STORM(6)
}

data class WeatherConfig(
    val cityName: String = "",
    val latitude: Double = Double.NaN,
    val longitude: Double = Double.NaN
) {
    val isConfigured: Boolean
        get() = !WebRemoteProtocol.hasForbiddenTextChar(cityName) &&
            cityName.any { ch -> ch > ' ' && !ch.isWhitespace() && !ch.isSurrogate() } &&
            latitude.isFinite() && longitude.isFinite() &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0
}

data class HourlyForecast(
    val hourLabel: String,
    val tempC: Int,
    val icon: WeatherIcon,
    val isDay: Boolean = true,
    val precipProb: Int = -1
)

data class DailyForecast(
    val dayLabel: String,
    val tempMinC: Int,
    val tempMaxC: Int,
    val icon: WeatherIcon,
    val condition: String,
    val precipProb: Int = -1
)

data class WeatherSnapshot(
    val cityName: String,
    val tempC: Int,
    val feelsLikeC: Int,
    val windKmh: Int,
    val icon: WeatherIcon,
    val condition: String,
    val hourly: List<HourlyForecast> = emptyList(),
    val daily: List<DailyForecast> = emptyList(),
    val fetchedAtMs: Long = 0L,
    val isDay: Boolean = true,
    val humidityPct: Int = -1,
    val precipProb: Int = -1,
    val sunrise: String = "",
    val sunset: String = ""
) {
    val pillTempText: String = if (tempC > 0) "+${tempC}°" else "${tempC}°"

    val ambientSummary: String = if (condition.isBlank()) {
        pillTempText
    } else {
        "$pillTempText · ${condition.trim()}"
    }

    companion object {
        const val OPEN_METEO_ATTRIBUTION: String =
            "Weather data by Open-Meteo.com (CC BY 4.0 · https://creativecommons.org/licenses/by/4.0/) · Free API for non-commercial use (<10,000 calls/day)"
    }
}

data class CityPreset(
    val name: String,
    val region: String,
    val lat: Double,
    val lon: Double
)

data class NowPlayingState(
    val packageName: String,
    val appLabel: String,
    val title: String,
    val artist: String,
    val isPlaying: Boolean
) {
    val displayTitle: String = when {
        title.isNotBlank() -> title.trim()
        appLabel.isNotBlank() -> appLabel.trim()
        else -> ""
    }

    val displaySubtitle: String = when {
        artist.isNotBlank() && appLabel.isNotBlank() -> "${artist.trim()} · ${appLabel.trim()}"
        artist.isNotBlank() -> artist.trim()
        title.isNotBlank() && appLabel.isNotBlank() -> appLabel.trim()
        else -> ""
    }
}

data class SleepTimerState(
    val active: Boolean = false,
    val remainingSec: Int = 0,
    val warningActive: Boolean = false
) {
    val badgeText: String = when {
        !active || remainingSec <= 0 -> ""
        remainingSec <= 60 -> "${remainingSec}с"
        else -> "${(remainingSec.toLong() + 59L) / 60L}м"
    }
}

data class BootAutoLaunchConfig(
    val enabled: Boolean = false,
    val packageName: String = "",
    val lastHandledBootId: String = ""
)

data class WolTarget(
    val name: String = DEFAULT_NAME,
    val mac: String = "",
    val broadcastIp: String = DEFAULT_BROADCAST
) {
    val isConfigured: Boolean
        get() = CustomShortcuts.isValidMac(mac)

    companion object {
        const val DEFAULT_NAME = "Включить ПК (WOL)"
        const val DEFAULT_BROADCAST = CustomShortcuts.DEFAULT_BROADCAST
    }
}

data class WebRemoteConfig(
    val enabled: Boolean = true,
    val port: Int = DEFAULT_PORT,
    val pin: String = ""
) {
    companion object {
        const val DEFAULT_PORT = 8765
    }
}

data class UsbVolumeInfo(
    val id: String,
    val label: String
)

class DailyWallpaperMeta(
    val url: String,
    val caption: String,
    val dateKey: String
)

data class AmbientOverlayData(
    val clockStyle: AmbientClockStyle = AmbientClockStyle.THIN,
    val showClock: Boolean = true,
    val nightActive: Boolean = false,
    val blackout: Boolean = false,
    val weatherSummary: String = "",
    val sleepBadge: String = "",
    val caption: String = "",
    val nowPlayingLine: String = "",
    val weatherIcon: WeatherIcon? = null,
    val weatherIsDay: Boolean = true
)

/**
 * Чистый расчёт геометрии Ambient-часов и метаданных (4-corner hop + минутный дрейф)
 * с жёсткой гарантией safe-zone на 720p / 1080p / 4K для всех 4 стилей (100% JVM-тестируемый).
 */
data class AmbientClockLayout(
    val corner: Int,
    val rightAligned: Boolean,
    val topAnchored: Boolean,
    val u: Float,
    val anchorX: Float,
    val anchorY: Float,
    val analogRadius: Float,
    val analogCx: Float,
    val analogCy: Float,
    val subY: Float,
    val nowPlayingY: Float,
    val maxTextWidth: Float
) {
    companion object {
        fun compute(canvasW: Float, canvasH: Float, tickCount: Int, style: AmbientClockStyle): AmbientClockLayout {
            val safeW = if (canvasW.isFinite() && canvasW > 0f) canvasW.coerceIn(1f, 1e6f) else 1920f
            val safeH = if (canvasH.isFinite() && canvasH > 0f) canvasH.coerceIn(1f, 1e6f) else 1080f
            val safeTick = tickCount.coerceAtLeast(0)
            val u = minOf(safeH / 1080f, safeW / 1280f)
            val corner = (safeTick / 15) % 4
            val driftX = (kotlin.math.sin(safeTick * 0.45) * 24.0).toFloat() * u
            val driftY = (kotlin.math.cos(safeTick * 0.35) * 18.0).toFloat() * u
            val rightAligned = corner == 2 || corner == 3
            val topAnchored = corner == 1 || corner == 2
            val anchorX = (if (rightAligned) safeW - 96f * u else 96f * u) + driftX
            val anchorY = (if (topAnchored) 232f * u else safeH - 220f * u) + driftY
            val radius = 84f * u
            val analogCx = if (rightAligned) anchorX - radius else anchorX + radius
            val analogCy = anchorY - 76f * u
            val subY = when (style) {
                AmbientClockStyle.THIN -> anchorY + 92f * u
                AmbientClockStyle.CINEMA -> anchorY + 98f * u
                AmbientClockStyle.MINIMAL -> anchorY + 78f * u
                AmbientClockStyle.ANALOG -> analogCy + radius + 74f * u
            }
            val availW = (if (rightAligned) anchorX - 64f * u else safeW - anchorX - 64f * u)
                .coerceAtLeast(240f * u)
            return AmbientClockLayout(
                corner = corner,
                rightAligned = rightAligned,
                topAnchored = topAnchored,
                u = u,
                anchorX = anchorX,
                anchorY = anchorY,
                analogRadius = radius,
                analogCx = analogCx,
                analogCy = analogCy,
                subY = subY,
                nowPlayingY = subY + 34f * u,
                maxTextWidth = minOf(availW, safeW * 0.58f)
            )
        }
    }
}

class QuickControlState(
    val nightLabel: String,
    val sleepLabel: String,
    val webRemoteEnabled: Boolean,
    val webRemoteUrl: String,
    val webRemotePin: String,
    val usbVolumes: List<UsbVolumeInfo>,
    val wallpaperLocked: Boolean = false,
    val canSaveDailyToCustom: Boolean = false,
    val webRemoteError: String = ""
)

/** Overflow- and clock-regression-safe monotonic window checks shared across data & lifecycle policies. */
internal object MonotonicWindow {
    const val BLACKOUT_TTL_MS = 5_000L

    /** Closed interval check: 0 <= (nowElapsedMs - armedAtMs) <= ttlMs without signed-subtraction wrap. */
    fun isFresh(armedAtMs: Long, nowElapsedMs: Long, ttlMs: Long = BLACKOUT_TTL_MS): Boolean {
        if (armedAtMs == Long.MIN_VALUE || ttlMs < 0L || nowElapsedMs < armedAtMs) return false
        val limit = if (armedAtMs > Long.MAX_VALUE - ttlMs) Long.MAX_VALUE else armedAtMs + ttlMs
        return nowElapsedMs <= limit
    }

    /** Half-open interval check: 0 <= (nowElapsedMs - armedAtMs) < ttlMs without signed-subtraction wrap. */
    fun isWithinHalfOpen(armedAtMs: Long, nowElapsedMs: Long, ttlMs: Long): Boolean {
        if (armedAtMs == Long.MIN_VALUE || ttlMs <= 0L || nowElapsedMs < armedAtMs) return false
        if (armedAtMs > Long.MAX_VALUE - ttlMs) return true
        return nowElapsedMs < armedAtMs + ttlMs
    }
}

/** Pure media session playback-state and transport-routing policy (0 Android SDK deps, JVM-testable). */
internal object MediaRoutingPolicy {
    private const val STATE_PAUSED = 2
    private const val STATE_PLAYING = 3
    private const val STATE_FAST_FORWARDING = 4
    private const val STATE_REWINDING = 5
    private const val STATE_BUFFERING = 6
    private const val STATE_ERROR = 7
    private const val STATE_CONNECTING = 8
    private const val STATE_SKIPPING_TO_PREVIOUS = 9
    private const val STATE_SKIPPING_TO_NEXT = 10
    private const val STATE_SKIPPING_TO_QUEUE_ITEM = 11

    private const val KEYCODE_MEDIA_PLAY_PAUSE = 85
    private const val KEYCODE_MEDIA_STOP = 86
    private const val KEYCODE_MEDIA_NEXT = 87
    private const val KEYCODE_MEDIA_PREVIOUS = 88
    private const val KEYCODE_MEDIA_REWIND = 89
    private const val KEYCODE_MEDIA_FAST_FORWARD = 90
    private const val KEYCODE_MEDIA_PLAY = 126
    private const val KEYCODE_MEDIA_PAUSE = 127

    fun isPlayingState(state: Int?): Boolean = when (state) {
        STATE_PLAYING,
        STATE_BUFFERING,
        STATE_CONNECTING,
        STATE_FAST_FORWARDING,
        STATE_REWINDING,
        STATE_SKIPPING_TO_NEXT,
        STATE_SKIPPING_TO_PREVIOUS,
        STATE_SKIPPING_TO_QUEUE_ITEM -> true
        else -> false
    }

    fun isResumableState(state: Int?): Boolean = state == STATE_PAUSED

    fun decideTransportOp(action: String, playbackState: Int?): String {
        if (playbackState == null || playbackState == STATE_ERROR) return ""
        val playing = isPlayingState(playbackState)
        return when (action) {
            "media_pause" -> if (playbackState == STATE_PAUSED) "noop" else "pause"
            "media_play" -> if (playing) "noop" else "play"
            "media_play_pause" -> if (playing) "pause" else "play"
            "media_next" -> "next"
            "media_prev" -> "prev"
            "media_rewind" -> "rewind"
            "media_ff" -> "ff"
            "media_stop" -> "stop"
            else -> ""
        }
    }

    fun fallbackMediaKeyCode(action: String): Int? = when (action) {
        "media_play" -> KEYCODE_MEDIA_PLAY
        "media_pause" -> KEYCODE_MEDIA_PAUSE
        "media_play_pause" -> KEYCODE_MEDIA_PLAY_PAUSE
        "media_next" -> KEYCODE_MEDIA_NEXT
        "media_prev" -> KEYCODE_MEDIA_PREVIOUS
        "media_rewind" -> KEYCODE_MEDIA_REWIND
        "media_ff" -> KEYCODE_MEDIA_FAST_FORWARD
        "media_stop" -> KEYCODE_MEDIA_STOP
        else -> null
    }

    fun rankCandidateIndices(
        states: List<Int?>,
        titles: List<String?>,
        packages: List<String?>,
        excludeIdx: Int,
        sanitizePkg: (String?) -> String,
        sanitizeTitle: (String?) -> String
    ): List<Int> {
        val n = minOf(states.size, titles.size, packages.size)
        val out = ArrayList<Int>(n)
        for (i in 0 until n) {
            if (i == excludeIdx || sanitizePkg(packages[i]).isEmpty()) continue
            if (isPlayingState(states[i])) out.add(i)
        }
        for (i in 0 until n) {
            if (i == excludeIdx || sanitizePkg(packages[i]).isEmpty()) continue
            if (isResumableState(states[i]) && sanitizeTitle(titles[i]).isNotEmpty()) out.add(i)
        }
        return out
    }
}

/** Pure sleep-timer arithmetic & deadline classification (0 Android SDK deps, JVM-testable). */
internal object SleepTimerPolicy {
    fun saturatingAdd(a: Long, b: Long): Long =
        if (b >= 0L) { if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b }
        else { if (a < Long.MIN_VALUE - b) Long.MIN_VALUE else a + b }

    fun saturatingSubPositive(dl: Long, now: Long): Long =
        if (dl <= now) 0L else if (now < 0L && dl > Long.MAX_VALUE + now) Long.MAX_VALUE else dl - now

    fun remainingSeconds(remMs: Long): Int =
        if (remMs <= 0L) 0 else ((remMs - 1L) / 1000L + 1L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

    fun computeSnoozeTargetMinutes(active: Boolean, remainingSec: Int, addMinutes: Int): Int =
        ((if (active && remainingSec > 0) (remainingSec.toLong() + 59L) / 60L else 0L).coerceAtMost(240L) +
            addMinutes.toLong().coerceIn(1L, 240L)).coerceIn(1L, 240L).toInt()

    fun nextTickDelayMs(remMs: Long): Long = when {
        remMs <= 0L -> 0L
        remMs <= 60_000L -> (remMs % 1000L).let { if (it == 0L) 1000L else it } + 25L
        else -> ((remMs % 60_000L).let { if (it == 0L) 60_000L else it } + 50L).coerceAtLeast(200L)
    }

    fun isTooEarly(nowMs: Long, deadlineMs: Long, tolMs: Long): Boolean =
        tolMs.coerceAtLeast(0L).let { t -> nowMs < deadlineMs && nowMs <= Long.MAX_VALUE - t && nowMs + t < deadlineMs }

    fun isExpiredPastGrace(nowMs: Long, deadlineMs: Long, graceMs: Long): Boolean =
        graceMs.coerceAtLeast(0L).let { g -> nowMs > deadlineMs && deadlineMs <= Long.MAX_VALUE - g && nowMs > deadlineMs + g }

    fun resolveSafeSleepFifo(dir: java.io.File?, fifoName: String): java.io.File? = try {
        if (dir == null || fifoName.isEmpty() || fifoName == "." || fifoName == ".." ||
            fifoName.indexOf('/') >= 0 || fifoName.indexOf('\\') >= 0 || fifoName.indexOf(':') >= 0 ||
            fifoName.indexOf('\u0000') >= 0 || WebRemoteProtocol.hasForbiddenTextChar(fifoName)
        ) null else {
            val dp = dir.toPath()
            if (WebRemoteProtocol.isSymlinkOrJunctionPath(dp) ||
                !java.nio.file.Files.isDirectory(dp, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            ) null else {
                val normDir = dp.toAbsolutePath().normalize()
                val resolved = normDir.resolve(fifoName).normalize()
                if (resolved.parent != normDir || resolved.fileName?.toString() != fifoName ||
                    WebRemoteProtocol.isSymlinkOrJunctionPath(resolved) ||
                    resolved.toFile().parentFile?.canonicalPath != dir.canonicalPath
                ) null else resolved.toFile()
            }
        }
    } catch (_: Throwable) { null }

    fun precheckSleepFifo(fifo: java.io.File): String? = try {
        if (fifo.path.indexOf('\u0000') >= 0) "bridge_io_error"
        else {
            val p = fifo.toPath()
            if (!java.nio.file.Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) "bridge_fifo_missing"
            else if (WebRemoteProtocol.isSymlinkPath(p) || java.nio.file.Files.isSymbolicLink(p) ||
                java.nio.file.Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
                java.nio.file.Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            ) "bridge_not_fifo" else null
        }
    } catch (_: SecurityException) {
        "bridge_permission_denied"
    } catch (_: java.nio.file.AccessDeniedException) {
        "bridge_permission_denied"
    } catch (_: Throwable) {
        "bridge_io_error"
    }
}

/** Локализованные русские подписи секций и dot-путей схемы бэкапа (0 зависимостей, чистый DAG). */
internal object BackupLabelsRu {
    val KNOWN_SECTION_KEYS: Map<String, Set<String>> = mapOf(
        "appearance" to setOf("homeMode", "wallpaperSource", "wallpaperIntervalMin", "dimPercent", "showClock", "ambientTimeoutMin", "clockStyle", "wallpaperLocked", "dockPinnedOnly"),
        "layout" to setOf("pinnedPackages", "dockOrder", "hiddenPackages"),
        "night" to setOf("mode", "startHour", "endHour", "nightDimPercent", "useSunSchedule"),
        "sleep" to setOf("hdmiOff"),
        "weather" to setOf("cityName", "latitude", "longitude"),
        "bootAutoLaunch" to setOf("enabled", "packageName"),
        "wol" to setOf("name", "mac", "broadcastIp"),
        "webRemote" to setOf("enabled", "port")
    )

    private val SECTION_LABELS_RU: Map<String, String> = mapOf(
        "appearance" to "Оформление", "layout" to "Приложения и док", "night" to "Ночной режим",
        "sleep" to "Таймер сна", "weather" to "Погода", "bootAutoLaunch" to "Автозапуск",
        "wol" to "Включение ПК (WoL)", "webRemote" to "LAN Web-пульт"
    )

    private val FIELD_LABELS_RU: Map<String, String> = mapOf(
        "appearance.homeMode" to "Режим главного экрана",
        "appearance.wallpaperSource" to "Источник обоев",
        "appearance.clockStyle" to "Стиль часов заставки",
        "appearance.wallpaperIntervalMin" to "Интервал смены обоев",
        "appearance.dimPercent" to "Затемнение обоев",
        "appearance.ambientTimeoutMin" to "Таймер заставки",
        "appearance.showClock" to "Часы на главном экране",
        "appearance.wallpaperLocked" to "Фиксация обоев",
        "appearance.dockPinnedOnly" to "Только избранные в доке",
        "layout.pinnedPackages" to "Избранные приложения",
        "layout.dockOrder" to "Порядок приложений в доке",
        "layout.hiddenPackages" to "Скрытые приложения",
        "night.mode" to "Ночной кино-режим",
        "night.startHour" to "Начало ночного режима",
        "night.endHour" to "Конец ночного режима",
        "night.nightDimPercent" to "Ночное затемнение",
        "night.useSunSchedule" to "Ночной режим по закату/рассвету",
        "sleep.hdmiOff" to "Гашение HDMI по таймеру сна",
        "weather.cityName" to "Город погоды",
        "weather.latitude" to "Широта погоды",
        "weather.longitude" to "Долгота погоды",
        "bootAutoLaunch.enabled" to "Холодный автозапуск",
        "bootAutoLaunch.packageName" to "Приложение автозапуска",
        "wol.name" to "Имя ПК (WoL)",
        "wol.mac" to "MAC-адрес ПК (WoL)",
        "wol.broadcastIp" to "Широковещательный IP (WoL)",
        "webRemote.enabled" to "Состояние LAN Web-пульта",
        "webRemote.port" to "Порт LAN Web-пульта"
    )

    fun localizeSectionKey(key: String): String = SECTION_LABELS_RU[key] ?: key
    fun localizeWarningPath(path: String): String = FIELD_LABELS_RU[path] ?: SECTION_LABELS_RU[path] ?: path
    fun localizeWarnings(warnings: List<String>): List<String> = warnings.map(::localizeWarningPath)
}
