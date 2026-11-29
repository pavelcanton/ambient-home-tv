package com.will.ambienthome.data

import android.content.Context
import android.content.SharedPreferences
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AppearanceState
import com.will.ambienthome.model.AppsLayoutState
import com.will.ambienthome.model.BootAutoLaunchConfig
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.FeatureState
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WebRemoteConfig
import com.will.ambienthome.model.WolTarget
import java.security.SecureRandom

/**
 * Единое атомарное хранилище состояния Ambient Home 3.0.0 поверх SharedPreferences.
 * Владеет RAM-буфером индексов обоев на каждый WallpaperSource (без EnumMap и лишних записей на флеш)
 * и сохраняет 100% обратную совместимость ключей с v2.0.x–v2.1.1 при обновлении.
 */
class LauncherStore private constructor(
    private val sp: SharedPreferences,
    legacySpProvider: () -> SharedPreferences?
) {

    constructor(ctx: Context) : this(
        sp = ctx.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE),
        legacySpProvider = { ctx.getSharedPreferences(LEGACY_FILE_NAME, Context.MODE_PRIVATE) }
    )

    internal constructor(
        sp: SharedPreferences,
        legacySp: SharedPreferences?
    ) : this(sp = sp, legacySpProvider = { legacySp })

    private val ramWpIndices = IntArray(WallpaperSource.entries.size)
    private val persistedWpIndices = IntArray(WallpaperSource.entries.size)
    private val dirtyWpIndices = BooleanArray(WallpaperSource.entries.size)

    init {
        synchronized(STORE_LOCK) {
            migrateLegacyIfNeeded(legacySpProvider)
            cleanupOrphanKeys()
            readWallpaperIndices(readActiveWallpaperSource())
        }
    }

    fun readState(): LauncherState = synchronized(STORE_LOCK) {
        LauncherState(
            appearance = readAppearance(),
            layout = readLayout(),
            features = readFeatures()
        )
    }

    fun updateAppearance(transform: (AppearanceState) -> AppearanceState): LauncherState = synchronized(STORE_LOCK) {
        val current = readAppearance()
        val updated = normalizeAppearance(transform(current))
        writeAppearance(updated)
        LauncherState(appearance = readAppearance(), layout = readLayout(), features = readFeatures())
    }

    fun updateAppsLayout(transform: (AppsLayoutState) -> AppsLayoutState): LauncherState = synchronized(STORE_LOCK) {
        val current = readLayout()
        val updated = normalizeLayout(transform(current))
        writeLayout(updated)
        LauncherState(appearance = readAppearance(), layout = updated, features = readFeatures())
    }

    fun updateFeatures(transform: (FeatureState) -> FeatureState): LauncherState = synchronized(STORE_LOCK) {
        val current = readFeatures()
        val updated = normalizeFeatures(transform(current))
        writeFeatures(updated)
        LauncherState(appearance = readAppearance(), layout = readLayout(), features = updated)
    }

    fun replaceState(transform: (LauncherState) -> LauncherState): LauncherState = synchronized(STORE_LOCK) {
        val current = LauncherState(
            appearance = readAppearance(),
            layout = readLayout(),
            features = readFeatures()
        )
        val next = transform(current)
        val ap = normalizeAppearance(next.appearance)
        val ly = normalizeLayout(next.layout)
        val ft = normalizeFeatures(next.features)
        val edit = sp.edit()
        putAppearance(edit, ap)
        putLayout(edit, ly)
        putFeatures(edit, ft)
        edit.apply()
        syncRamWallpaperIndices(ap)
        LauncherState(appearance = readAppearance(), layout = ly, features = ft)
    }

    fun wallpaperIndexFor(source: WallpaperSource): Int = synchronized(STORE_LOCK) {
        val ord = source.ordinal
        if (dirtyWpIndices[ord]) return@synchronized ramWpIndices[ord]
        val diskVal = readDiskWallpaperIndex(source, readActiveWallpaperSource(), safeGetInt(sp, KEY_WP_INDEX, 0).coerceAtLeast(0))
        ramWpIndices[ord] = diskVal
        persistedWpIndices[ord] = diskVal
        diskVal
    }

    fun recordWallpaperIndex(source: WallpaperSource, index: Int, persistImmediately: Boolean) {
        synchronized(STORE_LOCK) {
            val safe = index.coerceAtLeast(0)
            val ord = source.ordinal
            val rawDisk = rawDiskWallpaperIndex(source)
            ramWpIndices[ord] = safe
            if (persistImmediately) {
                if (rawDisk != safe) {
                    sp.edit().putInt(wpIndexKey(source), safe).apply()
                }
                persistedWpIndices[ord] = safe
                dirtyWpIndices[ord] = false
            } else {
                persistedWpIndices[ord] = rawDisk.coerceAtLeast(0)
                dirtyWpIndices[ord] = (rawDisk != safe)
            }
        }
    }

    fun flushWallpaperIndices() {
        synchronized(STORE_LOCK) {
            var edit: SharedPreferences.Editor? = null
            for (src in WallpaperSource.entries) {
                val ord = src.ordinal
                if (dirtyWpIndices[ord]) {
                    val cur = ramWpIndices[ord]
                    if (rawDiskWallpaperIndex(src) != cur) {
                        edit = (edit ?: sp.edit()).putInt(wpIndexKey(src), cur)
                    }
                    persistedWpIndices[ord] = cur
                    dirtyWpIndices[ord] = false
                }
            }
            edit?.apply()
        }
    }

    private fun readActiveWallpaperSource(): WallpaperSource =
        WallpaperSource.fromCode(safeGetInt(sp, KEY_WP_SOURCE, WallpaperSource.BUILTIN.code))

    private fun readAppearance(): AppearanceState {
        val source = readActiveWallpaperSource()
        return AppearanceState(
            homeMode = HomeMode.fromCode(safeGetInt(sp, KEY_MODE, HomeMode.DOCK.code)),
            wallpaperSource = source,
            wallpaperIndices = readWallpaperIndices(source),
            wallpaperIntervalMin = safeGetInt(sp, KEY_WP_INTERVAL, AppearanceState.DEFAULT_WP_INTERVAL_MIN).coerceAtLeast(0),
            dimPercent = safeGetInt(sp, KEY_DIM, AppearanceState.DEFAULT_DIM_PERCENT).coerceIn(0, 70),
            showClock = safeGetBoolean(sp, KEY_CLOCK, true),
            ambientTimeoutMin = safeGetInt(sp, KEY_AMBIENT_TIMEOUT, AppearanceState.DEFAULT_AMBIENT_MIN).coerceAtLeast(0),
            clockStyle = AmbientClockStyle.fromCode(safeGetInt(sp, KEY_CLOCK_STYLE, AmbientClockStyle.THIN.code))
        )
    }

    private fun readFeatures(): FeatureState {
        val latRaw = safeGetString(sp, KEY_WEATHER_LAT, null)?.toDoubleOrNull() ?: Double.NaN
        val lonRaw = safeGetString(sp, KEY_WEATHER_LON, null)?.toDoubleOrNull() ?: Double.NaN
        val raw = FeatureState(
            night = NightConfig(
                mode = NightMode.fromCode(safeGetInt(sp, KEY_NIGHT_MODE, NightMode.AUTO.code)),
                startHour = safeGetInt(sp, KEY_NIGHT_START, NightConfig.DEFAULT_START_HOUR),
                endHour = safeGetInt(sp, KEY_NIGHT_END, NightConfig.DEFAULT_END_HOUR),
                nightDimPercent = safeGetInt(sp, KEY_NIGHT_DIM, NightConfig.DEFAULT_NIGHT_DIM)
            ),
            sleepHdmiOff = safeGetBoolean(sp, KEY_SLEEP_HDMI_OFF, true),
            weather = WeatherConfig(
                cityName = safeGetString(sp, KEY_WEATHER_CITY, "").orEmpty(),
                latitude = latRaw,
                longitude = lonRaw
            ),
            bootAutoLaunch = BootAutoLaunchConfig(
                enabled = safeGetBoolean(sp, KEY_BOOT_ENABLED, false),
                packageName = safeGetString(sp, KEY_BOOT_PKG, "").orEmpty(),
                lastHandledBootId = safeGetString(sp, KEY_BOOT_LAST_ID, "").orEmpty()
            ),
            wol = WolTarget(
                name = safeGetString(sp, KEY_WOL_NAME, WolTarget.DEFAULT_NAME).orEmpty(),
                mac = safeGetString(sp, KEY_WOL_MAC, "").orEmpty(),
                broadcastIp = safeGetString(sp, KEY_WOL_BCAST, WolTarget.DEFAULT_BROADCAST).orEmpty()
            ),
            webRemote = WebRemoteConfig(
                enabled = safeGetBoolean(sp, KEY_WEB_ENABLED, true),
                port = safeGetInt(sp, KEY_WEB_PORT, WebRemoteConfig.DEFAULT_PORT),
                pin = safeGetString(sp, KEY_WEB_PIN, "").orEmpty()
            )
        )
        return normalizeFeatures(raw)
    }

    private fun readWallpaperIndices(activeSource: WallpaperSource): Map<WallpaperSource, Int> {
        val legacyIdx = safeGetInt(sp, KEY_WP_INDEX, 0).coerceAtLeast(0)
        val out = LinkedHashMap<WallpaperSource, Int>(WallpaperSource.entries.size)
        for (src in WallpaperSource.entries) {
            val ord = src.ordinal
            val diskVal = readDiskWallpaperIndex(src, activeSource, legacyIdx)
            persistedWpIndices[ord] = diskVal
            val effective = if (dirtyWpIndices[ord]) ramWpIndices[ord] else {
                ramWpIndices[ord] = diskVal
                diskVal
            }
            out[src] = effective
        }
        return out
    }

    private fun readDiskWallpaperIndex(
        src: WallpaperSource,
        activeSource: WallpaperSource,
        legacyIdx: Int
    ): Int {
        val key = wpIndexKey(src)
        return when {
            sp.contains(key) -> safeGetInt(sp, key, 0).coerceAtLeast(0)
            src == activeSource -> legacyIdx
            else -> 0
        }
    }

    private fun rawDiskWallpaperIndex(src: WallpaperSource): Int {
        val key = wpIndexKey(src)
        if (sp.contains(key)) return safeGetInt(sp, key, -1)
        val activeSource = readActiveWallpaperSource()
        return if (src == activeSource) safeGetInt(sp, KEY_WP_INDEX, 0).coerceAtLeast(0) else 0
    }

    private fun readLayout(): AppsLayoutState = AppsLayoutState(
        dockOrder = readOrderedList(KEY_DOCK_ORDER),
        pinnedPackages = readOrderedList(KEY_PINNED),
        hiddenPackages = readOrderedList(KEY_HIDDEN).toSet()
    )

    private fun readOrderedList(key: String): List<String> {
        val raw = safeGetString(sp, key, null) ?: return emptyList()
        return sanitizePackageList(raw.split('\n'))
    }

    private fun normalizeAppearance(state: AppearanceState): AppearanceState = state.copy(
        wallpaperIntervalMin = state.wallpaperIntervalMin.coerceAtLeast(0),
        dimPercent = state.dimPercent.coerceIn(0, 70),
        ambientTimeoutMin = state.ambientTimeoutMin.coerceAtLeast(0),
        wallpaperIndices = state.wallpaperIndices.mapValues { (_, idx) -> idx.coerceAtLeast(0) }
    )

    private fun normalizeLayout(state: AppsLayoutState): AppsLayoutState = AppsLayoutState(
        dockOrder = sanitizePackageList(state.dockOrder),
        pinnedPackages = sanitizePackageList(state.pinnedPackages),
        hiddenPackages = sanitizePackageList(state.hiddenPackages).toSet()
    )

    private fun normalizeFeatures(f: FeatureState): FeatureState {
        val cleanMac = CustomShortcuts.normalizeMac(f.wol.mac).orEmpty()
        val cleanCity = sanitizeTextField(f.weather.cityName, 64)
        val validCoords = cleanCity.isNotEmpty() && f.weather.latitude.isFinite() && f.weather.longitude.isFinite() &&
            f.weather.latitude in -90.0..90.0 && f.weather.longitude in -180.0..180.0
        val cleanPin = sanitizePin(f.webRemote.pin)
        return f.copy(
            night = f.night.copy(
                startHour = f.night.startHour.coerceIn(0, 23),
                endHour = f.night.endHour.coerceIn(0, 23),
                nightDimPercent = f.night.nightDimPercent.coerceIn(30, 82)
            ),
            weather = if (validCoords) {
                WeatherConfig(cleanCity, f.weather.latitude, f.weather.longitude)
            } else {
                WeatherConfig()
            },
            bootAutoLaunch = f.bootAutoLaunch.copy(
                packageName = sanitizePackageName(f.bootAutoLaunch.packageName).orEmpty(),
                lastHandledBootId = sanitizeTextField(f.bootAutoLaunch.lastHandledBootId, 64)
            ),
            wol = WolTarget(
                name = sanitizeTextField(f.wol.name, 32).ifEmpty { WolTarget.DEFAULT_NAME },
                mac = cleanMac,
                broadcastIp = CustomShortcuts.normalizeBroadcastIp(f.wol.broadcastIp)
            ),
            webRemote = WebRemoteConfig(
                enabled = f.webRemote.enabled,
                port = f.webRemote.port.coerceIn(1024, 65535),
                pin = cleanPin
            )
        )
    }

    private fun writeAppearance(state: AppearanceState) {
        val edit = sp.edit()
        putAppearance(edit, state)
        edit.apply()
        syncRamWallpaperIndices(state)
    }

    private fun putAppearance(edit: SharedPreferences.Editor, state: AppearanceState) {
        edit.putInt(KEY_MODE, state.homeMode.code)
            .putInt(KEY_WP_SOURCE, state.wallpaperSource.code)
            .putInt(KEY_WP_INTERVAL, state.wallpaperIntervalMin)
            .putInt(KEY_DIM, state.dimPercent)
            .putBoolean(KEY_CLOCK, state.showClock)
            .putInt(KEY_AMBIENT_TIMEOUT, state.ambientTimeoutMin)
            .putInt(KEY_CLOCK_STYLE, state.clockStyle.code)
        for ((src, idx) in state.wallpaperIndices) {
            edit.putInt(wpIndexKey(src), idx)
        }
    }

    private fun syncRamWallpaperIndices(state: AppearanceState) {
        for ((src, idx) in state.wallpaperIndices) {
            val ord = src.ordinal
            ramWpIndices[ord] = idx
            persistedWpIndices[ord] = idx
            dirtyWpIndices[ord] = false
        }
    }

    private fun writeLayout(state: AppsLayoutState) {
        val edit = sp.edit()
        putLayout(edit, state)
        edit.apply()
    }

    private fun putLayout(edit: SharedPreferences.Editor, state: AppsLayoutState) {
        if (state.dockOrder.isEmpty()) edit.remove(KEY_DOCK_ORDER)
        else edit.putString(KEY_DOCK_ORDER, state.dockOrder.joinToString("\n"))

        if (state.pinnedPackages.isEmpty()) edit.remove(KEY_PINNED)
        else edit.putString(KEY_PINNED, state.pinnedPackages.joinToString("\n"))

        if (state.hiddenPackages.isEmpty()) edit.remove(KEY_HIDDEN)
        else edit.putString(KEY_HIDDEN, state.hiddenPackages.sorted().joinToString("\n"))
    }

    private fun writeFeatures(f: FeatureState) {
        val edit = sp.edit()
        putFeatures(edit, f)
        edit.apply()
    }

    private fun putFeatures(edit: SharedPreferences.Editor, f: FeatureState) {
        edit.putInt(KEY_NIGHT_MODE, f.night.mode.code)
            .putInt(KEY_NIGHT_START, f.night.startHour)
            .putInt(KEY_NIGHT_END, f.night.endHour)
            .putInt(KEY_NIGHT_DIM, f.night.nightDimPercent)
            .putBoolean(KEY_SLEEP_HDMI_OFF, f.sleepHdmiOff)
            .putBoolean(KEY_BOOT_ENABLED, f.bootAutoLaunch.enabled)
            .putString(KEY_BOOT_PKG, f.bootAutoLaunch.packageName)
            .putString(KEY_BOOT_LAST_ID, f.bootAutoLaunch.lastHandledBootId)
            .putString(KEY_WOL_NAME, f.wol.name)
            .putString(KEY_WOL_MAC, f.wol.mac)
            .putString(KEY_WOL_BCAST, f.wol.broadcastIp)
            .putBoolean(KEY_WEB_ENABLED, f.webRemote.enabled)
            .putInt(KEY_WEB_PORT, f.webRemote.port)
            .putString(KEY_WEB_PIN, f.webRemote.pin)
        if (f.weather.isConfigured) {
            edit.putString(KEY_WEATHER_CITY, f.weather.cityName)
                .putString(KEY_WEATHER_LAT, f.weather.latitude.toString())
                .putString(KEY_WEATHER_LON, f.weather.longitude.toString())
        } else {
            edit.remove(KEY_WEATHER_CITY).remove(KEY_WEATHER_LAT).remove(KEY_WEATHER_LON)
        }
    }

    private fun wpIndexKey(source: WallpaperSource): String = "$KEY_WP_INDEX_PREFIX${source.code}"

    private fun cleanupOrphanKeys() {
        if (sp.contains(KEY_ORPHAN_ROTATE_NOW)) {
            sp.edit().remove(KEY_ORPHAN_ROTATE_NOW).apply()
        }
    }

    private fun migrateLegacyIfNeeded(legacySpProvider: () -> SharedPreferences?) {
        if (safeGetBoolean(sp, KEY_MIGRATED, false)) return
        val old = legacySpProvider()
        val edit = sp.edit().putBoolean(KEY_MIGRATED, true)
        if (old != null) {
            if (!sp.contains(KEY_MODE) && old.contains("mode")) {
                edit.putInt(KEY_MODE, safeGetInt(old, "mode", HomeMode.DOCK.code))
            }
            if (!sp.contains(KEY_WP_INTERVAL) && old.contains("interval")) {
                edit.putInt(KEY_WP_INTERVAL, safeGetInt(old, "interval", AppearanceState.DEFAULT_WP_INTERVAL_MIN))
            }
            if (!sp.contains(KEY_DIM) && old.contains("dim")) {
                edit.putInt(KEY_DIM, safeGetInt(old, "dim", AppearanceState.DEFAULT_DIM_PERCENT))
            }
            if (!sp.contains(KEY_CLOCK) && old.contains("clock")) {
                edit.putBoolean(KEY_CLOCK, safeGetBoolean(old, "clock", true))
            }
        }
        edit.apply()
    }

    private fun safeGetInt(prefs: SharedPreferences, key: String, def: Int): Int = try {
        prefs.getInt(key, def)
    } catch (_: ClassCastException) {
        def
    }

    private fun safeGetBoolean(prefs: SharedPreferences, key: String, def: Boolean): Boolean = try {
        prefs.getBoolean(key, def)
    } catch (_: ClassCastException) {
        def
    }

    private fun safeGetString(prefs: SharedPreferences, key: String, def: String? = null): String? = try {
        prefs.getString(key, def)
    } catch (_: ClassCastException) {
        def
    }

    companion object {
        private const val FILE_NAME = "ambient_home_v2"
        private const val LEGACY_FILE_NAME = "home"
        private const val KEY_MIGRATED = "migrated_v2"
        private const val KEY_ORPHAN_ROTATE_NOW = "rotate_now"
        private const val KEY_MODE = "mode"
        private const val KEY_WP_SOURCE = "wp_source"
        private const val KEY_WP_INDEX = "wp_index"
        private const val KEY_WP_INDEX_PREFIX = "wp_index_"
        private const val KEY_WP_INTERVAL = "wp_interval"
        private const val KEY_DIM = "dim"
        private const val KEY_CLOCK = "clock"
        private const val KEY_AMBIENT_TIMEOUT = "ambient_timeout"
        private const val KEY_CLOCK_STYLE = "clock_style"
        private const val KEY_DOCK_ORDER = "dock_order"
        private const val KEY_PINNED = "pinned_order"
        private const val KEY_HIDDEN = "hidden_pkgs"
        private const val KEY_NIGHT_MODE = "night_mode"
        private const val KEY_NIGHT_START = "night_start_hour"
        private const val KEY_NIGHT_END = "night_end_hour"
        private const val KEY_NIGHT_DIM = "night_dim"
        private const val KEY_SLEEP_HDMI_OFF = "sleep_hdmi_off"
        private const val KEY_WEATHER_CITY = "weather_city"
        private const val KEY_WEATHER_LAT = "weather_lat"
        private const val KEY_WEATHER_LON = "weather_lon"
        private const val KEY_BOOT_ENABLED = "boot_launch_enabled"
        private const val KEY_BOOT_PKG = "boot_launch_pkg"
        private const val KEY_BOOT_LAST_ID = "boot_last_id"
        private const val KEY_WOL_NAME = "wol_name"
        private const val KEY_WOL_MAC = "wol_mac"
        private const val KEY_WOL_BCAST = "wol_bcast"
        private const val KEY_WEB_ENABLED = "web_remote_enabled"
        private const val KEY_WEB_PORT = "web_remote_port"
        private const val KEY_WEB_PIN = "web_remote_pin"

        private val STORE_LOCK = Any()
        private val RNG = SecureRandom()

        internal const val MAX_LAYOUT_ITEMS = 512

        fun generatePin(): String {
            val sb = StringBuilder(6)
            for (i in 0 until 6) {
                sb.append(('0'.code + RNG.nextInt(10)).toChar())
            }
            return sb.toString()
        }

        fun sanitizePin(raw: String): String {
            if (raw.any { it !in '0'..'9' && it != ' ' }) return ""
            val digits = raw.filter { it in '0'..'9' }
            return if (digits.length == 6) digits else ""
        }

        internal fun sanitizePackageName(raw: String): String? {
            if (raw.any { it.code < 0x20 || it.code == 0x7F || it.code in 0x80..0x9F }) return null
            val trimmed = raw.trim { it == ' ' }
            return if (LanWebRemoteRouter.isValidPackageName(trimmed)) trimmed else null
        }

        internal fun sanitizePackageList(items: Iterable<*>, maxItems: Int = MAX_LAYOUT_ITEMS): List<String> {
            val seen = LinkedHashSet<String>()
            for (item in items) {
                val s = item as? String ?: continue
                val clean = sanitizePackageName(s) ?: continue
                seen.add(clean)
                if (seen.size >= maxItems) break
            }
            return seen.toList()
        }

        internal fun sanitizeTextField(raw: String, maxLen: Int): String {
            if (maxLen <= 0 || raw.isEmpty()) return ""
            val sb = StringBuilder(minOf(raw.length, maxLen + 16))
            var i = 0
            val len = raw.length
            while (i < len) {
                val ch = raw[i]
                if (isForbiddenTextCode(ch.code)) {
                    i++
                    continue
                }
                if (ch.isHighSurrogate()) {
                    if (i + 1 < len && raw[i + 1].isLowSurrogate()) {
                        sb.append(ch).append(raw[i + 1])
                        i += 2
                    } else {
                        i++
                    }
                } else if (ch.isLowSurrogate()) {
                    i++
                } else {
                    sb.append(ch)
                    i++
                }
            }
            val trimmed = sb.toString().trim()
            if (trimmed.length <= maxLen) return trimmed
            var cut = maxLen
            if (cut > 0 && trimmed[cut - 1].isHighSurrogate()) {
                cut--
            }
            return trimmed.substring(0, cut).trim()
        }

        private fun isForbiddenTextCode(code: Int): Boolean =
            code < 0x20 ||
                code == 0x7F ||
                code in 0x80..0x9F ||
                code == 0x2028 ||
                code == 0x2029 ||
                code in 0x202A..0x202E ||
                code in 0x2066..0x2069
    }
}
