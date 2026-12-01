package com.will.ambienthome.data

import com.will.ambienthome.model.APP_VERSION
import com.will.ambienthome.model.CityPreset
import com.will.ambienthome.model.DailyForecast
import com.will.ambienthome.model.HourlyForecast
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WeatherIcon
import com.will.ambienthome.model.WeatherSnapshot
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Клиент погоды Open-Meteo (без API-ключа, атомарный RAM-кэш, 0 Б на eMMC).
 * Обновляет прогноз не чаще раза в 45 мин по монотонным часам только при активном HOME.
 */
object WeatherClient {

    private const val TAG = "AmbientHome"
    const val REFRESH_TTL_MS = 45L * 60L * 1000L
    internal const val FAILURE_BACKOFF_MS = 15L * 60L * 1000L
    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 7000
    private const val MAX_GEOCODING_RESULTS = 20
    private val ALLOWED_HOSTS = setOf("api.open-meteo.com", "geocoding-api.open-meteo.com")
    private val HHMM_REGEX = Regex("^\\d{2}:\\d{2}$")

    private data class CachedEntry(
        val cityKey: String,
        val snapshot: WeatherSnapshot,
        val fetchedElapsedMs: Long
    )

    private data class FailureEntry(
        val cityKey: String,
        val elapsedMs: Long
    )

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

    private val fetchLock = Any()

    @Volatile
    private var cachedEntry: CachedEntry? = null

    @Volatile
    private var lastFailure: FailureEntry? = null

    internal var elapsedClockMs: () -> Long = { OnlineWallpaperProvider.safeElapsedMs() }

    fun getCached(config: WeatherConfig): WeatherSnapshot? {
        if (!config.isConfigured) return null
        val entry = cachedEntry ?: return null
        return if (entry.cityKey == cityKey(config)) entry.snapshot else null
    }

    fun isStale(config: WeatherConfig, nowElapsedMs: Long = elapsedClockMs()): Boolean {
        if (!config.isConfigured) return true
        if (isInFailureBackoff(config, nowElapsedMs)) return false
        val entry = cachedEntry ?: return true
        if (entry.cityKey != cityKey(config)) return true
        val age = nowElapsedMs - entry.fetchedElapsedMs
        return age < 0L || age >= REFRESH_TTL_MS
    }

    fun fetchForecast(config: WeatherConfig, force: Boolean = false): WeatherSnapshot? =
        fetchForecastWith(config, force, ::httpGet)

    internal fun fetchForecastWith(
        config: WeatherConfig,
        force: Boolean = false,
        fetcher: (String) -> String?
    ): WeatherSnapshot? = synchronized(fetchLock) {
        if (!config.isConfigured) return@synchronized null
        val now = elapsedClockMs()
        if (!force && !isStale(config, now)) return@synchronized getCached(config)
        val url = String.format(
            Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f" +
                "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m" +
                "&hourly=temperature_2m,weather_code&daily=weather_code,temperature_2m_max,temperature_2m_min" +
                "&forecast_days=4&timezone=auto",
            config.latitude,
            config.longitude
        )
        val body = fetcher(url)
        val parsed = if (body != null) parseForecastJson(body, config.cityName, System.currentTimeMillis()) else null
        if (parsed == null) {
            lastFailure = FailureEntry(cityKey(config), elapsedClockMs())
            return@synchronized getCached(config)
        }
        cachedEntry = CachedEntry(cityKey(config), parsed, elapsedClockMs())
        lastFailure = null
        parsed
    }

    internal fun isInFailureBackoff(config: WeatherConfig, nowElapsedMs: Long = elapsedClockMs()): Boolean {
        val fail = lastFailure ?: return false
        if (fail.cityKey != cityKey(config)) return false
        return (nowElapsedMs - fail.elapsedMs) in 0L until FAILURE_BACKOFF_MS
    }

    fun searchCity(query: String): List<CityPreset> {
        val clean = LauncherStore.sanitizeTextField(query, 64)
        if (clean.length < 2) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val url = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=6&language=ru&format=json"
        val body = httpGet(url) ?: return emptyList()
        return parseGeocodingJson(body)
    }

    fun parseForecastJson(json: String, cityName: String, fetchedAtMs: Long): WeatherSnapshot? {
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
        val (icon, cond) = mapWmoCode(code)
        val hourly = parseHourly(root["hourly"] as? Map<*, *>)
        val daily = parseDaily(root["daily"] as? Map<*, *>)
        return WeatherSnapshot(
            cityName = LauncherStore.sanitizeTextField(cityName, 64),
            tempC = temp,
            feelsLikeC = feels,
            windKmh = wind,
            icon = icon,
            condition = cond,
            hourly = hourly,
            daily = daily,
            fetchedAtMs = fetchedAtMs
        )
    }

    fun parseGeocodingJson(json: String): List<CityPreset> {
        val root = MiniJson.parseObject(json) ?: return emptyList()
        val results = root["results"] as? List<*> ?: return emptyList()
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

    internal fun putCacheForTest(config: WeatherConfig, snapshot: WeatherSnapshot, fetchedElapsedMs: Long) {
        synchronized(fetchLock) {
            cachedEntry = CachedEntry(cityKey(config), snapshot, fetchedElapsedMs)
        }
    }

    internal fun clearCacheForTest() {
        synchronized(fetchLock) {
            cachedEntry = null
            lastFailure = null
        }
    }

    private fun parseHourly(hourly: Map<*, *>?): List<HourlyForecast> {
        if (hourly == null) return emptyList()
        val times = hourly["time"] as? List<*> ?: return emptyList()
        val temps = hourly["temperature_2m"] as? List<*> ?: return emptyList()
        val codes = hourly["weather_code"] as? List<*> ?: return emptyList()
        val limit = minOf(times.size, temps.size, codes.size, 24)
        val out = ArrayList<HourlyForecast>()
        var i = 0
        while (i < limit) {
            val tStr = (times[i] as? String).orEmpty()
            val hhmm = if (tStr.contains('T')) tStr.substringAfter('T').take(5) else tStr.take(5)
            val rawTemp = MiniJson.asDouble(temps[i])
            val code = MiniJson.asInt(codes[i]) ?: 0
            if (HHMM_REGEX.matches(hhmm) && rawTemp != null && rawTemp.isFinite() && rawTemp in -100.0..100.0) {
                out.add(HourlyForecast(hhmm, rawTemp.roundToInt(), mapWmoCode(code).first))
            }
            i += 3
        }
        return out
    }

    private fun parseDaily(daily: Map<*, *>?): List<DailyForecast> {
        if (daily == null) return emptyList()
        val dates = daily["time"] as? List<*> ?: return emptyList()
        val maxs = daily["temperature_2m_max"] as? List<*> ?: return emptyList()
        val mins = daily["temperature_2m_min"] as? List<*> ?: return emptyList()
        val codes = daily["weather_code"] as? List<*> ?: return emptyList()
        val limit = minOf(dates.size, maxs.size, mins.size, codes.size, 4)
        val out = ArrayList<DailyForecast>(limit)
        for (i in 0 until limit) {
            val dStr = LauncherStore.sanitizeTextField((dates[i] as? String).orEmpty(), 16)
            val rawMax = MiniJson.asDouble(maxs[i]) ?: continue
            val rawMin = MiniJson.asDouble(mins[i]) ?: continue
            if (!rawMax.isFinite() || rawMax !in -100.0..100.0) continue
            if (!rawMin.isFinite() || rawMin !in -100.0..100.0) continue
            val code = MiniJson.asInt(codes[i]) ?: 0
            val (icon, cond) = mapWmoCode(code)
            val label = formatDayLabel(i, dStr)
            out.add(DailyForecast(label, rawMin.roundToInt(), rawMax.roundToInt(), icon, cond))
        }
        return out
    }

    private fun formatDayLabel(index: Int, isoDate: String): String = when (index) {
        0 -> if (isoDate.isNotEmpty()) "Сегодня ($isoDate)" else "Сегодня"
        1 -> if (isoDate.isNotEmpty()) "Завтра ($isoDate)" else "Завтра"
        else -> isoDate
    }

    private fun cityKey(config: WeatherConfig): String =
        "${config.cityName}:${config.latitude}:${config.longitude}"

    private fun httpGet(urlStr: String): String? = httpGetFrom(urlStr)

    internal fun httpGetFrom(
        urlStr: String,
        allowedHosts: Set<String> = ALLOWED_HOSTS,
        requireHttps: Boolean = true
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            val reqUrl = URL(urlStr)
            if (!isAllowedWeatherUrl(reqUrl, allowedHosts, requireHttps)) return null
            conn = (reqUrl.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "AmbientHome/$APP_VERSION (AndroidTV)")
            }
            if (conn.responseCode != 200) return null
            if (!isAllowedWeatherUrl(conn.url, allowedHosts, requireHttps)) return null
            OnlineWallpaperProvider.readBoundedUtf8(conn.inputStream, OnlineWallpaperProvider.MAX_HTTP_JSON_BYTES)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "WeatherClient GET failed", t)
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun isAllowedWeatherUrl(url: URL, allowedHosts: Set<String>, requireHttps: Boolean): Boolean {
        val proto = url.protocol.lowercase(Locale.ROOT)
        if (requireHttps) {
            if (proto != "https") return false
            if (url.port != -1 && url.port != 443) return false
        } else {
            if (proto != "http" && proto != "https") return false
        }
        val host = url.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        return host in allowedHosts
    }
}
