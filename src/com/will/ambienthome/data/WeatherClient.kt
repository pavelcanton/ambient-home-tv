package com.will.ambienthome.data

import com.will.ambienthome.model.APP_VERSION
import com.will.ambienthome.model.CityPreset
import com.will.ambienthome.model.DailyForecast
import com.will.ambienthome.model.HourlyForecast
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.WallpaperWeatherHelpers
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WeatherForecastMeta
import com.will.ambienthome.model.WeatherIcon
import com.will.ambienthome.model.WeatherSnapshot
import com.will.ambienthome.model.WeatherTimeCodec
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.roundToInt

/**
 * Клиент погоды Open-Meteo (без API-ключа, атомарный RAM-кэш, 0 Б на eMMC).
 * Обновляет прогноз не чаще раза в 45 мин по монотонным часам только при активном HOME.
 */
object WeatherClient {

    private const val TAG = "AmbientHome"
    const val REFRESH_TTL_MS = 45L * 60L * 1000L
    const val OPEN_METEO_LICENSE_URI = "https://creativecommons.org/licenses/by/4.0/"
    const val OPEN_METEO_ATTRIBUTION_TEXT =
        "Weather data by Open-Meteo.com (https://open-meteo.com/) under CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/) — Free API for non-commercial use (<10,000 calls/day)."
    internal const val FAILURE_BACKOFF_MS = 15L * 60L * 1000L
    private const val MAX_CACHED_CITIES = 8
    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 7000
    private const val TOTAL_TIMEOUT_MS = 12_000L
    internal const val GEOCODE_TOTAL_TIMEOUT_MS = 10_000L
    private const val MAX_GEOCODING_RESULTS = 20
    private const val MAX_DAILY_SCAN = 16
    private const val MAX_DAILY_ITEMS = 4
    private const val THREE_HOURS_MS = 3L * 3_600_000L
    private const val MIN_EPOCH_SEC = -62_135_596_800L // 0001-01-01
    private const val MAX_EPOCH_SEC = 253_402_300_799L // 9999-12-31
    private val ALLOWED_HOSTS = setOf("api.open-meteo.com", "geocoding-api.open-meteo.com")

    class CitySearchResult(val results: List<CityPreset>, val networkError: Boolean)

    enum class ForecastFailureReason(val userMessageRu: String) {
        NONE(""),
        NOT_CONFIGURED("Город погоды не выбран"),
        BACKOFF("Обновление погоды временно на паузе — попробуйте чуть позже"),
        NETWORK("Не удалось обновить погоду — нет ответа от сервера"),
        PARSE("Сервер погоды вернул некорректные данные"),
        CANCELLED("Обновление погоды прервано")
    }

    class ForecastFetchResult(
        val snapshot: WeatherSnapshot?,
        val isFresh: Boolean,
        val fromCache: Boolean = false,
        val failureReason: ForecastFailureReason = ForecastFailureReason.NONE
    ) {
        val errorMessageRu: String get() = failureReason.userMessageRu
    }

    private class CachedEntry(val cityKey: String, val snapshot: WeatherSnapshot, val fetchedElapsedMs: Long)
    private class FailureEntry(val cityKey: String, val elapsedMs: Long)
    private class ParsedDailyBundle(
        val items: List<DailyForecast>,
        val isoDates: List<String>,
        val sunTimes: Map<String, Pair<String, String>>,
        val todayPrecipProb: Int?
    )
    private class CityFlight { val lock = ReentrantLock(); val waiters = AtomicInteger(0) }

    val RU_CITY_PRESETS: List<CityPreset> = listOf(
        CityPreset("Москва", "Россия", 55.7558, 37.6173),
        CityPreset("Санкт-Петербург", "Россия", 59.9343, 30.3351),
        CityPreset("Новосибирск", "Россия", 55.0084, 82.9357),
        CityPreset("Красноярск", "Россия", 56.0153, 92.8932),
        CityPreset("Екатеринбург", "Россия", 56.8389, 60.6057),
        CityPreset("Казань", "Россия", 55.7961, 49.1064),
        CityPreset("Нижний Новгород", "Россия", 56.2965, 43.9361),
        CityPreset("Самара", "Россия", 53.1959, 50.1002)
    )

    private val stateLock = Any()
    private val cityFlights = ConcurrentHashMap<String, CityFlight>()
    private val clearGen = AtomicLong(0L)
    private val cachedEntries = object : LinkedHashMap<String, CachedEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEntry>?): Boolean = size > MAX_CACHED_CITIES
    }
    private val failureEntries = object : LinkedHashMap<String, FailureEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FailureEntry>?): Boolean = size > MAX_CACHED_CITIES
    }
    @Volatile internal var elapsedClockMs: () -> Long = { safeElapsedMs() }
    @Volatile internal var wallClockMs: () -> Long = { System.currentTimeMillis() }

    fun getCached(config: WeatherConfig): WeatherSnapshot? {
        if (!config.isConfigured) return null
        val entry = synchronized(stateLock) { cachedEntries[cityKey(config)] } ?: return null
        return WeatherTimeCodec.resolveDynamicSnapshot(entry.snapshot, wallClockMs())
    }

    private fun isCacheFresh(config: WeatherConfig, nowElapsedMs: Long): Boolean {
        val entry = synchronized(stateLock) { cachedEntries[cityKey(config)] } ?: return false
        return (nowElapsedMs - entry.fetchedElapsedMs) in 0L until REFRESH_TTL_MS
    }

    fun isStale(config: WeatherConfig, nowElapsedMs: Long = elapsedClockMs()): Boolean {
        if (!config.isConfigured) return true
        if (isCacheFresh(config, nowElapsedMs)) return false
        if (isInFailureBackoff(config, nowElapsedMs)) return false
        return true
    }

    fun fetchForecast(config: WeatherConfig, force: Boolean = false): WeatherSnapshot? =
        fetchForecastDetailed(config, force).snapshot

    fun fetchForecastDetailed(config: WeatherConfig, force: Boolean = false): ForecastFetchResult =
        fetchForecastDetailedWith(config, force, ::httpGet)

    internal fun fetchForecastWith(
        config: WeatherConfig,
        force: Boolean = false,
        fetcher: (String) -> String?
    ): WeatherSnapshot? = fetchForecastDetailedWith(config, force, fetcher).snapshot

    private fun acquireCityFlight(key: String): CityFlight =
        cityFlights.compute(key) { _, cur -> (cur ?: CityFlight()).also { it.waiters.incrementAndGet() } }!!

    private fun releaseCityFlight(key: String, flight: CityFlight) {
        cityFlights.computeIfPresent(key) { _, cur ->
            if (cur === flight && cur.waiters.decrementAndGet() <= 0) null else cur
        }
    }

    internal fun fetchForecastDetailedWith(
        config: WeatherConfig,
        force: Boolean = false,
        fetcher: (String) -> String?
    ): ForecastFetchResult {
        if (!config.isConfigured) {
            return ForecastFetchResult(null, isFresh = false, fromCache = false, failureReason = ForecastFailureReason.NOT_CONFIGURED)
        }
        val key = cityKey(config)
        val flight = acquireCityFlight(key)
        var locked = false
        try {
            try {
                flight.lock.lockInterruptibly()
                locked = true
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                val cached = getCached(config)
                return ForecastFetchResult(cached, isFresh = false, fromCache = cached != null, failureReason = ForecastFailureReason.CANCELLED)
            }
            val genBefore: Long
            val cached: WeatherSnapshot?
            synchronized(stateLock) {
                cached = getCached(config)
                if (Thread.currentThread().isInterrupted) {
                    return ForecastFetchResult(cached, isFresh = false, fromCache = cached != null, failureReason = ForecastFailureReason.CANCELLED)
                }
                val now = elapsedClockMs()
                if (!force) {
                    if (isCacheFresh(config, now)) {
                        return ForecastFetchResult(cached, isFresh = false, fromCache = cached != null, failureReason = ForecastFailureReason.NONE)
                    }
                    if (isInFailureBackoff(config, now)) {
                        return ForecastFetchResult(cached, isFresh = false, fromCache = cached != null, failureReason = ForecastFailureReason.BACKOFF)
                    }
                }
                genBefore = clearGen.get()
            }

            val url = String.format(
                Locale.US,
                "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f" +
                    "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m,is_day,relative_humidity_2m" +
                    "&hourly=temperature_2m,weather_code,is_day,precipitation_probability" +
                    "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,sunrise,sunset" +
                    "&forecast_days=4&timezone=auto&timeformat=unixtime",
                config.latitude,
                config.longitude
            )
            // Blocking HTTP I/O runs strictly outside stateLock with per-city interruptible lock!
            val body = fetcher(url)
            if (Thread.currentThread().isInterrupted) {
                return ForecastFetchResult(cached, isFresh = false, fromCache = cached != null, failureReason = ForecastFailureReason.CANCELLED)
            }
            if (body == null) {
                synchronized(stateLock) {
                    if (clearGen.get() == genBefore) failureEntries[key] = FailureEntry(key, elapsedClockMs())
                }
                return ForecastFetchResult(cached, isFresh = false, fromCache = cached != null, failureReason = ForecastFailureReason.NETWORK)
            }
            val parsed = parseForecastJson(body, config.cityName, wallClockMs())
            if (parsed == null) {
                synchronized(stateLock) {
                    if (clearGen.get() == genBefore) failureEntries[key] = FailureEntry(key, elapsedClockMs())
                }
                return ForecastFetchResult(cached, isFresh = false, fromCache = cached != null, failureReason = ForecastFailureReason.PARSE)
            }
            synchronized(stateLock) {
                if (clearGen.get() == genBefore) {
                    cachedEntries[key] = CachedEntry(key, parsed, elapsedClockMs())
                    failureEntries.remove(key)
                }
            }
            return ForecastFetchResult(parsed, isFresh = true, fromCache = false, failureReason = ForecastFailureReason.NONE)
        } finally {
            if (locked) flight.lock.unlock()
            releaseCityFlight(key, flight)
        }
    }

    internal fun isInFailureBackoff(config: WeatherConfig, nowElapsedMs: Long = elapsedClockMs()): Boolean {
        val fail = synchronized(stateLock) { failureEntries[cityKey(config)] } ?: return false
        return (nowElapsedMs - fail.elapsedMs) in 0L until FAILURE_BACKOFF_MS
    }

    fun searchCityDetailed(query: String): CitySearchResult =
        searchCityDetailedWith(query) { u -> httpGetFrom(u, connectTimeoutMs = 4500, readTimeoutMs = 5500, totalTimeoutMs = GEOCODE_TOTAL_TIMEOUT_MS) }

    internal fun searchCityDetailedWith(query: String, fetcher: (String) -> String?): CitySearchResult {
        if (Thread.currentThread().isInterrupted) return CitySearchResult(emptyList(), networkError = false)
        val clean = LauncherStore.sanitizeTextField(query, 64)
        if (clean.length < 2) return CitySearchResult(emptyList(), networkError = false)
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val url = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=6&language=ru&format=json"
        val body = fetcher(url)
        if (Thread.currentThread().isInterrupted) return CitySearchResult(emptyList(), networkError = false)
        if (body == null) return CitySearchResult(emptyList(), networkError = true)
        val parsed = parseGeocodingJsonStrict(body) ?: return CitySearchResult(emptyList(), networkError = true)
        return CitySearchResult(parsed, networkError = false)
    }

    private fun asEpochSeconds(raw: Any?): Long? = when (raw) {
        is Long -> raw.takeIf { it in MIN_EPOCH_SEC..MAX_EPOCH_SEC }
        is Int -> raw.toLong()
        is Number -> {
            val d = raw.toDouble()
            if (d.isFinite() && d % 1.0 == 0.0 && d >= MIN_EPOCH_SEC.toDouble() && d <= MAX_EPOCH_SEC.toDouble()) d.toLong() else null
        }
        else -> null
    }

    private fun extractDateFromTimeEntry(raw: Any?, zone: ZoneId, fixedOffset: ZoneOffset?): String {
        if (raw is String) return WeatherTimeCodec.extractIsoDate(raw)
        val sec = asEpochSeconds(raw) ?: return ""
        val inst = Instant.ofEpochSecond(sec)
        val zdt = inst.atZone(zone)
        if (zdt.toLocalTime() == LocalTime.MIDNIGHT || fixedOffset == null) return zdt.toLocalDate().toString()
        val fdt = inst.atZone(fixedOffset)
        return if (fdt.toLocalTime() == LocalTime.MIDNIGHT) fdt.toLocalDate().toString() else zdt.toLocalDate().toString()
    }

    private fun extractHmFromTimeEntry(raw: Any?, zone: ZoneId): String {
        if (raw is String) return WeatherTimeCodec.extractIsoTime(raw)
        val sec = asEpochSeconds(raw) ?: return ""
        return WeatherTimeCodec.formatEpochHm(sec * 1000L, zone)
    }

    internal fun parseForecastJson(json: String, cityName: String, fetchedAtMs: Long): WeatherSnapshot? {
        val root = MiniJson.parseObject(json) ?: return null
        val current = root["current"] as? Map<*, *> ?: return null
        val rawTemp = MiniJson.asDouble(current["temperature_2m"]) ?: return null
        if (!rawTemp.isFinite() || rawTemp !in -100.0..100.0) return null
        val temp = rawTemp.roundToInt()
        val rawFeels = MiniJson.asDouble(current["apparent_temperature"])
        val feels = if (rawFeels != null && rawFeels.isFinite()) rawFeels.coerceIn(-120.0, 120.0).roundToInt() else temp
        val rawWind = MiniJson.asDouble(current["wind_speed_10m"])
        val wind = if (rawWind != null && rawWind.isFinite()) rawWind.coerceIn(0.0, 500.0).roundToInt() else 0
        val code = MiniJson.asInt(current["weather_code"]) ?: 0
        val isDay = (MiniJson.asInt(current["is_day"]) ?: 1) != 0
        val humidityPct = MiniJson.asInt(current["relative_humidity_2m"])?.coerceIn(0, 100) ?: -1
        val tzId = (root["timezone"] as? String)?.trim().orEmpty()
        val utcOffsetSec = MiniJson.asInt(root["utc_offset_seconds"])
        val zone = WeatherTimeCodec.resolveCityZone(tzId, utcOffsetSec)
        val fixedOffset = utcOffsetSec?.takeIf { it in -(18 * 3600)..(18 * 3600) }?.let { ZoneOffset.ofTotalSeconds(it) }

        val rawCurrentTime = current["time"]
        val currentEpochMs: Long?
        val currentHourFloorMs: Long?
        if (rawCurrentTime is Number) {
            val sec = asEpochSeconds(rawCurrentTime)
            currentEpochMs = sec?.times(1000L)
            currentHourFloorMs = currentEpochMs?.let {
                Instant.ofEpochMilli(it).atZone(zone).withMinute(0).withSecond(0).withNano(0).toInstant().toEpochMilli()
            }
        } else {
            val iso = (rawCurrentTime as? String).orEmpty()
            currentEpochMs = WeatherTimeCodec.parseCityEpochMs(iso, zone, exactOffsetSec = utcOffsetSec)
            currentHourFloorMs = WeatherTimeCodec.floorToLocalHourEpochMs(iso, zone, exactOffsetSec = utcOffsetSec)
        }

        val dailyMap = root["daily"] as? Map<*, *>
        val firstDailyIso = extractDateFromTimeEntry((dailyMap?.get("time") as? List<*>)?.firstOrNull(), zone, fixedOffset)
        val todayIso = if (currentEpochMs != null) {
            Instant.ofEpochMilli(currentEpochMs).atZone(zone).toLocalDate().toString()
        } else {
            WeatherTimeCodec.extractIsoDate(rawCurrentTime as? String).ifEmpty {
                if (tzId.isNotEmpty() || utcOffsetSec != null) {
                    Instant.ofEpochMilli(fetchedAtMs).atZone(zone).toLocalDate().toString()
                } else {
                    firstDailyIso
                }
            }
        }
        val (icon, cond) = mapWmoCode(code)
        val (hourly, hourlyEpochs) = parseHourlyWithEpochs(root["hourly"] as? Map<*, *>, zone, currentHourFloorMs)
        val dailyBundle = parseDailyWithMeta(dailyMap, todayIso, filterPast = currentEpochMs != null, zone = zone, fixedOffset = fixedOffset)
        val precipProb = hourly.firstOrNull()?.precipProb?.takeIf { it >= 0 }
            ?: dailyBundle.todayPrecipProb ?: -1
        val todaySun = dailyBundle.sunTimes[todayIso]
        val sunrise = todaySun?.first ?: extractHmFromTimeEntry((dailyMap?.get("sunrise") as? List<*>)?.firstOrNull(), zone)
        val sunset = todaySun?.second ?: extractHmFromTimeEntry((dailyMap?.get("sunset") as? List<*>)?.firstOrNull(), zone)
        val snap = WeatherSnapshot(
            cityName = LauncherStore.sanitizeTextField(cityName, 64),
            tempC = temp, feelsLikeC = feels, windKmh = wind, icon = icon, condition = cond,
            hourly = hourly, daily = dailyBundle.items, fetchedAtMs = fetchedAtMs,
            isDay = isDay, humidityPct = humidityPct, precipProb = precipProb,
            sunrise = sunrise, sunset = sunset
        )
        if (dailyBundle.isoDates.isNotEmpty() || hourlyEpochs.isNotEmpty() || tzId.isNotEmpty() || utcOffsetSec != null) {
            WeatherTimeCodec.attachMeta(
                snap,
                WeatherForecastMeta(
                    timezoneId = tzId,
                    utcOffsetSeconds = utcOffsetSec,
                    dailyIsoDates = dailyBundle.isoDates,
                    dailySunTimes = dailyBundle.sunTimes,
                    hourlyEpochMs = hourlyEpochs,
                    baseCityEpochMs = currentEpochMs ?: fetchedAtMs,
                    hasCurrentTime = currentEpochMs != null
                )
            )
        }
        return snap
    }

    internal fun parseGeocodingJson(json: String): List<CityPreset> =
        parseGeocodingJsonStrict(json).orEmpty()

    internal fun parseGeocodingJsonStrict(json: String): List<CityPreset>? {
        val root = MiniJson.parseObject(json) ?: return null
        if (root.containsKey("error") && root["error"] != false) return null
        val genTime = MiniJson.asDouble(root["generationtime_ms"])
        val hasValidGenTime = genTime != null && genTime >= 0.0
        if (!root.containsKey("results")) return if (hasValidGenTime) emptyList() else null
        val rawResults = root["results"]
        if (rawResults == null) return if (hasValidGenTime) emptyList() else null
        val results = rawResults as? List<*> ?: return null
        val out = ArrayList<CityPreset>(minOf(results.size, MAX_GEOCODING_RESULTS))
        for (raw in results) {
            if (out.size >= MAX_GEOCODING_RESULTS) break
            val obj = raw as? Map<*, *> ?: continue
            val name = LauncherStore.sanitizeTextField((obj["name"] as? String).orEmpty(), 64)
            val lat = MiniJson.asDouble(obj["latitude"]) ?: continue
            val lon = MiniJson.asDouble(obj["longitude"]) ?: continue
            if (name.isEmpty() || !lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) continue
            val admin = LauncherStore.sanitizeTextField((obj["admin1"] as? String).orEmpty(), 64)
            val country = LauncherStore.sanitizeTextField((obj["country"] as? String).orEmpty(), 64)
            val region = listOf(admin, country).filter { it.isNotEmpty() }.joinToString(", ")
            out.add(CityPreset(name, region, lat, lon))
        }
        return out
    }

    fun mapWmoCode(code: Int): Pair<WeatherIcon, String> = when (code) {
        0 -> WeatherIcon.CLEAR to "Ясно"
        1, 2 -> WeatherIcon.PARTLY_CLOUDY to "Переменная облачность"
        3 -> WeatherIcon.CLOUDY to "Пасмурно"
        45, 48 -> WeatherIcon.FOG to "Туман"
        51, 53, 55, 56, 57 -> WeatherIcon.RAIN to "Морось"
        61, 63, 65, 66, 67, 80, 81, 82 -> WeatherIcon.RAIN to "Дождь"
        71, 73, 75, 77, 85, 86 -> WeatherIcon.SNOW to "Снег"
        95, 96, 99 -> WeatherIcon.STORM to "Гроза"
        else -> WeatherIcon.CLOUDY to "Облачно"
    }

    internal fun clearCacheForTest() {
        synchronized(stateLock) {
            clearGen.incrementAndGet()
            cachedEntries.clear()
            failureEntries.clear()
        }
    }

    private fun parseHourlyWithEpochs(
        hourly: Map<*, *>?,
        zone: ZoneId,
        currentHourFloorMs: Long?
    ): Pair<List<HourlyForecast>, List<Long>> {
        if (hourly == null) return emptyList<HourlyForecast>() to emptyList()
        val times = hourly["time"] as? List<*> ?: return emptyList<HourlyForecast>() to emptyList()
        val temps = hourly["temperature_2m"] as? List<*> ?: return emptyList<HourlyForecast>() to emptyList()
        val codes = hourly["weather_code"] as? List<*> ?: return emptyList<HourlyForecast>() to emptyList()
        val isDays = hourly["is_day"] as? List<*>
        val precips = hourly["precipitation_probability"] as? List<*>
        val limit = minOf(times.size, temps.size, codes.size)
        if (limit <= 0) return emptyList<HourlyForecast>() to emptyList()

        val out = ArrayList<HourlyForecast>(8)
        val outEpochs = ArrayList<Long>(8)
        var prevParsedEpoch = Long.MIN_VALUE
        var nextTargetEpoch = currentHourFloorMs ?: Long.MIN_VALUE

        for (i in 0 until limit) {
            if (out.size >= 8) break
            val rawTime = times[i]
            val epochMs: Long
            val hhmm: String
            if (rawTime is Number) {
                val sec = asEpochSeconds(rawTime) ?: continue
                epochMs = sec * 1000L
                hhmm = WeatherTimeCodec.formatEpochHm(epochMs, zone)
            } else {
                val tStr = (rawTime as? String).orEmpty()
                epochMs = WeatherTimeCodec.parseCityEpochMs(tStr, zone, exactOffsetSec = null, prevEpochMs = prevParsedEpoch)
                    ?: continue
                hhmm = WeatherTimeCodec.formatEpochHm(epochMs, zone)
            }
            prevParsedEpoch = epochMs
            if (currentHourFloorMs != null && epochMs < currentHourFloorMs) continue
            if (nextTargetEpoch != Long.MIN_VALUE && epochMs < nextTargetEpoch) continue
            val rawTemp = MiniJson.asDouble(temps[i])
            if (hhmm.isEmpty() || rawTemp == null || !rawTemp.isFinite() || rawTemp !in -100.0..100.0) continue
            val code = MiniJson.asInt(codes[i]) ?: 0
            val dayFlag = (MiniJson.asInt(isDays?.getOrNull(i)) ?: 1) != 0
            val precip = MiniJson.asInt(precips?.getOrNull(i))?.coerceIn(0, 100) ?: -1
            out.add(HourlyForecast(hhmm, rawTemp.roundToInt(), mapWmoCode(code).first, dayFlag, precip))
            outEpochs.add(epochMs)
            nextTargetEpoch = epochMs + THREE_HOURS_MS
        }
        return out to outEpochs
    }

    private fun parseDailyWithMeta(
        daily: Map<*, *>?,
        todayIso: String,
        filterPast: Boolean,
        zone: ZoneId,
        fixedOffset: ZoneOffset?
    ): ParsedDailyBundle {
        if (daily == null) return ParsedDailyBundle(emptyList(), emptyList(), emptyMap(), null)
        val dates = daily["time"] as? List<*> ?: return ParsedDailyBundle(emptyList(), emptyList(), emptyMap(), null)
        val maxs = daily["temperature_2m_max"] as? List<*> ?: return ParsedDailyBundle(emptyList(), emptyList(), emptyMap(), null)
        val mins = daily["temperature_2m_min"] as? List<*> ?: return ParsedDailyBundle(emptyList(), emptyList(), emptyMap(), null)
        val codes = daily["weather_code"] as? List<*> ?: return ParsedDailyBundle(emptyList(), emptyList(), emptyMap(), null)
        val precips = daily["precipitation_probability_max"] as? List<*>
        val sunrises = daily["sunrise"] as? List<*>
        val sunsets = daily["sunset"] as? List<*>

        val todayDate = WeatherTimeCodec.parseLocalDateOrNull(todayIso)
        val sunTimes = LinkedHashMap<String, Pair<String, String>>()
        var todayPrecipProb: Int? = null
        val dateScanLimit = minOf(dates.size, MAX_DAILY_SCAN)

        for (i in 0 until dateScanLimit) {
            val iso = extractDateFromTimeEntry(dates[i], zone, fixedOffset)
            if (iso.isNotEmpty()) {
                val sr = extractHmFromTimeEntry(sunrises?.getOrNull(i), zone)
                val ss = extractHmFromTimeEntry(sunsets?.getOrNull(i), zone)
                if (sr.isNotEmpty() || ss.isNotEmpty()) sunTimes[iso] = sr to ss
                if (iso == todayIso) {
                    todayPrecipProb = MiniJson.asInt(precips?.getOrNull(i))?.coerceIn(0, 100)
                }
            } else if (i == 0 && todayPrecipProb == null) {
                todayPrecipProb = MiniJson.asInt(precips?.getOrNull(0))?.coerceIn(0, 100)
            }
        }
        if (todayPrecipProb == null && dates.isNotEmpty() && todayIso.isEmpty()) {
            todayPrecipProb = MiniJson.asInt(precips?.getOrNull(0))?.coerceIn(0, 100)
        }

        val rowScanLimit = minOf(dates.size, maxs.size, mins.size, codes.size, MAX_DAILY_SCAN)
        val out = ArrayList<DailyForecast>(MAX_DAILY_ITEMS)
        val outIsos = ArrayList<String>(MAX_DAILY_ITEMS)
        for (i in 0 until rowScanLimit) {
            if (out.size >= MAX_DAILY_ITEMS) break
            val rawDate = dates[i]
            val validIso = extractDateFromTimeEntry(rawDate, zone, fixedOffset)
            val dStr = if (rawDate is String) LauncherStore.sanitizeTextField(rawDate, 16) else validIso
            val itemDate = if (validIso.isNotEmpty()) WeatherTimeCodec.parseLocalDateOrNull(validIso) else null
            if (filterPast && itemDate != null && todayDate != null && itemDate.isBefore(todayDate)) continue
            val rawMax = MiniJson.asDouble(maxs[i]) ?: continue
            val rawMin = MiniJson.asDouble(mins[i]) ?: continue
            if (!rawMax.isFinite() || rawMax !in -100.0..100.0) continue
            if (!rawMin.isFinite() || rawMin !in -100.0..100.0) continue
            val code = MiniJson.asInt(codes[i]) ?: 0
            val (icon, cond) = mapWmoCode(code)
            val precip = MiniJson.asInt(precips?.getOrNull(i))?.coerceIn(0, 100) ?: -1
            val minI = rawMin.roundToInt()
            val maxI = rawMax.roundToInt()
            val label = if (validIso.isNotEmpty() && todayIso.isNotEmpty()) {
                WeatherTimeCodec.resolveDayLabel(validIso, todayIso, i)
            } else {
                formatDayLabel(i, dStr)
            }
            out.add(DailyForecast(label, minOf(minI, maxI), maxOf(minI, maxI), icon, cond, precip))
            outIsos.add(validIso)
        }
        return ParsedDailyBundle(out, outIsos, sunTimes, todayPrecipProb)
    }

    internal fun formatDayLabel(index: Int, isoDate: String): String = when (index) {
        0 -> "Сегодня"
        1 -> "Завтра"
        else -> WeatherTimeCodec.formatCompactIsoDate(isoDate)
    }

    private fun cityKey(config: WeatherConfig): String =
        "${config.cityName}:${config.latitude}:${config.longitude}"

    private fun httpGet(urlStr: String): String? = httpGetFrom(urlStr)

    internal fun httpGetFrom(
        urlStr: String,
        allowedHosts: Set<String> = ALLOWED_HOSTS,
        requireHttps: Boolean = true,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        totalTimeoutMs: Long = TOTAL_TIMEOUT_MS
    ): String? {
        if (totalTimeoutMs <= 0L || Thread.currentThread().isInterrupted) return null
        if (!isAllowedWeatherUrl(urlStr, allowedHosts, requireHttps)) return null
        val capMs = totalTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return try {
            val conn = (URL(urlStr).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = minOf(connectTimeoutMs.coerceAtLeast(1), capMs)
                readTimeout = minOf(readTimeoutMs.coerceAtLeast(1), capMs)
                requestMethod = "GET"
                setRequestProperty("User-Agent", "AmbientHome/$APP_VERSION (AndroidTV)")
            }
            if (!WallpaperWeatherHelpers.prepareOutboundConnection(conn, urlStr, requireHttps)) { conn.disconnect(); return null }
            WallpaperWeatherHelpers.HttpDeadlineGuard(conn, totalTimeoutMs).use { guard ->
                val rc = conn.responseCode
                if (guard.isTimedOut() || Thread.currentThread().isInterrupted || rc != 200) {
                    if (rc != 200) safeLogWarn(TAG, "WeatherClient GET HTTP $rc")
                    return null
                }
                if (!isAllowedWeatherUrl(conn.url.toString(), allowedHosts, requireHttps)) return null
                val remMs = guard.remainingMs()
                if (remMs <= 0L) return null
                val stream = guard.wrapStream(conn.inputStream)
                WallpaperWeatherHelpers.readBoundedUtf8(stream, OnlineWallpaperProvider.MAX_HTTP_JSON_BYTES, remMs)
            }
        } catch (t: Throwable) {
            safeLogWarn(TAG, "WeatherClient GET failed", t)
            null
        }
    }

    internal fun isAllowedWeatherUrl(
        urlStr: String,
        allowedHosts: Set<String> = ALLOWED_HOSTS,
        requireHttps: Boolean = true
    ): Boolean = WallpaperWeatherHelpers.isAllowedHttpUrl(urlStr, allowedHosts, requireHttps)
}
