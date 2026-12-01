package com.will.ambienthome.data

import com.will.ambienthome.model.APP_VERSION
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AppearanceState
import com.will.ambienthome.model.FeatureState
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.MiniQr
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WebRemoteProtocol
import com.will.ambienthome.model.WolTarget
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hard-Test Suite for LAN Web Remote (Server, Router, WebRemoteProtocol, IpRateLimiter & MiniQr).
 * Runs directly on JVM with REAL localhost raw TCP sockets + independent QR round-trip oracle.
 */
object LanWebRemoteTest {

    private var passed = 0
    private var failed = 0

    private fun check(name: String, condition: Boolean, detail: String = "") {
        if (condition) passed++ else {
            failed++
            System.err.println("  FAIL [$name]${if (detail.isNotEmpty()) ": $detail" else ""}")
        }
    }

    private fun <T> checkEq(name: String, expected: T, actual: T) =
        check(name, expected == actual, "expected=$expected actual=$actual")

    private fun req(
        m: String,
        p: String,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
        query: Map<String, String> = emptyMap(),
        remoteIp: String = ""
    ) = LanWebRemoteRouter.HttpRequest(m, p, query, headers, body.toByteArray(Charsets.UTF_8), remoteIp)

    @JvmStatic
    fun main(args: Array<String>) {
        testWebRemoteProtocolRateLimiterAndScreenshotFileGuard()
        testMiniQrStructureReedSolomonAndIndependentRoundTripDecode()
        testV32EndpointsBackupDockScreenshotRebootAndPerIpLockout()
        testRawSocketFragmentedAndRfcHeaders()
        testRawSocketAdversarialSecurity()
        testConcurrent20ClientBurst()
        testServerHardeningDeadlinesAnd503()
        testAuthConstantTimeAndLockout()
        testRoutingAndWallpaperUploadSecurity()
        testRfcHostExpectDupHeadersAndStatusHeaders()
        testStrictQuerySteadyTrickleSlowlorisLingerAndLifecycle()
        testLocaleTurkishRouterCtlAndPureConfigPatchValidators()

        println("LanWebRemoteTest: passed=$passed failed=$failed")
        if (failed > 0) System.exit(1)
    }

    // -------------------------------------------------------------------------
    // 1. WebRemoteProtocol: APP_VERSION, WebP, Per-IP RateLimiter & Screenshot Guard
    // -------------------------------------------------------------------------

    private fun testWebRemoteProtocolRateLimiterAndScreenshotFileGuard() {
        checkEq("APP_VERSION SSOT is 3.2.0", "3.2.0", APP_VERSION)
        checkEq("WebRemoteProtocol accepts .webp filename", "tv_wall-1.webp", WebRemoteProtocol.sanitizeWallpaperFilename("tv_wall-1.WEBP"))
        val webpBytes = ByteArray(16).apply {
            "RIFF".toByteArray().copyInto(this, 0)
            "WEBP".toByteArray().copyInto(this, 8)
        }
        checkEq("WebRemoteProtocol accepts valid WebP magic", true, WebRemoteProtocol.hasValidImageMagic(webpBytes, "a.webp"))
        checkEq("WebRemoteProtocol rejects truncated 11B WebP", false, WebRemoteProtocol.hasValidImageMagic(webpBytes.copyOf(11), "a.webp"))
        checkEq("WebRemoteProtocol rejects RIFF+WAVE as WebP", false, WebRemoteProtocol.hasValidImageMagic("RIFF1234WAVEabcd".toByteArray(), "a.webp"))

        // Per-IP rate limiter isolation + exact 15s expiry + 64-entry bounded LRU eviction
        var nowMs = -5_000_000L
        val lim = WebRemoteProtocol.IpRateLimiter(maxFailures = 5, lockoutMs = 15_000L, maxEntries = 64, clockMs = { nowMs })
        repeat(5) { checkEq("IP A bad #$it -> 401", 401, lim.evaluate("192.168.1.99") { false }) }
        checkEq("IP A locked -> 429 even with valid PIN", 429, lim.evaluate("192.168.1.99") { true })
        checkEq("IP B NOT locked -> 0 with valid PIN", 0, lim.evaluate("192.168.1.10") { true })
        checkEq("IP C gets 401 (not 429) on first bad PIN", 401, lim.evaluate("192.168.1.11") { false })
        nowMs += 14_999L
        checkEq("IP A still locked at 14.999s", 429, lim.evaluate("192.168.1.99") { true })
        nowMs += 1L
        checkEq("IP A unlocks at exact 15.000s", 0, lim.evaluate("192.168.1.99") { true })

        // > 64 distinct failing IPs MUST stay strictly bounded at <= 64 and evict oldest
        val capLim = WebRemoteProtocol.IpRateLimiter(maxFailures = 5, lockoutMs = 15_000L, maxEntries = 64, clockMs = { nowMs })
        repeat(5) { capLim.evaluate("10.0.0.1") { false } }
        checkEq("oldest IP 10.0.0.1 locked initially", 429, capLim.evaluate("10.0.0.1") { true })
        for (i in 2..90) {
            capLim.evaluate("10.0.0.$i") { false }
            check("LRU cap never exceeds 64 (i=$i)", capLim.trackedIpCount() <= 64)
        }
        checkEq("LRU cap holds exactly 64 entries after 90 distinct IPs", 64, capLim.trackedIpCount())
        checkEq("evicted oldest IP 10.0.0.1 no longer blocks", 0, capLim.evaluate("10.0.0.1") { true })

        // Screenshot PNG reader: valid PNG, non-PNG, >maxBytes, symlink rejection
        val tmpDir = Files.createTempDirectory("ambient_shot_test").toFile()
        try {
            val validPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01)
            val goodFile = File(tmpDir, "remote_shot.png").apply { writeBytes(validPng) }
            check("valid PNG read ok", WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, goodFile)?.contentEquals(validPng) == true)
            checkEq("oversized PNG rejected", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, goodFile, maxBytes = 9))

            val badFile = File(tmpDir, "bad.png").apply { writeText("NOT_A_PNG_FILE") }
            checkEq("non-PNG rejected", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, badFile))

            val symFile = File(tmpDir, "sym.png")
            val symOk = try { Files.createSymbolicLink(symFile.toPath(), goodFile.toPath()); true } catch (_: Throwable) { false }
            if (symOk) {
                checkEq("symlink screenshot rejected fail-closed", null, WebRemoteProtocol.readValidatedScreenshotPng(tmpDir, symFile))
            }
        } finally {
            tmpDir.deleteRecursively()
        }

        // Regression guard (HK1 RK3528 live screencap takes ~4.0s): LanWebRemoteService timeout >= 8000ms + non-blocking lock/interrupt safety
        val svcFile = listOf(
            File("src/com/will/ambienthome/LanWebRemoteService.kt"),
            File("launcher/src/com/will/ambienthome/LanWebRemoteService.kt"),
            File("../src/com/will/ambienthome/LanWebRemoteService.kt")
        ).firstOrNull { it.isFile }
        check("LanWebRemoteService.kt located", svcFile != null)
        if (svcFile != null) {
            val svcSrc = svcFile.readText(Charsets.UTF_8)
            val m = Regex("""SCREENSHOT_TIMEOUT_MS\s*=\s*([0-9_]+)L""").find(svcSrc)
            val parsedMs = m?.groupValues?.get(1)?.replace("_", "")?.toLongOrNull() ?: -1L
            check("LanWebRemoteService SCREENSHOT_TIMEOUT_MS >= 8000ms", parsedMs >= 8_000L, "actual=$parsedMs")
            checkEq("LanWebRemoteService SCREENSHOT_TIMEOUT_MS exact 8000ms", 8_000L, parsedMs)
            check("LanWebRemoteService uses ReentrantLock + tryLock (no 4/4 worker starvation)", svcSrc.contains("ReentrantLock()") && svcSrc.contains("screenshotLock.tryLock()"))
            check("LanWebRemoteService checks interrupt during screenshot poll (no shutdown CPU spin)", svcSrc.contains("!Thread.currentThread().isInterrupted") && svcSrc.contains("sleepInterruptibly(50L)"))
            check("LanWebRemoteService stamps lastScreenshotMs in finally (post-completion 2s cooldown)", Regex("""finally\s*\{[^}]*lastScreenshotMs\s*=\s*LanWebRemoteRouter\.monotonicClockMs\(\)""").containsMatchIn(svcSrc))
        }
    }

    // -------------------------------------------------------------------------
    // 2. MiniQr: ISO/IEC 18004 Structure, RS Poly & Independent Round-Trip Oracle
    // -------------------------------------------------------------------------

    private fun testMiniQrStructureReedSolomonAndIndependentRoundTripDecode() {
        // ISO/IEC 18004 Table A.1 degree-7 generator polynomial: [127, 122, 154, 164, 11, 68, 117]
        checkEq("RS degree-7 poly matches ISO Table A.1", listOf(127, 122, 154, 164, 11, 68, 117), MiniQr.rsGeneratorPoly(7).toList())

        val vectors = listOf(
            "http://10.0.0.1" to 1,                             // 15B -> V1 (21x21)
            "http://192.168.0.50:8765" to 2,                    // 24B -> V2 (25x25)
            "http://[fe80::1234:5678:9abc:def0]:8765" to 3,     // 39B -> V3 (29x29)
            "http://192.168.0.50:8765/" + "a".repeat(53) to 4   // 78B -> V4 (33x33)
        )
        for ((text, expectedVer) in vectors) {
            val m = MiniQr.encode(text)
            val expectedSize = 17 + expectedVer * 4
            checkEq("QR '$text' version", expectedVer, m.version)
            checkEq("QR '$text' size", expectedSize, m.size)
            check("QR '$text' 3 valid 7x7 finders + dark module + timing", verifyQrStructuralInvariants(m))
            val decoded = independentDecodeQrByteMode(m)
            checkEq("QR '$text' independent round-trip decode + RS=0", text, decoded)
        }
        checkEq("QR > 78 UTF-8 bytes returns null via encodeOrNull", null, MiniQr.encodeOrNull("x".repeat(79)))
        checkEq("QR out-of-bounds get returns false", false, MiniQr.encode("hi").get(-1, 0) || MiniQr.encode("hi").get(99, 99))
    }

    private fun verifyQrStructuralInvariants(m: MiniQr.Matrix): Boolean {
        val s = m.size
        val origins = listOf(0 to 0, s - 7 to 0, 0 to s - 7)
        for ((ox, oy) in origins) {
            for (dy in 0 until 7) for (dx in 0 until 7) {
                val want = dx == 0 || dx == 6 || dy == 0 || dy == 6 || (dx in 2..4 && dy in 2..4)
                if (m.get(ox + dx, oy + dy) != want) return false
            }
        }
        for (i in 8 until s - 8) {
            if (m.get(i, 6) != (i % 2 == 0) || m.get(6, i) != (i % 2 == 0)) return false
        }
        return m.get(8, s - 8)
    }

    /** Independent verifier: reads both format copies, validates BCH, unmasks, checks RS syndrome == 0, decodes UTF-8. */
    private fun independentDecodeQrByteMode(m: MiniQr.Matrix): String? {
        val s = m.size
        var f1 = 0
        for (i in 0..5) if (m.get(8, i)) f1 = f1 or (1 shl i)
        if (m.get(8, 7)) f1 = f1 or (1 shl 6)
        if (m.get(8, 8)) f1 = f1 or (1 shl 7)
        if (m.get(7, 8)) f1 = f1 or (1 shl 8)
        for (i in 9 until 15) if (m.get(14 - i, 8)) f1 = f1 or (1 shl i)

        var f2 = 0
        for (i in 0 until 8) if (m.get(s - 1 - i, 8)) f2 = f2 or (1 shl i)
        for (i in 8 until 15) if (m.get(8, s - 15 + i)) f2 = f2 or (1 shl i)
        if (f1 != f2) return null

        val unmaskedFmt = f1 xor 0x5412
        // Verify BCH(15,5) divisibility by 0x537
        var bch = unmaskedFmt
        for (bit in 14 downTo 10) if (((bch ushr bit) and 1) != 0) bch = bch xor (0x537 shl (bit - 10))
        if (bch != 0) return null
        val eccBits = (unmaskedFmt ushr 13) and 0x3
        val mask = (unmaskedFmt ushr 10) and 0x7
        if (eccBits != 0b01) return null

        val isFunc = BooleanArray(s * s)
        fun markRect(x0: Int, y0: Int, x1: Int, y1: Int) {
            for (y in maxOf(0, y0)..minOf(s - 1, y1)) for (x in maxOf(0, x0)..minOf(s - 1, x1)) isFunc[y * s + x] = true
        }
        markRect(0, 0, 8, 8); markRect(s - 8, 0, s - 1, 8); markRect(0, s - 8, 8, s - 1)
        for (i in 0 until s) { isFunc[6 * s + i] = true; isFunc[i * s + 6] = true }
        if (m.version >= 2) { val c = s - 7; markRect(c - 2, c - 2, c + 2, c + 2) }

        val dataCwCnt = intArrayOf(0, 19, 34, 55, 80)[m.version]
        val ecCwCnt = intArrayOf(0, 7, 10, 15, 20)[m.version]
        val totalCw = dataCwCnt + ecCwCnt
        val cw = ByteArray(totalCw)
        var bitIdx = 0
        var right = s - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until s) for (j in 0 until 2) {
                val x = right - j
                val y = if (((right + 1) and 2) == 0) s - 1 - vert else vert
                if (!isFunc[y * s + x] && bitIdx < totalCw * 8) {
                    val inv = when (mask) {
                        0 -> (x + y) % 2 == 0; 1 -> y % 2 == 0; 2 -> x % 3 == 0; 3 -> (x + y) % 3 == 0
                        4 -> ((y / 2) + (x / 3)) % 2 == 0; 5 -> (x * y) % 2 + (x * y) % 3 == 0
                        6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                        else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                    }
                    val bit = m.get(x, y) xor inv
                    if (bit) cw[bitIdx ushr 3] = (cw[bitIdx ushr 3].toInt() or (1 shl (7 - (bitIdx and 7)))).toByte()
                    bitIdx++
                }
            }
            right -= 2
        }
        // Verify Reed-Solomon parity matches exact data codewords (0 errors)
        val expectedEc = MiniQr.computeReedSolomon(cw.copyOf(dataCwCnt), ecCwCnt)
        for (i in 0 until ecCwCnt) if (cw[dataCwCnt + i] != expectedEc[i]) return null

        // Decode Byte mode payload
        val mode = (cw[0].toInt() and 0xF0) ushr 4
        if (mode != 0b0100) return null
        val len = ((cw[0].toInt() and 0x0F) shl 4) or ((cw[1].toInt() and 0xF0) ushr 4)
        if (len > dataCwCnt - 2) return null
        val out = ByteArray(len) { i ->
            (((cw[i + 1].toInt() and 0x0F) shl 4) or ((cw[i + 2].toInt() and 0xF0) ushr 4)).toByte()
        }
        return String(out, Charsets.UTF_8)
    }

    // -------------------------------------------------------------------------
    // 2b. v3.2.0 Endpoints: Manifest, Backup, Dock, Screenshot, Volume/Media, Reboot & Per-IP Lockout
    // -------------------------------------------------------------------------

    private fun testV32EndpointsBackupDockScreenshotRebootAndPerIpLockout() {
        val validPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D)
        var shotResult: Pair<ByteArray?, String> = validPng to ""
        var lastDock = ""
        var importedJson = ""
        var actionCalls = 0
        val backend = FakeBackend(
            pin = "739104",
            actionHandler = { act, _ -> actionCalls++; true to act },
            backupExporter = { """{"schemaVersion":3,"appearance":{"homeMode":"DOCK"}}""" },
            backupImporter = { raw ->
                importedJson = raw
                if (raw.contains("schemaVersion")) true to "backup_restored" else false to "invalid_backup"
            },
            dockHandler = { op, pkg, dir -> lastDock = "$op:$pkg:$dir"; true to "dock_updated" },
            screenshotHandler = { shotResult }
        )
        val auth = mapOf("X-Auth-Token" to "739104")
        var nowMs = 10_000L
        val router = LanWebRemoteRouter(backend, clockMs = { nowMs })

        // Public GET /manifest.json + POST 405
        val man = router.route(req("GET", "/manifest.json"))
        checkEq("GET /manifest.json -> 200", 200, man.status)
        checkEq("GET /manifest.json Content-Type", "application/manifest+json; charset=utf-8", man.contentType)
        val manBody = man.body.toString(Charsets.UTF_8)
        check("manifest has standalone + theme_color + start_url", manBody.contains("\"display\":\"standalone\"") && manBody.contains("\"theme_color\":\"#090d14\"") && manBody.contains("\"start_url\":\"/\""))
        val manPost = router.route(req("POST", "/manifest.json"))
        check("POST /manifest.json -> 405 Allow GET", manPost.status == 405 && manPost.extraHeaders["Allow"] == "GET")

        // New endpoints require auth
        for ((m, p) in listOf("GET" to "/api/backup", "POST" to "/api/backup", "POST" to "/api/dock", "GET" to "/api/screenshot")) {
            val fresh = LanWebRemoteRouter(backend)
            checkEq("$m $p without PIN -> 401", 401, fresh.route(req(m, p)).status)
        }

        // GET / POST /api/backup
        val exp = router.route(req("GET", "/api/backup", headers = auth))
        checkEq("GET /api/backup -> 200", 200, exp.status)
        check("GET /api/backup attachment header", exp.extraHeaders["Content-Disposition"]?.contains("ambient_home_backup.json") == true)
        check("GET /api/backup omits PIN", !exp.body.toString(Charsets.UTF_8).contains("739104"))
        checkEq("POST /api/backup empty -> 400", 400, router.route(req("POST", "/api/backup", "", auth)).status)
        checkEq("POST /api/backup bad schema -> 400", 400, router.route(req("POST", "/api/backup", "{}", auth)).status)
        checkEq("POST /api/backup valid -> 200", 200, router.route(req("POST", "/api/backup", """{"schemaVersion":3}""", auth)).status)
        check("POST /api/backup passed raw JSON", importedJson.contains("schemaVersion"))

        // POST /api/dock
        checkEq("dock pin -> 200", 200, router.route(req("POST", "/api/dock", """{"op":"pin","package":"org.smarttube.stable"}""", auth)).status)
        checkEq("dock pin captured", "pin:org.smarttube.stable:", lastDock)
        checkEq("dock move up -> 200", 200, router.route(req("POST", "/api/dock", """{"op":"move","package":"org.smarttube.stable","direction":"up"}""", auth)).status)
        checkEq("dock move captured", "move:org.smarttube.stable:up", lastDock)
        checkEq("dock move bad dir -> 400", 400, router.route(req("POST", "/api/dock", """{"op":"move","package":"org.smarttube.stable","direction":"left"}""", auth)).status)
        checkEq("dock reset -> 200", 200, router.route(req("POST", "/api/dock", """{"op":"reset"}""", auth)).status)
        val hideSelf = router.route(req("POST", "/api/dock", """{"op":"hide","package":"com.will.ambienthome"}""", auth))
        check("dock hide self rejected -> 400 invalid_dock_op", hideSelf.status == 400 && hideSelf.body.toString(Charsets.UTF_8).contains("invalid_dock_op"))
        checkEq("dock bad pkg -> 400", 400, router.route(req("POST", "/api/dock", """{"op":"pin","package":"../evil"}""", auth)).status)
        checkEq("dock unknown op -> 400", 400, router.route(req("POST", "/api/dock", """{"op":"nuke","package":"org.a.b"}""", auth)).status)

        // GET /api/screenshot
        val shotOk = router.route(req("GET", "/api/screenshot", headers = auth))
        checkEq("screenshot ok -> 200", 200, shotOk.status)
        checkEq("screenshot Content-Type image/png", "image/png", shotOk.contentType)
        checkEq("screenshot Cache-Control no-store", "no-store", shotOk.extraHeaders["Cache-Control"])
        check("screenshot exact PNG bytes", shotOk.body.contentEquals(validPng))
        shotResult = "NOT_PNG".toByteArray() to ""
        checkEq("screenshot non-PNG backend bytes rejected -> 400", 400, router.route(req("GET", "/api/screenshot", headers = auth)).status)
        shotResult = null to "screenshot_timeout"
        val shotTo = router.route(req("GET", "/api/screenshot", headers = auth))
        check("screenshot timeout -> 400 screenshot_timeout", shotTo.status == 400 && shotTo.body.toString(Charsets.UTF_8).contains("screenshot_timeout"))
        shotResult = null to "rate_limited"
        checkEq("screenshot rate_limited -> 429", 429, router.route(req("GET", "/api/screenshot", headers = auth)).status)
        shotResult = validPng to ""

        // POST /api/action: reboot confirm, volume_set, volume_mute, media_prev
        actionCalls = 0
        for (badReboot in listOf("""{"action":"reboot"}""", """{"action":"reboot","confirm":"reboot"}""", """{"action":"reboot","confirm":" REBOOT "}""", """{"action":"reboot","confirm":true}""")) {
            val r = router.route(req("POST", "/api/action", badReboot, auth))
            check("bad reboot '$badReboot' -> 400 confirm_required", r.status == 400 && r.body.toString(Charsets.UTF_8).contains("confirm_required"))
        }
        checkEq("rejected reboot never invokes backend", 0, actionCalls)
        checkEq("exact reboot confirm -> 200", 200, router.route(req("POST", "/api/action", """{"action":"reboot","confirm":"REBOOT"}""", auth)).status)
        checkEq("volume_set 0 -> 200", 200, router.route(req("POST", "/api/action", """{"action":"volume_set","level":0}""", auth)).status)
        checkEq("volume_set 15 -> 200", 200, router.route(req("POST", "/api/action", """{"action":"volume_set","level":15}""", auth)).status)
        for (badVol in listOf("""{"action":"volume_set"}""", """{"action":"volume_set","level":-1}""", """{"action":"volume_set","level":101}""", """{"action":"volume_set","level":5.5}""", """{"action":"volume_set","level":"5"}""")) {
            checkEq("bad volume_set '$badVol' -> 400", 400, router.route(req("POST", "/api/action", badVol, auth)).status)
        }
        checkEq("volume_mute toggle -> 200", 200, router.route(req("POST", "/api/action", """{"action":"volume_mute"}""", auth)).status)
        checkEq("volume_mute explicit true -> 200", 200, router.route(req("POST", "/api/action", """{"action":"volume_mute","muted":true}""", auth)).status)
        checkEq("volume_mute non-bool -> 400", 400, router.route(req("POST", "/api/action", """{"action":"volume_mute","muted":"yes"}""", auth)).status)
        checkEq("media_prev -> 200", 200, router.route(req("POST", "/api/action", """{"action":"media_prev"}""", auth)).status)

        // WebP wallpaper upload via router
        val webp = ByteArray(16).apply { "RIFF".toByteArray().copyInto(this, 0); "WEBP".toByteArray().copyInto(this, 8) }
        val wpOk = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper", headers = auth + ("X-Filename" to "scene_1.WEBP"), body = webp))
        checkEq("WebP upload -> 200", 200, wpOk.status)
        checkEq("WebP upload normalized filename", "scene_1.webp", backend.lastWallpaperName)
        val fakeWebp = "RIFF1234WAVEabcd".toByteArray()
        checkEq("RIFF+WAVE masquerading as .webp -> 400", 400, router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper", headers = auth + ("X-Filename" to "bad.webp"), body = fakeWebp)).status)

        // Per-IP lockout isolation on router
        val isoRouter = LanWebRemoteRouter(backend, clockMs = { nowMs })
        repeat(5) { checkEq("IP99 bad #$it -> 401", 401, isoRouter.route(req("GET", "/api/status", headers = mapOf("X-Auth-Token" to "000000"), remoteIp = "192.168.1.99")).status) }
        checkEq("IP99 locked -> 429", 429, isoRouter.route(req("GET", "/api/status", headers = auth, remoteIp = "192.168.1.99")).status)
        checkEq("IP10 NOT affected by IP99 lockout -> 200", 200, isoRouter.route(req("GET", "/api/status", headers = auth, remoteIp = "192.168.1.10")).status)

        // Live TCP: /manifest.json + /api/screenshot + CSP img-src/manifest-src + single Cache-Control
        val liveServer = LanWebRemoteServer(0, LanWebRemoteRouter(backend), 2000)
        checkEq("v3.2 live server starts", true, liveServer.start())
        try {
            val p = liveServer.boundPort()
            val liveMan = rawHttp(p, "GET /manifest.json HTTP/1.1\r\nHost: localhost\r\n\r\n")
            checkEq("live TCP GET /manifest.json -> 200", 200, parseHttpStatus(liveMan))
            check("live CSP allows img-src blob: & manifest-src 'self'", liveMan.contains("img-src 'self' blob:") && liveMan.contains("manifest-src 'self'"))
            val liveShot = rawHttp(p, "GET /api/screenshot HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            checkEq("live TCP GET /api/screenshot -> 200", 200, parseHttpStatus(liveShot))
            val shotHead = liveShot.substringBefore("\r\n\r\n")
            check("live screenshot Content-Type image/png", shotHead.contains("Content-Type: image/png"))
            checkEq("live screenshot emits single Cache-Control header", 1, shotHead.split("\r\n").count { it.startsWith("Cache-Control:", ignoreCase = true) })
        } finally {
            liveServer.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 3. Real Localhost Raw TCP Socket: Fragmented Writes + RFC Headers
    // -------------------------------------------------------------------------

    private fun testRawSocketFragmentedAndRfcHeaders() {
        val backend = FakeBackend(pin = "739104")
        val server = LanWebRemoteServer(0, LanWebRemoteRouter(backend), 2000, 4000L, 4000L)
        checkEq("fragmented-test server starts on ephemeral port", true, server.start())
        val port = server.boundPort()
        try {
            val cyrBody = """{"text":"Привет, 4K Кинопоиск!"}""".toByteArray(Charsets.UTF_8)
            val reqHead = (
                "POST /api/text HTTP/1.1\r\nhOsT: \t localhost:$port \t \r\n" +
                    "x-aUtH-tOkEn: \t 739104  \r\nAUTHORIZATION: Bearer ignored\r\n" +
                    "Cookie: session=abc; theme=dark\r\ncOnTeNt-TyPe: application/json; charset=utf-8\r\n" +
                    "content-length: \t ${cyrBody.size} \r\n\r\n"
                ).toByteArray(Charsets.ISO_8859_1)
            val fullReq = reqHead + cyrBody

            val fragResp = Socket("127.0.0.1", port).use { s ->
                s.tcpNoDelay = true; s.soTimeout = 3000
                val out = s.getOutputStream()
                for (b in fullReq) { out.write(b.toInt() and 0xFF); out.flush() }
                String(s.getInputStream().readAllBytes(), Charsets.UTF_8)
            }
            check("1-byte fragmented POST /api/text -> 200 OK", fragResp.startsWith("HTTP/1.1 200 OK\r\n"), fragResp.take(120))
            checkEq("1-byte fragmented Cyrillic decoded identically", "Привет, 4K Кинопоиск!", backend.lastText)
            verifySecurityHeaders("fragmented 200", fragResp)

            val jpgBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, 0x4A, 0x46)
            val uploadHead = (
                "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nx-auth-token: 739104\r\n" +
                    "x-filename: \t Living_Room-1.JPG \t\r\nCONTENT-LENGTH: ${jpgBytes.size}\r\n"
                ).toByteArray(Charsets.ISO_8859_1)
            val uploadResp = Socket("127.0.0.1", port).use { s ->
                s.tcpNoDelay = true; s.soTimeout = 3000
                val out = s.getOutputStream()
                out.write(uploadHead); out.flush()
                out.write('\r'.code); out.flush(); out.write('\n'.code); out.flush()
                out.write(jpgBytes, 0, 2); out.flush(); out.write(jpgBytes, 2, jpgBytes.size - 2); out.flush()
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

    private fun testRawSocketAdversarialSecurity() {
        val server = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 1500, 2000L, 2000L)
        checkEq("adversarial-test server starts", true, server.start())
        val port = server.boundPort()
        try {
            fun assertStatus(label: String, raw: String, allowed: Set<Int>) {
                val resp = rawHttp(port, raw)
                val code = parseHttpStatus(resp)
                check("adversarial [$label] status in $allowed (got $code)", code in allowed, resp.take(160))
                if (code > 0) verifySecurityHeaders(label, resp)
            }

            assertStatus("negative CL -1", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: -1\r\n\r\n", setOf(400))
            assertStatus("signed CL +11", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: +11\r\n\r\n{\"code\":23}", setOf(400))
            assertStatus("non-numeric CL", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: abc\r\n\r\n", setOf(400))
            assertStatus("comma CL smuggling", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 11, 11\r\n\r\n{\"code\":23}", setOf(400))
            assertStatus("dup CL mixed case", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 11\r\ncontent-length: 11\r\n\r\n{\"code\":23}", setOf(400))
            assertStatus("huge CL 100MB -> 413", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 100000000\r\n\r\n", setOf(413))
            assertStatus("overflow CL -> 413/400", "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 9999999999999\r\n\r\n", setOf(413, 400))
            assertStatus("64KiB+1B JSON -> 413", "POST /api/text HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: ${LanWebRemoteRouter.MAX_JSON_BYTES + 1}\r\n\r\n", setOf(413))

            assertStatus("TE chunked", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n", setOf(400))
            assertStatus("TE + CL smuggling", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n0\r\n\r\n", setOf(400))
            assertStatus("bare LF smuggling", "GET /api/ping HTTP/1.1\r\nHost: localhost\nTransfer-Encoding: chunked\r\n\r\n", setOf(400))
            assertStatus("bare CR in header", "GET /api/ping HTTP/1.1\r\nHost: local\rhost\r\n\r\n", setOf(400))
            assertStatus("LF-only request", "GET /api/ping HTTP/1.1\nHost: localhost\n\n", setOf(400))
            assertStatus("obs-space before colon", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length : 11\r\n\r\n{\"code\":23}", setOf(400))
            assertStatus("no colon header", "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nGarbageNoColon\r\n\r\n", setOf(400))
            assertStatus("empty header name", "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n: empty-name\r\n\r\n", setOf(400))
            assertStatus("NUL in X-Auth-Token", "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\u0000\r\n\r\n", setOf(400, 401))
            assertStatus("dup X-Auth-Token", "GET /api/status HTTP/1.1\r\nHost: localhost\r\nx-auth-token: 000000\r\nX-Auth-Token: 739104\r\n\r\n", setOf(400))

            assertStatus(">16KiB header -> 431", "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nX-Big: ${"A".repeat(17_000)}\r\n\r\n", setOf(431))
            assertStatus(">64 headers -> 431", "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n${(1..70).joinToString("") { "X-H-$it: v\r\n" }}\r\n", setOf(431))

            assertStatus("missing HTTP version", "GET /api/ping\r\nHost: localhost\r\n\r\n", setOf(400))
            assertStatus("extra req-line token", "GET /api/ping HTTP/1.1 EXTRA\r\nHost: localhost\r\n\r\n", setOf(400))
            assertStatus("bogus HTTP/9.9", "GET /api/ping HTTP/9.9\r\nHost: localhost\r\n\r\n", setOf(400))
            assertStatus("absolute-form target", "GET http://evil.example/api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n", setOf(400))

            val traceResp = rawHttp(port, "TRACE /api/ping HTTP/1.1\r\nHost: localhost\r\nX-Secret-Probe: CANARY99\r\n\r\n")
            check("TRACE rejected 405/400", parseHttpStatus(traceResp) in setOf(405, 400), traceResp.take(120))
            check("TRACE never echoes headers", !traceResp.contains("CANARY99"))
            assertStatus("DELETE rejected", "DELETE /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n", setOf(405, 404))
            assertStatus("PUT rejected", "PUT /api/config HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 2\r\n\r\n{}", setOf(405, 404))
            assertStatus("FOO verb rejected", "FOO /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n", setOf(405, 400))

            assertStatus("encoded traversal", "GET /%2e%2e/etc/passwd HTTP/1.1\r\nHost: localhost\r\n\r\n", setOf(404, 400))
            assertStatus("raw traversal", "GET /../api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n", setOf(404, 400))
            assertStatus("mid traversal", "GET /api/../api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n", setOf(404, 400))
            assertStatus("null-byte path", "GET /api/status%00 HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n", setOf(404, 400))
            assertStatus("query traversal", "POST /api/wallpaper?name=..%2Fevil.jpg HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 4\r\n\r\n\u00FF\u00D8\u00FF\u00E0", setOf(400))

            val badUtf8 = listOf(
                "0xFF 0xFE" to ("{\"text\":\"".toByteArray() + byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "\"}".toByteArray()),
                "overlong 0xC0 0xAF" to ("{\"text\":\"".toByteArray() + byteArrayOf(0xC0.toByte(), 0xAF.toByte()) + "\"}".toByteArray()),
                "truncated 3B" to ("{\"text\":\"".toByteArray() + byteArrayOf(0xE2.toByte(), 0x82.toByte()) + "\"}".toByteArray())
            )
            for ((label, rawBody) in badUtf8) {
                val head = "POST /api/text HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: ${rawBody.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
                checkEq("malformed UTF-8 [$label] -> 400", 400, parseHttpStatus(rawHttpBytes(port, head + rawBody)))
            }

            assertStatus("broken JSON", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 7\r\n\r\n{broken", setOf(400))
            assertStatus("fractional keycode", "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 13\r\n\r\n{\"code\":23.9}", setOf(400))
            val truncResp = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 2000
                s.getOutputStream().write("POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 50\r\n\r\n{\"code\":23}".toByteArray(Charsets.ISO_8859_1))
                s.getOutputStream().flush(); s.shutdownOutput()
                readHttpIgnoringReset(s.getInputStream())
            }
            checkEq("truncated body -> 400", 400, parseHttpStatus(truncResp))
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 5. Concurrent 20-Client Parallel Raw Socket Burst
    // -------------------------------------------------------------------------

    private fun testConcurrent20ClientBurst() {
        val server = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 3000, 4000L, 4000L)
        checkEq("20-client burst server starts", true, server.start())
        val port = server.boundPort()
        try {
            val count = 20
            val ready = CountDownLatch(count); val go = CountDownLatch(1); val done = CountDownLatch(count)
            val okCount = AtomicInteger(0); val errors = CopyOnWriteArrayList<String>()
            for (i in 0 until count) {
                Thread {
                    try {
                        ready.countDown(); go.await(5, TimeUnit.SECONDS)
                        val r = when (i % 3) {
                            0 -> "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n"
                            1 -> "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n"
                            else -> {
                                val b = """{"code":${19 + (i % 5)}}"""
                                "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: ${b.length}\r\n\r\n$b"
                            }
                        }
                        val resp = rawHttp(port, r)
                        if (parseHttpStatus(resp) == 200 && resp.contains("\"ok\":true")) okCount.incrementAndGet()
                        else errors.add("client#$i resp=${resp.take(100)}")
                    } catch (t: Throwable) {
                        errors.add("client#$i threw ${t.javaClass.simpleName}: ${t.message}")
                    } finally { done.countDown() }
                }.start()
            }
            ready.await(5, TimeUnit.SECONDS); go.countDown()
            check("20-client burst finished within 10s", done.await(10, TimeUnit.SECONDS))
            checkEq("20-client burst: all 20 returned 200 OK", count, okCount.get())
            checkEq("20-client burst: 0 errors", 0, errors.size)
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 6. Server Hardening: Headers, EOF, 1-Auth, 100-Continue, Slowloris 408, Pool 503
    // -------------------------------------------------------------------------

    private fun testServerHardeningDeadlinesAnd503() {
        val backend = FakeBackend("739104")
        val server = LanWebRemoteServer(0, LanWebRemoteRouter(backend), 400, 350L, 350L)
        checkEq("hardening server starts", true, server.start())
        val port = server.boundPort()
        try {
            val pingRaw = rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
            check("ping HTTP 200", pingRaw.startsWith("HTTP/1.1 200 OK\r\n"))
            verifySecurityHeaders("GET /api/ping", pingRaw)
            check("ping reports version $APP_VERSION", pingRaw.contains("\"version\":\"$APP_VERSION\""))
            check("ping never leaks PIN", !pingRaw.contains("739104"))

            val padHeaders = (1..25).joinToString("") { "X-Pad-$it: ${"v".repeat(120)}\r\n" }
            check("multi-header buffered read -> 200", rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n$padHeaders\r\n").startsWith("HTTP/1.1 200 OK\r\n"))

            val eofBytes = Socket("127.0.0.1", port).use { s -> s.soTimeout = 1000; s.shutdownOutput(); s.getInputStream().readAllBytes() }
            checkEq("clean TCP EOF returns 0 bytes", 0, eofBytes.size)

            backend.pinReads = 0
            check("authorized status 200", rawHttp(port, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n").startsWith("HTTP/1.1 200 OK\r\n"))
            checkEq("auth checked exactly once per request", 1, backend.pinReads)

            val continueRes = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 2000
                val out = s.getOutputStream(); val inp = s.getInputStream()
                val body = """{"code":23}"""
                out.write("POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\neXpEcT: 100-CoNtInUe\r\nContent-Length: ${body.length}\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                val buf = ByteArray(64); val n1 = inp.read(buf)
                val prelim = if (n1 > 0) String(buf, 0, n1, Charsets.ISO_8859_1) else ""
                out.write(body.toByteArray(Charsets.UTF_8)); out.flush()
                prelim + String(inp.readAllBytes(), Charsets.UTF_8)
            }
            check("Expect: 100-continue yields 100 Continue", continueRes.startsWith("HTTP/1.1 100 Continue\r\n\r\n"))
            check("Expect: 100-continue completes 200", continueRes.contains("HTTP/1.1 200 OK\r\n"))
            checkEq("Expect: 100-continue delivered key 23", 23, backend.lastKey)

            val slowHeaderRes = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 2000; val out = s.getOutputStream(); val inp = s.getInputStream()
                try {
                    out.write("GET /api/ping HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1)); out.flush()
                    repeat(6) {
                        if (inp.available() > 0) return@repeat
                        Thread.sleep(90L)
                        if (inp.available() > 0) return@repeat
                        out.write("X-Slow: a\r\n".toByteArray(Charsets.ISO_8859_1)); out.flush()
                    }
                } catch (_: Throwable) {}
                readHttpIgnoringReset(inp)
            }
            check("Slowloris header deadline -> 408", slowHeaderRes.startsWith("HTTP/1.1 408 Request Timeout\r\n"))

            val slowBodyRes = Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 2000; val out = s.getOutputStream(); val inp = s.getInputStream()
                try {
                    out.write("POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 50\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); out.flush()
                    repeat(6) {
                        if (inp.available() > 0) return@repeat
                        Thread.sleep(90L)
                        if (inp.available() > 0) return@repeat
                        out.write(' '.code); out.flush()
                    }
                } catch (_: Throwable) {}
                readHttpIgnoringReset(inp)
            }
            check("Slowloris body deadline -> 408", slowBodyRes.startsWith("HTTP/1.1 408 Request Timeout\r\n"))
        } finally {
            server.stop()
        }

        val busyServer = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 1500, 1500L, 1500L, maxWorkers = 1, maxQueue = 1)
        checkEq("bounded pool server starts", true, busyServer.start())
        val busyPort = busyServer.boundPort()
        val holders = ArrayList<Socket>()
        try {
            repeat(2) {
                val s = Socket("127.0.0.1", busyPort)
                s.getOutputStream().write("GET /api/ping HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1)); s.getOutputStream().flush()
                holders.add(s); Thread.sleep(40L)
            }
            var got503 = ""
            for (attempt in 0 until 4) {
                val res = rawHttp(busyPort, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
                if (res.startsWith("HTTP/1.1 503 Service Unavailable\r\n")) { got503 = res; break }
            }
            check("overflow request returns 503", got503.startsWith("HTTP/1.1 503 Service Unavailable\r\n"))
            check("503 body has service_unavailable", got503.contains("\"error\":\"service_unavailable\""))
            if (got503.isNotEmpty()) verifySecurityHeaders("503 response", got503)
        } finally {
            holders.forEach { try { it.close() } catch (_: Throwable) {} }
            busyServer.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 7. PIN Constant-Time Auth & Brute-Force Lockout (Positive + Negative Clock)
    // -------------------------------------------------------------------------

    private fun testAuthConstantTimeAndLockout() {
        checkEq("constantTime equal", true, LanWebRemoteRouter.constantTimeEquals("739104", "739104"))
        for (idx in 0 until 6) {
            val c = "739104".toCharArray(); c[idx] = if (c[idx] == '9') '0' else (c[idx].code + 1).toChar()
            checkEq("constantTime differs at $idx", false, LanWebRemoteRouter.constantTimeEquals("739104", String(c)))
        }
        checkEq("constantTime prefix rejected", false, LanWebRemoteRouter.constantTimeEquals("739104", "73910"))
        checkEq("constantTime longer rejected", false, LanWebRemoteRouter.constantTimeEquals("739104", "7391040"))
        checkEq("constantTime NUL rejected", false, LanWebRemoteRouter.constantTimeEquals("739104", "739104\u0000"))
        checkEq("constantTime empty rejected", false, LanWebRemoteRouter.constantTimeEquals("", ""))

        val backend = FakeBackend("739104")
        val router = LanWebRemoteRouter(backend)
        val rootRes = router.route(req("GET", "/"))
        checkEq("GET / is 200 without auth", 200, rootRes.status)
        check("GET / never leaks PIN", !rootRes.body.toString(Charsets.UTF_8).contains("739104"))
        val pingRes = router.route(req("GET", "/api/ping"))
        checkEq("GET /api/ping is 200 without auth", 200, pingRes.status)
        check("GET /api/ping never leaks PIN", !pingRes.body.toString(Charsets.UTF_8).contains("739104"))

        val protectedEndpoints = listOf(
            "GET" to "/api/status", "POST" to "/api/key", "POST" to "/api/text",
            "POST" to "/api/launch", "POST" to "/api/forcestop", "POST" to "/api/action",
            "POST" to "/api/config", "POST" to "/api/wallpaper"
        )
        for ((m, p) in protectedEndpoints) {
            val r = LanWebRemoteRouter(backend)
            checkEq("$m $p no token -> 401", 401, r.route(req(m, p)).status)
            checkEq("$m $p wrong token -> 401", 401, r.route(req(m, p, headers = mapOf("X-Auth-Token" to "000000"))).status)
            checkEq("$m $p NUL token -> 401", 401, r.route(req(m, p, headers = mapOf("X-Auth-Token" to "739104\u0000"))).status)
        }
        val emptyPinRouter = LanWebRemoteRouter(FakeBackend(""))
        checkEq("empty server PIN fails closed 401", 401, emptyPinRouter.route(req("GET", "/api/status", headers = mapOf("X-Auth-Token" to ""))).status)

        for (origin in listOf(1_000L, -5_000_000L, Long.MIN_VALUE + 1_000_000L)) {
            var nowMs = origin
            val r = LanWebRemoteRouter(FakeBackend("739104"), clockMs = { nowMs })
            val bad = req("GET", "/api/status", headers = mapOf("X-Auth-Token" to "000000"))
            val good = req("GET", "/api/status", headers = mapOf("X-Auth-Token" to "739104"))

            for (attempt in 1..5) checkEq("origin=$origin bad #$attempt -> 401", 401, r.route(bad).status)
            checkEq("origin=$origin 6th bad -> 429", 429, r.route(bad).status)
            checkEq("origin=$origin good blocked -> 429", 429, r.route(good).status)
            checkEq("origin=$origin pre-body -> 429", 429, r.checkAuthForPath("/api/wallpaper", mapOf("X-Auth-Token" to "739104")))
            checkEq("origin=$origin /api/ping still 200", 200, r.route(req("GET", "/api/ping")).status)

            nowMs += LanWebRemoteRouter.AUTH_LOCKOUT_MS - 1L
            checkEq("origin=$origin still 429 at 14.999s", 429, r.route(good).status)
            nowMs += 1L
            checkEq("origin=$origin unlocks at 15.000s -> 200", 200, r.route(good).status)

            repeat(4) { checkEq("origin=$origin pre-reset fail -> 401", 401, r.route(bad).status) }
            checkEq("origin=$origin valid PIN resets -> 200", 200, r.route(good).status)
            repeat(4) { checkEq("origin=$origin post-reset fail -> 401", 401, r.route(bad).status) }
            checkEq("origin=$origin still unlocked at 4 -> 200", 200, r.route(good).status)
        }
    }

    // -------------------------------------------------------------------------
    // 8. Router Validation & Wallpaper Upload Security
    // -------------------------------------------------------------------------

    private fun testRoutingAndWallpaperUploadSecurity() {
        val router = LanWebRemoteRouter(FakeBackend("739104"))
        val auth = mapOf("x-auth-token" to " \t 739104 \t ")

        checkEq("case-insensitive OWS auth -> 200", 200, router.route(req("GET", "/api/status", headers = auth)).status)
        checkEq("POST /api/key 1 -> 200", 200, router.route(req("POST", "/api/key", """{"code":1}""", auth)).status)
        checkEq("POST /api/key 300 -> 200", 200, router.route(req("POST", "/api/key", """{"code":300}""", auth)).status)
        checkEq("POST /api/key 0 -> 400", 400, router.route(req("POST", "/api/key", """{"code":0}""", auth)).status)
        checkEq("POST /api/key 301 -> 400", 400, router.route(req("POST", "/api/key", """{"code":301}""", auth)).status)
        checkEq("POST /api/key 23.7 -> 400", 400, router.route(req("POST", "/api/key", """{"code":23.7}""", auth)).status)
        checkEq("POST /api/text >2000 -> 400", 400, router.route(req("POST", "/api/text", MiniJson.stringify(mapOf("text" to "а".repeat(2001))), auth)).status)
        checkEq("POST /api/text 2000 -> 200", 200, router.route(req("POST", "/api/text", MiniJson.stringify(mapOf("text" to "а".repeat(2000))), auth)).status)
        checkEq("POST /api/forcestop injection -> 400", 400, router.route(req("POST", "/api/forcestop", """{"package":"org.a;rm -rf /"}""", auth)).status)
        checkEq("POST /api/launch leading dot -> 400", 400, router.route(req("POST", "/api/launch", """{"package":".org.foo"}""", auth)).status)
        checkEq("POST /api/launch trailing dot -> 400", 400, router.route(req("POST", "/api/launch", """{"package":"org.foo."}""", auth)).status)
        checkEq("POST /api/launch double dot -> 400", 400, router.route(req("POST", "/api/launch", """{"package":"org..foo"}""", auth)).status)

        checkEq("valid jpg", "photo_1.jpg", LanWebRemoteRouter.sanitizeWallpaperFilename("photo_1.jpg"))
        checkEq("valid jpeg", "a.jpeg", LanWebRemoteRouter.sanitizeWallpaperFilename("a.JPEG"))
        checkEq("uppercase ext normalized", "Wall-2.png", LanWebRemoteRouter.sanitizeWallpaperFilename("Wall-2.PNG"))
        checkEq("64-char stem allowed", "a".repeat(64) + ".jpg", LanWebRemoteRouter.sanitizeWallpaperFilename("a".repeat(64) + ".jpg"))
        checkEq("65-char stem rejected", null, LanWebRemoteRouter.sanitizeWallpaperFilename("a".repeat(65) + ".jpg"))
        for (bad in listOf("../evil.jpg", "sub/a.jpg", "sub\\a.jpg", "a.jpg\u0000.png", "photo.jpg\u0000", "\u0000photo.jpg", "photo.jpg\r\n", "script.sh", "evil.jpg.php", "my photo.jpg", ".jpg")) {
            checkEq("bad filename '$bad' rejected", null, LanWebRemoteRouter.sanitizeWallpaperFilename(bad))
        }

        val jpgBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00)
        val htmlBytes = "<html><script>alert(1)</script></html>".toByteArray()
        checkEq("valid JPEG magic", true, LanWebRemoteRouter.hasValidImageMagic(jpgBytes, "a.jpg"))
        checkEq("valid PNG magic", true, LanWebRemoteRouter.hasValidImageMagic(pngBytes, "a.png"))
        checkEq("PNG as JPG rejected", false, LanWebRemoteRouter.hasValidImageMagic(pngBytes, "a.jpg"))
        checkEq("JPEG as PNG rejected", false, LanWebRemoteRouter.hasValidImageMagic(jpgBytes, "a.png"))
        checkEq("HTML as PNG rejected", false, LanWebRemoteRouter.hasValidImageMagic(htmlBytes, "a.png"))
    }

    // -------------------------------------------------------------------------
    // 9. RFC 9110/9112 Host, Expect, Dup Headers & 405/429
    // -------------------------------------------------------------------------

    private fun testRfcHostExpectDupHeadersAndStatusHeaders() {
        for (h in listOf("localhost", "localhost:8765", "127.0.0.1", "127.0.0.1:8765", "192.168.1.50:8765", "tv.local", "tv-box.home.local:8080", "localhost.", "[::1]", "[::1]:8765", "[fe80::1]:8080", "[::ffff:192.168.1.5]:8765")) {
            checkEq("isValidHttpHost accepts '$h'", true, LanWebRemoteRouter.isValidHttpHost(h))
        }
        for (h in listOf("", "   ", "evil.com/path", "user@localhost", "localhost:0", "localhost:65536", "localhost:abc", "localhost:", "localhost:080", "local host", "localhost:80:80", "[::1", "::1", "[]", "[:::1]", "[::1::2]", "[1:2:3:4:5:6:7:8:9]", "[not-v6]", "localhost\r\nX: 1", "-bad.local", "bad-.local", "a..b", ".a.b", "999.999.999.999", "192.168.01.1", "localhost?q=1", "localhost#f")) {
            checkEq("isValidHttpHost rejects '$h'", false, LanWebRemoteRouter.isValidHttpHost(h))
        }

        checkEq("sanitizeHeaderValue strips CTLs", "application/json;\tcharset=utf-8", LanWebRemoteServer.sanitizeHeaderValue("application/json;\r\n\u0000\u0007\u001F\tcharset=utf-8\u007F"))
        checkEq("sanitizeHeaderValue empty on pure CTLs", "", LanWebRemoteServer.sanitizeHeaderValue("\r\n\u0000\u0001\u000B\u000C\u001F\u007F"))
        checkEq("sanitizeHeaderValue preserves printable+TAB", "GET, POST\t; v=1!~", LanWebRemoteServer.sanitizeHeaderValue("GET, POST\t; v=1!~"))

        val server = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 1500, 2000L, 2000L)
        checkEq("RFC server starts", true, server.start())
        val port = server.boundPort()
        try {
            checkEq("HTTP/1.1 missing Host -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\n\r\n")))
            checkEq("HTTP/1.1 dup Host -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nHost: localhost\r\n\r\n")))
            checkEq("HTTP/1.1 dup Host mixed -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nhOsT: 127.0.0.1\r\n\r\n")))
            checkEq("HTTP/1.1 bad Host slash -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: evil.com/x\r\n\r\n")))
            checkEq("HTTP/1.1 bad Host port -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost:99999\r\n\r\n")))
            checkEq("HTTP/1.1 IPv6 Host -> 200", 200, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: [::1]:8765\r\n\r\n")))
            checkEq("HTTP/1.0 no Host -> 200", 200, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.0\r\n\r\n")))
            checkEq("HTTP/1.0 malformed Host -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.0\r\nHost: user@evil\r\n\r\n")))

            val exp417 = rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nExpect: bogus-expect\r\nContent-Length: 11\r\n\r\n{\"code\":23}")
            checkEq("unknown Expect -> 417", 417, parseHttpStatus(exp417))
            check("417 reason phrase", exp417.startsWith("HTTP/1.1 417 Expectation Failed\r\n"))
            verifySecurityHeaders("417 response", exp417)
            checkEq("dup Expect -> 400", 400, parseHttpStatus(rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nExpect: 100-continue\r\nexpect: 100-continue\r\nContent-Length: 11\r\n\r\n{\"code\":23}")))

            val http10Exp = rawHttp(port, "POST /api/key HTTP/1.0\r\nX-Auth-Token: 739104\r\nExpect: 100-continue\r\nContent-Length: 11\r\n\r\n{\"code\":23}")
            check("HTTP/1.0 Expect never emits 100 Continue", !http10Exp.contains("100 Continue"))
            checkEq("HTTP/1.0 Expect completes 200", 200, parseHttpStatus(http10Exp))

            val unauthExp = rawHttp(port, "POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 000000\r\nExpect: 100-continue\r\nContent-Length: 5000\r\n\r\n")
            check("unauth Expect no 100 Continue", !unauthExp.contains("100 Continue") && parseHttpStatus(unauthExp) == 401)
            val bigExp = rawHttp(port, "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nX-Filename: a.jpg\r\nExpect: 100-continue\r\nContent-Length: 20000000\r\n\r\n")
            check("oversized Expect 413 no 100 Continue", !bigExp.contains("100 Continue") && parseHttpStatus(bigExp) == 413)
            val badFnExp = rawHttp(port, "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nX-Filename: ../evil.sh\r\nExpect: 100-continue\r\nContent-Length: 500000\r\n\r\n")
            check("bad filename Expect 400 no 100 Continue", !badFnExp.contains("100 Continue") && parseHttpStatus(badFnExp) == 400)

            checkEq("dup X-Filename -> 400", 400, parseHttpStatus(rawHttp(port, "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nX-Filename: a.jpg\r\nX-Filename: b.jpg\r\nContent-Length: 4\r\n\r\n1234")))
            checkEq("dup X-Filename mixed -> 400", 400, parseHttpStatus(rawHttp(port, "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nX-Filename: a.jpg\r\nx-filename: b.jpg\r\nContent-Length: 4\r\n\r\n1234")))
            checkEq("obs-fold space -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nX-A: v1\r\n v2\r\n\r\n")))
            checkEq("obs-fold tab -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nX-A: v1\r\n\tv2\r\n\r\n")))

            val lowerGet = rawHttp(port, "get /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")
            check("lowercase verb -> 405 Allow GET, POST", parseHttpStatus(lowerGet) == 405 && lowerGet.contains("Allow: GET, POST\r\n"))
            val postRoot = rawHttp(port, "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 50000\r\n\r\n")
            check("POST / -> 405 Allow GET", parseHttpStatus(postRoot) == 405 && postRoot.contains("Allow: GET\r\n"))
            val postPing = rawHttp(port, "POST /api/ping HTTP/1.1\r\nHost: localhost\r\nContent-Length: 50000\r\n\r\n")
            check("POST /api/ping -> 405 Allow GET", parseHttpStatus(postPing) == 405 && postPing.contains("Allow: GET\r\n"))
            checkEq("POST /unknown -> 404", 404, parseHttpStatus(rawHttp(port, "POST /unknown/path HTTP/1.1\r\nHost: localhost\r\nContent-Length: 50000\r\n\r\n")))
            checkEq("GET /api/ping CL>0 -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/ping HTTP/1.1\r\nHost: localhost\r\nContent-Length: 10\r\n\r\n")))
            checkEq("GET /api/wallpaper CL>0 -> 400", 400, parseHttpStatus(rawHttp(port, "GET /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 5000000\r\n\r\n")))

            repeat(5) { rawHttp(port, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 111111\r\n\r\n") }
            val lockedResp = rawHttp(port, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            check("live TCP lockout -> 429 Retry-After: 15", parseHttpStatus(lockedResp) == 429 && lockedResp.contains("Retry-After: 15\r\n"))
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 10. Strict Query, Trickle Slowloris, Linger, 500, Upload Sem, Restart, 20-Thread Lockout
    // -------------------------------------------------------------------------

    private fun testStrictQuerySteadyTrickleSlowlorisLingerAndLifecycle() {
        val okTarget = LanWebRemoteRouter.splitAndDecodeTarget("/api/wallpaper?name=my+photo.jpg&tag=%D0%9F%D1%80%D0%B8%D0%B2%D0%B5%D1%82")
        check("valid UTF-8 query decoded", okTarget != null && okTarget.first == "/api/wallpaper" && okTarget.second["name"] == "my photo.jpg" && okTarget.second["tag"] == "Привет")
        check("64 query params accepted", LanWebRemoteRouter.splitAndDecodeTarget("/api/ping?" + (1..64).joinToString("&") { "k$it=v$it" })?.second?.size == 64)
        for (bt in listOf("", "relative", "/api/ping#frag", "/api/ping?a=1#frag", "/api/ping?a=%ZZ", "/api/ping?a=%2", "/api/ping?a=%", "/api/ping?a=%FF", "/api/ping?a=%C0%AF", "/api/ping?a=%E2%82", "/api/ping?a=%00", "/api/%00ping", "/api/ping?name=a.jpg&name=b.jpg", "/api/ping?=val", "/api/ping\u007F", "/api/ping?a=\u0001", "/api/ping?" + (1..65).joinToString("&") { "k$it=v$it" })) {
            checkEq("splitAndDecodeTarget rejects '$bt'", null, LanWebRemoteRouter.splitAndDecodeTarget(bt))
        }

        val trickleServer = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 2000, 220L, 220L)
        checkEq("trickle server starts", true, trickleServer.start())
        val tPort = trickleServer.boundPort()
        try {
            checkEq("live TCP fragment # -> 400", 400, parseHttpStatus(rawHttp(tPort, "GET /api/ping#x HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("live TCP dup query HPP -> 400", 400, parseHttpStatus(rawHttp(tPort, "GET /api/ping?a=1&a=2 HTTP/1.1\r\nHost: localhost\r\n\r\n")))
            checkEq("live TCP bad %FF query -> 400", 400, parseHttpStatus(rawHttp(tPort, "GET /api/ping?a=%FF HTTP/1.1\r\nHost: localhost\r\n\r\n")))

            val hdrTrickle = Socket("127.0.0.1", tPort).use { s ->
                s.tcpNoDelay = true; s.soTimeout = 2000; val out = s.getOutputStream(); val inp = s.getInputStream()
                try {
                    out.write("GET /api/ping HTTP/1.1\r\nHost: localhost\r\nX-T: ".toByteArray(Charsets.ISO_8859_1)); out.flush()
                    repeat(60) { if (inp.available() > 0) return@repeat; out.write('a'.code); out.flush(); Thread.sleep(15L) }
                } catch (_: Throwable) {}
                readHttpIgnoringReset(inp)
            }
            check("steady-trickle header -> 408", hdrTrickle.startsWith("HTTP/1.1 408 Request Timeout\r\n"), hdrTrickle.take(80))

            val bodyTrickle = Socket("127.0.0.1", tPort).use { s ->
                s.tcpNoDelay = true; s.soTimeout = 2000; val out = s.getOutputStream(); val inp = s.getInputStream()
                try {
                    out.write("POST /api/key HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: 4000\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); out.flush()
                    repeat(60) { if (inp.available() > 0) return@repeat; out.write(' '.code); out.flush(); Thread.sleep(15L) }
                } catch (_: Throwable) {}
                readHttpIgnoringReset(inp)
            }
            check("steady-trickle body -> 408", bodyTrickle.startsWith("HTTP/1.1 408 Request Timeout\r\n"), bodyTrickle.take(80))

            val blast32k = ByteArray(32 * 1024) { 'x'.code.toByte() }
            val strict401 = Socket("127.0.0.1", tPort).use { s ->
                s.soTimeout = 2500; val out = s.getOutputStream()
                out.write("POST /api/text HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 000000\r\nContent-Length: ${blast32k.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                try { out.write(blast32k); out.flush() } catch (_: Throwable) {}
                String(s.getInputStream().readAllBytes(), Charsets.UTF_8)
            }
            checkEq("strict-read 401 under 32KiB blast", 401, parseHttpStatus(strict401))

            val strict413 = Socket("127.0.0.1", tPort).use { s ->
                s.soTimeout = 2500; val out = s.getOutputStream()
                out.write("POST /api/text HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nContent-Length: ${LanWebRemoteRouter.MAX_JSON_BYTES + 100}\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                try { out.write(blast32k); out.flush() } catch (_: Throwable) {}
                String(s.getInputStream().readAllBytes(), Charsets.UTF_8)
            }
            checkEq("strict-read 413 under 32KiB blast", 413, parseHttpStatus(strict413))
        } finally {
            trickleServer.stop()
        }

        val errServer = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104", statusHandler = { throw IllegalStateException("boom") })))
        checkEq("500-test server starts", true, errServer.start())
        try {
            val resp500 = rawHttp(errServer.boundPort(), "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\n\r\n")
            check("backend throw -> 500 internal_error", parseHttpStatus(resp500) == 500 && resp500.contains("\"error\":\"internal_error\""))
            verifySecurityHeaders("500 response", resp500)
        } finally { errServer.stop() }

        val inUpload = CountDownLatch(1); val releaseUpload = CountDownLatch(1)
        val upServer = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104", uploadHandler = { name, _ ->
            inUpload.countDown(); releaseUpload.await(3, TimeUnit.SECONDS); true to "saved:$name"
        })), 3000)
        checkEq("upload-gate server starts", true, upServer.start())
        val uPort = upServer.boundPort()
        try {
            val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
            val wpReq = "POST /api/wallpaper HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 739104\r\nX-Filename: w1.jpg\r\nContent-Length: ${jpg.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1) + jpg
            var firstResp = ""; val firstDone = CountDownLatch(1)
            Thread { firstResp = rawHttpBytes(uPort, wpReq); firstDone.countDown() }.start()
            check("first upload entered backend", inUpload.await(2, TimeUnit.SECONDS))
            val secondResp = rawHttpBytes(uPort, wpReq)
            check("concurrent second upload -> 503 Retry-After: 1", parseHttpStatus(secondResp) == 503 && secondResp.contains("Retry-After: 1\r\n"))
            releaseUpload.countDown()
            check("first upload finished -> 200", firstDone.await(3, TimeUnit.SECONDS) && parseHttpStatus(firstResp) == 200)
            checkEq("third upload after release -> 200", 200, parseHttpStatus(rawHttpBytes(uPort, wpReq)))

            val idleClient = Socket("127.0.0.1", uPort).apply { soTimeout = 2000 }
            idleClient.getOutputStream().write("GET /api/ping HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1)); idleClient.getOutputStream().flush()
            Thread.sleep(40L)
            val stopStart = System.nanoTime(); upServer.stop()
            val closedResult = try { idleClient.getInputStream().read() } catch (_: SocketException) { -1 } finally { try { idleClient.close() } catch (_: Throwable) {} }
            val stopMs = (System.nanoTime() - stopStart) / 1_000_000L
            check("stop() aborts active client promptly", closedResult < 0 && stopMs < 1000L)
            checkEq("isRunning false after stop()", false, upServer.isRunning())
            checkEq("restart same server succeeds", true, upServer.start())
            checkEq("restarted server serves ping 200", 200, parseHttpStatus(rawHttp(upServer.boundPort(), "GET /api/ping HTTP/1.1\r\nHost: localhost\r\n\r\n")))
        } finally { upServer.stop() }

        val lockServer = LanWebRemoteServer(0, LanWebRemoteRouter(FakeBackend("739104")), 3000)
        checkEq("20-thread lockout server starts", true, lockServer.start())
        val lPort = lockServer.boundPort()
        try {
            val n = 20; val ready = CountDownLatch(n); val go = CountDownLatch(1); val done = CountDownLatch(n)
            val c401 = AtomicInteger(0); val c429 = AtomicInteger(0); val c429Retry = AtomicInteger(0)
            repeat(n) {
                Thread {
                    try {
                        ready.countDown(); go.await(5, TimeUnit.SECONDS)
                        val resp = rawHttp(lPort, "GET /api/status HTTP/1.1\r\nHost: localhost\r\nX-Auth-Token: 000000\r\n\r\n")
                        when (parseHttpStatus(resp)) {
                            401 -> c401.incrementAndGet()
                            429 -> { c429.incrementAndGet(); if (resp.contains("Retry-After: 15\r\n")) c429Retry.incrementAndGet() }
                        }
                    } finally { done.countDown() }
                }.start()
            }
            ready.await(5, TimeUnit.SECONDS); go.countDown()
            check("20-thread lockout finished", done.await(10, TimeUnit.SECONDS))
            checkEq("20-thread lockout exact 5x 401", 5, c401.get())
            checkEq("20-thread lockout exact 15x 429", 15, c429.get())
            checkEq("20-thread lockout all 429 Retry-After: 15", 15, c429Retry.get())
        } finally { lockServer.stop() }
    }

    // -------------------------------------------------------------------------
    // 11. Turkish Locale, Router CTL-Before-Trim & Pure Config Patch Validators
    // -------------------------------------------------------------------------

    private fun testLocaleTurkishRouterCtlAndPureConfigPatchValidators() {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            checkEq("tr_TR sanitize IMG_01.JPG", "IMG_01.jpg", LanWebRemoteRouter.sanitizeWallpaperFilename("IMG_01.JPG"))
            checkEq("tr_TR sanitize ICON.PNG", "ICON.png", LanWebRemoteRouter.sanitizeWallpaperFilename("ICON.PNG"))
            val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            checkEq("tr_TR hasValidImageMagic IMG.JPG", true, LanWebRemoteRouter.hasValidImageMagic(jpg, "IMG.JPG"))

            val trBackend = FakeBackend("739104")
            val trRouter = LanWebRemoteRouter(trBackend)
            val auth = mapOf("X-Auth-Token" to "739104")
            checkEq("tr_TR HDMI_SLEEP -> 200", 200, trRouter.route(req("POST", "/api/action", """{"action":"HDMI_SLEEP"}""", auth)).status)
            checkEq("tr_TR HDMI_SLEEP normalized", "hdmi_sleep", trBackend.lastAction)
            checkEq("tr_TR WIFI_RECONNECT -> 200", 200, trRouter.route(req("POST", "/api/action", """{"action":"WIFI_RECONNECT"}""", auth)).status)
            checkEq("tr_TR WIFI_RECONNECT normalized", "wifi_reconnect", trBackend.lastAction)

            val trPatch = LanWebRemoteRouter.applyRemoteConfigPatch(LauncherState(), mapOf("clockStyle" to "thin")) { null }
            checkEq("tr_TR clockStyle 'thin' -> THIN", AmbientClockStyle.THIN, trPatch.first?.appearance?.clockStyle)
            checkEq("tr_TR RootBridgeClient blocks COM.WILL.AMBIENTHOME", false, RootBridgeClient.isAllowedForceStopPackage("COM.WILL.AMBIENTHOME"))
        } finally { Locale.setDefault(prevLocale) }

        val router = LanWebRemoteRouter(FakeBackend("739104", actionHandler = { _, _ -> false to "home_not_active" }))
        val auth = mapOf("X-Auth-Token" to "739104")
        checkEq("handleApp rejects trailing LF", 400, router.route(req("POST", "/api/launch", """{"package":"org.smarttube.stable\n"}""", auth)).status)
        checkEq("handleApp rejects leading TAB", 400, router.route(req("POST", "/api/launch", """{"package":"\torg.smarttube.stable"}""", auth)).status)
        checkEq("handleAction rejects CRLF", 400, router.route(req("POST", "/api/action", """{"action":"night_toggle\r\n"}""", auth)).status)
        checkEq("handleAction rejects DEL", 400, router.route(req("POST", "/api/action", """{"action":"wol\u007F"}""", auth)).status)

        val failActRes = router.route(req("POST", "/api/action", """{"action":"ambient_now"}""", auth))
        val failActBody = failActRes.body.toString(Charsets.UTF_8)
        check("backend fail -> 400 error+message", failActRes.status == 400 && failActBody.contains("\"error\":\"home_not_active\"") && failActBody.contains("\"message\":\"home_not_active\""))

        val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val dupFnRes = router.route(LanWebRemoteRouter.HttpRequest("POST", "/api/wallpaper", headers = mapOf("X-Auth-Token" to "739104", "X-Filename" to "a.jpg", "x-filename" to "b.jpg"), body = jpg))
        check("router dup X-Filename -> 400 invalid_filename", dupFnRes.status == 400 && dupFnRes.body.toString(Charsets.UTF_8).contains("invalid_filename"))

        val m405 = router.route(req("DELETE", "/api/status", headers = auth))
        check("router DELETE -> 405 Allow GET, POST", m405.status == 405 && m405.extraHeaders["Allow"] == "GET, POST")
        val pPing405 = router.route(req("POST", "/api/ping"))
        check("router POST /api/ping -> 405 Allow GET", pPing405.status == 405 && pPing405.extraHeaders["Allow"] == "GET")

        checkEq("sleep 0 valid", 0, LanWebRemoteRouter.parseSleepTimerMinutes(mapOf("minutes" to 0)))
        checkEq("sleep 240 valid", 240, LanWebRemoteRouter.parseSleepTimerMinutes(mapOf("minutes" to 240)))
        for (bad in listOf<Any?>(null, -1, 241, 15.5, "15", true)) checkEq("sleep rejects $bad", null, LanWebRemoteRouter.parseSleepTimerMinutes(mapOf("minutes" to bad)))
        checkEq("sleep missing -> null", null, LanWebRemoteRouter.parseSleepTimerMinutes(emptyMap()))

        for (fps in listOf(0, 24, 25, 30, 50, 60)) {
            checkEq("afr fps=$fps", fps, LanWebRemoteRouter.parseAfrFps(mapOf("fps" to fps)))
            checkEq("afr mode=$fps", fps, LanWebRemoteRouter.parseAfrFps(mapOf("mode" to fps)))
        }
        checkEq("afr empty -> null", null, LanWebRemoteRouter.parseAfrFps(emptyMap()))
        checkEq("afr 23.976 -> null", null, LanWebRemoteRouter.parseAfrFps(mapOf("fps" to 23.976)))
        checkEq("afr string -> null", null, LanWebRemoteRouter.parseAfrFps(mapOf("fps" to "24")))
        checkEq("afr 120 -> null", null, LanWebRemoteRouter.parseAfrFps(mapOf("fps" to 120)))
        checkEq("afr bad fps no fallback", null, LanWebRemoteRouter.parseAfrFps(mapOf("fps" to "bad", "mode" to 24)))

        val base = LauncherState(
            appearance = AppearanceState(clockStyle = AmbientClockStyle.THIN),
            features = FeatureState(NightConfig(NightMode.AUTO, 22, 7, 55), weather = WeatherConfig("Казань", 55.79, 49.11), wol = WolTarget("ДомПК", "AA:BB:CC:DD:EE:FF", "255.255.255.255"))
        )
        val noWeatherKey = LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("nightStart" to 21)) { null }
        checkEq("omitted weatherCity preserves weather", base.features.weather, noWeatherKey.first?.features?.weather)
        checkEq("nightStart updated", 21, noWeatherKey.first?.features?.night?.startHour)
        checkEq("empty weatherCity clears", WeatherConfig(), LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("weatherCity" to "")) { null }.first?.features?.weather)
        checkEq("explicit coords saved", WeatherConfig("Томск", 56.5, 84.97), LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("weatherCity" to "Томск", "weatherLat" to 56.5, "weatherLon" to 84.97)) { null }.first?.features?.weather)
        checkEq("searchCity hit saved", "Сочи", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("weatherCity" to "Сочи")) { WeatherConfig("Сочи", 43.6, 39.73) }.first?.features?.weather?.cityName)
        checkEq("searchCity miss", "city_not_found", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("weatherCity" to "Nowhere")) { null }.second)

        for (p in listOf(
            mapOf("weatherCity" to "X", "weatherLat" to 90.1, "weatherLon" to 10.0),
            mapOf("weatherCity" to "X", "weatherLat" to -90.1, "weatherLon" to 10.0),
            mapOf("weatherCity" to "X", "weatherLat" to 10.0, "weatherLon" to 180.1),
            mapOf("weatherCity" to "X", "weatherLat" to Double.NaN, "weatherLon" to 10.0),
            mapOf("weatherCity" to "X", "weatherLat" to 55.0),
            mapOf("weatherLat" to 55.0, "weatherLon" to 37.0),
            mapOf("weatherCity" to "", "weatherLat" to 55.0, "weatherLon" to 37.0)
        )) checkEq("bad coords -> invalid_coordinates", null to "invalid_coordinates", LanWebRemoteRouter.applyRemoteConfigPatch(base, p) { null })

        checkEq("non-string city", null to "invalid_city", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("weatherCity" to 123)) { null })
        checkEq("CTL city", null to "invalid_city", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("weatherCity" to "MSK\n")) { null })
        checkEq("nightStart -1", null to "invalid_night_hours", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("nightStart" to -1)) { null })
        checkEq("nightEnd 24", null to "invalid_night_hours", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("nightEnd" to 24)) { null })
        checkEq("nightStart fractional", null to "invalid_night_hours", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("nightStart" to 22.5)) { null })
        checkEq("invalid clockStyle", null to "invalid_clock_style", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("clockStyle" to "NEON")) { null })
        checkEq("valid clockStyle analog", AmbientClockStyle.ANALOG, LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("clockStyle" to "analog")) { null }.first?.appearance?.clockStyle)
        checkEq("wolMac normalized", "11:22:33:44:55:66", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "11-22-33-44-55-66")) { null }.first?.features?.wol?.mac)
        checkEq("wolMac bad", null to "invalid_mac", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "not-a-mac")) { null })
        checkEq("wolMac non-string", null to "invalid_mac", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to 42)) { null })
        checkEq("wolMac CTL", null to "invalid_mac", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "AA:BB:CC:DD:EE:FF\n")) { null })

        val standaloneName = LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolName" to "  Игровой ПК  ")) { null }
        checkEq("standalone wolName", "Игровой ПК", standaloneName.first?.features?.wol?.name)
        checkEq("standalone wolName preserves MAC", "AA:BB:CC:DD:EE:FF", standaloneName.first?.features?.wol?.mac)
        checkEq("blank wolName fallback", "ДомПК", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolName" to "   ")) { null }.first?.features?.wol?.name)
        checkEq("long wolName capped 32", 32, LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolName" to "A".repeat(50))) { null }.first?.features?.wol?.name?.length)
        checkEq("CTL wolName", null to "invalid_wol_name", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolName" to "PC\u0000")) { null })
        checkEq("atomic reject partial bad", null to "invalid_night_hours", LanWebRemoteRouter.applyRemoteConfigPatch(base, mapOf("wolMac" to "11:22:33:44:55:66", "nightStart" to 99)) { null })
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun parseHttpStatus(rawResp: String): Int {
        val parts = rawResp.substringBefore("\r\n").split(' ')
        return if (parts.size >= 2 && parts[0].startsWith("HTTP/1.")) parts[1].toIntOrNull() ?: -1 else -1
    }

    private fun verifySecurityHeaders(label: String, rawResp: String) {
        val head = rawResp.substringBefore("\r\n\r\n")
        val body = rawResp.substringAfter("\r\n\r\n", "")
        check("sec-hdr [$label] nosniff", head.contains("X-Content-Type-Options: nosniff"))
        check("sec-hdr [$label] DENY", head.contains("X-Frame-Options: DENY"))
        check("sec-hdr [$label] no-referrer", head.contains("Referrer-Policy: no-referrer"))
        check("sec-hdr [$label] no-store", head.contains("Cache-Control: no-store"))
        check("sec-hdr [$label] CSP", head.contains("Content-Security-Policy:") && head.contains("frame-ancestors 'none'"))
        check("sec-hdr [$label] no CORS", !head.contains("Access-Control-Allow-Origin"))
        val declaredLen = head.split("\r\n").firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }?.substringAfter(':')?.trim()?.toIntOrNull()
        checkEq("sec-hdr [$label] Content-Length", body.toByteArray(Charsets.UTF_8).size, declaredLen)
    }

    private fun readHttpIgnoringReset(inp: InputStream): String {
        val baos = ByteArrayOutputStream(); val buf = ByteArray(1024)
        try { while (true) { val n = inp.read(buf); if (n <= 0) break; baos.write(buf, 0, n) } } catch (_: SocketException) {}
        return baos.toByteArray().toString(Charsets.UTF_8)
    }

    private fun rawHttp(port: Int, payload: String): String = rawHttpBytes(port, payload.toByteArray(Charsets.ISO_8859_1))

    private fun rawHttpBytes(port: Int, payload: ByteArray): String = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = 2500; s.getOutputStream().write(payload); s.getOutputStream().flush()
        readHttpIgnoringReset(s.getInputStream())
    }

    private class FakeBackend(
        private val pin: String,
        private val statusHandler: (() -> Map<String, Any?>)? = null,
        private val actionHandler: ((String, Map<String, Any?>) -> Pair<Boolean, String>)? = null,
        private val uploadHandler: ((String, ByteArray) -> Pair<Boolean, String>)? = null,
        private val backupExporter: (() -> String)? = null,
        private val backupImporter: ((String) -> Pair<Boolean, String>)? = null,
        private val dockHandler: ((String, String, String) -> Pair<Boolean, String>)? = null,
        private val screenshotHandler: (() -> Pair<ByteArray?, String>)? = null
    ) : LanWebRemoteRouter.Backend {
        @Volatile var pinReads: Int = 0
        @Volatile var lastKey: Int? = null
        @Volatile var lastText: String? = null
        @Volatile var lastAction: String? = null
        @Volatile var lastWallpaperName: String? = null

        override fun currentPin(): String { pinReads++; return pin }
        override fun htmlShell(): ByteArray = "<html><body>Ambient Home Remote</body></html>".toByteArray()
        override fun statusJson(): Map<String, Any?> = statusHandler?.invoke() ?: mapOf("ok" to true, "version" to APP_VERSION)
        override fun dispatchKeyOrText(keyCode: Int?, text: String?): Pair<Boolean, String> { lastKey = keyCode; lastText = text; return true to "ok" }
        override fun dispatchApp(action: String, pkg: String): Pair<Boolean, String> = true to "$action:$pkg"
        override fun dispatchAction(action: String, params: Map<String, Any?>): Pair<Boolean, String> {
            lastAction = action; return actionHandler?.invoke(action, params) ?: (true to action)
        }
        override fun saveWallpaper(safeFileName: String, bytes: ByteArray): Pair<Boolean, String> {
            lastWallpaperName = safeFileName; return uploadHandler?.invoke(safeFileName, bytes) ?: (true to "saved")
        }
        override fun exportBackupJson(): String = backupExporter?.invoke() ?: super.exportBackupJson()
        override fun importBackupJson(rawJson: String): Pair<Boolean, String> = backupImporter?.invoke(rawJson) ?: super.importBackupJson(rawJson)
        override fun dispatchDock(op: String, pkg: String, direction: String): Pair<Boolean, String> = dockHandler?.invoke(op, pkg, direction) ?: super.dispatchDock(op, pkg, direction)
        override fun captureScreenshotPng(): Pair<ByteArray?, String> = screenshotHandler?.invoke() ?: super.captureScreenshotPng()
    }
}
