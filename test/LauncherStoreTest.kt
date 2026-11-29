package com.will.ambienthome.data

import android.content.SharedPreferences
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AppearanceState
import com.will.ambienthome.model.AppsLayoutState
import com.will.ambienthome.model.BootAutoLaunchConfig
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.FeatureState
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WebRemoteConfig
import com.will.ambienthome.model.WolTarget
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hard independent test suite for LauncherStore & SettingsBackupCodec.
 * Uses an independent reference specification model (zero mirrored prod calls) to verify:
 * - Legacy v1.2 -> v2 migration, orphan key cleanup, per-source RAM wallpaper index buffering & flush
 * - 350+ seeded fuzz round-trips across all settings through both LauncherStore and SettingsBackupCodec
 * - Adversarial corrupted/malicious backup JSON payloads (schema errors, type confusion, 10k-item DoS,
 *   control-char/NUL/newline injection, path traversal, invalid MACs/IPs/coords, PIN overwrite attempts)
 * - Strict atomic rollback / zero partial state corruption when import write fails mid-way
 * - Multi-threaded concurrent store update safety
 */
object LauncherStoreTest {

    private var passed = 0
    private var failed = 0

    private fun check(name: String, condition: Boolean, detail: String = "") {
        if (condition) {
            passed++
        } else {
            failed++
            System.err.println("  FAIL [$name]${if (detail.isNotEmpty()) ": $detail" else ""}")
        }
    }

    private fun <T> checkEq(name: String, expected: T, actual: T) {
        check(name, expected == actual, "expected=$expected actual=$actual")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testFreshDefaultsAndNoSpuriousWrites()
        testLegacyMigrationGuardsAndNullLegacy()
        testOrphanRotateNowCleanup()
        testPerSourceWallpaperIndicesAndFlush()
        testLegacySingleWpIndexFallback()
        testAtomicAppearanceNormalizationAndPersistence()
        testAtomicLayoutNormalizationAndHiddenPersistence()
        testPartialWallpaperIndicesReturnParity()
        testInvalidDiskValuesClampedAndNormalizedOnRead()
        testDirtyRamWithUpdateAppearance()
        testV3FeaturesPersistenceAndPinSanitization()
        testSeededFuzzRoundTripsAgainstReferenceModel()
        testAdversarialBackupJsonPayloads()
        testAtomicImportRollbackNoPartialCorruption()
        testConcurrentMultiThreadStoreUpdates()
        testSurrogateBoundaryAndC1BidiBackupRoundTrip()
        testMultiInstanceWallpaperIndexCoherenceAndNoSilentSkip()
        testCorruptedSharedPrefsTypeMismatchNoCrashLoop()
        testPinPackageCtlWolBackupAndAtomicDiskIo()

        println("LauncherStoreTest: passed=$passed failed=$failed")
        if (failed > 0) {
            System.exit(1)
        }
    }

    // -------------------------------------------------------------------------
    // Independent Reference Specification Model (derived solely from spec/RFCs)
    // -------------------------------------------------------------------------

    private fun refStripControls(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            if (ch.code >= 0x20 && ch.code != 0x7F) sb.append(ch)
        }
        return sb.toString().trim()
    }

    private fun refIsValidPackage(pkg: String): Boolean {
        if (pkg.length !in 3..128) return false
        if (!pkg.contains('.') || pkg.startsWith('.') || pkg.endsWith('.') || pkg.contains("..")) return false
        for (ch in pkg) {
            val ok = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '.' || ch == '_'
            if (!ok) return false
        }
        return true
    }

    private fun refNormalizeMac(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        val hexOnly = when {
            t.contains(':') && !t.contains('-') -> {
                val parts = t.split(':')
                if (parts.size != 6 || parts.any { it.length != 2 }) return ""
                parts.joinToString("")
            }
            t.contains('-') && !t.contains(':') -> {
                val parts = t.split('-')
                if (parts.size != 6 || parts.any { it.length != 2 }) return ""
                parts.joinToString("")
            }
            !t.contains(':') && !t.contains('-') -> {
                if (t.length != 12) return ""
                t
            }
            else -> return ""
        }.uppercase()
        for (ch in hexOnly) {
            if (ch !in '0'..'9' && ch !in 'A'..'F') return ""
        }
        if (hexOnly == "000000000000" || hexOnly == "FFFFFFFFFFFF") return ""
        return (0 until 12 step 2).joinToString(":") { hexOnly.substring(it, it + 2) }
    }

    private fun refNormalizeBroadcastIp(raw: String): String {
        val t = raw.trim()
        val parts = t.split('.')
        if (parts.size != 4) return "255.255.255.255"
        for (p in parts) {
            if (p.isEmpty() || p.length > 3) return "255.255.255.255"
            if (p.length > 1 && p[0] == '0') return "255.255.255.255"
            if (!p.all { it in '0'..'9' }) return "255.255.255.255"
            val n = p.toInt()
            if (n !in 0..255) return "255.255.255.255"
        }
        return if (t == "0.0.0.0") "255.255.255.255" else t
    }

    private fun refSanitizePin(raw: String): String {
        val digits = raw.trim().filter { it in '0'..'9' }
        return if (digits.length == 6) digits else ""
    }

    private fun refCanonicalizeState(raw: LauncherState): LauncherState {
        val fullWpIndices = LinkedHashMap<WallpaperSource, Int>(WallpaperSource.entries.size)
        for (src in WallpaperSource.entries) {
            fullWpIndices[src] = (raw.appearance.wallpaperIndices[src] ?: 0).coerceAtLeast(0)
        }
        val ap = AppearanceState(
            homeMode = raw.appearance.homeMode,
            wallpaperSource = raw.appearance.wallpaperSource,
            wallpaperIndices = fullWpIndices,
            wallpaperIntervalMin = raw.appearance.wallpaperIntervalMin.coerceAtLeast(0),
            dimPercent = raw.appearance.dimPercent.coerceIn(0, 70),
            showClock = raw.appearance.showClock,
            ambientTimeoutMin = raw.appearance.ambientTimeoutMin.coerceAtLeast(0),
            clockStyle = raw.appearance.clockStyle
        )
        val ly = AppsLayoutState(
            dockOrder = raw.layout.dockOrder.map { it.trim() }.filter { refIsValidPackage(it) }.distinct().take(512),
            pinnedPackages = raw.layout.pinnedPackages.map { it.trim() }.filter { refIsValidPackage(it) }.distinct().take(512),
            hiddenPackages = raw.layout.hiddenPackages.map { it.trim() }.filter { refIsValidPackage(it) }.distinct().take(512).toSet()
        )
        val cleanCity = refStripControls(raw.features.weather.cityName).take(64)
        val lat = raw.features.weather.latitude
        val lon = raw.features.weather.longitude
        val validCoords = cleanCity.isNotEmpty() && lat.isFinite() && lon.isFinite() &&
            lat in -90.0..90.0 && lon in -180.0..180.0
        val cleanBootPkg = raw.features.bootAutoLaunch.packageName.trim().let { if (refIsValidPackage(it)) it else "" }
        val cleanBootId = refStripControls(raw.features.bootAutoLaunch.lastHandledBootId).take(64)
        val cleanWolName = refStripControls(raw.features.wol.name).take(32).ifEmpty { WolTarget.DEFAULT_NAME }
        val ft = FeatureState(
            night = NightConfig(
                mode = raw.features.night.mode,
                startHour = raw.features.night.startHour.coerceIn(0, 23),
                endHour = raw.features.night.endHour.coerceIn(0, 23),
                nightDimPercent = raw.features.night.nightDimPercent.coerceIn(30, 82)
            ),
            sleepHdmiOff = raw.features.sleepHdmiOff,
            weather = if (validCoords) WeatherConfig(cleanCity, lat, lon) else WeatherConfig(),
            bootAutoLaunch = BootAutoLaunchConfig(
                enabled = raw.features.bootAutoLaunch.enabled,
                packageName = cleanBootPkg,
                lastHandledBootId = cleanBootId
            ),
            wol = WolTarget(
                name = cleanWolName,
                mac = refNormalizeMac(raw.features.wol.mac),
                broadcastIp = refNormalizeBroadcastIp(raw.features.wol.broadcastIp)
            ),
            webRemote = WebRemoteConfig(
                enabled = raw.features.webRemote.enabled,
                port = raw.features.webRemote.port.coerceIn(1024, 65535),
                pin = refSanitizePin(raw.features.webRemote.pin)
            )
        )
        return LauncherState(ap, ly, ft)
    }

    // -------------------------------------------------------------------------
    // Core Store Semantics & Migration Tests
    // -------------------------------------------------------------------------

    private fun testFreshDefaultsAndNoSpuriousWrites() {
        val sp = FakeSharedPreferences()
        val store = LauncherStore(sp, legacySp = null)
        val st = store.readState()

        checkEq("default homeMode is DOCK", HomeMode.DOCK, st.appearance.homeMode)
        checkEq("default wallpaperSource is BUILTIN", WallpaperSource.BUILTIN, st.appearance.wallpaperSource)
        checkEq("default interval is 15", AppearanceState.DEFAULT_WP_INTERVAL_MIN, st.appearance.wallpaperIntervalMin)
        checkEq("default dim is 22", AppearanceState.DEFAULT_DIM_PERCENT, st.appearance.dimPercent)
        checkEq("default showClock is true", true, st.appearance.showClock)
        checkEq("default ambient is 5", AppearanceState.DEFAULT_AMBIENT_MIN, st.appearance.ambientTimeoutMin)
        checkEq("default clockStyle is THIN", AmbientClockStyle.THIN, st.appearance.clockStyle)
        checkEq("default dockOrder empty", emptyList<String>(), st.layout.dockOrder)
        checkEq("default pinned empty", emptyList<String>(), st.layout.pinnedPackages)
        checkEq("default hidden empty", emptySet<String>(), st.layout.hiddenPackages)
        checkEq("migration marked true", true, sp.getBoolean("migrated_v2", false))

        val beforeApplies = sp.applyCount
        val second = LauncherStore(sp, legacySp = null)
        checkEq("re-open migrated store performs 0 disk writes", beforeApplies, sp.applyCount)
        checkEq("re-open reads same state", st, second.readState())
    }

    private fun testLegacyMigrationGuardsAndNullLegacy() {
        val legacy = FakeSharedPreferences(
            mutableMapOf(
                "mode" to HomeMode.GRID.code,
                "interval" to 30,
                "dim" to 35,
                "clock" to false
            )
        )
        val sp = FakeSharedPreferences(mutableMapOf("dim" to 15))
        val store = LauncherStore(sp, legacy)
        val ap = store.readState().appearance

        checkEq("migrated mode -> GRID", HomeMode.GRID, ap.homeMode)
        checkEq("migrated interval -> 30", 30, ap.wallpaperIntervalMin)
        checkEq("existing v2 dim=15 NOT overwritten by legacy dim=35", 15, ap.dimPercent)
        checkEq("migrated clock -> false", false, ap.showClock)
        checkEq("migrated_v2 flag set", true, sp.getBoolean("migrated_v2", false))

        val mutatedLegacy = FakeSharedPreferences(mutableMapOf("mode" to HomeMode.DOCK.code, "clock" to true))
        val store2 = LauncherStore(sp, mutatedLegacy)
        checkEq("already migrated ignores legacy mode", HomeMode.GRID, store2.readState().appearance.homeMode)
        checkEq("already migrated ignores legacy clock", false, store2.readState().appearance.showClock)
    }

    private fun testOrphanRotateNowCleanup() {
        val spAlreadyMigrated = FakeSharedPreferences(
            mutableMapOf(
                "migrated_v2" to true,
                "rotate_now" to true,
                "dim" to 22
            )
        )
        LauncherStore(spAlreadyMigrated, legacySp = null)
        checkEq("orphan rotate_now removed even when migrated_v2=true", false, spAlreadyMigrated.contains("rotate_now"))
        checkEq("unrelated key dim preserved", 22, spAlreadyMigrated.getInt("dim", -1))
        checkEq("cleanup performed exactly 1 apply", 1, spAlreadyMigrated.applyCount)

        LauncherStore(spAlreadyMigrated, legacySp = null)
        checkEq("no rotate_now -> 0 extra applies", 1, spAlreadyMigrated.applyCount)
    }

    private fun testPerSourceWallpaperIndicesAndFlush() {
        val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val store = LauncherStore(sp, legacySp = null)
        val baseApplies = sp.applyCount

        store.recordWallpaperIndex(WallpaperSource.BUILTIN, 3, persistImmediately = false)
        store.recordWallpaperIndex(WallpaperSource.GRADIENT, 2, persistImmediately = false)
        checkEq("RAM BUILTIN index=3", 3, store.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("RAM GRADIENT index=2", 2, store.wallpaperIndexFor(WallpaperSource.GRADIENT))
        checkEq("no disk write before flush", baseApplies, sp.applyCount)
        checkEq("readState sees dirty RAM value", 3, store.readState().appearance.wallpaperIndexFor(WallpaperSource.BUILTIN))

        store.flushWallpaperIndices()
        checkEq("flush writes once atomically", baseApplies + 1, sp.applyCount)
        checkEq("persisted wp_index_0=3", 3, sp.getInt("wp_index_0", -1))
        checkEq("persisted wp_index_2=2", 2, sp.getInt("wp_index_2", -1))

        store.flushWallpaperIndices()
        checkEq("second flush is no-op", baseApplies + 1, sp.applyCount)

        store.recordWallpaperIndex(WallpaperSource.CUSTOM, -7, persistImmediately = true)
        checkEq("negative index clamped to 0", 0, store.wallpaperIndexFor(WallpaperSource.CUSTOM))
        checkEq("unchanged 0 skips redundant write", baseApplies + 1, sp.applyCount)

        store.recordWallpaperIndex(WallpaperSource.CUSTOM, 4, persistImmediately = true)
        checkEq("immediate write persists CUSTOM=4", 4, sp.getInt("wp_index_1", -1))
        checkEq("immediate write incremented applyCount by 1", baseApplies + 2, sp.applyCount)
        checkEq("BUILTIN untouched when CUSTOM updated", 3, store.wallpaperIndexFor(WallpaperSource.BUILTIN))
    }

    private fun testLegacySingleWpIndexFallback() {
        val sp = FakeSharedPreferences(
            mutableMapOf(
                "migrated_v2" to true,
                "wp_source" to WallpaperSource.GRADIENT.code,
                "wp_index" to 2,
                "wp_index_0" to 4
            )
        )
        val store = LauncherStore(sp, legacySp = null)
        checkEq("active source without per-source key inherits legacy wp_index", 2, store.wallpaperIndexFor(WallpaperSource.GRADIENT))
        checkEq("explicit per-source key overrides default", 4, store.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("other inactive sources default to 0", 0, store.wallpaperIndexFor(WallpaperSource.CUSTOM))
    }

    private fun testAtomicAppearanceNormalizationAndPersistence() {
        val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val store = LauncherStore(sp, legacySp = null)
        val updated = store.updateAppearance {
            it.copy(
                homeMode = HomeMode.GRID,
                wallpaperSource = WallpaperSource.ALL,
                wallpaperIntervalMin = -10,
                dimPercent = 95,
                showClock = false,
                ambientTimeoutMin = -3,
                wallpaperIndices = mapOf(WallpaperSource.ALL to 6, WallpaperSource.BUILTIN to -2)
            )
        }
        checkEq("interval clamped >= 0", 0, updated.appearance.wallpaperIntervalMin)
        checkEq("dim clamped <= 70", 70, updated.appearance.dimPercent)
        checkEq("ambient clamped >= 0", 0, updated.appearance.ambientTimeoutMin)
        checkEq("ALL index saved", 6, updated.appearance.wallpaperIndexFor(WallpaperSource.ALL))
        checkEq("negative map index clamped to 0", 0, updated.appearance.wallpaperIndexFor(WallpaperSource.BUILTIN))

        val reloaded = LauncherStore(sp, legacySp = null).readState().appearance
        checkEq("round-trip homeMode", HomeMode.GRID, reloaded.homeMode)
        checkEq("round-trip wallpaperSource", WallpaperSource.ALL, reloaded.wallpaperSource)
        checkEq("round-trip dimPercent", 70, reloaded.dimPercent)
        checkEq("round-trip showClock", false, reloaded.showClock)
        checkEq("round-trip ALL index", 6, reloaded.wallpaperIndexFor(WallpaperSource.ALL))
    }

    private fun testAtomicLayoutNormalizationAndHiddenPersistence() {
        val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val store = LauncherStore(sp, legacySp = null)

        val st1 = store.updateAppsLayout {
            it.copy(
                dockOrder = listOf("  com.a ", "", "com.b", "com.a", "com.evil\ncom.injected", "../../etc/passwd"),
                pinnedPackages = listOf("com.p2", " com.p1 ", "com.p2", "   ", "com.nul\u0000bad"),
                hiddenPackages = setOf("com.z", " com.m ", "", "com.a", "bad/slash.pkg")
            )
        }
        checkEq("dockOrder sanitized & deduplicated in order", listOf("com.a", "com.b"), st1.layout.dockOrder)
        checkEq("pinned sanitized & deduplicated in order", listOf("com.p2", "com.p1"), st1.layout.pinnedPackages)
        checkEq("hidden sanitized & non-empty", setOf("com.a", "com.m", "com.z"), st1.layout.hiddenPackages)
        checkEq("hidden_pkgs persisted sorted newline-delimited", "com.a\ncom.m\ncom.z", sp.getString("hidden_pkgs", null))

        val reloaded = LauncherStore(sp, legacySp = null).readState().layout
        checkEq("round-trip dockOrder exact", listOf("com.a", "com.b"), reloaded.dockOrder)
        checkEq("round-trip pinned exact", listOf("com.p2", "com.p1"), reloaded.pinnedPackages)
        checkEq("round-trip hidden exact", setOf("com.a", "com.m", "com.z"), reloaded.hiddenPackages)

        store.updateAppsLayout { it.copy(dockOrder = emptyList(), pinnedPackages = emptyList(), hiddenPackages = emptySet()) }
        checkEq("empty dock_order key removed", false, sp.contains("dock_order"))
        checkEq("empty pinned_order key removed", false, sp.contains("pinned_order"))
        checkEq("empty hidden_pkgs key removed", false, sp.contains("hidden_pkgs"))
    }

    private fun testPartialWallpaperIndicesReturnParity() {
        val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val store = LauncherStore(sp, legacySp = null)
        store.recordWallpaperIndex(WallpaperSource.BUILTIN, 4, persistImmediately = true)
        store.recordWallpaperIndex(WallpaperSource.CUSTOM, 2, persistImmediately = true)
        store.recordWallpaperIndex(WallpaperSource.GRADIENT, 1, persistImmediately = true)

        val returned = store.updateAppearance {
            it.copy(wallpaperIndices = mapOf(WallpaperSource.ALL to 6, WallpaperSource.BUILTIN to -2))
        }
        val reread = store.readState()
        checkEq("partial wallpaperIndices: returned == readState()", reread, returned)
        checkEq("partial wallpaperIndices: all sources present", WallpaperSource.entries.size, returned.appearance.wallpaperIndices.size)
        checkEq("partial wallpaperIndices: ALL updated to 6", 6, returned.appearance.wallpaperIndexFor(WallpaperSource.ALL))
        checkEq("partial wallpaperIndices: negative BUILTIN clamped to 0", 0, returned.appearance.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("partial wallpaperIndices: omitted CUSTOM preserved at 2", 2, returned.appearance.wallpaperIndexFor(WallpaperSource.CUSTOM))
        checkEq("partial wallpaperIndices: omitted GRADIENT preserved at 1", 1, returned.appearance.wallpaperIndexFor(WallpaperSource.GRADIENT))
    }

    private fun testInvalidDiskValuesClampedAndNormalizedOnRead() {
        val sp = FakeSharedPreferences(
            mutableMapOf(
                "migrated_v2" to true,
                "mode" to 99,
                "wp_source" to 99,
                "dim" to 999,
                "wp_interval" to -5,
                "ambient_timeout" to -3,
                "clock_style" to 77,
                "wp_index_0" to -3,
                "wp_index_2" to -10,
                "night_mode" to -9,
                "night_start_hour" to 42,
                "night_end_hour" to -7,
                "night_dim" to 5,
                "weather_city" to "CorruptCity",
                "weather_lat" to "999.0",
                "weather_lon" to "Infinity",
                "wol_mac" to "not-a-valid-mac",
                "wol_bcast" to "+1.2.3.4",
                "web_remote_port" to 22,
                "web_remote_pin" to "badpin",
                "dock_order" to "com.a\ncom.a\n../../etc/passwd\ncom.b",
                "pinned_order" to "com.x\ncom.x"
            )
        )
        val store = LauncherStore(sp, legacySp = null)
        val st = store.readState()
        val ap = st.appearance
        val ft = st.features
        val ly = st.layout

        checkEq("invalid disk mode falls back to DOCK", HomeMode.DOCK, ap.homeMode)
        checkEq("invalid disk wp_source=99 falls back to BUILTIN", WallpaperSource.BUILTIN, ap.wallpaperSource)
        checkEq("invalid disk clock_style=77 falls back to THIN", AmbientClockStyle.THIN, ap.clockStyle)
        checkEq("invalid disk dim=999 clamped to 70", 70, ap.dimPercent)
        checkEq("invalid disk wp_interval=-5 clamped to 0", 0, ap.wallpaperIntervalMin)
        checkEq("invalid disk ambient_timeout=-3 clamped to 0", 0, ap.ambientTimeoutMin)
        checkEq("invalid disk wp_index_0=-3 clamped to 0", 0, ap.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("invalid disk wp_index_2=-10 clamped to 0", 0, ap.wallpaperIndexFor(WallpaperSource.GRADIENT))
        checkEq("RAM index for wp_index_0=-3 clamped to 0", 0, store.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("invalid disk night_mode falls back to AUTO", NightMode.AUTO, ft.night.mode)
        checkEq("invalid disk night_start clamped to 23", 23, ft.night.startHour)
        checkEq("invalid disk night_end clamped to 0", 0, ft.night.endHour)
        checkEq("invalid disk night_dim=5 clamped to 30", 30, ft.night.nightDimPercent)
        checkEq("invalid disk weather coords yield unconfigured WeatherConfig()", WeatherConfig(), ft.weather)
        checkEq("invalid disk wol_mac normalized to empty", "", ft.wol.mac)
        checkEq("invalid disk wol_bcast '+1.2.3.4' falls back to 255.255.255.255", "255.255.255.255", ft.wol.broadcastIp)
        checkEq("invalid disk web_remote_port=22 clamped to 1024", 1024, ft.webRemote.port)
        checkEq("invalid disk web_remote_pin sanitized to empty", "", ft.webRemote.pin)
        checkEq("corrupt disk dock_order deduplicated & sanitized", listOf("com.a", "com.b"), ly.dockOrder)
        checkEq("corrupt disk pinned_order deduplicated", listOf("com.x"), ly.pinnedPackages)

        val spNegDim = FakeSharedPreferences(mutableMapOf("migrated_v2" to true, "dim" to -12))
        checkEq("invalid disk dim=-12 clamped to 0", 0, LauncherStore(spNegDim, legacySp = null).readState().appearance.dimPercent)
    }

    private fun testDirtyRamWithUpdateAppearance() {
        val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val store = LauncherStore(sp, legacySp = null)
        store.recordWallpaperIndex(WallpaperSource.BUILTIN, 3, persistImmediately = false)
        store.recordWallpaperIndex(WallpaperSource.GRADIENT, 2, persistImmediately = false)

        val st1 = store.updateAppearance { it.copy(dimPercent = 35) }
        checkEq("dirty RAM + updateAppearance returned == readState()", store.readState(), st1)
        checkEq("dirty RAM BUILTIN persisted by updateAppearance", 3, sp.getInt("wp_index_0", -1))
        checkEq("dirty RAM GRADIENT persisted by updateAppearance", 2, sp.getInt("wp_index_2", -1))
        val appliesAfterUpdate = sp.applyCount
        store.flushWallpaperIndices()
        checkEq("flush after updateAppearance does 0 extra writes", appliesAfterUpdate, sp.applyCount)

        store.recordWallpaperIndex(WallpaperSource.CUSTOM, 5, persistImmediately = false)
        val st2 = store.updateAppearance { it.copy(wallpaperIndices = mapOf(WallpaperSource.ALL to 7)) }
        checkEq("dirty RAM + partial updateAppearance returned == readState()", store.readState(), st2)
        checkEq("dirty RAM CUSTOM=5 preserved in returned", 5, st2.appearance.wallpaperIndexFor(WallpaperSource.CUSTOM))
        checkEq("partial update ALL=7 persisted", 7, sp.getInt("wp_index_3", -1))
        checkEq("omitted dirty CUSTOM still holds old disk value 0 before flush", 0, sp.getInt("wp_index_1", -1))
        store.flushWallpaperIndices()
        checkEq("flush persists remaining dirty CUSTOM=5", 5, sp.getInt("wp_index_1", -1))
    }

    private fun testV3FeaturesPersistenceAndPinSanitization() {
        val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val store = LauncherStore(sp, legacySp = null)
        val generated = HashSet<String>()
        var allPinsValid = true
        repeat(100) {
            val p = LauncherStore.generatePin()
            if (p.length != 6 || !p.all { it in '0'..'9' }) allPinsValid = false
            generated.add(p)
        }
        check("100 generated PINs are all 6 ASCII digits", allPinsValid)
        check("100 generated PINs show high entropy (>=90 unique)", generated.size >= 90, "unique=${generated.size}")
        checkEq("sanitizePin rejects 5 digits", "", LauncherStore.sanitizePin("12345"))
        checkEq("sanitizePin rejects 7 digits", "", LauncherStore.sanitizePin("1234567"))
        checkEq("sanitizePin strips spaces for 6 digits", "654321", LauncherStore.sanitizePin(" 654 321 "))

        val pin = LauncherStore.generatePin()
        val st = store.updateFeatures { f ->
            f.copy(
                night = f.night.copy(mode = NightMode.ON, startHour = 25, endHour = -1, nightDimPercent = 99),
                sleepHdmiOff = false,
                weather = WeatherConfig("  Казань  ", 55.7961, 49.1064),
                bootAutoLaunch = f.bootAutoLaunch.copy(enabled = true, packageName = "org.smarttube.stable", lastHandledBootId = "boot-42"),
                wol = f.wol.copy(name = "Игровой ПК", mac = "aa-bb-cc-dd-ee-ff", broadcastIp = "bad-ip"),
                webRemote = f.webRemote.copy(enabled = false, port = 80, pin = pin)
            )
        }
        checkEq("night startHour clamped to 23", 23, st.features.night.startHour)
        checkEq("night endHour clamped to 0", 0, st.features.night.endHour)
        checkEq("nightDim clamped to 82", 82, st.features.night.nightDimPercent)
        checkEq("sleepHdmiOff saved false", false, st.features.sleepHdmiOff)
        checkEq("weather city trimmed", "Казань", st.features.weather.cityName)
        checkEq("weather configured", true, st.features.weather.isConfigured)
        checkEq("wol MAC normalized", "AA:BB:CC:DD:EE:FF", st.features.wol.mac)
        checkEq("wol invalid broadcast falls back", "255.255.255.255", st.features.wol.broadcastIp)
        checkEq("webRemote port clamped to 1024", 1024, st.features.webRemote.port)
        checkEq("webRemote PIN persisted", pin, st.features.webRemote.pin)

        val reloaded = LauncherStore(sp, legacySp = null).readState()
        checkEq("round-trip features", st.features, reloaded.features)
    }

    // -------------------------------------------------------------------------
    // 350 Seeded Fuzz Round-Trips (Store + SettingsBackupCodec vs Reference Model)
    // -------------------------------------------------------------------------

    private fun testSeededFuzzRoundTripsAgainstReferenceModel() {
        val rng = Random(0x5EED_DA7A_1029_3847L)
        val pkgPool = arrayOf(
            "org.smarttube.stable",
            "ru.kinopoisk.tv",
            "com.google.android.youtube.tv",
            "org.videolan.vlc",
            "com.netflix.ninja",
            "com.will.ambienthome.shortcut.wol",
            "  com.trimmed.pkg_1  ",
            "",
            "   ",
            "com.a",
            "noDotInvalid",
            ".leading.dot",
            "trailing.dot.",
            "double..dot",
            "../../etc/passwd",
            "com.inject\ncom.evil",
            "com.nul\u0000byte"
        )
        val cityPool = arrayOf(
            "",
            "   ",
            "Казань",
            "Москва",
            "  Санкт-Петербург  ",
            "City \"Quoted\" \\ Slash",
            "Line\nBreak\r\u0000City",
            "Д".repeat(90),
            "Tokyo 日本"
        )
        val macPool = arrayOf(
            "",
            "aa:bb:cc:dd:ee:ff",
            "01-23-45-67-89-ab",
            "deadbeef1234",
            "  10:20:30:40:50:60  ",
            "00:00:00:00:00:00",
            "FF:FF:FF:FF:FF:FF",
            "GG:BB:CC:DD:EE:FF",
            "aa:bb-cc:dd:ee:ff",
            "short"
        )
        val bcastPool = arrayOf(
            "",
            "255.255.255.255",
            "192.168.1.255",
            "10.0.0.255",
            "172.16.255.255",
            "0.0.0.0",
            "+192.168.1.255",
            "-0.0.0.0",
            "192.168.01.255",
            "256.1.1.1",
            "bad-ip"
        )
        val wolNamePool = arrayOf(
            "",
            "   ",
            "Игровой ПК",
            "  Media \"Box\" \\ 1 ",
            "Host\r\n\u0000Inject",
            "N".repeat(60)
        )
        val intEdgePool = intArrayOf(Int.MIN_VALUE, -100, -1, 0, 1, 7, 15, 22, 23, 24, 29, 30, 55, 70, 71, 82, 83, 1023, 1024, 8765, 65535, 65536, 99999)
        val coordEdgePool = doubleArrayOf(-180.001, -180.0, -90.001, -90.0, -45.25, 0.0, 55.7961, 90.0, 90.001, 180.0, 180.001, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)

        var storeAllExact = true
        var codecAllExact = true
        var pinNeverLeaked = true
        var applyAllExact = true
        var firstFailureDetail = ""

        val totalRounds = 350
        for (round in 0 until totalRounds) {
            val rawWpIndices = LinkedHashMap<WallpaperSource, Int>()
            for (src in WallpaperSource.entries) {
                rawWpIndices[src] = if (rng.nextBoolean()) rng.nextInt(15) - 3 else intEdgePool[rng.nextInt(intEdgePool.size)]
            }
            val rawAppearance = AppearanceState(
                homeMode = HomeMode.entries[rng.nextInt(HomeMode.entries.size)],
                wallpaperSource = WallpaperSource.entries[rng.nextInt(WallpaperSource.entries.size)],
                wallpaperIndices = rawWpIndices,
                wallpaperIntervalMin = intEdgePool[rng.nextInt(intEdgePool.size)],
                dimPercent = intEdgePool[rng.nextInt(intEdgePool.size)],
                showClock = rng.nextBoolean(),
                ambientTimeoutMin = intEdgePool[rng.nextInt(intEdgePool.size)],
                clockStyle = AmbientClockStyle.entries[rng.nextInt(AmbientClockStyle.entries.size)]
            )
            val dockList = List(rng.nextInt(8)) { pkgPool[rng.nextInt(pkgPool.size)] }
            val pinnedList = List(rng.nextInt(8)) { pkgPool[rng.nextInt(pkgPool.size)] }
            val hiddenSet = (0 until rng.nextInt(8)).map { pkgPool[rng.nextInt(pkgPool.size)] }.toSet()
            val rawLayout = AppsLayoutState(dockOrder = dockList, pinnedPackages = pinnedList, hiddenPackages = hiddenSet)

            val rawPin = if (rng.nextInt(4) == 0) "bad" else String.format("%06d", rng.nextInt(1_000_000))
            val rawFeatures = FeatureState(
                night = NightConfig(
                    mode = NightMode.entries[rng.nextInt(NightMode.entries.size)],
                    startHour = intEdgePool[rng.nextInt(intEdgePool.size)],
                    endHour = intEdgePool[rng.nextInt(intEdgePool.size)],
                    nightDimPercent = intEdgePool[rng.nextInt(intEdgePool.size)]
                ),
                sleepHdmiOff = rng.nextBoolean(),
                weather = WeatherConfig(
                    cityName = cityPool[rng.nextInt(cityPool.size)],
                    latitude = coordEdgePool[rng.nextInt(coordEdgePool.size)],
                    longitude = coordEdgePool[rng.nextInt(coordEdgePool.size)]
                ),
                bootAutoLaunch = BootAutoLaunchConfig(
                    enabled = rng.nextBoolean(),
                    packageName = pkgPool[rng.nextInt(pkgPool.size)],
                    lastHandledBootId = if (rng.nextBoolean()) "boot-$round" else "boot\n$round\u0000"
                ),
                wol = WolTarget(
                    name = wolNamePool[rng.nextInt(wolNamePool.size)],
                    mac = macPool[rng.nextInt(macPool.size)],
                    broadcastIp = bcastPool[rng.nextInt(bcastPool.size)]
                ),
                webRemote = WebRemoteConfig(
                    enabled = rng.nextBoolean(),
                    port = intEdgePool[rng.nextInt(intEdgePool.size)],
                    pin = rawPin
                )
            )

            val rawState = LauncherState(rawAppearance, rawLayout, rawFeatures)
            val expected = refCanonicalizeState(rawState)

            // 1. Write -> reload via LauncherStore and compare field-by-field to independent oracle
            val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
            val store = LauncherStore(sp, legacySp = null)
            store.updateAppearance { rawAppearance }
            store.updateAppsLayout { rawLayout }
            store.updateFeatures { rawFeatures }
            val reloaded = LauncherStore(sp, legacySp = null).readState()
            if (reloaded != expected) {
                storeAllExact = false
                if (firstFailureDetail.isEmpty()) {
                    firstFailureDetail = "round=$round store mismatch:\n  expected=$expected\n  actual  =$reloaded"
                }
            }

            // 2. Encode via SettingsBackupCodec -> verify PIN never leaks -> decode against distinct device fallback
            val devicePin = String.format("%06d", (round * 7919 + 104729) % 1_000_000)
            val deviceBootId = "dev-boot-$round"
            val deviceWp = WallpaperSource.entries.associateWith { (round + it.ordinal) % 5 }
            val deviceFallback = LauncherState(
                appearance = AppearanceState(wallpaperIndices = deviceWp),
                features = FeatureState(
                    bootAutoLaunch = BootAutoLaunchConfig(lastHandledBootId = deviceBootId),
                    webRemote = WebRemoteConfig(pin = devicePin)
                )
            )

            val json = SettingsBackupCodec.encode(reloaded)
            if (json.contains("\"pin\"") || (reloaded.features.webRemote.pin.length == 6 && json.contains("\"${reloaded.features.webRemote.pin}\""))) {
                pinNeverLeaked = false
                if (firstFailureDetail.isEmpty()) firstFailureDetail = "round=$round PIN leaked in backup JSON"
            }

            val decoded = SettingsBackupCodec.decode(json, fallback = deviceFallback)
            val expectedDecoded = expected.copy(
                appearance = expected.appearance.copy(wallpaperIndices = deviceWp),
                features = expected.features.copy(
                    bootAutoLaunch = expected.features.bootAutoLaunch.copy(lastHandledBootId = deviceBootId),
                    webRemote = expected.features.webRemote.copy(pin = devicePin)
                )
            )
            if (decoded != expectedDecoded) {
                codecAllExact = false
                if (firstFailureDetail.isEmpty()) {
                    firstFailureDetail = "round=$round codec round-trip mismatch:\n  expected=$expectedDecoded\n  actual  =$decoded"
                }
            }

            // 3. Apply decoded backup into a fresh device store and verify reload parity (every 5th round for speed)
            if (round % 5 == 0 && decoded != null) {
                val targetSp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
                val targetStore = LauncherStore(targetSp, legacySp = null)
                targetStore.updateAppearance { deviceFallback.appearance }
                targetStore.updateFeatures { deviceFallback.features }
                val appliesBefore = targetSp.applyCount
                val applied = SettingsBackupCodec.applyImportedState(targetStore, decoded)
                val appliesDelta = targetSp.applyCount - appliesBefore
                val targetReloaded = LauncherStore(targetSp, legacySp = null).readState()
                if (appliesDelta != 1 || applied != expectedDecoded || targetReloaded != expectedDecoded) {
                    applyAllExact = false
                    if (firstFailureDetail.isEmpty()) {
                        firstFailureDetail = "round=$round applyImportedState mismatch: appliesDelta=$appliesDelta\n  expected=$expectedDecoded\n  applied =$applied\n  reloaded=$targetReloaded"
                    }
                }
            }
        }

        check("350 seeded fuzz rounds: LauncherStore matches independent oracle 100%", storeAllExact, firstFailureDetail)
        check("350 seeded fuzz rounds: SettingsBackupCodec bijectivity matches oracle 100%", codecAllExact, firstFailureDetail)
        check("350 seeded fuzz rounds: backup JSON never leaks plaintext PIN", pinNeverLeaked, firstFailureDetail)
        check("70 seeded fuzz rounds: applyImportedState atomic (1 apply) & exact parity", applyAllExact, firstFailureDetail)
    }

    // -------------------------------------------------------------------------
    // Adversarial Corrupted / Malicious Backup JSON Payloads
    // -------------------------------------------------------------------------

    private fun testAdversarialBackupJsonPayloads() {
        val device = LauncherState(
            appearance = AppearanceState(
                homeMode = HomeMode.GRID,
                wallpaperSource = WallpaperSource.GRADIENT,
                wallpaperIndices = WallpaperSource.entries.associateWith { it.ordinal + 1 },
                wallpaperIntervalMin = 20,
                dimPercent = 30,
                showClock = false,
                ambientTimeoutMin = 7,
                clockStyle = AmbientClockStyle.CINEMA
            ),
            layout = AppsLayoutState(
                dockOrder = listOf("org.smarttube.stable"),
                pinnedPackages = listOf("org.smarttube.stable"),
                hiddenPackages = setOf("com.android.chrome")
            ),
            features = FeatureState(
                night = NightConfig(NightMode.ON, 21, 6, 65),
                sleepHdmiOff = false,
                weather = WeatherConfig("Москва", 55.7558, 37.6173),
                bootAutoLaunch = BootAutoLaunchConfig(true, "org.smarttube.stable", "boot-orig-99"),
                wol = WolTarget("HomePC", "10:20:30:40:50:60", "192.168.1.255"),
                webRemote = WebRemoteConfig(true, 8765, "618293")
            )
        )

        // 1. Invalid schema versions & broken JSON structures -> MUST return null
        val rejectedPayloads = listOf(
            "empty" to "",
            "whitespace" to "   \n\t  ",
            "truncated" to "{\"schemaVersion\":3",
            "json array" to "[]",
            "json null" to "null",
            "json number" to "3",
            "json string" to "\"schemaVersion\"",
            "trailing garbage" to "{\"schemaVersion\":3} trailing",
            "missing schemaVersion" to "{\"appearance\":{}}",
            "null schemaVersion" to "{\"schemaVersion\":null}",
            "string schemaVersion" to "{\"schemaVersion\":\"3\"}",
            "bool schemaVersion" to "{\"schemaVersion\":true}",
            "zero schemaVersion" to "{\"schemaVersion\":0}",
            "negative schemaVersion" to "{\"schemaVersion\":-1}",
            "future schemaVersion 4" to "{\"schemaVersion\":4}",
            "future schemaVersion 99" to "{\"schemaVersion\":99}",
            "fractional schemaVersion 3.5" to "{\"schemaVersion\":3.5}",
            "fractional schemaVersion 2.9" to "{\"schemaVersion\":2.9}",
            "array schemaVersion" to "{\"schemaVersion\":[3]}",
            "deeply nested DoS" to "{\"schemaVersion\":3,\"x\":" + "[".repeat(40) + "]".repeat(40) + "}"
        )
        for ((label, payload) in rejectedPayloads) {
            checkEq("adversarial reject [$label]", null, SettingsBackupCodec.decode(payload, fallback = device))
        }

        // 2. Wrong JSON types inside sections -> must never crash; fallback cleanly preserved
        val wrongTypesJson = """
        {
          "schemaVersion": 3,
          "appearance": {
            "homeMode": 123,
            "wallpaperSource": ["BUILTIN"],
            "wallpaperIntervalMin": "15",
            "dimPercent": "35",
            "showClock": "true",
            "ambientTimeoutMin": {"v": 5},
            "clockStyle": null
          },
          "layout": {
            "pinnedPackages": "com.not.a.list",
            "dockOrder": [123, true, {}, [], null, "com.valid.one"],
            "hiddenPackages": 999
          },
          "night": {
            "mode": false,
            "startHour": "22",
            "endHour": null,
            "nightDimPercent": []
          },
          "sleep": {"hdmiOff": "yes"},
          "weather": {"cityName": 12345, "latitude": "55.7", "longitude": "37.6"},
          "bootAutoLaunch": {"enabled": "true", "packageName": ["org.a"], "lastHandledBootId": "hijack"},
          "wol": {"name": 42, "mac": 123456, "broadcastIp": ["192.168.1.255"]},
          "webRemote": {"enabled": 1, "port": "8888", "pin": "000000"}
        }
        """.trimIndent()
        val wrongTypesDecoded = SettingsBackupCodec.decode(wrongTypesJson, fallback = device)
        check("wrong-types JSON decodes safely without crash", wrongTypesDecoded != null)
        if (wrongTypesDecoded != null) {
            checkEq("wrong-types preserves appearance", device.appearance, wrongTypesDecoded.appearance)
            checkEq("wrong-types preserves pinnedPackages", device.layout.pinnedPackages, wrongTypesDecoded.layout.pinnedPackages)
            checkEq("wrong-types filters valid string from mixed dockOrder", listOf("com.valid.one"), wrongTypesDecoded.layout.dockOrder)
            checkEq("wrong-types preserves hiddenPackages", device.layout.hiddenPackages, wrongTypesDecoded.layout.hiddenPackages)
            checkEq("wrong-types preserves night", device.features.night, wrongTypesDecoded.features.night)
            checkEq("wrong-types preserves sleepHdmiOff", device.features.sleepHdmiOff, wrongTypesDecoded.features.sleepHdmiOff)
            checkEq("wrong-types clears invalid weather", WeatherConfig(), wrongTypesDecoded.features.weather)
            checkEq("wrong-types preserves boot enabled & lastHandledBootId", device.features.bootAutoLaunch.lastHandledBootId, wrongTypesDecoded.features.bootAutoLaunch.lastHandledBootId)
            checkEq("wrong-types preserves device PIN", "618293", wrongTypesDecoded.features.webRemote.pin)
            checkEq("wrong-types preserves webRemote port", 8765, wrongTypesDecoded.features.webRemote.port)
        }

        // 3. Section-level wrong types (e.g. appearance is string, layout is int, night is array)
        val badSectionsJson = """{"schemaVersion":3,"appearance":"bad","layout":123,"night":[],"sleep":"no","weather":null,"bootAutoLaunch":42,"wol":true,"webRemote":"x"}"""
        val badSectionsDecoded = SettingsBackupCodec.decode(badSectionsJson, fallback = device)
        check("section-level wrong types do not crash", badSectionsDecoded != null)
        checkEq("section-level wrong types preserve device PIN", "618293", badSectionsDecoded?.features?.webRemote?.pin)

        // 4. Huge 10,000-item lists DoS + duplicate across pinned+hidden+order
        val tenThousand = (1..10_000).map { "com.fuzz.app$it" }
        val hugePayload = MiniJson.stringify(
            mapOf(
                "schemaVersion" to 3,
                "layout" to mapOf(
                    "pinnedPackages" to tenThousand,
                    "dockOrder" to tenThousand,
                    "hiddenPackages" to tenThousand
                )
            )
        )
        val hugeDecoded = SettingsBackupCodec.decode(hugePayload, fallback = device)
        check("10,000-item backup decodes without OOM", hugeDecoded != null)
        if (hugeDecoded != null) {
            check("10,000-item pinned capped <= 512", hugeDecoded.layout.pinnedPackages.size in 1..512, "size=${hugeDecoded.layout.pinnedPackages.size}")
            check("10,000-item dockOrder capped <= 512", hugeDecoded.layout.dockOrder.size in 1..512, "size=${hugeDecoded.layout.dockOrder.size}")
            check("10,000-item hidden capped <= 512", hugeDecoded.layout.hiddenPackages.size in 1..512, "size=${hugeDecoded.layout.hiddenPackages.size}")
        }

        // 5. Control chars, NULs, path traversal, invalid MACs, invalid coords, fractional/overflow ports
        val hostilePayload = MiniJson.stringify(
            mapOf(
                "schemaVersion" to 3,
                "layout" to mapOf(
                    "dockOrder" to listOf("com.good.one", "../../etc/passwd", "com.a\ncom.injected", "com.a\u0000b", "..\\windows\\sys", "com.good.one"),
                    "pinnedPackages" to listOf("com.good.one", "../secret", "com.x\r\ncom.y"),
                    "hiddenPackages" to listOf("com.good.one", "/etc/shadow", "com.good.two")
                ),
                "weather" to mapOf("cityName" to "Evil\u0000\n" + "X".repeat(120), "latitude" to 55.0, "longitude" to 37.0),
                "bootAutoLaunch" to mapOf("enabled" to true, "packageName" to "../../etc/passwd"),
                "wol" to mapOf("name" to "PC\u0000\r\n" + "Z".repeat(80), "mac" to "00:00:00:00:00:00", "broadcastIp" to "+192.168.1.255"),
                "webRemote" to mapOf("enabled" to true, "port" to 999999, "pin" to "111111")
            )
        )
        val hostileDecoded = SettingsBackupCodec.decode(hostilePayload, fallback = device)
        check("hostile backup decoded cleanly", hostileDecoded != null)
        if (hostileDecoded != null) {
            checkEq("hostile dockOrder strips traversal/newline/NUL & dedups", listOf("com.good.one"), hostileDecoded.layout.dockOrder)
            checkEq("hostile pinned strips traversal/CRLF", listOf("com.good.one"), hostileDecoded.layout.pinnedPackages)
            checkEq("hostile hidden strips /etc/shadow", setOf("com.good.one", "com.good.two"), hostileDecoded.layout.hiddenPackages)
            check("hostile weather city has no CTL/NUL", hostileDecoded.features.weather.cityName.none { it.code < 0x20 || it.code == 0x7F })
            check("hostile weather city truncated <= 64", hostileDecoded.features.weather.cityName.length <= 64, "len=${hostileDecoded.features.weather.cityName.length}")
            checkEq("hostile bootAutoLaunch traversal rejected", "", hostileDecoded.features.bootAutoLaunch.packageName)
            check("hostile wol name has no CTL/NUL", hostileDecoded.features.wol.name.none { it.code < 0x20 || it.code == 0x7F })
            check("hostile wol name truncated <= 32", hostileDecoded.features.wol.name.length <= 32, "len=${hostileDecoded.features.wol.name.length}")
            checkEq("hostile all-zero MAC rejected", "", hostileDecoded.features.wol.mac)
            checkEq("hostile +broadcastIp falls back", "255.255.255.255", hostileDecoded.features.wol.broadcastIp)
            checkEq("hostile port clamped to 65535", 65535, hostileDecoded.features.webRemote.port)
            checkEq("hostile crafted PIN never overwrites device PIN", "618293", hostileDecoded.features.webRemote.pin)
        }

        // 6. Out-of-range weather coordinates in backup JSON
        val badCoordPayloads = listOf(
            """{"schemaVersion":3,"weather":{"cityName":"North","latitude":90.0001,"longitude":0.0}}""",
            """{"schemaVersion":3,"weather":{"cityName":"South","latitude":-90.0001,"longitude":0.0}}""",
            """{"schemaVersion":3,"weather":{"cityName":"East","latitude":0.0,"longitude":180.0001}}""",
            """{"schemaVersion":3,"weather":{"cityName":"West","latitude":0.0,"longitude":-180.0001}}"""
        )
        for ((idx, payload) in badCoordPayloads.withIndex()) {
            val d = SettingsBackupCodec.decode(payload, fallback = device)
            checkEq("out-of-range weather coords #$idx cleared", WeatherConfig(), d?.features?.weather)
        }
    }

    // -------------------------------------------------------------------------
    // Atomic Fallback & Zero Partial State Corruption on Failed Import
    // -------------------------------------------------------------------------

    private fun testAtomicImportRollbackNoPartialCorruption() {
        val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val store = LauncherStore(sp, legacySp = null)
        store.updateAppearance {
            it.copy(
                homeMode = HomeMode.DOCK,
                wallpaperSource = WallpaperSource.BUILTIN,
                dimPercent = 22,
                clockStyle = AmbientClockStyle.THIN,
                wallpaperIndices = mapOf(WallpaperSource.BUILTIN to 3, WallpaperSource.GRADIENT to 2)
            )
        }
        store.updateAppsLayout {
            it.copy(
                dockOrder = listOf("org.smarttube.stable"),
                pinnedPackages = listOf("org.smarttube.stable"),
                hiddenPackages = setOf("com.android.chrome")
            )
        }
        store.updateFeatures {
            it.copy(
                night = NightConfig(NightMode.AUTO, 22, 7, 55),
                weather = WeatherConfig("Москва", 55.7558, 37.6173),
                bootAutoLaunch = BootAutoLaunchConfig(true, "org.smarttube.stable", "boot-safe-1"),
                wol = WolTarget("MyPC", "10:20:30:40:50:60", "192.168.1.255"),
                webRemote = WebRemoteConfig(true, 8765, "482910")
            )
        }
        val baselineState = store.readState()
        val baselineSnapshot = sp.snapshotData()
        val baselineApplies = sp.applyCount

        // 1. Corrupt backup decode -> 0 writes, state untouched
        checkEq("corrupt backup decode returns null", null, SettingsBackupCodec.decode("{corrupt", baselineState))
        checkEq("failed decode performs 0 disk writes", baselineApplies, sp.applyCount)
        checkEq("state unchanged after failed decode", baselineState, store.readState())

        // 2. Construct completely distinct valid import state
        val imported = LauncherState(
            appearance = AppearanceState(
                homeMode = HomeMode.GRID,
                wallpaperSource = WallpaperSource.ONLINE_DAILY,
                wallpaperIntervalMin = 45,
                dimPercent = 60,
                showClock = false,
                ambientTimeoutMin = 15,
                clockStyle = AmbientClockStyle.ANALOG
            ),
            layout = AppsLayoutState(
                dockOrder = listOf("ru.kinopoisk.tv", "org.videolan.vlc"),
                pinnedPackages = listOf("ru.kinopoisk.tv"),
                hiddenPackages = setOf("com.netflix.ninja")
            ),
            features = FeatureState(
                night = NightConfig(NightMode.ON, 20, 9, 75),
                sleepHdmiOff = false,
                weather = WeatherConfig("Казань", 55.7961, 49.1064),
                bootAutoLaunch = BootAutoLaunchConfig(false, "ru.kinopoisk.tv", "should-be-ignored"),
                wol = WolTarget("Workstation", "AA:BB:CC:DD:EE:FF", "10.0.0.255"),
                webRemote = WebRemoteConfig(false, 9001, "999999")
            )
        )

        // 3. Arm fault injection on the next apply() -> simulate mid-import I/O crash!
        sp.failOnNextApply = true
        var threw = false
        try {
            SettingsBackupCodec.applyImportedState(store, imported)
        } catch (_: RuntimeException) {
            threw = true
        }
        check("fault-injected applyImportedState propagated I/O error", threw)
        checkEq("disk SharedPreferences 100% identical to baseline (zero partial corruption)", baselineSnapshot, sp.snapshotData())
        checkEq("reloaded store 100% identical to baseline after failed import", baselineState, LauncherStore(sp, legacySp = null).readState())
        checkEq("live store readState() 100% identical to baseline after failed import", baselineState, store.readState())

        // 4. Retry healthy applyImportedState -> MUST commit in EXACTLY 1 atomic apply() call
        val appliesBeforeGood = sp.applyCount
        val applied = SettingsBackupCodec.applyImportedState(store, imported)
        checkEq("healthy applyImportedState performs EXACTLY 1 atomic apply()", appliesBeforeGood + 1, sp.applyCount)
        checkEq("healthy import preserves device PIN", "482910", applied.features.webRemote.pin)
        checkEq("healthy import preserves device lastHandledBootId", "boot-safe-1", applied.features.bootAutoLaunch.lastHandledBootId)
        checkEq("healthy import preserves device wallpaperIndices BUILTIN", 3, applied.appearance.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("healthy import preserves device wallpaperIndices GRADIENT", 2, applied.appearance.wallpaperIndexFor(WallpaperSource.GRADIENT))
        checkEq("healthy import updates homeMode", HomeMode.GRID, applied.appearance.homeMode)
        checkEq("healthy import updates layout", imported.layout, applied.layout)
        checkEq("healthy import updates port", 9001, applied.features.webRemote.port)
        checkEq("healthy import reload matches returned state", applied, LauncherStore(sp, legacySp = null).readState())
    }

    private fun testConcurrentMultiThreadStoreUpdates() {
        val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val s1 = LauncherStore(sp, legacySp = null)
        val s2 = LauncherStore(sp, legacySp = null)
        val s3 = LauncherStore(sp, legacySp = null)
        val s4 = LauncherStore(sp, legacySp = null)
        val errors = CopyOnWriteArrayList<Throwable>()
        val startLatch = CountDownLatch(1)
        val rounds = 60

        val threads = listOf(
            Thread {
                try {
                    startLatch.await()
                    for (i in 1..rounds) {
                        val p = i.toString().padStart(6, '0')
                        s1.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(pin = p)) }
                    }
                } catch (t: Throwable) { errors.add(t) }
            },
            Thread {
                try {
                    startLatch.await()
                    for (i in 1..rounds) {
                        s2.updateFeatures { f -> f.copy(weather = WeatherConfig("City$i", 55.0, 37.0)) }
                    }
                } catch (t: Throwable) { errors.add(t) }
            },
            Thread {
                try {
                    startLatch.await()
                    for (i in 1..rounds) {
                        s3.updateFeatures { f -> f.copy(wol = f.wol.copy(name = "PC-$i", mac = "AA:BB:CC:DD:EE:FF")) }
                    }
                } catch (t: Throwable) { errors.add(t) }
            },
            Thread {
                try {
                    startLatch.await()
                    for (i in 1..rounds) {
                        s4.updateFeatures { f -> f.copy(night = f.night.copy(startHour = i % 24)) }
                    }
                } catch (t: Throwable) { errors.add(t) }
            }
        )
        threads.forEach { it.start() }
        startLatch.countDown()
        threads.forEach { it.join(10_000L) }

        val finalState = LauncherStore(sp, legacySp = null).readState()
        checkEq("concurrent store updates threw 0 errors", 0, errors.size)
        checkEq("concurrent PIN last write preserved", rounds.toString().padStart(6, '0'), finalState.features.webRemote.pin)
        checkEq("concurrent weather last write preserved", "City$rounds", finalState.features.weather.cityName)
        checkEq("concurrent wol last write preserved", "PC-$rounds", finalState.features.wol.name)
        checkEq("concurrent night startHour last write preserved", rounds % 24, finalState.features.night.startHour)
    }

    // -------------------------------------------------------------------------
    // Wave-1 Harsh Suites: Surrogate/BiDi, Multi-Instance, Corrupt SP, Atomic Disk I/O
    // -------------------------------------------------------------------------

    private fun hasLoneSurrogate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) return true
                i += 2
            } else if (ch.isLowSurrogate()) {
                return true
            } else {
                i++
            }
        }
        return false
    }

    private fun hasForbiddenUnicodeControl(s: String): Boolean = s.any { ch ->
        val c = ch.code
        c < 0x20 || c == 0x7F || c in 0x80..0x9F ||
            c == 0x2028 || c == 0x2029 || c in 0x202A..0x202E || c in 0x2066..0x2069
    }

    private fun testSurrogateBoundaryAndC1BidiBackupRoundTrip() {
        val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val store = LauncherStore(sp, legacySp = null)

        val emojiPc = "\uD83D\uDDA5"
        val emojiEarth = "\uD83C\uDF0D"
        val emojiRocket = "\uD83D\uDE80"

        // Surrogate pair straddling exact maxLen boundary (31/32 and 63/64)
        val rawWolBoundary = "A".repeat(31) + emojiPc
        val rawCityBoundary = "Б".repeat(63) + emojiEarth
        val rawBootBoundary = "b".repeat(63) + emojiRocket

        val saved = store.updateFeatures { f ->
            f.copy(
                weather = WeatherConfig(rawCityBoundary, 55.75, 37.61),
                bootAutoLaunch = f.bootAutoLaunch.copy(lastHandledBootId = rawBootBoundary),
                wol = f.wol.copy(name = rawWolBoundary, mac = "AA:BB:CC:DD:EE:FF")
            )
        }
        checkEq("wol emoji boundary cut cleanly to 31", "A".repeat(31), saved.features.wol.name)
        checkEq("city emoji boundary cut cleanly to 63", "Б".repeat(63), saved.features.weather.cityName)
        checkEq("bootId emoji boundary cut cleanly to 63", "b".repeat(63), saved.features.bootAutoLaunch.lastHandledBootId)
        check("wol has 0 lone surrogates", !hasLoneSurrogate(saved.features.wol.name))
        check("city has 0 lone surrogates", !hasLoneSurrogate(saved.features.weather.cityName))
        check("bootId has 0 lone surrogates", !hasLoneSurrogate(saved.features.bootAutoLaunch.lastHandledBootId))

        // Backup encode + decode MUST succeed cleanly (previously failed with null on lone surrogate!)
        val backupJson = SettingsBackupCodec.encode(saved)
        val decoded = SettingsBackupCodec.decode(backupJson, fallback = LauncherState())
        check("surrogate-boundary backup decodes non-null", decoded != null)
        checkEq("surrogate-boundary wol preserved in backup", "A".repeat(31), decoded?.features?.wol?.name)
        checkEq("surrogate-boundary city preserved in backup", "Б".repeat(63), decoded?.features?.weather?.cityName)

        // Exact fit at 32 code units preserves full emoji surrogate pair
        val exactFit = LauncherStore.sanitizeTextField("A".repeat(30) + emojiPc, 32)
        checkEq("exact 32-unit emoji preserved intact", "A".repeat(30) + emojiPc, exactFit)
        check("exact 32-unit emoji has 0 lone surrogates", !hasLoneSurrogate(exactFit))

        // Lone surrogates (leading low, mid high before pair, trailing high), C1, LS/PS, BiDi, trailing spaces
        val hostileText = "\uDC00\u0085\u009B\u2028\u2029\u202A\u202E\u2066\u2069Safe\uD83D\uD83D\uDDA5End\uD83D"
        val cleanHostile = LauncherStore.sanitizeTextField(hostileText, 64)
        checkEq("lone surrogates + C1/LS/PS/BiDi stripped while keeping valid pair", "Safe${emojiPc}End", cleanHostile)
        check("hostile text has 0 lone surrogates", !hasLoneSurrogate(cleanHostile))
        check("hostile text has 0 forbidden unicode controls", !hasForbiddenUnicodeControl(cleanHostile))

        val trailingSpaceAfterCut = LauncherStore.sanitizeTextField("A".repeat(31) + "  Z", 32)
        checkEq("trailing space exposed by truncation is trimmed", "A".repeat(31), trailingSpaceAfterCut)

        // Backup round-trip of hostile unicode + valid emoji
        val st2 = store.updateFeatures { f ->
            f.copy(
                weather = WeatherConfig("  \u202EКазань\u0085 $emojiEarth  ", 55.79, 49.10),
                wol = f.wol.copy(name = "\u2066" + "A".repeat(31) + "  Z")
            )
        }
        val dec2 = SettingsBackupCodec.decode(SettingsBackupCodec.encode(st2), fallback = LauncherState())
        check("C1/BiDi/emoji backup decodes non-null", dec2 != null)
        checkEq("C1/BiDi/emoji city exact", "Казань $emojiEarth", dec2?.features?.weather?.cityName)
        checkEq("trailing-space cut wol exact", "A".repeat(31), dec2?.features?.wol?.name)
    }

    private fun testMultiInstanceWallpaperIndexCoherenceAndNoSilentSkip() {
        val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val s1 = LauncherStore(sp, legacySp = null)
        val s2 = LauncherStore(sp, legacySp = null)

        // Both instances initially observe disk = 0 for CUSTOM
        checkEq("s1 initial CUSTOM=0", 0, s1.wallpaperIndexFor(WallpaperSource.CUSTOM))
        checkEq("s2 initial CUSTOM=0", 0, s2.wallpaperIndexFor(WallpaperSource.CUSTOM))

        // s2 persists CUSTOM=5 -> s1 (!dirty) MUST immediately read fresh 5
        s2.recordWallpaperIndex(WallpaperSource.CUSTOM, 5, persistImmediately = true)
        checkEq("s1 sees s2 persisted CUSTOM=5 without staleness", 5, s1.wallpaperIndexFor(WallpaperSource.CUSTOM))

        // Critical silent write-skip regression test: s1 previously thought persisted==0,
        // now writes 0 with persistImmediately=true while disk is 5 -> MUST write 0 to disk!
        val s3 = LauncherStore(sp, legacySp = null)
        s2.recordWallpaperIndex(WallpaperSource.BUILTIN, 7, persistImmediately = true)
        // s1 was created when disk BUILTIN was 0 and never refreshed BUILTIN
        s1.recordWallpaperIndex(WallpaperSource.BUILTIN, 0, persistImmediately = true)
        checkEq("s1 writing 0 after s2 wrote 7 MUST NOT silently skip disk write", 0, sp.getInt("wp_index_0", -1))
        checkEq("s2 sees s1 reset BUILTIN=0", 0, s2.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("s3 sees s1 reset BUILTIN=0", 0, s3.wallpaperIndexFor(WallpaperSource.BUILTIN))

        // Deferred dirty write + flush after another instance moved disk away from 0
        s2.recordWallpaperIndex(WallpaperSource.GRADIENT, 4, persistImmediately = true)
        s1.recordWallpaperIndex(WallpaperSource.GRADIENT, 0, persistImmediately = false)
        checkEq("s1 dirty GRADIENT=0 before flush", 0, s1.wallpaperIndexFor(WallpaperSource.GRADIENT))
        s1.flushWallpaperIndices()
        checkEq("s1 flush writes GRADIENT=0 over s2 disk=4", 0, sp.getInt("wp_index_2", -1))

        // 4-thread concurrent wallpaper index + updateAppearance stress across 4 instances
        val instances = List(4) { LauncherStore(sp, legacySp = null) }
        val latch = CountDownLatch(1)
        val errs = CopyOnWriteArrayList<Throwable>()
        val threads = instances.mapIndexed { idx, inst ->
            Thread {
                try {
                    latch.await()
                    val src = WallpaperSource.entries[idx % WallpaperSource.entries.size]
                    for (r in 1..80) {
                        inst.recordWallpaperIndex(src, r % 9, persistImmediately = (r % 2 == 0))
                        val readBack = inst.wallpaperIndexFor(src)
                        if (readBack < 0) throw AssertionError("Negative index $readBack")
                        if (r % 5 == 0) inst.flushWallpaperIndices()
                        if (r % 13 == 0) inst.updateAppearance { ap -> ap.copy(dimPercent = (r * 3) % 70) }
                    }
                    inst.flushWallpaperIndices()
                } catch (t: Throwable) {
                    errs.add(t)
                }
            }
        }
        threads.forEach { it.start() }
        latch.countDown()
        threads.forEach { it.join(10_000L) }
        checkEq("4-thread multi-instance wallpaper stress threw 0 errors", 0, errs.size)
        val fresh = LauncherStore(sp, legacySp = null)
        for (src in WallpaperSource.entries) {
            val expectedDisk = fresh.wallpaperIndexFor(src)
            check("coherence after stress for $src (>=0)", expectedDisk >= 0)
            for ((i, inst) in instances.withIndex()) {
                checkEq("instance#$i coherent with fresh store for $src", expectedDisk, inst.wallpaperIndexFor(src))
            }
        }
    }

    private fun testCorruptedSharedPrefsTypeMismatchNoCrashLoop() {
        // 1. Prove FakeSharedPreferences now throws ClassCastException matching Android SharedPreferencesImpl
        val probeSp = FakeSharedPreferences(mutableMapOf("k_int" to "not_an_int", "k_bool" to 123, "k_str" to true))
        var intThrew = false
        var boolThrew = false
        var strThrew = false
        try { probeSp.getInt("k_int", 0) } catch (_: ClassCastException) { intThrew = true }
        try { probeSp.getBoolean("k_bool", false) } catch (_: ClassCastException) { boolThrew = true }
        try { probeSp.getString("k_str", null) } catch (_: ClassCastException) { strThrew = true }
        check("FakeSharedPreferences getInt throws ClassCastException on String", intThrew)
        check("FakeSharedPreferences getBoolean throws ClassCastException on Int", boolThrew)
        check("FakeSharedPreferences getString throws ClassCastException on Boolean", strThrew)

        // 2. Seed wrong types on EVERY key in both legacy SP and main SP
        val corruptLegacy = FakeSharedPreferences(
            mutableMapOf(
                "mode" to "bad_mode",
                "interval" to true,
                "dim" to 12.5f,
                "clock" to "yes"
            )
        )
        val corruptMain = FakeSharedPreferences(
            mutableMapOf(
                "migrated_v2" to "not_bool",
                "mode" to "string_not_int",
                "wp_source" to false,
                "wp_index" to "bad",
                "wp_index_0" to "bad0",
                "wp_index_1" to true,
                "wp_index_2" to 9.5f,
                "wp_index_3" to "bad3",
                "wp_index_4" to false,
                "wp_interval" to "fifteen",
                "dim" to "twenty",
                "clock" to 1,
                "ambient_timeout" to false,
                "clock_style" to "thin",
                "dock_order" to 42,
                "pinned_order" to true,
                "hidden_pkgs" to 99L,
                "night_mode" to "auto",
                "night_start_hour" to "22",
                "night_end_hour" to false,
                "night_dim" to "55",
                "sleep_hdmi_off" to "true",
                "weather_city" to 123,
                "weather_lat" to 55.75f,
                "weather_lon" to true,
                "boot_launch_enabled" to "yes",
                "boot_launch_pkg" to 456,
                "boot_last_id" to false,
                "wol_name" to 789,
                "wol_mac" to true,
                "wol_bcast" to 1011,
                "web_remote_enabled" to "on",
                "web_remote_port" to "8765",
                "web_remote_pin" to 123456
            )
        )

        var initOk = false
        var st: LauncherState? = null
        try {
            val store = LauncherStore(corruptMain, legacySp = corruptLegacy)
            st = store.readState()
            // Also verify recording clean index overwrites corrupt string key without crashing
            store.recordWallpaperIndex(WallpaperSource.BUILTIN, 0, persistImmediately = true)
            checkEq("corrupt wp_index_0 repaired to Int 0", 0, corruptMain.getInt("wp_index_0", -1))
            initOk = true
        } catch (t: Throwable) {
            System.err.println("  corrupt SP threw: $t")
        }
        check("LauncherStore survives completely type-corrupted SP without crash-loop", initOk)
        checkEq("corrupt SP fallback homeMode", HomeMode.DOCK, st?.appearance?.homeMode)
        checkEq("corrupt SP fallback wallpaperSource", WallpaperSource.BUILTIN, st?.appearance?.wallpaperSource)
        checkEq("corrupt SP fallback dim", AppearanceState.DEFAULT_DIM_PERCENT, st?.appearance?.dimPercent)
        checkEq("corrupt SP fallback dockOrder empty", emptyList<String>(), st?.layout?.dockOrder)
        checkEq("corrupt SP fallback weather unconfigured", WeatherConfig(), st?.features?.weather)
        checkEq("corrupt SP fallback webRemote port", WebRemoteConfig.DEFAULT_PORT, st?.features?.webRemote?.port)
        checkEq("corrupt SP fallback wol name", WolTarget.DEFAULT_NAME, st?.features?.wol?.name)
    }

    private fun testPinPackageCtlWolBackupAndAtomicDiskIo() {
        // 1. Strict sanitizePin (rejects CTLs, letters, punctuation, non-ASCII digits)
        for (badPin in listOf(
            "123456\n", "\t123456", "123456\u0000", "12a3456", "123-456",
            "\u0661\u0662\u0663\u0664\u0665\u0666", "\uFF10\uFF11\uFF12\uFF13\uFF14\uFF15"
        )) {
            checkEq("sanitizePin rejects '$badPin'", "", LauncherStore.sanitizePin(badPin))
        }
        checkEq("sanitizePin accepts ASCII digits with spaces", "123456", LauncherStore.sanitizePin(" 123 456 "))

        // 2. Strict sanitizePackageName (rejects CTL/C1 BEFORE trimming)
        for (badPkg in listOf(
            "\u0000com.good.app", "com.good.app\u0000", "\ncom.good.app", "com.good.app\n",
            "com.good.app\r", "\tcom.good.app", "com.good.app\u007F", "com.good.app\u0085"
        )) {
            checkEq("sanitizePackageName rejects CTL/C1", null, LauncherStore.sanitizePackageName(badPkg))
        }
        checkEq("sanitizePackageName trims ASCII spaces", "com.good.app", LauncherStore.sanitizePackageName("  com.good.app  "))

        // 3. decodeWol wrong-type preservation, parseEnum CTL rejection, v1/v2 schema, dirty-RAM import
        val fallback = LauncherState(
            appearance = AppearanceState(homeMode = HomeMode.GRID, wallpaperSource = WallpaperSource.GRADIENT, clockStyle = AmbientClockStyle.CINEMA),
            features = FeatureState(
                night = NightConfig(mode = NightMode.ON, startHour = 21, endHour = 6, nightDimPercent = 65),
                wol = WolTarget("DeskPC", "10:20:30:40:50:60", "10.0.0.255"),
                webRemote = WebRemoteConfig(true, 8765, "654321")
            )
        )
        val wrongWolJson = """{"schemaVersion":3,"wol":{"name":42,"mac":12345,"broadcastIp":["10.0.0.255"]}}"""
        val wrongWolDec = SettingsBackupCodec.decode(wrongWolJson, fallback = fallback)
        checkEq("decodeWol preserves fallback on non-String JSON values", fallback.features.wol, wrongWolDec?.features?.wol)

        val ctlEnumJson = """{
            "schemaVersion":3,
            "appearance":{"homeMode":"DOCK\n","wallpaperSource":"\tBUILTIN","clockStyle":"ANALOG\u0000"},
            "night":{"mode":"\r\nOFF"}
        }"""
        val ctlEnumDec = SettingsBackupCodec.decode(ctlEnumJson, fallback = fallback)
        checkEq("parseEnum rejects trailing LF homeMode", HomeMode.GRID, ctlEnumDec?.appearance?.homeMode)
        checkEq("parseEnum rejects leading TAB wallpaperSource", WallpaperSource.GRADIENT, ctlEnumDec?.appearance?.wallpaperSource)
        checkEq("parseEnum rejects NUL clockStyle", AmbientClockStyle.CINEMA, ctlEnumDec?.appearance?.clockStyle)
        checkEq("parseEnum rejects CRLF night.mode", NightMode.ON, ctlEnumDec?.features?.night?.mode)

        check("schemaVersion 1 decodes cleanly", SettingsBackupCodec.decode("""{"schemaVersion":1,"appearance":{"dimPercent":40}}""", fallback)?.appearance?.dimPercent == 40)
        check("schemaVersion 2 decodes cleanly", SettingsBackupCodec.decode("""{"schemaVersion":2,"appearance":{"dimPercent":45}}""", fallback)?.appearance?.dimPercent == 45)

        val dirtySp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val dirtyStore = LauncherStore(dirtySp, legacySp = null)
        dirtyStore.recordWallpaperIndex(WallpaperSource.BUILTIN, 4, persistImmediately = false)
        val appliesBefore = dirtySp.applyCount
        val appliedDirty = SettingsBackupCodec.applyImportedState(dirtyStore, fallback)
        checkEq("dirty-RAM import commits in 1 atomic apply", appliesBefore + 1, dirtySp.applyCount)
        checkEq("dirty-RAM BUILTIN=4 preserved & persisted", 4, dirtySp.getInt("wp_index_0", -1))
        checkEq("dirty-RAM returned BUILTIN=4", 4, appliedDirty.appearance.wallpaperIndexFor(WallpaperSource.BUILTIN))

        // 4. Real temp-dir atomic exportToFiles / importFromFiles
        val tmpRoot = Files.createTempDirectory("ambient_backup_hard_test").toFile()
        try {
            val primaryDir = File(tmpRoot, "primary").apply { mkdirs() }
            val mirrorDir = File(tmpRoot, "mirror").apply { mkdirs() }
            val primary = File(primaryDir, "ambient_home_backup.json")
            val mirror = File(mirrorDir, "ambient_home_backup.json")

            repeat(5) { i ->
                val st = fallback.copy(appearance = fallback.appearance.copy(dimPercent = 10 + i * 5))
                val res = SettingsBackupCodec.exportToFiles(primary, mirror, st)
                check("atomic export #$i succeeded", res.success, res.message)
            }
            val leftovers = (primaryDir.listFiles().orEmpty().toList() + mirrorDir.listFiles().orEmpty().toList())
                .filter { it.name.endsWith(".tmp") }
            checkEq("atomic export leaves 0 .tmp files", 0, leftovers.size)
            val impOk = SettingsBackupCodec.importFromFiles(listOf(primary, mirror), LauncherState())
            check("importFromFiles reads valid exported primary", impOk.success)
            checkEq("importFromFiles restored latest dim=30", 30, impOk.state?.appearance?.dimPercent)

            // Error path (primary is a directory) -> safeLogWarn must NOT crash with Stub!
            val dirAsFile = File(tmpRoot, "dir_as_target").apply { mkdirs() }
            val expFail = SettingsBackupCodec.exportToFiles(dirAsFile, null, fallback)
            checkEq("exportToFiles error path returns failure without Stub! crash", false, expFail.success)

            // Strict UTF-8 rejection (malformed bytes 0xFF 0xFE)
            val badUtf8 = File(tmpRoot, "bad_utf8.json")
            badUtf8.writeBytes("{\"schemaVersion\":3,\"x\":\"".toByteArray() + byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "\"}".toByteArray())
            checkEq("importFromFiles rejects malformed UTF-8", false, SettingsBackupCodec.importFromFiles(listOf(badUtf8), fallback).success)

            // < 10 bytes rejected
            val tinyFile = File(tmpRoot, "tiny.json").apply { writeText("{\"a\":1}") }
            checkEq("importFromFiles rejects <10B file", false, SettingsBackupCodec.importFromFiles(listOf(tinyFile), fallback).success)

            // Exact 262_144B accepted vs 262_145B rejected (bounded read, zero OOM)
            val baseJson = """{"schemaVersion":3,"appearance":{"dimPercent":33}}"""
            val exactMax = File(tmpRoot, "exact_max.json")
            exactMax.writeText(baseJson + " ".repeat(SettingsBackupCodec.MAX_BACKUP_BYTES - baseJson.length), Charsets.UTF_8)
            checkEq("exact 262_144B file length", SettingsBackupCodec.MAX_BACKUP_BYTES.toLong(), exactMax.length())
            val exactRes = SettingsBackupCodec.importFromFiles(listOf(exactMax), fallback)
            check("importFromFiles accepts exact 262_144B valid JSON", exactRes.success && exactRes.state?.appearance?.dimPercent == 33)

            val overMax = File(tmpRoot, "over_max.json")
            overMax.writeText(baseJson + " ".repeat(SettingsBackupCodec.MAX_BACKUP_BYTES - baseJson.length + 1), Charsets.UTF_8)
            checkEq("importFromFiles rejects 262_145B file", false, SettingsBackupCodec.importFromFiles(listOf(overMax), fallback).success)

            // Adjudication: corrupt primary MUST fail closed (DO NOT silently fall through to mirror!)
            val corruptPrimary = File(tmpRoot, "corrupt_primary.json").apply { writeText("{corrupt_json_payload") }
            val failClosed = SettingsBackupCodec.importFromFiles(listOf(corruptPrimary, mirror), fallback)
            checkEq("corrupt primary fails closed without falling through to mirror", false, failClosed.success)

            // Missing primary -> cleanly falls back to valid mirror
            val missingPrimary = File(tmpRoot, "does_not_exist.json")
            val mirrorFallback = SettingsBackupCodec.importFromFiles(listOf(missingPrimary, mirror), LauncherState())
            check("missing primary imports valid mirror", mirrorFallback.success && mirrorFallback.state?.appearance?.dimPercent == 30)

            // Concurrent reader vs 50 atomic exports: reader NEVER observes truncated/corrupt JSON
            val raceFile = File(tmpRoot, "race_backup.json")
            SettingsBackupCodec.exportToFiles(raceFile, null, fallback)
            val writerDone = AtomicBoolean(false)
            val corruptReads = AtomicInteger(0)
            val validReads = AtomicInteger(0)
            val readerThread = Thread {
                while (!writerDone.get() || validReads.get() < 20) {
                    if (raceFile.isFile) {
                        val res = SettingsBackupCodec.importFromFiles(listOf(raceFile), LauncherState())
                        if (res.success && res.state != null) {
                            validReads.incrementAndGet()
                        } else if (!res.message.contains("Ошибка чтения")) {
                            corruptReads.incrementAndGet()
                        }
                    }
                    if (writerDone.get() && validReads.get() >= 20) break
                }
            }
            readerThread.start()
            for (i in 1..50) {
                val st = fallback.copy(appearance = fallback.appearance.copy(dimPercent = i % 70))
                val r = SettingsBackupCodec.exportToFiles(raceFile, null, st)
                check("concurrent export #$i ok", r.success, r.message)
            }
            writerDone.set(true)
            readerThread.join(10_000L)
            checkEq("concurrent reader saw 0 truncated/corrupt JSON reads", 0, corruptReads.get())
            check("concurrent reader completed >=20 valid reads", validReads.get() >= 20, "reads=${validReads.get()}")
            val raceLeftovers = tmpRoot.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            checkEq("concurrent exports left 0 .tmp files", 0, raceLeftovers.size)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private class FakeSharedPreferences(
        private val data: MutableMap<String, Any?> = LinkedHashMap()
    ) : SharedPreferences {

        var applyCount: Int = 0
            private set

        @Volatile
        var failOnNextApply: Boolean = false

        @Synchronized
        fun snapshotData(): Map<String, Any?> = LinkedHashMap(data)

        @Synchronized
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        @Synchronized
        override fun getString(key: String?, defValue: String?): String? {
            val v = data[key] ?: return defValue
            return v as String
        }

        @Synchronized
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            val v = data[key] ?: return defValues
            return v as MutableSet<String>
        }

        @Synchronized
        override fun getInt(key: String?, defValue: Int): Int {
            val v = data[key] ?: return defValue
            return v as Int
        }

        @Synchronized
        override fun getLong(key: String?, defValue: Long): Long {
            val v = data[key] ?: return defValue
            return v as Long
        }

        @Synchronized
        override fun getFloat(key: String?, defValue: Float): Float {
            val v = data[key] ?: return defValue
            return v as Float
        }

        @Synchronized
        override fun getBoolean(key: String?, defValue: Boolean): Boolean {
            val v = data[key] ?: return defValue
            return v as Boolean
        }
        @Synchronized
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        @Synchronized
        private fun commitBatch(clearAll: Boolean, removals: Set<String>, updates: Map<String, Any?>) {
            if (failOnNextApply) {
                failOnNextApply = false
                throw RuntimeException("Simulated flash I/O failure")
            }
            if (clearAll) data.clear()
            for (k in removals) data.remove(k)
            for ((k, v) in updates) {
                if (v == null) data.remove(k) else data[k] = v
            }
            applyCount++
        }

        private inner class FakeEditor : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = put(key, value)
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
                put(key, values?.let { LinkedHashSet(it) })
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = put(key, value)
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = put(key, value)
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = put(key, value)
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = put(key, value)

            override fun remove(key: String?): SharedPreferences.Editor {
                if (key != null) {
                    updates.remove(key)
                    removals.add(key)
                }
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                updates.clear()
                removals.clear()
                return this
            }

            override fun commit(): Boolean {
                applyChanges()
                return true
            }

            override fun apply() {
                applyChanges()
            }

            private fun put(key: String?, value: Any?): SharedPreferences.Editor {
                if (key != null) {
                    removals.remove(key)
                    updates[key] = value
                }
                return this
            }

            private fun applyChanges() {
                commitBatch(clearAll, removals, updates)
            }
        }
    }
}
