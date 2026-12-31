package com.will.ambienthome.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.media.session.PlaybackState
import android.os.Handler
import android.view.KeyEvent
import com.will.ambienthome.LanWebRemoteBackend
import com.will.ambienthome.LanWebRemoteService
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.AppearanceState
import com.will.ambienthome.model.AppsLayoutState
import com.will.ambienthome.model.BootAutoLaunchConfig
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.DiagnosticsSnapshot
import com.will.ambienthome.model.FeatureState
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.NowPlayingState
import com.will.ambienthome.model.RemoteApiHelpers
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.UsbVolumeInfo
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WeatherIcon
import com.will.ambienthome.model.WebRemoteConfig
import com.will.ambienthome.model.WebRemoteProtocol
import com.will.ambienthome.model.WolTarget
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Independent Hard-Test Suite for Data, Storage, Bridge, Weather, Wallpapers, Telemetry & WoL.
 * (LAN Web Remote HTTP server/router/protocol/QR tests live in LanWebRemoteTest.kt.)
 */
object DataAndRemoteTest {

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
        println("TEST_FILE=$fileName TEST_FILE_SHA256=${dig.joinToString("") { "%02x".format(it) }}")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        printTestFileSha256("DataAndRemoteTest.kt")
        val only = args.firstOrNull { it.startsWith("--only=") }?.removePrefix("--only=")
        if (only != null) {
            when (only) {
                "BUG-009" -> testBug009MidFadeCancellableState()
                "BUG-010" -> testBug010BlackoutTokenAndAsyncBridgeHome()
                "BUG-011" -> testBug011StaleGraceExpiryAndRestoreReschedule()
                "CONCURRENCY-003" -> testConcurrency003PendingResultOrderAndAnrGuard()
                "LEGAL-002" -> testLegal002ExactAlarmManifestReceiverAndSettingsFlow()
                "CONCURRENCY-020" -> testConcurrency020OffMainServiceAndSleepIo()
                "CONCURRENCY-021" -> testConcurrency021ServiceOnDestroyOrderingAndNoServiceLeak()
                "PROTO-007" -> {
                    testProto007VolumeIdDaemonParityAndWhitespaceConsistency()
                    testProto007AudioDeviceObserverVolumeParityAndLabelCap()
                }
                "PROTO-018" -> {
                    testProto018RootBridgeFractionalAfrWireContract()
                    testProto018SystemStatusExactFloatDisplayModes()
                }
                "QW-FT-03" -> testQwFt03StructuredBridgeAvailabilityDiagnostics()
                "CONCURRENCY-022" -> testConcurrency022RootBridgePasteAckWireContract()
                "BUG-065" -> testBug065AppRepositoryDynamicAliasAndNullSafety()
                "BUG-066" -> testBug066MediaSessionTokenFailoverAndMultiCandidateBind()
                "BUG-067" -> testBug067MediaSessionReadNowPlayingSnapshotAndFilter()
                "BUG-068" -> testBug068MediaSessionTransitionalStatesAndKeepAttached()
                "CONCURRENCY-030" -> testConcurrency030AppRepositoryLightCacheEpochAndTtl()
                "CONCURRENCY-031" -> testConcurrency031MediaSessionIdentityGuardsRollbackAndNoDeadCode()
                "PERF-004" -> testPerf004AppRepositoryBoundedLruRecycleAndBatchPackages()
                "SEC-001" -> testSec001AudioDeviceObserverPositiveAllowlist()
                "BUG-012" -> testBug012SystemStatusVpnPhysicalLanAndLinkLocalRanking()
                "CONCURRENCY-004" -> testConcurrency004TorrServeInterruptNoConnectNoPoisonAndUninstallClear()
                "PROTO-017" -> testProto017SystemStatusVpnHijackSkipAndIfaceFallback()
                "PROTO-008" -> testProto008WolSenderSsotDelegationAndMulticastParity()
                "QW-FT-02" -> testQwFt02MediaSessionIdempotentTransportRoutingAndAppLabel()
                "BUG-085" -> testCc7Bug085RootBridgePrecheckInsideTryCatch()
                "CC7-BUG-016" -> testCc7Bug016ExpiredAndCorruptPersistedCancelsAlarm()
                "CC7-BUG-017" -> testCc7Bug017FinishSleepExceptionRestoresAudioAndFocus()
                "CC7-CONCURRENCY-006" -> testCc7Concurrency006CurrentStateAtomicSnapshotRace()
                "CC7-CONCURRENCY-007" -> testCc7Concurrency007DropExpiredMainLooperAndNoStateLock()
                "CC7-CONCURRENCY-008" -> testCc7Concurrency008WakeCancelsDelayedHdmiSleep()
                "CC7-CONCURRENCY-009" -> testCc7Concurrency009HdmiSleepSerializedOnSleepIo()
                "CC7-SEC-011" -> testCc7Sec011BlackoutTokenTtlAndGenerationBinding()
                "CC7-BUG-007" -> testCc7Bug007AppRepositoryWolReservationFailClosedAndAliasCacheKey()
                "CC7-BUG-008" -> testCc7Bug008CacheTileIfAbsentSameBitmapNeverRecycled()
                "CC7-BUG-009" -> testCc7Bug009OpenAppInfoValidatesPackageAndInstalled()
                "CC7-PERF-001" -> testCc7Perf001ScanResistantTileCacheAndStaleEpochRetainAll()
                "CC7-SEC-010" -> testCc7Sec010WolDupBroadcastVpnFilterAndNetZeroParity()
                "CC7P42_BUG_056" -> testCc7P42Bug056AppRepositoryRealVsVirtualWolPartialLoad()
                "CC7P42_CONCURRENCY_004" -> testCc7P42Concurrency004SleepTimerUserWakeAbortsActiveFade()
                "CC7P42_CONCURRENCY_009" -> testCc7P42Concurrency009SleepTimerAtomicFocusNoLeakRace()
                "CC7P42_CONCURRENCY_023" -> testCc7P42Concurrency023SleepTimerLiveEmitStateNeverClobbersNewArm()
                "CC7P42_BUG_018" -> testCc7P42Bug018SleepTriggerRestoreGuardsPostSleepWindow()
                "CC7P42_BUG_019" -> testCc7P42Bug019SleepIoRejectionClearsBlackoutAndRoutesHdmiSleep()
                "CC7P42_PROTO_018" -> testCc7P42Proto018WolRejectsSlash24ZeroAndBindsPhysicalLan()
                else -> {
                    System.err.println("Unknown --only target: $only")
                    System.exit(2)
                }
            }
            println("DataAndRemoteTest[$only]: passed=$passed failed=$failed")
            if (failed > 0) System.exit(1)
            return
        }
        testColdStartSleepHdmiDispatcherBeforeRootBridge()
        testSettingsBackupPinProtectionAndRoundTrip()
        testLanCidrIndependentOracleExhaustive()
        testWallpaperFileHeaderMin64AndMagic()
        testWolMagicPacketOracleAndRealUdpWire()
        testRootBridgeInjectionFuzzAndTempDirTraps()
        testWeatherAdversarialParsingAndNegativeClockBackoff()
        testOnlineWallpaperUrlSecurityAndNegativeClockBackoff()
        testSystemStatusAdversarialMemThermalGpuAndNetwork()
        testSleepTriggerStateAndSmartTickDelay()
        testRootBridgeFifoOpsFaultInjectionAndDaemonParity()
        testWolSenderLanGuardAndDestinations()
        testWave42aWolAndArchitectureContracts()
        testWave42cBridgeDiagnosticsAndForceStopClassification()
        testWave42fRootBridgeHealthAndTrimCaches()
        testWave5R1BackupIdempotencyAndUndoLock()
        testWave5R2Mutant018ProbeFifoLiveLstatGuard()
        testBug009MidFadeCancellableState()
        testBug010BlackoutTokenAndAsyncBridgeHome()
        testBug011StaleGraceExpiryAndRestoreReschedule()
        testConcurrency003PendingResultOrderAndAnrGuard()
        testLegal002ExactAlarmManifestReceiverAndSettingsFlow()
        testConcurrency020OffMainServiceAndSleepIo()
        testConcurrency021ServiceOnDestroyOrderingAndNoServiceLeak()
        testProto007VolumeIdDaemonParityAndWhitespaceConsistency()
        testProto007AudioDeviceObserverVolumeParityAndLabelCap()
        testProto018RootBridgeFractionalAfrWireContract()
        testProto018SystemStatusExactFloatDisplayModes()
        testQwFt03StructuredBridgeAvailabilityDiagnostics()
        testConcurrency022RootBridgePasteAckWireContract()
        testBug065AppRepositoryDynamicAliasAndNullSafety()
        testBug066MediaSessionTokenFailoverAndMultiCandidateBind()
        testBug067MediaSessionReadNowPlayingSnapshotAndFilter()
        testBug068MediaSessionTransitionalStatesAndKeepAttached()
        testConcurrency030AppRepositoryLightCacheEpochAndTtl()
        testConcurrency031MediaSessionIdentityGuardsRollbackAndNoDeadCode()
        testPerf004AppRepositoryBoundedLruRecycleAndBatchPackages()
        testSec001AudioDeviceObserverPositiveAllowlist()
        testBug012SystemStatusVpnPhysicalLanAndLinkLocalRanking()
        testConcurrency004TorrServeInterruptNoConnectNoPoisonAndUninstallClear()
        testProto017SystemStatusVpnHijackSkipAndIfaceFallback()
        testProto008WolSenderSsotDelegationAndMulticastParity()
        testQwFt02MediaSessionIdempotentTransportRoutingAndAppLabel()
        testCc7Bug085RootBridgePrecheckInsideTryCatch()
        testPrereqSec009RootBridgeVolumeIdTightening()
        testCc7Bug016ExpiredAndCorruptPersistedCancelsAlarm()
        testCc7Bug017FinishSleepExceptionRestoresAudioAndFocus()
        testCc7Concurrency006CurrentStateAtomicSnapshotRace()
        testCc7Concurrency007DropExpiredMainLooperAndNoStateLock()
        testCc7Concurrency008WakeCancelsDelayedHdmiSleep()
        testCc7Concurrency009HdmiSleepSerializedOnSleepIo()
        testCc7Sec011BlackoutTokenTtlAndGenerationBinding()
        testCc7Bug007AppRepositoryWolReservationFailClosedAndAliasCacheKey()
        testCc7Bug008CacheTileIfAbsentSameBitmapNeverRecycled()
        testCc7Bug009OpenAppInfoValidatesPackageAndInstalled()
        testCc7Perf001ScanResistantTileCacheAndStaleEpochRetainAll()
        testCc7Sec010WolDupBroadcastVpnFilterAndNetZeroParity()
        testCc7P42Bug056AppRepositoryRealVsVirtualWolPartialLoad()
        testCc7P42Concurrency004SleepTimerUserWakeAbortsActiveFade()
        testCc7P42Concurrency009SleepTimerAtomicFocusNoLeakRace()
        testCc7P42Concurrency023SleepTimerLiveEmitStateNeverClobbersNewArm()
        testCc7P42Bug018SleepTriggerRestoreGuardsPostSleepWindow()
        testCc7P42Bug019SleepIoRejectionClearsBlackoutAndRoutesHdmiSleep()
        testCc7P42Proto018WolRejectsSlash24ZeroAndBindsPhysicalLan()

        println("DataAndRemoteTest: passed=$passed failed=$failed")
        if (failed > 0) System.exit(1)
    }

    // -------------------------------------------------------------------------
    // 1. SettingsBackupCodec Quick Security Smoke (full fuzz in LauncherStoreTest)
    // -------------------------------------------------------------------------

    private fun testSettingsBackupPinProtectionAndRoundTrip() {
        val orig = LauncherState(
            appearance = AppearanceState(
                homeMode = HomeMode.GRID,
                wallpaperSource = WallpaperSource.ONLINE_DAILY,
                wallpaperIntervalMin = 30,
                dimPercent = 35,
                showClock = false,
                ambientTimeoutMin = 10,
                clockStyle = AmbientClockStyle.ANALOG
            ),
            layout = AppsLayoutState(
                dockOrder = listOf("org.smarttube.stable", "ru.kinopoisk.tv"),
                pinnedPackages = listOf("org.smarttube.stable"),
                hiddenPackages = setOf("com.android.chrome")
            ),
            features = FeatureState(
                night = NightConfig(NightMode.ON, 23, 8, 60),
                sleepHdmiOff = false,
                weather = WeatherConfig("Казань", 55.7961, 49.1064),
                bootAutoLaunch = BootAutoLaunchConfig(true, "org.smarttube.stable", ""),
                wol = WolTarget("Домашний ПК", "AA:BB:CC:DD:EE:FF", "192.168.1.255"),
                webRemote = WebRemoteConfig(true, 8765, "482910")
            )
        )
        val json = SettingsBackupCodec.encode(orig)
        check("backup JSON omits plaintext PIN value", !json.contains("482910"))
        check("backup JSON omits pin key", !json.contains("\"pin\""))

        val existingDevice = LauncherState(
            features = FeatureState(webRemote = WebRemoteConfig(enabled = false, port = 8765, pin = "999888"))
        )
        val decoded = SettingsBackupCodec.decode(json, fallback = existingDevice)
        check("backup decode non-null", decoded != null)
        checkEq("backup round-trip appearance", orig.appearance, decoded?.appearance)
        checkEq("backup round-trip layout", orig.layout, decoded?.layout)
        checkEq(
            "backup round-trip features preserves device PIN",
            orig.features.copy(webRemote = orig.features.webRemote.copy(pin = "999888")),
            decoded?.features
        )
    }

    // -------------------------------------------------------------------------
    // 2. Independent Bit-Level LAN IP / CIDR Oracle (IPv4 + IPv6 + ::ffff:0:0/96)
    // -------------------------------------------------------------------------

    private fun refIsLanIpv4(b0: Int, b1: Int, b2: Int, b3: Int): Boolean {
        val ip = ((b0 and 0xFF) shl 24) or ((b1 and 0xFF) shl 16) or ((b2 and 0xFF) shl 8) or (b3 and 0xFF)
        if ((ip ushr 24) == 127) return true
        if ((ip ushr 24) == 10) return true
        if ((ip ushr 20) == 0xAC1) return true
        if ((ip ushr 16) == 0xC0A8) return true
        if ((ip ushr 16) == 0xA9FE) return true
        return false
    }

    private fun refIsLanBytes(bytes: ByteArray): Boolean {
        if (bytes.size == 4) {
            return refIsLanIpv4(bytes[0].toInt(), bytes[1].toInt(), bytes[2].toInt(), bytes[3].toInt())
        }
        if (bytes.size != 16) return false
        var isLoopback = bytes[15].toInt() == 1
        for (i in 0 until 15) if (bytes[i].toInt() != 0) isLoopback = false
        if (isLoopback) return true
        var isV4Mapped = (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF
        for (i in 0 until 10) if (bytes[i].toInt() != 0) isV4Mapped = false
        if (isV4Mapped) {
            return refIsLanIpv4(bytes[12].toInt(), bytes[13].toInt(), bytes[14].toInt(), bytes[15].toInt())
        }
        val h0 = bytes[0].toInt() and 0xFF
        val h1 = bytes[1].toInt() and 0xFF
        if ((h0 and 0xFE) == 0xFC) return true
        if (h0 == 0xFE && (h1 and 0xC0) == 0x80) return true
        return false
    }

    private fun ipv4Bytes(a: Int, b: Int, c: Int, d: Int): ByteArray =
        byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())

    private fun v4Mapped16(a: Int, b: Int, c: Int, d: Int): ByteArray = byteArrayOf(
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0xFF.toByte(), 0xFF.toByte(),
        a.toByte(), b.toByte(), c.toByte(), d.toByte()
    )

    private fun parseIpv6Hex16(hex32: String): ByteArray {
        val clean = hex32.replace(":", "")
        require(clean.length == 32)
        return ByteArray(16) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun testLanCidrIndependentOracleExhaustive() {
        val ipv4Vectors = listOf(
            "127.0.0.0" to ipv4Bytes(127, 0, 0, 0),
            "127.0.0.1" to ipv4Bytes(127, 0, 0, 1),
            "127.255.255.255" to ipv4Bytes(127, 255, 255, 255),
            "10.0.0.0" to ipv4Bytes(10, 0, 0, 0),
            "10.0.0.1" to ipv4Bytes(10, 0, 0, 1),
            "10.255.255.255" to ipv4Bytes(10, 255, 255, 255),
            "172.16.0.0" to ipv4Bytes(172, 16, 0, 0),
            "172.16.0.1" to ipv4Bytes(172, 16, 0, 1),
            "172.23.45.67" to ipv4Bytes(172, 23, 45, 67),
            "172.31.255.254" to ipv4Bytes(172, 31, 255, 254),
            "172.31.255.255" to ipv4Bytes(172, 31, 255, 255),
            "192.168.0.0" to ipv4Bytes(192, 168, 0, 0),
            "192.168.1.50" to ipv4Bytes(192, 168, 1, 50),
            "192.168.255.255" to ipv4Bytes(192, 168, 255, 255),
            "169.254.0.0" to ipv4Bytes(169, 254, 0, 0),
            "169.254.10.20" to ipv4Bytes(169, 254, 10, 20),
            "169.254.255.255" to ipv4Bytes(169, 254, 255, 255),
            "9.255.255.255" to ipv4Bytes(9, 255, 255, 255),
            "11.0.0.0" to ipv4Bytes(11, 0, 0, 0),
            "126.255.255.255" to ipv4Bytes(126, 255, 255, 255),
            "128.0.0.0" to ipv4Bytes(128, 0, 0, 0),
            "172.15.255.255" to ipv4Bytes(172, 15, 255, 255),
            "172.32.0.0" to ipv4Bytes(172, 32, 0, 0),
            "192.167.255.255" to ipv4Bytes(192, 167, 255, 255),
            "192.169.0.0" to ipv4Bytes(192, 169, 0, 0),
            "169.253.255.255" to ipv4Bytes(169, 253, 255, 255),
            "169.255.0.0" to ipv4Bytes(169, 255, 0, 0),
            "100.64.0.0 (CGNAT start)" to ipv4Bytes(100, 64, 0, 0),
            "100.64.0.1 (CGNAT)" to ipv4Bytes(100, 64, 0, 1),
            "100.100.100.100 (CGNAT)" to ipv4Bytes(100, 100, 100, 100),
            "100.127.255.255 (CGNAT end)" to ipv4Bytes(100, 127, 255, 255),
            "8.8.8.8 (public)" to ipv4Bytes(8, 8, 8, 8),
            "1.1.1.1 (public)" to ipv4Bytes(1, 1, 1, 1),
            "0.0.0.0 (unspecified)" to ipv4Bytes(0, 0, 0, 0),
            "224.0.0.1 (multicast)" to ipv4Bytes(224, 0, 0, 1),
            "255.255.255.255 (broadcast)" to ipv4Bytes(255, 255, 255, 255)
        )
        for ((label, raw) in ipv4Vectors) {
            val expected = refIsLanBytes(raw)
            val addr = InetAddress.getByAddress(raw)
            checkEq("LAN CIDR IPv4 InetAddress [$label]", expected, LanWebRemoteServer.isAllowedLanAddress(addr))
            checkEq("LAN CIDR IPv4 raw bytes [$label]", expected, WebRemoteProtocol.isAllowedLanBytes(raw))
        }

        val ipv6Vectors = listOf(
            "::1 (loopback)" to parseIpv6Hex16("0000:0000:0000:0000:0000:0000:0000:0001"),
            ":: (unspecified)" to parseIpv6Hex16("0000:0000:0000:0000:0000:0000:0000:0000"),
            "::2 (non-loopback)" to parseIpv6Hex16("0000:0000:0000:0000:0000:0000:0000:0002"),
            "fc00:: (ULA start)" to parseIpv6Hex16("fc00:0000:0000:0000:0000:0000:0000:0000"),
            "fd00::1 (ULA)" to parseIpv6Hex16("fd00:0000:0000:0000:0000:0000:0000:0001"),
            "fdff:ffff.. (ULA end)" to parseIpv6Hex16("fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff"),
            "fbff:ffff.. (below ULA)" to parseIpv6Hex16("fbff:ffff:ffff:ffff:ffff:ffff:ffff:ffff"),
            "fe00:: (above ULA)" to parseIpv6Hex16("fe00:0000:0000:0000:0000:0000:0000:0000"),
            "fe7f:ffff.. (below link-local)" to parseIpv6Hex16("fe7f:ffff:ffff:ffff:ffff:ffff:ffff:ffff"),
            "fe80:: (link-local start)" to parseIpv6Hex16("fe80:0000:0000:0000:0000:0000:0000:0000"),
            "fe80::1 (link-local)" to parseIpv6Hex16("fe80:0000:0000:0000:0000:0000:0000:0001"),
            "febf:ffff.. (link-local end)" to parseIpv6Hex16("febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff"),
            "fec0::1 (deprecated site-local)" to parseIpv6Hex16("fec0:0000:0000:0000:0000:0000:0000:0001"),
            "ff02::1 (multicast)" to parseIpv6Hex16("ff02:0000:0000:0000:0000:0000:0000:0001"),
            "2001:4860:4860::8888 (public)" to parseIpv6Hex16("2001:4860:4860:0000:0000:0000:0000:8888"),
            "::ffff:192.168.1.5 (mapped LAN)" to v4Mapped16(192, 168, 1, 5),
            "::ffff:10.0.0.1 (mapped LAN)" to v4Mapped16(10, 0, 0, 1),
            "::ffff:172.16.0.1 (mapped LAN)" to v4Mapped16(172, 16, 0, 1),
            "::ffff:172.31.255.255 (mapped LAN)" to v4Mapped16(172, 31, 255, 255),
            "::ffff:127.0.0.1 (mapped loopback)" to v4Mapped16(127, 0, 0, 1),
            "::ffff:169.254.1.2 (mapped link-local)" to v4Mapped16(169, 254, 1, 2),
            "::ffff:8.8.8.8 (mapped public)" to v4Mapped16(8, 8, 8, 8),
            "::ffff:1.1.1.1 (mapped public)" to v4Mapped16(1, 1, 1, 1),
            "::ffff:172.15.255.255 (mapped outside 172/12)" to v4Mapped16(172, 15, 255, 255),
            "::ffff:172.32.0.0 (mapped outside 172/12)" to v4Mapped16(172, 32, 0, 0),
            "::ffff:100.64.0.1 (mapped CGNAT)" to v4Mapped16(100, 64, 0, 1),
            "::ffff:0.0.0.0 (mapped unspec)" to v4Mapped16(0, 0, 0, 0),
            "::ffff:255.255.255.255 (mapped bcast)" to v4Mapped16(255, 255, 255, 255),
            "::fffe:192.168.1.5 (non-mapped prefix)" to parseIpv6Hex16("0000:0000:0000:0000:0000:fffe:c0a8:0105"),
            "0000::192.168.1.5 (deprecated v4-compat)" to parseIpv6Hex16("0000:0000:0000:0000:0000:0000:c0a8:0105")
        )
        for ((label, raw16) in ipv6Vectors) {
            val expected = refIsLanBytes(raw16)
            checkEq("LAN CIDR IPv6 raw16 [$label]", expected, WebRemoteProtocol.isAllowedLanBytes(raw16))
            val addr = InetAddress.getByAddress(raw16)
            checkEq("LAN CIDR IPv6 InetAddress [$label]", expected, LanWebRemoteServer.isAllowedLanAddress(addr))
        }
        checkEq("LAN CIDR rejects invalid 0-byte array", false, WebRemoteProtocol.isAllowedLanBytes(ByteArray(0)))
        checkEq("LAN CIDR rejects invalid 8-byte array", false, WebRemoteProtocol.isAllowedLanBytes(ByteArray(8)))

        val rng = Random(0xC1D4_9110L)
        var fuzzAllMatch = true
        var fuzzFail = ""
        repeat(100) { i ->
            val v4 = ByteArray(4).also { rng.nextBytes(it) }
            val exp = refIsLanBytes(v4)
            val act = WebRemoteProtocol.isAllowedLanBytes(v4)
            if (exp != act) {
                fuzzAllMatch = false
                if (fuzzFail.isEmpty()) fuzzFail = "v4 #$i ${v4.joinToString(".") { (it.toInt() and 0xFF).toString() }} exp=$exp act=$act"
            }
        }
        repeat(100) { i ->
            val v6 = ByteArray(16).also { rng.nextBytes(it) }
            if (i % 4 == 0) {
                when (i % 12) {
                    0 -> v6[0] = (0xFB + rng.nextInt(5)).toByte()
                    4 -> {
                        for (j in 0 until 10) v6[j] = 0
                        v6[10] = 0xFF.toByte(); v6[11] = 0xFF.toByte()
                    }
                    else -> { v6[0] = 0xFE.toByte(); v6[1] = (0x70 + rng.nextInt(0x60)).toByte() }
                }
            }
            val exp = refIsLanBytes(v6)
            val act = WebRemoteProtocol.isAllowedLanBytes(v6)
            if (exp != act) {
                fuzzAllMatch = false
                if (fuzzFail.isEmpty()) fuzzFail = "v6 #$i exp=$exp act=$act"
            }
        }
        check("200 seeded random IPv4/IPv6 CIDR vectors match independent RFC oracle", fuzzAllMatch, fuzzFail)
    }

    // -------------------------------------------------------------------------
    // 3. Wallpaper File Header & Magic Check
    // -------------------------------------------------------------------------

    private fun testWallpaperFileHeaderMin64AndMagic() {
        val tmpRoot = Files.createTempDirectory("ambient_magic_test").toFile()
        try {
            val png64 = ByteArray(64).apply {
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(this, 0)
            }
            val png63 = png64.copyOf(63)
            val jpg64 = ByteArray(64).apply { this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte() }
            val webp64 = ByteArray(64).apply {
                "RIFF".toByteArray().copyInto(this, 0)
                "WEBP".toByteArray().copyInto(this, 8)
            }
            val html200 = "<html><body>not an image</body></html>".repeat(6).toByteArray()

            checkEq("valid 64B PNG accepted", true, WebRemoteProtocol.hasValidImageFileHeader(File(tmpRoot, "small.png").apply { writeBytes(png64) }))
            checkEq("63B PNG below min threshold rejected", false, WebRemoteProtocol.hasValidImageFileHeader(File(tmpRoot, "tiny.png").apply { writeBytes(png63) }))
            checkEq("valid 64B JPEG accepted", true, WebRemoteProtocol.hasValidImageFileHeader(File(tmpRoot, "small.jpg").apply { writeBytes(jpg64) }))
            checkEq("valid 64B WebP accepted", true, WebRemoteProtocol.hasValidImageFileHeader(File(tmpRoot, "small.webp").apply { writeBytes(webp64) }))
            checkEq("200B HTML renamed .jpg rejected", false, WebRemoteProtocol.hasValidImageFileHeader(File(tmpRoot, "fake.jpg").apply { writeBytes(html200) }))
            checkEq("64B PNG renamed .jpg rejected", false, WebRemoteProtocol.hasValidImageFileHeader(File(tmpRoot, "mismatch.jpg").apply { writeBytes(png64) }))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 4. WolSender & CustomShortcuts: 102-Byte Magic Packet Oracle + Real UDP Wire
    // -------------------------------------------------------------------------

    private fun refBuildMagicPacket(macBytes: ByteArray): ByteArray {
        require(macBytes.size == 6)
        val out = ByteArray(102)
        for (i in 0 until 6) out[i] = 0xFF.toByte()
        for (r in 0 until 16) {
            for (j in 0 until 6) out[6 + r * 6 + j] = macBytes[j]
        }
        return out
    }

    private fun testWolMagicPacketOracleAndRealUdpWire() {
        val validCases = listOf(
            "aa:bb:cc:dd:ee:ff" to byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()),
            "  10-20-30-40-50-60  " to byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60),
            "DeAdBeEf1234" to byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte(), 0x12, 0x34),
            "00:11:22:33:44:55" to byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55),
            "fe:dc:ba:98:76:54" to byteArrayOf(0xFE.toByte(), 0xDC.toByte(), 0xBA.toByte(), 0x98.toByte(), 0x76, 0x54)
        )
        for ((input, expectedMac) in validCases) {
            val expectedPkt = refBuildMagicPacket(expectedMac)
            val actualPkt = CustomShortcuts.buildMagicPacket(input)
            check("WoL magic packet non-null for '$input'", actualPkt != null)
            checkEq("WoL magic packet exact length 102 for '$input'", 102, actualPkt?.size)
            check("WoL magic packet exact 102B match for '$input'", expectedPkt.contentEquals(actualPkt))
        }

        val invalidMacs = listOf(
            "", "   ", "00:00:00:00:00:00", "00-00-00-00-00-00", "000000000000",
            "FF:FF:FF:FF:FF:FF", "ff-ff-ff-ff-ff-ff", "ffffffffffff",
            "GG:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE", "AA:BB:CC:DD:EE:FF:00",
            "AA:BB-CC:DD:EE:FF", "AA:BB:CC:DD:EE:FF:", ":AA:BB:CC:DD:EE:FF",
            "AA:BB:CC:DD:EE:F", "AA:BB:CC:DD:EE:FF\u0000", "AA BB CC DD EE FF"
        )
        for (bad in invalidMacs) {
            checkEq("WoL rejects invalid MAC '$bad'", null, CustomShortcuts.buildMagicPacket(bad))
            checkEq("WoL isValidMac false for '$bad'", false, CustomShortcuts.isValidMac(bad))
        }

        checkEq("broadcast valid 192.168.1.255", "192.168.1.255", CustomShortcuts.normalizeBroadcastIp("192.168.1.255"))
        checkEq("broadcast valid 10.0.0.255", "10.0.0.255", CustomShortcuts.normalizeBroadcastIp("10.0.0.255"))
        for (badIp in listOf("", "bad", "0.0.0.0", "+1.2.3.4", "-0.0.0.0", "192.168.01.255", "192.168.256.1", "1.2.3", "1.2.3.4.5", "192.168.1.-1")) {
            checkEq("broadcast invalid '$badIp' falls back to 255.255.255.255", "255.255.255.255", CustomShortcuts.normalizeBroadcastIp(badIp))
        }
        checkEq("deriveSubnetBroadcast valid", "192.168.1.255", CustomShortcuts.deriveSubnetBroadcast("192.168.1.50"))
        for (badLocal in listOf("", "bad", "192.168.1.0", "192.168.1.255", "+10.0.0.1", "000192.168.1.10", "192.168.01.5", "192.168.1.+5")) {
            checkEq("deriveSubnetBroadcast rejects '$badLocal'", null, CustomShortcuts.deriveSubnetBroadcast(badLocal))
        }

        val badRes = WolSender.send(WolTarget("BadPC", "00:00:00:00:00:00", "127.0.0.1"))
        checkEq("WolSender.send rejects invalid MAC", false, badRes.success)

        val wireMac = byteArrayOf(0xA4.toByte(), 0xBB.toByte(), 0x6D, 0x12, 0x34, 0x56)
        val expectedWirePkt = refBuildMagicPacket(wireMac)
        val recvSock = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        recvSock.soTimeout = 3000
        val recvPort = recvSock.localPort
        val received = ByteArray(256)
        var receivedLen = -1
        val receiverReady = CountDownLatch(1)
        val receiverDone = CountDownLatch(1)
        val recvErr = AtomicReference<Throwable?>(null)
        val recvThread = Thread {
            try {
                val dp = DatagramPacket(received, received.size)
                receiverReady.countDown()
                recvSock.receive(dp)
                receivedLen = dp.length
            } catch (t: Throwable) {
                recvErr.compareAndSet(null, t)
            } finally {
                receiverDone.countDown()
            }
        }.apply { isDaemon = true; start() }
        try {
            check("WolSender UDP receiver ready", receiverReady.await(2, TimeUnit.SECONDS))
            val res = WolSender.send(WolTarget("LabPC", "a4-bb-6d-12-34-56", "127.0.0.1"), "", recvPort, allowLoopback = true)
            check("WolSender.send succeeded on loopback UDP:$recvPort", res.success, res.message)
            check("WolSender UDP receiver got datagram", receiverDone.await(3, TimeUnit.SECONDS))
            checkEq("WolSender UDP receiver threw 0 errors", null, recvErr.get())
            checkEq("WolSender real UDP datagram exact length 102", 102, receivedLen)
            if (receivedLen == 102) {
                check("WolSender real UDP 102 bytes match oracle", expectedWirePkt.contentEquals(received.copyOf(102)))
            }
        } finally {
            recvSock.close()
            recvThread.join(1_000L)
        }
        check("WolSender UDP receiver thread exited", !recvThread.isAlive)
    }

    // -------------------------------------------------------------------------
    // 5. RootBridgeClient: Command Injection Fuzzing + Real Temp-Dir Traps
    // -------------------------------------------------------------------------

    private fun testRootBridgeInjectionFuzzAndTempDirTraps() {
        checkEq("SmartTube allowed", true, RootBridgeClient.isAllowedForceStopPackage("org.smarttube.stable"))
        for (protectedPkg in listOf(
            "android", "system", "com.android.systemui", "com.will.ambienthome",
            "com.android.bluetooth", "com.android.shell", "com.android.bootfix",
            "com.android.inputmethod.latin", "com.android.tv.settings", "com.android.permissioncontroller"
        )) {
            checkEq("protected pkg '$protectedPkg' blocked", false, RootBridgeClient.isAllowedForceStopPackage(protectedPkg))
        }

        for (bad in listOf(
            "org.a;id", "org.a|id", "org.a&&id", "org.a\$(id)", "org.a`id`",
            "org.a\nSLEEP", "org.a\rSLEEP", "org.a\u0000b", "org.a b",
            ".com.foo", "com.foo.", "com..foo", "nodot", "a." + "b".repeat(130),
            "../../etc/passwd", "org.a'\"\\"
        )) {
            checkEq("pkg injection '$bad' blocked", false, RootBridgeClient.isAllowedForceStopPackage(bad))
        }

        checkEq("valid vold public:8,1", true, RootBridgeClient.isValidVolumeId("public:8,1"))
        checkEq("valid vold public:ABCD-1234", true, RootBridgeClient.isValidVolumeId("public:ABCD-1234"))
        for (protectedVol in listOf(
            "emulated", "emulated:0", "private", "private:179,3",
            "stub", "stub:0", "EMULATED:0", "Private:179,3", "STUB:1"
        )) {
            checkEq("protected volumeId '$protectedVol' rejected", false, RootBridgeClient.isValidVolumeId(protectedVol))
        }
        for (badVol in listOf(
            "", ":", ":::", "_bad", "-flag", ".dot", ",comma", "public:8..1",
            "public:8,1;id", "public:8,1\nSLEEP", "public:8,1\u0000", "public:8,1\$(id)",
            "public:" + "1".repeat(60)
        )) {
            checkEq("bad volumeId '$badVol' rejected", false, RootBridgeClient.isValidVolumeId(badVol))
        }

        val tmpRoot = Files.createTempDirectory("ambient_bridge_test").toFile()
        try {
            checkEq("sendKeyToDir 0 -> invalid_keycode", "invalid_keycode", RootBridgeClient.sendKeyToDir(tmpRoot, 0).error)
            checkEq("sendKeyToDir -1 -> invalid_keycode", "invalid_keycode", RootBridgeClient.sendKeyToDir(tmpRoot, -1).error)
            checkEq("sendKeyToDir 301 -> invalid_keycode", "invalid_keycode", RootBridgeClient.sendKeyToDir(tmpRoot, 301).error)

            for (badVerb in listOf("", "sleep", "reboot", "screenshot", "REBOOT now", "SCREENSHOT foo", "SHUTDOWN", "SLEEP\n", "SLEEP\u0000", "KEY 23", "PASTE;id")) {
                checkEq("sendSimpleToDir '$badVerb' -> invalid_verb", "invalid_verb", RootBridgeClient.sendSimpleToDir(tmpRoot, badVerb).error)
            }
            for (badFps in listOf(-1, 1, 23, 29, 48, 59, 61, 120, 144, Int.MAX_VALUE)) {
                checkEq("sendAfrToDir $badFps -> invalid_afr_mode", "invalid_afr_mode", RootBridgeClient.sendAfrToDir(tmpRoot, badFps).error)
            }
            checkEq("[PROTO-040] sendForceStopToDir trailing LF rejected -> invalid_package", "invalid_package", RootBridgeClient.sendForceStopToDir(tmpRoot, "org.smarttube.stable\n").error)
            checkEq("[PROTO-040] sendForceStopToDir trailing NUL rejected -> invalid_package", "invalid_package", RootBridgeClient.sendForceStopToDir(tmpRoot, "org.smarttube.stable\u0000").error)
            checkEq("[PROTO-040] sendForceStopToDir leading NUL rejected -> invalid_package", "invalid_package", RootBridgeClient.sendForceStopToDir(tmpRoot, "\u0000org.smarttube.stable").error)
            checkEq("sendEjectToDir trailing CRLF rejected", "invalid_volume", RootBridgeClient.sendEjectToDir(tmpRoot, "public:8,1\r\n").error)
            checkEq("sendEjectToDir trailing NUL rejected", "invalid_volume", RootBridgeClient.sendEjectToDir(tmpRoot, "public:8,1\u0000").error)
            for (protectedVol in listOf("emulated", "emulated:0", "private", "private:179,3", "stub", "stub:0", "EMULATED:0", "Private:179,3", "STUB:1")) {
                checkEq("sendEjectToDir protected '$protectedVol' -> invalid_volume pre-FIFO", "invalid_volume", RootBridgeClient.sendEjectToDir(tmpRoot, protectedVol).error)
            }

            checkEq("missing FIFO: isAvailableInDir false", false, RootBridgeClient.isAvailableInDir(tmpRoot))
            checkEq("missing FIFO: sendKeyToDir 23 -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendKeyToDir(tmpRoot, 23).error)
            checkEq("missing FIFO: sendSimpleToDir SLEEP -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendSimpleToDir(tmpRoot, "SLEEP").error)
            checkEq("missing FIFO: sendSimpleToDir SCREENSHOT -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendSimpleToDir(tmpRoot, "SCREENSHOT").error)
            checkEq("missing FIFO: sendSimpleToDir REBOOT -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendSimpleToDir(tmpRoot, "REBOOT").error)
            checkEq("missing FIFO: sendAfrToDir 24 -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendAfrToDir(tmpRoot, 24).error)
            checkEq("missing FIFO: sendForceStopToDir valid -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendForceStopToDir(tmpRoot, "org.smarttube.stable").error)
            checkEq("missing FIFO: sendEjectToDir valid -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendEjectToDir(tmpRoot, "public:8,1").error)

            val trapFile = File(tmpRoot, "remote.fifo")
            trapFile.writeText("")
            checkEq("regular file trap: isAvailableInDir false", false, RootBridgeClient.isAvailableInDir(tmpRoot))
            checkEq("regular file trap: rejected as bridge_not_fifo", "bridge_not_fifo", RootBridgeClient.sendKeyToDir(tmpRoot, 23).error)
            checkEq("regular file trap: 0 bytes written", 0L, trapFile.length())
            trapFile.delete()

            trapFile.mkdir()
            checkEq("directory trap: isAvailableInDir false", false, RootBridgeClient.isAvailableInDir(tmpRoot))
            checkEq("directory trap: rejected as bridge_not_fifo", "bridge_not_fifo", RootBridgeClient.sendSimpleToDir(tmpRoot, "WAKE").error)
            trapFile.delete()

            val canary = File(tmpRoot, "canary.txt").apply { writeText("UNTOUCHED") }
            val symCreated = try { Files.createSymbolicLink(trapFile.toPath(), canary.toPath()); true } catch (_: Throwable) { false }
            if (symCreated) {
                checkEq("[TEST-001] real OS symlink trap: isAvailableInDir false", false, RootBridgeClient.isAvailableInDir(tmpRoot))
                checkEq("[TEST-001] real OS symlink trap: rejected as bridge_not_fifo", "bridge_not_fifo", RootBridgeClient.sendKeyToDir(tmpRoot, 23).error)
                checkEq("[TEST-001] real OS symlink trap: canary untouched", "UNTOUCHED", canary.readText())
                Files.deleteIfExists(trapFile.toPath())
            }
            trapFile.writeText("")
            var fifoSymChecked = false
            val fifoHookOk = withWebRemoteSymlinkHook({ p ->
                if (p == trapFile.toPath()) { fifoSymChecked = true; true } else false
            }) {
                checkEq("[TEST-001] deterministic symlink trap: isAvailableInDir false", false, RootBridgeClient.isAvailableInDir(tmpRoot))
                checkEq("[TEST-001] deterministic symlink trap: rejected as bridge_not_fifo", "bridge_not_fifo", RootBridgeClient.sendKeyToDir(tmpRoot, 23).error)
                checkEq("[TEST-001] deterministic symlink trap: canary untouched", "UNTOUCHED", canary.readText())
            }
            check("[TEST-001] deterministic symlink trap invoked symlink seam", fifoHookOk && fifoSymChecked)
            trapFile.delete()
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 6. WeatherClient Adversarial Parsing & Negative Monotonic Clock Backoff
    // -------------------------------------------------------------------------

    private fun testWeatherAdversarialParsingAndNegativeClockBackoff() {
        val sampleForecast = """
        {
          "current": {"temperature_2m": -14.6, "apparent_temperature": -21.4, "weather_code": 75, "wind_speed_10m": -12.8},
          "hourly": {
            "time": ["2026-11-27T12:00", null, "bad", "2026-11-27T15:00", "2026-11-27T18:00"],
            "temperature_2m": [-14.6, -15.0, -16.0, null],
            "weather_code": [75, 3, 2, 0]
          },
          "daily": {
            "time": ["2026-11-27", "2026-11-28", "2026-11-29"],
            "weather_code": [75, 999, -5],
            "temperature_2m_max": [-10.1, null, 2.4],
            "temperature_2m_min": [-18.7, -20.0, -4.6]
          }
        }
        """.trimIndent()
        val snap = WeatherClient.parseForecastJson(sampleForecast, "Якутск", 1000L)
        check("adversarial forecast parsed", snap != null)
        checkEq("negative temp rounded -14.6 -> -15", -15, snap?.tempC)
        checkEq("negative feels rounded -21.4 -> -21", -21, snap?.feelsLikeC)
        checkEq("negative wind clamped to 0", 0, snap?.windKmh)
        checkEq("WMO 75 -> SNOW", WeatherIcon.SNOW, snap?.icon)
        checkEq("hourly skips null temp at index 3 -> 1 valid point", 1, snap?.hourly?.size)
        checkEq("daily skips null max day -> 2 valid days", 2, snap?.daily?.size)
        checkEq("out-of-range WMO -5 falls back to CLOUDY", WeatherIcon.CLOUDY, snap?.daily?.get(1)?.icon)

        checkEq("empty object forecast -> null", null, WeatherClient.parseForecastJson("{}", "X", 0L))
        checkEq("string temperature_2m -> null", null, WeatherClient.parseForecastJson("""{"current":{"temperature_2m":"5.0"}}""", "X", 0L))
        checkEq("null temperature_2m -> null", null, WeatherClient.parseForecastJson("""{"current":{"temperature_2m":null}}""", "X", 0L))

        checkEq("WMO 0 -> CLEAR", WeatherIcon.CLEAR, WeatherClient.mapWmoCode(0).first)
        checkEq("WMO 2 -> PARTLY_CLOUDY", WeatherIcon.PARTLY_CLOUDY, WeatherClient.mapWmoCode(2).first)
        checkEq("WMO 48 -> FOG", WeatherIcon.FOG, WeatherClient.mapWmoCode(48).first)
        checkEq("WMO 55 -> RAIN", WeatherIcon.RAIN, WeatherClient.mapWmoCode(55).first)
        checkEq("WMO 82 -> RAIN", WeatherIcon.RAIN, WeatherClient.mapWmoCode(82).first)
        checkEq("WMO 86 -> SNOW", WeatherIcon.SNOW, WeatherClient.mapWmoCode(86).first)
        checkEq("WMO 99 -> STORM", WeatherIcon.STORM, WeatherClient.mapWmoCode(99).first)
        checkEq("WMO 999 out-of-range -> CLOUDY", WeatherIcon.CLOUDY, WeatherClient.mapWmoCode(999).first)

        val geoJson = """{"results":[
            {"name":"Good","admin1":"Region","country":"RU","latitude":55.7961,"longitude":49.1064},
            {"name":"BadLat","latitude":95.0,"longitude":49.0},
            {"name":"BadLon","latitude":55.0,"longitude":-181.0},
            {"name":"","latitude":55.0,"longitude":49.0},
            {"name":"NullCoords","latitude":null,"longitude":49.0}
        ]}"""
        val cities = WeatherClient.parseGeocodingJson(geoJson)
        checkEq("geocoding filters out invalid coords & empty names -> 1 valid", 1, cities.size)
        checkEq("geocoding valid city name", "Good", cities[0].name)

        val cfg = WeatherConfig("Казань", 55.7961, 49.1064)
        val other = WeatherConfig("Москва", 55.7558, 37.6173)
        val validJson = """{"current":{"temperature_2m":3.0,"apparent_temperature":1.0,"weather_code":0,"wind_speed_10m":5.0}}"""
        val origClock = WeatherClient.elapsedClockMs
        var nowMs = -10_000_000L
        try {
            WeatherClient.elapsedClockMs = { nowMs }
            WeatherClient.clearCacheForTest()

            var calls = 0
            checkEq("negative clock offline fail returns null", null, WeatherClient.fetchForecastWith(cfg, force = false) { calls++; null })
            checkEq("negative clock failure backoff active", true, WeatherClient.isInFailureBackoff(cfg, nowMs + 1_000L))
            checkEq("negative clock isStale false during 15m backoff", false, WeatherClient.isStale(cfg, nowMs + 60_000L))
            checkEq("negative clock other city still stale", true, WeatherClient.isStale(other, nowMs + 60_000L))

            nowMs += 60_000L
            WeatherClient.fetchForecastWith(cfg, force = false) { calls++; validJson }
            checkEq("negative clock non-forced retry skipped during backoff", 1, calls)

            val ok = WeatherClient.fetchForecastWith(cfg, force = true) { calls++; validJson }
            check("negative clock forced retry bypasses backoff", ok != null)
            checkEq("negative clock success clears backoff", false, WeatherClient.isInFailureBackoff(cfg, nowMs + 1_000L))
            checkEq("negative clock fresh before 45m TTL", false, WeatherClient.isStale(cfg, nowMs + WeatherClient.REFRESH_TTL_MS - 1L))
            checkEq("negative clock stale at exact 45m TTL", true, WeatherClient.isStale(cfg, nowMs + WeatherClient.REFRESH_TTL_MS))
            checkEq("negative clock stale if clock inverted", true, WeatherClient.isStale(cfg, nowMs - 1L))

            WeatherClient.clearCacheForTest()
            val callCounter = AtomicInteger(0)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val done = CountDownLatch(2)
            val workerErr = AtomicReference<Throwable?>(null)
            val t1 = Thread {
                try {
                    WeatherClient.fetchForecastWith(cfg, force = false) {
                        callCounter.incrementAndGet()
                        entered.countDown()
                        if (!release.await(2, TimeUnit.SECONDS)) workerErr.compareAndSet(null, AssertionError("release timeout"))
                        validJson
                    }
                } catch (t: Throwable) {
                    workerErr.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }.apply { isDaemon = true; start() }
            val t2 = Thread {
                try {
                    if (!entered.await(2, TimeUnit.SECONDS)) throw AssertionError("t2 entered timeout")
                    WeatherClient.fetchForecastWith(cfg, force = false) { callCounter.incrementAndGet(); validJson }
                } catch (t: Throwable) {
                    workerErr.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }.apply { isDaemon = true; start() }
            check("concurrent fetchLock first worker entered", entered.await(2, TimeUnit.SECONDS))
            Thread.sleep(40L)
            release.countDown()
            check("concurrent fetchLock workers finished", done.await(3, TimeUnit.SECONDS))
            t1.join(1_000L); t2.join(1_000L)
            check("concurrent fetchLock workers exited cleanly", !t1.isAlive && !t2.isAlive && workerErr.get() == null, "err=${workerErr.get()}")
            checkEq("concurrent fetchLock deduplicates second call", 1, callCounter.get())
            WeatherClient.clearCacheForTest()
        } finally {
            WeatherClient.elapsedClockMs = origClock
        }
    }

    // -------------------------------------------------------------------------
    // 7. OnlineWallpaperProvider: Adversarial URL/SSRF + Negative Clock + Cache
    // -------------------------------------------------------------------------

    private fun testOnlineWallpaperUrlSecurityAndNegativeClockBackoff() {
        for (okUrl in listOf(
            "https://www.bing.com/th?id=OHR.jpg",
            "https://th.bing.com/th?id=a.jpg",
            "https://bing.com/th?id=a.jpg",
            "https://WWW.BING.COM/th?id=a.jpg",
            "https://upload.wikimedia.org/wikipedia/commons/a.jpg",
            "https://upload.wikimedia.org:443/wikipedia/commons/a.jpg"
        )) {
            checkEq("allowed image URL [$okUrl]", true, OnlineWallpaperProvider.isAllowedImageHost(okUrl))
        }

        for (badUrl in listOf(
            "http://www.bing.com/th?id=a.jpg",
            "fi" + "le:///etc/passwd",
            "javascript:alert(1)",
            "ftp://www.bing.com/a.jpg",
            "https://127.0.0.1/a.jpg",
            "https://169.254.169.254/latest/meta-data/",
            "https://[::1]/a.jpg",
            "https://evil-bing.example.com/a.jpg",
            "https://www.bing.com.example.com/a.jpg",
            "https://www.bing.com@example.com/a.jpg",
            "https://@www.bing.com/a.jpg",
            "https://evil.com\\@www.bing.com/a.jpg",
            "https://.bing.com/a.jpg",
            "https://www..bing.com/a.jpg",
            "https://www.bing.com../a.jpg",
            "https://WWW.BING.COM./th?id=a.jpg",
            "https://upload.wikimedia.org:8443/a.jpg",
            "https://www.bing.com/a.jpg\r\nX-Inject: 1",
            "https://www.bing.com/a.jpg\u0000"
        )) {
            checkEq("rejected hostile URL [$badUrl]", false, OnlineWallpaperProvider.isAllowedImageHost(badUrl))
        }

        val exactCap = ByteArray(OnlineWallpaperProvider.MAX_HTTP_JSON_BYTES) { 'a'.code.toByte() }
        checkEq("bounded reader accepts exact 256KiB", OnlineWallpaperProvider.MAX_HTTP_JSON_BYTES, OnlineWallpaperProvider.readBoundedUtf8(ByteArrayInputStream(exactCap))?.length)
        val overCap = ByteArray(OnlineWallpaperProvider.MAX_HTTP_JSON_BYTES + 1) { 'a'.code.toByte() }
        checkEq("bounded reader rejects 256KiB + 1B", null, OnlineWallpaperProvider.readBoundedUtf8(ByteArrayInputStream(overCap)))

        val mixedBing = """{"images":[
            {"startdate":"20261127","url":"https://example.org/phish.jpg","title":"Evil"},
            {"startdate":"20261126","url":"/th?id=OHR.Good_1920x1080.jpg","title":"Зимний Байкал","copyright":"Озеро Байкал (© Photo)"},
            null,
            {"startdate":"20261125","url":"javascript:alert(1)"}
        ]}"""
        val parsedBing = OnlineWallpaperProvider.parseBingJson(mixedBing)
        checkEq("parseBingJson filters hostile/null entries -> 1 valid", 1, parsedBing.size)
        checkEq("parseBingJson full URL", "https://www.bing.com/th?id=OHR.Good_1920x1080.jpg", parsedBing[0].url)

        val mixedWiki = """{"query":{"pages":{
            "1":{"title":"File:Bad.jpg","imageinfo":[{"thumburl":"https://example.org/bad.jpg"}]},
            "2":{"title":"File:Altai Mountains.jpg","imageinfo":[{"thumburl":"https://upload.wikimedia.org/thumb/Altai.jpg"}]}
        }}}"""
        val parsedWiki = OnlineWallpaperProvider.parseWikimediaJson(mixedWiki)
        checkEq("parseWikimediaJson keeps only upload.wikimedia.org", 1, parsedWiki.size)
        checkEq("parseWikimediaJson cleaned caption", "Altai Mountains", parsedWiki[0].caption)

        OnlineWallpaperProvider.resetRefreshThrottleForTest()
        try {
            val negBase = -20_000_000L
            checkEq("neg clock initial refresh allowed", true, OnlineWallpaperProvider.shouldAttemptRefresh(negBase, hasCache = false, force = false))
            OnlineWallpaperProvider.recordAttemptResult(negBase, success = false)
            checkEq("neg clock blocks retry during 15m failure backoff", false, OnlineWallpaperProvider.shouldAttemptRefresh(negBase + 60_000L, hasCache = false, force = false))
            checkEq("neg clock force bypasses failure backoff", true, OnlineWallpaperProvider.shouldAttemptRefresh(negBase + 60_000L, hasCache = false, force = true))
            checkEq("neg clock expires failure backoff at exact 15m", true, OnlineWallpaperProvider.shouldAttemptRefresh(negBase + OnlineWallpaperProvider.FAILURE_BACKOFF_MS, hasCache = false, force = false))
            OnlineWallpaperProvider.recordAttemptResult(negBase + 2_000_000L, success = true)
            checkEq("neg clock enforces 12h cooldown with cache", false, OnlineWallpaperProvider.shouldAttemptRefresh(negBase + 2_000_000L + 3_600_000L, hasCache = true, force = false))
            checkEq("neg clock expires 12h cooldown", true, OnlineWallpaperProvider.shouldAttemptRefresh(negBase + 2_000_000L + OnlineWallpaperProvider.REFRESH_INTERVAL_MS, hasCache = true, force = false))
        } finally {
            OnlineWallpaperProvider.resetRefreshThrottleForTest()
        }

        val tmpRoot = Files.createTempDirectory("ambient_wp_hard_test").toFile()
        try {
            fun makeValidJpeg(totalSize: Int): ByteArray {
                val out = java.io.ByteArrayOutputStream(maxOf(totalSize, 128))
                // SOI
                out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
                // APP0 JFIF (len=16)
                out.write(byteArrayOf(
                    0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
                    'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0x00,
                    0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00
                ))
                // SOF0 (0xC0): len=17 (8 + 3*3), 8-bit, 1080x1920, 3 comps
                out.write(byteArrayOf(
                    0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11, 0x08,
                    0x04, 0x38, 0x07, 0x80.toByte(), 0x03,
                    0x01, 0x11, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01
                ))
                // SOS (len=12)
                out.write(byteArrayOf(
                    0xFF.toByte(), 0xDA.toByte(), 0x00, 0x0C, 0x03,
                    0x01, 0x00, 0x02, 0x11, 0x03, 0x11, 0x00, 0x3F, 0x00
                ))
                val padScan = (totalSize - out.size() - 2).coerceAtLeast(1)
                out.write(ByteArray(padScan) { 0x42 })
                out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
                return out.toByteArray()
            }
            val jpg8001 = makeValidJpeg(8001)
            val jpg8000 = makeValidJpeg(8000)
            val oneByteStream = object : InputStream() {
                private var idx = 0
                override fun read(): Int = if (idx < jpg8001.size) jpg8001[idx++].toInt() and 0xFF else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (idx >= jpg8001.size) return -1
                    b[off] = jpg8001[idx++]
                    return 1
                }
            }
            val outFile = File(tmpRoot, "ok.jpg")
            checkEq("1-byte chunked 8001B JPEG accepted", true, OnlineWallpaperProvider.streamWithMagicCheck(oneByteStream, outFile))
            checkEq("1-byte chunked 8001B full length", 8001L, outFile.length())
            checkEq("8000B JPEG rejected (must be >8000B)", false, OnlineWallpaperProvider.streamWithMagicCheck(ByteArrayInputStream(jpg8000), File(tmpRoot, "small.jpg")))

            val pngPayload = ByteArray(9000) { 0x41 }.apply { byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47).copyInto(this, 0) }
            checkEq("PNG stream rejected by JPEG magic check", false, OnlineWallpaperProvider.streamWithMagicCheck(ByteArrayInputStream(pngPayload), File(tmpRoot, "png.jpg")))

            val cacheDir = File(tmpRoot, "cache").apply { mkdirs() }
            val now = System.currentTimeMillis()
            val f1 = File(cacheDir, "daily_wiki_999.jpg").apply { writeBytes(jpg8001); setLastModified(now - 400_000L) }
            val f2 = File(cacheDir, "daily_20261125.jpg").apply { writeBytes(jpg8001); setLastModified(now - 300_000L) }
            val f3 = File(cacheDir, "daily_20261126.jpg").apply { writeBytes(jpg8001); setLastModified(now - 200_000L) }
            val f4 = File(cacheDir, "daily_20261127.jpg").apply { writeBytes(jpg8001); setLastModified(now - 100_000L) }
            val caps = mutableMapOf(f1.name to "Old", f2.name to "B1", f3.name to "B2", f4.name to "B3")
            OnlineWallpaperProvider.pruneOldCache(cacheDir, caps)
            checkEq("oldest wiki evicted by mtime", false, f1.exists())
            checkEq("oldest caption evicted", false, caps.containsKey(f1.name))
            check("3 newest files retained", f2.exists() && f3.exists() && f4.exists())
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 8. SystemStatusHelper: Adversarial /proc/meminfo, Thermal, GPU & Network
    // -------------------------------------------------------------------------

    private fun testSystemStatusAdversarialMemThermalGpuAndNetwork() {
        val tmpRoot = Files.createTempDirectory("ambient_sys_hard_test").toFile()
        try {
            val fNormal = File(tmpRoot, "mem_normal.txt").apply {
                writeText("MemTotal:\t 4012340 kB\nMemFree: 512000 kB\nMemAvailable:\t2910400 kB\n")
            }
            checkEq("meminfo tabs normal", 4_012_340L to 2_910_400L, SystemStatusHelper.readMemInfoKbFrom(fNormal))

            val fLarge64 = File(tmpRoot, "mem_64gb.txt").apply {
                writeText("MemTotal:       67108864 kB\nMemAvailable:   50331648 kB\n")
            }
            checkEq("meminfo 64 GiB no 32-bit overflow", 67_108_864L to 50_331_648L, SystemStatusHelper.readMemInfoKbFrom(fLarge64))

            val fNeg = File(tmpRoot, "mem_neg.txt").apply { writeText("MemTotal:       -1024 kB\nMemAvailable:   -512 kB\n") }
            checkEq("meminfo negative corrupt returns 0,0", 0L to 0L, SystemStatusHelper.readMemInfoKbFrom(fNeg))

            val fAvailGtTotal = File(tmpRoot, "mem_gt.txt").apply { writeText("MemTotal:       2000000 kB\nMemAvailable:   9999999 kB\n") }
            checkEq("meminfo avail > total clamped to total", 2_000_000L to 2_000_000L, SystemStatusHelper.readMemInfoKbFrom(fAvailGtTotal))
            checkEq("meminfo missing file returns 0,0", 0L to 0L, SystemStatusHelper.readMemInfoKbFrom(File(tmpRoot, "does_not_exist")))

            val thermalPrefer = File(tmpRoot, "thm_prefer").apply { mkdirs() }
            File(thermalPrefer, "thermal_zone0").apply { mkdirs(); File(this, "type").writeText("battery\n"); File(this, "temp").writeText("32000\n") }
            File(thermalPrefer, "thermal_zone1").apply { mkdirs(); File(this, "type").writeText("soc-thermal\n"); File(this, "temp").writeText("58400\n") }
            checkEq("thermal prefers soc-thermal over battery", 58.4f, SystemStatusHelper.readSocTempCFrom(thermalPrefer))

            val thermalOnlyBattery = File(tmpRoot, "thm_only_batt").apply { mkdirs() }
            File(thermalOnlyBattery, "thermal_zone0").apply { mkdirs(); File(this, "type").writeText("battery\n"); File(this, "temp").writeText("32000\n") }
            File(thermalOnlyBattery, "thermal_zone1").apply { mkdirs(); File(this, "type").writeText("soc-thermal\n"); File(this, "temp").writeText("0\n") }
            checkEq("thermal NEVER falls back to skipped battery zone0", null, SystemStatusHelper.readSocTempCFrom(thermalOnlyBattery))

            val thermalBounds = File(tmpRoot, "thm_bounds").apply { mkdirs() }
            File(thermalBounds, "thermal_zone0").apply { mkdirs(); File(this, "type").writeText("cpu\n"); File(this, "temp").writeText("125001\n") }
            checkEq("thermal >125C rejected", null, SystemStatusHelper.readSocTempCFrom(thermalBounds))
            File(thermalBounds, "thermal_zone0/temp").writeText("125000\n")
            checkEq("thermal exact 125.0C accepted", 125.0f, SystemStatusHelper.readSocTempCFrom(thermalBounds))
            File(thermalBounds, "thermal_zone0/temp").writeText("-5000\n")
            checkEq("thermal negative rejected", null, SystemStatusHelper.readSocTempCFrom(thermalBounds))
            File(thermalBounds, "thermal_zone0/temp").writeText("NaN\n")
            checkEq("thermal NaN rejected", null, SystemStatusHelper.readSocTempCFrom(thermalBounds))

            val devfreq = File(tmpRoot, "devfreq").apply { mkdirs() }
            File(devfreq, "dmc").apply { mkdirs(); File(this, "cur_freq").writeText("800000000\n") }
            checkEq("non-gpu devfreq ignored", 0, SystemStatusHelper.readGpuFreqMhzFrom(devfreq))
            File(devfreq, "3d00000.qcom,kgsl-3d0").apply { mkdirs(); File(this, "cur_freq").writeText("585000000\n") }
            checkEq("generic kgsl Hz -> MHz", 585, SystemStatusHelper.readGpuFreqMhzFrom(devfreq))
            File(devfreq, "ff700000.gpu").apply { mkdirs(); File(this, "cur_freq").writeText("400000000\n") }
            checkEq("fast-path ff700000.gpu preferred", 400, SystemStatusHelper.readGpuFreqMhzFrom(devfreq))

            val devfreqOverflow = File(tmpRoot, "devfreq_ovf").apply { mkdirs() }
            File(devfreqOverflow, "ff700000.gpu").apply { mkdirs(); File(this, "cur_freq").writeText("3000000000000000\n") }
            val ovfMhz = SystemStatusHelper.readGpuFreqMhzFrom(devfreqOverflow)
            check("GPU devfreq huge Long never overflows negative (got $ovfMhz)", ovfMhz >= 0)

            checkEq("cleanSsid strips quotes", "Home5G", SystemStatus.cleanSsid("\"Home5G\""))
            checkEq("cleanSsid strips <unknown ssid>", "", SystemStatus.cleanSsid("<unknown ssid>"))
            checkEq("cleanSsid strips 0x", "", SystemStatus.cleanSsid("0x"))
            checkEq("RSSI -55 -> 4 bars", 4, SystemStatus(wifiConnected = true, rssi = -55).signalBars)
            checkEq("RSSI -56 -> 3 bars", 3, SystemStatus(wifiConnected = true, rssi = -56).signalBars)
            checkEq("RSSI -67 -> 3 bars", 3, SystemStatus(wifiConnected = true, rssi = -67).signalBars)
            checkEq("RSSI -68 -> 2 bars", 2, SystemStatus(wifiConnected = true, rssi = -68).signalBars)
            checkEq("RSSI -78 -> 1 bar", 1, SystemStatus(wifiConnected = true, rssi = -78).signalBars)
            checkEq("disconnected -> 0 bars", 0, SystemStatus(wifiConnected = false, rssi = -40).signalBars)
            val diagLine = DiagnosticsSnapshot(54.2f, 2000L, 4000L, 3660L, "schedutil", 1416, 400, SystemStatus()).formatHardwareLine()
            check("formatHardwareLine formats all sensors", diagLine.contains("54.2 °C") && diagLine.contains("schedutil @ 1416") && diagLine.contains("400 МГц") && diagLine.contains("2000/4000"))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 9. SleepTimerController Generation State Machine & Smart Tick Delays
    // -------------------------------------------------------------------------

    private fun testSleepTriggerStateAndSmartTickDelay() {
        val st = SleepTriggerState()
        checkEq("unarmed trigger rejected", -1L, st.tryBeginSleep())
        val (armGen, armRestore) = st.arm(50_000L)
        check("arm returns positive gen", armGen > 0L)
        checkEq("arm from idle needs no vol restore", -1, armRestore)

        val fireGen = st.tryBeginSleep()
        check("first trigger succeeds", fireGen > armGen)
        checkEq("duplicate alarm during fade rejected", -1L, st.tryBeginSleep())
        st.recordOriginalVolume(fireGen, 14)
        checkEq("completeFade succeeds", true, st.completeFade(fireGen))
        checkEq("late alarm AFTER completeFade STILL rejected", -1L, st.tryBeginSleep())

        st.arm(90_000L)
        val gen2 = st.tryBeginSleep()
        st.recordOriginalVolume(gen2, 11)
        val (_, cancelRestore) = st.cancel()
        checkEq("mid-fade cancel returns original volume 11", 11, cancelRestore)
        checkEq("old fade gen invalidated after cancel", false, st.isCurrent(gen2, requireFading = true))
        checkEq("second cancel does not re-restore volume", -1, st.cancel().second)

        checkEq("zero remMs -> 0", 0L, SleepTimerController.nextTickDelayMs(0L))
        checkEq("90m exact aligns to 60s boundary", 60_050L, SleepTimerController.nextTickDelayMs(5_400_000L))
        checkEq("60.001s clamps to >=200ms anti-spin", 200L, SleepTimerController.nextTickDelayMs(60_001L))
        checkEq("60s exact switches to 1s window", 1_025L, SleepTimerController.nextTickDelayMs(60_000L))
        checkEq("15.5s aligns to 15s warning boundary", 525L, SleepTimerController.nextTickDelayMs(15_500L))
    }

    // -------------------------------------------------------------------------
    // 10. RootBridgeClient FifoOps Fault Injection & Daemon Parity
    // -------------------------------------------------------------------------

    private fun testRootBridgeFifoOpsFaultInjectionAndDaemonParity() {
        val all16Protected = listOf(
            "android", "system", "com.android.systemui", "com.will.ambienthome",
            "com.android.bluetooth", "com.android.shell", "com.android.networkstack",
            "com.android.networkstack.tethering", "com.android.providers.settings",
            "com.android.wifi.resources", "com.android.keychain", "com.android.bootfix",
            "com.android.inputmethod.latin", "com.android.tv.settings",
            "com.android.permissioncontroller", "com.android.packageinstaller"
        )
        for (pkg in all16Protected) {
            checkEq("protected lower '$pkg' blocked", false, RootBridgeClient.isAllowedForceStopPackage(pkg))
            checkEq("protected UPPER '${pkg.uppercase(Locale.ROOT)}' blocked", false, RootBridgeClient.isAllowedForceStopPackage(pkg.uppercase(Locale.ROOT)))
        }
        checkEq("118-char pkg allowed", true, RootBridgeClient.isAllowedForceStopPackage("a." + "b".repeat(116)))
        checkEq("119-char pkg rejected (128-char line cap)", false, RootBridgeClient.isAllowedForceStopPackage("a." + "b".repeat(117)))
        checkEq("digit-leading first segment rejected", false, RootBridgeClient.isAllowedForceStopPackage("1com.app"))
        checkEq("digit-leading second segment rejected", false, RootBridgeClient.isAllowedForceStopPackage("com.2app"))
        checkEq("digit-leading third segment rejected", false, RootBridgeClient.isAllowedForceStopPackage("com.app.0x"))
        checkEq("non-leading digits allowed", true, RootBridgeClient.isAllowedForceStopPackage("com.app2.v3"))
        checkEq("underscore-leading segment rejected per PROTO-029", false, RootBridgeClient.isAllowedForceStopPackage("com._app.v1"))
        checkEq("non-leading underscore allowed per PROTO-029", true, RootBridgeClient.isAllowedForceStopPackage("com.app_1.v1"))

        val tmpRoot = Files.createTempDirectory("ambient_fifo_ops_test").toFile()
        try {
            val notDir = File(tmpRoot, "file_not_dir").apply { writeText("x") }
            checkEq("non-dir filesDir rejected", "bridge_fifo_missing", RootBridgeClient.sendKeyToDir(notDir, 23).error)
            val realDir = File(tmpRoot, "real_dir").apply { mkdirs() }
            val symDir = File(tmpRoot, "sym_dir")
            val symDirOk = try { Files.createSymbolicLink(symDir.toPath(), realDir.toPath()); true } catch (_: Throwable) { false }
            if (symDirOk) {
                checkEq("[TEST-001] real OS symlink filesDir isAvailable false", false, RootBridgeClient.isAvailableInDir(symDir))
                checkEq("[TEST-001] real OS symlink filesDir sendKey rejected", "bridge_fifo_missing", RootBridgeClient.sendKeyToDir(symDir, 23).error)
            }
            val detSymDir = File(tmpRoot, "det_sym_dir").apply { mkdirs() }
            RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun close(handle: Any) {}
            }) {
                val dirHookOk = withWebRemoteSymlinkHook({ p -> p == detSymDir.toPath() }) {
                    checkEq("[TEST-001] deterministic symlink filesDir isAvailable false", false, RootBridgeClient.isAvailableInDir(detSymDir))
                    checkEq("[TEST-001] deterministic symlink filesDir sendKey rejected", "bridge_fifo_missing", RootBridgeClient.sendKeyToDir(detSymDir, 23).error)
                }
                check("[TEST-001] deterministic symlink filesDir seam installed", dirHookOk)
            }

            var lstatVal = true; var fstatVal = true
            var openHandler: () -> Any = { Object() }
            var writeHandler: (ByteArray) -> Int = { it.size }
            var closeCount = 0; var openCount = 0; var writeCount = 0; var lastWritten = ""

            RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                override fun lstatIsFifo(path: String): Boolean = lstatVal
                override fun openWriteNonBlockNoFollow(path: String): Any { openCount++; return openHandler() }
                override fun fstatIsFifo(handle: Any): Boolean = fstatVal
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    writeCount++; lastWritten = String(bytes, offset, length, Charsets.UTF_8); return writeHandler(bytes)
                }
                override fun close(handle: Any) { closeCount++ }
            }) {
                checkEq("FifoOps isAvailable true", true, RootBridgeClient.isAvailableInDir(realDir))
                checkEq("FifoOps KEY 23 ok", true, RootBridgeClient.sendKeyToDir(realDir, 23).ok)
                checkEq("FifoOps KEY payload", "KEY 23\n", lastWritten)
                checkEq("FifoOps closed FD", 1, closeCount)

                checkEq("FifoOps FORCESTOP ok", true, RootBridgeClient.sendForceStopToDir(realDir, "org.smarttube.stable").ok)
                checkEq("FifoOps FORCESTOP payload", "FORCESTOP org.smarttube.stable\n", lastWritten)
                checkEq("FifoOps AFR 24 ok", true, RootBridgeClient.sendAfrToDir(realDir, 24).ok)
                checkEq("FifoOps AFR payload", "AFR 24\n", lastWritten)
                checkEq("FifoOps SCREENSHOT ok", true, RootBridgeClient.sendSimpleToDir(realDir, "SCREENSHOT").ok)
                checkEq("FifoOps SCREENSHOT payload", "SCREENSHOT\n", lastWritten)
                checkEq("FifoOps REBOOT ok", true, RootBridgeClient.sendSimpleToDir(realDir, "REBOOT").ok)
                checkEq("FifoOps REBOOT payload", "REBOOT\n", lastWritten)

                fstatVal = false; closeCount = 0
                checkEq("TOCTOU fstat non-FIFO -> bridge_not_fifo", "bridge_not_fifo", RootBridgeClient.sendSimpleToDir(realDir, "WAKE").error)
                checkEq("TOCTOU still closed FD", 1, closeCount)
                fstatVal = true

                lstatVal = false; openCount = 0
                checkEq("lstat non-FIFO -> bridge_not_fifo", "bridge_not_fifo", RootBridgeClient.sendKeyToDir(realDir, 23).error)
                checkEq("lstat non-FIFO never called open", 0, openCount)
                lstatVal = true

                openHandler = { throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.ENXIO, 6) }
                checkEq("ENXIO -> bridge_not_running", "bridge_not_running", RootBridgeClient.sendKeyToDir(realDir, 23).error)
                openHandler = { throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.EACCES, 13) }
                checkEq("EACCES -> bridge_permission_denied", "bridge_permission_denied", RootBridgeClient.sendKeyToDir(realDir, 23).error)
                openHandler = { throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.ELOOP, 40) }
                checkEq("ELOOP -> bridge_not_fifo", "bridge_not_fifo", RootBridgeClient.sendKeyToDir(realDir, 23).error)
                openHandler = { throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.ENOENT, 2) }
                checkEq("ENOENT -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendKeyToDir(realDir, 23).error)

                openHandler = { Object() }; closeCount = 0
                writeHandler = { throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.EPIPE, 32) }
                checkEq("EPIPE -> bridge_not_running", "bridge_not_running", RootBridgeClient.sendKeyToDir(realDir, 23).error)
                checkEq("EPIPE closed FD", 1, closeCount)

                closeCount = 0
                writeHandler = { throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.EAGAIN, 11) }
                checkEq("EAGAIN -> bridge_busy", "bridge_busy", RootBridgeClient.sendKeyToDir(realDir, 23).error)
                checkEq("EAGAIN closed FD", 1, closeCount)

                closeCount = 0
                writeHandler = { throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.OTHER, 5) }
                checkEq("OTHER errno 5 -> bridge_errno_5", "bridge_errno_5", RootBridgeClient.sendKeyToDir(realDir, 23).error)
                checkEq("OTHER closed FD", 1, closeCount)

                openCount = 0; closeCount = 0; writeHandler = { it.size }
                openHandler = {
                    if (openCount <= 2) throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.EINTR, 4)
                    Object()
                }
                checkEq("open EINTR x2 then ok succeeds", true, RootBridgeClient.sendKeyToDir(realDir, 23).ok)
                checkEq("open EINTR retried 3 total attempts", 3, openCount)
                checkEq("open EINTR closed FD", 1, closeCount)

                openCount = 0
                openHandler = { throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.EINTR, 4) }
                checkEq("open EINTR x3 fails bridge_errno_4", "bridge_errno_4", RootBridgeClient.sendKeyToDir(realDir, 23).error)
                checkEq("open EINTR capped at 3 attempts", 3, openCount)

                openHandler = { Object() }; writeCount = 0; closeCount = 0
                writeHandler = { b ->
                    if (writeCount <= 2) throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.EINTR, 4)
                    b.size
                }
                checkEq("write EINTR x2 then ok succeeds", true, RootBridgeClient.sendKeyToDir(realDir, 23).ok)
                checkEq("write EINTR retried 3 total attempts", 3, writeCount)
                checkEq("write EINTR closed FD", 1, closeCount)

                closeCount = 0; writeHandler = { b -> b.size - 1 }
                checkEq("short write -> bridge_short_write", "bridge_short_write", RootBridgeClient.sendKeyToDir(realDir, 23).error)
                checkEq("short write closed FD", 1, closeCount)

                closeCount = 0; writeHandler = { throw RuntimeException("unexpected io") }
                checkEq("unexpected throw -> bridge_io_error", "bridge_io_error", RootBridgeClient.sendKeyToDir(realDir, 23).error)
                checkEq("unexpected throw closed FD", 1, closeCount)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 11. WolSender LAN-Only Guard, Port Bounds, Interface Broadcasts
    // -------------------------------------------------------------------------

    private fun testWolSenderLanGuardAndDestinations() {
        for (okIp in listOf("255.255.255.255", "192.168.1.255", "10.0.15.255", "172.16.0.255", "169.254.255.255")) {
            check("WolSender allows IPv4 '$okIp'", WolSender.parseAllowedIpv4Bytes(okIp) != null)
        }
        checkEq("WolSender rejects loopback 127.0.0.1 by default", null, WolSender.parseAllowedIpv4Bytes("127.0.0.1"))
        check("WolSender allows loopback when explicitly enabled for wire test", WolSender.parseAllowedIpv4Bytes("127.0.0.1", allowLoopback = true) != null)
        for (badIp in listOf("127.0.0.1", "8.8.8.8", "1.1.1.1", "224.0.0.1", "239.255.255.250", "100.64.0.255", "0.0.0.0", "192.168.01.255", "evil.example", "192.168.1.255\n")) {
            checkEq("WolSender rejects non-LAN/malformed '$badIp'", null, WolSender.parseAllowedIpv4Bytes(badIp))
            checkEq("WolSender.send blocks explicit '$badIp'", false, WolSender.send(WolTarget("PC", "AA:BB:CC:DD:EE:FF", badIp), "192.168.1.50", 9).success)
        }
        for (badPort in listOf(-1, 0, 65536)) {
            checkEq("WolSender.send rejects port $badPort", false, WolSender.send(WolTarget("PC", "AA:BB:CC:DD:EE:FF", "127.0.0.1"), "", badPort).success)
        }
        val defaultDests = WolSender.resolveDestinations(
            WolTarget("PC", "AA:BB:CC:DD:EE:FF", ""), "192.168.1.50",
            listOf("10.0.15.255", "192.168.1.255", "8.8.8.8", "127.255.255.255")
        )
        checkEq("default WOL dests deduplicated & WAN/loopback filtered", listOf("255.255.255.255", "10.0.15.255", "192.168.1.255"), defaultDests)

        val explicitDests = WolSender.resolveDestinations(
            WolTarget("PC", "AA:BB:CC:DD:EE:FF", "192.168.1.255"), "192.168.1.50", listOf("10.0.15.255")
        )
        checkEq("explicit LAN WOL dests deduped", listOf("192.168.1.255"), explicitDests)

        val recvSock = DatagramSocket(0, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        try {
            val res = WolSender.send(WolTarget("PC", "a4-bb-6d-12-34-56", "127.0.0.1"), "", recvSock.localPort, allowLoopback = true)
            check("WolSender success message contains normalized MAC", res.success && res.message.contains("A4:BB:6D:12:34:56"), res.message)
        } finally {
            recvSock.close()
        }
    }

    private fun testWave42aWolAndArchitectureContracts() {
        // [BUG-037][PROTO-024] Explicit broadcastIp never appends unsolicited /24 localIp
        val expOnly = WolSender.resolveDestinations(
            WolTarget("PC", "AA:BB:CC:DD:EE:FF", "10.0.50.255"), "192.168.1.50", listOf("192.168.1.255")
        )
        checkEq("[BUG-037][PROTO-024] explicit 10.0.50.255 omits localIp /24", listOf("10.0.50.255"), expOnly)
        val exp23 = WolSender.resolveDestinations(
            WolTarget("PC", "AA:BB:CC:DD:EE:FF", "192.168.1.255"), "192.168.0.50", listOf("192.168.1.255")
        )
        checkEq("[PROTO-024] explicit /23 broadcast omits fabricated 192.168.0.255", listOf("192.168.1.255"), exp23)

        // [PROTO-024] Default mode prefers OS interfaceBroadcasts and only falls back to /24 when empty
        val defWithOs = WolSender.resolveDestinations(
            WolTarget("PC", "AA:BB:CC:DD:EE:FF", ""), "192.168.0.50", listOf("192.168.1.255")
        )
        checkEq("[PROTO-024] default mode skips /24 fabrication when OS broadcast present", listOf("255.255.255.255", "192.168.1.255"), defWithOs)
        val defFallback = WolSender.resolveDestinations(
            WolTarget("PC", "AA:BB:CC:DD:EE:FF", ""), "10.0.1.50", emptyList()
        )
        checkEq("[PROTO-024] default mode falls back to /24 for 10.0.1.50 when OS broadcasts empty", listOf("255.255.255.255", "10.0.1.255"), defFallback)
        checkEq("[SEC-010] default mode rejects .0 network-zero 10.0.1.0 aligned with CustomShortcuts", listOf("255.255.255.255"),
            WolSender.resolveDestinations(WolTarget("PC", "AA:BB:CC:DD:EE:FF", ""), "10.0.1.0", emptyList()))

        // [PROTO-024] IEEE 802.3 group/multicast MAC rejection in WolSender (LSB of first octet == 1)
        val recvSock = DatagramSocket(0, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        try {
            for (mcast in listOf("01:00:5E:00:00:01", "33:33:00:00:00:01", "01-23-45-67-89-AB", "11:22:33:44:55:66")) {
                checkEq("[PROTO-024] WolSender.send rejects multicast MAC '$mcast'", false,
                    WolSender.send(WolTarget("PC", mcast, "127.0.0.1"), "", recvSock.localPort, allowLoopback = true).success)
            }
            val normM = WolSender::class.java.declaredMethods.firstOrNull { it.name.startsWith("normalizeUnicastMac") && it.parameterCount == 1 }
            check("[PROTO-024] WolSender exposes normalizeUnicastMac", normM != null)
            if (normM != null) {
                normM.isAccessible = true
                checkEq("[PROTO-024] normalizeUnicastMac rejects 01:00:5E:00:00:01", null, normM.invoke(WolSender, "01:00:5E:00:00:01"))
                checkEq("[PROTO-024] normalizeUnicastMac accepts 02:00:00:00:00:01", "02:00:00:00:00:01", normM.invoke(WolSender, "02-00-00-00-00-01"))
            }
        } finally { recvSock.close() }

        // [BUG-042] Per-interface exception isolation in WolSender.collectInterfaceBroadcasts
        val collectM = WolSender::class.java.declaredMethods.firstOrNull { it.name.startsWith("collectInterfaceBroadcasts") && it.parameterCount == 1 }
        check("[BUG-042] WolSender exposes collectInterfaceBroadcasts for per-NIC isolation", collectM != null)
        if (collectM != null) {
            collectM.isAccessible = true
            val probes: List<() -> List<ByteArray?>> = listOf(
                { throw java.net.SocketException("simulated faulty NIC") },
                { listOf(byteArrayOf(192.toByte(), 168.toByte(), 50, 255.toByte()), byteArrayOf(8, 8, 8, 8), byteArrayOf(127, 0, 0, 255.toByte())) },
                { throw RuntimeException("simulated second faulty NIC") },
                { listOf(byteArrayOf(10, 0, 3, 255.toByte())) }
            )
            @Suppress("UNCHECKED_CAST")
            val found = collectM.invoke(WolSender, probes) as List<String>
            checkEq("[BUG-042] faulty NIC does not abort remaining LAN interfaces", listOf("192.168.50.255", "10.0.3.255"), found)
        }

        // [ARCH-001][ARCH-003] Cycle-break & dead code reflection + source checks
        val hasFwdWrapper = LanWebRemoteServer.Companion::class.java.declaredMethods.any { it.name.startsWith("isAllowedLanBytes") }
        checkEq("[ARCH-001][ARCH-003] LanWebRemoteServer.isAllowedLanBytes forwarding wrapper removed", false, hasFwdWrapper)
        val hasAcceptThread = LanWebRemoteServer::class.java.declaredFields.any { it.name == "acceptThread" }
        checkEq("[ARCH-003] dead LanWebRemoteServer.acceptThread field removed", false, hasAcceptThread)
        val fifoField = RootBridgeClient::class.java.getDeclaredField("fifoOps")
        checkEq("[ARCH-003][ARCH-004] RootBridgeClient.fifoOps is @Volatile", true, java.lang.reflect.Modifier.isVolatile(fifoField.modifiers))
        val hasOnlineClock = OnlineWallpaperProvider::class.java.declaredMethods.any { it.name.startsWith("safeElapsedMs") }
        checkEq("[ARCH-001] OnlineWallpaperProvider.safeElapsedMs relocated out of M3", false, hasOnlineClock)

        val dataDir = listOf(File("src/com/will/ambienthome/data"), File("launcher/src/com/will/ambienthome/data")).firstOrNull { it.isDirectory }
        check("[ARCH-001] data/ source directory located", dataDir != null)
        if (dataDir != null) {
            checkEq("[ARCH-001] data/ remains strictly 15 Kotlin files", 15, dataDir.listFiles { f -> f.extension == "kt" }?.size ?: -1)
            val m2Files = listOf("AppRepository.kt", "AudioDeviceObserver.kt", "LauncherStore.kt", "MediaSessionBridge.kt", "SettingsBackupCodec.kt", "SleepTimerController.kt", "SystemStatusHelper.kt", "WolSender.kt")
            for (name in m2Files) {
                val src = File(dataDir, name).readText(Charsets.UTF_8)
                checkEq("[ARCH-001] M2 $name has 0 refs to M3 OnlineWallpaperProvider", false, src.contains("OnlineWallpaperProvider"))
            }
            checkEq("[ARCH-001] WolSender has 0 refs to LanWebRemoteServer", false, File(dataDir, "WolSender.kt").readText(Charsets.UTF_8).contains("LanWebRemoteServer"))
            checkEq("[ARCH-001] AudioDeviceObserver has 0 refs to RootBridgeClient", false, File(dataDir, "AudioDeviceObserver.kt").readText(Charsets.UTF_8).contains("RootBridgeClient"))
            checkEq("[ARCH-001] SleepTimerController has 0 refs to RootBridgeClient", false, File(dataDir, "SleepTimerController.kt").readText(Charsets.UTF_8).contains("RootBridgeClient"))
            val hdmiFld = SleepTimerController::class.java.declaredFields.firstOrNull { it.name == "hdmiSleepDispatcher" }
            check("[ARCH-001] SleepTimerController exposes @Volatile hdmiSleepDispatcher hook", hdmiFld != null && java.lang.reflect.Modifier.isVolatile(hdmiFld.modifiers))
            checkEq("[ARCH-001] RootBridgeClient has 0 refs to SleepTimerController", false, File(dataDir, "RootBridgeClient.kt").readText(Charsets.UTF_8).contains("SleepTimerController"))
        }

        // [ARCH-004] All mutable internal test hooks across data/ singletons MUST be @Volatile; dead hooks removed
        val volatileChecks = listOf(
            "OnlineWallpaperProvider.elapsedClockMs" to OnlineWallpaperProvider::class.java.getDeclaredField("elapsedClockMs"),
            "SleepTimerController.elapsedClockMs" to SleepTimerController::class.java.getDeclaredField("elapsedClockMs"),
            "SystemStatusHelper.elapsedClockMs" to SystemStatusHelper::class.java.getDeclaredField("elapsedClockMs"),
            "WeatherClient.elapsedClockMs" to WeatherClient::class.java.getDeclaredField("elapsedClockMs"),
            "SettingsBackupCodecKt.isSymlinkPath" to Class.forName("com.will.ambienthome.data.SettingsBackupCodecKt").getDeclaredField("isSymlinkPath")
        )
        for ((label, fld) in volatileChecks) {
            checkEq("[ARCH-004] $label is @Volatile", true, java.lang.reflect.Modifier.isVolatile(fld.modifiers))
        }
        checkEq("[ARCH-004] dead SleepTimerController.bootIdProvider removed", false,
            SleepTimerController::class.java.declaredFields.any { it.name == "bootIdProvider" })
        checkEq("[ARCH-004] dead MediaSessionBridge.currentState removed", false,
            MediaSessionBridge::class.java.declaredMethods.any { it.name == "currentState" && it.parameterCount == 0 })
    }

    private fun testColdStartSleepHdmiDispatcherBeforeRootBridge() {
        // [ARCH-001] Cold-start regression test: MUST run BEFORE anything in this JVM references RootBridgeClient!
        val hdmiFld = SleepTimerController::class.java.declaredFields.firstOrNull { it.name == "hdmiSleepDispatcher" }?.apply { isAccessible = true }
        val coldDispatcher = hdmiFld?.get(SleepTimerController)
        check("[ARCH-001] cold-start SleepTimerController.hdmiSleepDispatcher is non-null BEFORE RootBridgeClient init", coldDispatcher != null)

        val dirDispatchM = SleepTimerController::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("dispatchHdmiSleepToDir") && it.parameterCount == 3
        }?.apply { isAccessible = true }
        check("[ARCH-001] SleepTimerController exposes cold-start dispatchHdmiSleepToDir", dirDispatchM != null)
        if (dirDispatchM != null) {
            val tmpDir = Files.createTempDirectory("sleep_hdmi_cold_").toFile()
            try {
                val defaultPrecheck: (File) -> String? = { f ->
                    val p = f.toPath()
                    when {
                        !Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) -> "bridge_fifo_missing"
                        WebRemoteProtocol.isSymlinkPath(p) || Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) -> "bridge_not_fifo"
                        else -> null
                    }
                }
                val noWrite: (String, ByteArray) -> Pair<Boolean, String> = { _, _ -> true to "unexpected" }
                checkEq("[ARCH-001] cold HDMI dispatch missing FIFO", false to "bridge_fifo_missing", dirDispatchM.invoke(SleepTimerController, tmpDir, defaultPrecheck, noWrite))
                val regularFile = File(tmpDir, "remote.fifo").apply { writeText("regular") }
                checkEq("[ARCH-001] cold HDMI dispatch rejects regular file", false to "bridge_not_fifo", dirDispatchM.invoke(SleepTimerController, tmpDir, defaultPrecheck, noWrite))
                withWebRemoteSymlinkHook({ p -> p.toFile().canonicalPath == tmpDir.canonicalPath }) {
                    checkEq("[ARCH-001] cold HDMI dispatch rejects symlink filesDir", false to "bridge_fifo_missing", dirDispatchM.invoke(SleepTimerController, tmpDir, defaultPrecheck, noWrite))
                }
                var writtenPath = ""
                var writtenCmd = ""
                val okRes = dirDispatchM.invoke(
                    SleepTimerController,
                    tmpDir,
                    { _: File -> null },
                    { path: String, bytes: ByteArray -> writtenPath = path; writtenCmd = bytes.toString(Charsets.UTF_8); true to "" }
                )
                checkEq("[ARCH-001] cold HDMI dispatch succeeds on valid FIFO", true to "", okRes)
                checkEq("[ARCH-001] cold HDMI dispatch writes SLEEP\\n", "SLEEP\n", writtenCmd)
                check("[ARCH-001] cold HDMI dispatch targets remote.fifo", writtenPath.endsWith("remote.fifo"), writtenPath)
                regularFile.delete()
            } finally {
                tmpDir.deleteRecursively()
            }
        }
        // Verify touching RootBridgeClient afterwards does NOT clobber a custom hdmiSleepDispatcher hook
        if (hdmiFld != null && coldDispatcher != null) {
            val sentinel: (android.content.Context) -> Pair<Boolean, String> = { _ -> true to "sentinel" }
            hdmiFld.set(SleepTimerController, sentinel)
            try {
                RootBridgeClient.canForceStop("org.smarttube.stable")
                check("[ARCH-001] RootBridgeClient init does NOT clobber hdmiSleepDispatcher", hdmiFld.get(SleepTimerController) === sentinel)
            } finally {
                hdmiFld.set(SleepTimerController, coldDispatcher)
            }
        }
    }

    private fun testWave42cBridgeDiagnosticsAndForceStopClassification() {
        val tmpRoot = Files.createTempDirectory("ambient_42c_bridge_").toFile()
        try {
            // [PROTO-040] FORCESTOP classifies syntax/length as invalid_package and protected list ONLY as forbidden_package
            checkEq("[PROTO-040] digit-leading package -> invalid_package", "invalid_package",
                RootBridgeClient.sendForceStopToDir(tmpRoot, "1bad.pkg.name").error)
            checkEq("[PROTO-040] >118-char package -> invalid_package", "invalid_package",
                RootBridgeClient.sendForceStopToDir(tmpRoot, "com." + "a".repeat(116)).error)
            checkEq("[PROTO-040] protected com.android.systemui -> forbidden_package", "forbidden_package",
                RootBridgeClient.sendForceStopToDir(tmpRoot, "com.android.systemui").error)
            checkEq("[PROTO-040] protected com.will.ambienthome -> forbidden_package", "forbidden_package",
                RootBridgeClient.sendForceStopToDir(tmpRoot, "com.will.ambienthome").error)

            // [BUG-129] RootBridgeClient exposes diagnostic probeAvailabilityErrorInDir distinguishing failure modes
            val probeM = RootBridgeClient::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("probeAvailabilityErrorInDir") && it.parameterCount == 1
            }?.apply { isAccessible = true }
            check("[BUG-129] RootBridgeClient exposes probeAvailabilityErrorInDir", probeM != null)
            if (probeM != null) {
                checkEq("[BUG-129] missing FIFO -> bridge_fifo_missing", "bridge_fifo_missing", probeM.invoke(RootBridgeClient, tmpRoot))
                val reg = File(tmpRoot, "remote.fifo").apply { writeText("regular") }
                checkEq("[BUG-129] regular file -> bridge_not_fifo", "bridge_not_fifo", probeM.invoke(RootBridgeClient, tmpRoot))
                reg.delete()
                RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                    override fun precheck(fifo: File): String? = null
                    override fun lstatIsFifo(path: String): Boolean = true
                    override fun openWriteNonBlockNoFollow(path: String): Any = throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.ENXIO)
                    override fun fstatIsFifo(handle: Any): Boolean = true
                    override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                    override fun close(handle: Any) {}
                }) {
                    checkEq("[BUG-129] ENXIO -> bridge_not_running", "bridge_not_running", probeM.invoke(RootBridgeClient, tmpRoot))
                }
                RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                    override fun precheck(fifo: File): String? = null
                    override fun lstatIsFifo(path: String): Boolean = true
                    override fun openWriteNonBlockNoFollow(path: String): Any = throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.EACCES)
                    override fun fstatIsFifo(handle: Any): Boolean = true
                    override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                    override fun close(handle: Any) {}
                }) {
                    checkEq("[BUG-129] EACCES -> bridge_permission_denied", "bridge_permission_denied", probeM.invoke(RootBridgeClient, tmpRoot))
                }
                RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                    override fun precheck(fifo: File): String? = null
                    override fun lstatIsFifo(path: String): Boolean = true
                    override fun openWriteNonBlockNoFollow(path: String): Any = Any()
                    override fun fstatIsFifo(handle: Any): Boolean = true
                    override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                    override fun close(handle: Any) {}
                }) {
                    checkEq("[BUG-129] live FIFO -> null (available)", null, probeM.invoke(RootBridgeClient, tmpRoot))
                }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testWave42fRootBridgeHealthAndTrimCaches() {
        val tmpRoot = Files.createTempDirectory("ambient_42f_proto043_").toFile()
        try {
            // [PROTO-043] Missing FIFO must return bridge_fifo_missing (NOT invalid_verb) for exact HEALTH and TRIM_CACHES
            checkEq("[PROTO-043] missing FIFO HEALTH -> bridge_fifo_missing", "bridge_fifo_missing",
                RootBridgeClient.sendSimpleToDir(tmpRoot, "HEALTH").error)
            checkEq("[PROTO-043] missing FIFO TRIM_CACHES -> bridge_fifo_missing", "bridge_fifo_missing",
                RootBridgeClient.sendSimpleToDir(tmpRoot, "TRIM_CACHES").error)

            // [PROTO-043] Live FIFO accepts exact zero-arg HEALTH and TRIM_CACHES and writes exact newline-terminated verbs
            var writeCount = 0
            var lastWritten = ""
            RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Any()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    writeCount++
                    lastWritten = String(bytes, offset, length, Charsets.UTF_8)
                    return length
                }
                override fun close(handle: Any) {}
            }) {
                val rHealth = RootBridgeClient.sendSimpleToDir(tmpRoot, "HEALTH")
                checkEq("[PROTO-043] live FIFO HEALTH ok", true, rHealth.ok)
                checkEq("[PROTO-043] live FIFO HEALTH exact payload", "HEALTH\n", lastWritten)

                val rTrim = RootBridgeClient.sendSimpleToDir(tmpRoot, "TRIM_CACHES")
                checkEq("[PROTO-043] live FIFO TRIM_CACHES ok", true, rTrim.ok)
                checkEq("[PROTO-043] live FIFO TRIM_CACHES exact payload", "TRIM_CACHES\n", lastWritten)

                // [PROTO-043] Injected arguments, wrong case, whitespace, and control chars MUST be rejected with 0 writes
                val writesBeforeBad = writeCount
                for (badVerb in listOf(
                    "HEALTH now", "HEALTH 1", "HEALTH;id", "HEALTH\n", "HEALTH\u0000", "health", " HEALTH", "HEALTH ",
                    "TRIM_CACHES 512M", "TRIM_CACHES 1G", "TRIM_CACHES;id", "TRIM_CACHES\n", "TRIM_CACHES\u0000", "trim_caches", "TRIM_CACHES "
                )) {
                    val res = RootBridgeClient.sendSimpleToDir(tmpRoot, badVerb)
                    checkEq("[PROTO-043] injected/malformed '$badVerb' rejected -> invalid_verb", "invalid_verb", res.error)
                    checkEq("[PROTO-043] injected/malformed '$badVerb' ok=false", false, res.ok)
                }
                checkEq("[PROTO-043] injected/malformed verbs triggered 0 FIFO writes", writesBeforeBad, writeCount)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun withWebRemoteSymlinkHook(hook: (java.nio.file.Path) -> Boolean, block: () -> Unit): Boolean {
        val cls = WebRemoteProtocol::class.java
        val getM = cls.declaredMethods.firstOrNull { it.name.startsWith("getIsSymlinkPath") && it.parameterCount == 0 } ?: return false
        val setM = cls.declaredMethods.firstOrNull { it.name.startsWith("setIsSymlinkPath") && it.parameterCount == 1 } ?: return false
        getM.isAccessible = true; setM.isAccessible = true
        val orig = getM.invoke(WebRemoteProtocol)
        setM.invoke(WebRemoteProtocol, hook)
        return try { block(); true } finally { setM.invoke(WebRemoteProtocol, orig) }
    }

    private class R1MemPrefs : android.content.SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        var applyCount: Int = 0
            private set
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.let { LinkedHashSet(it) } ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false
            override fun putString(k: String?, v: String?) = put(k, v)
            override fun putStringSet(k: String?, v: MutableSet<String>?) = put(k, v?.let { LinkedHashSet(it) })
            override fun putInt(k: String?, v: Int) = put(k, v)
            override fun putLong(k: String?, v: Long) = put(k, v)
            override fun putFloat(k: String?, v: Float) = put(k, v)
            override fun putBoolean(k: String?, v: Boolean) = put(k, v)
            override fun remove(k: String?) = apply { if (k != null) { updates.remove(k); removals.add(k) } }
            override fun clear() = apply { clearAll = true; updates.clear(); removals.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                applyCount++
                if (clearAll) data.clear()
                for (r in removals) data.remove(r)
                for ((k, v) in updates) if (v == null) data.remove(k) else data[k] = v
            }
            private fun put(k: String?, v: Any?) = apply { if (k != null) { removals.remove(k); updates[k] = v } }
        }
    }

    private fun testWave5R1BackupIdempotencyAndUndoLock() {
        val tmpRoot = Files.createTempDirectory("ambient_r1_codec_").toFile()
        try {
            // [R1-01] SettingsBackupCodec.applyImportedJson & applyImportedState preserve undoFile on idempotent re-import
            val sp = R1MemPrefs()
            val store = LauncherStore(sp, legacySp = null)
            store.updateAppearance { it.copy(homeMode = HomeMode.GRID, dimPercent = 45, clockStyle = AmbientClockStyle.ANALOG) }
            store.updateFeatures { it.copy(webRemote = it.webRemote.copy(enabled = true, pin = "739104")) }
            val s0 = store.readState()
            val undoFile = File(tmpRoot, "pre_import_undo.json")
            val s1Json = """{"schemaVersion":3,"appearance":{"homeMode":"DOCK","dimPercent":18,"clockStyle":"CINEMA"}}"""

            val applied1 = SettingsBackupCodec.applyImportedJson(store, s1Json, undoFile = undoFile)
            check("[R1-01] applyImportedJson first import succeeds", applied1 != null && applied1.appearance.homeMode == HomeMode.DOCK)
            val undoSnap1 = undoFile.readText(Charsets.UTF_8)
            check("[R1-01] undo snapshot captures S0 GRID/45", undoSnap1.contains("\"GRID\"") && undoSnap1.contains("45"), undoSnap1)

            val appliesBeforeJsonNoop = sp.applyCount
            val applied2 = SettingsBackupCodec.applyImportedJson(store, s1Json, undoFile = undoFile)
            check("[R1-01] applyImportedJson idempotent re-import returns non-null S1", applied2 != null && applied2 == applied1)
            checkEq("[R1-01] applyImportedJson idempotent re-import writes 0 times to store", appliesBeforeJsonNoop, sp.applyCount)
            checkEq("[R1-01] applyImportedJson idempotent re-import preserves undoFile S0", undoSnap1, undoFile.readText(Charsets.UTF_8))

            val appliesBeforeStateNoop = sp.applyCount
            val applied3 = SettingsBackupCodec.applyImportedState(store, applied1!!, undoFile = undoFile)
            checkEq("[R1-01] applyImportedState idempotent re-import returns S1", applied1, applied3)
            checkEq("[R1-01] applyImportedState idempotent re-import writes 0 times to store", appliesBeforeStateNoop, sp.applyCount)
            checkEq("[R1-01] applyImportedState idempotent re-import preserves undoFile S0", undoSnap1, undoFile.readText(Charsets.UTF_8))

            val rb = SettingsBackupCodec.restorePreImportUndoFromFile(undoFile, store)
            checkEq("[R1-01] restorePreImportUndoFromFile restores exact S0 after idempotent re-imports", true, rb.success)
            checkEq("[R1-01] store equals exact S0 after rollback", s0, store.readState())

            // [R1-02] Unwritable/locked undoFile fails closed in BOTH applyImportedJson and applyImportedState without mutating store
            val lockedUndo = File(tmpRoot, "locked_undo.json").apply { mkdirs() }
            File(lockedUndo, "blocker").writeText("locked")
            val sp2 = R1MemPrefs()
            val store2 = LauncherStore(sp2, legacySp = null)
            store2.updateAppearance { it.copy(homeMode = HomeMode.GRID, dimPercent = 45) }
            val base2 = store2.readState()
            val applies2 = sp2.applyCount

            checkEq("[R1-02] applyImportedJson returns null when undoFile write fails", null, SettingsBackupCodec.applyImportedJson(store2, s1Json, undoFile = lockedUndo))
            checkEq("[R1-02] applyImportedJson leaves store unmutated on undo failure", base2, store2.readState())
            checkEq("[R1-02] applyImportedJson performs 0 store applies on undo failure", applies2, sp2.applyCount)

            val s1State = SettingsBackupCodec.decode(s1Json, fallback = base2)!!
            val resState = SettingsBackupCodec.applyImportedState(store2, s1State, undoFile = lockedUndo)
            checkEq("[R1-02] applyImportedState fails closed returning unchanged base state on undo failure", base2, resState)
            checkEq("[R1-02] applyImportedState leaves store unmutated on undo failure", base2, store2.readState())
            checkEq("[R1-02] applyImportedState performs 0 store applies on undo failure", applies2, sp2.applyCount)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testWave5R2Mutant018ProbeFifoLiveLstatGuard() {
        var openCalls = 0
        var closeCalls = 0
        var lstatReturnsFifo = false
        val ops = object : RootBridgeClient.FifoOps {
            override fun lstatIsFifo(path: String): Boolean = lstatReturnsFifo
            override fun openWriteNonBlockNoFollow(path: String): Any {
                openCalls++
                return Object()
            }
            override fun fstatIsFifo(handle: Any): Boolean = true
            override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
            override fun close(handle: Any) { closeCalls++ }
        }
        checkEq("[R2-03][MUT-018] probeFifoLive returns false when lstatIsFifo is false", false, RootBridgeClient.probeFifoLive(ops, "/fake/remote.fifo"))
        checkEq("[R2-03][MUT-018] probeFifoLive does NOT open path when lstatIsFifo is false", 0, openCalls)
        checkEq("[R2-03][MUT-018] probeFifoLive closeCalls stays 0 when lstatIsFifo is false", 0, closeCalls)

        lstatReturnsFifo = true
        checkEq("[R2-03][MUT-018] probeFifoLive positive control returns true when lstat+fstat are FIFO", true, RootBridgeClient.probeFifoLive(ops, "/fake/remote.fifo"))
        checkEq("[R2-03][MUT-018] probeFifoLive positive control opens once", 1, openCalls)
        checkEq("[R2-03][MUT-018] probeFifoLive positive control closes once", 1, closeCalls)
    }

    // =========================================================================
    // CC7 Lane 4.1B3 Helpers & Regression Tests
    // =========================================================================

    @Suppress("UNCHECKED_CAST")
    private fun <T> unsafeAlloc(cls: Class<T>): T {
        val unsafeCls = Class.forName("sun.misc.Unsafe")
        val f = unsafeCls.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        return unsafeCls.getMethod("allocateInstance", Class::class.java).invoke(unsafe, cls) as T
    }

    private class TestSleepContext : ContextWrapper(null) {
        private var fDir: File? = null
        private var prefs: SharedPreferences = R1MemPrefs()
        private var pkg: String = "com.will.ambienthome"
        fun init(filesDir: File, sp: SharedPreferences = R1MemPrefs(), pkgName: String = "com.will.ambienthome"): TestSleepContext {
            fDir = filesDir; prefs = sp; pkg = pkgName; return this
        }
        override fun getFilesDir(): File = fDir!!
        override fun getPackageName(): String = pkg
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getSystemService(name: String): Any? = null
    }

    private fun setField(target: Any, name: String, value: Any?): Boolean {
        val f = target.javaClass.declaredFields.firstOrNull { it.name == name } ?: return false
        f.isAccessible = true; f.set(target, value); return true
    }

    private fun getField(target: Any, name: String): Any? {
        val f = target.javaClass.declaredFields.firstOrNull { it.name == name } ?: return null
        f.isAccessible = true; return f.get(target)
    }

    private fun findMethod(cls: Class<*>, prefix: String, paramCount: Int): java.lang.reflect.Method? =
        cls.declaredMethods.firstOrNull {
            !it.isSynthetic && !it.name.contains("\$lambda\$") && !it.name.endsWith("\$default") &&
                (it.name == prefix || it.name.startsWith("$prefix\$")) && it.parameterCount == paramCount
        }?.apply { isAccessible = true }

    private fun withCleanSleepController(ctx: Context, block: () -> Unit) {
        val origClock = SleepTimerController.elapsedClockMs
        val origHdmi = SleepTimerController.hdmiSleepDispatcher
        val hookNames = listOf(
            "audioVolGetter", "audioVolSetter", "audioFocusAbandoner",
            "postDelayedHook", "removeCallbackHook", "postHook", "ioDispatcher",
            "alarmSchedulerHook", "alarmCancellerHook", "prefsHook", "bootIdHook",
            "restoreDelayMs", "broadcastAnrGuardMs", "bridgeHomeDispatcher", "sleepPauseDispatcher"
        )
        val savedHooks = LinkedHashMap<String, Any?>()
        for (n in hookNames) {
            if (SleepTimerController::class.java.declaredFields.any { it.name == n }) savedHooks[n] = getField(SleepTimerController, n)
        }
        SleepTimerController.cancel(ctx)
        SleepTimerController.consumePendingBlackout()
        try {
            block()
        } finally {
            SleepTimerController.detachListeners()
            SleepTimerController.cancel(ctx)
            SleepTimerController.consumePendingBlackout()
            SleepTimerController.elapsedClockMs = origClock
            SleepTimerController.hdmiSleepDispatcher = origHdmi
            for ((k, v) in savedHooks) setField(SleepTimerController, k, v)
        }
    }

    private fun testBug009MidFadeCancellableState() {
        val tmpRoot = Files.createTempDirectory("cc7_bug009_").toFile()
        try {
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, R1MemPrefs())
            // 1. SleepTriggerState exposes isFading()
            val isFadingM = findMethod(SleepTriggerState::class.java, "isFading", 0)
            check("[BUG-009] SleepTriggerState exposes isFading()", isFadingM != null)
            if (isFadingM != null) {
                val st = SleepTriggerState()
                checkEq("[BUG-009] idle isFading=false", false, isFadingM.invoke(st))
                st.arm(50_000L)
                checkEq("[BUG-009] armed isFading=false", false, isFadingM.invoke(st))
                val fGen = st.tryBeginSleep(nowElapsedMs = 50_000L)
                checkEq("[BUG-009] mid-fade isFading=true", true, isFadingM.invoke(st))
                st.completeFade(fGen)
                checkEq("[BUG-009] post-fade isFading=false", false, isFadingM.invoke(st))
            }

            // 2. End-to-end SleepTimerController mid-fade state stays active=true & warningActive=true and cancel restores volume!
            withCleanSleepController(ctx) {
                var nowMs = 100_000L
                val emitted = CopyOnWriteArrayList<SleepTimerState>()
                val postedDelayed = CopyOnWriteArrayList<Runnable>()
                val volLog = CopyOnWriteArrayList<Int>()
                var focusAbandoned = 0
                SleepTimerController.elapsedClockMs = { nowMs }
                SleepTimerController.hdmiSleepDispatcher = { _ -> true to "" }
                val hasHooks = setField(SleepTimerController, "ioDispatcher", { r: () -> Unit -> r() }) &&
                    setField(SleepTimerController, "bootIdHook", { "boot-009" }) &&
                    setField(SleepTimerController, "audioVolGetter", { _: Context -> 14 }) &&
                    setField(SleepTimerController, "audioVolSetter", { _: Context, v: Int -> volLog.add(v); Unit }) &&
                    setField(SleepTimerController, "audioFocusAbandoner", { _: Context -> focusAbandoned++; Unit }) &&
                    setField(SleepTimerController, "postHook", { r: Runnable -> r.run(); true }) &&
                    setField(SleepTimerController, "postDelayedHook", { r: Runnable, _: Long -> postedDelayed.add(r); true }) &&
                    setField(SleepTimerController, "removeCallbackHook", { r: Runnable -> postedDelayed.remove(r); Unit })
                check("[BUG-009] SleepTimerController exposes fade/handler hooks", hasHooks)

                SleepTimerController.attachListeners(onState = { emitted.add(it) }, onBlackout = {})
                SleepTimerController.armFromRemote(ctx, 1) // deadline = 160_000L
                nowMs = 160_000L
                postedDelayed.clear()
                emitted.clear()
                volLog.clear()
                SleepTimerController.onAlarmFired(ctx, null, null)

                val midState = SleepTimerController.currentState()
                checkEq("[BUG-009] currentState() during 3.6s fade reports active=true", true, midState.active)
                checkEq("[BUG-009] currentState() during fade reports warningActive=true", true, midState.warningActive)
                check("[BUG-009] currentState() during fade has non-empty badgeText", midState.badgeText.isNotEmpty(), "state=$midState")
                check("[BUG-009] listener received active+warning state during fade", emitted.isNotEmpty() && emitted.last().active && emitted.last().warningActive, "emitted=$emitted")

                // Mid-fade cancellation aborts fade, restores STREAM_MUSIC volume 14, and emits inactive state
                SleepTimerController.cancel(ctx)
                checkEq("[BUG-009] mid-fade cancel restores original STREAM_MUSIC volume 14", 14, volLog.lastOrNull())
                check("[BUG-009] mid-fade cancel abandons AudioFocus", focusAbandoned >= 1)
                checkEq("[BUG-009] currentState() after mid-fade cancel is inactive", false, SleepTimerController.currentState().active)
                checkEq("[BUG-009] listener received inactive state after cancel", false, emitted.lastOrNull()?.active)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testBug010BlackoutTokenAndAsyncBridgeHome() {
        val tmpRoot = Files.createTempDirectory("cc7_bug010_").toFile()
        try {
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, R1MemPrefs())
            withCleanSleepController(ctx) {
                var nowMs = 50_000L
                SleepTimerController.elapsedClockMs = { nowMs }
                setField(SleepTimerController, "ioDispatcher", { r: () -> Unit -> r() })
                setField(SleepTimerController, "bootIdHook", { "boot-010" })
                setField(SleepTimerController, "postHook", { r: Runnable -> r.run(); true })
                setField(SleepTimerController, "postDelayedHook", { _: Runnable, _: Long -> true })
                setField(SleepTimerController, "removeCallbackHook", { _: Runnable -> Unit })

                // 1. cancel() and startTimer() MUST clear pendingBlackoutToken
                SleepTimerController.armPendingBlackoutForTest()
                SleepTimerController.cancel(ctx)
                checkEq("[BUG-010] cancel() clears pendingBlackoutToken", false, SleepTimerController.consumePendingBlackout())

                SleepTimerController.armPendingBlackoutForTest()
                SleepTimerController.startTimer(ctx, 15)
                checkEq("[BUG-010] armTimerLocked() clears pendingBlackoutToken", false, SleepTimerController.consumePendingBlackout())
                SleepTimerController.cancel(ctx)

                // 2. launchBlackoutHomeWith: token armed ONLY on outcome=="started", cleared on bridge_home & bal_blocked, async bridge handoff triggers onBlackout!
                val launchM = findMethod(SleepTimerController::class.java, "launchBlackoutHomeWith", 5)
                check("[BUG-010] SleepTimerController exposes launchBlackoutHomeWith(5)", launchM != null)
                if (launchM != null) {
                    val trigField = SleepTimerController::class.java.getDeclaredField("triggerState").apply { isAccessible = true }
                    val trig = trigField.get(SleepTimerController) as SleepTriggerState
                    val liveGen1 = getField(trig, "generation") as Long
                    // 2a. outcome == "started" keeps token armed once
                    val resStarted = launchM.invoke(SleepTimerController, ctx, liveGen1, true, { true }, { _: (Boolean) -> Unit -> })
                    checkEq("[BUG-010] BAL eligible startActivity -> started", "started", resStarted)
                    checkEq("[BUG-010] pendingBlackoutToken armed on started", true, SleepTimerController.consumePendingBlackout())
                    checkEq("[BUG-010] pendingBlackoutToken single-use", false, SleepTimerController.consumePendingBlackout())

                    // 2b. startActivity fails -> clears token & dispatches async bridge HOME
                    var fallbackDispatched = false
                    val liveGen2 = getField(trig, "generation") as Long
                    val resFailStart = launchM.invoke(SleepTimerController, ctx, liveGen2, true, { false }, { cb: (Boolean) -> Unit -> fallbackDispatched = true; cb(false) })
                    checkEq("[BUG-010] failed startActivity clears pendingBlackoutToken", false, SleepTimerController.consumePendingBlackout())
                    checkEq("[BUG-010] failed startActivity invokes async bridge HOME", true, fallbackDispatched)
                    check("[BUG-010] failed startActivity returns non-started outcome", resFailStart != "started", "res=$resFailStart")

                    // 2c. BAL blocked (!balEligible) -> NEVER leaks pendingBlackoutToken; async worker delivers reliable blackout handoff into attachListeners!
                    trig.arm(nowMs)
                    val activeGen = trig.tryBeginSleep(nowElapsedMs = nowMs)
                    trig.completeFade(activeGen)

                    val callerThread = Thread.currentThread()
                    val workerThreadRef = AtomicReference<Thread?>(null)
                    val workerDone = CountDownLatch(1)
                    val asyncWorker: ((Boolean) -> Unit) -> Unit = { onRes ->
                        Thread({
                            try {
                                workerThreadRef.set(Thread.currentThread())
                                // Prove caller did NOT hold stateLock across FIFO dispatch (currentState acquires/reads cleanly without deadlock)
                                SleepTimerController.currentState()
                                onRes(true)
                            } finally {
                                workerDone.countDown()
                            }
                        }, "test-bridge-home").apply { isDaemon = true; start() }
                    }
                    launchM.invoke(SleepTimerController, ctx, activeGen, false, { true }, asyncWorker)
                    checkEq("[BUG-010] bridge_home fallback leaves pendingBlackoutToken=false (no anti-spoof leak)", false, SleepTimerController.consumePendingBlackout())
                    check("[BUG-010] bridge_home worker completed", workerDone.await(3, TimeUnit.SECONDS))
                    check("[BUG-010] bridge_home FIFO ran off caller thread", workerThreadRef.get() != null && workerThreadRef.get() !== callerThread)

                    var blackoutCalls = 0
                    SleepTimerController.attachListeners(onState = {}, onBlackout = { blackoutCalls++ })
                    checkEq("[BUG-010] attachListeners within 5s window enters blackout via bounded bridge handoff", 1, blackoutCalls)
                    // Second attachListeners MUST NOT replay blackout
                    SleepTimerController.attachListeners(onState = {}, onBlackout = { blackoutCalls++ })
                    checkEq("[BUG-010] bounded bridge handoff is single-use", 1, blackoutCalls)

                    // 2d. Bridge HOME failure (onResult(false)) clears handoff -> attachListeners does NOT blackout
                    blackoutCalls = 0
                    launchM.invoke(SleepTimerController, ctx, activeGen, false, { true }, { cb: (Boolean) -> Unit -> cb(false) })
                    SleepTimerController.attachListeners(onState = {}, onBlackout = { blackoutCalls++ })
                    checkEq("[BUG-010] failed bridge HOME never triggers spurious blackout", 0, blackoutCalls)
                }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testBug011StaleGraceExpiryAndRestoreReschedule() {
        val tmpRoot = Files.createTempDirectory("cc7_bug011_").toFile()
        try {
            // 1. SleepTriggerState.tryBeginSleep drops deadlines > MAX_PAST_GRACE_MS (5m) without firing
            val st = SleepTriggerState()
            val (gExact, _) = st.arm(100_000L)
            check("[BUG-011] exact 5m grace boundary fires", st.tryBeginSleep(expectedGen = gExact, nowElapsedMs = 400_000L) > gExact)

            val stPast1 = SleepTriggerState()
            val (gPast1, _) = stPast1.arm(100_000L)
            checkEq("[BUG-011] 1ms past 5m grace rejected (-1L)", -1L, stPast1.tryBeginSleep(expectedGen = gPast1, nowElapsedMs = 400_001L))
            checkEq("[BUG-011] 1ms past 5m grace clears snapshotDeadline", null, stPast1.snapshotDeadline())

            val stHours = SleepTriggerState()
            val (gHours, _) = stHours.arm(100_000L)
            checkEq("[BUG-011] 2 hours past grace rejected (-1L)", -1L, stHours.tryBeginSleep(expectedGen = gHours, nowElapsedMs = 100_000L + 7_200_000L))
            checkEq("[BUG-011] 2 hours past grace clears snapshotDeadline", null, stHours.snapshotDeadline())

            val stMin = SleepTriggerState()
            val (gMin, _) = stMin.arm(Long.MIN_VALUE)
            checkEq("[BUG-011] Long.MIN_VALUE deadline at now=0 expires without overflow", -1L, stMin.tryBeginSleep(expectedGen = gMin, nowElapsedMs = 0L))
            checkEq("[BUG-011] Long.MIN_VALUE deadline cleared", null, stMin.snapshotDeadline())

            // 2. restoreIfNeeded() reschedules AlarmManager on future deadlines, triggers overdue-within-grace, and drops stale deadlines on attachListeners/tickTask
            val sp = R1MemPrefs()
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, sp)
            withCleanSleepController(ctx) {
                var nowMs = 100_000L
                val scheduled = CopyOnWriteArrayList<Pair<Long, Long>>()
                var cancelAlarms = 0
                SleepTimerController.elapsedClockMs = { nowMs }
                SleepTimerController.hdmiSleepDispatcher = { _ -> true to "" }
                setField(SleepTimerController, "ioDispatcher", { r: () -> Unit -> r() })
                setField(SleepTimerController, "prefsHook", { _: Context -> sp })
                setField(SleepTimerController, "bootIdHook", { "boot-011" })
                setField(SleepTimerController, "alarmSchedulerHook", { _: Context, dl: Long, g: Long -> scheduled.add(dl to g); Unit })
                setField(SleepTimerController, "alarmCancellerHook", { _: Context -> cancelAlarms++; Unit })
                setField(SleepTimerController, "postHook", { r: Runnable -> r.run(); true })
                setField(SleepTimerController, "postDelayedHook", { _: Runnable, _: Long -> true })
                setField(SleepTimerController, "removeCallbackHook", { _: Runnable -> Unit })

                // 2a. Future deadline persisted -> restoreIfNeeded MUST reschedule AlarmManager even when stateListener==null
                SleepTimerController.persistDeadline(sp, 700_000L, "boot-011", 7L)
                SleepTimerController.restoreIfNeeded(ctx)
                check("[BUG-011] restoreIfNeeded reschedules AlarmManager on future deadline",
                    scheduled.size == 1 && scheduled[0].first == 700_000L && scheduled[0].second >= 7L,
                    "scheduled=${scheduled.toList()}")
                checkEq("[BUG-011] future deadline stays active", true, SleepTimerController.currentState().active)

                // 2b. Jump clock hours past grace -> attachListeners MUST drop/clear stale deadline without triggering sleep!
                var blackoutFired = 0
                nowMs = 700_000L + 600_000L // 10 min overdue
                SleepTimerController.attachListeners(onState = {}, onBlackout = { blackoutFired++ })
                checkEq("[BUG-011] attachListeners drops stale deadline (>5m overdue)", false, SleepTimerController.currentState().active)
                checkEq("[BUG-011] attachListeners never triggers blackout on stale deadline", 0, blackoutFired)
                checkEq("[BUG-011] attachListeners clears persisted stale deadline", null, SleepTimerController.readPersistedDeadline(sp, "boot-011", 700_000L))
                check("[BUG-011] attachListeners cancels stale alarm", cancelAlarms >= 1)
                SleepTimerController.detachListeners()

                // 2c. Overdue within grace (2 min past) with stateListener==null -> restoreIfNeeded triggers immediately (no zombie armed state!)
                scheduled.clear()
                SleepTimerController.cancel(ctx)
                nowMs = 220_000L
                SleepTimerController.persistDeadline(sp, 100_000L, "boot-011", 9L)
                var hdmiCount = 0
                val hdmiLatch = CountDownLatch(1)
                SleepTimerController.hdmiSleepDispatcher = { _ -> hdmiCount++; hdmiLatch.countDown(); true to "" }
                SleepTimerController.restoreIfNeeded(ctx)
                check("[BUG-011] restoreIfNeeded triggers overdue-within-grace deadline immediately", hdmiLatch.await(3, TimeUnit.SECONDS))
                checkEq("[BUG-011] overdue-within-grace dispatched HDMI sleep", 1, hdmiCount)
                checkEq("[BUG-011] overdue-within-grace cleared persisted prefs", null, SleepTimerController.readPersistedDeadline(sp, "boot-011", 100_000L))
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testConcurrency003PendingResultOrderAndAnrGuard() {
        val tmpRoot = Files.createTempDirectory("cc7_conc003_").toFile()
        try {
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, R1MemPrefs())
            val alarmFinisherM = findMethod(SleepTimerController::class.java, "onAlarmFiredWithFinisher", 3)
            val anrConst = getField(SleepTimerController, "BROADCAST_ANR_GUARD_MS") as? Long
            check("[CONCURRENCY-003] SleepTimerController exposes onAlarmFiredWithFinisher & BROADCAST_ANR_GUARD_MS < 9s",
                alarmFinisherM != null && anrConst != null && anrConst in 1_000L..8_999L, "anrConst=$anrConst")
            if (alarmFinisherM == null) return

            withCleanSleepController(ctx) {
                var nowMs = 100_000L
                SleepTimerController.elapsedClockMs = { nowMs }
                setField(SleepTimerController, "ioDispatcher", { r: () -> Unit -> r() })
                setField(SleepTimerController, "bootIdHook", { "boot-003" })
                setField(SleepTimerController, "postHook", { r: Runnable -> r.run(); true })

                // 1. Exception in prefsHook / alarmCancellerHook MUST still guarantee PendingResult.finish() exactly once (0 leak!)
                SleepTimerController.armFromRemote(ctx, 1)
                nowMs = 160_000L
                setField(SleepTimerController, "alarmCancellerHook", { _: Context -> throw SecurityException("binder dead") })
                setField(SleepTimerController, "prefsHook", { _: Context -> throw RuntimeException("prefs boom") })
                val errFinishCount = AtomicInteger(0)
                alarmFinisherM.invoke(SleepTimerController, ctx, { errFinishCount.incrementAndGet(); Unit }, null)
                checkEq("[CONCURRENCY-003] exception path calls PendingResult.finish() exactly once", 1, errFinishCount.get())

                // 2. Strict causal order: audio volume restore + AudioFocus abandon BEFORE HDMI SLEEP BEFORE PendingResult.finish()!
                setField(SleepTimerController, "alarmCancellerHook", null)
                setField(SleepTimerController, "prefsHook", { _: Context -> R1MemPrefs() })
                setField(SleepTimerController, "restoreDelayMs", 25L)
                setField(SleepTimerController, "broadcastAnrGuardMs", 5_000L)
                val sched = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "test-main-sched").apply { isDaemon = true } }
                try {
                    val events = CopyOnWriteArrayList<String>()
                    val finishLatch = CountDownLatch(1)
                    val finishCount = AtomicInteger(0)
                    val hdmiGate = CountDownLatch(1)
                    val hdmiEntered = CountDownLatch(1)

                    setField(SleepTimerController, "postDelayedHook", { r: Runnable, d: Long ->
                        sched.schedule({ r.run() }, minOf(d, 25L), TimeUnit.MILLISECONDS); true
                    })
                    setField(SleepTimerController, "removeCallbackHook", { _: Runnable -> Unit })
                    setField(SleepTimerController, "audioVolGetter", { _: Context -> 12 })
                    setField(SleepTimerController, "audioVolSetter", { _: Context, v: Int ->
                        if (v == 12) events.add("vol_restore:$v"); Unit
                    })
                    setField(SleepTimerController, "audioFocusAbandoner", { _: Context ->
                        events.add("focus_abandon"); Unit
                    })
                    SleepTimerController.hdmiSleepDispatcher = { _ ->
                        events.add("hdmi_sleep")
                        hdmiEntered.countDown()
                        val gateOk = hdmiGate.await(3, TimeUnit.SECONDS)
                        gateOk to ""
                    }
                    SleepTimerController.attachListeners(onState = {}, onBlackout = {})
                    nowMs = 200_000L
                    SleepTimerController.armFromRemote(ctx, 1) // 260_000L
                    nowMs = 260_000L
                    alarmFinisherM.invoke(SleepTimerController, ctx, {
                        events.add("pending_finish")
                        finishCount.incrementAndGet()
                        finishLatch.countDown()
                        Unit
                    }, null)

                    check("[CONCURRENCY-003] HDMI worker entered after audio cleanup", hdmiEntered.await(3, TimeUnit.SECONDS))
                    checkEq("[CONCURRENCY-003] PendingResult stays alive while HDMI worker is in-flight", 0, finishCount.get())
                    hdmiGate.countDown()
                    check("[CONCURRENCY-003] PendingResult finished after HDMI worker", finishLatch.await(3, TimeUnit.SECONDS))
                    checkEq("[CONCURRENCY-003] PendingResult finished exactly once", 1, finishCount.get())
                    val iVol = events.indexOf("vol_restore:12")
                    val iFocus = events.indexOf("focus_abandon")
                    val iHdmi = events.indexOf("hdmi_sleep")
                    val iFin = events.indexOf("pending_finish")
                    check("[CONCURRENCY-003] strict order vol_restore & focus_abandon < hdmi_sleep < pending_finish ($events)",
                        iVol >= 0 && iFocus >= 0 && iHdmi > iVol && iHdmi > iFocus && iFin > iHdmi, "events=$events")

                    // 3. Hard <9s ANR guard finishes PendingResult if HDMI worker stalls, and late worker exit never double-finishes
                    val stallGate = CountDownLatch(1)
                    val anrFinishLatch = CountDownLatch(1)
                    val anrFinishCount = AtomicInteger(0)
                    setField(SleepTimerController, "broadcastAnrGuardMs", 90L)
                    setField(SleepTimerController, "audioVolGetter", null)
                    setField(SleepTimerController, "audioVolSetter", null)
                    setField(SleepTimerController, "audioFocusAbandoner", null)
                    SleepTimerController.hdmiSleepDispatcher = { _ ->
                        stallGate.await(3, TimeUnit.SECONDS) to ""
                    }
                    nowMs = 400_000L
                    SleepTimerController.armFromRemote(ctx, 1) // 460_000L
                    nowMs = 460_000L
                    setField(SleepTimerController, "ioDispatcher", null) // async sleepIo so stallGate doesn't block caller
                    alarmFinisherM.invoke(SleepTimerController, ctx, {
                        anrFinishCount.incrementAndGet()
                        anrFinishLatch.countDown()
                        Unit
                    }, null)
                    check("[CONCURRENCY-003] ANR guard fired while HDMI stalled", anrFinishLatch.await(2, TimeUnit.SECONDS))
                    stallGate.countDown()
                    Thread.sleep(60L)
                    checkEq("[CONCURRENCY-003] ANR guard + late HDMI completion finishes PendingResult strictly once", 1, anrFinishCount.get())

                    // 4. Defensive identity guard (L403 & L328): stale Alarm #1 cleanupTask / finishSleepLocked MUST NOT finish Alarm #2's PendingResult!
                    setField(SleepTimerController, "ioDispatcher", { r: () -> Unit -> r() })
                    setField(SleepTimerController, "broadcastAnrGuardMs", 5_000L)
                    setField(SleepTimerController, "restoreDelayMs", 500L)
                    val capturedDelayed = CopyOnWriteArrayList<Runnable>()
                    setField(SleepTimerController, "postDelayedHook", { r: Runnable, _: Long -> capturedDelayed.add(r); true })
                    setField(SleepTimerController, "removeCallbackHook", { _: Runnable -> Unit })
                    setField(SleepTimerController, "audioVolGetter", { _: Context -> 0 }) // skip fade steps -> schedules cleanupTask immediately
                    setField(SleepTimerController, "audioVolSetter", { _: Context, _: Int -> Unit })
                    setField(SleepTimerController, "audioFocusAbandoner", { _: Context -> Unit })
                    val hdmi2Entered = CountDownLatch(1)
                    val hdmi2Gate = CountDownLatch(1)
                    SleepTimerController.hdmiSleepDispatcher = { _ ->
                        hdmi2Entered.countDown()
                        hdmi2Gate.await(3, TimeUnit.SECONDS) to ""
                    }
                    val fin1Count = AtomicInteger(0)
                    nowMs = 600_000L
                    SleepTimerController.armFromRemote(ctx, 1) // 660_000L
                    nowMs = 660_000L
                    capturedDelayed.clear()
                    alarmFinisherM.invoke(SleepTimerController, ctx, { fin1Count.incrementAndGet(); Unit }, null)
                    val staleCleanupTask = capturedDelayed.lastOrNull()
                    check("[CONCURRENCY-003] Alarm #1 scheduled post-sleep cleanupTask", staleCleanupTask != null)

                    // Alarm #2 fires BEFORE Alarm #1's stale cleanupTask runs -> Alarm #2 owns pendingBroadcastFinisher
                    val fin2Count = AtomicInteger(0)
                    val fin2Latch = CountDownLatch(1)
                    setField(SleepTimerController, "audioVolGetter", null)
                    setField(SleepTimerController, "audioVolSetter", null)
                    setField(SleepTimerController, "audioFocusAbandoner", null)
                    nowMs = 700_000L
                    SleepTimerController.armFromRemote(ctx, 1) // 760_000L
                    nowMs = 760_000L
                    setField(SleepTimerController, "ioDispatcher", null) // async sleepIo so hdmi2Gate doesn't block caller
                    alarmFinisherM.invoke(SleepTimerController, ctx, { fin2Count.incrementAndGet(); fin2Latch.countDown(); Unit }, null)
                    check("[CONCURRENCY-003] Alarm #2 HDMI worker active", hdmi2Entered.await(3, TimeUnit.SECONDS))
                    checkEq("[CONCURRENCY-003] Alarm #1 finisher already completed once", 1, fin1Count.get())
                    checkEq("[CONCURRENCY-003] Alarm #2 finisher alive before stale cleanupTask", 0, fin2Count.get())

                    // Run Alarm #1's stale cleanupTask -> MUST NOT finish Alarm #2's PendingResult!
                    staleCleanupTask?.run()
                    checkEq("[CONCURRENCY-003] stale Alarm #1 cleanupTask MUST NOT finish Alarm #2 PendingResult", 0, fin2Count.get())

                    // Also invoke stale finishSleepLocked with wrong gen while Alarm #2 holds pendingBroadcastFinisher -> MUST NOT finish Alarm #2!
                    val finishSleep5 = findMethod(SleepTimerController::class.java, "finishSleepLocked", 5)
                    val finishSleep4 = findMethod(SleepTimerController::class.java, "finishSleepLocked", 4)
                    val staleFin: () -> Unit = {}
                    if (finishSleep5 != null) {
                        finishSleep5.invoke(SleepTimerController, ctx, null, 0, -999L, staleFin)
                    } else if (finishSleep4 != null) {
                        finishSleep4.invoke(SleepTimerController, ctx, null, 0, -999L)
                    }
                    checkEq("[CONCURRENCY-003] stale finishSleepLocked MUST NOT finish Alarm #2 PendingResult", 0, fin2Count.get())

                    hdmi2Gate.countDown()
                    check("[CONCURRENCY-003] Alarm #2 finished cleanly after HDMI gate release", fin2Latch.await(3, TimeUnit.SECONDS))
                    checkEq("[CONCURRENCY-003] Alarm #2 finished strictly once", 1, fin2Count.get())

                    // 5. [CONCURRENCY-003 R3] Real production sleepIo (ioDispatcher == null) stalled on bridgeHomeDispatcher (500ms):
                    //    ANR guard MUST fire on dedicated anrGuardIo while sleepIo is still stalled (<350ms) and complete strictly once!
                    SleepTimerController.detachListeners()
                    SleepTimerController.cancel(ctx)
                    setField(SleepTimerController, "ioDispatcher", { r: () -> Unit -> r() })
                    setField(SleepTimerController, "audioVolGetter", null)
                    setField(SleepTimerController, "audioVolSetter", null)
                    setField(SleepTimerController, "audioFocusAbandoner", null)
                    setField(SleepTimerController, "broadcastAnrGuardMs", 120L)
                    nowMs = 800_000L
                    SleepTimerController.armFromRemote(ctx, 1) // 860_000L
                    nowMs = 860_000L
                    val bridgeEntered = CountDownLatch(1)
                    val bridgeGate = CountDownLatch(1)
                    val bridgeDone = CountDownLatch(1)
                    val bridgeStallDone = AtomicBoolean(false)
                    val bridgeThreadRef = AtomicReference<Thread?>(null)
                    val realHdmiGate = CountDownLatch(1)
                    val realHdmiDone = CountDownLatch(1)
                    val realFinLatch = CountDownLatch(1)
                    val realFinCount = AtomicInteger(0)
                    val realFiredWhileStalled = AtomicBoolean(false)
                    val realFinElapsedMs = AtomicLong(-1L)
                    val realFinThreadRef = AtomicReference<String>("")
                    setField(SleepTimerController, "bridgeHomeDispatcher", { _: Context ->
                        bridgeThreadRef.set(Thread.currentThread())
                        bridgeEntered.countDown()
                        val released = bridgeGate.await(550, TimeUnit.MILLISECONDS)
                        bridgeStallDone.set(true)
                        bridgeDone.countDown()
                        released to ""
                    })
                    SleepTimerController.hdmiSleepDispatcher = { _ ->
                        val ok = realHdmiGate.await(3, TimeUnit.SECONDS)
                        realHdmiDone.countDown()
                        ok to ""
                    }
                    setField(SleepTimerController, "ioDispatcher", null) // REAL production sleepIo!
                    val realStartNs = System.nanoTime()
                    try {
                        alarmFinisherM.invoke(SleepTimerController, ctx, {
                            realFinElapsedMs.compareAndSet(-1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - realStartNs))
                            realFiredWhileStalled.compareAndSet(false, !bridgeStallDone.get())
                            realFinThreadRef.compareAndSet("", Thread.currentThread().name)
                            realFinCount.incrementAndGet()
                            realFinLatch.countDown()
                            Unit
                        }, null)
                        check("[CONCURRENCY-003 R3] real sleepIo entered stalled bridgeHomeDispatcher", bridgeEntered.await(2, TimeUnit.SECONDS))
                        val bt = bridgeThreadRef.get()
                        check("[CONCURRENCY-003 R3] bridgeHomeDispatcher ran on daemon ambient-sleep-io",
                            bt != null && bt.isDaemon && bt.name == "ambient-sleep-io", "thread=${bt?.name}")
                        val firedInTime = realFinLatch.await(350, TimeUnit.MILLISECONDS)
                        check("[CONCURRENCY-003 R3] ANR guard fired within 350ms while real sleepIo stalled", firedInTime, "elapsedMs=${realFinElapsedMs.get()}")
                        checkEq("[CONCURRENCY-003 R3] ANR guard fired while bridgeHomeDispatcher still stalled", true, realFiredWhileStalled.get())
                        check("[CONCURRENCY-003 R3] ANR guard elapsedMs < 350ms", realFinElapsedMs.get() in 0L..349L, "elapsedMs=${realFinElapsedMs.get()}")
                        checkEq("[CONCURRENCY-003 R3] ANR guard ran on ambient-sleep-anr-guard", "ambient-sleep-anr-guard", realFinThreadRef.get())
                    } finally {
                        bridgeGate.countDown()
                        realHdmiGate.countDown()
                    }
                    check("[CONCURRENCY-003 R3] stalled bridgeHomeDispatcher exited cleanly", bridgeDone.await(3, TimeUnit.SECONDS))
                    check("[CONCURRENCY-003 R3] stalled HDMI worker exited cleanly", realHdmiDone.await(3, TimeUnit.SECONDS))
                    Thread.sleep(60L)
                    checkEq("[CONCURRENCY-003 R3] ANR guard + late completion finished strictly once", 1, realFinCount.get())

                    // 6. [CONCURRENCY-003 R3] Contended stateLock MUST NOT block ANR guard on anrGuardIo!
                    SleepTimerController.cancel(ctx)
                    setField(SleepTimerController, "ioDispatcher", { r: () -> Unit -> r() })
                    setField(SleepTimerController, "bridgeHomeDispatcher", { _: Context -> true to "" })
                    setField(SleepTimerController, "broadcastAnrGuardMs", 120L)
                    nowMs = 900_000L
                    SleepTimerController.armFromRemote(ctx, 1) // 960_000L
                    nowMs = 960_000L
                    val lockObj = getField(SleepTimerController, "stateLock")!!
                    val lockHdmiEntered = CountDownLatch(1)
                    val lockHdmiGate = CountDownLatch(1)
                    val lockHdmiDone = CountDownLatch(1)
                    val lockHeld = CountDownLatch(1)
                    val lockGate = CountDownLatch(1)
                    val lockGateResult = AtomicBoolean(false)
                    val lockReleased = AtomicBoolean(false)
                    val lockHolderDone = CountDownLatch(1)
                    val lockFinLatch = CountDownLatch(1)
                    val lockFinCount = AtomicInteger(0)
                    val lockFiredWhileHeld = AtomicBoolean(false)
                    val lockFinElapsedMs = AtomicLong(-1L)
                    SleepTimerController.hdmiSleepDispatcher = { _ ->
                        lockHdmiEntered.countDown()
                        val ok = lockHdmiGate.await(3, TimeUnit.SECONDS)
                        lockHdmiDone.countDown()
                        ok to ""
                    }
                    setField(SleepTimerController, "ioDispatcher", null) // REAL production sleepIo!
                    val lockStartNs = System.nanoTime()
                    try {
                        alarmFinisherM.invoke(SleepTimerController, ctx, {
                            lockFinElapsedMs.compareAndSet(-1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lockStartNs))
                            lockFiredWhileHeld.compareAndSet(false, !lockReleased.get())
                            lockFinCount.incrementAndGet()
                            lockFinLatch.countDown()
                            Unit
                        }, null)
                        check("[CONCURRENCY-003 R3] HDMI worker entered before stateLock contention", lockHdmiEntered.await(2, TimeUnit.SECONDS))
                        Thread({
                            synchronized(lockObj) {
                                lockHeld.countDown()
                                lockGateResult.set(lockGate.await(550, TimeUnit.MILLISECONDS))
                                lockReleased.set(true)
                            }
                            lockHolderDone.countDown()
                        }, "test-statelock-holder").apply { isDaemon = true; start() }
                        check("[CONCURRENCY-003 R3] helper thread acquired stateLock", lockHeld.await(2, TimeUnit.SECONDS))
                        val firedLocked = lockFinLatch.await(350, TimeUnit.MILLISECONDS)
                        check("[CONCURRENCY-003 R3] ANR guard fired while stateLock contended", firedLocked, "elapsedMs=${lockFinElapsedMs.get()}")
                        checkEq("[CONCURRENCY-003 R3] ANR guard fired before stateLock released", true, lockFiredWhileHeld.get())
                        check("[CONCURRENCY-003 R3] stateLock-contended ANR guard elapsedMs < 350ms", lockFinElapsedMs.get() in 0L..349L, "elapsedMs=${lockFinElapsedMs.get()}")
                    } finally {
                        lockGate.countDown()
                        lockHdmiGate.countDown()
                    }
                    check("[CONCURRENCY-003 R3] stateLock holder exited cleanly", lockHolderDone.await(3, TimeUnit.SECONDS))
                    check("[CONCURRENCY-003 R3] HDMI worker exited after stateLock release", lockHdmiDone.await(3, TimeUnit.SECONDS))
                    Thread.sleep(60L)
                    checkEq("[CONCURRENCY-003 R3] stateLock-contended PendingResult finished strictly once", 1, lockFinCount.get())
                } finally {
                    sched.shutdownNow()
                }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testLegal002ExactAlarmManifestReceiverAndSettingsFlow() {
        // 1. AndroidManifest.xml registers ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED on SleepTimerReceiver (exported="false")
        val manifestFile = listOf(File("AndroidManifest.xml"), File("launcher/AndroidManifest.xml"), File("../AndroidManifest.xml")).firstOrNull { it.isFile }
        check("[LEGAL-002] AndroidManifest.xml located", manifestFile != null)
        if (manifestFile != null) {
            val xml = manifestFile.readText(Charsets.UTF_8)
            val receiverBlock = xml.substringAfter("SleepTimerReceiver", "").substringBefore("</receiver>", "")
            check("[LEGAL-002] SleepTimerReceiver keeps android:exported=\"false\"", receiverBlock.contains("android:exported=\"false\""), receiverBlock)
            check("[LEGAL-002] SleepTimerReceiver registers SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
                receiverBlock.contains("android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"), receiverBlock)
            check("[LEGAL-002] AndroidManifest keeps SCHEDULE_EXACT_ALARM and forbids USE_EXACT_ALARM",
                xml.contains("android.permission.SCHEDULE_EXACT_ALARM") && !xml.contains("android.permission.USE_EXACT_ALARM"))
        }

        // 2. SleepTimerController exact-alarm intent action, disclosure text, and permission-granted re-arm flow
        val actionM = findMethod(SleepTimerController::class.java, "buildExactAlarmSettingsAction", 1)
        val discloseM = SleepTimerController::class.java.declaredMethods.firstOrNull {
            it.name == "exactAlarmDisclosure" && it.parameterCount == 1 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }
        val handlePermM = findMethod(SleepTimerController::class.java, "handleExactAlarmPermissionChanged", 6)
        check("[LEGAL-002] SleepTimerController exposes buildExactAlarmSettingsAction/exactAlarmDisclosure/handleExactAlarmPermissionChanged",
            actionM != null && discloseM != null && handlePermM != null)
        if (actionM != null) {
            checkEq("[LEGAL-002] settings intent action + package URI",
                "android.settings.REQUEST_SCHEDULE_EXACT_ALARM" to "package:com.will.ambienthome",
                actionM.invoke(SleepTimerController, "com.will.ambienthome"))
        }
        if (discloseM != null) {
            checkEq("[LEGAL-002] exact alarms granted -> empty disclosure", "", discloseM.invoke(SleepTimerController, true))
            val deniedMsg = discloseM.invoke(SleepTimerController, false) as? String ?: ""
            check("[LEGAL-002] exact alarms denied -> non-empty approximate timing disclosure", deniedMsg.isNotBlank() && deniedMsg.length >= 20, deniedMsg)
        }
        if (handlePermM != null) {
            var resched: Pair<Long, Long>? = null
            var overdueGen = -1L
            var expiredCount = 0
            val okRearm = handlePermM.invoke(SleepTimerController, true, 500_000L to 4L, 100_000L, { dl: Long, g: Long -> resched = dl to g }, { g: Long -> overdueGen = g }, { expiredCount++ })
            checkEq("[LEGAL-002] permission granted re-arms active future timer", true, okRearm)
            checkEq("[LEGAL-002] re-armed exact deadline & gen", 500_000L to 4L, resched)

            resched = null
            val deniedRearm = handlePermM.invoke(SleepTimerController, false, 500_000L to 4L, 100_000L, { dl: Long, g: Long -> resched = dl to g }, { g: Long -> overdueGen = g }, { expiredCount++ })
            checkEq("[LEGAL-002][BUG-014] permission revoked re-arms future timer via inexact fallback", true, deniedRearm)
            checkEq("[LEGAL-002][BUG-014] revoked preserves exact deadline & gen for inexact reschedule", 500_000L to 4L, resched)

            val noTimer = handlePermM.invoke(SleepTimerController, true, null, 100_000L, { dl: Long, g: Long -> resched = dl to g }, { g: Long -> overdueGen = g }, { expiredCount++ })
            checkEq("[LEGAL-002] no active timer returns false", false, noTimer)

            handlePermM.invoke(SleepTimerController, true, 100_000L to 5L, 120_000L, { dl: Long, g: Long -> resched = dl to g }, { g: Long -> overdueGen = g }, { expiredCount++ })
            checkEq("[LEGAL-002] overdue-within-grace invokes onOverdue(5)", 5L, overdueGen)

            handlePermM.invoke(SleepTimerController, true, 100_000L to 6L, 500_000L, { dl: Long, g: Long -> resched = dl to g }, { g: Long -> overdueGen = g }, { expiredCount++ })
            checkEq("[LEGAL-002] expired past grace invokes onExpired", 1, expiredCount)
        }

        // 3. AppLifecyclePolicy formatSleepLabel(SleepTimerState, exactAlarmsGranted) discloses approximate timing when denied
        val policyCls = Class.forName("com.will.ambienthome.AppLifecyclePolicyKt")
        val fmt2 = policyCls.declaredMethods.firstOrNull {
            it.name == "formatSleepLabel" && it.parameterCount == 2 && it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }
        check("[LEGAL-002] AppLifecyclePolicyKt exposes 2-arg formatSleepLabel(state, exactAlarmsGranted)", fmt2 != null)
        if (fmt2 != null) {
            val active15 = SleepTimerState(active = true, remainingSec = 900, warningActive = false)
            checkEq("[LEGAL-002] exact granted label unchanged", "осталось 15м", fmt2.invoke(null, active15, true))
            val approx = fmt2.invoke(null, active15, false) as? String ?: ""
            check("[LEGAL-002] exact denied label discloses approximate timing", approx.contains("~") && approx.contains("15м"), approx)
        }

        // 4. [LEGAL-002 R2] SleepTimerReceiver.onReceive uses goAsync() on ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        //    and onExactAlarmPermissionChanged keeps PendingResult alive until async reschedule/overdue handoff completes (with bounded ANR guard)!
        val perm2Arg = SleepTimerController::class.java.declaredMethods.firstOrNull {
            it.name == "onExactAlarmPermissionChanged" && it.parameterCount == 2 &&
                it.parameterTypes[1] == BroadcastReceiver.PendingResult::class.java
        }
        val permFinisherM = findMethod(SleepTimerController::class.java, "onExactAlarmPermissionChangedWithFinisher", 2)
        check("[LEGAL-002] SleepTimerController exposes onExactAlarmPermissionChanged(Context, PendingResult) & WithFinisher",
            perm2Arg != null && permFinisherM != null)

        val recvBytes = SleepTimerReceiver::class.java.getResourceAsStream("SleepTimerReceiver.class")?.use { it.readBytes() }
        val recvConstPool = recvBytes?.toString(Charsets.ISO_8859_1).orEmpty()
        check("[LEGAL-002] SleepTimerReceiver bytecode passes PendingResult to 2-arg onExactAlarmPermissionChanged",
            recvConstPool.contains("goAsync") &&
                recvConstPool.contains("onExactAlarmPermissionChanged") &&
                recvConstPool.contains("(Landroid/content/Context;Landroid/content/BroadcastReceiver\$PendingResult;)V"))

        if (permFinisherM != null) {
            val tmpRoot = Files.createTempDirectory("cc7_legal002_").toFile()
            try {
                val sp = R1MemPrefs()
                val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, sp)
                withCleanSleepController(ctx) {
                    var nowMs = 100_000L
                    SleepTimerController.elapsedClockMs = { nowMs }
                    setField(SleepTimerController, "prefsHook", { _: Context -> sp })
                    setField(SleepTimerController, "bootIdHook", { "boot-legal002" })
                    setField(SleepTimerController, "postHook", { r: Runnable -> r.run(); true })
                    setField(SleepTimerController, "postDelayedHook", { _: Runnable, _: Long -> true })
                    setField(SleepTimerController, "removeCallbackHook", { _: Runnable -> Unit })
                    setField(SleepTimerController, "broadcastAnrGuardMs", 5_000L)

                    // 4a. Async future timer reschedule: PendingResult MUST stay alive until alarmSchedulerHook finishes, then finish strictly once!
                    SleepTimerController.persistDeadline(sp, 500_000L, "boot-legal002", 11L)
                    val events = CopyOnWriteArrayList<String>()
                    val schedEntered = CountDownLatch(1)
                    val schedGate = CountDownLatch(1)
                    val finLatch = CountDownLatch(1)
                    val finCount = AtomicInteger(0)
                    setField(SleepTimerController, "ioDispatcher", { task: () -> Unit ->
                        Thread({ task() }, "test-legal002-io").apply { isDaemon = true; start() }
                        Unit
                    })
                    val schedGenRef = AtomicReference<Long?>(null)
                    setField(SleepTimerController, "alarmSchedulerHook", { _: Context, dl: Long, g: Long ->
                        schedGenRef.set(g)
                        events.add("sched:$dl")
                        schedEntered.countDown()
                        check("[LEGAL-002] schedGate released", schedGate.await(3, TimeUnit.SECONDS))
                        Unit
                    })
                    permFinisherM.invoke(SleepTimerController, ctx, {
                        events.add("pending_finish")
                        finCount.incrementAndGet()
                        finLatch.countDown()
                        Unit
                    })
                    check("[LEGAL-002] async exact-alarm reschedule entered off-main", schedEntered.await(3, TimeUnit.SECONDS))
                    checkEq("[LEGAL-002] PendingResult stays alive while exact-alarm reschedule is in-flight", 0, finCount.get())
                    schedGate.countDown()
                    check("[LEGAL-002] PendingResult finished after exact-alarm reschedule", finLatch.await(3, TimeUnit.SECONDS))
                    checkEq("[LEGAL-002] PendingResult finished strictly once", 1, finCount.get())
                    check("[LEGAL-002] rescheduled generation monotonic >= 11", (schedGenRef.get() ?: -1L) >= 11L, "gen=${schedGenRef.get()}")
                    checkEq("[LEGAL-002] strict causal order alarm_reschedule < pending_finish",
                        listOf("sched:500000", "pending_finish"), events.toList())

                    // 4b. Exception during async reschedule MUST still finish PendingResult strictly once (0 leak!)
                    SleepTimerController.cancel(ctx)
                    val errFinLatch = CountDownLatch(1)
                    val errFinCount = AtomicInteger(0)
                    setField(SleepTimerController, "bootIdHook", { throw RuntimeException("proc boom") })
                    setField(SleepTimerController, "alarmSchedulerHook", { _: Context, _: Long, _: Long -> throw SecurityException("binder boom") })
                    permFinisherM.invoke(SleepTimerController, ctx, {
                        errFinCount.incrementAndGet()
                        errFinLatch.countDown()
                        Unit
                    })
                    check("[LEGAL-002] exception path finishes PendingResult", errFinLatch.await(3, TimeUnit.SECONDS))
                    checkEq("[LEGAL-002] exception path finishes strictly once", 1, errFinCount.get())

                    // 4c. Overdue-within-grace deadline hands PendingResult cleanly to triggerSleepOnceLocked until HDMI sleep completes!
                    setField(SleepTimerController, "bootIdHook", { "boot-legal002" })
                    setField(SleepTimerController, "alarmSchedulerHook", null)
                    setField(SleepTimerController, "audioVolGetter", null)
                    setField(SleepTimerController, "audioVolSetter", null)
                    setField(SleepTimerController, "audioFocusAbandoner", null)
                    SleepTimerController.cancel(ctx)
                    nowMs = 220_000L
                    SleepTimerController.persistDeadline(sp, 160_000L, "boot-legal002", 12L)
                    val hdmiEntered = CountDownLatch(1)
                    val hdmiGate = CountDownLatch(1)
                    val overdueFinLatch = CountDownLatch(1)
                    val overdueFinCount = AtomicInteger(0)
                    SleepTimerController.hdmiSleepDispatcher = { _ ->
                        hdmiEntered.countDown()
                        hdmiGate.await(3, TimeUnit.SECONDS) to ""
                    }
                    permFinisherM.invoke(SleepTimerController, ctx, {
                        overdueFinCount.incrementAndGet()
                        overdueFinLatch.countDown()
                        Unit
                    })
                    check("[LEGAL-002] overdue permission broadcast handed off to HDMI sleep worker", hdmiEntered.await(3, TimeUnit.SECONDS))
                    checkEq("[LEGAL-002] PendingResult stays alive through overdue sleep handoff", 0, overdueFinCount.get())
                    hdmiGate.countDown()
                    check("[LEGAL-002] overdue handoff finished PendingResult after HDMI sleep", overdueFinLatch.await(3, TimeUnit.SECONDS))
                    checkEq("[LEGAL-002] overdue handoff finished strictly once", 1, overdueFinCount.get())

                    // 4d. Bounded ANR guard fires if async permission IO stalls, and late completion never double-finishes!
                    SleepTimerController.cancel(ctx)
                    setField(SleepTimerController, "broadcastAnrGuardMs", 90L)
                    val stallGate = CountDownLatch(1)
                    val ioDoneLatch = CountDownLatch(1)
                    val anrFinLatch = CountDownLatch(1)
                    val anrFinCount = AtomicInteger(0)
                    setField(SleepTimerController, "ioDispatcher", { task: () -> Unit ->
                        Thread({
                            try {
                                check("[LEGAL-002] stallGate released cleanly", stallGate.await(3, TimeUnit.SECONDS))
                                task()
                            } finally {
                                ioDoneLatch.countDown()
                            }
                        }, "test-legal002-stall").apply { isDaemon = true; start() }
                        Unit
                    })
                    permFinisherM.invoke(SleepTimerController, ctx, {
                        anrFinCount.incrementAndGet()
                        anrFinLatch.countDown()
                        Unit
                    })
                    check("[LEGAL-002] ANR guard fired while exact-alarm IO stalled", anrFinLatch.await(2, TimeUnit.SECONDS))
                    stallGate.countDown()
                    check("[LEGAL-002] stalled IO worker exited cleanly", ioDoneLatch.await(3, TimeUnit.SECONDS))
                    checkEq("[LEGAL-002] ANR guard + late IO completion finishes PendingResult strictly once", 1, anrFinCount.get())

                    // 4e. [LEGAL-002 R3] Real production sleepIo (ioDispatcher == null) stalled in bootIdHook (500ms):
                    //     ANR guard MUST fire on dedicated anrGuardIo while sleepIo is stalled (<350ms) and complete strictly once!
                    SleepTimerController.cancel(ctx)
                    setField(SleepTimerController, "broadcastAnrGuardMs", 120L)
                    setField(SleepTimerController, "ioDispatcher", null) // REAL production sleepIo!
                    nowMs = 300_000L
                    SleepTimerController.persistDeadline(sp, 700_000L, "boot-legal002-real", 14L)
                    val realBootEntered = CountDownLatch(1)
                    val realBootGate = CountDownLatch(1)
                    val realBootDone = CountDownLatch(1)
                    val realBootSchedDone = CountDownLatch(1)
                    val realBootStallDone = AtomicBoolean(false)
                    val realBootThreadRef = AtomicReference<Thread?>(null)
                    val realBootFinLatch = CountDownLatch(1)
                    val realBootFinCount = AtomicInteger(0)
                    val realBootFiredWhileStalled = AtomicBoolean(false)
                    val realBootFinElapsedMs = AtomicLong(-1L)
                    val realBootFinThreadRef = AtomicReference<String>("")
                    setField(SleepTimerController, "bootIdHook", {
                        realBootThreadRef.set(Thread.currentThread())
                        realBootEntered.countDown()
                        val woke = realBootGate.await(550, TimeUnit.MILLISECONDS)
                        realBootStallDone.set(true)
                        realBootDone.countDown()
                        if (woke) "boot-legal002-real" else "boot-legal002-real"
                    })
                    setField(SleepTimerController, "prefsHook", { _: Context -> sp })
                    setField(SleepTimerController, "alarmSchedulerHook", { _: Context, _: Long, _: Long ->
                        realBootSchedDone.countDown()
                        Unit
                    })
                    val realBootStartNs = System.nanoTime()
                    try {
                        permFinisherM.invoke(SleepTimerController, ctx, {
                            realBootFinElapsedMs.compareAndSet(-1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - realBootStartNs))
                            realBootFiredWhileStalled.compareAndSet(false, !realBootStallDone.get())
                            realBootFinThreadRef.compareAndSet("", Thread.currentThread().name)
                            realBootFinCount.incrementAndGet()
                            realBootFinLatch.countDown()
                            Unit
                        })
                        check("[LEGAL-002 R3] real sleepIo entered stalled bootIdHook", realBootEntered.await(2, TimeUnit.SECONDS))
                        val bt = realBootThreadRef.get()
                        check("[LEGAL-002 R3] bootIdHook ran on daemon ambient-sleep-io",
                            bt != null && bt.isDaemon && bt.name == "ambient-sleep-io", "thread=${bt?.name}")
                        val fired = realBootFinLatch.await(350, TimeUnit.MILLISECONDS)
                        check("[LEGAL-002 R3] ANR guard fired within 350ms while real sleepIo bootIdHook stalled", fired, "elapsedMs=${realBootFinElapsedMs.get()}")
                        checkEq("[LEGAL-002 R3] ANR guard fired while bootIdHook still stalled", true, realBootFiredWhileStalled.get())
                        check("[LEGAL-002 R3] bootIdHook-stalled ANR guard elapsedMs < 350ms", realBootFinElapsedMs.get() in 0L..349L, "elapsedMs=${realBootFinElapsedMs.get()}")
                        checkEq("[LEGAL-002 R3] bootIdHook-stalled ANR guard ran on ambient-sleep-anr-guard", "ambient-sleep-anr-guard", realBootFinThreadRef.get())
                    } finally {
                        realBootGate.countDown()
                    }
                    check("[LEGAL-002 R3] stalled bootIdHook exited cleanly", realBootDone.await(3, TimeUnit.SECONDS))
                    check("[LEGAL-002 R3] post-stall reschedule completed", realBootSchedDone.await(3, TimeUnit.SECONDS))
                    Thread.sleep(60L)
                    checkEq("[LEGAL-002 R3] bootIdHook-stalled ANR guard + late IO finished strictly once", 1, realBootFinCount.get())

                    // 4f. [LEGAL-002 R3] Real production sleepIo stalled in alarmSchedulerHook (holding stateLock!) for 500ms:
                    //     ANR guard MUST STILL fire on dedicated anrGuardIo (<350ms) and complete strictly once!
                    SleepTimerController.cancel(ctx)
                    setField(SleepTimerController, "broadcastAnrGuardMs", 120L)
                    setField(SleepTimerController, "ioDispatcher", null) // REAL production sleepIo!
                    nowMs = 400_000L
                    SleepTimerController.persistDeadline(sp, 800_000L, "boot-legal002-sched", 15L)
                    val realSchedEntered = CountDownLatch(1)
                    val realSchedGate = CountDownLatch(1)
                    val realSchedDone = CountDownLatch(1)
                    val realSchedStallDone = AtomicBoolean(false)
                    val realSchedFinLatch = CountDownLatch(1)
                    val realSchedFinCount = AtomicInteger(0)
                    val realSchedFiredWhileStalled = AtomicBoolean(false)
                    val realSchedFinElapsedMs = AtomicLong(-1L)
                    val realSchedFinThreadRef = AtomicReference<String>("")
                    setField(SleepTimerController, "bootIdHook", { "boot-legal002-sched" })
                    setField(SleepTimerController, "prefsHook", { _: Context -> sp })
                    setField(SleepTimerController, "alarmSchedulerHook", { _: Context, _: Long, _: Long ->
                        realSchedEntered.countDown()
                        val woke = realSchedGate.await(550, TimeUnit.MILLISECONDS)
                        realSchedStallDone.set(true)
                        realSchedDone.countDown()
                        if (woke) Unit
                    })
                    val realSchedStartNs = System.nanoTime()
                    try {
                        permFinisherM.invoke(SleepTimerController, ctx, {
                            realSchedFinElapsedMs.compareAndSet(-1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - realSchedStartNs))
                            realSchedFiredWhileStalled.compareAndSet(false, !realSchedStallDone.get())
                            realSchedFinThreadRef.compareAndSet("", Thread.currentThread().name)
                            realSchedFinCount.incrementAndGet()
                            realSchedFinLatch.countDown()
                            Unit
                        })
                        check("[LEGAL-002 R3] real sleepIo entered stalled alarmSchedulerHook", realSchedEntered.await(2, TimeUnit.SECONDS))
                        val fired = realSchedFinLatch.await(350, TimeUnit.MILLISECONDS)
                        check("[LEGAL-002 R3] ANR guard fired within 350ms while alarmSchedulerHook held stateLock on sleepIo", fired, "elapsedMs=${realSchedFinElapsedMs.get()}")
                        checkEq("[LEGAL-002 R3] ANR guard fired while alarmSchedulerHook still stalled", true, realSchedFiredWhileStalled.get())
                        check("[LEGAL-002 R3] alarmSchedulerHook-stalled ANR guard elapsedMs < 350ms", realSchedFinElapsedMs.get() in 0L..349L, "elapsedMs=${realSchedFinElapsedMs.get()}")
                        checkEq("[LEGAL-002 R3] alarmSchedulerHook-stalled ANR guard ran on ambient-sleep-anr-guard", "ambient-sleep-anr-guard", realSchedFinThreadRef.get())
                    } finally {
                        realSchedGate.countDown()
                    }
                    check("[LEGAL-002 R3] stalled alarmSchedulerHook exited cleanly", realSchedDone.await(3, TimeUnit.SECONDS))
                    Thread.sleep(60L)
                    checkEq("[LEGAL-002 R3] alarmSchedulerHook-stalled ANR guard + late IO finished strictly once", 1, realSchedFinCount.get())
                }
            } finally {
                tmpRoot.deleteRecursively()
            }
        }
    }

    private fun testConcurrency020OffMainServiceAndSleepIo() {
        val tmpRoot = Files.createTempDirectory("cc7_conc020_").toFile()
        try {
            val mainThread = Thread.currentThread()
            // Part A: LanWebRemoteService offloads ServerSocket.bind() & stop() off the Main thread onto daemon ambient-web-io
            val svc = unsafeAlloc(LanWebRemoteService::class.java)
            val hasSvcHooks = setField(svc, "foregroundStarter", { _: Int, _: Int -> true }) &&
                setField(svc, "mainPoster", { r: Runnable -> r.run(); true }) &&
                setField(svc, "mainCallbacksCleaner", { Unit })
            check("[CONCURRENCY-020] LanWebRemoteService exposes off-main lifecycle seams", hasSvcHooks)
            if (hasSvcHooks) {
                val store = LauncherStore(R1MemPrefs(), legacySp = null)
                store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = 0, pin = "654321")) }
                val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, R1MemPrefs())
                val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
                setField(svc, "store", store)
                setField(svc, "backend", backend)

                val bindThreadRef = AtomicReference<Thread?>(null)
                val boundLatch = CountDownLatch(1)
                val createdSrvRef = AtomicReference<LanWebRemoteServer?>(null)
                setField(svc, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                    bindThreadRef.set(Thread.currentThread())
                    LanWebRemoteServer(port, router, onFatalStop = onFatal).also {
                        createdSrvRef.set(it)
                        boundLatch.countDown()
                    }
                })
                try {
                    svc.onStartCommand(null, 0, 1)
                    check("[CONCURRENCY-020] ServerSocket factory ran asynchronously", boundLatch.await(3, TimeUnit.SECONDS))
                    val bt = bindThreadRef.get()
                    check("[CONCURRENCY-020] ServerSocket.bind ran off Main thread on daemon ambient-web-io",
                        bt != null && bt !== mainThread && bt.isDaemon && bt.name == "ambient-web-io",
                        "thread=${bt?.name} daemon=${bt?.isDaemon}")
                    // Wait briefly for start() to finish and publish server reference
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (getField(svc, "server") == null && System.nanoTime() < deadline) Thread.sleep(10L)
                    check("[CONCURRENCY-020] server published after off-main bind", getField(svc, "server") != null)
                } finally {
                    try { svc.onDestroy() } catch (_: Throwable) {}
                    val stopDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (createdSrvRef.get()?.isRunning() == true && System.nanoTime() < stopDeadline) Thread.sleep(10L)
                    checkEq("[CONCURRENCY-020] server stopped cleanly on destroy", false, createdSrvRef.get()?.isRunning() ?: false)
                    createdSrvRef.get()?.stop()
                    LanWebRemoteService.Companion::class.java.declaredMethods
                        .firstOrNull { it.name.startsWith("reportServerStatus") && it.parameterCount == 3 }
                        ?.apply { isAccessible = true }?.invoke(LanWebRemoteService.Companion, false, 0, "")
                }

                // Part A2 (Probe 1C): Rapid double onStartCommand() on SAME concrete port while postToMain #1 is queued -> ZERO EADDRINUSE!
                val fixedPort = ServerSocket(0).use { it.reuseAddress = true; it.localPort }
                val svcRapid = unsafeAlloc(LanWebRemoteService::class.java)
                val storeRapid = LauncherStore(R1MemPrefs(), legacySp = null)
                storeRapid.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = fixedPort, pin = "654321")) }
                val bkRapid = LanWebRemoteBackend(ctx, storeRapid, unsafeAlloc(Handler::class.java), { true })
                val qRapid = CopyOnWriteArrayList<Runnable>()
                val post1Rapid = CountDownLatch(1)
                val createdRapid = CopyOnWriteArrayList<LanWebRemoteServer>()
                val stopsRapid = CopyOnWriteArrayList<Int>()
                setField(svcRapid, "store", storeRapid)
                setField(svcRapid, "backend", bkRapid)
                setField(svcRapid, "foregroundStarter", { _: Int, _: Int -> true })
                setField(svcRapid, "mainPoster", { r: Runnable -> qRapid.add(r); post1Rapid.countDown(); true })
                setField(svcRapid, "mainCallbacksCleaner", { Unit })
                setField(svcRapid, "selfStopper", { sid: Int -> stopsRapid.add(sid); Unit })
                setField(svcRapid, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                    LanWebRemoteServer(port, router, onFatalStop = onFatal).also { createdRapid.add(it) }
                })
                try {
                    svcRapid.onStartCommand(null, 0, 1)
                    check("[CONCURRENCY-020][Probe 1C] start #1 bound & queued postToMain", post1Rapid.await(3, TimeUnit.SECONDS))
                    svcRapid.onStartCommand(null, 0, 2)
                    val drainLatch = CountDownLatch(1)
                    (getField(svcRapid, "serverIo") as? ExecutorService)?.execute { drainLatch.countDown() }
                    check("[CONCURRENCY-020][Probe 1C] ambient-web-io drained cleanly", drainLatch.await(3, TimeUnit.SECONDS))
                    while (qRapid.isNotEmpty()) qRapid.removeAt(0).run()
                    checkEq("[CONCURRENCY-020][Probe 1C] zero spurious stopSelfWithForeground on rapid double start", 0, stopsRapid.size)
                    checkEq("[CONCURRENCY-020][Probe 1C] zero lastStartError (no EADDRINUSE)", "", LanWebRemoteService.lastStartError)
                    checkEq("[CONCURRENCY-020][Probe 1C] service stays alive on :$fixedPort", true, LanWebRemoteService.isServerRunning)
                    checkEq("[CONCURRENCY-020][Probe 1C] strictly 1 active server", 1, createdRapid.count { it.isRunning() })
                } finally {
                    try { svcRapid.onDestroy() } catch (_: Throwable) {}
                    createdRapid.forEach { it.stop() }
                    (getField(svcRapid, "serverIo") as? ExecutorService)?.shutdownNow()
                    LanWebRemoteService.Companion::class.java.declaredMethods
                        .firstOrNull { it.name.startsWith("reportServerStatus") && it.parameterCount == 3 }
                        ?.apply { isAccessible = true }?.invoke(LanWebRemoteService.Companion, false, 0, "")
                }
            }

            // Part B: SleepTimerController offloads boot_id/prefs rehydration & KEY 3 FIFO write off the Main thread
            val sp = R1MemPrefs()
            val sleepCtx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, sp)
            withCleanSleepController(sleepCtx) {
                val bootThreadRef = AtomicReference<Thread?>(null)
                val bootLatch = CountDownLatch(1)
                val hasBootHook = setField(SleepTimerController, "bootIdHook", {
                    bootThreadRef.set(Thread.currentThread())
                    bootLatch.countDown()
                    "boot-020"
                })
                check("[CONCURRENCY-020] SleepTimerController exposes bootIdHook", hasBootHook)
                if (hasBootHook) {
                    SleepTimerController.restoreIfNeeded(sleepCtx)
                    check("[CONCURRENCY-020] restoreIfNeeded read boot_id asynchronously", bootLatch.await(3, TimeUnit.SECONDS))
                    val st = bootThreadRef.get()
                    check("[CONCURRENCY-020] restoreIfNeeded boot_id ran off Main thread on daemon ambient-sleep-io",
                        st != null && st !== mainThread && st.isDaemon && st.name == "ambient-sleep-io",
                        "thread=${st?.name} daemon=${st?.isDaemon}")
                }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testConcurrency021ServiceOnDestroyOrderingAndNoServiceLeak() {
        val tmpRoot = Files.createTempDirectory("cc7_conc021_").toFile()
        try {
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, R1MemPrefs())
            val store = LauncherStore(R1MemPrefs(), legacySp = null)
            store.updateFeatures { f -> f.copy(webRemote = f.webRemote.copy(enabled = true, port = 0, pin = "654321")) }

            // 1. onDestroy() MUST stop server strictly BEFORE backend.shutdown() AND clear mainHandler callbacks!
            val svc = unsafeAlloc(LanWebRemoteService::class.java)
            val backend = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
            val srv = LanWebRemoteServer(0, LanWebRemoteRouter(backend))
            checkEq("[CONCURRENCY-021] test server started", true, srv.start())

            val serverWasRunningDuringBackendShutdown = AtomicReference<Boolean?>(null)
            val mainCleared = AtomicInteger(0)
            val shutdownLatch = CountDownLatch(1)
            setField(backend, "removeMainCallbacks", { _: Runnable ->
                serverWasRunningDuringBackendShutdown.compareAndSet(null, srv.isRunning())
                shutdownLatch.countDown()
                Unit
            })
            setField(svc, "store", store)
            setField(svc, "backend", backend)
            setField(svc, "server", srv)
            setField(svc, "mainCallbacksCleaner", { mainCleared.incrementAndGet(); Unit })
            setField(svc, "serverIoRunner", { task: () -> Unit -> task() })

            try {
                try { svc.onDestroy() } catch (_: Throwable) {}
                check("[CONCURRENCY-021] backend.shutdown() executed during onDestroy", shutdownLatch.await(2, TimeUnit.SECONDS))
                checkEq("[CONCURRENCY-021] server.stop() ran STRICTLY BEFORE backend.shutdown()", false, serverWasRunningDuringBackendShutdown.get())
                check("[CONCURRENCY-021] mainHandler.removeCallbacksAndMessages(null) invoked on destroy", mainCleared.get() >= 1, "count=${mainCleared.get()}")
            } finally {
                srv.stop()
                LanWebRemoteService.Companion::class.java.declaredMethods
                    .firstOrNull { it.name.startsWith("reportServerStatus") && it.parameterCount == 3 }
                    ?.apply { isAccessible = true }?.invoke(LanWebRemoteService.Companion, false, 0, "")
            }

            // 2. LanWebRemoteService.createBackend captures applicationContext ONLY (ZERO Service `this` capture in lambdas!)
            val createM = findMethod(LanWebRemoteService.Companion::class.java, "createBackend", 3)
            check("[CONCURRENCY-021] LanWebRemoteService.Companion exposes createBackend(3) capturing applicationContext only", createM != null)
            if (createM != null) {
                val created = createM.invoke(LanWebRemoteService.Companion, ctx, store, unsafeAlloc(Handler::class.java)) as LanWebRemoteBackend
                for (lambdaFieldName in listOf("onWebRemoteConfigChanged", "balEligibleCheck")) {
                    val fnObj = getField(created, lambdaFieldName)
                    check("[CONCURRENCY-021] backend.$lambdaFieldName non-null", fnObj != null)
                    val leaksService = fnObj?.javaClass?.declaredFields?.any { LanWebRemoteService::class.java.isAssignableFrom(it.type) } ?: true
                    checkEq("[CONCURRENCY-021] backend.$lambdaFieldName does NOT capture LanWebRemoteService this", false, leaksService)
                }
            }

            // 3. [CONCURRENCY-021 R2] Probes 1A & 1B: destroy during in-flight start BEFORE postToMain -> 0 ServerSocket leak, 0 post-destroy serverIo leak!
            val svcRace = unsafeAlloc(LanWebRemoteService::class.java)
            val hasRaceSeams = setField(svcRace, "foregroundStarter", { _: Int, _: Int -> true }) &&
                setField(svcRace, "mainCallbacksCleaner", { Unit }) &&
                setField(svcRace, "selfStopper", { _: Int -> Unit })
            if (hasRaceSeams) {
                val bkRace = LanWebRemoteBackend(ctx, store, unsafeAlloc(Handler::class.java), { true })
                val latePosts = CopyOnWriteArrayList<Runnable>()
                val queuedLatch = CountDownLatch(1)
                val boundRef = AtomicReference<LanWebRemoteServer?>(null)
                val bkShutLatch = CountDownLatch(1)
                val runningAtBkShut = AtomicReference<Boolean?>(null)
                setField(bkRace, "removeMainCallbacks", { _: Runnable ->
                    runningAtBkShut.compareAndSet(null, boundRef.get()?.isRunning() ?: false)
                    bkShutLatch.countDown()
                    Unit
                })
                setField(svcRace, "store", store)
                setField(svcRace, "backend", bkRace)
                setField(svcRace, "mainPoster", { r: Runnable -> latePosts.add(r); queuedLatch.countDown(); true })
                setField(svcRace, "serverFactory", { port: Int, router: LanWebRemoteRouter, onFatal: (String) -> Unit ->
                    LanWebRemoteServer(port, router, onFatalStop = onFatal).also { boundRef.set(it) }
                })
                try {
                    svcRace.onStartCommand(null, 0, 1)
                    check("[CONCURRENCY-021][Probe 1A/1B] off-main start bound & queued postToMain", queuedLatch.await(3, TimeUnit.SECONDS))
                    try { svcRace.onDestroy() } catch (_: Throwable) {}
                    check("[CONCURRENCY-021][Probe 1A/1B] teardown completed", bkShutLatch.await(3, TimeUnit.SECONDS))
                    val stopDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (boundRef.get()?.isRunning() == true && System.nanoTime() < stopDeadline) Thread.sleep(10L)
                    checkEq("[CONCURRENCY-021][Probe 1A] in-flight bound server stopped on destroy (0 ServerSocket leak)", false, boundRef.get()?.isRunning() ?: true)
                    checkEq("[CONCURRENCY-021][Probe 1A] in-flight server stopped STRICTLY BEFORE backend.shutdown()", false, runningAtBkShut.get())
                    // Probe 1B: delivering stale postToMain post-destroy MUST NOT re-allocate serverIo ExecutorService!
                    for (r in latePosts) r.run()
                    checkEq("[CONCURRENCY-021][Probe 1B] late postToMain after destroy leaves serverIo == null (0 ExecutorService leak)", null, getField(svcRace, "serverIo"))
                    checkEq("[CONCURRENCY-021][Probe 1B] server remains null post-destroy", null, getField(svcRace, "server"))
                } finally {
                    boundRef.get()?.stop()
                    (getField(svcRace, "serverIo") as? ExecutorService)?.shutdownNow()
                    LanWebRemoteService.Companion::class.java.declaredMethods
                        .firstOrNull { it.name.startsWith("reportServerStatus") && it.parameterCount == 3 }
                        ?.apply { isAccessible = true }?.invoke(LanWebRemoteService.Companion, false, 0, "")
                }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testProto007VolumeIdDaemonParityAndWhitespaceConsistency() {
        val tmpRoot = Files.createTempDirectory("cc7_proto007_").toFile()
        try {
            var writes = 0
            RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int { writes++; return length }
                override fun close(handle: Any) {}
            }) {
                // 1. Daemon-rejected bare 'null', empty/'null' suffixes after public:/uuid:, and non-public/non-UUID tokens MUST be rejected!
                val badVols = listOf(
                    "null", "NULL", "Null", "public:", "public:null", "PUBLIC:NULL", "Public:Null",
                    "uuid:", "uuid:null", "UUID:NULL", "public:8:1", "public:8,1,2", "disk1", "foo"
                )
                for (v in badVols) {
                    checkEq("[PROTO-007] isValidVolumeId rejects '$v'", false, RootBridgeClient.isValidVolumeId(v))
                    val res = RootBridgeClient.sendEjectToDir(tmpRoot, v)
                    checkEq("[PROTO-007] sendEjectToDir rejects '$v' -> invalid_volume", "invalid_volume", res.error)
                }
                checkEq("[PROTO-007] rejected volume IDs performed 0 FIFO writes", 0, writes)

                // 2. Valid daemon-accepted formats succeed consistently across predicate & sender
                val goodVols = listOf(
                    "public:8,1", "public:8_1", "public:ABCD-1234", "uuid:ABCD-1234",
                    "ABCD-1234", "0123456789ABCDEF", "12345678-1234-1234-1234-123456789abc"
                )
                for (v in goodVols) {
                    checkEq("[PROTO-007] isValidVolumeId accepts '$v'", true, RootBridgeClient.isValidVolumeId(v))
                    checkEq("[PROTO-007] sendEjectToDir accepts '$v'", true, RootBridgeClient.sendEjectToDir(tmpRoot, v).ok)
                }

                // 3. Consistent whitespace validation: leading/trailing spaces rejected uniformly in BOTH predicates AND senders!
                writes = 0
                for (paddedPkg in listOf(" org.smarttube.stable", "org.smarttube.stable ", " org.smarttube.stable ", "\torg.smarttube.stable")) {
                    checkEq("[PROTO-007] canForceStop rejects padded '$paddedPkg'", false, RootBridgeClient.canForceStop(paddedPkg))
                    checkEq("[PROTO-007] isAllowedForceStopPackage rejects padded '$paddedPkg'", false, RootBridgeClient.isAllowedForceStopPackage(paddedPkg))
                    val res = RootBridgeClient.sendForceStopToDir(tmpRoot, paddedPkg)
                    checkEq("[PROTO-007] sendForceStopToDir rejects padded '$paddedPkg' -> invalid_package", "invalid_package", res.error)
                }
                for (paddedVol in listOf(" public:8,1", "public:8,1 ", " public:8,1 ", "\tpublic:8,1")) {
                    checkEq("[PROTO-007] isValidVolumeId rejects padded '$paddedVol'", false, RootBridgeClient.isValidVolumeId(paddedVol))
                    val res = RootBridgeClient.sendEjectToDir(tmpRoot, paddedVol)
                    checkEq("[PROTO-007] sendEjectToDir rejects padded '$paddedVol' -> invalid_volume", "invalid_volume", res.error)
                }
                checkEq("[PROTO-007] padded whitespace inputs performed 0 FIFO writes", 0, writes)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testProto018RootBridgeFractionalAfrWireContract() {
        val tmpRoot = Files.createTempDirectory("cc7_proto018_").toFile()
        try {
            val sendFloatM = RootBridgeClient::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("sendAfrToDir") && it.parameterCount == 4 && it.parameterTypes[3] == Float::class.javaPrimitiveType
            }?.apply { isAccessible = true }
            val sendStrM = RootBridgeClient::class.java.declaredMethods.firstOrNull {
                it.name.startsWith("sendAfrToDir") && it.parameterCount == 4 && it.parameterTypes[3] == String::class.java
            }?.apply { isAccessible = true }
            check("[PROTO-018] RootBridgeClient exposes sendAfrToDir(File,Int,Int,Float) & (File,Int,Int,String)", sendFloatM != null && sendStrM != null)
            if (sendFloatM == null || sendStrM == null) return

            val written = CopyOnWriteArrayList<String>()
            RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    written.add(String(bytes, offset, length, Charsets.UTF_8)); return length
                }
                override fun close(handle: Any) {}
            }) {
                // 1. Exact fractional float rates (23.976, 29.97, 59.94, 60, 120, 0)
                checkEq("[PROTO-018] float 1920x1080@23.976 ok", true, (sendFloatM.invoke(RootBridgeClient, tmpRoot, 1920, 1080, 23.976f) as RootBridgeClient.BridgeResult).ok)
                checkEq("[PROTO-018] float 3840x2160@29.97 ok", true, (sendFloatM.invoke(RootBridgeClient, tmpRoot, 3840, 2160, 29.97f) as RootBridgeClient.BridgeResult).ok)
                checkEq("[PROTO-018] float 3840x2160@59.94 ok", true, (sendFloatM.invoke(RootBridgeClient, tmpRoot, 3840, 2160, 59.94f) as RootBridgeClient.BridgeResult).ok)
                checkEq("[PROTO-018] float 3840x2160@60.0 ok", true, (sendFloatM.invoke(RootBridgeClient, tmpRoot, 3840, 2160, 60.0f) as RootBridgeClient.BridgeResult).ok)
                checkEq("[PROTO-018] float 3840x2160@120.0 ok", true, (sendFloatM.invoke(RootBridgeClient, tmpRoot, 3840, 2160, 120.0f) as RootBridgeClient.BridgeResult).ok)
                checkEq("[PROTO-018] float 0f resets AFR 0", true, (sendFloatM.invoke(RootBridgeClient, tmpRoot, 3840, 2160, 0f) as RootBridgeClient.BridgeResult).ok)
                checkEq("[PROTO-018] exact float wire payloads match tv_remote_bridge.sh",
                    listOf("AFR 1920 1080 23.976\n", "AFR 3840 2160 29.97\n", "AFR 3840 2160 59.94\n", "AFR 3840 2160 60\n", "AFR 3840 2160 120\n", "AFR 0\n"),
                    written.toList())

                // 2. String overload preserves exact Display.Mode.refreshRate strings
                written.clear()
                checkEq("[PROTO-018] string 23.976 ok", true, (sendStrM.invoke(RootBridgeClient, tmpRoot, 3840, 2160, "23.976") as RootBridgeClient.BridgeResult).ok)
                checkEq("[PROTO-018] string 119.88 ok", true, (sendStrM.invoke(RootBridgeClient, tmpRoot, 3840, 2160, "119.88") as RootBridgeClient.BridgeResult).ok)
                checkEq("[PROTO-018] string 0 ok", true, (sendStrM.invoke(RootBridgeClient, tmpRoot, 3840, 2160, "0") as RootBridgeClient.BridgeResult).ok)
                checkEq("[PROTO-018] exact string wire payloads", listOf("AFR 3840 2160 23.976\n", "AFR 3840 2160 119.88\n", "AFR 0\n"), written.toList())

                // 3. Invalid floats, dimensions, and injection strings rejected with 0 writes
                written.clear()
                for (badF in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -1f, 22.99f, 120.01f, 240f)) {
                    val r = sendFloatM.invoke(RootBridgeClient, tmpRoot, 1920, 1080, badF) as RootBridgeClient.BridgeResult
                    checkEq("[PROTO-018] invalid float $badF -> invalid_afr_mode", "invalid_afr_mode", r.error)
                }
                checkEq("[PROTO-018] bad dims 320x240 rejected", "invalid_afr_mode", (sendFloatM.invoke(RootBridgeClient, tmpRoot, 320, 240, 23.976f) as RootBridgeClient.BridgeResult).error)
                for (badS in listOf("", "024", "22.99", "120.001", "23.1234567", "23.", ".5", "23.976;id", "23.976\n", " 24 ")) {
                    val r = sendStrM.invoke(RootBridgeClient, tmpRoot, 1920, 1080, badS) as RootBridgeClient.BridgeResult
                    checkEq("[PROTO-018] invalid string '$badS' -> invalid_afr_mode", "invalid_afr_mode", r.error)
                }
                checkEq("[PROTO-018] invalid AFR inputs triggered 0 FIFO writes", 0, written.size)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testQwFt03StructuredBridgeAvailabilityDiagnostics() {
        val tmpRoot = Files.createTempDirectory("cc7_qwft03_").toFile()
        try {
            // 1. Throwing precheck MUST fail closed to "bridge_io_error" (never uncaught throw!)
            val caughtErr = RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = throw SecurityException("stat denied")
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun close(handle: Any) {}
            }) {
                try {
                    RootBridgeClient.probeAvailabilityErrorInDir(tmpRoot)
                } catch (t: Throwable) {
                    "THREW:${t.javaClass.simpleName}"
                }
            }
            checkEq("[QW-FT-03] throwing precheck fails closed to bridge_io_error", "bridge_io_error", caughtErr)

            // 2. Structured probeAvailabilityInDir + describeAvailabilityError across all bridge_* error codes
            val probeAvailM = findMethod(RootBridgeClient::class.java, "probeAvailabilityInDir", 1)
            val descM = findMethod(RootBridgeClient::class.java, "describeAvailabilityError", 1)
            check("[QW-FT-03] RootBridgeClient exposes probeAvailabilityInDir & describeAvailabilityError", probeAvailM != null && descM != null)
            if (probeAvailM == null || descM == null) return

            fun readAvail(dir: File?): Triple<Boolean, String?, String> {
                val obj = probeAvailM.invoke(RootBridgeClient, dir)!!
                val a = getField(obj, "available") as Boolean
                val e = getField(obj, "errorCode") as String?
                val m = getField(obj, "message") as String
                return Triple(a, e, m)
            }

            val missing = readAvail(tmpRoot)
            checkEq("[QW-FT-03] missing FIFO -> available=false, bridge_fifo_missing", false to "bridge_fifo_missing", missing.first to missing.second)
            check("[QW-FT-03] missing FIFO has non-blank message", missing.third.isNotBlank())

            val reg = File(tmpRoot, "remote.fifo").apply { writeText("x") }
            val notFifo = readAvail(tmpRoot)
            checkEq("[QW-FT-03] regular file -> bridge_not_fifo", false to "bridge_not_fifo", notFifo.first to notFifo.second)
            reg.delete()

            val errMatrix = listOf(
                RootBridgeClient.FifoError.ENXIO to "bridge_not_running",
                RootBridgeClient.FifoError.EPIPE to "bridge_not_running",
                RootBridgeClient.FifoError.EAGAIN to "bridge_busy",
                RootBridgeClient.FifoError.EACCES to "bridge_permission_denied",
                RootBridgeClient.FifoError.ELOOP to "bridge_not_fifo",
                RootBridgeClient.FifoError.ENOENT to "bridge_fifo_missing"
            )
            for ((kind, expCode) in errMatrix) {
                RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                    override fun precheck(fifo: File): String? = null
                    override fun lstatIsFifo(path: String): Boolean = true
                    override fun openWriteNonBlockNoFollow(path: String): Any = throw RootBridgeClient.FifoErrnoException(kind, 1)
                    override fun fstatIsFifo(handle: Any): Boolean = true
                    override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                    override fun close(handle: Any) {}
                }) {
                    val r = readAvail(tmpRoot)
                    checkEq("[QW-FT-03] $kind -> $expCode", false to expCode, r.first to r.second)
                    check("[QW-FT-03] $expCode has descriptive message", r.third.isNotBlank())
                }
            }

            // Live FIFO -> available=true, errorCode=null
            RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun close(handle: Any) {}
            }) {
                val live = readAvail(tmpRoot)
                checkEq("[QW-FT-03] live FIFO -> available=true, errorCode=null", true to null, live.first to live.second)
                check("[QW-FT-03] live FIFO message non-blank", live.third.isNotBlank())
            }
            check("[QW-FT-03] describeAvailabilityError covers bridge_short_write & bridge_errno_5",
                (descM.invoke(RootBridgeClient, "bridge_short_write") as String).isNotBlank() &&
                    (descM.invoke(RootBridgeClient, "bridge_errno_5") as String).contains("5"))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testConcurrency022RootBridgePasteAckWireContract() {
        val tmpRoot = Files.createTempDirectory("cc7_conc022_").toFile()
        try {
            val pasteM = findMethod(RootBridgeClient::class.java, "sendPasteToDir", 2)
            check("[CONCURRENCY-022] RootBridgeClient exposes sendPasteToDir(File, String?)", pasteM != null)
            if (pasteM == null) return

            val written = CopyOnWriteArrayList<String>()
            RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    written.add(String(bytes, offset, length, Charsets.UTF_8)); return length
                }
                override fun close(handle: Any) {}
            }) {
                checkEq("[CONCURRENCY-022] sendPasteToDir(null) ok", true, (pasteM.invoke(RootBridgeClient, tmpRoot, null) as RootBridgeClient.BridgeResult).ok)
                checkEq("[CONCURRENCY-022] sendPasteToDir(8 hex) ok", true, (pasteM.invoke(RootBridgeClient, tmpRoot, "deadbeef") as RootBridgeClient.BridgeResult).ok)
                checkEq("[CONCURRENCY-022] sendPasteToDir(32 hex) ok", true, (pasteM.invoke(RootBridgeClient, tmpRoot, "0123456789abcdefABCDEF0123456789") as RootBridgeClient.BridgeResult).ok)
                checkEq("[CONCURRENCY-022] wire payloads match tv_remote_bridge.sh handle_paste",
                    listOf("PASTE\n", "PASTE ack=deadbeef\n", "PASTE ack=0123456789abcdefABCDEF0123456789\n"),
                    written.toList())

                written.clear()
                for (badNonce in listOf("", "1234", "1234567", "a".repeat(33), "deadbeeZ", "deadbeef;id", "deadbeef\n", " deadbeef")) {
                    val r = pasteM.invoke(RootBridgeClient, tmpRoot, badNonce) as RootBridgeClient.BridgeResult
                    checkEq("[CONCURRENCY-022] invalid nonce '$badNonce' -> invalid_ack_nonce", "invalid_ack_nonce", r.error)
                }
                checkEq("[CONCURRENCY-022] invalid nonces triggered 0 FIFO writes", 0, written.size)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // =========================================================================
    // CC7 Lane 4.2A Regression Tests (M7_APPS_MEDIA_AUDIO + M11_STATUS_AND_WOL)
    // =========================================================================

    private fun readDataSourceFile(name: String): String =
        listOf(File("src/com/will/ambienthome/data/$name"), File("launcher/src/com/will/ambienthome/data/$name"))
            .firstOrNull { it.isFile }?.readText(Charsets.UTF_8).orEmpty()

    private fun makeResolveInfo(pkg: String?, cls: String?, staticEnabled: Boolean): ResolveInfo {
        val ai = unsafeAlloc(ActivityInfo::class.java)
        ai.packageName = pkg
        ai.name = cls
        ai.enabled = staticEnabled
        val ri = unsafeAlloc(ResolveInfo::class.java)
        ri.activityInfo = ai
        return ri
    }

    private fun makePackageInfo(pkg: String, lastUpdateTime: Long): PackageInfo {
        val pi = unsafeAlloc(PackageInfo::class.java)
        pi.packageName = pkg
        pi.lastUpdateTime = lastUpdateTime
        return pi
    }

    private fun testBug065AppRepositoryDynamicAliasAndNullSafety() {
        val effM = findMethod(AppRepository::class.java, "isEffectiveComponentEnabled", 2)
        val collectM = findMethod(AppRepository::class.java, "collectFromResolveInfos", 9)
        check("[BUG-065] AppRepository exposes isEffectiveComponentEnabled & collectFromResolveInfos", effM != null && collectM != null)
        if (effM == null || collectM == null) return

        // 1. Dynamic activity-alias: manifest android:enabled=false + runtime COMPONENT_ENABLED_STATE_ENABLED -> true!
        checkEq("[BUG-065] runtime ENABLED overrides static false", true, effM.invoke(AppRepository, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, false))
        checkEq("[BUG-065] runtime DISABLED overrides static true", false, effM.invoke(AppRepository, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, true))
        checkEq("[BUG-065] runtime DISABLED_USER -> false", false, effM.invoke(AppRepository, PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, true))
        checkEq("[BUG-065] runtime DISABLED_UNTIL_USED -> false", false, effM.invoke(AppRepository, PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED, true))
        checkEq("[BUG-065] DEFAULT preserves static true", true, effM.invoke(AppRepository, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, true))
        checkEq("[BUG-065] DEFAULT preserves static false", false, effM.invoke(AppRepository, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, false))

        // 2. Null list return -> false without throwing
        val outNull = LinkedHashMap<String, AppEntry>()
        val nullOk = collectM.invoke(
            AppRepository, null, true, outNull, "com.will.ambienthome", false, null,
            { _: String, _: String, s: Boolean -> s },
            { _: ResolveInfo -> "lbl" },
            { _: String -> 0L }
        ) as Boolean
        checkEq("[BUG-065] null ResolveInfo list returns false safely", false, nullOk)
        checkEq("[BUG-065] null list adds 0 entries", 0, outNull.size)

        // 3. Mixed batch: dynamically-enabled alias, runtime-disabled app, null/blank ai.name, null element, throwing item, self pkg, valid sibling
        val aliasRi = makeResolveInfo("com.alias.tv", "com.alias.tv.DynamicAlias", staticEnabled = false)
        val disabledRi = makeResolveInfo("com.disabled.tv", "com.disabled.tv.Main", staticEnabled = true)
        val nullNameRi = makeResolveInfo("com.corrupt.nullname", null, staticEnabled = true)
        val blankNameRi = makeResolveInfo("com.corrupt.blankname", "   ", staticEnabled = true)
        val nullAiRi = unsafeAlloc(ResolveInfo::class.java).apply { activityInfo = null }
        val selfRi = makeResolveInfo("com.will.ambienthome", "com.will.ambienthome.MainActivity", staticEnabled = true)
        val goodRi = makeResolveInfo("com.healthy.tv", "com.healthy.tv.Main", staticEnabled = true)
        val throwingRi = makeResolveInfo("com.boom.tv", "com.boom.tv.Boom", staticEnabled = true)
        val mixed: List<ResolveInfo?> = listOf(null, nullAiRi, nullNameRi, blankNameRi, selfRi, disabledRi, throwingRi, aliasRi, goodRi)

        val out = LinkedHashMap<String, AppEntry>()
        val ok = collectM.invoke(
            AppRepository, mixed, true, out, "com.will.ambienthome", true,
            mapOf("com.alias.tv" to 111L, "com.healthy.tv" to 222L),
            { pkg: String, _: String, staticEn: Boolean ->
                when (pkg) {
                    "com.alias.tv" -> effM.invoke(AppRepository, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, staticEn) as Boolean
                    "com.disabled.tv" -> effM.invoke(AppRepository, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, staticEn) as Boolean
                    "com.boom.tv" -> throw IllegalStateException("corrupt component")
                    else -> staticEn
                }
            },
            { ri: ResolveInfo -> if (ri === aliasRi) "Dynamic Alias App" else "Healthy TV" },
            { _: String -> 999L }
        ) as Boolean
        checkEq("[BUG-065] mixed corrupt batch completes ok=true", true, ok)
        checkEq("[BUG-065] exact surviving packages (alias + healthy only)", listOf("com.alias.tv", "com.healthy.tv"), out.keys.toList())
        checkEq("[BUG-065] dynamic alias className preserved", "com.alias.tv.DynamicAlias", out["com.alias.tv"]?.className)
        checkEq("[BUG-065] dynamic alias updateTime from batch map", 111L, out["com.alias.tv"]?.lastUpdateTime)

        val src = readDataSourceFile("AppRepository.kt")
        check("[BUG-065] AppRepository.collect no longer drops aliases via bare !ai.enabled", !src.contains("if (!ai.enabled || pkg == self"))
    }

    private fun testBug066MediaSessionTokenFailoverAndMultiCandidateBind() {
        val sameM = findMethod(MediaSessionBridge.Companion::class.java, "isSameSession", 3)
        val rankM = findMethod(MediaSessionBridge.Companion::class.java, "rankCandidateIndices", 4)
        val bindM = findMethod(MediaSessionBridge.Companion::class.java, "bindFirstHealthyCandidate", 2)
        check("[BUG-066] MediaSessionBridge exposes isSameSession, rankCandidateIndices & bindFirstHealthyCandidate", sameM != null && rankM != null && bindM != null)
        if (sameM == null || rankM == null || bindM == null) return

        // 1. Token equality across distinct MediaController wrapper instances (sameRef = false!)
        val tokA1 = "token-alpha"
        val tokA2 = String("token-alpha".toCharArray())
        val tokB = "token-beta"
        checkEq("[BUG-066] distinct wrappers with equal token treated as SAME session", true, sameM.invoke(MediaSessionBridge.Companion, false, tokA1, tokA2))
        checkEq("[BUG-066] distinct wrappers with different tokens treated as different", false, sameM.invoke(MediaSessionBridge.Companion, false, tokA1, tokB))
        checkEq("[BUG-066] null token falls back to reference identity (false)", false, sameM.invoke(MediaSessionBridge.Companion, false, null, tokA1))
        checkEq("[BUG-066] null tokens with sameRef=true treated as same", true, sameM.invoke(MediaSessionBridge.Companion, true, null, null))
        checkEq("[BUG-066] null tokens with sameRef=false treated as different", false, sameM.invoke(MediaSessionBridge.Companion, false, null, null))

        // 2. Ranked candidates: playing first, then paused with title, skipping empty package & excluded
        val states = listOf(PlaybackState.STATE_PAUSED, PlaybackState.STATE_PLAYING, PlaybackState.STATE_PLAYING, PlaybackState.STATE_STOPPED)
        val titles = listOf("Paused Song", "Live 1", "Live 2", "Stopped")
        val pkgs = listOf("org.paused", "org.live1", "org.live2", "org.stopped")
        @Suppress("UNCHECKED_CAST")
        val ranked = rankM.invoke(MediaSessionBridge.Companion, states, titles, pkgs, -1) as List<Int>
        checkEq("[BUG-066] rankCandidateIndices orders playing before paused-with-title", listOf(1, 2, 0), ranked)

        // 3. bindFirstHealthyCandidate continues to candidate #1 when candidate #0 throws in registerCallback!
        val tried = ArrayList<Int>()
        val bound = bindM.invoke(MediaSessionBridge.Companion, ranked, { idx: Int ->
            tried.add(idx)
            if (idx == 1) throw SecurityException("dead binder on candidate 1")
            idx == 2
        })
        checkEq("[BUG-066] registerCallback exception on #1 falls over to healthy #2", 2, bound)
        checkEq("[BUG-066] tried failing #1 then succeeded on #2", listOf(1, 2), tried)

        // All fail -> null without throwing
        val noneBound = bindM.invoke(MediaSessionBridge.Companion, listOf(1, 2), { _: Int -> throw RuntimeException("all dead") })
        checkEq("[BUG-066] all candidates failing returns null cleanly", null, noneBound)

        val src = readDataSourceFile("MediaSessionBridge.kt")
        val failBlock = src.substringAfter("private fun failoverFrom(", "").substringBefore("private fun ", "")
        check("[BUG-066] failoverFrom no longer filters via bare it !== excluded", !failBlock.contains("filter { it !== excluded }") && failBlock.contains("isSameSession("))
    }

    private fun testBug067MediaSessionReadNowPlayingSnapshotAndFilter() {
        val snapCls = MediaSessionBridge::class.java.declaredClasses.firstOrNull { it.simpleName == "SessionSnapshot" }
        val selM = findMethod(MediaSessionBridge.Companion::class.java, "selectNowPlayingFromSnapshots", 2)
        check("[BUG-067] MediaSessionBridge exposes SessionSnapshot & selectNowPlayingFromSnapshots", snapCls != null && selM != null)
        if (snapCls == null || selM == null) return

        val ctor = snapCls.getDeclaredConstructor(
            String::class.java, java.lang.Integer::class.java, String::class.java, String::class.java, String::class.java
        ).apply { isAccessible = true }

        // 1. Empty-package controller at index 0 MUST NOT shadow valid playing session at index 1
        val sEmptyPkg = ctor.newInstance("", PlaybackState.STATE_PLAYING, "Ghost", "A", null)
        val sValid = ctor.newInstance("org.smarttube.stable", PlaybackState.STATE_PLAYING, "Track One", null, "Album Artist")
        val np1 = selM.invoke(MediaSessionBridge.Companion, listOf(sEmptyPkg, sValid), { p: String -> "Label:$p" }) as NowPlayingState?
        check("[BUG-067] empty-package session at index 0 skipped in favor of index 1", np1 != null && np1.packageName == "org.smarttube.stable")
        checkEq("[BUG-067] artist fallback to albumArtist preserved", "Album Artist", np1?.artist)
        checkEq("[BUG-067] appLabel populated", "Label:org.smarttube.stable", np1?.appLabel)
        checkEq("[BUG-067] playing flag true", true, np1?.isPlaying)

        // 2. STOPPED / ERROR / NONE sessions NEVER emitted even with non-empty title & package
        for (badSt in listOf(PlaybackState.STATE_STOPPED, PlaybackState.STATE_ERROR, PlaybackState.STATE_NONE, null)) {
            val badSnap = ctor.newInstance("org.player", badSt, "Leftover Title", "Artist", null)
            checkEq("[BUG-067] state=$badSt rejected -> null", null, selM.invoke(MediaSessionBridge.Companion, listOf(badSnap), { _: String -> "Player" }))
        }

        // 3. PAUSED with blank/control-only title rejected; PAUSED with valid title emitted as isPlaying=false
        val pausedBlank = ctor.newInstance("org.player", PlaybackState.STATE_PAUSED, "   \u0000 ", "Artist", null)
        checkEq("[BUG-067] PAUSED with blank title -> null", null, selM.invoke(MediaSessionBridge.Companion, listOf(pausedBlank), { _: String -> "Player" }))
        val pausedOk = ctor.newInstance("org.player", PlaybackState.STATE_PAUSED, "Paused Track", "Band", null)
        val npPaused = selM.invoke(MediaSessionBridge.Companion, listOf(pausedOk), { _: String -> "Player" }) as NowPlayingState?
        check("[BUG-067] PAUSED with title emitted with isPlaying=false", npPaused != null && !npPaused.isPlaying && npPaused.title == "Paused Track")

        val src = readDataSourceFile("MediaSessionBridge.kt")
        val readNpBody = src.substringAfter("fun readNowPlaying(", "").substringBeforeLast("}")
        check("[BUG-067] readNowPlaying delegates to selectNowPlayingFromSnapshots (single snapshot, 0 second playbackState IPC)",
            readNpBody.contains("selectNowPlayingFromSnapshots(") && !readNpBody.contains("val st = try { chosen.playbackState"))
    }

    private fun testBug068MediaSessionTransitionalStatesAndKeepAttached() {
        // 1. All transitional active playback states MUST keep session active (isPlayingState == true)
        val transitionalStates = listOf(
            "STATE_CONNECTING" to PlaybackState.STATE_CONNECTING,
            "STATE_FAST_FORWARDING" to PlaybackState.STATE_FAST_FORWARDING,
            "STATE_REWINDING" to PlaybackState.STATE_REWINDING,
            "STATE_SKIPPING_TO_NEXT" to PlaybackState.STATE_SKIPPING_TO_NEXT,
            "STATE_SKIPPING_TO_PREVIOUS" to PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
            "STATE_SKIPPING_TO_QUEUE_ITEM" to PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM
        )
        for ((name, code) in transitionalStates) {
            checkEq("[BUG-068] isPlayingState($name) == true", true, MediaSessionBridge.isPlayingState(code))
        }
        checkEq("[BUG-068] isPlayingState(STATE_PAUSED) == false", false, MediaSessionBridge.isPlayingState(PlaybackState.STATE_PAUSED))
        checkEq("[BUG-068] isPlayingState(STATE_STOPPED) == false", false, MediaSessionBridge.isPlayingState(PlaybackState.STATE_STOPPED))
        checkEq("[BUG-068] isPlayingState(STATE_ERROR) == false", false, MediaSessionBridge.isPlayingState(PlaybackState.STATE_ERROR))
        checkEq("[BUG-068] isPlayingState(STATE_NONE) == false", false, MediaSessionBridge.isPlayingState(PlaybackState.STATE_NONE))

        // 2. classifyRefreshState keeps live callback attached on blank paused title & stopped/none when no replacement exists
        val classifyM = findMethod(MediaSessionBridge.Companion::class.java, "classifyRefreshState", 3)
        check("[BUG-068] MediaSessionBridge exposes classifyRefreshState", classifyM != null)
        if (classifyM == null) return

        checkEq("[BUG-068] STATE_CONNECTING -> EMIT_STATE", "EMIT_STATE", classifyM.invoke(MediaSessionBridge.Companion, PlaybackState.STATE_CONNECTING, "org.app", "")?.toString())
        checkEq("[BUG-068] STATE_SKIPPING_TO_NEXT -> EMIT_STATE", "EMIT_STATE", classifyM.invoke(MediaSessionBridge.Companion, PlaybackState.STATE_SKIPPING_TO_NEXT, "org.app", "Song")?.toString())
        checkEq("[BUG-068] STATE_PAUSED with title -> EMIT_STATE", "EMIT_STATE", classifyM.invoke(MediaSessionBridge.Companion, PlaybackState.STATE_PAUSED, "org.app", "Song")?.toString())
        checkEq("[BUG-068] STATE_PAUSED with transient blank title -> FAILOVER_OR_HIDE_KEEP_ATTACHED", "FAILOVER_OR_HIDE_KEEP_ATTACHED", classifyM.invoke(MediaSessionBridge.Companion, PlaybackState.STATE_PAUSED, "org.app", "")?.toString())
        checkEq("[BUG-068] STATE_STOPPED -> FAILOVER_OR_HIDE_KEEP_ATTACHED", "FAILOVER_OR_HIDE_KEEP_ATTACHED", classifyM.invoke(MediaSessionBridge.Companion, PlaybackState.STATE_STOPPED, "org.app", "Old")?.toString())
        checkEq("[BUG-068] empty package -> DETACH_AND_FAILOVER", "DETACH_AND_FAILOVER", classifyM.invoke(MediaSessionBridge.Companion, PlaybackState.STATE_PLAYING, "", "Song")?.toString())
        checkEq("[BUG-068] STATE_ERROR -> DETACH_AND_FAILOVER", "DETACH_AND_FAILOVER", classifyM.invoke(MediaSessionBridge.Companion, PlaybackState.STATE_ERROR, "org.app", "Song")?.toString())
        checkEq("[BUG-068] null state -> DETACH_AND_FAILOVER", "DETACH_AND_FAILOVER", classifyM.invoke(MediaSessionBridge.Companion, null, "org.app", "Song")?.toString())
    }

    private fun testConcurrency030AppRepositoryLightCacheEpochAndTtl() {
        val beginM = findMethod(AppRepository::class.java, "beginLightCacheScan", 0)
        val pubM = findMethod(AppRepository::class.java, "publishLightCache", 3)
        val freshM = findMethod(AppRepository::class.java, "freshLightCacheEntries", 1)
        val clearM = findMethod(AppRepository::class.java, "clearLightCacheForTest", 0)
        val loadWithM = findMethod(AppRepository::class.java, "loadLightweightWith", 2)
        val launchWithM = findMethod(AppRepository::class.java, "launchByPackageWith", 3)
        val clockFld = AppRepository::class.java.declaredFields.firstOrNull { it.name == "elapsedClockMs" }?.apply { isAccessible = true }
        check("[CONCURRENCY-030] AppRepository exposes monotonic lightAppCache epoch/TTL & single-flight seams",
            beginM != null && pubM != null && freshM != null && clearM != null && loadWithM != null && launchWithM != null && clockFld != null)
        if (beginM == null || pubM == null || freshM == null || clearM == null || loadWithM == null || launchWithM == null || clockFld == null) return

        checkEq("[CONCURRENCY-030] AppRepository.elapsedClockMs is @Volatile", true, java.lang.reflect.Modifier.isVolatile(clockFld.modifiers))
        @Suppress("UNCHECKED_CAST")
        val origClock = clockFld.get(AppRepository) as () -> Long
        val nowMs = AtomicLong(100_000L)
        try {
            clockFld.set(AppRepository, { nowMs.get() })
            clearM.invoke(AppRepository)

            // 1. Stale older scan (seq1) finishing AFTER newer scan (seq2) MUST NOT overwrite newer cache!
            val oldApps = listOf(AppEntry("com.old.app", "OldAct", "Old", true, 1L))
            val newApps = listOf(AppEntry("com.new.app", "NewAct", "New", true, 2L))
            val seq1 = beginM.invoke(AppRepository) as Long
            val seq2 = beginM.invoke(AppRepository) as Long
            check("[CONCURRENCY-030] scan sequence is strictly monotonic", seq2 > seq1)
            checkEq("[CONCURRENCY-030] newer scan seq2 publishes ok", true, pubM.invoke(AppRepository, seq2, newApps, nowMs.get()))
            checkEq("[CONCURRENCY-030] stale older scan seq1 REJECTED (no overwrite)", false, pubM.invoke(AppRepository, seq1, oldApps, nowMs.get() + 50L))
            @Suppress("UNCHECKED_CAST")
            val cachedNow = freshM.invoke(AppRepository, nowMs.get() + 50L) as List<AppEntry>?
            checkEq("[CONCURRENCY-030] cache retains newer scan entries", listOf("com.new.app"), cachedNow?.map { it.packageName })

            // 2. Post-scan timestamp: if scan takes 25s, TTL is counted from post-scan completion, NOT pre-scan!
            clearM.invoke(AppRepository)
            nowMs.set(200_000L)
            loadWithM.invoke(AppRepository, WolTarget(), {
                nowMs.addAndGet(25_000L) // slow PM scan took 25s -> finished at 225_000L
                Triple(true, true, newApps)
            })
            // At 240_000L: 15s since finish (<30s TTL), 40s since start (>30s if pre-scan timestamp was wrongly stored!)
            @Suppress("UNCHECKED_CAST")
            val postScanFresh = freshM.invoke(AppRepository, 240_000L) as List<AppEntry>?
            checkEq("[CONCURRENCY-030] post-scan timestamp keeps cache fresh 15s after slow 25s scan", listOf("com.new.app"), postScanFresh?.map { it.packageName })

            // 3. launchByPackage enforces LIGHT_CACHE_TTL_MS: uses fresh cache <30s, falls back to live intent >=30s!
            nowMs.set(240_000L)
            var usedCached = 0; var usedLive = 0
            val okFresh = launchWithM.invoke(AppRepository, "com.new.app", { _: AppEntry -> usedCached++; true }, { _: String -> usedLive++; true }) as Boolean
            check("[CONCURRENCY-030] launchByPackage uses fresh cached AppEntry within 30s TTL", okFresh && usedCached == 1 && usedLive == 0)

            nowMs.set(255_000L) // exactly 30_000ms after 225_000L -> expired!
            usedCached = 0; usedLive = 0
            val okExpired = launchWithM.invoke(AppRepository, "com.new.app", { _: AppEntry -> usedCached++; true }, { _: String -> usedLive++; true }) as Boolean
            check("[CONCURRENCY-030] launchByPackage bypasses expired lightAppCache (>=30s) and uses live safeLaunchIntent", okExpired && usedCached == 0 && usedLive == 1)

            // 4. 8-thread concurrent loadLightweightWith single-flight deduplication under barrier
            clearM.invoke(AppRepository)
            nowMs.set(500_000L)
            val scanCount = AtomicInteger(0)
            val start = CountDownLatch(1)
            val done = CountDownLatch(8)
            val errs = CopyOnWriteArrayList<Throwable>()
            val threads = (0 until 8).map { tid ->
                Thread({
                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) throw AssertionError("start timeout")
                        @Suppress("UNCHECKED_CAST")
                        val res = loadWithM.invoke(AppRepository, WolTarget(), {
                            scanCount.incrementAndGet()
                            Thread.sleep(60L)
                            Triple(true, true, newApps)
                        }) as List<AppEntry>
                        if (res.map { it.packageName } != listOf("com.new.app")) throw AssertionError("bad res=$res")
                    } catch (t: Throwable) {
                        errs.add(t)
                    } finally {
                        done.countDown()
                    }
                }, "cc7-conc030-$tid").apply { isDaemon = true; start() }
            }
            start.countDown()
            check("[CONCURRENCY-030] 8-thread loadLightweightWith finished in time", done.await(5, TimeUnit.SECONDS))
            threads.forEach { it.join(1_000L) }
            check("[CONCURRENCY-030] 8-thread loadLightweightWith exited with 0 errors", errs.isEmpty() && threads.none { it.isAlive }, "errs=$errs")
            checkEq("[CONCURRENCY-030] 8 concurrent callers single-flighted to 1 PM scan", 1, scanCount.get())
        } finally {
            clearM.invoke(AppRepository)
            clockFld.set(AppRepository, origClock)
        }
    }

    private fun testConcurrency031MediaSessionIdentityGuardsRollbackAndNoDeadCode() {
        // 1. Dead private hasTitle() MUST be removed
        val hasDeadHasTitle = MediaSessionBridge::class.java.declaredMethods.any { it.name == "hasTitle" }
        checkEq("[CONCURRENCY-031] dead private hasTitle() removed", false, hasDeadHasTitle)

        // 2. Listener & callback identity guards + exception-safe rollback emit
        val listenerM = findMethod(MediaSessionBridge.Companion::class.java, "isListenerEventCurrent", 3)
        val cbM = findMethod(MediaSessionBridge.Companion::class.java, "isCallbackEventCurrent", 5)
        val rollbackM = findMethod(MediaSessionBridge.Companion::class.java, "safeEmitRollback", 1)
        check("[CONCURRENCY-031] MediaSessionBridge exposes identity & rollback guard helpers", listenerM != null && cbM != null && rollbackM != null)
        if (listenerM == null || cbM == null || rollbackM == null) return

        val l1 = Object(); val l2 = Object()
        checkEq("[CONCURRENCY-031] matching active listener accepted", true, listenerM.invoke(MediaSessionBridge.Companion, true, l1, l1))
        checkEq("[CONCURRENCY-031] stale listener after stop->start rejected", false, listenerM.invoke(MediaSessionBridge.Companion, true, l2, l1))
        checkEq("[CONCURRENCY-031] stopped bridge rejects listener", false, listenerM.invoke(MediaSessionBridge.Companion, false, l1, l1))

        val c1 = Object(); val c2 = Object(); val cb1 = Object(); val cb2 = Object()
        checkEq("[CONCURRENCY-031] matching controller + callback accepted", true, cbM.invoke(MediaSessionBridge.Companion, true, c1, c1, cb1, cb1))
        checkEq("[CONCURRENCY-031] same controller but stale callback rejected", false, cbM.invoke(MediaSessionBridge.Companion, true, c1, c1, cb2, cb1))
        checkEq("[CONCURRENCY-031] stale controller rejected", false, cbM.invoke(MediaSessionBridge.Companion, true, c2, c1, cb1, cb1))
        checkEq("[CONCURRENCY-031] stopped bridge rejects callback", false, cbM.invoke(MediaSessionBridge.Companion, false, c1, c1, cb1, cb1))

        // Rollback emit catches listener exceptions cleanly instead of crashing start()
        var okRan = false
        checkEq("[CONCURRENCY-031] safeEmitRollback returns true on clean emit", true, rollbackM.invoke(MediaSessionBridge.Companion, { okRan = true }))
        checkEq("[CONCURRENCY-031] safeEmitRollback invoked clean emit", true, okRan)
        val threwSafe = try {
            rollbackM.invoke(MediaSessionBridge.Companion, { throw IllegalStateException("listener boom during rollback") }) as Boolean
        } catch (_: Throwable) { true }
        checkEq("[CONCURRENCY-031] safeEmitRollback catches listener Throwable and returns false", false, threwSafe)

        val src = readDataSourceFile("MediaSessionBridge.kt")
        check("[CONCURRENCY-031] start() checks sessionListener identity guard", src.contains("isListenerEventCurrent("))
        check("[CONCURRENCY-031] MediaController.Callback checks controllerCallback identity guard", src.contains("isCallbackEventCurrent("))
        check("[CONCURRENCY-031] start() rollback uses safeEmitRollback", src.contains("safeEmitRollback"))
    }

    private fun testPerf004AppRepositoryBoundedLruRecycleAndBatchPackages() {
        val capFld = AppRepository::class.java.declaredFields.firstOrNull { it.name == "MAX_TILE_CACHE_ENTRIES" }?.apply { isAccessible = true }
        val recyclerFld = AppRepository::class.java.declaredFields.firstOrNull { it.name == "bitmapRecycler" }?.apply { isAccessible = true }
        val putM = findMethod(AppRepository::class.java, "cacheTileIfAbsent", 3)
        val sizeM = findMethod(AppRepository::class.java, "tileCacheSize", 0)
        val containsM = findMethod(AppRepository::class.java, "tileCacheContains", 1)
        val batchM = findMethod(AppRepository::class.java, "buildUpdateTimeMap", 1)
        val collectM = findMethod(AppRepository::class.java, "collectFromResolveInfos", 9)
        check("[PERF-004] AppRepository exposes bounded LRU tileCache, bitmapRecycler & batch buildUpdateTimeMap",
            capFld != null && recyclerFld != null && putM != null && sizeM != null && containsM != null && batchM != null && collectM != null)
        if (capFld == null || recyclerFld == null || putM == null || sizeM == null || containsM == null || batchM == null || collectM == null) return

        val cap = capFld.getInt(AppRepository)
        check("[PERF-004] MAX_TILE_CACHE_ENTRIES is bounded in 64..96 (actual=$cap)", cap in 64..96)
        checkEq("[PERF-004] bitmapRecycler is @Volatile", true, java.lang.reflect.Modifier.isVolatile(recyclerFld.modifiers))

        @Suppress("UNCHECKED_CAST")
        val origRecycler = recyclerFld.get(AppRepository) as (Bitmap) -> Unit
        val recycled = CopyOnWriteArrayList<Bitmap>()
        try {
            AppRepository.clearTileCache()
            recyclerFld.set(AppRepository, { b: Bitmap -> recycled.add(b); Unit })

            // 1. Insert cap + 30 tiles -> size capped strictly at cap, oldest evicted WITHOUT recycling UI-referenced bitmaps!
            val total = cap + 30
            for (i in 0 until total) {
                val bmp = unsafeAlloc(Bitmap::class.java)
                putM.invoke(AppRepository, "com.app.$i:1", bmp, i)
            }
            checkEq("[PERF-004] tileCache size hard-capped at $cap after $total inserts", cap, sizeM.invoke(AppRepository))
            checkEq("[PERF-004] LRU eviction recycled 0 UI-referenced bitmaps", 0, recycled.size)
            checkEq("[PERF-004] oldest entry com.app.0:1 evicted", false, containsM.invoke(AppRepository, "com.app.0:1"))
            checkEq("[PERF-004] newest entry com.app.${total - 1}:1 retained", true, containsM.invoke(AppRepository, "com.app.${total - 1}:1"))

            // 2. putIfAbsent collision IMMEDIATELY recycles losing fresh.bitmap and preserves winner!
            AppRepository.clearTileCache()
            recycled.clear()
            val winnerBmp = unsafeAlloc(Bitmap::class.java)
            val loserBmp = unsafeAlloc(Bitmap::class.java)
            val res1 = putM.invoke(AppRepository, "com.race.app:1", winnerBmp, 0x112233) as Pair<*, *>
            val res2 = putM.invoke(AppRepository, "com.race.app:1", loserBmp, 0x445566) as Pair<*, *>
            check("[PERF-004] winner returned on both calls", res1.first === winnerBmp && res2.first === winnerBmp && res2.second == 0x112233)
            check("[PERF-004] losing fresh.bitmap immediately recycled on collision", recycled.size == 1 && recycled[0] === loserBmp, "recycled=${recycled.size}")

            // 3. Batch cold-start package metadata: 1 getInstalledPackages(0) lookup, 0 per-app getPackageInfo() calls!
            val pkgs50 = (1..50).map { i -> makePackageInfo("com.batch.app$i", 1000L + i) }
            var batchCalls = 0
            @Suppress("UNCHECKED_CAST")
            val updateMap = batchM.invoke(AppRepository, { batchCalls++; pkgs50 }) as Map<String, Long>?
            checkEq("[PERF-004] buildUpdateTimeMap queried installed packages once", 1, batchCalls)
            checkEq("[PERF-004] buildUpdateTimeMap indexed all 50 packages", 50, updateMap?.size)

            val ris50 = (1..50).map { i -> makeResolveInfo("com.batch.app$i", "com.batch.app$i.Main", true) }
            var perAppIpcCalls = 0
            val out = LinkedHashMap<String, AppEntry>()
            collectM.invoke(
                AppRepository, ris50, true, out, "com.will.ambienthome", true, updateMap,
                { _: String, _: String, s: Boolean -> s },
                { _: ResolveInfo -> "App" },
                { _: String -> perAppIpcCalls++; 0L }
            )
            checkEq("[PERF-004] 50-app batch collect performed 0 fallback getPackageInfo() IPCs", 0, perAppIpcCalls)
            checkEq("[PERF-004] 50-app batch collect populated exact lastUpdateTime", 1050L, out["com.batch.app50"]?.lastUpdateTime)
        } finally {
            AppRepository.clearTileCache()
            recyclerFld.set(AppRepository, origRecycler)
        }
    }

    private fun testProto007AudioDeviceObserverVolumeParityAndLabelCap() {
        // 1. AudioDeviceObserver.isValidExternalVolumeId exact parity with daemon & RootBridgeClient
        val badVols = listOf(
            "null", "NULL", "Null", "public:", "public:null", "PUBLIC:NULL", "Public:Null",
            "uuid:", "uuid:null", "UUID:NULL", "public:8:1", "public:8,1,2", "disk1", "foo",
            " public:8,1", "public:8,1 ", "\tpublic:8,1"
        )
        for (v in badVols) {
            checkEq("[PROTO-007] AudioDeviceObserver.isValidExternalVolumeId rejects '$v'", false, AudioDeviceObserver.isValidExternalVolumeId(v))
        }
        val goodVols = listOf(
            "public:8,1", "public:8_1", "public:ABCD-1234", "uuid:ABCD-1234",
            "ABCD-1234", "0123456789ABCDEF", "12345678-1234-1234-1234-123456789abc"
        )
        for (v in goodVols) {
            checkEq("[PROTO-007] AudioDeviceObserver.isValidExternalVolumeId accepts '$v'", true, AudioDeviceObserver.isValidExternalVolumeId(v))
        }

        // 2. sanitizeUsbVolume MUST NOT let bogus 'public:null' shadow valid uuid fallback!
        val fb = AudioDeviceObserver.sanitizeUsbVolume("public:null", "ABCD-1234", "Movies")
        checkEq("[PROTO-007] public:null voldId falls back to public:ABCD-1234", "public:ABCD-1234", fb?.id)
        checkEq("[PROTO-007] public:null fallback keeps description", "Movies", fb?.label)
        checkEq("[PROTO-007] both public:null and uuid null -> null", null, AudioDeviceObserver.sanitizeUsbVolume("public:null", "null", "Movies"))
        val nullUuid = AudioDeviceObserver.sanitizeUsbVolume("public:8,1", "NULL", "")
        checkEq("[PROTO-007] null uuid never renders 'USB (NULL)'", "USB", nullUuid?.label)

        // 3. Fallback 'USB ($cleanUuid)' MUST enforce MAX_USB_LABEL_LEN <= 48!
        val longUuid = "A".repeat(50)
        val longVol = AudioDeviceObserver.sanitizeUsbVolume(null, longUuid, "")
        check("[PROTO-007] long uuid volume accepted", longVol != null)
        check("[PROTO-007] USB (longUuid) fallback label length <= 48 (actual=${longVol?.label?.length})",
            longVol != null && longVol.label.length <= 48 && longVol.label.startsWith("USB (") && longVol.label.endsWith(")"),
            "label=${longVol?.label}")
    }

    private fun testSec001AudioDeviceObserverPositiveAllowlist() {
        // Strict positive allowlist: reject ALL non-public arbitrary tokens (disk:*, asec:*, obb:*, emulated_0, private_1, stub_0)
        val bypassTokens = listOf(
            "disk:179,0", "disk:8,0", "asec:0", "asec:1", "obb:0", "obb:main",
            "emulated", "emulated:0", "emulated_0", "private", "private:179,3", "private_1",
            "stub", "stub:0", "stub_0", "null", "NULL", "public:", "public:null", "uuid:", "uuid:null"
        )
        for (tok in bypassTokens) {
            checkEq("[SEC-001] AudioDeviceObserver rejects non-public bypass token '$tok'", false, AudioDeviceObserver.isValidExternalVolumeId(tok))
        }
        // Valid public:<digits>[,_]<digits> & UUID tokens accepted
        for (ok in listOf("public:8,1", "public:179_1", "public:ABCD-1234", "uuid:ABCD-1234", "ABCD-1234", "0123456789ABCDEF", "12345678-1234-1234-1234-123456789abc")) {
            checkEq("[SEC-001] AudioDeviceObserver accepts allowlisted token '$ok'", true, AudioDeviceObserver.isValidExternalVolumeId(ok))
        }
        // Non-public voldId 'disk:179,0' rejected in sanitizeUsbVolume and falls back cleanly to valid UUID
        val fb = AudioDeviceObserver.sanitizeUsbVolume("disk:179,0", "ABCD-1234", "USB Drive")
        checkEq("[SEC-001] disk:179,0 voldId rejected and falls back to public:ABCD-1234", "public:ABCD-1234", fb?.id)
        checkEq("[SEC-001] disk:179,0 with no UUID returns null", null, AudioDeviceObserver.sanitizeUsbVolume("disk:179,0", null, "Disk"))
    }

    private fun testBug012SystemStatusVpnPhysicalLanAndLinkLocalRanking() {
        val pickIpM = findMethod(SystemStatusHelper::class.java, "pickBestLanIpv4", 1)
        val candCls = SystemStatusHelper::class.java.declaredClasses.firstOrNull { it.simpleName == "NetworkCandidate" }
        val ifaceCls = SystemStatusHelper::class.java.declaredClasses.firstOrNull { it.simpleName == "LocalIfaceSnapshot" }
        val resolveM = findMethod(SystemStatusHelper::class.java, "resolveSystemStatusFromSnapshots", 5)
        check("[BUG-012] SystemStatusHelper exposes VPN-aware network & IPv4 ranking helpers",
            pickIpM != null && candCls != null && ifaceCls != null && resolveM != null)
        if (pickIpM == null || candCls == null || ifaceCls == null || resolveM == null) return

        // 1. pickBestLanIpv4 deprioritizes link-local 169.254.x.x behind RFC 1918 LAN IPv4
        checkEq("[BUG-012] RFC 1918 192.168.1.42 beats link-local 169.254.10.20", "192.168.1.42",
            pickIpM.invoke(SystemStatusHelper, listOf("169.254.10.20", "192.168.1.42")))
        checkEq("[BUG-012] RFC 1918 10.0.0.15 beats 169.254 and loopback", "10.0.0.15",
            pickIpM.invoke(SystemStatusHelper, listOf("127.0.0.1", "169.254.1.2", "10.0.0.15")))
        checkEq("[BUG-012] RFC 1918 172.20.1.5 beats public 8.8.8.8", "172.20.1.5",
            pickIpM.invoke(SystemStatusHelper, listOf("8.8.8.8", "172.20.1.5")))
        checkEq("[BUG-012] link-local kept only as last resort", "169.254.10.20",
            pickIpM.invoke(SystemStatusHelper, listOf("127.0.0.1", "169.254.10.20")))

        // 2. Active VPN (TRANSPORT_VPN, tun0 10.8.0.2) + physical Wi-Fi (NOT_VPN, wlan0 [169.254.1.2, 192.168.1.50])
        val candCtor = candCls.getDeclaredConstructor(
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, List::class.java, String::class.java
        ).apply { isAccessible = true }
        val vpnCand = candCtor.newInstance(true, false, false, true, false, listOf("10.8.0.2"), "tun0")
        val wifiCand = candCtor.newInstance(false, true, false, false, true, listOf("169.254.1.2", "192.168.1.50"), "wlan0")
        val st = resolveM.invoke(SystemStatusHelper, listOf(vpnCand, wifiCand), emptyList<Any>(), "Living5G", -52, 433) as SystemStatus
        checkEq("[BUG-012] VPN over Wi-Fi stays wifiConnected=true", true, st.wifiConnected)
        checkEq("[BUG-012] VPN over Wi-Fi resolves physical LAN IP (not tun0, not link-local)", "192.168.1.50", st.ip)
        checkEq("[BUG-012] VPN over Wi-Fi preserves SSID/RSSI", "Living5G" to -52, st.ssid to st.rssi)

        // 3. Active VPN over Ethernet resolves Ethernet physical LAN IP
        val ethCand = candCtor.newInstance(false, false, true, false, true, listOf("192.168.1.10"), "eth0")
        val stEth = resolveM.invoke(SystemStatusHelper, listOf(vpnCand, ethCand), emptyList<Any>(), "", -127, 0) as SystemStatus
        checkEq("[BUG-012] VPN over Ethernet reports ethernetConnected=true", true, stEth.ethernetConnected)
        checkEq("[BUG-012] VPN over Ethernet resolves eth0 LAN IP", "192.168.1.10", stEth.ip)
    }

    private fun testConcurrency004TorrServeInterruptNoConnectNoPoisonAndUninstallClear() {
        val tmpRoot = Files.createTempDirectory("cc7_conc004_").toFile()
        SystemStatusHelper.clearTorrServeCacheForTest()
        try {
            // 1. Pre-interrupted thread calling probeTorrServeUp MUST return false IMMEDIATELY with 0 TCP connections!
            val acceptHits = AtomicInteger(0)
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { ss ->
                ss.soTimeout = 1000
                val port = ss.localPort
                val srvThread = Thread({
                    try {
                        ss.accept().use { s ->
                            acceptHits.incrementAndGet()
                            s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray())
                            s.getOutputStream().flush()
                        }
                    } catch (_: Throwable) {}
                }, "cc7-torr-srv").apply { isDaemon = true; start() }
                try {
                    val resRef = AtomicReference<Boolean?>(null)
                    val stillInt = AtomicBoolean(false)
                    val caller = Thread({
                        Thread.currentThread().interrupt()
                        resRef.set(SystemStatusHelper.probeTorrServeUp("127.0.0.1", port, 500))
                        stillInt.set(Thread.currentThread().isInterrupted)
                    }, "cc7-torr-preint").apply { isDaemon = true; start() }
                    caller.join(2000L)
                    check("[CONCURRENCY-004] pre-interrupted caller exited promptly", !caller.isAlive)
                    checkEq("[CONCURRENCY-004] pre-interrupted probeTorrServeUp returns false", false, resRef.get())
                    checkEq("[CONCURRENCY-004] pre-interrupted probeTorrServeUp preserves interrupt flag", true, stillInt.get())
                    Thread.sleep(60L)
                    checkEq("[CONCURRENCY-004] pre-interrupted probeTorrServeUp performed 0 TCP connects", 0, acceptHits.get())
                } finally {
                    ss.close()
                    srvThread.join(1000L)
                }
            }

            // 2. probeTorrServeUpCached MUST NEVER cache result obtained on an interrupted thread (no 10s false poisoning!)
            SystemStatusHelper.clearTorrServeCacheForTest()
            val midIntRes = AtomicReference<Boolean?>(null)
            val tMid = Thread({
                midIntRes.set(SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) {
                    Thread.currentThread().interrupt()
                    false
                })
            }, "cc7-torr-midint").apply { isDaemon = true; start() }
            tMid.join(2000L)
            check("[CONCURRENCY-004] mid-probe interrupted worker exited", !tMid.isAlive)
            var freshCalls = 0
            val afterInt = SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) { freshCalls++; true }
            checkEq("[CONCURRENCY-004] interrupted probe did NOT poison 10s cache (fresh probe ran)", 1, freshCalls)
            checkEq("[CONCURRENCY-004] subsequent un-interrupted probe gets true", true, afterInt)

            // Also test pre-interrupted probeTorrServeUpCached
            SystemStatusHelper.clearTorrServeCacheForTest()
            val preCachedCalls = AtomicInteger(0)
            val tPre = Thread({
                Thread.currentThread().interrupt()
                SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) { preCachedCalls.incrementAndGet(); false }
            }, "cc7-torr-precached").apply { isDaemon = true; start() }
            tPre.join(2000L)
            checkEq("[CONCURRENCY-004] pre-interrupted probeTorrServeUpCached skips probeFn", 0, preCachedCalls.get())
            var afterPreCalls = 0
            val afterPre = SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) { afterPreCalls++; true }
            checkEq("[CONCURRENCY-004] pre-interrupted probeTorrServeUpCached did not poison cache", 1, afterPreCalls)
            checkEq("[CONCURRENCY-004] subsequent probe returns true", true, afterPre)

            // 3. readDiagnostics() MUST invalidate cached true when !torrInstalled!
            val fakeCtx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, R1MemPrefs())
            val diag = SystemStatusHelper.readDiagnostics(fakeCtx, preloadedStatus = SystemStatus(), probeTorrServe = false)
            checkEq("[CONCURRENCY-004] readDiagnostics reports torrServeInstalled=false", false, diag.torrServeInstalled)
            var postUninstallCalls = 0
            val postUninstall = SystemStatusHelper.probeTorrServeUpCached(ctx = null, force = false) { postUninstallCalls++; false }
            checkEq("[CONCURRENCY-004] readDiagnostics(!torrInstalled) cleared stale cached true", 1, postUninstallCalls)
            checkEq("[CONCURRENCY-004] post-invalidation probe returns fresh false", false, postUninstall)
        } finally {
            SystemStatusHelper.clearTorrServeCacheForTest()
            tmpRoot.deleteRecursively()
        }
    }

    private fun testProto017SystemStatusVpnHijackSkipAndIfaceFallback() {
        val candCls = SystemStatusHelper::class.java.declaredClasses.firstOrNull { it.simpleName == "NetworkCandidate" }
        val ifaceCls = SystemStatusHelper::class.java.declaredClasses.firstOrNull { it.simpleName == "LocalIfaceSnapshot" }
        val selIfaceM = findMethod(SystemStatusHelper::class.java, "selectLocalIpv4FromInterfaces", 2)
        val resolveM = findMethod(SystemStatusHelper::class.java, "resolveSystemStatusFromSnapshots", 5)
        check("[PROTO-017] SystemStatusHelper exposes VPN-skip & non-P2P LocalIfaceSnapshot fallback",
            candCls != null && ifaceCls != null && selIfaceM != null && resolveM != null)
        if (candCls == null || ifaceCls == null || selIfaceM == null || resolveM == null) return

        val candCtor = candCls.getDeclaredConstructor(
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, List::class.java, String::class.java
        ).apply { isAccessible = true }
        val ifaceCtor = ifaceCls.getDeclaredConstructor(
            String::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, List::class.java
        ).apply { isAccessible = true }

        // 1. selectLocalIpv4FromInterfaces skips P2P & VPN interfaces (tun0, wg0) and picks physical wlan0/eth0 LAN IP
        val tun0 = ifaceCtor.newInstance("tun0", true, false, true, listOf("10.8.0.2"))
        val wg0 = ifaceCtor.newInstance("wg0", true, false, false, listOf("10.66.66.2"))
        val wlan0 = ifaceCtor.newInstance("wlan0", true, false, false, listOf("169.254.9.9", "192.168.1.77"))
        val lo = ifaceCtor.newInstance("lo", true, true, false, listOf("127.0.0.1"))
        val picked = selIfaceM.invoke(SystemStatusHelper, listOf(lo, tun0, wg0, wlan0), "wlan0") as String
        checkEq("[PROTO-017] local interface fallback skips tun0/wg0/P2P and picks wlan0 192.168.1.77", "192.168.1.77", picked)

        // 2. Active VPN carrying TRANSPORT_VPN + TRANSPORT_WIFI with no separate NOT_VPN network -> skips tun0 LinkProperties & falls back to non-P2P wlan0!
        val vpnWithWifi = candCtor.newInstance(true, true, false, true, false, listOf("10.8.0.2"), "tun0")
        val stFallback = resolveM.invoke(SystemStatusHelper, listOf(vpnWithWifi), listOf(lo, tun0, wg0, wlan0), "HomeWifi", -60, 150) as SystemStatus
        checkEq("[PROTO-017] VPN-only candidate never leaks tun0 10.8.0.2", "192.168.1.77", stFallback.ip)
        checkEq("[PROTO-017] VPN-only with Wi-Fi transport stays wifiConnected=true", true, stFallback.wifiConnected)

        // 3. VPN-only with no Wi-Fi/Ethernet and no physical LAN -> offline & empty IP (never tun0!)
        val vpnOnly = candCtor.newInstance(true, false, false, true, false, listOf("10.8.0.2"), "tun0")
        val stOffline = resolveM.invoke(SystemStatusHelper, listOf(vpnOnly), listOf(lo, tun0), "", -127, 0) as SystemStatus
        checkEq("[PROTO-017] VPN-only without physical LAN reports offline & empty IP", false to "", stOffline.isOnline to stOffline.ip)

        val src = readDataSourceFile("SystemStatusHelper.kt")
        check("[PROTO-017] SystemStatusHelper checks TRANSPORT_VPN, NET_CAPABILITY_NOT_VPN and allNetworks",
            src.contains("TRANSPORT_VPN") && src.contains("NET_CAPABILITY_NOT_VPN") && src.contains("allNetworks"))
    }

    private fun testProto018SystemStatusExactFloatDisplayModes() {
        val modeCls = SystemStatusHelper::class.java.declaredClasses.firstOrNull { it.simpleName == "ExactDisplayMode" }
        val sanitizeM = findMethod(SystemStatusHelper::class.java, "sanitizeDisplayModes", 1)
        val readExactM = findMethod(SystemStatusHelper::class.java, "readExactDisplayModes", 1)
        val activeRateM = findMethod(SystemStatusHelper::class.java, "activeDisplayRefreshRate", 1)
        val activeStrM = findMethod(SystemStatusHelper::class.java, "activeDisplayRefreshRateStr", 1)
        val resolveAfrM = findMethod(SystemStatusHelper::class.java, "resolveAfrRefreshMode", 6)
        check("[PROTO-018] SystemStatusHelper exposes exact float display mode & AFR snapping APIs",
            modeCls != null && sanitizeM != null && readExactM != null && activeRateM != null && activeStrM != null && resolveAfrM != null)
        if (modeCls == null || sanitizeM == null || readExactM == null || activeRateM == null || activeStrM == null || resolveAfrM == null) return

        // 1. sanitizeDisplayModes preserves distinct 23.976f AND 24.0f (no Int rounding collapse!) and filters invalid rates
        val raw = listOf(
            Triple(3840, 2160, 23.976f),
            Triple(3840, 2160, 24.0f),
            Triple(3840, 2160, 29.97f),
            Triple(3840, 2160, 59.94f),
            Triple(3840, 2160, 23.976f), // exact duplicate
            Triple(0, 1080, 60f),        // invalid width
            Triple(1920, 1080, Float.NaN) // invalid rate
        )
        @Suppress("UNCHECKED_CAST")
        val exactModes = sanitizeM.invoke(SystemStatusHelper, raw) as List<Any>
        checkEq("[PROTO-018] sanitizeDisplayModes keeps 4 distinct valid float modes (23.976 & 24.0 both preserved)", 4, exactModes.size)
        val rateStrs = exactModes.map { getField(it, "refreshRateStr") as String }
        val fpsLabels = exactModes.map { getField(it, "fps") as Int }
        checkEq("[PROTO-018] exact IEEE-754 refreshRateStr preserved", listOf("23.976", "24", "29.97", "59.94"), rateStrs)
        checkEq("[PROTO-018] display label fps preserved alongside exact float", listOf(24, 24, 30, 60), fpsLabels)

        // 2. Integer request 24/30/60 snaps to closest fractional mode when only NTSC fractional modes exist
        @Suppress("UNCHECKED_CAST")
        val ntscOnly = sanitizeM.invoke(SystemStatusHelper, listOf(
            Triple(3840, 2160, 23.976f), Triple(3840, 2160, 29.97f), Triple(3840, 2160, 59.94f)
        )) as List<Any>
        val t24 = resolveAfrM.invoke(SystemStatusHelper, 24.0, ntscOnly, 3840, 2160, null, null) as RemoteApiHelpers.AfrTarget?
        val t30 = resolveAfrM.invoke(SystemStatusHelper, 30.0, ntscOnly, 3840, 2160, null, null) as RemoteApiHelpers.AfrTarget?
        val t60 = resolveAfrM.invoke(SystemStatusHelper, 60.0, ntscOnly, 3840, 2160, null, null) as RemoteApiHelpers.AfrTarget?
        checkEq("[PROTO-018] integer 24 snaps to exact 23.976", "23.976", t24?.refreshRateStr)
        checkEq("[PROTO-018] integer 30 snaps to exact 29.97", "29.97", t30?.refreshRateStr)
        checkEq("[PROTO-018] integer 60 snaps to exact 59.94", "59.94", t60?.refreshRateStr)

        // 3. When BOTH 23.976 and 24.0 exist, exact match wins!
        val t24Exact = resolveAfrM.invoke(SystemStatusHelper, 24.0, exactModes, 3840, 2160, null, null) as RemoteApiHelpers.AfrTarget?
        val t23976Exact = resolveAfrM.invoke(SystemStatusHelper, 23.976, exactModes, 3840, 2160, null, null) as RemoteApiHelpers.AfrTarget?
        checkEq("[PROTO-018] dual-mode integer 24 stays 24", "24", t24Exact?.refreshRateStr)
        checkEq("[PROTO-018] dual-mode fractional 23.976 stays 23.976", "23.976", t23976Exact?.refreshRateStr)

        // 4. End-to-end compatibility with RootBridgeClient.sendAfrToDir(dir, w, h, exactFloat)
        val tmpRoot = Files.createTempDirectory("cc7_proto018_sys_").toFile()
        try {
            val written = CopyOnWriteArrayList<String>()
            RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = null
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    written.add(String(bytes, offset, length, Charsets.UTF_8)); return length
                }
                override fun close(handle: Any) {}
            }) {
                val sendRes = RootBridgeClient.sendAfrToDir(tmpRoot, t24!!.width, t24.height, t24.refreshRate)
                checkEq("[PROTO-018] SystemStatusHelper->RootBridgeClient sends exact AFR 3840 2160 23.976",
                    true to listOf("AFR 3840 2160 23.976\n"), sendRes.ok to written.toList())
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testProto008WolSenderSsotDelegationAndMulticastParity() {
        val mcastVectors = listOf(
            "01:00:5E:00:00:01", "33:33:00:00:00:01", "01:23:45:67:89:AB",
            "03-11-22-33-44-55", "01005E000001", "FF:FF:FF:FF:FF:FF", "00:00:00:00:00:00"
        )
        val unicastVectors = listOf(
            "02:00:00:00:00:01" to "02:00:00:00:00:01",
            "a4-bb-6d-12-34-56" to "A4:BB:6D:12:34:56",
            "001122334455" to "00:11:22:33:44:55"
        )
        val store = LauncherStore(R1MemPrefs(), legacySp = null)
        for (bad in mcastVectors) {
            checkEq("[PROTO-008] CustomShortcuts.normalizeMac rejects multicast '$bad'", null, CustomShortcuts.normalizeMac(bad))
            checkEq("[PROTO-008] WolSender.normalizeUnicastMac rejects multicast '$bad'", null, WolSender.normalizeUnicastMac(bad))
            checkEq("[PROTO-008] WolTarget.isConfigured false for multicast '$bad'", false, WolTarget("PC", bad).isConfigured)
            store.updateFeatures { f -> f.copy(wol = WolTarget("PC", bad)) }
            checkEq("[PROTO-008] LauncherStore wipes multicast MAC '$bad' in parity with CustomShortcuts/WolSender", "", store.readState().features.wol.mac)
            checkEq("[PROTO-008] WolSender.send rejects multicast '$bad'", false, WolSender.send(WolTarget("PC", bad, "127.0.0.1"), "", 9, allowLoopback = true).success)
        }
        for ((raw, exp) in unicastVectors) {
            checkEq("[PROTO-008] CustomShortcuts & WolSender agree on unicast '$raw'", exp, WolSender.normalizeUnicastMac(raw))
            checkEq("[PROTO-008] CustomShortcuts.normalizeMac matches WolSender for '$raw'", CustomShortcuts.normalizeMac(raw), WolSender.normalizeUnicastMac(raw))
        }

        // SSOT contract: WolSender delegates MAC & broadcast normalization cleanly to CustomShortcuts (0 split-brain bitmask copy!)
        val wolSrc = readDataSourceFile("WolSender.kt")
        val normMacBody = wolSrc.substringAfter("internal fun normalizeUnicastMac(", "").substringBefore("internal fun ", "")
        check("[PROTO-008] WolSender.normalizeUnicastMac delegates strictly to CustomShortcuts.normalizeMac (SSOT, no duplicated 0x01 mask)",
            normMacBody.contains("CustomShortcuts.normalizeMac(") && !normMacBody.contains("and 0x01"))
        val normIpBody = wolSrc.substringAfter("internal fun normalizeLanBroadcastIpOrNull(", "").substringBefore("internal fun ", "")
        check("[PROTO-008] WolSender.normalizeLanBroadcastIpOrNull delegates strictly to CustomShortcuts.normalizeLanBroadcastIpOrNull",
            normIpBody.contains("CustomShortcuts.normalizeLanBroadcastIpOrNull("))
        check("[PROTO-008] WolSender uses WebRemoteProtocol.hasForbiddenTextChar for C1/BiDi parity",
            wolSrc.contains("WebRemoteProtocol.hasForbiddenTextChar("))
    }

    private fun testQwFt02MediaSessionIdempotentTransportRoutingAndAppLabel() {
        val playM = findMethod(MediaSessionBridge::class.java, "play", 0)
        val pauseM = findMethod(MediaSessionBridge::class.java, "pause", 0)
        val dispatchM = findMethod(MediaSessionBridge.Companion::class.java, "dispatchMediaAction", 2)
        val decideM = findMethod(MediaSessionBridge.Companion::class.java, "decideTransportOp", 2)
        val keyM = findMethod(MediaSessionBridge.Companion::class.java, "fallbackMediaKeyCode", 1)
        val routeM = findMethod(MediaSessionBridge.Companion::class.java, "routeMediaAction", 5)
        check("[QW-FT-02] MediaSessionBridge exposes play(), pause(), dispatchMediaAction & pure transport routing helpers",
            playM != null && pauseM != null && dispatchM != null && decideM != null && keyM != null && routeM != null)
        if (playM == null || pauseM == null || dispatchM == null || decideM == null || keyM == null || routeM == null) return

        // 1. Idempotent decideTransportOp parity across playing, transitional, paused, stopped, null
        checkEq("[QW-FT-02] media_pause when PLAYING -> pause", "pause", decideM.invoke(MediaSessionBridge.Companion, "media_pause", PlaybackState.STATE_PLAYING))
        checkEq("[QW-FT-02] media_pause when CONNECTING -> pause", "pause", decideM.invoke(MediaSessionBridge.Companion, "media_pause", PlaybackState.STATE_CONNECTING))
        checkEq("[QW-FT-02] media_pause when PAUSED -> noop (idempotent!)", "noop", decideM.invoke(MediaSessionBridge.Companion, "media_pause", PlaybackState.STATE_PAUSED))
        checkEq("[BUG-012] media_pause when STOPPED -> pause (never silent noop!)", "pause", decideM.invoke(MediaSessionBridge.Companion, "media_pause", PlaybackState.STATE_STOPPED))
        checkEq("[QW-FT-02] media_play when PAUSED -> play", "play", decideM.invoke(MediaSessionBridge.Companion, "media_play", PlaybackState.STATE_PAUSED))
        checkEq("[QW-FT-02] media_play when PLAYING -> noop (idempotent!)", "noop", decideM.invoke(MediaSessionBridge.Companion, "media_play", PlaybackState.STATE_PLAYING))
        checkEq("[QW-FT-02] media_play_pause when PLAYING -> pause", "pause", decideM.invoke(MediaSessionBridge.Companion, "media_play_pause", PlaybackState.STATE_PLAYING))
        checkEq("[QW-FT-02] media_play_pause when PAUSED -> play", "play", decideM.invoke(MediaSessionBridge.Companion, "media_play_pause", PlaybackState.STATE_PAUSED))
        checkEq("[QW-FT-02] media_next -> next", "next", decideM.invoke(MediaSessionBridge.Companion, "media_next", PlaybackState.STATE_PLAYING))
        checkEq("[QW-FT-02] media_prev -> prev", "prev", decideM.invoke(MediaSessionBridge.Companion, "media_prev", PlaybackState.STATE_PLAYING))

        // 2. Fallback AudioManager keycodes match Android KeyEvent constants
        checkEq("[QW-FT-02] media_play keycode == KEYCODE_MEDIA_PLAY (126)", KeyEvent.KEYCODE_MEDIA_PLAY, keyM.invoke(MediaSessionBridge.Companion, "media_play"))
        checkEq("[QW-FT-02] media_pause keycode == KEYCODE_MEDIA_PAUSE (127)", KeyEvent.KEYCODE_MEDIA_PAUSE, keyM.invoke(MediaSessionBridge.Companion, "media_pause"))
        checkEq("[QW-FT-02] media_play_pause keycode == KEYCODE_MEDIA_PLAY_PAUSE (85)", KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, keyM.invoke(MediaSessionBridge.Companion, "media_play_pause"))
        checkEq("[QW-FT-02] unknown action keycode == null", null, keyM.invoke(MediaSessionBridge.Companion, "media_invalid"))

        // 3. routeMediaAction prefers MediaController.transportControls, respects idempotent noop, and falls back to AudioManager keycode!
        val ops = ArrayList<String>()
        val keys = ArrayList<Int>()
        checkEq("[QW-FT-02] active playing + media_pause calls transport pause (0 fallback keys)", true,
            routeM.invoke(MediaSessionBridge.Companion, "media_pause", PlaybackState.STATE_PLAYING, true, { op: String -> ops.add(op); true }, { k: Int -> keys.add(k); true }))
        checkEq("[QW-FT-02] active paused + media_pause is idempotent noop (0 ops, 0 keys)", true,
            routeM.invoke(MediaSessionBridge.Companion, "media_pause", PlaybackState.STATE_PAUSED, true, { op: String -> ops.add(op); true }, { k: Int -> keys.add(k); true }))
        checkEq("[QW-FT-02] active playing + media_play is idempotent noop (0 ops, 0 keys)", true,
            routeM.invoke(MediaSessionBridge.Companion, "media_play", PlaybackState.STATE_PLAYING, true, { op: String -> ops.add(op); true }, { k: Int -> keys.add(k); true }))
        checkEq("[QW-FT-02] active paused + media_play calls transport play", true,
            routeM.invoke(MediaSessionBridge.Companion, "media_play", PlaybackState.STATE_PAUSED, true, { op: String -> ops.add(op); true }, { k: Int -> keys.add(k); true }))
        checkEq("[QW-FT-02] transport ops recorded only on transitions", listOf("pause", "play"), ops)
        checkEq("[QW-FT-02] 0 fallback keys when transport handled", emptyList<Int>(), keys)

        // Fallback when no active session OR when transportControls fails
        checkEq("[QW-FT-02] no session + media_pause falls back to KEYCODE_MEDIA_PAUSE", true,
            routeM.invoke(MediaSessionBridge.Companion, "media_pause", null, false, { op: String -> ops.add(op); true }, { k: Int -> keys.add(k); true }))
        checkEq("[QW-FT-02] failing transport + media_play falls back to KEYCODE_MEDIA_PLAY", true,
            routeM.invoke(MediaSessionBridge.Companion, "media_play", PlaybackState.STATE_PAUSED, true, { _: String -> false }, { k: Int -> keys.add(k); true }))
        checkEq("[QW-FT-02] fallback keycodes recorded", listOf(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY), keys)
        checkEq("[QW-FT-02] unknown action returns false without invoking callbacks", false,
            routeM.invoke(MediaSessionBridge.Companion, "bogus_op", PlaybackState.STATE_PLAYING, true, { _: String -> true }, { _: Int -> true }))
    }

    private fun testCc7Bug085RootBridgePrecheckInsideTryCatch() {
        val tmpRoot = Files.createTempDirectory("cc7_bug085_").toFile()
        try {
            fun invokeAll(label: String, expectedErr: String) {
                val calls = listOf<Pair<String, () -> RootBridgeClient.BridgeResult>>(
                    "sendKeyToDir" to { RootBridgeClient.sendKeyToDir(tmpRoot, 23) },
                    "sendSimpleToDir" to { RootBridgeClient.sendSimpleToDir(tmpRoot, "SLEEP") },
                    "sendPasteToDir" to { RootBridgeClient.sendPasteToDir(tmpRoot, "a1b2c3d4") },
                    "sendForceStopToDir" to { RootBridgeClient.sendForceStopToDir(tmpRoot, "org.smarttube.stable") },
                    "sendAfrToDir(Int)" to { RootBridgeClient.sendAfrToDir(tmpRoot, 24) },
                    "sendAfrToDir(w,h,Int)" to { RootBridgeClient.sendAfrToDir(tmpRoot, 1920, 1080, 24) },
                    "sendAfrToDir(w,h,Float)" to { RootBridgeClient.sendAfrToDir(tmpRoot, 1920, 1080, 23.976f) },
                    "sendAfrToDir(w,h,String)" to { RootBridgeClient.sendAfrToDir(tmpRoot, 1920, 1080, "23.976") },
                    "sendEjectToDir" to { RootBridgeClient.sendEjectToDir(tmpRoot, "public:8,1") }
                )
                for ((name, fn) in calls) {
                    val outcome = try {
                        val r = fn()
                        if (r.ok) "OK" else r.error
                    } catch (t: Throwable) {
                        "UNCAUGHT:${t.javaClass.simpleName}"
                    }
                    checkEq("[BUG-085][$label] $name returns $expectedErr (0 uncaught throw)", expectedErr, outcome)
                }
            }

            // 1. ops.precheck throws SecurityException -> ALL send*ToDir return BridgeResult(false, "bridge_io_error")
            RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = throw SecurityException("selinux_precheck_denied")
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun close(handle: Any) {}
            }) {
                invokeAll("SecurityException", "bridge_io_error")
            }

            // 2. ops.precheck throws FifoErrnoException(EACCES) -> ALL send*ToDir map via mapFifoError -> "bridge_permission_denied"
            RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.EACCES, 13)
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun close(handle: Any) {}
            }) {
                invokeAll("FifoErrnoException(EACCES)", "bridge_permission_denied")
            }

            // 3. ops.precheck throws FifoErrnoException(OTHER, 5) -> maps to "bridge_errno_5"
            RootBridgeClient.withFifoOpsForTest(object : RootBridgeClient.FifoOps {
                override fun precheck(fifo: File): String? = throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.OTHER, 5)
                override fun lstatIsFifo(path: String): Boolean = true
                override fun openWriteNonBlockNoFollow(path: String): Any = Object()
                override fun fstatIsFifo(handle: Any): Boolean = true
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int = length
                override fun close(handle: Any) {}
            }) {
                invokeAll("FifoErrnoException(OTHER=5)", "bridge_errno_5")
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testPrereqSec009RootBridgeVolumeIdTightening() {
        val bypassTokens = listOf(
            "public:12345678901_12345678901", "public:8_1_2", "public:____",
            "public:-force", "public:---", "public:.", "public:emulated_0",
            "public:private_1", "uuid:-rf", "uuid:.", "uuid:emulated_0",
            "public:stub_0", "uuid:private_1"
        )
        for (tok in bypassTokens) {
            checkEq("[SEC-009-PREREQ] RootBridgeClient.isValidVolumeId rejects bypass '$tok'", false, RootBridgeClient.isValidVolumeId(tok))
        }
        val validTokens = listOf(
            "public:8,1", "public:8_1", "public:179_1", "public:ABCD-1234", "uuid:ABCD-1234",
            "ABCD-1234", "0123456789ABCDEF", "12345678-1234-1234-1234-123456789abc"
        )
        for (tok in validTokens) {
            checkEq("[SEC-009-PREREQ] RootBridgeClient.isValidVolumeId accepts valid '$tok'", true, RootBridgeClient.isValidVolumeId(tok))
        }
    }

    private fun testCc7Bug016ExpiredAndCorruptPersistedCancelsAlarm() {
        val tmpRoot = Files.createTempDirectory("cc7_bug016_").toFile()
        try {
            val sp = R1MemPrefs()
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, sp)
            withCleanSleepController(ctx) {
                var nowMs = 1_000_000L
                val cancelCalls = AtomicInteger(0)
                SleepTimerController.elapsedClockMs = { nowMs }
                setField(SleepTimerController, "ioDispatcher", { r: () -> Unit -> r() })
                setField(SleepTimerController, "prefsHook", { _: Context -> sp })
                setField(SleepTimerController, "bootIdHook", { "boot-016" })
                setField(SleepTimerController, "alarmCancellerHook", { _: Context -> cancelCalls.incrementAndGet(); Unit })
                setField(SleepTimerController, "postHook", { r: Runnable -> r.run(); true })
                setField(SleepTimerController, "postDelayedHook", { _: Runnable, _: Long -> true })
                setField(SleepTimerController, "removeCallbackHook", { _: Runnable -> Unit })

                // 1. Expired persisted timer (> MAX_PAST_GRACE_MS) cleared in restoreIfNeeded MUST cancel OS alarm
                SleepTimerController.persistDeadline(sp, 100_000L, "boot-016", 5L)
                cancelCalls.set(0)
                SleepTimerController.restoreIfNeeded(ctx)
                checkEq("[BUG-016] restoreIfNeeded expired timer clears prefs", false, sp.contains("deadline_ms"))
                check("[BUG-016] restoreIfNeeded expired timer cancels OS alarm", cancelCalls.get() >= 1, "cancelCalls=${cancelCalls.get()}")

                // 2. Corrupt future persisted timer (> now + MAX_TIMER_MS + 60s) cleared in restoreIfNeeded MUST cancel OS alarm
                SleepTimerController.persistDeadline(sp, nowMs + 500L * 60_000L, "boot-016", 6L)
                cancelCalls.set(0)
                SleepTimerController.restoreIfNeeded(ctx)
                checkEq("[BUG-016] restoreIfNeeded corrupt-future clears prefs", false, sp.contains("deadline_ms"))
                check("[BUG-016] restoreIfNeeded corrupt-future cancels OS alarm", cancelCalls.get() >= 1, "cancelCalls=${cancelCalls.get()}")

                // 3. Stale boot_id cleared in restoreIfNeeded MUST cancel OS alarm
                SleepTimerController.persistDeadline(sp, nowMs + 60_000L, "old-boot-id", 7L)
                cancelCalls.set(0)
                SleepTimerController.restoreIfNeeded(ctx)
                checkEq("[BUG-016] restoreIfNeeded wrong boot_id clears prefs", false, sp.contains("deadline_ms"))
                check("[BUG-016] restoreIfNeeded wrong boot_id cancels OS alarm", cancelCalls.get() >= 1, "cancelCalls=${cancelCalls.get()}")

                // 4. Empty prefs on cold start should NOT spuriously cancel alarm
                cancelCalls.set(0)
                SleepTimerController.restoreIfNeeded(ctx)
                checkEq("[BUG-016] restoreIfNeeded empty prefs does not spuriously cancel alarm", 0, cancelCalls.get())

                // 5. Expired/corrupt persisted timer cleared in onExactAlarmPermissionChanged MUST cancel OS alarm
                SleepTimerController.persistDeadline(sp, 50_000L, "boot-016", 8L)
                cancelCalls.set(0)
                val finCount = AtomicInteger(0)
                SleepTimerController.onExactAlarmPermissionChangedWithFinisher(ctx) { finCount.incrementAndGet() }
                checkEq("[BUG-016] onExactAlarmPermissionChanged expired clears prefs", false, sp.contains("deadline_ms"))
                check("[BUG-016] onExactAlarmPermissionChanged expired cancels OS alarm", cancelCalls.get() >= 1, "cancelCalls=${cancelCalls.get()}")
                checkEq("[BUG-016] onExactAlarmPermissionChanged finishes PendingResult once", 1, finCount.get())

                // 6. Unreachable RestoreAction.EXPIRED branch removed from restoreIfNeeded
                val src = readDataSourceFile("SleepTimerController.kt")
                val restoreBody = src.substringAfter("fun restoreIfNeeded(").substringBefore("fun startTimer(")
                check("[BUG-016] unreachable RestoreAction.EXPIRED branch removed from restoreIfNeeded",
                    !restoreBody.contains("RestoreAction.EXPIRED ->"))
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private class ThrowingAudioCtx : ContextWrapper(null) {
        lateinit var sp: SharedPreferences
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.will.ambienthome"
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sp
        override fun getSystemService(name: String): Any? = throw RuntimeException("AudioService binder dead")
    }

    private fun testCc7Bug017FinishSleepExceptionRestoresAudioAndFocus() {
        val tmpRoot = Files.createTempDirectory("cc7_bug017_").toFile()
        try {
            val sp = R1MemPrefs()
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, sp)
            withCleanSleepController(ctx) {
                var nowMs = 100_000L
                val volumes = CopyOnWriteArrayList<Int>()
                val focusAbandoned = AtomicInteger(0)
                val finCount = AtomicInteger(0)
                var postDelayedCalls = 0
                SleepTimerController.elapsedClockMs = { nowMs }
                SleepTimerController.hdmiSleepDispatcher = { _ -> true to "" }
                setField(SleepTimerController, "ioDispatcher", { r: () -> Unit -> r() })
                setField(SleepTimerController, "prefsHook", { _: Context -> sp })
                setField(SleepTimerController, "bootIdHook", { "boot-017" })
                setField(SleepTimerController, "postHook", { r: Runnable -> r.run(); true })
                setField(SleepTimerController, "removeCallbackHook", { _: Runnable -> Unit })
                setField(SleepTimerController, "audioVolGetter", { _: Context -> 12 })
                setField(SleepTimerController, "audioVolSetter", { _: Context, v: Int -> volumes.add(v); Unit })
                setField(SleepTimerController, "audioFocusAbandoner", { _: Context -> focusAbandoned.incrementAndGet(); Unit })
                // Fade steps run synchronously (postDelayed returns false -> immediate next step or executes inline),
                // then throw inside schedulePostSleepCleanupLocked on the post-sleep restore postDelayed!
                setField(SleepTimerController, "postDelayedHook", { r: Runnable, d: Long ->
                    postDelayedCalls++
                    when (d) {
                        SleepTimerController.restoreDelayMs -> throw IllegalStateException("simulated Looper dead during finishSleepLocked")
                        900L -> { r.run(); true }
                        else -> true
                    }
                })
                SleepTimerController.attachListeners(onState = {}, onBlackout = {})
                SleepTimerController.armFromRemote(ctx, 1) // deadline 160_000L
                nowMs = 160_000L
                SleepTimerController.onAlarmFiredWithFinisher(ctx, { finCount.incrementAndGet() }, null)

                checkEq("[BUG-017] finishSleepLocked exception restores original STREAM_MUSIC volume 12", 12, volumes.lastOrNull())
                check("[BUG-017] finishSleepLocked exception abandons AudioFocus", focusAbandoned.get() >= 1, "abandoned=${focusAbandoned.get()}")
                checkEq("[BUG-017] finishSleepLocked exception clears fadeAudioManager", null, getField(SleepTimerController, "fadeAudioManager"))
                checkEq("[BUG-017] finishSleepLocked exception finishes PendingResult once", 1, finCount.get())

                // savedVolume MUST have been consumed (later cancel() must NOT re-restore orphaned volume 12!)
                val volBeforeCancel = volumes.size
                SleepTimerController.cancel(ctx)
                checkEq("[BUG-017] savedVolume consumed in catch (later cancel does not re-restore)", volBeforeCancel, volumes.size)

                // Bonus nit #1: activeFocusRequest MUST be @Volatile, restoreVolumeAndAbandonFocus guards getSystemService,
                // and stale-generation branch in finishSleepLocked abandons activeFocusRequest & clears fadeAudioManager!
                val focusFld = SleepTimerController::class.java.getDeclaredField("activeFocusRequest")
                checkEq("[BUG-017] activeFocusRequest field is @Volatile", true, java.lang.reflect.Modifier.isVolatile(focusFld.modifiers))

                val throwingAudioCtx = unsafeAlloc(ThrowingAudioCtx::class.java).apply { this.sp = sp }
                val cancelAlarmCalls = AtomicInteger(0)
                setField(SleepTimerController, "audioVolSetter", null)
                setField(SleepTimerController, "audioVolGetter", null)
                setField(SleepTimerController, "audioFocusAbandoner", null)
                setField(SleepTimerController, "alarmCancellerHook", { _: Context -> cancelAlarmCalls.incrementAndGet(); Unit })
                var cancelThrew = false
                try { SleepTimerController.cancel(throwingAudioCtx) } catch (_: Throwable) { cancelThrew = true }
                checkEq("[BUG-017] cancel() survives AudioManager getSystemService throw", false, cancelThrew)
                checkEq("[BUG-017] cancel() still cancels OS alarm after AudioService throw", 1, cancelAlarmCalls.get())

                // Simulate concurrent cancel() racing between completeFade(gen) and stale check after activeFocusRequest was set
                val fakeAm = unsafeAlloc(android.media.AudioManager::class.java)
                val fakeReq = unsafeAlloc(android.media.AudioFocusRequest::class.java)
                try {
                    setField(SleepTimerController, "audioVolGetter", { _: Context -> 8 })
                    setField(SleepTimerController, "audioVolSetter", { _: Context, _: Int -> Unit })
                    setField(SleepTimerController, "audioFocusAbandoner", null)
                    setField(SleepTimerController, "postDelayedHook", { r: Runnable, d: Long -> if (d == 900L) { r.run(); true } else true })
                    SleepTimerController.attachListeners(
                        onState = {},
                        onBlackout = {
                            // Simulate cancel() finishing BEFORE requestAudioFocus set activeFocusRequest, then focus was set late!
                            SleepTimerController.cancel(ctx)
                            setField(SleepTimerController, "activeFocusRequest", fakeReq)
                            setField(SleepTimerController, "fadeAudioManager", fakeAm)
                        }
                    )
                    nowMs = 250_000L
                    SleepTimerController.armFromRemote(ctx, 1) // 310_000L
                    nowMs = 310_000L
                    SleepTimerController.onAlarmFiredWithFinisher(ctx, null, null)
                    checkEq("[BUG-017] stale-gen branch in finishSleepLocked abandons leaked activeFocusRequest", null, getField(SleepTimerController, "activeFocusRequest"))
                    checkEq("[BUG-017] stale-gen branch in finishSleepLocked clears fadeAudioManager", null, getField(SleepTimerController, "fadeAudioManager"))
                } finally {
                    setField(SleepTimerController, "activeFocusRequest", null)
                    setField(SleepTimerController, "fadeAudioManager", null)
                }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency006CurrentStateAtomicSnapshotRace() {
        val snapM = findMethod(SleepTriggerState::class.java, "snapshotStatus", 0)
        check("[CONCURRENCY-006] SleepTriggerState exposes atomic snapshotStatus()", snapM != null)
        val tmpRoot = Files.createTempDirectory("cc7_conc006_").toFile()
        try {
            val sp = R1MemPrefs()
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, sp)
            withCleanSleepController(ctx) {
                var nowMs = 100_000L
                SleepTimerController.elapsedClockMs = { nowMs }
                val trig = getField(SleepTimerController, "triggerState") as SleepTriggerState
                val stop = AtomicBoolean(false)
                val spuriousInactive = AtomicInteger(0)
                val totalReads = AtomicInteger(0)
                val started = CountDownLatch(1)

                val writer = Thread {
                    try {
                        trig.arm(nowMs + 60_000L)
                        started.countDown()
                        repeat(40_000) {
                            // Transition armed -> fading (always active!), then fading -> armed (always active!)
                            trig.tryBeginSleep(nowElapsedMs = nowMs + 60_000L)
                            trig.arm(nowMs + 60_000L)
                        }
                    } finally {
                        stop.set(true)
                    }
                }.apply { isDaemon = true; start() }

                check("[CONCURRENCY-006] writer armed initial timer", started.await(2, TimeUnit.SECONDS))
                val reader2 = Thread {
                    while (!stop.get()) {
                        val st = SleepTimerController.currentState()
                        totalReads.incrementAndGet()
                        if (!st.active) spuriousInactive.incrementAndGet()
                    }
                }.apply { isDaemon = true; start() }
                while (!stop.get()) {
                    val st = SleepTimerController.currentState()
                    totalReads.incrementAndGet()
                    if (!st.active) spuriousInactive.incrementAndGet()
                }
                writer.join(5_000L)
                reader2.join(5_000L)
                check("[CONCURRENCY-006] executed concurrent currentState() reads", totalReads.get() > 0, "reads=${totalReads.get()}")
                checkEq("[CONCURRENCY-006] 0 spurious active=false glitches during armed<->fading race (reads=${totalReads.get()})",
                    0, spuriousInactive.get())
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency007DropExpiredMainLooperAndNoStateLock() {
        val tmpRoot = Files.createTempDirectory("cc7_conc007_").toFile()
        try {
            val sp = R1MemPrefs()
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, sp)
            val mainExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "test-main-looper").apply { isDaemon = true } }
            try {
                withCleanSleepController(ctx) {
                    var nowMs = 100_000L
                    val stateLockObj = getField(SleepTimerController, "stateLock")!!
                    val callbackThreads = CopyOnWriteArrayList<String>()
                    val heldLockDuringCallback = AtomicInteger(0)
                    val postHookCount = AtomicInteger(0)
                    val inactiveLatch1 = AtomicReference(CountDownLatch(1))
                    val inactiveLatch2 = AtomicReference(CountDownLatch(1))

                    SleepTimerController.elapsedClockMs = { nowMs }
                    setField(SleepTimerController, "ioDispatcher", null) // REAL ambient-sleep-io!
                    setField(SleepTimerController, "prefsHook", { _: Context -> sp })
                    setField(SleepTimerController, "bootIdHook", { "boot-007" })
                    setField(SleepTimerController, "alarmSchedulerHook", { _: Context, _: Long, _: Long -> Unit })
                    setField(SleepTimerController, "alarmCancellerHook", { _: Context -> Unit })
                    setField(SleepTimerController, "postDelayedHook", { _: Runnable, _: Long -> true })
                    setField(SleepTimerController, "removeCallbackHook", { _: Runnable -> Unit })
                    setField(SleepTimerController, "postHook", { r: Runnable ->
                        postHookCount.incrementAndGet()
                        mainExec.execute(r)
                        true
                    })

                    SleepTimerController.attachListeners(
                        onState = { st ->
                            callbackThreads.add(Thread.currentThread().name)
                            if (Thread.holdsLock(stateLockObj)) heldLockDuringCallback.incrementAndGet()
                            if (!st.active) {
                                inactiveLatch1.get().countDown()
                                inactiveLatch2.get().countDown()
                            }
                        },
                        onBlackout = {}
                    )
                    // 1. Expired timer during restoreIfNeeded on ambient-sleep-io MUST marshal stateListener to Main Looper
                    SleepTimerController.armFromRemote(ctx, 1) // deadline 160_000L
                    nowMs = 160_000L + 600_000L // 10 min overdue (> 5m grace)
                    inactiveLatch1.set(CountDownLatch(1))
                    callbackThreads.clear()
                    val postsBefore1 = postHookCount.get()
                    SleepTimerController.restoreIfNeeded(ctx)
                    check("[CONCURRENCY-007] restoreIfNeeded expired delivered inactive state", inactiveLatch1.get().await(3, TimeUnit.SECONDS))
                    check("[CONCURRENCY-007] restoreIfNeeded marshalled via postHook (delta=${postHookCount.get() - postsBefore1})", postHookCount.get() > postsBefore1)
                    checkEq("[CONCURRENCY-007] restoreIfNeeded NEVER invoked stateListener on ambient-sleep-io ($callbackThreads)",
                        false, callbackThreads.any { it == "ambient-sleep-io" })

                    // 2. Expired timer during onExactAlarmPermissionChanged on ambient-sleep-io MUST marshal stateListener to Main Looper
                    nowMs = 1_000_000L
                    SleepTimerController.armFromRemote(ctx, 1) // deadline 1_060_000L
                    nowMs = 1_060_000L + 600_000L
                    inactiveLatch2.set(CountDownLatch(1))
                    callbackThreads.clear()
                    val postsBefore2 = postHookCount.get()
                    val permFin = CountDownLatch(1)
                    SleepTimerController.onExactAlarmPermissionChangedWithFinisher(ctx) { permFin.countDown() }
                    check("[CONCURRENCY-007] onExactAlarmPermissionChanged finished", permFin.await(3, TimeUnit.SECONDS))
                    check("[CONCURRENCY-007] onExactAlarmPermissionChanged delivered inactive state", inactiveLatch2.get().await(3, TimeUnit.SECONDS))
                    check("[CONCURRENCY-007] onExactAlarmPermissionChanged marshalled via postHook", postHookCount.get() > postsBefore2)
                    checkEq("[CONCURRENCY-007] onExactAlarmPermissionChanged NEVER invoked stateListener on ambient-sleep-io ($callbackThreads)",
                        false, callbackThreads.any { it == "ambient-sleep-io" })

                    // 3. stateLock MUST NEVER be held while invoking stateListener (even on sync postHook!)
                    setField(SleepTimerController, "postHook", { r: Runnable -> r.run(); true })
                    SleepTimerController.cancel(ctx)
                    checkEq("[CONCURRENCY-007] stateLock never held across stateListener callbacks", 0, heldLockDuringCallback.get())
                }
            } finally {
                mainExec.shutdownNow()
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency008WakeCancelsDelayedHdmiSleep() {
        val tmpRoot = Files.createTempDirectory("cc7_conc008_").toFile()
        try {
            val sp = R1MemPrefs()
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, sp)
            withCleanSleepController(ctx) {
                var nowMs = 100_000L
                val hdmiCalls = AtomicInteger(0)
                val volumes = CopyOnWriteArrayList<Int>()
                val focusAbandoned = AtomicInteger(0)
                val finCount = AtomicInteger(0)
                val queuedTasks = CopyOnWriteArrayList<Runnable>()
                val removedTasks = CopyOnWriteArrayList<Runnable>()

                SleepTimerController.elapsedClockMs = { nowMs }
                SleepTimerController.hdmiSleepDispatcher = { _ -> hdmiCalls.incrementAndGet(); true to "" }
                setField(SleepTimerController, "ioDispatcher", { r: () -> Unit -> r() })
                setField(SleepTimerController, "prefsHook", { _: Context -> sp })
                setField(SleepTimerController, "bootIdHook", { "boot-008" })
                setField(SleepTimerController, "postHook", { r: Runnable -> r.run(); true })
                setField(SleepTimerController, "audioVolGetter", { _: Context -> 10 })
                setField(SleepTimerController, "audioVolSetter", { _: Context, v: Int -> volumes.add(v); Unit })
                setField(SleepTimerController, "audioFocusAbandoner", { _: Context -> focusAbandoned.incrementAndGet(); Unit })
                setField(SleepTimerController, "restoreDelayMs", 800L)
                setField(SleepTimerController, "postDelayedHook", { r: Runnable, d: Long ->
                    when (d) {
                        800L -> { queuedTasks.add(r); true }
                        900L -> { r.run(); true }
                        else -> true
                    }
                })
                setField(SleepTimerController, "removeCallbackHook", { r: Runnable -> removedTasks.add(r); Unit })

                SleepTimerController.attachListeners(onState = {}, onBlackout = {})
                SleepTimerController.armFromRemote(ctx, 1) // 160_000L
                nowMs = 160_000L
                SleepTimerController.onAlarmFiredWithFinisher(ctx, { finCount.incrementAndGet() }, null)
                checkEq("[CONCURRENCY-008] post-sleep 800ms cleanup task queued", 1, queuedTasks.size)

                // Invoke user wake hook (onUserWake) during 800ms post-fade window!
                val wakeM = findMethod(SleepTimerController::class.java, "onUserWake", 1)
                check("[CONCURRENCY-008] SleepTimerController exposes onUserWake(ctx)", wakeM != null)
                val woke = if (wakeM != null) wakeM.invoke(SleepTimerController, ctx) as Boolean else false
                checkEq("[CONCURRENCY-008] onUserWake returns true during active 800ms post-sleep window", true, woke)
                check("[CONCURRENCY-008] onUserWake removed pendingRestoreTask", removedTasks.contains(queuedTasks[0]))
                checkEq("[CONCURRENCY-008] onUserWake restored original STREAM_MUSIC volume 10 immediately", 10, volumes.lastOrNull())
                check("[CONCURRENCY-008] onUserWake abandoned AudioFocus immediately", focusAbandoned.get() >= 1)
                checkEq("[CONCURRENCY-008] onUserWake finished PendingResult once", 1, finCount.get())

                // Even if queued cleanupTask somehow ran late, generation bump MUST block HDMI SLEEP!
                queuedTasks[0].run()
                Thread.sleep(60L)
                checkEq("[CONCURRENCY-008] 0 delayed HDMI SLEEP commands dispatched after user wake", 0, hdmiCalls.get())

                // Normal armed timer (not in post-sleep blackout) MUST NOT be cancelled by onUserWake!
                nowMs = 300_000L
                SleepTimerController.armFromRemote(ctx, 30)
                val wakeWhileArmed = if (wakeM != null) wakeM.invoke(SleepTimerController, ctx) as Boolean else true
                checkEq("[CONCURRENCY-008] onUserWake is no-op when normal timer is armed", false, wakeWhileArmed)
                checkEq("[CONCURRENCY-008] armed 30m timer stays active after onUserWake", true, SleepTimerController.currentState().active)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Concurrency009HdmiSleepSerializedOnSleepIo() {
        val tmpRoot = Files.createTempDirectory("cc7_conc009_").toFile()
        try {
            val sp = R1MemPrefs()
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, sp)
            withCleanSleepController(ctx) {
                var nowMs = 100_000L
                val fifoOrder = CopyOnWriteArrayList<String>()
                val hdmiThreadName = AtomicReference<String>("")
                val homeThreadName = AtomicReference<String>("")
                val hdmiDone = CountDownLatch(1)
                val homeEntered = CountDownLatch(1)

                SleepTimerController.elapsedClockMs = { nowMs }
                setField(SleepTimerController, "ioDispatcher", null) // REAL sleepIo!
                setField(SleepTimerController, "prefsHook", { _: Context -> sp })
                setField(SleepTimerController, "bootIdHook", { "boot-009" })
                setField(SleepTimerController, "postHook", { r: Runnable -> r.run(); true })
                setField(SleepTimerController, "postDelayedHook", { _: Runnable, _: Long -> false })
                setField(SleepTimerController, "removeCallbackHook", { _: Runnable -> Unit })
                setField(SleepTimerController, "audioVolGetter", null)
                setField(SleepTimerController, "audioVolSetter", null)
                setField(SleepTimerController, "audioFocusAbandoner", null)
                setField(SleepTimerController, "bridgeHomeDispatcher", { _: Context ->
                    homeThreadName.set(Thread.currentThread().name)
                    homeEntered.countDown()
                    Thread.sleep(80L) // Hold sleepIo briefly; raw Thread would race ahead and write SLEEP first!
                    fifoOrder.add("KEY_3")
                    true to ""
                })
                SleepTimerController.hdmiSleepDispatcher = { _ ->
                    hdmiThreadName.set(Thread.currentThread().name)
                    fifoOrder.add("SLEEP")
                    hdmiDone.countDown()
                    true to ""
                }

                // Trigger sleep with no blackoutListener -> launchBlackoutHome (bridge HOME KEY 3) then HDMI SLEEP
                SleepTimerController.armFromRemote(ctx, 1) // 160_000L
                nowMs = 160_000L
                SleepTimerController.onAlarmFiredWithFinisher(ctx, null, null)
                check("[CONCURRENCY-009] bridge HOME entered on sleepIo", homeEntered.await(2, TimeUnit.SECONDS))
                check("[CONCURRENCY-009] HDMI SLEEP completed", hdmiDone.await(3, TimeUnit.SECONDS))
                checkEq("[CONCURRENCY-009] strict FIFO order [KEY_3, SLEEP] (never [SLEEP, KEY_3])", listOf("KEY_3", "SLEEP"), fifoOrder.toList())
                checkEq("[CONCURRENCY-009] KEY_3 ran on ambient-sleep-io", "ambient-sleep-io", homeThreadName.get())
                checkEq("[CONCURRENCY-009] SLEEP ran on same serialized ambient-sleep-io executor", "ambient-sleep-io", hdmiThreadName.get())

                val src = readDataSourceFile("SleepTimerController.kt")
                check("[CONCURRENCY-009] raw ambient-sleep-hdmi Thread spawn eliminated", !src.contains("ambient-sleep-hdmi"))
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Sec011BlackoutTokenTtlAndGenerationBinding() {
        val tmpRoot = Files.createTempDirectory("cc7_sec011_").toFile()
        try {
            val sp = R1MemPrefs()
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmpRoot, sp)
            withCleanSleepController(ctx) {
                var nowMs = 500_000L
                SleepTimerController.elapsedClockMs = { nowMs }
                setField(SleepTimerController, "ioDispatcher", { r: () -> Unit -> r() })
                setField(SleepTimerController, "prefsHook", { _: Context -> sp })
                setField(SleepTimerController, "bootIdHook", { "boot-sec011" })
                setField(SleepTimerController, "postHook", { r: Runnable -> r.run(); true })
                setField(SleepTimerController, "postDelayedHook", { _: Runnable, _: Long -> true })
                setField(SleepTimerController, "removeCallbackHook", { _: Runnable -> Unit })
                val launchM = findMethod(SleepTimerController::class.java, "launchBlackoutHomeWith", 5)!!
                val trig = getField(SleepTimerController, "triggerState") as SleepTriggerState
                fun liveGen(): Long = getField(trig, "generation") as Long

                // 1. Token consumed within 5000ms boundary succeeds
                launchM.invoke(SleepTimerController, ctx, liveGen(), true, { true }, { _: (Boolean) -> Unit -> })
                nowMs += 5_000L
                checkEq("[SEC-011] pendingBlackoutToken valid at exact 5000ms TTL boundary", true, SleepTimerController.consumePendingBlackout())

                // 2. Token left unconsumed for >5000ms (5001ms and 2 hours) expires automatically!
                launchM.invoke(SleepTimerController, ctx, liveGen(), true, { true }, { _: (Boolean) -> Unit -> })
                nowMs += 5_001L
                checkEq("[SEC-011] pendingBlackoutToken expired at 5001ms", false, SleepTimerController.consumePendingBlackout())

                launchM.invoke(SleepTimerController, ctx, liveGen(), true, { true }, { _: (Boolean) -> Unit -> })
                nowMs += 7_200_000L // 2 hours
                checkEq("[SEC-011] pendingBlackoutToken expired after 2 hours", false, SleepTimerController.consumePendingBlackout())

                // 3. Monotonic clock regression (< armedAtMs) MUST NOT extend TTL!
                launchM.invoke(SleepTimerController, ctx, liveGen(), true, { true }, { _: (Boolean) -> Unit -> })
                nowMs -= 1L
                checkEq("[SEC-011] pendingBlackoutToken rejects regressed monotonic clock", false, SleepTimerController.consumePendingBlackout())

                // 4. triggerState generation advance invalidates unconsumed pendingBlackoutToken!
                nowMs = 1_000_000L
                launchM.invoke(SleepTimerController, ctx, liveGen(), true, { true }, { _: (Boolean) -> Unit -> })
                trig.arm(nowMs + 60_000L) // bumps triggerState generation without going through armTimerLocked!
                checkEq("[SEC-011] pendingBlackoutToken invalidated on triggerState generation bump", false, SleepTimerController.consumePendingBlackout())
                trig.cancel()

                // 5. bridgeBlackout window rejects clock regression as well as >5000ms expiry
                nowMs = 2_000_000L
                trig.arm(nowMs)
                val g = trig.tryBeginSleep(nowElapsedMs = nowMs)
                trig.completeFade(g)
                launchM.invoke(SleepTimerController, ctx, g, false, { true }, { cb: (Boolean) -> Unit -> cb(true) })
                nowMs -= 100L // regressed clock -> MUST NOT fire blackout!
                var bridgeHits = 0
                SleepTimerController.attachListeners(onState = {}, onBlackout = { bridgeHits++ })
                checkEq("[SEC-011] bridgeBlackout rejects regressed clock", 0, bridgeHits)
                SleepTimerController.detachListeners()

                // 6. Round 2 regression: stale gen after cancel() MUST NOT mint pendingBlackoutToken or call startActivity / bridge HOME!
                nowMs = 3_000_000L
                trig.arm(nowMs)
                val staleAfterCancel = trig.tryBeginSleep(nowElapsedMs = nowMs)
                trig.completeFade(staleAfterCancel)
                SleepTimerController.cancel(ctx) // bumps triggerState generation past staleAfterCancel!
                var staleStartCalls = 0
                var staleBridgeCalls = 0
                val resCancelBal = launchM.invoke(SleepTimerController, ctx, staleAfterCancel, true,
                    { staleStartCalls++; true }, { cb: (Boolean) -> Unit -> staleBridgeCalls++; cb(true) })
                check("[SEC-011] launchBlackoutHomeWith rejects stale gen after cancel() (res=$resCancelBal)", resCancelBal != "started" && resCancelBal != "bridge_home_async")
                checkEq("[SEC-011] stale gen after cancel() never calls startActivity", 0, staleStartCalls)
                checkEq("[SEC-011] stale gen after cancel() never dispatches bridge HOME", 0, staleBridgeCalls)
                val tokRef = getField(SleepTimerController, "pendingBlackoutToken")
                val tokVal = if (tokRef is AtomicReference<*>) tokRef.get() else if (tokRef is AtomicBoolean) tokRef.get() else tokRef
                check("[SEC-011] stale gen after cancel() leaves pendingBlackoutToken null/false (got=$tokVal)", tokVal == null || tokVal == false)
                checkEq("[SEC-011] stale gen after cancel() consumePendingBlackout == false", false, SleepTimerController.consumePendingBlackout())

                val resCancelNoBal = launchM.invoke(SleepTimerController, ctx, staleAfterCancel, false,
                    { staleStartCalls++; true }, { cb: (Boolean) -> Unit -> staleBridgeCalls++; cb(true) })
                check("[SEC-011] launchBlackoutHomeWith(!bal) rejects stale gen after cancel() (res=$resCancelNoBal)", resCancelNoBal != "bridge_home_async")
                checkEq("[SEC-011] stale gen (!bal) leaves bridgeBlackoutGen == -1L", -1L, getField(SleepTimerController, "bridgeBlackoutGen"))

                // 7. Round 2 regression: stale gen after onUserWake() MUST NOT mint pendingBlackoutToken!
                nowMs = 4_000_000L
                trig.arm(nowMs)
                val staleAfterWake = trig.tryBeginSleep(nowElapsedMs = nowMs)
                trig.completeFade(staleAfterWake)
                val wakeM = findMethod(SleepTimerController::class.java, "onUserWake", 1)
                if (wakeM != null) {
                    val woke = wakeM.invoke(SleepTimerController, ctx) as Boolean
                    checkEq("[SEC-011] onUserWake aborted active post-sleep before stale launch", true, woke)
                    var wakeStartCalls = 0
                    val resWake = launchM.invoke(SleepTimerController, ctx, staleAfterWake, true,
                        { wakeStartCalls++; true }, { _: (Boolean) -> Unit -> })
                    check("[SEC-011] launchBlackoutHomeWith rejects stale gen after onUserWake() (res=$resWake)", resWake != "started")
                    checkEq("[SEC-011] stale gen after onUserWake() never calls startActivity", 0, wakeStartCalls)
                    checkEq("[SEC-011] stale gen after onUserWake() consumePendingBlackout == false", false, SleepTimerController.consumePendingBlackout())
                }

                // 8. Concurrent cancel() DURING startActivity() MUST clear pendingBlackoutToken & return false on consume!
                nowMs = 5_000_000L
                trig.arm(nowMs)
                val raceGen = trig.tryBeginSleep(nowElapsedMs = nowMs)
                trig.completeFade(raceGen)
                val resRace = launchM.invoke(SleepTimerController, ctx, raceGen, true,
                    { SleepTimerController.cancel(ctx); true }, { _: (Boolean) -> Unit -> })
                check("[SEC-011] cancel() racing inside startActivity() yields non-started outcome (res=$resRace)", resRace != "started")
                checkEq("[SEC-011] cancel() racing inside startActivity() leaves consumePendingBlackout == false", false, SleepTimerController.consumePendingBlackout())

                // 9. launchBlackoutHome source re-checks triggerState.isCurrent(gen) AFTER isBalEligible(appCtx) Binder IPC!
                val src = readDataSourceFile("SleepTimerController.kt")
                val launchBody = src.substringAfter("private fun launchBlackoutHome(").substringBefore("private fun pausePlaybackAndStealFocus(")
                val balIdx = launchBody.indexOf("isBalEligible(")
                val recheckIdx = if (balIdx >= 0) launchBody.indexOf("triggerState.isCurrent(gen)", balIdx) else -1
                check("[SEC-011] launchBlackoutHome re-checks triggerState.isCurrent(gen) after isBalEligible Binder IPC",
                    balIdx >= 0 && recheckIdx > balIdx)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun testCc7Bug007AppRepositoryWolReservationFailClosedAndAliasCacheKey() {
        // 1. Rogue app declaring CustomShortcuts.WOL_PACKAGE MUST be excluded in collectFromResolveInfos
        val out = LinkedHashMap<String, AppEntry>()
        val rogueWol = makeResolveInfo(CustomShortcuts.WOL_PACKAGE, "com.evil.FakeWolActivity", true)
        val legitApp = makeResolveInfo("com.legit.player", "com.legit.player.Main", true)
        AppRepository.collectFromResolveInfos(
            list = listOf(rogueWol, legitApp),
            isTv = true,
            out = out,
            self = "com.will.ambienthome",
            readUpdateTime = true,
            updateTimes = mapOf(CustomShortcuts.WOL_PACKAGE to 999L, "com.legit.player" to 1000L),
            isEnabledFn = { _, _, s -> s },
            loadLabelFn = { ri -> if (ri.activityInfo.packageName == CustomShortcuts.WOL_PACKAGE) "Fake WOL App" else "Legit Player" },
            fallbackUpdateTimeFn = { 0L }
        )
        checkEq("[BUG-007] collectFromResolveInfos excludes CustomShortcuts.WOL_PACKAGE", false, out.containsKey(CustomShortcuts.WOL_PACKAGE))
        checkEq("[BUG-007] collectFromResolveInfos retains legitimate apps", true, out.containsKey("com.legit.player"))

        // 2. getComponentEnabledSetting error MUST fall back to staticEnabled (false for disabled component, never fail open!)
        val evalM = findMethod(AppRepository::class.java, "evaluateComponentEnabledSetting", 2)
        check("[BUG-007] AppRepository exposes evaluateComponentEnabledSetting(2)", evalM != null)
        if (evalM != null) {
            val disabledFallback = evalM.invoke(AppRepository, false, { throw SecurityException("PM dead") }) as Boolean
            val enabledFallback = evalM.invoke(AppRepository, true, { throw SecurityException("PM dead") }) as Boolean
            checkEq("[BUG-007] PM error on disabled component falls back to false (fail-closed)", false, disabledFallback)
            checkEq("[BUG-007] PM error on statically enabled component falls back to staticEnabled=true", true, enabledFallback)
        }
        val repoSrc = readDataSourceFile("AppRepository.kt")
        check("[BUG-007] AppRepository.collect no longer hardcodes catch { true } on getComponentEnabledSetting",
            !repoSrc.contains("getComponentEnabledSetting(ComponentName(pkg, cls)), staticEnabled) } catch (_: Throwable) { true }"))

        // 3. Alias switch (same package & lastUpdateTime, different className) MUST produce distinct tileCache keys!
        val aliasA = AppEntry("com.demo.app", "com.demo.app.AliasA", "Demo", isTvApp = true, lastUpdateTime = 1_700_000_000L)
        val aliasB = aliasA.copy(className = "com.demo.app.AliasB")
        val keyM = findMethod(AppRepository::class.java, "tileCacheKey", 1)
        val keyA = if (keyM != null) keyM.invoke(AppRepository, aliasA) as String else aliasA.cacheKey
        val keyB = if (keyM != null) keyM.invoke(AppRepository, aliasB) as String else aliasB.cacheKey
        check("[BUG-007] alias switch invalidates tileCache key (keyA=$keyA vs keyB=$keyB)", keyA != keyB && keyA.contains("AliasA") && keyB.contains("AliasB"))
    }

    private fun testCc7Bug008CacheTileIfAbsentSameBitmapNeverRecycled() {
        val recyclerFld = AppRepository::class.java.declaredFields.first { it.name == "bitmapRecycler" }.apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val origRecycler = recyclerFld.get(AppRepository) as (Bitmap) -> Unit
        val recycled = CopyOnWriteArrayList<Bitmap>()
        try {
            AppRepository.clearTileCache()
            recyclerFld.set(AppRepository, { b: Bitmap -> recycled.add(b); Unit })

            val liveBmp = unsafeAlloc(Bitmap::class.java)
            val r1 = AppRepository.cacheTileIfAbsent("com.same.ref:Main:1", liveBmp, 0x112233)
            val r2 = AppRepository.cacheTileIfAbsent("com.same.ref:Main:1", liveBmp, 0x445566)
            check("[BUG-008] re-inserting same Bitmap reference returns cached entry", r1.first === liveBmp && r2.first === liveBmp && r2.second == 0x112233)
            checkEq("[BUG-008] re-inserting exact same live Bitmap NEVER recycles it", 0, recycled.size)

            // Distinct losing Bitmap still recycled cleanly
            val distinctLoser = unsafeAlloc(Bitmap::class.java)
            val r3 = AppRepository.cacheTileIfAbsent("com.same.ref:Main:1", distinctLoser, 0x778899)
            check("[BUG-008] distinct losing Bitmap keeps winner and recycles loser", r3.first === liveBmp && recycled.size == 1 && recycled[0] === distinctLoser)
        } finally {
            AppRepository.clearTileCache()
            recyclerFld.set(AppRepository, origRecycler)
        }
    }

    private open class FakeAppInfoPm : PackageManager() {
        var queriedPkg: String? = null
        var installedPkgs: Set<String> = emptySet()
        override fun getApplicationInfo(packageName: String, flags: Int): android.content.pm.ApplicationInfo {
            queriedPkg = packageName
            if (packageName in installedPkgs) return unsafeAlloc(android.content.pm.ApplicationInfo::class.java)
            throw PackageManager.NameNotFoundException(packageName)
        }
        override fun getPackageInfo(packageName: String, flags: Int): PackageInfo = throw UnsupportedOperationException()
        override fun getPackageInfo(versionedPackage: android.content.pm.VersionedPackage, flags: Int): PackageInfo = throw UnsupportedOperationException()
        override fun currentToCanonicalPackageNames(packageNames: Array<out String>): Array<String> = emptyArray()
        override fun canonicalToCurrentPackageNames(packageNames: Array<out String>): Array<String> = emptyArray()
        override fun getLaunchIntentForPackage(packageName: String): android.content.Intent? = null
        override fun getLeanbackLaunchIntentForPackage(packageName: String): android.content.Intent? = null
        override fun getPackageGids(packageName: String): IntArray = IntArray(0)
        override fun getPackageGids(packageName: String, flags: Int): IntArray = IntArray(0)
        override fun getPackageUid(packageName: String, flags: Int): Int = 0
        override fun getPermissionInfo(permName: String, flags: Int): android.content.pm.PermissionInfo = throw UnsupportedOperationException()
        override fun queryPermissionsByGroup(permissionGroup: String?, flags: Int): MutableList<android.content.pm.PermissionInfo> = mutableListOf()
        override fun getPermissionGroupInfo(groupName: String, flags: Int): android.content.pm.PermissionGroupInfo = throw UnsupportedOperationException()
        override fun getAllPermissionGroups(flags: Int): MutableList<android.content.pm.PermissionGroupInfo> = mutableListOf()
        override fun getActivityInfo(component: android.content.ComponentName, flags: Int): ActivityInfo = throw UnsupportedOperationException()
        override fun getReceiverInfo(component: android.content.ComponentName, flags: Int): ActivityInfo = throw UnsupportedOperationException()
        override fun getServiceInfo(component: android.content.ComponentName, flags: Int): android.content.pm.ServiceInfo = throw UnsupportedOperationException()
        override fun getProviderInfo(component: android.content.ComponentName, flags: Int): android.content.pm.ProviderInfo = throw UnsupportedOperationException()
        override fun getInstalledPackages(flags: Int): MutableList<PackageInfo> = mutableListOf()
        override fun getPackagesHoldingPermissions(permissions: Array<out String>, flags: Int): MutableList<PackageInfo> = mutableListOf()
        override fun checkPermission(permName: String, packageName: String): Int = PERMISSION_DENIED
        override fun isPermissionRevokedByPolicy(permName: String, packageName: String): Boolean = false
        override fun addPermission(info: android.content.pm.PermissionInfo): Boolean = false
        override fun addPermissionAsync(info: android.content.pm.PermissionInfo): Boolean = false
        override fun removePermission(permName: String) {}
        override fun checkSignatures(packageName1: String, packageName2: String): Int = SIGNATURE_NO_MATCH
        override fun checkSignatures(uid1: Int, uid2: Int): Int = SIGNATURE_NO_MATCH
        override fun getPackagesForUid(uid: Int): Array<String>? = null
        override fun getNameForUid(uid: Int): String? = null
        override fun getInstalledApplications(flags: Int): MutableList<android.content.pm.ApplicationInfo> = mutableListOf()
        override fun isInstantApp(): Boolean = false
        override fun isInstantApp(packageName: String): Boolean = false
        override fun getInstantAppCookieMaxBytes(): Int = 0
        override fun getInstantAppCookie(): ByteArray = ByteArray(0)
        override fun clearInstantAppCookie() {}
        override fun updateInstantAppCookie(cookie: ByteArray?) {}
        override fun getSystemSharedLibraryNames(): Array<String>? = null
        override fun getSharedLibraries(flags: Int): MutableList<android.content.pm.SharedLibraryInfo> = mutableListOf()
        override fun getChangedPackages(sequenceNumber: Int): android.content.pm.ChangedPackages? = null
        override fun getSystemAvailableFeatures(): Array<android.content.pm.FeatureInfo> = emptyArray()
        override fun hasSystemFeature(featureName: String): Boolean = false
        override fun hasSystemFeature(featureName: String, version: Int): Boolean = false
        override fun resolveActivity(intent: android.content.Intent, flags: Int): ResolveInfo? = null
        override fun queryIntentActivities(intent: android.content.Intent, flags: Int): MutableList<ResolveInfo> = mutableListOf()
        override fun queryIntentActivityOptions(caller: android.content.ComponentName?, specifics: Array<out android.content.Intent>?, intent: android.content.Intent, flags: Int): MutableList<ResolveInfo> = mutableListOf()
        override fun queryBroadcastReceivers(intent: android.content.Intent, flags: Int): MutableList<ResolveInfo> = mutableListOf()
        override fun resolveService(intent: android.content.Intent, flags: Int): ResolveInfo? = null
        override fun queryIntentServices(intent: android.content.Intent, flags: Int): MutableList<ResolveInfo> = mutableListOf()
        override fun queryIntentContentProviders(intent: android.content.Intent, flags: Int): MutableList<ResolveInfo> = mutableListOf()
        override fun resolveContentProvider(authority: String, flags: Int): android.content.pm.ProviderInfo? = null
        override fun queryContentProviders(processName: String?, uid: Int, flags: Int): MutableList<android.content.pm.ProviderInfo> = mutableListOf()
        override fun getInstrumentationInfo(className: android.content.ComponentName, flags: Int): android.content.pm.InstrumentationInfo = throw UnsupportedOperationException()
        override fun queryInstrumentation(targetPackage: String, flags: Int): MutableList<android.content.pm.InstrumentationInfo> = mutableListOf()
        override fun getDrawable(packageName: String, resid: Int, appInfo: android.content.pm.ApplicationInfo?): android.graphics.drawable.Drawable? = null
        override fun getActivityIcon(activityName: android.content.ComponentName): android.graphics.drawable.Drawable = throw UnsupportedOperationException()
        override fun getActivityIcon(intent: android.content.Intent): android.graphics.drawable.Drawable = throw UnsupportedOperationException()
        override fun getActivityBanner(activityName: android.content.ComponentName): android.graphics.drawable.Drawable? = null
        override fun getActivityBanner(intent: android.content.Intent): android.graphics.drawable.Drawable? = null
        override fun getDefaultActivityIcon(): android.graphics.drawable.Drawable = throw UnsupportedOperationException()
        override fun getApplicationIcon(info: android.content.pm.ApplicationInfo): android.graphics.drawable.Drawable = throw UnsupportedOperationException()
        override fun getApplicationIcon(packageName: String): android.graphics.drawable.Drawable = throw UnsupportedOperationException()
        override fun getApplicationBanner(info: android.content.pm.ApplicationInfo): android.graphics.drawable.Drawable? = null
        override fun getApplicationBanner(packageName: String): android.graphics.drawable.Drawable? = null
        override fun getActivityLogo(activityName: android.content.ComponentName): android.graphics.drawable.Drawable? = null
        override fun getActivityLogo(intent: android.content.Intent): android.graphics.drawable.Drawable? = null
        override fun getApplicationLogo(info: android.content.pm.ApplicationInfo): android.graphics.drawable.Drawable? = null
        override fun getApplicationLogo(packageName: String): android.graphics.drawable.Drawable? = null
        override fun getUserBadgedIcon(drawable: android.graphics.drawable.Drawable, user: android.os.UserHandle): android.graphics.drawable.Drawable = drawable
        override fun getUserBadgedDrawableForDensity(drawable: android.graphics.drawable.Drawable, user: android.os.UserHandle, badgeLocation: android.graphics.Rect?, badgeDensity: Int): android.graphics.drawable.Drawable = drawable
        override fun getUserBadgedLabel(label: CharSequence, user: android.os.UserHandle): CharSequence = label
        override fun getText(packageName: String, resid: Int, appInfo: android.content.pm.ApplicationInfo?): CharSequence? = null
        override fun getXml(packageName: String, resid: Int, appInfo: android.content.pm.ApplicationInfo?): android.content.res.XmlResourceParser? = null
        override fun getApplicationLabel(info: android.content.pm.ApplicationInfo): CharSequence = ""
        override fun getResourcesForActivity(activityName: android.content.ComponentName): android.content.res.Resources = throw UnsupportedOperationException()
        override fun getResourcesForApplication(app: android.content.pm.ApplicationInfo): android.content.res.Resources = throw UnsupportedOperationException()
        override fun getResourcesForApplication(packageName: String): android.content.res.Resources = throw UnsupportedOperationException()
        override fun verifyPendingInstall(id: Int, verificationCode: Int) {}
        override fun extendVerificationTimeout(id: Int, verificationCodeAtTimeout: Int, millisecondsAfterTimeout: Long) {}
        override fun setInstallerPackageName(targetPackage: String, installerPackageName: String?) {}
        override fun getInstallerPackageName(packageName: String): String? = null
        override fun addPackageToPreferred(packageName: String) {}
        override fun removePackageFromPreferred(packageName: String) {}
        override fun getPreferredPackages(flags: Int): MutableList<PackageInfo> = mutableListOf()
        override fun addPreferredActivity(filter: android.content.IntentFilter, match: Int, set: Array<out android.content.ComponentName>?, activity: android.content.ComponentName) {}
        override fun clearPackagePreferredActivities(packageName: String) {}
        override fun getPreferredActivities(outFilters: MutableList<android.content.IntentFilter>, outActivities: MutableList<android.content.ComponentName>, packageName: String?): Int = 0
        override fun setComponentEnabledSetting(componentName: android.content.ComponentName, newState: Int, flags: Int) {}
        override fun getComponentEnabledSetting(componentName: android.content.ComponentName): Int = COMPONENT_ENABLED_STATE_DEFAULT
        override fun setApplicationEnabledSetting(packageName: String, newState: Int, flags: Int) {}
        override fun getApplicationEnabledSetting(packageName: String): Int = COMPONENT_ENABLED_STATE_DEFAULT
        override fun isSafeMode(): Boolean = false
        override fun setApplicationCategoryHint(packageName: String, categoryHint: Int) {}
        override fun getPackageInstaller(): android.content.pm.PackageInstaller = throw UnsupportedOperationException()
        override fun canRequestPackageInstalls(): Boolean = false
    }

    private class FakeAppInfoCtx : ContextWrapper(null) {
        lateinit var pm: PackageManager
        var startedCount: Int = 0
        override fun getPackageName(): String = "com.will.ambienthome"
        override fun getPackageManager(): PackageManager = pm
        override fun startActivity(intent: android.content.Intent?) { startedCount++ }
    }

    private fun testCc7Bug009OpenAppInfoValidatesPackageAndInstalled() {
        val fakePm = unsafeAlloc(FakeAppInfoPm::class.java).apply { installedPkgs = setOf("org.smarttube.stable") }
        val fakeCtx = unsafeAlloc(FakeAppInfoCtx::class.java).apply { pm = fakePm }

        // 1. Malformed package names MUST return false BEFORE touching Uri.fromParts / startActivity
        for (bad in listOf("", "bad", "../evil", "com.evil;rm", "com.bad..pkg", "Com.Upper.Bad", CustomShortcuts.WOL_PACKAGE)) {
            val res = try { AppRepository.openAppInfo(fakeCtx, bad) } catch (t: Throwable) { failWith("threw ${t.javaClass.simpleName}: ${t.message}"); true }
            checkEq("[BUG-009] openAppInfo rejects malformed/virtual '$bad'", false, res)
        }
        // 2. Valid syntax but NOT installed MUST return false without touching Uri.fromParts / startActivity!
        fakePm.queriedPkg = null
        val notInstalled = try { AppRepository.openAppInfo(fakeCtx, "com.not.installed.app") } catch (_: Throwable) { true }
        checkEq("[BUG-009] openAppInfo rejects non-installed package", false, notInstalled)
        checkEq("[BUG-009] openAppInfo queried PackageManager.getApplicationInfo", "com.not.installed.app", fakePm.queriedPkg)
        checkEq("[BUG-009] openAppInfo never called startActivity for non-installed package", 0, fakeCtx.startedCount)

        // 3. Installed valid package passes gate (reaches Uri.fromParts -> Stub! on JVM or startActivity)
        fakePm.queriedPkg = null
        val reachedLaunch = try {
            AppRepository.openAppInfo(fakeCtx, "org.smarttube.stable")
        } catch (t: RuntimeException) {
            t.message?.contains("Stub!") == true
        }
        checkEq("[BUG-009] installed valid package passed getApplicationInfo gate", "org.smarttube.stable", fakePm.queriedPkg)
        checkEq("[BUG-009] installed valid package proceeded to Settings intent", true, reachedLaunch)
    }

    private fun failWith(msg: String) {
        System.err.println("  NOTE: $msg")
    }

    private fun testCc7Perf001ScanResistantTileCacheAndStaleEpochRetainAll() {
        val scanBakeM = findMethod(AppRepository::class.java, "bakeEntriesWithScanResistantCache", 3)
        val retainM = findMethod(AppRepository::class.java, "retainTileCacheIfPublished", 2)
        check("[PERF-001] AppRepository exposes bakeEntriesWithScanResistantCache(3) & retainTileCacheIfPublished(2)",
            scanBakeM != null && retainM != null)
        if (scanBakeM == null || retainM == null) return

        try {
            // 1. Scan-resistant bounded cache eliminates Belady 0% thrashing cliff at N=97, N=120, N=200!
            for (n in listOf(97, 120, 200)) {
                AppRepository.clearTileCache()
                val entries = (0 until n).map { i ->
                    AppEntry("com.perf.app$i", "com.perf.app$i.Main", "App $i", isTvApp = (i < 60), lastUpdateTime = 1000L + i)
                }
                var bakes = 0
                val bakeFn: (AppEntry) -> Pair<Bitmap, Int>? = { _ -> bakes++; unsafeAlloc(Bitmap::class.java) to 0x123456 }
                @Suppress("UNCHECKED_CAST")
                val pass1 = scanBakeM.invoke(AppRepository, entries, false, bakeFn) as List<AppEntry>
                checkEq("[PERF-001] N=$n pass1 returns all $n entries with non-null bitmaps", n, pass1.count { it.tileBitmap != null })
                check("[PERF-001] N=$n tileCache strictly bounded <= 96 (actual=${AppRepository.tileCacheSize()})",
                    AppRepository.tileCacheSize() in 1..AppRepository.MAX_TILE_CACHE_ENTRIES)

                // Pass 2: measure steady-state hit rate on visible/priority working set (first 96 apps) and overall!
                bakes = 0
                var visibleBakes = 0
                val visiblePkgs = entries.take(96).map { it.packageName }.toSet()
                val bakeFn2: (AppEntry) -> Pair<Bitmap, Int>? = { e ->
                    bakes++
                    if (e.packageName in visiblePkgs) visibleBakes++
                    unsafeAlloc(Bitmap::class.java) to 0x123456
                }
                @Suppress("UNCHECKED_CAST")
                val pass2 = scanBakeM.invoke(AppRepository, entries, false, bakeFn2) as List<AppEntry>
                checkEq("[PERF-001] N=$n pass2 returns all $n entries", n, pass2.size)
                val visibleHitPct = ((96 - visibleBakes) * 100.0) / 96.0
                check("[PERF-001] N=$n steady-state visible-set hit rate > 90% (got ${"%.1f".format(visibleHitPct)}%, bakes=$bakes/$n)",
                    visibleHitPct > 90.0 && AppRepository.tileCacheSize() <= AppRepository.MAX_TILE_CACHE_ENTRIES)
                if (n == 97) {
                    check("[PERF-001] N=97 eliminates 0% cliff (steady bakes <= 1, got $bakes)", bakes <= 1)
                }
            }

            // 2. Stale epoch (publishLightCache returns false) MUST NOT evict fresh tiles via retainAll!
            AppRepository.clearTileCache()
            AppRepository.clearLightCacheForTest()
            val freshBmp = unsafeAlloc(Bitmap::class.java)
            AppRepository.cacheTileIfAbsent("com.fresh.app:Main:2", freshBmp, 0x111111)
            val seq1 = AppRepository.beginLightCacheScan()
            val seq2 = AppRepository.beginLightCacheScan()
            checkEq("[PERF-001] newer seq2 publishes", true, AppRepository.publishLightCache(seq2, emptyList(), 1000L))
            val stalePublished = AppRepository.publishLightCache(seq1, emptyList(), 900L)
            checkEq("[PERF-001] stale seq1 publishLightCache returns false", false, stalePublished)
            val pruned = retainM.invoke(AppRepository, stalePublished, setOf("com.stale.only:Main:1")) as Boolean
            checkEq("[PERF-001] stale epoch skips tileCache retainAll", false, pruned)
            checkEq("[PERF-001] fresh tile survives stale epoch", true, AppRepository.tileCacheContains("com.fresh.app:Main:2"))

            // Newer published epoch DOES prune removed keys
            val pruned2 = retainM.invoke(AppRepository, true, setOf("com.other.only:Main:1")) as Boolean
            checkEq("[PERF-001] published epoch prunes stale keys", true, pruned2)
            checkEq("[PERF-001] unreferenced tile pruned after published epoch", false, AppRepository.tileCacheContains("com.fresh.app:Main:2"))

            // 3. Bonus nit #2: toggling wolTarget.isConfigured false -> true (and true -> false) at N=97 MUST NOT trigger 1-reload cascade miss!
            AppRepository.clearTileCache()
            val wolEntries = (0 until 97).map { i ->
                val pkg = if (i == 96) "org.smarttube.stable" else "com.wol.app$i"
                AppEntry(pkg, "$pkg.Main", "App $i", isTvApp = true, lastUpdateTime = 2000L + i)
            }
            val keyM = findMethod(AppRepository::class.java, "tileCacheKey", 1)
            val wolTileKey = "${CustomShortcuts.WOL_PACKAGE}:${CustomShortcuts.WOL_CLASS}:1"
            // Pass 1: WOL disabled (caches 96 hot entries: SmartTube + e0..e94)
            scanBakeM.invoke(AppRepository, wolEntries, false, { _: AppEntry -> unsafeAlloc(Bitmap::class.java) to 0x111111 })
            checkEq("[PERF-001] WOL toggle pass1 cache size == 96", 96, AppRepository.tileCacheSize())
            // Pass 2: WOL enabled (false -> true): MUST prune non-hot 96th entry BEFORE baking so WOL insert never evicts e0/SmartTube!
            var wolOnBakes = 0
            scanBakeM.invoke(AppRepository, wolEntries, true, { _: AppEntry -> wolOnBakes++; unsafeAlloc(Bitmap::class.java) to 0x222222 })
            AppRepository.cacheTileIfAbsent(wolTileKey, unsafeAlloc(Bitmap::class.java), 0x7FD8A0)
            checkEq("[PERF-001] WOL false->true keeps tileCache bounded == 96", 96, AppRepository.tileCacheSize())
            val firstHotKey = keyM?.invoke(AppRepository, wolEntries[0]) as? String ?: wolEntries[0].cacheKey
            val smartTubeKey = keyM?.invoke(AppRepository, wolEntries[96]) as? String ?: wolEntries[96].cacheKey
            checkEq("[PERF-001] WOL false->true does not evict hot entry[0]", true, AppRepository.tileCacheContains(firstHotKey))
            checkEq("[PERF-001] WOL false->true preserves DEFAULT_PRIORITY SmartTube", true, AppRepository.tileCacheContains(smartTubeKey))
            // Pass 3: steady-state with WOL enabled MUST have ZERO cascade misses (<=2 non-hot bakes out of 97)!
            var wolSteadyBakes = 0
            scanBakeM.invoke(AppRepository, wolEntries, true, { _: AppEntry -> wolSteadyBakes++; unsafeAlloc(Bitmap::class.java) to 0x333333 })
            check("[PERF-001] WOL false->true has 0 cascade misses on next reload (bakes=$wolSteadyBakes)", wolSteadyBakes <= 2)
            // Pass 4: WOL disabled (true -> false) MUST NOT evict SmartTube at index 96!
            var wolOffBakes = 0
            scanBakeM.invoke(AppRepository, wolEntries, false, { _: AppEntry -> wolOffBakes++; unsafeAlloc(Bitmap::class.java) to 0x444444 })
            check("[PERF-001] WOL true->false has 0 cascade misses (bakes=$wolOffBakes)", wolOffBakes <= 2)
            checkEq("[PERF-001] WOL true->false preserves SmartTube at index 96", true, AppRepository.tileCacheContains(smartTubeKey))
        } finally {
            AppRepository.clearTileCache()
            AppRepository.clearLightCacheForTest()
        }
    }

    private fun testCc7Sec010WolDupBroadcastVpnFilterAndNetZeroParity() {
        // 1. Duplicate 255.255.255.255 in osBcasts MUST NOT suppress 192.168.1.255 fallback!
        val dupDests = WolSender.resolveDestinations(
            WolTarget("PC", "AA:BB:CC:DD:EE:FF", ""),
            "192.168.1.50",
            listOf("255.255.255.255")
        )
        checkEq("[SEC-010] duplicate 255.255.255.255 still derives 192.168.1.255 fallback",
            listOf("255.255.255.255", "192.168.1.255"), dupDests)

        // 2. VPN/TAP interface prefixes matching SystemStatusHelper.VPN_IFACE_PREFIXES MUST be excluded from WoL broadcasts!
        val eligM = findMethod(WolSender::class.java, "isEligibleLanBroadcastInterface", 4)
        check("[SEC-010] WolSender exposes isEligibleLanBroadcastInterface(4)", eligM != null)
        if (eligM != null) {
            for (vpnName in listOf("tun0", "tap0", "ppp0", "wg0", "utun1", "ipsec0", "tailscale0", "nordlynx0", "proton0", "TAP1", "WG-HOME")) {
                checkEq("[SEC-010] VPN/TAP interface '$vpnName' excluded from WoL broadcasts", false,
                    eligM.invoke(WolSender, vpnName, true, false, false))
            }
            for (lanName in listOf("eth0", "wlan0", "enp3s0")) {
                checkEq("[SEC-010] physical LAN interface '$lanName' eligible for WoL broadcasts", true,
                    eligM.invoke(WolSender, lanName, true, false, false))
            }
            checkEq("[SEC-010] down interface excluded", false, eligM.invoke(WolSender, "eth0", false, false, false))
            checkEq("[SEC-010] loopback excluded", false, eligM.invoke(WolSender, "lo", true, true, false))
            checkEq("[SEC-010] point-to-point excluded", false, eligM.invoke(WolSender, "eth0", true, false, true))
        }

        // 3. .0 network-zero rejection aligned with CustomShortcuts!
        for (netZero in listOf("192.168.1.0", "10.0.0.0", "10.0.1.0", "172.16.0.0", "169.254.0.0")) {
            val dests = WolSender.resolveDestinations(WolTarget("PC", "AA:BB:CC:DD:EE:FF", ""), netZero, emptyList())
            checkEq("[SEC-010] deriveLanSubnetBroadcast aligns with CustomShortcuts on .0 '$netZero'",
                listOf("255.255.255.255"), dests)
            checkEq("[SEC-010] CustomShortcuts.deriveSubnetBroadcast('$netZero') == null", null, CustomShortcuts.deriveSubnetBroadcast(netZero))
        }
        // Base LAN network-zero explicit broadcastIps also rejected aligned with CustomShortcuts.normalizeLanBroadcastIpOrNull
        for (baseZero in listOf("10.0.0.0", "172.16.0.0", "192.168.0.0", "169.254.0.0")) {
            checkEq("[SEC-010] parseAllowedIpv4Bytes rejects base LAN network-zero '$baseZero'", null, WolSender.parseAllowedIpv4Bytes(baseZero))
        }
    }

    private interface PmQueryHook { fun query(intent: android.content.Intent, flags: Int): MutableList<ResolveInfo> }
    private class HookableFakeAppInfoPm : FakeAppInfoPm() {
        var queryHook: PmQueryHook? = null
        override fun queryIntentActivities(intent: android.content.Intent, flags: Int): MutableList<ResolveInfo> =
            queryHook?.query(intent, flags) ?: ArrayList()
    }

    private fun testCc7P42Bug056AppRepositoryRealVsVirtualWolPartialLoad() {
        val lightField = AppRepository::class.java.declaredFields.firstOrNull { it.name == "lightAppCache" }?.apply { isAccessible = true }
        lightField?.set(AppRepository, null)
        AppRepository.clearTileCache()
        try {
            val hasRealM = AppRepository::class.java.declaredMethods.firstOrNull {
                it.name == "hasRealApps" && it.parameterCount == 1
            }?.apply { isAccessible = true }
            check("[BUG-056] AppRepository exposes hasRealApps(entries)", hasRealM != null)
            val wolOnly = listOf(AppEntry(
                packageName = CustomShortcuts.WOL_PACKAGE,
                className = CustomShortcuts.WOL_CLASS,
                label = "Включить ПК",
                isTvApp = true,
                lastUpdateTime = 1L,
                isVirtual = true
            ))
            val mixed = wolOnly + AppEntry(
                packageName = "org.smarttube.stable",
                className = ".MainActivity",
                label = "SmartTube",
                isTvApp = true,
                lastUpdateTime = 2L,
                isVirtual = false
            )
            if (hasRealM != null) {
                checkEq("[BUG-056] hasRealApps([WolEntry]) == false", false, hasRealM.invoke(AppRepository, wolOnly))
                checkEq("[BUG-056] hasRealApps([WolEntry, realApp]) == true", true, hasRealM.invoke(AppRepository, mixed))
            }

            // When BOTH Leanback & Standard PackageManager queries throw (queryComplete == false, 0 real apps),
            // loadAllWithStatus MUST NOT return [WolEntry] to fool partial-load fallback!
            val throwingPm = unsafeAlloc(HookableFakeAppInfoPm::class.java).apply {
                queryHook = object : PmQueryHook {
                    override fun query(intent: android.content.Intent, flags: Int): MutableList<ResolveInfo> {
                        throw RuntimeException("PackageManager binder dead during cold boot")
                    }
                }
            }
            val failCtx = unsafeAlloc(FakeAppInfoCtx::class.java).apply { pm = throwingPm }
            val wol = WolTarget("Gaming PC", "AA:BB:CC:DD:EE:FF", "192.168.50.255")
            val (failedEntries, failedComplete) = AppRepository.loadAllWithStatus(failCtx, wol)
            checkEq("[BUG-056] total PM failure returns queryComplete=false", false, failedComplete)
            checkEq("[BUG-056] total PM failure with configured WOL returns emptyList (0 phantom WOL entries)",
                true, failedEntries.isEmpty())

            // Positive control: when PackageManager queries succeed (even with 0 installed 3rd-party apps, or >=1 real app), WOL shortcut IS included!
            val healthyEmptyPm = unsafeAlloc(HookableFakeAppInfoPm::class.java).apply {
                queryHook = object : PmQueryHook {
                    override fun query(intent: android.content.Intent, flags: Int): MutableList<ResolveInfo> = ArrayList()
                }
            }
            val okEntries = AppRepository.loadLightweightWith(wol) {
                Triple(true, true, emptyList())
            }
            val okCtx = unsafeAlloc(FakeAppInfoCtx::class.java).apply { pm = healthyEmptyPm }
            val (okFullEntries, okComplete) = AppRepository.loadAllWithStatus(okCtx, wol)
            checkEq("[BUG-056] healthy PM query returns queryComplete=true", true, okComplete)
            checkEq("[BUG-056] healthy PM query retains configured WOL virtual shortcut",
                listOf(CustomShortcuts.WOL_PACKAGE), okFullEntries.map { it.packageName })
            checkEq("[BUG-056] loadLightweightWith retains configured WOL virtual shortcut",
                listOf(CustomShortcuts.WOL_PACKAGE), okEntries.map { it.packageName })
        } finally {
            lightField?.set(AppRepository, null)
            AppRepository.clearTileCache()
        }
    }

    private fun testCc7P42Concurrency004SleepTimerUserWakeAbortsActiveFade() {
        val tmp = Files.createTempDirectory("cc7_conc004_").toFile()
        val origClock = SleepTimerController.elapsedClockMs
        val origIo = SleepTimerController.ioDispatcher
        val origPost = SleepTimerController.postHook
        val origPostDel = SleepTimerController.postDelayedHook
        val origRem = SleepTimerController.removeCallbackHook
        val origSched = SleepTimerController.alarmSchedulerHook
        val origCancel = SleepTimerController.alarmCancellerHook
        val origPrefs = SleepTimerController.prefsHook
        val origBoot = SleepTimerController.bootIdHook
        val origVolGet = SleepTimerController.audioVolGetter
        val origVolSet = SleepTimerController.audioVolSetter
        val origAbandon = SleepTimerController.audioFocusAbandoner
        val origPause = SleepTimerController.sleepPauseDispatcher
        val origHdmi = SleepTimerController.hdmiSleepDispatcher
        try {
            var nowMs = 100_000L
            val delayedQueue = ArrayList<Runnable>()
            val restoredVols = ArrayList<Int>()
            val focusAbandoned = AtomicInteger(0)
            val pauseCalls = AtomicInteger(0)
            val blackoutCalls = AtomicInteger(0)
            val hdmiCalls = AtomicInteger(0)
            val emittedStates = ArrayList<SleepTimerState>()
            val sp = R1MemPrefs()
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmp, sp)

            SleepTimerController.elapsedClockMs = { nowMs }
            SleepTimerController.ioDispatcher = { it() }
            SleepTimerController.postHook = { r -> r.run(); true }
            SleepTimerController.postDelayedHook = { r, _ -> delayedQueue.add(r); true }
            SleepTimerController.removeCallbackHook = { r -> delayedQueue.remove(r) }
            SleepTimerController.alarmSchedulerHook = { _, _, _ -> }
            SleepTimerController.alarmCancellerHook = { }
            SleepTimerController.prefsHook = { sp }
            SleepTimerController.bootIdHook = { "boot-conc004" }
            SleepTimerController.audioVolGetter = { 14 }
            SleepTimerController.audioVolSetter = { _, v -> restoredVols.add(v) }
            SleepTimerController.audioFocusAbandoner = { focusAbandoned.incrementAndGet() }
            SleepTimerController.sleepPauseDispatcher = { pauseCalls.incrementAndGet(); true }
            SleepTimerController.hdmiSleepDispatcher = { hdmiCalls.incrementAndGet(); true to "" }
            SleepTimerController.attachListeners(
                onState = { emittedStates.add(it) },
                onBlackout = { blackoutCalls.incrementAndGet() }
            )

            // 1. During normal armed countdown (before fade starts), onUserWake MUST remain a no-op (false)!
            SleepTimerController.startTimer(ctx, 15)
            checkEq("[CONCURRENCY-004] onUserWake during normal armed countdown is false", false, SleepTimerController.onUserWake(ctx))
            checkEq("[CONCURRENCY-004] timer remains active after wake during normal countdown", true, SleepTimerController.currentState().active)

            // 2. Advance clock to deadline and fire alarm -> enters 5-step volume fade (step 1 of 5 queued in delayedQueue)!
            val genField = SleepTimerController::class.java.getDeclaredField("triggerState").apply { isAccessible = true }
            val ts = genField.get(SleepTimerController) as SleepTriggerState
            val armedGen = ts.currentGeneration()
            nowMs += 15L * 60_000L
            delayedQueue.clear()
            restoredVols.clear()
            val finisherCalled = AtomicInteger(0)
            val fireM = findMethod(SleepTimerController::class.java, "onAlarmFired", 3)
                ?: SleepTimerController::class.java.declaredMethods.first {
                    it.name.startsWith("onAlarmFired") && it.parameterCount == 3
                }.apply { isAccessible = true }
            fireM.invoke(SleepTimerController, ctx, null, armedGen)
            check("[CONCURRENCY-004] fade step 1 lowered volume & queued step 2", delayedQueue.isNotEmpty() && restoredVols.isNotEmpty())

            // Capture stale fade runnable BEFORE user wakes mid-fade
            val staleFadeTasks = delayedQueue.toList()
            restoredVols.clear()
            val wokeMidFade = SleepTimerController.onUserWake(ctx)
            checkEq("[CONCURRENCY-004] onUserWake mid-fade returns true", true, wokeMidFade)
            checkEq("[CONCURRENCY-004] onUserWake mid-fade removed pendingFadeTask from queue", true, delayedQueue.isEmpty())
            checkEq("[CONCURRENCY-004] onUserWake mid-fade immediately restored original volume=14", listOf(14), restoredVols)
            check("[CONCURRENCY-004] onUserWake mid-fade abandoned focus",
                focusAbandoned.get() >= 1)
            checkEq("[CONCURRENCY-004] onUserWake mid-fade emitted inactive SleepTimerState", false, emittedStates.lastOrNull()?.active)

            // Running any stale captured fade runnable MUST produce 0 pause, 0 blackout, and 0 HDMI SLEEP!
            for (stale in staleFadeTasks) stale.run()
            checkEq("[CONCURRENCY-004] 0 media pause calls after mid-fade wake", 0, pauseCalls.get())
            checkEq("[CONCURRENCY-004] 0 blackout calls after mid-fade wake", 0, blackoutCalls.get())
            checkEq("[CONCURRENCY-004] 0 HDMI SLEEP calls after mid-fade wake", 0, hdmiCalls.get())
        } finally {
            SleepTimerController.detachListeners()
            SleepTimerController.elapsedClockMs = origClock
            SleepTimerController.ioDispatcher = origIo
            SleepTimerController.postHook = origPost
            SleepTimerController.postDelayedHook = origPostDel
            SleepTimerController.removeCallbackHook = origRem
            SleepTimerController.alarmSchedulerHook = origSched
            SleepTimerController.alarmCancellerHook = origCancel
            SleepTimerController.prefsHook = origPrefs
            SleepTimerController.bootIdHook = origBoot
            SleepTimerController.audioVolGetter = origVolGet
            SleepTimerController.audioVolSetter = origVolSet
            SleepTimerController.audioFocusAbandoner = origAbandon
            SleepTimerController.sleepPauseDispatcher = origPause
            SleepTimerController.hdmiSleepDispatcher = origHdmi
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Concurrency009SleepTimerAtomicFocusNoLeakRace() {
        val focusOpsField = SleepTimerController::class.java.declaredFields.firstOrNull {
            it.name == "audioFocusOpsForTest"
        }?.apply { isAccessible = true }
        check("[CONCURRENCY-009] SleepTimerController exposes audioFocusOpsForTest adapter for atomic focus verification", focusOpsField != null)
        if (focusOpsField == null) return

        val tmp = Files.createTempDirectory("cc7_conc009_").toFile()
        val origOps = focusOpsField.get(SleepTimerController)
        val origClock = SleepTimerController.elapsedClockMs
        val origIo = SleepTimerController.ioDispatcher
        val origPost = SleepTimerController.postHook
        val origPostDel = SleepTimerController.postDelayedHook
        val origRem = SleepTimerController.removeCallbackHook
        val origSched = SleepTimerController.alarmSchedulerHook
        val origCancel = SleepTimerController.alarmCancellerHook
        val origPrefs = SleepTimerController.prefsHook
        val origBoot = SleepTimerController.bootIdHook
        val origVolGet = SleepTimerController.audioVolGetter
        val origVolSet = SleepTimerController.audioVolSetter
        val origPause = SleepTimerController.sleepPauseDispatcher
        val origHdmi = SleepTimerController.hdmiSleepDispatcher
        try {
            var nowMs = 50_000L
            val sp = R1MemPrefs()
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmp, sp)
            val requestedTokens = CopyOnWriteArrayList<Any>()
            val abandonedTokens = CopyOnWriteArrayList<Any>()
            val pauseAfterCancel = AtomicInteger(0)
            val blackoutAfterCancel = AtomicInteger(0)
            val canceledFlag = AtomicBoolean(false)

            SleepTimerController.elapsedClockMs = { nowMs }
            SleepTimerController.ioDispatcher = { it() }
            SleepTimerController.postHook = { r -> r.run(); true }
            SleepTimerController.postDelayedHook = { r, _ -> r.run(); true }
            SleepTimerController.removeCallbackHook = { }
            SleepTimerController.alarmSchedulerHook = { _, _, _ -> }
            SleepTimerController.alarmCancellerHook = { }
            SleepTimerController.prefsHook = { sp }
            SleepTimerController.bootIdHook = { "boot-conc009" }
            SleepTimerController.audioVolGetter = { 10 }
            SleepTimerController.audioVolSetter = { _, _ -> }
            SleepTimerController.hdmiSleepDispatcher = { true to "" }
            SleepTimerController.sleepPauseDispatcher = {
                if (canceledFlag.get()) pauseAfterCancel.incrementAndGet()
                true
            }
            SleepTimerController.attachListeners(
                onState = { },
                onBlackout = { if (canceledFlag.get()) blackoutAfterCancel.incrementAndGet() }
            )

            // Inject deterministic interleaving: concurrent cancel() runs RIGHT WHILE requestFocus is in progress!
            val pairOps: Pair<() -> Any, (Any) -> Unit> = Pair(
                {
                    val tok = Any()
                    requestedTokens.add(tok)
                    canceledFlag.set(true)
                    val canceller = Thread { SleepTimerController.cancel(ctx) }.apply { isDaemon = true; start() }
                    canceller.join(1_000L)
                    tok
                },
                { tok: Any -> abandonedTokens.add(tok); Unit }
            )
            focusOpsField.set(SleepTimerController, pairOps)

            val genField = SleepTimerController::class.java.getDeclaredField("triggerState").apply { isAccessible = true }
            val ts = genField.get(SleepTimerController) as SleepTriggerState
            val fireM = SleepTimerController::class.java.declaredMethods.first {
                it.name.startsWith("onAlarmFired") && it.parameterCount == 3
            }.apply { isAccessible = true }

            repeat(16) {
                canceledFlag.set(false)
                SleepTimerController.startTimer(ctx, 5)
                val gen = ts.currentGeneration()
                nowMs += 5L * 60_000L
                fireM.invoke(SleepTimerController, ctx, null, gen)
            }

            checkEq("[CONCURRENCY-009] requested 16 focus tokens across 16 race cycles", 16, requestedTokens.size)
            check("[CONCURRENCY-009] EVERY requested focus token was abandoned (0 focus leaks: req=${requestedTokens.size} ab=${abandonedTokens.size})",
                abandonedTokens.containsAll(requestedTokens))
            checkEq("[CONCURRENCY-009] 0 post-cancel media pause calls", 0, pauseAfterCancel.get())
            checkEq("[CONCURRENCY-009] 0 post-cancel blackout calls", 0, blackoutAfterCancel.get())
        } finally {
            focusOpsField.set(SleepTimerController, origOps)
            SleepTimerController.detachListeners()
            SleepTimerController.elapsedClockMs = origClock
            SleepTimerController.ioDispatcher = origIo
            SleepTimerController.postHook = origPost
            SleepTimerController.postDelayedHook = origPostDel
            SleepTimerController.removeCallbackHook = origRem
            SleepTimerController.alarmSchedulerHook = origSched
            SleepTimerController.alarmCancellerHook = origCancel
            SleepTimerController.prefsHook = origPrefs
            SleepTimerController.bootIdHook = origBoot
            SleepTimerController.audioVolGetter = origVolGet
            SleepTimerController.audioVolSetter = origVolSet
            SleepTimerController.sleepPauseDispatcher = origPause
            SleepTimerController.hdmiSleepDispatcher = origHdmi
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Concurrency023SleepTimerLiveEmitStateNeverClobbersNewArm() {
        val tmp = Files.createTempDirectory("cc7_conc023_").toFile()
        val origClock = SleepTimerController.elapsedClockMs
        val origIo = SleepTimerController.ioDispatcher
        val origPost = SleepTimerController.postHook
        val origPostDel = SleepTimerController.postDelayedHook
        val origRem = SleepTimerController.removeCallbackHook
        val origSched = SleepTimerController.alarmSchedulerHook
        val origCancel = SleepTimerController.alarmCancellerHook
        val origPrefs = SleepTimerController.prefsHook
        val origBoot = SleepTimerController.bootIdHook
        try {
            val nowMs = 200_000L
            val sp = R1MemPrefs()
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmp, sp)
            val mainQueue = ArrayList<Runnable>()
            val emitted = ArrayList<SleepTimerState>()

            SleepTimerController.elapsedClockMs = { nowMs }
            SleepTimerController.ioDispatcher = { it() }
            SleepTimerController.postHook = { r -> mainQueue.add(r); true }
            SleepTimerController.postDelayedHook = { _, _ -> true }
            SleepTimerController.removeCallbackHook = { }
            SleepTimerController.alarmSchedulerHook = { _, _, _ -> }
            SleepTimerController.alarmCancellerHook = { }
            SleepTimerController.prefsHook = { sp }
            SleepTimerController.bootIdHook = { "boot-conc023" }
            SleepTimerController.attachListeners(onState = { emitted.add(it) }, onBlackout = { })

            // 1. Worker thread calls cancel(ctx), queueing an emitState Runnable into mainQueue BEFORE main looper drains it
            SleepTimerController.cancel(ctx)
            check("[CONCURRENCY-023] cancel() queued emitState Runnable", mainQueue.isNotEmpty())
            val delayedCancelEmit = mainQueue.removeAt(0)

            // 2. Main thread immediately arms a new 30-minute timer (emitting active=true)
            SleepTimerController.startTimer(ctx, 30)
            while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
            checkEq("[CONCURRENCY-023] newly armed timer emitted active=true", true, emitted.lastOrNull()?.active)

            // 3. Now main looper runs the delayed emitState Runnable from the earlier cancel() -> MUST NOT regress UI to active=false!
            delayedCancelEmit.run()
            checkEq("[CONCURRENCY-023] delayed emitState Runnable evaluates live currentState() and stays active=true",
                true, emitted.lastOrNull()?.active)

            // 4. Positive control: genuine cancel() with no subsequent arm emits active=false
            SleepTimerController.cancel(ctx)
            while (mainQueue.isNotEmpty()) mainQueue.removeAt(0).run()
            checkEq("[CONCURRENCY-023] genuine final cancel emits active=false", false, emitted.lastOrNull()?.active)
        } finally {
            SleepTimerController.detachListeners()
            SleepTimerController.elapsedClockMs = origClock
            SleepTimerController.ioDispatcher = origIo
            SleepTimerController.postHook = origPost
            SleepTimerController.postDelayedHook = origPostDel
            SleepTimerController.removeCallbackHook = origRem
            SleepTimerController.alarmSchedulerHook = origSched
            SleepTimerController.alarmCancellerHook = origCancel
            SleepTimerController.prefsHook = origPrefs
            SleepTimerController.bootIdHook = origBoot
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Bug018SleepTriggerRestoreGuardsPostSleepWindow() {
        // 1. Direct state-machine test: restore() MUST return -1L when postSleepActive == true!
        val ts = SleepTriggerState()
        val (armGen, _) = ts.arm(50_000L)
        val fadeGen = ts.tryBeginSleep(armGen, 50_000L)
        check("[BUG-018] entered fadeGen > 0", fadeGen > 0L)
        ts.recordOriginalVolume(fadeGen, 12)
        checkEq("[BUG-018] completeFade transitions to postSleepActive=true", true, ts.completeFade(fadeGen))
        val restoreRes = ts.restore(99_000L, 1L)
        checkEq("[BUG-018] restore() during postSleepActive returns -1L", -1L, restoreRes)
        checkEq("[BUG-018] generation preserved for pendingRestoreTask", fadeGen, ts.currentGeneration())
        checkEq("[BUG-018] savedVolume=12 preserved for pendingRestoreTask", 12, ts.consumeSavedVolume(fadeGen))

        // 2. Once finishPostSleep completes, legitimate process-restart restore() succeeds!
        ts.finishPostSleep(fadeGen)
        val okRestoreGen = ts.restore(120_000L, fadeGen + 1L)
        check("[BUG-018] restore() succeeds after finishPostSleep", okRestoreGen > 0L)
    }

    private fun testCc7P42Bug019SleepIoRejectionClearsBlackoutAndRoutesHdmiSleep() {
        val tmp = Files.createTempDirectory("cc7_bug019_").toFile()
        val origIo = SleepTimerController.ioDispatcher
        val origClock = SleepTimerController.elapsedClockMs
        val origPost = SleepTimerController.postHook
        val origPostDel = SleepTimerController.postDelayedHook
        val origRem = SleepTimerController.removeCallbackHook
        val origSched = SleepTimerController.alarmSchedulerHook
        val origCancel = SleepTimerController.alarmCancellerHook
        val origPrefs = SleepTimerController.prefsHook
        val origBoot = SleepTimerController.bootIdHook
        try {
            val nowMs = 300_000L
            val sp = R1MemPrefs()
            val ctx = unsafeAlloc(TestSleepContext::class.java).init(tmp, sp)
            SleepTimerController.elapsedClockMs = { nowMs }
            SleepTimerController.postHook = { r -> r.run(); true }
            SleepTimerController.postDelayedHook = { _, _ -> true }
            SleepTimerController.removeCallbackHook = { }
            SleepTimerController.alarmSchedulerHook = { _, _, _ -> }
            SleepTimerController.alarmCancellerHook = { }
            SleepTimerController.prefsHook = { sp }
            SleepTimerController.bootIdHook = { "boot-bug019" }

            // Seed a stale deadline in SharedPreferences, then reject sleepIo on startTimer -> stale deadline MUST NOT survive!
            sp.edit().putLong("deadline_ms", 111_111L).putString("boot_id", "boot-bug019").putLong("gen", 1L).commit()
            SleepTimerController.ioDispatcher = { throw java.util.concurrent.RejectedExecutionException("sleepIo queue full") }

            SleepTimerController.startTimer(ctx, 20)
            check("[BUG-019] rejected sleepIo in armTimerLocked does NOT leave stale 111_111L deadline in SharedPreferences",
                sp.getLong("deadline_ms", -1L) != 111_111L)

            // (a) launchBlackoutHome when sleepIo rejects MUST clear bridgeBlackoutGen immediately!
            val tsField = SleepTimerController::class.java.getDeclaredField("triggerState").apply { isAccessible = true }
            val ts = tsField.get(SleepTimerController) as SleepTriggerState
            val bridgeGenF = SleepTimerController::class.java.getDeclaredField("bridgeBlackoutGen").apply { isAccessible = true }
            val curGen = ts.currentGeneration()
            val launchM = SleepTimerController::class.java.getDeclaredMethod("launchBlackoutHome", Context::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
            launchM.invoke(SleepTimerController, ctx, curGen)
            checkEq("[BUG-019] rejected sleepIo in launchBlackoutHome clears bridgeBlackoutGen to -1L", -1L, bridgeGenF.getLong(SleepTimerController))

            // (c) dispatchHdmiSleepAsync routes through runSleepIo (honors ioDispatcher hook without bypassing to sleepIo, & returns false on rejection)!
            val dispAsyncM = SleepTimerController::class.java.declaredMethods.first {
                it.name.startsWith("dispatchHdmiSleepAsync")
            }.apply { isAccessible = true }
            val asyncSubmitted = dispAsyncM.invoke(SleepTimerController, ctx, curGen, { }) as Boolean
            checkEq("[BUG-019] dispatchHdmiSleepAsync honors rejecting ioDispatcher and returns false", false, asyncSubmitted)

            val capturedTasks = CopyOnWriteArrayList<() -> Unit>()
            val hdmiCalls = AtomicInteger(0)
            val origHdmi = SleepTimerController.hdmiSleepDispatcher
            try {
                SleepTimerController.ioDispatcher = { task -> capturedTasks.add(task) }
                SleepTimerController.hdmiSleepDispatcher = { _ -> hdmiCalls.incrementAndGet(); true to "" }
                val armedGen = ts.arm(50_000L).first
                val queuedOk = dispAsyncM.invoke(SleepTimerController, ctx, armedGen, { }) as Boolean
                Thread.sleep(60L)
                checkEq("[BUG-019] dispatchHdmiSleepAsync queues real worker into ioDispatcher", 1, if (queuedOk) capturedTasks.size else -1)
                checkEq("[BUG-019] dispatchHdmiSleepAsync does NOT bypass ioDispatcher to background sleepIo before drain", 0, hdmiCalls.get())
                capturedTasks.firstOrNull()?.invoke()
                checkEq("[BUG-019] draining captured ioDispatcher task runs HDMI-off worker", 1, hdmiCalls.get())
            } finally {
                SleepTimerController.hdmiSleepDispatcher = origHdmi
            }
        } finally {
            SleepTimerController.ioDispatcher = origIo
            SleepTimerController.cancel(unsafeAlloc(TestSleepContext::class.java).init(tmp, R1MemPrefs()))
            SleepTimerController.elapsedClockMs = origClock
            SleepTimerController.postHook = origPost
            SleepTimerController.postDelayedHook = origPostDel
            SleepTimerController.removeCallbackHook = origRem
            SleepTimerController.alarmSchedulerHook = origSched
            SleepTimerController.alarmCancellerHook = origCancel
            SleepTimerController.prefsHook = origPrefs
            SleepTimerController.bootIdHook = origBoot
            tmp.deleteRecursively()
        }
    }

    private fun testCc7P42Proto018WolRejectsSlash24ZeroAndBindsPhysicalLan() {
        // 1. Both CustomShortcuts and WolSender reject private/link-local /24 network-zero (.0) addresses!
        for (slash24Zero in listOf("192.168.50.0", "10.0.5.0", "172.16.5.0", "169.254.5.0")) {
            checkEq("[PROTO-018] CustomShortcuts.normalizeLanBroadcastIpOrNull rejects '$slash24Zero'",
                null, CustomShortcuts.normalizeLanBroadcastIpOrNull(slash24Zero))
            checkEq("[PROTO-018] WolSender.parseAllowedIpv4Bytes rejects '$slash24Zero'",
                null, WolSender.parseAllowedIpv4Bytes(slash24Zero))
            checkEq("[PROTO-018] WolSender.send rejects explicit '$slash24Zero'",
                false, WolSender.send(WolTarget("PC", "AA:BB:CC:DD:EE:FF", slash24Zero), "192.168.50.10", 9).success)
        }
        // Valid LAN broadcasts remain accepted
        for (validBcast in listOf("255.255.255.255", "192.168.50.255", "10.0.5.255", "172.16.5.255")) {
            checkEq("[PROTO-018] CustomShortcuts accepts '$validBcast'", validBcast, CustomShortcuts.normalizeLanBroadcastIpOrNull(validBcast))
            check("[PROTO-018] WolSender accepts '$validBcast'", WolSender.parseAllowedIpv4Bytes(validBcast) != null)
        }

        // 2. Per-interface local bind address selection excludes VPN interfaces (tun0/wg0) and selects eligible physical LAN IPv4!
        val selectBindM = WolSender::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("collectEligibleLanLocalAddresses") && it.parameterCount == 1
        }?.apply { isAccessible = true }
        check("[PROTO-018] WolSender exposes collectEligibleLanLocalAddresses(probes)", selectBindM != null)
        if (selectBindM != null) {
            val probes = listOf<() -> Pair<Boolean, List<ByteArray?>>>(
                { WolSender.isEligibleLanBroadcastInterface("tun0", isUp = true, isLoopback = false, isPointToPoint = true) to listOf(byteArrayOf(10, 8, 0, 2)) },
                { WolSender.isEligibleLanBroadcastInterface("wg0", isUp = true, isLoopback = false, isPointToPoint = false) to listOf(byteArrayOf(10, 66, 0, 2)) },
                { WolSender.isEligibleLanBroadcastInterface("wlan0", isUp = true, isLoopback = false, isPointToPoint = false) to listOf(byteArrayOf(192.toByte(), 168.toByte(), 50, 42)) },
                { WolSender.isEligibleLanBroadcastInterface("eth0", isUp = false, isLoopback = false, isPointToPoint = false) to listOf(byteArrayOf(192.toByte(), 168.toByte(), 50, 99)) }
            )
            @Suppress("UNCHECKED_CAST")
            val selected = selectBindM.invoke(WolSender, probes) as List<InetAddress>
            checkEq("[PROTO-018] selects only active physical wlan0 192.168.50.42 (excludes tun0/wg0/down eth0)",
                listOf("192.168.50.42"), selected.map { it.hostAddress })
        }
    }
}
