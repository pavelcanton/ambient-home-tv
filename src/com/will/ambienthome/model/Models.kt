package com.will.ambienthome.model

import android.content.ComponentName
import android.graphics.Bitmap
import java.text.Normalizer
import java.util.concurrent.atomic.AtomicBoolean

const val APP_VERSION: String = "3.2.2"

enum class HomeMode(val code: Int) {
    DOCK(0), GRID(1);
    companion object { fun fromCode(code: Int): HomeMode = if (code == 1) GRID else DOCK }
}

enum class WallpaperSource(val code: Int, val label: String) {
    BUILTIN(0, "Встроенные фото"), CUSTOM(1, "Свои (/sdcard/Pictures)"), GRADIENT(2, "Тёмный градиент"),
    ALL(3, "Встроенные + свои"), ONLINE_DAILY(4, "Фото дня — Bing / Wikimedia");

    fun requiresMediaPermission(): Boolean = this == CUSTOM || this == ALL
    fun requiresNetwork(): Boolean = this == ONLINE_DAILY

    companion object {
        const val MAX_DECODE_PIXELS: Long = 8_000_000L; const val MAX_DECODED_AXIS: Long = 16_384L
        fun fromCode(code: Int): WallpaperSource = entries.firstOrNull { it.code == code } ?: BUILTIN
        fun next(current: WallpaperSource): WallpaperSource = entries[(entries.indexOf(current) + 1) % entries.size]

        /** Безопасный шаг индекса обоев по кольцу (Long-арифметика без Int overflow). */
        fun nextIndex(current: Int, count: Int, delta: Int): Int =
            if (count <= 1) 0 else Math.floorMod(Math.floorMod(current.coerceAtLeast(0).toLong(), count.toLong()) + delta.toLong(), count.toLong()).toInt()

        fun nextIndex(current: Int, count: Int, advance: Boolean = true): Int = nextIndex(current, count, if (advance) 1 else 0)

        /** Вычисляет степень понижения разрешения inSampleSize (степень двойки) с ceiling-бюджетом <= 8 МП и осью <= 16384. */
        fun computeSampleSize(srcW: Int, srcH: Int, reqW: Int, reqH: Int): Int =
            if (srcW <= 0 || srcH <= 0) 1 else stepSample(srcW, srcH, reqW.coerceAtLeast(1), reqH.coerceAtLeast(1), 1)

        private tailrec fun stepSample(srcW: Int, srcH: Int, targetW: Int, targetH: Int, sample: Int): Int {
            val next = sample * 2
            if (next <= 0 || srcW / next < 1 || srcH / next < 1) return sample
            val sL = sample.toLong(); val sw = (srcW.toLong() + sL - 1L) / sL; val sh = (srcH.toLong() + sL - 1L) / sL
            val fitsTarget = srcW / next >= targetW && srcH / next >= targetH
            val exceedsCap = sw > MAX_DECODED_AXIS || sh > MAX_DECODED_AXIS || sw > MAX_DECODE_PIXELS / sh
            return if (fitsTarget || exceedsCap) stepSample(srcW, srcH, targetW, targetH, next) else sample
        }
    }
}

enum class TopAction(val tooltip: String) {
    WEATHER("Погода и прогноз · Open-Meteo (CC BY 4.0)"), BLUETOOTH("Bluetooth-аудио"), SLEEP_TIMER("Таймер сна"),
    WIFI("Сеть и Wi-Fi"), QUICK_CONTROLS("Быстрые действия"), ANDROID_SETTINGS("Настройки Android"),
    LAUNCHER_SETTINGS("Настройки лаунчера")
}

data class AppEntry(
    val packageName: String, val className: String, val label: String, val isTvApp: Boolean,
    val lastUpdateTime: Long, val tileBitmap: Bitmap? = null, val accentColor: Int = DEFAULT_ACCENT, val isVirtual: Boolean = false
) {
    val component: ComponentName get() = ComponentName(packageName, className)
    val cacheKey: String get() = "$packageName:$lastUpdateTime"
    companion object { const val DEFAULT_ACCENT: Int = 0xFF7FD8A0.toInt() }
}

data class AppearanceState(
    val homeMode: HomeMode = HomeMode.DOCK, val wallpaperSource: WallpaperSource = WallpaperSource.BUILTIN,
    val wallpaperIndices: Map<WallpaperSource, Int> = emptyMap(), val wallpaperIntervalMin: Int = DEFAULT_WP_INTERVAL_MIN,
    val dimPercent: Int = DEFAULT_DIM_PERCENT, val showClock: Boolean = true,
    val ambientTimeoutMin: Int = DEFAULT_AMBIENT_MIN, val clockStyle: AmbientClockStyle = AmbientClockStyle.THIN,
    val wallpaperLocked: Boolean = false, val dockPinnedOnly: Boolean = false
) {
    fun wallpaperIndexFor(source: WallpaperSource = wallpaperSource): Int = (wallpaperIndices[source] ?: 0).coerceAtLeast(0)
    fun withWallpaperIndex(source: WallpaperSource, index: Int): AppearanceState = copy(wallpaperIndices = wallpaperIndices + (source to index.coerceAtLeast(0)))
    companion object {
        const val DEFAULT_WP_INTERVAL_MIN = 15; const val MAX_WP_INTERVAL_MIN = 1440; const val DEFAULT_DIM_PERCENT = 22
        const val DEFAULT_AMBIENT_MIN = 5; const val MAX_AMBIENT_MIN = 240
        val WALLPAPER_INTERVAL_PRESETS: IntArray = intArrayOf(0, 1, 2, 5, 10, 15, 30, 60, 120, 240, 360, 720, 1440)
        val DAY_DIM_PRESETS: IntArray = intArrayOf(0, 15, 22, 35, 50, 70)
        val AMBIENT_TIMEOUT_PRESETS: IntArray = intArrayOf(0, 1, 2, 3, 5, 10, 15, 30, 60)
    }
}

data class AppsLayoutState(val dockOrder: List<String> = emptyList(), val pinnedPackages: List<String> = emptyList(), val hiddenPackages: Set<String> = emptySet())

data class FeatureState(
    val night: NightConfig = NightConfig(), val sleepHdmiOff: Boolean = true, val weather: WeatherConfig = WeatherConfig(),
    val bootAutoLaunch: BootAutoLaunchConfig = BootAutoLaunchConfig(), val wol: WolTarget = WolTarget(), val webRemote: WebRemoteConfig = WebRemoteConfig()
)

data class LauncherState(val appearance: AppearanceState = AppearanceState(), val layout: AppsLayoutState = AppsLayoutState(), val features: FeatureState = FeatureState())

data class SystemStatus(
    val wifiConnected: Boolean = false, val ethernetConnected: Boolean = false,
    val ssid: String = "", val ip: String = "", val rssi: Int = -127, val linkSpeedMbps: Int = 0
) {
    val isOnline: Boolean get() = wifiConnected || ethernetConnected
    val shortLabel: String get() = when {
        ethernetConnected -> "LAN"
        wifiConnected && ssid.isNotBlank() -> ssid.trim()
        wifiConnected -> "Wi-Fi"
        else -> "Нет сети"
    }
    val signalBars: Int get() = when { !wifiConnected -> 0; rssi >= -55 -> 4; rssi >= -67 -> 3; rssi >= -77 -> 2; else -> 1 }
    data class WifiPillVisualKey(val wifiConnected: Boolean, val ethernetConnected: Boolean, val shortLabel: String, val signalBars: Int)
    fun visualKey(): WifiPillVisualKey = WifiPillVisualKey(wifiConnected, ethernetConnected, shortLabel, signalBars)

    companion object {
        fun cleanSsid(raw: String?): String {
            if (raw.isNullOrEmpty()) return ""
            var s = 0; var e = raw.length
            while (s < e) {
                val ch = raw[s]
                val lone = ch.isLowSurrogate() || (ch.isHighSurrogate() && (s + 1 >= e || !raw[s + 1].isLowSurrogate()))
                if (ch <= ' ' || ch.isWhitespace() || isForbiddenUnicodeControl(ch.code) || lone) s++ else break
            }
            while (e > s) {
                val ch = raw[e - 1]
                val lone = ch.isHighSurrogate() || (ch.isLowSurrogate() && (e - 2 < s || !raw[e - 2].isHighSurrogate()))
                if (ch <= ' ' || ch.isWhitespace() || isForbiddenUnicodeControl(ch.code) || lone) e-- else break
            }
            if (e - s >= 2 && raw[s] == '"' && raw[e - 1] == '"') { s++; e-- }
            val clean = sanitizeAndTruncateText(raw.substring(s, e), 64)
            return if (clean.isEmpty() || clean.equals("<unknown ssid>", true) || clean.equals("0x", true)) "" else clean
        }
    }
}

data class DiagnosticsSnapshot(
    val socTempC: Float?, val memAvailMb: Long, val memTotalMb: Long, val uptimeSec: Long,
    val cpuGov: String, val cpuFreqMhz: Int, val gpuFreqMhz: Int, val status: SystemStatus,
    val storageAvailMb: Long = 0L, val storageTotalMb: Long = 0L,
    val torrServeUp: Boolean? = null, val torrServeInstalled: Boolean = false
) {
    fun formatHardwareLine(): String {
        val parts = ArrayList<String>(6)
        socTempC?.takeIf { it.isFinite() }?.let { raw ->
            val normalized = if (kotlin.math.abs(raw) < 0.05f) 0f else raw
            parts.add(String.format(java.util.Locale.US, "SoC: %.1f °C", normalized))
        }
        val gov = sanitizeAndTruncateText(cpuGov, 32).takeIf { it.isNotEmpty() && it != "?" }
        when {
            gov != null && cpuFreqMhz > 0 -> parts.add("CPU: $gov @ $cpuFreqMhz МГц")
            cpuFreqMhz > 0 -> parts.add("CPU: $cpuFreqMhz МГц")
            gov != null -> parts.add("CPU: $gov")
        }
        if (gpuFreqMhz > 0) parts.add("GPU: $gpuFreqMhz МГц")
        if (memTotalMb > 0L) parts.add("RAM: ${memAvailMb.coerceIn(0L, memTotalMb)}/$memTotalMb МБ")
        if (storageTotalMb > 0L) {
            parts.add(String.format(java.util.Locale.US, "Flash: %.1f/%.1f ГБ", storageAvailMb.coerceIn(0L, storageTotalMb) / 1024.0, storageTotalMb / 1024.0))
        }
        if (uptimeSec > 0L) parts.add("Uptime: ${uptimeSec / 3600L}ч ${(uptimeSec % 3600L) / 60L}м")
        return if (parts.isEmpty()) "Системные датчики ограничены Android" else parts.joinToString("  ·  ")
    }
}

class WifiActionResult(val success: Boolean, val message: String, val status: SystemStatus? = null)

/** Типизированные события синхронизации LAN Web-пульта (M4 -> M5) без «магических» строк. */
enum class RemoteEvent(val actionCode: String) {
    NEXT_WALLPAPER("next_wallpaper"), PREV_WALLPAPER("prev_wallpaper"), AMBIENT_NOW("ambient_now"),
    AUDIO_BLACKOUT("audio_blackout"), WALLPAPER_UPLOADED("wallpaper_uploaded"), STATE_CHANGED("state_changed");
    val requiresStateReload: Boolean get() = this == STATE_CHANGED || this == WALLPAPER_UPLOADED
    companion object {
        const val ACTION_HDMI_WAKE: String = "hdmi_wake"
        private val pendingHdmiWake = AtomicBoolean(false)
        fun fromActionCode(code: String): RemoteEvent? = entries.firstOrNull { it.actionCode == code }
        fun markHdmiWakeEvent(): RemoteEvent { pendingHdmiWake.set(true); return STATE_CHANGED }
        fun consumePendingHdmiWake(): Boolean = pendingHdmiWake.getAndSet(false)
        fun hasPendingHdmiWake(): Boolean = pendingHdmiWake.get()
    }
}

private fun isForbiddenUnicodeControl(c: Int): Boolean =
    c < 0x20 || c == 0x7F || c in 0x80..0x9F || c == 0x2028 || c == 0x2029 || c in 0x202A..0x202E || c in 0x2066..0x2069

private fun isGraphemeExtend(cp: Int): Boolean = when (Character.getType(cp)) {
    Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt() -> true
    else -> cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF || cp in 0x1F3FB..0x1F3FF || cp in 0xE0020..0xE007F || cp == 0x200C
}

private fun isEmojiJoinTarget(cp: Int): Boolean = cp == 0x00A9 || cp == 0x00AE || cp in 0x203C..0x3299 || cp in 0x1F000..0x1FAFF

private fun nextGraphemeEnd(s: String, start: Int): Int {
    val len = s.length; if (start >= len) return len
    val first = s.codePointAt(start); var i = start + Character.charCount(first)
    if (first == '\r'.code && i < len && s[i] == '\n') return i + 1
    if (first == '\r'.code || first == '\n'.code) return i
    if (first in 0x1F1E6..0x1F1FF && i < len) {
        val second = s.codePointAt(i)
        if (second in 0x1F1E6..0x1F1FF) i += Character.charCount(second)
    }
    while (i < len) {
        val cp = s.codePointAt(i)
        if (isGraphemeExtend(cp)) { i += Character.charCount(cp); continue }
        if (cp == 0x200D) {
            i++; if (i < len) { val after = s.codePointAt(i); if (isEmojiJoinTarget(after)) i += Character.charCount(after) }
            continue
        }
        break
    }
    return i
}

fun snapToGraphemeBoundary(text: String, maxUtf16Len: Int): Int {
    if (maxUtf16Len <= 0 || text.isEmpty()) return 0
    if (maxUtf16Len >= text.length) return text.length
    var pos = 0
    while (pos < text.length) { val next = nextGraphemeEnd(text, pos); if (next > maxUtf16Len) break; pos = next }
    return pos
}

fun truncateGraphemes(text: String, maxClusters: Int): String {
    if (maxClusters <= 0 || text.isEmpty()) return ""
    var pos = 0; var clusters = 0
    while (pos < text.length && clusters < maxClusters) { pos = nextGraphemeEnd(text, pos); clusters++ }
    return if (pos >= text.length) text else text.substring(0, pos)
}

private const val MAX_COMBINING_MARKS_PER_BASE = 8

private fun isCombiningMark(cp: Int): Boolean = when (Character.getType(cp)) {
    Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt() -> true
    else -> false
}

/** Очищает текст от управляющих/BiDi/битых суррогатов, ограничивает combining-марки до NFC и обрезает по границе графемы. */
fun sanitizeAndTruncateText(raw: String, maxUtf16Len: Int): String {
    if (maxUtf16Len <= 0 || raw.isEmpty()) return ""
    val safeMax = maxUtf16Len.coerceAtMost(1_048_576)
    val collectCap = minOf(safeMax.toLong() * 4L + 32L, maxOf(4096L, safeMax.toLong() + 64L)).toInt()
    val scanLimit = minOf(raw.length.toLong(), maxOf(collectCap.toLong() * 4L, 4096L)).toInt()
    val sb = StringBuilder(minOf(scanLimit, safeMax + 16))
    var i = 0; var marksRun = 0
    while (i < scanLimit && sb.length < collectCap) {
        val ch = raw[i]
        when {
            isForbiddenUnicodeControl(ch.code) -> i++
            ch.isHighSurrogate() -> if (i + 1 < scanLimit && raw[i + 1].isLowSurrogate()) {
                val cp = Character.toCodePoint(ch, raw[i + 1])
                if (isCombiningMark(cp)) { if (marksRun < MAX_COMBINING_MARKS_PER_BASE) { marksRun++; sb.append(ch).append(raw[i + 1]) } }
                else { marksRun = 0; sb.append(ch).append(raw[i + 1]) }
                i += 2
            } else i++
            ch.isLowSurrogate() -> i++
            else -> {
                if (sb.isEmpty() && (ch <= ' ' || ch.isWhitespace())) { i++; continue }
                if (isCombiningMark(ch.code)) { if (marksRun < MAX_COMBINING_MARKS_PER_BASE) { marksRun++; sb.append(ch) } }
                else { marksRun = 0; sb.append(ch) }
                i++
            }
        }
    }
    val stripped = sb.toString()
    val normalized = if (Normalizer.isNormalized(stripped, Normalizer.Form.NFC)) stripped else Normalizer.normalize(stripped, Normalizer.Form.NFC)
    val trimmed = normalized.trim { it <= ' ' || it.isWhitespace() }
    return if (trimmed.length <= safeMax) trimmed else trimmed.substring(0, snapToGraphemeBoundary(trimmed, safeMax)).trim { it <= ' ' || it.isWhitespace() }
}

/** Чистый JSON-кодек схемы бэкапа Ambient Home (0 Android/I/O зависимостей, parse-once). */
internal object BackupSchemaCodec {
    const val SCHEMA_VERSION = 3
    private const val SELF_PACKAGE = "com.will.ambienthome"
    private const val MAX_LAYOUT_ITEMS = 512
    private const val MAX_RAW_LAYOUT_SCAN = 4096

    data class FieldDiff(val key: String, val label: String, val before: String, val after: String) {
        fun formatLine(): String = "$label: $before → $after"
    }
    class BackupDiffReport(val changes: List<FieldDiff>, val warnings: List<String>, val disablesWebRemote: Boolean, val webRemotePortChanged: Boolean) {
        val hasChanges: Boolean get() = changes.isNotEmpty()
    }

    fun localizeSectionKey(key: String): String = BackupLabelsRu.localizeSectionKey(key)
    fun localizeWarningPath(path: String): String = BackupLabelsRu.localizeWarningPath(path)
    fun localizeWarnings(warnings: List<String>): List<String> = BackupLabelsRu.localizeWarnings(warnings)

    fun sanitizePackageName(raw: String): String? {
        if (WebRemoteProtocol.hasForbiddenTextChar(raw)) return null
        val trimmed = raw.trim { it == ' ' }
        return if (WebRemoteProtocol.isValidPackageName(trimmed)) trimmed else null
    }

    private fun sanitizeNonSelfPkg(raw: String?): String =
        raw?.let(::sanitizePackageName)?.takeUnless(::isSelfPkg).orEmpty()

    fun sanitizePackageList(items: Iterable<*>, maxItems: Int = MAX_LAYOUT_ITEMS): List<String> {
        if (maxItems <= 0) return emptyList()
        val scanCap = maxOf(MAX_RAW_LAYOUT_SCAN, maxItems.coerceAtMost(MAX_RAW_LAYOUT_SCAN) * 4)
        val seen = LinkedHashSet<String>()
        var scanned = 0
        for (item in items) {
            if (scanned++ >= scanCap) break
            val clean = (item as? String)?.let(::sanitizePackageName) ?: continue
            seen.add(clean)
            if (seen.size >= maxItems) break
        }
        return seen.toList()
    }

    private fun sanitizeLayoutList(items: Iterable<*>, exclude: Set<String> = emptySet()): List<String> {
        val seen = LinkedHashSet<String>()
        var scanned = 0
        for (item in items) {
            if (scanned++ >= MAX_RAW_LAYOUT_SCAN) break
            val clean = (item as? String)?.let(::sanitizePackageName) ?: continue
            if (isSelfPkg(clean) || clean in exclude) continue
            seen.add(clean)
            if (seen.size >= MAX_LAYOUT_ITEMS) break
        }
        return seen.toList()
    }

    private fun isSelfPkg(pkg: String): Boolean = pkg.equals(SELF_PACKAGE, ignoreCase = true)

    private fun isBadPkgList(v: Any?): Boolean =
        v !is List<*> || v.any { it !is String || sanitizePackageName(it)?.let { c -> !isSelfPkg(c) } != true }

    fun isUnsupportedFutureSchemaRoot(root: Map<String, Any?>): Boolean = when (val v = root["schemaVersion"]) {
        is Int -> v > SCHEMA_VERSION
        is Long -> v > SCHEMA_VERSION.toLong()
        is Double -> v.isFinite() && v % 1.0 == 0.0 && v > SCHEMA_VERSION.toDouble()
        is Float -> v.isFinite() && v % 1.0f == 0.0f && v > SCHEMA_VERSION.toFloat()
        else -> false
    }

    private fun normalizeForExport(state: LauncherState): LauncherState {
        val ap = state.appearance; val ft = state.features; val hidden = sanitizeLayoutList(state.layout.hiddenPackages).toSet()
        val cleanCity = sanitizeAndTruncateText(ft.weather.cityName, 64)
        val weatherOk = ft.weather.isConfigured && cleanCity.isNotEmpty()
        val bootPkg = sanitizeNonSelfPkg(ft.bootAutoLaunch.packageName)
        val cleanMac = if (WebRemoteProtocol.hasForbiddenTextChar(ft.wol.mac)) "" else CustomShortcuts.normalizeMac(ft.wol.mac.trim { it == ' ' }).orEmpty()
        return LauncherState(
            appearance = ap.copy(
                wallpaperIntervalMin = ap.wallpaperIntervalMin.coerceIn(0, AppearanceState.MAX_WP_INTERVAL_MIN),
                dimPercent = ap.dimPercent.coerceIn(0, 70),
                ambientTimeoutMin = ap.ambientTimeoutMin.coerceIn(0, AppearanceState.MAX_AMBIENT_MIN)
            ),
            layout = AppsLayoutState(sanitizeLayoutList(state.layout.dockOrder, hidden), sanitizeLayoutList(state.layout.pinnedPackages, hidden), hidden),
            features = ft.copy(
                night = ft.night.copy(startHour = ft.night.startHour.coerceIn(0, 23), endHour = ft.night.endHour.coerceIn(0, 23), nightDimPercent = ft.night.nightDimPercent.coerceIn(30, 82)),
                weather = if (weatherOk) WeatherConfig(cleanCity, ft.weather.latitude, ft.weather.longitude) else WeatherConfig(),
                bootAutoLaunch = ft.bootAutoLaunch.copy(enabled = ft.bootAutoLaunch.enabled && bootPkg.isNotEmpty(), packageName = bootPkg),
                wol = WolTarget(sanitizeAndTruncateText(ft.wol.name, 32).ifEmpty { WolTarget.DEFAULT_NAME }, cleanMac, CustomShortcuts.normalizeLanBroadcastIp(ft.wol.broadcastIp)),
                webRemote = ft.webRemote.copy(port = ft.webRemote.port.coerceIn(1024, 65535))
            )
        )
    }

    fun encode(state: LauncherState): String {
        val norm = normalizeForExport(state)
        val ap = norm.appearance; val ft = norm.features; val weatherOk = ft.weather.isConfigured
        val root = linkedMapOf<String, Any?>(
            "schemaVersion" to SCHEMA_VERSION,
            "appearance" to mapOf(
                "homeMode" to ap.homeMode.name, "wallpaperSource" to ap.wallpaperSource.name,
                "wallpaperIntervalMin" to ap.wallpaperIntervalMin, "dimPercent" to ap.dimPercent,
                "showClock" to ap.showClock, "ambientTimeoutMin" to ap.ambientTimeoutMin,
                "clockStyle" to ap.clockStyle.name, "wallpaperLocked" to ap.wallpaperLocked,
                "dockPinnedOnly" to ap.dockPinnedOnly
            ),
            "layout" to mapOf("pinnedPackages" to norm.layout.pinnedPackages, "dockOrder" to norm.layout.dockOrder, "hiddenPackages" to norm.layout.hiddenPackages.sorted()),
            "night" to mapOf("mode" to ft.night.mode.name, "startHour" to ft.night.startHour, "endHour" to ft.night.endHour, "nightDimPercent" to ft.night.nightDimPercent, "useSunSchedule" to ft.night.useSunSchedule),
            "sleep" to mapOf("hdmiOff" to ft.sleepHdmiOff),
            "weather" to mapOf("cityName" to if (weatherOk) ft.weather.cityName else "", "latitude" to if (weatherOk) ft.weather.latitude else null, "longitude" to if (weatherOk) ft.weather.longitude else null),
            "bootAutoLaunch" to mapOf("enabled" to ft.bootAutoLaunch.enabled, "packageName" to ft.bootAutoLaunch.packageName),
            "wol" to mapOf("name" to ft.wol.name, "mac" to ft.wol.mac, "broadcastIp" to ft.wol.broadcastIp),
            "webRemote" to mapOf("enabled" to ft.webRemote.enabled, "port" to ft.webRemote.port)
        )
        return MiniJson.stringify(root, pretty = true) + "\n"
    }

    private fun fmtBoolRu(v: Boolean): String = if (v) "Вкл" else "Выкл"
    private fun fmtMinRu(m: Int): String = when { m <= 0 -> "Выкл"; m % 60 == 0 && m >= 120 -> "${m / 60} ч"; else -> "$m мин" }
    private fun fmtLayoutPair(a: List<String>, b: List<String>): Pair<String, String> = when {
        a.size != b.size -> "${a.size} прил." to "${b.size} прил."
        a.size <= 3 -> "${a.size} прил. (${a.joinToString(", ")})" to "${b.size} прил. (${b.joinToString(", ")})"
        else -> a.indices.first { a[it] != b[it] }.let { "${a.size} прил. (№${it + 1}: ${a[it]})" to "${b.size} прил. (№${it + 1}: ${b[it]})" }
    }
    private fun fmtWeatherPair(a: WeatherConfig, b: WeatherConfig): Pair<String, String> {
        if (!a.isConfigured || !b.isConfigured || a.cityName != b.cityName || a == b) return a.cityName.ifEmpty { "Выкл" } to b.cityName.ifEmpty { "Выкл" }
        val fa = String.format(java.util.Locale.US, "%s (%.4f, %.4f)", a.cityName, a.latitude, a.longitude)
        val fb = String.format(java.util.Locale.US, "%s (%.4f, %.4f)", b.cityName, b.latitude, b.longitude)
        return if (fa != fb) fa to fb else "${a.cityName} (${a.latitude}, ${a.longitude})" to "${b.cityName} (${b.latitude}, ${b.longitude})"
    }

    fun diffStates(current: LauncherState, candidate: LauncherState, skippedWarnings: List<String> = emptyList()): BackupDiffReport {
        val cur = normalizeForExport(current); val next = normalizeForExport(mergeRestoredState(candidate, current))
        val diffs = ArrayList<FieldDiff>()
        fun addIfDiff(key: String, a: String, b: String) { if (a != b) diffs.add(FieldDiff(key, localizeWarningPath(key), a, b)) }
        fun addPairIfDiff(key: String, p: Pair<String, String>) = addIfDiff(key, p.first, p.second)
        val ca = cur.appearance; val na = next.appearance; val cf = cur.features; val nf = next.features
        addIfDiff("appearance.homeMode", if (ca.homeMode == HomeMode.DOCK) "Док" else "Сетка", if (na.homeMode == HomeMode.DOCK) "Док" else "Сетка")
        addIfDiff("appearance.wallpaperSource", ca.wallpaperSource.label, na.wallpaperSource.label)
        addIfDiff("appearance.wallpaperIntervalMin", fmtMinRu(ca.wallpaperIntervalMin), fmtMinRu(na.wallpaperIntervalMin))
        addIfDiff("appearance.dimPercent", "${ca.dimPercent}%", "${na.dimPercent}%")
        addIfDiff("appearance.showClock", fmtBoolRu(ca.showClock), fmtBoolRu(na.showClock))
        addIfDiff("appearance.ambientTimeoutMin", fmtMinRu(ca.ambientTimeoutMin), fmtMinRu(na.ambientTimeoutMin))
        addIfDiff("appearance.clockStyle", ca.clockStyle.label, na.clockStyle.label)
        addIfDiff("appearance.wallpaperLocked", fmtBoolRu(ca.wallpaperLocked), fmtBoolRu(na.wallpaperLocked))
        addIfDiff("appearance.dockPinnedOnly", fmtBoolRu(ca.dockPinnedOnly), fmtBoolRu(na.dockPinnedOnly))
        if (cur.layout.pinnedPackages != next.layout.pinnedPackages) addPairIfDiff("layout.pinnedPackages", fmtLayoutPair(cur.layout.pinnedPackages, next.layout.pinnedPackages))
        if (cur.layout.dockOrder != next.layout.dockOrder) addPairIfDiff("layout.dockOrder", fmtLayoutPair(cur.layout.dockOrder, next.layout.dockOrder))
        if (cur.layout.hiddenPackages != next.layout.hiddenPackages) addPairIfDiff("layout.hiddenPackages", fmtLayoutPair(cur.layout.hiddenPackages.sorted(), next.layout.hiddenPackages.sorted()))
        addIfDiff("night.mode", cf.night.mode.label, nf.night.mode.label)
        addIfDiff("night.startHour", "${cf.night.startHour}:00", "${nf.night.startHour}:00")
        addIfDiff("night.endHour", "${cf.night.endHour}:00", "${nf.night.endHour}:00")
        addIfDiff("night.nightDimPercent", "${cf.night.nightDimPercent}%", "${nf.night.nightDimPercent}%")
        addIfDiff("night.useSunSchedule", fmtBoolRu(cf.night.useSunSchedule), fmtBoolRu(nf.night.useSunSchedule))
        addIfDiff("sleep.hdmiOff", fmtBoolRu(cf.sleepHdmiOff), fmtBoolRu(nf.sleepHdmiOff))
        addPairIfDiff("weather.cityName", fmtWeatherPair(cf.weather, nf.weather))
        addIfDiff("bootAutoLaunch.enabled", fmtBoolRu(cf.bootAutoLaunch.enabled), fmtBoolRu(nf.bootAutoLaunch.enabled))
        addIfDiff("bootAutoLaunch.packageName", cf.bootAutoLaunch.packageName.ifEmpty { "—" }, nf.bootAutoLaunch.packageName.ifEmpty { "—" })
        addIfDiff("wol.name", cf.wol.name, nf.wol.name)
        addIfDiff("wol.mac", cf.wol.mac.ifEmpty { "—" }, nf.wol.mac.ifEmpty { "—" })
        addIfDiff("wol.broadcastIp", cf.wol.broadcastIp, nf.wol.broadcastIp)
        addIfDiff("webRemote.enabled", fmtBoolRu(cf.webRemote.enabled), fmtBoolRu(nf.webRemote.enabled))
        addIfDiff("webRemote.port", cf.webRemote.port.toString(), nf.webRemote.port.toString())

        val warns = ArrayList<String>()
        val disablesWr = cf.webRemote.enabled && !nf.webRemote.enabled
        val portChanged = cf.webRemote.port != nf.webRemote.port
        if (disablesWr) warns.add("Внимание: импорт отключит LAN Web-пульт")
        if (portChanged) warns.add("Внимание: порт LAN Web-пульта изменится (${cf.webRemote.port} → ${nf.webRemote.port})")
        if (skippedWarnings.isNotEmpty()) warns.add("Пропущены некорректные поля: ${localizeWarnings(skippedWarnings).joinToString(", ")}")
        return BackupDiffReport(diffs, warns, disablesWr, portChanged)
    }

    fun decodeParsed(root: Map<String, Any?>, fallback: LauncherState = LauncherState()): LauncherState? {
        val ver = MiniJson.asInt(root["schemaVersion"]) ?: return null
        if (ver !in 1..SCHEMA_VERSION) return null
        var hasKnownKey = false
        for ((secKey, allowedKeys) in BackupLabelsRu.KNOWN_SECTION_KEYS) {
            if (!root.containsKey(secKey)) continue
            val secVal = root[secKey] as? Map<*, *> ?: return null
            if (secVal.keys.any { it is String && it in allowedKeys }) hasKnownKey = true
        }
        if (!hasKnownKey) return null
        val ft = decodeFeatures(root, fallback.features) ?: return null
        return LauncherState(decodeAppearance(root["appearance"] as? Map<*, *>, fallback.appearance), decodeLayout(root["layout"] as? Map<*, *>, fallback.layout), ft)
    }

    fun collectImportWarningsParsed(root: Map<String, Any?>): List<String> {
        val w = ArrayList<String>()
        (root["appearance"] as? Map<*, *>)?.let { m ->
            if (m.containsKey("homeMode") && parseEnum(m["homeMode"] as? String, HomeMode.entries) == null) w.add("appearance.homeMode")
            if (m.containsKey("wallpaperSource") && parseEnum(m["wallpaperSource"] as? String, WallpaperSource.entries) == null) w.add("appearance.wallpaperSource")
            if (m.containsKey("clockStyle") && parseEnum(m["clockStyle"] as? String, AmbientClockStyle.entries) == null) w.add("appearance.clockStyle")
            if (m.containsKey("wallpaperIntervalMin") && MiniJson.asInt(m["wallpaperIntervalMin"]) == null) w.add("appearance.wallpaperIntervalMin")
            if (m.containsKey("dimPercent") && MiniJson.asInt(m["dimPercent"]) == null) w.add("appearance.dimPercent")
            if (m.containsKey("ambientTimeoutMin") && MiniJson.asInt(m["ambientTimeoutMin"]) == null) w.add("appearance.ambientTimeoutMin")
            if (m.containsKey("showClock") && m["showClock"] !is Boolean) w.add("appearance.showClock")
            if (m.containsKey("wallpaperLocked") && m["wallpaperLocked"] !is Boolean) w.add("appearance.wallpaperLocked")
            if (m.containsKey("dockPinnedOnly") && m["dockPinnedOnly"] !is Boolean) w.add("appearance.dockPinnedOnly")
        }
        (root["layout"] as? Map<*, *>)?.let { m ->
            if (m.containsKey("pinnedPackages") && isBadPkgList(m["pinnedPackages"])) w.add("layout.pinnedPackages")
            if (m.containsKey("dockOrder") && isBadPkgList(m["dockOrder"])) w.add("layout.dockOrder")
            if (m.containsKey("hiddenPackages") && isBadPkgList(m["hiddenPackages"])) w.add("layout.hiddenPackages")
        }
        (root["night"] as? Map<*, *>)?.let { m ->
            if (m.containsKey("mode") && parseEnum(m["mode"] as? String, NightMode.entries) == null) w.add("night.mode")
            if (m.containsKey("startHour") && MiniJson.asInt(m["startHour"]) == null) w.add("night.startHour")
            if (m.containsKey("endHour") && MiniJson.asInt(m["endHour"]) == null) w.add("night.endHour")
            if (m.containsKey("nightDimPercent") && MiniJson.asInt(m["nightDimPercent"]) == null) w.add("night.nightDimPercent")
            if (m.containsKey("useSunSchedule") && m["useSunSchedule"] !is Boolean) w.add("night.useSunSchedule")
        }
        (root["sleep"] as? Map<*, *>)?.let { m -> if (m.containsKey("hdmiOff") && m["hdmiOff"] !is Boolean) w.add("sleep.hdmiOff") }
        (root["bootAutoLaunch"] as? Map<*, *>)?.let { m ->
            if (m.containsKey("enabled") && m["enabled"] !is Boolean) w.add("bootAutoLaunch.enabled")
            if (m.containsKey("packageName")) {
                val p = m["packageName"] as? String
                val ok = p != null && (p.isEmpty() || sanitizeNonSelfPkg(p).isNotEmpty())
                if (!ok) w.add("bootAutoLaunch.packageName")
            }
        }
        (root["wol"] as? Map<*, *>)?.let { m ->
            if (m.containsKey("name") && m["name"] !is String) w.add("wol.name")
            if (m.containsKey("mac")) {
                val mac = m["mac"] as? String
                val ok = mac != null && !WebRemoteProtocol.hasForbiddenTextChar(mac) && mac.trim { it == ' ' }.let { it.isEmpty() || CustomShortcuts.normalizeMac(it) != null }
                if (!ok) w.add("wol.mac")
            }
            if (m.containsKey("broadcastIp") && ((m["broadcastIp"] as? String)?.let { CustomShortcuts.normalizeLanBroadcastIpOrNull(it) } == null)) w.add("wol.broadcastIp")
        }
        (root["webRemote"] as? Map<*, *>)?.let { m ->
            if (m.containsKey("enabled") && m["enabled"] !is Boolean) w.add("webRemote.enabled")
            if (m.containsKey("port") && MiniJson.asInt(m["port"]) == null) w.add("webRemote.port")
        }
        return w
    }

    fun resolveRestoredBootConfig(restored: BootAutoLaunchConfig, cur: BootAutoLaunchConfig, currentBootId: String = ""): BootAutoLaunchConfig {
        val pkg = sanitizeNonSelfPkg(restored.packageName)
        val enabled = restored.enabled && pkg.isNotEmpty()
        val curPkg = sanitizeNonSelfPkg(cur.packageName)
        val curEnabled = cur.enabled && curPkg.isNotEmpty()
        val cleanBootId = sanitizeAndTruncateText(currentBootId, 64)
        val transitioned = enabled && (!curEnabled || pkg != curPkg)
        val bootIdToKeep = if (transitioned && cleanBootId.isNotEmpty()) cleanBootId else sanitizeAndTruncateText(cur.lastHandledBootId, 64)
        return BootAutoLaunchConfig(enabled = enabled, packageName = pkg, lastHandledBootId = bootIdToKeep)
    }

    fun mergeRestoredState(restored: LauncherState, cur: LauncherState): LauncherState = mergeRestoredState(restored, cur, "")

    fun mergeRestoredState(restored: LauncherState, cur: LauncherState, currentBootId: String): LauncherState {
        val hidden = sanitizeLayoutList(restored.layout.hiddenPackages).toSet()
        val keepSolar = restored.features.weather.isConfigured && restored.features.weather == cur.features.weather
        val mergedNight = if (keepSolar) restored.features.night.copy(sunriseMin = cur.features.night.sunriseMin, sunsetMin = cur.features.night.sunsetMin)
        else restored.features.night.copy(sunriseMin = NightConfig.UNSET_SOLAR_MIN, sunsetMin = NightConfig.UNSET_SOLAR_MIN)
        return LauncherState(
            appearance = restored.appearance.copy(wallpaperIndices = cur.appearance.wallpaperIndices),
            layout = AppsLayoutState(sanitizeLayoutList(restored.layout.dockOrder, hidden), sanitizeLayoutList(restored.layout.pinnedPackages, hidden), hidden),
            features = restored.features.copy(
                night = mergedNight,
                bootAutoLaunch = resolveRestoredBootConfig(restored.features.bootAutoLaunch, cur.features.bootAutoLaunch, currentBootId),
                webRemote = restored.features.webRemote.copy(pin = cur.features.webRemote.pin)
            )
        )
    }

    private fun decodeAppearance(map: Map<*, *>?, base: AppearanceState): AppearanceState = if (map == null) base else base.copy(
        homeMode = parseEnum(map["homeMode"] as? String, HomeMode.entries) ?: base.homeMode,
        wallpaperSource = parseEnum(map["wallpaperSource"] as? String, WallpaperSource.entries) ?: base.wallpaperSource,
        wallpaperIntervalMin = (MiniJson.asInt(map["wallpaperIntervalMin"]) ?: base.wallpaperIntervalMin).coerceIn(0, AppearanceState.MAX_WP_INTERVAL_MIN),
        dimPercent = (MiniJson.asInt(map["dimPercent"]) ?: base.dimPercent).coerceIn(0, 70),
        showClock = (map["showClock"] as? Boolean) ?: base.showClock,
        ambientTimeoutMin = (MiniJson.asInt(map["ambientTimeoutMin"]) ?: base.ambientTimeoutMin).coerceIn(0, AppearanceState.MAX_AMBIENT_MIN),
        clockStyle = parseEnum(map["clockStyle"] as? String, AmbientClockStyle.entries) ?: base.clockStyle,
        wallpaperLocked = (map["wallpaperLocked"] as? Boolean) ?: base.wallpaperLocked,
        dockPinnedOnly = (map["dockPinnedOnly"] as? Boolean) ?: base.dockPinnedOnly
    )

    private fun decodeLayout(map: Map<*, *>?, base: AppsLayoutState): AppsLayoutState {
        if (map == null) return base
        val hidden = sanitizeLayoutList((map["hiddenPackages"] as? List<*>) ?: base.hiddenPackages.toList()).toSet()
        return AppsLayoutState(dockOrder = sanitizeLayoutList((map["dockOrder"] as? List<*>) ?: base.dockOrder, hidden), pinnedPackages = sanitizeLayoutList((map["pinnedPackages"] as? List<*>) ?: base.pinnedPackages, hidden), hiddenPackages = hidden)
    }

    private fun decodeFeatures(root: Map<String, Any?>, base: FeatureState): FeatureState? {
        val weather = decodeWeather(root["weather"] as? Map<*, *>, base.weather) ?: return null
        val wol = decodeWol(root["wol"] as? Map<*, *>, base.wol) ?: return null
        val bn = if (weather.isConfigured && weather == base.weather) base.night else base.night.copy(sunriseMin = NightConfig.UNSET_SOLAR_MIN, sunsetMin = NightConfig.UNSET_SOLAR_MIN)
        val night = (root["night"] as? Map<*, *>)?.let { nm ->
            bn.copy(
                mode = parseEnum(nm["mode"] as? String, NightMode.entries) ?: bn.mode,
                startHour = (MiniJson.asInt(nm["startHour"]) ?: bn.startHour).coerceIn(0, 23),
                endHour = (MiniJson.asInt(nm["endHour"]) ?: bn.endHour).coerceIn(0, 23),
                nightDimPercent = (MiniJson.asInt(nm["nightDimPercent"]) ?: bn.nightDimPercent).coerceIn(30, 82),
                useSunSchedule = (nm["useSunSchedule"] as? Boolean) ?: bn.useSunSchedule
            )
        } ?: bn
        val webRemote = (root["webRemote"] as? Map<*, *>)?.let { wm ->
            WebRemoteConfig((wm["enabled"] as? Boolean) ?: base.webRemote.enabled, (MiniJson.asInt(wm["port"]) ?: base.webRemote.port).coerceIn(1024, 65535), base.webRemote.pin)
        } ?: base.webRemote
        return FeatureState(night, ((root["sleep"] as? Map<*, *>)?.get("hdmiOff") as? Boolean) ?: base.sleepHdmiOff, weather, decodeBoot(root["bootAutoLaunch"] as? Map<*, *>, base.bootAutoLaunch), wol, webRemote)
    }

    private fun decodeWeather(map: Map<*, *>?, base: WeatherConfig): WeatherConfig? {
        if (map == null) return base
        if (!map.containsKey("cityName")) return null
        val rawCity = map["cityName"]; val rawLat = map["latitude"]; val rawLon = map["longitude"]
        if ((rawCity == null || (rawCity is String && rawCity.isBlank())) && rawLat == null && rawLon == null) return WeatherConfig()
        if (rawCity !is String) return null
        val city = sanitizeAndTruncateText(rawCity, 64)
        val lat = MiniJson.asDouble(rawLat) ?: return null; val lon = MiniJson.asDouble(rawLon) ?: return null
        return if (city.isNotEmpty() && lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) WeatherConfig(city, lat, lon) else null
    }

    private fun decodeBoot(map: Map<*, *>?, base: BootAutoLaunchConfig): BootAutoLaunchConfig {
        val safeBasePkg = sanitizeNonSelfPkg(base.packageName)
        if (map == null) return base.copy(enabled = base.enabled && safeBasePkg.isNotEmpty(), packageName = safeBasePkg)
        if (map.containsKey("packageName")) {
            val clean = (map["packageName"] as? String)?.takeIf { it.isNotEmpty() }?.let(::sanitizeNonSelfPkg).orEmpty()
            return if (clean.isEmpty()) base.copy(enabled = false, packageName = "") else base.copy(enabled = (map["enabled"] as? Boolean) ?: base.enabled, packageName = clean)
        }
        return base.copy(enabled = if (safeBasePkg.isEmpty()) false else ((map["enabled"] as? Boolean) ?: base.enabled), packageName = safeBasePkg)
    }

    private fun decodeWol(map: Map<*, *>?, base: WolTarget): WolTarget? {
        if (map == null) return base
        val cleanMac = if (map.containsKey("mac")) {
            val rawMac = map["mac"] as? String ?: return null
            if (WebRemoteProtocol.hasForbiddenTextChar(rawMac)) return null
            rawMac.trim { it == ' ' }.let { if (it.isEmpty()) "" else CustomShortcuts.normalizeMac(it) ?: return null }
        } else base.mac
        val rawName = map["name"] as? String
        val bcast = if (map.containsKey("broadcastIp")) (map["broadcastIp"] as? String)?.let(CustomShortcuts::normalizeLanBroadcastIp) ?: WolTarget.DEFAULT_BROADCAST else base.broadcastIp
        return WolTarget(if (rawName != null) sanitizeAndTruncateText(rawName, 32).ifEmpty { WolTarget.DEFAULT_NAME } else base.name, cleanMac, bcast)
    }

    private fun <T : Enum<T>> parseEnum(name: String?, entries: List<T>): T? {
        if (name == null || WebRemoteProtocol.hasForbiddenTextChar(name)) return null
        val trimmed = name.trim { it == ' ' }
        return entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
    }
}
