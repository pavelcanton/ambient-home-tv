package com.will.ambienthome.data

import com.will.ambienthome.model.AmbientClockStyle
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
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WeatherIcon
import com.will.ambienthome.model.WebRemoteConfig
import com.will.ambienthome.model.WolTarget
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.file.Files
import java.util.Locale
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    @JvmStatic
    fun main(args: Array<String>) {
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
            checkEq("LAN CIDR IPv4 raw bytes [$label]", expected, LanWebRemoteServer.isAllowedLanBytes(raw))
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
            checkEq("LAN CIDR IPv6 raw16 [$label]", expected, LanWebRemoteServer.isAllowedLanBytes(raw16))
            val addr = InetAddress.getByAddress(raw16)
            checkEq("LAN CIDR IPv6 InetAddress [$label]", expected, LanWebRemoteServer.isAllowedLanAddress(addr))
        }
        checkEq("LAN CIDR rejects invalid 0-byte array", false, LanWebRemoteServer.isAllowedLanBytes(ByteArray(0)))
        checkEq("LAN CIDR rejects invalid 8-byte array", false, LanWebRemoteServer.isAllowedLanBytes(ByteArray(8)))

        val rng = Random(0xC1D4_9110L)
        var fuzzAllMatch = true
        var fuzzFail = ""
        repeat(100) { i ->
            val v4 = ByteArray(4).also { rng.nextBytes(it) }
            val exp = refIsLanBytes(v4)
            val act = LanWebRemoteServer.isAllowedLanBytes(v4)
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
            val act = LanWebRemoteServer.isAllowedLanBytes(v6)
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

            checkEq("valid 64B PNG accepted", true, LanWebRemoteRouter.hasValidImageFileHeader(File(tmpRoot, "small.png").apply { writeBytes(png64) }))
            checkEq("63B PNG below min threshold rejected", false, LanWebRemoteRouter.hasValidImageFileHeader(File(tmpRoot, "tiny.png").apply { writeBytes(png63) }))
            checkEq("valid 64B JPEG accepted", true, LanWebRemoteRouter.hasValidImageFileHeader(File(tmpRoot, "small.jpg").apply { writeBytes(jpg64) }))
            checkEq("valid 64B WebP accepted", true, LanWebRemoteRouter.hasValidImageFileHeader(File(tmpRoot, "small.webp").apply { writeBytes(webp64) }))
            checkEq("200B HTML renamed .jpg rejected", false, LanWebRemoteRouter.hasValidImageFileHeader(File(tmpRoot, "fake.jpg").apply { writeBytes(html200) }))
            checkEq("64B PNG renamed .jpg rejected", false, LanWebRemoteRouter.hasValidImageFileHeader(File(tmpRoot, "mismatch.jpg").apply { writeBytes(png64) }))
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
        Thread {
            try {
                val dp = DatagramPacket(received, received.size)
                receiverReady.countDown()
                recvSock.receive(dp)
                receivedLen = dp.length
            } catch (_: Throwable) {
            } finally {
                receiverDone.countDown()
            }
        }.start()
        try {
            receiverReady.await(2, TimeUnit.SECONDS)
            val res = WolSender.send(WolTarget("LabPC", "a4-bb-6d-12-34-56", "127.0.0.1"), "", recvPort)
            check("WolSender.send succeeded on loopback UDP:$recvPort", res.success, res.message)
            check("WolSender UDP receiver got datagram", receiverDone.await(3, TimeUnit.SECONDS))
            checkEq("WolSender real UDP datagram exact length 102", 102, receivedLen)
            if (receivedLen == 102) {
                check("WolSender real UDP 102 bytes match oracle", expectedWirePkt.contentEquals(received.copyOf(102)))
            }
        } finally {
            recvSock.close()
        }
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
            checkEq("sendForceStopToDir trailing LF rejected", "forbidden_package", RootBridgeClient.sendForceStopToDir(tmpRoot, "org.smarttube.stable\n").error)
            checkEq("sendForceStopToDir trailing NUL rejected", "forbidden_package", RootBridgeClient.sendForceStopToDir(tmpRoot, "org.smarttube.stable\u0000").error)
            checkEq("sendForceStopToDir leading NUL rejected", "forbidden_package", RootBridgeClient.sendForceStopToDir(tmpRoot, "\u0000org.smarttube.stable").error)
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
                checkEq("symlink trap: isAvailableInDir false", false, RootBridgeClient.isAvailableInDir(tmpRoot))
                checkEq("symlink trap: rejected as bridge_not_fifo", "bridge_not_fifo", RootBridgeClient.sendKeyToDir(tmpRoot, 23).error)
                checkEq("symlink trap: canary untouched", "UNTOUCHED", canary.readText())
                Files.deleteIfExists(trapFile.toPath())
            }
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
            Thread {
                WeatherClient.fetchForecastWith(cfg, force = false) {
                    callCounter.incrementAndGet()
                    entered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                    validJson
                }
                done.countDown()
            }.start()
            Thread {
                entered.await(2, TimeUnit.SECONDS)
                WeatherClient.fetchForecastWith(cfg, force = false) { callCounter.incrementAndGet(); validJson }
                done.countDown()
            }.start()
            entered.await(2, TimeUnit.SECONDS)
            Thread.sleep(40L)
            release.countDown()
            done.await(3, TimeUnit.SECONDS)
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
            "https://cn.bing.com/th?id=a.jpg",
            "https://bing.com/th?id=a.jpg",
            "https://WWW.BING.COM./th?id=a.jpg",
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
        val negBase = -20_000_000L
        checkEq("neg clock initial refresh allowed", true, OnlineWallpaperProvider.shouldAttemptRefresh(negBase, hasCache = false, force = false))
        OnlineWallpaperProvider.recordAttemptResult(negBase, success = false)
        checkEq("neg clock blocks retry during 15m failure backoff", false, OnlineWallpaperProvider.shouldAttemptRefresh(negBase + 60_000L, hasCache = false, force = false))
        checkEq("neg clock force bypasses failure backoff", true, OnlineWallpaperProvider.shouldAttemptRefresh(negBase + 60_000L, hasCache = false, force = true))
        checkEq("neg clock expires failure backoff at exact 15m", true, OnlineWallpaperProvider.shouldAttemptRefresh(negBase + OnlineWallpaperProvider.FAILURE_BACKOFF_MS, hasCache = false, force = false))
        OnlineWallpaperProvider.recordAttemptResult(negBase + 2_000_000L, success = true)
        checkEq("neg clock enforces 12h cooldown with cache", false, OnlineWallpaperProvider.shouldAttemptRefresh(negBase + 2_000_000L + 3_600_000L, hasCache = true, force = false))
        checkEq("neg clock expires 12h cooldown", true, OnlineWallpaperProvider.shouldAttemptRefresh(negBase + 2_000_000L + OnlineWallpaperProvider.REFRESH_INTERVAL_MS, hasCache = true, force = false))
        OnlineWallpaperProvider.resetRefreshThrottleForTest()

        val tmpRoot = Files.createTempDirectory("ambient_wp_hard_test").toFile()
        try {
            val jpg8001 = ByteArray(8001) { 0x42 }.apply { this[0] = 0xFF.toByte(); this[1] = 0xD8.toByte(); this[2] = 0xFF.toByte() }
            val jpg8000 = jpg8001.copyOf(8000)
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
        checkEq("underscore-leading segment allowed", true, RootBridgeClient.isAllowedForceStopPackage("com._app.v1"))

        val tmpRoot = Files.createTempDirectory("ambient_fifo_ops_test").toFile()
        val origOps = RootBridgeClient.fifoOps
        try {
            val notDir = File(tmpRoot, "file_not_dir").apply { writeText("x") }
            checkEq("non-dir filesDir rejected", "bridge_fifo_missing", RootBridgeClient.sendKeyToDir(notDir, 23).error)
            val realDir = File(tmpRoot, "real_dir").apply { mkdirs() }
            val symDir = File(tmpRoot, "sym_dir")
            val symDirOk = try { Files.createSymbolicLink(symDir.toPath(), realDir.toPath()); true } catch (_: Throwable) { false }
            if (symDirOk) {
                checkEq("symlink filesDir isAvailable false", false, RootBridgeClient.isAvailableInDir(symDir))
                checkEq("symlink filesDir sendKey rejected", "bridge_fifo_missing", RootBridgeClient.sendKeyToDir(symDir, 23).error)
            }

            var lstatVal = true; var fstatVal = true
            var openHandler: () -> Any = { Object() }
            var writeHandler: (ByteArray) -> Int = { it.size }
            var closeCount = 0; var openCount = 0; var writeCount = 0; var lastWritten = ""

            RootBridgeClient.fifoOps = object : RootBridgeClient.FifoOps {
                override fun lstatIsFifo(path: String): Boolean = lstatVal
                override fun openWriteNonBlockNoFollow(path: String): Any { openCount++; return openHandler() }
                override fun fstatIsFifo(handle: Any): Boolean = fstatVal
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    writeCount++; lastWritten = String(bytes, offset, length, Charsets.UTF_8); return writeHandler(bytes)
                }
                override fun close(handle: Any) { closeCount++ }
            }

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
        } finally {
            RootBridgeClient.fifoOps = origOps
            tmpRoot.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 11. WolSender LAN-Only Guard, Port Bounds, Interface Broadcasts
    // -------------------------------------------------------------------------

    private fun testWolSenderLanGuardAndDestinations() {
        for (okIp in listOf("255.255.255.255", "192.168.1.255", "10.0.15.255", "172.16.0.255", "169.254.255.255", "127.0.0.1")) {
            check("WolSender allows IPv4 '$okIp'", WolSender.parseAllowedIpv4Bytes(okIp) != null)
        }
        for (badIp in listOf("8.8.8.8", "1.1.1.1", "224.0.0.1", "239.255.255.250", "100.64.0.255", "0.0.0.0", "192.168.01.255", "evil.example", "192.168.1.255\n")) {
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
        checkEq("default WOL dests deduplicated & WAN/loopback filtered", listOf("255.255.255.255", "192.168.1.255", "10.0.15.255"), defaultDests)

        val explicitDests = WolSender.resolveDestinations(
            WolTarget("PC", "AA:BB:CC:DD:EE:FF", "192.168.1.255"), "192.168.1.50", listOf("10.0.15.255")
        )
        checkEq("explicit LAN WOL dests deduped", listOf("192.168.1.255"), explicitDests)

        val recvSock = DatagramSocket(0, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        try {
            val res = WolSender.send(WolTarget("PC", "a4-bb-6d-12-34-56", "127.0.0.1"), "", recvSock.localPort)
            check("WolSender success message contains normalized MAC", res.success && res.message.contains("A4:BB:6D:12:34:56"), res.message)
        } finally {
            recvSock.close()
        }
    }
}
