package com.will.ambienthome.model

import java.util.Locale

/**
 * Чистая логика «Ночного кино-режима» (Ambient Home 3.2.2):
 * расписание с переходом через полночь (например, 22:00–07:00), авто-режим «По закату / рассвету»
 * по уже полученным солнечным данным Open-Meteo с автоматическим резервом на часы, ручной тумблер,
 * расчёт затемнения обоев, тёплого янтарного оттенка и приглушённой яркости часов.
 */
object NightSchedule {

    private const val WARM_AMBER_TINT_ARGB: Int = 0x38FF8C2E
    private const val NIGHT_CLOCK_ALPHA: Int = 184
    private const val DAY_CLOCK_ALPHA: Int = 245
    private const val MIN_DAY_DIM: Int = 0
    private const val MAX_DAY_DIM: Int = 70
    private const val MIN_NIGHT_DIM: Int = 30
    private const val MAX_NIGHT_DIM: Int = 82

    fun parseSolarMinuteOfDay(raw: String?): Int {
        val hm = WeatherTimeCodec.extractIsoTime(raw)
        if (hm.length != 5 || hm[2] != ':') return NightConfig.UNSET_SOLAR_MIN
        val h = (hm[0] - '0') * 10 + (hm[1] - '0')
        val m = (hm[3] - '0') * 10 + (hm[4] - '0')
        return if (h in 0..23 && m in 0..59) h * 60 + m else NightConfig.UNSET_SOLAR_MIN
    }

    fun withSolarTimes(config: NightConfig, sunrise: String?, sunset: String?): NightConfig {
        val sr = parseSolarMinuteOfDay(sunrise)
        val ss = parseSolarMinuteOfDay(sunset)
        return if (sr in 0..1439 && ss in 0..1439 && sr != ss) {
            config.copy(sunriseMin = sr, sunsetMin = ss)
        } else {
            config
        }
    }

    fun isNightActive(hour: Int, minute: Int, config: NightConfig): Boolean =
        isNightActive(hour, minute, config, config.sunriseMin, config.sunsetMin)

    fun isNightActive(hour: Int, minute: Int, config: NightConfig, sunriseIso: String?, sunsetIso: String?): Boolean {
        val sr = parseSolarMinuteOfDay(sunriseIso)
        val ss = parseSolarMinuteOfDay(sunsetIso)
        val valid = sr in 0..1439 && ss in 0..1439 && sr != ss
        return isNightActive(
            hour,
            minute,
            config,
            if (valid) sr else NightConfig.UNSET_SOLAR_MIN,
            if (valid) ss else NightConfig.UNSET_SOLAR_MIN
        )
    }

    fun isNightActive(hour: Int, minute: Int, config: NightConfig, sunriseMin: Int, sunsetMin: Int): Boolean {
        return when (config.mode) {
            NightMode.ON -> true
            NightMode.OFF -> false
            NightMode.AUTO -> {
                if (config.useSunSchedule && sunriseMin in 0..1439 && sunsetMin in 0..1439 && sunriseMin != sunsetMin) {
                    isWithinMinuteWindow(hour, minute, startMin = sunsetMin, endMin = sunriseMin)
                } else {
                    isWithinMinuteWindow(
                        hour,
                        minute,
                        startMin = config.startHour.coerceIn(0, 23) * 60,
                        endMin = config.endHour.coerceIn(0, 23) * 60
                    )
                }
            }
        }
    }

    fun effectiveDimPercent(baseDimPercent: Int, nightActive: Boolean, config: NightConfig): Int {
        val dayDim = baseDimPercent.coerceIn(MIN_DAY_DIM, MAX_DAY_DIM)
        if (!nightActive) return dayDim
        val target = config.nightDimPercent.coerceIn(MIN_NIGHT_DIM, MAX_NIGHT_DIM)
        return maxOf(dayDim, target)
    }

    fun warmTintColor(nightActive: Boolean): Int =
        if (nightActive) WARM_AMBER_TINT_ARGB else 0

    fun clockLuminanceAlpha(nightActive: Boolean): Int =
        if (nightActive) NIGHT_CLOCK_ALPHA else DAY_CLOCK_ALPHA

    fun formatSchedule(config: NightConfig): String {
        val s = config.startHour.coerceIn(0, 23)
        val e = config.endHour.coerceIn(0, 23)
        if (config.useSunSchedule) {
            if (config.hasSolarWindow) {
                val ss = config.sunsetMin
                val sr = config.sunriseMin
                return String.format(Locale.US, "По солнцу %02d:%02d–%02d:%02d", ss / 60, ss % 60, sr / 60, sr % 60)
            }
            return String.format(Locale.US, "По солнцу (резерв %02d:00–%02d:00)", s, e)
        }
        return String.format(Locale.US, "%02d:00–%02d:00", s, e)
    }

    fun describeStatus(config: NightConfig, nightActive: Boolean): String {
        return when (config.mode) {
            NightMode.ON -> "Вкл вручную (${config.nightDimPercent.coerceIn(MIN_NIGHT_DIM, MAX_NIGHT_DIM)}%)"
            NightMode.OFF -> "Выкл"
            NightMode.AUTO -> {
                val activeMark = if (nightActive) "активен" else "ожидание"
                "Авто ${formatSchedule(config)} ($activeMark)"
            }
        }
    }

    private fun isWithinMinuteWindow(hour: Int, minute: Int, startMin: Int, endMin: Int): Boolean {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        val start = startMin.coerceIn(0, 1439)
        val end = endMin.coerceIn(0, 1439)
        if (start == end) return false
        val now = h * 60 + m
        return if (start > end) {
            now >= start || now < end
        } else {
            now in start until end
        }
    }
}
