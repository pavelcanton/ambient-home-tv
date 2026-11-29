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
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WeatherIcon
import com.will.ambienthome.model.WeatherSnapshot
import com.will.ambienthome.model.WebRemoteConfig
import com.will.ambienthome.model.WolTarget
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import java.util.Locale
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Independent Hard-Test Suite for Data, Network, Security & Protocol Layer:
 * - LanWebRemoteServer & LanWebRemoteRouter: REAL localhost raw TCP sockets (fragmented 1B writes,
 *   RFC 9110/9112 OWS & case-insensitive headers, HTTP request smuggling, bare LF/CR, negative/huge
 *   Content-Length, malformed UTF-8, unsupported verbs, path traversal, 20-client parallel burst,
 *   Slowloris deadlines, Expect: 100-continue, bounded pool 503, security headers)
 * - Independent bit-level RFC 1122/1918/3927/4193/4291/6598 LAN IPv4/IPv6/IPv4-mapped CIDR Oracle
 * - PIN constant-time auth & monotonic brute-force lockout (including negative nanoTime origin)
 * - WolSender & CustomShortcuts: independent 102-byte AMD/RFC Magic Packet oracle + REAL UDP loopback wire test
 * - RootBridgeClient: command-injection fuzzing + real temp-dir filesystem traps (missing/regular/dir/symlink)
 * - WeatherClient, OnlineWallpaperProvider, SystemStatusHelper, SleepTimerController adversarial suites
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
        testLanWebRemoteRawSocketFragmentedAndRfcHeaders()
        testLanWebRemoteRawSocketAdversarialSecurity()
        testLanWebRemoteConcurrent20ClientBurst()
        testLanWebRemoteServerHardeningDeadlinesAnd503()
        testWebRemoteAuthConstantTimeAndLockout()
        testWebRemoteRoutingAndWallpaperUploadSecurity()
        testWallpaperFileHeaderMin64AndMagic()
        testWolMagicPacketOracleAndRealUdpWire()
        testRootBridgeInjectionFuzzAndTempDirTraps()
        testWeatherAdversarialParsingAndNegativeClockBackoff()
        testOnlineWallpaperUrlSecurityAndNegativeClockBackoff()
        testSystemStatusAdversarialMemThermalGpuAndNetwork()
        testSleepTriggerStateAndSmartTickDelay()
        testRfcHostExpectDupHeadersAndStatusHeaders()
        testStrictQuerySteadyTrickleSlowlorisLingerAndLifecycle()
        testLocaleTurkishRouterCtlAndPureConfigPatchValidators()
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
        // RFC 1122 loopback 127.0.0.0/8
        if ((ip ushr 24) == 127) return true
        // RFC 1918 10.0.0.0/8
        if ((ip ushr 24) == 10) return true
        // RFC 1918 172.16.0.0/12  -> top 12 bits == 0xAC1 (172.16..172.31)
        if ((ip ushr 20) == 0xAC1) return true
        // RFC 1918 192.168.0.0/16
        if ((ip ushr 16) == 0xC0A8) return true
        // RFC 3927 link-local 169.254.0.0/16
        if ((ip ushr 16) == 0xA9FE) return true
        return false
    }

    private fun refIsLanBytes(bytes: ByteArray): Boolean {
        if (bytes.size == 4) {
            return refIsLanIpv4(bytes[0].toInt(), bytes[1].toInt(), bytes[2].toInt(), bytes[3].toInt())
        }
        if (bytes.size != 16) return false
        // IPv6 loopback ::1
        var isLoopback = bytes[15].toInt() == 1
        for (i in 0 until 15) if (bytes[i].toInt() != 0) isLoopback = false
        if (isLoopback) return true
        // IPv4-mapped IPv6 ::ffff:0:0/96 (10 zero bytes + 0xFF 0xFF + 4 IPv4 bytes)
        var isV4Mapped = (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF
        for (i in 0 until 10) if (bytes[i].toInt() != 0) isV4Mapped = false
        if (isV4Mapped) {
            return refIsLanIpv4(bytes[12].toInt(), bytes[13].toInt(), bytes[14].toInt(), bytes[15].toInt())
        }
        val h0 = bytes[0].toInt() and 0xFF
        val h1 = bytes[1].toInt() and 0xFF
        // RFC 4193 ULA fc00::/7 -> top 7 bits == 0xFC (fc00..fdff)
        if ((h0 and 0xFE) == 0xFC) return true
        // RFC 4291 Link-Local fe80::/10 -> top 10 bits == 1111111010 (fe80..febf)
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
            // Allowed ranges + exact boundaries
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
            // Exact off-by-one outside boundaries & public / CGNAT / special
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

        // Explicit IPv6 & IPv4-mapped IPv6 boundary vectors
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
            // IPv4-mapped IPv6 ::ffff:0:0/96 (raw 16-byte check prevents JDK auto-unwrapping from hiding bugs!)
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

        // 200 seeded random IPv4 + IPv6 vectors cross-checked against independent bit-level oracle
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
                // Force near fc00/fe80/v4-mapped regions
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
    // 3. Real Localhost Raw TCP Socket: Fragmented Writes + Case-Insensitive/OWS Headers
    // -------------------------------------------------------------------------

    private fun testLanWebRemoteRawSocketFragmentedAndRfcHeaders() {
        val backend = FakeBackend(pin = "739104")
        val router = LanWebRemoteRouter(backend)
        val server = LanWebRemoteServer(port = 0, router = router, socketTimeoutMs = 2000, headerDeadlineMs = 4000L, bodyDeadlineMs = 4000L)
        checkEq("fragmented-test server starts on ephemeral port", true, server.start())
        val port = server.boundPort()
        try {
            // 1. Byte-by-byte fragmented TCP write across request line, CRLF, mixed-case/OWS headers & UTF-8 Cyrillic body!
            val cyrBody = """{"text":"Привет, 4K Кинопоиск!"}""".toByteArray(Charsets.UTF_8)
            val reqHead = (
                "POST /api/text HTTP/1.1\r\n" +
                    "hOsT: \t localhost:$port \t \r\n" +
                    "x-aUtH-tOkEn: \t 739104  \r\n" +
                    "AUTHORIZATION: Bearer ignored\r\n" +
                    "Cookie: session=abc; theme=dark\r\n" +
                    "cOnTeNt-TyPe: application/json; charset=utf-8\r\n" +
                    "content-length: \t ${cyrBody.size} \r\n" +
                    "\r\n"
                ).toByteArray(Charsets.ISO_8859_1)
            val fullReq = reqHead + cyrBody

            val fragResp = Socket("127.0.0.1", port).use { s ->
                s.tcpNoDelay = true
                s.soTimeout = 3000
                val out = s.getOutputStream()
                for (b in fullReq) {
                    out.write(b.toInt() and 0xFF)
                    out.flush()
                }
                String(s.getInputStream().readAllBytes(), Charsets.UTF_8)
            }
            check("1-byte fragmented POST /api/text -> 200 OK", fragResp.startsWith("HTTP/1.1 200 OK\r\n"), fragResp.take(120))
            checkEq("1-byte fragmented Cyrillic decoded identically", "Привет, 4K Кинопоиск!", backend.lastText)
            verifySecurityHeaders("fragmented 200", fragResp)

            // 2. Fragmented split right on \r / \n / \r / \n boundary with lowercase x-filename JPEG upload
            val jpgBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, 0x4A, 0x46)
            val uploadHead = (
                "POST /api/wallpaper HTTP/1.1\r\n" +
                    "Host: localhost\r\n" +
                    "x-auth-token: 739104\r\n" +
                    "x-filename: \t Living_Room-1.JPG \t\r\n" +
                    "CONTENT-LENGTH: ${jpgBytes.size}\r\n"
                ).toByteArray(Charsets.ISO_8859_1)
            val uploadResp = Socket("127.0.0.1", port).use { s ->
                s.tcpNoDelay = true
                s.soTimeout = 3000
                val out = s.getOutputStream()
                out.write(uploadHead); out.flush()
                out.write('\r'.code); out.flush()
                out.write('\n'.code); out.flush()
                out.write(jpgBytes, 0, 2); out.flush()
                out.write(jpgBytes, 2, jpgBytes.size - 2); out.flush()
                String(s.getInputStream().readAllBytes(), Charsets.UTF_8)
            }
            check("split-CRLF lowercase x-filename JPEG upload -> 200 OK", uploadResp.startsWith("HTTP/1.1 200 OK\r\n"), uploadResp.take(120))
            checkEq("uploaded wallpaper ext normalized", "Living_Room-1.jpg", backend.lastWallpaperName)
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 4. Real Localhost Raw TCP Socket: Adversarial HTTP/1.1 Security Suite
    // -------------------------------------------------------------------------

    private fun testLanWebRemoteRawSocketAdversarialSecurity() {
        val backend = FakeBackend(pin = "739104")
        val router = LanWebRemoteRouter(backend)
        val server = LanWebRemoteServer(port = 0, router = router, socketTimeoutMs = 1500, headerDeadlineMs = 2000L, bodyDeadlineMs = 2000L)
        checkEq("adversarial-test server starts", true, server.start())
        val port = server.boundPort()
        try {
            fun assertStatus(label: String, req: String, allowedStatuses: Set<Int>) {
                val resp = rawHttp(port, req)
                val code = parseHttpStatus(resp)
                check("adversarial [$label] status in $allowedStatuses (got $code)", code in allowedStatuses, resp.take(160))
                if (code > 0) verifySecurityHeaders(label, resp)
            }

            // Content-Length attacks
            assertStatus("negative Content-Length -1", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: -1\r\n\r\n", setOf(400))
            assertStatus("signed Content-Length +11 (RFC 9110)", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: +11\r\n\r\n{\"code\":23}", setOf(400))
            assertStatus("non-numeric Content-Length", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: abc\r\n\r\n", setOf(400))
            assertStatus("comma Content-Length smuggling", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 11, 11\r\n\r\n{\"code\":23}", setOf(400))
            assertStatus("duplicate Content-Length mixed case", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 11\r\ncontent-length: 11\r\n\r\n{\"code\":23}", setOf(400))
            assertStatus("huge Content-Length 100MB -> 413 no OOM", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 100000000\r\n\r\n", setOf(413))
            assertStatus("overflow Content-Length 9999999999999 -> 413/400 no OOM", "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 9999999999999\r\n\r\n", setOf(413, 400))
            assertStatus("64KiB + 1B JSON body -> 413", "POST /api/text HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: ${LanWebRemoteRouter.MAX_JSON_BYTES + 1}\r\n\r\n", setOf(413))

            // Request smuggling & RFC 9112 framing attacks
            assertStatus("Transfer-Encoding chunked alone", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n", setOf(400))
            assertStatus("TE + CL smuggling combo", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n0\r\n\r\n", setOf(400))
            assertStatus("bare LF header smuggling", "GET /api/ping HTTP/1.1\r\nHost: localhost\nTransfer-Encoding: chunked\r\n\r\n", setOf(400))
            assertStatus("bare CR in header value", "GET /api/ping HTTP/1.1\r\nHost: local\rhost\r\n\r\n", setOf(400))
            assertStatus("LF-only request (no CRLF) + EOF", "GET /api/ping HTTP/1.1\nHost: localhost\n\n", setOf(400))
            assertStatus("obs-space before colon (RFC 9112 §5.1)", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length : 11\r\n\r\n{\"code\":23}", setOf(400))
            assertStatus("malformed header line without colon", "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nGarbageNoColon\r\n\r\n", setOf(400))
            assertStatus("empty header field-name", "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n: empty-name\r\n\r\n", setOf(400))
            assertStatus("NUL byte in X-Auth-Token header", "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\u0000\r\n\r\n", setOf(400, 401))
            assertStatus("duplicate X-Auth-Token mixed case", "GET /api/status HTTP/1.1\r\nHost: localhost\r\nx-auth-token: 000000\r\nX-Auth-Token: 739104\r\n\r\n", setOf(400))

            // Oversized headers & header count caps
            val giantHeader = "X-Big: " + "A".repeat(17_000) + "\r\n"
            assertStatus("oversized header block >16KiB -> 431", "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n$giantHeader\r\n", setOf(431))
            val manyHeaders = (1..70).joinToString("") { "X-H-$it: v\r\n" }
            assertStatus("too many header lines >64 -> 431", "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n$manyHeaders\r\n", setOf(431))

            // Malformed request lines
            assertStatus("missing HTTP version", "GET /api/ping\r\nHost: localhost\r\n\r\n", setOf(400))
            assertStatus("extra request-line token", "GET /api/ping HTTP/1.1 EXTRA\r\nHost: localhost\r\n\r\n", setOf(400))
            assertStatus("bogus HTTP/9.9 version", "GET /api/ping HTTP/9.9\r\nHost: localhost\r\n\r\n", setOf(400))
            assertStatus("non-origin-form target URL", "GET http://evil.example/api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n", setOf(400))

            // Unsupported HTTP methods (TRACE must never echo headers!)
            val traceResp = rawHttp(port, "TRACE /api/ping HTTP/1.1\r\nHost: localhost\r\nX-Secret-Probe: CANARY99\r\n\r\n")
            check("TRACE rejected with 405/400", parseHttpStatus(traceResp) in setOf(405, 400), traceResp.take(120))
            check("TRACE never echoes request headers", !traceResp.contains("CANARY99"))
            assertStatus("DELETE /api/status rejected", "DELETE /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n", setOf(405, 404))
            assertStatus("PUT /api/config rejected", "PUT /api/config HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 2\r\n\r\n{}", setOf(405, 404))
            assertStatus("unknown verb FOO rejected", "FOO /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n", setOf(405, 400))

            // Path traversal & NUL-byte paths
            assertStatus("encoded traversal /%2e%2e/", "GET /%2e%2e/etc/passwd HTTP/1.1\r\nHost: localhost\r\n\r\n", setOf(404, 400))
            assertStatus("raw traversal /../api/status", "GET /../api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n", setOf(404, 400))
            assertStatus("mid traversal /api/../api/status", "GET /api/../api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n", setOf(404, 400))
            assertStatus("null-byte path /api/status%00", "GET /api/status%00 HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n", setOf(404, 400))
            assertStatus("query traversal /api/wallpaper?name=..%2Fevil.jpg", "POST /api/wallpaper?name=..%2Fevil.jpg HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 4\r\n\r\n\u00FF\u00D8\u00FF\u00E0", setOf(400))

            // Malformed UTF-8 bytes in JSON body (RFC 8259 §8.1: MUST reject with 400, NOT replace with U+FFFD!)
            val badUtf8Payloads = listOf(
                "0xFF 0xFE invalid UTF-8" to ("{\"text\":\"".toByteArray() + byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "\"}".toByteArray()),
                "overlong 0xC0 0xAF UTF-8" to ("{\"text\":\"".toByteArray() + byteArrayOf(0xC0.toByte(), 0xAF.toByte()) + "\"}".toByteArray()),
                "truncated 3-byte UTF-8" to ("{\"text\":\"".toByteArray() + byteArrayOf(0xE2.toByte(), 0x82.toByte()) + "\"}".toByteArray())
            )
            for ((label, rawBody) in badUtf8Payloads) {
                val head = "POST /api/text HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: ${rawBody.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
                val resp = rawHttpBytes(port, head + rawBody)
                checkEq("malformed UTF-8 [$label] -> 400", 400, parseHttpStatus(resp))
            }

            // Invalid JSON & fractional keycode & truncated body
            assertStatus("broken JSON body", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 7\r\n\r\n{broken", setOf(400))
            assertStatus("fractional keycode 23.9 rejected", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 13\r\n\r\n{\"code\":23.9}", setOf(400))
            val truncResp = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 2000
                s.getOutputStream().write("POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 50\r\n\r\n{\"code\":23}".toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().flush()
                s.shutdownOutput()
                readHttpIgnoringReset(s.getInputStream())
            }
            checkEq("truncated body -> 400 incomplete_body", 400, parseHttpStatus(truncResp))
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 5. Concurrent 20-Client Parallel Raw Socket Burst
    // -------------------------------------------------------------------------

    private fun testLanWebRemoteConcurrent20ClientBurst() {
        val backend = FakeBackend(pin = "739104")
        val router = LanWebRemoteRouter(backend)
        // Default pool = 4 workers + 32 queue = 36 slots >= 20 concurrent clients
        val server = LanWebRemoteServer(port = 0, router = router, socketTimeoutMs = 3000, headerDeadlineMs = 4000L, bodyDeadlineMs = 4000L)
        checkEq("20-client burst server starts", true, server.start())
        val port = server.boundPort()
        try {
            val count = 20
            val ready = CountDownLatch(count)
            val go = CountDownLatch(1)
            val done = CountDownLatch(count)
            val okCount = AtomicInteger(0)
            val errors = CopyOnWriteArrayList<String>()

            for (i in 0 until count) {
                Thread {
                    try {
                        ready.countDown()
                        go.await(5, TimeUnit.SECONDS)
                        val req = when (i % 3) {
                            0 -> "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n"
                            1 -> "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n"
                            else -> {
                                val b = """{"code":${19 + (i % 5)}}"""
                                "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: ${b.length}\r\n\r\n$b"
                            }
                        }
                        val resp = rawHttp(port, req)
                        val status = parseHttpStatus(resp)
                        if (status == 200 && resp.contains("\"ok\":true")) {
                            okCount.incrementAndGet()
                        } else {
                            errors.add("client#$i status=$status resp=${resp.take(100)}")
                        }
                    } catch (t: Throwable) {
                        errors.add("client#$i threw ${t.javaClass.simpleName}: ${t.message}")
                    } finally {
                        done.countDown()
                    }
                }.start()
            }
            ready.await(5, TimeUnit.SECONDS)
            go.countDown()
            check("20-client burst finished within 10s", done.await(10, TimeUnit.SECONDS))
            checkEq("20-client burst: all 20 returned 200 OK", count, okCount.get())
            checkEq("20-client burst: 0 errors", 0, errors.size)
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 6. Server Hardening: Headers, EOF, 1-Auth-Check, 100-Continue, Slowloris 408, Pool 503
    // -------------------------------------------------------------------------

    private fun testLanWebRemoteServerHardeningDeadlinesAnd503() {
        val backend = FakeBackend(pin = "739104")
        val router = LanWebRemoteRouter(backend)
        val server = LanWebRemoteServer(
            port = 0,
            router = router,
            socketTimeoutMs = 400,
            headerDeadlineMs = 350L,
            bodyDeadlineMs = 350L
        )
        checkEq("hardening server starts", true, server.start())
        val port = server.boundPort()
        try {
            val pingRaw = rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
            check("ping HTTP 200", pingRaw.startsWith("HTTP/1.1 200 OK\r\n"))
            verifySecurityHeaders("GET /api/ping", pingRaw)
            check("ping reports version 3.1.0", pingRaw.contains("\"version\":\"3.1.0\""))
            check("ping never leaks PIN", !pingRaw.contains("739104"))

            val padHeaders = (1..25).joinToString("") { "X-Pad-$it: ${"v".repeat(120)}\r\n" }
            val multiHdrRes = rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n$padHeaders\r\n")
            check("multi-header buffered read -> 200 OK", multiHdrRes.startsWith("HTTP/1.1 200 OK\r\n"))

            val eofBytes = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 1000
                s.shutdownOutput()
                s.getInputStream().readAllBytes()
            }
            checkEq("clean TCP EOF returns 0 bytes (no 431)", 0, eofBytes.size)

            backend.pinReads = 0
            val statusRaw = rawHttp(port, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            check("authorized status 200", statusRaw.startsWith("HTTP/1.1 200 OK\r\n"))
            checkEq("auth checked exactly once per request", 1, backend.pinReads)

            val continueRes = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 2000
                val out = s.getOutputStream()
                val inp = s.getInputStream()
                val body = """{"code":23}"""
                val reqHead = "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\neXpEcT: 100-CoNtInUe\r\nContent-Length: ${body.length}\r\n\r\n"
                out.write(reqHead.toByteArray(Charsets.ISO_8859_1))
                out.flush()
                val firstBuf = ByteArray(64)
                val n1 = inp.read(firstBuf)
                val prelim = if (n1 > 0) String(firstBuf, 0, n1, Charsets.ISO_8859_1) else ""
                out.write(body.toByteArray(Charsets.UTF_8))
                out.flush()
                prelim + String(inp.readAllBytes(), Charsets.UTF_8)
            }
            check("Expect: 100-continue yields 100 Continue", continueRes.startsWith("HTTP/1.1 100 Continue\r\n\r\n"))
            check("Expect: 100-continue completes with 200 OK", continueRes.contains("HTTP/1.1 200 OK\r\n"))
            checkEq("Expect: 100-continue delivered key 23", 23, backend.lastKey)

            val slowHeaderRes = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 2000
                val out = s.getOutputStream()
                val inp = s.getInputStream()
                try {
                    out.write("GET /api/ping HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    repeat(6) {
                        if (inp.available() > 0) return@repeat
                        Thread.sleep(90L)
                        if (inp.available() > 0) return@repeat
                        out.write("X-Slow: a\r\n".toByteArray(Charsets.ISO_8859_1))
                        out.flush()
                    }
                } catch (_: Throwable) {
                }
                readHttpIgnoringReset(inp)
            }
            check("Slowloris header deadline returns 408", slowHeaderRes.startsWith("HTTP/1.1 408 Request Timeout\r\n"))

            val slowBodyRes = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 2000
                val out = s.getOutputStream()
                val inp = s.getInputStream()
                try {
                    out.write("POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 50\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    repeat(6) {
                        if (inp.available() > 0) return@repeat
                        Thread.sleep(90L)
                        if (inp.available() > 0) return@repeat
                        out.write(' '.code)
                        out.flush()
                    }
                } catch (_: Throwable) {
                }
                readHttpIgnoringReset(inp)
            }
            check("Slowloris body deadline returns 408", slowBodyRes.startsWith("HTTP/1.1 408 Request Timeout\r\n"))
        } finally {
            server.stop()
        }

        // Bounded pool overflow -> 503 Service Unavailable
        val busyServer = LanWebRemoteServer(
            port = 0,
            router = LanWebRemoteRouter(FakeBackend(pin = "739104")),
            socketTimeoutMs = 1500,
            headerDeadlineMs = 1500L,
            bodyDeadlineMs = 1500L,
            maxWorkers = 1,
            maxQueue = 1
        )
        checkEq("bounded pool server starts", true, busyServer.start())
        val busyPort = busyServer.boundPort()
        val holders = ArrayList<Socket>()
        try {
            repeat(2) {
                val s = Socket("127.0.0.1", busyPort)
                s.getOutputStream().write("GET /api/ping HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().flush()
                holders.add(s)
                Thread.sleep(40L)
            }
            var got503 = ""
            for (attempt in 0 until 4) {
                val res = rawHttp(busyPort, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
                if (res.startsWith("HTTP/1.1 503 Service Unavailable\r\n")) {
                    got503 = res
                    break
                }
            }
            check("overflow request returns 503 Service Unavailable", got503.startsWith("HTTP/1.1 503 Service Unavailable\r\n"))
            check("503 body has service_unavailable code", got503.contains("\"error\":\"service_unavailable\""))
            if (got503.isNotEmpty()) verifySecurityHeaders("503 response", got503)
        } finally {
            holders.forEach { try { it.close() } catch (_: Throwable) {} }
            busyServer.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 7. PIN Constant-Time Auth & Brute-Force Lockout (Positive + Negative Clock)
    // -------------------------------------------------------------------------

    private fun testWebRemoteAuthConstantTimeAndLockout() {
        checkEq("constantTime equal", true, LanWebRemoteRouter.constantTimeEquals("739104", "739104"))
        for (idx in 0 until 6) {
            val chars = "739104".toCharArray()
            chars[idx] = if (chars[idx] == '9') '0' else (chars[idx].code + 1).toChar()
            checkEq("constantTime differs at index $idx", false, LanWebRemoteRouter.constantTimeEquals("739104", String(chars)))
        }
        checkEq("constantTime prefix rejected", false, LanWebRemoteRouter.constantTimeEquals("739104", "73910"))
        checkEq("constantTime longer rejected", false, LanWebRemoteRouter.constantTimeEquals("739104", "7391040"))
        checkEq("constantTime NUL suffix rejected", false, LanWebRemoteRouter.constantTimeEquals("739104", "739104\u0000"))
        checkEq("constantTime empty rejected", false, LanWebRemoteRouter.constantTimeEquals("", ""))

        val backend = FakeBackend(pin = "739104")
        val router = LanWebRemoteRouter(backend)

        val rootRes = router.route(LanWebRemoteRouter.HttpRequest("GET", "/"))
        checkEq("GET / is 200 without auth", 200, rootRes.status)
        check("GET / never leaks PIN", !rootRes.body.toString(Charsets.UTF_8).contains("739104"))

        val pingRes = router.route(LanWebRemoteRouter.HttpRequest("GET", "/api/ping"))
        checkEq("GET /api/ping is 200 without auth", 200, pingRes.status)
        check("GET /api/ping never leaks PIN", !pingRes.body.toString(Charsets.UTF_8).contains("739104"))

        val protectedEndpoints = listOf(
            "GET" to "/api/status",
            "POST" to "/api/key",
            "POST" to "/api/text",
            "POST" to "/api/launch",
            "POST" to "/api/forcestop",
            "POST" to "/api/action",
            "POST" to "/api/config",
            "POST" to "/api/wallpaper"
        )
        for ((m, p) in protectedEndpoints) {
            val r = LanWebRemoteRouter(backend)
            checkEq("$m $p without token -> 401", 401, r.route(LanWebRemoteRouter.HttpRequest(m, p)).status)
            checkEq("$m $p wrong token -> 401", 401, r.route(LanWebRemoteRouter.HttpRequest(m, p, headers = mapOf("X-Auth-Token" to "000000"))).status)
            checkEq("$m $p NUL-suffixed valid PIN -> 401", 401, r.route(LanWebRemoteRouter.HttpRequest(m, p, headers = mapOf("X-Auth-Token" to "739104\u0000"))).status)
        }
        val emptyPinRouter = LanWebRemoteRouter(FakeBackend(pin = ""))
        checkEq("empty server PIN fails closed 401", 401, emptyPinRouter.route(LanWebRemoteRouter.HttpRequest("GET", "/api/status", headers = mapOf("X-Auth-Token" to ""))).status)

        // Brute-force lockout on BOTH positive and negative monotonic origins
        for (origin in listOf(1_000L, -5_000_000L, Long.MIN_VALUE + 1_000_000L)) {
            var nowMs = origin
            val r = LanWebRemoteRouter(FakeBackend(pin = "739104"), clockMs = { nowMs })
            val bad = LanWebRemoteRouter.HttpRequest("GET", "/api/status", headers = mapOf("X-Auth-Token" to "000000"))
            val good = LanWebRemoteRouter.HttpRequest("GET", "/api/status", headers = mapOf("X-Auth-Token" to "739104"))

            for (attempt in 1..5) {
                checkEq("origin=$origin bad PIN #$attempt -> 401", 401, r.route(bad).status)
            }
            checkEq("origin=$origin 6th bad -> 429", 429, r.route(bad).status)
            checkEq("origin=$origin CORRECT PIN blocked during lockout -> 429", 429, r.route(good).status)
            checkEq("origin=$origin pre-body check returns 429", 429, r.checkAuthForPath("/api/wallpaper", mapOf("X-Auth-Token" to "739104")))
            checkEq("origin=$origin /api/ping still 200 during lockout", 200, r.route(LanWebRemoteRouter.HttpRequest("GET", "/api/ping")).status)

            nowMs += LanWebRemoteRouter.AUTH_LOCKOUT_MS - 1L
            checkEq("origin=$origin still 429 at 14.999s", 429, r.route(good).status)
            nowMs += 1L
            checkEq("origin=$origin unlocks at exact 15.000s -> 200", 200, r.route(good).status)

            // 4 failures then valid PIN resets failure counter
            repeat(4) { checkEq("origin=$origin pre-reset fail -> 401", 401, r.route(bad).status) }
            checkEq("origin=$origin valid PIN resets counter -> 200", 200, r.route(good).status)
            repeat(4) { checkEq("origin=$origin post-reset fail -> 401", 401, r.route(bad).status) }
            checkEq("origin=$origin still not locked at 4 -> 200", 200, r.route(good).status)
        }
    }

    // -------------------------------------------------------------------------
    // 8. Router Validation & Wallpaper Upload Security
    // -------------------------------------------------------------------------

    private fun testWebRemoteRoutingAndWallpaperUploadSecurity() {
        val backend = FakeBackend(pin = "739104")
        val router = LanWebRemoteRouter(backend)
        val auth = mapOf("x-auth-token" to " \t 739104 \t ")

        checkEq("case-insensitive OWS auth -> 200", 200, router.route(LanWebRemoteRouter.HttpRequest("GET", "/api/status", headers = auth)).status)
        checkEq("POST /api/key 1 boundary -> 200", 200, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/key", headers = auth, body = """{"code":1}""".toByteArray())).status)
        checkEq("POST /api/key 300 boundary -> 200", 200, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/key", headers = auth, body = """{"code":300}""".toByteArray())).status)
        checkEq("POST /api/key 0 rejected -> 400", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/key", headers = auth, body = """{"code":0}""".toByteArray())).status)
        checkEq("POST /api/key 301 rejected -> 400", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/key", headers = auth, body = """{"code":301}""".toByteArray())).status)
        checkEq("POST /api/key fractional 23.7 rejected -> 400", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/key", headers = auth, body = """{"code":23.7}""".toByteArray())).status)
        checkEq("POST /api/text >2000 chars -> 400", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/text", headers = auth, body = MiniJson.stringify(mapOf("text" to "а".repeat(2001))).toByteArray())).status)
        checkEq("POST /api/text exact 2000 chars -> 200", 200, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/text", headers = auth, body = MiniJson.stringify(mapOf("text" to "а".repeat(2000))).toByteArray())).status)
        checkEq("POST /api/forcestop injection -> 400", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/forcestop", headers = auth, body = """{"package":"org.a;rm -rf /"}""".toByteArray())).status)
        checkEq("POST /api/launch leading dot -> 400", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/launch", headers = auth, body = """{"package":".org.foo"}""".toByteArray())).status)
        checkEq("POST /api/launch trailing dot -> 400", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/launch", headers = auth, body = """{"package":"org.foo."}""".toByteArray())).status)
        checkEq("POST /api/launch double dot -> 400", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/launch", headers = auth, body = """{"package":"org..foo"}""".toByteArray())).status)

        // Wallpaper filename sanitization (including NUL & CRLF BEFORE trim!)
        checkEq("valid jpg", "photo_1.jpg", LanWebRemoteRouter.sanitizeWallpaperFilename("photo_1.jpg"))
        checkEq("valid jpeg", "a.jpeg", LanWebRemoteRouter.sanitizeWallpaperFilename("a.JPEG"))
        checkEq("uppercase ext normalized", "Wall-2.png", LanWebRemoteRouter.sanitizeWallpaperFilename("Wall-2.PNG"))
        checkEq("64-char stem allowed", "a".repeat(64) + ".jpg", LanWebRemoteRouter.sanitizeWallpaperFilename("a".repeat(64) + ".jpg"))
        checkEq("65-char stem rejected", null, LanWebRemoteRouter.sanitizeWallpaperFilename("a".repeat(65) + ".jpg"))
        checkEq("traversal .. rejected", null, LanWebRemoteRouter.sanitizeWallpaperFilename("../evil.jpg"))
        checkEq("slash rejected", null, LanWebRemoteRouter.sanitizeWallpaperFilename("sub/a.jpg"))
        checkEq("backslash rejected", null, LanWebRemoteRouter.sanitizeWallpaperFilename("sub\\a.jpg"))
        checkEq("mid NUL byte rejected", null, LanWebRemoteRouter.sanitizeWallpaperFilename("a.jpg\u0000.png"))
        checkEq("trailing NUL byte rejected (not trimmed away!)", null, LanWebRemoteRouter.sanitizeWallpaperFilename("photo.jpg\u0000"))
        checkEq("leading NUL byte rejected (not trimmed away!)", null, LanWebRemoteRouter.sanitizeWallpaperFilename("\u0000photo.jpg"))
        checkEq("trailing CRLF rejected (not trimmed away!)", null, LanWebRemoteRouter.sanitizeWallpaperFilename("photo.jpg\r\n"))
        checkEq("non-image ext rejected", null, LanWebRemoteRouter.sanitizeWallpaperFilename("script.sh"))
        checkEq("double ext evil.jpg.php rejected", null, LanWebRemoteRouter.sanitizeWallpaperFilename("evil.jpg.php"))
        checkEq("space rejected", null, LanWebRemoteRouter.sanitizeWallpaperFilename("my photo.jpg"))
        checkEq("empty stem .jpg rejected", null, LanWebRemoteRouter.sanitizeWallpaperFilename(".jpg"))

        val jpgBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00)
        val htmlBytes = "<html><script>alert(1)</script></html>".toByteArray()

        checkEq("valid JPEG magic", true, LanWebRemoteRouter.hasValidImageMagic(jpgBytes, "a.jpg"))
        checkEq("valid PNG magic", true, LanWebRemoteRouter.hasValidImageMagic(pngBytes, "a.png"))
        checkEq("PNG disguised as JPG rejected", false, LanWebRemoteRouter.hasValidImageMagic(pngBytes, "a.jpg"))
        checkEq("JPEG disguised as PNG rejected", false, LanWebRemoteRouter.hasValidImageMagic(jpgBytes, "a.png"))
        checkEq("HTML disguised as PNG rejected", false, LanWebRemoteRouter.hasValidImageMagic(htmlBytes, "a.png"))
    }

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
    // 9. WolSender & CustomShortcuts: Independent 102-Byte AMD/RFC Magic Packet Oracle + Real UDP Wire
    // -------------------------------------------------------------------------

    private fun refBuildMagicPacket(macBytes: ByteArray): ByteArray {
        require(macBytes.size == 6)
        val out = ByteArray(102)
        for (i in 0 until 6) out[i] = 0xFF.toByte()
        for (r in 0 until 16) {
            for (j in 0 until 6) {
                out[6 + r * 6 + j] = macBytes[j]
            }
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
            check("WoL magic packet exact 102B byte-for-byte match for '$input'", expectedPkt.contentEquals(actualPkt))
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

        // Strict canonical decimal broadcast IP & subnet derivation
        checkEq("broadcast valid 192.168.1.255", "192.168.1.255", CustomShortcuts.normalizeBroadcastIp("192.168.1.255"))
        checkEq("broadcast valid 10.0.0.255", "10.0.0.255", CustomShortcuts.normalizeBroadcastIp("10.0.0.255"))
        for (badIp in listOf("", "bad", "0.0.0.0", "+1.2.3.4", "-0.0.0.0", "192.168.01.255", "192.168.256.1", "1.2.3", "1.2.3.4.5", "192.168.1.-1")) {
            checkEq("broadcast invalid '$badIp' falls back to 255.255.255.255", "255.255.255.255", CustomShortcuts.normalizeBroadcastIp(badIp))
        }
        checkEq("deriveSubnetBroadcast valid", "192.168.1.255", CustomShortcuts.deriveSubnetBroadcast("192.168.1.50"))
        for (badLocal in listOf("", "bad", "192.168.1.0", "192.168.1.255", "+10.0.0.1", "000192.168.1.10", "192.168.01.5", "192.168.1.+5")) {
            checkEq("deriveSubnetBroadcast rejects '$badLocal'", null, CustomShortcuts.deriveSubnetBroadcast(badLocal))
        }

        // Real localhost UDP DatagramSocket wire test of WolSender.send!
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
        val recvThread = Thread {
            try {
                val dp = DatagramPacket(received, received.size)
                receiverReady.countDown()
                recvSock.receive(dp)
                receivedLen = dp.length
            } catch (_: Throwable) {
            } finally {
                receiverDone.countDown()
            }
        }
        recvThread.start()
        try {
            receiverReady.await(2, TimeUnit.SECONDS)
            val res = WolSender.send(
                target = WolTarget("LabPC", "a4-bb-6d-12-34-56", "127.0.0.1"),
                localIp = "",
                port = recvPort
            )
            check("WolSender.send succeeded on loopback UDP:$recvPort", res.success, res.message)
            check("WolSender UDP receiver got datagram", receiverDone.await(3, TimeUnit.SECONDS))
            checkEq("WolSender real UDP datagram exact length 102", 102, receivedLen)
            if (receivedLen == 102) {
                check("WolSender real UDP 102 bytes match independent AMD/RFC Magic Packet oracle", expectedWirePkt.contentEquals(received.copyOf(102)))
            }
        } finally {
            recvSock.close()
        }
    }

    // -------------------------------------------------------------------------
    // 10. RootBridgeClient: Command Injection Fuzzing + Real Temp-Dir Filesystem Traps
    // -------------------------------------------------------------------------

    private fun testRootBridgeInjectionFuzzAndTempDirTraps() {
        // Package allowlist / denylist
        checkEq("SmartTube allowed", true, RootBridgeClient.isAllowedForceStopPackage("org.smarttube.stable"))
        for (protectedPkg in listOf(
            "android", "system", "com.android.systemui", "com.will.ambienthome",
            "com.android.bluetooth", "com.android.shell", "com.android.bootfix",
            "com.android.inputmethod.latin", "com.android.tv.settings", "com.android.permissioncontroller"
        )) {
            checkEq("protected pkg '$protectedPkg' blocked", false, RootBridgeClient.isAllowedForceStopPackage(protectedPkg))
        }

        val injectionPayloads = listOf(
            "org.a;id", "org.a|id", "org.a&&id", "org.a\$(id)", "org.a`id`",
            "org.a\nSLEEP", "org.a\rSLEEP", "org.a\u0000b", "org.a b",
            ".com.foo", "com.foo.", "com..foo", "nodot", "a." + "b".repeat(130),
            "../../etc/passwd", "org.a'\"\\"
        )
        for (bad in injectionPayloads) {
            checkEq("pkg injection '$bad' blocked", false, RootBridgeClient.isAllowedForceStopPackage(bad))
        }

        // Volume ID validation (aligned with ambient_remote_bridge.sh protected volume blocklist)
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

        // Real temp-dir filesystem tests via *ToDir helpers!
        val tmpRoot = Files.createTempDirectory("ambient_bridge_test").toFile()
        try {
            // 1. Validation rejections MUST happen BEFORE touching filesystem (even on missing FIFO)
            checkEq("sendKeyToDir 0 -> invalid_keycode", "invalid_keycode", RootBridgeClient.sendKeyToDir(tmpRoot, 0).error)
            checkEq("sendKeyToDir -1 -> invalid_keycode", "invalid_keycode", RootBridgeClient.sendKeyToDir(tmpRoot, -1).error)
            checkEq("sendKeyToDir 301 -> invalid_keycode", "invalid_keycode", RootBridgeClient.sendKeyToDir(tmpRoot, 301).error)

            for (badVerb in listOf("", "sleep", "REBOOT", "SLEEP\n", "SLEEP\u0000", "KEY 23", "PASTE;id")) {
                checkEq("sendSimpleToDir '$badVerb' -> invalid_verb", "invalid_verb", RootBridgeClient.sendSimpleToDir(tmpRoot, badVerb).error)
            }
            for (badFps in listOf(-1, 1, 23, 29, 48, 59, 61, 120, 144, Int.MAX_VALUE)) {
                checkEq("sendAfrToDir $badFps -> invalid_afr_mode", "invalid_afr_mode", RootBridgeClient.sendAfrToDir(tmpRoot, badFps).error)
            }
            // Trailing newline / CR / NUL injection MUST NOT be silently trimmed away!
            checkEq("sendForceStopToDir trailing LF rejected", "forbidden_package", RootBridgeClient.sendForceStopToDir(tmpRoot, "org.smarttube.stable\n").error)
            checkEq("sendForceStopToDir trailing NUL rejected", "forbidden_package", RootBridgeClient.sendForceStopToDir(tmpRoot, "org.smarttube.stable\u0000").error)
            checkEq("sendForceStopToDir leading NUL rejected", "forbidden_package", RootBridgeClient.sendForceStopToDir(tmpRoot, "\u0000org.smarttube.stable").error)
            checkEq("sendEjectToDir trailing CRLF rejected", "invalid_volume", RootBridgeClient.sendEjectToDir(tmpRoot, "public:8,1\r\n").error)
            checkEq("sendEjectToDir trailing NUL rejected", "invalid_volume", RootBridgeClient.sendEjectToDir(tmpRoot, "public:8,1\u0000").error)
            for (protectedVol in listOf(
                "emulated", "emulated:0", "private", "private:179,3",
                "stub", "stub:0", "EMULATED:0", "Private:179,3", "STUB:1"
            )) {
                checkEq("sendEjectToDir protected '$protectedVol' -> invalid_volume pre-FIFO", "invalid_volume", RootBridgeClient.sendEjectToDir(tmpRoot, protectedVol).error)
            }

            // 2. Missing FIFO
            checkEq("missing FIFO: isAvailableInDir false", false, RootBridgeClient.isAvailableInDir(tmpRoot))
            checkEq("missing FIFO: sendKeyToDir 23 -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendKeyToDir(tmpRoot, 23).error)
            checkEq("missing FIFO: sendSimpleToDir SLEEP -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendSimpleToDir(tmpRoot, "SLEEP").error)
            checkEq("missing FIFO: sendAfrToDir 24 -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendAfrToDir(tmpRoot, 24).error)
            checkEq("missing FIFO: sendForceStopToDir valid -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendForceStopToDir(tmpRoot, "org.smarttube.stable").error)
            checkEq("missing FIFO: sendEjectToDir valid -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendEjectToDir(tmpRoot, "public:8,1").error)

            // 3. Regular file trap in place of remote.fifo (MUST refuse and leave 0 bytes written!)
            val trapFile = File(tmpRoot, "remote.fifo")
            trapFile.writeText("")
            checkEq("regular file trap: isAvailableInDir false", false, RootBridgeClient.isAvailableInDir(tmpRoot))
            val trapRes = RootBridgeClient.sendKeyToDir(tmpRoot, 23)
            checkEq("regular file trap: rejected as bridge_not_fifo", "bridge_not_fifo", trapRes.error)
            checkEq("regular file trap: 0 bytes written", 0L, trapFile.length())
            trapFile.delete()

            // 4. Directory trap in place of remote.fifo
            trapFile.mkdir()
            checkEq("directory trap: isAvailableInDir false", false, RootBridgeClient.isAvailableInDir(tmpRoot))
            checkEq("directory trap: rejected as bridge_not_fifo", "bridge_not_fifo", RootBridgeClient.sendSimpleToDir(tmpRoot, "WAKE").error)
            trapFile.delete()

            // 5. Symlink trap in place of remote.fifo (runs whenever OS permits symlinks, e.g. Linux CI / elevated Windows)
            val canary = File(tmpRoot, "canary.txt").apply { writeText("UNTOUCHED") }
            val symCreated = try {
                Files.createSymbolicLink(trapFile.toPath(), canary.toPath())
                true
            } catch (_: Throwable) {
                false
            }
            if (symCreated) {
                checkEq("symlink trap: isAvailableInDir false", false, RootBridgeClient.isAvailableInDir(tmpRoot))
                val symRes = RootBridgeClient.sendKeyToDir(tmpRoot, 23)
                checkEq("symlink trap: rejected as bridge_not_fifo", "bridge_not_fifo", symRes.error)
                checkEq("symlink trap: canary target file untouched", "UNTOUCHED", canary.readText())
                Files.deleteIfExists(trapFile.toPath())
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 11. WeatherClient Adversarial Parsing & Negative Monotonic Clock Backoff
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

        // Rejected forecasts
        checkEq("empty object forecast -> null", null, WeatherClient.parseForecastJson("{}", "X", 0L))
        checkEq("string temperature_2m -> null", null, WeatherClient.parseForecastJson("""{"current":{"temperature_2m":"5.0"}}""", "X", 0L))
        checkEq("null temperature_2m -> null", null, WeatherClient.parseForecastJson("""{"current":{"temperature_2m":null}}""", "X", 0L))

        // Exhaustive WMO mapping checks
        checkEq("WMO 0 -> CLEAR", WeatherIcon.CLEAR, WeatherClient.mapWmoCode(0).first)
        checkEq("WMO 2 -> PARTLY_CLOUDY", WeatherIcon.PARTLY_CLOUDY, WeatherClient.mapWmoCode(2).first)
        checkEq("WMO 48 -> FOG", WeatherIcon.FOG, WeatherClient.mapWmoCode(48).first)
        checkEq("WMO 55 -> RAIN", WeatherIcon.RAIN, WeatherClient.mapWmoCode(55).first)
        checkEq("WMO 82 -> RAIN", WeatherIcon.RAIN, WeatherClient.mapWmoCode(82).first)
        checkEq("WMO 86 -> SNOW", WeatherIcon.SNOW, WeatherClient.mapWmoCode(86).first)
        checkEq("WMO 99 -> STORM", WeatherIcon.STORM, WeatherClient.mapWmoCode(99).first)
        checkEq("WMO 999 out-of-range -> CLOUDY", WeatherIcon.CLOUDY, WeatherClient.mapWmoCode(999).first)

        // Geocoding rejects out-of-range coords & empty names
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

        // Negative monotonic clock origin (System.nanoTime() / 1e6 can be negative!) + in-flight dedup lock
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

            // Concurrent in-flight deduplication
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
                WeatherClient.fetchForecastWith(cfg, force = false) {
                    callCounter.incrementAndGet()
                    validJson
                }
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
    // 12. OnlineWallpaperProvider: Adversarial URL/SSRF Security + Negative Clock + Cache
    // -------------------------------------------------------------------------

    private fun testOnlineWallpaperUrlSecurityAndNegativeClockBackoff() {
        // Allowed URLs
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

        // Rejected SSRF / spoofing / malformed DNS / control-char URLs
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

        // Bounded UTF-8 reader exact 256 KiB boundary
        val exactCap = ByteArray(OnlineWallpaperProvider.MAX_HTTP_JSON_BYTES) { 'a'.code.toByte() }
        checkEq("bounded reader accepts exact 256KiB", OnlineWallpaperProvider.MAX_HTTP_JSON_BYTES, OnlineWallpaperProvider.readBoundedUtf8(ByteArrayInputStream(exactCap))?.length)
        val overCap = ByteArray(OnlineWallpaperProvider.MAX_HTTP_JSON_BYTES + 1) { 'a'.code.toByte() }
        checkEq("bounded reader rejects 256KiB + 1B", null, OnlineWallpaperProvider.readBoundedUtf8(ByteArrayInputStream(overCap)))

        // Bing & Wikimedia adversarial parsing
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

        // Negative monotonic clock origin for BOTH 15m failure backoff and 12h refresh cooldown!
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

        // Stream magic check (1-byte chunked + 8000B vs 8001B threshold) & cache pruning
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

            val pngPayload = ByteArray(9000) { 0x41 }.apply {
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47).copyInto(this, 0)
            }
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
    // 13. SystemStatusHelper: Adversarial /proc/meminfo, Thermal, GPU Devfreq & Network Model
    // -------------------------------------------------------------------------

    private fun testSystemStatusAdversarialMemThermalGpuAndNetwork() {
        val tmpRoot = Files.createTempDirectory("ambient_sys_hard_test").toFile()
        try {
            // /proc/meminfo: realistic, 64-bit large RAM (no 32-bit overflow), negative corrupt, avail > total clamped
            val fNormal = File(tmpRoot, "mem_normal.txt").apply {
                writeText("MemTotal:\t 4012340 kB\nMemFree: 512000 kB\nMemAvailable:\t2910400 kB\n")
            }
            checkEq("meminfo tabs normal", 4_012_340L to 2_910_400L, SystemStatusHelper.readMemInfoKbFrom(fNormal))

            val fLarge64 = File(tmpRoot, "mem_64gb.txt").apply {
                writeText("MemTotal:       67108864 kB\nMemAvailable:   50331648 kB\n")
            }
            checkEq("meminfo 64 GiB no 32-bit overflow", 67_108_864L to 50_331_648L, SystemStatusHelper.readMemInfoKbFrom(fLarge64))

            val fNeg = File(tmpRoot, "mem_neg.txt").apply {
                writeText("MemTotal:       -1024 kB\nMemAvailable:   -512 kB\n")
            }
            checkEq("meminfo negative corrupt returns 0,0", 0L to 0L, SystemStatusHelper.readMemInfoKbFrom(fNeg))

            val fAvailGtTotal = File(tmpRoot, "mem_gt.txt").apply {
                writeText("MemTotal:       2000000 kB\nMemAvailable:   9999999 kB\n")
            }
            checkEq("meminfo avail > total clamped to total", 2_000_000L to 2_000_000L, SystemStatusHelper.readMemInfoKbFrom(fAvailGtTotal))

            checkEq("meminfo missing file returns 0,0", 0L to 0L, SystemStatusHelper.readMemInfoKbFrom(File(tmpRoot, "does_not_exist")))

            // Thermal zones: prefers soc-thermal; NEVER leaks skipped battery zone as fallback!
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

            // GPU devfreq: fast-path, generic, kHz, ignores dmc, NO Long->Int signed overflow!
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

            // SystemStatus & DiagnosticsSnapshot model checks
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
    // 14. SleepTimerController Generation State Machine & Smart Tick Delays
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
    // 15. Wave-1 Harsh Tests: RFC 9110/9112 Host, Expect, Dup Headers, 405/429
    // -------------------------------------------------------------------------

    private fun testRfcHostExpectDupHeadersAndStatusHeaders() {
        val validHosts = listOf(
            "localhost", "localhost:8765", "127.0.0.1", "127.0.0.1:8765",
            "192.168.1.50:8765", "tv.local", "tv-box.home.local:8080", "localhost.",
            "[::1]", "[::1]:8765", "[fe80::1]:8080", "[::ffff:192.168.1.5]:8765"
        )
        for (h in validHosts) {
            checkEq("isValidHttpHost accepts '$h'", true, LanWebRemoteRouter.isValidHttpHost(h))
        }
        val invalidHosts = listOf(
            "", "   ", "evil.com/path", "user@localhost", "localhost:0", "localhost:65536",
            "localhost:abc", "localhost:", "localhost:080", "local host", "localhost:80:80",
            "[::1", "::1", "[]", "[:::1]", "[::1::2]", "[1:2:3:4:5:6:7:8:9]", "[not-v6]",
            "localhost\r\nX: 1", "-bad.local", "bad-.local", "a..b", ".a.b",
            "999.999.999.999", "192.168.01.1", "localhost?q=1", "localhost#f"
        )
        for (h in invalidHosts) {
            checkEq("isValidHttpHost rejects '$h'", false, LanWebRemoteRouter.isValidHttpHost(h))
        }

        // Direct sanitizeHeaderValue CTL stripping (CR, LF, NUL, C0, DEL) while preserving printable ASCII + TAB
        checkEq(
            "sanitizeHeaderValue strips CR/LF/NUL/C0/DEL preserves printable+TAB",
            "application/json;\tcharset=utf-8",
            LanWebRemoteServer.sanitizeHeaderValue("application/json;\r\n\u0000\u0007\u001F\tcharset=utf-8\u007F")
        )
        checkEq(
            "sanitizeHeaderValue empty after pure CTLs",
            "",
            LanWebRemoteServer.sanitizeHeaderValue("\r\n\u0000\u0001\u000B\u000C\u001F\u007F")
        )
        checkEq(
            "sanitizeHeaderValue preserves full printable ASCII + TAB",
            "GET, POST\t; v=1!~",
            LanWebRemoteServer.sanitizeHeaderValue("GET, POST\t; v=1!~")
        )

        val backend = FakeBackend(pin = "739104")
        val router = LanWebRemoteRouter(backend)
        val server = LanWebRemoteServer(port = 0, router = router, socketTimeoutMs = 1500, headerDeadlineMs = 2000L, bodyDeadlineMs = 2000L)
        checkEq("RFC server starts", true, server.start())
        val port = server.boundPort()
        try {
            // Host header matrix on live TCP
            checkEq("HTTP/1.1 missing Host -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\n\r\n")))
            checkEq("HTTP/1.1 dup Host same case -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nHost: localhost\r\n\r\n")))
            checkEq("HTTP/1.1 dup Host mixed case -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nhOsT: 127.0.0.1\r\n\r\n")))
            checkEq("HTTP/1.1 bad Host slash -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: evil.com/x\r\n\r\n")))
            checkEq("HTTP/1.1 bad Host port -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost:99999\r\n\r\n")))
            checkEq("HTTP/1.1 IPv6 Host [::1]:8765 -> 200", 200, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: [::1]:8765\r\n\r\n")))
            checkEq("HTTP/1.0 no Host -> 200", 200, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.0\r\n\r\n")))
            checkEq("HTTP/1.0 malformed Host -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.0\r\nHost: user@evil\r\n\r\n")))

            // Expect header matrix on live TCP
            val exp417 = rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nExpect: bogus-expect\r\nContent-Length: 11\r\n\r\n{\"code\":23}")
            checkEq("unknown Expect -> 417", 417, parseHttpStatus(exp417))
            check("417 reason phrase", exp417.startsWith("HTTP/1.1 417 Expectation Failed\r\n"))
            verifySecurityHeaders("417 response", exp417)
            checkEq("duplicate Expect mixed case -> 400", 400, parseHttpStatus(rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nExpect: 100-continue\r\nexpect: 100-continue\r\nContent-Length: 11\r\n\r\n{\"code\":23}")))

            val http10Exp = rawHttp(port, "POST /api/key HTTP/1.0\r\nX-Auth-Token: 739104\r\nExpect: 100-continue\r\nContent-Length: 11\r\n\r\n{\"code\":23}")
            check("HTTP/1.0 Expect never emits 100 Continue", !http10Exp.contains("100 Continue"))
            checkEq("HTTP/1.0 Expect completes 200", 200, parseHttpStatus(http10Exp))

            val unauthExp = rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 000000\r\nExpect: 100-continue\r\nContent-Length: 5000\r\n\r\n")
            check("unauth Expect never emits 100 Continue", !unauthExp.contains("100 Continue"))
            checkEq("unauth Expect returns 401 before body", 401, parseHttpStatus(unauthExp))

            val bigExp = rawHttp(port, "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nX-Filename: a.jpg\r\nExpect: 100-continue\r\nContent-Length: 20000000\r\n\r\n")
            check("oversized Expect never emits 100 Continue", !bigExp.contains("100 Continue"))
            checkEq("oversized Expect returns 413 before body", 413, parseHttpStatus(bigExp))

            val badFnExp = rawHttp(port, "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nX-Filename: ../evil.sh\r\nExpect: 100-continue\r\nContent-Length: 500000\r\n\r\n")
            check("bad filename Expect never emits 100 Continue", !badFnExp.contains("100 Continue"))
            checkEq("bad filename pre-validated 400 before body", 400, parseHttpStatus(badFnExp))

            // Duplicate X-Filename & obs-fold rejection
            checkEq("dup X-Filename same case -> 400", 400, parseHttpStatus(rawHttp(port, "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nX-Filename: a.jpg\r\nX-Filename: b.jpg\r\nContent-Length: 4\r\n\r\n1234")))
            checkEq("dup X-Filename mixed case -> 400", 400, parseHttpStatus(rawHttp(port, "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nX-Filename: a.jpg\r\nx-filename: b.jpg\r\nContent-Length: 4\r\n\r\n1234")))
            checkEq("obs-fold space continuation -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nX-A: v1\r\n v2\r\n\r\n")))
            checkEq("obs-fold tab continuation -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nX-A: v1\r\n\tv2\r\n\r\n")))

            // Case-sensitive verbs, 405 Allow, pre-body 405/404/GET-body rejection
            val lowerGet = rawHttp(port, "get /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
            checkEq("lowercase verb 'get' -> 405", 405, parseHttpStatus(lowerGet))
            check("405 lowercase verb includes Allow: GET, POST", lowerGet.contains("Allow: GET, POST\r\n"))

            val postRoot = rawHttp(port, "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 50000\r\n\r\n")
            checkEq("POST / with stalled body -> immediate 405", 405, parseHttpStatus(postRoot))
            check("POST / includes Allow: GET", postRoot.contains("Allow: GET\r\n"))

            val postPing = rawHttp(port, "POST /api/ping HTTP/1.1\r\nHost: localhost\r\nContent-Length: 50000\r\n\r\n")
            checkEq("POST /api/ping with stalled body -> immediate 405", 405, parseHttpStatus(postPing))
            check("POST /api/ping includes Allow: GET", postPing.contains("Allow: GET\r\n"))

            val postUnknown = rawHttp(port, "POST /unknown/path HTTP/1.1\r\nHost: localhost\r\nContent-Length: 50000\r\n\r\n")
            checkEq("POST /unknown/path with stalled body -> immediate 404", 404, parseHttpStatus(postUnknown))

            val getBodyPing = rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nContent-Length: 10\r\n\r\n")
            checkEq("GET /api/ping with CL>0 -> 400 bad_content_length", 400, parseHttpStatus(getBodyPing))

            val getBodyWp = rawHttp(port, "GET /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 5000000\r\n\r\n")
            checkEq("GET /api/wallpaper with CL>0 -> 400 before body", 400, parseHttpStatus(getBodyWp))

            // 429 Retry-After: 15 on live TCP (5 bad attempts lock auth -> 6th gets 429)
            repeat(5) {
                rawHttp(port, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 111111\r\n\r\n")
            }
            val lockedResp = rawHttp(port, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            checkEq("live TCP lockout -> 429", 429, parseHttpStatus(lockedResp))
            check("live TCP 429 includes Retry-After: 15", lockedResp.contains("Retry-After: 15\r\n"))
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 16. Wave-1 Harsh Tests: Strict Query, Trickle Slowloris, Linger, 500, Upload Sem, Restart, 20-Thread Lockout
    // -------------------------------------------------------------------------

    private fun testStrictQuerySteadyTrickleSlowlorisLingerAndLifecycle() {
        // Pure splitAndDecodeTarget strictness
        val okTarget = LanWebRemoteRouter.splitAndDecodeTarget("/api/wallpaper?name=my+photo.jpg&tag=%D0%9F%D1%80%D0%B8%D0%B2%D0%B5%D1%82")
        check("valid UTF-8 query decoded", okTarget != null && okTarget.first == "/api/wallpaper" && okTarget.second["name"] == "my photo.jpg" && okTarget.second["tag"] == "Привет")
        val exact64 = "/api/ping?" + (1..64).joinToString("&") { "k$it=v$it" }
        check("64 query params accepted", LanWebRemoteRouter.splitAndDecodeTarget(exact64)?.second?.size == 64)
        val over64 = "/api/ping?" + (1..65).joinToString("&") { "k$it=v$it" }
        val badTargets = listOf(
            "", "relative", "/api/ping#frag", "/api/ping?a=1#frag",
            "/api/ping?a=%ZZ", "/api/ping?a=%2", "/api/ping?a=%",
            "/api/ping?a=%FF", "/api/ping?a=%C0%AF", "/api/ping?a=%E2%82",
            "/api/ping?a=%00", "/api/%00ping", "/api/ping?name=a.jpg&name=b.jpg",
            "/api/ping?=val", "/api/ping\u007F", "/api/ping?a=\u0001", over64
        )
        for (bt in badTargets) {
            checkEq("splitAndDecodeTarget rejects '$bt'", null, LanWebRemoteRouter.splitAndDecodeTarget(bt))
        }

        // Steady-trickle Slowloris (available() > 0 / continuous trickle faster than socketTimeout)
        val trickleBackend = FakeBackend(pin = "739104")
        val trickleServer = LanWebRemoteServer(
            port = 0,
            router = LanWebRemoteRouter(trickleBackend),
            socketTimeoutMs = 2000,
            headerDeadlineMs = 220L,
            bodyDeadlineMs = 220L
        )
        checkEq("trickle server starts", true, trickleServer.start())
        val tPort = trickleServer.boundPort()
        try {
            // Query rejection over live TCP
            checkEq("live TCP fragment # -> 400", 400, parseHttpStatus(rawHttp(tPort, "GET /api/ping#x HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("live TCP dup query HPP -> 400", 400, parseHttpStatus(rawHttp(tPort, "GET /api/ping?a=1&a=2 HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("live TCP bad %FF query -> 400", 400, parseHttpStatus(rawHttp(tPort, "GET /api/ping?a=%FF HTTP/1.1\r\nHost: localhost\r\n\r\n")))

            val t0 = System.nanoTime()
            val hdrTrickle = Socket("127.0.0.1", tPort).use { s ->
                s.tcpNoDelay = true
                s.soTimeout = 2000
                val out = s.getOutputStream()
                val inp = s.getInputStream()
                try {
                    out.write("GET /api/ping HTTP/1.1\r\nHost: localhost\r\nX-T: ".toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    repeat(60) {
                        if (inp.available() > 0) return@repeat
                        out.write('a'.code)
                        out.flush()
                        Thread.sleep(15L)
                    }
                } catch (_: Throwable) {}
                readHttpIgnoringReset(inp)
            }
            val hdrElapsedMs = (System.nanoTime() - t0) / 1_000_000L
            check("steady-trickle Slowloris header -> 408 (elapsed=${hdrElapsedMs}ms)", hdrTrickle.startsWith("HTTP/1.1 408 Request Timeout\r\n"), hdrTrickle.take(80))

            val t1 = System.nanoTime()
            val bodyTrickle = Socket("127.0.0.1", tPort).use { s ->
                s.tcpNoDelay = true
                s.soTimeout = 2000
                val out = s.getOutputStream()
                val inp = s.getInputStream()
                try {
                    out.write("POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 4000\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    repeat(60) {
                        if (inp.available() > 0) return@repeat
                        out.write(' '.code)
                        out.flush()
                        Thread.sleep(15L)
                    }
                } catch (_: Throwable) {}
                readHttpIgnoringReset(inp)
            }
            val bodyElapsedMs = (System.nanoTime() - t1) / 1_000_000L
            check("steady-trickle Slowloris body -> 408 (elapsed=${bodyElapsedMs}ms)", bodyTrickle.startsWith("HTTP/1.1 408 Request Timeout\r\n"), bodyTrickle.take(80))

            // Strict read (NO readHttpIgnoringReset!) under 32 KiB body blast: lingering close delivers 401 and 413 cleanly!
            val blast32k = ByteArray(32 * 1024) { 'x'.code.toByte() }
            val strict401 = Socket("127.0.0.1", tPort).use { s ->
                s.soTimeout = 2500
                val out = s.getOutputStream()
                out.write("POST /api/text HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 000000\r\nContent-Length: ${blast32k.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                try { out.write(blast32k); out.flush() } catch (_: Throwable) {}
                String(s.getInputStream().readAllBytes(), Charsets.UTF_8)
            }
            checkEq("strict-read 401 under 32KiB body blast (no TCP RST)", 401, parseHttpStatus(strict401))

            val strict413 = Socket("127.0.0.1", tPort).use { s ->
                s.soTimeout = 2500
                val out = s.getOutputStream()
                out.write("POST /api/text HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: ${LanWebRemoteRouter.MAX_JSON_BYTES + 100}\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                try { out.write(blast32k); out.flush() } catch (_: Throwable) {}
                String(s.getInputStream().readAllBytes(), Charsets.UTF_8)
            }
            checkEq("strict-read 413 under 32KiB body blast (no TCP RST)", 413, parseHttpStatus(strict413))
        } finally {
            trickleServer.stop()
        }

        // Backend throw -> HTTP 500 JSON + security headers
        val throwingBackend = object : LanWebRemoteRouter.Backend {
            override fun currentPin(): String = "739104"
            override fun htmlShell(): ByteArray = ByteArray(0)
            override fun statusJson(): Map<String, Any?> = throw IllegalStateException("boom")
            override fun dispatchKeyOrText(keyCode: Int?, text: String?): Pair<Boolean, String> = false to "x"
            override fun dispatchApp(action: String, pkg: String): Pair<Boolean, String> = false to "x"
            override fun dispatchAction(action: String, params: Map<String, Any?>): Pair<Boolean, String> = false to "x"
            override fun saveWallpaper(safeFileName: String, bytes: ByteArray): Pair<Boolean, String> = false to "x"
        }
        val errServer = LanWebRemoteServer(port = 0, router = LanWebRemoteRouter(throwingBackend))
        checkEq("500-test server starts", true, errServer.start())
        try {
            val resp500 = rawHttp(errServer.boundPort(), "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            checkEq("backend throw -> HTTP 500", 500, parseHttpStatus(resp500))
            check("500 JSON error code", resp500.contains("\"error\":\"internal_error\""))
            verifySecurityHeaders("500 response", resp500)
        } finally {
            errServer.stop()
        }

        // Concurrent wallpaper upload Semaphore(1) + stop() active-socket abort + start->stop->start restart
        val inUpload = CountDownLatch(1)
        val releaseUpload = CountDownLatch(1)
        val uploadBackend = object : LanWebRemoteRouter.Backend {
            override fun currentPin(): String = "739104"
            override fun htmlShell(): ByteArray = ByteArray(0)
            override fun statusJson(): Map<String, Any?> = mapOf("ok" to true)
            override fun dispatchKeyOrText(keyCode: Int?, text: String?): Pair<Boolean, String> = true to "ok"
            override fun dispatchApp(action: String, pkg: String): Pair<Boolean, String> = true to "ok"
            override fun dispatchAction(action: String, params: Map<String, Any?>): Pair<Boolean, String> = true to "ok"
            override fun saveWallpaper(safeFileName: String, bytes: ByteArray): Pair<Boolean, String> {
                inUpload.countDown()
                releaseUpload.await(3, TimeUnit.SECONDS)
                return true to "saved:$safeFileName"
            }
        }
        val upServer = LanWebRemoteServer(port = 0, router = LanWebRemoteRouter(uploadBackend), socketTimeoutMs = 3000)
        checkEq("upload-gate server starts", true, upServer.start())
        val uPort = upServer.boundPort()
        try {
            val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
            val wpReq = "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nX-Filename: w1.jpg\r\nContent-Length: ${jpg.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1) + jpg
            var firstResp = ""
            val firstDone = CountDownLatch(1)
            Thread {
                firstResp = rawHttpBytes(uPort, wpReq)
                firstDone.countDown()
            }.start()
            check("first upload entered backend", inUpload.await(2, TimeUnit.SECONDS))
            val secondResp = rawHttpBytes(uPort, wpReq)
            checkEq("concurrent second upload -> 503", 503, parseHttpStatus(secondResp))
            check("concurrent second upload includes Retry-After: 1", secondResp.contains("Retry-After: 1\r\n"))
            releaseUpload.countDown()
            check("first upload finished", firstDone.await(3, TimeUnit.SECONDS))
            checkEq("first upload -> 200", 200, parseHttpStatus(firstResp))
            val thirdResp = rawHttpBytes(uPort, wpReq)
            checkEq("third upload after semaphore release -> 200", 200, parseHttpStatus(thirdResp))

            // Active-socket abort on stop()
            val idleClient = Socket("127.0.0.1", uPort)
            idleClient.soTimeout = 2000
            idleClient.getOutputStream().write("GET /api/ping HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
            idleClient.getOutputStream().flush()
            Thread.sleep(40L)
            val stopStart = System.nanoTime()
            upServer.stop()
            val closedResult = try {
                idleClient.getInputStream().read()
            } catch (_: SocketException) {
                -1
            } finally {
                try { idleClient.close() } catch (_: Throwable) {}
            }
            val stopElapsedMs = (System.nanoTime() - stopStart) / 1_000_000L
            check("stop() aborts active client socket promptly (rc=$closedResult, ${stopElapsedMs}ms)", closedResult < 0 && stopElapsedMs < 1000L)
            checkEq("isRunning false after stop()", false, upServer.isRunning())

            // start -> stop -> start restart
            checkEq("restart same server instance succeeds", true, upServer.start())
            checkEq("restarted server serves ping 200", 200, parseHttpStatus(rawHttp(upServer.boundPort(), "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")))
        } finally {
            upServer.stop()
        }

        // 20-thread concurrent auth lockout: exact 5x401 + 15x429
        val lockServer = LanWebRemoteServer(port = 0, router = LanWebRemoteRouter(FakeBackend(pin = "739104")), socketTimeoutMs = 3000)
        checkEq("20-thread lockout server starts", true, lockServer.start())
        val lPort = lockServer.boundPort()
        try {
            val n = 20
            val ready = CountDownLatch(n)
            val go = CountDownLatch(1)
            val done = CountDownLatch(n)
            val c401 = AtomicInteger(0)
            val c429 = AtomicInteger(0)
            val c429Retry = AtomicInteger(0)
            for (i in 0 until n) {
                Thread {
                    try {
                        ready.countDown()
                        go.await(5, TimeUnit.SECONDS)
                        val resp = rawHttp(lPort, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 000000\r\n\r\n")
                        when (parseHttpStatus(resp)) {
                            401 -> c401.incrementAndGet()
                            429 -> {
                                c429.incrementAndGet()
                                if (resp.contains("Retry-After: 15\r\n")) c429Retry.incrementAndGet()
                            }
                        }
                    } finally {
                        done.countDown()
                    }
                }.start()
            }
            ready.await(5, TimeUnit.SECONDS)
            go.countDown()
            check("20-thread lockout finished", done.await(10, TimeUnit.SECONDS))
            checkEq("20-thread lockout exact 5x 401", 5, c401.get())
            checkEq("20-thread lockout exact 15x 429", 15, c429.get())
            checkEq("20-thread lockout all 429 carry Retry-After: 15", 15, c429Retry.get())
        } finally {
            lockServer.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 17. Wave-1 Harsh Tests: Turkish Locale, Router CTL-Before-Trim & Pure Config Validators
    // -------------------------------------------------------------------------

    private fun testLocaleTurkishRouterCtlAndPureConfigPatchValidators() {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            checkEq("tr_TR sanitize IMG_01.JPG", "IMG_01.jpg", LanWebRemoteRouter.sanitizeWallpaperFilename("IMG_01.JPG"))
            checkEq("tr_TR sanitize ICON.PNG", "ICON.png", LanWebRemoteRouter.sanitizeWallpaperFilename("ICON.PNG"))
            val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            checkEq("tr_TR hasValidImageMagic IMG.JPG", true, LanWebRemoteRouter.hasValidImageMagic(jpg, "IMG.JPG"))

            val trBackend = FakeBackend(pin = "739104")
            val trRouter = LanWebRemoteRouter(trBackend)
            val auth = mapOf("X-Auth-Token" to "739104")
            checkEq("tr_TR action HDMI_SLEEP -> 200", 200, trRouter.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"HDMI_SLEEP"}""".toByteArray())).status)
            checkEq("tr_TR action HDMI_SLEEP normalized ascii", "hdmi_sleep", trBackend.lastAction)
            checkEq("tr_TR action WIFI_RECONNECT -> 200", 200, trRouter.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"WIFI_RECONNECT"}""".toByteArray())).status)
            checkEq("tr_TR action WIFI_RECONNECT normalized ascii", "wifi_reconnect", trBackend.lastAction)

            val trPatch = LanWebRemoteRouter.applyRemoteConfigPatch(LauncherState(), mapOf("clockStyle" to "thin")) { null }
            checkEq("tr_TR clockStyle 'thin' -> THIN", AmbientClockStyle.THIN, trPatch.first?.appearance?.clockStyle)
            checkEq("tr_TR RootBridgeClient blocks COM.WILL.AMBIENTHOME", false, RootBridgeClient.isAllowedForceStopPackage("COM.WILL.AMBIENTHOME"))
        } finally {
            Locale.setDefault(prevLocale)
        }

        // Router CTL-before-trim, extraHeaders, resultResponse error+message, dup X-Filename
        val failBackend = object : LanWebRemoteRouter.Backend {
            override fun currentPin(): String = "739104"
            override fun htmlShell(): ByteArray = "<html></html>".toByteArray()
            override fun statusJson(): Map<String, Any?> = mapOf("ok" to true)
            override fun dispatchKeyOrText(keyCode: Int?, text: String?): Pair<Boolean, String> = false to "bridge_busy"
            override fun dispatchApp(action: String, pkg: String): Pair<Boolean, String> = false to "app_not_found"
            override fun dispatchAction(action: String, params: Map<String, Any?>): Pair<Boolean, String> = false to "home_not_active"
            override fun saveWallpaper(safeFileName: String, bytes: ByteArray): Pair<Boolean, String> = false to "storage_write_failed"
        }
        val router = LanWebRemoteRouter(failBackend)
        val auth = mapOf("X-Auth-Token" to "739104")

        checkEq("handleApp rejects trailing LF package", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/launch", headers = auth, body = """{"package":"org.smarttube.stable\n"}""".toByteArray())).status)
        checkEq("handleApp rejects leading TAB package", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/launch", headers = auth, body = """{"package":"\torg.smarttube.stable"}""".toByteArray())).status)
        checkEq("handleAction rejects trailing CRLF action", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"night_toggle\r\n"}""".toByteArray())).status)
        checkEq("handleAction rejects DEL char action", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"wol\u007F"}""".toByteArray())).status)

        val failActRes = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/action", headers = auth, body = """{"action":"ambient_now"}""".toByteArray()))
        val failActBody = failActRes.body.toString(Charsets.UTF_8)
        checkEq("backend failure -> 400", 400, failActRes.status)
        check("resultResponse failure contains error AND message", failActBody.contains("\"error\":\"home_not_active\"") && failActBody.contains("\"message\":\"home_not_active\""), failActBody)

        val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val dupFnRes = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper", headers = mapOf("X-Auth-Token" to "739104", "X-Filename" to "a.jpg", "x-filename" to "b.jpg"), body = jpg))
        checkEq("router dup X-Filename -> 400 invalid_filename", 400, dupFnRes.status)
        check("router dup X-Filename error code", dupFnRes.body.toString(Charsets.UTF_8).contains("invalid_filename"))

        val m405 = router.route(LanWebRemoteRouter.HttpRequest("DELETE", "/api/status", headers = auth))
        checkEq("router DELETE -> 405", 405, m405.status)
        checkEq("router 405 Allow header", "GET, POST", m405.extraHeaders["Allow"])
        val pPing405 = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/ping"))
        checkEq("router POST /api/ping -> 405", 405, pPing405.status)
        checkEq("router POST /api/ping Allow GET", "GET", pPing405.extraHeaders["Allow"])

        // Pure parseSleepTimerMinutes & parseAfrFps
        checkEq("sleep 0 valid", 0, LanWebRemoteRouter.parseSleepTimerMinutes(mapOf("minutes" to 0)))
        checkEq("sleep 240 valid", 240, LanWebRemoteRouter.parseSleepTimerMinutes(mapOf("minutes" to 240)))
        for (bad in listOf<Any?>(null, -1, 241, 15.5, "15", true)) {
            checkEq("sleep rejects $bad", null, LanWebRemoteRouter.parseSleepTimerMinutes(mapOf("minutes" to bad)))
        }
        checkEq("sleep missing key -> null", null, LanWebRemoteRouter.parseSleepTimerMinutes(emptyMap()))

        for (fps in listOf(0, 24, 25, 30, 50, 60)) {
            checkEq("afr fps=$fps valid", fps, LanWebRemoteRouter.parseAfrFps(mapOf("fps" to fps)))
            checkEq("afr mode=$fps valid", fps, LanWebRemoteRouter.parseAfrFps(mapOf("mode" to fps)))
        }
        checkEq("afr empty params -> null (NEVER silent 0)", null, LanWebRemoteRouter.parseAfrFps(emptyMap()))
        checkEq("afr fractional 23.976 -> null", null, LanWebRemoteRouter.parseAfrFps(mapOf("fps" to 23.976)))
        checkEq("afr string '24' -> null", null, LanWebRemoteRouter.parseAfrFps(mapOf("fps" to "24")))
        checkEq("afr 120 -> null", null, LanWebRemoteRouter.parseAfrFps(mapOf("fps" to 120)))
        checkEq("afr bad explicit fps does not fall through to mode", null, LanWebRemoteRouter.parseAfrFps(mapOf("fps" to "bad", "mode" to 24)))

        // Pure applyRemoteConfigPatch matrix
        val base = LauncherState(
            appearance = AppearanceState(clockStyle = AmbientClockStyle.THIN),
            features = FeatureState(
                night = NightConfig(NightMode.AUTO, 22, 7, 55),
                weather = WeatherConfig("Казань", 55.79, 49.11),
                wol = WolTarget("ДомПК", "AA:BB:CC:DD:EE:FF", "255.255.255.255")
            )
        )
        val noWeatherKey = LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("nightStart" to 21)) { null }
        checkEq("omitted weatherCity preserves weather", base.features.weather, noWeatherKey.first?.features?.weather)
        checkEq("nightStart updated to 21", 21, noWeatherKey.first?.features?.night?.startHour)

        val clearWeather = LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("weatherCity" to "")) { null }
        checkEq("empty weatherCity clears weather", WeatherConfig(), clearWeather.first?.features?.weather)

        val explicitCoords = LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("weatherCity" to "Томск", "weatherLat" to 56.5, "weatherLon" to 84.97)) { null }
        checkEq("explicit valid coords saved", WeatherConfig("Томск", 56.5, 84.97), explicitCoords.first?.features?.weather)

        val searchOk = LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("weatherCity" to "Сочи")) { WeatherConfig("Сочи", 43.6, 39.73) }
        checkEq("searchCity hit saved", "Сочи", searchOk.first?.features?.weather?.cityName)
        checkEq("searchCity miss -> city_not_found", "city_not_found", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("weatherCity" to "Nowhere")) { null }.second)

        val badCoordCases = listOf(
            mapOf("weatherCity" to "X", "weatherLat" to 90.1, "weatherLon" to 10.0),
            mapOf("weatherCity" to "X", "weatherLat" to -90.1, "weatherLon" to 10.0),
            mapOf("weatherCity" to "X", "weatherLat" to 10.0, "weatherLon" to 180.1),
            mapOf("weatherCity" to "X", "weatherLat" to Double.NaN, "weatherLon" to 10.0),
            mapOf("weatherCity" to "X", "weatherLat" to 55.0),
            mapOf("weatherLat" to 55.0, "weatherLon" to 37.0),
            mapOf("weatherCity" to "", "weatherLat" to 55.0, "weatherLon" to 37.0)
        )
        for ((idx, p) in badCoordCases.withIndex()) {
            val r = LanWebRemoteRouter.applyRemoteConfigPatch(base, p) { null }
            checkEq("bad coords #$idx rejected -> invalid_coordinates", null to "invalid_coordinates", r)
        }
        checkEq("non-string city -> invalid_city", null to "invalid_city", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("weatherCity" to 123)) { null })
        checkEq("CTL city -> invalid_city", null to "invalid_city", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("weatherCity" to "MSK\n")) { null })

        checkEq("nightStart -1 -> invalid_night_hours", null to "invalid_night_hours", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("nightStart" to -1)) { null })
        checkEq("nightEnd 24 -> invalid_night_hours", null to "invalid_night_hours", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("nightEnd" to 24)) { null })
        checkEq("nightStart fractional -> invalid_night_hours", null to "invalid_night_hours", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("nightStart" to 22.5)) { null })
        checkEq("invalid clockStyle -> invalid_clock_style", null to "invalid_clock_style", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("clockStyle" to "NEON")) { null })
        checkEq("valid clockStyle analog -> ANALOG", AmbientClockStyle.ANALOG, LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("clockStyle" to "analog")) { null }.first?.appearance?.clockStyle)

        val normMac = LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "11-22-33-44-55-66")) { null }
        checkEq("wolMac normalized", "11:22:33:44:55:66", normMac.first?.features?.wol?.mac)
        checkEq("wolMac bad -> invalid_mac", null to "invalid_mac", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "not-a-mac")) { null })
        checkEq("wolMac non-string -> invalid_mac", null to "invalid_mac", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to 42)) { null })
        checkEq("wolMac CTL -> invalid_mac", null to "invalid_mac", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "AA:BB:CC:DD:EE:FF\n")) { null })

        val standaloneName = LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolName" to "  Игровой ПК  ")) { null }
        checkEq("standalone wolName updated", "Игровой ПК", standaloneName.first?.features?.wol?.name)
        checkEq("standalone wolName preserves MAC", "AA:BB:CC:DD:EE:FF", standaloneName.first?.features?.wol?.mac)
        val blankName = LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolName" to "   ")) { null }
        checkEq("blank wolName falls back to existing", "ДомПК", blankName.first?.features?.wol?.name)
        val longName = LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolName" to "A".repeat(50))) { null }
        checkEq("long wolName capped to 32 chars", 32, longName.first?.features?.wol?.name?.length)
        checkEq("CTL wolName -> invalid_wol_name", null to "invalid_wol_name", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolName" to "PC\u0000")) { null })
        checkEq("atomic reject on partial bad field", null to "invalid_night_hours", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "11:22:33:44:55:66", "nightStart" to 99)) { null })
    }

    // -------------------------------------------------------------------------
    // 18. Wave-1 Harsh Tests: RootBridgeClient FifoOps Fault Injection & Daemon Parity
    // -------------------------------------------------------------------------

    private fun testRootBridgeFifoOpsFaultInjectionAndDaemonParity() {
        // All 16 protected packages blocked case-insensitively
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
        // 118B limit & digit-leading segment parity with ambient_remote_bridge.sh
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
            // Non-directory & symlink filesDir traps
            val notDir = File(tmpRoot, "file_not_dir").apply { writeText("x") }
            checkEq("non-dir filesDir rejected", "bridge_fifo_missing", RootBridgeClient.sendKeyToDir(notDir, 23).error)
            val realDir = File(tmpRoot, "real_dir").apply { mkdirs() }
            val symDir = File(tmpRoot, "sym_dir")
            val symDirOk = try { Files.createSymbolicLink(symDir.toPath(), realDir.toPath()); true } catch (_: Throwable) { false }
            if (symDirOk) {
                checkEq("symlink filesDir isAvailable false", false, RootBridgeClient.isAvailableInDir(symDir))
                checkEq("symlink filesDir sendKey rejected", "bridge_fifo_missing", RootBridgeClient.sendKeyToDir(symDir, 23).error)
            }

            // Fault-injectable FifoOps
            var lstatVal = true
            var fstatVal = true
            var openHandler: () -> Any = { Object() }
            var writeHandler: (ByteArray) -> Int = { it.size }
            var closeCount = 0
            var openCount = 0
            var writeCount = 0
            var lastWritten = ""

            RootBridgeClient.fifoOps = object : RootBridgeClient.FifoOps {
                override fun lstatIsFifo(path: String): Boolean = lstatVal
                override fun openWriteNonBlockNoFollow(path: String): Any { openCount++; return openHandler() }
                override fun fstatIsFifo(handle: Any): Boolean = fstatVal
                override fun write(handle: Any, bytes: ByteArray, offset: Int, length: Int): Int {
                    writeCount++
                    lastWritten = String(bytes, offset, length, Charsets.UTF_8)
                    return writeHandler(bytes)
                }
                override fun close(handle: Any) { closeCount++ }
            }

            // Happy paths + availability
            checkEq("FifoOps isAvailable true", true, RootBridgeClient.isAvailableInDir(realDir))
            checkEq("FifoOps KEY 23 ok", true, RootBridgeClient.sendKeyToDir(realDir, 23).ok)
            checkEq("FifoOps KEY payload", "KEY 23\n", lastWritten)
            checkEq("FifoOps closed FD", 1, closeCount)

            checkEq("FifoOps FORCESTOP ok", true, RootBridgeClient.sendForceStopToDir(realDir, "org.smarttube.stable").ok)
            checkEq("FifoOps FORCESTOP payload", "FORCESTOP org.smarttube.stable\n", lastWritten)
            checkEq("FifoOps AFR 24 ok", true, RootBridgeClient.sendAfrToDir(realDir, 24).ok)
            checkEq("FifoOps AFR payload", "AFR 24\n", lastWritten)

            // lstat -> fstat TOCTOU
            fstatVal = false; closeCount = 0
            checkEq("TOCTOU fstat non-FIFO -> bridge_not_fifo", "bridge_not_fifo", RootBridgeClient.sendSimpleToDir(realDir, "WAKE").error)
            checkEq("TOCTOU still closed FD", 1, closeCount)
            fstatVal = true

            // lstat non-FIFO
            lstatVal = false; openCount = 0
            checkEq("lstat non-FIFO -> bridge_not_fifo", "bridge_not_fifo", RootBridgeClient.sendKeyToDir(realDir, 23).error)
            checkEq("lstat non-FIFO never called open", 0, openCount)
            lstatVal = true

            // POSIX errno mappings on open & write
            openHandler = { throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.ENXIO, 6) }
            checkEq("ENXIO -> bridge_not_running", "bridge_not_running", RootBridgeClient.sendKeyToDir(realDir, 23).error)
            openHandler = { throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.EACCES, 13) }
            checkEq("EACCES -> bridge_permission_denied", "bridge_permission_denied", RootBridgeClient.sendKeyToDir(realDir, 23).error)
            openHandler = { throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.ELOOP, 40) }
            checkEq("ELOOP -> bridge_not_fifo", "bridge_not_fifo", RootBridgeClient.sendKeyToDir(realDir, 23).error)
            openHandler = { throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.ENOENT, 2) }
            checkEq("ENOENT -> bridge_fifo_missing", "bridge_fifo_missing", RootBridgeClient.sendKeyToDir(realDir, 23).error)

            openHandler = { Object() }
            closeCount = 0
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

            // EINTR retry on open (2 EINTR -> succeeds on 3rd; 3 EINTR -> fails)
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

            // EINTR retry on write + short write + unexpected IO throw
            openHandler = { Object() }
            writeCount = 0; closeCount = 0
            writeHandler = { b ->
                if (writeCount <= 2) throw RootBridgeClient.FifoErrnoException(RootBridgeClient.FifoError.EINTR, 4)
                b.size
            }
            checkEq("write EINTR x2 then ok succeeds", true, RootBridgeClient.sendKeyToDir(realDir, 23).ok)
            checkEq("write EINTR retried 3 total attempts", 3, writeCount)
            checkEq("write EINTR closed FD", 1, closeCount)

            closeCount = 0
            writeHandler = { b -> b.size - 1 }
            checkEq("short write -> bridge_short_write", "bridge_short_write", RootBridgeClient.sendKeyToDir(realDir, 23).error)
            checkEq("short write closed FD", 1, closeCount)

            closeCount = 0
            writeHandler = { throw RuntimeException("unexpected io") }
            checkEq("unexpected throw -> bridge_io_error", "bridge_io_error", RootBridgeClient.sendKeyToDir(realDir, 23).error)
            checkEq("unexpected throw closed FD", 1, closeCount)
        } finally {
            RootBridgeClient.fifoOps = origOps
            tmpRoot.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 19. Wave-1 Harsh Tests: WolSender LAN-Only Guard, Port Bounds, Interface Broadcasts
    // -------------------------------------------------------------------------

    private fun testWolSenderLanGuardAndDestinations() {
        for (okIp in listOf("255.255.255.255", "192.168.1.255", "10.0.15.255", "172.16.0.255", "169.254.255.255", "127.0.0.1")) {
            check("WolSender allows IPv4 '$okIp'", WolSender.parseAllowedIpv4Bytes(okIp) != null)
        }
        for (badIp in listOf("8.8.8.8", "1.1.1.1", "224.0.0.1", "239.255.255.250", "100.64.0.255", "0.0.0.0", "192.168.01.255", "evil.example", "192.168.1.255\n")) {
            checkEq("WolSender rejects non-LAN/malformed '$badIp'", null, WolSender.parseAllowedIpv4Bytes(badIp))
            val res = WolSender.send(WolTarget("PC", "AA:BB:CC:DD:EE:FF", badIp), localIp = "192.168.1.50", port = 9)
            checkEq("WolSender.send blocks explicit '$badIp'", false, res.success)
        }
        for (badPort in listOf(-1, 0, 65536)) {
            checkEq("WolSender.send rejects port $badPort", false, WolSender.send(WolTarget("PC", "AA:BB:CC:DD:EE:FF", "127.0.0.1"), "", badPort).success)
        }
        val defaultDests = WolSender.resolveDestinations(
            WolTarget("PC", "AA:BB:CC:DD:EE:FF", ""),
            localIp = "192.168.1.50",
            interfaceBroadcasts = listOf("10.0.15.255", "192.168.1.255", "8.8.8.8", "127.255.255.255")
        )
        checkEq("default WOL dests deduplicated & WAN/loopback filtered", listOf("255.255.255.255", "192.168.1.255", "10.0.15.255"), defaultDests)

        val explicitDests = WolSender.resolveDestinations(
            WolTarget("PC", "AA:BB:CC:DD:EE:FF", "192.168.1.255"),
            localIp = "192.168.1.50",
            interfaceBroadcasts = listOf("10.0.15.255")
        )
        checkEq("explicit LAN WOL dests deduped without unrelated ifaces", listOf("192.168.1.255"), explicitDests)

        // Normalized MAC in success message
        val recvSock = DatagramSocket(0, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        try {
            val res = WolSender.send(WolTarget("PC", "a4-bb-6d-12-34-56", "127.0.0.1"), "", recvSock.localPort)
            check("WolSender success message contains normalized uppercase MAC", res.success && res.message.contains("A4:BB:6D:12:34:56"), res.message)
        } finally {
            recvSock.close()
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun parseHttpStatus(rawResp: String): Int {
        val firstLine = rawResp.substringBefore("\r\n")
        val parts = firstLine.split(' ')
        if (parts.size < 2 || !parts[0].startsWith("HTTP/1.")) return -1
        return parts[1].toIntOrNull() ?: -1
    }

    private fun verifySecurityHeaders(label: String, rawResp: String) {
        val head = rawResp.substringBefore("\r\n\r\n")
        val body = rawResp.substringAfter("\r\n\r\n", "")
        check("sec-hdr [$label] X-Content-Type-Options: nosniff", head.contains("X-Content-Type-Options: nosniff"))
        check("sec-hdr [$label] X-Frame-Options: DENY", head.contains("X-Frame-Options: DENY"))
        check("sec-hdr [$label] Referrer-Policy: no-referrer", head.contains("Referrer-Policy: no-referrer"))
        check("sec-hdr [$label] Cache-Control: no-store", head.contains("Cache-Control: no-store"))
        check("sec-hdr [$label] CSP frame-ancestors 'none'", head.contains("Content-Security-Policy:") && head.contains("frame-ancestors 'none'"))
        check("sec-hdr [$label] no wildcard CORS", !head.contains("Access-Control-Allow-Origin"))
        val clLine = head.split("\r\n").firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
        val declaredLen = clLine?.substringAfter(':')?.trim()?.toIntOrNull()
        checkEq("sec-hdr [$label] Content-Length matches body bytes", body.toByteArray(Charsets.UTF_8).size, declaredLen)
    }

    private fun readHttpIgnoringReset(inp: InputStream): String {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        try {
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                baos.write(buf, 0, n)
            }
        } catch (_: SocketException) {
        }
        return baos.toByteArray().toString(Charsets.UTF_8)
    }

    private fun rawHttp(port: Int, payload: String): String =
        rawHttpBytes(port, payload.toByteArray(Charsets.ISO_8859_1))

    private fun rawHttpBytes(port: Int, payload: ByteArray): String =
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 2500
            s.getOutputStream().write(payload)
            s.getOutputStream().flush()
            readHttpIgnoringReset(s.getInputStream())
        }

    private class FakeBackend(private val pin: String) : LanWebRemoteRouter.Backend {
        @Volatile var pinReads: Int = 0
        @Volatile var lastKey: Int? = null
        @Volatile var lastText: String? = null
        @Volatile var lastAction: String? = null
        @Volatile var lastWallpaperName: String? = null

        override fun currentPin(): String {
            pinReads++
            return pin
        }
        override fun htmlShell(): ByteArray = "<html><body>Ambient Home Remote</body></html>".toByteArray()
        override fun statusJson(): Map<String, Any?> = mapOf("ok" to true, "version" to "3.1.0")
        override fun dispatchKeyOrText(keyCode: Int?, text: String?): Pair<Boolean, String> {
            lastKey = keyCode
            lastText = text
            return true to "ok"
        }
        override fun dispatchApp(action: String, pkg: String): Pair<Boolean, String> = true to "$action:$pkg"
        override fun dispatchAction(action: String, params: Map<String, Any?>): Pair<Boolean, String> {
            lastAction = action
            return true to action
        }
        override fun saveWallpaper(safeFileName: String, bytes: ByteArray): Pair<Boolean, String> {
            lastWallpaperName = safeFileName
            return true to "saved"
        }
    }
}
