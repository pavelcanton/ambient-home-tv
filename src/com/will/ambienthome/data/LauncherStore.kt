package com.will.ambienthome.data

import android.content.Context
import android.content.SharedPreferences
import com.will.ambienthome.model.*
import java.security.SecureRandom
import java.util.WeakHashMap

/**
 * Единое атомарное хранилище состояния Ambient Home 3.2.2 поверх SharedPreferences.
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

    private val wpCache: WpIndexCache = synchronized(STORE_LOCK) {
        WP_INDEX_CACHES.getOrPut(sp) { WpIndexCache() }
    }

    init {
        synchronized(MUTATION_LOCK) {
            synchronized(STORE_LOCK) {
                migrateLegacyIfNeeded(legacySpProvider)
                cleanupOrphanKeys()
                readWallpaperIndices(readActiveWallpaperSource())
            }
        }
    }

    fun readState(): LauncherState = synchronized(STORE_LOCK) {
        LauncherState(appearance = readAppearance(), layout = readLayout(), features = readFeatures())
    }

    fun readWebRemotePin(): String = synchronized(STORE_LOCK) {
        sanitizePin(safeGetString(sp, KEY_WEB_PIN, "").orEmpty())
    }

    fun updateAppearance(transform: (AppearanceState) -> AppearanceState): LauncherState = synchronized(MUTATION_LOCK) {
        synchronized(STORE_LOCK) {
            val updated = normalizeAppearance(transform(readAppearance()))
            writeAppearance(updated)
            LauncherState(appearance = readAppearance(), layout = readLayout(), features = readFeatures())
        }
    }

    fun updateAppsLayout(transform: (AppsLayoutState) -> AppsLayoutState): LauncherState = synchronized(MUTATION_LOCK) {
        synchronized(STORE_LOCK) {
            val updated = normalizeLayout(transform(readLayout()))
            writeLayout(updated)
            LauncherState(appearance = readAppearance(), layout = updated, features = readFeatures())
        }
    }

    fun updateFeatures(transform: (FeatureState) -> FeatureState): LauncherState = synchronized(MUTATION_LOCK) {
        synchronized(STORE_LOCK) {
            val updated = normalizeFeatures(transform(readFeatures()))
            writeFeatures(updated)
            LauncherState(appearance = readAppearance(), layout = readLayout(), features = updated)
        }
    }

    private fun editAll(ap: AppearanceState, ly: AppsLayoutState, ft: FeatureState): SharedPreferences.Editor =
        sp.edit().also { putAppearance(it, ap); putLayout(it, ly); putFeatures(it, ft) }

    fun replaceState(transform: (LauncherState) -> LauncherState): LauncherState = synchronized(MUTATION_LOCK) {
        synchronized(STORE_LOCK) {
            val current = LauncherState(readAppearance(), readLayout(), readFeatures())
            val next = transform(current)
            val ap = normalizeAppearance(next.appearance); val ly = normalizeLayout(next.layout); val ft = normalizeFeatures(next.features)
            editAll(ap, ly, ft).apply()
            syncRamWallpaperIndices(ap)
            LauncherState(appearance = readAppearance(), layout = ly, features = ft)
        }
    }

    internal fun replaceStateCommit(transform: (LauncherState) -> LauncherState?): Triple<Boolean, LauncherState, LauncherState> =
        synchronized(MUTATION_LOCK) {
            lateinit var current: LauncherState
            var ap: AppearanceState? = null; var ly: AppsLayoutState? = null; var ft: FeatureState? = null
            var edit: SharedPreferences.Editor? = null
            synchronized(STORE_LOCK) {
                current = LauncherState(readAppearance(), readLayout(), readFeatures())
                val next = transform(current) ?: return@synchronized
                ap = normalizeAppearance(next.appearance); ly = normalizeLayout(next.layout); ft = normalizeFeatures(next.features)
                edit = editAll(ap!!, ly!!, ft!!)
            }
            val e = edit ?: return@synchronized Triple(false, current, current)
            if (!e.commit()) return@synchronized Triple(false, current, current)
            val after = synchronized(STORE_LOCK) { syncRamWallpaperIndices(ap!!); LauncherState(readAppearance(), ly!!, ft!!) }
            Triple(true, current, after)
        }

    internal fun canonicalizeState(state: LauncherState): LauncherState {
        val ap = normalizeAppearance(state.appearance)
        val fullWp = LinkedHashMap<WallpaperSource, Int>(WallpaperSource.entries.size)
        for (src in WallpaperSource.entries) fullWp[src] = (ap.wallpaperIndices[src] ?: 0).coerceAtLeast(0)
        return LauncherState(ap.copy(wallpaperIndices = fullWp), normalizeLayout(state.layout), normalizeFeatures(state.features))
    }

    internal fun replaceStateIfChanged(
        resolveCandidate: (LauncherState) -> LauncherState?,
        beforeCommit: ((LauncherState) -> Boolean)? = null,
        syncCommit: Boolean = false,
        stageBeforeCommit: ((LauncherState) -> ((LauncherState, Boolean) -> Boolean)?)? = null
    ): Triple<Int, LauncherState, LauncherState> {
        val snapBefore = readState()
        val initDecoded = resolveCandidate(snapBefore) ?: return Triple(-1, snapBefore, snapBefore)
        if (canonicalMergeCandidate(initDecoded, snapBefore) == snapBefore) return Triple(0, snapBefore, snapBefore)
        val finalizeStage: ((LauncherState, Boolean) -> Boolean)? = when {
            stageBeforeCommit != null -> stageBeforeCommit(snapBefore) ?: return Triple(-2, snapBefore, snapBefore)
            beforeCommit != null -> if (!beforeCommit(snapBefore)) return Triple(-2, snapBefore, snapBefore) else null
            else -> null
        }
        var stageSettled = false
        lateinit var current: LauncherState
        try {
            return synchronized(MUTATION_LOCK) {
                var status = 1
                var ap: AppearanceState? = null; var ly: AppsLayoutState? = null; var ft: FeatureState? = null
                synchronized(STORE_LOCK) {
                    current = LauncherState(readAppearance(), readLayout(), readFeatures())
                    val decoded = resolveCandidate(current)
                    if (decoded == null) { status = -1; return@synchronized }
                    val merged = canonicalMergeCandidate(decoded, current)
                    if (merged == current) { status = 0; return@synchronized }
                    ap = merged.appearance; ly = merged.layout; ft = merged.features
                }
                if (status != 1) {
                    stageSettled = true; finalizeStage?.invoke(current, false)
                    return@synchronized Triple(status, current, current)
                }
                if (syncCommit) {
                    if (finalizeStage != null && !finalizeStage(current, true)) {
                        stageSettled = true
                        return@synchronized Triple(-2, current, current)
                    }
                    val edit = synchronized(STORE_LOCK) { editAll(ap!!, ly!!, ft!!) }
                    if (!edit.commit()) {
                        stageSettled = true; finalizeStage?.invoke(current, false)
                        return@synchronized Triple(-3, current, current)
                    }
                    stageSettled = true
                    val after = synchronized(STORE_LOCK) { syncRamWallpaperIndices(ap!!); LauncherState(readAppearance(), ly!!, ft!!) }
                    Triple(1, current, after)
                } else {
                    val after = synchronized(STORE_LOCK) { editAll(ap!!, ly!!, ft!!).apply(); syncRamWallpaperIndices(ap!!); LauncherState(readAppearance(), ly!!, ft!!) }
                    stageSettled = true; finalizeStage?.invoke(current, true)
                    Triple(1, current, after)
                }
            }
        } finally {
            if (!stageSettled) try { finalizeStage?.invoke(snapBefore, false) } catch (_: Throwable) {}
        }
    }

    private fun canonicalMergeCandidate(decoded: LauncherState, base: LauncherState): LauncherState {
        val normAp = normalizeAppearance(decoded.appearance)
        val fullWp = LinkedHashMap<WallpaperSource, Int>(WallpaperSource.entries.size)
        for (src in WallpaperSource.entries) {
            fullWp[src] = (normAp.wallpaperIndices[src] ?: base.appearance.wallpaperIndices[src] ?: 0).coerceAtLeast(0)
        }
        return LauncherState(normAp.copy(wallpaperIndices = fullWp), normalizeLayout(decoded.layout), normalizeFeatures(decoded.features))
    }

    fun wallpaperIndexFor(source: WallpaperSource): Int = synchronized(STORE_LOCK) {
        val ord = source.ordinal
        if (wpCache.dirty[ord]) return@synchronized wpCache.ram[ord]
        val diskVal = readDiskWallpaperIndex(source, readActiveWallpaperSource(), safeGetInt(sp, KEY_WP_INDEX, 0).coerceAtLeast(0))
        wpCache.ram[ord] = diskVal; wpCache.persisted[ord] = diskVal
        diskVal
    }

    fun recordWallpaperIndex(source: WallpaperSource, index: Int, persistImmediately: Boolean) {
        synchronized(MUTATION_LOCK) {
            synchronized(STORE_LOCK) {
                val safe = index.coerceAtLeast(0); val ord = source.ordinal; val rawDisk = rawDiskWallpaperIndex(source)
                if (persistImmediately) {
                    if (rawDisk != safe) sp.edit().putInt(wpIndexKey(source), safe).apply()
                    wpCache.ram[ord] = safe; wpCache.persisted[ord] = safe; wpCache.dirty[ord] = false
                } else {
                    wpCache.ram[ord] = safe; wpCache.persisted[ord] = rawDisk.coerceAtLeast(0); wpCache.dirty[ord] = (rawDisk != safe)
                }
            }
        }
    }

    fun flushWallpaperIndices() {
        synchronized(MUTATION_LOCK) {
            synchronized(STORE_LOCK) {
                var edit: SharedPreferences.Editor? = null
                val toClear = BooleanArray(WallpaperSource.entries.size); val values = IntArray(WallpaperSource.entries.size)
                for (src in WallpaperSource.entries) {
                    val ord = src.ordinal
                    if (wpCache.dirty[ord]) {
                        val cur = wpCache.ram[ord]
                        if (rawDiskWallpaperIndex(src) != cur) edit = (edit ?: sp.edit()).putInt(wpIndexKey(src), cur)
                        toClear[ord] = true; values[ord] = cur
                    }
                }
                edit?.apply()
                for (ord in toClear.indices) if (toClear[ord]) { wpCache.persisted[ord] = values[ord]; wpCache.dirty[ord] = false }
            }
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
            wallpaperIntervalMin = safeGetInt(sp, KEY_WP_INTERVAL, AppearanceState.DEFAULT_WP_INTERVAL_MIN)
                .coerceIn(0, AppearanceState.MAX_WP_INTERVAL_MIN),
            dimPercent = safeGetInt(sp, KEY_DIM, AppearanceState.DEFAULT_DIM_PERCENT).coerceIn(0, 70),
            showClock = safeGetBoolean(sp, KEY_CLOCK, true),
            ambientTimeoutMin = safeGetInt(sp, KEY_AMBIENT_TIMEOUT, AppearanceState.DEFAULT_AMBIENT_MIN)
                .coerceIn(0, AppearanceState.MAX_AMBIENT_MIN),
            clockStyle = AmbientClockStyle.fromCode(safeGetInt(sp, KEY_CLOCK_STYLE, AmbientClockStyle.THIN.code)),
            wallpaperLocked = safeGetBoolean(sp, KEY_WP_LOCKED, false),
            dockPinnedOnly = safeGetBoolean(sp, KEY_DOCK_PINNED_ONLY, false)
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
                nightDimPercent = safeGetInt(sp, KEY_NIGHT_DIM, NightConfig.DEFAULT_NIGHT_DIM),
                useSunSchedule = safeGetBoolean(sp, KEY_NIGHT_USE_SUN, false),
                sunriseMin = safeGetInt(sp, KEY_NIGHT_SUNRISE_MIN, NightConfig.UNSET_SOLAR_MIN),
                sunsetMin = safeGetInt(sp, KEY_NIGHT_SUNSET_MIN, NightConfig.UNSET_SOLAR_MIN)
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
            wpCache.persisted[ord] = diskVal
            val effective = if (wpCache.dirty[ord]) wpCache.ram[ord] else {
                wpCache.ram[ord] = diskVal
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
        val legacy = if (sp.contains(KEY_WP_INDEX)) safeGetInt(sp, KEY_WP_INDEX, 0).coerceAtLeast(0) else 0
        return if (legacy > 0 && src == readActiveWallpaperSource()) -1 else 0
    }

    private fun readLayout(): AppsLayoutState {
        val hidden = readOrderedList(KEY_HIDDEN).filterNot { it.equals(SELF_PACKAGE, ignoreCase = true) }.toSet()
        return AppsLayoutState(
            dockOrder = readOrderedList(KEY_DOCK_ORDER).filterNot { it in hidden },
            pinnedPackages = readOrderedList(KEY_PINNED).filterNot { it in hidden },
            hiddenPackages = hidden
        )
    }

    private fun readOrderedList(key: String): List<String> {
        val raw = safeGetString(sp, key, null) ?: return emptyList()
        return sanitizePackageList(raw.split('\n'))
    }

    private fun normalizeAppearance(state: AppearanceState): AppearanceState = state.copy(
        wallpaperIntervalMin = state.wallpaperIntervalMin.coerceIn(0, AppearanceState.MAX_WP_INTERVAL_MIN),
        dimPercent = state.dimPercent.coerceIn(0, 70),
        ambientTimeoutMin = state.ambientTimeoutMin.coerceIn(0, AppearanceState.MAX_AMBIENT_MIN),
        wallpaperIndices = state.wallpaperIndices.mapValues { (_, idx) -> idx.coerceAtLeast(0) }
    )

    private fun normalizeLayout(state: AppsLayoutState): AppsLayoutState {
        val hidden = sanitizePackageList(state.hiddenPackages)
            .filterNot { it.equals(SELF_PACKAGE, ignoreCase = true) }
            .toSet()
        return AppsLayoutState(
            dockOrder = sanitizePackageList(state.dockOrder).filterNot { it in hidden },
            pinnedPackages = sanitizePackageList(state.pinnedPackages).filterNot { it in hidden },
            hiddenPackages = hidden
        )
    }

    private fun normalizeFeatures(f: FeatureState): FeatureState {
        val cleanMac = CustomShortcuts.normalizeMac(f.wol.mac).orEmpty()
        val cleanCity = sanitizeTextField(f.weather.cityName, 64)
        val validCoords = cleanCity.isNotEmpty() && f.weather.latitude.isFinite() && f.weather.longitude.isFinite() &&
            f.weather.latitude in -90.0..90.0 && f.weather.longitude in -180.0..180.0
        val cleanPin = sanitizePin(f.webRemote.pin)
        val rawBootPkg = sanitizePackageName(f.bootAutoLaunch.packageName).orEmpty()
        val isSelfBoot = BootAutoLaunch.isSelfPackage(rawBootPkg)
        val finalBootPkg = if (isSelfBoot) "" else rawBootPkg
        val validSolar = f.night.sunriseMin in 0..1439 && f.night.sunsetMin in 0..1439 && f.night.sunriseMin != f.night.sunsetMin
        return f.copy(
            night = f.night.copy(
                startHour = f.night.startHour.coerceIn(0, 23),
                endHour = f.night.endHour.coerceIn(0, 23),
                nightDimPercent = f.night.nightDimPercent.coerceIn(30, 82),
                sunriseMin = if (validSolar) f.night.sunriseMin else NightConfig.UNSET_SOLAR_MIN,
                sunsetMin = if (validSolar) f.night.sunsetMin else NightConfig.UNSET_SOLAR_MIN
            ),
            weather = if (validCoords) WeatherConfig(cleanCity, f.weather.latitude, f.weather.longitude) else WeatherConfig(),
            bootAutoLaunch = f.bootAutoLaunch.copy(
                enabled = if (finalBootPkg.isEmpty()) false else f.bootAutoLaunch.enabled,
                packageName = finalBootPkg,
                lastHandledBootId = sanitizeTextField(f.bootAutoLaunch.lastHandledBootId, 64)
            ),
            wol = WolTarget(
                name = sanitizeTextField(f.wol.name, 32).ifEmpty { WolTarget.DEFAULT_NAME },
                mac = cleanMac,
                broadcastIp = CustomShortcuts.normalizeLanBroadcastIp(f.wol.broadcastIp)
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
            .putBoolean(KEY_WP_LOCKED, state.wallpaperLocked)
            .putBoolean(KEY_DOCK_PINNED_ONLY, state.dockPinnedOnly)
        if (sp.contains(KEY_WP_INDEX)) {
            val prevActive = readActiveWallpaperSource()
            val legacyIdx = safeGetInt(sp, KEY_WP_INDEX, 0).coerceAtLeast(0)
            if (!sp.contains(wpIndexKey(prevActive)) && !state.wallpaperIndices.containsKey(prevActive)) {
                edit.putInt(wpIndexKey(prevActive), legacyIdx)
            }
            if (state.wallpaperSource != prevActive && !sp.contains(wpIndexKey(state.wallpaperSource)) && !state.wallpaperIndices.containsKey(state.wallpaperSource)) {
                edit.putInt(wpIndexKey(state.wallpaperSource), 0)
            }
            edit.remove(KEY_WP_INDEX)
        }
        for ((src, idx) in state.wallpaperIndices) {
            edit.putInt(wpIndexKey(src), idx)
        }
    }

    private fun syncRamWallpaperIndices(state: AppearanceState) {
        for ((src, idx) in state.wallpaperIndices) {
            val ord = src.ordinal
            wpCache.ram[ord] = idx
            wpCache.persisted[ord] = idx
            wpCache.dirty[ord] = false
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
            .putBoolean(KEY_NIGHT_USE_SUN, f.night.useSunSchedule)
            .putInt(KEY_NIGHT_SUNRISE_MIN, f.night.sunriseMin)
            .putInt(KEY_NIGHT_SUNSET_MIN, f.night.sunsetMin)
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

    private fun safeGetInt(prefs: SharedPreferences, key: String, def: Int): Int = try { prefs.getInt(key, def) } catch (_: ClassCastException) { def }
    private fun safeGetBoolean(prefs: SharedPreferences, key: String, def: Boolean): Boolean = try { prefs.getBoolean(key, def) } catch (_: ClassCastException) { def }
    private fun safeGetString(prefs: SharedPreferences, key: String, def: String? = null): String? = try { prefs.getString(key, def) } catch (_: ClassCastException) { def }

    companion object {
        private const val FILE_NAME = "ambient_home_v2"; private const val LEGACY_FILE_NAME = "home"
        private const val KEY_MIGRATED = "migrated_v2"; private const val KEY_ORPHAN_ROTATE_NOW = "rotate_now"
        private const val KEY_MODE = "mode"; private const val KEY_WP_SOURCE = "wp_source"
        private const val KEY_WP_INDEX = "wp_index"; private const val KEY_WP_INDEX_PREFIX = "wp_index_"
        private const val KEY_WP_INTERVAL = "wp_interval"; private const val KEY_DIM = "dim"
        private const val KEY_CLOCK = "clock"; private const val KEY_AMBIENT_TIMEOUT = "ambient_timeout"
        private const val KEY_CLOCK_STYLE = "clock_style"; private const val KEY_WP_LOCKED = "wp_locked"
        private const val KEY_DOCK_PINNED_ONLY = "dock_pinned_only"; private const val SELF_PACKAGE = "com.will.ambienthome"
        private const val KEY_DOCK_ORDER = "dock_order"; private const val KEY_PINNED = "pinned_order"; private const val KEY_HIDDEN = "hidden_pkgs"
        private const val KEY_NIGHT_MODE = "night_mode"; private const val KEY_NIGHT_START = "night_start_hour"
        private const val KEY_NIGHT_END = "night_end_hour"; private const val KEY_NIGHT_DIM = "night_dim"
        private const val KEY_NIGHT_USE_SUN = "night_use_sun"; private const val KEY_NIGHT_SUNRISE_MIN = "night_sunrise_min"
        private const val KEY_NIGHT_SUNSET_MIN = "night_sunset_min"; private const val KEY_SLEEP_HDMI_OFF = "sleep_hdmi_off"
        private const val KEY_WEATHER_CITY = "weather_city"; private const val KEY_WEATHER_LAT = "weather_lat"; private const val KEY_WEATHER_LON = "weather_lon"
        private const val KEY_BOOT_ENABLED = "boot_launch_enabled"; private const val KEY_BOOT_PKG = "boot_launch_pkg"; private const val KEY_BOOT_LAST_ID = "boot_last_id"
        private const val KEY_WOL_NAME = "wol_name"; private const val KEY_WOL_MAC = "wol_mac"; private const val KEY_WOL_BCAST = "wol_bcast"
        private const val KEY_WEB_ENABLED = "web_remote_enabled"; private const val KEY_WEB_PORT = "web_remote_port"; private const val KEY_WEB_PIN = "web_remote_pin"

        private class WpIndexCache {
            val ram = IntArray(WallpaperSource.entries.size)
            val persisted = IntArray(WallpaperSource.entries.size)
            val dirty = BooleanArray(WallpaperSource.entries.size)
        }

        private val STORE_LOCK = Any()
        private val MUTATION_LOCK = Any()
        private val WP_INDEX_CACHES = WeakHashMap<SharedPreferences, WpIndexCache>()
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

        internal fun sanitizePackageName(raw: String): String? =
            BackupSchemaCodec.sanitizePackageName(raw)

        internal fun sanitizePackageList(items: Iterable<*>, maxItems: Int = MAX_LAYOUT_ITEMS): List<String> =
            BackupSchemaCodec.sanitizePackageList(items, maxItems)

        internal fun sanitizeTextField(raw: String, maxLen: Int): String =
            sanitizeAndTruncateText(raw, maxLen)
    }
}
