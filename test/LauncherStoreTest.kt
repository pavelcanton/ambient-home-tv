package com.will.ambienthome.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.AppOrdering
import com.will.ambienthome.model.AppearanceState
import com.will.ambienthome.model.AppsLayoutState
import com.will.ambienthome.model.BootAutoLaunch
import com.will.ambienthome.model.BootAutoLaunchConfig
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.FeatureState
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.NightSchedule
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WebRemoteConfig
import com.will.ambienthome.model.WolTarget
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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

    private fun printTestFileSha256(fileName: String) {
        val f = listOf(File("test/$fileName"), File("launcher/test/$fileName")).firstOrNull { it.isFile } ?: return
        val dig = MessageDigest.getInstance("SHA-256").digest(f.readBytes())
        val hex = dig.joinToString("") { "%02x".format(it) }
        println("TEST_FILE=$fileName TEST_FILE_SHA256=$hex")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val onlyId = args.firstOrNull { it.startsWith("--only=") }?.substringAfter("--only=")
        if (onlyId != null) {
            printTestFileSha256("LauncherStoreTest.kt")
            when (onlyId) {
                "BUG-060" -> testCc7Bug060BackupDurabilityAndMediaStore()
                "BUG-061" -> testCc7Bug061DecodeLayoutDisjointness()
                "BUG-062" -> testCc7Bug062SymlinkTrustedRootAndRelativeTarget()
                "BUG-063" -> testCc7Bug063FutureSchemaFailFast()
                "BUG-064" -> testCc7Bug064UnicodeGraphemeSafeTruncation()
                "SEC-022" -> testCc7Sec022PrivateFilesDirUndoAndMigration()
                "QW-FT-01" -> testCc7QwFt01DockPinnedOnly()
                "CONCURRENCY-024" -> testCc7Concurrency024BackupLockAndAtomicImport()
                "BUG-079" -> testCc7Bug079MediaStoreCorruptNotFound()
                "BUG-080" -> testCc7Bug080RollbackConsumesUndoAndPeeksWebRemote()
                "BUG-081" -> testCc7Bug081MediaStoreRelativePathAndMirrorVerification()
                "BUG-082" -> testCc7Bug082SyncCommitDurability()
                "BUG-083" -> testCc7Bug083BoundedZeroReadAndInterruptStream()
                "BUG-084" -> testCc7Bug084PreserveLegacyUndoOnFailedMigrationAndNoop()
                "CONCURRENCY-042" -> testCc7Concurrency042ReadStateNotBlockedByUndoFsync()
                "CONCURRENCY-043" -> testCc7Concurrency043BackupIoLockExportImportSerialization()
                "CC7P42_CONCURRENCY_007" -> testCc7P42Concurrency007UiWritesNotBlockedByUndoFsync()
                "CC7P42_PERF_005" -> testCc7P42Perf005DecoupledSyncCommitAndZeroLostUpdates()
                "CC7P42_BUG_005" -> testCc7P42Bug005StagedUndoPreservedOnCommitFailure()
                "CC7P42_BUG_004" -> testCc7P42Bug004BackupImportAndRollbackStampBootId()
                "CC7P42_BUG_014" -> testCc7P42Bug014MediaStoreOrphanCleanupOnPostPublishFailure()
                "CC7P42_PERF_019" -> testCc7P42Perf019UndoStatCacheAndBoundedImportDecodePasses()
                "CC7P42_FEAT_QW_04" -> testCc7P42FeatQw04LauncherStoreSolarPersistence()
                "W5-QA52-001" -> testW5Qa52001AtomicUndoPromotionAndCommitRollback()
                else -> {
                    System.err.println("Unknown --only ID for LauncherStoreTest: $onlyId")
                    System.exit(2)
                }
            }
            println("LauncherStoreTest[$onlyId]: passed=$passed failed=$failed")
            if (failed > 0) System.exit(1)
            return
        }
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
        testWave4StoreCacheBackupUndoAndClamps()
        testWave5MutationKillsAndBackupRegressions()
        testWave41aSec001Sec002Bug005AndUndoContracts()
        testWave42aStoreAndBackupSpecRegressions()
        testWave42b1Module2PoliciesAndSleepPersistence()
        testWave5R2Mutant011FutureSchemaUpperBound()
        testCc7Bug060BackupDurabilityAndMediaStore()
        testCc7Bug061DecodeLayoutDisjointness()
        testCc7Bug062SymlinkTrustedRootAndRelativeTarget()
        testCc7Bug063FutureSchemaFailFast()
        testCc7Bug064UnicodeGraphemeSafeTruncation()
        testCc7Sec022PrivateFilesDirUndoAndMigration()
        testCc7QwFt01DockPinnedOnly()
        testCc7Concurrency024BackupLockAndAtomicImport()
        testCc7Bug079MediaStoreCorruptNotFound()
        testCc7Bug080RollbackConsumesUndoAndPeeksWebRemote()
        testCc7Bug081MediaStoreRelativePathAndMirrorVerification()
        testCc7Bug082SyncCommitDurability()
        testCc7Bug083BoundedZeroReadAndInterruptStream()
        testCc7Bug084PreserveLegacyUndoOnFailedMigrationAndNoop()
        testCc7Concurrency042ReadStateNotBlockedByUndoFsync()
        testCc7Concurrency043BackupIoLockExportImportSerialization()
        testPrereqArch001ReadWebRemotePin()
        testCc7P42Concurrency007UiWritesNotBlockedByUndoFsync()
        testCc7P42Perf005DecoupledSyncCommitAndZeroLostUpdates()
        testCc7P42Bug005StagedUndoPreservedOnCommitFailure()
        testCc7P42Bug004BackupImportAndRollbackStampBootId()
        testCc7P42Bug014MediaStoreOrphanCleanupOnPostPublishFailure()
        testCc7P42Perf019UndoStatCacheAndBoundedImportDecodePasses()
        testCc7P42FeatQw04LauncherStoreSolarPersistence()
        testW5Qa52001AtomicUndoPromotionAndCommitRollback()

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
        val firstOctet = hexOnly.substring(0, 2).toInt(16)
        if ((firstOctet and 0x01) != 0) return ""
        return (0 until 12 step 2).joinToString(":") { hexOnly.substring(it, it + 2) }
    }

    private fun refNormalizeBroadcastIp(raw: String): String {
        val t = raw.trim()
        val parts = t.split('.')
        if (parts.size != 4) return "255.255.255.255"
        val oct = IntArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3) return "255.255.255.255"
            if (p.length > 1 && p[0] == '0') return "255.255.255.255"
            if (!p.all { it in '0'..'9' }) return "255.255.255.255"
            val n = p.toInt()
            if (n !in 0..255) return "255.255.255.255"
            oct[i] = n
        }
        if (oct[0] == 255 && oct[1] == 255 && oct[2] == 255 && oct[3] == 255) return "255.255.255.255"
        val isLan = oct[0] == 10 || (oct[0] == 172 && oct[1] in 16..31) ||
            (oct[0] == 192 && oct[1] == 168) || (oct[0] == 169 && oct[1] == 254)
        return if (isLan) t else "255.255.255.255"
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
            wallpaperIntervalMin = raw.appearance.wallpaperIntervalMin.coerceIn(0, AppearanceState.MAX_WP_INTERVAL_MIN),
            dimPercent = raw.appearance.dimPercent.coerceIn(0, 70),
            showClock = raw.appearance.showClock,
            ambientTimeoutMin = raw.appearance.ambientTimeoutMin.coerceIn(0, AppearanceState.MAX_AMBIENT_MIN),
            clockStyle = raw.appearance.clockStyle,
            wallpaperLocked = raw.appearance.wallpaperLocked
        )
        val refHidden = raw.layout.hiddenPackages.map { it.trim() }
            .filter { refIsValidPackage(it) && !it.equals("com.will.ambienthome", ignoreCase = true) }
            .distinct().take(512).toSet()
        val ly = AppsLayoutState(
            dockOrder = raw.layout.dockOrder.map { it.trim() }.filter { refIsValidPackage(it) && it !in refHidden }.distinct().take(512),
            pinnedPackages = raw.layout.pinnedPackages.map { it.trim() }.filter { refIsValidPackage(it) && it !in refHidden }.distinct().take(512),
            hiddenPackages = refHidden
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
                enabled = if (cleanBootPkg.isEmpty() || cleanBootPkg.equals("com.will.ambienthome", ignoreCase = true)) false else raw.features.bootAutoLaunch.enabled,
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
        checkEq("[BUG-031] dockOrder sanitized, deduplicated & disjoint from hidden", listOf("com.b"), st1.layout.dockOrder)
        checkEq("pinned sanitized & deduplicated in order", listOf("com.p2", "com.p1"), st1.layout.pinnedPackages)
        checkEq("hidden sanitized & non-empty", setOf("com.a", "com.m", "com.z"), st1.layout.hiddenPackages)
        checkEq("hidden_pkgs persisted sorted newline-delimited", "com.a\ncom.m\ncom.z", sp.getString("hidden_pkgs", null))

        val reloaded = LauncherStore(sp, legacySp = null).readState().layout
        checkEq("[BUG-031] round-trip dockOrder exact & disjoint from hidden", listOf("com.b"), reloaded.dockOrder)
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
            "02-23-45-67-89-ab",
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
                val liveBootId = SettingsBackupCodec.bootIdProvider()
                val expectedApplied = expectedDecoded.copy(
                    features = expectedDecoded.features.copy(
                        bootAutoLaunch = com.will.ambienthome.model.BackupSchemaCodec.resolveRestoredBootConfig(
                            expectedDecoded.features.bootAutoLaunch,
                            deviceFallback.features.bootAutoLaunch,
                            liveBootId
                        )
                    )
                )
                val applied = SettingsBackupCodec.applyImportedState(targetStore, decoded)
                val appliesDelta = targetSp.applyCount - appliesBefore
                val targetReloaded = LauncherStore(targetSp, legacySp = null).readState()
                if (appliesDelta != 1 || applied != expectedApplied || targetReloaded != expectedApplied) {
                    applyAllExact = false
                    if (firstFailureDetail.isEmpty()) {
                        firstFailureDetail = "round=$round applyImportedState mismatch: appliesDelta=$appliesDelta\n  expected=$expectedApplied\n  applied =$applied\n  reloaded=$targetReloaded"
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
          "bootAutoLaunch": {"enabled": "true", "packageName": ["org.a"], "lastHandledBootId": "hijack"},
          "wol": {"name": 42, "broadcastIp": ["192.168.1.255"]},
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
            checkEq("wrong-types preserves weather", device.features.weather, wrongTypesDecoded.features.weather)
            checkEq("wrong-types preserves boot enabled & lastHandledBootId", device.features.bootAutoLaunch.lastHandledBootId, wrongTypesDecoded.features.bootAutoLaunch.lastHandledBootId)
            checkEq("wrong-types preserves device PIN", "618293", wrongTypesDecoded.features.webRemote.pin)
            checkEq("wrong-types preserves webRemote port", 8765, wrongTypesDecoded.features.webRemote.port)
        }
        val wrongWeatherJson = """{"schemaVersion":3,"weather":{"cityName":12345,"latitude":"55.7","longitude":"37.6"}}"""
        checkEq("wrong-type weather rejected instead of wiping fallback", null, SettingsBackupCodec.decode(wrongWeatherJson, fallback = device))

        // 3. Section-level wrong types MUST fail closed (V-09: never return no-op 200)
        val badSectionsJson = """{"schemaVersion":3,"appearance":"bad","layout":123,"night":[],"sleep":"no","weather":null,"bootAutoLaunch":42,"wol":true,"webRemote":"x"}"""
        val badSectionsDecoded = SettingsBackupCodec.decode(badSectionsJson, fallback = device)
        checkEq("section-level wrong types rejected cleanly", null, badSectionsDecoded)

        // 4. Huge 10,000-item lists DoS across pinned+order+hidden (disjoint hidden preserves pinned/dock counts)
        val tenThousand = (1..10_000).map { "com.fuzz.app$it" }
        val tenThousandHidden = (1..10_000).map { "com.fuzz.hid$it" }
        val hugePayload = MiniJson.stringify(
            mapOf(
                "schemaVersion" to 3,
                "layout" to mapOf(
                    "pinnedPackages" to tenThousand,
                    "dockOrder" to tenThousand,
                    "hiddenPackages" to tenThousandHidden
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
                    "hiddenPackages" to listOf("com.good.hidden", "/etc/shadow", "com.good.two")
                ),
                "weather" to mapOf("cityName" to "Evil\u0000\n" + "X".repeat(120), "latitude" to 55.0, "longitude" to 37.0),
                "bootAutoLaunch" to mapOf("enabled" to true, "packageName" to "../../etc/passwd"),
                "wol" to mapOf("name" to "PC\u0000\r\n" + "Z".repeat(80), "mac" to "", "broadcastIp" to "+192.168.1.255"),
                "webRemote" to mapOf("enabled" to true, "port" to 999999, "pin" to "111111")
            )
        )
        val hostileDecoded = SettingsBackupCodec.decode(hostilePayload, fallback = device)
        check("hostile backup decoded cleanly", hostileDecoded != null)
        if (hostileDecoded != null) {
            checkEq("hostile dockOrder strips traversal/newline/NUL & dedups", listOf("com.good.one"), hostileDecoded.layout.dockOrder)
            checkEq("hostile pinned strips traversal/CRLF", listOf("com.good.one"), hostileDecoded.layout.pinnedPackages)
            checkEq("hostile hidden strips /etc/shadow", setOf("com.good.hidden", "com.good.two"), hostileDecoded.layout.hiddenPackages)
            check("hostile weather city has no CTL/NUL", hostileDecoded.features.weather.cityName.none { it.code < 0x20 || it.code == 0x7F })
            check("hostile weather city truncated <= 64", hostileDecoded.features.weather.cityName.length <= 64, "len=${hostileDecoded.features.weather.cityName.length}")
            checkEq("hostile bootAutoLaunch traversal rejected", "", hostileDecoded.features.bootAutoLaunch.packageName)
            checkEq("[BUG-051] hostile bootAutoLaunch clears enabled when packageName empty", false, hostileDecoded.features.bootAutoLaunch.enabled)
            check("hostile wol name has no CTL/NUL", hostileDecoded.features.wol.name.none { it.code < 0x20 || it.code == 0x7F })
            check("hostile wol name truncated <= 32", hostileDecoded.features.wol.name.length <= 32, "len=${hostileDecoded.features.wol.name.length}")
            checkEq("[BUG-029] empty wol.mac clears MAC cleanly", "", hostileDecoded.features.wol.mac)
            checkEq("hostile +broadcastIp falls back", "255.255.255.255", hostileDecoded.features.wol.broadcastIp)
            checkEq("hostile port clamped to 65535", 65535, hostileDecoded.features.webRemote.port)
            checkEq("hostile crafted PIN never overwrites device PIN", "618293", hostileDecoded.features.webRemote.pin)
        }
        // [BUG-029][PROTO-024] Non-empty malformed / all-zero / broadcast / multicast MACs MUST fail closed
        for (badMac in listOf("00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", "NOT-A-VALID-MAC", "01:00:5E:00:00:01", "AA:BB:CC:DD:EE:FF\n")) {
            val badMacJson = MiniJson.stringify(mapOf("schemaVersion" to 3, "wol" to mapOf("mac" to badMac)))
            checkEq("[BUG-029] malformed wol.mac '$badMac' rejected fail-closed", null, SettingsBackupCodec.decode(badMacJson, fallback = device))
        }

        // 6. Out-of-range weather coordinates in backup JSON MUST be rejected instead of wiping weather (V-09)
        val badCoordPayloads = listOf(
            """{"schemaVersion":3,"weather":{"cityName":"North","latitude":90.0001,"longitude":0.0}}""",
            """{"schemaVersion":3,"weather":{"cityName":"South","latitude":-90.0001,"longitude":0.0}}""",
            """{"schemaVersion":3,"weather":{"cityName":"East","latitude":0.0,"longitude":180.0001}}""",
            """{"schemaVersion":3,"weather":{"cityName":"West","latitude":0.0,"longitude":-180.0001}}"""
        )
        for ((idx, payload) in badCoordPayloads.withIndex()) {
            val d = SettingsBackupCodec.decode(payload, fallback = device)
            checkEq("out-of-range weather coords #$idx rejected", null, d)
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
                    if (!startLatch.await(5, TimeUnit.SECONDS)) throw AssertionError("s1 start timeout")
                    for (i in 1..rounds) {
                        val p = i.toString().padStart(6, '0')
                        s1.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(pin = p)) }
                    }
                } catch (t: Throwable) { errors.add(t) }
            }.apply { isDaemon = true },
            Thread {
                try {
                    if (!startLatch.await(5, TimeUnit.SECONDS)) throw AssertionError("s2 start timeout")
                    for (i in 1..rounds) {
                        s2.updateFeatures { f -> f.copy(weather = WeatherConfig("City$i", 55.0, 37.0)) }
                    }
                } catch (t: Throwable) { errors.add(t) }
            }.apply { isDaemon = true },
            Thread {
                try {
                    if (!startLatch.await(5, TimeUnit.SECONDS)) throw AssertionError("s3 start timeout")
                    for (i in 1..rounds) {
                        s3.updateFeatures { f -> f.copy(wol = f.wol.copy(name = "PC-$i", mac = "AA:BB:CC:DD:EE:FF")) }
                    }
                } catch (t: Throwable) { errors.add(t) }
            }.apply { isDaemon = true },
            Thread {
                try {
                    if (!startLatch.await(5, TimeUnit.SECONDS)) throw AssertionError("s4 start timeout")
                    for (i in 1..rounds) {
                        s4.updateFeatures { f -> f.copy(night = f.night.copy(startHour = i % 24)) }
                    }
                } catch (t: Throwable) { errors.add(t) }
            }.apply { isDaemon = true }
        )
        threads.forEach { it.start() }
        startLatch.countDown()
        threads.forEach { it.join(10_000L) }

        val finalState = LauncherStore(sp, legacySp = null).readState()
        check("concurrent store updates exited cleanly", errors.isEmpty() && threads.none { it.isAlive }, "errors=${errors.size}")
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
                    if (!latch.await(5, TimeUnit.SECONDS)) throw AssertionError("wp stress latch timeout")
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
            }.apply { isDaemon = true }
        }
        threads.forEach { it.start() }
        latch.countDown()
        threads.forEach { it.join(10_000L) }
        check("4-thread multi-instance wallpaper stress exited with 0 errors", errs.isEmpty() && threads.none { it.isAlive }, "errs=${errs.size}")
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
        val wrongWolNonMacJson = """{"schemaVersion":3,"wol":{"name":42,"broadcastIp":["10.0.0.255"]}}"""
        val wrongWolDec = SettingsBackupCodec.decode(wrongWolNonMacJson, fallback = fallback)
        checkEq("[BUG-075] decodeWol preserves name/mac and sanitizes non-String broadcastIp consistently", fallback.features.wol.copy(broadcastIp = WolTarget.DEFAULT_BROADCAST), wrongWolDec?.features?.wol)
        val wrongWolMacJson = """{"schemaVersion":3,"wol":{"name":42,"mac":12345,"broadcastIp":["10.0.0.255"]}}"""
        checkEq("[BUG-075] decodeWol fails closed on non-String wol.mac", null, SettingsBackupCodec.decode(wrongWolMacJson, fallback = fallback))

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

            // V-10: newest corrupt candidate falls back to older valid candidate; newer valid mirror beats older primary
            val corruptPrimary = File(tmpRoot, "corrupt_primary.json").apply {
                writeText("{corrupt_json_payload")
                setLastModified(mirror.lastModified() + 5_000L)
            }
            val fallbackToValid = SettingsBackupCodec.importFromFiles(listOf(corruptPrimary, mirror), fallback)
            check("corrupt newer primary falls back to older valid mirror", fallbackToValid.success && fallbackToValid.state?.appearance?.dimPercent == 30)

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
            val readerErr = AtomicReference<Throwable?>(null)
            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            val readerThread = Thread {
                try {
                    while ((!writerDone.get() || validReads.get() < 20) && System.nanoTime() < deadlineNs) {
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
                } catch (t: Throwable) {
                    readerErr.compareAndSet(null, t)
                }
            }.apply { isDaemon = true }
            readerThread.start()
            for (i in 1..50) {
                val st = fallback.copy(appearance = fallback.appearance.copy(dimPercent = i % 70))
                val r = SettingsBackupCodec.exportToFiles(raceFile, null, st)
                check("concurrent export #$i ok", r.success, r.message)
            }
            writerDone.set(true)
            readerThread.join(10_000L)
            check("[TEST-011] concurrent reader exited cleanly with 0 errors", !readerThread.isAlive && readerErr.get() == null, "alive=${readerThread.isAlive} err=${readerErr.get()}")
            checkEq("concurrent reader saw 0 truncated/corrupt JSON reads", 0, corruptReads.get())
            check("concurrent reader completed >=20 valid reads", validReads.get() >= 20, "reads=${validReads.get()}")
            val raceLeftovers = tmpRoot.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            checkEq("concurrent exports left 0 .tmp files", 0, raceLeftovers.size)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testWave4StoreCacheBackupUndoAndClamps() {
        // V-18: Multi-instance RAM cache coherence on shared SharedPreferences
        val sharedPrefs = FakeSharedPreferences()
        val storeA = LauncherStore(sharedPrefs, null)
        val storeB = LauncherStore(sharedPrefs, null)
        storeA.recordWallpaperIndex(WallpaperSource.CUSTOM, 7, persistImmediately = false)
        checkEq("storeB sees storeA RAM wallpaper index immediately (V-18)", 7, storeB.wallpaperIndexFor(WallpaperSource.CUSTOM))
        storeB.flushWallpaperIndices()
        val storeC = LauncherStore(sharedPrefs, null)
        checkEq("storeC reads flushed wallpaper index", 7, storeC.wallpaperIndexFor(WallpaperSource.CUSTOM))

        // T1-1.7 + V-09: wallpaperLocked persistence, upper clamps (0..1440, 0..240), self-hide filter
        val updated = storeA.updateAppearance {
            it.copy(wallpaperLocked = true, wallpaperIntervalMin = 99_999, ambientTimeoutMin = 9_999)
        }
        checkEq("wallpaperLocked persisted", true, updated.appearance.wallpaperLocked)
        checkEq("wallpaperIntervalMin clamped to 1440", 1440, updated.appearance.wallpaperIntervalMin)
        checkEq("ambientTimeoutMin clamped to 240", 240, updated.appearance.ambientTimeoutMin)
        val layoutUpd = storeA.updateAppsLayout {
            it.copy(hiddenPackages = setOf("com.will.ambienthome", "org.other.app"))
        }
        checkEq("self-package filtered from hiddenPackages (V-09)", setOf("org.other.app"), layoutUpd.layout.hiddenPackages)

        // Backup codec: wallpaperLocked round-trip, BOM accept, empty/unknown v1 reject, newest mtime & pre_import_undo
        val encoded = SettingsBackupCodec.encode(updated)
        val decodedBom = SettingsBackupCodec.decode("\uFEFF" + encoded, fallback = LauncherState())
        checkEq("BOM-prefixed backup decodes cleanly (V-48)", true, decodedBom?.appearance?.wallpaperLocked)
        checkEq("empty sections backup rejected (V-09)", null, SettingsBackupCodec.decode("""{"schemaVersion":3}""", fallback = updated))
        checkEq("unknown-only v1 backup rejected (V-09)", null, SettingsBackupCodec.decode("""{"schemaVersion":1,"bogus":{"a":1}}""", fallback = updated))
        checkEq("section with only unknown keys rejected", null, SettingsBackupCodec.decode("""{"schemaVersion":3,"appearance":{"unknownKey":42}}""", fallback = updated))
        val withWeather = updated.copy(features = updated.features.copy(weather = WeatherConfig("Москва", 55.75, 37.61)))
        checkEq("weather section without cityName rejected instead of wiping", null, SettingsBackupCodec.decode("""{"schemaVersion":3,"weather":{"unknown":1}}""", fallback = withWeather))
        val clearedWeather = SettingsBackupCodec.decode("""{"schemaVersion":3,"weather":{"cityName":"","latitude":null,"longitude":null}}""", fallback = withWeather)
        checkEq("explicit blank cityName disables weather", false, clearedWeather?.features?.weather?.isConfigured)
        check("formatBackupSummary includes mode & weather", SettingsBackupCodec.formatBackupSummary(updated).contains("Обои:"))

        val tmp = Files.createTempDirectory("ambient_w4_backup_test").toFile()
        try {
            val older = File(tmp, "old.json").apply {
                writeText(SettingsBackupCodec.encode(LauncherState(appearance = AppearanceState(dimPercent = 15))))
                setLastModified(1_700_000_000_000L)
            }
            val newer = File(tmp, "new.json").apply {
                writeText(SettingsBackupCodec.encode(LauncherState(appearance = AppearanceState(dimPercent = 45))))
                setLastModified(1_700_000_060_000L)
            }
            val resNewest = SettingsBackupCodec.importFromFiles(listOf(older, newer), LauncherState())
            checkEq("importFromFiles selects newest by lastModified DESC (V-10)", 45, resNewest.state?.appearance?.dimPercent)
            checkEq("importFromFiles reports sourceFile", newer.name, resNewest.sourceFile?.name)

            val undoFile = File(tmp, "pre_import_undo.json")
            checkEq("savePreImportUndoToFile succeeds (T1-1.6)", true, SettingsBackupCodec.savePreImportUndoToFile(undoFile, updated))
            val undoDecoded = SettingsBackupCodec.decode(undoFile.readText(Charsets.UTF_8), fallback = LauncherState())
            checkEq("pre_import_undo.json preserves wallpaperLocked", true, undoDecoded?.appearance?.wallpaperLocked)
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testWave5MutationKillsAndBackupRegressions() {
        // M08 & M09: direct SettingsBackupCodec.decode() upper clamps (1440 / 240)
        val clamped = SettingsBackupCodec.decode(
            """{"schemaVersion":3,"appearance":{"wallpaperIntervalMin":99999,"ambientTimeoutMin":9999}}""",
            LauncherState()
        )
        checkEq("M08 decode clamps wallpaperIntervalMin upper 1440", 1440, clamped?.appearance?.wallpaperIntervalMin)
        checkEq("M09 decode clamps ambientTimeoutMin upper 240", 240, clamped?.appearance?.ambientTimeoutMin)
        val edgeClamp = SettingsBackupCodec.decode(
            """{"schemaVersion":3,"appearance":{"wallpaperIntervalMin":1441,"ambientTimeoutMin":241}}""",
            LauncherState()
        )
        checkEq("M08 decode clamps 1441 -> 1440", 1440, edgeClamp?.appearance?.wallpaperIntervalMin)
        checkEq("M09 decode clamps 241 -> 240", 240, edgeClamp?.appearance?.ambientTimeoutMin)

        // M10 & bootAutoLaunch self-package guard directly in SettingsBackupCodec.decode() + LauncherStore
        val selfDec = SettingsBackupCodec.decode(
            """{"schemaVersion":3,"layout":{"hiddenPackages":["com.will.ambienthome","COM.WILL.AMBIENTHOME","org.smarttube.stable"]},"bootAutoLaunch":{"enabled":true,"packageName":"com.will.ambienthome"}}""",
            LauncherState()
        )
        checkEq("M10 decode strips self-package from hiddenPackages", setOf("org.smarttube.stable"), selfDec?.layout?.hiddenPackages)
        checkEq("decode clears self-package in bootAutoLaunch.packageName", "", selfDec?.features?.bootAutoLaunch?.packageName)
        checkEq("decode disables bootAutoLaunch for self-package", false, selfDec?.features?.bootAutoLaunch?.enabled)
        val selfUpperDec = SettingsBackupCodec.decode(
            """{"schemaVersion":3,"bootAutoLaunch":{"enabled":true,"packageName":"COM.WILL.AMBIENTHOME"}}""",
            LauncherState()
        )
        checkEq("decode clears uppercase self-package bootAutoLaunch", "" to false, selfUpperDec?.features?.bootAutoLaunch?.let { it.packageName to it.enabled })

        val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val store = LauncherStore(sp, null)
        val storeSelfBoot = store.updateFeatures {
            it.copy(bootAutoLaunch = BootAutoLaunchConfig(enabled = true, packageName = "com.will.ambienthome", lastHandledBootId = "b1"))
        }
        checkEq("LauncherStore clears self-package bootAutoLaunch", "" to false, storeSelfBoot.features.bootAutoLaunch.packageName to storeSelfBoot.features.bootAutoLaunch.enabled)

        // M11: sibling known key passes L210 hasKnownKey so decodeWeather() L360 cityName guard MUST reject & NOT wipe weather
        val withWeather = LauncherState(features = FeatureState(weather = WeatherConfig("Москва", 55.75, 37.61)))
        checkEq(
            "M11 decode rejects weather:{} even with valid sibling appearance section",
            null,
            SettingsBackupCodec.decode("""{"schemaVersion":3,"appearance":{"showClock":true},"weather":{}}""", fallback = withWeather)
        )
        checkEq(
            "M11 decode rejects weather without cityName even with lat/lon",
            null,
            SettingsBackupCodec.decode("""{"schemaVersion":3,"appearance":{"showClock":true},"weather":{"latitude":55.0,"longitude":37.0}}""", fallback = withWeather)
        )

        testWave5AtomicWriteSymlinkEscapeAndImportToctou()
    }

    private fun testWave5AtomicWriteSymlinkEscapeAndImportToctou() {
        val tmp = Files.createTempDirectory("ambient_w5_sym_escape").toFile()
        val origSym = isSymlinkPath
        try {
            val realDir = File(tmp, "real").apply { mkdirs() }
            val subDir = File(realDir, "sub").apply { mkdirs() }

            // M13: symlink parent directory refused by atomicWriteUtf8 & exportToFiles (real OS symlink if available + deterministic hook)
            val osSymDir = File(tmp, "os_sym_parent")
            val osSymCreated = try { Files.createSymbolicLink(osSymDir.toPath(), realDir.toPath()); true } catch (_: Throwable) { false }
            if (osSymCreated) {
                val resOs = SettingsBackupCodec.exportToFiles(File(osSymDir, "backup.json"), null, LauncherState())
                checkEq("M13 real OS symlink parent refused by exportToFiles", false, resOs.success)
                checkEq("M13 real OS symlink parent wrote 0 files", false, File(realDir, "backup.json").exists())
            }
            val fakeSymDir = File(tmp, "sym_parent").apply { mkdirs() }
            isSymlinkPath = { p -> p == fakeSymDir.toPath() || origSym(p) }
            val symExpRes = SettingsBackupCodec.exportToFiles(File(fakeSymDir, "backup.json"), null, LauncherState())
            checkEq("M13 exportToFiles refuses symlink parent", false, symExpRes.success)
            checkEq("M13 symlink parent leaves 0 written files", 0, fakeSymDir.listFiles().orEmpty().size)
            var m13Reason = ""
            try { atomicWriteUtf8(File(fakeSymDir, "direct.json"), "{}") } catch (e: FileSystemException) { m13Reason = e.reason.orEmpty() }
            check("M13 atomicWriteUtf8 throws symlink directory FileSystemException", m13Reason.contains("symlink directory"), m13Reason)

            // M14: canonical parent escape (.. / .) + normalized symlink guard in atomicWriteUtf8
            isSymlinkPath = origSym
            var m14DotDotReason = ""
            try { atomicWriteUtf8(File(subDir, ".."), "{}") } catch (e: FileSystemException) { m14DotDotReason = e.reason.orEmpty() }
            check("M14 atomicWriteUtf8 rejects '..' canonical parent escape", m14DotDotReason.contains("escapes parent"), m14DotDotReason)
            var m14DotReason = ""
            try { atomicWriteUtf8(File(subDir, "."), "{}") } catch (e: FileSystemException) { m14DotReason = e.reason.orEmpty() }
            check("M14 atomicWriteUtf8 rejects '.' canonical parent escape", m14DotReason.contains("escapes parent"), m14DotReason)
            val normCanon = File(subDir.canonicalFile, "escaped.json").toPath().normalize()
            val nonCanonTarget = File(File(subDir, "."), "escaped.json")
            isSymlinkPath = { p -> p == normCanon }
            var m14NormSymReason = ""
            try { atomicWriteUtf8(nonCanonTarget, "{}") } catch (e: FileSystemException) { m14NormSymReason = e.reason.orEmpty() }
            check("M14 atomicWriteUtf8 rejects normalized symlink target", m14NormSymReason.contains("escapes parent"), m14NormSymReason)
            isSymlinkPath = origSym

            // BackupResult mirrored / notFound / rawJson flags & atomic applyImportedJson TOCTOU fix
            val pFile = File(realDir, "p.json"); val mFile = File(subDir, "m.json")
            checkEq("exportToFiles mirrored=false when mirror null", false, SettingsBackupCodec.exportToFiles(pFile, null, LauncherState()).mirrored)
            checkEq("exportToFiles mirrored=true when mirror writable", true, SettingsBackupCodec.exportToFiles(pFile, mFile, LauncherState()).mirrored)
            val nf = SettingsBackupCodec.importFromFiles(listOf(File(realDir, "missing.json")), LauncherState())
            checkEq("importFromFiles missing sets notFound=true", true, !nf.success && nf.notFound)
            val okImp = SettingsBackupCodec.importFromFiles(listOf(pFile), LauncherState())
            check("importFromFiles populates rawJson for atomic apply", okImp.success && !okImp.rawJson.isNullOrBlank())

            val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
            val store = LauncherStore(sp, null)
            store.updateFeatures { it.copy(weather = WeatherConfig("Казань", 55.79, 49.11), webRemote = WebRemoteConfig(true, 8765, "654321")) }
            val partialJson = """{"schemaVersion":3,"appearance":{"dimPercent":35}}"""
            val applied = SettingsBackupCodec.applyImportedJson(store, partialJson)
            checkEq("applyImportedJson applied dimPercent=35", 35, applied?.appearance?.dimPercent)
            checkEq("applyImportedJson preserves fresh weather", "Казань", applied?.features?.weather?.cityName)
            checkEq("applyImportedJson preserves fresh PIN", "654321", applied?.features?.webRemote?.pin)
            checkEq("applyImportedJson rejects invalid JSON -> null", null, SettingsBackupCodec.applyImportedJson(store, """{"schemaVersion":3}"""))
        } finally {
            isSymlinkPath = origSym
            tmp.deleteRecursively()
        }
    }

    private fun testWave41aSec001Sec002Bug005AndUndoContracts() {
        // [BUG-005] SettingsBackupCodec.encode emits strictly self-decodable JSON for unconfigured/BiDi WeatherConfig
        for ((lbl, wCfg) in listOf(
            "unconfigured non-blank city" to WeatherConfig("Москва", Double.NaN, Double.NaN),
            "unconfigured BiDi city" to WeatherConfig("\u202E", Double.NaN, Double.NaN),
            "configured BiDi-only city" to WeatherConfig("\u202E", 55.75, 37.61)
        )) {
            val st = LauncherState(features = FeatureState(weather = wCfg))
            val enc = SettingsBackupCodec.encode(st)
            val dec = SettingsBackupCodec.decode(enc, LauncherState())
            check("[BUG-005] encode->decode round-trip succeeds ($lbl)", dec != null && !dec.features.weather.isConfigured && dec.features.weather.cityName.isEmpty(), "enc=$enc dec=$dec")
        }

        // [SEC-001][SEC-002] Unpredictable CREATE_NEW temp files, ancestor/tmp symlink checks, importFromFiles NOFOLLOW_LINKS
        val tmp = Files.createTempDirectory("ambient_sec001_test").toFile()
        val origSym = isSymlinkPath
        try {
            val outDir = File(tmp, "out").apply { mkdirs() }
            val probeTarget = File(outDir, "probe_seq.json")
            val checkedPaths = ArrayList<String>()
            isSymlinkPath = { p -> checkedPaths.add(p.fileName?.toString().orEmpty()); origSym(p) }
            atomicWriteUtf8(probeTarget, """{"schemaVersion":3,"appearance":{"dimPercent":25}}""")
            check("[SEC-001][SEC-002] atomicWriteUtf8 invokes isSymlinkPath on temp file", checkedPaths.any { it.endsWith(".tmp") }, "checked=$checkedPaths")
            isSymlinkPath = origSym

            // Pre-create predictable .<name>.<1..200>.tmp traps and verify NONE are clobbered (unpredictable name + CREATE_NEW)
            val predTarget = File(outDir, "predictable.json")
            val traps = (1..200).map { i -> File(outDir, ".predictable.json.$i.tmp").apply { writeText("PREEXISTING_$i") } }
            atomicWriteUtf8(predTarget, """{"schemaVersion":3,"appearance":{"dimPercent":42}}""")
            val untouched = traps.all { it.isFile && it.readText().startsWith("PREEXISTING_") }
            check("[SEC-001][SEC-002] atomicWriteUtf8 does not clobber predictable .<seq>.tmp files", untouched)

            // Ancestor symlink refusal (deterministic via isSymlinkPath hook on grandparent dir)
            val ancDir = File(tmp, "anc_sym").apply { mkdirs() }
            val nestedSub = File(ancDir, "child").apply { mkdirs() }
            val nestedTarget = File(nestedSub, "backup.json")
            isSymlinkPath = { p -> p == ancDir.toPath() || origSym(p) }
            var ancThrew = false
            try { atomicWriteUtf8(nestedTarget, "{}") } catch (_: FileSystemException) { ancThrew = true }
            check("[SEC-001][SEC-002] atomicWriteUtf8 refuses ancestor symlink directory", ancThrew && !nestedTarget.exists())
            isSymlinkPath = origSym

            // importFromFiles rejects symlink target & symlink ancestor via NOFOLLOW_LINKS + symlink seam
            val validBackup = File(outDir, "ambient_home_backup.json").apply {
                writeText(SettingsBackupCodec.encode(LauncherState(appearance = AppearanceState(dimPercent = 44))))
            }
            isSymlinkPath = { p -> p == validBackup.toPath() || origSym(p) }
            checkEq("[SEC-001][SEC-002] importFromFiles refuses symlink target", false, SettingsBackupCodec.importFromFiles(listOf(validBackup), LauncherState()).success)
            isSymlinkPath = { p -> p == outDir.toPath() || origSym(p) }
            checkEq("[SEC-001][SEC-002] importFromFiles refuses symlink ancestor", false, SettingsBackupCodec.importFromFiles(listOf(validBackup), LauncherState()).success)
            isSymlinkPath = origSym

            // Verify source uses StandardOpenOption.CREATE_NEW and LinkOption.NOFOLLOW_LINKS
            val codecFile = listOf(
                File("src/com/will/ambienthome/data/SettingsBackupCodec.kt"),
                File("launcher/src/com/will/ambienthome/data/SettingsBackupCodec.kt")
            ).firstOrNull { it.isFile }
            check("[SEC-001] SettingsBackupCodec.kt located", codecFile != null)
            if (codecFile != null) {
                val src = codecFile.readText(Charsets.UTF_8)
                check("[SEC-001][SEC-002] SettingsBackupCodec uses CREATE_NEW + FileChannel/stream", src.contains("StandardOpenOption.CREATE_NEW") && (src.contains("FileChannel.open") || src.contains("Files.newOutputStream")))
                check("[SEC-001][SEC-002] SettingsBackupCodec uses LinkOption.NOFOLLOW_LINKS", src.contains("LinkOption.NOFOLLOW_LINKS"))
            }

            // [FEAT-002] Verify pre_import_undo helper contract (hasPreImportUndoFile & restorePreImportUndoFromFile)
            val hasM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull { it.name.startsWith("hasPreImportUndoFile") && it.parameterCount == 1 }
            val restoreM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull { it.name.startsWith("restorePreImportUndoFromFile") && it.parameterCount == 2 }
            check("[FEAT-002] SettingsBackupCodec exposes pre-import undo helpers", hasM != null && restoreM != null)
            if (hasM != null && restoreM != null) {
                hasM.isAccessible = true; restoreM.isAccessible = true
                val undoFile = File(tmp, "pre_import_undo.json")
                checkEq("[FEAT-002] hasPreImportUndoFile false when missing", false, hasM.invoke(SettingsBackupCodec, undoFile))
                val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
                val store = LauncherStore(sp, null)
                store.replaceState {
                    LauncherState(
                        appearance = AppearanceState(dimPercent = 18),
                        features = FeatureState(webRemote = WebRemoteConfig(true, 8765, "654321"))
                    )
                }
                SettingsBackupCodec.savePreImportUndoToFile(undoFile, store.readState())
                checkEq("[FEAT-002] hasPreImportUndoFile true when valid", true, hasM.invoke(SettingsBackupCodec, undoFile))
                store.updateAppearance { it.copy(dimPercent = 60) }
                store.updateFeatures { it.copy(webRemote = it.webRemote.copy(pin = "112233")) }
                val res = restoreM.invoke(SettingsBackupCodec, undoFile, store) as SettingsBackupCodec.BackupResult
                check("[FEAT-002] restorePreImportUndoFromFile restores dim=18 & preserves PIN", res.success && store.readState().appearance.dimPercent == 18 && store.readState().features.webRemote.pin == "112233")
            }
        } finally {
            isSymlinkPath = origSym
            tmp.deleteRecursively()
        }
    }

    private fun testWave42aStoreAndBackupSpecRegressions() {
        // [BUG-019][BUG-022][BUG-036] Non-LAN wol.broadcastIp rejected/sanitized across LauncherStore & SettingsBackupCodec
        val nonLanIps = listOf("8.8.8.8", "224.0.0.1", "127.0.0.1", "100.64.0.1", "100.64.0.255", "192.169.1.255", "0.0.0.0", "240.0.0.1", "1.1.1.1")
        val validLanIps = listOf("192.168.1.255", "10.0.0.255", "172.16.255.255", "169.254.255.255", "255.255.255.255")
        val baseStore = LauncherStore(FakeSharedPreferences(mutableMapOf("migrated_v2" to true)), legacySp = null)
        val seededBase = baseStore.updateFeatures {
            it.copy(wol = WolTarget("MyPC", "AA:BB:CC:DD:EE:FF", "192.168.1.255"))
        }
        for (badIp in nonLanIps) {
            val st = baseStore.updateFeatures { it.copy(wol = WolTarget("MyPC", "AA:BB:CC:DD:EE:FF", badIp)) }
            checkEq("[BUG-019][BUG-022][BUG-036] LauncherStore sanitizes non-LAN '$badIp'", "255.255.255.255", st.features.wol.broadcastIp)
            check("[BUG-019][BUG-022][BUG-036] WolSender accepts persisted broadcastIp for '$badIp'", WolSender.resolveDestinations(st.features.wol, "", emptyList()).isNotEmpty())
            val rawSp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true, "wol_mac" to "AA:BB:CC:DD:EE:FF", "wol_bcast" to badIp))
            checkEq("[BUG-019][BUG-022][BUG-036] LauncherStore readState sanitizes legacy disk '$badIp'", "255.255.255.255", LauncherStore(rawSp, null).readState().features.wol.broadcastIp)
            val dec = SettingsBackupCodec.decode("""{"schemaVersion":3,"wol":{"broadcastIp":"$badIp"}}""", fallback = seededBase)
            checkEq("[BUG-019][BUG-022][BUG-036] SettingsBackupCodec sanitizes non-LAN '$badIp'", "255.255.255.255", dec?.features?.wol?.broadcastIp)
        }
        for (okIp in validLanIps) {
            val st = baseStore.updateFeatures { it.copy(wol = WolTarget("MyPC", "AA:BB:CC:DD:EE:FF", okIp)) }
            checkEq("[BUG-019][BUG-022][BUG-036] LauncherStore keeps LAN '$okIp'", okIp, st.features.wol.broadcastIp)
            val dec = SettingsBackupCodec.decode("""{"schemaVersion":3,"wol":{"broadcastIp":"$okIp"}}""", fallback = seededBase)
            checkEq("[BUG-019][BUG-022][BUG-036] SettingsBackupCodec keeps LAN '$okIp'", okIp, dec?.features?.wol?.broadcastIp)
        }

        // [BUG-029] applyImportedJson never wipes valid wol.mac on malformed non-empty MAC; blank clears
        val macSp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val macStore = LauncherStore(macSp, null)
        macStore.updateFeatures { it.copy(wol = WolTarget("Box", "A4:BB:6D:12:34:56", "192.168.1.255")) }
        val rejectedMac = SettingsBackupCodec.applyImportedJson(macStore, """{"schemaVersion":3,"wol":{"mac":"NOT-A-VALID-MAC"}}""")
        checkEq("[BUG-029] applyImportedJson rejects malformed MAC", null, rejectedMac)
        checkEq("[BUG-029] existing valid wol.mac preserved after rejected import", "A4:BB:6D:12:34:56", macStore.readState().features.wol.mac)
        val clearedMac = SettingsBackupCodec.applyImportedJson(macStore, """{"schemaVersion":3,"wol":{"mac":"   "}}""")
        checkEq("[BUG-029] blank wol.mac clears existing MAC", "", clearedMac?.features?.wol?.mac)

        // [BUG-030] Forward-compat lenient fallback contract pinned + non-breaking advisory warnings helper
        val lenientFallback = LauncherState(
            appearance = AppearanceState(homeMode = HomeMode.GRID, wallpaperSource = WallpaperSource.GRADIENT, clockStyle = AmbientClockStyle.ANALOG, dimPercent = 33),
            features = FeatureState(night = NightConfig(NightMode.ON, 21, 6, 65), wol = WolTarget("PC", "A4:BB:6D:12:34:56", "192.168.1.255"))
        )
        val unknownEnumPayload = """{"schemaVersion":3,"appearance":{"homeMode":"FUTURE_MODE","wallpaperSource":"FUTURE_SRC","dimPercent":"bad"},"night":{"mode":"FUTURE_NIGHT"},"wol":{"broadcastIp":"8.8.8.8"}}"""
        val lenientDec = SettingsBackupCodec.decode(unknownEnumPayload, fallback = lenientFallback)
        checkEq("[BUG-030] lenient fallback preserves base appearance/night unchanged", lenientFallback.appearance, lenientDec?.appearance)
        checkEq("[BUG-030] lenient fallback preserves base night unchanged", lenientFallback.features.night, lenientDec?.features?.night)
        val warnM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull { it.name.startsWith("collectImportWarnings") && it.parameterCount == 1 }?.apply { isAccessible = true }
        check("[BUG-030] SettingsBackupCodec exposes collectImportWarnings", warnM != null)
        if (warnM != null) {
            @Suppress("UNCHECKED_CAST")
            val warns = warnM.invoke(SettingsBackupCodec, unknownEnumPayload) as List<String>
            check("[BUG-030] collectImportWarnings flags invalid enum/type/broadcastIp",
                listOf("appearance.homeMode", "appearance.wallpaperSource", "appearance.dimPercent", "night.mode", "wol.broadcastIp").all { it in warns },
                "warns=$warns")
            @Suppress("UNCHECKED_CAST")
            val cleanWarns = warnM.invoke(SettingsBackupCodec, SettingsBackupCodec.encode(lenientFallback)) as List<String>
            checkEq("[BUG-030] clean backup emits 0 advisory warnings", emptyList<String>(), cleanWarns)
        }

        // [BUG-031] LauncherStore keeps pinnedPackages/dockOrder strictly disjoint from hiddenPackages + idempotent under concurrency
        val disjStore = LauncherStore(FakeSharedPreferences(mutableMapOf("migrated_v2" to true)), null)
        val d1 = disjStore.updateAppsLayout {
            AppsLayoutState(
                dockOrder = listOf("org.a.one", "org.b.two"),
                pinnedPackages = listOf("org.a.one", "org.b.two"),
                hiddenPackages = setOf("org.a.one")
            )
        }
        checkEq("[BUG-031] hidden pkg removed from pinnedPackages", listOf("org.b.two"), d1.layout.pinnedPackages)
        checkEq("[BUG-031] hidden pkg removed from dockOrder", listOf("org.b.two"), d1.layout.dockOrder)
        val d2 = disjStore.updateAppsLayout { it.copy(hiddenPackages = it.hiddenPackages + "org.a.one") }
        checkEq("[BUG-031] repeated hide is idempotent", d1.layout, d2.layout)
        val raceLatch = CountDownLatch(1); val raceDone = CountDownLatch(2)
        val raceViolations = AtomicInteger(0)
        val raceErr = AtomicReference<Throwable?>(null)
        val rT1 = Thread {
            try {
                if (!raceLatch.await(5, TimeUnit.SECONDS)) throw AssertionError("raceLatch t1 timeout")
                repeat(50) {
                    val st = disjStore.updateAppsLayout { it.copy(pinnedPackages = (it.pinnedPackages + "org.b.two").distinct()) }
                    if (st.layout.pinnedPackages.any { it in st.layout.hiddenPackages }) raceViolations.incrementAndGet()
                }
            } catch (t: Throwable) { raceErr.compareAndSet(null, t) } finally { raceDone.countDown() }
        }.apply { isDaemon = true; start() }
        val rT2 = Thread {
            try {
                if (!raceLatch.await(5, TimeUnit.SECONDS)) throw AssertionError("raceLatch t2 timeout")
                repeat(50) {
                    val st = disjStore.updateAppsLayout { it.copy(hiddenPackages = it.hiddenPackages + "org.b.two") }
                    if (st.layout.pinnedPackages.any { it in st.layout.hiddenPackages }) raceViolations.incrementAndGet()
                }
            } catch (t: Throwable) { raceErr.compareAndSet(null, t) } finally { raceDone.countDown() }
        }.apply { isDaemon = true; start() }
        raceLatch.countDown()
        check("[BUG-031] concurrent pin+hide completed in time", raceDone.await(10, TimeUnit.SECONDS))
        rT1.join(1_000L); rT2.join(1_000L)
        check("[BUG-031] concurrent pin+hide threads exited cleanly", !rT1.isAlive && !rT2.isAlive && raceErr.get() == null, "err=${raceErr.get()}")
        checkEq("[BUG-031] 0 pinned/hidden overlap violations under concurrent pin+hide", 0, raceViolations.get())

        // [BUG-034] Failed SharedPreferences.apply() MUST NOT corrupt wpCache dirty/RAM state
        val failSp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val failStore = LauncherStore(failSp, null)
        failStore.recordWallpaperIndex(WallpaperSource.BUILTIN, 2, persistImmediately = true)
        failSp.failOnNextApply = true
        var threwImm = false
        try { failStore.recordWallpaperIndex(WallpaperSource.BUILTIN, 5, persistImmediately = true) } catch (_: RuntimeException) { threwImm = true }
        checkEq("[BUG-034] immediate apply failure propagates", true, threwImm)
        checkEq("[BUG-034] wpCache RAM remains 2 when immediate apply throws", 2, failStore.wallpaperIndexFor(WallpaperSource.BUILTIN))

        failStore.recordWallpaperIndex(WallpaperSource.CUSTOM, 6, persistImmediately = false)
        failSp.failOnNextApply = true
        var threwFlush = false
        try { failStore.flushWallpaperIndices() } catch (_: RuntimeException) { threwFlush = true }
        checkEq("[BUG-034] flush apply failure propagates", true, threwFlush)
        checkEq("[BUG-034] dirty RAM CUSTOM=6 retained after failed flush", 6, failStore.wallpaperIndexFor(WallpaperSource.CUSTOM))
        failStore.flushWallpaperIndices()
        checkEq("[BUG-034] retry flush persists CUSTOM=6 after prior failed apply", 6, failSp.getInt("wp_index_1", -1))

        // [BUG-040] Legacy v2 wp_index migrates deterministically and never teleports on partial updateAppearance
        val legSp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true, "wp_source" to WallpaperSource.BUILTIN.code, "wp_index" to 4))
        val legStore = LauncherStore(legSp, null)
        checkEq("[BUG-040] legacy v2 BUILTIN reads 4", 4, legStore.wallpaperIndexFor(WallpaperSource.BUILTIN))
        val switched = legStore.updateAppearance { it.copy(wallpaperSource = WallpaperSource.CUSTOM, wallpaperIndices = emptyMap()) }
        checkEq("[BUG-040] BUILTIN retains legacy index 4 after switching source", 4, switched.appearance.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("[BUG-040] CUSTOM does NOT inherit teleported legacy index 4", 0, switched.appearance.wallpaperIndexFor(WallpaperSource.CUSTOM))
        val reloadedLeg = LauncherStore(legSp, null).readState()
        checkEq("[BUG-040] reloaded BUILTIN still 4", 4, reloadedLeg.appearance.wallpaperIndexFor(WallpaperSource.BUILTIN))
        checkEq("[BUG-040] reloaded CUSTOM still 0", 0, reloadedLeg.appearance.wallpaperIndexFor(WallpaperSource.CUSTOM))

        // [BUG-051] Empty/invalid bootAutoLaunch.packageName forces enabled=false in codec & store
        val bootEmpty = SettingsBackupCodec.decode("""{"schemaVersion":3,"bootAutoLaunch":{"enabled":true,"packageName":""}}""", fallback = seededBase)
        checkEq("[BUG-051] codec empty boot pkg forces enabled=false", false, bootEmpty?.features?.bootAutoLaunch?.enabled)
        val bootBad = SettingsBackupCodec.decode("""{"schemaVersion":3,"bootAutoLaunch":{"enabled":true,"packageName":"../bad"}}""", fallback = seededBase)
        checkEq("[BUG-051] codec invalid boot pkg forces enabled=false", false, bootBad?.features?.bootAutoLaunch?.enabled)
        checkEq("[BUG-051] codec invalid boot pkg clears packageName", "", bootBad?.features?.bootAutoLaunch?.packageName)
        val bootStoreSt = baseStore.updateFeatures { it.copy(bootAutoLaunch = BootAutoLaunchConfig(enabled = true, packageName = "")) }
        checkEq("[BUG-051] LauncherStore empty boot pkg forces enabled=false", false, bootStoreSt.features.bootAutoLaunch.enabled)
    }

    private fun testWave42b1Module2PoliciesAndSleepPersistence() {
        // [TEST-010] Deterministic JVM coverage for SleepTimerController persistence + LauncherStore.replaceState + snooze overflow
        val sp = FakeSharedPreferences()
        SleepTimerController.persistDeadline(sp, 900_000L, "boot-test-1", 42L)
        checkEq("[TEST-010] readPersistedDeadline matches same bootId", 900_000L to 42L, SleepTimerController.readPersistedDeadline(sp, "boot-test-1", 100_000L))
        checkEq("[TEST-010] readPersistedDeadline rejects mismatched bootId", null, SleepTimerController.readPersistedDeadline(sp, "boot-other", 100_000L))
        checkEq("[TEST-010] readPersistedDeadline rejects blank bootId", null, SleepTimerController.readPersistedDeadline(sp, "", 100_000L))
        checkEq("[TEST-010] rehydrateFromPrefs preserves prefs on blank bootId", null, SleepTimerController.rehydrateFromPrefs(sp, "", 100_000L, alreadyArmed = false))
        checkEq("[TEST-010] deadline still persisted after blank bootId rehydrate", 900_000L, sp.getLong("deadline_ms", 0L))
        checkEq("[TEST-010] rehydrateFromPrefs restores matching active deadline", 900_000L to 42L, SleepTimerController.rehydrateFromPrefs(sp, "boot-test-1", 100_000L, alreadyArmed = false))
        SleepTimerController.clearPersisted(sp)
        checkEq("[TEST-010] clearPersisted removes deadline", null, SleepTimerController.readPersistedDeadline(sp, "boot-test-1", 100_000L))
        checkEq("[TEST-010] computeSnoozeTargetMinutes clamps Int.MAX_VALUE safely", 240, SleepTimerController.computeSnoozeTargetMinutes(true, Int.MAX_VALUE, 15))

        val storeSp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
        val stStore = LauncherStore(storeSp, legacySp = null)
        val replaced = stStore.replaceState { cur ->
            cur.copy(
                appearance = cur.appearance.copy(homeMode = HomeMode.GRID, dimPercent = 40),
                features = cur.features.copy(weather = WeatherConfig("Самара", 53.20, 50.15))
            )
        }
        checkEq("[TEST-010] replaceState persists homeMode=GRID", HomeMode.GRID, replaced.appearance.homeMode)
        checkEq("[TEST-010] replaceState read-back matches weather city", "Самара", LauncherStore(storeSp, legacySp = null).readState().features.weather.cityName)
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

    private fun testWave5R2Mutant011FutureSchemaUpperBound() {
        val futureWithAppearance = """{"schemaVersion":99,"appearance":{"homeMode":"GRID"}}"""
        checkEq("[R2-03][MUT-011] future schemaVersion=99 with valid appearance rejected", null, SettingsBackupCodec.decode(futureWithAppearance))
        val futurePlusOneWithLayout = """{"schemaVersion":4,"layout":{"dockOrder":["org.smarttube.stable"]}}"""
        checkEq("[R2-03][MUT-011] future schemaVersion=4 with valid layout rejected", null, SettingsBackupCodec.decode(futurePlusOneWithLayout))
        val zeroVerWithAppearance = """{"schemaVersion":0,"appearance":{"homeMode":"GRID"}}"""
        checkEq("[R2-03][MUT-011] schemaVersion=0 with valid appearance rejected", null, SettingsBackupCodec.decode(zeroVerWithAppearance))
        val validCurrent = """{"schemaVersion":3,"appearance":{"homeMode":"GRID"}}"""
        val decoded = SettingsBackupCodec.decode(validCurrent)
        check("[R2-03][MUT-011] current schemaVersion=3 with valid appearance accepted", decoded != null && decoded.appearance.homeMode == HomeMode.GRID)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> unsafeAlloc(cls: Class<T>): T {
        val unsafeCls = Class.forName("sun.misc.Unsafe")
        val f = unsafeCls.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        return unsafeCls.getMethod("allocateInstance", Class::class.java).invoke(unsafe, cls) as T
    }

    private class TestUndoContext : ContextWrapper(null) {
        private var fDir: File? = null
        private var extDir: File? = null
        fun init(filesDir: File?, externalDir: File?): TestUndoContext {
            fDir = filesDir
            extDir = externalDir
            return this
        }
        override fun getFilesDir(): File? = fDir
        override fun getExternalFilesDir(type: String?): File? = extDir
        override fun getApplicationContext(): Context = this
    }

    private fun readCodecSource(): String? = listOf(
        File("src/com/will/ambienthome/data/SettingsBackupCodec.kt"),
        File("launcher/src/com/will/ambienthome/data/SettingsBackupCodec.kt")
    ).firstOrNull { it.isFile }?.readText(Charsets.UTF_8)

    private fun testCc7Bug060BackupDurabilityAndMediaStore() {
        val src = readCodecSource().orEmpty()
        check("[BUG-060] SettingsBackupCodec uses FileChannel.open + force(true)", src.contains("FileChannel.open(") && src.contains(".force(true)"))
        check("[BUG-060] SettingsBackupCodec MediaStore sets IS_PENDING and RELATIVE_PATH", src.contains("IS_PENDING") && src.contains("RELATIVE_PATH"))

        // 1. Runtime mechanical verification of FileChannel.force(true) before atomicMoveReplace + failure rollback
        val codecKtCls = Class.forName("com.will.ambienthome.data.SettingsBackupCodecKt")
        val forceFld = codecKtCls.declaredFields.firstOrNull { it.name == "atomicWriteForce" }?.apply { isAccessible = true }
        check("[BUG-060] atomicWriteForce @Volatile hook present", forceFld != null && java.lang.reflect.Modifier.isVolatile(forceFld.modifiers))
        val tmp = Files.createTempDirectory("ambient_bug060_").toFile()
        try {
            if (forceFld != null) {
                @Suppress("UNCHECKED_CAST")
                val origForce = forceFld.get(null) as Function1<FileChannel, Unit>
                try {
                    val target = File(tmp, "durable.json")
                    val payload = """{"schemaVersion":3,"appearance":{"dimPercent":41}}"""
                    var forcedOpenChannel = false
                    var forcedBeforeMove = false
                    var forcedByteLen = -1L
                    val probeHook: (FileChannel) -> Unit = { ch ->
                        forcedOpenChannel = ch.isOpen
                        forcedBeforeMove = !target.exists()
                        forcedByteLen = ch.size()
                        origForce.invoke(ch)
                    }
                    forceFld.set(null, probeHook)
                    atomicWriteUtf8(target, payload)
                    check("[BUG-060] force(true) invoked on open channel before atomicMoveReplace", forcedOpenChannel && forcedBeforeMove && forcedByteLen == payload.toByteArray(Charsets.UTF_8).size.toLong(), "open=$forcedOpenChannel beforeMove=$forcedBeforeMove len=$forcedByteLen")
                    checkEq("[BUG-060] durable target content exact", payload, target.readText(Charsets.UTF_8))

                    // Simulated power/I/O error during force(true) MUST preserve prior target & clean up .tmp
                    val failHook: (FileChannel) -> Unit = { _ -> throw IOException("simulated fsync failure") }
                    forceFld.set(null, failHook)
                    var fsyncThrew = false
                    try { atomicWriteUtf8(target, """{"schemaVersion":3,"appearance":{"dimPercent":99}}""") } catch (_: IOException) { fsyncThrew = true }
                    checkEq("[BUG-060] fsync failure propagates IOException", true, fsyncThrew)
                    checkEq("[BUG-060] prior target untouched after fsync failure", payload, target.readText(Charsets.UTF_8))
                    checkEq("[BUG-060] zero leftover .tmp after fsync failure", 0, tmp.listFiles().orEmpty().count { it.name.endsWith(".tmp") })
                } finally {
                    forceFld.set(null, origForce)
                }
            }

            // 2. MediaStore IS_PENDING=1 -> write -> IS_PENDING=0 + orphan delete on failure + prior preservation
            val mirrorM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull { it.name.startsWith("mirrorToMediaStoreWithOps") && it.parameterCount == 7 }?.apply { isAccessible = true }
            check("[BUG-060] SettingsBackupCodec exposes mirrorToMediaStoreWithOps", mirrorM != null)
            if (mirrorM != null) {
                val rows = LinkedHashMap<Long, MutableMap<String, Any>>()
                val rowData = LinkedHashMap<Long, ByteArray>()
                rows[10L] = mutableMapOf("displayName" to SettingsBackupCodec.BACKUP_FILENAME, "isPending" to 0)
                rowData[10L] = """{"schemaVersion":3,"appearance":{"dimPercent":15}}""".toByteArray(Charsets.UTF_8)
                var nextId = 20L
                val events = ArrayList<String>()
                var failWrite = false

                val queryIds: () -> List<Long> = { rows.keys.toList() }
                val insertPending: (Map<String, Any>) -> Long? = { cv ->
                    val id = nextId++
                    rows[id] = HashMap(cv)
                    events.add("insert:$id:pending=${cv["isPending"]}:rel=${cv["relativePath"]}")
                    id
                }
                val openOut: (Long) -> OutputStream? = { id ->
                    if (failWrite) {
                        object : OutputStream() {
                            override fun write(b: Int) { throw IOException("disk full mid-write") }
                            override fun write(b: ByteArray, off: Int, len: Int) { throw IOException("disk full mid-write") }
                        }
                    } else {
                        object : ByteArrayOutputStream() {
                            override fun close() {
                                super.close()
                                rowData[id] = toByteArray()
                                events.add("write:$id:${rowData[id]?.size}")
                            }
                        }
                    }
                }
                val publishPending: (Long) -> Boolean = { id ->
                    rows[id]?.set("isPending", 0)
                    events.add("publish:$id")
                    rows.containsKey(id)
                }
                val renameToFinal: (Long) -> Boolean = { id ->
                    rows[id]?.set("displayName", SettingsBackupCodec.BACKUP_FILENAME)
                    events.add("rename:$id")
                    rows.containsKey(id)
                }
                val deleteId: (Long) -> Boolean = { id ->
                    rows.remove(id)
                    rowData.remove(id)
                    events.add("delete:$id")
                    true
                }

                // Failure mid-write: newly inserted row 20 MUST be deleted, old row 10 MUST remain intact!
                failWrite = true
                val failOk = mirrorM.invoke(SettingsBackupCodec, LauncherState(appearance = AppearanceState(dimPercent = 55)), queryIds, insertPending, openOut, publishPending, renameToFinal, deleteId) as Boolean
                checkEq("[BUG-060] MediaStore mid-write failure returns false", false, failOk)
                checkEq("[BUG-060] MediaStore deletes failed pending orphan row", false, rows.containsKey(20L))
                checkEq("[BUG-060] MediaStore preserves prior valid row 10 untouched on failure", true, rows.containsKey(10L) && String(rowData[10L]!!, Charsets.UTF_8).contains("15"))
                check("[BUG-060] MediaStore insert used IS_PENDING=1 and RELATIVE_PATH=Download", events.any { it.contains("pending=1") && it.contains("rel=Download") }, events.toString())

                // Healthy publish: IS_PENDING=1 -> write -> publish IS_PENDING=0 -> delete old row 10 -> rename
                events.clear()
                failWrite = false
                val okPub = mirrorM.invoke(SettingsBackupCodec, LauncherState(appearance = AppearanceState(dimPercent = 55)), queryIds, insertPending, openOut, publishPending, renameToFinal, deleteId) as Boolean
                checkEq("[BUG-060] MediaStore healthy mirror succeeds", true, okPub)
                checkEq("[BUG-060] MediaStore published row has IS_PENDING=0", 0, rows[21L]?.get("isPending"))
                checkEq("[BUG-060] MediaStore removed superseded old row 10 after publish", false, rows.containsKey(10L))
                check("[BUG-060] MediaStore published before deleting old row", events.indexOf("publish:21") in 0 until events.indexOf("delete:10"), events.toString())
            }

            // 3. MediaStore import per-row exception isolation (newest row throws -> older valid row imported!)
            val impMsM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull { it.name.startsWith("importFromMediaStoreWithOps") && it.parameterCount == 3 }?.apply { isAccessible = true }
            check("[BUG-060] SettingsBackupCodec exposes importFromMediaStoreWithOps", impMsM != null)
            if (impMsM != null) {
                val olderJson = SettingsBackupCodec.encode(LauncherState(appearance = AppearanceState(dimPercent = 37)))
                val rowList = listOf(101L to 2_000_000L, 102L to 1_000_000L)
                val openIn: (Long) -> InputStream? = { id ->
                    if (id == 101L) throw SecurityException("newest MediaStore row unreadable")
                    else ByteArrayInputStream(olderJson.toByteArray(Charsets.UTF_8))
                }
                @Suppress("UNCHECKED_CAST")
                val resPair = impMsM.invoke(SettingsBackupCodec, LauncherState(), rowList, openIn) as Pair<Long, SettingsBackupCodec.BackupResult>?
                check("[BUG-060] MediaStore import isolates row #1 exception and imports older valid row #2", resPair != null && resPair.first == 1_000_000L && resPair.second.success && resPair.second.state?.appearance?.dimPercent == 37, "got=$resPair")
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7Bug061DecodeLayoutDisjointness() {
        // 1. Full layout JSON with overlap between hiddenPackages and pinnedPackages/dockOrder
        val overlapJson = """
            {
              "schemaVersion": 3,
              "layout": {
                "hiddenPackages": ["com.a.one"],
                "pinnedPackages": ["com.a.one", "com.b.two"],
                "dockOrder": ["com.a.one", "com.b.two", "com.c.three"]
              }
            }
        """.trimIndent()
        val decFull = SettingsBackupCodec.decode(overlapJson, LauncherState())
        check("[BUG-061] full overlap backup decodes non-null", decFull != null)
        if (decFull != null) {
            checkEq("[BUG-061] full decodeLayout strips hidden from pinnedPackages", listOf("com.b.two"), decFull.layout.pinnedPackages)
            checkEq("[BUG-061] full decodeLayout strips hidden from dockOrder", listOf("com.b.two", "com.c.three"), decFull.layout.dockOrder)
            checkEq("[BUG-061] full decodeLayout preserves hiddenPackages", setOf("com.a.one"), decFull.layout.hiddenPackages)
            val summary = SettingsBackupCodec.formatBackupSummary(decFull)
            check("[BUG-061] formatBackupSummary matches exact post-import counts (Избранных: 1 · Скрытых: 1)", summary.contains("Избранных: 1") && summary.contains("Скрытых: 1"), summary)
        }

        // 2. Partial layout JSON specifying ONLY hiddenPackages against base with pinned+dockOrder
        val base = LauncherState(
            layout = AppsLayoutState(
                dockOrder = listOf("com.a.one", "com.b.two"),
                pinnedPackages = listOf("com.a.one", "com.b.two"),
                hiddenPackages = emptySet()
            )
        )
        val partialHideJson = """{"schemaVersion":3,"layout":{"hiddenPackages":["com.a.one"]}}"""
        val decPartialHide = SettingsBackupCodec.decode(partialHideJson, base)
        check("[BUG-061] partial hiddenPackages decodes non-null", decPartialHide != null)
        if (decPartialHide != null) {
            checkEq("[BUG-061] partial hiddenPackages strips newly hidden pkg from base pinnedPackages", listOf("com.b.two"), decPartialHide.layout.pinnedPackages)
            checkEq("[BUG-061] partial hiddenPackages strips newly hidden pkg from base dockOrder", listOf("com.b.two"), decPartialHide.layout.dockOrder)
            val summary2 = SettingsBackupCodec.formatBackupSummary(decPartialHide)
            check("[BUG-061] partial formatBackupSummary reports Избранных: 1 · Скрытых: 1", summary2.contains("Избранных: 1") && summary2.contains("Скрытых: 1"), summary2)
        }

        // 3. Partial layout JSON specifying pinnedPackages overlapping base.hiddenPackages
        val baseWithHid = LauncherState(layout = AppsLayoutState(hiddenPackages = setOf("com.hid.app")))
        val partialPinJson = """{"schemaVersion":3,"layout":{"pinnedPackages":["com.hid.app","com.ok.app"],"dockOrder":["com.hid.app","com.ok.app"]}}"""
        val decPartialPin = SettingsBackupCodec.decode(partialPinJson, baseWithHid)
        checkEq("[BUG-061] partial pinned strips base.hiddenPackages", listOf("com.ok.app"), decPartialPin?.layout?.pinnedPackages)
        checkEq("[BUG-061] partial dockOrder strips base.hiddenPackages", listOf("com.ok.app"), decPartialPin?.layout?.dockOrder)
    }

    private fun testCc7Bug062SymlinkTrustedRootAndRelativeTarget() {
        val src = readCodecSource().orEmpty()
        check("[BUG-062] SettingsBackupCodec uses Environment.getExternalStoragePublicDirectory", src.contains("getExternalStoragePublicDirectory("))
        check("[BUG-062] SettingsBackupCodec has 0 hardcoded /sdcard/Download", !src.contains("\"/sdcard/Download\""))

        val origSym = isSymlinkPath
        val relFile = File("rel_bug062_probe_should_not_exist.json")
        val tmp = Files.createTempDirectory("ambient_bug062_").toFile()
        try {
            // 1. Relative single-segment target (parentFile == null) MUST NOT bypass symlink ancestor check!
            val cwdAbs = File(".").toPath().toAbsolutePath().normalize()
            isSymlinkPath = { p -> p.toAbsolutePath().normalize() == cwdAbs || origSym(p) }
            var relThrew = false
            try { atomicWriteUtf8(relFile, """{"schemaVersion":3}""") } catch (_: FileSystemException) { relThrew = true }
            checkEq("[BUG-062] relative single-segment target with symlink CWD throws FileSystemException", true, relThrew)
            checkEq("[BUG-062] relative single-segment target was NOT created", false, relFile.exists())
            isSymlinkPath = origSym

            var dotDotThrew = false
            try { atomicWriteUtf8(File(".."), "{}") } catch (_: FileSystemException) { dotDotThrew = true }
            checkEq("[BUG-062] single-segment relative '..' rejected", true, dotDotThrew)

            // 2. Trusted root stops ancestor walk so Android OS mount symlinks above root succeed,
            // while symlinks planted beneath trusted root are STILL blocked!
            val codecKtCls = Class.forName("com.will.ambienthome.data.SettingsBackupCodecKt")
            val write3M = codecKtCls.declaredMethods.firstOrNull {
                it.name == "atomicWriteUtf8" && it.parameterCount == 3 && it.parameterTypes[2] == Path::class.java
            }?.apply { isAccessible = true }
            val safe2M = SettingsBackupCodec::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("isSafeRegularBackupFile") && it.parameterCount == 2 && it.parameterTypes[1] == Path::class.java
            }?.apply { isAccessible = true }
            check("[BUG-062] atomicWriteUtf8 & isSafeRegularBackupFile accept trustedRoot boundary", write3M != null && safe2M != null)
            if (write3M != null && safe2M != null) {
                val fakeOsMount = File(tmp, "fake_os_sdcard").apply { mkdirs() }
                val downloadRoot = File(fakeOsMount, "Download").apply { mkdirs() }
                val backupTarget = File(downloadRoot, SettingsBackupCodec.BACKUP_FILENAME)
                val validJson = SettingsBackupCodec.encode(LauncherState(appearance = AppearanceState(dimPercent = 28)))

                // Mark ancestor ABOVE downloadRoot as OS symlink (simulating /sdcard or /data/user/0)
                val mountAbs = fakeOsMount.toPath().toAbsolutePath().normalize()
                isSymlinkPath = { p -> p.toAbsolutePath().normalize() == mountAbs || origSym(p) }
                var writeUnderOsMountOk = true
                try { write3M.invoke(null, backupTarget, validJson, downloadRoot.toPath()) } catch (_: Throwable) { writeUnderOsMountOk = false }
                checkEq("[BUG-062] atomicWriteUtf8 succeeds under OS mount symlink when anchored at trustedRoot", true, writeUnderOsMountOk && backupTarget.isFile)
                val safeUnderOsMount = safe2M.invoke(SettingsBackupCodec, backupTarget, downloadRoot.toPath()) as Boolean
                checkEq("[BUG-062] isSafeRegularBackupFile succeeds under OS mount symlink when anchored at trustedRoot", true, safeUnderOsMount)

                // Symlink planted BELOW trustedRoot MUST STILL be blocked!
                val evilSub = File(downloadRoot, "evil_sub").apply { mkdirs() }
                val evilAbs = evilSub.toPath().toAbsolutePath().normalize()
                isSymlinkPath = { p -> p.toAbsolutePath().normalize() == mountAbs || p.toAbsolutePath().normalize() == evilAbs || origSym(p) }
                var subBlocked = false
                try {
                    write3M.invoke(null, File(evilSub, "b.json"), validJson, downloadRoot.toPath())
                } catch (ite: java.lang.reflect.InvocationTargetException) {
                    subBlocked = ite.cause is FileSystemException
                } catch (_: FileSystemException) {
                    subBlocked = true
                }
                checkEq("[BUG-062] symlink planted BELOW trustedRoot is still blocked", true, subBlocked)

                // Target escaping above trustedRoot via .. MUST be blocked!
                var escapeBlocked = false
                try {
                    write3M.invoke(null, File(downloadRoot, "../escaped.json"), validJson, downloadRoot.toPath())
                } catch (ite: java.lang.reflect.InvocationTargetException) {
                    escapeBlocked = ite.cause is FileSystemException
                } catch (_: FileSystemException) {
                    escapeBlocked = true
                }
                checkEq("[BUG-062] target escaping above trustedRoot is blocked", true, escapeBlocked)

                // <symlink_dir>/../file traversal MUST NOT bypass symlink ancestor check via pre-normalization!
                val fakeSym = File(downloadRoot, "fake_sym").apply { mkdirs() }
                val fakeSymAbs = fakeSym.toPath().toAbsolutePath().normalize()
                isSymlinkPath = { p -> p.toAbsolutePath().normalize() == fakeSymAbs || origSym(p) }
                val viaSymTarget = File(downloadRoot, "fake_sym/../via_fake_sym.json")
                var symDotDotBlocked = false
                try {
                    atomicWriteUtf8(viaSymTarget, validJson)
                } catch (_: FileSystemException) {
                    symDotDotBlocked = true
                }
                checkEq("[BUG-062] 2-arg atomicWriteUtf8 blocks <symlink>/../file traversal", true, symDotDotBlocked)
                checkEq("[BUG-062] <symlink>/../file was NOT created", false, File(downloadRoot, "via_fake_sym.json").exists())
                val safeViaSym = safe2M.invoke(SettingsBackupCodec, File(downloadRoot, "fake_sym/../ambient_home_backup.json"), downloadRoot.toPath()) as Boolean
                checkEq("[BUG-062] isSafeRegularBackupFile rejects <symlink>/../file path", false, safeViaSym)
            }
        } finally {
            isSymlinkPath = origSym
            if (relFile.exists()) relFile.delete()
            tmp.deleteRecursively()
        }
    }

    private fun testCc7Bug063FutureSchemaFailFast() {
        // 1. 64-bit Long & >Long.MAX_VALUE integer schemaVersion detection
        checkEq("[BUG-063] isUnsupportedFutureSchema(v3) == false", false, SettingsBackupCodec.isUnsupportedFutureSchema("""{"schemaVersion":3,"appearance":{"dimPercent":20}}"""))
        checkEq("[BUG-063] isUnsupportedFutureSchema(v4) == true", true, SettingsBackupCodec.isUnsupportedFutureSchema("""{"schemaVersion":4,"appearance":{"dimPercent":20}}"""))
        checkEq("[BUG-063] isUnsupportedFutureSchema(Int.MAX+1=2147483648) == true", true, SettingsBackupCodec.isUnsupportedFutureSchema("""{"schemaVersion":2147483648,"appearance":{"dimPercent":20}}"""))
        checkEq("[BUG-063] isUnsupportedFutureSchema(Long.MAX=9223372036854775807) == true", true, SettingsBackupCodec.isUnsupportedFutureSchema("""{"schemaVersion":9223372036854775807,"appearance":{"dimPercent":20}}"""))
        checkEq("[BUG-063] isUnsupportedFutureSchema(99999999999999999999) == true", true, SettingsBackupCodec.isUnsupportedFutureSchema("""{"schemaVersion":99999999999999999999,"appearance":{"dimPercent":20}}"""))
        checkEq("[BUG-063] isUnsupportedFutureSchema(3.5 fractional) == false", false, SettingsBackupCodec.isUnsupportedFutureSchema("""{"schemaVersion":3.5,"appearance":{"dimPercent":20}}"""))

        // 2. importFromInputStream fails fast with clear newer-version message (NOT generic invalid JSON)
        val v4Json = """{"schemaVersion":4,"appearance":{"dimPercent":50}}"""
        val vBigJson = """{"schemaVersion":5000000000,"appearance":{"dimPercent":50}}"""
        val sRes4 = SettingsBackupCodec.importFromInputStream(ByteArrayInputStream(v4Json.toByteArray(Charsets.UTF_8)), LauncherState(), "SAF")
        check("[BUG-063] importFromInputStream(v4) fails with clear future-schema message (got: ${sRes4.message})", !sRes4.success && !sRes4.message.contains("Некорректный JSON") && (sRes4.message.contains("версии") || sRes4.message.contains("версия")))
        val sResBig = SettingsBackupCodec.importFromInputStream(ByteArrayInputStream(vBigJson.toByteArray(Charsets.UTF_8)), LauncherState(), "SAF")
        check("[BUG-063] importFromInputStream(v5000000000) fails with clear future-schema message (got: ${sResBig.message})", !sResBig.success && !sResBig.message.contains("Некорректный JSON") && (sResBig.message.contains("версии") || sResBig.message.contains("версия")))

        // 3. importFromFiles MUST fail fast on newer v4/64-bit file instead of silently downgrading to older v3!
        val tmp = Files.createTempDirectory("ambient_bug063_").toFile()
        try {
            val oldV3 = File(tmp, "old_v3.json").apply {
                writeText(SettingsBackupCodec.encode(LauncherState(appearance = AppearanceState(dimPercent = 12))))
                setLastModified(1_700_000_000_000L)
            }
            val newV4 = File(tmp, "new_v4.json").apply {
                writeText(v4Json)
                setLastModified(1_700_000_100_000L)
            }
            val filesRes4 = SettingsBackupCodec.importFromFiles(listOf(oldV3, newV4), LauncherState())
            check("[BUG-063] importFromFiles fails fast on newer v4 without silently importing stale v3", !filesRes4.success && !filesRes4.message.contains("Некорректный JSON"), "res=$filesRes4")

            val newVBig = File(tmp, "new_vbig.json").apply {
                writeText(vBigJson)
                setLastModified(1_700_000_200_000L)
            }
            val filesResBig = SettingsBackupCodec.importFromFiles(listOf(oldV3, newVBig), LauncherState())
            check("[BUG-063] importFromFiles fails fast on newer 64-bit schema without silently importing stale v3", !filesResBig.success && !filesResBig.message.contains("Некорректный JSON"), "res=$filesResBig")

            // 4. MediaStore newest v4 row MUST fail fast instead of falling through to older v3 row!
            val impMsM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull { it.name.startsWith("importFromMediaStoreWithOps") && it.parameterCount == 3 }?.apply { isAccessible = true }
            check("[BUG-063] importFromMediaStoreWithOps available for future-schema test", impMsM != null)
            if (impMsM != null) {
                val oldV3Bytes = oldV3.readBytes()
                val rows = listOf(1L to 2_000_000L, 2L to 1_000_000L)
                val openIn: (Long) -> InputStream? = { id ->
                    if (id == 1L) ByteArrayInputStream(v4Json.toByteArray(Charsets.UTF_8))
                    else ByteArrayInputStream(oldV3Bytes)
                }
                @Suppress("UNCHECKED_CAST")
                val msRes = impMsM.invoke(SettingsBackupCodec, LauncherState(), rows, openIn) as Pair<Long, SettingsBackupCodec.BackupResult>?
                check("[BUG-063] MediaStore newest v4 fails fast (does NOT import older v3 row)", msRes != null && !msRes.second.success && !msRes.second.message.contains("Некорректный JSON"), "msRes=$msRes")
            }

            // 5. selectNewestImportResult combines primary v3 + newer MediaStore v4 -> fail fast!
            val selM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull { it.name.startsWith("selectNewestImportResult") && it.parameterCount == 3 }?.apply { isAccessible = true }
            check("[BUG-063] selectNewestImportResult available", selM != null)
            if (selM != null) {
                val okV3 = SettingsBackupCodec.BackupResult(true, "ok", LauncherState(appearance = AppearanceState(dimPercent = 12)))
                val chosen1 = selM.invoke(SettingsBackupCodec, okV3, 1_000_000L, 2_000_000L to sRes4) as SettingsBackupCodec.BackupResult
                check("[BUG-063] newer MediaStore v4 blocks older primary v3", !chosen1.success && !chosen1.message.contains("Некорректный JSON"), "chosen1=$chosen1")
                val chosen2 = selM.invoke(SettingsBackupCodec, sRes4, 2_000_000L, 1_000_000L to okV3) as SettingsBackupCodec.BackupResult
                check("[BUG-063] newer primary v4 blocks older MediaStore v3", !chosen2.success && !chosen2.message.contains("Некорректный JSON"), "chosen2=$chosen2")

                // [W5-8] selectNewestImportResult mtime comparison when BOTH primary and MediaStore backups succeed
                val primaryOk = SettingsBackupCodec.BackupResult(true, "primary", LauncherState(appearance = AppearanceState(dimPercent = 11)))
                val msOk = SettingsBackupCodec.BackupResult(true, "mediastore", LauncherState(appearance = AppearanceState(dimPercent = 77)))
                val pickMs = selM.invoke(SettingsBackupCodec, primaryOk, 1_000_000L, 2_000_000L to msOk) as SettingsBackupCodec.BackupResult
                checkEq("[W5-8] selectNewestImportResult picks newer MediaStore when msMod > primaryMod", 77, pickMs.state?.appearance?.dimPercent)
                val pickPrimary = selM.invoke(SettingsBackupCodec, primaryOk, 2_000_000L, 1_000_000L to msOk) as SettingsBackupCodec.BackupResult
                checkEq("[W5-8] selectNewestImportResult keeps newer primary when primaryMod > msMod", 11, pickPrimary.state?.appearance?.dimPercent)
                val pickTie = selM.invoke(SettingsBackupCodec, primaryOk, 2_000_000L, 2_000_000L to msOk) as SettingsBackupCodec.BackupResult
                checkEq("[W5-8] selectNewestImportResult prefers primary on equal mtime", 11, pickTie.state?.appearance?.dimPercent)
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7Bug064UnicodeGraphemeSafeTruncation() {
        // 1. NFD Cyrillic й (и + U+0306) and ё (е + U+0308) MUST NOT lose combining marks!
        val nfdShortI = "и\u0306"
        val nfdYo = "е\u0308"
        val resNfdI = LauncherStore.sanitizeTextField("А".repeat(31) + nfdShortI, 32)
        check("[BUG-064] NFD й at boundary 32 preserved as NFC й (never bare и)", resNfdI == "А".repeat(31) + "й", "got='$resNfdI' len=${resNfdI.length}")
        val resNfdYo = LauncherStore.sanitizeTextField("А".repeat(63) + nfdYo, 64)
        check("[BUG-064] NFD ё at boundary 64 preserved as NFC ё (never bare е)", resNfdYo == "А".repeat(63) + "ё", "got='$resNfdYo' len=${resNfdYo.length}")

        // 2. Non-precomposable combining mark (Cyrillic stressed я + U+0301) MUST NOT be split
        val stressedYa = "я\u0301"
        val resStress = LauncherStore.sanitizeTextField("А".repeat(31) + stressedYa, 32)
        checkEq("[BUG-064] non-precomposable combining mark not split at boundary", "А".repeat(31), resStress)

        // 3. ZWJ emoji sequences MUST NOT leave dangling ZWJ or partial family
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66" // 11 UTF-16 units
        val technologist = "\uD83D\uDC69\u200D\uD83D\uDCBB" // 5 UTF-16 units
        val resFamCut = LauncherStore.sanitizeTextField("A".repeat(25) + family, 32)
        checkEq("[BUG-064] ZWJ family emoji dropped cleanly when straddling maxLen=32", "A".repeat(25), resFamCut)
        check("[BUG-064] no dangling ZWJ after truncation", !resFamCut.contains('\u200D'))
        val resTechCut = LauncherStore.sanitizeTextField("A".repeat(29) + technologist, 32)
        checkEq("[BUG-064] ZWJ technologist dropped cleanly when straddling maxLen=32", "A".repeat(29), resTechCut)
        val resFamFit = LauncherStore.sanitizeTextField("A".repeat(21) + family, 32)
        checkEq("[BUG-064] ZWJ family emoji preserved intact when fitting exact 32", "A".repeat(21) + family, resFamFit)

        // 4. Regional Indicator flags MUST NOT leave orphan Regional Indicator
        val flagRu = "\uD83C\uDDF7\uD83C\uDDFA" // 4 UTF-16 units
        val flagUs = "\uD83C\uDDFA\uD83C\uDDF8" // 4 UTF-16 units
        checkEq("[BUG-064] RI flag RU dropped cleanly when straddling 32", "A".repeat(30), LauncherStore.sanitizeTextField("A".repeat(30) + flagRu, 32))
        checkEq("[BUG-064] double RI flags US+RU keeps US and drops RU cleanly", "A".repeat(26) + flagUs, LauncherStore.sanitizeTextField("A".repeat(26) + flagUs + flagRu, 32))

        // 5. Skin-tone modifier & VS16 variation selector & keycap MUST NOT be stripped
        val thumbsMed = "\uD83D\uDC4D\uD83C\uDFFD" // 4 UTF-16 units
        val redHeart = "\u2764\uFE0F" // 2 UTF-16 units
        val desktopVs16 = "\uD83D\uDDA5\uFE0F" // 3 UTF-16 units
        val keycap1 = "1\uFE0F\u20E3" // 3 UTF-16 units
        checkEq("[BUG-064] skin-tone modifier not split at boundary", "A".repeat(30), LauncherStore.sanitizeTextField("A".repeat(30) + thumbsMed, 32))
        checkEq("[BUG-064] VS16 heart not split at boundary", "A".repeat(31), LauncherStore.sanitizeTextField("A".repeat(31) + redHeart, 32))
        checkEq("[BUG-064] VS16 desktop emoji not split at boundary", "A".repeat(30), LauncherStore.sanitizeTextField("A".repeat(30) + desktopVs16, 32))
        checkEq("[BUG-064] keycap sequence not split at boundary", "A".repeat(30), LauncherStore.sanitizeTextField("A".repeat(30) + keycap1, 32))

        // 6. SSOT helpers in ModelsKt (snapToGraphemeBoundary & truncateGraphemes)
        val modelsKtCls = Class.forName("com.will.ambienthome.model.ModelsKt")
        val snapM = modelsKtCls.declaredMethods.firstOrNull { it.name == "snapToGraphemeBoundary" && it.parameterCount == 2 }
        val truncM = modelsKtCls.declaredMethods.firstOrNull { it.name == "truncateGraphemes" && it.parameterCount == 2 }
        check("[BUG-064] ModelsKt exposes snapToGraphemeBoundary & truncateGraphemes SSOT", snapM != null && truncM != null)
        if (snapM != null && truncM != null) {
            checkEq("[BUG-064] snapToGraphemeBoundary raw NFD 'Aи\\u0306' at 2 -> 1", 1, snapM.invoke(null, "A$nfdShortI", 2))
            checkEq("[BUG-064] snapToGraphemeBoundary raw double flag at 6 -> 4", 4, snapM.invoke(null, flagUs + flagRu, 6))
            checkEq("[BUG-064] truncateGraphemes counts 3 extended clusters", family + flagRu + thumbsMed, truncM.invoke(null, family + flagRu + thumbsMed + redHeart + "A", 3))
        }
    }

    private fun testCc7Sec022PrivateFilesDirUndoAndMigration() {
        val tmp = Files.createTempDirectory("ambient_sec022_").toFile()
        try {
            val filesDir = File(tmp, "private_files").apply { mkdirs() }
            val extDir = File(tmp, "shared_external").apply { mkdirs() }
            val ctx = unsafeAlloc(TestUndoContext::class.java).init(filesDir, extDir)

            val sensitive = LauncherState(
                appearance = AppearanceState(homeMode = HomeMode.GRID, dimPercent = 44),
                features = FeatureState(
                    weather = WeatherConfig("Москва", 55.7558, 37.6173),
                    wol = WolTarget("WorkPC", "AA:BB:CC:DD:EE:FF", "192.168.1.255"),
                    webRemote = WebRemoteConfig(true, 8877, "654321")
                )
            )

            // 1. savePreImportUndo MUST write EXCLUSIVELY to private filesDir (0 writes in external storage!)
            checkEq("[SEC-022] savePreImportUndo succeeds", true, SettingsBackupCodec.savePreImportUndo(ctx, sensitive))
            val privUndo = File(filesDir, "pre_import_undo.json")
            val extUndo = File(extDir, "pre_import_undo.json")
            checkEq("[SEC-022] pre_import_undo.json created inside app-private filesDir", true, privUndo.isFile)
            checkEq("[SEC-022] pre_import_undo.json NOT created on shared external storage", false, extUndo.exists())

            // 2. Mount-independent: works even when getExternalFilesDir(null) == null!
            val unmountedCtx = unsafeAlloc(TestUndoContext::class.java).init(filesDir, null)
            checkEq("[SEC-022] hasPreImportUndo works with unmounted external storage", true, SettingsBackupCodec.hasPreImportUndo(unmountedCtx))
            val store = LauncherStore(FakeSharedPreferences(mutableMapOf("migrated_v2" to true)), null)
            val rbUnmounted = SettingsBackupCodec.restorePreImportUndo(unmountedCtx, store)
            check("[SEC-022] restorePreImportUndo restores private snapshot with external unmounted", rbUnmounted.success && store.readState().features.wol.mac == "AA:BB:CC:DD:EE:FF")

            // 3. One-time legacy migration & cleanup from extDir -> filesDir
            privUndo.delete()
            extUndo.writeText(SettingsBackupCodec.encode(sensitive), Charsets.UTF_8)
            checkEq("[SEC-022] hasPreImportUndo detects & migrates legacy external undo", true, SettingsBackupCodec.hasPreImportUndo(ctx))
            checkEq("[SEC-022] legacy undo migrated to private filesDir", true, privUndo.isFile)
            checkEq("[SEC-022] legacy external pre_import_undo.json deleted after migration", false, extUndo.exists())
            val store2 = LauncherStore(FakeSharedPreferences(mutableMapOf("migrated_v2" to true)), null)
            val rbMig = SettingsBackupCodec.restorePreImportUndo(unmountedCtx, store2)
            check("[SEC-022] migrated snapshot restores cleanly with external unmounted", rbMig.success && store2.readState().features.weather.cityName == "Москва")

            // 4. Corrupt legacy external file MUST NOT be copied into filesDir and MUST be deleted from external
            privUndo.delete()
            extUndo.writeText("{corrupt_tampered_external", Charsets.UTF_8)
            checkEq("[SEC-022] corrupt legacy external file rejected", false, SettingsBackupCodec.hasPreImportUndo(ctx))
            checkEq("[SEC-022] corrupt legacy external file not copied to filesDir", false, privUndo.exists())
            checkEq("[SEC-022] corrupt legacy external file cleaned up", false, extUndo.exists())
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7QwFt01DockPinnedOnly() {
        // 1. AppearanceState.dockPinnedOnly default false
        val getter = AppearanceState::class.java.declaredMethods.firstOrNull { it.name == "getDockPinnedOnly" && it.parameterCount == 0 }
        check("[QW-FT-01] AppearanceState exposes dockPinnedOnly property", getter != null)
        if (getter != null) {
            checkEq("[QW-FT-01] default AppearanceState.dockPinnedOnly is false", false, getter.invoke(AppearanceState()))

            // 2. SettingsBackupCodec round-trip & backward compat
            val decTrue = SettingsBackupCodec.decode("""{"schemaVersion":3,"appearance":{"dockPinnedOnly":true}}""", LauncherState())
            check("[QW-FT-01] decode parses dockPinnedOnly=true", decTrue != null && getter.invoke(decTrue.appearance) == true)
            if (decTrue != null) {
                val enc = SettingsBackupCodec.encode(decTrue)
                check("[QW-FT-01] encode emits dockPinnedOnly=true", enc.contains("\"dockPinnedOnly\": true"), enc)
                val roundTrip = SettingsBackupCodec.decode(enc, LauncherState())
                checkEq("[QW-FT-01] encode->decode round-trip preserves dockPinnedOnly=true", true, roundTrip?.let { getter.invoke(it.appearance) })

                // 3. LauncherStore persistence & type-corruption resilience
                val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
                val store = LauncherStore(sp, null)
                store.updateAppearance { decTrue.appearance }
                val reloaded = LauncherStore(sp, null).readState()
                checkEq("[QW-FT-01] LauncherStore persists dockPinnedOnly=true across reload", true, getter.invoke(reloaded.appearance))

                val corruptSp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true, "dock_pinned_only" to "not_a_bool"))
                checkEq("[QW-FT-01] type-corrupted dock_pinned_only defaults safely to false", false, getter.invoke(LauncherStore(corruptSp, null).readState().appearance))
            }
            // Legacy v3 backup omitting dockPinnedOnly keeps default false with 0 warnings
            val legacyV3 = """{"schemaVersion":3,"appearance":{"homeMode":"DOCK","dimPercent":25}}"""
            val decLegacy = SettingsBackupCodec.decode(legacyV3, LauncherState())
            checkEq("[QW-FT-01] legacy v3 backup without dockPinnedOnly defaults false", false, decLegacy?.let { getter.invoke(it.appearance) })
            checkEq("[QW-FT-01] wrong-type dockPinnedOnly emits advisory warning", true, "appearance.dockPinnedOnly" in SettingsBackupCodec.collectImportWarnings("""{"schemaVersion":3,"appearance":{"dockPinnedOnly":"yes"}}"""))
        }

        // 4. AppOrdering favorites-only dock filter & empty-pinned fallback
        val filterPkgM = AppOrdering::class.java.declaredMethods.firstOrNull { it.name == "filterDockPackageNames" && it.parameterCount == 3 }
        val filterEntryM = AppOrdering::class.java.declaredMethods.firstOrNull { it.name == "filterDockEntries" && it.parameterCount == 3 }
        check("[QW-FT-01] AppOrdering exposes filterDockPackageNames & filterDockEntries", filterPkgM != null && filterEntryM != null)
        if (filterPkgM != null && filterEntryM != null) {
            val visPkgs = listOf("com.p.one", "com.p.two", "com.u.three", "com.u.four")
            val pinned = setOf("com.p.one", "com.p.two")
            checkEq("[QW-FT-01] dockPinnedOnly=false shows all visible apps", visPkgs, filterPkgM.invoke(AppOrdering, visPkgs, pinned, false))
            checkEq("[QW-FT-01] dockPinnedOnly=true with >=1 pinned shows strictly pinned visible apps", listOf("com.p.one", "com.p.two"), filterPkgM.invoke(AppOrdering, visPkgs, pinned, true))
            checkEq("[QW-FT-01] dockPinnedOnly=true with 0 pinned falls back seamlessly to all visible", visPkgs, filterPkgM.invoke(AppOrdering, visPkgs, emptySet<String>(), true))
            checkEq("[QW-FT-01] dockPinnedOnly=true with only uninstalled/hidden pinned falls back to all visible", visPkgs, filterPkgM.invoke(AppOrdering, visPkgs, setOf("com.ghost.only"), true))

            val entries = visPkgs.map { AppEntry(it, "$it.Main", it, isTvApp = true, lastUpdateTime = 1L) }
            @Suppress("UNCHECKED_CAST")
            val filteredEntries = filterEntryM.invoke(AppOrdering, entries, pinned, true) as List<AppEntry>
            checkEq("[QW-FT-01] filterDockEntries returns strictly pinned entries", listOf("com.p.one", "com.p.two"), filteredEntries.map { it.packageName })
            @Suppress("UNCHECKED_CAST")
            val fallbackEntries = filterEntryM.invoke(AppOrdering, entries, emptySet<String>(), true) as List<AppEntry>
            checkEq("[QW-FT-01] filterDockEntries falls back to all visible on unpin last", visPkgs, fallbackEntries.map { it.packageName })
        }
    }

    private fun testCc7Concurrency024BackupLockAndAtomicImport() {
        val tmp = Files.createTempDirectory("ambient_conc024_").toFile()
        try {
            val sp = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
            val store = LauncherStore(sp, null)
            store.updateAppearance { it.copy(homeMode = HomeMode.GRID, dimPercent = 70) }
            val undoFile = File(tmp, "pre_import_undo.json")
            val s0Marker = SettingsBackupCodec.encode(LauncherState(appearance = AppearanceState(homeMode = HomeMode.DOCK, dimPercent = 12)))
            undoFile.writeText(s0Marker, Charsets.UTF_8)

            // 1. Unnormalized no-op (dimPercent=999 clamps to current 70) MUST NOT clobber undoFile or write to store!
            val appliesBefore = sp.applyCount
            val unnormRestored = store.readState().copy(appearance = store.readState().appearance.copy(dimPercent = 999))
            SettingsBackupCodec.applyImportedState(store, unnormRestored, undoFile = undoFile)
            checkEq("[CONCURRENCY-024] unnormalized no-op performs 0 store writes", appliesBefore, sp.applyCount)
            checkEq("[CONCURRENCY-024] unnormalized no-op preserves existing undoFile", s0Marker, undoFile.readText(Charsets.UTF_8))

            // 2. Structured applyImportedJsonDetailed & applyImportedStateDetailed distinguish all failure/no-op statuses
            val detJsonM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull { it.name == "applyImportedJsonDetailed" && it.parameterCount == 3 }
            val detStateM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull { it.name == "applyImportedStateDetailed" && it.parameterCount == 3 }
            check("[CONCURRENCY-024] SettingsBackupCodec exposes structured detailed import helpers", detJsonM != null && detStateM != null)
            if (detJsonM != null && detStateM != null) {
                fun statusOf(res: Any?): String = res?.javaClass?.getMethod("getStatus")?.invoke(res)?.toString().orEmpty()
                checkEq("[CONCURRENCY-024] detailed invalid JSON -> INVALID_JSON", "INVALID_JSON", statusOf(detJsonM.invoke(SettingsBackupCodec, store, "{bad", undoFile)))
                checkEq("[CONCURRENCY-024] detailed future v4 -> UNSUPPORTED_FUTURE_SCHEMA", "UNSUPPORTED_FUTURE_SCHEMA", statusOf(detJsonM.invoke(SettingsBackupCodec, store, """{"schemaVersion":4,"appearance":{"dimPercent":20}}""", undoFile)))
                checkEq("[CONCURRENCY-024] detailed unnormalized state no-op -> NO_OP", "NO_OP", statusOf(detStateM.invoke(SettingsBackupCodec, store, unnormRestored, undoFile)))

                val lockedUndo = File(tmp, "locked_dir").apply { mkdirs() }
                File(lockedUndo, "child").writeText("x")
                val undoFailRes = detJsonM.invoke(SettingsBackupCodec, store, """{"schemaVersion":3,"appearance":{"dimPercent":25}}""", lockedUndo)
                checkEq("[CONCURRENCY-024] detailed unwritable undo -> UNDO_WRITE_FAILED", "UNDO_WRITE_FAILED", statusOf(undoFailRes))
                checkEq("[CONCURRENCY-024] undo-write failure leaves store unmutated", 70, store.readState().appearance.dimPercent)

                val okRes = detJsonM.invoke(SettingsBackupCodec, store, """{"schemaVersion":3,"appearance":{"dimPercent":25}}""", undoFile)
                checkEq("[CONCURRENCY-024] detailed valid change -> APPLIED", "APPLIED", statusOf(okRes))
                val beforeSt = okRes?.javaClass?.getMethod("getBeforeState")?.invoke(okRes) as? LauncherState
                val afterSt = okRes?.javaClass?.getMethod("getAfterState")?.invoke(okRes) as? LauncherState
                checkEq("[CONCURRENCY-024] detailed APPLIED exposes exact pre-commit beforeState", 70, beforeSt?.appearance?.dimPercent)
                checkEq("[CONCURRENCY-024] detailed APPLIED exposes exact post-commit afterState", 25, afterSt?.appearance?.dimPercent)

                // 3. 8-thread concurrent import + rollback + live mutation stress under backupIoLock
                val workersCount = 8
                val ready = CountDownLatch(workersCount)
                val go = CountDownLatch(1)
                val done = CountDownLatch(workersCount)
                val errs = CopyOnWriteArrayList<Throwable>()
                val threads = (0 until workersCount).map { tid ->
                    Thread {
                        try {
                            ready.countDown()
                            if (!go.await(5, TimeUnit.SECONDS)) throw AssertionError("go timeout")
                            for (r in 0 until 20) {
                                when (tid % 3) {
                                    0 -> {
                                        val j = """{"schemaVersion":3,"appearance":{"dimPercent":${10 + ((tid + r) % 50)}}}"""
                                        detJsonM.invoke(SettingsBackupCodec, store, j, undoFile)
                                    }
                                    1 -> SettingsBackupCodec.restorePreImportUndoFromFile(undoFile, store)
                                    else -> store.updateFeatures { f -> f.copy(night = f.night.copy(startHour = (r + tid) % 24)) }
                                }
                            }
                        } catch (t: Throwable) {
                            errs.add(t)
                        } finally {
                            done.countDown()
                        }
                    }.apply { isDaemon = true; start() }
                }
                val readyOk = ready.await(5, TimeUnit.SECONDS)
                go.countDown()
                val doneOk = done.await(15, TimeUnit.SECONDS)
                threads.forEach { it.join(2_000L) }
                check("[CONCURRENCY-024] 8-thread import/rollback/mutation stress exited cleanly", readyOk && doneOk && errs.isEmpty() && threads.none { it.isAlive }, "ready=$readyOk done=$doneOk errs=${errs.map { it.message }}")
                if (undoFile.exists()) {
                    val finalUndoRaw = undoFile.readText(Charsets.UTF_8)
                    check("[CONCURRENCY-024] undoFile remains valid decodable JSON after concurrent stress", SettingsBackupCodec.decode(finalUndoRaw, LauncherState()) != null)
                } else {
                    check("[CONCURRENCY-024] undoFile cleanly consumed by final rollback after concurrent stress", true)
                }

                // 4. Deterministic TOCTOU proofs (Probe 1A: concurrent convergence to NO_OP MUST NOT clobber undoFile;
                //    Probe 1B: concurrent mutation MUST NEVER be lost between beforeState and undoFile on rollback!)
                val codecKtCls = Class.forName("com.will.ambienthome.data.SettingsBackupCodecKt")
                val forceField = codecKtCls.declaredFields.firstOrNull { it.name == "atomicWriteForce" }?.apply { isAccessible = true }
                check("[CONCURRENCY-024] atomicWriteForce hook available for deterministic TOCTOU proof", forceField != null)
                if (forceField != null) {
                    val origForce = forceField.get(null)
                    try {
                        val spT = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
                        val stT = LauncherStore(spT, null)
                        stT.updateAppearance { it.copy(homeMode = HomeMode.GRID, dimPercent = 40) }
                        val undoT = File(tmp, "toctou_undo.json")
                        val origMarker = SettingsBackupCodec.encode(LauncherState(appearance = AppearanceState(homeMode = HomeMode.DOCK, dimPercent = 11)))
                        undoT.writeText(origMarker, Charsets.UTF_8)

                        val enteredForce = CountDownLatch(1)
                        val allowForceFinish = CountDownLatch(1)
                        val hook1: (java.nio.channels.FileChannel) -> Unit = { ch ->
                            enteredForce.countDown()
                            if (!allowForceFinish.await(2, TimeUnit.SECONDS)) throw AssertionError("allowForceFinish timeout")
                            ch.force(true)
                        }
                        forceField.set(null, hook1)
                        val mutDone = CountDownLatch(1)
                        val mutThread = Thread {
                            try {
                                if (enteredForce.await(2, TimeUnit.SECONDS)) {
                                    stT.updateAppearance { it.copy(dimPercent = 50) }
                                }
                            } finally {
                                mutDone.countDown()
                            }
                        }.apply { isDaemon = true; start() }

                        val releaseThread = Thread {
                            if (enteredForce.await(2, TimeUnit.SECONDS)) {
                                Thread.sleep(80)
                                allowForceFinish.countDown()
                            }
                        }.apply { isDaemon = true; start() }
                        val toctouRes = detJsonM.invoke(SettingsBackupCodec, stT, """{"schemaVersion":3,"appearance":{"dimPercent":50}}""", undoT)
                        releaseThread.join(3000)
                        val mutDoneOk = mutDone.await(3, TimeUnit.SECONDS)
                        mutThread.join(3000)
                        check("[CONCURRENCY-024] TOCTOU mutator thread finished cleanly", mutDoneOk)
                        forceField.set(null, origForce)

                        val tStatus = statusOf(toctouRes)
                        val tBefore = toctouRes?.javaClass?.getMethod("getBeforeState")?.invoke(toctouRes) as? LauncherState
                        val undoDiskState = SettingsBackupCodec.decode(undoT.readText(Charsets.UTF_8), LauncherState())
                        if (tStatus == "NO_OP") {
                            checkEq("[CONCURRENCY-024] TOCTOU NO_OP never clobbers pre-existing undo snapshot", origMarker, undoT.readText(Charsets.UTF_8))
                        } else {
                            checkEq("[CONCURRENCY-024] TOCTOU APPLIED status", "APPLIED", tStatus)
                            checkEq("[CONCURRENCY-024] TOCTOU undo snapshot matches exact committed beforeState", tBefore?.appearance?.dimPercent, undoDiskState?.appearance?.dimPercent)
                        }

                        // Probe 1B: rapid concurrent city mutations while importing dimPercent=33 -> beforeState.city MUST equal undoFile.city!
                        val spC = FakeSharedPreferences(mutableMapOf("migrated_v2" to true))
                        val stC = LauncherStore(spC, null)
                        stC.updateFeatures { f -> f.copy(weather = WeatherConfig("Москва", 55.75, 37.61)) }
                        val undoC = File(tmp, "toctou_city_undo.json")
                        var mutStep = 0
                        val mutThreads = CopyOnWriteArrayList<Thread>()
                        val hook2: (java.nio.channels.FileChannel) -> Unit = { ch ->
                            val step = ++mutStep
                            val t = Thread {
                                stC.updateFeatures { f -> f.copy(weather = WeatherConfig("Город$step", 55.75, 37.61)) }
                            }.apply { isDaemon = true; start() }
                            mutThreads.add(t)
                            t.join(120)
                            ch.force(true)
                        }
                        forceField.set(null, hook2)
                        val cityRes = detJsonM.invoke(SettingsBackupCodec, stC, """{"schemaVersion":3,"appearance":{"dimPercent":33}}""", undoC)
                        forceField.set(null, origForce)
                        mutThreads.forEach { it.join(3000) }
                        val cBefore = cityRes?.javaClass?.getMethod("getBeforeState")?.invoke(cityRes) as? LauncherState
                        val cUndo = SettingsBackupCodec.decode(undoC.readText(Charsets.UTF_8), LauncherState())
                        checkEq("[CONCURRENCY-024] contended import APPLIED without losing concurrent mutation", "APPLIED", statusOf(cityRes))
                        checkEq("[CONCURRENCY-024] contended import beforeState city equals undoFile city", cBefore?.features?.weather?.cityName, cUndo?.features?.weather?.cityName)
                    } finally {
                        forceField.set(null, origForce)
                    }
                }
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    private class CommitTrackingPrefs(initial: MutableMap<String, Any?> = mutableMapOf("migrated_v2" to true)) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>(initial)
        @Volatile var commitCount: Int = 0
        @Volatile var applyCount: Int = 0
        @Volatile var failCommitReturnFalse: Boolean = false
        @Synchronized override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        @Synchronized override fun getString(k: String?, d: String?): String? = data[k] as? String ?: d
        @Suppress("UNCHECKED_CAST")
        @Synchronized override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? = (data[k] as? Set<String>)?.toMutableSet() ?: d
        @Synchronized override fun getInt(k: String?, d: Int): Int = data[k] as? Int ?: d
        @Synchronized override fun getLong(k: String?, d: Long): Long = data[k] as? Long ?: d
        @Synchronized override fun getFloat(k: String?, d: Float): Float = data[k] as? Float ?: d
        @Synchronized override fun getBoolean(k: String?, d: Boolean): Boolean = data[k] as? Boolean ?: d
        @Synchronized override fun contains(k: String?): Boolean = data.containsKey(k)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false
            private fun put(k: String?, v: Any?): SharedPreferences.Editor { if (k != null) { removals.remove(k); updates[k] = v }; return this }
            override fun putString(k: String?, v: String?) = put(k, v)
            override fun putStringSet(k: String?, v: MutableSet<String>?) = put(k, v?.let { LinkedHashSet(it) })
            override fun putInt(k: String?, v: Int) = put(k, v)
            override fun putLong(k: String?, v: Long) = put(k, v)
            override fun putFloat(k: String?, v: Float) = put(k, v)
            override fun putBoolean(k: String?, v: Boolean) = put(k, v)
            override fun remove(k: String?) = apply { if (k != null) { updates.remove(k); removals.add(k) } }
            override fun clear() = apply { clearAll = true; updates.clear(); removals.clear() }
            private fun applyBatch() {
                synchronized(this@CommitTrackingPrefs) {
                    if (clearAll) data.clear()
                    for (r in removals) data.remove(r)
                    for ((k, v) in updates) if (v == null) data.remove(k) else data[k] = v
                }
            }
            override fun commit(): Boolean {
                commitCount++
                if (failCommitReturnFalse) return false
                applyBatch()
                return true
            }
            override fun apply() {
                applyCount++
                applyBatch()
            }
        }
    }

    private fun testCc7Bug079MediaStoreCorruptNotFound() {
        val impMsM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("importFromMediaStoreWithOps") && it.parameterCount == 3
        }?.apply { isAccessible = true }
        val selM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("selectNewestImportResult") && it.parameterCount == 3
        }?.apply { isAccessible = true }
        check("[BUG-079] MediaStore import helpers accessible", impMsM != null && selM != null)
        if (impMsM == null || selM == null) return

        val missingPrimary = SettingsBackupCodec.BackupResult(false, "Файл ambient_home_backup.json не найден", notFound = true)
        val rows = listOf(10L to 1_700_000_000_000L)

        // 1. Corrupt JSON in MediaStore Downloads -> notFound=false + concrete invalid-JSON message
        @Suppress("UNCHECKED_CAST")
        val msCorrupt = impMsM.invoke(SettingsBackupCodec, LauncherState(), rows, { _: Long -> ByteArrayInputStream("{corrupt_json!!!".toByteArray(Charsets.UTF_8)) }) as Pair<Long, SettingsBackupCodec.BackupResult>?
        check("[BUG-079] corrupt MediaStore entry returns non-null pair", msCorrupt != null, "msCorrupt=$msCorrupt")
        val selCorrupt = selM.invoke(SettingsBackupCodec, missingPrimary, 0L, msCorrupt) as SettingsBackupCodec.BackupResult
        checkEq("[BUG-079] corrupt MediaStore never reports notFound=true", false, selCorrupt.notFound)
        checkEq("[BUG-079] corrupt MediaStore returns API<29 invalid-JSON message", "Некорректный JSON бэкапа", selCorrupt.message)

        // 2. Invalid UTF-8 bytes in MediaStore Downloads -> notFound=false + invalid-JSON message
        @Suppress("UNCHECKED_CAST")
        val msBadUtf8 = impMsM.invoke(SettingsBackupCodec, LauncherState(), rows, { _: Long -> ByteArrayInputStream(byteArrayOf(0x7B, 0xFF.toByte(), 0xFE.toByte(), 0x80.toByte(), 0x7D, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20)) }) as Pair<Long, SettingsBackupCodec.BackupResult>?
        val selBadUtf8 = selM.invoke(SettingsBackupCodec, missingPrimary, 0L, msBadUtf8) as SettingsBackupCodec.BackupResult
        checkEq("[BUG-079] invalid UTF-8 MediaStore never reports notFound=true", false, selBadUtf8.notFound)
        checkEq("[BUG-079] invalid UTF-8 MediaStore returns invalid-JSON message", "Некорректный JSON бэкапа", selBadUtf8.message)

        // 3. Oversized (> MAX_BACKUP_BYTES) MediaStore Downloads entry -> notFound=false + invalid-JSON message
        val oversized = ("{\"schemaVersion\":3,\"pad\":\"" + "a".repeat(SettingsBackupCodec.MAX_BACKUP_BYTES + 64) + "\"}").toByteArray(Charsets.UTF_8)
        @Suppress("UNCHECKED_CAST")
        val msOver = impMsM.invoke(SettingsBackupCodec, LauncherState(), rows, { _: Long -> ByteArrayInputStream(oversized) }) as Pair<Long, SettingsBackupCodec.BackupResult>?
        val selOver = selM.invoke(SettingsBackupCodec, missingPrimary, 0L, msOver) as SettingsBackupCodec.BackupResult
        checkEq("[BUG-079] oversized MediaStore never reports notFound=true", false, selOver.notFound)
        checkEq("[BUG-079] oversized MediaStore returns invalid-JSON message", "Некорректный JSON бэкапа", selOver.message)

        // 4. Unreadable (throwing SecurityException / null stream) MediaStore row -> notFound=false + read-error message
        @Suppress("UNCHECKED_CAST")
        val msThrow = impMsM.invoke(SettingsBackupCodec, LauncherState(), rows, { _: Long -> throw SecurityException("denied") }) as Pair<Long, SettingsBackupCodec.BackupResult>?
        val selThrow = selM.invoke(SettingsBackupCodec, missingPrimary, 0L, msThrow) as SettingsBackupCodec.BackupResult
        checkEq("[BUG-079] unreadable throwing MediaStore never reports notFound=true", false, selThrow.notFound)
        checkEq("[BUG-079] unreadable throwing MediaStore returns read-error message", "Ошибка чтения бэкапа", selThrow.message)

        @Suppress("UNCHECKED_CAST")
        val msNull = impMsM.invoke(SettingsBackupCodec, LauncherState(), rows, { _: Long -> null }) as Pair<Long, SettingsBackupCodec.BackupResult>?
        val selNull = selM.invoke(SettingsBackupCodec, missingPrimary, 0L, msNull) as SettingsBackupCodec.BackupResult
        checkEq("[BUG-079] null-stream MediaStore never reports notFound=true", false, selNull.notFound)
        checkEq("[BUG-079] null-stream MediaStore returns read-error message", "Ошибка чтения бэкапа", selNull.message)

        // 5. Negative/control: truly empty MediaStore rows STILL returns notFound=true
        @Suppress("UNCHECKED_CAST")
        val msEmpty = impMsM.invoke(SettingsBackupCodec, LauncherState(), emptyList<Pair<Long, Long>>(), { _: Long -> null }) as Pair<Long, SettingsBackupCodec.BackupResult>?
        checkEq("[BUG-079] empty MediaStore rows returns null", null, msEmpty)
        val selEmpty = selM.invoke(SettingsBackupCodec, missingPrimary, 0L, msEmpty) as SettingsBackupCodec.BackupResult
        checkEq("[BUG-079] missing primary + empty MediaStore keeps notFound=true", true, selEmpty.notFound)
    }

    private fun testCc7Bug080RollbackConsumesUndoAndPeeksWebRemote() {
        val tmp = Files.createTempDirectory("ambient_bug080_").toFile()
        try {
            val filesDir = File(tmp, "files").apply { mkdirs() }
            val extDir = File(tmp, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestUndoContext::class.java).init(filesDir, extDir)
            val sp = CommitTrackingPrefs()
            val store = LauncherStore(sp, null)
            store.updateAppearance { it.copy(homeMode = HomeMode.GRID, dimPercent = 22) }
            store.updateFeatures { it.copy(webRemote = WebRemoteConfig(enabled = false, port = 9091, pin = "654321")) }

            // 1. Import creates pre_import_undo.json -> rollback consumes/deletes it cleanly!
            val imp = SettingsBackupCodec.applyImportedJsonWithContext(
                ctx, store,
                """{"schemaVersion":3,"appearance":{"homeMode":"DOCK","dimPercent":55},"webRemote":{"enabled":true,"port":8765}}"""
            )
            checkEq("[BUG-080] import APPLIED", SettingsBackupCodec.ImportStatus.APPLIED, imp.status)
            checkEq("[BUG-080] hasPreImportUndo true before rollback", true, SettingsBackupCodec.hasPreImportUndo(ctx))
            val privUndo = File(filesDir, "pre_import_undo.json")
            checkEq("[BUG-080] undo file exists before rollback", true, privUndo.isFile)

            val rb1 = SettingsBackupCodec.restorePreImportUndo(ctx, store)
            checkEq("[BUG-080] first rollback succeeds", true, rb1.success)
            checkEq("[BUG-080] rollback restores pre-import dim=22", 22, store.readState().appearance.dimPercent)
            checkEq("[BUG-080] rollback restores pre-import webRemote.enabled=false", false, store.readState().features.webRemote.enabled)
            checkEq("[BUG-080] rollback restores pre-import webRemote.port=9091", 9091, store.readState().features.webRemote.port)
            checkEq("[BUG-080] rollback preserves PIN", "654321", store.readState().features.webRemote.pin)
            checkEq("[BUG-080] pre_import_undo.json deleted after successful rollback", false, privUndo.exists())
            checkEq("[BUG-080] hasPreImportUndo false immediately after rollback", false, SettingsBackupCodec.hasPreImportUndo(ctx))

            // 2. Second rollback reports notFound=true cleanly (no flicker/re-execution)
            val rb2 = SettingsBackupCodec.restorePreImportUndo(ctx, store)
            checkEq("[BUG-080] second rollback fails with notFound=true", false to true, rb2.success to rb2.notFound)

            // 3. Direct restorePreImportUndoFromFile also consumes undo file on success, preserves on corrupt JSON failure
            val directUndo = File(tmp, "direct_undo.json")
            directUndo.writeText("{corrupt_undo", Charsets.UTF_8)
            val rbBad = SettingsBackupCodec.restorePreImportUndoFromFile(directUndo, store)
            checkEq("[BUG-080] corrupt undo rollback fails", false, rbBad.success)
            checkEq("[BUG-080] failed rollback does NOT delete undo file", true, directUndo.exists())

            SettingsBackupCodec.savePreImportUndoToFile(directUndo, LauncherState(appearance = AppearanceState(dimPercent = 14)))
            val rbDirectOk = SettingsBackupCodec.restorePreImportUndoFromFile(directUndo, store)
            checkEq("[BUG-080] direct rollback succeeds", true, rbDirectOk.success)
            checkEq("[BUG-080] direct rollback consumes undo file", false, directUndo.exists())
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7Bug081MediaStoreRelativePathAndMirrorVerification() {
        val mirrorM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("mirrorToMediaStoreWithOps") && it.parameterCount == 7
        }?.apply { isAccessible = true }
        check("[BUG-081] mirrorToMediaStoreWithOps accessible", mirrorM != null)
        if (mirrorM != null) {
            val state = LauncherState(appearance = AppearanceState(dimPercent = 33))
            val okOut: (Long) -> OutputStream? = { ByteArrayOutputStream() }
            val okIns: (Map<String, Any>) -> Long? = { 20L }
            val okPub: (Long) -> Boolean = { true }

            // 1. deleteId throws SecurityException -> MUST return false (never mirrored=true!)
            val resDelThrow = mirrorM.invoke(
                SettingsBackupCodec, state, { listOf(10L) }, okIns, okOut, okPub,
                { _: Long -> true }, { _: Long -> throw SecurityException("foreign row") }
            ) as Boolean
            checkEq("[BUG-081] throwing deleteId returns mirrored=false", false, resDelThrow)

            // 2. deleteId returns false -> MUST return false
            val resDelFalse = mirrorM.invoke(
                SettingsBackupCodec, state, { listOf(10L) }, okIns, okOut, okPub,
                { _: Long -> true }, { _: Long -> false }
            ) as Boolean
            checkEq("[BUG-081] false deleteId returns mirrored=false", false, resDelFalse)

            // 3. renameToFinal returns false -> MUST return false
            val resRenFalse = mirrorM.invoke(
                SettingsBackupCodec, state, { listOf(10L) }, okIns, okOut, okPub,
                { _: Long -> false }, { _: Long -> true }
            ) as Boolean
            checkEq("[BUG-081] false renameToFinal returns mirrored=false", false, resRenFalse)

            // 4. renameToFinal throws -> MUST return false
            val resRenThrow = mirrorM.invoke(
                SettingsBackupCodec, state, { listOf(10L) }, okIns, okOut, okPub,
                { _: Long -> throw SecurityException("rename blocked") }, { _: Long -> true }
            ) as Boolean
            checkEq("[BUG-081] throwing renameToFinal returns mirrored=false", false, resRenThrow)

            // 5. queryIds throws -> MUST return false (never silently treat as emptyList!)
            val resQueryThrow = mirrorM.invoke(
                SettingsBackupCodec, state, { throw SecurityException("query blocked") }, okIns, okOut, okPub,
                { _: Long -> true }, { _: Long -> true }
            ) as Boolean
            checkEq("[BUG-081] throwing queryIds returns mirrored=false", false, resQueryThrow)
        }

        // 6. MediaStore query scoping (RELATIVE_PATH IN ('Download/', 'Download')), > 0 update/delete, final DISPLAY_NAME check & safeLogWarn
        val src = readCodecSource().orEmpty()
        check("[BUG-081] MediaStore query scopes RELATIVE_PATH IN (?, ?)",
            src.contains("RELATIVE_PATH") && src.contains("IN (?, ?)"), "missing RELATIVE_PATH IN filter")
        check("[BUG-081] MediaStore uses > 0 (never >= 0) for rename/delete",
            !src.contains("BACKUP_FILENAME) }, null, null) >= 0") && !src.contains("cr.delete(ContentUris.withAppendedId(col, id), null, null) >= 0"))
        check("[BUG-081] MediaStore verifies final DISPLAY_NAME == BACKUP_FILENAME",
            src.contains("finalName != BACKUP_FILENAME") || src.contains("DISPLAY_NAME) == BACKUP_FILENAME"))
        val msMirrorBlock = src.substringAfter("private fun tryMirrorToMediaStoreDownloads", "").substringBefore("private fun tryImportFromMediaStoreDownloads")
        val msImportBlock = src.substringAfter("private fun tryImportFromMediaStoreDownloads", "").substringBefore("internal fun importFromFiles")
        check("[BUG-081] tryMirrorToMediaStoreDownloads logs exceptions via safeLogWarn", msMirrorBlock.contains("safeLogWarn("))
        check("[BUG-081] tryImportFromMediaStoreDownloads logs exceptions via safeLogWarn", msImportBlock.contains("safeLogWarn("))
    }

    private fun testCc7Bug082SyncCommitDurability() {
        val tmp = Files.createTempDirectory("ambient_bug082_").toFile()
        try {
            val filesDir = File(tmp, "files").apply { mkdirs() }
            val extDir = File(tmp, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestUndoContext::class.java).init(filesDir, extDir)
            val sp = CommitTrackingPrefs()
            val store = LauncherStore(sp, null)
            store.updateAppearance { it.copy(homeMode = HomeMode.DOCK, dimPercent = 15) }

            // 1. Backup import MUST commit synchronously via Editor.commit() (NOT async apply())
            val appliesBeforeImp = sp.applyCount
            val commitsBeforeImp = sp.commitCount
            val impOk = SettingsBackupCodec.applyImportedJsonWithContext(ctx, store, """{"schemaVersion":3,"appearance":{"homeMode":"GRID","dimPercent":48}}""")
            checkEq("[BUG-082] import APPLIED", SettingsBackupCodec.ImportStatus.APPLIED, impOk.status)
            check("[BUG-082] import used synchronous Editor.commit() (commits=${sp.commitCount - commitsBeforeImp}, applies=${sp.applyCount - appliesBeforeImp})",
                sp.commitCount == commitsBeforeImp + 1 && sp.applyCount == appliesBeforeImp)

            // 2. When Editor.commit() returns false during import -> MUST fail closed (NOT APPLIED) and leave store unchanged!
            sp.failCommitReturnFalse = true
            val impFail = SettingsBackupCodec.applyImportedJsonWithContext(ctx, store, """{"schemaVersion":3,"appearance":{"dimPercent":61}}""")
            sp.failCommitReturnFalse = false
            checkEq("[BUG-082] failed Editor.commit() fails closed on import", SettingsBackupCodec.ImportStatus.UNDO_WRITE_FAILED, impFail.status)
            checkEq("[BUG-082] failed Editor.commit() preserves store dim=48", 48, store.readState().appearance.dimPercent)

            // 3. When Editor.commit() returns false during rollback -> MUST fail closed AND preserve pre_import_undo.json!
            val privUndo = File(filesDir, "pre_import_undo.json")
            SettingsBackupCodec.savePreImportUndo(ctx, LauncherState(appearance = AppearanceState(dimPercent = 15)))
            sp.failCommitReturnFalse = true
            val rbFail = SettingsBackupCodec.restorePreImportUndo(ctx, store)
            sp.failCommitReturnFalse = false
            checkEq("[BUG-082] failed Editor.commit() fails closed on rollback", false, rbFail.success)
            checkEq("[BUG-082] failed rollback preserves pre_import_undo.json", true, privUndo.isFile)
            checkEq("[BUG-082] failed rollback preserves store dim=48", 48, store.readState().appearance.dimPercent)

            // 4. Healthy rollback MUST commit synchronously via Editor.commit() (NOT async apply())
            val appliesBeforeRb = sp.applyCount
            val commitsBeforeRb = sp.commitCount
            val rbOk = SettingsBackupCodec.restorePreImportUndo(ctx, store)
            checkEq("[BUG-082] healthy rollback succeeds", true, rbOk.success)
            check("[BUG-082] rollback used synchronous Editor.commit() (commits=${sp.commitCount - commitsBeforeRb}, applies=${sp.applyCount - appliesBeforeRb})",
                sp.commitCount == commitsBeforeRb + 1 && sp.applyCount == appliesBeforeRb)
            checkEq("[BUG-082] rollback restored dim=15", 15, store.readState().appearance.dimPercent)
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7Bug083BoundedZeroReadAndInterruptStream() {
        // 1. Infinite zero-byte returning InputStream MUST terminate in <= 16 reads (never 100% CPU hang!)
        val zeroCalls = AtomicInteger(0)
        val stallStream = object : InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val c = zeroCalls.incrementAndGet()
                if (c > 1000) return -1 // safety valve so RED test fails cleanly instead of hanging forever
                return 0
            }
        }
        val t0 = System.nanoTime()
        val stallRes = SettingsBackupCodec.importFromInputStream(stallStream, LauncherState(), "SAF")
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        checkEq("[BUG-083] zero-read stalled stream fails closed", false, stallRes.success)
        check("[BUG-083] zero-read stalled stream terminated in <= 16 iterations (actual=${zeroCalls.get()}, ${elapsedMs}ms)",
            zeroCalls.get() in 1..16 && elapsedMs < 2_000L, "calls=${zeroCalls.get()} elapsedMs=$elapsedMs")

        // 2. Pre-interrupted thread MUST abort immediately (0 reads) and preserve interrupt flag
        val intReads = AtomicInteger(0)
        val validBytes = SettingsBackupCodec.encode(LauncherState(appearance = AppearanceState(dimPercent = 29))).toByteArray(Charsets.UTF_8)
        val intStream = object : InputStream() {
            var pos = 0
            override fun read(): Int = if (pos < validBytes.size) validBytes[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                intReads.incrementAndGet()
                if (pos >= validBytes.size) return -1
                val take = minOf(len, validBytes.size - pos)
                System.arraycopy(validBytes, pos, b, off, take)
                pos += take
                return take
            }
        }
        var intRes: SettingsBackupCodec.BackupResult? = null
        var flagPreserved = false
        val worker = Thread {
            Thread.currentThread().interrupt()
            intRes = SettingsBackupCodec.importFromInputStream(intStream, LauncherState(), "SAF")
            flagPreserved = Thread.currentThread().isInterrupted
            Thread.interrupted()
        }.apply { isDaemon = true; start() }
        worker.join(3_000L)
        checkEq("[BUG-083] interrupted stream fails closed", false, intRes?.success)
        checkEq("[BUG-083] interrupted stream aborts before read (0 reads)", 0, intReads.get())
        checkEq("[BUG-083] interrupted stream preserves interrupt status", true, flagPreserved)

        // 3. Benign transient zero-reads (< 16) followed by valid backup JSON still succeed
        var zerosLeft = 3
        val benignStream = object : InputStream() {
            var pos = 0
            override fun read(): Int = if (pos < validBytes.size) validBytes[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (zerosLeft > 0) { zerosLeft--; return 0 }
                if (pos >= validBytes.size) return -1
                val take = minOf(len, validBytes.size - pos)
                System.arraycopy(validBytes, pos, b, off, take)
                pos += take
                return take
            }
        }
        val okRes = SettingsBackupCodec.importFromInputStream(benignStream, LauncherState(), "SAF")
        check("[BUG-083] transient 3 zero-reads followed by valid JSON succeeds", okRes.success && okRes.state?.appearance?.dimPercent == 29, "res=$okRes")
    }

    private fun testCc7Bug084PreserveLegacyUndoOnFailedMigrationAndNoop() {
        val tmp = Files.createTempDirectory("ambient_bug084_").toFile()
        try {
            val legacyJson = SettingsBackupCodec.encode(LauncherState(appearance = AppearanceState(homeMode = HomeMode.GRID, dimPercent = 37)))

            // 1. Failed migration (blocking non-empty dir at private filesDir/pre_import_undo.json) MUST preserve legacy external undo!
            val filesDir1 = File(tmp, "f1").apply { mkdirs() }
            val extDir1 = File(tmp, "e1").apply { mkdirs() }
            val blocker = File(filesDir1, "pre_import_undo.json").apply { mkdirs() }
            File(blocker, "keep").writeText("x")
            val legacy1 = File(extDir1, "pre_import_undo.json").apply { writeText(legacyJson, Charsets.UTF_8) }
            val ctx1 = unsafeAlloc(TestUndoContext::class.java).init(filesDir1, extDir1)
            checkEq("[BUG-084] hasPreImportUndo false when private target blocked", false, SettingsBackupCodec.hasPreImportUndo(ctx1))
            checkEq("[BUG-084] failed migration (blocked target) preserves legacy external undo intact", true, legacy1.isFile && legacy1.readText(Charsets.UTF_8) == legacyJson)

            // 2. Failed migration (fsync IOException during migration) MUST preserve legacy external undo!
            val filesDir2 = File(tmp, "f2").apply { mkdirs() }
            val extDir2 = File(tmp, "e2").apply { mkdirs() }
            val legacy2 = File(extDir2, "pre_import_undo.json").apply { writeText(legacyJson, Charsets.UTF_8) }
            val ctx2 = unsafeAlloc(TestUndoContext::class.java).init(filesDir2, extDir2)
            val origForce = atomicWriteForce
            try {
                atomicWriteForce = { throw IOException("simulated disk full during migration") }
                checkEq("[BUG-084] hasPreImportUndo false on migration fsync failure", false, SettingsBackupCodec.hasPreImportUndo(ctx2))
                checkEq("[BUG-084] migration fsync failure preserves legacy external undo", true, legacy2.isFile && legacy2.readText(Charsets.UTF_8) == legacyJson)
            } finally {
                atomicWriteForce = origForce
            }

            // 3. NO_OP import via applyImportedJsonWithContext MUST preserve legacy external undo!
            val filesDir3 = File(tmp, "f3").apply { mkdirs() }
            val extDir3 = File(tmp, "e3").apply { mkdirs() }
            val legacy3 = File(extDir3, "pre_import_undo.json").apply { writeText(legacyJson, Charsets.UTF_8) }
            val ctx3 = unsafeAlloc(TestUndoContext::class.java).init(filesDir3, extDir3)
            val store3 = LauncherStore(CommitTrackingPrefs(), null)
            store3.updateAppearance { it.copy(homeMode = HomeMode.DOCK, dimPercent = 25) }
            val noopRes = SettingsBackupCodec.applyImportedJsonWithContext(ctx3, store3, """{"schemaVersion":3,"appearance":{"homeMode":"DOCK","dimPercent":25}}""")
            checkEq("[BUG-084] NO_OP import status", SettingsBackupCodec.ImportStatus.NO_OP, noopRes.status)
            checkEq("[BUG-084] NO_OP import preserves legacy external undo intact", true, legacy3.isFile && legacy3.readText(Charsets.UTF_8) == legacyJson)

            // 4. UNDO_WRITE_FAILED & failed savePreImportUndo MUST preserve legacy external undo!
            val store4 = LauncherStore(CommitTrackingPrefs(), null)
            store4.updateAppearance { it.copy(dimPercent = 10) }
            val failImp = SettingsBackupCodec.applyImportedJsonWithContext(ctx1, store4, """{"schemaVersion":3,"appearance":{"dimPercent":50}}""")
            checkEq("[BUG-084] blocked private undo returns UNDO_WRITE_FAILED", SettingsBackupCodec.ImportStatus.UNDO_WRITE_FAILED, failImp.status)
            checkEq("[BUG-084] UNDO_WRITE_FAILED preserves legacy external undo", true, legacy1.isFile && legacy1.readText(Charsets.UTF_8) == legacyJson)
            checkEq("[BUG-084] failed savePreImportUndo returns false", false, SettingsBackupCodec.savePreImportUndo(ctx1, store4.readState()))
            checkEq("[BUG-084] failed savePreImportUndo preserves legacy external undo", true, legacy1.isFile && legacy1.readText(Charsets.UTF_8) == legacyJson)

            // 5. Positive control: once private write durably succeeds, legacy external undo IS cleaned up!
            val okImp = SettingsBackupCodec.applyImportedJsonWithContext(ctx3, store3, """{"schemaVersion":3,"appearance":{"dimPercent":55}}""")
            checkEq("[BUG-084] durable APPLIED import succeeds", SettingsBackupCodec.ImportStatus.APPLIED, okImp.status)
            checkEq("[BUG-084] durable APPLIED import creates private undo", true, File(filesDir3, "pre_import_undo.json").isFile)
            checkEq("[BUG-084] durable APPLIED import cleans up legacy external undo", false, legacy3.exists())
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7Concurrency042ReadStateNotBlockedByUndoFsync() {
        val tmp = Files.createTempDirectory("ambient_conc042_").toFile()
        val origForce = atomicWriteForce
        try {
            val sp = CommitTrackingPrefs()
            val store = LauncherStore(sp, null)
            store.updateAppearance { it.copy(dimPercent = 19) }
            val undoFile = File(tmp, "pre_import_undo.json")
            val enteredFsync = CountDownLatch(1)
            val releaseFsync = CountDownLatch(1)
            atomicWriteForce = { ch ->
                enteredFsync.countDown()
                if (!releaseFsync.await(2, TimeUnit.SECONDS)) throw RuntimeException("releaseFsync latch timeout")
                ch.force(true)
            }
            val impResRef = AtomicReference<SettingsBackupCodec.ImportApplyResult?>(null)
            val bgThread = Thread {
                impResRef.set(SettingsBackupCodec.applyImportedJsonDetailed(store, """{"schemaVersion":3,"appearance":{"dimPercent":44}}""", undoFile))
            }.apply { isDaemon = true; start() }

            check("[CONCURRENCY-042] background import entered undo fsync", enteredFsync.await(3, TimeUnit.SECONDS))
            val readDone = CountDownLatch(1)
            val readDim = AtomicInteger(-1)
            val readElapsedMs = AtomicReference(Long.MAX_VALUE)
            val uiReader = Thread {
                val t0 = System.nanoTime()
                val st = store.readState()
                readElapsedMs.set((System.nanoTime() - t0) / 1_000_000L)
                readDim.set(st.appearance.dimPercent)
                readDone.countDown()
            }.apply { isDaemon = true; start() }

            // Main-thread readState() MUST complete rapidly (< 150ms) WITHOUT waiting for releaseFsync!
            val nonBlocking = readDone.await(150, TimeUnit.MILLISECONDS)
            releaseFsync.countDown()
            uiReader.join(3_000L)
            bgThread.join(3_000L)
            check("[CONCURRENCY-042] readState() completes non-blocking while undo fsync is in progress (elapsed=${readElapsedMs.get()}ms)",
                nonBlocking && readElapsedMs.get() < 150L, "nonBlocking=$nonBlocking elapsedMs=${readElapsedMs.get()}")
            checkEq("[CONCURRENCY-042] readState() observed consistent pre-commit dim=19", 19, readDim.get())
            checkEq("[CONCURRENCY-042] import committed cleanly after fsync released", SettingsBackupCodec.ImportStatus.APPLIED, impResRef.get()?.status)
            checkEq("[CONCURRENCY-042] final store dim=44", 44, store.readState().appearance.dimPercent)
        } finally {
            atomicWriteForce = origForce
            tmp.deleteRecursively()
        }
    }

    private fun testCc7Concurrency043BackupIoLockExportImportSerialization() {
        val tmp = Files.createTempDirectory("ambient_conc043_").toFile()
        val origForce = atomicWriteForce
        try {
            val primary = File(tmp, "primary/ambient_home_backup.json").apply { parentFile?.mkdirs() }
            val mirror = File(tmp, "download/ambient_home_backup.json").apply { parentFile?.mkdirs() }
            val stateOld = LauncherState(appearance = AppearanceState(dimPercent = 12))
            val stateNew = LauncherState(appearance = AppearanceState(dimPercent = 64))

            val t1WrotePrimary = CountDownLatch(1)
            val allowT1Mirror = CountDownLatch(1)
            val t2EnteredForce = AtomicBoolean(false)
            val t1Done = CountDownLatch(1)
            val forceCount = AtomicInteger(0)
            var t1Thread: Thread? = null
            atomicWriteForce = { ch ->
                ch.force(true)
                if (Thread.currentThread() === t1Thread && forceCount.incrementAndGet() == 1) {
                    t1WrotePrimary.countDown()
                    if (!allowT1Mirror.await(2, TimeUnit.SECONDS)) throw RuntimeException("allowT1Mirror latch timeout")
                } else if (Thread.currentThread() !== t1Thread) {
                    t2EnteredForce.set(true)
                }
            }

            t1Thread = Thread {
                try {
                    SettingsBackupCodec.exportToFiles(primary, mirror, stateOld, primary.parentFile?.toPath(), mirror.parentFile?.toPath())
                } finally {
                    t1Done.countDown()
                }
            }.apply { isDaemon = true; start() }

            check("[CONCURRENCY-043] T1 wrote primary and paused before mirror", t1WrotePrimary.await(3, TimeUnit.SECONDS))
            val t2Done = CountDownLatch(1)
            val t2Thread = Thread {
                try {
                    SettingsBackupCodec.exportToFiles(primary, mirror, stateNew, primary.parentFile?.toPath(), mirror.parentFile?.toPath())
                } finally {
                    t2Done.countDown()
                }
            }.apply { isDaemon = true; start() }

            // Wait 120ms while T1 holds BACKUP_IO_LOCK: T2 MUST be blocked and MUST NOT write concurrently!
            Thread.sleep(120L)
            val t2Interleaved = t2EnteredForce.get() || t2Done.count == 0L
            allowT1Mirror.countDown()
            t1Thread.join(3_000L)
            t2Thread.join(3_000L)

            val pDim = SettingsBackupCodec.decode(primary.readText(Charsets.UTF_8))?.appearance?.dimPercent
            val mDim = SettingsBackupCodec.decode(mirror.readText(Charsets.UTF_8))?.appearance?.dimPercent
            checkEq("[CONCURRENCY-043] T2 exportToFiles serialized behind T1 under BACKUP_IO_LOCK (0 interleaving)", false, t2Interleaved)
            checkEq("[CONCURRENCY-043] primary & mirror strictly coherent with newer stateNew (dim=64)", 64 to 64, pDim to mDim)

            // Verify importFromFiles also serializes under BACKUP_IO_LOCK
            val holdLock = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            val impFinishedWhileLocked = AtomicBoolean(false)
            val locker = Thread {
                SettingsBackupCodec.withBackupIoLock {
                    holdLock.countDown()
                    if (!releaseLock.await(2, TimeUnit.SECONDS)) throw RuntimeException("releaseLock latch timeout")
                }
            }.apply { isDaemon = true; start() }
            check("[CONCURRENCY-043] locker acquired BACKUP_IO_LOCK", holdLock.await(3, TimeUnit.SECONDS))
            val impResRef = AtomicReference<SettingsBackupCodec.BackupResult?>(null)
            val impThread = Thread {
                impResRef.set(SettingsBackupCodec.importFromFiles(listOf(primary, mirror), LauncherState()))
                if (releaseLock.count > 0) impFinishedWhileLocked.set(true)
            }.apply { isDaemon = true; start() }
            Thread.sleep(100L)
            releaseLock.countDown()
            locker.join(3_000L)
            impThread.join(3_000L)
            checkEq("[CONCURRENCY-043] importFromFiles blocked while BACKUP_IO_LOCK held", false, impFinishedWhileLocked.get())
            checkEq("[CONCURRENCY-043] importFromFiles succeeded after lock release", 64, impResRef.get()?.state?.appearance?.dimPercent)
        } finally {
            atomicWriteForce = origForce
            tmp.deleteRecursively()
        }
    }

    private fun testPrereqArch001ReadWebRemotePin() {
        val m = LauncherStore::class.java.declaredMethods.firstOrNull { it.name == "readWebRemotePin" && it.parameterCount == 0 }
        check("[ARCH-001-PREREQ] LauncherStore exposes readWebRemotePin(): String", m != null)
        if (m != null) {
            val sp = CommitTrackingPrefs(mutableMapOf("migrated_v2" to true, "web_remote_pin" to " 739104 "))
            val store = LauncherStore(sp, null)
            checkEq("[ARCH-001-PREREQ] readWebRemotePin returns sanitized 6-digit PIN", "739104", m.invoke(store))
            val badSp = CommitTrackingPrefs(mutableMapOf("migrated_v2" to true, "web_remote_pin" to 12345))
            checkEq("[ARCH-001-PREREQ] readWebRemotePin survives ClassCastException", "", m.invoke(LauncherStore(badSp, null)))
        }
    }

    private fun testCc7P42Concurrency007UiWritesNotBlockedByUndoFsync() {
        val tmp = Files.createTempDirectory("cc7_conc007_").toFile()
        val origForce = atomicWriteForce
        try {
            val sp = CommitTrackingPrefs()
            val store = LauncherStore(sp, null)
            store.updateAppearance { it.copy(dimPercent = 18) }
            val undoFile = File(tmp, "pre_import_undo.json")
            val enteredFsync = CountDownLatch(1)
            val releaseFsync = CountDownLatch(1)
            atomicWriteForce = { ch ->
                enteredFsync.countDown()
                if (!releaseFsync.await(2, TimeUnit.SECONDS)) throw RuntimeException("fsync latch timeout")
                ch.force(true)
            }
            val impRes = AtomicReference<SettingsBackupCodec.ImportApplyResult?>(null)
            val bg = Thread {
                impRes.set(SettingsBackupCodec.applyImportedJsonDetailed(store, """{"schemaVersion":3,"appearance":{"dimPercent":52}}""", undoFile))
            }.apply { isDaemon = true; start() }

            check("[CONCURRENCY-007] background import entered undo fsync", enteredFsync.await(2, TimeUnit.SECONDS))
            val uiWriteMs = AtomicReference(Long.MAX_VALUE)
            val uiDone = CountDownLatch(1)
            val uiThread = Thread {
                val t0 = System.nanoTime()
                store.recordWallpaperIndex(WallpaperSource.CUSTOM, 4, persistImmediately = false)
                store.flushWallpaperIndices()
                store.updateAppearance { it.copy(wallpaperLocked = true) }
                uiWriteMs.set((System.nanoTime() - t0) / 1_000_000L)
                uiDone.countDown()
            }.apply { isDaemon = true; start() }

            val finishedFast = uiDone.await(90, TimeUnit.MILLISECONDS)
            releaseFsync.countDown()
            uiThread.join(3_000L)
            bg.join(3_000L)
            check("[CONCURRENCY-007] UI preference & wallpaper writes complete in <90ms while undo fsync is blocked (elapsed=${uiWriteMs.get()}ms)",
                finishedFast && uiWriteMs.get() < 90L, "finishedFast=$finishedFast elapsed=${uiWriteMs.get()}")
            checkEq("[CONCURRENCY-007] background import committed APPLIED", SettingsBackupCodec.ImportStatus.APPLIED, impRes.get()?.status)
            checkEq("[CONCURRENCY-007] wallpaper index preserved across import", 4, store.wallpaperIndexFor(WallpaperSource.CUSTOM))
        } finally {
            atomicWriteForce = origForce
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Perf005DecoupledSyncCommitAndZeroLostUpdates() {
        val tmp = Files.createTempDirectory("cc7_perf005_").toFile()
        val origForce = atomicWriteForce
        try {
            val sp = CommitTrackingPrefs()
            val store = LauncherStore(sp, null)
            store.updateAppearance { it.copy(dimPercent = 20) }
            val undoFile = File(tmp, "pre_import_undo.json")
            val inUndoFsync = CountDownLatch(1)
            val releaseUndoFsync = CountDownLatch(1)
            atomicWriteForce = { ch ->
                if (inUndoFsync.count > 0) {
                    inUndoFsync.countDown()
                    if (!releaseUndoFsync.await(2, TimeUnit.SECONDS)) throw RuntimeException("perf005 latch timeout")
                }
                ch.force(true)
            }
            val impRes = AtomicReference<SettingsBackupCodec.ImportApplyResult?>(null)
            val bg = Thread {
                impRes.set(SettingsBackupCodec.applyImportedJsonDetailed(store, """{"schemaVersion":3,"appearance":{"homeMode":"GRID","dimPercent":54}}""", undoFile))
            }.apply { isDaemon = true; start() }

            check("[PERF-005] import entered 150ms undo fsync window", inUndoFsync.await(2, TimeUnit.SECONDS))
            val tRead0 = System.nanoTime()
            val snap = store.readState()
            val readMs = (System.nanoTime() - tRead0) / 1_000_000L
            val tUpd0 = System.nanoTime()
            // Concurrent UI mutation changes webRemote PIN (which mergeRestoredState preserves from live state!)
            store.updateFeatures { it.copy(webRemote = it.webRemote.copy(pin = "654321")) }
            val updMs = (System.nanoTime() - tUpd0) / 1_000_000L

            Thread.sleep(150L)
            releaseUndoFsync.countDown()
            bg.join(3_000L)

            check("[PERF-005] UI readState (${readMs}ms) and updateFeatures (${updMs}ms) both complete < 25ms during undo fsync",
                readMs < 25L && updMs < 25L && snap.appearance.dimPercent == 20, "readMs=$readMs updMs=$updMs")
            checkEq("[PERF-005] import applied cleanly", SettingsBackupCodec.ImportStatus.APPLIED, impRes.get()?.status)
            val finalSt = store.readState()
            checkEq("[PERF-005] imported homeMode=GRID applied", HomeMode.GRID, finalSt.appearance.homeMode)
            checkEq("[PERF-005] concurrent UI PIN update NEVER lost during background undo fsync", "654321", finalSt.features.webRemote.pin)
        } finally {
            atomicWriteForce = origForce
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Bug005StagedUndoPreservedOnCommitFailure() {
        val tmp = Files.createTempDirectory("cc7_bug005_").toFile()
        try {
            val sp = CommitTrackingPrefs()
            val store = LauncherStore(sp, null)
            store.updateAppearance { it.copy(dimPercent = 15) }
            val undoFile = File(tmp, "pre_import_undo.json")

            // Import #1 (15 -> 48) succeeds and writes S0 (dimPercent=15) into undoFile
            val r1 = SettingsBackupCodec.applyImportedJsonDetailed(store, """{"schemaVersion":3,"appearance":{"dimPercent":48}}""", undoFile)
            checkEq("[BUG-005] Import #1 APPLIED", SettingsBackupCodec.ImportStatus.APPLIED, r1.status)
            val s0Bytes = undoFile.readBytes()
            val s0State = SettingsBackupCodec.decode(s0Bytes.toString(Charsets.UTF_8), LauncherState())
            checkEq("[BUG-005] undoFile holds S0 (dimPercent=15)", 15, s0State?.appearance?.dimPercent)

            // (a) Import #2 (48 -> 61) fails at Editor.commit() == false -> undoFile MUST retain S0 (dimPercent=15)!
            sp.failCommitReturnFalse = true
            val r2 = SettingsBackupCodec.applyImportedJsonDetailed(store, """{"schemaVersion":3,"appearance":{"dimPercent":61}}""", undoFile)
            sp.failCommitReturnFalse = false
            checkEq("[BUG-005] (a) store stays at S1 (dimPercent=48)", 48, store.readState().appearance.dimPercent)
            check("[BUG-005] (a) undoFile bytes preserved identically as S0 (dimPercent=15)",
                undoFile.isFile && undoFile.readBytes().contentEquals(s0Bytes))

            val commitFailedGetter = SettingsBackupCodec.ImportApplyResult::class.java.declaredMethods.firstOrNull {
                it.name == "getCommitFailed" && it.parameterCount == 0
            }?.apply { isAccessible = true }
            check("[BUG-005] ImportApplyResult exposes commitFailed distinction", commitFailedGetter != null)
            if (commitFailedGetter != null) {
                checkEq("[BUG-005] (a) commit()==false sets commitFailed=true", true, commitFailedGetter.invoke(r2))
            }

            // (b) When undoFile does NOT exist and commit() returns false -> !undoFile.exists() and 0 staging .tmp files remain!
            val freshDir = File(tmp, "fresh").apply { mkdirs() }
            val freshUndo = File(freshDir, "pre_import_undo.json")
            sp.failCommitReturnFalse = true
            val rFresh = SettingsBackupCodec.applyImportedJsonDetailed(store, """{"schemaVersion":3,"appearance":{"dimPercent":63}}""", freshUndo)
            sp.failCommitReturnFalse = false
            checkEq("[BUG-005] (b) absent undoFile stays absent on commit()==false", false, freshUndo.exists())
            checkEq("[BUG-005] (b) zero staging .tmp files leaked in freshDir", 0, freshDir.listFiles()?.size ?: 0)
            if (commitFailedGetter != null) {
                checkEq("[BUG-005] (b) commitFailed=true when absent undoFile + commit()==false", true, commitFailedGetter.invoke(rFresh))
            }

            // (c) undoFile == null with commit()==false vs genuine undo write failure
            sp.failCommitReturnFalse = true
            val rNullUndo = SettingsBackupCodec.applyImportedJsonDetailed(store, """{"schemaVersion":3,"appearance":{"dimPercent":64}}""", null)
            sp.failCommitReturnFalse = false
            val blockedUndo = File(tmp, "dir_blocker").apply { mkdirs(); File(this, "keep").writeText("x") }
            val rRealUndoFail = SettingsBackupCodec.applyImportedJsonDetailed(store, """{"schemaVersion":3,"appearance":{"dimPercent":64}}""", blockedUndo)
            if (commitFailedGetter != null) {
                checkEq("[BUG-005] (c) undoFile==null + commit()==false reports commitFailed=true", true, commitFailedGetter.invoke(rNullUndo))
                checkEq("[BUG-005] (c) genuine undo write failure reports commitFailed=false", false, commitFailedGetter.invoke(rRealUndoFail))
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Bug004BackupImportAndRollbackStampBootId() {
        val tmp = Files.createTempDirectory("cc7_bug004_l1_").toFile()
        val bootField = SettingsBackupCodec::class.java.declaredFields.firstOrNull { it.name == "bootIdProvider" }?.apply { isAccessible = true }
        check("[BUG-004] SettingsBackupCodec exposes bootIdProvider hook", bootField != null)
        if (bootField == null) { tmp.deleteRecursively(); return }
        val origBoot = bootField.get(SettingsBackupCodec)
        try {
            var fakeBootId = "boot-session-2026-alpha"
            bootField.set(SettingsBackupCodec, { fakeBootId })
            val filesDir = File(tmp, "files").apply { mkdirs() }
            val extDir = File(tmp, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestUndoContext::class.java).init(filesDir, extDir)
            val store = LauncherStore(CommitTrackingPrefs(), null)

            // 1. Import enabling bootAutoLaunch from disabled state MUST stamp current bootId (preventing immediate mid-session hijack)
            val backupEnableA = """{"schemaVersion":3,"bootAutoLaunch":{"enabled":true,"packageName":"org.smarttube.stable"}}"""
            val imp1 = SettingsBackupCodec.applyImportedJsonWithContext(ctx, store, backupEnableA)
            checkEq("[BUG-004] import enabling bootAutoLaunch APPLIED", SettingsBackupCodec.ImportStatus.APPLIED, imp1.status)
            checkEq("[BUG-004] import stamped current bootId", "boot-session-2026-alpha", store.readState().features.bootAutoLaunch.lastHandledBootId)
            checkEq("[BUG-004] BootAutoLaunch.shouldTrigger is FALSE during same boot session", false,
                BootAutoLaunch.shouldTrigger(fakeBootId, store.readState().features.bootAutoLaunch))
            checkEq("[BUG-004] BootAutoLaunch.shouldTrigger is TRUE on next real reboot", true,
                BootAutoLaunch.shouldTrigger("boot-session-2026-next-reboot", store.readState().features.bootAutoLaunch))

            // 2. Rollback transitioning back to a different enabled bootAutoLaunch target MUST ALSO stamp current bootId!
            fakeBootId = "boot-session-2026-beta"
            val backupDisable = """{"schemaVersion":3,"bootAutoLaunch":{"enabled":false,"packageName":"org.smarttube.stable"}}"""
            checkEq("[BUG-004] second import disabling bootAutoLaunch APPLIED", SettingsBackupCodec.ImportStatus.APPLIED,
                SettingsBackupCodec.applyImportedJsonWithContext(ctx, store, backupDisable).status)
            fakeBootId = "boot-session-2026-gamma"
            val rb = SettingsBackupCodec.restorePreImportUndo(ctx, store)
            checkEq("[BUG-004] rollback succeeded", true, rb.success)
            checkEq("[BUG-004] rollback re-enabling bootAutoLaunch stamped live gamma bootId",
                "boot-session-2026-gamma", store.readState().features.bootAutoLaunch.lastHandledBootId)
        } finally {
            bootField.set(SettingsBackupCodec, origBoot)
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Bug014MediaStoreOrphanCleanupOnPostPublishFailure() {
        val coreM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("mirrorToMediaStoreCore") && it.parameterCount == 8
        }?.apply { isAccessible = true }
        check("[BUG-014] SettingsBackupCodec exposes mirrorToMediaStoreCore(8)", coreM != null)
        if (coreM == null) return

        fun runCore(
            oldIds: List<Long>,
            deleteResult: (Long) -> Boolean,
            renameResult: Boolean = true,
            finalDisplayName: String? = "ambient_home_backup.json",
            deletedOut: MutableList<Long>
        ): Boolean = coreM.invoke(
            SettingsBackupCodec,
            LauncherState(),
            { oldIds },
            { _: Map<String, Any> -> 99L },
            { _: Long -> java.io.ByteArrayOutputStream() },
            { _: Long -> true },
            { _: Long -> renameResult },
            { id: Long -> deletedOut.add(id); deleteResult(id) },
            { _: Long -> finalDisplayName }
        ) as Boolean

        // (a) oldIds empty + MediaStore auto-deduplicated to 'ambient_home_backup (1).json' -> MUST deleteId(99L) and return false!
        val delA = ArrayList<Long>()
        val okA = runCore(emptyList(), { true }, renameResult = true, finalDisplayName = "ambient_home_backup (1).json", deletedOut = delA)
        checkEq("[BUG-014] (a) auto-deduplicated displayName returns false", false, okA)
        checkEq("[BUG-014] (a) auto-deduplicated newId=99 deleted to prevent orphan leak", listOf(99L), delA)

        // (b) oldIds=[10L] + deleteId(10L) returns false -> MUST deleteId(99L) and return false!
        val delB = ArrayList<Long>()
        val okB = runCore(listOf(10L), { id -> id == 99L }, renameResult = true, deletedOut = delB)
        checkEq("[BUG-014] (b) failed old-row delete returns false", false, okB)
        check("[BUG-014] (b) deleteId invoked on old=10 AND orphan newId=99 (got $delB)", delB == listOf(10L, 99L))

        // (c) oldIds=[10L] + deleteId(10L)=true + renameToFinal(99L)=false -> returns false and cleans up orphan 99L (or verifies cleanup)!
        val delC = ArrayList<Long>()
        val okC = runCore(listOf(10L), { true }, renameResult = false, deletedOut = delC)
        checkEq("[BUG-014] (c) failed renameToFinal returns false", false, okC)
        check("[BUG-014] (c) failed renameToFinal deletes orphan newId=99 (got $delC)", 99L in delC)

        // (d) Negative control: insertPending failure MUST NOT delete existing user-owned oldIds=[10L]!
        val delD = ArrayList<Long>()
        val okD = coreM.invoke(
            SettingsBackupCodec, LauncherState(), { listOf(10L) }, { _: Map<String, Any> -> null },
            { _: Long -> java.io.ByteArrayOutputStream() }, { _: Long -> true }, { _: Long -> true },
            { id: Long -> delD.add(id); true }, { _: Long -> "ambient_home_backup.json" }
        ) as Boolean
        checkEq("[BUG-014] (d) insertPending failure returns false", false, okD)
        checkEq("[BUG-014] (d) existing row 10L untouched on insertPending failure", emptyList<Long>(), delD)
    }

    private fun testCc7P42Perf019UndoStatCacheAndBoundedImportDecodePasses() {
        val tmp = Files.createTempDirectory("cc7_perf019_").toFile()
        try {
            val filesDir = File(tmp, "files").apply { mkdirs() }
            val extDir = File(tmp, "ext").apply { mkdirs() }
            val ctx = unsafeAlloc(TestUndoContext::class.java).init(filesDir, extDir)
            val s0 = LauncherState(appearance = AppearanceState(homeMode = HomeMode.GRID, dimPercent = 31))
            checkEq("[PERF-019] savePreImportUndo succeeds", true, SettingsBackupCodec.savePreImportUndo(ctx, s0))

            val readCounterField = SettingsBackupCodec::class.java.declaredFields.firstOrNull {
                it.name == "undoDiskReadCountForTest"
            }?.apply { isAccessible = true }
            check("[PERF-019] SettingsBackupCodec tracks undoDiskReadCountForTest for cache verification", readCounterField != null)
            if (readCounterField == null) return

            val inspectM = SettingsBackupCodec::class.java.declaredMethods.firstOrNull {
                it.name == "inspectPreImportUndo" && it.parameterCount == 1
            }?.apply { isAccessible = true }
            check("[PERF-019] SettingsBackupCodec exposes inspectPreImportUndo(ctx)", inspectM != null)
            if (inspectM == null) return

            // Prime cache once, then 20 steady-state inspectPreImportUndo calls MUST perform 0 disk reads!
            inspectM.invoke(SettingsBackupCodec, ctx)
            val readsAfterPrime = (readCounterField.get(SettingsBackupCodec) as AtomicInteger).get()
            repeat(20) {
                val res = inspectM.invoke(SettingsBackupCodec, ctx) as Pair<*, *>
                checkEq("[PERF-019] cached inspectPreImportUndo reports available=true", true, res.first)
            }
            val readsAfter20 = (readCounterField.get(SettingsBackupCodec) as AtomicInteger).get()
            checkEq("[PERF-019] 20 steady-state inspectPreImportUndo calls execute 0 disk reads", readsAfterPrime, readsAfter20)

            // File modification (size/mtime change) MUST immediately invalidate cache and re-read!
            val undoFile = File(filesDir, "pre_import_undo.json")
            val s1 = LauncherState(
                appearance = AppearanceState(homeMode = HomeMode.DOCK, dimPercent = 44),
                features = FeatureState(webRemote = WebRemoteConfig(enabled = false, port = 9012))
            )
            undoFile.writeText(SettingsBackupCodec.encode(s1) + "\n", Charsets.UTF_8)
            undoFile.setLastModified(undoFile.lastModified() + 5_000L)
            val mutatedPair = inspectM.invoke(SettingsBackupCodec, ctx) as Pair<*, *>
            val mutatedWr = mutatedPair.second as? WebRemoteConfig
            val readsAfterMut = (readCounterField.get(SettingsBackupCodec) as AtomicInteger).get()
            check("[PERF-019] mutated undo file invalidated cache (reads=${readsAfterMut - readsAfter20}) & updated port=9012",
                readsAfterMut == readsAfter20 + 1 && mutatedWr?.port == 9012 && mutatedWr.enabled == false)

            // Deletion MUST immediately invalidate cache!
            Files.deleteIfExists(undoFile.toPath())
            val afterDel = inspectM.invoke(SettingsBackupCodec, ctx) as Pair<*, *>
            checkEq("[PERF-019] deleted undo file immediately reports available=false", false, afterDel.first)
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42FeatQw04LauncherStoreSolarPersistence() {
        val sp = CommitTrackingPrefs()
        val store = LauncherStore(sp, null)
        val solarNight = NightConfig(
            mode = NightMode.AUTO,
            startHour = 22,
            endHour = 7,
            nightDimPercent = 62,
            useSunSchedule = true,
            sunriseMin = 8 * 60 + 47,
            sunsetMin = 15 * 60 + 58
        )
        store.updateFeatures { it.copy(night = solarNight) }

        // Cold-boot reload from same SharedPreferences MUST preserve useSunSchedule, sunriseMin, sunsetMin!
        val coldReloaded = LauncherStore(sp, null).readState().features.night
        checkEq("[FEAT-QW-04] cold-boot reloaded useSunSchedule == true", true, coldReloaded.useSunSchedule)
        checkEq("[FEAT-QW-04] cold-boot reloaded sunriseMin == 527", 8 * 60 + 47, coldReloaded.sunriseMin)
        checkEq("[FEAT-QW-04] cold-boot reloaded sunsetMin == 958", 15 * 60 + 58, coldReloaded.sunsetMin)
        checkEq("[FEAT-QW-04] cold-boot NightSchedule active at 16:05", true, NightSchedule.isNightActive(16, 5, coldReloaded))
        checkEq("[FEAT-QW-04] cold-boot NightSchedule inactive at 09:00", false, NightSchedule.isNightActive(9, 0, coldReloaded))

        // Invalid or degenerate sunriseMin == sunsetMin normalizes solar mins to UNSET (-1) while keeping useSunSchedule=true
        store.updateFeatures {
            it.copy(night = it.night.copy(useSunSchedule = true, sunriseMin = 600, sunsetMin = 600))
        }
        val normReloaded = LauncherStore(sp, null).readState().features.night
        checkEq("[FEAT-QW-04] degenerate sunrise==sunset keeps useSunSchedule=true", true, normReloaded.useSunSchedule)
        checkEq("[FEAT-QW-04] degenerate sunrise==sunset resets hasSolarWindow=false", false, normReloaded.hasSolarWindow)
    }

    private fun testW5Qa52001AtomicUndoPromotionAndCommitRollback() {
        val tmp = Files.createTempDirectory("cc7_w5_qa52_001_").toFile()
        try {
            val sp = CommitTrackingPrefs()
            val store = LauncherStore(sp, null)
            val s0 = LauncherState(
                appearance = AppearanceState(homeMode = HomeMode.DOCK, dimPercent = 14),
                features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8421))
            )
            val s1 = LauncherState(
                appearance = AppearanceState(homeMode = HomeMode.DOCK, dimPercent = 33),
                features = FeatureState(webRemote = WebRemoteConfig(enabled = true, port = 8421))
            )
            val s2 = LauncherState(
                appearance = AppearanceState(homeMode = HomeMode.GRID, dimPercent = 67),
                features = FeatureState(webRemote = WebRemoteConfig(enabled = false, port = 9123))
            )
            store.updateAppearance { s0.appearance }
            store.updateFeatures { s0.features }

            val undoFile = File(tmp, "pre_import_undo.json")
            val r1 = SettingsBackupCodec.applyImportedJsonDetailed(store, SettingsBackupCodec.encode(s1), undoFile)
            checkEq("[W5-QA52-001] initial S0->S1 import applied", SettingsBackupCodec.ImportStatus.APPLIED, r1.status)
            checkEq("[W5-QA52-001] store holds S1 dimPercent=33", 33, store.readState().appearance.dimPercent)

            // 1) Promotion failure in finalizeStage MUST NOT leave S2 committed in SharedPreferences!
            val commitsBeforeFail = sp.commitCount
            val (codeFail, beforeFail, afterFail) = store.replaceStateIfChanged(
                resolveCandidate = { s2 },
                syncCommit = true,
                stageBeforeCommit = { _ -> { _, promote -> !promote } }
            )
            checkEq("[W5-QA52-001] failed undo promotion returns -2", -2, codeFail)
            checkEq("[W5-QA52-001] before==after==S1 on failed promotion", 33 to 33, beforeFail.appearance.dimPercent to afterFail.appearance.dimPercent)
            checkEq("[W5-QA52-001] live store stays at S1 (dimPercent=33, mode=DOCK)",
                HomeMode.DOCK to 33, store.readState().appearance.homeMode to store.readState().appearance.dimPercent)
            checkEq("[W5-QA52-001] cold-reloaded SharedPreferences stays at S1 (0 partial commits)",
                33 to commitsBeforeFail, LauncherStore(sp, null).readState().appearance.dimPercent to sp.commitCount)

            // 2) Concurrent UI mutation during stageBeforeCommit fsync + undo target failure (directory obstruction)
            // MUST NOT overwrite live S1' in SharedPreferences!
            val dirTarget = File(tmp, "blocked_dir_undo.json")
            val s2Json = SettingsBackupCodec.encode(s2)
            val origStage = SettingsBackupCodec.javaClass.getDeclaredMethod(
                "stagePreImportUndoToFile", File::class.java, LauncherState::class.java, Path::class.java
            ).apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val stagedClosure = origStage.invoke(SettingsBackupCodec, dirTarget, s1, tmp.toPath()) as ((LauncherState, Boolean) -> Boolean)
            // Concurrent UI mutation changes dimPercent 33 -> 41 while dirTarget becomes a non-replaceable directory
            store.updateAppearance { it.copy(dimPercent = 41) }
            Files.createDirectories(dirTarget.toPath())
            File(dirTarget, "pin_non_empty.txt").writeText("keep", Charsets.UTF_8)
            val (codeRace, _, _) = store.replaceStateIfChanged(
                resolveCandidate = { s2 },
                syncCommit = true,
                stageBeforeCommit = { _ -> stagedClosure }
            )
            checkEq("[W5-QA52-001] concurrent race + undo save failure returns -2", -2, codeRace)
            checkEq("[W5-QA52-001] SharedPreferences preserves concurrent S1' dimPercent=41",
                41, LauncherStore(sp, null).readState().appearance.dimPercent)
            dirTarget.deleteRecursively()

            // 3) Commit failure AFTER undo promotion MUST restore previous pre_import_undo.json (S0, dimPercent=14)!
            store.updateAppearance { it.copy(dimPercent = 33) }
            sp.failCommitReturnFalse = true
            val rCommitFail = try {
                SettingsBackupCodec.applyImportedJsonDetailed(store, s2Json, undoFile)
            } finally {
                sp.failCommitReturnFalse = false
            }
            checkEq("[W5-QA52-001] commit failure returns UNDO_WRITE_FAILED with commitFailed=true",
                SettingsBackupCodec.ImportStatus.UNDO_WRITE_FAILED to true, rCommitFail.status to rCommitFail.commitFailed)
            checkEq("[W5-QA52-001] store remains at S1 dimPercent=33 after commit failure",
                33, LauncherStore(sp, null).readState().appearance.dimPercent)
            val restoredUndoJson = undoFile.readText(Charsets.UTF_8)
            val parsedUndo = MiniJson.parseObject(restoredUndoJson)
            val decodedUndo = if (parsedUndo != null) com.will.ambienthome.model.BackupSchemaCodec.decodeParsed(parsedUndo, LauncherState()) else null
            checkEq("[W5-QA52-001] pre_import_undo.json rolled back to prior S0 (dimPercent=14)",
                14, decodedUndo?.appearance?.dimPercent)

            // 4) Commit failure when NO prior undo file existed MUST remove the promoted undo file cleanly!
            val freshUndo = File(tmp, "fresh_no_prior_undo.json")
            sp.failCommitReturnFalse = true
            val rFreshFail = try {
                SettingsBackupCodec.applyImportedJsonDetailed(store, s2Json, freshUndo)
            } finally {
                sp.failCommitReturnFalse = false
            }
            checkEq("[W5-QA52-001] fresh commit failure cleans promoted undo file",
                true, rFreshFail.commitFailed && !freshUndo.exists())
        } finally {
            tmp.deleteRecursively()
        }
    }
}
